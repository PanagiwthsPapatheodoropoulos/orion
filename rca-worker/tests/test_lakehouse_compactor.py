import io
import threading
from datetime import datetime, timedelta, timezone

import pyarrow as pa
import pyarrow.parquet as pq
import pytest

from app.lakehouse_compactor import DONE_KEY, LOCK_KEY, LakehouseCompactor
from app.lakehouse_writer import SCHEMA

DAY = "incidents/dt=2020-01-01/"


def _row(incident_id, conf=0.5):
    return {"incident_id": incident_id, "trigger_service": "a", "root_cause_service": "b", "confidence": conf,
            "impacted_services": ["a"], "recommended_action": "NO_ACTION", "summary": "s",
            "created_at": "2020-01-01T00:00:00+00:00"}


def _parquet(rows) -> bytes:
    buf = io.BytesIO()
    pq.write_table(pa.Table.from_pylist(rows, schema=SCHEMA), buf)
    return buf.getvalue()


class FakeS3:
    def __init__(self):
        self.objects = {}

    def put(self, key, rows, age_s):
        self.objects[key] = (_parquet(rows), datetime.now(timezone.utc) - timedelta(seconds=age_s))

    def get_paginator(self, name):
        s3 = self

        class P:
            def paginate(self, Bucket, Prefix, Delimiter=None):
                contents = [{"Key": k, "LastModified": v[1], "Size": len(v[0])}
                            for k, v in sorted(s3.objects.items()) if k.startswith(Prefix)]
                return [{"Contents": contents}]
        return P()

    def get_object(self, Bucket, Key):
        return {"Body": io.BytesIO(self.objects[Key][0])}

    def upload_file(self, path, Bucket, Key):
        with open(path, "rb") as f:
            self.objects[Key] = (f.read(), datetime.now(timezone.utc))

    def delete_objects(self, Bucket, Delete):
        for o in Delete["Objects"]:
            self.objects.pop(o["Key"], None)
        return {}


def _compactor(monkeypatch, s3):
    monkeypatch.setattr("app.lakehouse_compactor.aws_clients.client", lambda service: s3)
    return LakehouseCompactor(threading.Event())


def _ids(s3, key):
    return {r["incident_id"]: r["confidence"] for r in pq.read_table(io.BytesIO(s3.objects[key][0])).to_pylist()}


def test_merges_small_files_and_keeps_the_newest_copy(monkeypatch):
    s3 = FakeS3()
    s3.put(DAY + "inc-a.parquet", [_row("inc-a", 0.5)], 300)
    s3.put(DAY + "inc-a-v2.parquet", [_row("inc-a", 0.9)], 100)   # newer copy of the same incident
    s3.put(DAY + "inc-b.parquet", [_row("inc-b")], 200)
    assert _compactor(monkeypatch, s3).compact_partition(DAY) == 3
    keys = list(s3.objects)
    assert len(keys) == 1 and keys[0].startswith(DAY + "compact-")
    assert _ids(s3, keys[0]) == {"inc-a": 0.9, "inc-b": 0.5}


def test_a_compacted_day_is_left_alone_until_several_new_shards_arrive(monkeypatch):
    s3 = FakeS3()
    s3.put(DAY + "compact-1.parquet", [_row("a"), _row("b")], 500)
    s3.put(DAY + "late.parquet", [_row("c")], 10)
    c = _compactor(monkeypatch, s3)
    assert c.compact_partition(DAY) == 0                  # one small shard is below COMPACTION_MIN_FILES
    s3.put(DAY + "late2.parquet", [_row("d")], 5)
    assert c.compact_partition(DAY) == 3
    (key,) = s3.objects
    assert set(_ids(s3, key)) == {"a", "b", "c", "d"}


def test_today_is_never_compacted(monkeypatch):
    s3 = FakeS3()
    today = f"incidents/dt={datetime.now(timezone.utc):%Y-%m-%d}/"
    s3.put(today + "x.parquet", [_row("x")], 5)
    s3.put(today + "y.parquet", [_row("y")], 5)
    assert _compactor(monkeypatch, s3).compact_partition(today) == 0
    assert len(s3.objects) == 2


def test_lock_is_released_after_failure_and_done_marker_only_after_success(monkeypatch):
    c = _compactor(monkeypatch, FakeS3())
    locks = {}

    def try_lock(key, ttl):
        if key in locks:
            return False
        locks[key] = ttl
        return True

    def unlock(key):
        locks.pop(key, None)

    def boom(heartbeat=None):
        raise RuntimeError("s3 down")

    monkeypatch.setattr(c, "run_once", boom)
    with pytest.raises(RuntimeError):
        c._tick(try_lock, unlock, lambda k, t: True, lambda k: k in locks)
    assert LOCK_KEY not in locks and DONE_KEY not in locks     # retried at the next wake-up

    monkeypatch.setattr(c, "run_once", lambda heartbeat=None: 0)
    c._tick(try_lock, unlock, lambda k, t: True, lambda k: k in locks)
    assert DONE_KEY in locks and LOCK_KEY not in locks

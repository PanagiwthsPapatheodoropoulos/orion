"""Merges the one-file-per-incident parquet files of every finished day (UTC) into ONE file.
The merged file is written first, the small files are deleted afterwards. A crash in between leaves duplicates,
which the next run (and the report query) removes by incident_id.

Safety properties:
 * the cross-replica lock is a SHORT lease that is renewed while work goes on: an OOM-kill stalls compaction for
   minutes, not for a day. A separate "done" marker keeps the other replicas quiet until the next interval.
 * memory is bounded: files are streamed newest-first, only incident ids are kept in memory, rows are written in batches.
 * a day that is already compacted is left alone unless several new small shards arrived."""
import io
import logging
import os
import tempfile
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone

import pyarrow as pa
import pyarrow.parquet as pq

from app import aws_clients
from app.lakehouse_writer import SCHEMA

logger = logging.getLogger("orion.compactor")
PREFIX = "incidents/"
COMPACT_PREFIX = "compact-"
LOCK_KEY = "orion:lock:lake-compaction"          # short lease, renewed per chunk
DONE_KEY = "orion:lock:lake-compaction:done"     # set after a successful run
LEASE_SECONDS = int(os.getenv("COMPACTION_LEASE_SECONDS", "600"))
BATCH_ROWS = int(os.getenv("COMPACTION_BATCH_ROWS", "5000"))
READ_CHUNK = int(os.getenv("COMPACTION_READ_CHUNK_FILES", "64"))


class LeaseLost(RuntimeError):
    pass


class LakehouseCompactor:
    _started = False

    def __init__(self, stop: threading.Event):
        self.stop = stop
        self.s3 = aws_clients.client("s3")
        self.bucket = os.getenv("S3_BUCKET", "telemetry-lakehouse")
        self.enabled = os.getenv("COMPACTION_ENABLED", "true").lower() == "true"
        self.min_files = max(2, int(os.getenv("COMPACTION_MIN_FILES", "2")))
        self.every_s = max(1, int(os.getenv("COMPACTION_INTERVAL_HOURS", "24"))) * 3600

    def start(self, try_lock, unlock, renew, exists):
        if not self.enabled or LakehouseCompactor._started:
            return
        LakehouseCompactor._started = True
        threading.Thread(target=self._loop, args=(try_lock, unlock, renew, exists), daemon=True, name="lake-compactor").start()

    def _loop(self, try_lock, unlock, renew, exists):
        if self.stop.wait(300):
            return
        while True:
            try:
                self._tick(try_lock, unlock, renew, exists)
            except Exception as e:
                logger.warning("Lakehouse compaction failed: %s", e)
            if self.stop.wait(min(self.every_s, 900)):   # cheap check (one Redis EXISTS); a dead run is retried within ~15 min
                return

    def _tick(self, try_lock, unlock, renew, exists):
        if exists(DONE_KEY):
            return                                       # a replica finished within this interval
        if not try_lock(LOCK_KEY, LEASE_SECONDS):
            return                                       # somebody is working; if it dies, its lease simply expires
        lost = False
        try:
            self.run_once(lambda: renew(LOCK_KEY, LEASE_SECONDS))
            try_lock(DONE_KEY, max(60, self.every_s - LEASE_SECONDS))
        except LeaseLost:
            lost = True                                  # the lock key may belong to another replica now: never delete it
            raise
        finally:
            if not lost:
                unlock(LOCK_KEY)

    def run_once(self, heartbeat=lambda: True) -> int:
        total = 0
        pages = self.s3.get_paginator("list_objects_v2").paginate(Bucket=self.bucket, Prefix=PREFIX, Delimiter="/")
        prefixes = sorted(p["Prefix"] for page in pages for p in page.get("CommonPrefixes", []))
        for prefix in prefixes:
            if not heartbeat():
                raise LeaseLost("lake compaction lease expired")
            try:
                total += self.compact_partition(prefix, heartbeat)
            except LeaseLost:
                raise
            except Exception as e:
                logger.warning("Could not compact %s: %s", prefix, e)
        logger.info("Lakehouse compaction done: %d small file(s) merged", total)
        return total

    def compact_partition(self, prefix: str, heartbeat=lambda: True) -> int:
        day = prefix.rstrip("/").rsplit("dt=", 1)[-1]
        if day >= datetime.now(timezone.utc).strftime("%Y-%m-%d"):
            return 0                                      # today still receives incidents
        objs = []
        for page in self.s3.get_paginator("list_objects_v2").paginate(Bucket=self.bucket, Prefix=prefix):
            objs += [(o["Key"], o["LastModified"]) for o in page.get("Contents", []) if o["Key"].endswith(".parquet")]
        compacted = [o for o in objs if o[0].rsplit("/", 1)[-1].startswith(COMPACT_PREFIX)]
        small = len(objs) - len(compacted)
        # an already compacted day is left alone; it is touched again only when several new small shards arrived
        # (or crash leftovers produced more than one compact file)
        if small < self.min_files and len(compacted) <= 1:
            return 0
        objs.sort(key=lambda o: o[1], reverse=True)       # newest first: the first copy of an incident we see is the one to keep

        def fetch(key):
            return self.s3.get_object(Bucket=self.bucket, Key=key)["Body"].read()

        fd, path = tempfile.mkstemp(prefix="orion-compact-", suffix=".parquet")
        os.close(fd)
        seen: set = set()
        batch: list = []
        try:
            writer = pq.ParquetWriter(path, SCHEMA, compression="snappy")
            try:
                for i in range(0, len(objs), READ_CHUNK):
                    keys = [k for k, _ in objs[i:i + READ_CHUNK]]
                    with ThreadPoolExecutor(max_workers=8) as pool:
                        bodies = list(pool.map(fetch, keys))              # at most READ_CHUNK compressed files in memory
                    for body in bodies:
                        for rb in pq.ParquetFile(io.BytesIO(body)).iter_batches(batch_size=BATCH_ROWS):
                            for row in rb.to_pylist():
                                iid = row.get("incident_id")
                                if not iid or iid in seen:
                                    continue
                                seen.add(iid)
                                batch.append(row)
                                if len(batch) >= BATCH_ROWS:
                                    writer.write_table(pa.Table.from_pylist(batch, schema=SCHEMA))
                                    batch = []
                    if not heartbeat():
                        raise LeaseLost("lake compaction lease expired")
                if batch:
                    writer.write_table(pa.Table.from_pylist(batch, schema=SCHEMA))
            finally:
                writer.close()
            if not seen:
                return 0                                   # nothing usable: never delete what we could not carry over
            key = f"{prefix}{COMPACT_PREFIX}{int(time.time())}-{uuid.uuid4().hex[:8]}.parquet"
            self.s3.upload_file(path, self.bucket, key)
        finally:
            try:
                os.unlink(path)
            except OSError:
                pass
        old = [k for k, _ in objs]
        for i in range(0, len(old), 1000):
            res = self.s3.delete_objects(Bucket=self.bucket,
                                         Delete={"Objects": [{"Key": k} for k in old[i:i + 1000]], "Quiet": True})
            if res.get("Errors"):
                logger.warning("Some small files of %s could not be deleted: %s", prefix, res["Errors"][:3])
        return len(old)

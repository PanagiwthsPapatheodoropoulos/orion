import hmac
import logging
import os
import re
import threading
import time
from urllib.parse import urlparse

import boto3
import duckdb
from fastapi import APIRouter, Depends, Header, HTTPException, Query


def require_internal_secret(x_orion_internal_secret: str | None = Header(default=None)):
    """Same contract as ingestion-core's InternalSecretVerifier: constant time, fail closed."""
    expected = os.getenv("ORION_INTERNAL_SHARED_SECRET", "")
    if not expected:
        raise HTTPException(status_code=503, detail="internal secret is not configured")
    if not x_orion_internal_secret or not hmac.compare_digest(
            x_orion_internal_secret.encode("utf-8"), expected.encode("utf-8")):
        raise HTTPException(status_code=403, detail="invalid internal secret")


router = APIRouter(dependencies=[Depends(require_internal_secret)])
logger = logging.getLogger("orion.postmortem")
_BUCKET_RE = re.compile(r"[a-z0-9][a-z0-9.\-]{1,61}[a-z0-9]")

_lock = threading.Lock()
_cache: dict = {}          # (days, limit) -> (time, rows); the lake only changes when an incident closes
_CACHE_SECONDS = int(os.getenv("POSTMORTEM_CACHE_SECONDS", "60"))
_con = None
_con_created = 0.0
_REFRESH_SECONDS = int(os.getenv("DUCKDB_CREDS_REFRESH_SECONDS", "1800"))


def _q(value: str) -> str:
    return "'" + value.replace("'", "''") + "'"


def _connection():
    global _con, _con_created
    with _lock:
        if _con is not None and time.time() - _con_created < _REFRESH_SECONDS:
            return _con
        con = duckdb.connect()
        con.execute("SET temp_directory='/tmp/duckdb';")   # spill files go to the writable emptyDir
        con.execute("LOAD httpfs;")                       # pre-installed at image build
        con.execute(f"SET s3_region={_q(os.getenv('AWS_REGION', 'us-east-1'))};")
        endpoint = os.getenv("AWS_ENDPOINT_OVERRIDE")
        if endpoint:
            u = urlparse(endpoint)
            con.execute(f"SET s3_endpoint={_q(u.netloc)};")
            con.execute(f"SET s3_use_ssl={'true' if u.scheme == 'https' else 'false'};")
            con.execute("SET s3_url_style='path';")
        creds = boto3.Session().get_credentials().get_frozen_credentials()
        con.execute(f"SET s3_access_key_id={_q(creds.access_key)};")
        con.execute(f"SET s3_secret_access_key={_q(creds.secret_key)};")
        if creds.token:
            con.execute(f"SET s3_session_token={_q(creds.token)};")
        _con, _con_created = con, time.time()
        return _con


@router.get("/postmortem/summary")
def postmortem_summary(days: int = Query(30, ge=1, le=365), limit: int = Query(10, ge=1, le=100)):
    hit = _cache.get((days, limit))
    if hit and time.time() - hit[0] < _CACHE_SECONDS:
        return hit[1]
    bucket = os.getenv("S3_BUCKET", "telemetry-lakehouse")
    if not _BUCKET_RE.fullmatch(bucket):
        raise HTTPException(status_code=500, detail="lake is not configured correctly")
    lake_glob = _q(f"s3://{bucket}/incidents/*/*.parquet")
    since = time.strftime("%Y-%m-%d", time.gmtime(time.time() - days * 86400))
    cur = _connection().cursor()
    try:
        rows = cur.execute(f"""
            SELECT root_cause_service, COUNT(*) AS incident_count, AVG(confidence) AS avg_confidence
            FROM (
                SELECT root_cause_service, confidence
                FROM read_parquet({lake_glob}, hive_partitioning = true)
                WHERE dt >= ?
                QUALIFY row_number() OVER (PARTITION BY incident_id ORDER BY created_at DESC) = 1
            )
            GROUP BY root_cause_service
            ORDER BY incident_count DESC
            LIMIT ?
        """, [since, limit]).fetchall()
    except duckdb.IOException:
        return []                                        # lake is empty so far
    except Exception:
        logger.exception("lake query failed")
        raise HTTPException(status_code=502, detail="lake query failed")
    result = [{"root_cause_service": r[0], "incident_count": r[1], "avg_confidence": r[2]} for r in rows]
    if len(_cache) > 200:
        _cache.clear()
    _cache[(days, limit)] = (time.time(), result)
    return result

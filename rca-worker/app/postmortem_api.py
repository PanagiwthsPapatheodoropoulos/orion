import os
import threading
import time
from urllib.parse import urlparse

import boto3
import duckdb
from fastapi import APIRouter, HTTPException, Query

router = APIRouter()

_lock = threading.Lock()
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
        con.execute("LOAD httpfs;")                       # το INSTALL γίνεται στο docker build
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
    bucket = os.getenv("S3_BUCKET", "telemetry-lakehouse")
    since = time.strftime("%Y-%m-%d", time.gmtime(time.time() - days * 86400))
    cur = _connection().cursor()
    try:
        rows = cur.execute(f"""
            SELECT root_cause_service, COUNT(*) AS incident_count, AVG(confidence) AS avg_confidence
            FROM read_parquet('s3://{bucket}/incidents/*/*.parquet', hive_partitioning = true)
            WHERE dt >= ?
            GROUP BY root_cause_service
            ORDER BY incident_count DESC
            LIMIT ?
        """, [since, limit]).fetchall()
    except duckdb.IOException:
        return []                                        # lake ακόμα άδειο
    except Exception as e:
        raise HTTPException(status_code=502, detail=f"lake query failed: {e}")
    return [{"root_cause_service": r[0], "incident_count": r[1], "avg_confidence": r[2]} for r in rows]

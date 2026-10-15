import io
import os
import pyarrow as pa
import pyarrow.parquet as pq
from app import aws_clients

SCHEMA = pa.schema([
    ("incident_id", pa.string()), ("trigger_service", pa.string()),
    ("root_cause_service", pa.string()), ("confidence", pa.float64()),
    ("impacted_services", pa.list_(pa.string())), ("recommended_action", pa.string()),
    ("summary", pa.string()), ("created_at", pa.string()),
])


class LakehouseWriter:
    def __init__(self):
        self.s3 = aws_clients.client("s3")
        self.bucket = os.getenv("S3_BUCKET", "telemetry-lakehouse")

    def archive_incident(self, incident: dict):
        table = pa.Table.from_pydict({
            "incident_id": [incident["incident_id"]],
            "trigger_service": [incident["trigger_service"]],
            "root_cause_service": [incident["root_cause_service"]],
            "confidence": [float(incident["confidence"])],
            "impacted_services": [incident["impacted_services"]],
            "recommended_action": [incident["recommended_action"]["action"]],
            "summary": [incident["summary"]],
            "created_at": [incident["created_at"]],
        }, schema=SCHEMA)
        buf = io.BytesIO()
        pq.write_table(table, buf, compression="snappy")
        key = f"incidents/dt={incident['created_at'][:10]}/{incident['incident_id']}.parquet"
        self.s3.put_object(Bucket=self.bucket, Key=key, Body=buf.getvalue())

import os
import time
from decimal import Decimal
from app import aws_clients


class IncidentStore:
    def __init__(self):
        self.table = aws_clients.resource("dynamodb").Table(os.getenv("DYNAMODB_TABLE", "ActiveIncidents"))
        self.ttl_days = int(os.getenv("INCIDENT_TTL_DAYS", "30"))

    def save_incident(self, incident: dict):
        self.table.put_item(Item={
            "incident_id": incident["incident_id"],
            "status": incident["status"],
            "trigger_service": incident["trigger_service"],
            "root_cause_service": incident["root_cause_service"],
            "confidence": Decimal(str(incident["confidence"])),      # Number, όχι string
            "summary": incident["summary"],
            "impacted_services": incident["impacted_services"],
            "recommended_action": incident["recommended_action"],
            "created_at": incident["created_at"],
            "expires_at": int(time.time()) + self.ttl_days * 86400,  # DynamoDB TTL
        })

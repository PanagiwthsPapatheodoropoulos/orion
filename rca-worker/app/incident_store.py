import os
import time
import uuid
from decimal import Decimal

from botocore.exceptions import ClientError

from app import aws_clients


class IncidentStore:
    def __init__(self):
        self.table = aws_clients.resource("dynamodb").Table(os.getenv("DYNAMODB_TABLE", "ActiveIncidents"))
        self.ttl_days = int(os.getenv("INCIDENT_TTL_DAYS", "30"))

    def save_incident(self, incident: dict):
        item = {
            "incident_id": incident["incident_id"],
            "status": incident["status"],
            "trigger_service": incident["trigger_service"],
            "root_cause_service": incident["root_cause_service"],
            "confidence": Decimal(str(incident["confidence"])),      # Number, not string
            "summary": incident["summary"],
            "impacted_services": incident["impacted_services"],
            "recommended_action": incident["recommended_action"],
            "created_at": incident["created_at"],
            "expires_at": int(time.time()) + self.ttl_days * 86400,  # DynamoDB TTL
        }
        try:
            # never overwrite an incident somebody already RESOLVED (a retry of the same OPEN one is fine)
            self.table.put_item(Item=item,
                                ConditionExpression="attribute_not_exists(incident_id) OR #s <> :resolved",
                                ExpressionAttributeNames={"#s": "status"},
                                ExpressionAttributeValues={":resolved": "RESOLVED"})
        except ClientError as e:
            if e.response.get("Error", {}).get("Code") != "ConditionalCheckFailedException":
                raise
            # the problem came back after a human closed it: a NEW episode with its own id (stays within the 64-char API limit)
            incident["incident_id"] = f"{incident['incident_id']}-{uuid.uuid4().hex[:4]}"
            item["incident_id"] = incident["incident_id"]
            self.table.put_item(Item=item)

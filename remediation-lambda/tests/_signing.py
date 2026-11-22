import hashlib
import hmac
import json
import time

KEY = "test-signing-key"


def signed(**over) -> dict:
    """A message exactly as ingestion-core's RemediationEvents signs it."""
    params = over.pop("params", {})
    msg = {"action_id": "act-1", "incident_id": "inc-1", "service_name": "web", "action_type": "RESTART_CONTAINER",
           "issued_at": int(time.time()), "expires_at": int(time.time()) + 300, "parameters_json": json.dumps(params)}
    msg.update(over)
    canonical = "|".join([str(msg["action_id"]), str(msg["incident_id"]), str(msg["service_name"]), str(msg["action_type"]),
                          str(msg["issued_at"]), str(msg["expires_at"]),
                          hashlib.sha256(msg["parameters_json"].encode("utf-8")).hexdigest()])
    msg["signature"] = hmac.new(KEY.encode(), canonical.encode(), hashlib.sha256).hexdigest()
    return msg

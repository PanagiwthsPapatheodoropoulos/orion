import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(__file__)))
os.environ.setdefault("ORION_REMEDIATION_SIGNING_KEY", "test-signing-key")
os.environ.setdefault("ORION_INTERNAL_SHARED_SECRET", "test-internal")
os.environ.setdefault("REMEDIATION_GATE_URL", "http://gate.invalid")

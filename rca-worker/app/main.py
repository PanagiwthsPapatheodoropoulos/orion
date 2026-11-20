import logging
import os
import threading
from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.responses import JSONResponse, PlainTextResponse
from prometheus_client import CONTENT_TYPE_LATEST, generate_latest

from app.incident_notifier import IncidentNotifier
from app.incident_store import IncidentStore
from app.lakehouse_compactor import LakehouseCompactor
from app.lakehouse_writer import LakehouseWriter
from app.postmortem_api import router as postmortem_router
from app.rca_engine import RcaEngine
from app.remediation_gate_client import RemediationGateClient
from app.sqs_consumer import SqsConsumer
from app.topology_client import TopologyClient

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger("orion.main")
state: dict = {"topology": None, "consumer": None}
stop_event = threading.Event()


def _bootstrap():
    while not stop_event.is_set():
        try:
            topology = TopologyClient()
            consumer = SqsConsumer(RcaEngine(topology), IncidentStore(), LakehouseWriter(),
                                   IncidentNotifier(), RemediationGateClient())
            state.update(topology=topology, consumer=consumer)
            LakehouseCompactor(stop_event).start(topology.try_lock, topology.unlock, topology.renew_lock, topology.lock_exists)
            consumer.start()          # blocking
            return
        except Exception as e:
            logger.error("Bootstrap failed (%s), retrying in 5s", e)
            stop_event.wait(5)


@asynccontextmanager
async def lifespan(app: FastAPI):
    t = threading.Thread(target=_bootstrap, daemon=True, name="rca-bootstrap")
    t.start()
    yield
    stop_event.set()
    if state["consumer"]:
        state["consumer"].stop()


app = FastAPI(title="ORION RCA Worker", version=os.getenv("ORION_VERSION", "5.2.0"), lifespan=lifespan)
app.include_router(postmortem_router, prefix="/api")


@app.get("/health")
def health():
    return {"status": "UP"}


@app.get("/ready")
def ready():
    topology, consumer = state["topology"], state["consumer"]
    redis_ok = bool(topology and topology.ping())
    worker_ok = bool(consumer and consumer.running)
    ok = redis_ok and worker_ok
    body = {"status": "UP" if ok else "DOWN", "redis_connected": redis_ok, "worker_running": worker_ok}
    return JSONResponse(body, status_code=200 if ok else 503)


@app.get("/metrics")
def metrics():
    return PlainTextResponse(generate_latest(), media_type=CONTENT_TYPE_LATEST)

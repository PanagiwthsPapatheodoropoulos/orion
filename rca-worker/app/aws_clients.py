import os
import boto3
from botocore.config import Config

_CONFIG = Config(
    retries={"max_attempts": int(os.getenv("AWS_MAX_ATTEMPTS", "5")), "mode": "adaptive"},
    connect_timeout=float(os.getenv("AWS_CONNECT_TIMEOUT", "3")),
    read_timeout=float(os.getenv("AWS_READ_TIMEOUT", "25")),
)


def _kwargs() -> dict:
    kw = {"region_name": os.getenv("AWS_REGION", "us-east-1"), "config": _CONFIG}
    endpoint = os.getenv("AWS_ENDPOINT_OVERRIDE")
    if endpoint:
        kw["endpoint_url"] = endpoint
    return kw


def client(service: str):
    return boto3.client(service, **_kwargs())


def resource(service: str):
    return boto3.resource(service, **_kwargs())

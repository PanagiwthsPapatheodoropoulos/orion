from prometheus_client import Counter, Histogram

INCIDENTS_PROCESSED = Counter(
    "orion_rca_incidents_processed_total",
    "Total incident events processed by the RCA worker",
    ["status"]
)

SQS_PROCESSING_ERRORS = Counter(
    "orion_rca_sqs_processing_errors_total",
    "Total errors encountered while processing SQS messages"
)

RCA_EXECUTION_DURATION = Histogram(
    "orion_rca_execution_duration_seconds",
    "Time taken to execute the root cause analysis graph traversal",
    buckets=[0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0]
)

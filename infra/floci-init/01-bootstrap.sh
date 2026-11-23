#!/usr/bin/env bash
set -euo pipefail

export AWS_ACCESS_KEY_ID="${AWS_ACCESS_KEY_ID:-test}"
export AWS_SECRET_ACCESS_KEY="${AWS_SECRET_ACCESS_KEY:-test}"
export AWS_DEFAULT_REGION="${FLOCI_DEFAULT_REGION:-us-east-1}"
ENDPOINT="${AWS_ENDPOINT_URL:-http://localhost:4566}"

aws() { command aws --endpoint-url "$ENDPOINT" "$@"; }

# Idempotent: ignores "already exists", fails on any other error
ensure() {
  local out
  if ! out=$("$@" 2>&1); then
    if echo "$out" | grep -qiE 'already ?exist|ResourceInUse|BucketAlreadyOwnedByYou|EntityAlreadyExists|ResourceConflict'; then
      echo "[bootstrap] exists, skipping: ${*:1:4}"
    else
      echo "$out" >&2; return 1
    fi
  fi
}

# make_queue <name> <dlq-name> -> prints queue URL
make_queue() {
  local dlq_url dlq_arn attrs
  dlq_url=$(aws sqs create-queue --queue-name "$2" --output text --query QueueUrl)
  dlq_arn=$(aws sqs get-queue-attributes --queue-url "$dlq_url" --attribute-names QueueArn --output text --query Attributes.QueueArn)
  attrs=$(python - "$dlq_arn" <<'PY'
import json, sys
print(json.dumps({"VisibilityTimeout": "60",
  "RedrivePolicy": json.dumps({"deadLetterTargetArn": sys.argv[1], "maxReceiveCount": "5"})}))
PY
)
  aws sqs create-queue --queue-name "$1" --attributes "$attrs" --output text --query QueueUrl
}

# allow_sns_to_queue <queue-url> <queue-arn> <topic-arn>
allow_sns_to_queue() {
  local policy attrs
  policy=$(printf '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"sqs:SendMessage","Resource":"%s","Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}]}' "$2" "$3")
  attrs=$(python - "$policy" <<'PY'
import json, sys
print(json.dumps({"Policy": sys.argv[1]}))
PY
)
  aws sqs set-queue-attributes --queue-url "$1" --attributes "$attrs"
}

queue_arn() { aws sqs get-queue-attributes --queue-url "$1" --attribute-names QueueArn --output text --query Attributes.QueueArn; }

ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)

# Topic 1: anomalies -> SQS -> RCA
INCIDENTS_TOPIC_ARN=$(aws sns create-topic --name orion-incidents --output text --query TopicArn)
MAIN_QUEUE_URL=$(make_queue incident-analysis-queue incident-analysis-dlq)
MAIN_QUEUE_ARN=$(queue_arn "$MAIN_QUEUE_URL")
aws sns subscribe --topic-arn "$INCIDENTS_TOPIC_ARN" --protocol sqs --notification-endpoint "$MAIN_QUEUE_ARN" >/dev/null
allow_sns_to_queue "$MAIN_QUEUE_URL" "$MAIN_QUEUE_ARN" "$INCIDENTS_TOPIC_ARN"

# Topic 2: verdicts -> remediation handler
REMEDIATION_TOPIC_ARN=$(aws sns create-topic --name orion-remediation-actions --output text --query TopicArn)
REM_QUEUE_URL=$(make_queue remediation-actions-queue remediation-actions-dlq)
REM_QUEUE_ARN=$(queue_arn "$REM_QUEUE_URL")
# With the dev Lambda (docker.sock executor) nobody polls this queue, so subscribing it only piles up messages.
# The Kubernetes handler polls it: subscribe whenever there is no Lambda source (or force with REMEDIATION_QUEUE_SUBSCRIBE=true).
if [ ! -d /remediation-lambda-src ] || [ "${REMEDIATION_QUEUE_SUBSCRIBE:-auto}" = "true" ]; then
  aws sns subscribe --topic-arn "$REMEDIATION_TOPIC_ARN" --protocol sqs --notification-endpoint "$REM_QUEUE_ARN" >/dev/null
  allow_sns_to_queue "$REM_QUEUE_URL" "$REM_QUEUE_ARN" "$REMEDIATION_TOPIC_ARN"
fi

# DynamoDB (PITR + TTL on expires_at)
ensure aws dynamodb create-table \
  --table-name ActiveIncidents \
  --attribute-definitions AttributeName=incident_id,AttributeType=S AttributeName=status,AttributeType=S AttributeName=created_at,AttributeType=S \
  --key-schema AttributeName=incident_id,KeyType=HASH \
  --global-secondary-indexes '[{"IndexName":"status-created_at-index","KeySchema":[{"AttributeName":"status","KeyType":"HASH"},{"AttributeName":"created_at","KeyType":"RANGE"}],"Projection":{"ProjectionType":"ALL"}}]' \
  --billing-mode PAY_PER_REQUEST
aws dynamodb update-continuous-backups --table-name ActiveIncidents \
  --point-in-time-recovery-specification PointInTimeRecoveryEnabled=true >/dev/null
aws dynamodb update-time-to-live --table-name ActiveIncidents \
  --time-to-live-specification Enabled=true,AttributeName=expires_at >/dev/null || true

# S3
ensure aws s3 mb s3://telemetry-lakehouse
aws s3api put-bucket-versioning --bucket telemetry-lakehouse --versioning-configuration Status=Enabled
# expire archived incidents after LAKEHOUSE_RETENTION_DAYS (0 = keep for ever); /postmortem/summary allows up to 365 days
LAKE_DAYS="${LAKEHOUSE_RETENTION_DAYS:-365}"
if [ "$LAKE_DAYS" -gt 0 ]; then
  aws s3api put-bucket-lifecycle-configuration --bucket telemetry-lakehouse --lifecycle-configuration \
    "{\"Rules\":[{\"ID\":\"expire-incidents\",\"Status\":\"Enabled\",\"Filter\":{\"Prefix\":\"incidents/\"},\"Expiration\":{\"Days\":${LAKE_DAYS}},\"NoncurrentVersionExpiration\":{\"NoncurrentDays\":30}}]}" \
    || echo "[bootstrap] lifecycle rules not supported by this endpoint, skipping"
fi

# Dev remediation Lambda (docker.sock)
if [ -d /remediation-lambda-src ]; then
  SRC_HASH=$(cat /remediation-lambda-src/handler.py /remediation-lambda-src/requirements.txt | sha256sum | cut -d' ' -f1)
  FN_EXISTS=false
  aws lambda get-function --function-name orion-remediation >/dev/null 2>&1 && FN_EXISTS=true
  OLD_HASH=""
  if [ "$FN_EXISTS" = true ]; then
    OLD_HASH=$(aws lambda get-function-configuration --function-name orion-remediation --query Description --output text 2>/dev/null || true)
  fi
  BUILT=false
  if [ "$OLD_HASH" != "$SRC_HASH" ]; then
    BUILD=/tmp/lambda-build
    rm -rf "$BUILD" /tmp/function.zip && mkdir -p "$BUILD"
    grep -viE '^(kubernetes|boto3)' /remediation-lambda-src/requirements.txt > /tmp/requirements-lambda.txt
    # dependencies baked into the image at build time from the SAME requirements.txt (hash-checked): no network at boot
    PREBUILT=false
    if [ -d /lambda-deps ] && [ "$(sha256sum < /remediation-lambda-src/requirements.txt | cut -d' ' -f1)" = "$(cat /lambda-deps.sha256 2>/dev/null || true)" ]; then
      cp -r /lambda-deps/. "$BUILD/" && PREBUILT=true
    fi
    if [ "$PREBUILT" = true ] || pip install -r /tmp/requirements-lambda.txt -t "$BUILD" --quiet --no-cache-dir --no-compile; then
      cp /remediation-lambda-src/handler.py "$BUILD/"
      (cd "$BUILD" && zip -qr /tmp/function.zip . -x '*__pycache__*')
      BUILT=true
    elif [ "$FN_EXISTS" = true ]; then
      echo "[bootstrap] pip failed (offline?): keeping the deployed Lambda code" >&2
    else
      echo "[bootstrap] pip failed and there is no Lambda yet" >&2
      exit 1
    fi
  fi

  ensure aws iam create-role --role-name orion-lambda-role \
    --assume-role-policy-document '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}'

  # ALLOWED_TARGETS = monitored services (same allowlist as ingestion-core)
  LAMBDA_ENV=$(python - <<'PY'
import json, os
targets = ";".join(t.strip() for t in os.environ.get("ORION_MONITORED_SERVICES_ALLOWLIST", "").split(",") if t.strip())
# same rule as the Java Gate: "allow everything" needs an explicit flag AND the dev profile
allow_all = (os.environ.get("ORION_REMEDIATION_ALLOW_ALL_IN_DEV", "false").lower() == "true"
             and os.environ.get("ORION_SPRING_PROFILE", "dev") == "dev")
print(json.dumps({"Variables": {
    "ALLOWED_TARGETS": targets,
    "ALLOW_ALL_TARGETS": "true" if allow_all else "false",
    "DOCKER_HOST": "unix:///var/run/docker.sock",
    "ORION_REMEDIATION_SIGNING_KEY": os.environ.get("ORION_REMEDIATION_SIGNING_KEY", ""),
    "ORION_INTERNAL_SHARED_SECRET": os.environ.get("ORION_INTERNAL_SHARED_SECRET", ""),
    "REMEDIATION_GATE_URL": os.environ.get("REMEDIATION_GATE_URL", "http://ingestion-core:8080"),
    "PROTECTED_COMPOSE_PROJECTS": os.environ.get("ORION_COMPOSE_PROJECT", "orion"),
    "ORION_MAX_MEMORY_LIMIT_MB": os.environ.get("ORION_MAX_MEMORY_LIMIT_MB", "4096")
}}))
PY
)
  if [ "$FN_EXISTS" = true ]; then
    if [ "$BUILT" = true ]; then
      aws lambda update-function-code --function-name orion-remediation --zip-file fileb:///tmp/function.zip >/dev/null
      aws lambda wait function-updated --function-name orion-remediation 2>/dev/null || sleep 3
      aws lambda update-function-configuration --function-name orion-remediation --environment "$LAMBDA_ENV" --description "$SRC_HASH" >/dev/null
    else
      aws lambda update-function-configuration --function-name orion-remediation --environment "$LAMBDA_ENV" >/dev/null
    fi
  else
    aws lambda create-function --function-name orion-remediation --runtime python3.12 \
      --handler handler.lambda_handler --zip-file fileb:///tmp/function.zip \
      --role "arn:aws:iam::${ACCOUNT_ID}:role/orion-lambda-role" --timeout 30 \
      --description "$SRC_HASH" --environment "$LAMBDA_ENV" >/dev/null
  fi
  LAMBDA_ARN=$(aws lambda get-function --function-name orion-remediation --output text --query Configuration.FunctionArn)
  aws sns subscribe --topic-arn "$REMEDIATION_TOPIC_ARN" --protocol lambda --notification-endpoint "$LAMBDA_ARN" >/dev/null
  if [ "${REMEDIATION_QUEUE_SUBSCRIBE:-auto}" != "true" ]; then
    # the Lambda consumes SNS directly; an old SQS subscription only piles up messages nobody reads
    STALE=$(aws sns list-subscriptions-by-topic --topic-arn "$REMEDIATION_TOPIC_ARN" --output text \
              --query "Subscriptions[?Protocol=='sqs' && Endpoint=='${REM_QUEUE_ARN}'].SubscriptionArn" || true)
    for SUB in $STALE; do aws sns unsubscribe --subscription-arn "$SUB" >/dev/null || true; done
  fi
  ensure aws lambda add-permission --function-name orion-remediation --statement-id sns-invoke \
    --action lambda:InvokeFunction --principal sns.amazonaws.com --source-arn "$REMEDIATION_TOPIC_ARN"
fi

echo "[bootstrap] Done. incidents=$INCIDENTS_TOPIC_ARN remediation=$REMEDIATION_TOPIC_ARN queue=$REM_QUEUE_URL"

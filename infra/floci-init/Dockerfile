# syntax=docker/dockerfile:1
FROM python:3.12-slim
RUN pip install --no-cache-dir awscli==1.32.* && \
    apt-get update && apt-get install -y --no-install-recommends zip curl && \
    rm -rf /var/lib/apt/lists/*
# Dev Lambda dependencies are installed HERE (named build context "lambda" = ./remediation-lambda), so the bootstrap
# never needs pip or a network at boot. kubernetes/boto3 are excluded exactly as before.
COPY --from=lambda requirements.txt /tmp/lambda-requirements.txt
RUN sha256sum < /tmp/lambda-requirements.txt | cut -d' ' -f1 > /lambda-deps.sha256 && \
    grep -viE '^(kubernetes|boto3)' /tmp/lambda-requirements.txt > /tmp/requirements-lambda.txt && \
    pip install --no-cache-dir --no-compile -r /tmp/requirements-lambda.txt -t /lambda-deps
WORKDIR /bootstrap
COPY 01-bootstrap.sh .
# a Windows checkout turns LF into CRLF and `set -o pipefail` then fails with "invalid option name"
RUN sed -i 's/\r$//' 01-bootstrap.sh && chmod +x 01-bootstrap.sh
ENTRYPOINT ["./01-bootstrap.sh"]

FROM python:3.14-slim
RUN pip install --no-cache-dir awscli==1.32.* && \
    apt-get update && apt-get install -y --no-install-recommends zip curl && \
    rm -rf /var/lib/apt/lists/*
WORKDIR /bootstrap
COPY 01-bootstrap.sh .
# a Windows checkout turns LF into CRLF and `set -o pipefail` then fails with "invalid option name"
RUN sed -i 's/\r$//' 01-bootstrap.sh && chmod +x 01-bootstrap.sh
ENTRYPOINT ["./01-bootstrap.sh"]

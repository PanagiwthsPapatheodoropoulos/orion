# ORION -- Autonomous Observability, Root-Cause Analysis & Remediation Engine

ORION ingests distributed OpenTelemetry traces, container runtime health, configuration manifests, dependency lockfiles, and browser telemetry to pinpoint root causes, locate offending call sites in your source tree, generate deterministic or AI-assisted fixes, and execute policy-gated remediation.

---

## Core Capabilities

- **Real-Time OTLP Pipeline & Service Topology**: Ingests HTTP/gRPC OpenTelemetry spans via OTel Collector into Apache Kafka (`otel.traces`), computes per-minute RED metrics (rate, error, duration histograms) in Redis, and streams live graph/incident updates over WebSockets.
- **25 Automated Finding Types**:
  - *Trace & SQL*: `N_PLUS_ONE`, `SLOW_QUERY`, `UNBOUNDED_QUERY`, `SLOW_ENDPOINT` (including balanced distributed steps), `SEQUENTIAL_CALLS`, `RETRY_STORM` (parallel vs sequential with backoff classification), `ERROR_ORIGIN`, `SILENT_EXCEPTION`, `SILENT_FAILURE`, `CONNECTION_ERROR`, `TIMEOUT`.
  - *Infrastructure & Containers*: `CRASH_LOOP`, `OOM_KILLED`, `UNHEALTHY_CONTAINER`, `LOG_ERROR` (Docker + Kubernetes pods, including previous crashed container logs), `MEMORY_PRESSURE`, `CPU_THROTTLING`, `DEPENDENCY_DOWN`.
  - *Static Config & Security*: `CONFIG_ISSUE`, `DEPENDENCY_VULNERABILITY` (OSV.dev scanner for Maven, npm, Go, Cargo, pip), and `STORAGE_SECRET` (local browser storage/cookie secret auditing).
  - *Frontend & UX*: `FRONTEND_ERROR`, `CLIENT_STORM`, `SLOW_INTERACTION`, `WEB_VITALS`.
- **Causal Root-Cause Analysis (`rca-worker`)**: Builds the service dependency graph from live telemetry, combines span origin metrics with error/anomaly statistics (deterministic ranking + IsolationForest for larger candidate sets), inspects container/pod state, archives incidents to S3 Parquet (`telemetry-lakehouse`), and supports DuckDB postmortem queries.
- **Zero-Code Onboarding ("Connect App")**: Scans local workspaces (`pom.xml`, `package.json`, `requirements.txt`, `go.mod`, Docker Compose), injects pinned OpenTelemetry Java/Node/Python/.NET agents (with SHA-256 verification for the Java agent), or proxies browser SPAs via Nginx web injection.
- **Source Localization & Safe Patching**: Maps stack frames and URL routes back to exact project files via `CallSiteFinder` and `SourceLocator`, builds deterministic SQL index migrations or redacted AI patch suggestions (Gemini / Groq / Anthropic / OpenAI-compatible) with independent review verification and rollback backups, and exports bounded full-context briefs (`Copy all for AI`).
- **Policy-Gated Remediation**: Fail-closed `RemediationAllowlist`, cooldowns, confidence thresholds, rate limits, HMAC-SHA256 signed verdicts, and a hash-chained audit ledger backing Docker/Lambda (local Floci) or Kubernetes (`remediation-handler`) execution.
- **Companion Tooling**:
  - **Chrome / Brave Companion Extension** (`tools/orion-extension/`): One-click instrumentation of localhost tabs and clipboard export of the full AI report.
  - **VS Code Extension** (`tools/vscode-orion/`): Inline diagnostics, hover summaries, go-to-code navigation, and in-editor diff previews for ORION patches.
  - **Telemetry Studio & Synthetic Demo** (`tools/demo_findings.py`): Synthetic OTLP failure scenarios for interactive testing and demos.

---

## Architecture

```
                       +-------------------------+
                       |     React 19 / Vite     |
                       |      ORION Web UI       |
                       +------------+------------+
                                    | HTTPS / WSS (Nginx)
                                    v
+-----------------------+      +-------------------------+      +-------------------------+
| Monitored Services    |----> | OpenTelemetry Collector |----> | Apache Kafka            |
| Browsers & Extensions |      +-------------------------+      +------------+------------+
+-----------+-----------+                                                    |
            |                                                                v
            | Docker Socket Proxy /                            +-------------------------+
            | Kubernetes API                                   | Ingestion Core          |
            v                                                  | (Java 21 / Boot 3.5.16) |
+-----------------------+      +-------------------------+     +------------+------------+
| Diagnostic Watchers   |----> | RCA Worker              |<-----------------+
| & Remediation Exec    |      | (Python 3.12 / FastAPI) |     | Redis / PostgreSQL 16
+-----------------------+      +------------+------------+     | SNS / SQS / DynamoDB / S3
            ^                               |                  +-------------------------+
            +------- Signed Verdicts -------+
```

### Services

| Component | Stack | Responsibilities |
| :--- | :--- | :--- |
| `ingestion-core` | Java 21, Spring Boot 3.5.16, PostgreSQL/Flyway, Redis (Lettuce/Sentinel), Kafka, AWS SDK v2 | OTLP span consumption, RED aggregation, 25 finding detectors, OSV audit, CallSite/Patch engine, Policy Gate, Auth/JWT/CSRF/OAuth2 |
| `rca-worker` | Python 3.12, FastAPI, NetworkX, scikit-learn, DuckDB, PyArrow | SQS incident analysis, Docker & K8s infra/log diagnostics, Parquet archival & postmortem API |
| `remediation-lambda` | Python 3.12, boto3, Docker SDK / Kubernetes client | Signature-verified remediation execution (`handler.py` for Floci/Docker, `handler_k8s.py` for Kubernetes pod restarts) |
| `ui` | React 19, TypeScript, Vite, Tailwind CSS v4, `@xyflow/react` | Interactive topology graph, Findings triage & patch diff viewer, Incident timelines, Telemetry Studio, Connect hub, Runtime Settings |

---

## Quick Start (Docker Compose)

### Prerequisites

- Docker & Docker Compose
- Optional for local tests: Java 21 + Maven, Node.js 22 + npm, Python 3.12

### 1. Configure Environment

```bash
cp .env.example .env
```

Update `.env` with generated random values (`openssl rand -hex 32`) for `ORION_JWT_SECRET`, `ORION_INTERNAL_SHARED_SECRET`, `POSTGRES_PASSWORD`, `REDIS_PASSWORD`, `GRAFANA_ADMIN_PASSWORD`, and `ORION_ADMIN_PASSWORD`. Set `ORION_WORKSPACE_HOST_DIR` to the parent folder of repositories you want ORION to inspect. Optionally add `GEMINI_API_KEY` or `GROQ_API_KEY` for AI patch proposals.

### 2. Launch the Stack

```bash
# Core ORION stack
docker compose up -d

# Include Prometheus & Grafana dashboards
docker compose --profile observability up -d
```

### 3. Access Endpoints (Loopback-Bound by Default)

| Service | Address | Notes |
| :--- | :--- | :--- |
| **ORION Web UI** | `http://localhost:52305` | Local dev profile enables `ORION_LOCAL_BYPASS=true`; production profile requires seeded admin or `ORION_BOOTSTRAP_TOKEN` |
| **Nginx HTTPS Gateway** | `https://localhost:52343` | Reverse proxy with strict headers & rate-limiting; disables local dev bypass (`X-Orion-Edge: 1`) |
| **Ingestion Core API** | `http://localhost:52380` | REST & WebSocket backend (`/api/...`, `/ws/...`) |
| **Web Telemetry Proxy** | `http://localhost:52360` | Instrument browser apps via `http://<service>.<port>.web.localhost:52360` |
| **OTLP Receiver (HTTP / gRPC)** | `127.0.0.1:52318` / `52317` | Collector HTTP/gRPC endpoints |
| **RCA Worker API** | `http://localhost:52301` | FastAPI diagnostics & DuckDB postmortem queries |
| **Prometheus** (`observability`) | `http://localhost:52390` | Scrapes collector, `ingestion-core`, and `rca-worker` |
| **Grafana** (`observability`) | `http://localhost:52302` | User `admin`, password `GRAFANA_ADMIN_PASSWORD` |

### 4. Generate Sample Findings

Once healthy, send synthetic multi-service failure traces covering N+1 queries, slow queries, silent exceptions, retry storms, connection errors, and frontend storage/UX spans:

```bash
python tools/demo_findings.py http://localhost:52318
```

Or open **Telemetry Studio** directly in the Web UI.

### 5. Companion Extension (Chrome / Brave)

The MV3 extension in `tools/orion-extension/` lets you toggle `orion-web.js` instrumentation on any `localhost` / `127.0.0.1` tab and copy the full AI report with one click:

1. Open `chrome://extensions` (Chrome) or `brave://extensions` (Brave) and enable **Developer mode**.
2. Click **Load unpacked** and select `tools/orion-extension/`.
3. Copy the assigned Extension ID and append `,chrome-extension://<your-extension-id>` to `ORION_UI_DEV_ORIGINS` (or `ORION_CORS_ALLOWED_ORIGINS`) in `.env`, then run `docker compose up -d ingestion-core`.
4. Note for Brave users: if Brave Shields blocks local `localhost:52318` OTLP requests from an instrumented app, lower Shields for `localhost`.

---

## Development & Verification

Use the provided `Makefile` targets (or run each module's native command):

```bash
# Backend unit tests (H2, JDK 21)
make java-test

# Frontend tests and production build
make ui-test

# Python worker & remediation tests (in isolated virtualenvs)
make py-test
```

GitHub Actions workflows in `.github/workflows/`:
- `ci.yml`: Java unit tests, Testcontainers integration tests (`Floci`, Postgres, Redis, Kafka), Helm lint + `kubeconform` validation, Docker Compose exposure guard, SDK copy parity check, OSV dependency scan (`.osv-scanner.toml`), Gitleaks secret scan, Python `pytest`, and UI build/test.
- `cd.yml`: Multi-image GHCR build & Trivy scan on `main` (deployments are gated behind repository variable `CD_DEPLOY_ENABLED == 'true'`).

---

## Security Architecture

- Loopback-only Docker port bindings by default; internal Docker networks isolate write-capable Docker admin APIs behind a method/path-filtered Nginx gate (`DELETE /containers/<id>` only).
- JWT + CSRF double-submit cookies, `tokenVersion` revocation backed by PostgreSQL + Redis (failing closed if both stores become unreachable), SSRF-hardened webhook client (`NetGuard`), and `SecretScrubber` redaction before external AI calls or report exports.
- Fail-closed remediation allowlist (`RemediationAllowlist` + Kubernetes namespace-scoped `RoleBinding`), read-only container root filesystems in Helm (`values-prod.yaml` enforces External Secrets).
- See [SECURITY.md](SECURITY.md) to report vulnerabilities privately.

---

## License

Copyright (c) 2026 Takis. All rights reserved.

This project is provided strictly for personal use, portfolio showcase, and technical evaluation. Do not claim authorship, modify for redistribution, or use commercially without explicit permission. See [LICENSE](LICENSE) for full terms.

# ORION — Autonomous Observability & Remediation Platform

ORION is an enterprise-grade autonomous observability, root-cause analysis (RCA), and self-healing platform engineered for distributed microservice architectures and containerized cloud environments.

---

## 🌟 Key Capabilities

- **Real-Time OpenTelemetry Ingestion**: Ingestion of distributed OTLP traces and metrics via OpenTelemetry Collector and Kafka pipelines.
- **Dynamic Topology & Service Graphs**: Real-time dependency mapping and route discovery stored in Redis and visualized interactively.
- **Continuous Root Cause Analysis (RCA)**: Multi-modal anomaly detection combining distributed trace graph analysis, Docker container health, and intelligent log scanning.
- **Telemetry Studio**: In-flight synthetic trace injection and route-aware simulation for testing alerting, anomaly detection, and graph topology.
- **Autonomous & Human-in-the-Loop Remediation**: Policy-gated automated or operator-approved remediation actions with audit trails.
- **Live Container Flight Recorder**: Real-time inspection of stdout/stderr logs and health status across monitored containers.

---

## 🏗️ Architecture & Services

```
                       ┌─────────────────────────┐
                       │     React 18 / Vite     │
                       │     ORION Web UI        │
                       └────────────┬────────────┘
                                    │ HTTP / WebSocket
                                    ▼
┌───────────────────────┐      ┌─────────────────────────┐      ┌─────────────────────────┐
│ Monitored Services    │────► │ OpenTelemetry Collector │────► │ Apache Kafka            │
│ & Docker Daemon       │      └─────────────────────────┘      └────────────┬────────────┘
└──────────┬────────────┘                                                    │
           │                                                                 ▼
           │                   ┌─────────────────────────┐      ┌─────────────────────────┐
           │                   │ RCA Worker              │◄────►│ Ingestion Core          │
           │                   │ (Python / FastAPI)      │      │ (Java 21 / Spring Boot) │
           │                   └────────────┬────────────┘      └────────────┬────────────┘
           │                                │                                │
           ▼                                ▼                                ▼
┌───────────────────────┐      ┌─────────────────────────┐      ┌─────────────────────────┐
│ Remediation Lambda /  │◄─────┤ SQLite Audit Ledger     │      │ Redis Topology &        │
│ Container Orchestrator│      │ & Policy Engine         │      │ Prometheus Metrics      │
└───────────────────────┘      └─────────────────────────┘      └─────────────────────────┘
```

### Core Components

1. **`ingestion-core`** (Java 21, Spring Boot 3.3, Jedis, Kafka):
   - Consumes OpenTelemetry spans from Kafka.
   - Computes golden metrics (rate, error, duration) and topology edges.
   - Evaluates SLOs and anomalies to generate root-cause findings.
   - Discovers active HTTP server routes and feeds graph topology.

2. **`rca-worker`** (Python 3.12, FastAPI, Docker SDK):
   - Diagnoses cascading failures through causal graph traversal.
   - Monitors Docker daemon events, container health checks, and container logs.
   - Formulates automated remediation plans and code patch heuristics.

3. **`remediation-lambda`** (Python 3.12, AWS SDK / Floci LocalStack):
   - Executes remediation playbooks (container restarts, scaling, circuit breaking).
   - Enforces cooling periods, confidence thresholds, and immutable ledger logging.

4. **`ui`** (React 18, TypeScript, Tailwind CSS, Lucide):
   - Dynamic service topology visualization with focus scoping.
   - Findings board with code localization and one-click remediation briefs.
   - Telemetry Studio with auto-suggested service chains and route discovery.
   - Live container log streamer and management terminal.

---

## 🚀 Quick Start

### Prerequisites

- [Docker](https://www.docker.com/) and [Docker Compose](https://docs.docker.com/compose/)
- Java 21+ & Maven 3.9+ (optional for local ingestion-core dev)
- Node.js 20+ & npm (optional for local UI dev)
- Python 3.12+ (optional for local RCA worker dev)

### Environment Setup

Copy `.env.example` to `.env` and set your secrets:

```bash
cp .env.example .env
```

### Launching the Stack

Start all services via Docker Compose:

```bash
docker compose up -d
```

### Accessing Services

| Service | Address | Default Credentials |
| :--- | :--- | :--- |
| **ORION Web UI** | `http://localhost:52305` | N/A |
| **Ingestion Core API** | `http://localhost:52380` | Configured via `.env` |
| **Prometheus** | `http://localhost:52390` | N/A |
| **Grafana** | `http://localhost:52300` | admin / (from `.env`) |

---

## 🔒 Security & Secrets Management

- All sensitive keys, passwords, database files, and local state directories (`.env`, `floci_data/`, `*.db`, certificates) are excluded from version control via `.gitignore`.
- Production credentials should be injected via environment variables or secret managers (Vault / AWS Secrets Manager).

---

## 📄 License

Apache License 2.0. See LICENSE for details.

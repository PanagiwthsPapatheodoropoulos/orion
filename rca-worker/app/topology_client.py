import math
import os
import time
import redis

FIELD_SEP = "|"
EDGE_SEP = "->"
SERVICES_ZSET = "orion:services"
EDGES_ZSET = "orion:edges"
THRESHOLDS_HASH = "orion:thresholds"
BOUNDS_KEY = "orion:config:latency-bounds"


class TopologyClient:
    def __init__(self):
        from app.diagnostic_agent import DiagnosticAgent
        self.diagnostic_agent = DiagnosticAgent()
        self.r = redis.Redis(
            host=os.getenv("REDIS_HOST", "localhost"),
            port=int(os.getenv("REDIS_PORT", "6379")),
            password=os.getenv("REDIS_PASSWORD") or None,
            decode_responses=True,
            socket_timeout=float(os.getenv("REDIS_TIMEOUT_SECONDS", "2")),
            health_check_interval=30,
        )
        self.window_buckets = int(os.getenv("RCA_WINDOW_BUCKETS", "5"))
        self.edge_ttl = int(os.getenv("ORION_TOPOLOGY_EDGE_TTL_SECONDS", "900"))
        self.min_samples = int(os.getenv("RCA_MIN_SAMPLES", "20"))
        # fallback ΜΟΝΟ όταν δεν υπάρχει ακόμα mirror στο Redis
        self.default_error_rate = float(os.getenv("RCA_DEFAULT_ERROR_RATE", "0.05"))
        self.default_p99_ms = float(os.getenv("RCA_DEFAULT_P99_MS", "1500"))

    # ── helpers ──────────────────────────────────────────────────────────
    def _buckets(self, kind: str) -> list[dict]:
        current = int(time.time() // 60)
        pipe = self.r.pipeline(transaction=False)
        for i in range(self.window_buckets):
            pipe.hgetall(f"orion:m:{current - i}:{kind}")
        return pipe.execute()

    @staticmethod
    def _aggregate(hashes: list[dict], key_fn=lambda k: k) -> dict:
        out: dict = {}
        for h in hashes:
            for field, value in h.items():
                name, _, suffix = field.rpartition(FIELD_SEP)
                if not name or not suffix:
                    continue
                agg = out.setdefault(key_fn(name), {"c": 0, "e": 0, "l": 0, "h": {}})
                v = int(value)
                if suffix in ("c", "e", "l"):
                    agg[suffix] += v
                elif suffix[0] == "h":
                    idx = int(suffix[1:])
                    agg["h"][idx] = agg["h"].get(idx, 0) + v
        return out

    def _bounds(self) -> list[int]:
        raw = self.r.get(BOUNDS_KEY)
        return [int(x) for x in raw.split(",")] if raw else []

    @staticmethod
    def _p99(hist: dict, bounds: list[int]) -> int:
        total = sum(hist.values())
        if not total or not bounds:
            return 0
        rank, cum = math.ceil(0.99 * total), 0
        for idx in sorted(hist):
            cum += hist[idx]
            if cum >= rank:
                return bounds[idx] if idx < len(bounds) else bounds[-1] + 1
        return 0

    def _thresholds(self):
        raw = self.r.hgetall(THRESHOLDS_HASH)

        def parse(v: str):
            err, p99, _window = v.split(",")
            return float(err), float(p99)

        default = parse(raw["__default__"]) if "__default__" in raw else (self.default_error_rate, self.default_p99_ms)
        return lambda name: parse(raw[name]) if name in raw else default

    # ── public API ───────────────────────────────────────────────────────
    def get_services(self) -> set:
        cutoff = (time.time() - self.edge_ttl) * 1000
        return set(self.r.zrangebyscore(SERVICES_ZSET, cutoff, "+inf"))

    def build_graph(self) -> dict:
        cutoff = (time.time() - self.edge_ttl) * 1000
        edge_ids = self.r.zrangebyscore(EDGES_ZSET, cutoff, "+inf")
        stats = self._aggregate(self._buckets("edge"))
        graph: dict = {}
        for eid in edge_ids:
            src, sep, dst = eid.partition(EDGE_SEP)
            if not sep:
                continue
            s = stats.get(eid, {"c": 0, "e": 0, "l": 0})
            graph.setdefault(src, []).append({
                "target": dst,
                "call_count": s["c"],
                "error_count": s["e"],
                "avg_latency_ms": (s["l"] / s["c"]) if s["c"] else 0.0,
            })
        return graph

    def get_service_anomalies_batched(self, service_names: list[str], min_samples: int | None = None) -> dict:
        min_n = int(min_samples or self.min_samples)   # the Gate's live value wins over the env fallback
        svc = self._aggregate(self._buckets("svc"))
        by_target = self._aggregate(self._buckets("edge"), key_fn=lambda eid: eid.partition(EDGE_SEP)[2])
        bounds = self._bounds()
        thresholds = self._thresholds()

        result = {}
        for name in service_names:
            kind, s = "svc", svc.get(name)
            if s is None:                       # DB/queue κ.λπ. χωρίς δικά του spans
                kind, s = "edge", by_target.get(name)
            s = s or {"c": 0, "e": 0, "l": 0, "h": {}}
            calls, errors = s["c"], s["e"]
            err_rate = (errors / calls) if calls else 0.0
            p99 = self._p99(s["h"], bounds)
            err_thr, p99_thr = thresholds(name)
            result[name] = {
                "calls": calls, "errors": errors, "error_rate": err_rate, "p99_ms": p99, "kind": kind,
                "is_anomalous": calls >= min_n and (err_rate > err_thr or p99 > p99_thr),
            }
        return result

    def try_lock(self, key: str, ttl_seconds: int) -> bool:
        return bool(self.r.set(key, "1", nx=True, ex=ttl_seconds))

    def unlock(self, key: str) -> None:
        self.r.delete(key)

    def ping(self) -> bool:
        try:
            return bool(self.r.ping())
        except Exception:
            return False

    def get_service_diagnostics(self, service_name: str) -> dict:
        """Delegates container inspection to the DiagnosticAgent via read-only docker-proxy."""
        return self.diagnostic_agent.inspect_service_container(service_name)

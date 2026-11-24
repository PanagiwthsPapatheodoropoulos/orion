import http from "k6/http";
import { check, sleep } from "k6";
import { Counter, Rate, Trend } from "k6/metrics";

const rejected = new Counter("orion_receiver_rejected_requests");
const successRate = new Rate("orion_trace_ingestion_success_rate");
const ingestionLatency = new Trend("orion_trace_ingestion_duration_ms");

export const options = {
  scenarios: {
    warmup: {
      executor: "constant-vus",
      vus: Number(__ENV.WARMUP_VUS || 50),
      duration: "1m",
      exec: "ingestTraces",
    },
    burst_load: {
      executor: "ramping-vus",
      startTime: "1m",
      stages: [
        { duration: "30s", target: Number(__ENV.PEAK_VUS || 300) },
        { duration: "2m", target: Number(__ENV.PEAK_VUS || 300) },
        { duration: "30s", target: Number(__ENV.WARMUP_VUS || 50) },
      ],
      exec: "ingestTraces",
    },
  },
  thresholds: {
    http_req_duration: ["p(95)<350"],
    orion_trace_ingestion_success_rate: ["rate>0.98"],
  },
};

function generateOtlpPayload() {
  const service = __ENV.SERVICE_NAME || "order-checkout-service";
  const peer = __ENV.PEER_SERVICE || "payment-gateway-service";
  const errorRate = parseFloat(__ENV.ERROR_RATE || "0.05");
  const isError = Math.random() < errorRate;
  const hex = (n) =>
    Array.from({ length: n }, () =>
      Math.floor(Math.random() * 16).toString(16),
    ).join("");
  // exact decimal strings: milliseconds + "000000", never a float multiplication (1.7e18 > MAX_SAFE_INTEGER)
  const nowMs = Date.now();
  const nanos = (ms) => `${ms}000000`;
  const traceId = hex(32);
  const status = { code: isError ? 2 : 1 };
  const base = {
    traceId,
    startTimeUnixNano: nanos(nowMs - 50),
    endTimeUnixNano: nanos(nowMs),
    status,
  };

  return JSON.stringify({
    resourceSpans: [
      {
        resource: {
          attributes: [
            { key: "service.name", value: { stringValue: service } },
          ],
        },
        scopeSpans: [
          {
            spans: [
              {
                ...base,
                spanId: hex(16),
                name: "POST /checkout",
                kind: 2,
                attributes: [],
              },
              {
                ...base,
                spanId: hex(16),
                name: "HTTP POST",
                kind: 3,
                attributes: [
                  { key: "peer.service", value: { stringValue: peer } },
                ],
              },
            ],
          },
        ],
      },
    ],
  });
}

export function ingestTraces() {
  const url = __ENV.OTEL_RECEIVER_URL || "http://localhost:52318/v1/traces";
  const params = {
    headers: { "Content-Type": "application/json" },
    timeout: "5s",
  };

  const res = http.post(url, generateOtlpPayload(), params);
  ingestionLatency.add(res.timings.duration);

  const isSuccess = check(res, {
    "status is 200 or 202": (r) => r.status === 200 || r.status === 202,
    "not 503 Overloaded": (r) => r.status !== 503,
  });
  successRate.add(isSuccess);

  if (res.status === 429 || res.status === 503) rejected.add(1);
  sleep(0.05);
}

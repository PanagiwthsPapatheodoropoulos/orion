#!/usr/bin/env python3
"""Sends synthetic OTLP/JSON traces that trigger every trace detector.
Usage: python tools/demo_findings.py [http://localhost:52318]"""
import json
import random
import sys
import time
import urllib.request

URL = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:52318").rstrip("/") + "/v1/traces"


def hexid(n):
    return "".join(random.choice("0123456789abcdef") for _ in range(n))


def attr(k, v):
    return {"key": k, "value": {"intValue": str(v)} if isinstance(v, int) else {"stringValue": str(v)}}


class Trace:
    def __init__(self, service, language="java"):
        self.id, self.service, self.language = hexid(32), service, language
        self.spans, self.t0 = [], time.time_ns()

    def span(self, name, kind, start_ms, dur_ms, parent=None, attrs=None, error=False, exception=None):
        sid, events = hexid(16), []
        if exception:
            events.append({"name": "exception", "timeUnixNano": str(self.t0 + int(start_ms * 1e6)),
                           "attributes": [attr("exception.type", exception[0]), attr("exception.message", exception[1]),
                                          attr("exception.stacktrace", exception[2])]})
        self.spans.append({
            "traceId": self.id, "spanId": sid, "parentSpanId": parent or "", "name": name, "kind": kind,
            "startTimeUnixNano": str(self.t0 + int(start_ms * 1e6)),
            "endTimeUnixNano": str(self.t0 + int((start_ms + dur_ms) * 1e6)),
            "attributes": [attr(k, v) for k, v in (attrs or {}).items()],
            "status": {"code": 2 if error else 0}, "events": events})
        return sid

    def send(self):
        body = {"resourceSpans": [{"resource": {"attributes": [attr("service.name", self.service),
                                                                attr("telemetry.sdk.language", self.language)]},
                                   "scopeSpans": [{"spans": self.spans}]}]}
        req = urllib.request.Request(URL, json.dumps(body).encode(), {"Content-Type": "application/json"})
        urllib.request.urlopen(req, timeout=5).read()


def db(t, parent, start, dur, sql, error=False):
    return t.span("db.query", 3, start, dur, parent, error=error,
                  attrs={"db.system": "postgresql", "db.name": "shop", "db.statement": sql})


def n_plus_one():
    t = Trace("shop-api")
    root = t.span("GET /orders", 2, 0, 700, attrs={"http.method": "GET", "http.route": "/orders", "http.status_code": 200})
    for i in range(12):
        db(t, root, 20 + i * 50, 40, f"SELECT * FROM order_items WHERE order_id = {100 + i}")
    return t


def slow_query():
    t = Trace("shop-api")
    root = t.span("GET /reports", 2, 0, 1500, attrs={"http.method": "GET", "http.route": "/reports", "http.status_code": 200})
    db(t, root, 50, 1300, f"SELECT * FROM orders WHERE customer_id = {random.randint(1, 999)} AND status = 'NEW'")
    return t


def silent_exception():
    t = Trace("shop-api")
    stack = ("java.lang.NullPointerException: price is null\n"
             "\tat com.shop.OrderService.load(OrderService.java:42)\n"
             "\tat com.shop.OrderController.get(OrderController.java:17)\n"
             "\tat org.springframework.web.method.support.InvocableHandlerMethod.invoke(InvocableHandlerMethod.java:205)")
    t.span("GET /orders/{id}", 2, 0, 80, attrs={"http.method": "GET", "http.route": "/orders/{id}", "http.status_code": 200},
           exception=("java.lang.NullPointerException", "price is null for user jane@example.com", stack))
    return t


def sequential_calls():
    t = Trace("shop-api")
    root = t.span("GET /dashboard", 2, 0, 900, attrs={"http.method": "GET", "http.route": "/dashboard", "http.status_code": 200})
    for i, peer in enumerate(["inventory", "pricing", "reviews"]):
        t.span(f"GET {peer}", 3, 20 + i * 290, 280, root,
               attrs={"http.method": "GET", "http.url": f"http://{peer}:8080/api/{peer}/{random.randint(1, 99)}", "peer.service": peer})
    return t


def retry_storm():
    t = Trace("shop-api")
    root = t.span("POST /pay", 2, 0, 400, error=True, attrs={"http.method": "POST", "http.route": "/pay", "http.status_code": 502})
    for i in range(4):
        t.span("POST payments", 3, 10 + i * 50, 40, root, error=True,
               attrs={"http.method": "POST", "http.url": "http://payments:8080/charge", "peer.service": "payments"},
               exception=("java.net.ConnectException", "Connection refused", ""))
    return t


def silent_failure():
    t = Trace("shop-api")
    root = t.span("POST /orders", 2, 0, 120, attrs={"http.method": "POST", "http.route": "/orders", "http.status_code": 201})
    db(t, root, 30, 60, "INSERT INTO audit_log (user_id, action) VALUES (1, 'ORDER')", error=True)
    return t


SCENARIOS = [n_plus_one, slow_query, silent_exception, sequential_calls, retry_storm, silent_failure]

if __name__ == "__main__":
    for make in SCENARIOS:
        for _ in range(6):
            make().send()
        print("sent:", make.__name__)
    print("Done. Findings appear ~10-20 s later (quiet period 8 s + flush 10 s).")

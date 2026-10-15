from unittest.mock import MagicMock
from app.rca_engine import RcaEngine


def test_rca_identifies_root_cause():
    mock_client = MagicMock()
    mock_client.build_graph.return_value = {
        "api-gateway": [{"target": "checkout-service", "call_count": 100, "error_count": 5}],
        "checkout-service": [{"target": "payment-service", "call_count": 90, "error_count": 80}]
    }
    # checkout: χαμηλό error rate (απλά επηρεασμένο downstream), payment: πολύ υψηλό (πραγματική πηγή)
    mock_client.get_service_anomalies_batched.return_value = {
        "api-gateway": {"is_anomalous": False, "calls": 100, "error_rate": 0.02},
        "checkout-service": {"is_anomalous": True, "calls": 100, "error_rate": 0.08},
        "payment-service": {"is_anomalous": True, "calls": 90, "error_rate": 0.89}
    }
    mock_client.get_service_diagnostics.return_value = {
        "diagnosis": "CRASH_LOOP",
        "oom_killed": False,
        "container_id": "payment-service",
        "status": "restarting",
        "restart_count": 3
    }

    engine = RcaEngine(mock_client)
    verdict = engine.analyze("checkout-service")

    assert verdict["root_cause_service"] == "payment-service"
    assert verdict["confidence"] >= 0.5 + 0.35 * 0.89
    assert "payment-service" in verdict["impacted_services"]
    assert verdict["recommended_action"]["action"] == "RESTART_CONTAINER"


def test_rca_falls_back_to_trigger_when_no_anomalous_descendants():
    mock_client = MagicMock()
    mock_client.build_graph.return_value = {}
    mock_client.get_service_anomalies_batched.return_value = {
        "lonely-service": {"is_anomalous": False, "calls": 50, "error_rate": 0.01}
    }

    verdict = RcaEngine(mock_client).analyze("lonely-service")

    assert verdict["root_cause_service"] == "lonely-service"
    assert verdict["status"] == "OPEN"


def test_rca_does_not_recommend_restart_for_edge_only_node():
    mock_client = MagicMock()
    mock_client.build_graph.return_value = {
        "orders-api": [{"target": "postgresql:orders_db", "call_count": 100, "error_count": 60}]
    }
    mock_client.get_service_anomalies_batched.return_value = {
        "orders-api": {"is_anomalous": True, "calls": 100, "error_rate": 0.2, "kind": "svc"},
        "postgresql:orders_db": {"is_anomalous": True, "calls": 100, "error_rate": 0.6, "kind": "edge"},
    }

    verdict = RcaEngine(mock_client).analyze("orders-api")

    assert verdict["root_cause_service"] == "postgresql:orders_db"
    assert verdict["recommended_action"]["action"] == "NO_ACTION"


def test_rca_recommends_memory_increase_on_oom_killed():
    mock_client = MagicMock()
    mock_client.build_graph.return_value = {
        "gateway": [{"target": "payment-service", "call_count": 100, "error_count": 80}]
    }
    mock_client.get_service_anomalies_batched.return_value = {
        "gateway": {"is_anomalous": False, "calls": 100, "error_rate": 0.05},
        "payment-service": {"is_anomalous": True, "calls": 100, "error_rate": 0.8}
    }
    mock_client.get_service_diagnostics.return_value = {
        "diagnosis": "OOM_KILLED",
        "oom_killed": True,
        "container_id": "c-payment-99",
        "current_memory_limit_mb": 512,
        "exit_code": 137
    }

    engine = RcaEngine(mock_client)
    verdict = engine.analyze("gateway")

    assert verdict["root_cause_service"] == "payment-service"
    action = verdict["recommended_action"]
    assert action["action"] == "INCREASE_MEMORY_LIMIT"
    assert action["parameters"]["new_limit_mb"] == 614
    assert action["parameters"]["container_id"] == "c-payment-99"

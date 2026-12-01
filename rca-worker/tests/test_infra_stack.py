from app.infra_detector import InfraDetector


def _c(project, service, state, status):
    return {"Id": service, "State": state, "Status": status,
            "Labels": {"com.docker.compose.project": project, "com.docker.compose.service": service}}


def test_whole_stack_down_with_255_is_one_stop_event_not_crashes():
    cs = [_c("sample-app", f"s{i}", "exited", "Exited (255) 3 minutes ago") for i in range(12)]
    assert InfraDetector._stopped_stacks(cs) == {"sample-app"}


def test_one_crashed_container_next_to_a_running_one_is_still_a_crash():
    cs = [_c("sample-app", "a", "running", "Up 2 hours"), _c("sample-app", "b", "exited", "Exited (255) 1 minute ago")]
    assert InfraDetector._stopped_stacks(cs) == set()


def test_single_container_project_is_never_inferred_as_stack_stop():
    assert InfraDetector._stopped_stacks([_c("p", "a", "exited", "Exited (255) 1 minute ago")]) == set()

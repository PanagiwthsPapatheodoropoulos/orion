from types import SimpleNamespace as NS

from app import k8s_common


def _pod(containers=(), inits=()):
    def mk(name, mem):
        return NS(name=name, resources=NS(limits={"memory": mem} if mem else None))
    return NS(spec=NS(containers=[mk(*c) for c in containers], init_containers=[mk(*c) for c in inits]))


def test_memory_limit_covers_init_containers_and_zero_means_unset():
    pod = _pod(containers=[("app", "512Mi"), ("side", None)], inits=[("migrate", "1Gi")])
    assert k8s_common._mem_limit_mb(pod, "app") == 512
    assert k8s_common._mem_limit_mb(pod, "migrate") == 1024
    assert k8s_common._mem_limit_mb(pod, "side") == 0

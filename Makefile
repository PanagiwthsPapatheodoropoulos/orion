.PHONY: py-test ui-test java-test
py-test:
	python -m venv .venv-rca && .venv-rca/bin/pip install -q -r rca-worker/requirements-dev.txt && cd rca-worker && ../.venv-rca/bin/python -m pytest tests/
	python -m venv .venv-lambda && .venv-lambda/bin/pip install -q -r remediation-lambda/requirements-dev.txt && cd remediation-lambda && ../.venv-lambda/bin/python -m pytest tests/
ui-test:
	cd ui && npm ci && npm run test && npm run build
java-test:
	cd ingestion-core && mvn -B test -Dtest='!*IntegrationTest' -Dspring.profiles.active=test

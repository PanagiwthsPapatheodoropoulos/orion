FROM python:3.15-slim
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 PIP_NO_CACHE_DIR=1 PIP_DISABLE_PIP_VERSION_CHECK=1
RUN useradd --create-home --uid 10001 orion
WORKDIR /app
COPY requirements.txt .
RUN pip install -r requirements.txt
USER 10001
# DuckDB extension before the code layer: code edits no longer re-download it (no network at runtime)
RUN python -c "import duckdb; duckdb.connect().execute('INSTALL httpfs')"
COPY --chown=10001:10001 app ./app
EXPOSE 8000
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000"]

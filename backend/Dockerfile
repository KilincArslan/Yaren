FROM ghcr.io/astral-sh/uv:0.13.12 AS uv

FROM python:3.12-slim-bookworm AS dependencies
COPY --from=uv /uv /usr/local/bin/uv
WORKDIR /app
COPY pyproject.toml uv.lock ./
RUN uv sync --locked --no-dev --no-install-project --no-cache

FROM python:3.12-slim-bookworm
WORKDIR /app
ENV PATH="/app/.venv/bin:$PATH" PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
COPY --from=dependencies /app/.venv /app/.venv
COPY agentic_gateway/ ./agentic_gateway/
USER 65532:65532
EXPOSE 8000
HEALTHCHECK --interval=30s --timeout=4s --start-period=5s --retries=3 CMD ["python", "-c", "from urllib.request import urlopen; urlopen('http://127.0.0.1:8000/health', timeout=2).close()"]
CMD ["uvicorn", "agentic_gateway.main:app", "--host", "0.0.0.0", "--port", "8000", "--no-access-log"]

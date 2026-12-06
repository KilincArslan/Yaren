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
COPY worker.py google_io.py __main__.py /app/routine_notifications/
RUN mkdir -p /var/lib/yaren-notifications && chown 65532:65532 /var/lib/yaren-notifications
USER 65532:65532
CMD ["python", "-m", "routine_notifications"]

### Stage 1: Dependencies
FROM ghcr.io/astral-sh/uv:0.13.13-python3.11-trixie-slim@sha256:5c2b00914b14a8040e388dba53795b0d255047cb88feeef2d91d41504af2dc02 AS deps

ENV PATH="/opt/venv/bin:${PATH}" \
    UV_PYTHON_DOWNLOADS=0 \
    UV_PROJECT_ENVIRONMENT=/opt/venv \
    UV_NO_CACHE=1

WORKDIR /api

# Just dependencies
COPY pyproject.toml uv.lock /api/
RUN uv sync --locked --no-install-project --no-editable --no-group test

# Rest of the app
COPY . /api/
# Sync the project
RUN uv sync --locked --no-editable --no-group test

# Clean up
RUN find /opt/venv -name "__pycache__" -type d -exec rm -rf {} + && \
    find /opt/venv -name "*.pyc" -delete && \
    find /opt/venv -name "*.pyo" -delete

### Stage 2: Final runtime
FROM python:3.11.18-slim-trixie@sha256:460ebf263e489b10d56154d7e3f4380623a3dbbb28c1c71d49a0a9766864801d

RUN apt-get update && \
    apt-get install -y --no-install-recommends \
    tini \
    && rm -rf /var/lib/apt/lists/*

RUN useradd -m --home /home/web --shell /bin/sh --uid 1000 web

WORKDIR /api
COPY --from=deps --chown=1000:1000 /opt/venv /opt/venv
COPY --from=deps --chown=1000:1000 /api /api
COPY --chown=1000:1000 docker-entrypoint.sh /
RUN chmod +x /docker-entrypoint.sh

ARG GUNICORN_LOG_LEVEL
ARG CEDARLING_BOOTSTRAP_CONFIG_FILE
ARG SIDECAR_DEBUG_RESPONSE
ARG SIDECAR_EVALUATION_MODE
ARG APP_MODE

ENV PATH="/opt/venv/bin:$PATH" \
    FLASK_APP=main.core:app \
    GUNICORN_LOG_LEVEL=${GUNICORN_LOG_LEVEL:-debug} \
    CEDARLING_BOOTSTRAP_CONFIG_FILE=${CEDARLING_BOOTSTRAP_CONFIG_FILE:-None} \
    SIDECAR_DEBUG_RESPONSE=${SIDECAR_DEBUG_RESPONSE:-False} \
    SIDECAR_EVALUATION_MODE=${SIDECAR_EVALUATION_MODE:-MULTI_ISSUER} \
    HOME=/home/web \
    APP_MODE=${APP_MODE:-production}

EXPOSE 5000
LABEL org.opencontainers.image.url="ghcr.io/janssenproject/jans/cedarling-flask-sidecar" \
    org.opencontainers.image.authors="Janssen Project <support@jans.io>" \
    org.opencontainers.image.vendor="Janssen Project" \
    org.opencontainers.image.version="0.0.0-nightly" \
    org.opencontainers.image.title="AuthZen Flask API" \
    org.opencontainers.image.description="Flask API that implements the [AuthZen](https://openid.github.io/authzen/) specification with the [cedarling](../) python binding."

# Running as non-root user:
USER 1000

ENTRYPOINT ["/usr/bin/tini", "-e", "143", "-g", "--"]

CMD ["/docker-entrypoint.sh"]

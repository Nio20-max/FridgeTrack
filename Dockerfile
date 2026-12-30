# syntax=docker/dockerfile:1
FROM python:3.14-slim

# Optional Instagram Reel / yt-dlp recipe extraction (off by default).
# Build with: docker compose build --build-arg INSTALL_YT_DLP=1
ARG INSTALL_YT_DLP=0

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    FRIDGETRACK_WEB_DIR=/app/web \
    FRIDGETRACK_DATA_DIR=/data \
    FRIDGETRACK_DB_PATH=/data/fridgetrack.db

WORKDIR /app

# System curl is used by the container HEALTHCHECK.
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

COPY backend/requirements.txt /app/backend/requirements.txt
RUN pip install --no-cache-dir -r /app/backend/requirements.txt \
    && if [ "$INSTALL_YT_DLP" = "1" ]; then pip install --no-cache-dir yt-dlp; fi

COPY backend/ /app/backend/
COPY web/ /app/web/

# Non-root runtime user; /data is a named volume owned by this UID.
RUN groupadd --gid 10001 fridgetrack \
    && useradd --uid 10001 --gid fridgetrack --create-home --home-dir /app fridgetrack \
    && mkdir -p /data \
    && chown -R fridgetrack:fridgetrack /app /data

USER fridgetrack

# WARNING: The CMD binds 0.0.0.0 and FRIDGETRACK_AUTH_MODE defaults to off
# (no login, no Bearer token). That combination is ONLY safe on a trusted LAN,
# a WireGuard/VPN overlay, or behind an authenticating TLS reverse proxy.
# Never publish port 8790 directly to the public internet with auth off.
# For public exposure use FRIDGETRACK_AUTH_MODE=accounts (with an exact HTTPS
# FRIDGETRACK_AUTH_ORIGIN) or FRIDGETRACK_AUTH_MODE=token + FRIDGETRACK_API_TOKEN.
EXPOSE 8790
VOLUME ["/data"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8790/api/health || exit 1

CMD ["uvicorn", "app:app", "--app-dir", "/app/backend", "--host", "0.0.0.0", "--port", "8790"]

# Stage 1: Build static Web frontend
FROM node:22-alpine AS frontend-builder
WORKDIR /build/frontend
COPY frontend/package.json frontend/package-lock.json* ./
RUN npm ci --no-audit --no-fund || npm install --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

# Stage 2: Python 3.12 runtime hosting FastAPI + background workers + built static Web UI
FROM python:3.12-slim AS runtime

ARG INSTALL_OCR=1
ARG INSTALL_ONNX=0

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    MALLOC_ARENA_MAX=2 \
    INDEX_RECORD_DATA_DIR=/data \
    TZ=Asia/Shanghai

WORKDIR /app

# Runtime libs for Pillow (WebP/JPEG/PNG), optional RapidOCR OpenCV/ONNX, and gosu privilege drop
RUN apt-get update && apt-get install -y --no-install-recommends \
    libjpeg62-turbo \
    libwebp7 \
    libgomp1 \
    libglib2.0-0 \
    libgl1 \
    libxcb1 \
    curl \
    gosu \
    && gosu nobody true \
    && rm -rf /var/lib/apt/lists/*

COPY backend/requirements.txt backend/requirements-optional.txt /app/
ARG PIP_INDEX_URL=""
RUN pip_extra=""; if [ -n "$PIP_INDEX_URL" ]; then pip_extra="-i $PIP_INDEX_URL"; fi \
    && pip install --no-cache-dir $pip_extra -r /app/requirements.txt \
    && if [ "$INSTALL_OCR" = "1" ]; then pip install --no-cache-dir $pip_extra rapidocr-onnxruntime; fi \
    && if [ "$INSTALL_ONNX" = "1" ]; then pip install --no-cache-dir $pip_extra fastembed; fi

RUN groupadd -g 1000 appuser \
    && useradd -m -u 1000 -g 1000 -s /bin/sh appuser \
    && mkdir -p /data \
    && chown 1000:1000 /app /data

COPY --chown=1000:1000 --chmod=a+rX backend/app /app/app
COPY --from=frontend-builder --chown=1000:1000 --chmod=a+rX /build/backend/app/static /app/app/static
COPY docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh

RUN sed -i '1s/^\xef\xbb\xbf//; s/\r$//' /usr/local/bin/docker-entrypoint.sh \
    && chmod 0755 /usr/local/bin/docker-entrypoint.sh

VOLUME ["/data"]
EXPOSE 8787

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8787/healthz || exit 1

# Starts as root to fix bind-mounted /data permissions on NAS hosts (e.g. fnOS),
# then drops privileges to PUID:PGID (default 1000:1000) via gosu before exec'ing uvicorn.
ENTRYPOINT ["/usr/local/bin/docker-entrypoint.sh"]
CMD ["uvicorn", "app.main:app_factory", "--factory", "--host", "0.0.0.0", "--port", "8787", "--proxy-headers", "--forwarded-allow-ips", "127.0.0.1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16"]

# syntax=docker/dockerfile:1
ARG GO_IMAGE=golang:1.27.5-bookworm@sha256:d545147393d9f53226bb60624f0f53a6173493c9d3eb456ec800e15b9152036e
ARG NODE_IMAGE=node:22-bookworm-slim@sha256:bb1bfa8eeb0ecbb463fc52f1b689d147b73f53cc57ab6cf0d22eb27504e27070

FROM --platform=$BUILDPLATFORM ${GO_IMAGE} AS service
WORKDIR /src
COPY backend-go/go.mod backend-go/go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY backend-go/*.go backend-go/*.sql backend-go/*.json ./
ARG TARGETOS
ARG TARGETARCH
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH go build -trimpath -ldflags="-s -w" -o /out/wildstring-go .

FROM --platform=$BUILDPLATFORM ${NODE_IMAGE} AS web
WORKDIR /web
COPY frontend/web/package.json frontend/web/package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci
COPY frontend/web/ ./
ARG WILDSTRING_BUILD_NUMBER
ARG WILDSTRING_COMMIT_SHA
ARG WILDSTRING_COMMIT_TIME
ARG WILDSTRING_DIRTY
RUN node -e 'const e = process.env; console.log(JSON.stringify({ \
    build_number: Number(e.WILDSTRING_BUILD_NUMBER) || null, \
    commit_sha: e.WILDSTRING_COMMIT_SHA || null, commit_time: e.WILDSTRING_COMMIT_TIME || null, \
    dirty: e.WILDSTRING_DIRTY === "true" }))' > build-info.json \
    && npm run build

FROM debian:bookworm-slim@sha256:8fc23199a66929a35c183c2592c022cd5a99f07fd512fc0e1b9cee4b7329fe2c AS runtime
ENV WILDSTRING_ENVIRONMENT=production \
    WILDSTRING_GO_ADDR=0.0.0.0:8000 \
    WILDSTRING_DATA_DIR=/data \
    WILDSTRING_GO_MEDIA_DIR=/data/media \
    WILDSTRING_WEB_DIR=/app/web
WORKDIR /app
RUN apt-get update --error-on=any \
    && apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 wildstring \
    && useradd --uid 10001 --gid wildstring --no-create-home wildstring \
    && install -d -m 0700 -o wildstring -g wildstring /data /data/media /data/tmp
RUN apt-get update --error-on=any \
    && apt-get install -y --no-install-recommends ffmpeg libchromaprint-tools poppler-utils \
    && rm -rf /var/lib/apt/lists/*
COPY --link --from=service /out/wildstring-go /usr/local/bin/wildstring-go
COPY --link --from=web /web/dist /app/web
ARG WILDSTRING_APP_VERSION
ARG WILDSTRING_BUILD_NUMBER
ARG WILDSTRING_COMMIT_SHA
ARG WILDSTRING_COMMIT_TIME
ARG WILDSTRING_DIRTY
ENV WILDSTRING_APP_VERSION=$WILDSTRING_APP_VERSION \
    WILDSTRING_BUILD_NUMBER=$WILDSTRING_BUILD_NUMBER \
    WILDSTRING_COMMIT_SHA=$WILDSTRING_COMMIT_SHA \
    WILDSTRING_COMMIT_TIME=$WILDSTRING_COMMIT_TIME \
    WILDSTRING_DIRTY=$WILDSTRING_DIRTY
USER 10001:10001
EXPOSE 8000
HEALTHCHECK --interval=10s --timeout=6s --start-period=10s --retries=3 \
    CMD ["/usr/local/bin/wildstring-go", "healthcheck", "--url", "http://127.0.0.1:8000/health/ready"]
ENTRYPOINT ["wildstring-go"]

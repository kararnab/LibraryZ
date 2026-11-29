# syntax=docker/dockerfile:1

# --- build stage: static binary, no CGO (pgx + glebarez are pure Go) ---
# Runs on the builder's own platform and cross-compiles to the target, so
# `docker buildx build --platform linux/arm64` (Oracle Ampere, Graviton…)
# from an x86 machine compiles natively instead of under QEMU. TARGETOS /
# TARGETARCH are set by BuildKit; a plain `docker build` targets the host.
FROM --platform=$BUILDPLATFORM golang:1.27.4-alpine AS build
ARG TARGETOS=linux
ARG TARGETARCH
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH \
    go build -trimpath -o /out/libraryz ./cmd/libraryz

# --- runtime stage ---
FROM alpine:3.20
# Non-root user; pre-create the storage dir so the named volume inherits its
# ownership (the app's NewLocal also MkdirAll's it, but the volume mount needs
# to be writable by uid 10001).
RUN adduser -D -u 10001 app && mkdir -p /data/blobs && chown -R app:app /data
COPY --from=build /out/libraryz /usr/local/bin/libraryz
USER app
EXPOSE 8080
ENV LIBRARYZ_LISTEN_ADDR=":8080" \
    LIBRARYZ_STORAGE_DIR="/data/blobs"
ENTRYPOINT ["/usr/local/bin/libraryz"]

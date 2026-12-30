# Relay server image: the musl standalone binary on alpine. NOT scratch:
# although `bun build --target=bun-linux-x64-musl` binaries are commonly
# assumed static, Bun's musl builds are dynamically linked against the
# musl loader (/lib/ld-musl-x86_64.so.1) -- verified in M6 Task 1: on
# FROM scratch the container dies instantly with
# "exec /relay: no such file or directory". Alpine ships that loader
# (plus libstdc++.so.6, the binary's other dynamic dependency --
# also verified the hard way in M6 Task 1).
#
# Build context must contain the binary under the exact name below (CI /
# operator copies dist/relay-server-bun-linux-x64-musl to
# ./relay-server-linux-x64-musl at the context root):
#
#   cp dist/relay-server-bun-linux-x64-musl relay-server-linux-x64-musl
#   docker build -f deploy/Dockerfile -t relay-server .
#   docker run -d --name relay -p 8080:8080 \
#     -v relay-data:/data -e RELAY_ADMIN_PASSWORD=... relay-server
#
# /data is pre-created owned by uid 10001 in the image, so a fresh named
# volume inherits that ownership and the non-root process can write its
# SQLite DB (RELAY_DB=/data/data.db) on first boot.
FROM alpine:3.20

RUN addgroup -S relay \
 && adduser -S -G relay -u 10001 relay \
 && mkdir -p /data \
 && chown relay:relay /data \
 && apk add --no-cache ca-certificates libstdc++

COPY relay-server-linux-x64-musl /relay

USER 10001

ENV RELAY_DB=/data/data.db \
    HOST=0.0.0.0 \
    RELAY_HOST=0.0.0.0 \
    PORT=8080

EXPOSE 8080
VOLUME /data

# Busybox wget ships with alpine, so a real probe is possible here
# (unlike scratch). /healthz is unauthenticated by design.
HEALTHCHECK --interval=15s --timeout=3s --start-period=5s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:8080/healthz || exit 1

ENTRYPOINT ["/relay"]

FROM --platform=$BUILDPLATFORM caddy:2.11.9-builder-alpine AS builder
ARG TARGETARCH
RUN --mount=type=cache,target=/go/pkg/mod \
    --mount=type=cache,target=/root/.cache/go-build \
    CGO_ENABLED=0 GOOS=linux GOARCH="$TARGETARCH" xcaddy build v2.11.9 \
    --with github.com/caddyserver/forwardproxy=github.com/klzgrad/forwardproxy@v0.0.0-20261022172731-e747854e7874
# Copy without the builder's file capabilities so cap_drop: ALL can exec it.
RUN cp /usr/bin/caddy /tmp/caddy

FROM alpine:3.25.1
ENV XDG_DATA_HOME=/data XDG_CONFIG_HOME=/config
RUN mkdir -p /data /config && chown 10001:10001 /data /config
COPY --from=builder /tmp/caddy /usr/bin/caddy
COPY Caddyfile /etc/caddy/Caddyfile
COPY --chmod=755 entrypoint.sh /usr/local/bin/entrypoint
COPY site/ /srv/
USER 10001:10001
EXPOSE 80 443 443/udp
VOLUME ["/data"]
ENTRYPOINT ["/usr/local/bin/entrypoint"]
HEALTHCHECK --interval=30s --timeout=5s --start-period=5s --retries=3 \
    CMD ["nc", "-z", "-w", "3", "127.0.0.1", "443"]

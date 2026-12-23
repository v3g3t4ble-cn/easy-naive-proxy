#!/bin/sh
# Smoke test a previously built image. Publish only a random loopback port.
set -eu
image=${1:-easy-naive-server:local}
tmp=$(mktemp -d)
container=
cleanup() {
    if [ -n "$container" ]; then
        docker rm -fv "$container" >/dev/null
    fi
    rm -rf "$tmp"
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

# Generate ephemeral test credentials. No public DNS or ACME is required.
NAIVE_PASSWORD=$(openssl rand -hex 24)
export NAIVE_PASSWORD
container=$(docker run -d --pull=never --cap-drop ALL --security-opt no-new-privileges:true \
    --sysctl net.ipv4.ip_unprivileged_port_start=0 -p 127.0.0.1::443 \
    -e NAIVE_DOMAIN=localhost -e NAIVE_USER=tester -e NAIVE_PASSWORD "$image")
port=$(docker port "$container" 443/tcp)
url="https://localhost:${port##*:}"

for i in 1 2 3 4 5 6 7 8 9 10; do
    if docker exec "$container" cat /data/caddy/pki/authorities/local/root.crt > "$tmp/ca.crt" 2>/dev/null &&
        curl -q -fs --noproxy '*' --cacert "$tmp/ca.crt" --max-time 3 "$url/" > "$tmp/home"; then
        break
    fi
    sleep 1
done
grep -q '山外' "$tmp/home"
for path in style.css journal.js mark.svg images/ridge.jpg images/forest.jpg images/shore.jpg; do
    curl -q -fsS --noproxy '*' --cacert "$tmp/ca.crt" --max-time 5 "$url/$path" -o /dev/null
done
for path in .env Caddyfile entrypoint.sh; do
    code=$(curl -q -sS --noproxy '*' --cacert "$tmp/ca.crt" --max-time 5 \
        "$url/$path" -o /dev/null -w '%{response_code}')
    [ "$code" = 404 ] || { echo "Unexpected HTTP $code for /$path" >&2; exit 1; }
done

check_rejected() {
    # Only address the test container itself. A 200 CONNECT is never acceptable
    # with missing or invalid credentials, even if the target ACL later refuses.
    code=$(curl -q -s --noproxy '' --proxy-cacert "$tmp/ca.crt" --max-time 5 \
        --proxy "$url" --proxytunnel "$@" http://127.0.0.1/ \
        -o /dev/null -w '%{http_connect}' || true)
    [ "$code" = 404 ] || { echo "Unexpected CONNECT response: $code" >&2; exit 1; }
}
check_rejected
check_rejected --proxy-user tester:wrong
echo 'PASS: HTTPS, static site, private files and unauthenticated CONNECT'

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
EXTRA_PASSWORD=$(openssl rand -hex 24)
NAIVE_EXTRA_USERS="phone:$EXTRA_PASSWORD"
NAIVE_PANEL_PASSWORD=$(openssl rand -hex 24)
export NAIVE_PASSWORD NAIVE_EXTRA_USERS NAIVE_PANEL_PASSWORD
container=$(docker run -d --pull=never --cap-drop ALL --security-opt no-new-privileges:true \
    --sysctl net.ipv4.ip_unprivileged_port_start=0 -p 127.0.0.1::443 \
    -e NAIVE_DOMAIN=localhost -e NAIVE_USER=tester -e NAIVE_PASSWORD -e NAIVE_EXTRA_USERS \
    -e NAIVE_PANEL_PASSWORD -e NAIVE_PANEL_ALLOW=0.0.0.0/0 "$image")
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

check_connect() {
    # Only address the test container itself. The server answers 200 to valid
    # credentials before the target ACL refuses the loopback destination.
    expected=$1
    shift
    code=$(curl -q -s --noproxy '' --proxy-cacert "$tmp/ca.crt" --max-time 5 \
        --proxy "$url" --proxytunnel "$@" http://127.0.0.1/ \
        -o /dev/null -w '%{http_connect}' || true)
    [ "$code" = "$expected" ] || { echo "Unexpected CONNECT response: $code" >&2; exit 1; }
}
check_connect 404
check_connect 404 --proxy-user tester:wrong
check_connect 404 --proxy-user "tester:$EXTRA_PASSWORD"
check_connect 200 --proxy-user "tester:$NAIVE_PASSWORD"
check_connect 200 --proxy-user "phone:$EXTRA_PASSWORD"

# Manage an account through the panel. Restrict it to an unrelated address.
panel() {
    method=$1
    path=$2
    shift 2
    curl -q -sS --noproxy '*' --cacert "$tmp/ca.crt" --max-time 5 -X "$method" \
        -H "Authorization: Bearer $NAIVE_PANEL_PASSWORD" "$@" "$url/panel/$path"
}
panel GET '' | grep -q app.js
code=$(curl -q -sS --noproxy '*' --cacert "$tmp/ca.crt" --max-time 5 \
    "$url/panel/api/state" -o /dev/null -w '%{response_code}')
[ "$code" = 401 ] || { echo "Unauthenticated panel request returned $code" >&2; exit 1; }
PANEL_USER_PASSWORD=$(panel POST api/accounts -d '{"name":"tablet"}' |
    sed -n 's/.*"password":"\([0-9a-f]\{48\}\)".*/\1/p')
check_connect 200 --proxy-user "tablet:$PANEL_USER_PASSWORD"
panel PUT api/accounts/tablet -d '{"allow":["203.0.113.1"]}' >/dev/null
check_connect 404 --proxy-user "tablet:$PANEL_USER_PASSWORD"
panel PUT api/accounts/tablet -d '{"allow":[]}' >/dev/null
docker restart "$container" >/dev/null
port=$(docker port "$container" 443/tcp)
url="https://localhost:${port##*:}"
for i in 1 2 3 4 5 6 7 8 9 10; do
    if panel GET api/state 2>/dev/null | grep -q '"tablet"'; then break; fi
    sleep 1
done
check_connect 200 --proxy-user "tablet:$PANEL_USER_PASSWORD"
panel DELETE api/accounts/tablet >/dev/null
check_connect 404 --proxy-user "tablet:$PANEL_USER_PASSWORD"

# Malformed accounts must stop startup without printing the credentials.
for accounts in phone "phone:short" "tester:$EXTRA_PASSWORD" "a{b:$EXTRA_PASSWORD"; do
    if output=$(docker run --rm --pull=never -e NAIVE_DOMAIN=localhost -e NAIVE_USER=tester \
        -e NAIVE_PASSWORD -e NAIVE_EXTRA_USERS="$accounts" "$image" 2>&1); then
        echo 'Invalid extra account was accepted' >&2; exit 1
    fi
    case "$output" in
        *"$EXTRA_PASSWORD"*) echo 'Startup error leaked a password' >&2; exit 1 ;;
        *'Configuration error:'*) ;;
        *) echo 'Unexpected startup failure' >&2; exit 1 ;;
    esac
done
echo 'PASS: HTTPS, static site, private files, accounts, panel and source address rules'

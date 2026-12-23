#!/bin/sh
set -eu

fail() {
    echo "Configuration error: $1" >&2
    exit 1
}

if [ -n "${NAIVE_PASSWORD_FILE:-}" ]; then
    [ -z "${NAIVE_PASSWORD:-}" ] || fail 'set only one password source'
    NAIVE_PASSWORD=$(cat "$NAIVE_PASSWORD_FILE") || fail 'cannot read password file'
    export NAIVE_PASSWORD
fi

# Caddy expands these values before parsing the Caddyfile. Only accept one
# hostname and URL-safe credentials that cannot introduce extra tokens.
case "${NAIVE_DOMAIN:-}" in
    ''|*[!a-zA-Z0-9.-]*|.*|*.|*..*|-*|*-|*.-*|*-.*)
        fail 'NAIVE_DOMAIN must be a hostname without scheme or port' ;;
esac
case "${NAIVE_USER:-}" in
    ''|*[!a-zA-Z0-9._~-]*) fail 'invalid or missing NAIVE_USER' ;;
esac
case "${NAIVE_PASSWORD:-}" in
    ''|*[!a-zA-Z0-9._~-]*) fail 'invalid or missing NAIVE_PASSWORD' ;;
esac
[ "${#NAIVE_PASSWORD}" -ge 16 ] || fail 'use a password of at least 16 characters'

exec caddy run --config /etc/caddy/Caddyfile --adapter caddyfile

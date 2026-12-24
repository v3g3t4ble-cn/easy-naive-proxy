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

# Collect validated user:password pairs for naive_gate. With duplicate names
# it would be unclear which password is valid.
NAIVE_ENV_ACCOUNTS=
names=' '
add_account() {
    case "$1" in
        ''|*[!a-zA-Z0-9._~-]*) fail "invalid or missing $3 username" ;;
    esac
    case "$2" in
        ''|*[!a-zA-Z0-9._~-]*) fail "invalid or missing $3 password" ;;
    esac
    [ "${#2}" -ge 16 ] || fail "use a password of at least 16 characters ($3)"
    case "$names" in
        *" $1 "*) fail "duplicate username in $3" ;;
    esac
    names="$names$1 "
    [ "${#1}" -le 64 ] || fail "username too long in $3"
    NAIVE_ENV_ACCOUNTS="$NAIVE_ENV_ACCOUNTS $1:$2"
}

add_account "${NAIVE_USER:-}" "${NAIVE_PASSWORD:-}" NAIVE_USER
# user:password entries separated by commas or whitespace. Disable globbing.
set -f
for entry in $(printf '%s' "${NAIVE_EXTRA_USERS:-}" | tr ',' ' '); do
    case "$entry" in
        *:*) add_account "${entry%%:*}" "${entry#*:}" NAIVE_EXTRA_USERS ;;
        *) fail 'NAIVE_EXTRA_USERS entries must be user:password' ;;
    esac
done
set +f

if [ -n "${NAIVE_PANEL_PASSWORD:-}" ]; then
    [ "${#NAIVE_PANEL_PASSWORD}" -ge 16 ] || fail 'use a NAIVE_PANEL_PASSWORD of at least 16 characters'
fi

# A custom site replaces the built-in one as a whole. The strict policy only
# fits the built-in pages.
NAIVE_SITE_ROOT=/srv
NAIVE_SITE_POLICY="Content-Security-Policy \"default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'\""
if [ -e /site/index.html ]; then
    [ -r /site/index.html ] || fail 'the custom site is not readable by UID 10001'
    NAIVE_SITE_ROOT=/site
    NAIVE_SITE_POLICY=
fi

NAIVE_GATE_SECRET=$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')
[ "${#NAIVE_GATE_SECRET}" -eq 48 ] || fail 'cannot generate the internal credential'
export NAIVE_ENV_ACCOUNTS NAIVE_GATE_SECRET NAIVE_SITE_ROOT NAIVE_SITE_POLICY
unset NAIVE_PASSWORD NAIVE_EXTRA_USERS

exec caddy run --config /etc/caddy/Caddyfile --adapter caddyfile

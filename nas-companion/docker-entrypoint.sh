#!/bin/sh
set -eu

DATA_DIR="${INDEX_RECORD_DATA_DIR:-/data}"
PUID="${PUID:-1000}"
PGID="${PGID:-1000}"
if [ -z "${HF_ENDPOINT:-}" ]; then
    unset HF_ENDPOINT
fi

is_canonical_uint() {
    case "$1" in
        0) return 0 ;;
        ''|0*|*[!0-9]*) return 1 ;;
    esac
    # Cap to signed 32-bit max (2147483647) for safe POSIX sh arithmetic and Linux UID/GID compatibility.
    if [ "${#1}" -gt 10 ]; then
        return 1
    fi
    if [ "${#1}" -eq 10 ]; then
        case "$1" in
            [01]*|20*|21[0-3]*|214[0-6]*|2147[0-3]*|21474[0-7]*|214748[0-2]*|2147483[0-5]*|21474836[0-3]*|214748364[0-7])
                return 0
                ;;
            *)
                return 1
                ;;
        esac
    fi
    return 0
}

ensure_writable_home() {
    target_home="${APPUSER_HOME:-/home/appuser}"
    if mkdir -p "$target_home" 2>/dev/null && chown -hR "${PUID}:${PGID}" "$target_home" 2>/dev/null; then
        export HOME="$target_home"
    else
        export HOME="/tmp"
    fi
}

if [ "$(id -u)" -eq 0 ]; then
    if ! is_canonical_uint "$PUID" || ! is_canonical_uint "$PGID"; then
        echo "[entrypoint] ERROR: PUID ('$PUID') and PGID ('$PGID') must be canonical non-negative integers (0..2147483647)." >&2
        exit 1
    fi

    mkdir -p "$DATA_DIR"

    if [ "$PUID" -eq 0 ]; then
        if [ "$PGID" -eq 0 ]; then
            exec "$@"
        fi
        chown -h "0:${PGID}" "$DATA_DIR" 2>/dev/null || true
        exec gosu "0:${PGID}" "$@"
    fi

    if id -u appuser >/dev/null 2>&1; then
        current_gid="$(id -g appuser)"
        current_uid="$(id -u appuser)"
        if [ "$current_gid" != "$PGID" ]; then
            groupmod -o -g "$PGID" appuser 2>/dev/null || true
        fi
        if [ "$current_uid" != "$PUID" ] || [ "$current_gid" != "$PGID" ]; then
            usermod -o -u "$PUID" -g "$PGID" appuser 2>/dev/null || true
        fi
    fi
    ensure_writable_home

    # Fix mounted volume ownership (e.g. fnOS auto-creates /vol1/docker/index-record/data as root:root 755).
    # Fast path: when DATA_DIR itself is already owned by PUID:PGID and writable, only check top-2 levels
    # so restarts stay sub-second even with 100k+ archived media files on ZFS/HDD pools.
    data_uid="$(stat -c '%u' "$DATA_DIR" 2>/dev/null || echo '')"
    data_gid="$(stat -c '%g' "$DATA_DIR" 2>/dev/null || echo '')"
    if [ "$data_uid" = "$PUID" ] && [ "$data_gid" = "$PGID" ] && gosu "${PUID}:${PGID}" test -w "$DATA_DIR"; then
        find -H "$DATA_DIR" -maxdepth 2 \( ! -uid "$PUID" -o ! -gid "$PGID" \) -exec chown -h "${PUID}:${PGID}" {} + 2>/dev/null || true
    elif ! find -H "$DATA_DIR" \( ! -uid "$PUID" -o ! -gid "$PGID" \) -exec chown -h "${PUID}:${PGID}" {} + 2>/dev/null; then
        chown -hR "${PUID}:${PGID}" "$DATA_DIR" 2>/dev/null || true
    fi

    if ! gosu "${PUID}:${PGID}" test -w "$DATA_DIR"; then
        chmod u+rwx "$DATA_DIR" 2>/dev/null || true
    fi

    if ! gosu "${PUID}:${PGID}" test -w "$DATA_DIR"; then
        echo "[entrypoint] ERROR: Data directory '$DATA_DIR' is not writable by ${PUID}:${PGID}. Check host mount permissions." >&2
        exit 1
    fi

    exec gosu "${PUID}:${PGID}" "$@"
fi

# Explicitly started as non-root (e.g. docker compose `user: "1000:1000"`): run directly.
if [ -z "${HOME:-}" ] || [ ! -w "${HOME}" ]; then
    export HOME="/tmp"
fi
mkdir -p "$DATA_DIR" 2>/dev/null || true
if [ ! -w "$DATA_DIR" ]; then
    echo "[entrypoint] WARNING: Running as non-root ($(id -u):$(id -g)) and '$DATA_DIR' is not writable. Pre-chown the host volume or start as root with PUID/PGID." >&2
fi
exec "$@"

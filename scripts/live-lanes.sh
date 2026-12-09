#!/usr/bin/env bash
# Live daemon lanes: real `droid daemon` processes that the live/ Robolectric tests drive.
#   start <port>               start a daemon in /tmp/anDroid-live/<port> and wait until it listens
#   run <port> <test filter>   run the filtered app unit tests against it, FACTORY_API_KEY from the caller
#   stop <port>                stop that daemon
#   video <dir> <out.mp4>      stitch a lane's screenshots into an mp4, one per second
set -euo pipefail

repo="$(cd "$(dirname "$0")/.." && pwd)"
droid="${DROID:-$HOME/.local/bin/droid}"

usage() {
    sed -n '2,6p' "$0" >&2
    exit 2
}

lane_root() { echo "/tmp/anDroid-live"; }

lane_dir() {
    local port="$1"
    if [[ ! "$port" =~ ^[1-9][0-9]*$ ]] || (( port > 65535 )); then
        echo "Invalid lane port: $port" >&2
        exit 2
    fi
    echo "$(lane_root)/$port"
}

is_lane_url() {
    local url="${1%/}" port="$2"
    [[ "$url" == "ws://127.0.0.1:$port" || "$url" == "ws://localhost:$port" || "$url" == "ws://[::1]:$port" ]]
}

AUTH_FILES=(auth.v2.keyring auth.v2.file auth.v2.key auth.json)
START_CLEANUP_DIR=""

cleanup_failed_start() {
    if [[ -n "$START_CLEANUP_DIR" ]]; then
        if [[ -f "$START_CLEANUP_DIR/daemon.pid" ]]; then
            stop_group "$START_CLEANUP_DIR" >/dev/null 2>&1 || true
        fi
        clean_auth "$START_CLEANUP_DIR"
    fi
}

is_private_dir() {
    [[ ! -L "$1" && -d "$1" && -O "$1" ]]
}

ensure_private_dir() {
    local path="$1"
    if [[ ! -e "$path" && ! -L "$path" ]]; then
        (umask 077 && mkdir -p "$path")
    fi
    if ! is_private_dir "$path"; then
        echo "Refusing to use unowned or symlinked directory: $path" >&2
        exit 1
    fi
    chmod 700 "$path"
}

clean_auth() {
    local auth
    if ! is_private_dir "$1/home" || ! is_private_dir "$1/home/.factory"; then
        return
    fi
    for auth in "${AUTH_FILES[@]}"; do
        rm -f "$1/home/.factory/$auth"
    done
}

# Stops the process group led by the pid in <dir>/daemon.pid, waiting up to 5 s. Removes the pid
# file only once the group is gone, so a daemon that survives still blocks the next start.
stop_group() {
    local dir="$1" pid
    pid="$(cat "$dir/daemon.pid" 2>/dev/null || true)"
    if [[ ! "$pid" =~ ^[0-9]+$ ]]; then
        echo "$dir/daemon.pid held no pid ('$pid'), so there is nothing to stop. Removed it." >&2
        rm -f "$dir/daemon.pid"
        echo "none"
        return
    fi
    kill -- "-$pid" 2>/dev/null || true
    local wait_tenths="${LANE_STOP_WAIT_TENTHS:-50}"
    for _ in $(seq 1 "$wait_tenths"); do
        if ! kill -0 -- "-$pid" 2>/dev/null; then
            rm -f "$dir/daemon.pid"
            echo "$pid"
            return
        fi
        sleep 0.1
    done
    echo "The daemon group $pid is still running after $((wait_tenths / 10)) s." >&2
    return 1
}

start() {
    local port="$1" dir pid
    dir="$(lane_dir "$port")"
    ensure_private_dir "$(lane_root)"
    ensure_private_dir "$dir"
    if [[ -f "$dir/daemon.pid" ]]; then
        local old
        old="$(cat "$dir/daemon.pid")"
        if [[ ! "$old" =~ ^[0-9]+$ ]] || kill -0 -- "-$old" 2>/dev/null; then
            echo "A daemon group may still run on $port (pid file holds '$old'). Run stop first." >&2
            exit 1
        fi
    fi
    # Run the daemon under an isolated HOME with only auth files, so host hooks and settings cannot
    # reach lane sessions. The detached launcher leads the process group (pid in daemon.pid) and
    # owns that launch's copied auth files for the daemon's lifetime. Terminal tabs inherit TERM,
    # and agent shells often have TERM=dumb.
    local home="$dir/home"
    START_CLEANUP_DIR="$dir"
    trap cleanup_failed_start EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    rm -rf "$home"
    (umask 077 && mkdir -p "$home/.factory")
    rm -f "$dir/daemon.pid"
    (cd "$dir" && HOME="$home" TERM=xterm-256color setsid bash -c '
        set -euo pipefail
        droid="$1"
        port="$2"
        caller_home="$3"
        shift 3
        auth_files=("$@")
        dir="$PWD"
        home="$dir/home"
        launch_id="$$-$(date +%s%N 2>/dev/null || echo 0)-$RANDOM"
        child=""
        stopped=0
        cleanup() {
            if [[ ! -L "$home" && -d "$home" && -O "$home" && ! -L "$home/.factory" && -d "$home/.factory" && -O "$home/.factory" && ! -L "$home/.lane-launch" && -f "$home/.lane-launch" && "$(cat "$home/.lane-launch" 2>/dev/null || true)" == "$launch_id" ]]; then
                local auth
                for auth in "${auth_files[@]}"; do
                    rm -f "$home/.factory/$auth"
                done
                rm -f "$home/.lane-launch"
            fi
        }
        on_term() {
            stopped=1
            if [[ -n "$child" ]]; then
                kill -TERM "$child" 2>/dev/null || true
            else
                exit 143
            fi
        }
        trap cleanup EXIT
        trap on_term TERM INT
        echo "$$" > "$dir/daemon.pid"
        printf "%s\n" "$launch_id" > "$home/.lane-launch"
        for auth in "${auth_files[@]}"; do
            if [[ -f "$caller_home/.factory/$auth" ]]; then
                install -m 600 "$caller_home/.factory/$auth" "$home/.factory/$auth"
            fi
        done
        "$droid" daemon --port "$port" --droid-path "$droid" &
        child=$!
        if [[ "$stopped" -ne 0 ]]; then
            kill -TERM "$child" 2>/dev/null || true
        fi
        while true; do
            status=0
            wait "$child" || status=$?
            kill -0 "$child" 2>/dev/null || break
        done
        exit "$status"
    ' _ "$droid" "$port" "$HOME" "${AUTH_FILES[@]}" >"$dir/daemon.log" 2>&1 </dev/null &)
    for _ in $(seq 1 20); do [[ -s "$dir/daemon.pid" ]] && break; sleep 0.1; done
    for _ in $(seq 1 60); do
        if grep -q "WebSocket endpoint" "$dir/daemon.log" 2>/dev/null; then
            grep "WebSocket endpoint" "$dir/daemon.log"
            echo "pid $(cat "$dir/daemon.pid"), log $dir/daemon.log"
            START_CLEANUP_DIR=""
            trap - EXIT INT TERM
            return
        fi
        pid="$(cat "$dir/daemon.pid" 2>/dev/null || true)"
        if [[ -z "$pid" ]] || ! kill -0 "$pid" 2>/dev/null; then
            echo "The daemon on $port exited. Log follows." >&2
            cat "$dir/daemon.log" >&2
            exit 1
        fi
        sleep 0.5
    done
    echo "The daemon on $port did not print its endpoint within 30 s. Log is $dir/daemon.log" >&2
    exit 1
}

run() {
    local port="$1" filter="$2" dir url daemon_home pid
    dir="$(lane_dir "$port")"
    if [[ -z "${FACTORY_API_KEY:-}" ]]; then
        echo "Set FACTORY_API_KEY in the environment." >&2
        exit 2
    fi
    cd "$repo"
    ensure_private_dir "$(lane_root)"
    ensure_private_dir "$dir"
    # The video step stitches every PNG in shots, so a run starts from an empty folder.
    rm -rf "$dir/shots"
    url="${LIVE_DAEMON:-ws://127.0.0.1:$port}"
    daemon_home="${LANE_DAEMON_HOME:-}"
    if [[ -z "$daemon_home" && -f "$dir/daemon.pid" ]] && is_lane_url "$url" "$port"; then
        pid="$(cat "$dir/daemon.pid" 2>/dev/null || true)"
        if [[ "$pid" =~ ^[0-9]+$ ]] && kill -0 -- "-$pid" 2>/dev/null && is_private_dir "$dir/home" && is_private_dir "$dir/home/.factory"; then
            daemon_home="$dir/home"
        fi
    fi
    LIVE_DAEMON="$url" \
        LANE_DIR="$dir" \
        LANE_DAEMON_HOME="$daemon_home" \
        JAVA_HOME="${JAVA_HOME:-$HOME/.local/jdk}" \
        ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}" \
        ./gradlew :app:testDebugUnitTest --tests "$filter" -i
}

stop() {
    local port="$1" dir pid status=0
    dir="$(lane_dir "$port")"
    if [[ -e "$(lane_root)" || -L "$(lane_root)" ]] && ! is_private_dir "$(lane_root)"; then
        echo "Refusing to use unowned or symlinked directory: $(lane_root)" >&2
        exit 1
    fi
    if [[ -e "$dir" || -L "$dir" ]] && ! is_private_dir "$dir"; then
        echo "Refusing to use unowned or symlinked directory: $dir" >&2
        exit 1
    fi
    if [[ ! -f "$dir/daemon.pid" ]]; then
        if is_private_dir "$dir"; then
            clean_auth "$dir"
        fi
        echo "No daemon was started on $port." >&2
        exit 1
    fi
    # The daemon leads its own process group, so this also stops anything it spawned.
    pid="$(stop_group "$dir")" || status=$?
    clean_auth "$dir"
    if [[ "$status" -ne 0 ]]; then
        exit "$status"
    fi
    echo "Stopped the daemon on $port (pid $pid)."
}

video() {
    local dir="$1" out="$2"
    # Screenshots differ in height, so each is fitted onto one canvas of a phone's size.
    ffmpeg -hide_banner -loglevel error -y -framerate 1 -pattern_type glob -i "$dir/*.png" \
        -vf "scale=1200:2700:force_original_aspect_ratio=decrease,pad=1200:2700:(ow-iw)/2:0:color=black,format=yuv420p" \
        -c:v libx264 -r 1 "$out"
    echo "$out"
}

case "${1:-}" in
    start) [[ $# -eq 2 ]] || usage; start "$2" ;;
    run) [[ $# -eq 3 ]] || usage; run "$2" "$3" ;;
    stop) [[ $# -eq 2 ]] || usage; stop "$2" ;;
    video) [[ $# -eq 3 ]] || usage; video "$2" "$3" ;;
    *) usage ;;
esac

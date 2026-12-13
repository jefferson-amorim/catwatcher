#!/usr/bin/env bash
#
# Starts catwatcher.
#
#   ./run.sh                       cameras from config/cameras.yaml (or mock, if it does not exist)
#   ./run.sh --mock                built-in mock camera, no hardware
#   ./run.sh -- <Spring args>      passes arguments through, e.g. ./run.sh -- --server.address=0.0.0.0
#
# Runs in the foreground: Ctrl+C stops it. Live view at http://localhost:8080/live
# (PORT=8081 ./run.sh uses another port; BROWSER=none does not open the browser).

set -euo pipefail
cd "$(dirname "$0")"

PORT="${PORT:-8080}"

java_major() {
    "$1" -version 2>&1 | awk -F'"' '/version/ {split($2, v, "."); print v[1]; exit}'
}

# --- Java 26+ (required by the pom; the java on PATH may be another one) ----
if [ -x /usr/libexec/java_home ] && JH=$(/usr/libexec/java_home -v 26+ 2>/dev/null); then
    export JAVA_HOME="$JH"                                   # macOS
elif [ -n "${JAVA_HOME:-}" ] && [ "$(java_major "$JAVA_HOME/bin/java")" -ge 26 ] 2>/dev/null; then
    :                                                        # JAVA_HOME already points to 26+
elif command -v java > /dev/null && [ "$(java_major java)" -ge 26 ] 2>/dev/null; then
    unset JAVA_HOME                                          # java on PATH is fine
else
    echo "ERROR: Java 26+ not found (macOS: brew install openjdk; Linux: your distribution's" >&2
    echo "       JDK 26+ package, or point JAVA_HOME to it)." >&2
    exit 1
fi

command -v mvn > /dev/null || { echo "ERROR: Maven not found (macOS: brew install maven; Linux: the maven package)." >&2; exit 1; }

# --- detector weights (~43 MB, not versioned) --------------------------------
MODEL="src/main/resources/models/yolov8s.onnx"
if [ ! -f "$MODEL" ]; then
    echo "Downloading YOLOv8s weights (~43 MB, Ultralytics AGPL-3.0 license)..."
    mkdir -p "$(dirname "$MODEL")"
    curl -fL -o "$MODEL" https://github.com/ultralytics/assets/releases/download/v8.4.0/yolov8s.onnx
fi

# --- which camera config -----------------------------------------------------
if [ "${1:-}" = "--mock" ]; then
    shift
    CONFIG="classpath:cameras.yaml"
    echo "cameras: mock (no hardware)"
elif [ -f "config/cameras.yaml" ]; then
    CONFIG="file:./config/cameras.yaml"
    echo "cameras: config/cameras.yaml"
else
    CONFIG="classpath:cameras.yaml"
    echo "cameras: mock (config/cameras.yaml does not exist; copy it from config/cameras.example.yaml)"
fi
[ "${1:-}" = "--" ] && shift
EXTRA_ARGS="$*"

# --- port in use = probably catwatcher is already running --------------------
if command -v lsof > /dev/null && lsof -nP -iTCP:$PORT -sTCP:LISTEN > /dev/null 2>&1; then
    echo "ERROR: port $PORT is already in use:" >&2
    lsof -nP -iTCP:$PORT -sTCP:LISTEN >&2
    echo "Stop it with: kill \$(lsof -t -iTCP:$PORT -sTCP:LISTEN)" >&2
    exit 1
fi

# Opens the browser as soon as the server responds, without holding the terminal.
if [ "${BROWSER:-}" != "none" ]; then
    if command -v open > /dev/null; then OPEN=open; elif command -v xdg-open > /dev/null; then OPEN=xdg-open; else OPEN=""; fi
    if [ -n "$OPEN" ]; then
        echo "opening http://localhost:$PORT/live when ready (Ctrl+C stops)"
        (
            for _ in $(seq 1 90); do
                if curl -s -o /dev/null "http://localhost:$PORT/cameras"; then
                    "$OPEN" "http://localhost:$PORT/live" > /dev/null 2>&1
                    exit 0
                fi
                sleep 1
            done
        ) &
    fi
fi

exec mvn -q spring-boot:run -Dspring-boot.run.arguments="--server.port=$PORT --catwatcher.cameras-config=$CONFIG${EXTRA_ARGS:+ $EXTRA_ARGS}"

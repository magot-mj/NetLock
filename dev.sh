#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERVER_DIR="$ROOT_DIR/server"
SCHEMA_FILE="$ROOT_DIR/spec/schema.json"
GO_SCHEMA_OUT="$SERVER_DIR/internal/model/schema_gen.go"
KT_SCHEMA_OUT="$ROOT_DIR/app/src/main/java/com/netlock/app/model/GeneratedSchema.kt"
RELEASE_APK="$ROOT_DIR/app/build/outputs/apk/release/app-release.apk"
NETLOCK_BIN="$HOME/.local/bin/netlock"
DATA_DIR="$HOME/.local/share/netlock"
BACKUP_DIR="/mnt/data/backup/netlock"
ARCHIVE_DIR="/mnt/data/archive/netlock/backups"
BACKUP_KEEP="${BACKUP_KEEP:-14}"

cmd_gen() {
    (
        cd "$SERVER_DIR"
        go run ./cmd/schemagen \
            --schema "$SCHEMA_FILE" \
            --go-out "$GO_SCHEMA_OUT" \
            --kt-out "$KT_SCHEMA_OUT"
    )
}

cmd_check_gen() {
    (
        cd "$SERVER_DIR"
        go run ./cmd/schemagen \
            --schema "$SCHEMA_FILE" \
            --go-out "$GO_SCHEMA_OUT" \
            --kt-out "$KT_SCHEMA_OUT" \
            --check
    )
}

cmd_test_go() {
    (
        cd "$SERVER_DIR"
        local unformatted
        unformatted="$(gofmt -l .)"
        if [[ -n "$unformatted" ]]; then
            echo "gofmt needed for:" >&2
            echo "$unformatted" >&2
            exit 1
        fi
        CCACHE_DISABLE=1 go vet ./...
        CCACHE_DISABLE=1 go test -count=1 -race ./...
    )
    if command -v node >/dev/null 2>&1; then
        for f in "$SERVER_DIR"/internal/web/static/*.js; do
            node --input-type=module --check < "$f"
        done
    fi
}

cmd_test_android() {
    (
        cd "$ROOT_DIR"
        sh ./gradlew testDebugUnitTest --no-daemon --offline
    )
}

cmd_test() {
    cmd_check_gen
    cmd_test_go
    cmd_test_android
}

cmd_build_server() {
    mkdir -p "$(dirname "$NETLOCK_BIN")"
    (
        cd "$SERVER_DIR"
        go build -o "$NETLOCK_BIN" ./cmd/netlock
    )
    echo "Built $NETLOCK_BIN ($("$NETLOCK_BIN" version))"
}

cmd_build_android() {
    (
        cd "$ROOT_DIR"
        sh ./gradlew assembleRelease --no-daemon --offline
    )
    echo "Built $RELEASE_APK"
}

cmd_build() {
    cmd_check_gen
    cmd_build_server
    cmd_build_android
}

cmd_deploy_server() {
    cmd_build_server
    systemctl --user restart netlock-sync.service
    sleep 1
    curl -fsS http://127.0.0.1:8765/health
    echo
}

cmd_deploy_phone() {
    if [[ ! -f "$RELEASE_APK" ]]; then
        echo "Release APK not found: $RELEASE_APK (run ./dev.sh build first)" >&2
        exit 1
    fi
    if [[ $# -ge 1 && -n "$1" ]]; then
        adb -s "$1" install -r "$RELEASE_APK"
    else
        adb install -r "$RELEASE_APK"
    fi
}

cmd_status() {
    echo "Service: $(systemctl --user is-active netlock-sync.service || true)"
    if [[ -x "$NETLOCK_BIN" ]]; then
        "$NETLOCK_BIN" ctl status
    else
        echo "Binary not found at $NETLOCK_BIN" >&2
        exit 1
    fi
}

cmd_backup() {
    if [[ ! -d "$DATA_DIR" ]]; then
        echo "Data dir not found: $DATA_DIR" >&2
        exit 1
    fi
    mkdir -p "$BACKUP_DIR"
    local ts archive
    ts="$(date -u +%Y-%m-%d_%H%M%S)"
    archive="$BACKUP_DIR/netlock-$ts.tar.gz"
    tar -C "$DATA_DIR" --exclude='*.tmp' --exclude='*.lck' -czf "$archive" .
    chmod 0600 "$archive"
    echo "Created $archive"

    local old_list
    old_list="$(find "$BACKUP_DIR" -maxdepth 1 -type f -name 'netlock-*.tar.gz' -printf '%T@ %p\n' | sort -nr | tail -n +"$((BACKUP_KEEP + 1))" | awk '{print $2}')"
    if [[ -n "$old_list" ]]; then
        if mkdir -p "$ARCHIVE_DIR" 2>/dev/null; then
            while IFS= read -r f; do
                mv "$f" "$ARCHIVE_DIR/"
                echo "Archived $f -> $ARCHIVE_DIR/"
            done <<< "$old_list"
        else
            echo "WARNING: archive dir $ARCHIVE_DIR unavailable; keeping older backups in $BACKUP_DIR" >&2
        fi
    fi
}

cmd_install_hooks() {
    ln -snf ../../scripts/pre-push "$ROOT_DIR/.git/hooks/pre-push"
    chmod +x "$ROOT_DIR/scripts/pre-push"
    echo "Installed .git/hooks/pre-push -> ../../scripts/pre-push"
}

usage() {
    cat <<EOF
Usage: ./dev.sh <command>

Commands:
  gen                    Regenerate Go and Kotlin schema files from spec/schema.json
  test                   Check generated schema, run Go vet/race tests, check JS modules, and run Android unit tests
  build                  Check generated schema, build ~/.local/bin/netlock, and build app-release.apk
  deploy-server          Build ~/.local/bin/netlock, restart netlock-sync.service, and curl /health
  deploy-phone [serial]  Install app-release.apk via adb install -r (optional device serial)
  status                 Print systemd service state and netlock ctl status
  backup                 Archive ~/.local/share/netlock to /mnt/data/backup/netlock/ (older -> /mnt/data/archive)
  install-hooks          Symlink .git/hooks/pre-push -> scripts/pre-push
EOF
}

case "${1:-}" in
    gen) cmd_gen ;;
    test) cmd_test ;;
    build) cmd_build ;;
    deploy-server) cmd_deploy_server ;;
    deploy-phone) shift; cmd_deploy_phone "$@" ;;
    status) cmd_status ;;
    backup) cmd_backup ;;
    install-hooks) cmd_install_hooks ;;
    -h|--help|help) usage ;;
    *)
        usage >&2
        exit 1
        ;;
esac

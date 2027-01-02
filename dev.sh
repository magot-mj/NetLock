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
RELEASES_ARCHIVE_DIR="/mnt/data/archive/netlock/releases"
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

cmd_archive_release() {
    if [[ ! -f "$RELEASE_APK" ]]; then
        echo "Release APK not found: $RELEASE_APK (run ./dev.sh build first)" >&2
        exit 1
    fi
    if [[ ! -x "$NETLOCK_BIN" ]]; then
        echo "Server binary not found: $NETLOCK_BIN (run ./dev.sh build first)" >&2
        exit 1
    fi

    local ver_code ver_name srv_ver sha
    ver_code="$(sed -nE 's/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*([0-9]+).*/\1/p' "$ROOT_DIR/app/build.gradle.kts" | head -n1)"
    ver_name="$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$ROOT_DIR/app/build.gradle.kts" | head -n1)"
    srv_ver="$("$NETLOCK_BIN" version | sed -E 's/^netlock[[:space:]]+v?//')"
    sha="$(git -C "$ROOT_DIR" rev-parse --short=7 HEAD)"
    if [[ -n "$(git -C "$ROOT_DIR" status --porcelain)" ]]; then
        sha="${sha}-dirty"
    fi
    if [[ -z "$ver_code" || -z "$ver_name" || -z "$srv_ver" ]]; then
        echo "Failed to determine version metadata (versionCode=$ver_code, versionName=$ver_name, server=$srv_ver)" >&2
        exit 1
    fi

    mkdir -p "$RELEASES_ARCHIVE_DIR"

    archive_artifact() {
        local src="$1"
        local dst="$2"
        local mode="$3"
        local glob="$4"
        local src_hash existing existing_hash
        src_hash="$(sha256sum "$src" | awk '{print $1}')"
        while IFS= read -r existing; do
            [[ -f "$existing" ]] || continue
            existing_hash="$(sha256sum "$existing" | awk '{print $1}')"
            if [[ "$existing_hash" == "$src_hash" ]]; then
                echo "Already archived: $existing (sha256=${src_hash:0:12})"
                return 0
            fi
        done < <(find "$RELEASES_ARCHIVE_DIR" -maxdepth 1 -type f -name "$glob" | sort)
        cp -p "$src" "$dst"
        chmod "$mode" "$dst"
        echo "Archived $dst (sha256=${src_hash:0:12})"
    }

    archive_artifact "$RELEASE_APK" "$RELEASES_ARCHIVE_DIR/netlock-v${ver_name}-vc${ver_code}-${sha}.apk" 0644 '*.apk'
    archive_artifact "$NETLOCK_BIN" "$RELEASES_ARCHIVE_DIR/netlock-server-v${srv_ver}-${sha}" 0755 'netlock-server-*'
}

cmd_deploy_server() {
    local bin_path=""
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --bin)
                if [[ $# -lt 2 || -z "$2" ]]; then
                    echo "Missing value for --bin" >&2
                    exit 1
                fi
                bin_path="$2"
                shift 2
                ;;
            --bin=*)
                bin_path="${1#--bin=}"
                shift
                ;;
            *)
                echo "Unknown deploy-server argument: $1" >&2
                exit 1
                ;;
        esac
    done

    if [[ -n "$bin_path" ]]; then
        if [[ ! -f "$bin_path" ]]; then
            echo "Server binary not found: $bin_path" >&2
            exit 1
        fi
        mkdir -p "$(dirname "$NETLOCK_BIN")"
        cp -p "$bin_path" "$NETLOCK_BIN"
        chmod 0755 "$NETLOCK_BIN"
        echo "Installed $bin_path -> $NETLOCK_BIN ($("$NETLOCK_BIN" version))"
    else
        cmd_build_server
    fi
    systemctl --user restart netlock-sync.service
    sleep 1
    curl -fsS http://127.0.0.1:8765/health
    echo
}

cmd_deploy_phone() {
    local apk_path="$RELEASE_APK"
    local serial=""
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --apk)
                if [[ $# -lt 2 || -z "$2" ]]; then
                    echo "Missing value for --apk" >&2
                    exit 1
                fi
                apk_path="$2"
                shift 2
                ;;
            --apk=*)
                apk_path="${1#--apk=}"
                shift
                ;;
            *)
                if [[ -z "$serial" ]]; then
                    serial="$1"
                else
                    echo "Unexpected deploy-phone argument: $1" >&2
                    exit 1
                fi
                shift
                ;;
        esac
    done

    if [[ ! -f "$apk_path" ]]; then
        echo "APK not found: $apk_path (run ./dev.sh build first)" >&2
        exit 1
    fi
    if [[ -n "$serial" ]]; then
        adb -s "$serial" install -r "$apk_path"
    else
        adb install -r "$apk_path"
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
  build                        Check generated schema, build ~/.local/bin/netlock, and build app-release.apk
  archive-release              Save app-release.apk and ~/.local/bin/netlock to /mnt/data/archive/netlock/releases/
  deploy-server [--bin PATH]   Build (or install --bin) ~/.local/bin/netlock, restart netlock-sync.service, and curl /health
  deploy-phone [--apk PATH] [serial]
                               Install APK via adb install -r (defaults to app-release.apk)
  status                       Print systemd service state and netlock ctl status
  backup                       Archive ~/.local/share/netlock to /mnt/data/backup/netlock/ (older -> /mnt/data/archive)
  install-hooks                Symlink .git/hooks/pre-push -> scripts/pre-push
EOF
}

case "${1:-}" in
    gen) cmd_gen ;;
    test) cmd_test ;;
    build) cmd_build ;;
    archive-release) cmd_archive_release ;;
    deploy-server) shift; cmd_deploy_server "$@" ;;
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

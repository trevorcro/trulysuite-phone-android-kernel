#!/bin/bash
# Sends a run's sealed output to trulysuite.com over HTTPS (2026-12-18, the
# user: "CAN YOU HAVE THE BUILD SCRIPT SEND IT VIA HTTP? CREATE A PAGE ON
# TRULYSUITE.COM THAT ACCEPTS BUILDS"; it replaced the FTP staging folder):
# serverws's /api/builds (Features/BuildEndpoints.cs), each file a row in
# release_artifacts and a private file beside it. The PC fetches and deletes
# them (tools/github/release_artifacts.ps1).
# Copied into every build repo as .github/scripts/upload_build.sh
# (tools/apple/kernel.ps1, Copy-KernelScripts).
#   bash .github/scripts/upload_build.sh <folder> <app short> <platform> <run id> [build number]
# Secrets: BUILD_UPLOAD_TOKEN (none: nothing is done, the artifact is the way
# down), BUILD_UPLOAD_URL (optional; default https://trulysuite.com). The
# token goes to curl in a short-lived config file, never on a command line
# or in the log.
#
# Each file goes in chunks (the size the server says, ~48 MB), each with its
# own SHA-256; the server checks the whole file's SHA-256 at the end. A broken
# chunk or a new try of the step carries on from the bytes the server kept.
#
# GitHub runners upload slowly (the user, 2026-12-18: "increase timeouts and
# allowed time for a file upload to occur"): no --max-time; a transfer is
# only given up when NOTHING moved for 5 minutes (--speed-limit 1
# --speed-time 300), and each request is tried 8 times with a growing wait.
# The workflow step allows 180 minutes. Do not tighten these.
set -uo pipefail
D="$1"; APP="$2"; PLAT="$3"; RUN="$4"; BUILD="${5:-0}"
if [ -z "${BUILD_UPLOAD_TOKEN:-}" ]; then
  echo "No BUILD_UPLOAD_TOKEN secret: upload skipped (the artifact is the way down)."
  exit 0
fi
URL="${BUILD_UPLOAD_URL:-https://trulysuite.com}"; URL="${URL%/}"
[[ "$BUILD" =~ ^[0-9]+$ ]] || BUILD=0
TMP="$(mktemp -d "${RUNNER_TEMP:-/tmp}/upload-build-XXXXXX")"
CFG="$TMP/curl.cfg"; RESP="$TMP/resp.json"; CHUNK="$TMP/chunk.bin"
umask 077
esc() { local s="${1//\\/\\\\}"; printf '%s' "${s//\"/\\\"}"; }
printf 'header = "Authorization: Bearer %s"\n' "$(esc "$BUILD_UPLOAD_TOKEN")" > "$CFG"
trap 'rm -rf "$TMP"' EXIT
TRIES=8

# req <curl args...>: the HTTP status (000: no answer); the body in $RESP.
req() {
  local code
  code=$(curl --config "$CFG" --silent --show-error --connect-timeout 60 \
    --speed-limit 1 --speed-time 300 --keepalive-time 30 \
    -o "$RESP" -w '%{http_code}' "$@")
  [ $? -eq 0 ] || code=000
  echo "$code"
}
# A top-level number or string of the answer (".received"); no jq needed.
field() { grep -o "\"${1#.}\":[^,}]*" "$RESP" 2>/dev/null | head -1 | cut -d: -f2- | tr -d '" '; }
pause() { echo "  waiting $(( $1 * 20 )) s"; sleep $(( $1 * 20 )); }

send_file() {
  local f="$1" name size sha id received status chunk code len csha tries restarts t0
  name="$(basename "$f")"
  size=$(stat -c %s "$f")
  # From stdin: on a Windows runner a path with "\" (RUNNER_TEMP) makes
  # sha256sum print "\<hash>" (2026-12-18, the first real run).
  sha=$(sha256sum < "$f" | cut -d' ' -f1)
  t0=$(date +%s)
  for tries in $(seq 1 $TRIES); do
    code=$(req -H 'Content-Type: application/json' -X POST "$URL/api/builds/uploads" --data \
      "{\"app\":\"$APP\",\"platform\":\"$PLAT\",\"runId\":$RUN,\"buildNumber\":$BUILD,\"fileName\":\"$name\",\"size\":$size,\"sha256\":\"$sha\"}")
    [ "$code" = 200 ] || [ "$code" = 201 ] && break
    echo "Start of $name: HTTP $code $(head -c 300 "$RESP" 2>/dev/null)"
    case "$code" in 401|413|422|507) return 1 ;; esac
    [ "$tries" -lt $TRIES ] && pause "$tries"
  done
  [ "$code" = 200 ] || [ "$code" = 201 ] || return 1
  id=$(field .id); received=$(field .received); status=$(field .status); chunk=$(field .chunkBytes)
  [ -n "$chunk" ] || chunk=50331648
  echo "$name: $size bytes, upload $id, $received already there"
  restarts=0
  while [ "$status" != complete ]; do
    tries=0
    while [ "$received" -lt "$size" ]; do
      len=$(( size - received < chunk ? size - received : chunk ))
      tail -c +$(( received + 1 )) "$f" | head -c "$len" > "$CHUNK"
      csha=$(sha256sum < "$CHUNK" | cut -d' ' -f1)
      code=$(req -X PUT -H 'Content-Type: application/octet-stream' -H "X-Chunk-Sha256: $csha" \
        --data-binary @"$CHUNK" "$URL/api/builds/uploads/$id?offset=$received")
      case "$code" in
        200) received=$(field .received); tries=0
             echo "  $(( received * 100 / size ))% ($received of $size, $(( $(date +%s) - t0 )) s)" ;;
        400|409|413|422)
             # The server says where it stands: carry on from there.
             echo "  chunk at $received: HTTP $code $(head -c 200 "$RESP")"
             local at; at=$(field .received); [ -n "$at" ] && received="$at"
             tries=$(( tries + 1 )); [ "$tries" -ge $TRIES ] && return 1; pause "$tries" ;;
        *)   echo "  chunk at $received: HTTP $code"
             tries=$(( tries + 1 )); [ "$tries" -ge $TRIES ] && return 1; pause "$tries" ;;
      esac
    done
    for tries in $(seq 1 $TRIES); do
      code=$(req -H 'Content-Type: application/json' -X POST "$URL/api/builds/uploads/$id/complete" --data '{}')
      case "$code" in 200|409|422) break ;; esac
      echo "  complete: HTTP $code"; [ "$tries" -lt $TRIES ] && pause "$tries"
    done
    case "$code" in
      200) status=complete ;;
      409|422) received=$(field .received); [ -n "$received" ] || received=0
               restarts=$(( restarts + 1 )); echo "  complete: HTTP $code, again from $received"
               [ "$restarts" -le 2 ] || return 1 ;;
      *) return 1 ;;
    esac
  done
  local s=$(( $(date +%s) - t0 )); [ "$s" -gt 0 ] || s=1
  echo "Sent $name ($(( size / 1048576 )) MB in $s s, $(( size / 1024 / s )) KB/s)"
}

FAILED=0
for f in "$D"/*; do
  [ -f "$f" ] || continue
  send_file "$f" || { echo "Could not send $(basename "$f")"; FAILED=1; }
done
exit $FAILED

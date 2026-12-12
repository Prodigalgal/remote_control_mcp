#!/usr/bin/env bash
set -euo pipefail

# Keep a failing native smoke diagnostic actionable.  The script is executed
# under `bash -e` in GitHub Actions, so an early command failure used to leave
# only an exit code in the job log (especially when a newly-started native
# Center was still binding its port).  Do not print credentials or response
# bodies here; only the command and the bounded Center stderr are emitted.
on_error() {
  local status=$?
  echo "Java Center smoke failed (exit $status, line ${BASH_LINENO[0]}): ${BASH_COMMAND}" >&2
  if [[ -n "${tmp:-}" && -f "$tmp/err" ]]; then
    echo "--- Center stderr (first 120 lines) ---" >&2
    sed -n '1,120p' "$tmp/err" >&2 || true
  fi
  exit "$status"
}
trap on_error ERR

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
port="${RCM_SMOKE_PORT:-18180}"
center_binary="${1:-${RCM_SMOKE_CENTER_BINARY:-}}"
[[ -n "$center_binary" ]] || { echo "Center Native Image path is required; pass a GitHub Actions artifact as the first argument." >&2; exit 2; }
[[ -f "$center_binary" ]] || { echo "Center native binary not found: $center_binary" >&2; exit 1; }
command -v python3 >/dev/null || { echo "python3 is required" >&2; exit 2; }

tmp="$(mktemp -d)"
pid=""
cleanup() {
  if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
    kill "$pid" 2>/dev/null || true
    for _ in {1..20}; do kill -0 "$pid" 2>/dev/null || break; sleep 0.25; done
    kill -9 "$pid" 2>/dev/null || true
  fi
  rm -rf "$tmp"
}
finish() {
  local status=$?
  # Preserve the script status explicitly.  This also prevents a command in
  # the cleanup path from turning a successful smoke into a false failure.
  trap - EXIT ERR
  set +e
  cleanup
  exit "$status"
}
trap finish EXIT

RCM_CENTER_PERSISTENCE_MODE=memory \
RCM_CENTER_VERSION=smoke \
REMOTE_CONTROL_MCP_CENTER_ADMIN_TOKEN=smoke-admin-token \
"$center_binary" "--server.port=$port" >"$tmp/out" 2>"$tmp/err" &
pid=$!

healthy="false"
for _ in {1..120}; do
  if curl --silent --fail --max-time 1 "http://127.0.0.1:$port/api/v1/healthz" >/dev/null 2>&1; then
    healthy="true"
    break
  fi
  if ! kill -0 "$pid" 2>/dev/null; then
    echo "Java Center exited before health check:" >&2
    sed -n '1,120p' "$tmp/err" >&2
    exit 1
  fi
  sleep 0.25
done
[[ "$healthy" == "true" ]] || { echo "Java Center health check timed out" >&2; exit 1; }
curl --silent --fail --max-time 5 "http://127.0.0.1:$port/api/v1/healthz" >/dev/null 2>&1
issued_token="$(curl --silent --show-error --fail --max-time 5 \
  -X POST "http://127.0.0.1:$port/api/v1/admin/mcp-tokens" \
  -H 'Authorization: Bearer smoke-admin-token' \
  -H 'Content-Type: application/json' \
  --data '{"principal_id":"smoke","display_name":"native-smoke","expires_in_seconds":3600,"scopes":["mcp:read","mcp:execute"],"machine_permissions":{"smoke-machine":["command"]}}')"
mcp_token="$(python3 -c 'import json,sys; print(json.load(sys.stdin).get("token", ""))' <<<"$issued_token")"
[[ -n "$mcp_token" ]] || { echo "Console did not issue an MCP credential" >&2; exit 1; }

rpc() {
  local id="$1" method="$2" session="${3:-}"
  local headers="$tmp/rpc-${id}.headers" body="$tmp/rpc-${id}.body"
  local session_header=()
  if [[ -n "$session" ]]; then session_header=(-H "Mcp-Session-Id: $session"); fi
  local payload
  if [[ "$method" == "initialize" ]]; then
    payload="{\"jsonrpc\":\"2.0\",\"id\":$id,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"rcm-smoke\",\"version\":\"1\"}}}"
  else
    payload="{\"jsonrpc\":\"2.0\",\"id\":$id,\"method\":\"$method\",\"params\":{}}"
  fi
  curl --silent --show-error --fail --max-time 5 \
    -H "Authorization: Bearer $mcp_token" \
    -H 'Accept: application/json, text/event-stream' \
    -H 'Content-Type: application/json' \
    "${session_header[@]}" \
    -D "$headers" -o "$body" \
    -d "$payload" \
    "http://127.0.0.1:$port/mcp"
  cat "$body"
}
init="$(rpc 1 initialize)"
grep -q '"result"' <<<"$init"
session="$(awk 'tolower($1) == "mcp-session-id:" {print $2; exit}' "$tmp/rpc-1.headers" | tr -d '\r')"
tools="$(rpc 2 tools/list "$session")"
grep -q '"name":"machines"' <<<"$tools"
grep -q '"name":"command"' <<<"$tools"
for unauthorized in '"name":"browser"' '"name":"files_read"' '"name":"files_write"' '"name":"desktop_observe"' '"name":"desktop_act"'; do
  if grep -q "$unauthorized" <<<"$tools"; then
    echo "MCP tools/list leaked unauthorized tool: $unauthorized" >&2
    exit 1
  fi
done
metrics="$(curl --silent --show-error --fail --max-time 5 \
  -H 'Authorization: Bearer smoke-admin-token' \
  -H 'Accept: text/plain' \
  "http://127.0.0.1:$port/metrics")"
grep -q 'remote_control_mcp_machines_total' <<<"$metrics"
if grep -Fq "$mcp_token" <<<"$metrics"; then
  echo 'metrics response contains an MCP credential' >&2
  exit 1
fi
bad_metrics_status="$(curl --silent --show-error --max-time 5 -o /dev/null -w '%{http_code}' \
  -H 'Authorization: Bearer wrong-admin-token' \
  "http://127.0.0.1:$port/metrics")"
[[ "$bad_metrics_status" == "401" ]] || { echo "metrics accepted invalid Admin Token: HTTP $bad_metrics_status" >&2; exit 1; }
gemini_created="$(curl --silent --show-error --fail --max-time 5 \
  -X POST "http://127.0.0.1:$port/api/v1/admin/oauth/gemini" \
  -H 'Authorization: Bearer smoke-admin-token' \
  -H 'Content-Type: application/json' \
  --data '{"redirect_uris":["https://oauth-redirect.googleusercontent.com/r/smoke-app"],"rotate_secret":false}')"
gemini_secret="$(python3 -c 'import json,sys; data=json.load(sys.stdin); assert data.get("console_configured") is True and str(data.get("client_id","")).startswith("rcm-gemini-"); print(data.get("client_secret",""))' <<<"$gemini_created")"
[[ -n "$gemini_secret" ]] || { echo "Center did not issue a Gemini OAuth client secret" >&2; exit 1; }
gemini_disabled="$(curl --silent --show-error --fail --max-time 5 \
  -X DELETE "http://127.0.0.1:$port/api/v1/admin/oauth/gemini" \
  -H 'Authorization: Bearer smoke-admin-token')"
python3 -c 'import json,sys; data=json.load(sys.stdin); assert data.get("disabled") is True and data.get("configured") is False' <<<"$gemini_disabled"
oauth_created="$(curl --silent --show-error --fail --max-time 5 \
  -X POST "http://127.0.0.1:$port/api/v1/admin/oauth/clients" \
  -H 'Authorization: Bearer smoke-admin-token' \
  -H 'Content-Type: application/json' \
  --data '{"display_name":"Smoke OAuth","client_type":"confidential","redirect_uris":["https://client.example.test/callback"],"refresh_token_policy":"reuse"}')"
oauth_client_id="$(python3 -c 'import json,sys; data=json.load(sys.stdin); cid=str(data.get("client_id","")); assert cid.startswith("rcm-oauth-") and data.get("client_secret"); print(cid)' <<<"$oauth_created")"
oauth_deleted="$(curl --silent --show-error --fail --max-time 5 \
  -X DELETE "http://127.0.0.1:$port/api/v1/admin/oauth/clients/$oauth_client_id" \
  -H 'Authorization: Bearer smoke-admin-token')"
python3 -c 'import json,sys; data=json.load(sys.stdin); assert data.get("deleted") is True' <<<"$oauth_deleted"
printf '{"health":"ok","initialize":"ok","tools":"ok","metrics":"ok","gemini_oauth":"ok","oauth_clients":"ok","implementation":"native","mcp":"http://127.0.0.1:%s/mcp"}\n' "$port"

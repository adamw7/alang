#!/bin/bash
# End-to-end test of the template, as a user meets it: a Coder server, the template pushed, a workspace created,
# used, stopped, started again and deleted, and another that clones a repository. Needs coder and docker on PATH; run it as a user other than root
# (Coder's built-in PostgreSQL refuses root) or set CODER_PG_CONNECTION_URL.
#
#   TEMPLATE   the template's directory (default: this one)
#   KEEP=1     leave the server and the workspace running, to look at them
set -euo pipefail

template="${TEMPLATE:-$(cd "$(dirname "$0")" && pwd)}"
tmp="$(mktemp -d)"
url=http://127.0.0.1:7080
export CODER_CONFIG_DIR="$tmp/cli" CODER_TELEMETRY_ENABLE=false

CODER_CONFIG_DIR="$tmp/server" CODER_CACHE_DIRECTORY="$tmp/cache" CODER_HTTP_ADDRESS=0.0.0.0:7080 \
  CODER_ACCESS_URL="$url" coder server > "$tmp/server.log" 2>&1 &
server=$!

finish() {
  status=$?
  if [ "$status" != 0 ]; then
    tail -n 30 "$tmp/server.log"
    for name in e2e clone; do docker exec "coder-admin-$name" sh -c 'tail -n 50 /tmp/coder-*.log' || true; done
  fi
  if [ "${KEEP:-}" = 1 ]; then echo "kept: $url, CODER_CONFIG_DIR=$CODER_CONFIG_DIR, server $server"; return; fi
  for name in e2e clone; do coder delete "$name" --yes > /dev/null 2>&1 || true; done
  kill "$server" 2> /dev/null || true
  wait "$server" || true
  rm -rf "$tmp"
}
trap finish EXIT

step() { printf '\n== %s\n' "$*"; }

# The workspace $1 is ready: every start script succeeded, and code-server answers its health check.
wait_ready() {
  for _ in $(seq 90); do
    state="$(coder list --output json | python3 -c '
import json, sys
for workspace in json.load(sys.stdin):
    if workspace["name"] != sys.argv[1]:
        continue
    for resource in workspace["latest_build"]["resources"]:
        for agent in resource.get("agents") or []:
            print(agent["lifecycle_state"], *(app["health"] for app in agent["apps"]))' "$1")"
    case "$state" in
      "ready healthy") echo "$state"; return ;;
      *error* | *timeout*) break ;;
    esac
    sleep 2
  done
  echo "the workspace $1 is not ready: $state" >&2
  return 1
}

# in_workspace NAME SCRIPT
in_workspace() { timeout 60 coder ssh "$1" -- "$2" < /dev/null; }

step "Coder server"
for _ in $(seq 90); do curl -fs --noproxy '*' "$url/healthz" > /dev/null && break; sleep 1; done
coder login "$url" --first-user-username admin --first-user-email admin@example.com \
  --first-user-full-name Admin --first-user-password 'e2e-Only-Passw0rd' --first-user-trial=false < /dev/null

step "Push the template and create a workspace"
coder templates push alang -d "$template" --variable cpus=1.5 --variable memory_mb=2048 --yes < /dev/null > "$tmp/push.log" 2>&1 || { cat "$tmp/push.log"; exit 1; }
coder create e2e --template alang --use-parameter-defaults --yes < /dev/null > "$tmp/create.log" 2>&1 \
  || { cat "$tmp/create.log"; exit 1; }
wait_ready e2e
test "$(docker inspect -f '{{.HostConfig.NanoCpus}} {{.HostConfig.Memory}}' coder-admin-e2e)" = "1500000000 2147483648"

step "Use it"
in_workspace e2e 'set -ex
  test "$PWD" = "$HOME/alang-project"
  alang version
  alang fmt bill.al --check
  alang test bill.al
  test "$(alang run bill.al)" = "[334, 333, 333]"
  alang build bill.al -o /tmp/bill.c
  cc -std=c99 /tmp/bill.c -lm -o /tmp/bill
  test "$(/tmp/bill)" = "[334, 333, 333]"
  test -s AGENTS.md
  python3 - << "PY"
import json, subprocess
server = json.load(open(".mcp.json"))["mcpServers"]["alang"]
request = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/list"}) + "\n"
out = subprocess.run([server["command"], *server["args"]], input=request, capture_output=True, text=True, check=True).stdout
assert json.loads(out)["result"]["tools"][0]["name"] == "split_bill", out
PY
  /tmp/code-server/bin/code-server --list-extensions | grep -qx adamw7.alang
  grep -q "workspace.trust.startupPrompt.*always" ~/.local/share/code-server/User/settings.json
  test -n "$GIT_AUTHOR_NAME"
  echo "// mine" >> bill.al
  touch ~/.alang/not-reinstalled'

step "Stop and start it: the files are kept, and the same release is not downloaded again"
coder stop e2e --yes < /dev/null > /dev/null
coder start e2e --yes < /dev/null > /dev/null
wait_ready e2e
in_workspace e2e 'set -ex
  grep -qx "// mine" bill.al
  test -e ~/.alang/not-reinstalled
  alang test bill.al
  /tmp/code-server/bin/code-server --list-extensions | grep -qx adamw7.alang'

step "A workspace that clones a repository"
coder create clone --template alang --parameter git_repo=https://github.com/adamw7/alang --use-parameter-defaults --yes \
  < /dev/null > "$tmp/create.log" 2>&1 || { cat "$tmp/create.log"; exit 1; }
wait_ready clone
in_workspace clone 'set -ex
  test "$PWD" = "$HOME/alang-project"
  test "$(git remote get-url origin)" = https://github.com/adamw7/alang
  test ! -e bill.al
  alang check examples/tally.al'

if [ "${KEEP:-}" != 1 ]; then
  step "Delete them"
  for name in e2e clone; do coder delete "$name" --yes < /dev/null > /dev/null; done
  test -z "$(docker ps -aq --filter name=coder-admin-)"
fi
step "passed"

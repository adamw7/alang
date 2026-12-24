#!/bin/bash
# Runs at each start of a workspace (main.tf): installs ALang, creates the starter project the first time, and
# adds the VS Code extension to code-server. The home directory is kept between starts.
#
#   ALANG_VERSION   a release tag such as 0.9.0 (empty: the latest release)
#   ALANG_PROJECT   the starter project's directory; left alone once it exists
#   CODE_SERVER     the code-server command to add the extension to
set -euo pipefail

project="${ALANG_PROJECT:-$HOME/alang-project}"
code_server="${CODE_SERVER:-/tmp/code-server/bin/code-server}"
export PATH="$HOME/.local/bin:$PATH"

installed() { "$HOME/.local/bin/alang" version 2> /dev/null | cut -d ' ' -f 2; }

# A pinned version is downloaded once; the latest at each start. Without the network, what is there still works.
if [ -z "${ALANG_VERSION:-}" ] || [ "$(installed || true)" != "$ALANG_VERSION" ]; then
  if ! curl -fsSL --retry 3 https://raw.githubusercontent.com/adamw7/alang/main/install.sh | sh; then
    installed > /dev/null || { echo "ALang could not be installed" >&2; exit 1; }
    echo "ALang could not be updated; keeping $(installed)" >&2
  fi
fi
version="$(installed)"

if [ ! -e "$project" ]; then
  mkdir -p "$project"
  cd "$project"
  cat > bill.al << 'AL'
/// Splits a bill evenly; the remainder goes to the first payers.
tool fn split_bill(total_cents: i64, people: i64) -> list[i64; 16]
    requires total_cents >= 0
    requires people > 0 and people <= 16
{
    var shares: list[i64; 16] = [];
    for i in 0..people {
        var share: i64 = total_cents / people;
        if i < total_cents % people {
            share += 1;
        }
        push(mut shares, share);
    }
    return shares;
}

fn main() {
    print(split_bill(1000, 3));
}

test "shares add up to the total" {
    let shares: list[i64; 16] = split_bill(1001, 4);
    var sum: i64 = 0;
    for s in shares {
        sum += s;
    }
    assert sum == 1001;
}
AL
  # For coding agents: the tool over MCP, and the guide to writing ALang (a link, so it matches the toolchain).
  cat > .mcp.json << 'JSON'
{"mcpServers": {"alang": {"command": "alang", "args": ["serve", "bill.al", "--watch"]}}}
JSON
  ln -s "$HOME/.alang/AGENTS.md" AGENTS.md
  git init -q -b main
fi

# The extension is not in a marketplace, so its .vsix (a zip) is packed from the sources of the same release.
vsix="$HOME/.cache/alang/alang-$version.vsix"
if [ ! -f "$vsix" ]; then
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  curl -fsSL --retry 3 "https://codeload.github.com/adamw7/alang/tar.gz/refs/tags/$version" \
    | tar -xz -C "$tmp" --strip-components=3 --wildcards '*/editors/vscode'
  mkdir -p "$(dirname "$vsix")"
  python3 - "$tmp" "$vsix.new" << 'PY'
import pathlib, sys, zipfile

source = pathlib.Path(sys.argv[1])
with zipfile.ZipFile(sys.argv[2], "w", zipfile.ZIP_DEFLATED) as vsix:
    for path in sorted(source.rglob("*")):
        name = path.relative_to(source)
        if path.is_file() and name.parts[0] not in ("test", "scripts"):
            vsix.write(path, f"extension/{name}")
PY
  mv "$vsix.new" "$vsix"
fi

# The code-server module installs code-server in a script of its own, at the same time as this one: wait until
# it runs, not only until the file is there.
code_server_runs() { "$code_server" --version > /dev/null 2>&1; }
for _ in $(seq 150); do
  code_server_runs && break
  sleep 2
done
if code_server_runs; then
  "$code_server" --install-extension "$vsix" --force
else
  echo "no code-server at $code_server; in another VS Code, install $vsix" >&2
fi

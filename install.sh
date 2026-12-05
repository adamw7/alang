#!/bin/sh
# Installs the ALang toolchain from the latest GitHub release:
#
#   curl -fsSL https://raw.githubusercontent.com/adamw7/alang/main/install.sh | sh
#
# On Linux (x64, arm64) and macOS (arm64) it installs the native binary, which needs no Java. Anywhere else it
# installs the release archive with the jar, which needs Java 25 or newer. Either way the download is checked
# against the release's SHA256SUMS, unpacked into ALANG_HOME and linked as ALANG_BIN_DIR/alang. With cosign
# (https://docs.sigstore.dev/cosign/system_config/installation/) on PATH, SHA256SUMS is checked first against
# its Sigstore signature, which only this repository's release workflow can make: so a download that matches
# is what that workflow published, not only what sits beside the checksums. Every download goes over HTTPS with
# TLS 1.3 or newer: an older TLS version, plain HTTP, or a redirect to either is refused.
#
# Settings, as environment variables:
#   ALANG_VERSION   a release tag such as 0.7.0 (default: the latest release)
#   ALANG_HOME      where the toolchain goes (default: ~/.alang)
#   ALANG_BIN_DIR   where the `alang` link goes, a directory on PATH (default: ~/.local/bin)
#   ALANG_JAR=1     install the jar archive even where a native binary exists
#   ALANG_DOWNLOAD_URL  where the releases are (default: https://github.com/adamw7/alang/releases): an https://
#                   URL, or file:// for a copy on this machine
#   ALANG_VERIFY    1: refuse to install unless the signature of SHA256SUMS is verified (needs cosign);
#                   0: do not check it; auto (default): check it when cosign is on PATH
#   ALANG_MODIFY_PATH  1: add ALANG_BIN_DIR to PATH in the shell's startup file, without asking; 0: never;
#                   auto (default): ask, when there is a terminal to ask on, if ALANG_BIN_DIR is not on PATH
set -eu

REPO="adamw7/alang"
BASE="${ALANG_DOWNLOAD_URL:-https://github.com/$REPO/releases}"
HOME_DIR="${ALANG_HOME:-$HOME/.alang}"
BIN_DIR="${ALANG_BIN_DIR:-$HOME/.local/bin}"

say() { printf 'alang: %s\n' "$*" >&2; }
fail() { say "$*"; exit 1; }

modify="${ALANG_MODIFY_PATH:-auto}"
case "$modify" in
  0 | 1 | auto) ;;
  *) fail "ALANG_MODIFY_PATH is 0, 1 or auto, found $modify" ;;
esac

case "$BASE" in
  https://* | file://*) ;;
  *) fail "ALANG_DOWNLOAD_URL must be an https:// URL (or file:// for a copy on this machine), found $BASE" ;;
esac

# fetch URL FILE: downloads URL into FILE. An https:// URL only over TLS 1.3 or newer, redirects included.
if command -v curl > /dev/null 2>&1; then
  fetch() {
    case "$1" in
      https://*) ;;
      *) curl -fsSL --retry 3 -o "$2" "$1"; return ;;
    esac
    # Exit status 4 (or 2, from a curl too old to know the option): this curl cannot require TLS 1.3, as
    # macOS's, built on LibreSSL, cannot. Then each connection's version is read from its verbose output instead.
    status=0
    curl -fsSL --retry 3 --proto '=https' --proto-redir '=https' --tlsv1.3 -o "$2" "$1" 2> "$2.err" || status=$?
    case "$status" in
      0) rm -f "$2.err" ;;
      2 | 4) rm -f "$2.err"; fetch_checked "$1" "$2" ;;
      *) cat "$2.err" >&2; rm -f "$2.err"; return "$status" ;;
    esac
  }
  fetch_checked() {
    rm -f "$2"
    status=0
    curl -fsSLv --retry 3 --proto '=https' --proto-redir '=https' -o "$2" "$1" 2> "$2.log" || status=$?
    if [ "$status" != 0 ]; then
      grep '^curl:' "$2.log" >&2 || true
      rm -f "$2.log"
      return "$status"
    fi
    # One line per TLS connection: "* SSL connection using TLSv1.3 / ...". Any older version, or none, is refused.
    versions="$(sed -n 's/^\* SSL connection using \([^ ]*\).*/\1/p' "$2.log" | tr '\n' ' ')"
    versions="${versions% }"
    rm -f "$2.log"
    ok=0
    for v in $versions; do
      case "$v" in
        TLSv1.[3-9] | TLSv[2-9]*) ok=1 ;;
        *) ok=0; break ;;
      esac
    done
    if [ "$ok" != 1 ]; then
      rm -f "$2"
      say "refusing $1: it did not come over TLS 1.3 or newer (negotiated: ${versions:-unknown});" \
        "install a curl that supports --tlsv1.3, or use: pip install alang-toolchain"
      return 1
    fi
  }
elif command -v wget > /dev/null 2>&1; then
  fetch() {
    case "$1" in
      https://*) ;;
      *) wget -q -O "$2" "$1"; return ;;
    esac
    status=0
    wget -q --https-only --secure-protocol=TLSv1_3 -O "$2" "$1" || status=$?
    if [ "$status" != 0 ]; then
      say "wget could not download $1 over TLS 1.3 (an older wget may not support --secure-protocol=TLSv1_3)"
      return "$status"
    fi
  }
else
  fail "needs curl or wget"
fi

sha256() {
  if command -v sha256sum > /dev/null 2>&1; then sha256sum "$1" | cut -d ' ' -f 1
  elif command -v shasum > /dev/null 2>&1; then shasum -a 256 "$1" | cut -d ' ' -f 1
  else fail "needs sha256sum or shasum to check the download"
  fi
}

# The platform, as the release names its native archives.
os="$(uname -s)"
arch="$(uname -m)"
case "$os" in
  Linux) os=linux ;;
  Darwin) os=macos ;;
  *) os="" ;;
esac
case "$arch" in
  x86_64 | amd64) arch=x64 ;;
  aarch64 | arm64) arch=arm64 ;;
  *) arch="" ;;
esac
platform=""
case "$os-$arch" in
  linux-x64 | linux-arm64 | macos-arm64) platform="$os-$arch" ;;
esac
# The Linux binaries need glibc 2.35 or newer; with another C library, or an older one, use the jar.
if [ "$os" = linux ] && [ -n "$platform" ]; then
  glibc="$(getconf GNU_LIBC_VERSION 2> /dev/null | cut -d ' ' -f 2 || true)"
  major="${glibc%%.*}"
  minor="${glibc#*.}"
  minor="${minor%%.*}"
  case "$major.$minor" in
    *[!0-9.]* | . | *..*) platform="" ;;
    *) if [ "$major" -lt 2 ] || { [ "$major" -eq 2 ] && [ "$minor" -lt 35 ]; }; then platform=""; fi ;;
  esac
  [ -n "$platform" ] || say "no glibc 2.35 or newer here (found: ${glibc:-none}); installing the jar, which needs Java"
fi
[ "${ALANG_JAR:-}" = 1 ] && platform=""

if [ -n "${ALANG_VERSION:-}" ]; then
  url="$BASE/download/$ALANG_VERSION"
else
  url="$BASE/latest/download"
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT INT TERM

fetch "$url/SHA256SUMS" "$tmp/SHA256SUMS" || fail "cannot download $url/SHA256SUMS"

# The signature of SHA256SUMS, by Sigstore's keyless signing: a certificate that GitHub issued to the release
# workflow of this repository, run for a tag (or by hand, from main), and logged in Sigstore's transparency log.
verify="${ALANG_VERIFY:-auto}"
case "$verify" in
  0 | 1 | auto) ;;
  *) fail "ALANG_VERIFY is 0, 1 or auto, found $verify" ;;
esac
if [ "$verify" != 0 ]; then
  identity="^https://github\\.com/$REPO/\\.github/workflows/release\\.yml@refs/(tags/[^/]+|heads/main)\$"
  if ! command -v cosign > /dev/null 2>&1; then
    [ "$verify" = 1 ] && fail "ALANG_VERIFY=1 needs cosign on PATH: https://docs.sigstore.dev/cosign/system_config/installation/"
    say "cosign is not on PATH: the download is checked against SHA256SUMS, but SHA256SUMS is not checked against its signature"
  elif ! fetch "$url/SHA256SUMS.sigstore.json" "$tmp/SHA256SUMS.sigstore.json" 2> /dev/null; then
    [ "$verify" = 1 ] && fail "the release has no SHA256SUMS.sigstore.json, the signature that ALANG_VERIFY=1 asks for"
    say "the release has no signature (SHA256SUMS.sigstore.json): SHA256SUMS is not checked against one"
  else
    why="$(cosign verify-blob --bundle "$tmp/SHA256SUMS.sigstore.json" --certificate-identity-regexp "$identity" \
      --certificate-oidc-issuer https://token.actions.githubusercontent.com "$tmp/SHA256SUMS" 2>&1)" \
      || fail "SHA256SUMS is not signed by the release workflow of $REPO, so nothing is installed: $why"
    say "SHA256SUMS is signed by the release workflow of $REPO"
  fi
fi
if [ -n "$platform" ]; then
  file="alang-$platform.tar.gz"
  grep -q " $file\$" "$tmp/SHA256SUMS" || { say "the release has no $file; installing the jar, which needs Java"; platform=""; }
fi
if [ -z "$platform" ]; then
  # The jar's archive is named by its version: alang-0.7.0.tar.gz.
  file="$(sed -n 's/^[0-9a-f]*  *\(alang-[0-9][^ ]*\.tar\.gz\)$/\1/p' "$tmp/SHA256SUMS" | head -n 1)"
  [ -n "$file" ] || fail "the release lists no archive in SHA256SUMS"
  command -v java > /dev/null 2>&1 || say "warning: java is not on PATH; the toolchain needs Java 25 or newer"
fi

say "downloading $file"
fetch "$url/$file" "$tmp/$file" || fail "cannot download $url/$file"
want="$(grep " $file\$" "$tmp/SHA256SUMS" | cut -d ' ' -f 1)"
got="$(sha256 "$tmp/$file")"
[ "$want" = "$got" ] || fail "$file does not match its checksum in SHA256SUMS (expected $want, got $got)"

mkdir -p "$tmp/unpacked"
tar -xzf "$tmp/$file" -C "$tmp/unpacked"
top="$(ls "$tmp/unpacked")"
[ -x "$tmp/unpacked/$top/bin/alang" ] || fail "$file has no bin/alang"

# Replaces an earlier install whole, so no file of an older version is left behind; a directory that holds
# anything else is left alone.
if [ -e "$HOME_DIR" ] && ! { [ -f "$HOME_DIR/AGENTS.md" ] && [ -e "$HOME_DIR/bin/alang" ]; }; then
  fail "$HOME_DIR exists and is not an ALang install; set ALANG_HOME to another directory"
fi
mkdir -p "$(dirname "$HOME_DIR")"
rm -rf "$HOME_DIR.new"
mv "$tmp/unpacked/$top" "$HOME_DIR.new"
rm -rf "$HOME_DIR"
mv "$HOME_DIR.new" "$HOME_DIR"
mkdir -p "$BIN_DIR"
ln -sf "$HOME_DIR/bin/alang" "$BIN_DIR/alang"

say "installed $("$BIN_DIR/alang" version 2> /dev/null || echo "$file") in $HOME_DIR, linked as $BIN_DIR/alang"

# The startup file of the user's login shell, and the line that puts BIN_DIR on PATH there.
profile_line() {
  case "${SHELL:-}" in
    */zsh) rc="${ZDOTDIR:-$HOME}/.zshrc"; line="export PATH=\"$BIN_DIR:\$PATH\"" ;;
    */bash)
      if [ "$os" = macos ]; then rc="$HOME/.bash_profile"; else rc="$HOME/.bashrc"; fi
      line="export PATH=\"$BIN_DIR:\$PATH\"" ;;
    */fish) rc="$HOME/.config/fish/conf.d/alang.fish"; line="fish_add_path --path \"$BIN_DIR\"" ;;
    *) rc="$HOME/.profile"; line="export PATH=\"$BIN_DIR:\$PATH\"" ;;
  esac
  now="$line"
}
case "$BIN_DIR" in
  # A directory whose name the shell would read differently inside double quotes is left to the user.
  *[\"\\\`\$]*) modify=0 ;;
esac
case ":$PATH:" in
  *":$BIN_DIR:"*) ;;
  *)
    profile_line
    marker="# added by the ALang installer"
    if [ -f "$rc" ] && grep -qF "$line" "$rc"; then
      say "$rc already puts $BIN_DIR on PATH; open a new shell, or run: $now"
    else
      if [ "$modify" = auto ]; then
        modify=0
        # Under curl ... | sh, stdin is the script, so the question goes to the terminal itself.
        if [ -t 2 ] && (: < /dev/tty) 2> /dev/null; then
          printf 'alang: add %s to PATH in %s? [Y/n] ' "$BIN_DIR" "$rc" >&2
          answer=""
          read -r answer < /dev/tty || answer=n
          case "$answer" in
            "" | [Yy] | [Yy][Ee][Ss]) modify=1 ;;
          esac
        fi
      fi
      if [ "$modify" = 1 ]; then
        mkdir -p "$(dirname "$rc")"
        printf '\n%s\n%s\n' "$marker" "$line" >> "$rc"
        say "added $BIN_DIR to PATH in $rc; open a new shell, or run: $now"
      else
        say "add $BIN_DIR to your PATH: $now (or rerun with ALANG_MODIFY_PATH=1)"
      fi
    fi
    ;;
esac
say "agents start with $HOME_DIR/AGENTS.md"

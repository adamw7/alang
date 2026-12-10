# ALang

[![CI](https://github.com/adamw7/alang/actions/workflows/ci.yml/badge.svg)](https://github.com/adamw7/alang/actions/workflows/ci.yml)

**An agent-first programming language, secure by construction: no heap, fully deterministic, always
terminates.** A small, statically typed language that AI agents write and hosts run safely. Security comes
first: the tools an agent writes cannot corrupt memory, hang, or reach files, the network or other processes;
a key they hold cannot reach the model that calls them; and a web page they read cannot choose what they do
next. The checker enforces each of these before the program runs ([security model](docs/SECURITY.md)). The
parser is generated from one ANTLR 4 grammar, [`grammar/ALang.g4`](grammar/ALang.g4).

Demos (under 2 minutes each, narrated, all output real): [docs/demo/demo.mp4](docs/demo/demo.mp4) shows
Claude Code writing, checking, fixing, testing and calling an ALang tool;
[docs/demo/why.mp4](docs/demo/why.mp4) sets six bugs that JavaScript, C and Python let through beside the
same programs in ALang. `docs/demo/make_*.js` re-render them.

```alang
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
```

```
$ bin/alang run bill.al
[334, 333, 333]
$ bin/alang call bill.al split_bill '{"total_cents": 1000, "people": 3}'
{"ok": true, "result": [334, 333, 333], "stdout": "", "steps": 16}
```

## Get started

```sh
curl -fsSL https://raw.githubusercontent.com/adamw7/alang/main/install.sh | sh   # Linux, macOS; details below
cd ~/.alang/examples
alang run hello.al
alang run expenses.al < expenses.in      # sum a CSV per category
alang test expenses.al
alang call expenses.al summarize '{"csv": "date,category,amount\n2026-01-02,food,12.50"}'
echo '{"jsonrpc": "2.0", "id": 1, "method": "skills/list"}' | alang serve expenses.al --skills skills/summarizing-expenses
                                         # MCP: the tool, a skill that says how to use it, and
                                         # skill://alang/SKILL.md, how to write ALang
```

Then hand your agent [AGENTS.md](AGENTS.md) (installed as `~/.alang/AGENTS.md`) and ask it for a tool; serve
what it writes to any MCP client with `alang serve prog.al`, and the [skills](#skills-instructions-that-ship-with-the-tools)
that say how to use it with `--skills` ([how](#tools-in-an-agent-host)). The server hands over AGENTS.md too, as
the [built-in skill](#the-built-in-skill-how-to-write-alang) `skill://alang/SKILL.md`, so an agent connected to
it can also write and fix ALang.

## Why

| Property | How |
|----------|-----|
| **Safe to run** | Tools take JSON in and give JSON out, within a deterministic step budget (backed by `--timeout`); they reach nothing but the `host fn`s their host chooses to answer. |
| **Keeps secrets** | A key, password or token is a `Secret<T>`: a tool can pass it to the host and check or sign with it, but the checker rejects every way it could reach the calling model (printing, comparing, returning it), and records, traps and the debugger show it redacted. |
| **Resists prompt injection** | A web page or email a host fn fetches is `untrusted`: the checker follows it through the program and rejects every path by which it could choose an argument of another host fn (where an email goes, which URL is fetched next) unless that parameter is declared `untrusted` too. |
| **No heap** | Every type has a compile-time size; no pointers, `null` or allocator, so no buffer overflow or use after free. `alang check` bounds each entry point's worst-case memory (8 MiB budget by default). |
| **Always terminates** | No recursion; every `while` states a `limit`. |
| **Deterministic** | No clock, randomness, environment, threads or I/O but `print`; input arrives whole, and outside data only as the replies to `host fn` calls, which are recorded and can be replayed. No undefined behavior: overflow, bad indexes and conversions trap with fixed codes. Floats are correctly rounded, `sin`/`exp`/`pow` included. Tests compare the C backend byte for byte with the interpreter under gcc and clang, `-O0` to `-O3`, and across locales. |
| **Easy for agents** | One way to do things, explicit types, no precedence puzzles, no shadowing. Every diagnostic has a stable code, location and fix hint, also as JSON. Built-in `test` blocks and `requires`/`ensures` contracts. |
| **Ships its own instructions** | `alang serve` serves [Agent Skills](https://agentskills.io) beside the tools over MCP: the built-in `skill://alang/SKILL.md`, so the agent that calls them can also write and fix ALang, and with `--skills` your own, so it learns when and how to call them. |
| **Runs anywhere** | A JVM interpreter and a C99 backend emitting heap-free, stdio-free C. |

[docs/COMPARISON.md](docs/COMPARISON.md) compares these with Python, JavaScript, Go, Rust, C and Java.

## Security

ALang runs code an agent wrote, on input another agent sends, next to data a third party wrote, so every
guarantee is in the language and its runtime, not in a review step:

- **Checked before it runs.** Leaking a `Secret` (E0801), letting `untrusted` text reach a host fn's argument
  (E0803), recursion (E0401), a stack past its budget (E0402) and a tampered package (E0706) are errors from
  `alang check`, each with a hint to fix it.
- **Bounded when it runs.** Bad indexes, full collections and overflow trap; every loop has a limit and every
  call a step budget; regular expressions run in linear time. A trap, a host call's record, a failing host
  command's message and the debugger never show a secret.
- **Two escape hatches, easy to find.** `declassify(s)` and `trust(x)` are the only ways around those checks:
  `grep -rn 'declassify(\|trust(' *.al` starts a review.
- **Served carefully.** `alang serve --http` listens on loopback alone without a token, refuses DNS rebinding,
  compares tokens in constant time and speaks TLS 1.3 or newer, with a post-quantum key exchange first where Java
  has it ([below](#post-quantum-readiness)); host commands run as argument lists, never through a shell.
- **Shipped signed.** Releases carry a Sigstore signature of their checksums, made by the release workflow, which
  [install.sh](install.sh) checks with cosign.

[docs/SECURITY.md](docs/SECURITY.md) has the threat model, its limits and how to report a vulnerability
privately.

### Post-quantum readiness

A large enough quantum computer would break RSA and elliptic curves, and traffic recorded today could be decrypted
then ("harvest now, decrypt later"). Hashes and symmetric keys only lose half their strength, which leaves SHA-256
enough:

- **Programs need no change.** The language has no public-key cryptography: `sha256`, `hmac_sha256` and
  `secret_eq` are symmetric, in the interpreter and the C backend alike.
- **Package pins and release checksums** are SHA-256, and stay sound.
- **`alang serve --tls-cert`** puts the hybrid key exchange `X25519MLKEM768` (X25519 and ML-KEM, FIPS 203, at
  once) first whenever the Java running it has it, as from Java 27, and the classical ones after it for older
  clients; `SecP256r1MLKEM768` and `SecP384r1MLKEM1024` join it when the Java enables them too. The `"listening"` log line reports
  `"key_exchange"` and `"post_quantum"`, and warns when no post-quantum group is available. `--tls-pq-only`
  refuses clients without one, and refuses to start on a Java that has none:

  ```sh
  alang serve bill.al --http 0.0.0.0:8443 --token-file token.txt --tls-cert fullchain.pem --tls-key key.pem --tls-pq-only
  ```

- **Not yet:** Java 25 (upstream builds) and the native binaries (built with GraalVM 25) have no post-quantum key exchange. Until they
  move to Java 27, serve HTTPS with the jar on Java 27 or newer, or behind a proxy that offers `X25519MLKEM768`
  (nginx or HAProxy on OpenSSL 3.5, Caddy 2.10). Certificates and the release's Sigstore signature are still RSA or
  elliptic-curve; a quantum computer could forge them only once it exists, so they can move later, when CAs and
  Sigstore offer ML-DSA.

[docs/SECURITY.md](docs/SECURITY.md#post-quantum-cryptography) lists every use of cryptography and where it stands.

## Install

```sh
pip install alang-toolchain                                                      # any OS with Python 3.9+
curl -fsSL https://raw.githubusercontent.com/adamw7/alang/main/install.sh | sh   # Linux, macOS
```

`pip` installs the `alang` command and a Python module ([below](#embedding-in-a-python-host)). Linux x64/arm64
(glibc 2.35+), Apple-silicon macOS and Windows x64 get the native binary; elsewhere the jar, which needs Java
25+ (`pip install "alang-toolchain[java]"` brings a Java runtime too). With Java, `bin/alang` starts about a
third faster from the second run on: the first writes an AOT cache of the JVM's start-up, one per JVM
(`target/` in a checkout, `~/.cache/alang` for a release archive; `ALANG_NO_AOT=1` turns it off).

It installs into `~/.alang` and links `~/.local/bin/alang`; when that directory is not on PATH, it asks to add
it in your shell's startup file (`ALANG_MODIFY_PATH=1` adds it without asking, `0` never). It downloads only
over HTTPS with TLS 1.3 or newer (redirects included), and verifies downloads against `SHA256SUMS`, and, with
[cosign](https://docs.sigstore.dev/cosign/system_config/installation/) on PATH, `SHA256SUMS` against its
Sigstore signature by the release workflow (`ALANG_VERIFY=1` refuses to install without that check;
`ALANG_HOME`, `ALANG_BIN_DIR`, `ALANG_VERSION` override; see [install.sh](install.sh)).

Without cosign the installer says `cosign is not on PATH`: the download is still checked against `SHA256SUMS`,
which catches a broken or altered file, but not a release whose checksums were altered too. To check that
yourself, with the files from the [release](https://github.com/adamw7/alang/releases/latest) in one directory
(releases after 0.7.0 carry `SHA256SUMS.sigstore.json`):

```sh
cosign verify-blob --bundle SHA256SUMS.sigstore.json \
  --certificate-identity-regexp '^https://github\.com/adamw7/alang/\.github/workflows/release\.yml@refs/(tags/[^/]+|heads/main)$' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com SHA256SUMS
grep ' alang-linux-x64.tar.gz$' SHA256SUMS | sha256sum -c    # your archive; on macOS: shasum -a 256 -c
```

Or unpack `alang-VERSION.tar.gz`/`.zip` from the [latest release](https://github.com/adamw7/alang/releases/latest)
(Java 25+): `bin/alang` (`bin\alang.cmd` on Windows, where JSON arguments are best passed on stdin:
`alang call prog.al tool - < args.json`), `lib/alang.jar`, AGENTS.md, docs and examples. Releases also carry
native binaries (`alang-{linux-x64,linux-arm64,macos-arm64}.tar.gz`, `alang-windows-x64.zip`), the runnable jar,
and AGENTS.md at <https://github.com/adamw7/alang/releases/latest/download/AGENTS.md>. For JVM hosts the jar is
in GitHub Packages as `io.github.adamw7:alang`.

For VS Code, [editors/vscode](editors/vscode) adds highlighting, `alang check` diagnostics with quick fixes,
formatting, builtin hovers, and Run / Run test / Debug lenses. Any other editor that speaks the Language
Server Protocol (Neovim, Helix, Emacs, Zed, ...) runs `alang lsp`: diagnostics as you type, go to definition,
find references, rename across the files a program imports, an outline and hovers. In Neovim, for example:

```lua
vim.filetype.add({extension = {al = 'alang'}})
vim.lsp.config('alang', {cmd = {'alang', 'lsp'}, filetypes = {'alang'}, root_markers = {'alang.json', '.git'}})
vim.lsp.enable('alang')
```

## Quick start

In a clone, `bin/alang` builds the jar itself (JDK 25+ and Maven 3.9+). A C compiler is needed only for `build`.

```sh
bin/alang run examples/hello.al
bin/alang test examples/rpn_calculator.al
bin/alang check examples/maze_bfs.al --memory
bin/alang tools examples/text_tools.al
bin/alang call examples/inventory.al place_order '{"sku": "B-200", "quantity": 2}'
bin/alang build examples/shapes.al -o shapes.c && cc -std=c99 -O2 shapes.c -lm -o shapes && ./shapes
```

## Commands

| Command | Purpose |
|---------|---------|
| `check FILE [--json] [--memory]` | Type-check; diagnostics and the static memory bound |
| `run FILE` | Run `fn main()`; `fn main(input: str[N])` gets all of stdin |
| `test FILE [--filter TEXT]` | Run the `test` blocks (`test "..." traps R0006 { }` must trap; `test "..." prints "hi\n" { }` must print exactly that) |
| `cover FILE [--filter TEXT] [--min PERCENT]` | Run the tests and report the statements of the functions they run, and the blocks (branches, arms, loop bodies) they enter; the lines never run; `--min` fails below that share |
| `tools FILE` | JSON tool definitions for every `tool fn` |
| `call FILE TOOL [JSON \| -] [--timeout S]` | Call a tool; `-` reads the arguments from stdin; `--hosts FILE` or `--replay FILE` answers its host fns; `--approve NAMES` approves calls of `confirm` host fns |
| `fuzz FILE` | Call every tool, and a `main` that reads input, with arguments at their limits, then with changes of the inputs that reached new code; report each trap, with the smallest arguments found that hit it, and each result JSON cannot hold (`bad_result`) |
| `serve FILE [--watch] [--http ADDR] [--skills DIR] [--no-alang-skill]` | Serve every tool, the built-in skill `skill://alang/SKILL.md` and the skills in DIR, over MCP |
| `build FILE [-o out.c]` | Compile to heap-free C99 |
| `fix FILE [--write]` | Apply every diagnostic's mechanical `= fix:` |
| `fmt FILE [--write \| --check]` | Lay the file out the one way |
| `debug FILE [--break LOC]... [--test NAME \| --call TOOL] [--json]` | Debugger driven by commands on stdin ([SPEC.md §13](docs/SPEC.md#13-the-debugger)) |
| `doc FILE [-o FILE]` | The reference of the file's tools, functions, host fns, types and constants, as Markdown (`--json`: as data), from their `///` comments and signatures |
| `profile FILE [--test NAME \| --call TOOL JSON]` | Run `fn main` (or a test, or a tool call) and show, per function, its calls, its own steps and its steps with its callees' |
| `lsp` | A Language Server Protocol server on stdin and stdout: diagnostics, definition, references, rename, symbols, hover |
| `deps FILE [--lock]` | List the packages `alang.json` declares; `--lock` pins each to the SHA-256 of its files |
| `explain CODE \| --all \| --markdown` | Explain a diagnostic or trap code |
| `version`, `grammar` | Print the version, or the path of the ANTLR grammar |

Most commands take `--json`, `--max-steps N` and `--max-stack B`. Exit codes: `0` success, `1` errors,
traps or failing tests, `2` usage errors. `call` always answers in JSON; its error codes are `usage_error`,
`compile_error`, `bad_tool`, `bad_json`, `bad_arguments`, `bad_result`, `timeout` and the trap codes.

## Standard library

Builtins that work on any type and capacity, identically in the interpreter and the C backend
([SPEC.md §9](docs/SPEC.md#9-builtins-and-the-standard-library); the list is in [docs/STDLIB.md](docs/STDLIB.md)).
A user function takes any capacity with `_`: `fn total(xs: list[i64; _])`.

```alang
/// The distinct words of a text in alphabetical order, lower-cased: the first 32, of up to 16 bytes.
tool fn vocabulary(text: str[256]) -> list[str[16]; 32] {
    var unique: list[str[16]; 32] = [];
    for w in words(to_lower(text)) {
        if len(w) <= 16 and len(unique) < cap(unique) and not contains(unique, w) {
            push(mut unique, str[16](w));
        }
    }
    sort(mut unique);
    return unique;
}

fn main() {
    let line: str[64] = join(vocabulary("The cat saw the dog"), ", ");
    print(line);
}
```

```
$ bin/alang run vocabulary.al
cat, dog, saw, the
```

## Diagnostics built for agents

```
error[E0215]: a call with `mut` arguments must be its own statement or the whole right-hand side of let/var/assignment/return
 --> oops.al:4:15
  |
4 |         print(pop(mut stack));
  |               ^^^^^^^^^^^^^^
  = hint: store the result first: let value: i32 = pop(mut stack); then use `value`
```

`--json` gives each diagnostic's `code`, `message`, `line`, `column`, `source_line`, `hint` and, where the
change is mechanical, a `"fix"` with the edits (`alang fix --write` applies them). Habits from other
languages (`&&`, `x++`, `Color::Red`, `xs.len()`, `let x = 5`, ...) are answered with the ALang spelling.
A trap's hint names the fix where there is one, in the program's own names:

```
trap[R0004]: push to a full list (capacity 8)
  ...
  = hint: check `len(seen) < cap(seen)` before the push, give seen a capacity as large as its input can make it, or bound the input with `requires`
```

See [docs/ERRORS.md](docs/ERRORS.md).

## Tools in an agent host

`alang serve` speaks the [Model Context Protocol](https://modelcontextprotocol.io) over stdio, revision
2026-07-28 (stateless: no handshake, `server/discover`, `subscriptions/listen`) and the earlier ones that open
with `initialize`, back to 2024-11-05:

```json
{"mcpServers": {"bill": {"command": "/path/to/alang/bin/alang", "args": ["serve", "/path/to/bill.al"]}}}
```

Each `tool fn` is listed with its description, input and output schemas, and read-only, idempotent
annotations; a failing call returns an error result the model can act on. Beside the tools it serves the
[skill](#the-built-in-skill-how-to-write-alang) `skill://alang/SKILL.md`, how to write ALang. `--watch` serves each new version
that compiles and notifies the host. Up to four calls run at once (`--workers N`, `--max-queued N`), each
within its step budget and `--timeout`, cancellable with `notifications/cancelled`. A client that takes MCP
tasks (Claude Code does) gets a task for a call that runs longer than a second, and keeps working while it runs.

`--http` serves MCP's Streamable HTTP transport instead: sessionless for 2026-07-28 clients, whose long calls
and `subscriptions/listen` come back as event streams (closing one cancels it), and with sessions for older
ones (which hear no change notifications), bearer auth (`--token-file`;
without it, loopback only, open to every local process and user, and only to requests addressed to localhost or a
loopback address, against DNS rebinding), HTTPS with TLS 1.3 or newer (`--tls-cert`, `--tls-key`: PEM; post-quantum key exchange first on Java 27 or newer,
`--tls-pq-only` to require it), `/health`, Prometheus
`/metrics`, a JSON log line per request, call and reload, and graceful SIGTERM. A client has 30 seconds to send its
request (`JAVA_TOOL_OPTIONS=-Dsun.net.httpserver.maxReqTime=S` changes it, for the jar); a long call, once sent, is not cut off:

```sh
alang serve bill.al --http 0.0.0.0:8443 --token-file token.txt --tls-cert fullchain.pem --tls-key key.pem --workers 8
```

Details: [SPEC.md §10](docs/SPEC.md#10-tools-calling-alang-from-an-agent).

### Skills: instructions that ship with the tools

#### The built-in skill: how to write ALang

Every `alang serve` serves one skill of its own, `skill://alang/SKILL.md`, so that an agent connected to the
server can not only call the tools but also write, check, test, debug and serve ALang, without being handed
AGENTS.md some other way. Its `SKILL.md` is [AGENTS.md](AGENTS.md) under frontmatter that names it `alang` and
says when to use it (writing, fixing or reviewing a `.al` program or a tool fn, explaining a code such as E0215);
the files AGENTS.md and the specification link to come with it, at the same paths, so their links resolve:

```text
skill://alang/SKILL.md                 AGENTS.md, under its frontmatter
skill://alang/docs/STDLIB.md           the standard library, and familiar habits in ALang
skill://alang/docs/PATTERNS.md         patterns: generics, a work stack, input, contracts, packages
skill://alang/docs/SPEC.md             the language specification
skill://alang/docs/ERRORS.md           every diagnostic and trap code
skill://alang/examples/helpers.al      tested helpers AGENTS.md points to
skill://alang/examples/tally.al        an example the specification points to
skill://alang/grammar/ALang.g4         the grammar
```

```sh
$ echo '{"jsonrpc": "2.0", "id": 1, "method": "resources/read", "params": {"uri": "skill://alang/SKILL.md"}}' \
    | alang serve bill.al
{"jsonrpc": "2.0", "id": 1, "result": {"resultType": "complete", "contents": [{"uri": "skill://alang/SKILL.md",
"mimeType": "text/markdown", "text": "---\nname: alang\ndescription: \"Write, check, test, debug and serve ...
```

The files are those of the toolchain serving them, carried in its jar or native binary, so the guide always
matches the language the server runs. The server's `instructions` name the skill, so a client that does not
know the Skills extension still finds it as a resource. `--no-alang-skill` leaves it out, for a server whose
callers are only to call its tools; with no `--skills` either, the server then serves no skills at all.

#### Skills of your own

A tool's description says what one call does; a skill says how the tools go together for a task: which to
call, in what order, and what to do with the result. `alang serve --skills DIR` serves the
[Agent Skills](https://agentskills.io) in DIR beside the tools, by MCP's
[Skills extension](https://skills.extensions.modelcontextprotocol.io/) (`io.modelcontextprotocol/skills`),
so whoever installs the server gets both. A skill is a directory with a `SKILL.md`, whose YAML frontmatter
gives its `name` (the directory's name) and a `description` that says when to use it, and any files it refers
to. [examples/skills/summarizing-expenses](examples/skills/summarizing-expenses/SKILL.md) is one for
`expenses.al`; [examples/skills](examples/skills) holds others, one for each program it is about, served with
that program alone (`--skills examples/skills/quoting-orders` beside `orders.al`), so that no server offers a
skill for a tool it does not have:

```text
examples/skills/summarizing-expenses/
  SKILL.md               ---
                         name: summarizing-expenses
                         description: "Sum a CSV export of expenses per category with the summarize tool..."
                         ---
                         # Summarizing expenses
                         1. Get the rows into the CSV `summarize` takes: ...
  examples/request.md    a request and its result, which SKILL.md links to
```

```json
{"mcpServers": {"expenses": {"command": "/path/to/alang/bin/alang",
  "args": ["serve", "/path/to/expenses.al", "--skills", "/path/to/skills"]}}}
```

- `skills/list` gives each skill's frontmatter and every file with its SHA-256 and size; `skills/get` gives one.
  Its files are resources at `skill://summarizing-expenses/SKILL.md`, `.../examples/request.md`, read with
  `resources/read` and browsed with `resources/directory/read`. The server's instructions name the skills, so
  an agent whose client does not know the extension can still read them as resources.
- DIR may be one skill or a tree of them: `DIR/billing/refunds/SKILL.md` is `skill://billing/refunds/SKILL.md`.
  `--skills` may be given more than once. `skill://alang/` is the built-in skill's: a skill of yours there is
  refused unless `--no-alang-skill` makes room for it.
- Every file is read and checked at start, so a skill a client would refuse stops the server with the reason
  and the line: a `name` that is not its directory's, no `description`, more than 512 files or 16 MiB, a
  symbolic link. The frontmatter is sent as JSON, verbatim, so values that YAML parsers read differently
  must be quoted: `yes`, `010`, `2024-01-01`, and text holding `: ` (`description: "Use when: ..."`).
- `--watch` serves each change to the skills in DIR too, and tells a client over stdio. Over `--http` the server
  sends nothing of its own, so each skills result says it is not to be cached (`"ttlMs": 0`) instead.

## Reaching outside data

A `host fn` has no body: the host answers each call, with JSON. It is how a tool gets a price list, a database
row or a web page, while the rest of the program stays deterministic: every question and answer is recorded,
a test binds the host fn to a function of its own, and `fuzz` answers with values at their limits.

```alang
/// The price of an item in cents, or Option.None when it is not sold.
host fn price(sku: str[16]) -> Option<i64>
    ensures unwrap_or(result, 0) >= 0;

/// The total of the items that are sold.
tool fn total(skus: list[str[16]; 8]) -> i64 {
    var sum: i64 = 0;
    for s in skus {
        sum += unwrap_or(price(s), 0);
    }
    return sum;
}

fn fixed_prices(sku: str[16]) -> Option<i64> {
    return if sku == "tea" then Option.Some(350) else Option.None;
}

test "adds up the sold items" with price = fixed_prices {
    assert total(["tea", "gold", "tea"]) == 700;
}
```

```
$ cat hosts.json
{"price": {"command": ["python3", "price.py"]}}
$ alang call shop.al total '{"skus": ["tea", "gold"]}' --hosts hosts.json | tee report.json
{"ok": true, "result": 350, "host_calls": [{"fn": "price", "args": {"sku": "tea"}, "result": 350}, {"fn": "price", "args": {"sku": "gold"}, "result": null}], "stdout": "", "steps": 11}
$ alang call shop.al total '{"skus": ["tea", "gold"]}' --replay report.json   # the same report, with no host
```

Each call runs the command with `{"fn": "price", "args": {"sku": "tea"}}` on stdin and reads the JSON result
from stdout; `alang serve --hosts` does the same for an MCP client, which is told that such a tool reaches
outside data. Embedders pass a `Host` (`CallOptions.host`) or link `al_host` into the C build. See
[examples/orders.al](examples/orders.al) and [SPEC.md §10.1](docs/SPEC.md#101-host-functions).

### Secrets

What the caller must not see, such as the key of the API a host fn calls, is a `Secret<T>`. The program can hold it
and pass it on, but not reveal it: `print(key)`, `key == other`, `sha256(key)` or a tool that returns it is
E0801, and `key.value` is E0802. The host gets the real value; the report shows `{"secret": "redacted"}`.

```alang
/// The key of the forecast service, which the host keeps.
host fn api_key() -> Secret<str[64]>;
/// The forecast for a city, fetched with the key.
host fn forecast(city: str[32], key: Secret<str[64]>) -> Option<str[256]>;

/// Tomorrow's weather in a city.
tool fn weather(city: str[32]) -> str[256] {
    return unwrap_or(forecast(city, api_key()), "no forecast");
}

/// Whether a webhook's body carries the signature only the holder of the key can make: compared in constant time.
fn signed(key: Secret<str[64]>, body: str[1024], signature: str[64]) -> bool {
    return secret_eq(hmac_sha256(key, body), signature);
}

test "checks the signature" {
    let body: str[1024] = "The quick brown fox jumps over the lazy dog";
    assert signed(seal("key"), body, "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8");
}
```

```
$ alang call weather.al weather '{"city": "Oslo"}' --hosts hosts.json
{"ok": true, "result": "sunny", "host_calls": [{"fn": "api_key", "args": {}, "result": {"secret": "redacted"}}, {"fn": "forecast", "args": {"city": "Oslo", "key": {"secret": "redacted"}}, "result": "sunny"}], "stdout": "", "steps": 5}
```

`declassify(key)` reads a secret where that is meant, so a search finds every such place.
[SPEC.md §10.2](docs/SPEC.md#102-secrets) has the rules.

### Untrusted data

What someone other than the caller wrote, such as a fetched page or an email, is `untrusted`. It may hold
instructions, so it must not steer what the tool does: nothing computed from it may reach a host fn parameter that
is not marked `untrusted` (E0803), through any number of the program's own functions.

```alang
/// A web page, which anyone may have written.
host fn fetch(url: str[256]) -> untrusted Result<str[1024], str[64]>;
/// Sends an email: the address must be the program's or its caller's, the body may come from anywhere.
host fn send(to: str[64], body: untrusted str[1024]) -> bool;

/// Emails the page at url to the caller.
tool fn forward(url: str[256], to: str[64]) -> bool {
    return send(to, unwrap_or(fetch(url), ""));
}
```

A tool that lets the page pick the address, `return send(str[64](trim(page)), "hi");` after
`let page: str[1024] = unwrap_or(fetch(url), "");`, does not compile:

```
$ alang check mail.al
error[E0803]: `to` of host fn send takes no untrusted data, but this may come from the untrusted reply of fetch (line 13)
  --> mail.al:14:17
```

The same holds when the address goes through functions of the program first; the message names them.

To act on outside text, check it and map it to a value of the program's own (`match trim(page) { "yes" =>
Answer.Yes, _ => Answer.No }`); `trust(x)` vouches for it where that is intended. A tool that may return untrusted
text tells the calling model to treat it as data, not instructions.
[SPEC.md §10.3](docs/SPEC.md#103-untrusted-data) has the rules.

## Embedding in a JVM host

`alang.api` is the jar's one supported API:

```java
import alang.api.*;

Compilation c = Alang.compile(Path.of("bill.al"));
if (!c.ok()) {
    for (Diagnostic d : c.errors()) System.err.println(d + " (" + d.hint() + ")");
    return;
}
Program program = c.program();                            // immutable, thread-safe
String tools = program.toolsJson();                       // tool definitions for the model
CallResult r = program.call("split_bill", "{\"total_cents\": 1000, \"people\": 3}",
    CallOptions.defaults().maxSteps(1_000_000).timeoutMillis(2_000));
r.resultJson();   // [334, 333, 333]; r.toJson() is what `alang call` prints
```

A call never throws for what the model sends: every failure is a `CallResult` with an `errorCode()`.
`Alang.agentsGuide()` returns the whole guide for a system prompt: AGENTS.md, then docs/STDLIB.md and
docs/PATTERNS.md, which it links to.

## Embedding in a Python host

`pip install alang-toolchain` adds the `alang` module, which runs the toolchain in a subprocess:

```python
import alang

report = alang.check("bill.al")                   # `alang check --json` as a dict
if not report["ok"]:
    for d in report["diagnostics"]:
        print(d["code"], d["line"], d["message"], d["hint"])
tools = alang.tools("bill.al")                    # tool definitions for the model
r = alang.call("bill.al", "split_bill", {"total_cents": 1000, "people": 3})
r["result"]       # [334, 333, 333]; r is what `alang call` prints, parsed
alang.agents_md()                                 # the whole guide (AGENTS.md and its references) for a system prompt
alang.invoke("test", "bill.al")                   # any command, as a subprocess.CompletedProcess
```

Like `alang call`, `alang.call` returns failures as a reply with `"ok": False` and an `error` code; it
raises `alang.AlangError` only when the toolchain cannot start. [python/](python) builds the wheels.

## Tool results as TOON

[`harness/toon.py`](harness/toon.py) turns `alang call` JSON into [TOON](https://github.com/toon-format/spec)
for a model's prompt; it saves the most on long lists of structs:

```
$ bin/alang call words.al word_counts '{"text": "the cat saw the dog"}' | python3 harness/toon.py
ok: true
result[4]{word,count}:
  the,2
  cat,1
  saw,1
  dog,1
stdout: ""
steps: 113
```

## Documentation

- [AGENTS.md](AGENTS.md): the guide for agents writing ALang (start here)
- [docs/SPEC.md](docs/SPEC.md): the language specification
- [docs/ERRORS.md](docs/ERRORS.md): every diagnostic and trap code (generated)
- [docs/SECURITY.md](docs/SECURITY.md): the security model, what enforces each guarantee, and its limits
- [docs/COMPARISON.md](docs/COMPARISON.md): ALang beside other languages
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): C4 diagrams of the toolchain
- [examples/](examples), with [helpers.al](examples/helpers.al) for what the standard library leaves out
- [bench/](bench): do models write more correct tools in ALang or in Python?

Tests: `tests/run/` (golden `.out`, `.trap`, `.in`), `tests/errors/` (expected `.err`), `tests/stack/`
(memory bounds in C), `tests/examples/`. The integration tests in
[src/test/java/alang/it](src/test/java/alang/it) run the packaged `target/alang.jar` in processes of its own:
every example, the AGENTS.md loop from a first draft to C, tools over `call` and MCP (stdio and HTTP), host
commands and replays, the debugger and packages.

## Development

```sh
mvn verify                                    # all tests: conformance, docs, determinism, fuzzing, C backend, ArchUnit,
                                              # then integration tests on the packaged jar (src/test/java/alang/it)
mvn test -Dalang.fuzz=3000                    # longer fuzzing
mvn test-compile pitest:mutationCoverage      # mutation testing (weekly in CI)
python3 bench/bench.py selftest
python3 harness/test_toon.py
bin/alang explain markdown > docs/ERRORS.md   # regenerate the error catalog
```

CI runs on Linux, macOS and Windows with gcc and clang. To release, set the version in `pom.xml`, merge to
`main`, and publish a GitHub release with a new tag; [release.yml](.github/workflows/release.yml) re-runs CI,
then attaches the jar, archives, native binaries, AGENTS.md, `SHA256SUMS` and its Sigstore signature, and publishes to GitHub Packages.

**Dependencies:** do not introduce Spring (or any other application framework) into the compiler or its
tooling; keep the Java code plain and the dependency list short.

## Status

Version 0.7: host fns for outside data, with recorded and replayable calls; `Option` as `null` or its value in
JSON. Imports, vendored packages pinned by hash, generics, `Option`/`Result`, function values, tuples, maps, sets, slices, labelled
loops, nested patterns with guards, `if let`, `while let`, `let ... else`, patterns in `for`, the `?` operator on
`Option`/`Result`, `match` and `if` expressions, default parameters and
struct fields, struct update (`P(..p, x: 1)`), UTF-8 text, base-N text (`to_base`, `parse_i64(s, 16)`), bit
functions, wrapping/saturating arithmetic and bit-identical float functions.

## License

MIT, see [LICENSE](LICENSE).

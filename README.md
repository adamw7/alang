# ALang

[![CI](https://github.com/adamw7/alang/actions/workflows/ci.yml/badge.svg)](https://github.com/adamw7/alang/actions/workflows/ci.yml)

**An agent-first programming language, secure by construction: no heap, fully deterministic, always
terminates.** A small, statically typed language that AI agents write and hosts run safely. Its tools cannot
corrupt memory, hang, or reach files, the network or other processes; a key they hold cannot reach the calling
model; a web page they read cannot choose what they do next. The checker enforces this before the program runs
([security model](docs/SECURITY.md)). The parser is generated from one ANTLR 4 grammar,
[`grammar/ALang.g4`](grammar/ALang.g4).

Demos (narrated, about 2 minutes, real output): [docs/demo/demo.mp4](docs/demo/demo.mp4), Claude Code writing,
checking, fixing, testing, proving and calling an ALang tool; [docs/demo/why.mp4](docs/demo/why.mp4), six bugs
JavaScript, C and Python let through, beside the same programs in ALang. `docs/demo/make_*.js` re-render them.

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

**Contents:** [Get started](#get-started) · [Why](#why) · [Security](#security) · [Install](#install) ·
[Your first program](#your-first-program) · [The language at a glance](#the-language-at-a-glance) ·
[Commands](#commands) · [Diagnostics](#diagnostics-built-for-agents) ·
[Tools in an agent host](#tools-in-an-agent-host) · [Reaching outside data](#reaching-outside-data) ·
[Embedding](#embedding-in-a-jvm-host) · [Troubleshooting](#troubleshooting) · [Documentation](#documentation) ·
[Development](#development) · [Status](#status)

## Get started

```sh
curl -fsSL https://raw.githubusercontent.com/adamw7/alang/main/install.sh | sh   # Linux, macOS; details below
cd ~/.alang/examples
alang run hello.al
alang run expenses.al < expenses.in      # sum a CSV per category
alang test expenses.al
alang call expenses.al summarize '{"csv": "date,category,amount\n2026-01-02,food,12.50"}'
echo '{"jsonrpc": "2.0", "id": 1, "method": "skills/list"}' | alang serve expenses.al --skills skills/summarizing-expenses
                                         # MCP: the tool, a skill on using it, and
                                         # skill://alang/SKILL.md, how to write ALang
```

To learn it yourself: [Your first program](#your-first-program), [The language at a
glance](#the-language-at-a-glance), the [examples](examples/README.md). To have an agent write it: hand it
[AGENTS.md](AGENTS.md) (installed as `~/.alang/AGENTS.md`) and ask for a tool; `alang serve prog.al` serves the
result to any MCP client, along with AGENTS.md as the [built-in skill](#the-built-in-skill-how-to-write-alang).

## Why

| Property | How |
|----------|-----|
| **Safe to run** | JSON in, JSON out, within a deterministic step budget (backed by `--timeout`); `alang check` bounds the steps of each call before it is made. A tool reaches nothing but the `host fn`s its host answers. |
| **Keeps secrets** | A key is a `Secret<T>`: a tool can pass it to the host and check or sign with it; the checker rejects every way it could reach the model, and records, traps and the debugger redact it. |
| **Resists prompt injection** | A fetched page or email is `untrusted`: the checker rejects every path by which it could choose another host fn's argument (where an email goes, which URL is fetched next) unless that parameter is `untrusted` too. |
| **No heap** | Every type has a compile-time size; no pointers, `null` or allocator. `alang check` bounds each entry point's worst-case memory (8 MiB budget by default). |
| **Always terminates** | No recursion; every `while` states a `limit`. |
| **Deterministic** | No clock, randomness, environment, threads or I/O but `print`; input arrives whole, outside data only as recorded, replayable `host fn` replies. No undefined behavior: overflow, bad indexes and conversions trap with fixed codes. Floats are correctly rounded, `sin`/`exp`/`pow` included. The C backend matches the interpreter byte for byte under gcc and clang, `-O0` to `-O3`, across locales. |
| **Easy for agents** | One way to do things, explicit types, no precedence puzzles, no shadowing. Every diagnostic has a stable code, location and fix hint, also as JSON. Built-in `test` blocks and `requires`/`ensures` contracts. |
| **Ships its own instructions** | `alang serve` serves [Agent Skills](https://agentskills.io) over MCP: the built-in `skill://alang/SKILL.md` (how to write ALang) and, with `--skills`, your own (when and how to call the tools). |
| **Runs anywhere** | A JVM interpreter and a C99 backend emitting heap-free, stdio-free C. |

[docs/COMPARISON.md](docs/COMPARISON.md) compares these with Python, JavaScript, Go, Rust, C and Java.

## Security

Every guarantee lives in the language and runtime, not in a review step:

- **Checked before it runs.** Leaking a `Secret` (E0801), `untrusted` text reaching a host fn argument (E0803),
  recursion (E0401), a stack over budget (E0402), a tampered package (E0706) and an operation that would trap on
  every run, such as `a[3]` of a `[i64; 3]` or `n / 0` (E0901), are `alang check` errors. Likely bugs are warnings:
  a value never read, a comparison with one possible answer, a loop that never repeats (W0304 to W0315).
- **Bounded when it runs.** Bad indexes, full collections and overflow trap; every loop has a limit and every
  call a step budget, whose worst case `alang check` states before the call; regular expressions run in linear
  time. Traps, host call records and the debugger never show a secret.
- **Two escape hatches, easy to find.** `declassify(s)` and `trust(x)` are the only ways around those checks:
  `grep -rn 'declassify(\|trust(' *.al` starts a review.
- **Served carefully.** `alang serve --http` is loopback-only without a token, refuses DNS rebinding and speaks
  TLS 1.3+, post-quantum key exchange first on Java 27+; host commands never run through a shell.
- **Shipped signed.** Releases carry a Sigstore signature of their checksums, which [install.sh](install.sh)
  checks with cosign.

[docs/SECURITY.md](docs/SECURITY.md) has the threat model, its limits, [every use of
cryptography](docs/SECURITY.md#post-quantum-cryptography) (programs need no change for post-quantum safety) and
how to report a vulnerability privately.

## Install

```sh
pip install alang-toolchain                                                      # any OS with Python 3.9+
curl -fsSL https://raw.githubusercontent.com/adamw7/alang/main/install.sh | sh   # Linux, macOS
```

`pip` installs the `alang` command and a [Python module](#embedding-in-a-python-host). Until `alang-toolchain`
is on PyPI, install your platform's wheel from the [latest release](https://github.com/adamw7/alang/releases/latest)
(`pip install alang_toolchain-0.9.0-py3-none-manylinux_2_35_x86_64.whl`). Linux x64/arm64 (glibc 2.35+),
Apple-silicon macOS and Windows x64 get the native binary; elsewhere the `py3-none-any` wheel runs the jar on
Java 25+ (`pip install "alang-toolchain[java]"` brings one). On Java the launchers use an AOT start-up cache
(`ALANG_NO_AOT=1` turns it off) and the serial collector, keeping a run under about 80 MB
([details](docs/ARCHITECTURE.md)).

`install.sh` installs into `~/.alang`, links `~/.local/bin/alang` and offers to add that to PATH
(`ALANG_MODIFY_PATH=1` adds it without asking, `0` never; `ALANG_HOME`, `ALANG_BIN_DIR`, `ALANG_VERSION`
override). It downloads over HTTPS with TLS 1.3+ only, checks every file against `SHA256SUMS`, and, with
[cosign](https://docs.sigstore.dev/cosign/system_config/installation/) on PATH, `SHA256SUMS` against the release
workflow's Sigstore signature (`ALANG_VERIFY=1` requires it). Without cosign the checksums still catch a broken
or altered file, but not altered checksums. To verify by hand (releases after 0.7.0):

```sh
cosign verify-blob --bundle SHA256SUMS.sigstore.json \
  --certificate-identity-regexp '^https://github\.com/adamw7/alang/\.github/workflows/release\.yml@refs/(tags/[^/]+|heads/main)$' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com SHA256SUMS
grep ' alang-linux-x64.tar.gz$' SHA256SUMS | sha256sum -c    # your archive; on macOS: shasum -a 256 -c
```

Or unpack `alang-VERSION.tar.gz`/`.zip` from the [latest release](https://github.com/adamw7/alang/releases/latest)
(Java 25+): `bin/alang` (`bin\alang.cmd` on Windows, where JSON arguments are best passed on stdin:
`alang call prog.al tool - < args.json`), `lib/alang.jar`, AGENTS.md, docs and examples. Releases also carry
native binaries (`alang-{linux-x64,linux-arm64,macos-arm64}.tar.gz`, `alang-windows-x64.zip`), the jar, and
AGENTS.md at <https://github.com/adamw7/alang/releases/latest/download/AGENTS.md>. JVM hosts get the jar from
GitHub Packages as `io.github.adamw7:alang`.

Check with `alang version`; problems: [Troubleshooting](#troubleshooting).

### From a clone

`bin/alang` builds the jar on first use and whenever the sources change (JDK 25+, Maven 3.9+). Only `build`
needs a C compiler.

```sh
bin/alang run examples/hello.al
bin/alang test examples/rpn_calculator.al
bin/alang check examples/maze_bfs.al --memory
bin/alang tools examples/text_tools.al
bin/alang call examples/inventory.al place_order '{"sku": "B-200", "quantity": 2}'
bin/alang build examples/shapes.al -o shapes.c && cc -std=c99 -O2 shapes.c -lm -o shapes && ./shapes
```

[examples/README.md](examples/README.md) says what each example shows.

### Editors

[editors/vscode](editors/vscode) gives VS Code highlighting, diagnostics with quick fixes, formatting, hovers,
and Run / Run test / Debug lenses. Any LSP editor runs `alang lsp`: diagnostics as you type, definition,
references, rename across imports, outline, hovers. Neovim:

```lua
vim.filetype.add({extension = {al = 'alang'}})
vim.lsp.config('alang', {cmd = {'alang', 'lsp'}, filetypes = {'alang'}, root_markers = {'alang.json', '.git'}})
vim.lsp.enable('alang')
```

### Coder

[coder/](coder) is a [Coder](https://coder.com) workspace template: `alang`, VS Code in the browser with the
extension, and a starter project.

```sh
coder templates push alang -d coder
```

## Your first program

One tool, the way the toolchain expects: check, fix, test, fuzz, call. All output is real (long lines cut with
`...`). Save as `average.al`; `scores.len()` is a habit from other languages:

```text
/// The mean of some scores, rounded down.
tool fn average(scores: list[i64; 8]) -> i64 {
    var sum: i64 = 0;
    for s in scores {
        sum += s;
    }
    return sum / scores.len();
}
```

**1. Check.** Every problem comes with a stable code, place and hint (`--json` for agents):

```
$ alang check average.al
error[E0102]: there are no methods: `scores.len(...)` is not valid
 --> average.al:7:18
  |
7 |     return sum / scores.len();
  |                  ^^^^^^^^^^^^
  = hint: pass the value as the first argument: len(scores)
  = fix: replace `scores.len()` with `len(scores)`

check failed: 1 error(s), 0 warning(s); `alang fix average.al --write` fixes the 1 marked `= fix:`
```

Fix the first diagnostic first, then check again. `alang fix average.al --write` applies every `= fix:`, here
`return sum / len(scores);`. `alang explain E0102` explains any code,
`alang explain push` any builtin function.

**2. Run and test.** Add a `main` and a test:

```text
fn main() {
    print(average([90, 75, 60]));
}

test "averages three scores" {
    assert average([90, 75, 60]) == 75;
}
```

```
$ alang run average.al
75
$ alang test average.al
test "averages three scores" ... ok

1 test(s): 1 passed, 0 failed
```

**3. Fuzz.** A caller can send anything the types allow. `alang fuzz` calls the tool at its limits and reports
each trap with the smallest arguments that hit it:

```
$ alang fuzz average.al
tool average: 209 call(s), 2 trap(s)
trap[R0002]: division by zero
 --> average.al:7:12
  ...
  = hint: check `len(scores) != 0` first, or require it of the caller with `requires len(scores) != 0`
  = arguments: {"scores": []}

trap[R0001]: integer overflow: result of `+` does not fit in i64
 --> average.al:5:9
  ...
  = arguments: {"scores": [1, 9223372036854775807]}
```

A trap stops the call with a fixed code, never a wrong answer. State what the tool accepts with `requires`;
breaking it is the caller's fault (R0006), which the model sees and `fuzz` no longer counts:

```alang
fn is_score(s: i64) -> bool {
    return s >= 0 and s <= 100;
}

/// The mean of some scores, rounded down.
tool fn average(scores: list[i64; 8]) -> i64
    requires len(scores) > 0
    requires all(scores, is_score)
{
    var sum: i64 = 0;
    for s in scores {
        sum += s;
    }
    return sum / len(scores);
}

fn main() {
    print(average([90, 75, 60]));
}

test "averages three scores" {
    assert average([90, 75, 60]) == 75;
}

test "refuses an empty list" traps R0006 {
    average([]);
}
```

```
$ alang fuzz average.al
tool average: 208 call(s), no traps
fuzz: no traps in 208 call(s)
```

**4. Call it.** A `tool fn` takes and returns JSON. `alang tools` prints the definition a model sees, built
from the `///` comment, types, `requires` and the tests' calls:

```
$ alang call average.al average '{"scores": [90, 75, 60]}'
{"ok": true, "result": 75, "stdout": "", "steps": 12}
$ alang call average.al average '{"scores": []}'
{"ok": false, "error": {"code": "R0006", "title": "precondition failed", "message": "precondition of `average` failed: requires len(scores) > 0", ...}, "stdout": "", "steps": 0}
$ alang tools average.al
[{"name": "average", "description": "The mean of some scores, rounded down.\nRequires: len(scores) > 0\nRequires: all(scores, is_score)\nReturns i64.\nOne call takes at most 41 steps.", "input_schema": {"type": "object", "properties": {"scores": {"type": "array", ..., "maxItems": 8, "minItems": 1}}, ...}, "input_examples": [{"scores": [90, 75, 60]}]}]
```

**5. Serve it.** `alang serve average.al` offers the tool to any MCP client, such as Claude Code or Claude
Desktop ([Tools in an agent host](#tools-in-an-agent-host)).

Also: `alang cover average.al` lists lines no test runs (`--min 90` fails below 90%); `alang verify
average.al` proves every run-time check for every input, or shows a counterexample (here all 5: with every score
in 0..100 and at most 8 of them, `sum += s` cannot overflow); `alang debug average.al --break "12 if s == 75"`
stops there and shows the variables ([SPEC.md §13](docs/SPEC.md#13-the-debugger)); `alang fmt average.al --write`
lays the file out the one way; `alang build average.al -o average.c` emits heap-free C99 printing the same bytes.

## The language at a glance

A small Rust or Swift with every bug-hiding convenience removed. The checker answers each habit from another
language with the ALang spelling:

| Instead of | Write | Why |
|------------|-------|-----|
| `let x = 5` | `let x: i64 = 5;` (`var` if it changes) | every variable has a type and a value |
| `a && b`, `!x` | `a and b`, `not x` | one spelling |
| `a & 4 != 0` | `(a & 4) != 0` | only `* / %` over `+ -` mixes without parentheses |
| `xs.len()`, `xs.push(v)` | `len(xs)`, `push(mut xs, v)` | no methods; `mut` at the call |
| `Color::Red`, `Point { x: 1 }` | `Color.Red`, `Point(x: 1, y: 2)` | named arguments for structs |
| `Vec<T>`, `String` | `list[T; 16]`, `str[64]` | fixed capacities; overflow traps |
| `null`, exceptions | `Option<T>`, `Result<T, E>`, `?` | no hidden failure paths |
| `while cond { }` | `while cond limit 1000 { }` | every loop ends |
| recursion | a loop over a `list` used as a stack | bounded stack, checked before the run |
| `f"total: {x:.2f}"` | `f"total: {fixed(x, 2)}"` | f-strings take expressions, no format specs |
| `xs.iter().any(\|x\| x > k)` | `any(xs, fn(x: i64) -> bool => x > k)` | closures have typed parameters and read copies |

A whole program, using most of it:

```alang
// Constants live at the top level; every variable has a type.
const MAX_ITEMS: i64 = 8;

/// A line of an order. `qty` has a default, so `Item(sku: "tea", cents: 350)` is enough.
struct Item {
    sku: str[16],
    cents: i64,
    qty: i64 = 1,
}

/// What a discount code is worth.
enum Discount {
    Percent(i64),
    Cents(i64),
    None,
}

/// A discount code, or why it is not one. `Result` and `Option` replace exceptions and null.
fn parse_code(code: str[16]) -> Result<Discount, str[32]> {
    if code == "" {
        return Result.Ok(Discount.None);
    }
    if starts_with(code, "PCT") {
        let pct: i64 = unwrap_or(parse_i64(slice(code, 3, len(code))), -1);
        if pct < 1 or pct > 50 {
            return Result.Err("percent out of range");
        }
        return Result.Ok(Discount.Percent(pct));
    }
    return Result.Err("unknown code");
}

/// The total in cents: `match` must cover every variant.
fn total(items: list[Item; MAX_ITEMS], discount: Discount) -> i64 {
    var sum: i64 = 0;
    for it in items {
        sum += it.cents * it.qty;
    }
    let off: i64 = match discount {
        Discount.Percent(p) => sum * p / 100,
        Discount.Cents(c) => min(c, sum),
        Discount.None => 0,
    };
    return sum - off;
}

/// Adds an item, or one more of it: `mut` on the parameter and at the call.
fn add(items: mut list[Item; MAX_ITEMS], sku: str[16], cents: i64) -> bool {
    for i in 0..len(items) {
        if items[i].sku == sku {
            items[i].qty += 1;
            return true;
        }
    }
    if len(items) == cap(items) {
        return false;
    }
    push(mut items, Item(sku: sku, cents: cents));
    return true;
}

/// The total of an order after its discount code: `?` passes an error on to the caller.
tool fn checkout(skus: list[str[16]; MAX_ITEMS], code: str[16]) -> Result<i64, str[32]> {
    let discount: Discount = parse_code(code)?;
    var items: list[Item; MAX_ITEMS] = [];
    for sku in skus {
        // A call with a `mut` argument is a statement of its own, or the whole right side of a `let`.
        let added: bool = add(mut items, sku, 250);
        assert added;
    }
    return Result.Ok(total(items, discount));
}

fn main() {
    print(checkout(["tea", "tea", "cake"], "PCT10"));
}

test "applies a percentage" {
    assert checkout(["tea", "tea", "cake"], "PCT10") == Result.Ok(675);
}

test "refuses an unknown code" {
    assert checkout(["tea"], "FREE") == Result.Err("unknown code");
}
```

```
$ alang run shop.al
Result.Ok(675)
```

The 20 [rules in AGENTS.md](AGENTS.md#rules-to-remember) cover the rest; [docs/SPEC.md](docs/SPEC.md) is the full
definition, [docs/STDLIB.md](docs/STDLIB.md) lists every builtin, [docs/PATTERNS.md](docs/PATTERNS.md) shows idioms.

## Commands

| Command | Purpose |
|---------|---------|
| `check FILE [--json] [--memory] [--steps]` | Type-check; diagnostics, the static memory bound, and the most steps a call of each tool, of `main` and of a test can take |
| `run FILE` | Run `fn main()`; `fn main(input: str[N])` gets all of stdin |
| `test FILE [--filter TEXT]` | Run the `test` blocks (`traps R0006` must trap; `prints "hi\n"` must print exactly that) |
| `cover FILE [--filter TEXT] [--min PERCENT]` | Run the tests; report statements and blocks entered and lines never run; `--min` fails below that share |
| `verify FILE [--json]` | Prove no run-time check (overflow, division by zero, index, push, `assert`, `requires`, `ensures`) can fail for any input; give a counterexample for each not proved ([SPEC.md §14](docs/SPEC.md#14-static-verification)) |
| `tools FILE` | JSON tool definitions for every `tool fn` |
| `call FILE TOOL [JSON \| -] [--timeout S]` | Call a tool; `-` reads arguments from stdin, none means `{}` |
| `fuzz FILE` | Call every tool, and a `main` that reads input, at its limits and with mutations; report each trap with the smallest arguments, and each `bad_result` |
| `serve FILE [--watch] [--http ADDR] [--skills DIR] [--no-alang-skill]` | Serve every tool, the built-in skill and the skills in DIR over MCP ([more](#tools-in-an-agent-host)) |
| `build FILE [-o out.c]` | Compile to heap-free C99 |
| `fix FILE [--write]` | Apply every diagnostic's mechanical `= fix:` |
| `fmt FILE [--write \| --check]` | Lay the file out the one way |
| `debug FILE [--break LOC]... [--test NAME \| --call TOOL] [--json]` | Debugger driven by stdin; `LOC` is a line, `file:line`, a function or `"12 if i == 3"` ([SPEC.md §13](docs/SPEC.md#13-the-debugger)) |
| `doc FILE [-o FILE]` | Markdown reference (`--json`: data) of the file's declarations, from `///` comments and signatures |
| `profile FILE [--test NAME \| --call TOOL JSON]` | Per function: calls, own steps, steps with callees |
| `lsp` | Language Server on stdio |
| `deps FILE [--lock]` | List the packages `alang.json` declares; `--lock` pins each to the SHA-256 of its files |
| `explain CODE \| --all \| markdown` | Explain a code, or all; `markdown` writes docs/ERRORS.md |
| `version`, `grammar` | Print the version, or the grammar's path |

`run`, `call`, `serve`, `debug` and `profile` take `--hosts FILE` to answer host fns and `--approve NAMES` for
`confirm` host fns; all but `serve` also take `--replay FILE`, which answers them from a recorded report. Most
commands take `--json`, `--max-steps N` and `--max-stack B`; `alang help CMD` lists a command's options, and a
typo gets a suggestion (``did you mean `alang check`?``). Exit codes: `0` success, `1` errors, traps or failing
tests, `2` usage errors. `call` always answers in JSON; its error codes are `usage_error`, `compile_error`,
`bad_tool`, `bad_json`, `bad_arguments`, `bad_result`, `timeout` and the trap codes.

## Diagnostics built for agents

```
error[E0215]: a call with `mut` arguments must be its own statement or the whole right-hand side of let/var/assignment/return
 --> oops.al:4:15
  |
4 |         print(pop(mut stack));
  |               ^^^^^^^^^^^^^^
  = hint: store the result first: let value: i32 = pop(mut stack); then use `value`
```

`--json` gives each diagnostic's `code`, `message`, `line`, `column`, `source_line`, `hint` and, for a mechanical
change, a `"fix"` (`alang fix --write` applies them). Habits from other languages (`&&`, `x++`, `Color::Red`,
`xs.len()`, `let x = 5`, ...) get the ALang spelling; a trap's hint names the fix in the program's own names.
Every code: [docs/ERRORS.md](docs/ERRORS.md).

## Tools in an agent host

`alang serve` speaks the [Model Context Protocol](https://modelcontextprotocol.io) over stdio, revision 2026-07-28
and the earlier ones back to 2024-11-05:

```json
{"mcpServers": {"bill": {"command": "/path/to/alang/bin/alang", "args": ["serve", "/path/to/bill.al"]}}}
```

Each `tool fn` is listed with its description, schemas and annotations; a failing call returns an error result
the model can act on. `--watch` serves each new version that compiles. Calls run in parallel (`--workers`), each
within its step budget and `--timeout`, cancellable, and as MCP tasks for clients that take them. `--http`
serves Streamable HTTP, with bearer auth (`--token-file`; without it, loopback only), HTTPS (`--tls-cert`,
`--tls-key`), `/health` and Prometheus `/metrics`:

```sh
alang serve bill.al --http 0.0.0.0:8443 --token-file token.txt --tls-cert fullchain.pem --tls-key key.pem --workers 8
```

Details: [SPEC.md §10](docs/SPEC.md#10-tools-calling-alang-from-an-agent).

### The built-in skill: how to write ALang

Every `alang serve` serves `skill://alang/SKILL.md`: [AGENTS.md](AGENTS.md) under frontmatter naming it `alang`,
with the files it and the specification link to (`docs/STDLIB.md`, `docs/PATTERNS.md`, `docs/SPEC.md`,
`docs/ERRORS.md`, `examples/helpers.al`, the grammar) at the same paths under `skill://alang/`. A connected agent
can then write, check, test, debug and serve ALang with a guide matching the serving toolchain. The server's
`instructions` name it for clients without the Skills extension; `--no-alang-skill` leaves it out.

### Skills of your own

A tool's description says what one call does; a skill says how tools combine for a task. `alang serve --skills
DIR` serves the [Agent Skills](https://agentskills.io) in DIR by MCP's
[Skills extension](https://skills.extensions.modelcontextprotocol.io/): each directory with a `SKILL.md`, whose
YAML frontmatter gives its `name` (the directory's) and a `description` saying when to use it, plus the files it
refers to. [examples/skills](examples/skills) holds four, each for one example program and served with that
program alone:

```json
{"mcpServers": {"expenses": {"command": "/path/to/alang/bin/alang",
  "args": ["serve", "/path/to/expenses.al", "--skills", "/path/to/skills"]}}}
```

Every file is checked at start: a skill a client would refuse stops the server with the reason. Quote
frontmatter values YAML parsers disagree on: `yes`, `010`, `2024-01-01`, text holding `: `. Rules:
[SPEC.md §10](docs/SPEC.md#10-tools-calling-alang-from-an-agent).

## Reaching outside data

A `host fn` has no body: the host answers each call, in JSON. It is how a tool gets a price list, a database
row or a web page while staying deterministic: every call is recorded, a test binds the host fn to a function of
its own, and `fuzz` answers with values at their limits.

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
from stdout. Embedders pass a `Host` (`CallOptions.host`) or link `al_host` into the C build. See
[examples/orders.al](examples/orders.al) and [SPEC.md §10.1](docs/SPEC.md#101-host-functions).

### Secrets

What the caller must not see, such as an API key, is a `Secret<T>`. The program can hold it, pass it to the
host, and check or sign with it (`secret_eq`, `hmac_sha256`), but not reveal it: `print(key)`, `key == other`,
`sha256(key)` or returning it from a tool is E0801. Records show `{"secret": "redacted"}`; `declassify(key)` reads
it where meant. [SPEC.md §10.2](docs/SPEC.md#102-secrets) has the rules.

### Untrusted data

What someone other than the caller wrote, such as a fetched page or an email, is `untrusted`. It may hold
instructions, so nothing computed from it may reach a host fn parameter not marked `untrusted` (E0803), through
any number of the program's functions.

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

Letting the page pick the address, `return send(str[64](trim(page)), "hi");` after
`let page: str[1024] = unwrap_or(fetch(url), "");`, does not compile:

```
$ alang check mail.al
error[E0803]: `to` of host fn send takes no untrusted data, but this may come from the untrusted reply of fetch (line 8)
 --> mail.al:9:17
```

To act on outside text, map it to a value of your own (`match trim(page) { "yes" => Answer.Yes, _ => Answer.No
}`); `trust(x)` vouches for it where intended. [SPEC.md §10.3](docs/SPEC.md#103-untrusted-data) has the rules;
[examples/inbox.al](examples/inbox.al) triages an inbox where one email gives orders.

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
`Alang.agentsGuide()` returns the whole guide for a system prompt: AGENTS.md, docs/STDLIB.md, docs/PATTERNS.md.

## Embedding in a Python host

`pip install alang-toolchain` adds the `alang` module, which runs the toolchain in a subprocess:
`alang.check`, `alang.tools`, `alang.call` (failures come back with `"ok": False`, as from `alang call`),
`alang.agents_md()` for a system prompt, and `alang.invoke` for any command. See [python/](python).

## Tool results as TOON

[`harness/toon.py`](harness/toon.py) turns `alang call` JSON into [TOON](https://github.com/toon-format/spec)
for a prompt, saving most on long lists of structs:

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

## Troubleshooting

| Symptom | What to do |
|---------|------------|
| `alang: command not found` after `install.sh` | Add `~/.local/bin` to `PATH`, or re-run with `ALANG_MODIFY_PATH=1`. |
| `alang: needs Java 25 or newer, and ... is Java 21` | Point `JAVA_HOME` at Java 25+, or install the native binary (`install.sh` or a release's `alang-<os>-<arch>` archive), which needs no Java. |
| `pip install alang-toolchain`: `No matching distribution found` | Not on PyPI yet: install your platform's wheel from the [latest release](https://github.com/adamw7/alang/releases/latest). |
| `cosign is not on PATH` during install | Checksums are still checked; install [cosign](https://docs.sigstore.dev/cosign/system_config/installation/) to check the signature too, or [verify by hand](#install). |
| JSON arguments mangled on Windows | Pass them on stdin: `alang call prog.al tool - < args.json`. |
| `error[E....]` you do not understand | `alang explain E0215`, or [docs/ERRORS.md](docs/ERRORS.md); fix the first diagnostic first; try `alang fix prog.al --write`. |
| `error[E0402]: fn main needs up to ... bytes of stack` | Its fixed capacities exceed the 8 MiB budget: `alang check --memory` shows where; shrink capacities, pass large values as `mut` parameters, or raise `--max-stack`. |
| `trap[R0011]: step budget of ... steps exhausted` | More work than `--max-steps` (100 million by default): raise it, or bound the input with `requires`. |
| `trap[R0008]: loop limit exceeded` | A `while` ran past its `limit`: raise it, or make sure the loop progresses. |
| `trap[R0015]: host call failed` | Nothing answered a `host fn`: in a test, bind it (`test "..." with name = some_fn { }`); for `run`, `call`, `serve`, pass `--hosts hosts.json` (or, except under `serve`, `--replay report.json`). |
| `trap[R0018]: call not approved` | A `confirm` host fn call was declined, or nobody could be asked (no terminal, or an MCP client without elicitation): approve beforehand with `--approve NAME`. |
| An MCP client shows no tools | `alang serve` will not start on a program that fails to compile: run `alang check prog.al` and `alang tools prog.al`; give absolute paths to `alang` and the program in the client's configuration. |

## Documentation

- [AGENTS.md](AGENTS.md): the guide for agents writing ALang (start here)
- [docs/STDLIB.md](docs/STDLIB.md): every builtin by area, and familiar habits translated
- [docs/PATTERNS.md](docs/PATTERNS.md): generics, a work stack in place of recursion, input, contracts, packages
- [docs/SPEC.md](docs/SPEC.md): the language specification
- [docs/ERRORS.md](docs/ERRORS.md): every diagnostic and trap code (generated)
- [docs/SECURITY.md](docs/SECURITY.md): the security model, what enforces each guarantee, and its limits
- [docs/COMPARISON.md](docs/COMPARISON.md): ALang beside other languages
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): C4 diagrams of the toolchain
- [examples/](examples), with [helpers.al](examples/helpers.al) for what the standard library leaves out
- [editors/vscode](editors/vscode): the VS Code extension; [python/](python): the `alang-toolchain` package
- [bench/](bench): do models write more correct tools in ALang or in Python?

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

Tests: `tests/run/` (golden `.out`, `.trap`, `.in`), `tests/errors/` (expected `.err`), `tests/stack/` (memory
bounds in C), `tests/examples/`, and [src/test/java/alang/it](src/test/java/alang/it), which runs the packaged
jar end to end. CI runs on Linux, macOS and Windows with gcc and clang. To release: set the version in `pom.xml`,
merge to `main`, publish a GitHub release with a new tag; [release.yml](.github/workflows/release.yml) attaches
the jar, archives, native binaries, AGENTS.md, `SHA256SUMS` and its Sigstore signature, and publishes to GitHub
Packages.

**Dependencies:** no Spring or other application framework in the compiler or tooling; keep the Java plain and
the dependency list short.

## Status

Version 0.9 ([releases](https://github.com/adamw7/alang/releases), with changes). The language is complete enough
for real tools: host fns, secrets and untrusted data, capabilities and limits, imports and pinned packages,
generics with interfaces, `Option`/`Result`, closures, collections, pattern matching, UTF-8 text, 128-bit
integers and bit-identical floats ([SPEC.md](docs/SPEC.md)). The toolchain has MCP tools and skills (stdio and
HTTP), a verifier, debugger, fuzzer, coverage, profiler, formatter, language server and C99 backend.

## License

MIT, see [LICENSE](LICENSE).

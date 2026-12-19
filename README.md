# ALang

[![CI](https://github.com/adamw7/alang/actions/workflows/ci.yml/badge.svg)](https://github.com/adamw7/alang/actions/workflows/ci.yml)

**An agent-first programming language, secure by construction: no heap, fully deterministic, always
terminates.** A small, statically typed language that AI agents write and hosts run safely. The tools an agent
writes cannot corrupt memory, hang, or reach files, the network or other processes; a key they hold cannot
reach the calling model; a web page they read cannot choose what they do next. The checker enforces all of
this before the program runs ([security model](docs/SECURITY.md)). The parser is generated from one ANTLR 4
grammar, [`grammar/ALang.g4`](grammar/ALang.g4).

Demos (narrated, under 2 minutes, all output real): [docs/demo/demo.mp4](docs/demo/demo.mp4), Claude Code
writing, checking, fixing, testing and calling an ALang tool; [docs/demo/why.mp4](docs/demo/why.mp4), six bugs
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
glance](#the-language-at-a-glance), the [examples](examples/README.md).

To have an agent write it: hand it [AGENTS.md](AGENTS.md) (installed as `~/.alang/AGENTS.md`) and ask for a tool.
`alang serve prog.al` serves the result to any MCP client, with `--skills` for
[skills](#skills-of-your-own) on using it. The server also hands over AGENTS.md as the
[built-in skill](#the-built-in-skill-how-to-write-alang) `skill://alang/SKILL.md`, so a connected agent can write
and fix ALang too.

## Why

| Property | How |
|----------|-----|
| **Safe to run** | JSON in, JSON out, within a deterministic step budget (backed by `--timeout`); a tool reaches nothing but the `host fn`s its host answers. |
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

ALang runs code an agent wrote, on input another agent sends, beside data a third party wrote, so every
guarantee lives in the language and runtime, not in a review step:

- **Checked before it runs.** Leaking a `Secret` (E0801), `untrusted` text reaching a host fn argument (E0803),
  recursion (E0401), a stack over budget (E0402) and a tampered package (E0706) are `alang check` errors, each
  with a hint.
- **Bounded when it runs.** Bad indexes, full collections and overflow trap; every loop has a limit and every
  call a step budget; regular expressions run in linear time (with backreferences, under a step limit). Traps,
  host call records, failing host commands' messages and the debugger never show a secret.
- **Two escape hatches, easy to find.** `declassify(s)` and `trust(x)` are the only ways around those checks:
  `grep -rn 'declassify(\|trust(' *.al` starts a review.
- **Served carefully.** `alang serve --http` listens on loopback alone without a token, refuses DNS rebinding,
  compares tokens in constant time and speaks TLS 1.3+, post-quantum key exchange first where Java has it; host
  commands run as argument lists, never through a shell.
- **Shipped signed.** Releases carry a Sigstore signature of their checksums, made by the release workflow, which
  [install.sh](install.sh) checks with cosign.

**Post-quantum.** Programs need no change: the language has no public-key cryptography (`sha256`, `hmac_sha256`,
`secret_eq` are symmetric), and package pins and release checksums are SHA-256. `alang serve --tls-cert` offers
the hybrid `X25519MLKEM768` first on Java 27+ (the `"listening"` log line reports `"key_exchange"` and
`"post_quantum"`); `--tls-pq-only` requires it. Java 25 and the native binaries have none yet: until they move to
Java 27, serve HTTPS with the jar on Java 27+ or behind a proxy offering `X25519MLKEM768`.

[docs/SECURITY.md](docs/SECURITY.md) has the threat model, its limits, [every use of
cryptography](docs/SECURITY.md#post-quantum-cryptography) and how to report a vulnerability privately.

## Install

```sh
pip install alang-toolchain                                                      # any OS with Python 3.9+
curl -fsSL https://raw.githubusercontent.com/adamw7/alang/main/install.sh | sh   # Linux, macOS
```

`pip` installs the `alang` command and a [Python module](#embedding-in-a-python-host). Until `alang-toolchain`
is on PyPI, `pip` answers `No matching distribution found`: install your platform's wheel from the
[latest release](https://github.com/adamw7/alang/releases/latest), e.g.
`pip install alang_toolchain-0.9.0-py3-none-manylinux_2_35_x86_64.whl`. Linux x64/arm64 (glibc 2.35+),
Apple-silicon macOS and Windows x64 get the native binary; elsewhere the `py3-none-any` wheel runs the jar on
Java 25+ (`pip install "alang-toolchain[java]"` brings one). On Java, `bin/alang` starts about a third faster
from the second run on, using an AOT cache of the JVM's start-up (`target/` in a checkout, `~/.cache/alang`
otherwise; `ALANG_NO_AOT=1` turns it off). The launchers also start the JVM with the serial collector and a young
generation of 8 MB at first (`-XX:+UseSerialGC -XX:NewSize=8m`), which keeps a run under about 80 MB where the
default can take several hundred; a collector you choose in `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS` or
`JDK_JAVA_OPTIONS` is used instead.

`install.sh` installs into `~/.alang`, links `~/.local/bin/alang` and offers to add that to PATH
(`ALANG_MODIFY_PATH=1` adds it without asking, `0` never). It downloads only over HTTPS with TLS 1.3+ and verifies
downloads against `SHA256SUMS`, and, with [cosign](https://docs.sigstore.dev/cosign/system_config/installation/)
on PATH, `SHA256SUMS` against the release workflow's Sigstore signature (`ALANG_VERIFY=1` requires that check;
`ALANG_HOME`, `ALANG_BIN_DIR`, `ALANG_VERSION` override). Without cosign it says `cosign is not on PATH`: the
checksums still catch a broken or altered file, but not altered checksums. To verify by hand, with the release
files in one directory (releases after 0.7.0):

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

[editors/vscode](editors/vscode) gives VS Code highlighting, diagnostics with quick fixes, formatting, builtin
hovers, and Run / Run test / Debug lenses. Any LSP editor (Neovim, Helix, Emacs, Zed, ...) runs `alang lsp`:
diagnostics as you type, definition, references, rename across imports, outline, hovers. Neovim:

```lua
vim.filetype.add({extension = {al = 'alang'}})
vim.lsp.config('alang', {cmd = {'alang', 'lsp'}, filetypes = {'alang'}, root_markers = {'alang.json', '.git'}})
vim.lsp.enable('alang')
```

## Your first program

One tool, written the way the toolchain expects: check, fix, test, fuzz, call. All output is real (long lines
cut with `...`). Save as `average.al`; `scores.len()` is a habit from other languages:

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
`return sum / len(scores);`. `alang explain E0102` explains any code.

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

A trap stops the call with a fixed code: never a wrong answer or undefined behavior. State what the tool accepts
with `requires`; breaking it is the caller's fault (R0006), which the model sees and `fuzz` no longer counts:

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
[{"name": "average", "description": "The mean of some scores, rounded down.\nRequires: len(scores) > 0\nRequires: all(scores, is_score)\nReturns i64.", "input_schema": {"type": "object", "properties": {"scores": {"type": "array", ..., "maxItems": 8, "minItems": 1}}, ...}, "input_examples": [{"scores": [90, 75, 60]}]}]
```

**5. Serve it.** `alang serve average.al` offers the tool to any MCP client, such as Claude Code or Claude
Desktop ([Tools in an agent host](#tools-in-an-agent-host)).

Also:

- `alang cover average.al` lists lines no test runs (here `main`'s); `--min 90` fails below 90%.
- `alang verify average.al` proves, for every input, the checks a run makes: overflow, division by zero,
  indexes, each call's `requires` and each `ensures`; it shows a counterexample for each it cannot prove.
  Here it proves all 5: with every score in 0..100 and at most 8 of them, `sum += s` cannot overflow.
- `alang debug` stops at a line, function or condition and shows variables:

  ```
  $ printf 'run\nlocals\nprint sum + s\n' | alang debug average.al --break "12 if s == 75"
  breakpoint 1 at average.al:12 if s == 75
  (alang) run
  stopped at breakpoint 1 in fn average, average.al:12:9
    12 |         sum += s;
  (alang) locals
    scores: list[i64; 8] = [90, 75, 60]
    sum: i64 = 90
    s: i64 = 75
  (alang) print sum + s
  sum + s: i64 = 165
  75
  program exited normally after 14 step(s)
  ```

  `--test NAME` or `--call TOOL '{...}'` debugs a test or tool call; `help` lists commands
  ([SPEC.md §13](docs/SPEC.md#13-the-debugger)).
- `alang fmt average.al --write` lays the file out the one way.
- `alang build average.al -o average.c` emits heap-free C99 printing the same bytes:
  `cc -std=c99 -O2 average.c -lm -o average && ./average`.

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

The 20 [rules in AGENTS.md](AGENTS.md#rules-to-remember) cover the rest in two pages. [docs/SPEC.md](docs/SPEC.md)
is the full definition; [docs/STDLIB.md](docs/STDLIB.md) lists every builtin (identical in the interpreter and C
backend; [rules](docs/SPEC.md#9-builtins-and-the-standard-library)); [docs/PATTERNS.md](docs/PATTERNS.md) shows idioms: generics, a work stack in place of recursion,
line-by-line input, contracts, packages.

## Commands

| Command | Purpose |
|---------|---------|
| `check FILE [--json] [--memory]` | Type-check; diagnostics and the static memory bound |
| `run FILE` | Run `fn main()`; `fn main(input: str[N])` gets all of stdin |
| `test FILE [--filter TEXT]` | Run the `test` blocks (`traps R0006` must trap; `prints "hi\n"` must print exactly that) |
| `cover FILE [--filter TEXT] [--min PERCENT]` | Run the tests; report statements and blocks (branches, arms, loop bodies) entered, and lines never run; `--min` fails below that share |
| `verify FILE [--json]` | Prove that no run-time check (overflow, division by zero, index, push, `assert`, each call's `requires`, each `ensures`) can fail, for any input; name each one not proved, with a counterexample, and run it to show those that fail ([SPEC.md §14](docs/SPEC.md#14-static-verification)) |
| `tools FILE` | JSON tool definitions for every `tool fn` |
| `call FILE TOOL [JSON \| -] [--timeout S]` | Call a tool; `-` reads arguments from stdin, none means `{}` |
| `fuzz FILE` | Call every tool, and a `main` that reads input, at its limits, then with mutations that reach new code; report each trap with the smallest arguments found, and each result JSON cannot hold (`bad_result`) |
| `serve FILE [--watch] [--http ADDR] [--skills DIR] [--no-alang-skill]` | Serve every tool, the built-in skill and the skills in DIR over MCP ([more](#tools-in-an-agent-host)) |
| `build FILE [-o out.c]` | Compile to heap-free C99 |
| `fix FILE [--write]` | Apply every diagnostic's mechanical `= fix:` |
| `fmt FILE [--write \| --check]` | Lay the file out the one way |
| `debug FILE [--break LOC]... [--test NAME \| --call TOOL] [--json]` | Debugger driven by stdin: `run`, `step`, `next`, `finish`, `continue`, `where`, `frame N`, `locals`, `print EXPR`, `help`; `LOC` is a line, `file:line`, a function or `"12 if i == 3"`; `--input FILE` is `main`'s stdin ([SPEC.md §13](docs/SPEC.md#13-the-debugger)) |
| `doc FILE [-o FILE]` | Markdown reference (`--json`: data) of the file's tools, functions, host fns, types and constants, from `///` comments and signatures |
| `profile FILE [--test NAME \| --call TOOL JSON]` | Run `main`, a test or a tool call; per function, its calls, own steps and steps with callees |
| `lsp` | Language Server on stdio: diagnostics, definition, references, rename, symbols, hover |
| `deps FILE [--lock]` | List the packages `alang.json` declares; `--lock` pins each to the SHA-256 of its files |
| `explain CODE \| --all \| markdown` | Explain a code, or all; `markdown` writes the catalog in docs/ERRORS.md |
| `version`, `grammar` | Print the version, or the grammar's path |

`run`, `call` and `serve` take `--hosts FILE` or `--replay FILE` to answer host fns and `--approve NAMES` for
`confirm` host fns. Most commands take `--json`, `--max-steps N` and `--max-stack B`; `alang --help` lists every
option, `alang help CMD` (or `alang CMD --help`) one command's. Typos get a suggestion:
``alang: unknown command `chek` (did you mean `alang check`?)``. Exit codes: `0` success, `1` errors, traps or
failing tests, `2` usage errors. `call` always answers in JSON; its error codes are `usage_error`,
`compile_error`, `bad_tool`, `bad_json`, `bad_arguments`, `bad_result`, `timeout` and the trap codes.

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
change, a `"fix"` with the edits (`alang fix --write` applies them). Habits from other languages (`&&`, `x++`,
`Color::Red`, `xs.len()`, `let x = 5`, ...) get the ALang spelling. A trap's hint names the fix in the program's
own names:

```
trap[R0004]: push to a full list (capacity 8)
  ...
  = hint: check `len(seen) < cap(seen)` before the push, give seen a capacity as large as its input can make it, or bound the input with `requires`
```

Every code: [docs/ERRORS.md](docs/ERRORS.md).

## Tools in an agent host

`alang serve` speaks the [Model Context Protocol](https://modelcontextprotocol.io) over stdio: revision
2026-07-28 (stateless: no handshake, `server/discover`, `subscriptions/listen`) and the earlier ones opening with
`initialize`, back to 2024-11-05:

```json
{"mcpServers": {"bill": {"command": "/path/to/alang/bin/alang", "args": ["serve", "/path/to/bill.al"]}}}
```

Each `tool fn` is listed with its description, input and output schemas, and read-only, idempotent annotations;
a failing call returns an error result the model can act on. `--watch` serves each new version that compiles and
notifies the host. Up to four calls run at once (`--workers N`, `--max-queued N`), each within its step budget
and `--timeout`, cancellable with `notifications/cancelled`. A client that takes MCP tasks (Claude Code does)
gets a task for a call running over a second.

`--http` serves Streamable HTTP instead: sessionless for 2026-07-28 clients, whose long calls and
`subscriptions/listen` come back as event streams (closing one cancels it), with sessions for older ones (which
hear no change notifications). Bearer auth with `--token-file`; without it, loopback only (open to every local
process and user) and only for requests addressed to localhost or a loopback address, against DNS rebinding.
Browser origins are refused unless `--allow-origin` names them or both ends are local. HTTPS with TLS 1.3+
(`--tls-cert`, `--tls-key`: PEM; `--tls-pq-only`), `/health`, Prometheus `/metrics`, a JSON log line per
request, call and reload, graceful SIGTERM. A client has 30 seconds to send its request
(`JAVA_TOOL_OPTIONS=-Dsun.net.httpserver.maxReqTime=S` changes it, for the jar); a call, once sent, is not cut off:

```sh
alang serve bill.al --http 0.0.0.0:8443 --token-file token.txt --tls-cert fullchain.pem --tls-key key.pem --workers 8
```

Details: [SPEC.md §10](docs/SPEC.md#10-tools-calling-alang-from-an-agent).

### The built-in skill: how to write ALang

Every `alang serve` serves `skill://alang/SKILL.md`, so a connected agent can also write, check, test, debug
and serve ALang. Its `SKILL.md` is [AGENTS.md](AGENTS.md) under frontmatter naming it `alang` and saying when to
use it (writing, fixing or reviewing a `.al` program, explaining a code such as E0215); the files AGENTS.md and
the specification link to come along at the same paths, so links resolve:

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

The files come from the serving toolchain's jar or binary, so the guide always matches the language it runs.
The server's `instructions` name the skill, so a client without the Skills extension still finds it as a
resource. `--no-alang-skill` leaves it out (with no `--skills` either, no skills are served).

### Skills of your own

A tool's description says what one call does; a skill says how tools combine for a task: which to call, in what
order, what to do with the result. `alang serve --skills DIR` serves the [Agent Skills](https://agentskills.io)
in DIR by MCP's [Skills extension](https://skills.extensions.modelcontextprotocol.io/)
(`io.modelcontextprotocol/skills`). A skill is a directory with a `SKILL.md`, whose YAML frontmatter gives its
`name` (the directory's) and a `description` saying when to use it, plus any files it refers to.
[examples/skills](examples/skills) holds one per example program, served with that program alone
(`--skills examples/skills/quoting-orders` beside `orders.al`), so no server offers a skill for a tool it lacks:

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
  Files are resources (`skill://summarizing-expenses/SKILL.md`, `.../examples/request.md`) for `resources/read`
  and `resources/directory/read`; the server's instructions name the skills for clients without the extension.
- DIR may be one skill or a tree: `DIR/billing/refunds/SKILL.md` is `skill://billing/refunds/SKILL.md`.
  `--skills` may repeat. `skill://alang/` is reserved for the built-in skill unless `--no-alang-skill`.
- Every file is checked at start; a skill a client would refuse stops the server with the reason and line: a
  `name` not its directory's, no `description`, over 512 files or 16 MiB, a symbolic link. Frontmatter is sent
  as JSON verbatim, so quote values YAML parsers disagree on: `yes`, `010`, `2024-01-01`, text holding `: `
  (`description: "Use when: ..."`).
- `--watch` serves skill changes too and notifies stdio clients; over `--http` each skills result says not to
  cache it (`"ttlMs": 0`).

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
from stdout; `alang serve --hosts` does the same, and tells the MCP client such a tool reaches outside data.
Embedders pass a `Host` (`CallOptions.host`) or link `al_host` into the C build. See
[examples/orders.al](examples/orders.al) and [SPEC.md §10.1](docs/SPEC.md#101-host-functions).

### Secrets

What the caller must not see, such as an API key, is a `Secret<T>`. The program can hold and pass it, not reveal
it: `print(key)`, `key == other`, `sha256(key)` or returning it from a tool is E0801, `key.value` E0802. The host
gets the real value; the report shows `{"secret": "redacted"}`.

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

`declassify(key)` reads a secret where meant, so a search finds every such place.
[SPEC.md §10.2](docs/SPEC.md#102-secrets) has the rules.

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
`let page: str[1024] = unwrap_or(fetch(url), "");`, does not compile; through other functions, the message names
them:

```
$ alang check mail.al
error[E0803]: `to` of host fn send takes no untrusted data, but this may come from the untrusted reply of fetch (line 13)
  --> mail.al:14:17
```

To act on outside text, check it and map it to a value of your own (`match trim(page) { "yes" => Answer.Yes,
_ => Answer.No }`); `trust(x)` vouches for it where intended. A tool that may return untrusted text tells the
model to treat it as data. [SPEC.md §10.3](docs/SPEC.md#103-untrusted-data) has the rules;
[examples/inbox.al](examples/inbox.al) triages an inbox where one email gives orders, and
[examples/link_preview.al](examples/link_preview.al) follows redirects without letting a page send it inside the
network.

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

Like `alang call`, `alang.call` returns failures with `"ok": False` and an `error` code; it raises
`alang.AlangError` only when the toolchain cannot start. [python/](python) builds the wheels.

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
| `trap[R0015]: host call failed` | Nothing answered a `host fn`: in a test, bind it (`test "..." with name = some_fn { }`); for `run`, `call`, `serve`, pass `--hosts hosts.json` or `--replay report.json`. |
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

Tests: `tests/run/` (golden `.out`, `.trap`, `.in`), `tests/errors/` (expected `.err`), `tests/stack/` (memory
bounds in C), `tests/examples/`. [src/test/java/alang/it](src/test/java/alang/it) runs the packaged
`target/alang.jar` in its own processes: every example, the AGENTS.md loop from draft to C, tools over `call` and
MCP (stdio and HTTP), host commands and replays, the debugger and packages.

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

CI runs on Linux, macOS and Windows with gcc and clang. To release: set the version in `pom.xml`, merge to `main`,
publish a GitHub release with a new tag; [release.yml](.github/workflows/release.yml) re-runs CI, attaches the jar,
archives, native binaries, AGENTS.md, `SHA256SUMS` and its Sigstore signature, and publishes to GitHub Packages.

**Dependencies:** no Spring or other application framework in the compiler or tooling; keep the Java plain and
the dependency list short.

## Status

Version 0.9 ([releases](https://github.com/adamw7/alang/releases), with changes). Language: host fns with recorded,
replayable calls; `Secret<T>` and `untrusted` data, checked by the compiler; capabilities (`uses`), call and sum
limits, `confirm`; imports, hash-pinned vendored packages, generics with interfaces, distinct types,
`Option`/`Result`, function values, tuples, maps, sets, slices, labelled loops, nested patterns with guards,
`if let`, `while let`, `let ... else`, patterns in `for`, `?`, `match` and `if` expressions, default parameters
and fields, struct update (`P(..p, x: 1)`), UTF-8 text, base-N text (`to_base`, `parse_i64(s, 16)`), 128-bit
integers, bit functions, wrapping/saturating arithmetic, bit-identical float functions. Toolchain: MCP tools and
skills (stdio and HTTP), debugger, fuzzer, coverage, profiler, formatter, language server, C99 backend.

## License

MIT, see [LICENSE](LICENSE).

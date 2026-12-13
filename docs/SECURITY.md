# Security model

ALang runs code an agent wrote, on input another agent sends, next to data a third party wrote. Its security is
part of the language, not a library or a review step: each guarantee below is enforced by the checker before a
program runs, or by the runtime on every run, and breaking it is a coded diagnostic or trap, not a convention.

## Threats and what stops them

| Threat | What stops it | Where |
|--------|---------------|-------|
| Memory corruption: overflows, use after free, out-of-bounds writes | No heap, pointers or `null`; every value has a fixed capacity. A bad index, a full list, an overflowing integer or a conversion that does not fit traps (R0003, R0004, R0001, R0009). The C backend emits the same checks and has no undefined behavior. | [SPEC §7](SPEC.md#7-memory-model), [§11](SPEC.md#11-runtime-errors-traps) |
| Running out of stack or memory | No recursion (E0401); `alang check` bounds each entry point's worst-case stack, 8 MiB by default (E0402). | [SPEC §7](SPEC.md#7-memory-model) |
| Hanging or burning CPU | Every `while` states a `limit` (R0008); each call runs within a deterministic step budget (R0011), backed by a wall-clock `--timeout`. Regular expressions run on a Pike VM, linear in the text, with bounded patterns: no ReDoS. | [SPEC §4](SPEC.md#4-statements), [§10](SPEC.md#10-tools-calling-alang-from-an-agent) |
| Reaching the machine: files, network, clock, environment, processes | A program can do none of these. Its only outside data is stdin for `main`, JSON arguments for a tool and the replies to the `host fn`s its host chooses to answer; `--hosts` runs each as an argument list, never through a shell. Every host call is recorded and can be replayed. | [SPEC §8](SPEC.md#8-determinism), [§10.1](SPEC.md#101-host-functions) |
| Leaking keys, passwords and tokens to the calling model | `Secret<T>`: printing, comparing, hashing, serializing or returning one from a tool is E0801, and opening one other than with `declassify` is E0802. Traps, recorded host calls, the debugger and argument errors show `<secret>` or `{"secret": "redacted"}`, and a failing call of a host fn that takes or returns a secret quotes nothing the host wrote (its standard error, a reply that is not JSON), which may repeat the secret, to the caller or to `serve`'s log. `secret_eq` compares in constant time; tool schemas mark secret parameters `writeOnly`. | [SPEC §10.2](SPEC.md#102-secrets) |
| Prompt injection that acts: outside text choosing an email's address, the next URL, the record to delete | A host fn marks a reply someone other than the caller wrote `-> untrusted T`. The checker follows it through every variable, operator, builtin and function of the program, and rejects each path to a host fn parameter not marked `untrusted` (E0803). A tool that may return such text tells the calling model to read it as data. | [SPEC §10.3](SPEC.md#103-untrusted-data), [inbox.al](../examples/inbox.al), [link_preview.al](../examples/link_preview.al) |
| Bad arguments from the calling model | Tool arguments are validated against their exact types (capacities included) before the tool runs; `requires` clauses are checked on every call and listed in the tool's schema. `alang fuzz` calls each tool at its limits before it ships. | [SPEC §10](SPEC.md#10-tools-calling-alang-from-an-agent) |
| A tampered dependency | Nothing is downloaded. Each package is pinned by the SHA-256 of its files, and one that no longer matches fails `check` (E0706). | [SPEC §3.2](SPEC.md#32-packages) |
| A tampered toolchain | Each release is built and tested by CI from its tag, and its `SHA256SUMS` is signed keylessly with Sigstore by the release workflow; `install.sh` checks every download against it, and the signature with cosign when it is installed (`ALANG_VERIFY=1` requires it), over TLS 1.3 or newer only. Renovate proposes a new version of a dependency or a workflow action only once it has been out for 3 days, so a hijacked release is usually pulled before it could be merged. | [install.sh](../install.sh), [release.yml](../.github/workflows/release.yml), [renovate.json](../renovate.json) |
| Attacks on `alang serve` | Without `--token-file`, HTTP listens on loopback only and refuses other `Host` names (DNS rebinding); with one, the bearer token is compared in constant time. HTTPS is TLS 1.3 or newer, with a hybrid post-quantum key exchange first where Java has it ([below](#post-quantum-cryptography)). Slow clients are cut off, JSON nesting is bounded, and the log escapes control and bidirectional characters that callers send. Responses the server makes are never sniffed, rendered, framed or cached (`nosniff`, a `default-src 'none'` CSP, `no-store`); `/health` tells a request the server would not admit only that it is up, not its version, and refuses a wrong token with a 401 that is counted and logged; a token or TLS key file whose permission bits let other users read or change it is a logged warning (access control lists are not checked). | [README](../README.md#tools-in-an-agent-host) |

## Post-quantum cryptography

A quantum computer large enough to run Shor's algorithm would break RSA and elliptic-curve cryptography, the
key exchanges and signatures of today's TLS among them. Traffic recorded now could be decrypted then ("harvest now,
decrypt later"), so key exchange is what must move first. Grover's algorithm only halves the strength of hashes and
symmetric keys, which leaves 256-bit ones at 128 bits: enough.

| What | Uses | After a quantum computer |
|------|------|-------------------------|
| `sha256`, `hmac_sha256`, `secret_eq` in programs, and the C backend's | SHA-256, HMAC-SHA-256 with the host's key | Safe: no public-key cryptography in the language |
| Package pins (E0706), release `SHA256SUMS`, `install.sh`'s check | SHA-256 | Safe |
| `alang serve --tls-cert`: key exchange | `X25519MLKEM768` first on Java 27 or newer (and `SecP256r1MLKEM768`, `SecP384r1MLKEM1024` where Java enables them); X25519 and ECDHE alone on Java 25 and the native binaries | Safe on Java 27; on Java 25 the log warns, and `--tls-pq-only` refuses to start ([SPEC §10](SPEC.md#10-tools-calling-alang-from-an-agent)) |
| `alang serve --tls-cert`: the certificate | RSA, EC or Ed25519, as the operator gives it | Forgeable only once such a computer exists, not before: replace it with an ML-DSA one when CAs and Java's TLS offer them |
| Bearer token, session and task ids | The operator's token (16 characters or more), compared in constant time; ids of 128 random bits | Safe, as the TLS that carries them is |
| Release signature (`SHA256SUMS.sigstore.json`) | Sigstore, ECDSA P-256 | Forgeable only once such a computer exists; `SHA256SUMS` and the TLS 1.3 download still protect an install |
| `install.sh` downloads | curl, TLS 1.3 or newer | Post-quantum where curl's TLS library and GitHub agree on `X25519MLKEM768` (OpenSSL 3.5 or newer) |

Until the native binaries are built with Java 27, serve HTTPS with the jar on Java 27 or newer, or put a proxy in
front that offers `X25519MLKEM768` (nginx or HAProxy on OpenSSL 3.5, Caddy 2.10) and keep `alang serve` on loopback.

## The escape hatches

Two builtins step outside the rules, on purpose and in plain sight, so that a review starts with a search:

```sh
grep -rn 'declassify(\|trust(' *.al
```

- `declassify(s)` reads a secret: for a value that is meant to be shown after all.
- `trust(x)` vouches for untrusted data: for a value the program has checked in a way the checker cannot see.

## Limits

What the language does not promise, so that the host can:

- **Control flow is not followed.** Untrusted data that picks which branch runs does not make that branch's values
  untrusted: `match page { "yes" => ..., _ => ... }` is how a program checks outside text. A program that maps a page
  to one of many values of its own still lets the page choose among them.
- **The caller is trusted.** A tool's arguments come from the model that called it, which the tool works for. A
  model that has itself read injected text elsewhere can still ask a tool for anything the tool allows; keep each
  tool's authority as small as its job.
- **Host fns run with the host's privileges.** What a host fn's command can reach is up to the host: run it with
  the least it needs, and validate its arguments there too. A host fn's `requires` are checked before each call.
- **Timing.** `secret_eq` and its step count do not depend on where two texts differ; other code that branches on
  a declassified secret may.
- **A declassified value is an ordinary one.** What `declassify(s)` returns is no longer redacted: a trap on it can
  say something about it, as `str[3](declassify(key))` traps with the key's length. Declassify only what may be
  shown, and check a value before a conversion that could trap on it.

## Reporting a vulnerability

Please report security issues privately through
[GitHub's security advisories](https://github.com/adamw7/alang/security/advisories/new) rather than in a public
issue.

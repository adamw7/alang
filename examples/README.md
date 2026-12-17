# Examples

Complete ALang programs, each with a `fn main` and `test` blocks; most expose `tool fn`s an agent can call
with JSON. CI type-checks every example, runs its tests, compares its output with
[`tests/examples/`](../tests/examples), and checks that the C backend prints the same bytes.

| Program | What it shows |
|---------|---------------|
| [hello.al](hello.al) | The smallest program |
| [fizzbuzz.al](fizzbuzz.al) | Loops, conditions, building text in a fixed-capacity `str` |
| [binary_search.al](binary_search.al) | A bounded `while` loop, `requires`/`ensures` contracts |
| [shapes.al](shapes.al) | Structs, enums with payloads, exhaustive `match`, value semantics |
| [text_tools.al](text_tools.al) | Text tools on the standard library: `words`, `to_upper`, `sort`, `contains`, `join` |
| [inventory.al](inventory.al) | State passed as a value and changed through `mut` parameters; results as enums |
| [rpn_calculator.al](rpn_calculator.al) | A tokenizer and an evaluation stack; errors as enum values instead of exceptions |
| [maze_bfs.al](maze_bfs.al) | Breadth-first search with a fixed-capacity queue in place of recursion |
| [primes.al](primes.al) | A sieve over `[bool; N]`, factoring, `ensures` clauses that call functions, loop limits derived from the math |
| [game_of_life.al](game_of_life.al) | Two-dimensional arrays, edges wrapping with `%`, boards as values `step` never changes |
| [sudoku.al](sudoku.al) | Backtracking on an explicit stack, `u16` bit sets, a step budget that gives up with a value, not a trap |
| [base64.al](base64.al) | Shifts and masks with the required parentheses; raw bytes returned as `list[u8; N]` |
| [task_scheduler.al](task_scheduler.al) | Topological sort, a tool that takes a list of structs, cycles reported as values |
| [stats.al](stats.al) | `f64` statistics and least squares, `sqrt`, float comparisons with a tolerance |
| [vending_machine.al](vending_machine.al) | A state machine: enum events as JSON input, `mut` state, an `ensures` on a `mut` parameter |
| [sorting.al](sorting.al) | Merge sort and quicksort without recursion, sortedness as a contract, a seeded pseudo-random generator |
| [helpers.al](helpers.al) | Helpers the standard library leaves out, to import or copy: pseudo-random numbers, a list of entries as an insertion-ordered map; parameters take any capacity (`list[Entry; _]`, `str[_]`) |
| [tally.al](tally.al) | `import "helpers.al";` instead of copying, `parse_i64`, and a `fn main(input: str[N])` reading stdin ([tally.in](tally.in)) |
| [expenses.al](expenses.al) | A data job: a CSV on stdin ([expenses.in](expenses.in)) summed per category in exact cents, bad rows counted, not fatal; the same `tool fn` over `alang call` and `alang serve` |
| [orders.al](orders.al) | A `host fn` for data the caller does not send: prices from the host ([orders_host.py](orders_host.py), named in [orders.hosts.json](orders.hosts.json)), a test binding it with `with`, an `Option` field that is `null` in JSON |
| [webhook.al](webhook.al) | A key the caller must never see: a `Secret<str[64]>` from the host, a signature checked with `hmac_sha256` and constant-time `secret_eq`, the verdict as an enum |
| [skills/](skills) | [Agent Skills](https://agentskills.io) telling an agent how to use a program's tools, each served beside its program and the built-in `skill://alang/SKILL.md`: [summarizing-expenses](skills/summarizing-expenses/SKILL.md) for expenses.al's `summarize` (`alang serve examples/expenses.al --skills examples/skills/summarizing-expenses`), [verifying-webhooks](skills/verifying-webhooks/SKILL.md) for webhook.al's `verify`, [ordering-tasks](skills/ordering-tasks/SKILL.md) for task_scheduler.al's `schedule`, [quoting-orders](skills/quoting-orders/SKILL.md) for orders.al's `quote`. Each one's `examples/request.md` is checked against the tool |
| [scoreboard.al](scoreboard.al) | The collection builtins: a `map` with `get_or` and `values`, `transform`, `retain`, `fold`, `extend`, `zip`, and `floor_key` on a `set`, with functions passed by name |
| [nbody.al](nbody.al) | The n-body benchmark: floats bit-for-bit equal in the interpreter and C, so a test matches the published figures to nine decimals; constants that call each other |
| [nqueens.al](nqueens.al) | Fast bitmask backtracking on `u32`s, no recursion, a loop limit derived from the search; every answer rechecked by a slow `ensures` |
| [shortest_path.al](shortest_path.al) | Dijkstra on `heap_push`/`heap_pop` over a compact adjacency array, held to a slow search between every two places; bad requests come back as values |
| [checksums.al](checksums.al) | A CRC-32 table computed once by a `const` at check time, tested against the bit-by-bit CRC and the built-in `crc32`; Luhn, ISBN-13 and IBAN checks that say what is wrong and where |
| [ledger.al](ledger.al) | Money that never goes missing: amounts parsed to exact cents, a `distinct` `Cents` type, `checked_add` instead of wrapping, all-or-nothing operations, and an `ensures` that 1000 random runs cannot break |
| [log_report.al](log_report.al) | A one-pass access-log summary over stdin ([log_report.in](log_report.in)): percentiles, busiest paths, and every bad line (too long, a 30 February, a status of 999) counted with its line number instead of stopping the report |
| [retries.al](retries.al) | Retrying a flaky `host fn` safely: busy and timeout are retried, a refusal is not; `uses` states the tool's authority; `limit calls <= 4` stops even a runaway retry loop (R0017) |
| [inbox.al](inbox.al) | Prompt injection that gets nowhere: emails are `untrusted<email>`, so no sender chooses where a mail goes or which is binned (E0803); a mail picks one of the program's own actions, a forward copies its body to the caller's address, sending is `confirm`, and a server-assigned id is vouched for with `trust` in one marked place |
| [link_preview.al](link_preview.al) | Fetching only what the caller allows: https on port 443, a host matching the caller's `glob_match` patterns, never a private or local address (`is_ip`, `is_public_ip`), and redirects (a page choosing the next URL) rechecked before the program `trust`s them; the title found with `re_find` |
| [invoices.al](invoices.al) | An `interface` with an `impl` for each of three structs, and generic functions bounded by it (`<T: Billable>`); exact cents with `parse_decimal` and `div_round`, money shown with `group_digits`, a due date moved off a weekend with `parse_date` and `weekday` |
| [rate_limiter.al](rate_limiter.al) | A sliding-window rate limiter on a `deque` per client, ISO 8601 times with offsets (`parse_datetime`), windows as text (`parse_duration`), held by a test to a full recount over 300 random streams |
| [config_check.al](config_check.al) | Every problem in a JSON configuration at once, each with its JSON Pointer: `json_keys`, `json_get` and `json_len` to read it, `from_json` into a struct with a default, `parse_variant` and `variants` for an enum, "did you mean" from `edit_distance`, and CIDRs checked before `cidr_contains` sees them |
| [file_modes.al](file_modes.al) | Flags: chmod's permissions as a `set[Perm]`, octal through `to_bits` and `from_bits`, symbolic changes (`u+x,go-w`) as `union` and `difference`, `complement` for what is left out, and all 512 modes checked both ways |

## Fast and reliable

The seven programs from nbody.al to retries.al show both at once. Each, as CI checks for every example:

- **checks with no warnings**, with worst-case memory known before it runs
  (`bin/alang check examples/shortest_path.al --memory`): no heap, no allocation that can fail;
- **passes its tests**, which hold each fast answer to a slow, obviously correct one: n-body energies to
  the published figures, bitmask N-Queens to a pairwise check, Dijkstra to Bellman-Ford, the CRC table to
  the bit-by-bit CRC and the built-in `crc32`, the ledger to its conservation law over 1000 seeded random
  runs;
- **prints the same bytes** from the interpreter and from the C `bin/alang build` writes, floats included;
- **survives `bin/alang fuzz`**: no argument at the tools' limits, and no stdin to `log_report.al`'s main,
  makes them trap. While writing them, fuzzing found that a connection from a place to itself overflowed
  `shortest_path.al`'s adjacency lists, and the tests caught a Luhn check doubling the wrong digits.

Each run costs steps, about one per statement, which `alang call` reports and which are the same on every
machine, every time. Steps, not seconds, are what a host budgets (100 million by default):

```sh
bin/alang call examples/nbody.al energy_after '{"steps": 1000}'
# {"ok": true, "result": -0.16908760523460614, "stdout": "", "steps": 185139}
bin/alang call examples/nqueens.al count_solutions '{"n": 8}'
# {"ok": true, "result": 92, "stdout": "", "steps": 34143}
bin/alang call examples/shortest_path.al fastest '{"edges": [{"from": "A", "to": "B", "minutes": 5}, {"from": "B", "to": "C", "minutes": 7}, {"from": "A", "to": "C", "minutes": 15}], "from": "A", "to": "C"}'
# {"ok": true, "result": {"Found": [{"minutes": 12, "stops": ["A", "B", "C"]}]}, "stdout": "", "steps": 419}
bin/alang call examples/ledger.al apply '{"ops": [{"Open": ["ann"]}, {"Deposit": ["ann", "0.10"]}, {"Deposit": ["ann", "0.20"]}, {"Withdraw": ["ann", "1"]}]}'
# {"ok": true, "result": {"balances": {"ann": 30}, "outcomes": ["Done", "Done", "Done", {"Insufficient": ["ann"]}]}, "stdout": "", "steps": 85}
bin/alang run examples/log_report.al < examples/log_report.in
bin/alang build examples/nbody.al -o nbody.c && cc -std=c99 -O2 nbody.c -o nbody -lm && ./nbody
```

## Safe with outside data

`inbox.al` and `link_preview.al` read text strangers wrote: emails, web pages, redirects. Before anything
runs, the checker follows that text and rejects every path by which it could choose where a mail goes, which
message is deleted or which URL is fetched next (E0803). The text may only pick one of the program's own
values, `Action.Forward` or `Refused.Internal`, and a forward copies its body only to a host fn parameter
marked `untrusted<email>`. Where a program vouches for outside data (a mail server's id, a rechecked
redirect), it says so with `trust(...)`, so `grep trust examples/*.al` finds every place. Remove either
`trust` and `bin/alang check` fails with E0803.

## Try them

```sh
bin/alang run examples/sudoku.al
bin/alang test examples/sorting.al
bin/alang tools examples/vending_machine.al
bin/alang check examples/game_of_life.al --memory
bin/alang run examples/tally.al < examples/tally.in
bin/alang run examples/expenses.al < examples/expenses.in
bin/alang run examples/invoices.al
bin/alang tools examples/inbox.al

bin/alang call examples/primes.al factorize '{"n": 600851475143}'
# {"ok": true, "result": [71, 839, 1471, 6857], "stdout": "", "steps": 4909}
bin/alang call examples/vending_machine.al simulate '{"events": [{"Coin": [200]}, {"Select": ["A2"]}, "Cancel"]}'
# {"ok": true, "result": [{"Credit": [200]}, {"Vended": ["Juice", 25]}, {"Refunded": [0]}], "stdout": "", "steps": 44}
bin/alang call examples/task_scheduler.al schedule '{"tasks": [{"name": "test", "deps": ["build"]}, {"name": "build", "deps": []}]}'
# {"ok": true, "result": {"Order": [["build", "test"]]}, "stdout": "", "steps": 63}
bin/alang call examples/stats.al fit_line '{"xs": [0, 1, 2], "ys": [1, 3, 5]}'
# {"ok": true, "result": {"Ok": [{"slope": 2.0, "intercept": 1.0, "r_squared": 1.0}]}, "stdout": "", "steps": 50}
bin/alang call examples/base64.al encode '{"data": "agents"}'
# {"ok": true, "result": "YWdlbnRz", "stdout": "", "steps": 38}
bin/alang call examples/rate_limiter.al admit '{"requests": [{"client": "ann", "at": "2026-12-13T10:00:00Z"}, {"client": "ann", "at": "2026-12-13T10:00:20Z"}, {"client": "ann", "at": "2026-12-13T10:00:40Z"}], "per_window": 2, "window": "1m"}'
# {"ok": true, "result": {"Ok": [["Allowed", "Allowed", {"Limited": [20]}]]}, "stdout": "", "steps": 60}
bin/alang call examples/file_modes.al chmod '{"mode": "644", "changes": "u+x,g=u,o-r"}'
# {"ok": true, "result": {"Ok": [{"mode": "770", "shown": "rwxrwx---"}]}, "stdout": "", "steps": 150}
bin/alang call examples/config_check.al check_config '{"text": "{\"servce\": \"api\"}"}'
# {"ok": true, "result": {"Invalid": [[{"at": "/", "message": "unknown key `servce`; did you mean `service`?"}, {"at": "/service", "message": "must be 1 to 32 lowercase letters, digits and dashes"}, {"at": "/allow", "message": "must be a list of 1 to 8 networks"}, {"at": "/upstreams", "message": "must be a list of 1 to 4 upstreams"}]]}, "stdout": "", "steps": 255}
bin/alang call examples/orders.al quote '{"lines": [{"sku": "tea", "qty": 2}]}' --hosts examples/orders.hosts.json
# {"ok": true, "result": {"total_cents": 700, "unknown": [], "note": null}, "host_calls": [{"fn": "price", "args": {"sku": "tea"}, "result": 350}], "stdout": "", "steps": 11}
```

To add an example, put `NAME.al` here and its exact `bin/alang run` output in `tests/examples/NAME.out`;
if its main reads stdin, put that input in `NAME.in` here. It must check with no warnings, and its tests
must pass.

# Patterns

Short programs that show how ALang does what other languages do with recursion, exceptions or a heap. The
guide to writing ALang is [AGENTS.md](../AGENTS.md).

## Generic functions and optional values

```alang
fn first_where<T>(xs: list[T; _], keep: fn(T) -> bool) -> Option<T> {
    for x in xs {
        if keep(x) {
            return Option.Some(x);
        }
    }
    return Option.None;
}

fn largest<T>(xs: list[T; _]) -> T
    requires len(xs) > 0
{
    var best: T = xs[0];
    for x in xs {
        if compare(x, best) > 0 {
            best = x;
        }
    }
    return best;
}

fn is_even(x: i64) -> bool {
    return x % 2 == 0;
}

fn parse_age(s: str[_]) -> Option<u8> {
    let n: i64 = parse_i64(trim(s))?;
    if n < 0 or n > 150 {
        return Option.None;
    }
    return Option.Some(u8(n));
}

fn main() {
    let xs: list[i64; 8] = [3, 8, 1, 6];
    if let Option.Some(v) = first_where(xs, is_even) {
        print(v, " ", largest(xs), " ", largest(["b", "a"]), " ", count_if(xs, is_even));
    }
    print(unwrap_or(parse_age(" 42 "), 0), " ", parse_age("x"));
}
```

## Replacing recursion with a work stack

```alang
// Sum of a binary tree stored in arrays: node i has children left[i] and right[i] (-1 = none).
const N: i64 = 5;
const VALUE: [i64; 5] = [1, 2, 3, 4, 5];
const LEFT: [i64; 5] = [1, 3, -1, -1, -1];
const RIGHT: [i64; 5] = [2, 4, -1, -1, -1];

fn tree_sum() -> i64 {
    var stack: list[i64; N] = [0];
    var total: i64 = 0;
    while len(stack) > 0 limit N {
        let node: i64 = pop(mut stack);
        total += VALUE[node];
        if LEFT[node] >= 0 {
            push(mut stack, LEFT[node]);
        }
        if RIGHT[node] >= 0 {
            push(mut stack, RIGHT[node]);
        }
    }
    return total;
}

fn main() {
    print(tree_sum());
}
```

## Reading input

```alang
// bin/alang run total.al < numbers.txt: one integer per line; anything else is reported, not trapped on.
fn main(input: str[65536]) {
    var total: i64 = 0;
    for line in split(input, '\n') {
        if len(line) > 32 {
            print("line too long: ", len(line), " bytes");
            continue;
        }
        let t: str[32] = trim(str[32](line));
        if is_int(t) {
            total += i64(t);
        } else if len(t) > 0 {
            print("not a number: ", t);
        }
    }
    print(total);
}
```

The loop builds no list, so the input can be as large as `fn main` accepts (up to 1 MiB).

A line with a shape is read with the groups of a regular expression, `re_captures`; `ok_or` turns the
`Option` of a failed match or parse into a `Result` that says why, and `?` passes that on:

```alang
struct Setting {
    key: str[32],
    value: i64,
}

// "name = 42": the name and the number, or why the line is not one.
fn parse_setting(line: str[64]) -> Result<Setting, str[48]> {
    let m: Option<list[str[64]; 3]> = re_captures(line, r"^\s*(\w{1,32})\s*=\s*(-?\d+)\s*$");
    let parts: list[str[64]; 3] = ok_or(m, "expected name = number")?;
    let value: i64 = ok_or(parse_i64(parts[2]), "number out of range")?;
    return Result.Ok(Setting(key: str[32](parts[1]), value: value));
}

fn main() {
    print(parse_setting("retries = 3"), " ", parse_setting("retries: 3"));
}

test "reads a setting, and says why one is not" {
    assert parse_setting(" width=80 ") == Result.Ok(Setting(key: "width", value: 80));
    assert parse_setting("width = 99999999999999999999") == Result.Err("number out of range");
}
```

The pieces are as wide as the line, so a long group cannot trap; `\w{1,32}` bounds the name before it is narrowed.

## Contracts

Contracts check intent: `requires` before the body, `ensures` (about `result`) after.

```alang
fn average(xs: list[f64; 32]) -> f64
    requires len(xs) > 0
    ensures result >= 0.0
{
    var sum: f64 = 0.0;
    for x in xs {
        sum += abs(x);
    }
    return sum / f64(len(xs));
}

test "an empty list breaks the contract" traps R0006 {
    average([]);
}
```

## Packages

A directory of `.al` files declared in `alang.json` beside the program (or above it),
`{"dependencies": {"text": {"path": "vendor/text", "sha256": "..."}}}`, is imported by name,
`import "@text/fmt.al" as text;`. Nothing is downloaded: vendor it in `path`, then `bin/alang deps prog.al
--lock` writes its `sha256`; an edited package fails `check` with E0706 until locked again
([SPEC.md §3.2](SPEC.md#32-packages)). A diagnostic or trap in an imported file names that file.

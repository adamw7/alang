// f-strings: f"x = {x}" is concat("x = ", x), the text of each part as print writes it.
struct Item {
    name: str[16],
    cents: i64,
}

enum Size {
    Small,
    Large(i64),
}

fn label(it: Item) -> str[48] {
    return f"{it.name}: {format_decimal(it.cents, 2)} EUR";
}

fn row(i: i64, it: Item) -> str[64] {
    return f"{pad_left(i, 3, ' ')} | {pad_right(it.name, 8, '.')} | {fixed(f64(it.cents) / 100.0, 1)}";
}

fn main() {
    let items: list[Item; 4] = [Item(name: "tea", cents: 350), Item(name: "cake", cents: 1299)];
    for i, it in items {
        print(row(i + 1, it));
        print(label(it));
    }
    let n: i64 = 7;
    let ok: bool = n > 3;
    print(f"n = {n}, n * 2 = {n * 2}, ok = {ok}, half = {f64(n) / 2.0}");
    let braces: str[8] = "a}b}";
    let twelve: str[4] = "12";
    let none: list[i64; 2] = [];
    print(f"{{\"n\": {n}}} {count(braces, '}')}");
    print(f"size {Size.Large(3)} {Size.Small} opt {parse_i64(twelve)} none {first(none)}");
    print(f"list {[1, 2, 3]} tuple {(1, twelve)} item {items[0]}");
    print(f"tab\there, unicode é \u{20AC}, hex \x41");
    print(f"", "|", f"plain", "|", concat("a", 1, true, 2.5));
    var log: str[64] = "log:";
    for i in 0..3 {
        append(mut log, f" [{i}]");
    }
    print(log);
    var msg: str[32] = "";
    msg = f"{len(items)} items";
    print(msg);
    let joined: str[32] = concat(n, "-", n);
    print(joined, " ", len(joined));
    print(f"{to_json(items[1])} {to_base(255, 16)} {group_digits(1234567, ',')}");
}

test "an f-string is concat" {
    let x: i64 = 5;
    let a: str[16] = f"x={x}";
    let b: str[16] = concat("x=", x);
    assert a == b;
    assert_eq(a, "x=5");
}

test "too long for its str" traps R0004 {
    let n: i64 = 123456;
    let s: str[4] = f"{n}";
    print(s);
}

test "panic writes the f-string" traps R0010 {
    let n: i64 = 3;
    panic(f"bad n: {n}");
}

test "printed" prints "7 apples\n" {
    let n: i64 = 7;
    print(f"{n} apples");
}

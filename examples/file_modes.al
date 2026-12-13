// Unix file permissions as flags. A `set[Perm]` holds any of Read, Write and Exec, with room for all three:
// `to_bits` turns it into the number chmod writes in octal, `from_bits` reads one back (as an `Option`, since
// a bit may stand for no variant), and `union`, `difference` and `complement` are chmod's `+`, `-` and what is
// left out. The tool applies symbolic changes ("u+x,go-w", "a=r") to a mode the way chmod does, with no umask,
// reports a change it cannot read as a value, and the tests check all 512 modes both ways.
//
//   bin/alang call examples/file_modes.al chmod '{"mode": "644", "changes": "u+x,g=u,o-r"}'

/// Declared so that the bits come out as chmod numbers them: Exec 1, Write 2, Read 4.
enum Perm {
    Exec,
    Write,
    Read,
}

struct Mode {
    user: set[Perm],
    group: set[Perm],
    other: set[Perm],
}

/// "755" or "0755".
fn parse_octal(s: str[_]) -> Option<Mode> {
    if not re_match(s, r"0?[0-7]{3}") {
        return Option.None;
    }
    let n: i64 = parse_i64(s, 8)?;
    let user: Option<set[Perm]> = from_bits(u64((n >> 6) & 7));
    let group: Option<set[Perm]> = from_bits(u64((n >> 3) & 7));
    let other: Option<set[Perm]> = from_bits(u64(n & 7));
    return Option.Some(Mode(user: user?, group: group?, other: other?));
}

fn octal(m: Mode) -> str[3] {
    let n: u64 = (to_bits(m.user) << 6) | (to_bits(m.group) << 3) | to_bits(m.other);
    return pad_left(to_base(n, 8), 3, '0');
}

/// "rwxr-xr--", as ls shows it.
fn symbolic(m: Mode) -> str[9] {
    var s: str[9] = "";
    for p in [m.user, m.group, m.other] {
        push(mut s, if contains(p, Perm.Read) then 'r' else '-');
        push(mut s, if contains(p, Perm.Write) then 'w' else '-');
        push(mut s, if contains(p, Perm.Exec) then 'x' else '-');
    }
    return s;
}

enum Bad {
    /// The mode is not three octal digits.
    Mode,
    /// The clause at this index (from 0) is not [ugoa]*[+-=][rwx]* or names u, g or o after its operator.
    Clause(i64),
}

/// What a clause's permissions name: letters, or a copy of one class's ("g=u").
fn perms_of(m: Mode, text: str[_]) -> Option<set[Perm]> {
    if text == "u" {
        return Option.Some(m.user);
    }
    if text == "g" {
        return Option.Some(m.group);
    }
    if text == "o" {
        return Option.Some(m.other);
    }
    var p: set[Perm] = [];
    for c in text {
        match c {
            'r' => { insert(mut p, Perm.Read); }
            'w' => { insert(mut p, Perm.Write); }
            'x' => { insert(mut p, Perm.Exec); }
            _ => {
                return Option.None;
            }
        }
    }
    return Option.Some(p);
}

fn change(old: set[Perm], op: u8, p: set[Perm]) -> set[Perm] {
    return match op {
        '+' => union(old, p),
        '-' => difference(old, p),
        _ => p,
    };
}

/// Applies one clause, such as "go-w", to the mode; false, changing nothing, if it is not one.
fn apply(m: mut Mode, clause: str[_]) -> bool {
    let at: i64 = find_index_of_op(clause);
    if at < 0 {
        return false;
    }
    var who: str[4] = "";
    for c in clause[0..at] {
        if not contains("ugoa", c) or len(who) == cap(who) {
            return false;
        }
        push(mut who, c);
    }
    if who == "" or contains(who, 'a') {
        who = "ugo";
    }
    let Option.Some(p): Option<set[Perm]> = perms_of(m, clause[at + 1..]) else {
        return false;
    };
    let op: u8 = clause[at];
    // Each class changes from the mode as it was before this clause: "g=u" then reads u's old value.
    let before: Mode = m;
    if contains(who, 'u') {
        m.user = change(before.user, op, p);
    }
    if contains(who, 'g') {
        m.group = change(before.group, op, p);
    }
    if contains(who, 'o') {
        m.other = change(before.other, op, p);
    }
    return true;
}

fn find_index_of_op(clause: str[_]) -> i64 {
    for i, c in clause {
        if c == '+' or c == '-' or c == '=' {
            return i;
        }
    }
    return -1;
}

struct Changed {
    /// Three octal digits: "755".
    mode: str[3],
    /// As ls shows it: "rwxr-xr-x".
    shown: str[9],
}

/// Applies chmod's symbolic changes, clauses separated by commas ("u+x,go-w", "a=r", "g=u"), to an octal
/// mode such as "644", and returns the new mode.
tool fn chmod(mode: str[4], changes: str[64]) -> Result<Changed, Bad> {
    var m: Mode = ok_or(parse_octal(mode), Bad.Mode)?;
    for i, clause in split(changes, ',') {
        let done: bool = apply(mut m, clause);
        if not done {
            return Result.Err(Bad.Clause(i));
        }
    }
    return Result.Ok(Changed(mode: octal(m), shown: symbolic(m)));
}

fn main() {
    let cases: list[(str[4], str[16]); 8] = [("644", "u+x"), ("755", "go-rx"), ("600", "g=u,o=g"), ("777", "a-w,u+w"), ("0640", "o=r"),
        ("640", "u+s"), ("8", "a+r")];
    for (mode, changes) in cases {
        print(pad_right(mode, 5, ' '), pad_right(changes, 9, ' '), chmod(mode, changes));
    }
    let m: Mode = unwrap_or(parse_octal("750"), Mode(user: [], group: [], other: []));
    print("750: others may not ", complement(m.other), "; the group may not ", complement(m.group));
}

test "every mode reads back as itself" {
    for n in 0..512 {
        let text: str[3] = pad_left(to_base(n, 8), 3, '0');
        let Option.Some(m): Option<Mode> = parse_octal(text) else {
            panic("every three octal digits are a mode");
        };
        assert octal(m) == text;
        assert to_bits(m.user) == u64(n / 64);
    }
}

test "the bits are chmod's" {
    let rw: set[Perm] = [Perm.Read, Perm.Write];
    assert to_bits(rw) == 6;
    let five: Option<set[Perm]> = from_bits(5);
    let eight: Option<set[Perm]> = from_bits(8);
    assert five == Option.Some([Perm.Exec, Perm.Read]);
    assert is_none(eight);
    assert complement(rw) == [Perm.Exec];
}

test "symbolic changes as chmod makes them" {
    assert chmod("644", "u+x") == Result.Ok(Changed(mode: "744", shown: "rwxr--r--"));
    assert chmod("755", "go-rx") == Result.Ok(Changed(mode: "700", shown: "rwx------"));
    assert chmod("640", "g=u,o=g") == Result.Ok(Changed(mode: "666", shown: "rw-rw-rw-"));
    assert chmod("777", "a-w,u+w") == Result.Ok(Changed(mode: "755", shown: "rwxr-xr-x"));
    assert chmod("123", "=") == Result.Ok(Changed(mode: "000", shown: "---------"));
    assert chmod("750", "o=u") == Result.Ok(Changed(mode: "757", shown: "rwxr-xrwx"));
}

test "what chmod would not read is an error that says where" {
    assert chmod("8", "u+x") == Result.Err(Bad.Mode);
    assert chmod("0644", "u+x,g+s") == Result.Err(Bad.Clause(1));
    assert chmod("644", "u+x,,o-r") == Result.Err(Bad.Clause(1));
    assert chmod("644", "z+r") == Result.Err(Bad.Clause(0));
    assert chmod("644", "u+wr,uuuuu+x") == Result.Err(Bad.Clause(1));
}

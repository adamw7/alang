// Bit flags: a set of an enum whose variants carry no values, with room for every variant.
enum Perm {
    Read,
    Write,
    Exec,
}

struct File {
    name: str[16],
    perms: set[Perm],
}

fn rwx(p: set[Perm]) -> str[3] {
    var out: str[3] = "";
    for x in variants(Perm) {
        if contains(p, x) {
            push(mut out, match x { Perm.Read => 'r', Perm.Write => 'w', Perm.Exec => 'x' });
        } else {
            push(mut out, '-');
        }
    }
    return out;
}

fn grant(f: mut File, p: Perm) {
    insert(mut f.perms, p);
}

fn main() {
    var f: File = File(name: "run.sh", perms: [Perm.Read]);
    grant(mut f, Perm.Exec);
    print(f.name, " ", rwx(f.perms), " ", to_bits(f.perms), " cap ", cap(f.perms));
    print("missing: ", rwx(complement(f.perms)));
    for n in 0..9 {
        let p: Option<set[Perm]> = from_bits(u64(n));
        match p {
            Option.Some(s) => { print(n, " ", rwx(s)); }
            Option.None => { print(n, " no such flags"); }
        }
    }
    let two: Option<set[Perm; 2]> = from_bits(7);
    print(two, " ", from_json_perms("[\"Write\", \"Read\"]"));
    var none: set[Perm] = [];
    print(complement(none), " ", to_bits(complement(complement(none))));
}

fn from_json_perms(s: str[64]) -> u64 {
    let p: Option<set[Perm]> = from_json(s);
    return to_bits(unwrap_or(p, []));
}

test "flags round-trip through bits" {
    for n in 0..8 {
        let p: Option<set[Perm]> = from_bits(u64(n));
        assert to_bits(unwrap_or(p, [])) == u64(n);
    }
}

test "a smaller set cannot take every flag" {
    var all: set[Perm] = [Perm.Read, Perm.Write, Perm.Exec];
    let small: set[Perm; 2] = [Perm.Read];
    all = small;
    assert to_bits(all) == 1;
}

// Secrets: made, stored, passed on and used without being seen.
struct Creds {
    user: str[16],
    token: Secret<str[32]>,
}

enum Auth {
    Anonymous,
    Bearer(Secret<str[32]>),
}

fn token_of(a: Auth) -> Option<Secret<str[32]>> {
    match a {
        Auth.Bearer(t) => { return Option.Some(t); }
        Auth.Anonymous => { return Option.None; }
    }
}

fn head_of<T>(xs: list[T; _]) -> T
    requires len(xs) > 0
{
    return xs[0];
}

fn keep_long(s: Secret<str[64]>) -> bool {
    return len(declassify(s)) > 3;
}

fn main() {
    let k: Secret<str[64]> = seal("abc");
    let c: Creds = Creds(user: "ann", token: seal("t0k"));
    var keys: list[Secret<str[64]>; 4] = [];
    push(mut keys, k);
    push(mut keys, seal("defg"));
    insert(mut keys, 0, seal("hijkl"));
    print(len(keys), " ", c.user, " ", secret_eq(head_of(keys), "hijkl"));
    retain(mut keys, keep_long);
    print(len(keys));
    var byName: map[str[8], Secret<i64>; 4] = [];
    byName["a"] = seal(1);
    byName["b"] = seal(2);
    print(declassify(get_or(byName, "b", seal(0))) + declassify(byName["a"]));
    print(secret_eq(k, "abc"), " ", secret_eq(k, "abd"), " ", secret_eq("ab", k), " ", secret_eq("", ""));
    print(hmac_sha256(seal("key"), "The quick brown fox jumps over the lazy dog"));
    print(hmac_sha256("", ""));
    let long: str[100] = repeat("k", 100);
    print(hmac_sha256(long, [u8(1), 2, 3]));
    if let Option.Some(t) = token_of(Auth.Bearer(seal("xyz"))) {
        print(secret_eq(t, "xyz"));
    }
    let o: Option<Secret<i64>> = Option.None;
    print(is_none(o), " ", declassify(unwrap_or(o, seal(7))));
    let from: Option<Creds> = from_json("{\"user\": \"bo\", \"token\": \"zz\"}");
    if let Option.Some(cr) = from {
        print(cr.user, " ", secret_eq(cr.token, "zz"));
    }
    let pair: (Secret<str[8]>, i64) = (seal("p"), 2);
    print(pair.1);
}

test "a secret goes in and out of a struct unchanged" {
    let c: Creds = Creds(user: "x", token: seal("tok"));
    assert declassify(c.token) == "tok";
    assert secret_eq(c.token, "tok");
}

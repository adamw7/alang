// expect: E0801
struct Creds {
    user: str[16],
    token: Secret<str[32]>,
}

fn show<T>(x: T) {
    print(x);
}

fn by_token(c: Creds) -> Secret<str[32]> {
    return c.token;
}

fn main() {
    let k: Secret<str[8]> = seal("abc");
    let c: Creds = Creds(user: "ann", token: seal("t0k"));
    print(k);
    print("user ", c);
    var s: str[64] = "";
    append(mut s, k);
    let same: bool = k == seal("abc");
    let before: bool = c < c;
    let h: str[64] = sha256(k);
    let j: str[128] = to_json(c);
    var all: list[Creds; 4] = [c];
    sort(mut all);
    sort_by_key(mut all, by_token);
    let found: bool = contains(all, c);
    show(k);
    assert_eq(k, k);
}

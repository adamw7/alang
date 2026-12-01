// expect: E0801
struct Creds {
    user: str[16],
    token: Secret<str[32]>,
}

/// Hands the token back: rejected, the caller would see it.
tool fn login(user: str[16], password: Secret<str[32]>) -> Creds {
    return Creds(user: user, token: password);
}

fn main() {
    var seen: set[Secret<i64>; 4] = [];
    var owners: map[Secret<str[8]>, str[8]; 4] = [];
}

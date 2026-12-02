// Untrusted data (SPEC §10.3): what a host fn's untrusted reply may and may not reach, and trust(x).
host fn fetch(url: str[256]) -> untrusted Result<str[1024], str[64]>;
host fn send(to: str[64], body: untrusted str[1024]) -> bool;

enum Answer {
    Yes,
    No,
}

/// The body may be untrusted; the address is the caller's.
tool fn forward(url: str[256], to: str[64]) -> bool {
    let page: str[1024] = unwrap_or(fetch(url), "");
    return send(to, page);
}

/// Picks one of the program's own addresses by what the page says: the page does not write the address.
tool fn decide(url: str[256]) -> bool {
    let page: str[1024] = unwrap_or(fetch(url), "");
    let a: Answer = match trim(page) {
        "yes" => Answer.Yes,
        _ => Answer.No,
    };
    let to: str[64] = if a == Answer.Yes then "yes@example.com" else "no@example.com";
    return send(to, "decided");
}

/// Vouches for the page's first word, where that is intended.
tool fn vouched(url: str[256]) -> bool {
    let page: str[1024] = unwrap_or(fetch(url), "");
    let first: str[64] = str[64](trim(page[0..5]));
    return send(trust(first), "hi");
}

fn main() {
    print(trust("text"), " ", trust(3), " ", trust([1, 2]));
    let n: i64 = trust(len("abc"));
    print(n);
}

fn yes_page(url: str[256]) -> Result<str[1024], str[64]> {
    return Result.Ok(" yes ");
}

fn only_yes(to: str[64], body: str[1024]) -> bool {
    return to == "yes@example.com" or to == "yes";
}

test "the match picks the address" with fetch = yes_page, send = only_yes {
    assert decide("https://example.com");
    assert vouched("https://example.com");
    assert not forward("https://example.com", "no@example.com");
}

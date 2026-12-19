// expect: E0803
// A `requires` or `ensures` clause runs as the body does: what it passes on to a host fn is checked the same.
host fn fetch(url: str[64]) -> untrusted str[256];
host fn send(to: str[256]) -> bool;
/// Takes outside text, but its `requires` hands the text on to send.
host fn note(body: untrusted str[256]) -> bool
    requires sent(body)
    requires len(body) > 0;

fn sent(to: str[256]) -> bool {
    return send(to);
}

fn before(to: str[256]) -> bool
    requires sent(to)
    requires len(to) > 0
{
    return true;
}

fn after(to: str[256]) -> bool
    ensures sent(to)
{
    return true;
}

fn fetched(url: str[64]) -> str[256]
    ensures sent(result)
{
    return fetch(url);
}

tool fn mail(url: str[64]) -> bool {
    let page: str[256] = fetch(url);
    let a: bool = before(page);
    let b: bool = after(page);
    let c: bool = note(page);
    let d: str[256] = fetched(url);
    return a and b and c and len(d) > 0;
}

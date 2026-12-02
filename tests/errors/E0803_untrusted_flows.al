// expect: E0803
// Untrusted data reaching host fn parameters that take none: directly, through a helper, a `mut` parameter and a
// struct field, a function value, a loop, an in-place loop and an imported-style chain of calls.
host fn fetch(url: str[256]) -> untrusted Result<str[1024], str[64]>;
host fn send(to: str[64], body: untrusted str[1024]) -> bool;
host fn log_line(line: str[128]) -> bool;

struct Mail {
    to: str[64],
    body: str[1024],
}

fn notify(addr: str[64]) -> bool {
    return send(addr, "hello");
}

fn extract(page: str[1024]) -> str[64] {
    return str[64](trim(page[0..10]));
}

fn fill_mail(m: mut Mail, page: str[1024]) {
    m.to = extract(page);
}

fn apply(f: fn(str[64]) -> bool, x: str[64]) -> bool {
    return f(x);
}

fn page_of(url: str[256]) -> Result<str[1024], str[64]> {
    let p: str[1024] = fetch(url)?;
    return Result.Ok(p);
}

tool fn direct(url: str[256]) -> bool {
    let page: str[1024] = unwrap_or(fetch(url), "");
    return send(extract(page), "x");
}

tool fn helper(url: str[256]) -> bool {
    let page: str[1024] = unwrap_or(page_of(url), "");
    return notify(extract(page));
}

tool fn through_mut(url: str[256]) -> bool {
    var m: Mail = Mail(to: "me@example.com", body: "");
    fill_mail(mut m, unwrap_or(fetch(url), ""));
    return send(m.to, m.body);
}

tool fn fn_value(url: str[256]) -> bool {
    let page: str[1024] = unwrap_or(fetch(url), "");
    return apply(notify, extract(page));
}

tool fn in_loop(url: str[256]) -> i64 {
    let page: str[1024] = unwrap_or(fetch(url), "");
    var n: i64 = 0;
    var last: str[128] = "";
    for line in split(page, '\n') {
        let _ok: bool = log_line(last);
        last = str[128](line[0..10]);
        n += 1;
    }
    return n;
}

tool fn error_text(url: str[256]) -> bool {
    match fetch(url) {
        Result.Ok(_) => { return true; }
        Result.Err(why) => { return log_line(str[128](why)); }
    }
}

fn fetch_logged(url: str[64]) -> str[1024] {
    let _ok: bool = log_line(str[128](url));
    return unwrap_or(fetch(str[256](url)), "");
}

// Clean urls given to a function that logs and fetches them: no error.
tool fn pages(urls: list[str[64]; 4]) -> list[str[1024]; 4] {
    return transform(urls, fetch_logged);
}

// Urls taken from the pages, then logged: an error.
tool fn follow(urls: list[str[64]; 4]) -> list[str[1024]; 4] {
    let ps: list[str[1024]; 4] = transform(urls, fetch_logged);
    let next: list[str[64]; 4] = transform(ps, extract);
    return transform(next, fetch_logged);
}

// `for x in mut xs` writes each element itself: the page lands in the list.
tool fn in_place(url: str[256]) -> bool {
    var tos: list[str[64]; 2] = ["me@example.com"];
    for to in mut tos {
        to = extract(unwrap_or(fetch(url), ""));
    }
    return send(tos[0], "x");
}

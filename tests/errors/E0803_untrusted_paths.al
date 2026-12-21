// expect: E0803 W0314
// Untrusted data reaching a host fn parameter that takes none along paths E0803_untrusted_flows.al does not take:
// assigned in an if, a while and a while let, bound by let-else, given by a loop's break value, carried by a tuple,
// a repeat and a unary operator, written at an untrusted index, and sent through a function value held in a
// struct field, an array, a local variable and a parameter.
host fn fetch(url: str[256]) -> untrusted Result<str[1024], str[64]>;
host fn fetch_n(url: str[256]) -> untrusted i64;
host fn send(to: str[64], body: untrusted str[1024]) -> bool;
host fn log_n(n: i64) -> bool;

struct Handler {
    run: fn(str[64]) -> bool,
}

fn notify(addr: str[64]) -> bool {
    return send(addr, "hello");
}

fn page(url: str[256]) -> str[1024] {
    return unwrap_or(fetch(url), "");
}

fn extract(p: str[1024]) -> str[64] {
    return str[64](trim(p[0..10]));
}

fn apply(f: fn(str[64]) -> bool, x: str[64]) -> bool {
    return f(x);
}

tool fn in_if(url: str[256]) -> bool {
    let p: str[1024] = page(url);
    var to: str[64] = "me@example.com";
    if len(p) > 10 {
        to = extract(p);
    } else if len(p) > 5 {
        to = "you@example.com";
    } else {
        to = "them@example.com";
    }
    return send(to, "x");
}

tool fn in_while(url: str[256]) -> bool {
    let p: str[1024] = page(url);
    var to: str[64] = "";
    var i: i64 = 0;
    while i < 10 and i < len(p) limit 10 {
        push(mut to, p[i]);
        i += 1;
    }
    return send(to, "x");
}

tool fn in_while_let(url: str[256]) -> bool {
    var parts: list[str[64]; 4] = [];
    let _ok: bool = try_split(mut parts, extract(page(url)), ',');
    var sent: bool = false;
    while let Option.Some(to) = first(parts) limit 1 {
        sent = send(to, "x");
        break;
    }
    return sent;
}

tool fn in_let_else(url: str[256]) -> bool {
    var parts: list[str[64]; 4] = [];
    let _ok: bool = try_split(mut parts, extract(page(url)), ',');
    let Option.Some(to): Option<str[64]> = first(parts) else {
        return false;
    };
    return send(to, "x");
}

tool fn in_loop_value(url: str[256]) -> bool {
    let p: str[1024] = page(url);
    let to: str[64] = for w in split(p, ' ') {
        if len(w) < 64 {
            break str[64](w);
        }
    } else "me@example.com";
    return send(to, "x");
}

tool fn in_tuple(url: str[256]) -> bool {
    let pair: (str[64], i64) = (extract(page(url)), 1);
    return send(pair.0, "x");
}

tool fn in_repeat_and_unary(url: str[256]) -> bool {
    let n: i64 = fetch_n(url);
    let ns: [i64; 2] = [-n; 2];
    return log_n(ns[0]);
}

tool fn at_index(url: str[256]) -> bool {
    var counts: [i64; 4] = [0, 0, 0, 0];
    counts[clamp(fetch_n(url), 0, 3)] = 1;
    return log_n(counts[0]);
}

tool fn in_field_fn(url: str[256]) -> bool {
    let h: Handler = Handler(run: notify);
    return h.run(extract(page(url)));
}

tool fn in_array_fn(url: str[256]) -> bool {
    let hs: [fn(str[64]) -> bool; 1] = [notify];
    return hs[0](extract(page(url)));
}

tool fn in_local_fn(url: str[256]) -> bool {
    let g: fn(str[64]) -> bool = notify;
    let parts: list[str[64]; 1] = [extract(page(url))];
    return any(parts, g);
}

tool fn in_param_fn(url: str[256]) -> bool {
    let g: fn(str[64]) -> bool = notify;
    return apply(g, extract(page(url)));
}

// A sliding-window rate limiter: each client may make at most N requests in any window of, say, a minute.
// Each client keeps the times of its admitted requests in a `deque`, oldest first: times that have left the
// window come off the front and a new one goes on the back, both without moving the rest, so a decision costs
// the same however full the window is. A limited request learns how long to wait (`format_duration`). The
// tests hold the fast limiter to a slow one that counts every window from scratch, over 300 seeded random
// streams of requests: it never admits one request too many, and never refuses one it could have admitted.
//
//   bin/alang call examples/rate_limiter.al admit '{"requests": [{"client": "ann", "at": "2026-12-13T10:00:00Z"}], "per_window": 2, "window": "1m"}'

const MAX_PER_WINDOW: i64 = 64;
const MAX_CLIENTS: i64 = 16;
const MAX_REQUESTS: i64 = 64;

struct Request {
    client: str[16],
    /// When it arrived: an ISO 8601 time with its offset, "2026-12-13T10:00:00Z".
    at: str[32],
}

enum Decision {
    Allowed,
    /// Refused: the seconds until the oldest request in the window leaves it.
    Limited(i64),
    /// The time is not ISO 8601, or earlier than the request before it.
    BadTime,
    /// More different clients than the limiter can follow (16): refused rather than forgotten.
    TooManyClients,
}

struct Client {
    name: str[16],
    /// The times of its admitted requests still in the window, oldest first.
    times: deque[i64; MAX_PER_WINDOW],
}

struct Limiter {
    per_window: i64,
    window: i64,
    clients: list[Client; MAX_CLIENTS],
    last: i64,
}

fn limiter(per_window: i64, window: i64) -> Limiter {
    return Limiter(per_window: per_window, window: window, clients: [], last: i64.MIN);
}

/// Decides one request at time t (seconds), and remembers it if it is allowed.
fn decide(l: mut Limiter, client: str[16], t: i64) -> Decision {
    if t < l.last {
        return Decision.BadTime;
    }
    l.last = t;
    var i: i64 = find_index_of(l.clients, client);
    if i < 0 {
        if len(l.clients) == cap(l.clients) {
            return Decision.TooManyClients;
        }
        push(mut l.clients, Client(name: client, times: []));
        i = len(l.clients) - 1;
    }
    // A time leaves the window once the window's length has passed since it.
    while len(l.clients[i].times) > 0 and l.clients[i].times[0] <= t - l.window limit MAX_PER_WINDOW {
        let _: i64 = pop_front(mut l.clients[i].times);
    }
    if len(l.clients[i].times) < l.per_window {
        push(mut l.clients[i].times, t);
        return Decision.Allowed;
    }
    return Decision.Limited(l.clients[i].times[0] + l.window - t);
}

fn find_index_of(clients: list[Client; MAX_CLIENTS], name: str[16]) -> i64 {
    for i, c in clients {
        if c.name == name {
            return i;
        }
    }
    return -1;
}

/// Decides, in order, whether each request may go ahead: a client may make at most `per_window` requests in
/// any `window` ("1m", "30s", "1h"). The requests must be in time order.
tool fn admit(
    requests: list[Request; MAX_REQUESTS],
    per_window: i64,
    /// A duration from 1 second to 1 day: "1m", "90s", "1h30m".
    window: str[16],
) -> Result<list[Decision; MAX_REQUESTS], str[64]>
    requires per_window >= 1 and per_window <= MAX_PER_WINDOW
{
    let seconds: i64 = ok_or(parse_duration(trim(window)), "window is not a duration such as 1m or 30s")?;
    if seconds < 1 or seconds > 86400 {
        return Result.Err("window must be from 1 second to 1 day");
    }
    var l: Limiter = limiter(per_window, seconds);
    var out: list[Decision; MAX_REQUESTS] = [];
    for r in requests {
        match parse_datetime(trim(r.at)) {
            Option.Some(t) => {
                let d: Decision = decide(mut l, r.client, t);
                push(mut out, d);
            }
            Option.None => { push(mut out, Decision.BadTime); }
        }
    }
    return Result.Ok(out);
}

fn main() {
    // A client that bursts, one that keeps a steady pace, and a burst again once the window has moved on.
    var l: Limiter = limiter(3, 60);
    let base: i64 = unwrap_or(parse_datetime("2026-12-13T10:00:00Z"), 0);
    let stream: list[(str[16], i64); 12] = [("burst", 0), ("burst", 1), ("steady", 2), ("burst", 2), ("burst", 3),
        ("burst", 20), ("steady", 30), ("steady", 59), ("burst", 60), ("burst", 61), ("steady", 61), ("burst", 62)];
    for (client, offset) in stream {
        let d: Decision = decide(mut l, client, base + offset);
        var note: str[48] = "";
        if let Decision.Limited(wait) = d {
            append(mut note, "  retry after ", format_duration(wait));
        }
        print(format_time(rem_euclid(base + offset, 86400)), "  ", pad_right(client, 7, ' '), variant_name(d), note);
    }
}

/// The decisions on a stream of (client, time) requests, made by one limiter in order.
fn decisions(per_window: i64, window: i64, stream: list[(str[16], i64); _]) -> list[Decision; MAX_REQUESTS] {
    var l: Limiter = limiter(per_window, window);
    var out: list[Decision; MAX_REQUESTS] = [];
    for (client, t) in stream {
        let d: Decision = decide(mut l, client, t);
        push(mut out, d);
    }
    return out;
}

test "a burst is cut at the limit and admitted again as the window moves" {
    let stream: list[(str[16], i64); 7] = [("a", 100), ("a", 101), ("a", 102), ("b", 102), ("a", 109), ("a", 110), ("a", 99)];
    assert decisions(2, 10, stream) == [Decision.Allowed, Decision.Allowed, Decision.Limited(8), Decision.Allowed,
        Decision.Limited(1), Decision.Allowed, Decision.BadTime];
}

test "the tool reads times with offsets and durations as text" {
    let r: Result<list[Decision; MAX_REQUESTS], str[64]> = admit([
        Request(client: "ann", at: "2026-12-13T10:00:00Z"),
        Request(client: "ann", at: "2026-12-13T11:00:30+01:00"),
        Request(client: "ann", at: "2026-12-13T10:00:45Z"),
        Request(client: "ann", at: "yesterday"),
    ], 2, "1m");
    assert r == Result.Ok([Decision.Allowed, Decision.Allowed, Decision.Limited(15), Decision.BadTime]);
    assert is_err(admit([], 2, "a while"));
    assert is_err(admit([], 2, "2d"));
}

test "a seventeenth client is refused, not forgotten" {
    var stream: list[(str[16], i64); 18] = [];
    for i in 0..MAX_CLIENTS {
        var name: str[16] = "c";
        append(mut name, i);
        push(mut stream, (name, 0));
    }
    push(mut stream, ("late", 1));
    push(mut stream, ("c0", 1));
    let d: list[Decision; MAX_REQUESTS] = decisions(1, 60, stream);
    assert count(d, Decision.Allowed) == MAX_CLIENTS;
    assert d[16] == Decision.TooManyClients;
    assert d[17] == Decision.Limited(59);
}

/// The slow way: how many of the requests before k that were admitted for k's client fall in the window
/// that ends at time `at`.
fn in_window(clients: list[i64; 64], times: list[i64; 64], allowed: list[bool; 64], k: i64, at: i64, window: i64) -> i64 {
    var n: i64 = 0;
    for j in 0..k {
        if allowed[j] and clients[j] == clients[k] and times[j] > at - window {
            n += 1;
        }
    }
    return n;
}

test "it admits exactly what a full recount allows, over 300 random streams" {
    var rng: u64 = 2026;
    for run in 0..300 {
        let per: i64 = random_int(mut rng, 1, 5);
        let window: i64 = random_int(mut rng, 1, 30);
        var l: Limiter = limiter(per, window);
        var clients: list[i64; 64] = [];
        var times: list[i64; 64] = [];
        var allowed: list[bool; 64] = [];
        var t: i64 = 0;
        for k in 0..64 {
            t += random_int(mut rng, 0, 3);
            let c: i64 = random_int(mut rng, 0, 3);
            push(mut clients, c);
            push(mut times, t);
            var name: str[16] = "client-";
            append(mut name, c);
            let d: Decision = decide(mut l, name, t);
            push(mut allowed, d == Decision.Allowed);
            // Admitted exactly when the recount leaves room.
            assert allowed[k] == (in_window(clients, times, allowed, k, t, window) < per);
            if let Decision.Limited(wait) = d {
                // Waiting that long is enough, and a second less would not be.
                assert in_window(clients, times, allowed, k, t + wait, window) < per;
                assert in_window(clients, times, allowed, k, t + wait - 1, window) >= per;
            }
        }
    }
}

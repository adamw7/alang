// Checking a service's JSON configuration the way a careful reviewer would: every problem at once, each with
// the path to it, and "did you mean" for a misspelt key or level (`edit_distance`). The text is read with
// JSON Pointers (`json_keys`, `json_get`, `json_len`) so that a wrong value is a message rather than a
// failed parse, then each upstream is read into a typed struct with `from_json`, whose missing `weight` takes
// the field's default. Durations are text ("1m30s", `parse_duration`); networks are CIDRs, and the checked
// configuration answers whether an address may connect (`cidr_contains`).
//
//   bin/alang call examples/config_check.al check_config '{"text": "{\"service\": \"api\", \"level\": \"info\", ...}"}'

const MAX_PROBLEMS: i64 = 16;

enum Level {
    Debug,
    Info,
    Warn,
    Error,
}

struct Upstream {
    name: str[16],
    /// An https URL.
    url: str[128],
    /// Its share of the traffic, from 1 to 100.
    weight: i64 = 1,
}

struct Config {
    service: str[32],
    level: Level,
    timeout_seconds: i64,
    /// The networks that may connect, as CIDRs: "10.0.0.0/8".
    allow: list[str[64]; 8],
    upstreams: list[Upstream; 4],
}

struct Problem {
    /// Where, as a JSON Pointer: "/upstreams/1/url".
    at: str[48],
    message: str[96],
}

enum Checked {
    Valid(Config),
    /// The first 16 problems, in the order of the text.
    Invalid(list[Problem; MAX_PROBLEMS]),
}

const TOP_KEYS: list[str[16]; 5] = ["service", "level", "timeout", "allow", "upstreams"];
const UPSTREAM_KEYS: list[str[16]; 3] = ["name", "url", "weight"];

fn note(problems: mut list[Problem; MAX_PROBLEMS], at: str[48], message: str[_]) {
    if len(problems) < cap(problems) {
        push(mut problems, Problem(at: at, message: str[96](truncate(message, 96, "..."))));
    }
}

/// The known word nearest to `word`, if one is at most 2 edits away.
fn nearest(word: str[_], known: list[str[16]; _]) -> Option<str[16]> {
    var best: Option<str[16]> = Option.None;
    var best_distance: i64 = 3;
    if len(word) > 64 {
        return best;
    }
    for k in known {
        let d: i64 = edit_distance(to_lower(word), k);
        if d < best_distance {
            best = Option.Some(k);
            best_distance = d;
        }
    }
    return best;
}

/// "unknown key `tiemout`; did you mean `timeout`?"
fn unknown_key(key: str[_], known: list[str[16]; _]) -> str[96] {
    var m: str[96] = "unknown key `";
    append(mut m, str[32](truncate(key, 32, "...")), "`");
    if let Option.Some(k) = nearest(key, known) {
        append(mut m, "; did you mean `", k, "`?");
    }
    return m;
}

fn path(prefix: str[_], i: i64, key: str[_]) -> str[48] {
    var p: str[48] = "";
    append(mut p, prefix, "/", i);
    if len(key) > 0 {
        append(mut p, "/", key);
    }
    return p;
}

/// Notes each key of the object at `at` that is not one of `known`; false if there was any, or no object.
fn check_keys(text: str[4096], at: str[48], known: list[str[16]; _], problems: mut list[Problem; MAX_PROBLEMS]) -> bool {
    let keys: Option<list[str[32]; 16]> = json_keys(text, at);
    let Option.Some(ks): Option<list[str[32]; 16]> = keys else {
        note(mut problems, at, "must be an object of at most 16 keys, each at most 32 bytes");
        return false;
    };
    var fine: bool = true;
    for k in ks {
        if len(k) > 16 or not contains(known, str[16](truncate(k, 16, ""))) {
            note(mut problems, if at == "" then "/" else at, unknown_key(k, known));
            fine = false;
        }
    }
    return fine;
}

fn level_of(text: str[4096], problems: mut list[Problem; MAX_PROBLEMS]) -> Level {
    let Option.Some(raw): Option<str[4096]> = json_get(text, "/level") else {
        return Level.Info;
    };
    let name: str[4096] = capitalize(to_lower(trim(raw)));
    let found: Option<Level> = parse_variant(name);
    if let Option.Some(level) = found {
        return level;
    }
    var names: list[str[16]; 4] = [];
    for v in variants(Level) {
        let vn: str[16] = variant_name(v);
        push(mut names, to_lower(vn));
    }
    var m: str[96] = "must be debug, info, warn or error";
    if let Option.Some(n) = nearest(trim(raw), names) {
        append(mut m, "; did you mean `", n, "`?");
    }
    note(mut problems, "/level", m);
    return Level.Info;
}

fn timeout_of(text: str[4096], problems: mut list[Problem; MAX_PROBLEMS]) -> i64 {
    let raw: str[4096] = unwrap_or(json_get(text, "/timeout"), "30s");
    match parse_duration(trim(raw)) {
        Option.Some(s) => {
            if s >= 1 and s <= 600 {
                return s;
            }
            note(mut problems, "/timeout", "must be from 1s to 10m");
        }
        Option.None => { note(mut problems, "/timeout", "must be a duration such as 30s or 1m30s"); }
    }
    return 30;
}

/// Why a CIDR is not one, or "".
fn cidr_problem(c: str[_]) -> str[64] {
    let Option.Some((addr, bits)): Option<(str[4096], str[4096])> = split_once(c, '/') else {
        return "must be an address and a prefix length: 10.0.0.0/8";
    };
    if not is_ip(addr) or starts_with(addr, '[') {
        return "is not an IPv4 or IPv6 address";
    }
    let most: i64 = if contains(addr, ':') then 128 else 32;
    // Digits only, without a sign or a leading zero, as cidr_contains reads them.
    if not re_match(bits, r"0|[1-9][0-9]{0,2}") {
        return "has a prefix length out of range";
    }
    let n: i64 = unwrap_or(parse_i64(bits), -1);
    if n > most {
        return "has a prefix length out of range";
    }
    if n == 0 {
        return "allows every address";
    }
    return "";
}

fn allow_of(text: str[4096], problems: mut list[Problem; MAX_PROBLEMS]) -> list[str[64]; 8] {
    var out: list[str[64]; 8] = [];
    let n: i64 = unwrap_or(json_len(text, "/allow"), -1);
    // json_len counts an object's members too: the value must be written as an array.
    if n < 1 or n > 8 or not starts_with(unwrap_or(json_get(text, "/allow"), ""), '[') {
        note(mut problems, "/allow", "must be a list of 1 to 8 networks");
        return out;
    }
    for i in 0..n {
        let at: str[48] = path("/allow", i, "");
        let c: str[4096] = trim(unwrap_or(json_get(text, at), ""));
        let why: str[64] = if len(c) > 64 then "is too long" else cidr_problem(c);
        if why != "" {
            note(mut problems, at, why);
        } else {
            push(mut out, str[64](c));
        }
    }
    return out;
}

fn upstreams_of(text: str[4096], problems: mut list[Problem; MAX_PROBLEMS]) -> list[Upstream; 4] {
    var out: list[Upstream; 4] = [];
    let n: i64 = unwrap_or(json_len(text, "/upstreams"), -1);
    if n < 1 or n > 4 {
        note(mut problems, "/upstreams", "must be a list of 1 to 4 upstreams");
        return out;
    }
    for i in 0..n {
        let at: str[48] = path("/upstreams", i, "");
        let known: bool = check_keys(text, at, UPSTREAM_KEYS, mut problems);
        if not known {
            continue;
        }
        let raw: str[4096] = unwrap_or(json_get(text, at), "");
        let read: Option<Upstream> = from_json(raw);
        let Option.Some(u): Option<Upstream> = read else {
            note(mut problems, at, "needs a name of up to 16 bytes, a url of up to 128 and a whole weight");
            continue;
        };
        if url_scheme(u.url) != Option.Some("https") or is_none(url_host(u.url)) {
            note(mut problems, path("/upstreams", i, "url"), "must be an https URL");
        }
        if u.weight < 1 or u.weight > 100 {
            note(mut problems, path("/upstreams", i, "weight"), "must be from 1 to 100");
        }
        if any_named(out, u.name) {
            var m: str[96] = "repeats the name `";
            append(mut m, u.name, "`");
            note(mut problems, path("/upstreams", i, "name"), m);
        }
        push(mut out, u);
    }
    return out;
}

fn any_named(us: list[Upstream; 4], name: str[16]) -> bool {
    for u in us {
        if u.name == name {
            return true;
        }
    }
    return false;
}

/// Checks a service's configuration, JSON with the keys service, level (debug, info, warn or error),
/// timeout (a duration such as "30s"), allow (1 to 8 CIDRs) and upstreams (1 to 4 objects with name, an
/// https url and a weight from 1 to 100), and returns it typed, or every problem with where it is.
tool fn check_config(text: str[4096]) -> Checked {
    var problems: list[Problem; MAX_PROBLEMS] = [];
    let top: Option<list[str[32]; 16]> = json_keys(text, "");
    if is_none(top) {
        note(mut problems, "/", "must be a JSON object of at most 16 keys, each at most 32 bytes");
        return Checked.Invalid(problems);
    }
    let _: bool = check_keys(text, "", TOP_KEYS, mut problems);
    let service: str[4096] = trim(unwrap_or(json_get(text, "/service"), ""));
    if len(service) == 0 or len(service) > 32 or not re_match(service, r"[a-z][a-z0-9-]*") {
        note(mut problems, "/service", "must be 1 to 32 lowercase letters, digits and dashes");
    }
    let level: Level = level_of(text, mut problems);
    let timeout: i64 = timeout_of(text, mut problems);
    let allow: list[str[64]; 8] = allow_of(text, mut problems);
    let upstreams: list[Upstream; 4] = upstreams_of(text, mut problems);
    if len(problems) > 0 {
        return Checked.Invalid(problems);
    }
    return Checked.Valid(Config(service: str[32](service), level: level, timeout_seconds: timeout, allow: allow,
        upstreams: upstreams));
}

/// Whether the configuration lets the address connect.
fn admits(c: Config, ip: str[_]) -> bool {
    for net in c.allow {
        if cidr_contains(net, ip) {
            return true;
        }
    }
    return false;
}

const GOOD: str[4096] = r"""
    {"service": "billing-api", "level": "WARN", "timeout": "1m30s",
     "allow": ["10.0.0.0/8", "fd00::/8"],
     "upstreams": [{"name": "eu", "url": "https://eu.example.com", "weight": 3},
                   {"name": "us", "url": "https://us.example.com"}]}
    """;

const BAD: str[4096] = r"""
    {"service": "Billing API", "levle": "info", "level": "warnig", "timeout": "90",
     "allow": ["10.0.0.0/33", "0.0.0.0/0", "intranet"],
     "upstreams": [{"name": "eu", "url": "http://eu.example.com", "weight": 3},
                   {"name": "eu", "url": "https://eu2.example.com", "weight": 500},
                   {"name": "us", "url": "https://us.example.com", "wieght": 2},
                   {"name": "ap", "url": "https://ap.example.com", "weight": "2"}]}
    """;

fn main() {
    match check_config(GOOD) {
        Checked.Valid(c) => {
            print(c.service, ": ", c.level, ", timeout ", format_duration(c.timeout_seconds), ", ",
                len(c.upstreams), " upstreams, ", c.upstreams[1].name, " weight ", c.upstreams[1].weight);
            for ip in ["10.1.2.3", "192.168.1.9", "fd12::1", "::ffff:10.0.0.1"] {
                print("  ", pad_right(ip, 16, ' '), if admits(c, ip) then "admitted" else "refused");
            }
        }
        Checked.Invalid(ps) => { print(ps); }
    }
    match check_config(BAD) {
        Checked.Valid(c) => { print(c); }
        Checked.Invalid(ps) => {
            for p in ps {
                print(pad_right(p.at, 22, ' '), p.message);
            }
        }
    }
}

test "a good configuration comes back typed, with defaults" {
    let Checked.Valid(c): Checked = check_config(GOOD) else {
        panic("GOOD is valid");
    };
    assert c.level == Level.Warn;
    assert c.timeout_seconds == 90;
    assert c.upstreams[1] == Upstream(name: "us", url: "https://us.example.com", weight: 1);
    assert admits(c, "10.255.0.1") and not admits(c, "11.0.0.1");
}

test "every problem is reported, with where it is" {
    let Checked.Invalid(ps): Checked = check_config(BAD) else {
        panic("BAD is not valid");
    };
    assert len(ps) == 12;
    assert ps[0] == Problem(at: "/", message: "unknown key `levle`; did you mean `level`?");
    assert ps[2] == Problem(at: "/level", message: "must be debug, info, warn or error; did you mean `warn`?");
    assert ps[9] == Problem(at: "/upstreams/1/name", message: "repeats the name `eu`");
    assert ps[10] == Problem(at: "/upstreams/2", message: "unknown key `wieght`; did you mean `weight`?");
    // "2" is a string, not a number: from_json reads JSON as strictly as a tool's arguments.
    assert ps[11].at == "/upstreams/3";
}

test "text that is not an object is one problem" {
    assert check_config("[1, 2]") == Checked.Invalid([Problem(at: "/", message: "must be a JSON object of at most 16 keys, each at most 32 bytes")]);
    assert check_config("{\"service\": ") == Checked.Invalid([Problem(at: "/", message: "must be a JSON object of at most 16 keys, each at most 32 bytes")]);
}

test "a misspelling is only suggested when it is close" {
    assert nearest("upstream", TOP_KEYS) == Option.Some("upstreams");
    assert nearest("SERVICE", TOP_KEYS) == Option.Some("service");
    assert nearest("hosts", TOP_KEYS) == Option.None;
}

test "CIDRs are checked before cidr_contains sees them" {
    assert cidr_problem("10.0.0.0/8") == "";
    assert cidr_problem("fd00::/8") == "";
    assert cidr_problem("10.0.0.0/33") == "has a prefix length out of range";
    assert cidr_problem("10.0.0.0/-1") == "has a prefix length out of range";
    assert cidr_problem("10.0.0.0/08") == "has a prefix length out of range";
    assert cidr_problem("[::1]/128") == "is not an IPv4 or IPv6 address";
    assert cidr_problem("::/0") == "allows every address";
    assert cidr_problem("10.0.0.0") == "must be an address and a prefix length: 10.0.0.0/8";
}

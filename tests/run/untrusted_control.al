// Untrusted data (SPEC §10.3) that only decides which way the program goes is not data: no E0803 for a condition, a
// while's test, a match subject or a loop over the page, when what reaches the host is the program's own.
host fn fetch(url: str[256]) -> untrusted Result<str[1024], str[64]>;
host fn send(to: str[64], body: untrusted str[1024]) -> bool;

enum Priority {
    Low,
    High,
}

fn priority(page: str[1024]) -> Priority {
    if contains(page, "urgent") {
        return Priority.High;
    }
    return Priority.Low;
}

/// Sends the page to a fixed address chosen by what it says.
tool fn route(url: str[256]) -> bool {
    let page: str[1024] = unwrap_or(fetch(url), "");
    var to: str[64] = "inbox@example.com";
    if priority(page) == Priority.High {
        to = "boss@example.com";
    }
    return send(to, page);
}

/// Sends one note per line of the page, up to three, each to the same fixed address.
tool fn per_line(url: str[256]) -> i64 {
    let page: str[1024] = unwrap_or(fetch(url), "");
    var sent: i64 = 0;
    for line in split(page, '\n') {
        if sent == 3 {
            break;
        }
        if len(trim(line)) > 0 and send("lines@example.com", "a line") {
            sent += 1;
        }
    }
    return sent;
}

/// Waits for the page to say "ready", trying at most four times, then reports it to a fixed address.
tool fn poll(url: str[256]) -> bool {
    var tries: i64 = 0;
    while trim(unwrap_or(fetch(url), "")) != "ready" limit 4 {
        tries += 1;
    }
    let to: str[64] = match tries {
        0 => "fast@example.com",
        _ => "slow@example.com",
    };
    return send(to, "ready");
}

fn main() {
    print("ok");
}

fn urgent_page(url: str[256]) -> Result<str[1024], str[64]> {
    return Result.Ok("urgent: line one\n\nline two\nline three\nline four");
}

fn ready_page(url: str[256]) -> Result<str[1024], str[64]> {
    return Result.Ok(" ready ");
}

fn to_boss(to: str[64], body: str[1024]) -> bool {
    return to == "boss@example.com";
}

fn to_any(to: str[64], body: str[1024]) -> bool {
    return true;
}

fn to_fast(to: str[64], body: str[1024]) -> bool {
    return to == "fast@example.com";
}

test "the page picks one of the program's addresses" with fetch = urgent_page, send = to_boss {
    assert route("https://example.com");
}

test "lines are counted, not sent on" with fetch = urgent_page, send = to_any {
    assert per_line("https://example.com") == 3;
}

test "the page ends the wait" with fetch = ready_page, send = to_fast {
    assert poll("https://example.com");
}

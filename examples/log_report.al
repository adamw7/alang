// A web server's access log, summarized in one pass: requests per status class, latency percentiles,
// the busiest paths. Logs are messy, so no line can stop the report: a line too long, a field missing,
// a date that does not exist (30 February), a status of 999 or a latency of "fast" is counted, and the
// first few are listed with their line numbers. The loop goes through the input in place and builds
// no list of lines, and `alang fuzz` finds no input that traps.
//
//   bin/alang run examples/log_report.al < examples/log_report.in

const MAX_LINE: i64 = 256;
// A line that parses is at least 30 bytes long ("2026-01-01T00:00 GET / 200 0ms"), so 65536 bytes of
// input hold at most 2185 of them: every latency fits.
const MAX_SAMPLES: i64 = 4096;
const MAX_PATHS: i64 = 32;
const SHOWN_PATHS: i64 = 3;
const SHOWN_PROBLEMS: i64 = 8;
// The slowest request a server waits for: ten minutes.
const MAX_MS: i64 = 600_000;

enum Problem {
    TooLong,
    /// Not exactly five fields: time, method, path, status, latency.
    WrongFields,
    BadTime,
    BadMethod,
    BadPath,
    BadStatus,
    BadLatency,
}

/// A line that was skipped, and why.
struct Skipped {
    line: i64,
    problem: Problem,
}

struct Hits {
    path: str[64],
    requests: i64,
}

struct Report {
    requests: i64,
    /// Requests per status class, such as "2xx".
    by_class: map[str[3], i64; 5],
    p50_ms: f64,
    p95_ms: f64,
    max_ms: i64,
    /// From the first request to the last, in seconds.
    span_seconds: i64,
    /// The most requested paths, busiest first; paths past the 31st count as "(other)".
    busiest: list[Hits; SHOWN_PATHS],
    skipped: i64,
    /// The first lines that were skipped.
    first_skipped: list[Skipped; SHOWN_PROBLEMS],
}

struct Request {
    time: i64,
    path: str[64],
    status: i64,
    ms: i64,
}

const METHODS: [str[8]; 6] = ["GET", "POST", "PUT", "PATCH", "DELETE", "HEAD"];

fn parse_line(text: str[MAX_LINE]) -> Result<Request, Problem> {
    var fields: list[str[64]; 5] = [];
    let fits: bool = try_words(mut fields, text);
    if not fits or len(fields) != 5 {
        return Result.Err(Problem.WrongFields);
    }
    let Option.Some(time): Option<i64> = parse_datetime(fields[0]) else {
        return Result.Err(Problem.BadTime);
    };
    if not contains(METHODS, fields[1]) {
        return Result.Err(Problem.BadMethod);
    }
    if not starts_with(fields[2], "/") {
        return Result.Err(Problem.BadPath);
    }
    let status: i64 = unwrap_or(parse_i64(fields[3]), 0);
    if status < 100 or status > 599 {
        return Result.Err(Problem.BadStatus);
    }
    let ms: i64 = unwrap_or(parse_i64(strip_suffix(fields[4], "ms")), -1);
    if not ends_with(fields[4], "ms") or ms < 0 or ms > MAX_MS {
        return Result.Err(Problem.BadLatency);
    }
    return Result.Ok(Request(time: time, path: fields[2], status: status, ms: ms));
}

fn busier(a: Hits, b: Hits) -> bool {
    return a.requests > b.requests;
}

fn report(log: str[_]) -> Report {
    var r: Report = Report(
        requests: 0,
        by_class: [],
        p50_ms: 0.0,
        p95_ms: 0.0,
        max_ms: 0,
        span_seconds: 0,
        busiest: [],
        skipped: 0,
        first_skipped: [],
    );
    var samples: list[i64; MAX_SAMPLES] = [];
    var paths: map[str[64], i64; MAX_PATHS] = [];
    var first_time: i64 = i64.MAX;
    var last_time: i64 = i64.MIN;
    var number: i64 = 0;
    for line in split(log, '\n') {
        number += 1;
        var parsed: Result<Request, Problem> = Result.Err(Problem.TooLong);
        if len(line) <= MAX_LINE {
            parsed = parse_line(str[MAX_LINE](line));
        }
        match parsed {
            Result.Ok(req) => {
                r.requests += 1;
                var class: str[3] = "";
                append(mut class, req.status / 100, "xx");
                r.by_class[class] = get_or(r.by_class, class, 0) + 1;
                if len(samples) < MAX_SAMPLES {
                    push(mut samples, req.ms);
                }
                r.max_ms = max(r.max_ms, req.ms);
                first_time = min(first_time, req.time);
                last_time = max(last_time, req.time);
                // The last slot is kept for every path that comes after the map is full.
                var key: str[64] = req.path;
                if not contains(paths, key) and len(paths) >= MAX_PATHS - 1 {
                    key = "(other)";
                }
                paths[key] = get_or(paths, key, 0) + 1;
            }
            Result.Err(problem) => {
                // A blank line, the end of the last line most often, is no problem.
                if len(trim(line)) > 0 {
                    r.skipped += 1;
                    if len(r.first_skipped) < SHOWN_PROBLEMS {
                        push(mut r.first_skipped, Skipped(line: number, problem: problem));
                    }
                }
            }
        }
    }
    if len(samples) > 0 {
        r.p50_ms = percentile(samples, 50.0);
        r.p95_ms = percentile(samples, 95.0);
        r.span_seconds = last_time - first_time;
    }
    var hits: list[Hits; MAX_PATHS] = [];
    for path, n in paths {
        push(mut hits, Hits(path: path, requests: n));
    }
    // Stable: paths with as many requests stay in the map's order, which is alphabetical.
    sort_by(mut hits, busier);
    for h in hits {
        if len(r.busiest) < SHOWN_PATHS {
            push(mut r.busiest, h);
        }
    }
    return r;
}

/// Summarizes an access log of lines "TIME METHOD PATH STATUS LATENCYms", such as
/// "2026-12-01T09:00:00Z GET /api/users 200 12ms". Lines that do not parse are counted, not fatal.
tool fn summarize(log: str[16384]) -> Report {
    return report(log);
}

fn main(input: str[65536]) {
    let r: Report = report(input);
    print("requests: ", r.requests, " in ", r.span_seconds, " s");
    for class, n in r.by_class {
        print("  ", class, ": ", n);
    }
    print("latency: p50 ", fixed(r.p50_ms, 1), " ms, p95 ", fixed(r.p95_ms, 1), " ms, max ", r.max_ms, " ms");
    print("busiest:");
    for h in r.busiest {
        print("  ", pad_right(h.path, 16, ' '), h.requests);
    }
    print("skipped ", r.skipped, " line(s):");
    for s in r.first_skipped {
        print("  line ", s.line, ": ", variant_name(s.problem));
    }
}

test "a clean log" {
    let r: Report = summarize(
        "2026-12-01T09:00:00Z GET /a 200 10ms\n2026-12-01T09:00:30Z POST /b 503 30ms\n2026-12-01T09:01:00Z GET /a 404 20ms\n",
    );
    assert r.requests == 3;
    assert r.span_seconds == 60;
    assert r.by_class == [("2xx", 1), ("4xx", 1), ("5xx", 1)];
    assert r.p50_ms == 20.0;
    assert r.max_ms == 30;
    assert r.busiest == [Hits(path: "/a", requests: 2), Hits(path: "/b", requests: 1)];
    assert r.skipped == 0;
}

test "each kind of bad line is named" {
    let r: Report = summarize(
        "2026-02-30T09:00:00Z GET /a 200 1ms\nnow GET /a 200 1ms\n2026-12-01T09:00:00Z FETCH /a 200 1ms\n2026-12-01T09:00:00Z GET a 200 1ms\n2026-12-01T09:00:00Z GET /a 999 1ms\n2026-12-01T09:00:00Z GET /a 200 fast\n2026-12-01T09:00:00Z GET /a 200\n",
    );
    assert r.requests == 0;
    let found: list[Problem; SHOWN_PROBLEMS] = transform(r.first_skipped, problem_of);
    let expected: list[Problem; SHOWN_PROBLEMS] = [
        Problem.BadTime,
        Problem.BadTime,
        Problem.BadMethod,
        Problem.BadPath,
        Problem.BadStatus,
        Problem.BadLatency,
        Problem.WrongFields,
    ];
    assert found == expected;
}

fn problem_of(s: Skipped) -> Problem {
    return s.problem;
}

test "a huge line is skipped, and the rest still counts" {
    var log: str[16384] = "2026-12-01T09:00:00Z GET /a 200 5ms\n";
    append(mut log, repeat("x", 5000), "\n2026-12-01T09:00:01Z GET /a 200 7ms");
    let r: Report = summarize(log);
    assert r.requests == 2;
    assert r.first_skipped == [Skipped(line: 2, problem: Problem.TooLong)];
}

test "more paths than the map holds go to (other)" {
    var log: str[16384] = "";
    for i in 0..40 {
        append(mut log, "2026-12-01T09:00:00Z GET /p", pad_left(i, 2, '0'), " 200 1ms\n");
    }
    let r: Report = summarize(log);
    assert r.requests == 40;
    assert r.busiest[0] == Hits(path: "(other)", requests: 9);
}

test "an empty log is a report of nothing" {
    let r: Report = summarize("");
    assert r.requests == 0 and r.skipped == 0 and r.p95_ms == 0.0;
}

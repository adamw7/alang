// IANA time zones: the offset of a zone at an instant, the instant a zone's clock reads a time, and an instant
// written on a zone's clock.
fn meeting(local: str[24], from: str[32], to: str[32]) -> str[32] {
    let at: Option<i64> = parse_datetime(local);
    var out: str[32] = "";
    if let Option.Some(l) = at {
        if let Option.Some(t) = from_local(l, from) {
            let s: str[28] = format_datetime(t, to);
            append(mut out, s);
            return out;
        }
    }
    append(mut out, "no such time or zone");
    return out;
}

fn main() {
    let summer: i64 = 1782907200; // 2026-07-01T12:00:00Z
    let winter: i64 = 1767268800; // 2026-01-01T12:00:00Z
    let zones: [str[32]; 6] = ["Europe/Warsaw", "America/New_York", "Asia/Kolkata", "Australia/Sydney", "UTC", "Pacific/Chatham"];
    for z in zones {
        print(z, " ", utc_offset(summer, z), " ", utc_offset(winter, z), " ", format_datetime(summer, z));
    }
    print(meeting("2026-07-01T09:00", "America/New_York", "Europe/Warsaw"));
    print(meeting("2026-12-01T09:00", "America/New_York", "Asia/Tokyo"));
    // Spring forward in Warsaw: 02:00 to 03:00, so 02:30 does not happen; fall back: 03:00 to 02:00, so 02:30 happens twice.
    print(meeting("2026-03-29T02:30", "Europe/Warsaw", "Europe/Warsaw"));
    print(meeting("2026-10-25T02:30", "Europe/Warsaw", "UTC"));
    print(meeting("2026-03-08T02:30", "America/New_York", "America/New_York"));
    print(meeting("2026-07-01T09:00", "Mars/Olympus_Mons", "UTC"));
    // History: local mean time, and offsets that are not whole minutes.
    print(format_datetime(-2840140800, "Europe/Warsaw"), " ", format_datetime(0, "Africa/Monrovia"));
}

test "offsets" {
    assert utc_offset(1782907200, "Europe/Warsaw") == Option.Some(7200);
    assert utc_offset(1767268800, "Europe/Warsaw") == Option.Some(3600);
    let mars: str[32] = "Mars/Olympus_Mons";
    assert utc_offset(0, mars) == Option.None;
    assert format_datetime(0, "UTC") == "1970-01-01T00:00:00Z";
}

test "from_local and back" {
    let t: i64 = 1782907200;
    let off: Option<i64> = utc_offset(t, "Asia/Kolkata");
    assert from_local(t + unwrap_or(off, 0), "Asia/Kolkata") == Option.Some(t);
}

test "a zone that does not exist traps in format_datetime" traps R0013 {
    let mars: str[32] = "Mars/Olympus_Mons";
    print(format_datetime(0, mars));
}

test "a time past the year 9999 traps" traps R0013 {
    print(utc_offset(253402300800, "UTC"));
}

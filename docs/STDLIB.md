# The standard library

ALang's builtins by area, and how familiar names translate. Guide: [AGENTS.md](../AGENTS.md); rules:
[SPEC.md](SPEC.md#9-builtins-and-the-standard-library).

## Translating habits

Most names are the familiar ones, called as functions (table below). These are not:

| You might write | Write in ALang |
|-----------------|----------------|
| `int`, `usize`, `String`, `Vec<T>`, `dict`, `HashSet<T>` | `i32`/`i64`, `i64`, `str[N]`, `list[T; N]`, `map[K, V; N]`, `set[T; N]` (keys always in order) |
| `d.get(k, 0)`, `d[k] = d.get(k, 0) + 1` | `get_or(m, k, 0)`, `m[k] = get_or(m, k, 0) + 1;` |
| `f"x = {x}"`, `format!("{} {}", a, b)`, `s.push_str(a)` | `f"x = {x}"` (print it, append it, or `let t: str[64] = f"...";`), `print(a, " ", b);`, `append(mut s, a);` |
| `round(x, 2)`, `Math.round(x * 100) / 100` | `round(x, 2)`, on the exact value of `x`, halves away from zero as `round(x)`; for text, `fixed(x, 2)` |
| `str(n)`, `f"{x:.2f}"`, `f"{n:03}"`, `f"{n:,}"`, `hex(n)` | `str[24](n)`, `f"{fixed(x, 2)}"`, `f"{pad_left(n, 3, '0')}"`, `f"{group_digits(n, ',')}"`, `f"{to_base(n, 16)}"` |
| `int(s)`, `int(s, 16)`, `float(s)` | `parse_i64(trim(s))`, `parse_i64(s, 16)`, `parse_f64(trim(s))`: an `Option` |
| `s.split(",")`, `", ".join(xs)`, `s.splitlines()` | `let parts: list[str[16]; 8] = split(s, ",");`, `let line: str[64] = join(xs, ", ");`, `for l in split(s, '\n')` |
| `s.partition("=")`, `s.rpartition(".")`, `s.removeprefix("v")` | `split_once(s, '=')`, `rsplit_once(s, '.')`, `strip_prefix(s, 'v')` |
| `s[a:b]`, `s.strip()`, `s.lstrip()`, `s.strip("/")`, `s.rstrip("0")` | `s[a..b]` (read in place), `trim(s)`, `trim_start(s)`, `trim(s, '/')`, `trim_end(s, '0')` |
| `x in xs`, `s.find(x)`, `xs.index(x)` | `contains(xs, x)`, `index_of(s, x)` (-1 if absent) |
| `a % m` in Python, `a // m`, `-(-a // b)` | `rem_euclid(a, m)` (`-1 % 5` is -1 in ALang), `div_euclid(a, m)`, `div_ceil(a, b)` |
| `pow(a, b, m)`, `(a * b) % m`, `pow(a, -1, m)` | `pow_mod(a, b, m)`, `mul_mod(a, b, m)`: exact; `mod_inverse(a, m)` (an `Option`) |
| `random.seed(42); random.randint(1, 6)` | `var rng: u64 = 42;` then `let d: i64 = random_int(mut rng, 1, 6);` |
| `[f(x) for x in xs]`, `filter`, `reduce` | `transform(xs, f)`, `retain(mut xs, keep);`, `fold(xs, init, f)` |
| `xs.sort(key=f)`, `sorted(xs, reverse=True)` | `sort_by_key(mut xs, key);`, `sort(mut xs); reverse(mut xs);` |
| `sorted(set(xs))`, `list(dict.fromkeys(xs))` | `sort(mut xs); dedup(mut xs);`, `unique(mut xs);` |
| `heapq.heappush(h, x)`, `heapq.heappop(h)` | `heap_push(mut h, x);`, `let x: T = heap_pop(mut h);` |
| `xs.pop(0)`, `xs.pop(i)`, `xs + ys` | `pop_front(mut xs)`, `remove(mut xs, i)`, `extend(mut xs, ys);` |
| `collections.deque(maxlen=64)`, `appendleft`, `popleft` | `var q: deque[T; 64] = [];`, `push_front(mut q, x);`, `pop_front(mut q)`: both ends cost the same |
| `a \| b`, `a & b`, `a - b`, `a <= b` on sets | `union(a, b)`, `intersection(a, b)`, `difference(a, b)`, `is_subset(a, b)` |
| `enum.Flag`, `Perm.READ \| Perm.EXEC`, `~flags`, `int(flags)` | `var p: set[Perm] = [Perm.Read, Perm.Exec];` (room for every variant), `complement(p)`, `to_bits(p)`, `from_bits(n)` |
| `json.dumps(x)`, `json.loads(s)` | `to_json(x)`, `let cfg: Option<Config> = from_json(s);` |
| `Color.Red.name`, `Color[s]`, `list(Color)` | `variant_name(c)`, `parse_variant(s)` (an `Option`), `variants(Color)` |
| `Decimal("19.99")`, money as a float | `parse_decimal(s, 2)` (cents, an `Option`), `format_decimal(c, 2)`, `div_round(a, b)`, `allocate(total, weights)` |
| `urlparse(u).hostname`, `parse_qs(q)["k"]` | `url_host(u)`, `query_get(u, "k")` (an `Option`) |
| `urlencode({...})`, `urljoin(base, href)` | `query_set(url, "k", v)`, `url_join(base, href)` (an `Option`) |
| `ipaddress.ip_address(h).is_private`, `ip in ip_network(n)` | `not is_public_ip(h)`, `cidr_contains(n, ip)` |
| `data["items"][0]["id"]` on JSON text | `json_get(s, "/items/0/id")` (an `Option`) |
| `len(data["items"])`, `data.keys()` on JSON text | `json_len(s, "/items")`, `let ks: Option<list[str[32]; 16]> = json_keys(s, "");` |
| `struct.unpack("<I", b[4:8])`, `struct.pack(">H", n)` | `let n: u32 = read_le(b, 4);`, `push_be(mut out, u16(n));` |
| `u8::try_from(n).ok()`, `int(s)` that may fail | `let b: Option<u8> = try_convert(n);` (from a number, a str, or a str or list to narrow) |
| `fnmatch(p, "*.al")`, `uuid.uuid5(ns, name)`, `Levenshtein.distance(a, b)` | `glob_match(p, "*.al")`, `uuid_v5(ns, name)`, `edit_distance(a, b)` |
| `timedelta(hours=1, minutes=30)`, `t.strftime("%H:%M:%S")` | `parse_duration("1h30m")` (an `Option`), `format_duration(5400)`, `format_time(t)` |
| `datetime.now(ZoneInfo("Europe/Warsaw"))`, `dt.astimezone(tz)`, `tz.localize(naive)` | the time comes from the caller: `format_datetime(t, "Europe/Warsaw")`, `utc_offset(t, zone)`, `from_local(naive_seconds, zone)` |
| `pyotp.TOTP(key).now()` | `totp(key, now)`, the time from the caller or a host fn |
| `html.escape(s)`, `html.unescape(s)`, `csv.writer` | `html_escape(s)`, `html_unescape(s)`, `csv_field(s)` |
| `textwrap.shorten(s, n)`, `" ".join(s.split())` | `truncate(s, n, "...")`, `collapse_space(s)` |
| `date.fromisoformat(s)`, `(d2 - d1).days` | `parse_date(s)`: days since 1970-01-01, so subtract them |
| `os.environ["API_KEY"]`, `requests.get(url)` | `host fn api_key() -> Secret<str[64]>;`, `host fn fetch(url: str[256]) -> untrusted str[4096];` |
| `trait Priced`, `impl Priced for Item { fn cost(&self) }`, `x.cost()` | `interface Priced { fn cost(x: Self) -> i64; }`, `impl Priced for Item { cost = item_cost; }`, `cost(x)` with `fn f<T: Priced>` |
| `x?` in Rust, `if err != nil { return err }` | `let v: i64 = f(x)?;` |
| `opt.ok_or(e)?`, `res.ok()` | `ok_or(o, "why")?`, `ok(r)` |
| `re.search(p, s).group(1)`, `(?:...)` | `let m: Option<list[str[32]; 2]> = re_captures(s, p);` then `m[1]`; `(?:...)` |
| `m.group("year")`, `(?P<year>...)`, `(?P=year)` | `(?<year>...)`, `g[re_group(p, "year")]`, `\k<year>`; lookarounds `(?=` `(?!` `(?<=` `(?<!` and `\1` as in Python |
| `re.IGNORECASE`, `(?i)` | no flags: `[Aa]`, or `to_lower(s)` first |
| `re.finditer(p, s)`, `p.search(s, pos)` | `re_find(s, p, from)`, again from each match's end |
| `assert_eq!(a, b)` | `assert_eq(a, b);` or `assert a == b;` (both show the values) |

## By area

Builtins work on any type and capacity; no function of yours may take a builtin's name (E0108), though a
variable may. [examples/helpers.al](../examples/helpers.al) adds tested helpers (an insertion-ordered map, ...).

| Area | Functions |
|------|-----------|
| Math | `abs` `abs_diff(a, b)` (no trap on unsigned) `sign` `min(a, b)` `max(a, b)` `clamp(x, lo, hi)` `pow(x, n)` (also `pow(2.0, 0.5)`) `isqrt(n)` (exact) `gcd` `lcm` `rem_euclid` `div_euclid` `mul_mod(a, b, m)` `pow_mod(b, e, m)` `mod_inverse(a, m)` (an `Option`) `div_round(a, b)` (half away from zero) `div_ceil(a, b)` (rounded up) `allocate(total, weights)` (whole parts that add up) `checked_add` `checked_sub` `checked_mul` `checked_div` `checked_pow` (`Option.None` on overflow, or a division by 0) `try_convert(x)` (`Option.None` where `T(x)` traps) `swap_bytes` `wrapping_add` `wrapping_sub` `wrapping_mul` `saturating_add` `saturating_sub` `saturating_mul` `count_ones` `leading_zeros` `trailing_zeros` `rotl(x, n)` `rotr(x, n)` `sqrt` `floor` `ceil` `round` `round(x, decimals)` (on the exact value, halves away from zero) `trunc` `exp` `log` `log2` `log10` `sin` `cos` `tan` `asin` `acos` `atan` `atan2(y, x)` `hypot` `cbrt` `tanh` `is_nan` `is_finite` |
| Numbers in a list | `sum(xs)` `product(xs)` `min(xs)` `max(xs)` (trap when empty) `min_index` `max_index` `prefix_sums` `mean` `median` `variance` `stddev` (`f64`; population variance) `percentile(xs, p)` `mode(xs)` |
| Random, seeded | `random_int(mut rng, lo, hi)` (both included) `random_f64(mut rng)` `random_u64(mut rng)` `shuffle(mut xs, mut rng)`, with `var rng: u64 = seed;` |
| Characters (`u8` ASCII, `u32` Unicode) | `is_digit` `is_alpha` `is_alnum` `is_space` `is_upper` `is_lower` `is_hex_digit` `is_punct` `is_ascii` `to_upper` `to_lower` (`to_*`, `is_ascii` also on a str: `to_upper("café")` is `CAFÉ`); on a byte ASCII, on a code point of `for c in chars(s)` Unicode 16.0; `eq_ignore_case(a, b)` and `capitalize(s)` are Unicode too |
| Finding | `contains` `index_of(s, x)` `index_of(s, x, from)` (counted from the start of `s`) `last_index_of` (-1 if absent) `count(s, ',')` `starts_with` `ends_with`, on strs, lists and arrays; `glob_match(path, "src/**/*.al")` `edit_distance(a, b)` |
| Cutting text | `s[a..b]` `s[a..]` `slice(s, a, b)` `trim` `trim_start` `trim_end` (whitespace; or `trim(s, chars)`: `trim(path, '/')`) `strip_prefix` `strip_suffix` (unchanged when absent) `split_once(s, '=')` (`Option.Some((before, after))`) `rsplit_once(s, '.')` (at the last one) `split(s, sep)` `words(s)` `try_split(mut parts, s, sep)` `try_words(mut parts, s)` `split_csv(s, sep)` `try_split_csv(mut fields, s, sep)` (quoted fields; `sep` defaults to `','`) `truncate(s, max, "...")` (whole UTF-8 characters) `collapse_space` |
| Making text | `f"n = {n}"` (an f-string, `concat("n = ", n)`: print it, append it, or store it in a typed str) `append(mut s, ...)` `push(mut s, c)` `clear(mut s)` `join(parts, sep)` `replace(s, from, to)` `repeat(s, n)` `capitalize` `eq_ignore_case(a, b)`; for `print`, `append` or a typed str: `str[24](n)` (a number or bool as `print` writes it) `fixed(x, decimals)` `pad_left(v, width, fill)` `pad_right` `pad_center` `group_digits(n, sep)` `to_base(n, base)` `format_decimal(cents, 2)` `html_escape(s)` `csv_field(s)` (widths count bytes) |
| Parsing | `parse_i64(s)` `parse_i64(s, base)` (digits only, no `0x`) `parse_f64(s)` `parse_decimal(s, 2)` (exact cents): an `Option`; or check `is_int`/`is_float` and then `i64(s)`/`f64(s)`, which trap on bad text. `trim` first. Floats: `19.99` `-0.5` `3.` `.25` `1e5` `2.5E-3` |
| Regular expressions | `re_match(s, p)` (all of `s`) `re_find(s, p)` (`Option.Some((start, end))`; `re_find(s, p, from)` from a position on) `re_captures(s, p)` (the match and its groups, `Option.Some([whole, g1, ...])`; `(?:...)` captures nothing) `re_replace(s, p, to)` `re_split(s, p)` `re_group(p, name)` (the index of `(?<name>...)` in what `re_captures` gives); lookarounds `(?=` `(?!` `(?<=` `(?<!`, backreferences `\1` `\k<name>`; write patterns raw, `r"\d+"`; linear time, at most quadratic with lookarounds, a step limit with backreferences |
| Encoding, hashing | `base64_encode` `base64url_encode` `hex_encode` `url_encode`; `base64_decode` `base64url_decode` `hex_decode` `url_decode` (`Option.Some` of a str of the input's capacity); `html_unescape(s)` (`&amp;` `&#39;` `&eacute;` to their characters); `url_scheme` `url_host` `url_port` `url_path` `query_get(url, key)` (each an `Option`); `base32_encode` `base32_decode`; `hash(s)` (64-bit FNV-1a) `sha256(s)` (64 hex digits) `sha1` `sha512` `crc32(s)` (a `u32`); `is_uuid` `uuid_v5(ns, name)` |
| Addresses, URLs | `is_ip(s)` `is_public_ip(s)` (false for private and local addresses: check a URL's host before a fetch) `cidr_contains("10.0.0.0/8", ip)`; `query_set(url, k, v)` (encoded, replacing `k`) `url_join(base, href)` (an `Option`) |
| JSON, enums | `json_get(s, "/items/0/id")` `json_len(s, "/items")` `json_keys(s, "")` (each an `Option`) `to_json(v)` (structs as objects, an `Option` as `null` or its value, enums as `"Name"` or `{"Name": [...]}`) `from_json(s)` (an `Option`) `variant_name(e)` `parse_variant(s)` `variants(E)` (of an enum whose variants carry no values) |
| UTF-8 | `is_utf8` `char_count` `chars(s)` `push_char(mut s, c)` `slice_chars(s, from, to)` |
| Dates | Days since 1970-01-01: `parse_date("2026-11-26")` (an `Option`) `days_from_date(y, m, d)` `date_from_days(n)` (a `(y, m, d)` tuple) `format_date(n)` `weekday(n)` (1 Monday to 7 Sunday) `add_months(n, k)` (the 31st becomes the month's last day) `is_leap_year(y)` `days_in_month(y, m)` `day_of_year(n)` `iso_week(n)` (a `(year, week)` tuple). Seconds since 1970-01-01T00:00:00Z: `parse_datetime("2026-11-27T10:30:00+01:00")` (an `Option`) `format_datetime(t)`; time zones (IANA names, tzdata built in): `format_datetime(t, "Europe/Warsaw")` (`2026-07-01T14:00:00+02:00`) `utc_offset(t, zone)` (seconds, an `Option`) `from_local(local, zone)` (the instant a zone's clock reads `local`, an `Option`); `parse_time("09:30")` (seconds since midnight, an `Option`) `format_time(t)`; durations: `parse_duration("1h30m")` (seconds, an `Option`; also `PT1H30M`) `format_duration(n)` |
| Option, Result | `unwrap_or(o, d)` `is_some` `is_none` `is_ok` `is_err` `ok_or(o, err)` (an `Option` as a `Result`) `ok(r)` (a `Result` as an `Option`); `e?`; `assert_eq(a, b);` |
| Secrets, untrusted | `seal(x)` `declassify(s)` `secret_eq(a, b)` `hmac_sha256(key, data)` `hmac_sha1` `hmac_sha512` (each a str or a `Secret<str[N]>`) `totp(key, time)` (6 digits, key in Base32) `trust(x)` |
| Changing a list | `push` `pop` `pop_front` `insert(mut xs, i, v)` `remove(mut xs, i)` `extend(mut xs, ys)` (traps, adding nothing, if they do not all fit) `clear` `fill(mut xs, v)` `rotate(mut xs, k)` (negative `k`: right) `reverse` `swap(mut xs, i, j)` `swap(mut a, mut b)` `retain(mut xs, keep)` `dedup` (equal neighbours) `unique` (the first of each, in order) |
| Ordering | `sort(mut xs)` (numbers, strs by bytes, structs field by field, enums by variant) `sort_by(mut xs, before)` `sort_by_key(mut xs, key)` (both stable) `is_sorted` `compare(a, b)` (-1, 0, 1) `binary_search(xs, x)` (-1 if absent) `lower_bound(xs, x)` `upper_bound(xs, x)` `heap_push(mut h, x)` `heap_pop(mut h)` (smallest first; or `heap_push(mut h, x, before)`) `next_permutation(mut xs)` `next_combination(mut idx, n)` |
| Reading a list | `len` `cap` `first(xs)` `last(xs)` (an `Option`) `zip(a, b)` (pairs, as long as the shorter) `let n: u32 = read_le(bytes, i);` `read_be` `push_le(mut bytes, u32(n))` `push_be` `frequencies(xs)` (a map, keys in order) `min_by(xs, before)` `max_by(xs, before)`; in a `for` only: `windows(xs, k)` `chunks(xs, k)` |
| With a function | `any(xs, f)` `all(xs, f)` `count_if(xs, f)` `find_index(xs, f)` (-1 if none) `transform(xs, f)` (of the capacity of `xs`; an array for an array) `fold(xs, init, f)` with `fn f(acc: A, x: T) -> A` |
| Maps, sets | `var m: map[str[8], i64; 16] = [];` `m[k] = v;` `m[k]` `get(m, k)` (an `Option`) `get_or(m, k, d)` `keys(m)` `values(m)` (in key order) `first_key` `last_key` `floor_key(m, k)` `ceil_key(m, k)` (an `Option`) `insert(mut s, x)` `remove(mut m, k)` `contains` `len` `clear` `union` `intersection` `difference` `symmetric_difference` `is_subset(a, b)`; flags, a `set[E]` of an enum: `complement(s)` `to_bits(s)` `from_bits(n)` (an `Option`) |

- `split`, `words`, `join`, `replace`, `split_csv`, `re_replace`, `re_split`, `frequencies` take their type
  from the typed `let`/`var`/assignment/`return` whose whole right side they are. Pieces that do not fit trap
  (R0004; `check` warns W0307), so on input use `try_split`/`try_words` (false, list left empty), or iterate:
  `for p in split(s, sep) { }` builds no list and never traps; each piece has the capacity of `s`, so check
  `len(p)` and narrow with `str[16](p)`.
- A separator or pattern is a str or a character. `before(a, b)` is true when `a` comes first; `key(x)` gives
  the sort key. Permutations: `sort(mut xs); var more: bool = true; while more limit 5040 { ...;
  more = next_permutation(mut xs); }`; combinations the same with `var idx: [i64; 3] = [0, 1, 2];` and
  `more = next_combination(mut idx, n);`.

```alang
struct Score {
    points: i64,
    name: str[32],
}

/// Parses "name:points" lines and ranks them, best first; lines that do not parse are skipped, and
/// the first 16 that do are kept.
tool fn rank(text: str[512]) -> list[Score; 16] {
    var scores: list[Score; 16] = [];
    for line in split(text, '\n') {
        var parts: list[str[32]; 2] = [];
        let ok: bool = try_split(mut parts, line, ':');
        if ok and len(parts) == 2 and is_int(trim(parts[1])) and len(scores) < cap(scores) {
            push(mut scores, Score(points: i64(trim(parts[1])), name: trim(parts[0])));
        }
    }
    sort(mut scores);
    reverse(mut scores);
    return scores;
}

fn main() {
    print(rank("ann: 7\nbob: 12\nbad line\ncy: 9"));
}

test "best first, bad lines skipped" {
    let r: list[Score; 16] = rank("ann: 7\nbob: 12\nbad line\ncy: 9");
    assert len(r) == 3;
    assert r[0].name == "bob";
}
```

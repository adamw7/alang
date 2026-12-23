package alang.check;

import alang.diag.Hints;

/**
 * What to call instead of a function that does not exist under the name a program used, when that name is one
 * from another language or library: {@code println}, {@code strlen}, {@code sorted}, {@code parseInt}. The checker
 * gives it as the hint of E0101 or E0102, before trying the names that are declared.
 */
final class FunctionHints {
    private FunctionHints() {}

    /** The hint for a call of {@code name}, or null if it is not a name this knows. Names of builtins never get here. */
    static String forName(String name) {
        return switch (name) {
            case "println", "printf", "printLn", "puts", "console_log", "echo" -> "use print(values...)";
            case "length", "size", "strlen" -> "use len(x)";
            case "capacity" -> "use cap(x)";
            case "to_string", "str", "string", "toString", "itoa", "String" ->
                "convert a number or bool to text with the str type: let s: str[24] = str[24](n);";
            case "format", "sprintf", "str_cat", "strcat" ->
                "use an f-string: let s: str[64] = f\"{name}: {n}\"; or append(mut s, values...) to a str[N] variable";
            case "hex", "to_hex", "toHex", "bin", "to_bin", "oct", "radix", "to_radix", "format_int", "toString_radix" ->
                "use to_base(n, base): to_base(255, 16) is \"ff\"; pad_left(to_base(n, 16), 2, '0') pads it";
            case "add", "append_item", "push_back" -> "use push(mut xs, value)";
            case "insert_at", "add_at" -> "use insert(mut xs, i, value)";
            case "remove_at", "delete", "erase", "pop_at" -> "use remove(mut xs, i), which returns the element";
            case "exit", "abort", "fail", "error", "throw", "raise" -> "use panic(\"message\")";
            case "range" -> "use a range loop: for i in 0..n { }, for i in 0..=n step 2 { }, or backwards: for i in rev 0..n { }";
            case "sorted", "order_by" ->
                "sort a list in place with sort(mut xs), and reverse(mut xs) for descending; for an order of your own, "
                    + "sort_by(mut xs, before) with fn before(a: T, b: T) -> bool";
            case "reversed", "rev" -> "go through it backwards with for x in rev xs { }, or reverse it in place with reverse(mut xs)";
            case "implode", "join_with", "joined", "concat_with" -> "use join(parts, sep): let line: str[64] = join(parts, \", \");";
            case "includes", "has" -> "use contains(xs, x)";
            case "contains_key", "containsKey", "has_key", "hasKey", "key_exists" -> "use contains(m, key)";
            case "find", "indexOf", "index", "position", "search" -> "use index_of(xs, x), which is -1 when x is absent; find_index(xs, f) finds the first x with f(x) true";
            case "startswith", "startsWith", "has_prefix" -> "use starts_with(s, prefix)";
            case "endswith", "endsWith", "has_suffix" -> "use ends_with(s, suffix)";
            case "substr", "substring", "sub", "mid", "subslice" -> "slice it: s[from..to], s[from..] or s[..to]";
            case "strip", "trim_matches", "trimMatches", "trim_chars", "strip_chars" ->
                "use trim(s), which removes ASCII whitespace at both ends, or trim(s, chars) to remove the characters of "
                    + "chars instead: trim(path, '/')";
            case "re_sub", "regex_replace", "gsub", "replace_regex", "re_gsub" ->
                "use re_replace(s, pattern, to), stored in a typed str: let t: str[64] = re_replace(s, r\"\\d+\", \"#\");";
            case "regex_split", "split_regex", "re_splitn" -> "use re_split(s, pattern), stored in a typed list of strs";
            case "re_search", "regex_find", "search_regex" -> "use re_find(s, pattern): Option.Some((start, end)) of the first match";
            case "regex_match", "re_fullmatch", "is_match" -> "use re_match(s, pattern), true when the pattern matches all of s";
            case "dumps", "stringify", "json_encode", "encode_json", "toJSON", "to_json_string", "serialize" ->
                "use to_json(v): print(to_json(v)); or let j: str[256] = to_json(v);";
            case "loads", "json_decode", "decode_json", "parse_json", "deserialize" ->
                "use from_json(s), stored in an Option of the type: let v: Option<Config> = from_json(s);";
            case "csv_split", "parse_csv", "split_csv_line", "csv_fields" ->
                "use try_split_csv(mut fields, line), false when the record does not fit, or split_csv(line)";
            case "name_of", "enum_name", "variant_of", "nameof" -> "use variant_name(e): variant_name(Color.Red) is \"Red\"";
            case "value_of", "valueOf", "enum_from_str", "parse_enum", "from_name" ->
                "use parse_variant(s), stored in an Option of the enum: let c: Option<Color> = parse_variant(s);";
            case "fromisoformat", "parse_iso_date", "date_parse", "to_date" ->
                "use parse_date(s) for YYYY-MM-DD: Option.Some(days since 1970-01-01)";
            case "days_between", "date_diff", "datediff", "days_since" ->
                "subtract two days_from_date(y, m, d) values: the days between the dates";
            case "isoweekday", "day_of_week", "dayofweek", "weekday_of" -> "use weekday(days): 1 for Monday to 7 for Sunday";
            case "lstrip", "trim_left", "trimStart", "trimLeft", "ltrim", "trim_start_matches" ->
                "use trim_start(s), which removes ASCII whitespace at the start, or trim_start(s, chars): trim_start(n, '0')";
            case "rstrip", "trim_right", "trimEnd", "trimRight", "rtrim", "trim_end_matches" ->
                "use trim_end(s), which removes ASCII whitespace at the end, or trim_end(s, chars): trim_end(s, \"\\r\\n\")";
            case "upper", "uppercase", "toUpperCase", "toupper" -> "use to_upper(x), for a u8 byte or a str";
            case "lower", "lowercase", "toLowerCase", "tolower" -> "use to_lower(x), for a u8 byte or a str";
            case "split_whitespace", "split_words", "splitlines", "lines", "tokenize", "strtok" ->
                "use words(s) to split on whitespace, or split(s, sep): let parts: list[str[32]; 16] = split(s, '\\n');";
            case "int", "float", "double", "long", "short", "usize", "isize" ->
                "convert with the target type's name: i64(x), f64(x), u8(x); i64(s) and f64(s) also read a number from text";
            case "parse", "parse_int", "parseInt", "parse_i32", "atoi", "atol", "stoi", "strtol", "to_int",
                 "toInt", "to_i64", "to_number", "number", "Number" -> Hints.PARSE_NUMBER;
            case "parse_float", "parse_f32", "atof", "parseFloat", "strtod", "to_float", "toFloat" ->
                "use parse_f64(trim(s)), an Option<f64> that is Option.None for text that is not a decimal number";
            case "powf", "powi", "fpow" -> "use pow(x, y): on floats it takes a float exponent, pow(2.0, 0.5)";
            case "exp2" -> "use pow(2.0, x)";
            case "ln" -> "use log(x), the natural logarithm";
            case "sinh", "cosh" -> "write it with exp: sinh(x) is (exp(x) - exp(-x)) / 2.0; tanh(x) is a builtin";
            case "parse_url", "urlparse", "url_parse", "urlsplit", "url_host_of", "get_host" ->
                "use url_scheme(s), url_host(s), url_port(s), url_path(s) and query_get(s, key), each an Option";
            case "parse_qs", "query_param", "get_param", "query_value", "searchParams" -> "use query_get(url, key), an Option";
            case "escape_html", "htmlspecialchars", "html_encode", "htmlescape" -> "use html_escape(s)";
            case "unescape_html", "html_decode", "htmlunescape", "htmlUnescape", "decode_html", "decode_entities", "htmlspecialchars_decode",
                 "html_entity_decode" -> "use html_unescape(s)";
            case "csv_escape", "csv_quote", "quote_csv", "escape_csv" -> "use csv_field(s), or csv_field(s, ';') for another separator";
            case "json_pointer", "json_path", "jsonpath", "json_extract", "json_lookup", "json_query" ->
                "use json_get(s, \"/items/0/name\"), an Option of the value's text";
            case "parse_money", "parse_cents", "to_cents", "parse_amount", "parse_fixed" -> "use parse_decimal(s, 2): cents, exactly, as an Option";
            case "format_money", "format_cents", "format_amount", "cents_to_str" -> "use format_decimal(cents, 2): 1999 is \"19.99\"";
            case "round_to", "roundTo", "round_n", "round_decimals", "round_places" ->
                "use round(x, decimals): round(3.14159, 2) is 3.14; for text, fixed(x, decimals)";
            case "round_div", "div_round_half", "rounded_div", "divide_round" -> "use div_round(a, b), halves away from zero";
            case "ceil_div", "ceildiv", "divCeil", "ceilDiv", "div_up", "ceiling_div", "div_ceiling" ->
                "use div_ceil(a, b), which rounds up: div_ceil(7, 2) is 4";
            case "modinv", "mod_inv", "modInverse", "inverse_mod", "modular_inverse", "inv_mod", "invmod" ->
                "use mod_inverse(a, m), an Option: Option.None when a and m share a factor";
            case "split_evenly", "distribute", "apportion", "split_amount" -> "use allocate(total, weights): parts that add up to total";
            case "quantile", "percentile_cont", "nanpercentile" -> "use percentile(xs, p), p from 0.0 to 100.0";
            case "most_common", "statistics_mode", "argmax_count" -> "use mode(xs) for integers, or frequencies(xs) for other values";
            case "isocalendar", "week_number", "weeknum", "iso_week_number", "isoweek" -> "use iso_week(days): (year, week)";
            case "yday", "dayofyear", "day_of_the_year", "ordinal_day" -> "use day_of_year(days): 1 to 366";
            case "parse_hhmm", "time_parse", "strptime_time" -> "use parse_time(s): seconds since midnight of HH:MM or HH:MM:SS";
            case "collapse_whitespace", "normalize_space", "normalize_whitespace", "squeeze", "squish" -> "use collapse_space(s)";
            case "ellipsize", "shorten", "abbreviate", "truncate_bytes" -> "use truncate(s, max, \"...\"), which never splits a character";
            case "urlsafe_b64encode", "base64_url_encode", "b64url_encode" -> "use base64url_encode(data)";
            case "urlsafe_b64decode", "base64_url_decode", "b64url_decode" -> "use base64url_decode(s), an Option";
            case "levenshtein", "levenshtein_distance", "lev_distance", "string_distance" -> "use edit_distance(a, b)";
            case "fnmatch", "glob", "wildcard_match", "match_glob", "globmatch" -> "use glob_match(s, \"src/**/*.al\")";
            case "uuid5", "uuid_from_name", "name_uuid" -> "use uuid_v5(namespace, name); is_uuid(s) checks one";
            case "uuid4", "uuid_v4", "random_uuid", "new_uuid" -> "there is no randomness: use uuid_v5(namespace, name), the same for the same name";
            case "ip_address", "is_ip_address", "is_valid_ip", "parse_ip", "inet_pton" -> "use is_ip(s), or is_public_ip(s) to refuse private ones";
            case "is_private_ip", "is_private", "is_loopback", "is_internal_ip", "is_global" -> "use is_public_ip(s), false for private and local addresses";
            case "ip_in_network", "ip_network", "in_cidr", "cidr_match", "subnet_contains" -> "use cidr_contains(\"10.0.0.0/8\", ip)";
            case "sha1sum", "sha1_hex", "sha512sum", "sha512_hex" -> "use sha1(data) or sha512(data): lowercase hex";
            case "b32encode", "base32encode" -> "use base32_encode(data)";
            case "b32decode", "base32decode" -> "use base32_decode(s), an Option";
            case "otp", "hotp", "totp_now", "one_time_password" -> "use totp(key, time): six digits, the key in Base32";
            case "timedelta", "parse_timedelta", "duration", "duration_from_str" -> "use parse_duration(\"1h30m\"): seconds, an Option";
            case "humanize_duration", "duration_str", "fmt_duration" -> "use format_duration(seconds): 5400 is \"1h30m\"";
            case "strftime_time", "format_hms", "seconds_to_time", "time_str" -> "use format_time(seconds): HH:MM:SS";
            case "json_array_len", "json_length", "json_count" -> "use json_len(s, \"/items\"), an Option";
            case "json_object_keys", "json_members" -> "use json_keys(s, \"\") stored in an Option<list[str[K]; M]>";
            case "urljoin", "url_resolve", "resolve_url", "join_url" -> "use url_join(base, href), an Option";
            case "urlencode", "add_query", "set_query", "with_query", "query_add" -> "use query_set(url, key, value), which encodes both";
            case "try_from", "try_into", "checked_cast", "try_cast", "narrow" -> "use try_convert(x) stored in an Option<T>";
            case "bswap", "byteswap", "swap_endian", "reverse_bytes", "htonl", "ntohl", "htons", "ntohs" ->
                "use swap_bytes(x), or read_be and push_be for the network order";
            case "unpack", "from_le_bytes", "from_be_bytes", "read_u32", "read_u16", "get_u32" ->
                "use read_le(data, i) or read_be(data, i), stored in a typed variable: let n: u32 = read_le(data, i);";
            case "pack", "to_le_bytes", "to_be_bytes", "write_u32", "put_u32" -> "use push_le(mut data, u32(n)) or push_be";
            case "fabs" -> "use abs(x)";
            case "fmin", "fmax" -> "use " + name.substring(1) + "(a, b)";
            case "isdigit", "isDigit" -> "use is_digit(c) on a u8 byte";
            case "isalpha", "isAlpha", "is_letter" -> "use is_alpha(c) on a u8 byte";
            case "isalnum", "is_alphanumeric" -> "use is_alnum(c) on a u8 byte";
            case "isspace", "is_whitespace" -> "use is_space(c) on a u8 byte";
            case "isupper" -> "use is_upper(c) on a u8 byte";
            case "islower" -> "use is_lower(c) on a u8 byte";
            case "isnan" -> "use is_nan(x)";
            case "isfinite" -> "use is_finite(x)";
            case "rfind", "rindex", "lastIndexOf", "last_index", "find_last", "rposition" ->
                "use last_index_of(xs, x), which is -1 when x is absent";
            case "uniq", "distinct", "dedupe", "dedup_by" ->
                "use unique(mut xs), which keeps the first of each value in order, or sort(mut xs); dedup(mut xs);";
            case "binarySearch", "binsearch", "bsearch" ->
                "use binary_search(xs, x) on a sorted list: the position of an element equal to x, or -1";
            case "bisect", "bisect_left", "partition_point", "insertion_point", "searchsorted" ->
                "use lower_bound(xs, x) on a sorted list: the first position whose element is not before x, or len(xs)";
            case "bisect_right" -> "use upper_bound(xs, x) on a sorted list: the first position whose element comes after x";
            case "push_all", "extend_from_slice", "addAll", "add_all_from", "append_all", "chain" ->
                "use extend(mut xs, ys), which appends every element of ys to the list xs";
            case "prod", "multiply_all" -> "use product(xs) on an array or list of numbers";
            case "issorted", "isSorted", "is_sorted_by" -> "use is_sorted(xs): whether it is in the order sort gives";
            case "issubset", "isSubset", "is_subset_of", "containsAll", "contains_all", "issuperset" ->
                "use is_subset(a, b) on two sets: whether every value of a is in b";
            case "symmetricDifference", "sym_diff", "symmetric_diff", "xor_set" ->
                "use symmetric_difference(a, b) on two sets";
            case "firstKey", "first_entry", "min_key", "lastKey", "last_entry", "max_key" ->
                "use first_key(m) or last_key(m): the smallest or largest key of a map or set, an Option";
            case "floorKey", "floor_entry", "ceilingKey", "ceiling_key", "ceil_entry", "higher_key", "lower_key" ->
                "use floor_key(m, k) or ceil_key(m, k): the key at or before (after) k in a map or set, an Option";
            case "minimum", "maximum", "min_of", "max_of", "min_element", "max_element", "amin", "amax" ->
                "use min(xs) or max(xs) on an array or list of numbers";
            case "total", "add_all", "accumulate" -> "use sum(xs) on an array or list of numbers";
            case "filter", "keep_if", "remove_if", "retain_if", "filter_in_place", "removeIf" ->
                "use retain(mut xs, keep) with fn keep(x: T) -> bool: it keeps the elements for which keep is true";
            case "some", "any_of", "anyMatch", "exists" -> "use any(xs, f) with fn f(x: T) -> bool";
            case "every", "all_of", "allMatch", "forall" -> "use all(xs, f) with fn f(x: T) -> bool";
            case "count_where", "countIf", "count_by", "count_matching" -> "use count_if(xs, f) with fn f(x: T) -> bool";
            case "find_if", "findIndex", "index_where", "find_first", "indexWhere" ->
                "use find_index(xs, f) with fn f(x: T) -> bool: the first position where f is true, or -1";
            case "sortBy", "sorted_by", "sort_with", "sortWith", "sort_by_cmp", "stable_sort" ->
                "use sort_by(mut xs, before) with fn before(a: T, b: T) -> bool, true when a must come first";
            case "mod", "modulo", "floor_mod", "floorMod", "rem", "euclid_mod", "pymod", "positive_mod" ->
                "use rem_euclid(a, m), which is never negative: rem_euclid(-1, 5) is 4, where -1 % 5 is -1";
            case "floor_div", "floorDiv", "div_floor", "floordiv", "euclid_div" ->
                "use div_euclid(a, m), which goes with rem_euclid: div_euclid(-7, 2) is -4";
            case "mulmod", "mod_mul", "modmul", "mul_mod_u64", "mulmod64" -> "use mul_mod(a, b, m): (a * b) mod m without overflow";
            case "overflowing_add", "try_add", "add_checked", "safe_add", "overflowing_sub", "try_sub", "safe_sub",
                 "overflowing_mul", "try_mul", "safe_mul", "mul_checked" ->
                "use checked_add(a, b), checked_sub(a, b) or checked_mul(a, b): Option.None when the result does not fit";
            case "safe_div", "try_div", "div_checked", "overflowing_div" -> "use checked_div(a, b): Option.None when b is 0";
            case "safe_pow", "try_pow", "pow_checked", "overflowing_pow" ->
                "use checked_pow(x, n): Option.None when the result does not fit";
            case "map", "collect", "map_list", "mapped", "select" ->
                "use transform(xs, f) with fn f(x: T) -> U: a list of f(x) for each element, of the capacity of xs";
            case "reduce", "foldl", "inject", "aggregate", "fold_left" ->
                "use fold(xs, start, f) with fn f(acc: A, x: T) -> A; for a total, sum(xs)";
            case "zip_with", "zipWith", "izip" -> "use zip(xs, ys), a list of pairs: for (x, y) in zip(xs, ys) { }";
            case "fill_with", "memset", "assign_all" -> "use fill(mut xs, value)";
            case "rotate_list", "rotated" -> "use rotate(mut xs, k): k places toward the front, wrapping around";
            case "foreach", "for_each", "forEach", "each" -> "write the loop: for x in xs { f(x); }";
            case "signum", "sgn" -> "use sign(x): -1, 0 or 1 in the type of x";
            case "int_sqrt", "integer_sqrt" -> "use isqrt(n): the largest r with r * r <= n, exact for every integer";
            case "char", "to_char", "from_char_code", "fromCharCode", "char_from" ->
                "a character is a u8 byte: to make a str of it, var s: str[4] = \"\"; push(mut s, c); and push_char(mut s, c) "
                    + "for a Unicode code point";
            case "unwrap", "expect", "get_value", "value_or", "or_else", "unwrap_or_default", "getOrElse", "orElse" ->
                "use unwrap_or(o, default), match it: if let Option.Some(v) = o { }, or take the value out with `o?` in a "
                    + "function that returns an Option or Result";
            case "isSome", "is_present", "isPresent", "has_value", "is_null", "isNone", "is_empty_option" ->
                "use is_some(o) or is_none(o); for a Result, is_ok(r) or is_err(r)";
            case "removeprefix", "trim_prefix", "lstrip_prefix", "remove_prefix", "strip_start" ->
                "use strip_prefix(s, prefix), which leaves s unchanged without it";
            case "removesuffix", "trim_suffix", "remove_suffix", "strip_end" -> "use strip_suffix(s, suffix)";
            case "partition", "split_at_first", "split1", "cut", "splitn" ->
                "use split_once(s, sep): Option.Some((before, after)), or Option.None without sep";
            case "rpartition", "rsplit1", "split_at_last", "split_last" ->
                "use rsplit_once(s, sep): Option.Some((before, after)) at the last sep, or Option.None without it";
            case "times", "replicate", "repeat_str", "str_repeat", "multiply" -> "use repeat(s, n): repeat(\"ab\", 3) is \"ababab\"";
            case "intersect", "set_union", "union_with", "intersect_with", "set_difference", "minus", "except", "subtract" ->
                "use union(a, b), intersection(a, b) or difference(a, b) on two sets";
            case "argmin", "argmax", "index_of_min", "index_of_max", "position_min", "position_max" ->
                "use min_index(xs) or max_index(xs): the position of the first smallest (largest) element";
            case "min_by_key", "max_by_key", "minBy", "maxBy" ->
                "use min_by(xs, before) or max_by(xs, before) with fn before(a: T, b: T) -> bool, true when a comes first";
            case "popleft", "pop_left", "shift", "dequeue", "poll", "pop_first", "remove_first" ->
                "use pop_front(mut xs), which removes and returns the first element";
            case "pop_back", "remove_last" -> "use pop(mut xs), which removes and returns the last element";
            case "unshift", "appendleft", "prepend" ->
                "use insert(mut xs, 0, value) on a list, or push_front(mut q, value) on a deque[T; N], which moves nothing";
            case "assert_equal", "assertEquals", "assertEqual", "expect_eq", "check_eq", "assert_equals", "assert_ne" ->
                "use assert_eq(a, b), or assert a == b; (assert a != b; for the opposite): a failure shows both values";
            case "mem_swap", "swap_elements", "swap_items", "iter_swap" ->
                "use swap(mut xs, i, j) for two elements of one list, or swap(mut a, mut b) for two variables";
            case "enumerate" -> "for i, x in xs { } gives each element with its index";
            case "ord" -> "a character is already a byte: s[i] and 'a' are u8 values; use i64(c) for its number";
            case "chr" -> "push(mut s, u8(n)) adds the byte n to a str";
            case "dict", "HashMap", "hashmap", "Map", "Set", "HashSet", "BTreeMap", "TreeMap" -> Hints.COLLECTIONS;
            case "getOrDefault", "get_or_default" -> "use get_or(m, key, default), or get(m, key), an Option";
            case "items", "entries" -> "go through a map in key order: for k, v in m { }; keys(m) and values(m) are lists";
            case "popcount", "bit_count", "bitCount", "countOnes", "count_bits", "popcnt" -> "use count_ones(x)";
            case "clz", "countLeadingZeros", "numberOfLeadingZeros" -> "use leading_zeros(x)";
            case "ctz", "countTrailingZeros", "numberOfTrailingZeros" -> "use trailing_zeros(x)";
            case "rotate_left", "rol", "rotateLeft", "rotate_bits_left" -> "rotate the bits of an integer with rotl(x, n)";
            case "rotate_right", "ror", "rotateRight", "rotate_bits_right" -> "rotate the bits of an integer with rotr(x, n)";
            case "hashCode", "hash_code", "fnv", "fnv1a", "digest" ->
                "use hash(s), the 64-bit FNV-1a hash of a str's bytes; crc32(s), or sha256(s) for a digest";
            case "enum_values", "all_variants", "variant_list", "iter_variants" -> "use variants(E): every variant of the enum E, in order";
            case "input", "read", "read_line", "readline", "readLine", "scanf", "gets", "getline", "open", "fopen",
                 "read_file", "readFile", "write_file", "writeFile", "fetch", "get_env", "getenv", "env" ->
                "there is no input, file, network or environment access; a program's only inputs are its tool "
                + "arguments: declare `tool fn f(text: str[1024])` and call it with `alang call`";
            case "random", "rand", "randint", "rand_int", "randrange", "uniform", "choice" ->
                "randomness is seeded, the same on every run: var rng: u64 = seed; then random_int(mut rng, lo, hi), "
                + "random_f64(mut rng) or shuffle(mut xs, mut rng), with the seed taken as an argument";
            case "time", "now", "clock", "sleep", "timestamp", "time_now", "current_time" ->
                "there is no clock; take the time as an argument";
            default -> null;
        };
    }
}

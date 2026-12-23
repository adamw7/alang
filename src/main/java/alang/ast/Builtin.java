package alang.ast;

/**
 * The builtin functions: the core ones and the standard library. Their names are reserved and cannot be
 * declared by programs. They are polymorphic in ways user functions are not (beyond type parameters):
 * {@code len} takes any array, list or str, {@code sort} any list, and so on.
 */
public enum Builtin {
    // ---- core
    PRINT(Group.CORE, false, "print", "print(values...)", "Prints the values (no separator) followed by a newline."),
    LEN(Group.CORE, true, "len", "len(x) -> i64", "Number of elements in an array/list, or bytes in a str."),
    CAP(Group.CORE, true, "cap", "cap(x) -> i64", "Capacity of a list or str (the N in list[T; N] / str[N])."),
    PUSH(Group.CORE, false, "push", "push(mut xs, value)", "Appends one element to a list (or one u8 byte to a str). Traps if full."),
    POP(Group.CORE, false, "pop", "pop(mut xs) -> T", "Removes and returns the last element of a list (or last byte of a str). Traps if empty."),
    CLEAR(Group.CORE, false, "clear", "clear(mut xs)", "Removes all elements of a list or str."),
    APPEND(Group.CORE, false, "append", "append(mut s, values...)", "Appends the text form of each value to a str (same format as print). Traps if full."),
    PANIC(Group.CORE, false, "panic", "panic(message)", "Stops the program with an error message. Never returns."),
    ASSERT_EQ(Group.CORE, false, "assert_eq", "assert_eq(a, b)",
        "A statement: the same as assert a == b; for two values of a type that == compares. When they differ it traps "
            + "(R0005) and shows both: assertion failed: assert_eq(total, 10) (left: 9, right: 10)."),
    UNWRAP_OR(Group.CORE, true, "unwrap_or", "unwrap_or(o, default) -> T",
        "The value in an Option<T> (Option.Some(v)) or a Result<T, E> (Result.Ok(v)), or default, a T, when it is "
            + "Option.None or Result.Err: unwrap_or(parse_i64(s), 0)."),
    IS_SOME(Group.CORE, true, "is_some", "is_some(o) -> bool", "Whether an Option is Option.Some."),
    IS_NONE(Group.CORE, true, "is_none", "is_none(o) -> bool", "Whether an Option is Option.None."),
    IS_OK(Group.CORE, true, "is_ok", "is_ok(r) -> bool", "Whether a Result is Result.Ok."),
    IS_ERR(Group.CORE, true, "is_err", "is_err(r) -> bool", "Whether a Result is Result.Err."),
    OK_OR(Group.CORE, true, "ok_or", "ok_or(o, err) -> Result<T, E>",
        "The Option<T> o as a Result: Result.Ok(v) for Option.Some(v), and Result.Err(err) for Option.None, so that ? "
            + "can pass on why it failed: let n: i64 = ok_or(parse_i64(s), \"not a number\")?; in a function that returns a "
            + "Result. E is the type of err, or that of the Result the call is stored in when err fits it."),
    OK(Group.CORE, true, "ok", "ok(r) -> Option<T>",
        "The Result<T, E> r as an Option, leaving out why it failed: Option.Some(v) for Result.Ok(v), and Option.None for "
            + "Result.Err(e), so that ? can pass it on in a function that returns an Option."),

    // ---- math
    ABS(Group.MATH, true, "abs", "abs(x) -> T", "Absolute value of a signed integer or float. Traps on overflow (abs of the minimum integer)."),
    MIN(Group.MATH, true, "min", "min(a, b) -> T",
        "Smaller of two numbers of the same type. min(xs), with one array or list of numbers, is its smallest element; "
            + "traps (R0013) if it is empty."),
    MAX(Group.MATH, true, "max", "max(a, b) -> T",
        "Larger of two numbers of the same type. max(xs), with one array or list of numbers, is its largest element; "
            + "traps (R0013) if it is empty."),
    SUM(Group.MATH, true, "sum", "sum(xs) -> T",
        "The total of an array or list of numbers, added left to right; 0 if it is empty. Traps (R0001) if an integer "
            + "total does not fit its type, as + does."),
    PRODUCT(Group.MATH, true, "product", "product(xs) -> T",
        "The elements of an array or list of numbers multiplied left to right; 1 if it is empty. Traps (R0001) if an "
            + "integer product does not fit its type, as * does."),
    CLAMP(Group.MATH, true, "clamp", "clamp(x, lo, hi) -> T",
        "x limited to lo..hi (numbers of the same type). Traps (R0013) unless lo <= hi."),
    POW(Group.MATH, true, "pow", "pow(x, n) -> T",
        "x to the power n. For integers: n >= 0, pow(0, 0) is 1, traps on overflow, and (R0013) if n < 0. For an f32/f64 x, "
            + "n is a float of the same type: pow(2.0, 0.5); never traps (pow(-8.0, 0.5) is NaN), with the special cases of C99."),
    GCD(Group.MATH, true, "gcd", "gcd(a, b) -> T",
        "Greatest common divisor of two integers of the same type, never negative; gcd(0, 0) is 0. Traps if it does not fit."),
    LCM(Group.MATH, true, "lcm", "lcm(a, b) -> T",
        "Least common multiple of two integers of the same type, never negative; 0 if either is 0. Traps on overflow."),
    WRAPPING_ADD(Group.MATH, true, "wrapping_add", "wrapping_add(a, b) -> T",
        "a + b for two integers of the same type, wrapped around to fit (modulo 2^bits): wrapping_add(u8(250), 10) is 4. "
            + "Never traps; for hashes and checksums."),
    WRAPPING_SUB(Group.MATH, true, "wrapping_sub", "wrapping_sub(a, b) -> T",
        "a - b for two integers of the same type, wrapped around to fit: wrapping_sub(u8(0), 1) is 255. Never traps."),
    WRAPPING_MUL(Group.MATH, true, "wrapping_mul", "wrapping_mul(a, b) -> T",
        "a * b for two integers of the same type, wrapped around to fit: the low bits of the product, as FNV and other "
            + "hashes need. Never traps."),
    SATURATING_ADD(Group.MATH, true, "saturating_add", "saturating_add(a, b) -> T",
        "a + b for two integers of the same type, or the type's largest or smallest value if it does not fit: "
            + "saturating_add(u8(250), 10) is 255. Never traps."),
    SATURATING_SUB(Group.MATH, true, "saturating_sub", "saturating_sub(a, b) -> T",
        "a - b for two integers of the same type, held to the type's range: saturating_sub(u8(3), 5) is 0. Never traps."),
    SATURATING_MUL(Group.MATH, true, "saturating_mul", "saturating_mul(a, b) -> T",
        "a * b for two integers of the same type, held to the type's range. Never traps."),
    CHECKED_ADD(Group.MATH, true, "checked_add", "checked_add(a, b) -> Option<T>",
        "a + b for two integers of the same type as Option.Some, or Option.None if it does not fit. Never traps."),
    CHECKED_SUB(Group.MATH, true, "checked_sub", "checked_sub(a, b) -> Option<T>",
        "a - b for two integers of the same type as Option.Some, or Option.None if it does not fit: "
            + "checked_sub(u8(3), 5) is Option.None. Never traps."),
    CHECKED_MUL(Group.MATH, true, "checked_mul", "checked_mul(a, b) -> Option<T>",
        "a * b for two integers of the same type as Option.Some, or Option.None if it does not fit. Never traps."),
    CHECKED_DIV(Group.MATH, true, "checked_div", "checked_div(a, b) -> Option<T>",
        "a / b for two integers of the same type as Option.Some, or Option.None if b is 0 or the quotient does not fit "
            + "(i64.MIN / -1): checked_div(7, 2) is Option.Some(3). Never traps."),
    CHECKED_POW(Group.MATH, true, "checked_pow", "checked_pow(x, n) -> Option<T>",
        "The integer x to the power n, any integer, in the type of x as Option.Some, or Option.None if it does not fit or "
            + "n is negative: checked_pow(u8(2), 8) is Option.None. Never traps."),
    REM_EUCLID(Group.MATH, true, "rem_euclid", "rem_euclid(a, m) -> T",
        "The remainder of a / m that is never negative, for two integers of the same type: 0 <= r < abs(m). "
            + "rem_euclid(-1, 5) is 4, where -1 % 5 is -1; use it to wrap an index around: xs[rem_euclid(i + k, n)]. "
            + "Traps (R0002) if m is 0."),
    DIV_EUCLID(Group.MATH, true, "div_euclid", "div_euclid(a, m) -> T",
        "The quotient that goes with rem_euclid: a == div_euclid(a, m) * m + rem_euclid(a, m). div_euclid(-7, 2) is -4, "
            + "where -7 / 2 is -3. Traps (R0002) if m is 0, and (R0001) where / overflows."),
    MUL_MOD(Group.MATH, true, "mul_mod", "mul_mod(a, b, m) -> T",
        "(a * b) mod m, computed exactly however large a * b is, for three integers of the same type: "
            + "rem_euclid(a, m) * rem_euclid(b, m) reduced mod m, so 0 <= result < m. Traps (R0013) unless m > 0."),
    COUNT_ONES(Group.MATH, true, "count_ones", "count_ones(x) -> i64",
        "The number of 1 bits in the integer x, over the bits of its type (two's complement for a signed one): "
            + "count_ones(u8(7)) is 3, count_ones(i8(-1)) is 8."),
    LEADING_ZEROS(Group.MATH, true, "leading_zeros", "leading_zeros(x) -> i64",
        "The number of 0 bits above the highest 1 bit of the integer x, over the bits of its type: leading_zeros(u8(1)) "
            + "is 7; the number of bits if x is 0."),
    TRAILING_ZEROS(Group.MATH, true, "trailing_zeros", "trailing_zeros(x) -> i64",
        "The number of 0 bits below the lowest 1 bit of the integer x: trailing_zeros(u8(8)) is 3; the number of bits "
            + "of its type if x is 0."),
    ROTL(Group.MATH, true, "rotl", "rotl(x, n) -> T",
        "The bits of the integer x shifted left by n (any integer), those that leave at the top coming back at the "
            + "bottom: rotl(u8(0x81), 1) is 0x03. n is taken modulo the number of bits, rem_euclid(n, bits), so a "
            + "negative n rotates right. Never traps."),
    ROTR(Group.MATH, true, "rotr", "rotr(x, n) -> T",
        "The bits of the integer x shifted right by n, those that leave at the bottom coming back at the top: "
            + "rotr(u8(0x81), 1) is 0xc0. n is taken modulo the number of bits. Never traps."),
    ABS_DIFF(Group.MATH, true, "abs_diff", "abs_diff(a, b) -> T",
        "The distance between two numbers of the same type, abs(a - b), computed without the subtraction first: never "
            + "traps for unsigned integers (abs_diff(u8(3), 5) is 2, where u8(3) - 5 traps) or floats; for signed ones, "
            + "traps (R0001) if it does not fit, as abs_diff(i64.MIN, 0) does."),
    SIGN(Group.MATH, true, "sign", "sign(x) -> T",
        "-1, 0 or 1 as the number x is negative, zero or positive, in its type: 0 or 1 for an unsigned integer; for a "
            + "float -1.0 or 1.0, and x itself when it is 0.0, -0.0 or NaN."),
    POW_MOD(Group.MATH, true, "pow_mod", "pow_mod(b, e, m) -> T",
        "b to the power e, mod m, for three integers of the same type: computed exactly however large the power is "
            + "(by squaring with mul_mod), from 0 to m - 1, b reduced as rem_euclid reduces it; pow_mod(x, 0, m) is 1 % m. "
            + "Traps (R0013) unless e >= 0 and m > 0."),
    DIV_ROUND(Group.MATH, true, "div_round", "div_round(a, b) -> T",
        "a / b rounded to the nearest integer, a half away from zero as round rounds it, for two integers of the same "
            + "type: div_round(7, 2) is 4, div_round(-7, 2) is -4, div_round(5, 3) is 2. For an average or a share in "
            + "cents without floats. Traps (R0002) if b is 0, and (R0001) where / overflows."),
    DIV_CEIL(Group.MATH, true, "div_ceil", "div_ceil(a, b) -> T",
        "a / b rounded up, toward positive infinity, for two integers of the same type: div_ceil(7, 2) is 4, "
            + "div_ceil(-7, 2) is -3. How many pages of b hold a items, without the overflow of (a + b - 1) / b. Traps "
            + "(R0002) if b is 0, and (R0001) where / overflows."),
    MOD_INVERSE(Group.MATH, true, "mod_inverse", "mod_inverse(a, m) -> Option<T>",
        "The x from 0 to m - 1 with mul_mod(a, x, m) == 1 % m, for two integers of the same type, as Option.Some, or "
            + "Option.None if there is none, as a and m share a factor: mod_inverse(3, 7) is Option.Some(5), "
            + "mod_inverse(2, 4) is Option.None. Dividing by a mod m is multiplying by it. Traps (R0013) unless m > 0."),
    ALLOCATE(Group.MATH, true, "allocate", "allocate(total, weights) -> list[i64; N]",
        "The i64 total split into whole parts in proportion to weights, an array or list of i64: the parts add up to "
            + "total exactly, and each is within 1 of its exact share, the units left over going to the largest "
            + "remainders (the first of equal ones first): allocate(1000, [1, 1, 1]) is [334, 333, 333], "
            + "allocate(100, [50, 30, 20]) is [50, 30, 20]. A negative total gives parts of its sign. The list has the "
            + "capacity of weights. Traps (R0013) if a weight is negative or they are all 0, and (R0001) if their sum "
            + "does not fit an i64."),
    MEAN(Group.MATH, true, "mean", "mean(xs) -> f64",
        "The arithmetic mean of a non-empty array or list of numbers, as an f64: the elements converted with f64(x), "
            + "added first to last, then divided by their number. Traps (R0013) if it is empty."),
    MEDIAN(Group.MATH, true, "median", "median(xs) -> f64",
        "The middle value of a non-empty array or list of numbers in the order of sort, as an f64; for an even number "
            + "of them, the mean of the two in the middle, (a + b) / 2.0. xs is left as it is. Traps (R0013) if it is empty."),
    VARIANCE(Group.MATH, true, "variance", "variance(xs) -> f64",
        "The population variance of a non-empty array or list of numbers, as an f64: the mean of (x - mean(xs))^2, "
            + "each term added first to last (divide by n, not n - 1). Traps (R0013) if it is empty."),
    STDDEV(Group.MATH, true, "stddev", "stddev(xs) -> f64",
        "The population standard deviation of a non-empty array or list of numbers: sqrt(variance(xs)). Traps (R0013) "
            + "if it is empty."),
    PERCENTILE(Group.MATH, true, "percentile", "percentile(xs, p) -> f64",
        "The p-th percentile, p an f64 from 0.0 to 100.0, of a non-empty array or list of numbers, as an f64: with s "
            + "the numbers in the order of sort and h = p / 100.0 * f64(len(xs) - 1), the value h of the way through s, "
            + "interpolated linearly between s[floor(h)] and the next (PERCENTILE.INC of spreadsheets, and NumPy's "
            + "default). percentile(xs, 0.0) is the smallest, percentile(xs, 100.0) the largest. xs is left as it is. "
            + "Traps (R0013) if it is empty or p is not in 0.0..=100.0."),
    MODE(Group.MATH, true, "mode", "mode(xs) -> T",
        "The value that occurs most often in a non-empty array or list of integers; the smallest of those that occur "
            + "most often: mode([3, 1, 3, 1, 2]) is 1. xs is left as it is. Traps (R0013) if it is empty."),
    RANDOM_U64(Group.MATH, false, "random_u64", "random_u64(mut rng) -> u64",
        "The next pseudo-random u64 of the generator whose state is the u64 or i64 variable rng, which it advances: "
            + "SplitMix64, the same numbers for the same seed on every run and backend. var rng: u64 = 42; "
            + "let x: u64 = random_u64(mut rng);"),
    RANDOM_INT(Group.MATH, false, "random_int", "random_int(mut rng, lo, hi) -> i64",
        "A pseudo-random i64 from lo to hi, both included, every value equally likely (numbers that would favour some "
            + "are drawn again), from the generator of random_u64: random_int(mut rng, 1, 6) rolls a die. Traps (R0013) "
            + "unless lo <= hi."),
    RANDOM_F64(Group.MATH, false, "random_f64", "random_f64(mut rng) -> f64",
        "A pseudo-random f64 from 0.0 (included) to 1.0 (excluded), a multiple of 2^-53, from the generator of random_u64."),
    ISQRT(Group.MATH, true, "isqrt", "isqrt(n) -> T",
        "The integer square root of an integer n >= 0: the largest r with r * r <= n, exact for every value of every "
            + "type, isqrt(17) is 4. Traps (R0013) if n is negative."),
    SQRT(Group.MATH, true, "sqrt", "sqrt(x) -> f", "Square root of an f32/f64."),
    FLOOR(Group.MATH, true, "floor", "floor(x) -> f", "Largest integral value not greater than x (f32/f64)."),
    CEIL(Group.MATH, true, "ceil", "ceil(x) -> f", "Smallest integral value not less than x (f32/f64)."),
    ROUND(Group.MATH, true, "round", "round(x) -> f",
        "Nearest integral value, halves away from zero: round(2.5) is 3.0 (f32/f64). round(x, decimals), decimals an "
            + "integer from 0 to 20 (traps (R0013) otherwise), rounds to that many digits after the point instead: the "
            + "float nearest to the exact value of x rounded there, halves away from zero, so round(2.345678, 2) is "
            + "2.35 and round(x, 0) is round(x). NaN and infinities are left as they are. For text, fixed(x, decimals)."),
    TRUNC(Group.MATH, true, "trunc", "trunc(x) -> f", "x without its fraction, rounded toward zero: trunc(-2.7) is -2.0 (f32/f64)."),
    EXP(Group.MATH, true, "exp", "exp(x) -> f", "e to the power x (f32/f64)."),
    LOG(Group.MATH, true, "log", "log(x) -> f", "Natural logarithm of x (f32/f64): -inf for 0, NaN below 0."),
    LOG2(Group.MATH, true, "log2", "log2(x) -> f", "Base-2 logarithm of x (f32/f64); exact for powers of two."),
    LOG10(Group.MATH, true, "log10", "log10(x) -> f", "Base-10 logarithm of x (f32/f64)."),
    SIN(Group.MATH, true, "sin", "sin(x) -> f", "Sine of x radians (f32/f64)."),
    COS(Group.MATH, true, "cos", "cos(x) -> f", "Cosine of x radians (f32/f64)."),
    TAN(Group.MATH, true, "tan", "tan(x) -> f", "Tangent of x radians (f32/f64)."),
    ASIN(Group.MATH, true, "asin", "asin(x) -> f", "Arc sine, in radians from -pi/2 to pi/2 (f32/f64); NaN outside -1..1."),
    ACOS(Group.MATH, true, "acos", "acos(x) -> f", "Arc cosine, in radians from 0 to pi (f32/f64); NaN outside -1..1."),
    ATAN(Group.MATH, true, "atan", "atan(x) -> f", "Arc tangent, in radians from -pi/2 to pi/2 (f32/f64)."),
    ATAN2(Group.MATH, true, "atan2", "atan2(y, x) -> f",
        "The angle of the point (x, y) from the positive x axis, in radians from -pi to pi (two floats of the same type)."),
    HYPOT(Group.MATH, true, "hypot", "hypot(x, y) -> f",
        "sqrt(x * x + y * y) for two floats of the same type, without overflow or underflow on the way: hypot(3.0, 4.0) "
            + "is 5.0, hypot(1e200, 1e200) is about 1.414e200. Infinite if either is infinite, even with a NaN."),
    CBRT(Group.MATH, true, "cbrt", "cbrt(x) -> f",
        "The cube root of an f32/f64, negative for a negative x: cbrt(27.0) is 3.0, cbrt(-8.0) is -2.0."),
    TANH(Group.MATH, true, "tanh", "tanh(x) -> f", "Hyperbolic tangent of x (f32/f64), from -1.0 to 1.0."),
    TRY_CONVERT(Group.MATH, true, "try_convert", "try_convert(x) -> Option<T>",
        "The conversion T(x) as an Option, Option.None where it would trap, T being the type of the Option<T> that the "
            + "result is stored in: let b: Option<u8> = try_convert(n); is Option.Some(u8(n)) when n is 0 to 255. T is an "
            + "integer type, for x an integer, a float (truncated toward zero; Option.None for NaN, an infinity or a value "
            + "out of range) or a str (decimal text, as i64(s) reads it); or a str or list type, for x a str or a list of "
            + "the same elements, that holds it (Option.None when it is longer than the capacity). Never traps."),
    SWAP_BYTES(Group.MATH, true, "swap_bytes", "swap_bytes(x) -> T",
        "The integer x with the order of its bytes reversed, of its type: swap_bytes(u32(0x11223344)) is 0x44332211. "
            + "It turns a number read in one byte order into the other."),
    IS_NAN(Group.MATH, true, "is_nan", "is_nan(x) -> bool", "Whether an f32/f64 is NaN."),
    IS_FINITE(Group.MATH, true, "is_finite", "is_finite(x) -> bool", "Whether an f32/f64 is neither NaN nor infinite."),

    // ---- characters: ASCII on one u8 byte, Unicode on a u32 code point
    IS_DIGIT(Group.CHARS, true, "is_digit", "is_digit(c) -> bool", "Whether the u8 byte c is an ASCII digit 0-9; of a u32 code point, whether it is a decimal digit of any script "
        + "(Unicode category Nd): is_digit('٣') is true."),
    IS_ALPHA(Group.CHARS, true, "is_alpha", "is_alpha(c) -> bool", "Whether the u8 byte c is an ASCII letter a-z or A-Z; of a u32 code point, whether it is a letter (Unicode "
        + "category L): is_alpha('é') is true."),
    IS_ALNUM(Group.CHARS, true, "is_alnum", "is_alnum(c) -> bool", "Whether the u8 byte c is an ASCII letter or digit; of a u32 code point, whether is_alpha or is_digit of it is."),
    IS_SPACE(Group.CHARS, true, "is_space", "is_space(c) -> bool",
        "Whether the u8 byte c is ASCII whitespace: space, \\t, \\n, \\r, \\x0b or \\x0c; of a u32 code point, whether "
            + "it has the Unicode property White_Space (also U+00A0, U+2003, U+3000, ...)."),
    IS_UPPER(Group.CHARS, true, "is_upper", "is_upper(c) -> bool", "Whether the u8 byte c is an ASCII uppercase letter A-Z; of a u32 code point, whether it has the "
        + "Unicode property Uppercase: is_upper('Ж') is true."),
    IS_LOWER(Group.CHARS, true, "is_lower", "is_lower(c) -> bool", "Whether the u8 byte c is an ASCII lowercase letter a-z; of a u32 code point, whether it has the "
        + "Unicode property Lowercase."),
    IS_HEX_DIGIT(Group.CHARS, true, "is_hex_digit", "is_hex_digit(c) -> bool",
        "Whether the u8 byte or u32 code point c is a hexadecimal digit: 0-9, a-f or A-F."),
    IS_PUNCT(Group.CHARS, true, "is_punct", "is_punct(c) -> bool",
        "Whether the u8 byte c is ASCII punctuation, a printable character that is no letter, digit or space: "
            + "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~; of a u32 code point, whether it is punctuation or a symbol "
            + "(Unicode categories P and S): is_punct('€') is true."),
    IS_ASCII(Group.CHARS, true, "is_ascii", "is_ascii(c) -> bool",
        "Whether the u8 byte or u32 code point c is ASCII, below 128; is_ascii(s) of a str, whether every byte is."),
    TO_UPPER(Group.CHARS, true, "to_upper", "to_upper(x) -> T",
        "A u8 byte with ASCII a-z changed to A-Z; a u32 code point with Unicode's simple uppercase mapping "
            + "(to_upper('ж') is 'Ж'); a str[N] with each character changed as a code point is, but for one whose "
            + "uppercase has another length in UTF-8 (ı, ſ), so the text keeps its length: to_upper(\"café\") is \"CAFÉ\"."),
    TO_LOWER(Group.CHARS, true, "to_lower", "to_lower(x) -> T",
        "A u8 byte with ASCII A-Z changed to a-z; a u32 code point with Unicode's simple lowercase mapping; "
            + "a str[N] with each character changed as a code point is, but for one whose lowercase has another length "
            + "in UTF-8 (the Kelvin sign), so the text keeps its length: to_lower(\"ÉCOLE\") is \"école\"."),

    // ---- text
    CONTAINS(Group.TEXT, true, "contains", "contains(xs, x) -> bool",
        "Whether a str contains a str or u8 byte, or an array/list contains an element equal to x."),
    INDEX_OF(Group.TEXT, true, "index_of", "index_of(xs, x) -> i64",
        "Position of the first occurrence of x (as for contains), or -1 if there is none. index_of(xs, x, from) looks "
            + "from the position from on, and still counts from the start: index_of(\"abab\", \"b\", 2) is 3. Traps "
            + "(R0003) unless 0 <= from <= len(xs)."),
    LAST_INDEX_OF(Group.TEXT, true, "last_index_of", "last_index_of(xs, x) -> i64",
        "Position of the last occurrence of x (as for contains), or -1 if there is none; for the empty str, len(xs)."),
    STARTS_WITH(Group.TEXT, true, "starts_with", "starts_with(s, prefix) -> bool", "Whether a str begins with a str or u8 byte."),
    ENDS_WITH(Group.TEXT, true, "ends_with", "ends_with(s, suffix) -> bool", "Whether a str ends with a str or u8 byte."),
    SLICE(Group.TEXT, true, "slice", "slice(xs, from, to) -> T",
        "A copy of the elements from..to (half-open) of a str, list or array, of the same type (a list for an array). "
            + "Traps (R0003) unless 0 <= from <= to <= len(xs)."),
    TRIM(Group.TEXT, true, "trim", "trim(s) -> str[N]",
        "s without the ASCII whitespace at its start and end. trim(s, chars) removes instead every character of chars, a "
            + "str (any of its characters, whole UTF-8 ones) or a u8 byte, from both ends: trim(\"//a/b//\", '/') is "
            + "\"a/b\", trim(\"-- x --\", \"- \") is \"x\"; with chars \"\" nothing is removed."),
    TRIM_START(Group.TEXT, true, "trim_start", "trim_start(s) -> str[N]",
        "s without the ASCII whitespace at its start: trim_start(\"  a \") is \"a \". trim_start(s, chars) removes the "
            + "characters of chars instead, as trim(s, chars) does: trim_start(\"007\", '0') is \"7\"."),
    TRIM_END(Group.TEXT, true, "trim_end", "trim_end(s) -> str[N]",
        "s without the ASCII whitespace at its end: trim_end(\"  a \") is \"  a\". trim_end(s, chars) removes the "
            + "characters of chars instead, as trim(s, chars) does: trim_end(\"2.500\", '0') is \"2.5\"."),
    STRIP_PREFIX(Group.TEXT, true, "strip_prefix", "strip_prefix(s, prefix) -> str[N]",
        "s without prefix (a str or u8 byte) at its start, or s unchanged if it does not start with it, as a str of the "
            + "capacity of s: strip_prefix(\"v1.2\", 'v') is \"1.2\". starts_with(s, prefix) tells which."),
    STRIP_SUFFIX(Group.TEXT, true, "strip_suffix", "strip_suffix(s, suffix) -> str[N]",
        "s without suffix (a str or u8 byte) at its end, or s unchanged if it does not end with it: "
            + "strip_suffix(\"a.txt\", \".txt\") is \"a\"."),
    RE_MATCH(Group.TEXT, true, "re_match", "re_match(s, pattern) -> bool",
        "Whether the regular expression pattern matches all of the str s: re_match(s, r\"\\d{3}-\\d{4}\"). The syntax: a "
            + "byte matches itself; . any byte but a newline; [abc], [a-z], [^...] a class; \\d \\w \\s (and \\D \\W \\S) "
            + "digits, word characters and spaces; ^ and $ the start and end; ( ) a group, (?: ) one that captures nothing, "
            + "(?<name> ) one with a name (see re_captures and re_group); (?= ) and (?! ) lookaheads, (?<= ) and (?<! ) "
            + "lookbehinds (of any length); \\1 to \\9 and \\k<name> backreferences, the text a group matched again; "
            + "| alternatives; * + ? and {m}, {m,}, {m,n} (up to 100) repetition, greedy; \\ before a symbol the symbol. "
            + "It runs in time linear in the length of s, and at most quadratic with lookarounds. A pattern with "
            + "backreferences is run by backtracking, as in Perl: it traps (R0013) rather than take more than 1000000 steps. "
            + "Traps (R0013) if the pattern is not valid, or longer than 256 bytes."),
    RE_FIND(Group.TEXT, true, "re_find", "re_find(s, pattern) -> Option<(i64, i64)>",
        "Where the regular expression pattern (see re_match) first matches in the str s: Option.Some((start, end)), the "
            + "byte positions of the match, s[start..end], or Option.None. re_find(s, pattern, from) looks for a match "
            + "that starts at from or after it, and still counts from the start of s (^ matches only at 0): to go through "
            + "every match, look again from end, or from end + 1 after an empty one. Traps (R0003) unless "
            + "0 <= from <= len(s). Of the matches that start there it takes "
            + "the one Perl does: the left alternative first, each repetition as long as it can be, and a repetition "
            + "ends at an iteration that matches the empty text (in \"a\", (|a)* finds (0, 0); in \"ab\", (a*|b)* "
            + "finds (0, 1)). Two cases differ: a later copy of {m,n} is tried after an earlier one matched the empty "
            + "text, and an iteration that would match the empty text through an alternative that the iteration "
            + "before it went through at that byte is not tried first; so where an empty match is passed over, in "
            + "\"ba\" re_replace with (a*|b){0,2} finds four matches where Perl finds three, and in \"aab\" with "
            + "((|a)(|c))+ four where Perl finds six."),
    RE_REPLACE(Group.TEXT, true, "re_replace", "re_replace(s, pattern, to) -> str[N]",
        "s with every match of the regular expression pattern (see re_match) replaced by to, a str or u8 byte put in as "
            + "it is: re_replace(\"a1b22\", r\"\\d+\", \"#\") is \"a#b#\". Matches are found left to right, each where the "
            + "last ended, as re_find finds them; an empty match is replaced too, but not where the last match ended empty, "
            + "as in Python: re_replace(\"ab\", \"x*\", \"-\") is \"-a-b-\". Its type is that of the variable it is "
            + "stored in. Traps (R0013) if the pattern is not valid, and (R0004) if the result does not fit."),
    RE_SPLIT(Group.TEXT, true, "re_split", "re_split(s, pattern) -> list[str[K]; M]",
        "The pieces of s between the matches of the regular expression pattern, found as re_replace finds them, empty "
            + "pieces included: re_split(\"a, b;c\", r\"[,;] *\") is [\"a\", \"b\", \"c\"]. Its type is that of the "
            + "variable it is stored in. Traps (R0013) if the pattern is not valid, and (R0004) if a piece or the count does "
            + "not fit."),
    RE_GROUP(Group.TEXT, true, "re_group", "re_group(pattern, name) -> i64",
        "The number of the group named name, (?<name>...), in the regular expression pattern (see re_match): the index of "
            + "what it matched in the list re_captures makes. re_group(r\"(?<y>\\d{4})-(?<m>\\d\\d)\", \"m\") is 2. Traps "
            + "(R0013) if the pattern is not valid or has no group named name; when both are written out, that is an error "
            + "instead."),
    RE_CAPTURES(Group.TEXT, true, "re_captures", "re_captures(s, pattern) -> Option<list[str[K]; M]>",
        "The text of the first match of the regular expression pattern (see re_match) in the str s, the match re_find "
            + "finds, and of each of its groups: Option.Some of a list whose element 0 is the whole match and element i what "
            + "the i-th group, counted by its (, matched; \"\" for a group that took no part, and for a repeated group what "
            + "its last iteration matched. (?:...) is a group that captures nothing. Option.None if it does not match. The "
            + "list type is that of the Option it is stored in: let m: Option<list[str[16]; 3]> = re_captures(line, "
            + "r\"(\\w+)=(\\d+)\");. re_captures(s, pattern, from) looks from the position from on, as re_find does. Traps "
            + "(R0013) if the pattern is not valid or has more than 32 groups that capture, (R0003) unless 0 <= from <= len(s), "
            + "and (R0004) if the list cannot hold the match and every group, or a piece does not fit its str."),
    TO_JSON(Group.TEXT, true, "to_json", "to_json(v) -> str[N]",
        "The JSON text of the value v, on one line, in the forms tool results and from_json use: numbers, bools, strs as "
            + "strings (\" \\ and control bytes escaped), arrays, lists, sets and tuples as arrays, structs as objects, "
            + "maps with str keys as objects (others as [[key, value], ...]), enum variants as \"Name\" or {\"Name\": "
            + "[values]}: to_json(Point(x: 1, y: 2)) is {\"x\": 1, \"y\": 2}. A float is written with the fewest digits "
            + "that read back as the same value (0.1, 100.0, 1e+21). from_json reads it back. Traps (R0013) on NaN, "
            + "infinity or a str that is not UTF-8, which JSON cannot hold. " + Builtin.TEXT_USE),
    FROM_JSON(Group.TEXT, true, "from_json", "from_json(s) -> Option<T>",
        "The value of type T that the JSON text s stands for, T being the type of the Option<T> that the result is stored "
            + "in: let cfg: Option<Config> = from_json(text);. JSON maps to values as a tool's arguments do: numbers to "
            + "numbers (an integer type takes only whole numbers that fit), strings to strs of at most their capacity in "
            + "UTF-8 bytes, arrays to arrays, lists, sets and tuples, objects to structs (every field without a default "
            + "present, no other) and maps with str keys, \"Variant\" or {\"Variant\": [values]} to enums. "
            + "Option.None for any other text."),
    GROUP_DIGITS(Group.TEXT, true, "group_digits", "group_digits(n, sep) -> str[N]",
        "The decimal text of the integer n with sep (a str or a u8 byte) between each group of three digits, counted "
            + "from the right: group_digits(1234567, ',') is \"1,234,567\", group_digits(-1000, ' ') is \"-1 000\". "
            + Builtin.TEXT_USE),
    BASE64_ENCODE(Group.TEXT, true, "base64_encode", "base64_encode(data) -> str[N]",
        "The Base64 text (RFC 4648, with + and /, padded with =) of the bytes of a str, or of an array or list of u8: "
            + "base64_encode(\"hi\") is \"aGk=\". " + Builtin.TEXT_USE),
    BASE64_DECODE(Group.TEXT, true, "base64_decode", "base64_decode(s) -> Option<str[N]>",
        "The bytes that the Base64 text s (RFC 4648, with + and /, padded with = to a multiple of 4) encodes, as "
            + "Option.Some of a str of the capacity of s, or Option.None if s is not such text (no spaces or newlines)."),
    HEX_ENCODE(Group.TEXT, true, "hex_encode", "hex_encode(data) -> str[N]",
        "Two lowercase hexadecimal digits for each byte of a str, or of an array or list of u8: hex_encode(\"Hi\") is "
            + "\"4869\". " + Builtin.TEXT_USE),
    HEX_DECODE(Group.TEXT, true, "hex_decode", "hex_decode(s) -> Option<str[N]>",
        "The bytes that the hexadecimal digits of s (two for each byte, either case) stand for, as Option.Some of a "
            + "str of the capacity of s, or Option.None if s has an odd length or another character."),
    URL_ENCODE(Group.TEXT, true, "url_encode", "url_encode(s) -> str[N]",
        "s with every byte other than A-Z, a-z, 0-9 and - . _ ~ written as %XX (two uppercase hexadecimal digits), "
            + "as a URL query or path part needs it (RFC 3986): url_encode(\"a b&c\") is \"a%20b%26c\". " + Builtin.TEXT_USE),
    URL_DECODE(Group.TEXT, true, "url_decode", "url_decode(s) -> Option<str[N]>",
        "s with each %XX (either case) replaced by the byte it stands for, as Option.Some of a str of the capacity of s, "
            + "or Option.None if a % is not followed by two hexadecimal digits. A + stays a +."),
    BASE64URL_ENCODE(Group.TEXT, true, "base64url_encode", "base64url_encode(data) -> str[N]",
        "The Base64 text of the bytes of a str, or of an array or list of u8, in the alphabet for URLs and file names "
            + "(RFC 4648 section 5: - and _ for + and /) and without = padding, as JWTs use it: base64url_encode(\"hi?\") "
            + "is \"aGk_\". " + Builtin.TEXT_USE),
    BASE64URL_DECODE(Group.TEXT, true, "base64url_decode", "base64url_decode(s) -> Option<str[N]>",
        "The bytes that the Base64 text s in the alphabet for URLs (- and _ for + and /), with or without its = padding, "
            + "encodes, as Option.Some of a str of the capacity of s, or Option.None if s is not such text."),
    URL_SCHEME(Group.TEXT, true, "url_scheme", "url_scheme(s) -> Option<str[N]>",
        "The scheme of the URL s, in lowercase: url_scheme(\"HTTPS://a.com\") is Option.Some(\"https\"). A URL here "
            + "is scheme://[userinfo@]host[:port][path][?query][#fragment] (RFC 3986): the scheme a letter, then letters, "
            + "digits and + - .; the host letters, digits and - . _, or an IPv6 address in [ ]; the port 0 to 65535 (an empty one is none); the "
            + "path empty or from a /. Option.None for any other text, and for a URL with a \\, a space, a second @ or "
            + "any byte that is not printable ASCII, which browsers and servers read in different ways: so the parts "
            + "these functions give are the ones whatever fetches the URL uses."),
    URL_HOST(Group.TEXT, true, "url_host", "url_host(s) -> Option<str[N]>",
        "The host of the URL s (see url_scheme), in lowercase: url_host(\"https://Example.com:8080/a\") is "
            + "Option.Some(\"example.com\"), and url_host(\"https://good.com@evil.com/\") is Option.Some(\"evil.com\"), "
            + "the host it goes to. Check the host, not how the URL starts: requires url_host(url) == \"api.example.com\". "
            + "An IPv6 address keeps its [ ]. Option.None if s is not a URL."),
    URL_PORT(Group.TEXT, true, "url_port", "url_port(s) -> Option<i64>",
        "The port of the URL s (see url_scheme): the one written after the host, or else 80 for http and ws, 443 for "
            + "https and wss: url_port(\"https://a.com/\") is Option.Some(443). Option.None if s is not a URL, or names no "
            + "port and has another scheme."),
    URL_PATH(Group.TEXT, true, "url_path", "url_path(s) -> Option<str[N]>",
        "The path of the URL s (see url_scheme) as it is written, %XX left in, \"\" when there is none: "
            + "url_path(\"https://a.com/x/y?z=1\") is Option.Some(\"/x/y\"). Option.None if s is not a URL."),
    QUERY_GET(Group.TEXT, true, "query_get", "query_get(s, key) -> Option<str[N]>",
        "The value of the first pair key=value in the query of the URL s (see url_scheme) whose key is key, decoded: "
            + "query_get(\"https://a.com/?q=a+b%21&n=1\", \"q\") is Option.Some(\"a b!\"). The query is split at each &, "
            + "and a + is a space and %XX a byte in keys and values; a key without = has the value \"\". Option.None if s "
            + "is not a URL or has no such key, or if a % in the value is not followed by two hexadecimal digits."),
    HTML_ESCAPE(Group.TEXT, true, "html_escape", "html_escape(s) -> str[N]",
        "s with & < > \" and ' written as &amp; &lt; &gt; &quot; and &#39;, so that outside text put into HTML, in an "
            + "element or a quoted attribute value, stays text and adds no tags or attributes: html_escape(\"<b>\") is "
            + "\"&lt;b&gt;\". " + Builtin.TEXT_USE),
    HTML_UNESCAPE(Group.TEXT, true, "html_unescape", "html_unescape(s) -> str[N]",
        "s with its HTML character references replaced by the characters they stand for, once, from the start: "
            + "html_unescape(\"a &lt; b &amp;amp; c&#39;s\") is \"a < b &amp; c's\". References are &#39; and &#x27;, and "
            + "the 253 names of XHTML 1.0, such as &amp; &quot; &nbsp; &eacute; &mdash; and &euro;, each with its ; at the "
            + "end; any other & stays. As in browsers, &#128; to &#159; are read as Windows-1252, and a number that is no "
            + "character is U+FFFD. A str of the capacity of s, which it always fits. The result may hold tags: "
            + "html_escape it before it goes into HTML again."),
    CSV_FIELD(Group.TEXT, true, "csv_field", "csv_field(s, sep = ',') -> str[N]",
        "s as one field of a CSV line (RFC 4180), as split_csv reads it back: in double quotes, each \" doubled, when it "
            + "holds the u8 byte sep, a \", a CR or a LF; as it is otherwise. A field that starts with = + - @, a tab or a "
            + "CR and is not a number (is_float) gets a ' in front, so that a spreadsheet shows it rather than running it "
            + "as a formula: csv_field(\"a,b\") is \"\\\"a,b\\\"\", csv_field(\"=1+2\") is \"'=1+2\", csv_field(\"-5\") "
            + "is \"-5\". Join the fields with sep: append(mut line, csv_field(a), \",\", csv_field(b)). " + Builtin.TEXT_USE),
    JSON_GET(Group.TEXT, true, "json_get", "json_get(s, pointer) -> Option<str[N]>",
        "The value at pointer in the JSON text s, as Option.Some of a str of the capacity of s: a string's text, "
            + "unescaped, or else the value's JSON as written (a number, true, false, null, an object or an array). "
            + "pointer is a JSON Pointer (RFC 6901): \"\" for the whole value, \"/items/0/name\" for the member name of "
            + "element 0 of the member items, with ~1 for / and ~0 for ~ in a key. json_get(\"{\\\"a\\\": [1, "
            + "{\\\"b\\\": \\\"x\\\"}]}\", \"/a/1/b\") is Option.Some(\"x\"). Option.None if s is not one well-formed JSON "
            + "value (nested at most 64 deep), if nothing is there, or if the object that holds a key has it more than "
            + "once. For one field of a large reply; read it on with parse_i64, parse_decimal or from_json, or read "
            + "the whole reply into a struct with from_json."),
    SHA256(Group.TEXT, true, "sha256", "sha256(data) -> str[64]",
        "The SHA-256 digest (FIPS 180-4) of the bytes of a str, or of an array or list of u8, as 64 lowercase "
            + "hexadecimal digits."),
    CRC32(Group.TEXT, true, "crc32", "crc32(data) -> u32",
        "The CRC-32 checksum of the bytes of a str, or of an array or list of u8, as zlib, gzip and PNG compute it: "
            + "crc32(\"123456789\") is 3421780262 (0xcbf43926)."),
    VARIANT_NAME(Group.TEXT, true, "variant_name", "variant_name(e) -> str[N]",
        "The name of the variant of the enum value e, without the enum's name or the values it carries: "
            + "variant_name(Color.Red) is \"Red\", variant_name(Shape.Circle(2.0)) is \"Circle\". parse_variant reads it "
            + "back. " + Builtin.TEXT_USE),
    PARSE_VARIANT(Group.TEXT, true, "parse_variant", "parse_variant(s) -> Option<E>",
        "The variant of the enum E named by the str s, E being the type of the Option<E> that the result is stored in: "
            + "let c: Option<Color> = parse_variant(\"Red\"); is Option.Some(Color.Red). The name must match exactly, "
            + "case included; Option.None for any other text. E's variants must carry no values."),
    SPLIT_ONCE(Group.TEXT, true, "split_once", "split_once(s, sep) -> Option<(str[N], str[N])>",
        "The text before and after the first occurrence of sep (a non-empty str or a u8 byte) in s, each a str of the "
            + "capacity of s (or of the wider strs of the Option it is stored as), or Option.None if s has no sep: split_once(\"k=v=w\", '=') is Option.Some((\"k\", \"v=w\")). "
            + "Traps (R0013) if sep is empty."),
    RSPLIT_ONCE(Group.TEXT, true, "rsplit_once", "rsplit_once(s, sep) -> Option<(str[N], str[N])>",
        "split_once from the other end: the text before and after the last occurrence of sep (a non-empty str or a u8 "
            + "byte) in s, each a str of the capacity of s (or of the wider strs of the Option it is stored as), or "
            + "Option.None if s has no sep: rsplit_once(\"a.tar.gz\", '.') is Option.Some((\"a.tar\", \"gz\")). Traps "
            + "(R0013) if sep is empty."),
    REPEAT(Group.TEXT, true, "repeat", "repeat(s, n) -> str[N]",
        "The str or u8 byte s, n times over: repeat(\"ab\", 3) is \"ababab\", repeat('-', 10) a rule of dashes. Its type is "
            + "that of the variable it is stored in. Traps (R0013) if n < 0, and (R0004) if the result does not fit."),
    SPLIT(Group.TEXT, true, "split", "split(s, sep) -> list[str[K]; M]",
        "The pieces of s between occurrences of sep (a non-empty str or a u8 byte), empty pieces included. "
            + "Its type is that of the variable it is stored in. Traps if a piece or the count does not fit; "
            + "for p in split(s, sep) goes through the pieces one at a time instead, each a str of the capacity of s, "
            + "and never traps on their size or number."),
    WORDS(Group.TEXT, true, "words", "words(s) -> list[str[K]; M]",
        "The pieces of s between runs of ASCII whitespace, never empty. Its type is that of the variable it is "
            + "stored in. Traps if a word or the count does not fit; for w in words(s) goes through the words "
            + "one at a time instead, and never traps on their size or number."),
    TRY_SPLIT(Group.TEXT, false, "try_split", "try_split(mut parts, s, sep) -> bool",
        "split(s, sep) into the list parts, replacing what it held: true if every piece fits, otherwise false with parts "
            + "left empty, never a trap. For text that may not fit, such as input: var parts: list[str[16]; 4] = []; "
            + "let ok: bool = try_split(mut parts, line, ',');"),
    TRY_WORDS(Group.TEXT, false, "try_words", "try_words(mut parts, s) -> bool",
        "words(s) into the list parts, replacing what it held: true if every word fits, otherwise false with parts left "
            + "empty, never a trap."),
    SPLIT_CSV(Group.TEXT, true, "split_csv", "split_csv(s, sep = ',') -> list[str[K]; M]",
        "The fields of the CSV record s, between the u8 byte sep, as RFC 4180 writes them: a field in double quotes may "
            + "hold sep, and two double quotes inside it stand for one. For the text a,\"b,c\",\"x \"\"y\"\"\" the fields are "
            + "a, then b,c, then x \"y\". Spaces are kept; a double quote inside a field without quotes is an ordinary byte, "
            + "and one \\r at the end of s is left out, so lines of a file with CRLF line ends need nothing more. Its type is "
            + "that of the variable it is stored in. Traps (R0013) if a quoted field has no closing quote or text follows it "
            + "before sep, and (R0004) if a field or the count does not fit; try_split_csv returns false instead."),
    TRY_SPLIT_CSV(Group.TEXT, false, "try_split_csv", "try_split_csv(mut fields, s, sep = ',') -> bool",
        "split_csv(s, sep) into the list fields, replacing what it held: true if s is a well-formed record and every field "
            + "fits, otherwise false with fields left empty, never a trap. For input: var fields: list[str[32]; 8] = []; "
            + "let ok: bool = try_split_csv(mut fields, line);"),
    JOIN(Group.TEXT, true, "join", "join(parts, sep) -> str[N]",
        "The strs of an array or list with sep (a str or u8 byte) between them. Its type is that of the variable "
            + "it is stored in. Traps if the result does not fit."),
    REPLACE(Group.TEXT, true, "replace", "replace(s, from, to) -> str[N]",
        "s with every occurrence of from (a non-empty str or a u8 byte) replaced by to, left to right. Its type is "
            + "that of the variable it is stored in. Traps if the result does not fit."),
    CONCAT(Group.TEXT, true, "concat", "concat(values...) -> str[N]",
        "The text of each value as print writes it, one after another: concat(\"n = \", 42) is \"n = 42\". An f-string is "
            + "a call of it: f\"n = {n}\" is concat(\"n = \", n). " + Builtin.TEXT_USE),
    FIXED(Group.TEXT, true, "fixed", "fixed(x, decimals) -> str[N]",
        "The text of the f32/f64 x with exactly `decimals` digits after the point, 0 to 20 (traps (R0013) otherwise), "
            + "rounded half to even on its exact value as print rounds: fixed(3.14159, 2) is \"3.14\", fixed(2.5, 0) is "
            + "\"2\", fixed(0.125, 2) is \"0.12\". " + Builtin.TEXT_USE),
    PAD_LEFT(Group.TEXT, true, "pad_left", "pad_left(value, width, fill) -> str[N]",
        "The text of a number, bool, str or fixed(...) as print writes it, with the u8 byte fill added in front until it "
            + "is width bytes long: pad_left(7, 3, '0') is \"007\", pad_left(\"ab\", 4, ' ') is \"  ab\". Zeros padding a "
            + "negative number, fixed(...), to_base(...), format_decimal(...) or group_digits(...) go after its sign: "
            + "pad_left(-42, 6, '0') is \"-00042\". Longer "
            + "text is kept whole; a width above 1048576 traps (R0013). " + Builtin.TEXT_USE),
    PAD_RIGHT(Group.TEXT, true, "pad_right", "pad_right(value, width, fill) -> str[N]",
        "As pad_left, with the fill added after the text: pad_right(\"ab\", 4, '.') is \"ab..\". " + Builtin.TEXT_USE),
    PAD_CENTER(Group.TEXT, true, "pad_center", "pad_center(value, width, fill) -> str[N]",
        "As pad_left, with the fill split around the text, the odd one after it: pad_center(\"ab\", 5, '*') is "
            + "\"*ab**\". " + Builtin.TEXT_USE),
    EQ_IGNORE_CASE(Group.TEXT, true, "eq_ignore_case", "eq_ignore_case(a, b) -> bool",
        "Whether two strs are the same text but for case, character by character with Unicode's case mappings "
            + "(to_lower(to_upper(c)) of each the same): eq_ignore_case(\"Straße\", \"STRAßE\") is true. Bytes that "
            + "are not UTF-8 equal only themselves."),
    CAPITALIZE(Group.TEXT, true, "capitalize", "capitalize(s) -> str[N]",
        "s with its first character made uppercase and the rest lowercase, as to_upper and to_lower change a str, "
            + "of the type of s: capitalize(\"hELLO\") is \"Hello\", capitalize(\"éCOLE\") is \"École\"."),
    COUNT(Group.TEXT, true, "count", "count(xs, x) -> i64",
        "How often x occurs: in a str, the non-overlapping occurrences of a str or u8 byte, left to right "
            + "(traps (R0013) if the str is empty); in an array or list, the elements equal to x."),
    IS_INT(Group.TEXT, true, "is_int", "is_int(s) -> bool",
        "Whether a str is a decimal integer that fits in i64: an optional + or -, then digits. Then i64(s) converts it."),
    IS_FLOAT(Group.TEXT, true, "is_float", "is_float(s) -> bool",
        "Whether a str is a decimal number that f64(s) converts exactly to the nearest f64: an optional + or -, then "
            + "digits with at most one . among them (12, -0.5, 3.), and at most 2^53 once the zeros at either end are "
            + "left out (15 significant digits always are), between 1e-22 and about 1e37 in size, or 0. An exponent may follow: "
            + "1e5, 2.5E-3."),

    PARSE_I64(Group.TEXT, true, "parse_i64", "parse_i64(s, base = 10) -> Option<i64>",
        "The str as an i64, Option.Some(n), when is_int(s) holds (an optional + or -, then digits, within the i64 range); "
            + "otherwise Option.None. Strict: no spaces, so trim(s) first. Never traps, unlike i64(s). With a base, 2 to 36 "
            + "(traps (R0013) otherwise), the digits are 0-9 then a-z or A-Z, without a prefix: parse_i64(\"ff\", 16) is "
            + "Option.Some(255), parse_i64(\"-101\", 2) is Option.Some(-5)."),
    TO_BASE(Group.TEXT, true, "to_base", "to_base(n, base) -> str[N]",
        "The text of the integer n in the base 2 to 36 (traps (R0013) otherwise), with the digits 0-9 then a-z, no "
            + "prefix and a - before a negative n: to_base(255, 16) is \"ff\", to_base(5, 2) is \"101\", to_base(-255, 16) "
            + "is \"-ff\". pad_left(to_base(n, 16), 2, '0') gives two hex digits. " + Builtin.TEXT_USE),
    PARSE_F64(Group.TEXT, true, "parse_f64", "parse_f64(s) -> Option<f64>",
        "The str as an f64, Option.Some(x), when is_float(s) holds (19.99, -0.5, 3, .25, 2.5e3); otherwise Option.None. "
            + "Strict: no spaces, so trim(s) first. Never traps, unlike f64(s)."),
    PARSE_DECIMAL(Group.TEXT, true, "parse_decimal", "parse_decimal(s, places) -> Option<i64>",
        "The decimal number in the str s as a whole number of units of 1/10^places, exactly, with no float on the way: "
            + "parse_decimal(\"19.99\", 2) is Option.Some(1999), parse_decimal(\"-0.5\", 2) is Option.Some(-50), "
            + "parse_decimal(\"7\", 2) is Option.Some(700). Option.None for any other text (digits, with at most one . "
            + "and a + or - in front: no spaces, so trim(s) first, and no separators), for more decimals than places "
            + "unless the extra ones are 0, and for a value that does not fit an i64. Traps (R0013) unless places is 0 to 18."),
    FORMAT_DECIMAL(Group.TEXT, true, "format_decimal", "format_decimal(n, places) -> str[N]",
        "The integer n, a number of units of 1/10^places, as decimal text with exactly places decimals, as "
            + "parse_decimal reads it: format_decimal(1999, 2) is \"19.99\", format_decimal(-5, 2) is \"-0.05\", "
            + "format_decimal(42, 0) is \"42\". Traps (R0013) unless places is 0 to 18. " + Builtin.TEXT_USE),

    DAYS_FROM_DATE(Group.DATES, true, "days_from_date", "days_from_date(year, month, day) -> i64",
        "The number of days from 1970-01-01 to the date, in the Gregorian calendar (negative before 1970), for three "
            + "i64: days_from_date(1970, 1, 2) is 1. Subtract two of them for the days between dates, add to one to move "
            + "it. Traps (R0013) unless the date exists and the year is 1 to 9999."),
    DATE_FROM_DAYS(Group.DATES, true, "date_from_days", "date_from_days(days) -> (i64, i64, i64)",
        "The date (year, month, day) that many days after 1970-01-01, as days_from_date counts them: "
            + "date_from_days(31) is (1970, 2, 1). Traps (R0013) outside the years 1 to 9999 (-719162 to 2932896)."),
    WEEKDAY(Group.DATES, true, "weekday", "weekday(days) -> i64",
        "The day of the week of the date that many days after 1970-01-01, as ISO 8601 numbers them: 1 for Monday to 7 "
            + "for Sunday. weekday(0) is 4, a Thursday."),
    IS_LEAP_YEAR(Group.DATES, true, "is_leap_year", "is_leap_year(y) -> bool",
        "Whether the year y (an i64) of the Gregorian calendar has a February 29: divisible by 4, and by 400 if by 100."),
    DAYS_IN_MONTH(Group.DATES, true, "days_in_month", "days_in_month(y, m) -> i64",
        "The number of days, 28 to 31, of the month m (1 to 12) of the year y. Traps (R0013) unless 1 <= m <= 12."),
    ADD_MONTHS(Group.DATES, true, "add_months", "add_months(days, n) -> i64",
        "The date n months after (before, for a negative n) the date days, as days since 1970-01-01, the day of the "
            + "month kept, or made the last day of a shorter month: add_months of 2026-01-31 and 1 is 2026-02-28. "
            + "Traps (R0013) unless both dates are in the years 1 to 9999."),
    FORMAT_DATE(Group.DATES, true, "format_date", "format_date(days) -> str[10]",
        "The date days (since 1970-01-01) as YYYY-MM-DD, as parse_date reads it: format_date(0) is \"1970-01-01\". "
            + "Traps (R0013) unless it is in the years 1 to 9999."),
    PARSE_DATETIME(Group.DATES, true, "parse_datetime", "parse_datetime(s) -> Option<i64>",
        "The seconds since 1970-01-01T00:00:00Z of an ISO 8601 date and time: YYYY-MM-DD, T or a space, HH:MM or "
            + "HH:MM:SS (with any fraction of a second, which is dropped), then Z, +HH:MM or -HH:MM, or nothing for UTC: "
            + "parse_datetime(\"2026-11-27T10:30:00+01:00\"). Option.None for any other text, or a date or time that "
            + "does not exist."),
    FORMAT_DATETIME(Group.DATES, true, "format_datetime", "format_datetime(seconds) -> str[20]",
        "The instant seconds (since 1970-01-01T00:00:00Z) as YYYY-MM-DDTHH:MM:SSZ, in UTC: format_datetime(0) is "
            + "\"1970-01-01T00:00:00Z\". format_datetime(seconds, zone) -> str[28] writes it on the wall clock of the "
            + "IANA time zone zone, with its offset, as parse_datetime reads it: format_datetime(0, \"Europe/Warsaw\") is "
            + "\"1970-01-01T01:00:00+01:00\" (Z when the offset is 0, and +HH:MM:SS for the offsets of seconds some "
            + "zones had before 1900). Traps (R0013) unless it is in the years 1 to 9999, or if there is no zone of that "
            + "name."),
    UTC_OFFSET(Group.DATES, true, "utc_offset", "utc_offset(seconds, zone) -> Option<i64>",
        "The offset from UTC, in seconds east of it, of the IANA time zone named zone (\"Europe/Warsaw\", "
            + "\"America/New_York\", \"UTC\") at the instant seconds (since 1970-01-01T00:00:00Z), daylight saving time "
            + "included: utc_offset(parse_datetime(\"2026-07-01T12:00:00Z\")?, \"Europe/Warsaw\") is Option.Some(7200). "
            + "Add it to seconds for the time on the zone's clock. Option.None if there is no zone of that name; a name "
            + "written out that is not one is an error. The zones are those of tzdata 2026f, built in, so that every run "
            + "gives the same answer. Traps (R0013) unless seconds is in the years 1 to 9999."),
    FROM_LOCAL(Group.DATES, true, "from_local", "from_local(local, zone) -> Option<i64>",
        "The instant (seconds since 1970-01-01T00:00:00Z) at which the clock of the IANA time zone named zone reads "
            + "local, the seconds since 1970-01-01T00:00 on that clock, such as parse_datetime gives for a time written "
            + "without an offset: from_local(parse_datetime(\"2026-07-01T09:00\")?, \"America/New_York\") is the instant "
            + "of 9:00 in New York. When the clock is set back and reads local twice, the first; when it is set forward "
            + "past local, local on the clock before the change, so 02:30 on a night that skips from 02:00 to 03:00 is "
            + "03:30. Option.None if there is no zone of that name. Traps (R0013) unless local is in the years 1 to 9999."),
    PARSE_DATE(Group.DATES, true, "parse_date", "parse_date(s) -> Option<i64>",
        "The date written YYYY-MM-DD in the str s, as days_from_date counts it: parse_date(\"1970-01-31\") is "
            + "Option.Some(30). Option.None for any other text, or a date that does not exist (2026-02-30). Strict: "
            + "exactly ten bytes, so trim(s) first."),
    PARSE_TIME(Group.DATES, true, "parse_time", "parse_time(s) -> Option<i64>",
        "The seconds since midnight of a time of day written HH:MM or HH:MM:SS, on the 24-hour clock with two digits "
            + "each: parse_time(\"09:30\") is Option.Some(34200). Option.None for any other text, or a time that does not "
            + "exist (24:00, 12:60). Strict: trim(s) first."),
    DAY_OF_YEAR(Group.DATES, true, "day_of_year", "day_of_year(days) -> i64",
        "The day of the year of the date days (since 1970-01-01): 1 for January 1, to 365 or 366. Traps (R0013) unless "
            + "it is in the years 1 to 9999."),
    ISO_WEEK(Group.DATES, true, "iso_week", "iso_week(days) -> (i64, i64)",
        "The ISO 8601 week of the date days (since 1970-01-01), as (year, week): weeks run Monday to Sunday, and week 1 "
            + "is the one with the year's first Thursday, so the year can differ from the date's: iso_week(days_from_date"
            + "(2027, 1, 1)) is (2026, 53). Traps (R0013) unless it is in the years 1 to 9999."),
    PARSE_DURATION(Group.DATES, true, "parse_duration", "parse_duration(s) -> Option<i64>",
        "The number of seconds of a duration written as whole numbers with units w, d, h, m and s, each at most once, "
            + "largest first, with or without one space between them (90s, 1h30m, 2d 4h), or in ISO 8601 as "
            + "P[nW][nD][T[nH][nM][nS]] (PT1H30M, P2DT4H): parse_duration(\"1h30m\") is Option.Some(5400). A - in front "
            + "makes it negative, as format_duration writes one. Option.None for any other text, for months and years "
            + "(which have no fixed length), and for a value that does not fit an i64. Strict: trim(s) first."),
    FORMAT_DURATION(Group.DATES, true, "format_duration", "format_duration(seconds) -> str[N]",
        "The i64 seconds as a duration in days, hours, minutes and seconds, the units that are not 0, largest first, "
            + "as parse_duration reads it: format_duration(5400) is \"1h30m\", format_duration(90061) is \"1d1h1m1s\", "
            + "format_duration(0) is \"0s\", format_duration(-90) is \"-1m30s\". " + Builtin.TEXT_USE),
    FORMAT_TIME(Group.DATES, true, "format_time", "format_time(seconds) -> str[8]",
        "The time of day seconds after midnight as HH:MM:SS, on the 24-hour clock, as parse_time reads it: "
            + "format_time(34200) is \"09:30:00\". Traps (R0013) unless 0 <= seconds < 86400."),

    HASH(Group.TEXT, true, "hash", "hash(s) -> u64",
        "The 64-bit FNV-1a hash of the bytes of a str, or of an array or list of u8: the same number on every run and "
            + "machine. hash(\"\") is 14695981039346656037. Not for secrets: it is easy to find two inputs with the same hash."),
    IS_UTF8(Group.TEXT, true, "is_utf8", "is_utf8(s) -> bool",
        "Whether the bytes of a str are well-formed UTF-8: no overlong forms, surrogates, code points past U+10FFFF or "
            + "cut-off sequences."),
    CHAR_COUNT(Group.TEXT, true, "char_count", "char_count(s) -> i64",
        "The number of Unicode code points in a str (len(s) counts bytes). Each byte that does not start a well-formed "
            + "UTF-8 sequence counts as one."),
    CHARS(Group.TEXT, true, "chars", "chars(s) -> list[u32; N]",
        "The Unicode code points of a str, decoding UTF-8; a byte that does not start a well-formed sequence gives "
            + "U+FFFD (65533). Its type is that of the variable it is stored in; traps (R0004) if they do not fit. "
            + "for c in chars(s) goes through them one at a time instead, each a u32, and never traps."),
    PUSH_CHAR(Group.TEXT, false, "push_char", "push_char(mut s, c)",
        "Appends the UTF-8 encoding (1 to 4 bytes) of the code point c, an integer, to a str. Traps (R0013) unless c is "
            + "0 to 0x10FFFF and not a surrogate, and (R0004) if it does not fit."),
    SLICE_CHARS(Group.TEXT, true, "slice_chars", "slice_chars(s, from, to) -> str[N]",
        "The code points from..to (half-open, counted as char_count counts them) of a str, as a str of the same capacity. "
            + "Traps (R0003) unless 0 <= from <= to <= char_count(s)."),
    TRUNCATE(Group.TEXT, true, "truncate", "truncate(s, max, suffix = \"\") -> str[N]",
        "s cut to at most max bytes without splitting a UTF-8 character, as a str of the capacity of s; when it is cut, "
            + "suffix (a str) ends it, within the max bytes: truncate(\"hello world\", 8, \"...\") is \"hello...\", "
            + "truncate(\"h\u00e9llo\", 2) is \"h\". s itself when it fits. To fit outside text into a smaller str, "
            + "narrow it after: str[64](truncate(page, 64)) never traps. Traps (R0013) if max is less than len(suffix)."),
    COLLAPSE_SPACE(Group.TEXT, true, "collapse_space", "collapse_space(s) -> str[N]",
        "s without the ASCII whitespace at its start and end, and with each run of it inside replaced by one space: "
            + "collapse_space(\"  a \\n\\t b \") is \"a b\". A str of the capacity of s."),
    SHA1(Group.TEXT, true, "sha1", "sha1(data) -> str[40]",
        "The SHA-1 digest (FIPS 180-4) of the bytes of a str, or of an array or list of u8, as 40 lowercase hexadecimal "
            + "digits: sha1(\"abc\") is \"a9993e364706816aba3e25717850c26c9cd0d89d\". For formats that name it, such as "
            + "older webhook signatures and Git; it is broken for new security uses, where sha256 serves."),
    SHA512(Group.TEXT, true, "sha512", "sha512(data) -> str[128]",
        "The SHA-512 digest (FIPS 180-4) of the bytes of a str, or of an array or list of u8, as 128 lowercase "
            + "hexadecimal digits."),
    BASE32_ENCODE(Group.TEXT, true, "base32_encode", "base32_encode(data) -> str[N]",
        "The Base32 text (RFC 4648: A-Z and 2-7, padded with = to a multiple of 8) of the bytes of a str, or of an array "
            + "or list of u8: base32_encode(\"hi\") is \"NBUQ====\". " + Builtin.TEXT_USE),
    BASE32_DECODE(Group.TEXT, true, "base32_decode", "base32_decode(s) -> Option<str[N]>",
        "The bytes that the Base32 text s (RFC 4648: A-Z and 2-7, either case, with or without its = padding) encodes, "
            + "as Option.Some of a str of the capacity of s, or Option.None if s is not such text (no spaces). The secrets "
            + "of authenticator apps are written this way."),
    IS_IP(Group.TEXT, true, "is_ip", "is_ip(s) -> bool",
        "Whether the str s is an IP address in its usual form: IPv4 as four decimal numbers 0 to 255 joined by dots, "
            + "with no 0 in front of another digit (192.168.0.1), or IPv6 as RFC 4291 writes it (2001:db8::1, "
            + "::ffff:10.0.0.1), with or without the [ ] that url_host keeps, and without a zone (%eth0). False for "
            + "the other forms some programs read as an address, such as 127.1, 0x7f.0.0.1, 2130706433 and 010.0.0.1: "
            + "check a host with is_public_ip, which is false for them too."),
    IS_PUBLIC_IP(Group.TEXT, true, "is_public_ip", "is_public_ip(s) -> bool",
        "Whether the str s is an IP address (see is_ip) that is reachable on the public internet: false for any other "
            + "text, and for the addresses of this machine and private networks, so that a tool that fetches a URL it was "
            + "given can refuse one aimed inside: requires is_public_ip(unwrap_or(url_host(url), \"\")). For IPv4, "
            + "false in 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, 192.0.0.0/24, "
            + "192.0.2.0/24, 192.88.99.0/24, 192.168.0.0/16, 198.18.0.0/15, 198.51.100.0/24, 203.0.113.0/24 and from "
            + "224.0.0.0 on; for IPv6, true only in 2000::/3 outside 2001::/23, 2001:db8::/32, 2002::/16 and 3fff::/20, "
            + "or for an IPv4 address in ::ffff:0:0/96 or 64:ff9b::/96 that is public. A host name is not an address: "
            + "the host fn that fetches must check the address it connects to."),
    CIDR_CONTAINS(Group.TEXT, true, "cidr_contains", "cidr_contains(cidr, ip) -> bool",
        "Whether the IP address ip (see is_ip; false for other text) is in the network cidr, an address and a prefix "
            + "length: cidr_contains(\"10.0.0.0/8\", \"10.1.2.3\") is true, cidr_contains(\"fd00::/8\", \"fd12::1\") "
            + "is true. The bits of the address past the prefix are ignored. An IPv4 address a.b.c.d and its IPv6 "
            + "form ::ffff:a.b.c.d are the same address, in either argument. Traps (R0013) unless cidr is an IPv4 address with /0 to /32 or an "
            + "IPv6 address with /0 to /128, written as is_ip takes them (no [ ])."),
    IS_UUID(Group.TEXT, true, "is_uuid", "is_uuid(s) -> bool",
        "Whether the str s is a UUID as RFC 9562 writes it: 36 bytes, hexadecimal digits of either case in groups of "
            + "8, 4, 4, 4 and 12 joined by -: is_uuid(\"123e4567-e89b-12d3-a456-426614174000\") is true. Any version."),
    UUID_V5(Group.TEXT, true, "uuid_v5", "uuid_v5(namespace, name) -> str[36]",
        "The UUID of version 5 (RFC 9562) of name, a str or an array or list of u8, in the namespace given as a UUID "
            + "(see is_uuid): the same name in the same namespace gives the same UUID on every run, so it names a thing "
            + "without a random number. In lowercase: uuid_v5(\"6ba7b810-9dad-11d1-80b4-00c04fd430c8\", \"python.org\") "
            + "is \"886313e1-3b8a-5372-9b90-0c9aee199e5d\" (that namespace is the one of DNS names). Traps (R0013) "
            + "unless namespace is a UUID."),
    GLOB_MATCH(Group.TEXT, true, "glob_match", "glob_match(s, pattern) -> bool",
        "Whether the glob pattern matches all of the str s, a path or a name: ? is one byte other than /, * any run "
            + "of bytes without a /, ** any run of bytes with or without /, **/ any number of whole directories, none "
            + "too; [abc], [a-z] and [!...] (or [^...]) one byte of a class, never a /; \\ before a byte that byte. "
            + "glob_match(\"src/a/b.al\", \"src/**/*.al\") and glob_match(\"src/b.al\", \"src/**/*.al\") are true, "
            + "glob_match(\"a/b.al\", \"*.al\") is false. Runs in time linear in the length of s. Traps (R0013) if the "
            + "pattern is not valid (a [ without its ], a \\ at the end, a range such as z-a) or longer than 256 bytes."),
    EDIT_DISTANCE(Group.TEXT, true, "edit_distance", "edit_distance(a, b) -> i64",
        "The Levenshtein distance between the strs a and b: the fewest bytes to insert, delete or replace to turn one "
            + "into the other. edit_distance(\"kitten\", \"sitting\") is 3. For a name that is nearly right: find "
            + "the known one at the smallest distance, and accept it if that is 1 or 2. Takes len(a) * len(b) steps."),
    JSON_LEN(Group.TEXT, true, "json_len", "json_len(s, pointer) -> Option<i64>",
        "The number of elements of the array, or of members of the object, at pointer in the JSON text s, pointer and "
            + "s read as json_get reads them: json_len(\"{\\\"a\\\": [1, 2, 3]}\", \"/a\") is Option.Some(3). With "
            + "json_get and a pointer made by append, \"/a/\" then i, it goes through an array. Option.None where json_get is, and for a value that "
            + "is neither an array nor an object."),
    JSON_KEYS(Group.TEXT, true, "json_keys", "json_keys(s, pointer) -> Option<list[str[K]; M]>",
        "The keys of the object at pointer in the JSON text s (as json_get reads them), unescaped, in the order they are "
            + "written, as Option.Some of the list type of the Option it is stored in: let ks: Option<list[str[32]; 16]> "
            + "= json_keys(body, \"\");. Option.None where json_get is, for a value that is not an object, and when a key "
            + "or their number does not fit the list: never a trap."),
    QUERY_SET(Group.TEXT, true, "query_set", "query_set(url, key, value) -> str[N]",
        "The URL url (see url_scheme) with key=value in its query, both written as url_encode writes them: the first "
            + "pair whose key, read as query_get reads it, is key takes its place, and any later ones are left out; "
            + "without one it is added at the end of the query, before the #fragment: query_set(\"https://a.com/s?q=x\", "
            + "\"page\", \"2\") is \"https://a.com/s?q=x&page=2\". For building a request from the caller's values, "
            + "which can then add no pairs of their own. Traps (R0013) if url is not a URL. " + Builtin.TEXT_USE),
    URL_JOIN(Group.TEXT, true, "url_join", "url_join(base, ref) -> Option<str[N]>",
        "The URL that the reference ref, such as the href of a link, names on the page at the URL base, resolved as "
            + "RFC 3986 section 5 resolves it, with its . and .. segments taken out: url_join(\"https://a.com/x/y\", "
            + "\"../z?q=1\") is Option.Some(\"https://a.com/z?q=1\"), url_join(base, \"//b.com/\") keeps the scheme of base. "
            + "A str of the capacity of base and ref together and one more (for the / that url_join(\"https://a.com\", \"b\") "
            + "adds). Option.None if base is not a URL (see url_scheme), or if "
            + "the result is not one: so a ref with another kind of scheme, such as javascript: or mailto:, gives "
            + "Option.None, and the host to check is url_host of the result."),

    // ---- collections
    SORT(Group.COLLECTIONS, false, "sort", "sort(mut xs)",
        "Sorts a list, array or str in place, ascending. Every type is ordered: numbers by value (-0.0 before 0.0, "
            + "NaN last), false before true, strs and lists element by element (a prefix first), structs field by field, "
            + "enums by variant, then payload."),
    REVERSE(Group.COLLECTIONS, false, "reverse", "reverse(mut xs)", "Reverses a list, array or str in place."),
    DEDUP(Group.COLLECTIONS, false, "dedup", "dedup(mut xs)",
        "Removes each element of a list (byte of a str) equal to the one before it, keeping the first of each run. "
            + "After sort(mut xs), every value is left once."),
    SORT_BY(Group.COLLECTIONS, false, "sort_by", "sort_by(mut xs, before)",
        "Sorts a list or array in place into the order that before, a function fn(T, T) -> bool passed by name or as a closure, gives: "
            + "before(a, b) is true when a must come before b. Stable: elements neither comes before keep their order, so "
            + "sorting by one key and then by another sorts by both. A binary insertion sort: about n log2(n) calls of before."),
    SORT_BY_KEY(Group.COLLECTIONS, false, "sort_by_key", "sort_by_key(mut xs, key)",
        "Sorts a list or array in place by key(x), a function fn(T) -> K passed by name or as a closure, in the order sort gives the keys: "
            + "sort_by_key(mut people, age). Stable, as sort_by is: elements with equal keys keep their order."),
    HEAP_PUSH(Group.COLLECTIONS, false, "heap_push", "heap_push(mut heap, x)",
        "Adds x to a list kept as a binary heap, a priority queue whose smallest element (in the order of sort) is "
            + "always heap[0]; heap_push(mut heap, x, before) orders by before, a function fn(T, T) -> bool passed by "
            + "name, as sort_by does. About log2(len) comparisons. Traps (R0004) if the list is full."),
    HEAP_POP(Group.COLLECTIONS, false, "heap_pop", "heap_pop(mut heap) -> T",
        "Removes and returns the smallest element of a list kept as a heap by heap_push (pass the same before, if it was "
            + "given one): the next in priority order. Traps (R0012) if it is empty."),
    SHUFFLE(Group.COLLECTIONS, false, "shuffle", "shuffle(mut xs, mut rng)",
        "Puts the elements of a list or array (bytes of a str) in a pseudo-random order, every order equally likely, "
            + "with the generator of random_u64 (Fisher-Yates, from the last element down): the same order for the same "
            + "seed on every run and backend."),
    NEXT_PERMUTATION(Group.COLLECTIONS, false, "next_permutation", "next_permutation(mut xs) -> bool",
        "Rearranges a list, array or str into the next permutation in the order of sort, element by element, and "
            + "returns true; from the last one (descending) it goes back to the first (ascending) and returns false. "
            + "Sort first; then var more: bool = true; while more limit N { ...; more = next_permutation(mut xs); } visits "
            + "each distinct order once."),
    NEXT_COMBINATION(Group.COLLECTIONS, false, "next_combination", "next_combination(mut idx, n) -> bool",
        "Advances idx, a list or array of k increasing i64 positions from 0 to n - 1, to the next k of n in "
            + "lexicographic order, and returns true; from the last one it goes back to the first, [0, 1, ..., k - 1], "
            + "and returns false. Traps (R0013) unless 0 <= k <= n."),
    WINDOWS(Group.COLLECTIONS, true, "windows", "windows(xs, k)",
        "In a for loop, each run of k elements of an array, list or str that follow one another, first to last: for w "
            + "in windows([1, 2, 3], 2) { } gives [1, 2] and [2, 3]; none if k > len(xs). Each is a list (a str for a str) "
            + "of the capacity of xs, and no list of them is built. Traps (R0013) unless k >= 1."),
    CHUNKS(Group.COLLECTIONS, true, "chunks", "chunks(xs, k)",
        "In a for loop, the elements of an array, list or str in pieces of k, first to last, the last one shorter if "
            + "they do not divide evenly: for c in chunks([1, 2, 3], 2) { } gives [1, 2] and [3]. Each is a list (a str "
            + "for a str) of the capacity of xs, and no list of them is built. Traps (R0013) unless k >= 1."),
    UNIQUE(Group.COLLECTIONS, false, "unique", "unique(mut xs)",
        "Removes from a list (a str) every element (byte) that is == to one before it, wherever it is, keeping the first "
            + "of each and their order: [3, 1, 3, 2, 1] becomes [3, 1, 2]. Unlike dedup, it needs no sort. About n * k "
            + "comparisons, for k values kept."),
    FREQUENCIES(Group.COLLECTIONS, true, "frequencies", "frequencies(xs) -> map[T, i64; N]",
        "How many times each element of an array or list (byte of a str) occurs, as a map from the element to its "
            + "count, in key order: let c: map[str[16], i64; 32] = frequencies(words);. Its type is that of the variable it is "
            + "stored in; traps (R0004) if there are more distinct elements than the map holds."),
    PREFIX_SUMS(Group.COLLECTIONS, true, "prefix_sums", "prefix_sums(xs) -> T",
        "The running totals of an array or list of numbers, of its type: element i is xs[0] + ... + xs[i], added as "
            + "+ adds them: prefix_sums([1, 2, 3]) is [1, 3, 6]. An integer total that does not fit traps (R0001)."),
    FIRST(Group.COLLECTIONS, true, "first", "first(xs) -> Option<T>",
        "Option.Some of the first element of an array or list (byte of a str), or Option.None if it is empty."),
    LAST(Group.COLLECTIONS, true, "last", "last(xs) -> Option<T>",
        "Option.Some of the last element of an array or list (byte of a str), or Option.None if it is empty."),
    ANY(Group.COLLECTIONS, false, "any", "any(xs, f) -> bool",
        "Whether f(x) is true for some element x of an array or list, f being a function fn(T) -> bool passed by name or as a closure: "
            + "any(xs, is_even). Calls f from the first element on, and stops at the first true; false if xs is empty."),
    ALL(Group.COLLECTIONS, false, "all", "all(xs, f) -> bool",
        "Whether f(x) is true for every element x of an array or list (as for any); stops at the first false; true if "
            + "xs is empty."),
    COUNT_IF(Group.COLLECTIONS, false, "count_if", "count_if(xs, f) -> i64",
        "How many elements x of an array or list have f(x) true, f being a function fn(T) -> bool passed by name or as a closure."),
    FIND_INDEX(Group.COLLECTIONS, false, "find_index", "find_index(xs, f) -> i64",
        "The position of the first element x of an array or list with f(x) true (as for any), or -1 if there is none."),
    RETAIN(Group.COLLECTIONS, false, "retain", "retain(mut xs, keep)",
        "Keeps the elements x of a list for which keep(x) is true, in their order, and removes the rest; keep is a "
            + "function fn(T) -> bool passed by name or as a closure, called once per element, first to last."),
    MIN_BY(Group.COLLECTIONS, false, "min_by", "min_by(xs, before) -> T",
        "The first element of an array or list that no other comes before, in the order that before, a function "
            + "fn(T, T) -> bool passed by name or as a closure, gives (as for sort_by): the smallest by any key. Traps (R0013) if xs is empty."),
    MAX_BY(Group.COLLECTIONS, false, "max_by", "max_by(xs, before) -> T",
        "The first element of an array or list that comes before no other, in the order of before (as for min_by): the "
            + "largest by any key. Traps (R0013) if xs is empty."),
    SWAP(Group.COLLECTIONS, false, "swap", "swap(mut xs, i, j)",
        "Exchanges the elements at positions i and j of a list or array (bytes of a str); traps (R0003) unless both are "
            + "below len(xs). swap(mut a, mut b) exchanges two variables (or fields, or elements of different variables) "
            + "of the same type."),
    POP_FRONT(Group.COLLECTIONS, false, "pop_front", "pop_front(mut xs) -> T",
        "Removes and returns the first element of a list (first byte of a str), shifting the rest down: a queue with "
            + "push(mut q, x) at the back; of a deque, without shifting anything. Traps (R0012) if it is empty."),
    PUSH_FRONT(Group.COLLECTIONS, false, "push_front", "push_front(mut q, value)",
        "Adds one element at the front of a deque, before the others, which move nowhere. Traps (R0004) if it is full."),
    UNION(Group.COLLECTIONS, true, "union", "union(a, b) -> set[T; N]",
        "The values in either of two sets of the same element type, as a set of the type of a. Traps (R0004) if they do "
            + "not fit in its capacity."),
    INTERSECTION(Group.COLLECTIONS, true, "intersection", "intersection(a, b) -> set[T; N]",
        "The values in both of two sets of the same element type, as a set of the type of a."),
    DIFFERENCE(Group.COLLECTIONS, true, "difference", "difference(a, b) -> set[T; N]",
        "The values of the set a that are not in the set b (of the same element type), as a set of the type of a."),
    BINARY_SEARCH(Group.COLLECTIONS, true, "binary_search", "binary_search(xs, x) -> i64",
        "In an array or list sorted as sort sorts it, the position of the first element e with compare(e, x) == 0, or -1 if "
            + "there is none. "
            + "Looks at about log2(len(xs)) elements; on a list that is not sorted, it may miss an equal element, but never traps and gives the same answer on every run."),
    INSERT(Group.COLLECTIONS, false, "insert", "insert(mut xs, i, value)",
        "Inserts an element into a list (a u8 byte into a str) at position i, shifting the rest up. "
            + "Traps unless 0 <= i <= len(xs), or if full. insert(mut m, key, value) sets key to value in a map, and "
            + "insert(mut s, x) adds x to a set; both trap (R0004) when a new key does not fit."),
    REMOVE(Group.COLLECTIONS, false, "remove", "remove(mut xs, i) -> T",
        "Removes and returns the element at position i of a list (a byte of a str), shifting the rest down. "
            + "Traps unless 0 <= i < len(xs). On a map or set, remove(mut m, key) removes the key and returns whether "
            + "it was there."),
    COMPARE(Group.COLLECTIONS, true, "compare", "compare(a, b) -> i64",
        "-1, 0 or 1 as a comes before b, is equal to it, or comes after it in the order of sort: two values of the same "
            + "type, any type. For a type parameter, compare(a, b) < 0 is a < b."),
    KEYS(Group.COLLECTIONS, true, "keys", "keys(m) -> list[K; N]",
        "The keys of the map m, in order, as a list of the map's capacity: keys(m) of a map[str[8], i64; 16] is a "
            + "list[str[8]; 16]."),
    VALUES(Group.COLLECTIONS, true, "values", "values(m) -> list[V; N]",
        "The values of the map m, in the order of their keys, as a list of the map's capacity."),
    VARIANTS(Group.COLLECTIONS, true, "variants", "variants(E) -> [E; K]",
        "Every variant of the enum named E, in the order they are declared, as an array: for c in variants(Color) { }. "
            + "The enum's variants carry no values, and it has no type parameters."),
    GET_OR(Group.COLLECTIONS, true, "get_or", "get_or(m, key, default) -> V",
        "The value of key in the map m, or default when m has no such key; m[key] traps (R0003) instead."),
    GET(Group.COLLECTIONS, true, "get", "get(m, key) -> Option<V>",
        "Option.Some(the value of key) in the map m, or Option.None when m has no such key: tells a missing key from "
            + "a stored default, which get_or cannot."),
    FIRST_KEY(Group.COLLECTIONS, true, "first_key", "first_key(m) -> Option<K>",
        "The smallest key of a map, or the smallest value of a set (its first in order), or Option.None if it is empty."),
    LAST_KEY(Group.COLLECTIONS, true, "last_key", "last_key(m) -> Option<K>",
        "The largest key of a map, or the largest value of a set (its last in order), or Option.None if it is empty."),
    FLOOR_KEY(Group.COLLECTIONS, true, "floor_key", "floor_key(m, key) -> Option<K>",
        "The largest key of a map (value of a set) that is <= key in the order of sort, or Option.None if there is none: "
            + "the entry at or before key."),
    CEIL_KEY(Group.COLLECTIONS, true, "ceil_key", "ceil_key(m, key) -> Option<K>",
        "The smallest key of a map (value of a set) that is >= key in the order of sort, or Option.None if there is none: "
            + "the entry at or after key."),
    IS_SUBSET(Group.COLLECTIONS, true, "is_subset", "is_subset(a, b) -> bool",
        "Whether every value of the set a is in the set b (two sets of one element type, of any capacities); true if a "
            + "is empty."),
    SYMMETRIC_DIFFERENCE(Group.COLLECTIONS, true, "symmetric_difference", "symmetric_difference(a, b) -> set[T; N]",
        "The values in exactly one of two sets of the same element type, as a set of the type of a. Traps (R0004) if it "
            + "does not fit in its capacity."),
    COMPLEMENT(Group.COLLECTIONS, true, "complement", "complement(s) -> set[E; N]",
        "Every variant of an enum that the set s does not hold, as a set of the type of s: complement(s) of a set[Perm] "
            + "holding Perm.Read is every other Perm. The enum's variants carry no values. Traps (R0004) if they do not "
            + "fit in the set's capacity."),
    TO_BITS(Group.COLLECTIONS, true, "to_bits", "to_bits(s) -> u64",
        "The set s of an enum as bit flags: bit i is 1 when s holds the variant declared i-th (from 0), so a set[Perm] "
            + "holding Perm.Read (the first) and Perm.Exec (the third) is 5. The enum's variants carry no values, and it "
            + "has at most 64. from_bits reads it back."),
    FROM_BITS(Group.COLLECTIONS, true, "from_bits", "from_bits(n) -> Option<set[E; N]>",
        "The set of an enum whose variants are the 1 bits of the u64 n, as to_bits writes it, the set's type being that "
            + "of the Option it is stored in: let p: Option<set[Perm]> = from_bits(5);. Option.None when a 1 bit stands "
            + "for no variant, or the variants do not fit in the set's capacity."),
    EXTEND(Group.COLLECTIONS, false, "extend", "extend(mut xs, ys)",
        "Appends every element of the array or list ys to the list xs, in order. Traps (R0004), changing nothing, if "
            + "they do not all fit. For text, append(mut s, t)."),
    FILL(Group.COLLECTIONS, false, "fill", "fill(mut xs, value)",
        "Sets every element of a list or array (every byte of a str) to value; the length stays the same."),
    ROTATE(Group.COLLECTIONS, false, "rotate", "rotate(mut xs, k)",
        "Moves the elements of a list, array or str k places toward the front, the first ones coming back at the end: "
            + "[1, 2, 3, 4] rotated by 1 is [2, 3, 4, 1]. k is any integer, taken as rem_euclid(k, len(xs)), so a "
            + "negative k rotates toward the back."),
    IS_SORTED(Group.COLLECTIONS, true, "is_sorted", "is_sorted(xs) -> bool",
        "Whether the array, list or str xs is in the order sort(mut xs) gives: no element comes after the next one."),
    MIN_INDEX(Group.COLLECTIONS, true, "min_index", "min_index(xs) -> i64",
        "The position of the first smallest element of a non-empty array or list of numbers, the element min(xs) "
            + "returns. Traps (R0013) if it is empty."),
    MAX_INDEX(Group.COLLECTIONS, true, "max_index", "max_index(xs) -> i64",
        "The position of the first largest element of a non-empty array or list of numbers, the element max(xs) "
            + "returns. Traps (R0013) if it is empty."),
    LOWER_BOUND(Group.COLLECTIONS, true, "lower_bound", "lower_bound(xs, x) -> i64",
        "In an array or list sorted as sort sorts it, the first position whose element is not before x (compare(e, x) "
            + ">= 0), or len(xs): where x would be inserted to keep it sorted, before any equal elements."),
    UPPER_BOUND(Group.COLLECTIONS, true, "upper_bound", "upper_bound(xs, x) -> i64",
        "In an array or list sorted as sort sorts it, the first position whose element comes after x (compare(e, x) "
            + "> 0), or len(xs): where x would be inserted after any equal elements. upper_bound - lower_bound counts them."),
    FOLD(Group.COLLECTIONS, false, "fold", "fold(xs, init, f) -> A",
        "Combines the elements of an array or list, first to last, into one value: acc starts as init, and each "
            + "element x makes it f(acc, x), with f a function fn(A, T) -> A passed by name or as a closure."),
    TRANSFORM(Group.COLLECTIONS, false, "transform", "transform(xs, f) -> list[U; N]",
        "f(x) of each element x of an array or list, in order, with f a function fn(T) -> U passed by name or as a closure: a "
            + "list[U; N] of the same length and capacity N as the list xs, or a [U; N] for an array."),
    ZIP(Group.COLLECTIONS, true, "zip", "zip(a, b) -> list[(A, B); N]",
        "The pairs (a[i], b[i]) of two arrays or lists, as far as the shorter goes, as a list whose capacity N is the "
            + "smaller of theirs: for (x, y) in zip(xs, ys) { }."),
    READ_LE(Group.COLLECTIONS, true, "read_le", "read_le(data, i) -> T",
        "The integer whose bytes, least significant first (little-endian), are those of data, a str or an array or list "
            + "of u8, from position i on, T being the integer type wanted there, as many bytes as it has: let n: u32 = "
            + "read_le(header, 4); reads header[4] to header[7]. For the fields of a binary format. T is i8 to i64 or "
            + "u8 to u64. Traps (R0003) unless 0 <= i and i + the size <= len(data)."),
    READ_BE(Group.COLLECTIONS, true, "read_be", "read_be(data, i) -> T",
        "As read_le, with the most significant byte first (big-endian, the network order): let port: u16 = "
            + "read_be(packet, 2);"),
    PUSH_LE(Group.COLLECTIONS, false, "push_le", "push_le(mut data, x)",
        "Appends the bytes of the integer x, least significant first, to data, a list of u8 or a str: as many as its type "
            + "has, so give it one: push_le(mut out, u32(n)) adds 4. read_le reads them back. Traps (R0004), adding "
            + "nothing, if they do not all fit."),
    PUSH_BE(Group.COLLECTIONS, false, "push_be", "push_be(mut data, x)",
        "As push_le, with the most significant byte first (big-endian, the network order)."),

    // ---- secrets
    SEAL(Group.SECRETS, true, "seal", "seal(x) -> Secret<T>",
        "x as a Secret<T>: a value the program can store, copy, put in lists, maps and structs and pass to functions and "
            + "host fns, but never print, append, compare, order, hash, convert, return from a tool or look into (E0801). "
            + "print and trap messages show it as <secret>, and recorded host calls as {\"secret\": \"redacted\"}."),
    DECLASSIFY(Group.SECRETS, true, "declassify", "declassify(s) -> T",
        "The value inside the Secret<T> s: the one way to read a secret, so that every place that does can be found by "
            + "searching for it. Prefer secret_eq and hmac_sha256, which use a secret without revealing it."),
    SECRET_EQ(Group.SECRETS, true, "secret_eq", "secret_eq(a, b) -> bool",
        "Whether two texts, each a str or a Secret<str[N]>, have the same bytes, compared in constant time: every byte "
            + "up to the longer length is visited whatever the first difference is, so that how long the comparison takes "
            + "does not tell where the texts differ. Use it to check a password, token or signature."),
    HMAC_SHA256(Group.SECRETS, true, "hmac_sha256", "hmac_sha256(key, data) -> str[64]",
        "The HMAC-SHA256 (RFC 2104) of the bytes of data, a str or an array or list of u8, under key, a str or a "
            + "Secret<str[N]>, as 64 lowercase hexadecimal digits: hmac_sha256(seal(\"key\"), \"The quick brown fox jumps "
            + "over the lazy dog\") is \"f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8\". The key "
            + "stays secret: the digest does not reveal it. Check a signature with secret_eq(hmac_sha256(key, body), sig)."),
    HMAC_SHA1(Group.SECRETS, true, "hmac_sha1", "hmac_sha1(key, data) -> str[40]",
        "As hmac_sha256, with SHA-1: 40 lowercase hexadecimal digits. For services that sign with it, such as older "
            + "webhooks."),
    HMAC_SHA512(Group.SECRETS, true, "hmac_sha512", "hmac_sha512(key, data) -> str[128]",
        "As hmac_sha256, with SHA-512: 128 lowercase hexadecimal digits."),
    TOTP(Group.SECRETS, true, "totp", "totp(key, time) -> str[6]",
        "The one-time password (RFC 6238) of the shared secret key at the i64 time (seconds since "
            + "1970-01-01T00:00:00Z), as authenticator apps show it: six digits, from HMAC-SHA1 of the number of 30-second "
            + "steps since then. key is the secret as Base32 text (see base32_decode), a str or a Secret<str[N]>. The "
            + "program has no clock: the time comes from the caller or a host fn. Check a code with secret_eq(totp(key, "
            + "t), code), and also t - 30 for a code typed a moment ago. Traps (R0013) if time is negative or key is not "
            + "Base32 text of at least one byte."),
    TRUST(Group.SECRETS, true, "trust", "trust(x) -> T",
        "x itself, no longer counted as untrusted: what comes from the untrusted reply of a host fn (host fn f() -> "
            + "untrusted T) may then reach a host fn parameter not marked untrusted (E0803). The one way to vouch for outside "
            + "data, so that every place that does can be found by searching for it; prefer checking the data and mapping "
            + "it to a value of the program's own, with a match or an if.");

    /** Where fixed, pad_left and pad_right may be used. */
    private static final String TEXT_USE = "Pass it to print, append or panic, as the value of pad_left or pad_right, or store it "
        + "in a typed str, whose capacity it then has (traps (R0004) if it does not fit).";

    /** Where the documentation lists a builtin. */
    public enum Group {
        CORE("Core"),
        MATH("Math"),
        CHARS("Characters"),
        TEXT("Text"),
        DATES("Dates"),
        COLLECTIONS("Collections"),
        SECRETS("Secrets");

        public final String title;

        Group(String title) {
            this.title = title;
        }
    }

    public final Group group;
    /**
     * True if the result depends only on the arguments and nothing is modified or printed, so that a
     * constant may call it.
     */
    public final boolean pure;
    public final String name;
    public final String signature;
    public final String doc;

    Builtin(Group group, boolean pure, String name, String signature, String doc) {
        this.group = group;
        this.pure = pure;
        this.name = name;
        this.signature = signature;
        this.doc = doc;
    }

    public static Builtin byName(String name) {
        for (Builtin b : values()) if (b.name.equals(name)) return b;
        return null;
    }

    /**
     * Whether the result's capacity comes from where it is stored: split, words, join and replace, and the
     * text that fixed, pad_left and pad_right make when it is not written out at once (see {@link #formats}).
     */
    public boolean typedByTarget() {
        return this == SPLIT || this == WORDS || this == CHARS || this == JOIN || this == REPLACE || this == RE_REPLACE
            || this == RE_SPLIT || this == SPLIT_CSV || this == FREQUENCIES || formats();
    }

    /**
     * Whether it makes text: concat (and so every f-string), fixed, pad_left, pad_right, to_base, repeat, variant_name, to_json, group_digits,
     * format_decimal, html_escape, csv_field and the encoders base64_encode, base64url_encode, hex_encode and url_encode,
     * which print and append write out directly.
     */
    public boolean formats() {
        return this == FIXED || this == PAD_LEFT || this == PAD_RIGHT || this == PAD_CENTER || this == TO_BASE || this == REPEAT || this == VARIANT_NAME
            || this == TO_JSON || this == GROUP_DIGITS || this == BASE64_ENCODE || this == HEX_ENCODE || this == URL_ENCODE
            || this == BASE64URL_ENCODE || this == FORMAT_DECIMAL || this == HTML_ESCAPE || this == CSV_FIELD
            || this == BASE32_ENCODE || this == FORMAT_DURATION || this == QUERY_SET || this == CONCAT;
    }

    /**
     * Whether pad_left with the fill '0' puts its zeros after the '-' that starts the text of {@code value}, as
     * zero-padding a number does elsewhere (pad_left(-42, 6, '0') is "-00042"): a number, or fixed(...),
     * to_base(...), format_decimal(...) or group_digits(...), whose text is a number's. Any other value, a str
     * included, is padded in front of its first byte.
     */
    public static boolean zeroPadsAfterSign(Ast.Expr value) {
        if (value instanceof Ast.Call c && c.builtin != null) {
            return c.builtin == FIXED || c.builtin == TO_BASE || c.builtin == FORMAT_DECIMAL || c.builtin == GROUP_DIGITS;
        }
        return alang.types.Type.isNumeric(value.type);
    }

    /** Whether the first argument is modified, and so passed as `mut`. */
    public boolean modifiesFirst() {
        return switch (this) {
            case PUSH, POP, POP_FRONT, PUSH_FRONT, CLEAR, APPEND, PUSH_CHAR, SORT, SORT_BY, SORT_BY_KEY, HEAP_PUSH, HEAP_POP, RETAIN,
                 REVERSE, DEDUP, INSERT, REMOVE, SWAP, TRY_SPLIT, TRY_WORDS, TRY_SPLIT_CSV, EXTEND, FILL, ROTATE, RANDOM_U64, RANDOM_INT,
                 RANDOM_F64, SHUFFLE, NEXT_PERMUTATION, NEXT_COMBINATION, UNIQUE, PUSH_LE, PUSH_BE -> true;
            default -> false;
        };
    }
}

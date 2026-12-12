/*
 * ALang C runtime prelude.
 *
 * Heap-free: no malloc/calloc/realloc/free, no stdio. Output goes through a static
 * buffer to write(2) (_write on Windows). Numbers are formatted here, not by printf, so the bytes are
 * identical to the reference interpreter on every libc and in every locale.
 *
 * Deterministic floating point requires IEEE 754 binary32/binary64 arithmetic with
 * round-to-nearest-even, no excess precision and no contraction into fused
 * multiply-add. Compile with: cc -std=c99 -O2 -ffp-contract=off file.c -lm
 */
#define _POSIX_C_SOURCE 200112L
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdlib.h>
#include <float.h>
#include <math.h>

#if defined(__FAST_MATH__)
#error "ALang requires strict IEEE 754 arithmetic: do not compile with -ffast-math"
#endif
/*
 * f32/f64 operations must be evaluated in their own precision. FLT_EVAL_METHOD 0 means
 * exactly that; 16 and 32 (ISO/IEC TS 18661-3) only widen narrower _FloatN types, so float
 * and double are unaffected. 1, 2 and 64 would widen f32 and/or f64 and are rejected.
 */
#if !defined(FLT_EVAL_METHOD) || (FLT_EVAL_METHOD != 0 && FLT_EVAL_METHOD != 16 && FLT_EVAL_METHOD != 32)
#error "ALang requires float/double to be evaluated in their own precision (use SSE2 on x86, not x87)"
#endif
#if defined(__clang__)
#pragma STDC FP_CONTRACT OFF
#elif defined(__GNUC__)
#pragma GCC optimize ("fp-contract=off")
#endif
/*
 * Every floating-point product is rounded on its own, through al_rnd (double) or al_rndf (float). clang's
 * -ffp-contract=fast fuses a product and a sum into one fused multiply-add, which rounds once, and disregards
 * FP_CONTRACT OFF; an empty asm statement hides the product from it, at no cost. GCC honours its pragma above,
 * and a target without fused multiply-add has nothing to fuse into.
 */
#if defined(__clang__) && (defined(__x86_64__) || defined(__i386__))
#if defined(__FMA__) || defined(__FMA4__)
static inline double al_rnd(double x) { __asm__("" : "+x"(x)); return x; }
static inline float al_rndf(float x) { __asm__("" : "+x"(x)); return x; }
#else
#define al_rnd(x) (x)
#define al_rndf(x) (x)
#endif
#elif defined(__clang__) && defined(__aarch64__)
static inline double al_rnd(double x) { __asm__("" : "+w"(x)); return x; }
static inline float al_rndf(float x) { __asm__("" : "+w"(x)); return x; }
#elif defined(__clang__)
static inline double al_rnd(double x) { volatile double v = x; return v; }
static inline float al_rndf(float x) { volatile float v = x; return v; }
#else
#define al_rnd(x) (x)
#define al_rndf(x) (x)
#endif

#ifdef AL_WRITE
/*
 * Freestanding targets: define AL_WRITE(fd, ptr, len) to emit bytes (e.g. to a UART), and AL_READ(fd, ptr,
 * len) to read the input of a fn main that takes one: it returns the bytes read, 0 at the end of the input.
 * Without AL_READ, the input is empty.
 */
static void al_write(int fd, const uint8_t *p, uint32_t n) { AL_WRITE(fd, p, n); }
static int64_t al_read(int fd, uint8_t *p, uint32_t n) {
#ifdef AL_READ
    return (int64_t)AL_READ(fd, p, n);
#else
    (void)fd;
    (void)p;
    (void)n;
    return 0;
#endif
}
#elif defined(_WIN32)
/*
 * Windows: the C runtime opens stdout and stderr in text mode, which writes every "\n" as
 * "\r\n". Binary mode keeps the bytes those of the reference interpreter.
 */
#include <io.h>
#include <fcntl.h>
static void al_write(int fd, const uint8_t *p, uint32_t n) {
    _setmode(fd, _O_BINARY);
    while (n > 0) {
        int w = _write(fd, p, n);
        if (w <= 0) _Exit(2);
        p += w;
        n -= (uint32_t)w;
    }
}
static int64_t al_read(int fd, uint8_t *p, uint32_t n) {
    _setmode(fd, _O_BINARY);
    return _read(fd, p, n);
}
#else
#include <unistd.h>
static void al_write(int fd, const uint8_t *p, uint32_t n) {
    while (n > 0) {
        ssize_t w = write(fd, p, n);
        if (w <= 0) _Exit(2);
        p += w;
        n -= (uint32_t)w;
    }
}
static int64_t al_read(int fd, uint8_t *p, uint32_t n) {
    return (int64_t)read(fd, p, n);
}
#endif

/* ---------------------------------------------------------------- output sinks */

/* kind 0: a str buffer (len counts past cap so overflow can be reported), 1: stdout, 2: stderr, 3: the sink that buf
   points to, without the first byte (len counts the bytes dropped): pad_left's zeros go after a '-' that it drops */
typedef struct {
    int kind;
    uint8_t *buf;
    uint32_t cap;
    uint32_t len;
} al_out;

static uint8_t al_stdout_buf[4096];
static uint32_t al_stdout_len;

static void al_flush(void) {
    al_write(1, al_stdout_buf, al_stdout_len);
    al_stdout_len = 0;
}

static void al_put(al_out *o, const void *data, uint32_t n) {
    const uint8_t *p = (const uint8_t *)data;
    uint32_t i;
    if (o->kind == 1) {
        for (i = 0; i < n; i++) {
            if (al_stdout_len == sizeof al_stdout_buf) al_flush();
            al_stdout_buf[al_stdout_len++] = p[i];
        }
    } else if (o->kind == 2) {
        al_write(2, p, n);
    } else if (o->kind == 3) {
        if (n > 0 && o->len == 0) {
            p++;
            n--;
            o->len = 1;
        }
        al_put((al_out *)(void *)o->buf, p, n);
    } else {
        for (i = 0; i < n; i++) {
            if (o->len < o->cap) o->buf[o->len] = p[i];
            o->len++;
        }
    }
}

#define AL_PUTS(o, s) al_put((o), (s), (uint32_t)(sizeof(s) - 1))

static al_out al_stdout_sink(void) {
    al_out o = {1, 0, 0, 0};
    return o;
}

static al_out al_stderr_sink(void) {
    al_out o = {2, 0, 0, 0};
    return o;
}

/* ---------------------------------------------------------------- formatting */

static void al_fmt_u64(al_out *o, uint64_t v) {
    uint8_t d[20];
    uint32_t n = 0;
    do {
        d[19 - n] = (uint8_t)('0' + v % 10);
        v /= 10;
        n++;
    } while (v != 0);
    al_put(o, d + 20 - n, n);
}

/* to_base(): the magnitude mag in the base 2 to 36, digits 0-9 then a-z, after a - if neg. */
static void al_fmt_base(al_out *o, uint64_t mag, int neg, int base) {
    uint8_t d[64];
    uint32_t n = 0;
    if (neg) AL_PUTS(o, "-");
    do {
        uint64_t r = mag % (uint64_t)base;
        d[63 - n] = (uint8_t)(r < 10 ? '0' + r : 'a' + (r - 10));
        mag /= (uint64_t)base;
        n++;
    } while (mag != 0);
    al_put(o, d + 64 - n, n);
}

static void al_fmt_i64(al_out *o, int64_t v) {
    if (v < 0) {
        AL_PUTS(o, "-");
        al_fmt_u64(o, (uint64_t)0 - (uint64_t)v);
    } else {
        al_fmt_u64(o, (uint64_t)v);
    }
}

static void al_fmt_bool(al_out *o, bool b) {
    if (b) AL_PUTS(o, "true");
    else AL_PUTS(o, "false");
}

/* Fixed-size decimal big number (base 1e9, little endian), large enough for DBL_MAX * 1e6. */
typedef struct {
    uint32_t d[40];
    int n;
} al_big;

static void al_big_mul(al_big *b, uint32_t k) {
    uint64_t carry = 0;
    int i;
    for (i = 0; i < b->n; i++) {
        uint64_t v = (uint64_t)b->d[i] * k + carry;
        b->d[i] = (uint32_t)(v % 1000000000u);
        carry = v / 1000000000u;
    }
    while (carry != 0) {
        b->d[b->n++] = (uint32_t)(carry % 1000000000u);
        carry /= 1000000000u;
    }
}

/* Halves the number; returns the bit shifted out. */
static int al_big_half(al_big *b) {
    uint64_t rem = 0;
    int i;
    for (i = b->n - 1; i >= 0; i--) {
        uint64_t cur = rem * 1000000000u + b->d[i];
        b->d[i] = (uint32_t)(cur / 2);
        rem = cur % 2;
    }
    while (b->n > 0 && b->d[b->n - 1] == 0) b->n--;
    return (int)rem;
}

static void al_big_inc(al_big *b) {
    int i = 0;
    for (;;) {
        if (i == b->n) {
            b->d[b->n++] = 1;
            return;
        }
        if (++b->d[i] < 1000000000u) return;
        b->d[i] = 0;
        i++;
    }
}

/* Writes the number in the n > 0 base-10^9 limbs d, least significant first, as decimal digits at out; gives how many. */
static int al_limbs_decimal(const uint32_t *d, int n, char *out) {
    uint32_t top = d[n - 1];
    char tmp[10];
    int t = 0, len = 0, i, k;
    do {
        tmp[t++] = (char)('0' + top % 10);
        top /= 10;
    } while (top != 0);
    while (t > 0) out[len++] = tmp[--t];
    for (i = n - 2; i >= 0; i--) {
        uint32_t limb = d[i];
        for (k = 8; k >= 0; k--) {
            out[len + k] = (char)('0' + limb % 10);
            limb /= 10;
        }
        len += 9;
    }
    return len;
}

/*
 * Prints d with `decimals` digits after the point (none, and no point, for 0; at most 20): its exact
 * binary value rounded half to even, as the interpreter's Format.formatFixed does. With trim, trailing
 * zeros are dropped but one decimal is kept, print's form: 1.5, 2.0, 0.333333, -0.0. nan, inf, -inf.
 */
static void al_fmt_dec(al_out *o, double d, int decimals, int trim) {
    al_big b;
    int e, i, half = 0, sticky = 0, len = 0, end;
    double fr;
    uint64_t m;
    char digits[400];
    if (isnan(d)) {
        AL_PUTS(o, "nan");
        return;
    }
    if (isinf(d)) {
        if (d > 0) AL_PUTS(o, "inf");
        else AL_PUTS(o, "-inf");
        return;
    }
    if (signbit(d)) AL_PUTS(o, "-");
    fr = frexp(fabs(d), &e);
    m = (uint64_t)ldexp(fr, 53);
    e -= 53;
    b.n = 0;
    while (m != 0) {
        b.d[b.n++] = (uint32_t)(m % 1000000000u);
        m /= 1000000000u;
    }
    for (i = 0; i < decimals; i++) al_big_mul(&b, 10u);
    if (e >= 0) {
        for (i = 0; i < e; i++) al_big_mul(&b, 2);
    } else {
        for (i = 0; i < -e; i++) {
            if (b.n == 0) {
                sticky |= half;
                half = 0;
                break;
            }
            sticky |= half;
            half = al_big_half(&b);
        }
        if (half && (sticky || (b.n > 0 && (b.d[0] & 1)))) al_big_inc(&b);
    }
    /* decimal digits, most significant first */
    if (b.n == 0) {
        digits[len++] = '0';
    } else {
        len += al_limbs_decimal(b.d, b.n, digits + len);
    }
    /* at least one digit before the point and `decimals` after it */
    if (len < decimals + 1) {
        int pad = decimals + 1 - len;
        for (i = len - 1; i >= 0; i--) digits[i + pad] = digits[i];
        for (i = 0; i < pad; i++) digits[i] = '0';
        len = decimals + 1;
    }
    al_put(o, digits, (uint32_t)(len - decimals));
    if (decimals == 0) return;
    AL_PUTS(o, ".");
    end = len;
    if (trim) {
        while (end > len - decimals + 1 && digits[end - 1] == '0') end--;
    }
    al_put(o, digits + len - decimals, (uint32_t)(end - (len - decimals)));
}

static void al_fmt_f64(al_out *o, double d) {
    al_fmt_dec(o, d, 6, 1);
}

/* fixed(d, decimals) after its range check: exactly that many decimals. */
static void al_fmt_fixed(al_out *o, double d, int64_t decimals) {
    al_fmt_dec(o, d, (int)decimals, 0);
}

/* The fill bytes that pad text of n bytes to width (pad_left and pad_right); none if it is that long already. */
static void al_pad(al_out *o, uint8_t fill, int64_t width, uint32_t n) {
    int64_t i;
    for (i = (int64_t)n; i < width; i++) al_put(o, &fill, 1);
}

static const char al_hex[] = "0123456789abcdef";

/* The n bytes of d as 2n lowercase hexadecimal digits in out. */
static void al_hex_into(uint8_t *out, const uint8_t *d, uint32_t n) {
    uint32_t i;
    for (i = 0; i < n; i++) {
        out[2 * i] = (uint8_t)al_hex[d[i] >> 4];
        out[2 * i + 1] = (uint8_t)al_hex[d[i] & 15u];
    }
}

static void al_fmt_str(al_out *o, const uint8_t *b, uint32_t n, int nested) {
    uint32_t i;
    if (!nested) {
        al_put(o, b, n);
        return;
    }
    AL_PUTS(o, "\"");
    for (i = 0; i < n; i++) {
        uint8_t c = b[i];
        if (c == '"') AL_PUTS(o, "\\\"");
        else if (c == '\\') AL_PUTS(o, "\\\\");
        else if (c == '\n') AL_PUTS(o, "\\n");
        else if (c == '\t') AL_PUTS(o, "\\t");
        else if (c == '\r') AL_PUTS(o, "\\r");
        else if (c < 0x20 || c == 0x7f) {
            uint8_t esc[4];
            esc[0] = '\\';
            esc[1] = 'x';
            esc[2] = (uint8_t)al_hex[c >> 4];
            esc[3] = (uint8_t)al_hex[c & 15];
            al_put(o, esc, 4);
        } else {
            al_put(o, &c, 1);
        }
    }
    AL_PUTS(o, "\"");
}

static bool al_eq_bytes(const uint8_t *a, uint32_t an, const uint8_t *b, uint32_t bn) {
    uint32_t i;
    if (an != bn) return false;
    for (i = 0; i < an; i++) {
        if (a[i] != b[i]) return false;
    }
    return true;
}

/* ---------------------------------------------------------------- traps */

static const char *al_source_path;
/* The imported files: a line in the k-th (from 1) is passed to a trap as -(1048576 * k + line). */
static const char *const *al_import_paths;

static al_out al_trap_begin(const char *code) {
    al_out e = al_stderr_sink();
    al_flush();
    AL_PUTS(&e, "trap[");
    al_put(&e, code, 5);
    AL_PUTS(&e, "]: ");
    return e;
}

static void al_trap_end(al_out *e, int line, int col) {
    const char *p = al_source_path;
    uint32_t n = 0;
    if (line < 0) {
        p = al_import_paths[(-line >> 20) - 1];
        line = -line & 0xFFFFF;
    }
    while (p[n] != 0) n++;
    AL_PUTS(e, "\n  --> ");
    al_put(e, p, n);
    AL_PUTS(e, ":");
    al_fmt_i64(e, line);
    AL_PUTS(e, ":");
    al_fmt_i64(e, col);
    AL_PUTS(e, "\n");
    _Exit(1);
}

/* The message is a string literal; its length comes from sizeof, so a NUL byte in it is kept. */
static void al_trap_n(const char *code, const char *msg, uint32_t n, int line, int col) {
    al_out e = al_trap_begin(code);
    al_put(&e, msg, n);
    al_trap_end(&e, line, col);
}

#define AL_TRAP(code, msg, line, col) al_trap_n((code), (msg), (uint32_t)(sizeof(msg) - 1), (line), (col))

static void al_overflow(const char *op, const char *type, int line, int col) {
    al_out e = al_trap_begin("R0001");
    const char *p;
    AL_PUTS(&e, "integer overflow: result of `");
    for (p = op; *p; p++) al_put(&e, p, 1);
    AL_PUTS(&e, "` does not fit in ");
    for (p = type; *p; p++) al_put(&e, p, 1);
    al_trap_end(&e, line, col);
}

static void al_puts_c(al_out *o, const char *s) {
    uint32_t n = 0;
    while (s[n] != 0) n++;
    al_put(o, s, n);
}

/*
 * Reads all of the standard input into the parameter of fn main whose name is param: a str, or (json) up to cap bytes
 * of JSON for a parameter of another type, read once. Input that does not fit traps as an append past the capacity
 * does; input that cannot be read ends the program (exit 2).
 */
static void al_read_input(uint8_t *b, uint32_t *len, uint32_t cap, int json, const char *param, int line, int col) {
    uint8_t extra;
    *len = 0;
    for (;;) {
        int64_t r = *len < cap ? al_read(0, b + *len, cap - *len) : al_read(0, &extra, 1);
        if (r < 0) _Exit(2);
        if (r == 0) return;
        if (*len == cap) {
            al_out e = al_trap_begin("R0004");
            if (json) AL_PUTS(&e, "standard input exceeds ");
            else AL_PUTS(&e, "standard input exceeds str capacity ");
            al_fmt_u64(&e, cap);
            if (json) AL_PUTS(&e, " bytes of JSON for `");
            else AL_PUTS(&e, " of `");
            al_puts_c(&e, param);
            AL_PUTS(&e, "`");
            al_trap_end(&e, line, col);
        }
        *len += (uint32_t)r;
    }
}

static uint32_t al_idx_s(int64_t i, uint32_t len, int line, int col) {
    if (i < 0 || i >= (int64_t)len) {
        al_out e = al_trap_begin("R0003");
        AL_PUTS(&e, "index ");
        al_fmt_i64(&e, i);
        AL_PUTS(&e, " is out of bounds for length ");
        al_fmt_u64(&e, len);
        al_trap_end(&e, line, col);
    }
    return (uint32_t)i;
}

static uint32_t al_idx_u(uint64_t i, uint32_t len, int line, int col) {
    if (i >= (uint64_t)len) {
        al_out e = al_trap_begin("R0003");
        AL_PUTS(&e, "index ");
        al_fmt_u64(&e, i);
        AL_PUTS(&e, " is out of bounds for length ");
        al_fmt_u64(&e, len);
        al_trap_end(&e, line, col);
    }
    return (uint32_t)i;
}

static void al_shift_trap(int neg, int64_t s, uint64_t u, const char *type, int bits, int line, int col) {
    al_out e = al_trap_begin("R0012");
    AL_PUTS(&e, "shift amount ");
    if (neg) al_fmt_i64(&e, s);
    else al_fmt_u64(&e, u);
    AL_PUTS(&e, " is out of range for ");
    al_puts_c(&e, type);
    AL_PUTS(&e, " (must be 0..");
    al_fmt_i64(&e, bits - 1);
    AL_PUTS(&e, ")");
    al_trap_end(&e, line, col);
}

static int al_shamt_s(int64_t n, int bits, const char *type, int line, int col) {
    if (n < 0 || n >= bits) al_shift_trap(n < 0, n, (uint64_t)n, type, bits, line, col);
    return (int)n;
}

static int al_shamt_u(uint64_t n, int bits, const char *type, int line, int col) {
    if (n >= (uint64_t)bits) al_shift_trap(0, 0, n, type, bits, line, col);
    return (int)n;
}

static void al_div_zero(const char *what, int line, int col) {
    al_out e = al_trap_begin("R0002");
    al_puts_c(&e, what);
    al_trap_end(&e, line, col);
}

static void al_range_trap_s(int64_t v, const char *type, int line, int col) {
    al_out e = al_trap_begin("R0009");
    AL_PUTS(&e, "value ");
    al_fmt_i64(&e, v);
    AL_PUTS(&e, " does not fit in ");
    al_puts_c(&e, type);
    al_trap_end(&e, line, col);
}

static void al_range_trap_u(uint64_t v, const char *type, int line, int col) {
    al_out e = al_trap_begin("R0009");
    AL_PUTS(&e, "value ");
    al_fmt_u64(&e, v);
    AL_PUTS(&e, " does not fit in ");
    al_puts_c(&e, type);
    al_trap_end(&e, line, col);
}

/* float -> integer: NaN and out-of-range values trap; otherwise truncate toward zero. */
static double al_f2i_check(double d, double lo, double hi_excl, const char *type, int line, int col) {
    double t;
    if (isnan(d)) {
        al_out e = al_trap_begin("R0009");
        AL_PUTS(&e, "cannot convert NaN to ");
        al_puts_c(&e, type);
        al_trap_end(&e, line, col);
    }
    t = d < 0 ? ceil(d) : floor(d);
    if (!(t >= lo && t < hi_excl)) {
        al_out e = al_trap_begin("R0009");
        AL_PUTS(&e, "value ");
        al_fmt_f64(&e, d);
        AL_PUTS(&e, " does not fit in ");
        al_puts_c(&e, type);
        al_trap_end(&e, line, col);
    }
    return t;
}

/* u64 -> float, correctly rounded and identical to the interpreter (halve with sticky bit). */
static double al_u64_to_f64(uint64_t v) {
    if (v >> 63) return al_rnd((double)(int64_t)((v >> 1) | (v & 1)) * 2.0);
    return (double)(int64_t)v;
}

static float al_u64_to_f32(uint64_t v) {
    if (v >> 63) return al_rndf((float)(int64_t)((v >> 1) | (v & 1)) * 2.0f);
    return (float)(int64_t)v;
}

/* ---------------------------------------------------------------- standard library */
/*
 * Each function behaves exactly like its counterpart in the interpreter (alang.interp.Stdlib): the same
 * results, and the same traps with the same messages, checked in the same order.
 */

/* A position argument of any integer type: its signed or unsigned value, for checks and messages. */
typedef struct {
    int u;
    int64_t s;
    uint64_t v;
} al_pos;

static al_pos al_pos_s(int64_t s) {
    al_pos p;
    p.u = 0;
    p.s = s;
    p.v = 0;
    return p;
}

static al_pos al_pos_u(uint64_t v) {
    al_pos p;
    p.u = 1;
    p.s = 0;
    p.v = v;
    return p;
}

/* A slice of a str read where it is: its bytes and their number, as a str's b and len. */
typedef struct {
    const uint8_t *b;
    uint32_t len;
} al_view;

/* Whether 0 <= p <= len. */
static int al_pos_le(al_pos p, uint32_t len) {
    return p.u ? p.v <= (uint64_t)len : (p.s >= 0 && p.s <= (int64_t)len);
}

/* The value of a position already checked to be within 0..len. */
static uint32_t al_pos_get(al_pos p) {
    return p.u ? (uint32_t)p.v : (uint32_t)p.s;
}

static void al_fmt_pos(al_out *o, al_pos p) {
    if (p.u) al_fmt_u64(o, p.v);
    else al_fmt_i64(o, p.s);
}

/*
 * Checks a slice; returns its length, and its start in *start. The copy loop runs to this length, so a
 * compiler sees it bounded by the check (gcc warned of a loop it bounded with an unchecked length).
 */
static uint32_t al_slice(al_pos f, al_pos t, uint32_t len, uint32_t *start, int line, int col) {
    if (!al_pos_le(f, len) || !al_pos_le(t, len) || al_pos_get(f) > al_pos_get(t)) {
        al_out e = al_trap_begin("R0003");
        AL_PUTS(&e, "slice ");
        al_fmt_pos(&e, f);
        AL_PUTS(&e, "..");
        al_fmt_pos(&e, t);
        AL_PUTS(&e, " is out of range for length ");
        al_fmt_u64(&e, len);
        al_trap_end(&e, line, col);
    }
    *start = al_pos_get(f);
    return al_pos_get(t) - *start;
}

/* The position p of index_of (what is "index_of start") or insert (what is "insert position"): at most len. */
static uint32_t al_pos_at_most(al_pos p, uint32_t len, const char *what, int line, int col) {
    if (!al_pos_le(p, len)) {
        al_out e = al_trap_begin("R0003");
        al_puts_c(&e, what);
        AL_PUTS(&e, " ");
        al_fmt_pos(&e, p);
        AL_PUTS(&e, " is out of range for length ");
        al_fmt_u64(&e, len);
        al_trap_end(&e, line, col);
    }
    return al_pos_get(p);
}

static bool al_is_ascii(const uint8_t *b, uint32_t n) {
    uint32_t i;
    for (i = 0; i < n; i++) if (b[i] >= 128) return false;
    return true;
}

static bool al_eq_ignore_case(const uint8_t *a, uint32_t an, const uint8_t *b, uint32_t bn) {
    uint32_t i;
    if (an != bn) return false;
    for (i = 0; i < an; i++) {
        uint8_t x = a[i] >= 'A' && a[i] <= 'Z' ? (uint8_t)(a[i] + 32) : a[i];
        uint8_t y = b[i] >= 'A' && b[i] <= 'Z' ? (uint8_t)(b[i] + 32) : b[i];
        if (x != y) return false;
    }
    return true;
}

/* ---- math */

static int al_mul_ovf_s(int64_t a, int64_t b) {
    if (a > 0) return b > 0 ? a > INT64_MAX / b : b < INT64_MIN / a;
    return b > 0 ? a < INT64_MIN / b : (a != 0 && b < INT64_MAX / a);
}

static uint64_t al_pow_exp(int64_t n, int line, int col) {
    if (n < 0) {
        al_out e = al_trap_begin("R0013");
        AL_PUTS(&e, "pow exponent ");
        al_fmt_i64(&e, n);
        AL_PUTS(&e, " is negative");
        al_trap_end(&e, line, col);
    }
    return (uint64_t)n;
}

/*
 * x to the power n within lo..hi. |x| <= 1 needs no loop; otherwise every step at least doubles |r|, so
 * the loop overflows within 64 steps, and since |r| only grows, a step overflows exactly when the result
 * would.
 */
static int64_t al_pow_s(int64_t x, uint64_t n, int64_t lo, int64_t hi, const char *type, int line, int col) {
    int64_t r = 1;
    if (x == 0) return n == 0 ? 1 : 0;
    if (x == 1) return 1;
    if (x == -1) return (n & 1u) ? -1 : 1;
    while (n > 0) {
        if (al_mul_ovf_s(r, x) || r * x < lo || r * x > hi) al_overflow("pow", type, line, col);
        r *= x;
        n--;
    }
    return r;
}

static uint64_t al_pow_u(uint64_t x, uint64_t n, uint64_t hi, const char *type, int line, int col) {
    uint64_t r = 1;
    if (x == 0) return n == 0 ? 1 : 0;
    if (x == 1) return 1;
    while (n > 0) {
        if (r > UINT64_MAX / x || r * x > hi) al_overflow("pow", type, line, col);
        r *= x;
        n--;
    }
    return r;
}

static uint64_t al_mag(int64_t v) {
    return v < 0 ? (uint64_t)0 - (uint64_t)v : (uint64_t)v;
}

static uint64_t al_gcd_u64(uint64_t a, uint64_t b) {
    while (b != 0) {
        uint64_t t = a % b;
        a = b;
        b = t;
    }
    return a;
}

/* gcd and lcm of magnitudes; the result must be at most hi, the largest value of the type. */
static uint64_t al_gcd(uint64_t a, uint64_t b, uint64_t hi, const char *type, int line, int col) {
    uint64_t g = al_gcd_u64(a, b);
    if (g > hi) al_overflow("gcd", type, line, col);
    return g;
}

static uint64_t al_lcm(uint64_t a, uint64_t b, uint64_t hi, const char *type, int line, int col) {
    uint64_t q;
    if (a == 0 || b == 0) return 0;
    q = a / al_gcd_u64(a, b);
    if (b > UINT64_MAX / q || q * b > hi) al_overflow("lcm", type, line, col);
    return q * b;
}

/*
 * wrapping_add, wrapping_sub and wrapping_mul (op 0, 1, 2) in 64 unsigned bits, which wrap without undefined
 * behavior; the caller keeps the low bits of the type.
 */
static uint64_t al_wrapping(uint64_t a, uint64_t b, int op) {
    return op == 0 ? a + b : op == 1 ? a - b : a * b;
}

/* hash(): the 64-bit FNV-1a hash of n bytes. */
static uint64_t al_fnv1a(const uint8_t *b, uint32_t n) {
    uint64_t h = UINT64_C(14695981039346656037);
    uint32_t i;
    for (i = 0; i < n; i++) h = (h ^ b[i]) * UINT64_C(1099511628211);
    return h;
}

/*
 * The regular expressions of re_match and re_find: the compiler and Pike VM of the interpreter's Regex class,
 * step for step, with its limits (see there for the syntax). All of their state is in one al_re on the stack.
 */
#define AL_RE_PATTERN 256
#define AL_RE_PROGRAM 1024
#define AL_RE_CLASSES 64
#define AL_RE_DEPTH 32
#define AL_RE_REPEAT 100
#define AL_RE_GROUPS 9
#define AL_RE_NODES (2 * AL_RE_PATTERN + 2)
/* The words re_captures keeps for s capture slots a thread: those of each place of the stack, of the two lists of
   threads, and of the match (see al_re_captures). */
#define AL_RE_CAPS_WORDS(s) ((4 * AL_RE_PROGRAM + 2) * (s))

enum { AL_RC_CHAR, AL_RC_ANY, AL_RC_CLASS, AL_RC_SPLIT, AL_RC_JMP, AL_RC_MATCH, AL_RC_BOL, AL_RC_EOL, AL_RC_SAVE };
enum { AL_RN_LIT, AL_RN_ANY, AL_RN_CLASS, AL_RN_BOL, AL_RN_EOL, AL_RN_CAT, AL_RN_ALT, AL_RN_REPEAT, AL_RN_EMPTY, AL_RN_GROUP };

typedef struct {
    const uint8_t *p;
    uint32_t len, pos;
    int depth;
    uint8_t kind[AL_RE_NODES];
    int16_t a[AL_RE_NODES], b[AL_RE_NODES];
    int8_t min[AL_RE_NODES];
    int16_t max[AL_RE_NODES];
    /* Whether a node compiles to nothing but instructions that consume nothing (see Regex.Parser.blank): left out. */
    uint8_t blank[AL_RE_NODES];
    int nodes;
    uint64_t classes[AL_RE_CLASSES][4];
    int nclasses;
    /* Whether groups that capture are compiled to record where they match (re_captures), and how many there are. */
    int captures, groups;
    uint8_t op[AL_RE_PROGRAM];
    uint16_t x[AL_RE_PROGRAM], y[AL_RE_PROGRAM];
    int n;
    /* Why the pattern is not valid (NULL when it is), the byte where, and the character of an unknown escape. */
    const char *why;
    uint32_t at;
    int esc;
    /* The machine. */
    uint16_t cpc[AL_RE_PROGRAM], npc[AL_RE_PROGRAM];
    uint32_t cstart[AL_RE_PROGRAM], nstart[AL_RE_PROGRAM];
    uint32_t mark[AL_RE_PROGRAM];
    /* For each jump, how many loops had been entered when it was last followed, and how many have been (see Regex.add). */
    uint32_t walked[AL_RE_PROGRAM];
    uint32_t entered;
    uint16_t stack[2 * AL_RE_PROGRAM + 1];
} al_re;

static int al_re_fail(al_re *r, const char *why, uint32_t at) {
    if (r->why == NULL) {
        r->why = why;
        r->at = at;
    }
    return -1;
}

static int al_re_node(al_re *r, int k, int a, int b) {
    r->kind[r->nodes] = (uint8_t)k;
    r->a[r->nodes] = (int16_t)a;
    r->b[r->nodes] = (int16_t)b;
    r->blank[r->nodes] = (uint8_t)(k == AL_RN_EMPTY || (k == AL_RN_CAT && r->blank[a] && r->blank[b])
        || (k == AL_RN_REPEAT && r->blank[a]));
    return r->nodes++;
}

static int al_re_new_class(al_re *r, uint32_t at) {
    int k;
    if (r->nclasses == AL_RE_CLASSES) return al_re_fail(r, "more than 64 classes", at);
    k = r->nclasses++;
    r->classes[k][0] = r->classes[k][1] = r->classes[k][2] = r->classes[k][3] = 0;
    return k;
}

static void al_re_shorthand(uint64_t *set, int kind) {
    int v;
    for (v = 0; v < 256; v++) {
        int in = kind == 'd' ? v >= '0' && v <= '9'
            : kind == 'w' ? (v >= '0' && v <= '9') || (v >= 'a' && v <= 'z') || (v >= 'A' && v <= 'Z') || v == '_'
            : v == ' ' || v == '\t' || v == '\n' || v == '\r' || v == 0x0B || v == 0x0C;
        if (in) set[v >> 6] |= (uint64_t)1 << (v & 63);
    }
}

static void al_re_invert(uint64_t *set) {
    int i;
    for (i = 0; i < 4; i++) set[i] = ~set[i];
}

/* The byte an escape other than a class stands for, or -1 after failing. */
static int al_re_escaped(al_re *r, int e, uint32_t at) {
    switch (e) {
    case 'n': return '\n';
    case 't': return '\t';
    case 'r': return '\r';
    case '0': return 0;
    default:
        if ((e >= '0' && e <= '9') || (e >= 'a' && e <= 'z') || (e >= 'A' && e <= 'Z')) {
            if (r->why == NULL) r->esc = e;
            return al_re_fail(r, "unknown escape \\", at);
        }
        return e;
    }
}

static int al_re_alt(al_re *r);

static int al_re_bracket(al_re *r, uint32_t at) {
    int k = al_re_new_class(r, at), first = 1, negate;
    uint64_t *set;
    if (k < 0) return -1;
    set = r->classes[k];
    negate = r->pos < r->len && r->p[r->pos] == '^';
    if (negate) r->pos++;
    for (;;) {
        int c, lo, hi, v;
        uint32_t item;
        if (r->pos >= r->len) return al_re_fail(r, "missing ]", at);
        c = r->p[r->pos];
        if (c == ']' && !first) {
            r->pos++;
            break;
        }
        first = 0;
        item = r->pos;
        r->pos++;
        if (c == '\\') {
            int e, lower;
            if (r->pos >= r->len) return al_re_fail(r, "escape at the end of the pattern", item);
            e = r->p[r->pos++];
            lower = e | 0x20;
            if (lower == 'd' || lower == 'w' || lower == 's') {
                uint64_t sh[4] = {0, 0, 0, 0};
                int i;
                al_re_shorthand(sh, lower);
                if (e != lower) al_re_invert(sh);
                for (i = 0; i < 4; i++) set[i] |= sh[i];
                continue;
            }
            lo = al_re_escaped(r, e, item);
            if (lo < 0) return -1;
        } else {
            lo = c;
        }
        hi = lo;
        if (r->pos + 1 < r->len && r->p[r->pos] == '-' && r->p[r->pos + 1] != ']') {
            int d;
            r->pos++;
            d = r->p[r->pos++];
            if (d == '\\') {
                int e;
                if (r->pos >= r->len) return al_re_fail(r, "escape at the end of the pattern", r->pos - 1);
                e = r->p[r->pos++];
                if ((e | 0x20) == 'd' || (e | 0x20) == 'w' || (e | 0x20) == 's') return al_re_fail(r, "bad range in a class", item);
                d = al_re_escaped(r, e, r->pos - 2);
                if (d < 0) return -1;
            }
            hi = d;
            if (hi < lo) return al_re_fail(r, "bad range in a class", item);
        }
        for (v = lo; v <= hi; v++) set[v >> 6] |= (uint64_t)1 << (v & 63);
    }
    if (negate) al_re_invert(set);
    return k;
}

static int al_re_atom(al_re *r) {
    uint32_t at = r->pos;
    int c = r->p[r->pos++];
    switch (c) {
    case '(': {
        int inner, capture, group = 0;
        if (++r->depth > AL_RE_DEPTH) return al_re_fail(r, "groups nested more than 32 deep", at);
        capture = !(r->pos + 1 < r->len && r->p[r->pos] == '?' && r->p[r->pos + 1] == ':');
        if (capture) {
            group = ++r->groups;
            if (r->captures && group > AL_RE_GROUPS) return al_re_fail(r, "more than 9 groups that capture", at);
        } else {
            r->pos += 2;
        }
        inner = al_re_alt(r);
        if (inner < 0) return -1;
        if (r->pos >= r->len || r->p[r->pos] != ')') return al_re_fail(r, "missing )", at);
        r->pos++;
        r->depth--;
        return r->captures && capture ? al_re_node(r, AL_RN_GROUP, inner, group) : inner;
    }
    case ')': return al_re_fail(r, "unmatched )", at);
    case '*': case '+': case '?': case '{': return al_re_fail(r, "nothing to repeat", at);
    case '.': return al_re_node(r, AL_RN_ANY, 0, 0);
    case '^': return al_re_node(r, AL_RN_BOL, 0, 0);
    case '$': return al_re_node(r, AL_RN_EOL, 0, 0);
    case '[': {
        int k = al_re_bracket(r, at);
        return k < 0 ? -1 : al_re_node(r, AL_RN_CLASS, k, 0);
    }
    case '\\': {
        int e, lower, v;
        if (r->pos >= r->len) return al_re_fail(r, "escape at the end of the pattern", at);
        e = r->p[r->pos++];
        lower = e | 0x20;
        if (lower == 'd' || lower == 'w' || lower == 's') {
            int k = al_re_new_class(r, at);
            if (k < 0) return -1;
            al_re_shorthand(r->classes[k], lower);
            if (e != lower) al_re_invert(r->classes[k]);
            return al_re_node(r, AL_RN_CLASS, k, 0);
        }
        v = al_re_escaped(r, e, at);
        return v < 0 ? -1 : al_re_node(r, AL_RN_LIT, v, 0);
    }
    default: return al_re_node(r, AL_RN_LIT, c, 0);
    }
}

static int al_re_number(al_re *r, uint32_t at) {
    int n = 0, digits = 0;
    while (r->pos < r->len && r->p[r->pos] >= '0' && r->p[r->pos] <= '9') {
        n = n * 10 + (r->p[r->pos] - '0');
        if (n > AL_RE_REPEAT) return al_re_fail(r, "bad repetition count", at);
        r->pos++;
        digits++;
    }
    if (digits == 0) return al_re_fail(r, "bad repetition count", at);
    return n;
}

static int al_re_repeat(al_re *r) {
    uint32_t start = r->pos;
    int atom = al_re_atom(r), c, lo, hi, k, node;
    if (atom < 0) return -1;
    if (r->pos >= r->len) return atom;
    c = r->p[r->pos];
    if (c == '*') {
        lo = 0;
        hi = -1;
        r->pos++;
    } else if (c == '+') {
        lo = 1;
        hi = -1;
        r->pos++;
    } else if (c == '?') {
        lo = 0;
        hi = 1;
        r->pos++;
    } else if (c == '{') {
        uint32_t at = r->pos;
        r->pos++;
        lo = al_re_number(r, at);
        if (lo < 0) return -1;
        hi = lo;
        if (r->pos < r->len && r->p[r->pos] == ',') {
            r->pos++;
            if (r->pos < r->len && r->p[r->pos] == '}') {
                hi = -1;
            } else {
                hi = al_re_number(r, at);
                if (hi < 0) return -1;
            }
        }
        if (r->pos >= r->len || r->p[r->pos] != '}' || (hi >= 0 && hi < lo)) return al_re_fail(r, "bad repetition count", at);
        r->pos++;
    } else {
        return atom;
    }
    k = r->kind[atom];
    if (k == AL_RN_BOL || k == AL_RN_EOL || (k == AL_RN_EMPTY && start == r->pos)) return al_re_fail(r, "nothing to repeat", start);
    if (r->pos < r->len && (r->p[r->pos] == '*' || r->p[r->pos] == '+' || r->p[r->pos] == '?' || r->p[r->pos] == '{')) {
        return al_re_fail(r, "nothing to repeat", r->pos);
    }
    node = al_re_node(r, AL_RN_REPEAT, atom, 0);
    r->min[node] = (int8_t)lo;
    r->max[node] = (int16_t)hi;
    if (hi == 0) r->blank[node] = 1; /* x{0} is written out as nothing */
    return node;
}

static int al_re_concat(al_re *r) {
    int left = -1;
    while (r->pos < r->len && r->p[r->pos] != '|' && r->p[r->pos] != ')') {
        int x = al_re_repeat(r);
        if (x < 0) return -1;
        left = left < 0 ? x : al_re_node(r, AL_RN_CAT, left, x);
    }
    return left < 0 ? al_re_node(r, AL_RN_EMPTY, 0, 0) : left;
}

static int al_re_alt(al_re *r) {
    int left = al_re_concat(r);
    if (left < 0) return -1;
    while (r->pos < r->len && r->p[r->pos] == '|') {
        int right;
        r->pos++;
        right = al_re_concat(r);
        if (right < 0) return -1;
        left = al_re_node(r, AL_RN_ALT, left, right);
    }
    return left;
}

static int al_re_emit(al_re *r, int o, int a, int b) {
    if (r->n == AL_RE_PROGRAM) return al_re_fail(r, "more than 1024 instructions once its repetitions are written out", 0);
    r->op[r->n] = (uint8_t)o;
    r->x[r->n] = (uint16_t)a;
    r->y[r->n] = (uint16_t)b;
    return r->n++;
}

static int al_re_code(al_re *r, int k) {
    int i, split, jmp;
    if (r->blank[k]) return 0;
    switch (r->kind[k]) {
    case AL_RN_LIT: return al_re_emit(r, AL_RC_CHAR, r->a[k], 0) < 0 ? -1 : 0;
    case AL_RN_ANY: return al_re_emit(r, AL_RC_ANY, 0, 0) < 0 ? -1 : 0;
    case AL_RN_CLASS: return al_re_emit(r, AL_RC_CLASS, r->a[k], 0) < 0 ? -1 : 0;
    case AL_RN_BOL: return al_re_emit(r, AL_RC_BOL, 0, 0) < 0 ? -1 : 0;
    case AL_RN_EOL: return al_re_emit(r, AL_RC_EOL, 0, 0) < 0 ? -1 : 0;
    case AL_RN_GROUP:
        return al_re_emit(r, AL_RC_SAVE, 2 * (r->b[k] - 1), 0) < 0 || al_re_code(r, r->a[k]) < 0
            || al_re_emit(r, AL_RC_SAVE, 2 * (r->b[k] - 1) + 1, 0) < 0 ? -1 : 0;
    case AL_RN_CAT: return al_re_code(r, r->a[k]) < 0 || al_re_code(r, r->b[k]) < 0 ? -1 : 0;
    case AL_RN_ALT:
        split = al_re_emit(r, AL_RC_SPLIT, 0, 0);
        if (split < 0) return -1;
        r->x[split] = (uint16_t)r->n;
        if (al_re_code(r, r->a[k]) < 0) return -1;
        jmp = al_re_emit(r, AL_RC_JMP, 0, 0);
        if (jmp < 0) return -1;
        r->y[split] = (uint16_t)r->n;
        if (al_re_code(r, r->b[k]) < 0) return -1;
        r->x[jmp] = (uint16_t)r->n;
        return 0;
    default:
        for (i = 0; i < r->min[k]; i++) {
            if (al_re_code(r, r->a[k]) < 0) return -1;
        }
        if (r->max[k] < 0) {
            split = al_re_emit(r, AL_RC_SPLIT, 0, 0);
            if (split < 0) return -1;
            r->x[split] = (uint16_t)r->n;
            if (al_re_code(r, r->a[k]) < 0 || al_re_emit(r, AL_RC_JMP, split, 0) < 0) return -1;
            r->y[split] = (uint16_t)r->n;
        } else {
            for (i = r->min[k]; i < r->max[k]; i++) {
                split = al_re_emit(r, AL_RC_SPLIT, 0, 0);
                if (split < 0) return -1;
                r->x[split] = (uint16_t)r->n;
                if (al_re_code(r, r->a[k]) < 0) return -1;
                r->y[split] = (uint16_t)r->n;
            }
        }
        return 0;
    }
}

/* Compiles a pattern into r, with captures for re_captures (see Regex.compile); 0, or -1 with r->why, r->at (and
   r->esc) saying why it is not valid. */
static int al_re_compile_as(al_re *r, const uint8_t *p, uint32_t len, int captures) {
    int root;
    r->captures = captures;
    r->groups = 0;
    r->why = NULL;
    r->at = 0;
    r->esc = 0;
    r->nodes = r->nclasses = r->n = r->depth = 0;
    r->p = p;
    r->len = len;
    r->pos = 0;
    if (len > AL_RE_PATTERN) return al_re_fail(r, "longer than 256 bytes", 0);
    root = al_re_alt(r);
    if (root < 0) return -1;
    if (r->pos < len) return al_re_fail(r, "unmatched )", r->pos);
    if (al_re_code(r, root) < 0 || al_re_emit(r, AL_RC_MATCH, 0, 0) < 0) return -1;
    return 0;
}

static int al_re_compile(al_re *r, const uint8_t *p, uint32_t len) {
    return al_re_compile_as(r, p, len, 0);
}

/* Whether the instruction at pc is the split of a loop x*: the jump just before where it leaves goes back to it. */
static int al_re_loop_at(const al_re *r, int pc) {
    int back = r->y[pc] - 1;
    return r->op[pc] == AL_RC_SPLIT && back > pc && r->op[back] == AL_RC_JMP && r->x[back] == pc;
}

static uint32_t al_re_add(al_re *r, uint16_t *lpc, uint32_t *lstart, uint32_t ln, int pc0, uint32_t start, uint32_t pos, uint32_t len) {
    uint32_t gen = pos + 1;
    int sp = 0;
    r->stack[sp++] = (uint16_t)pc0;
    while (sp > 0) {
        int pc = r->stack[--sp];
        if (r->op[pc] == AL_RC_JMP) {
            /* The end of an iteration of x* whose loop was already entered here matched empty: leave the loop. A
               jump is followed again once a loop has been entered here since it last was (see Regex.add). */
            if (r->mark[pc] == gen && r->walked[pc] == r->entered) continue;
            r->mark[pc] = gen;
            r->walked[pc] = r->entered;
            r->stack[sp++] = r->x[pc] < pc && r->mark[r->x[pc]] == gen ? r->y[r->x[pc]] : r->x[pc];
            continue;
        }
        if (r->mark[pc] == gen) {
            /* A loop already entered here, reached again from in front: go on after it (see Regex.add). */
            if (al_re_loop_at(r, pc)) r->stack[sp++] = r->y[pc];
            continue;
        }
        r->mark[pc] = gen;
        switch (r->op[pc]) {
        case AL_RC_SPLIT:
            if (al_re_loop_at(r, pc)) r->entered++;
            r->stack[sp++] = r->y[pc];
            r->stack[sp++] = r->x[pc];
            break;
        case AL_RC_BOL: if (pos == 0) r->stack[sp++] = (uint16_t)(pc + 1); break;
        case AL_RC_EOL: if (pos == len) r->stack[sp++] = (uint16_t)(pc + 1); break;
        default:
            lpc[ln] = (uint16_t)pc;
            lstart[ln] = start;
            ln++;
        }
    }
    return ln;
}

/* Runs the program of r on s: with whole, 1 if it matches all of s, else 0; otherwise whether it matches somewhere,
   at begin or after it, and where its leftmost match starts and ends; an empty match at no_empty_at is passed over. */
static int al_re_run(al_re *r, const uint8_t *s, uint32_t len, int whole, uint32_t begin, int64_t no_empty_at, uint32_t *from,
                     uint32_t *to) {
    uint16_t *cpc = r->cpc, *npc = r->npc, *tp;
    uint32_t *cstart = r->cstart, *nstart = r->nstart, *ts;
    uint32_t cn = 0, pos, i;
    int matched = 0;
    for (i = 0; i < (uint32_t)r->n; i++) r->mark[i] = r->walked[i] = 0;
    r->entered = 0;
    for (pos = begin; pos <= len; pos++) {
        uint32_t nn = 0;
        if (!matched && (!whole || pos == 0)) cn = al_re_add(r, cpc, cstart, cn, 0, pos, pos, len);
        if (cn == 0) {
            if (matched || whole) break;
            continue;
        }
        for (i = 0; i < cn; i++) {
            int pc = cpc[i];
            int c = pos < len ? s[pos] : -1;
            switch (r->op[pc]) {
            case AL_RC_MATCH:
                if (whole && pos != len) continue;
                /* re_replace and re_split pass over an empty match where the last one ended empty (see Regex.run). */
                if ((int64_t)pos == no_empty_at && cstart[i] == pos) continue;
                *from = cstart[i];
                *to = pos;
                matched = 1;
                i = cn;
                break;
            case AL_RC_CHAR:
                if (c == r->x[pc]) nn = al_re_add(r, npc, nstart, nn, pc + 1, cstart[i], pos + 1, len);
                break;
            case AL_RC_ANY:
                if (c >= 0 && c != '\n') nn = al_re_add(r, npc, nstart, nn, pc + 1, cstart[i], pos + 1, len);
                break;
            default:
                if (c >= 0 && ((r->classes[r->x[pc]][c >> 6] >> (c & 63)) & 1)) {
                    nn = al_re_add(r, npc, nstart, nn, pc + 1, cstart[i], pos + 1, len);
                }
            }
        }
        tp = cpc; cpc = npc; npc = tp;
        ts = cstart; cstart = nstart; nstart = ts;
        cn = nn;
        if (matched && cn == 0) break;
    }
    return matched;
}

/* al_re_add with the capture slots of the thread, k of them, in caps; each place of the stack has its own in scaps, and
   each thread added to the list takes those of its place in lcaps (see Regex.addCaptures). */
static uint32_t al_re_add_caps(al_re *r, uint16_t *lpc, uint32_t *lstart, uint32_t *lcaps, uint32_t ln, int pc0, uint32_t start,
                               const uint32_t *caps, uint32_t *scaps, int k, uint32_t pos, uint32_t len) {
    uint32_t gen = pos + 1;
    int sp = 0, j;
    for (j = 0; j < k; j++) scaps[j] = caps[j];
    r->stack[sp++] = (uint16_t)pc0;
    while (sp > 0) {
        int pc = r->stack[--sp];
        uint32_t *cur = scaps + (size_t)sp * (size_t)k;
        if (r->op[pc] == AL_RC_SAVE) {
            cur[r->x[pc]] = pos;
            r->stack[sp++] = (uint16_t)(pc + 1);
            continue;
        }
        if (r->op[pc] == AL_RC_JMP) {
            if (r->mark[pc] == gen && r->walked[pc] == r->entered) continue;
            r->mark[pc] = gen;
            r->walked[pc] = r->entered;
            r->stack[sp++] = r->x[pc] < pc && r->mark[r->x[pc]] == gen ? r->y[r->x[pc]] : r->x[pc];
            continue;
        }
        if (r->mark[pc] == gen) {
            if (al_re_loop_at(r, pc)) r->stack[sp++] = r->y[pc];
            continue;
        }
        r->mark[pc] = gen;
        switch (r->op[pc]) {
        case AL_RC_SPLIT:
            if (al_re_loop_at(r, pc)) r->entered++;
            r->stack[sp++] = r->y[pc];
            for (j = 0; j < k; j++) cur[k + j] = cur[j];
            r->stack[sp++] = r->x[pc];
            break;
        case AL_RC_BOL: if (pos == 0) r->stack[sp++] = (uint16_t)(pc + 1); break;
        case AL_RC_EOL: if (pos == len) r->stack[sp++] = (uint16_t)(pc + 1); break;
        default:
            lpc[ln] = (uint16_t)pc;
            lstart[ln] = start;
            for (j = 0; j < k; j++) lcaps[(size_t)ln * (size_t)k + j] = cur[j];
            ln++;
        }
    }
    return ln;
}

/* Runs the program of r, compiled with captures, on s as al_re_run does from begin: whether it matches, and where the
   match and each group that captures start and end, in *from, *to and the 2 * r->groups words at *caps (UINT32_MAX for
   a group that took no part). buf holds AL_RE_CAPS_WORDS(2 * r->groups) words at least (see Regex.captures). */
static int al_re_captures(al_re *r, const uint8_t *s, uint32_t len, uint32_t begin, uint32_t *buf, uint32_t *from, uint32_t *to,
                          uint32_t **caps) {
    int k = 2 * r->groups, j;
    uint16_t *cpc = r->cpc, *npc = r->npc, *tp;
    uint32_t *cstart = r->cstart, *nstart = r->nstart, *ts;
    uint32_t *scaps = buf, *ccaps = buf + (size_t)(2 * AL_RE_PROGRAM + 1) * (size_t)k;
    uint32_t *ncaps = ccaps + (size_t)AL_RE_PROGRAM * (size_t)k, *best = ncaps + (size_t)AL_RE_PROGRAM * (size_t)k, *tc;
    uint32_t none[2 * AL_RE_GROUPS];
    uint32_t cn = 0, pos, i;
    int matched = 0;
    for (j = 0; j < k; j++) none[j] = UINT32_MAX;
    for (i = 0; i < (uint32_t)r->n; i++) r->mark[i] = r->walked[i] = 0;
    r->entered = 0;
    *caps = best;
    for (pos = begin; pos <= len; pos++) {
        uint32_t nn = 0;
        if (!matched) cn = al_re_add_caps(r, cpc, cstart, ccaps, cn, 0, pos, none, scaps, k, pos, len);
        if (cn == 0) {
            if (matched) break;
            continue;
        }
        for (i = 0; i < cn; i++) {
            int pc = cpc[i], next = -1;
            int c = pos < len ? s[pos] : -1;
            switch (r->op[pc]) {
            case AL_RC_MATCH:
                *from = cstart[i];
                *to = pos;
                for (j = 0; j < k; j++) best[j] = ccaps[(size_t)i * (size_t)k + j];
                matched = 1;
                i = cn;
                break;
            case AL_RC_CHAR:
                if (c == r->x[pc]) next = pc + 1;
                break;
            case AL_RC_ANY:
                if (c >= 0 && c != '\n') next = pc + 1;
                break;
            default:
                if (c >= 0 && ((r->classes[r->x[pc]][c >> 6] >> (c & 63)) & 1)) next = pc + 1;
            }
            if (next >= 0) {
                nn = al_re_add_caps(r, npc, nstart, ncaps, nn, next, cstart[i], ccaps + (size_t)i * (size_t)k, scaps, k, pos + 1, len);
            }
        }
        tp = cpc; cpc = npc; npc = tp;
        ts = cstart; cstart = nstart; nstart = ts;
        tc = ccaps; ccaps = ncaps; ncaps = tc;
        cn = nn;
        if (matched && cn == 0) break;
    }
    return matched;
}

/*
 * JSON text read as a value of an ALang type: from_json, and fn main(input: T). The generated al_json_ functions of
 * each type call these; together they accept exactly the text that the interpreter's Json.parse and
 * JsonValues.fromJson accept (as tool arguments), and give the same values. Each returns 1, or 0 when the text is
 * not that type's JSON, which is all either backend says about it.
 */
typedef struct {
    const uint8_t *s;
    uint32_t n, pos;
} al_json;

static uint32_t al_utf8_next(const uint8_t *s, uint32_t n, uint32_t i, uint32_t *len, int *ok);

static void al_json_ws(al_json *j) {
    while (j->pos < j->n && (j->s[j->pos] == ' ' || j->s[j->pos] == '\t' || j->s[j->pos] == '\n' || j->s[j->pos] == '\r')) {
        j->pos++;
    }
}

/* The next byte after any whitespace, or -1 at the end. */
static int al_json_peek(al_json *j) {
    al_json_ws(j);
    return j->pos < j->n ? j->s[j->pos] : -1;
}

/* Consumes c after any whitespace; 0 if it is not next. */
static int al_json_eat(al_json *j, int c) {
    if (al_json_peek(j) != c) return 0;
    j->pos++;
    return 1;
}

static int al_json_word(al_json *j, const char *w) {
    uint32_t i;
    al_json_ws(j);
    for (i = 0; w[i] != 0; i++) {
        if (j->pos + i >= j->n || j->s[j->pos + i] != (uint8_t)w[i]) return 0;
    }
    j->pos += i;
    return 1;
}

static int al_json_bool(al_json *j, bool *out) {
    if (al_json_word(j, "true")) {
        *out = true;
        return 1;
    }
    if (al_json_word(j, "false")) {
        *out = false;
        return 1;
    }
    return 0;
}

static int al_json_hex4(al_json *j, uint32_t *u) {
    uint32_t k, v = 0;
    if (j->pos + 4 > j->n) return 0;
    for (k = 0; k < 4; k++) {
        int c = j->s[j->pos + k], d;
        if (c >= '0' && c <= '9') d = c - '0';
        else if (c >= 'a' && c <= 'f') d = c - 'a' + 10;
        else if (c >= 'A' && c <= 'F') d = c - 'A' + 10;
        else return 0;
        v = v * 16u + (uint32_t)d;
    }
    j->pos += 4;
    *u = v;
    return 1;
}

/* Appends code point cp in UTF-8 to b, whose capacity is cap; 0 if it does not fit. */
static int al_json_put_cp(uint8_t *b, uint32_t *len, uint32_t cap, uint32_t cp) {
    uint8_t t[4];
    uint32_t n, i;
    if (cp < 0x80) {
        t[0] = (uint8_t)cp;
        n = 1;
    } else if (cp < 0x800) {
        t[0] = (uint8_t)(0xC0 | (cp >> 6));
        t[1] = (uint8_t)(0x80 | (cp & 0x3F));
        n = 2;
    } else if (cp < 0x10000) {
        t[0] = (uint8_t)(0xE0 | (cp >> 12));
        t[1] = (uint8_t)(0x80 | ((cp >> 6) & 0x3F));
        t[2] = (uint8_t)(0x80 | (cp & 0x3F));
        n = 3;
    } else {
        t[0] = (uint8_t)(0xF0 | (cp >> 18));
        t[1] = (uint8_t)(0x80 | ((cp >> 12) & 0x3F));
        t[2] = (uint8_t)(0x80 | ((cp >> 6) & 0x3F));
        t[3] = (uint8_t)(0x80 | (cp & 0x3F));
        n = 4;
    }
    if (*len + n > cap) return 0;
    for (i = 0; i < n; i++) b[(*len)++] = t[i];
    return 1;
}

/* A JSON string into b, of capacity cap, as UTF-8; 0 for bad text, or for one longer than cap bytes. */
static int al_json_str(al_json *j, uint8_t *b, uint32_t *len, uint32_t cap) {
    *len = 0;
    if (!al_json_eat(j, '"')) return 0;
    for (;;) {
        int c;
        if (j->pos >= j->n) return 0;
        c = j->s[j->pos];
        if (c == '"') {
            j->pos++;
            return 1;
        }
        if (c < 0x20) return 0;
        if (c == '\\') {
            int e;
            uint32_t u, lo;
            if (j->pos + 1 >= j->n) return 0;
            e = j->s[j->pos + 1];
            j->pos += 2;
            switch (e) {
            case '"': case '\\': case '/': u = (uint32_t)e; break;
            case 'b': u = 8; break;
            case 'f': u = 12; break;
            case 'n': u = 10; break;
            case 'r': u = 13; break;
            case 't': u = 9; break;
            case 'u':
                if (!al_json_hex4(j, &u)) return 0;
                if (u >= 0xD800 && u <= 0xDBFF) {
                    if (j->pos + 2 > j->n || j->s[j->pos] != '\\' || j->s[j->pos + 1] != 'u') return 0;
                    j->pos += 2;
                    if (!al_json_hex4(j, &lo) || lo < 0xDC00 || lo > 0xDFFF) return 0;
                    u = 0x10000 + ((u - 0xD800) << 10) + (lo - 0xDC00);
                } else if (u >= 0xDC00 && u <= 0xDFFF) {
                    return 0;
                }
                break;
            default: return 0;
            }
            if (!al_json_put_cp(b, len, cap, u)) return 0;
            continue;
        }
        if (c < 0x80) {
            if (*len >= cap) return 0;
            b[(*len)++] = (uint8_t)c;
            j->pos++;
        } else {
            uint32_t n, i;
            int ok;
            (void)al_utf8_next(j->s, j->n, j->pos, &n, &ok);
            if (!ok || *len + n > cap) return 0;
            for (i = 0; i < n; i++) b[(*len)++] = j->s[j->pos + i];
            j->pos += n;
        }
    }
}

/*
 * A JSON number, read as the interpreter's Json.parse reads one: its sign, where its integer and fraction digits
 * are, and its exponent. A number with a fraction or an exponent is a BigDecimal there, whose exponent and scale
 * must fit an int; 0 for any other text.
 */
typedef struct {
    int neg, decimal;
    uint32_t is, ie, fs, fe;
    int64_t exp;
} al_jnum;

static int al_json_num(al_json *j, al_jnum *x) {
    const uint8_t *s = j->s;
    uint32_t n = j->n;
    al_json_ws(j);
    x->neg = j->pos < n && s[j->pos] == '-';
    if (x->neg) j->pos++;
    x->decimal = 0;
    x->exp = 0;
    x->is = j->pos;
    if (j->pos < n && s[j->pos] == '0') {
        j->pos++;
        if (j->pos < n && s[j->pos] >= '0' && s[j->pos] <= '9') return 0;
    } else {
        if (j->pos >= n || s[j->pos] < '0' || s[j->pos] > '9') return 0;
        while (j->pos < n && s[j->pos] >= '0' && s[j->pos] <= '9') j->pos++;
    }
    x->ie = j->pos;
    x->fs = x->fe = j->pos;
    if (j->pos < n && s[j->pos] == '.') {
        x->decimal = 1;
        j->pos++;
        x->fs = j->pos;
        if (j->pos >= n || s[j->pos] < '0' || s[j->pos] > '9') return 0;
        while (j->pos < n && s[j->pos] >= '0' && s[j->pos] <= '9') j->pos++;
        x->fe = j->pos;
    }
    if (j->pos < n && (s[j->pos] == 'e' || s[j->pos] == 'E')) {
        int eneg = 0;
        int64_t e = 0;
        x->decimal = 1;
        j->pos++;
        if (j->pos < n && (s[j->pos] == '+' || s[j->pos] == '-')) eneg = s[j->pos++] == '-';
        if (j->pos >= n || s[j->pos] < '0' || s[j->pos] > '9') return 0;
        while (j->pos < n && s[j->pos] >= '0' && s[j->pos] <= '9') {
            if (e <= 2147483647) e = e * 10 + (s[j->pos] - '0');
            j->pos++;
        }
        /* The exponent of a BigDecimal is at most Integer.MAX_VALUE either way, and so is its scale. */
        if (e > 2147483647) return 0;
        x->exp = eneg ? -e : e;
        if ((int64_t)(x->fe - x->fs) - x->exp > 2147483647 || (int64_t)(x->fe - x->fs) - x->exp < -2147483647 - 1) return 0;
    }
    return 1;
}

/* The k-th digit of the number's digits, its integer digits then its fraction digits. */
static int al_jnum_digit(const al_json *j, const al_jnum *x, uint64_t k) {
    uint64_t il = x->ie - x->is;
    return k < il ? j->s[x->is + k] - '0' : j->s[x->fs + (k - il)] - '0';
}

/*
 * The number as an integer whose magnitude is at most max (or with neg_ok, a negative one of magnitude at most
 * max_neg), as JsonValues.fromJson takes one: a BigDecimal with no fraction left once its exponent applies, and no
 * more than 20 integer digits. Sets *mag and *neg; 0 if it is no such integer.
 */
static int al_jnum_int(const al_json *j, const al_jnum *x, uint64_t max, uint64_t max_neg, uint64_t *mag, int *neg) {
    uint64_t total = (uint64_t)(x->ie - x->is) + (x->fe - x->fs), first = 0, k;
    int64_t int_digits;
    uint64_t m = 0;
    while (first < total && al_jnum_digit(j, x, first) == 0) first++;
    *neg = 0;
    *mag = 0;
    if (first == total) return 1;
    /* precision - scale: the digits of the unscaled value, from its first that is not 0, less those after the point. */
    int_digits = (int64_t)(total - first) - ((int64_t)(x->fe - x->fs) - x->exp);
    if (int_digits > 20 || int_digits <= 0) return 0;
    for (k = 0; k < (uint64_t)int_digits; k++) {
        int d = first + k < total ? al_jnum_digit(j, x, first + k) : 0;
        if (m > (UINT64_MAX - (uint64_t)d) / 10u) return 0;
        m = m * 10u + (uint64_t)d;
    }
    for (k = first + (uint64_t)int_digits; k < total; k++) {
        if (al_jnum_digit(j, x, k) != 0) return 0;
    }
    if (x->neg ? m > max_neg : m > max) return 0;
    *mag = m;
    *neg = x->neg;
    return 1;
}

/* The decimal of a number being converted to a float: up to 800 significant digits (Go's strconv algorithm). */
typedef struct {
    uint8_t d[800];
    int nd, dp, trunc;
} al_dec;

static void al_dec_trim(al_dec *a) {
    while (a->nd > 0 && a->d[a->nd - 1] == 0) a->nd--;
    if (a->nd == 0) a->dp = 0;
}

/* a * 2^k, 0 < k <= 59. */
static void al_dec_lshift(al_dec *a, int k) {
    uint8_t t[820];
    int w = 820, r, delta, i;
    uint64_t n = 0;
    for (r = a->nd - 1; r >= 0; r--) {
        n += (uint64_t)a->d[r] << k;
        t[--w] = (uint8_t)(n % 10u);
        n /= 10u;
    }
    while (n > 0) {
        t[--w] = (uint8_t)(n % 10u);
        n /= 10u;
    }
    delta = (820 - w) - a->nd;
    a->nd = 820 - w;
    if (a->nd > 800) {
        for (i = 800; i < a->nd; i++) {
            if (t[w + i] != 0) a->trunc = 1;
        }
        a->nd = 800;
    }
    for (i = 0; i < a->nd; i++) a->d[i] = t[w + i];
    a->dp += delta;
    al_dec_trim(a);
}

/* a / 2^k, 0 < k <= 59, as Go's rightShift. */
static void al_dec_rshift(al_dec *a, int k) {
    int r = 0, w = 0;
    uint64_t n = 0, mask = ((uint64_t)1 << k) - 1;
    for (; (n >> k) == 0; r++) {
        if (r >= a->nd) {
            if (n == 0) {
                a->nd = 0;
                return;
            }
            while ((n >> k) == 0) {
                n *= 10u;
                r++;
            }
            break;
        }
        n = n * 10u + a->d[r];
    }
    a->dp -= r - 1;
    for (; r < a->nd; r++) {
        uint64_t dig = n >> k;
        n &= mask;
        a->d[w++] = (uint8_t)dig;
        n = n * 10u + a->d[r];
    }
    while (n > 0) {
        uint64_t dig = n >> k;
        n &= mask;
        if (w < 800) a->d[w++] = (uint8_t)dig;
        else if (dig > 0) a->trunc = 1;
        n *= 10u;
    }
    a->nd = w;
    al_dec_trim(a);
}

static void al_dec_shift(al_dec *a, int k) {
    if (a->nd == 0) return;
    while (k > 59) {
        al_dec_lshift(a, 59);
        k -= 59;
    }
    while (k < -59) {
        al_dec_rshift(a, 59);
        k += 59;
    }
    if (k > 0) al_dec_lshift(a, k);
    else if (k < 0) al_dec_rshift(a, -k);
}

static int al_dec_round_up(const al_dec *a, int nd) {
    if (nd < 0 || nd >= a->nd) return 0;
    if (a->d[nd] == 5 && nd + 1 == a->nd) {
        if (a->trunc) return 1;
        return nd > 0 && (a->d[nd - 1] % 2) == 1;
    }
    return a->d[nd] >= 5;
}

static uint64_t al_dec_integer(const al_dec *a) {
    int i;
    uint64_t n = 0;
    if (a->dp > 20) return UINT64_MAX;
    for (i = 0; i < a->dp && i < a->nd; i++) n = n * 10u + a->d[i];
    for (; i < a->dp; i++) n *= 10u;
    if (al_dec_round_up(a, a->dp)) n++;
    return n;
}

/* The bits of the float nearest a (mantbits 52, expbits 11, bias -1023 for f64; 23, 8, -127 for f32); *inf when
   it overflows. */
static uint64_t al_dec_bits(al_dec *a, int mantbits, int expbits, int bias, int *inf) {
    static const int powtab[9] = {1, 3, 6, 9, 13, 16, 19, 23, 26};
    int exp = 0;
    uint64_t mant;
    *inf = 0;
    if (a->nd == 0 || a->dp < -330) {
        mant = 0;
        exp = bias;
    } else if (a->dp > 310) {
        *inf = 1;
        return 0;
    } else {
        while (a->dp > 0) {
            int n = a->dp >= 9 ? 27 : powtab[a->dp];
            al_dec_shift(a, -n);
            exp += n;
        }
        while (a->dp < 0 || (a->dp == 0 && a->d[0] < 5)) {
            int n = -a->dp >= 9 ? 27 : powtab[-a->dp];
            al_dec_shift(a, n);
            exp -= n;
        }
        exp--;
        if (exp < bias + 1) {
            int n = bias + 1 - exp;
            al_dec_shift(a, -n);
            exp += n;
        }
        if (exp - bias >= (1 << expbits) - 1) {
            *inf = 1;
            return 0;
        }
        al_dec_shift(a, 1 + mantbits);
        mant = al_dec_integer(a);
        if (mant == (uint64_t)2 << mantbits) {
            mant >>= 1;
            exp++;
            if (exp - bias >= (1 << expbits) - 1) {
                *inf = 1;
                return 0;
            }
        }
        if ((mant & ((uint64_t)1 << mantbits)) == 0) exp = bias;
    }
    return (mant & (((uint64_t)1 << mantbits) - 1)) | ((uint64_t)((exp - bias) & ((1 << expbits) - 1)) << mantbits);
}

/*
 * The number as the nearest f64 (or with f32, the nearest f32, rounded once), as BigDecimal and BigInteger
 * convert: 0 if it is too large for the type. -0.0 only for a number with a fraction or exponent, which
 * Json.parse reads as a negative zero.
 */
static int al_jnum_float(const al_json *j, const al_jnum *x, int f32, double *out) {
    al_dec a;
    uint64_t total = (uint64_t)(x->ie - x->is) + (x->fe - x->fs), first = 0, k;
    uint64_t bits;
    int64_t dp;
    int inf;
    while (first < total && al_jnum_digit(j, x, first) == 0) first++;
    if (first == total) {
        *out = x->neg && x->decimal ? -0.0 : 0.0;
        return 1;
    }
    a.nd = 0;
    a.trunc = 0;
    for (k = first; k < total; k++) {
        int d = al_jnum_digit(j, x, k);
        if (a.nd < 800) a.d[a.nd++] = (uint8_t)d;
        else if (d != 0) a.trunc = 1;
    }
    dp = (int64_t)(x->ie - x->is) - (int64_t)first + x->exp;
    if (dp > 100000) dp = 100000;
    if (dp < -100000) dp = -100000;
    a.dp = (int)dp;
    al_dec_trim(&a);
    if (f32) {
        union { uint32_t u; float f; } b32;
        bits = al_dec_bits(&a, 23, 8, -127, &inf);
        if (inf) return 0;
        b32.u = (uint32_t)bits | (x->neg ? 0x80000000u : 0u);
        *out = (double)b32.f;
    } else {
        union { uint64_t u; double d; } b64;
        bits = al_dec_bits(&a, 52, 11, -1023, &inf);
        if (inf) return 0;
        b64.u = bits | (x->neg ? (uint64_t)1 << 63 : 0);
        *out = b64.d;
    }
    return 1;
}

/* The JSON of a key of a struct or variant: its name, of at most cap bytes (a longer one names none). */
static int al_json_key(al_json *j, uint8_t *b, uint32_t *len, uint32_t cap) {
    return al_json_str(j, b, len, cap);
}

static int al_json_name_is(const uint8_t *b, uint32_t len, const char *name) {
    uint32_t i;
    for (i = 0; i < len; i++) {
        if (name[i] == 0 || name[i] != (char)b[i]) return 0;
    }
    return name[len] == 0;
}

/* Whether nothing but whitespace is left. */
static int al_json_end(al_json *j) {
    return al_json_peek(j) < 0;
}

/* isqrt: the largest r with r * r <= n, digit by digit, two bits at a time, as the interpreter does. */
/* Dates in the Gregorian calendar, years 1 to 9999, as days since 1970-01-01, as the interpreter's Stdlib counts them. */
static int al_date_exists(int64_t y, int64_t m, int64_t d) {
    int leap;
    int64_t days;
    if (y < 1 || y > 9999 || m < 1 || m > 12 || d < 1) return 0;
    leap = y % 4 == 0 && (y % 100 != 0 || y % 400 == 0);
    days = m == 2 ? (leap ? 29 : 28) : (m == 4 || m == 6 || m == 9 || m == 11) ? 30 : 31;
    return d <= days;
}

static int64_t al_days_of(int64_t y, int64_t m, int64_t d) {
    int64_t era, yoe, doy, doe;
    y -= m <= 2 ? 1 : 0;
    era = y / 400;
    yoe = y - era * 400;
    doy = (153 * (m > 2 ? m - 3 : m + 9) + 2) / 5 + d - 1;
    doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    return era * 146097 + doe - 719468;
}

static int64_t al_days_from_date(int64_t y, int64_t m, int64_t d, int line, int col) {
    if (!al_date_exists(y, m, d)) {
        al_out e = al_trap_begin("R0013");
        AL_PUTS(&e, "days_from_date() needs a date that exists, in the years 1 to 9999, found year ");
        al_fmt_i64(&e, y);
        AL_PUTS(&e, ", month ");
        al_fmt_i64(&e, m);
        AL_PUTS(&e, ", day ");
        al_fmt_i64(&e, d);
        al_trap_end(&e, line, col);
    }
    return al_days_of(y, m, d);
}

static void al_date_from_days(int64_t z, int64_t *y, int64_t *m, int64_t *d, int line, int col) {
    int64_t era, doe, yoe, doy, mp;
    if (z < -719162 || z > 2932896) {
        al_out e = al_trap_begin("R0013");
        AL_PUTS(&e, "date_from_days() needs -719162 to 2932896 days, the years 1 to 9999, found ");
        al_fmt_i64(&e, z);
        al_trap_end(&e, line, col);
    }
    z += 719468;
    era = z / 146097;
    doe = z - era * 146097;
    yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    mp = (5 * doy + 2) / 153;
    *d = doy - (153 * mp + 2) / 5 + 1;
    *m = mp < 10 ? mp + 3 : mp - 9;
    *y = yoe + era * 400 + (*m <= 2 ? 1 : 0);
}

static int64_t al_weekday(int64_t z) {
    int64_t r = z % 7;
    if (r < 0) r += 7;
    return (r + 3) % 7 + 1;
}

/* parse_date: YYYY-MM-DD, a date that exists. */
static int al_parse_date(const uint8_t *b, uint32_t n, int64_t *out) {
    int64_t parts[3] = {0, 0, 0};
    static const int from[3] = {0, 5, 8}, to[3] = {4, 7, 10};
    int p, i;
    if (n != 10 || b[4] != '-' || b[7] != '-') return 0;
    for (p = 0; p < 3; p++) {
        for (i = from[p]; i < to[p]; i++) {
            if (b[i] < '0' || b[i] > '9') return 0;
            parts[p] = parts[p] * 10 + (b[i] - '0');
        }
    }
    if (!al_date_exists(parts[0], parts[1], parts[2])) return 0;
    *out = al_days_of(parts[0], parts[1], parts[2]);
    return 1;
}

/* ---------------------------------------------------------------- encodings and digests */

/* group_digits(): the magnitude mag after a - if neg, with sep between groups of three digits from the right. */
static void al_fmt_group(al_out *o, uint64_t mag, int neg, const uint8_t *sep, uint32_t seplen) {
    uint8_t d[20];
    uint32_t n = 0, i;
    if (neg) AL_PUTS(o, "-");
    do {
        d[19 - n] = (uint8_t)('0' + mag % 10);
        mag /= 10;
        n++;
    } while (mag != 0);
    for (i = 0; i < n; i++) {
        if (i > 0 && (n - i) % 3 == 0) al_put(o, sep, seplen);
        al_put(o, d + 20 - n + i, 1);
    }
}

static const char al_b64_chars[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/* base64 of d in the 64 characters chars: padded with = to whole groups of 4, or (url) without the padding. */
static void al_fmt_b64(al_out *o, const uint8_t *d, uint32_t n, const char *chars, int url) {
    uint32_t i;
    for (i = 0; i < n; i += 3) {
        uint32_t k = n - i < 3 ? n - i : 3;
        uint32_t v = (uint32_t)d[i] << 16 | (k > 1 ? (uint32_t)d[i + 1] << 8 : 0u) | (k > 2 ? (uint32_t)d[i + 2] : 0u);
        uint8_t q[4];
        q[0] = (uint8_t)chars[v >> 18 & 63u];
        q[1] = (uint8_t)chars[v >> 12 & 63u];
        q[2] = k > 1 ? (uint8_t)chars[v >> 6 & 63u] : (uint8_t)'=';
        q[3] = k > 2 ? (uint8_t)chars[v & 63u] : (uint8_t)'=';
        al_put(o, q, url ? k + 1 : 4);
    }
}

static void al_fmt_base64(al_out *o, const uint8_t *d, uint32_t n) {
    al_fmt_b64(o, d, n, al_b64_chars, 0);
}

static int al_sextet(uint8_t c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+') return 62;
    if (c == '/') return 63;
    return -1;
}

/* base64_decode(): 1 and the bytes in out, or 0 for text that is not Base64. out holds 3 * (n / 4) bytes. */
static int al_b64_decode(uint8_t *out, uint32_t *len, const uint8_t *s, uint32_t n) {
    uint32_t i, w = 0;
    if (n % 4 != 0) return 0;
    for (i = 0; i < n; i += 4) {
        int last = i + 4 == n, pad = 0, j;
        uint32_t v = 0;
        for (j = 0; j < 4; j++) {
            int x;
            if (s[i + j] == '=' && last && j >= 2) {
                pad++;
                v <<= 6;
                continue;
            }
            x = al_sextet(s[i + j]);
            if (x < 0 || pad > 0) return 0;
            v = v << 6 | (uint32_t)x;
        }
        out[w++] = (uint8_t)(v >> 16);
        if (pad < 2) out[w++] = (uint8_t)(v >> 8);
        if (pad < 1) out[w++] = (uint8_t)v;
    }
    *len = w;
    return 1;
}

static void al_fmt_hex(al_out *o, const uint8_t *d, uint32_t n) {
    uint32_t i;
    for (i = 0; i < n; i++) {
        uint8_t q[2];
        al_hex_into(q, d + i, 1);
        al_put(o, q, 2);
    }
}

static int al_hex_digit(uint8_t c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

/* hex_decode(): 1 and the bytes in out (n / 2 of them), or 0 for an odd length or a character that is no digit. */
static int al_hex_decode(uint8_t *out, uint32_t *len, const uint8_t *s, uint32_t n) {
    uint32_t i;
    if (n % 2 != 0) return 0;
    for (i = 0; i < n / 2; i++) {
        int hi = al_hex_digit(s[2 * i]), lo = al_hex_digit(s[2 * i + 1]);
        if (hi < 0 || lo < 0) return 0;
        out[i] = (uint8_t)(hi << 4 | lo);
    }
    *len = n / 2;
    return 1;
}

static void al_fmt_url(al_out *o, const uint8_t *d, uint32_t n) {
    static const char hex[] = "0123456789ABCDEF";
    uint32_t i;
    for (i = 0; i < n; i++) {
        uint8_t c = d[i];
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_'
            || c == '~') {
            al_put(o, &c, 1);
        } else {
            uint8_t q[3];
            q[0] = '%';
            q[1] = (uint8_t)hex[c >> 4];
            q[2] = (uint8_t)hex[c & 15u];
            al_put(o, q, 3);
        }
    }
}

/* url_decode(): 1 and the bytes in out (at most n), or 0 if a % is not followed by two hexadecimal digits. */
static int al_url_decode(uint8_t *out, uint32_t *len, const uint8_t *s, uint32_t n) {
    uint32_t i, w = 0;
    for (i = 0; i < n; i++) {
        int hi, lo;
        if (s[i] != '%') {
            out[w++] = s[i];
            continue;
        }
        if (i + 2 >= n) return 0;
        hi = al_hex_digit(s[i + 1]);
        lo = al_hex_digit(s[i + 2]);
        if (hi < 0 || lo < 0) return 0;
        out[w++] = (uint8_t)(hi << 4 | lo);
        i += 2;
    }
    *len = w;
    return 1;
}

static uint32_t al_ror32(uint32_t x, int n) {
    return x >> n | x << (32 - n);
}

static void al_sha256_block(uint32_t h[8], const uint8_t *p) {
    static const uint32_t k[64] = {
        0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
        0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
        0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
        0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
        0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
        0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
        0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
        0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u};
    uint32_t w[64], a, b, c, d, e, f, g, hh;
    int i;
    for (i = 0; i < 16; i++) {
        w[i] = (uint32_t)p[4 * i] << 24 | (uint32_t)p[4 * i + 1] << 16 | (uint32_t)p[4 * i + 2] << 8 | (uint32_t)p[4 * i + 3];
    }
    for (i = 16; i < 64; i++) {
        uint32_t s0 = al_ror32(w[i - 15], 7) ^ al_ror32(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = al_ror32(w[i - 2], 17) ^ al_ror32(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    a = h[0]; b = h[1]; c = h[2]; d = h[3]; e = h[4]; f = h[5]; g = h[6]; hh = h[7];
    for (i = 0; i < 64; i++) {
        uint32_t t1 = hh + (al_ror32(e, 6) ^ al_ror32(e, 11) ^ al_ror32(e, 25)) + ((e & f) ^ (~e & g)) + k[i] + w[i];
        uint32_t t2 = (al_ror32(a, 2) ^ al_ror32(a, 13) ^ al_ror32(a, 22)) + ((a & b) ^ (a & c) ^ (b & c));
        hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
    }
    h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
}

/* The SHA-256 digest of pn bytes (a multiple of 64) and then n more, as 32 bytes in out. */
static void al_sha256_raw(uint8_t *out, const uint8_t *pre, uint32_t pn, const uint8_t *d, uint32_t n) {
    uint32_t h[8] = {0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au, 0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u};
    uint8_t last[128];
    uint32_t i, rest, total;
    uint64_t bits = ((uint64_t)pn + n) * 8u;
    for (i = 0; i < pn; i += 64) al_sha256_block(h, pre + i);
    for (i = 0; i + 64 <= n; i += 64) al_sha256_block(h, d + i);
    rest = n - i;
    for (total = 0; total < 128; total++) last[total] = 0;
    for (total = 0; total < rest; total++) last[total] = d[i + total];
    last[rest] = 0x80;
    total = rest + 9 <= 64 ? 64 : 128;
    for (i = 0; i < 8; i++) last[total - 1 - i] = (uint8_t)(bits >> (8 * i));
    al_sha256_block(h, last);
    if (total == 128) al_sha256_block(h, last + 64);
    for (i = 0; i < 32; i++) out[i] = (uint8_t)(h[i / 4] >> (24 - 8 * (i % 4)));
}

/* sha256(): the digest of n bytes as 64 lowercase hexadecimal digits in out. */
static void al_sha256_hex(uint8_t *out, const uint8_t *d, uint32_t n) {
    uint8_t raw[32];
    al_sha256_raw(raw, 0, 0, d, n);
    al_hex_into(out, raw, 32);
}

/* hmac_sha256(): the HMAC-SHA256 (RFC 2104) of n bytes under a key of kn bytes, as 64 lowercase hexadecimal digits. */
static void al_hmac_sha256_hex(uint8_t *out, const uint8_t *key, uint32_t kn, const uint8_t *d, uint32_t n) {
    uint8_t k[64], pad[64], inner[32], mac[32];
    uint32_t i;
    for (i = 0; i < 64; i++) k[i] = 0;
    if (kn > 64) al_sha256_raw(k, 0, 0, key, kn);
    else for (i = 0; i < kn; i++) k[i] = key[i];
    for (i = 0; i < 64; i++) pad[i] = (uint8_t)(k[i] ^ 0x36u);
    al_sha256_raw(inner, pad, 64u, d, n);
    for (i = 0; i < 64; i++) pad[i] = (uint8_t)(k[i] ^ 0x5cu);
    al_sha256_raw(mac, pad, 64u, inner, 32u);
    al_hex_into(out, mac, 32);
}

/*
 * secret_eq(): whether two byte strings are equal, visiting every byte up to the longer length whatever the first
 * difference is, so that the time taken depends on the lengths only.
 */
static int al_secret_eq(const uint8_t *a, uint32_t an, const uint8_t *b, uint32_t bn) {
    volatile uint32_t diff = an ^ bn;
    uint32_t i, n = an > bn ? an : bn;
    for (i = 0; i < n; i++) diff |= (uint32_t)((i < an ? a[i] : 0u) ^ (i < bn ? b[i] : 0u));
    return diff == 0u;
}

/* crc32(): the reflected CRC-32 of zlib (polynomial 0xEDB88320), bit by bit. */
static uint32_t al_crc32(const uint8_t *d, uint32_t n) {
    uint32_t c = 0xFFFFFFFFu, i;
    int k;
    for (i = 0; i < n; i++) {
        c ^= d[i];
        for (k = 0; k < 8; k++) c = c & 1u ? c >> 1 ^ 0xEDB88320u : c >> 1;
    }
    return c ^ 0xFFFFFFFFu;
}

/* ---------------------------------------------------------------- more dates */

static int al_is_leap_year(int64_t y) {
    return y % 4 == 0 && (y % 100 != 0 || y % 400 == 0);
}

static int64_t al_month_days(int64_t y, int64_t m) {
    return m == 2 ? (al_is_leap_year(y) ? 29 : 28) : (m == 4 || m == 6 || m == 9 || m == 11) ? 30 : 31;
}

static int64_t al_days_in_month(int64_t y, int64_t m, int line, int col) {
    if (m < 1 || m > 12) {
        al_out e = al_trap_begin("R0013");
        AL_PUTS(&e, "days_in_month() needs a month from 1 to 12, found ");
        al_fmt_i64(&e, m);
        al_trap_end(&e, line, col);
    }
    return al_month_days(y, m);
}

static void al_days_range_trap(const char *fn, int64_t z, int line, int col) {
    al_out e = al_trap_begin("R0013");
    al_puts_c(&e, fn);
    AL_PUTS(&e, "() needs -719162 to 2932896 days, the years 1 to 9999, found ");
    al_fmt_i64(&e, z);
    al_trap_end(&e, line, col);
}

static int64_t al_add_months(int64_t z, int64_t n, int line, int col) {
    int64_t y, m, d, t, ny, nm, md;
    if (z < -719162 || z > 2932896) al_days_range_trap("add_months", z, line, col);
    al_date_from_days(z, &y, &m, &d, line, col);
    ny = 0;
    nm = 1;
    if (n <= 120000 && n >= -120000) {
        t = y * 12 + m - 1 + n;
        ny = t / 12 - (t % 12 < 0 ? 1 : 0);
        nm = t - ny * 12 + 1;
    }
    if (ny < 1 || ny > 9999) {
        al_out e = al_trap_begin("R0013");
        AL_PUTS(&e, "add_months() of ");
        al_fmt_i64(&e, n);
        AL_PUTS(&e, " months leaves the years 1 to 9999");
        al_trap_end(&e, line, col);
    }
    md = al_month_days(ny, nm);
    return al_days_of(ny, nm, d < md ? d : md);
}

static void al_digits(uint8_t *out, int64_t v, int width) {
    int i;
    for (i = width - 1; i >= 0; i--) {
        out[i] = (uint8_t)('0' + v % 10);
        v /= 10;
    }
}

/* format_date(): YYYY-MM-DD into out, 10 bytes. */
static void al_format_date(uint8_t *out, int64_t z, int line, int col) {
    int64_t y, m, d;
    if (z < -719162 || z > 2932896) al_days_range_trap("format_date", z, line, col);
    al_date_from_days(z, &y, &m, &d, line, col);
    al_digits(out, y, 4);
    out[4] = '-';
    al_digits(out + 5, m, 2);
    out[7] = '-';
    al_digits(out + 8, d, 2);
}

/* format_datetime(): YYYY-MM-DDTHH:MM:SSZ into out, 20 bytes. */
static void al_format_datetime(uint8_t *out, int64_t t, int line, int col) {
    int64_t days, s;
    if (t < INT64_C(-62135596800) || t > INT64_C(253402300799)) {
        al_out e = al_trap_begin("R0013");
        AL_PUTS(&e, "format_datetime() needs -62135596800 to 253402300799 seconds, the years 1 to 9999, found ");
        al_fmt_i64(&e, t);
        al_trap_end(&e, line, col);
    }
    days = t / 86400 - (t % 86400 < 0 ? 1 : 0);
    s = t - days * 86400;
    al_format_date(out, days, line, col);
    out[10] = 'T';
    al_digits(out + 11, s / 3600, 2);
    out[13] = ':';
    al_digits(out + 14, s / 60 % 60, 2);
    out[16] = ':';
    al_digits(out + 17, s % 60, 2);
    out[19] = 'Z';
}

/* The number of the n digits at b[at], or -1 if one is not a digit or they run past len. */
static int64_t al_number_at(const uint8_t *b, uint32_t len, uint32_t at, uint32_t n) {
    int64_t v = 0;
    uint32_t i;
    if (at + n > len) return -1;
    for (i = at; i < at + n; i++) {
        if (b[i] < '0' || b[i] > '9') return -1;
        v = v * 10 + (b[i] - '0');
    }
    return v;
}

/* parse_datetime(): YYYY-MM-DD, T or a space, HH:MM[:SS[.fraction]], then Z, +HH:MM, -HH:MM or nothing. */
static int al_parse_datetime(const uint8_t *b, uint32_t n, int64_t *out) {
    int64_t days, h, mi, sec = 0, offset = 0;
    uint32_t at = 16;
    if (n < 16 || !al_parse_date(b, 10, &days)) return 0;
    if (b[10] != 'T' && b[10] != 't' && b[10] != ' ') return 0;
    h = al_number_at(b, n, 11, 2);
    if (h < 0 || h > 23 || b[13] != ':') return 0;
    mi = al_number_at(b, n, 14, 2);
    if (mi < 0 || mi > 59) return 0;
    if (at < n && b[at] == ':') {
        sec = al_number_at(b, n, at + 1, 2);
        if (sec < 0 || sec > 59) return 0;
        at += 3;
        if (at < n && b[at] == '.') {
            uint32_t from = ++at;
            while (at < n && b[at] >= '0' && b[at] <= '9') at++;
            if (at == from) return 0;
        }
    }
    if (at < n) {
        uint8_t z = b[at];
        if (z == 'Z' || z == 'z') {
            at++;
        } else if (z == '+' || z == '-') {
            int64_t oh = al_number_at(b, n, at + 1, 2), om;
            if (oh < 0 || oh > 23 || at + 3 >= n || b[at + 3] != ':') return 0;
            om = al_number_at(b, n, at + 4, 2);
            if (om < 0 || om > 59) return 0;
            offset = (z == '+' ? 1 : -1) * (oh * 3600 + om * 60);
            at += 6;
        } else {
            return 0;
        }
    }
    if (at != n) return 0;
    *out = days * 86400 + h * 3600 + mi * 60 + sec - offset;
    return 1;
}

static uint64_t al_isqrt(uint64_t n) {
    uint64_t rem = n, root = 0, bit = (uint64_t)1 << 62;
    while (bit > rem) bit >>= 2;
    while (bit != 0) {
        if (rem >= root + bit) {
            rem -= root + bit;
            root = (root >> 1) + bit;
        } else {
            root >>= 1;
        }
        bit >>= 2;
    }
    return root;
}

/* count_ones (op 0), leading_zeros (op 1) and trailing_zeros (op 2) of the low `bits` bits of u. */
static int64_t al_bits(uint64_t u, int bits, int op) {
    int64_t n = 0;
    int i;
    if (bits < 64) u &= ((uint64_t)1 << bits) - 1;
    if (op == 0) {
        while (u != 0) {
            n += (int64_t)(u & 1);
            u >>= 1;
        }
        return n;
    }
    if (op == 1) {
        for (i = bits - 1; i >= 0 && ((u >> i) & 1) == 0; i--) n++;
        return n;
    }
    for (i = 0; i < bits && ((u >> i) & 1) == 0; i++) n++;
    return n;
}

/* The low `bits` bits of u rotated left by s, 0 <= s < bits. */
static uint64_t al_rotl(uint64_t u, int bits, uint64_t s) {
    uint64_t mask = bits == 64 ? ~(uint64_t)0 : ((uint64_t)1 << bits) - 1;
    u &= mask;
    if (s == 0) return u;
    return ((u << s) | (u >> (bits - (int)s))) & mask;
}

/*
 * saturating_add, saturating_sub and saturating_mul (op 0, 1, 2) of two values of a signed type with limits
 * lo..hi: each test decides overflow without computing a result that could overflow int64_t.
 */
static int64_t al_sat_s(int64_t a, int64_t b, int op, int64_t lo, int64_t hi) {
    if (op == 0) {
        if (b > 0 && a > hi - b) return hi;
        if (b < 0 && a < lo - b) return lo;
        return a + b;
    }
    if (op == 1) {
        if (b < 0 && a > hi + b) return hi;
        if (b > 0 && a < lo + b) return lo;
        return a - b;
    }
    if (a == 0 || b == 0) return 0;
    if (a > 0) {
        if (b > 0) return a > hi / b ? hi : a * b;
        return b < lo / a ? lo : a * b;
    }
    if (b > 0) return a < lo / b ? lo : a * b;
    return b < hi / a ? hi : a * b;
}

static uint64_t al_sat_u(uint64_t a, uint64_t b, int op, uint64_t hi) {
    if (op == 0) return a > hi - b ? hi : a + b;
    if (op == 1) return a < b ? 0 : a - b;
    return a != 0 && b > hi / a ? hi : a * b;
}

/*
 * checked_add, checked_sub and checked_mul (op 0, 1, 2) of two values of a signed type with limits lo..hi: whether
 * the result fits, and then the result in *r. The tests are al_sat_s's, which never overflow int64_t.
 */
static bool al_checked_s(int64_t a, int64_t b, int op, int64_t lo, int64_t hi, int64_t *r) {
    if (op == 0) {
        if ((b > 0 && a > hi - b) || (b < 0 && a < lo - b)) return false;
    } else if (op == 1) {
        if ((b < 0 && a > hi + b) || (b > 0 && a < lo + b)) return false;
    } else if (a != 0 && b != 0) {
        if (a > 0 ? (b > 0 ? a > hi / b : b < lo / a) : (b > 0 ? a < lo / b : b < hi / a)) return false;
    }
    *r = op == 0 ? a + b : op == 1 ? a - b : a * b;
    return true;
}

static bool al_checked_u(uint64_t a, uint64_t b, int op, uint64_t hi, uint64_t *r) {
    if (op == 0 ? a > hi - b : op == 1 ? a < b : a != 0 && b > hi / a) return false;
    *r = op == 0 ? a + b : op == 1 ? a - b : a * b;
    return true;
}

/* (a * b) mod m for a, b < m: doubling and adding mod m, so that no step overflows 64 unsigned bits. */
static uint64_t al_mul_mod(uint64_t a, uint64_t b, uint64_t m) {
    uint64_t r = 0;
    while (b > 0) {
        if (b & 1u) r = r >= m - a ? r - (m - a) : r + a;
        a = a >= m - a ? a - (m - a) : a + a;
        b >>= 1;
    }
    return r;
}

static void al_mul_mod_trap(int neg, int64_t s, uint64_t u, int line, int col) {
    al_out e = al_trap_begin("R0013");
    AL_PUTS(&e, "mul_mod() needs a modulus above 0, found ");
    if (neg) al_fmt_i64(&e, s);
    else al_fmt_u64(&e, u);
    al_trap_end(&e, line, col);
}

/* mul_mod() of a signed type: a and b reduced to 0..m-1 first, as rem_euclid reduces them. */
static int64_t al_mul_mod_s(int64_t a, int64_t b, int64_t m, int line, int col) {
    int64_t ra, rb;
    if (m <= 0) al_mul_mod_trap(1, m, 0, line, col);
    ra = a % m;
    rb = b % m;
    if (ra < 0) ra += m;
    if (rb < 0) rb += m;
    return (int64_t)al_mul_mod((uint64_t)ra, (uint64_t)rb, (uint64_t)m);
}

static uint64_t al_mul_mod_u(uint64_t a, uint64_t b, uint64_t m, int line, int col) {
    if (m == 0) al_mul_mod_trap(0, 0, m, line, col);
    return al_mul_mod(a % m, b % m, m);
}

static void al_pow_mod_trap(const char *what, int neg, int64_t s, uint64_t u, int line, int col) {
    al_out e = al_trap_begin("R0013");
    AL_PUTS(&e, "pow_mod() needs ");
    al_puts_c(&e, what);
    AL_PUTS(&e, ", found ");
    if (neg) al_fmt_i64(&e, s);
    else al_fmt_u64(&e, u);
    al_trap_end(&e, line, col);
}

/* b^e mod m by squaring, for b < m; 1 % m when e is 0. */
static uint64_t al_pow_mod(uint64_t b, uint64_t e, uint64_t m) {
    uint64_t r = 1u % m;
    while (e > 0) {
        if (e & 1u) r = al_mul_mod(r, b, m);
        b = al_mul_mod(b, b, m);
        e >>= 1;
    }
    return r;
}

static int64_t al_pow_mod_s(int64_t b, int64_t e, int64_t m, int line, int col) {
    int64_t rb;
    if (e < 0) al_pow_mod_trap("an exponent >= 0", 1, e, 0, line, col);
    if (m <= 0) al_pow_mod_trap("a modulus above 0", 1, m, 0, line, col);
    rb = b % m;
    if (rb < 0) rb += m;
    return (int64_t)al_pow_mod((uint64_t)rb, (uint64_t)e, (uint64_t)m);
}

static uint64_t al_pow_mod_u(uint64_t b, uint64_t e, uint64_t m, int line, int col) {
    if (m == 0) al_pow_mod_trap("a modulus above 0", 0, 0, m, line, col);
    return al_pow_mod(b % m, e, m);
}

/* SplitMix64: advances the state and returns the next number. */
static uint64_t al_rand_next(uint64_t *s) {
    uint64_t z = *s += UINT64_C(0x9E3779B97F4A7C15);
    z = (z ^ (z >> 30)) * UINT64_C(0xBF58476D1CE4E5B9);
    z = (z ^ (z >> 27)) * UINT64_C(0x94D049BB133111EB);
    return z ^ (z >> 31);
}

/* A number from lo to hi (lo <= hi), each equally likely: drawn again while it is below 2^64 mod the range. */
static int64_t al_rand_range(uint64_t *s, int64_t lo, int64_t hi) {
    uint64_t range = (uint64_t)hi - (uint64_t)lo + 1u, threshold, x;
    if (range == 0) return (int64_t)al_rand_next(s);
    threshold = (0u - range) % range;
    x = al_rand_next(s);
    while (x < threshold) x = al_rand_next(s);
    return (int64_t)((uint64_t)lo + x % range);
}

static int64_t al_rand_int(uint64_t *s, int64_t lo, int64_t hi, int line, int col) {
    if (lo > hi) {
        al_out e = al_trap_begin("R0013");
        AL_PUTS(&e, "random_int() needs lo <= hi, found lo ");
        al_fmt_i64(&e, lo);
        AL_PUTS(&e, " and hi ");
        al_fmt_i64(&e, hi);
        al_trap_end(&e, line, col);
    }
    return al_rand_range(s, lo, hi);
}

static double al_rand_f64(uint64_t *s) {
    return (double)(al_rand_next(s) >> 11) * 0x1.0p-53;
}

/* Fisher-Yates, from the last element down: element i is exchanged, byte by byte, with one from 0 to i. */
static void al_shuffle(void *base, uint32_t n, size_t size, uint64_t *s) {
    uint8_t *v = (uint8_t *)base;
    uint32_t i;
    for (i = n; i > 1; i--) {
        uint32_t j = (uint32_t)al_rand_range(s, 0, (int64_t)(i - 1));
        size_t k;
        if (j == i - 1) continue;
        for (k = 0; k < size; k++) {
            uint8_t t = v[(size_t)(i - 1) * size + k];
            v[(size_t)(i - 1) * size + k] = v[(size_t)j * size + k];
            v[(size_t)j * size + k] = t;
        }
    }
}

static double al_trunc(double d) {
    return d < 0 ? ceil(d) : floor(d);
}

/* Halves away from zero, as C's round(); exact, since d - trunc(d) and trunc(d) +- 1 are. */
static double al_round(double d) {
    double t, f;
    if (isnan(d) || isinf(d)) return d;
    t = al_trunc(d);
    f = d - t;
    if (f >= 0.5) return t + 1.0;
    if (f <= -0.5) return t - 1.0;
    return t;
}

/* ---- elementary functions
 *
 * exp, log, log2, log10, sin, cos, tan, asin, acos, atan, atan2 and a float pow, computed exactly as
 * alang.interp.FloatMath computes them: the same correctly rounded operations in the same order, and integer
 * operations on the bits of a double, so that the results are the same everywhere. exp, log, log10, the sin
 * and cos kernels, asin, acos, atan and atan2 follow fdlibm 5.3:
 *
 * Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.
 *
 * Developed at SunSoft, a Sun Microsystems, Inc. business.
 * Permission to use, copy, modify, and distribute this
 * software is freely granted, provided that this notice
 * is preserved.
 */

typedef union {
    double d;
    uint64_t u;
} al_dbits;

static uint64_t al_dbl_bits(double x) {
    al_dbits b;
    b.d = x;
    return b.u;
}

static double al_dbl_from(uint64_t u) {
    al_dbits b;
    b.u = u;
    return b.d;
}

/* A 32-bit pattern as the int32_t it is in two's complement, without an implementation-defined conversion. */
static int32_t al_bits_i32(uint32_t u) {
    return u <= 0x7fffffffu ? (int32_t)u : -(int32_t)(~u) - 1;
}

static int32_t al_hiw(double x) {
    return al_bits_i32((uint32_t)(al_dbl_bits(x) >> 32));
}

static int32_t al_low(double x) {
    return al_bits_i32((uint32_t)al_dbl_bits(x));
}

static double al_with_hi(double x, int32_t h) {
    return al_dbl_from(((uint64_t)(uint32_t)h << 32) | (al_dbl_bits(x) & 0xffffffffu));
}

static double al_words(int32_t h, int32_t l) {
    return al_dbl_from(((uint64_t)(uint32_t)h << 32) | (uint64_t)(uint32_t)l);
}

/* 2^e for e from -1022 to 1023. */
static double al_pow2(int e) {
    return al_dbl_from((uint64_t)(e + 1023) << 52);
}

/* v >> 20 rounded down, for any int32_t v (a right shift of a negative value is implementation-defined). */
static int32_t al_asr20(int32_t v) {
    return v >= 0 ? v >> 20 : -(int32_t)(((uint32_t)(-v) + 0xfffffu) >> 20);
}

#define AL_TWO54 1.80143985094819840000e+16
#define AL_SPLITTER 134217729.0

/* The rounding error of p = a * b: a * b - p exactly (Dekker). */
static double al_prod_err(double a, double b, double p) {
    double c = al_rnd(AL_SPLITTER * a);
    double ah = c - (c - a);
    double al = a - ah;
    double bh, bl;
    c = al_rnd(AL_SPLITTER * b);
    bh = c - (c - b);
    bl = b - bh;
    return ((al_rnd(ah * bh) - p) + al_rnd(ah * bl) + al_rnd(al * bh)) + al_rnd(al * bl);
}

/* The rounding error of s = a + b (Knuth). */
static double al_sum_err(double a, double b, double s) {
    double bb = s - a;
    return (a - (s - bb)) + (b - bb);
}

static const double al_m_half[2] = {0.5, -0.5};
static const double al_m_ln2hi[2] = {6.93147180369123816490e-01, -6.93147180369123816490e-01};
static const double al_m_ln2lo[2] = {1.90821492927058770002e-10, -1.90821492927058770002e-10};
#define AL_TWOM1000 9.33263618503218878990e-302
#define AL_INVLN2 1.44269504088896338700e+00
#define AL_EP1 1.66666666666666019037e-01
#define AL_EP2 -2.77777777770155933842e-03
#define AL_EP3 6.61375632143793436117e-05
#define AL_EP4 -1.65339022054652515390e-06
#define AL_EP5 4.13813679705723846039e-08

static double al_m_exp(double x) {
    int32_t hx = al_hiw(x);
    int xsb = (int)((uint32_t)hx >> 31);
    double hi = 0.0, lo = 0.0, t, c, y;
    int k = 0;
    hx &= 0x7fffffff;
    if (hx >= 0x40862E42) {
        if (hx >= 0x7ff00000) {
            if (((hx & 0xfffff) | al_low(x)) != 0) return x + x;
            return xsb == 0 ? x : 0.0;
        }
        if (x > 7.09782712893383973096e+02) return INFINITY;
        if (x < -7.45133219101941108420e+02) return 0.0;
    }
    if (hx > 0x3fd62e42) {
        if (hx < 0x3FF0A2B2) {
            hi = x - al_m_ln2hi[xsb];
            lo = al_m_ln2lo[xsb];
            k = 1 - xsb - xsb;
        } else {
            k = (int)(al_rnd(AL_INVLN2 * x) + al_m_half[xsb]);
            t = k;
            hi = x - al_rnd(t * al_m_ln2hi[0]);
            lo = al_rnd(t * al_m_ln2lo[0]);
        }
        x = hi - lo;
    } else if (hx < 0x3e300000) {
        return 1.0 + x;
    }
    t = al_rnd(x * x);
    c = x - al_rnd(t * (AL_EP1 + al_rnd(t * (AL_EP2 + al_rnd(t * (AL_EP3 + al_rnd(t * (AL_EP4 + al_rnd(t * AL_EP5)))))))));
    if (k == 0) return 1.0 - ((al_rnd(x * c)) / (c - 2.0) - x);
    y = 1.0 - ((lo - (al_rnd(x * c)) / (2.0 - c)) - hi);
    if (k >= -1021) return al_with_hi(y, al_hiw(y) + k * 0x100000);
    return al_rnd(al_with_hi(y, al_hiw(y) + (k + 1000) * 0x100000) * AL_TWOM1000);
}

#define AL_LN2_HI 6.93147180369123816490e-01
#define AL_LN2_LO 1.90821492927058770002e-10
#define AL_LG1 6.666666666666735130e-01
#define AL_LG2 3.999999999940941908e-01
#define AL_LG3 2.857142874366239149e-01
#define AL_LG4 2.222219843214978396e-01
#define AL_LG5 1.818357216161805012e-01
#define AL_LG6 1.531383769920937332e-01
#define AL_LG7 1.479819860511658591e-01

static double al_m_log(double x) {
    int32_t hx = al_hiw(x), lx = al_low(x), i, i2, j;
    int k = 0;
    double f, s, dk, z, w, t1, t2, r, hfsq;
    if (hx < 0x00100000) {
        if (((hx & 0x7fffffff) | lx) == 0) return -INFINITY;
        if (hx < 0) return NAN;
        k -= 54;
        x = al_rnd(x * AL_TWO54);
        hx = al_hiw(x);
    }
    if (hx >= 0x7ff00000) return x + x;
    k += (int)((uint32_t)hx >> 20) - 1023;
    hx &= 0x000fffff;
    i = (hx + 0x95f64) & 0x100000;
    x = al_with_hi(x, hx | (i ^ 0x3ff00000));
    k += (int)((uint32_t)i >> 20);
    f = x - 1.0;
    if ((0x000fffff & (2 + hx)) < 3) {
        if (f == 0.0) {
            if (k == 0) return 0.0;
            dk = k;
            return al_rnd(dk * AL_LN2_HI) + al_rnd(dk * AL_LN2_LO);
        }
        r = al_rnd(al_rnd(f * f) * (0.5 - al_rnd(0.33333333333333333 * f)));
        if (k == 0) return f - r;
        dk = k;
        return al_rnd(dk * AL_LN2_HI) - ((r - al_rnd(dk * AL_LN2_LO)) - f);
    }
    s = f / (2.0 + f);
    dk = k;
    z = al_rnd(s * s);
    i2 = hx - 0x6147a;
    w = al_rnd(z * z);
    j = 0x6b851 - hx;
    t1 = al_rnd(w * (AL_LG2 + al_rnd(w * (AL_LG4 + al_rnd(w * AL_LG6)))));
    t2 = al_rnd(z * (AL_LG1 + al_rnd(w * (AL_LG3 + al_rnd(w * (AL_LG5 + al_rnd(w * AL_LG7)))))));
    i2 |= j;
    r = t2 + t1;
    if (i2 > 0) {
        hfsq = al_rnd(al_rnd(0.5 * f) * f);
        if (k == 0) return f - (hfsq - al_rnd(s * (hfsq + r)));
        return al_rnd(dk * AL_LN2_HI) - ((hfsq - (al_rnd(s * (hfsq + r)) + al_rnd(dk * AL_LN2_LO))) - f);
    }
    if (k == 0) return f - al_rnd(s * (f - r));
    return al_rnd(dk * AL_LN2_HI) - ((al_rnd(s * (f - r)) - al_rnd(dk * AL_LN2_LO)) - f);
}

static double al_m_log10(double x) {
    int32_t hx = al_hiw(x), lx = al_low(x), i;
    int k = 0;
    double y, z;
    if (hx < 0x00100000) {
        if (((hx & 0x7fffffff) | lx) == 0) return -INFINITY;
        if (hx < 0) return NAN;
        k -= 54;
        x = al_rnd(x * AL_TWO54);
        hx = al_hiw(x);
    }
    if (hx >= 0x7ff00000) return x + x;
    k += (int)((uint32_t)hx >> 20) - 1023;
    i = (int32_t)((uint32_t)k >> 31);
    hx = (hx & 0x000fffff) | ((0x3ff - i) << 20);
    y = (double)(k + i);
    x = al_with_hi(x, hx);
    z = al_rnd(y * 3.69423907715893078616e-13) + al_rnd(4.34294481903251816668e-01 * al_m_log(x));
    return z + al_rnd(y * 3.01029995663611771306e-01);
}

/* ---- sin, cos, tan */

static double al_k_sin(double x, double y, int tail) {
    int32_t ix = al_hiw(x) & 0x7fffffff;
    double z, v, r;
    if (ix < 0x3e400000) return x;
    z = al_rnd(x * x);
    v = al_rnd(z * x);
    r = 8.33333333332248946124e-03 + al_rnd(z * (-1.98412698298579493134e-04 + al_rnd(z * (2.75573137070700676789e-06
        + al_rnd(z * (-2.50507602534068634195e-08 + al_rnd(z * 1.58969099521155010221e-10)))))));
    if (!tail) return x + al_rnd(v * (-1.66666666666666324348e-01 + al_rnd(z * r)));
    return x - ((al_rnd(z * (al_rnd(0.5 * y) - al_rnd(v * r))) - y) - al_rnd(v * -1.66666666666666324348e-01));
}

static double al_k_cos(double x, double y) {
    int32_t ix = al_hiw(x) & 0x7fffffff;
    double z, r, qx, hz, a;
    if (ix < 0x3e400000) return 1.0;
    z = al_rnd(x * x);
    r = al_rnd(z * (4.16666666666666019037e-02 + al_rnd(z * (-1.38888888888741095749e-03 + al_rnd(z * (2.48015872894767294178e-05
        + al_rnd(z * (-2.75573143513906633035e-07 + al_rnd(z * (2.08757232129817482790e-09 + al_rnd(z * -1.13596475577881948265e-11)))))))))));
    if (ix < 0x3FD33333) return 1.0 - (al_rnd(0.5 * z) - (al_rnd(z * r) - al_rnd(x * y)));
    qx = ix > 0x3fe90000 ? 0.28125 : al_words(ix - 0x00200000, 0);
    hz = al_rnd(0.5 * z) - qx;
    a = 1.0 - qx;
    return a - (hz - (al_rnd(z * r) - al_rnd(x * y)));
}

#define AL_PIO2_1 1.57079632673412561417e+00
#define AL_PIO2_1T 6.07710050650619224932e-11
#define AL_PIO2_2 6.07710050630396597660e-11
#define AL_PIO2_2T 2.02226624879595063154e-21
#define AL_PIO2_3 2.02226624871116645580e-21
#define AL_PIO2_3T 8.47842766036889956997e-32
#define AL_PIO2_HI 1.57079632679489655800e+00
#define AL_PIO2_LO 6.12323399573676603587e-17

static const uint32_t al_two_over_pi[40] = {
    0xa2f9836eu, 0x4e441529u, 0xfc2757d1u, 0xf534ddc0u, 0xdb629599u, 0x3c439041u, 0xfe5163abu, 0xdebbc561u,
    0xb7246e3au, 0x424dd2e0u, 0x06492eeau, 0x09d1921cu, 0xfe1deb1cu, 0xb129a73eu, 0xe88235f5u, 0x2ebb4484u,
    0xe99c7026u, 0xb45f7e41u, 0x3991d639u, 0x835339f4u, 0x9c845f8bu, 0xbdf9283bu, 0x1ff897ffu, 0xde05980fu,
    0xef2f118bu, 0x5a0a6d1fu, 0x6d367ecfu, 0x27cb09b7u, 0x4f463f66u, 0x9e5fea2du, 0x7527bac7u, 0xebe5f17bu,
    0x3d0739f7u, 0x8a5292eau, 0x6bfb5fb1u, 0x1f8d5d08u, 0x56033046u, 0xfc7b6babu, 0xf0cfbc20u, 0x9af4361du,
};

static uint64_t al_limb(const uint64_t *r, int i) {
    return i < 10 ? r[i] : 0u;
}

/* Bits q to q + 63 of the number in r (32-bit limbs, least significant first). */
static uint64_t al_bits_at(const uint64_t *r, int q) {
    int i = q >> 5, off = q & 31;
    if (off == 0) return al_limb(r, i) | (al_limb(r, i + 1) << 32);
    return (al_limb(r, i) >> off) | (al_limb(r, i + 1) << (32 - off)) | (al_limb(r, i + 2) << (64 - off));
}

/* x mod pi/2 for a large positive x (Payne and Hanek), as FloatMath.remPio2Large. */
static int al_rem_pio2_large(double x, double *y) {
    uint64_t b = al_dbl_bits(x), m, r[10] = {0}, mw[2], fhi, flo;
    int e = (int)((b >> 52) & 0x7ffu) - 1075, p0, w, j, k, sh, n, neg;
    double a1, a2, a3, a4, s, err, s2, s3, fh, fl, p, q, y0, y1;
    m = (b & 0xfffffffffffffu) | 0x10000000000000u;
    p0 = e - 1 > 1 ? e - 1 : 1;
    w = (p0 - 1) >> 5;
    mw[0] = m & 0xffffffffu;
    mw[1] = m >> 32;
    for (j = 0; j < 2; j++) {
        uint64_t carry = 0;
        for (k = 0; k < 8; k++) {
            uint64_t t = (uint64_t)al_two_over_pi[w + 7 - k] * mw[j] + r[k + j] + carry;
            r[k + j] = t & 0xffffffffu;
            carry = t >> 32;
        }
        r[8 + j] += carry;
    }
    sh = 32 * (w + 8) - e;
    n = (int)(al_bits_at(r, sh) & 7u);
    fhi = al_bits_at(r, sh - 64);
    flo = al_bits_at(r, sh - 128);
    neg = (int)(fhi >> 63);
    if (neg) {
        n++;
        flo = (uint64_t)0 - flo;
        fhi = ~fhi + (flo == 0 ? 1u : 0u);
    }
    a1 = al_rnd((double)(fhi >> 32) * 0x1p-32);
    a2 = al_rnd((double)(fhi & 0xffffffffu) * 0x1p-64);
    a3 = al_rnd((double)(flo >> 32) * 0x1p-96);
    a4 = al_rnd((double)(flo & 0xffffffffu) * 0x1p-128);
    s = a1 + a2;
    err = al_sum_err(a1, a2, s);
    s2 = s + a3;
    err += al_sum_err(s, a3, s2);
    s3 = s2 + a4;
    err += al_sum_err(s2, a4, s3);
    fh = s3 + err;
    fl = err - (fh - s3);
    p = al_rnd(fh * AL_PIO2_HI);
    q = al_prod_err(fh, AL_PIO2_HI, p) + (al_rnd(fh * AL_PIO2_LO) + al_rnd(fl * AL_PIO2_HI));
    y0 = p + q;
    y1 = q - (y0 - p);
    y[0] = neg ? -y0 : y0;
    y[1] = neg ? -y1 : y1;
    return n & 7;
}

static int al_rem_pio2(double x, double *y) {
    int32_t hx = al_hiw(x), ix = hx & 0x7fffffff, j, i;
    double z, t, fn, r, w;
    int n;
    if (ix <= 0x3fe921fb) {
        y[0] = x;
        y[1] = 0.0;
        return 0;
    }
    if (ix < 0x4002d97c) {
        if (hx > 0) {
            z = x - AL_PIO2_1;
            if (ix != 0x3ff921fb) {
                y[0] = z - AL_PIO2_1T;
                y[1] = (z - y[0]) - AL_PIO2_1T;
            } else {
                z -= AL_PIO2_2;
                y[0] = z - AL_PIO2_2T;
                y[1] = (z - y[0]) - AL_PIO2_2T;
            }
            return 1;
        }
        z = x + AL_PIO2_1;
        if (ix != 0x3ff921fb) {
            y[0] = z + AL_PIO2_1T;
            y[1] = (z - y[0]) + AL_PIO2_1T;
        } else {
            z += AL_PIO2_2;
            y[0] = z + AL_PIO2_2T;
            y[1] = (z - y[0]) + AL_PIO2_2T;
        }
        return -1;
    }
    if (ix <= 0x413921fb) {
        t = fabs(x);
        n = (int)(al_rnd(t * 6.36619772367581382433e-01) + 0.5);
        fn = n;
        r = t - al_rnd(fn * AL_PIO2_1);
        w = al_rnd(fn * AL_PIO2_1T);
        j = (int32_t)((uint32_t)ix >> 20);
        y[0] = r - w;
        i = j - (int32_t)(((uint32_t)al_hiw(y[0]) >> 20) & 0x7ffu);
        if (i > 16) {
            t = r;
            w = al_rnd(fn * AL_PIO2_2);
            r = t - w;
            w = al_rnd(fn * AL_PIO2_2T) - ((t - r) - w);
            y[0] = r - w;
            i = j - (int32_t)(((uint32_t)al_hiw(y[0]) >> 20) & 0x7ffu);
            if (i > 49) {
                t = r;
                w = al_rnd(fn * AL_PIO2_3);
                r = t - w;
                w = al_rnd(fn * AL_PIO2_3T) - ((t - r) - w);
                y[0] = r - w;
            }
        }
        y[1] = (r - y[0]) - w;
        if (hx < 0) {
            y[0] = -y[0];
            y[1] = -y[1];
            return -n;
        }
        return n;
    }
    if (ix >= 0x7ff00000) {
        y[0] = x - x;
        y[1] = y[0];
        return 0;
    }
    n = al_rem_pio2_large(fabs(x), y);
    if (hx < 0) {
        y[0] = -y[0];
        y[1] = -y[1];
        return -n;
    }
    return n;
}

static double al_m_sin(double x) {
    int32_t ix = al_hiw(x) & 0x7fffffff;
    double y[2];
    int n;
    if (ix <= 0x3fe921fb) return al_k_sin(x, 0.0, 0);
    if (ix >= 0x7ff00000) return NAN;
    n = al_rem_pio2(x, y);
    switch ((unsigned)n & 3u) {
        case 0: return al_k_sin(y[0], y[1], 1);
        case 1: return al_k_cos(y[0], y[1]);
        case 2: return -al_k_sin(y[0], y[1], 1);
        default: return -al_k_cos(y[0], y[1]);
    }
}

static double al_m_cos(double x) {
    int32_t ix = al_hiw(x) & 0x7fffffff;
    double y[2];
    int n;
    if (ix <= 0x3fe921fb) return al_k_cos(x, 0.0);
    if (ix >= 0x7ff00000) return NAN;
    n = al_rem_pio2(x, y);
    switch ((unsigned)n & 3u) {
        case 0: return al_k_cos(y[0], y[1]);
        case 1: return -al_k_sin(y[0], y[1], 1);
        case 2: return -al_k_cos(y[0], y[1]);
        default: return al_k_sin(y[0], y[1], 1);
    }
}

static double al_m_tan(double x) {
    int32_t ix = al_hiw(x) & 0x7fffffff;
    double y[2], s, c;
    int n;
    if (ix < 0x3e400000) return x;
    if (ix >= 0x7ff00000) return NAN;
    n = al_rem_pio2(x, y);
    s = al_k_sin(y[0], y[1], 1);
    c = al_k_cos(y[0], y[1]);
    return ((unsigned)n & 1u) == 0 ? s / c : -c / s;
}

/* ---- atan, atan2, asin, acos */

static const double al_atanhi[4] = {
    4.63647609000806093515e-01, 7.85398163397448278999e-01, 9.82793723247329054082e-01, 1.57079632679489655800e+00,
};
static const double al_atanlo[4] = {
    2.26987774529616870924e-17, 3.06161699786838301793e-17, 1.39033110312309984516e-17, 6.12323399573676603587e-17,
};
static const double al_at[11] = {
    3.33333333333329318027e-01, -1.99999999998764832476e-01, 1.42857142725034663711e-01, -1.11111104054623557880e-01,
    9.09088713343650656196e-02, -7.69187620504482999495e-02, 6.66107313738753120669e-02, -5.83357013379057348645e-02,
    4.97687799461593236017e-02, -3.65315727442169155270e-02, 1.62858201153657823623e-02,
};

static double al_m_atan(double x) {
    int32_t hx = al_hiw(x), ix = hx & 0x7fffffff;
    int id;
    double z, w, s1, s2;
    if (ix >= 0x44100000) {
        if (ix > 0x7ff00000 || (ix == 0x7ff00000 && al_low(x) != 0)) return x + x;
        return hx > 0 ? al_atanhi[3] + al_atanlo[3] : -al_atanhi[3] - al_atanlo[3];
    }
    if (ix < 0x3fdc0000) {
        if (ix < 0x3e200000) return x;
        id = -1;
    } else {
        x = fabs(x);
        if (ix < 0x3ff30000) {
            if (ix < 0x3fe60000) {
                id = 0;
                x = (al_rnd(2.0 * x) - 1.0) / (2.0 + x);
            } else {
                id = 1;
                x = (x - 1.0) / (x + 1.0);
            }
        } else if (ix < 0x40038000) {
            id = 2;
            x = (x - 1.5) / (1.0 + al_rnd(1.5 * x));
        } else {
            id = 3;
            x = -1.0 / x;
        }
    }
    z = al_rnd(x * x);
    w = al_rnd(z * z);
    s1 = al_rnd(z * (al_at[0] + al_rnd(w * (al_at[2] + al_rnd(w * (al_at[4] + al_rnd(w * (al_at[6] + al_rnd(w * (al_at[8] + al_rnd(w * al_at[10])))))))))));
    s2 = al_rnd(w * (al_at[1] + al_rnd(w * (al_at[3] + al_rnd(w * (al_at[5] + al_rnd(w * (al_at[7] + al_rnd(w * al_at[9])))))))));
    if (id < 0) return x - al_rnd(x * (s1 + s2));
    z = al_atanhi[id] - ((al_rnd(x * (s1 + s2)) - al_atanlo[id]) - x);
    return hx < 0 ? -z : z;
}

#define AL_PI_O_4 7.8539816339744827900e-01
#define AL_PI_O_2 1.5707963267948965580e+00
#define AL_PI 3.1415926535897931160e+00
#define AL_PI_LO 1.2246467991473531772e-16

static double al_m_atan2(double y, double x) {
    int32_t hx, ix, lx, hy, iy, ly, k;
    int m;
    double z;
    if (isnan(x) || isnan(y)) return x + y;
    hx = al_hiw(x);
    ix = hx & 0x7fffffff;
    lx = al_low(x);
    hy = al_hiw(y);
    iy = hy & 0x7fffffff;
    ly = al_low(y);
    if (x == 1.0) return al_m_atan(y);
    m = (int)(((uint32_t)hy >> 31) | (((uint32_t)hx >> 30) & 2u));
    if ((iy | ly) == 0) {
        switch (m) {
            case 0: case 1: return y;
            case 2: return AL_PI;
            default: return -AL_PI;
        }
    }
    if ((ix | lx) == 0) return hy < 0 ? -AL_PI_O_2 : AL_PI_O_2;
    if (ix == 0x7ff00000) {
        if (iy == 0x7ff00000) {
            switch (m) {
                case 0: return AL_PI_O_4;
                case 1: return -AL_PI_O_4;
                case 2: return al_rnd(3.0 * AL_PI_O_4);
                default: return al_rnd(-3.0 * AL_PI_O_4);
            }
        }
        switch (m) {
            case 0: return 0.0;
            case 1: return -0.0;
            case 2: return AL_PI;
            default: return -AL_PI;
        }
    }
    if (iy == 0x7ff00000) return hy < 0 ? -AL_PI_O_2 : AL_PI_O_2;
    k = al_asr20(iy - ix);
    if (k > 60) z = AL_PI_O_2 + al_rnd(0.5 * AL_PI_LO);
    else if (hx < 0 && k < -60) z = 0.0;
    else z = al_m_atan(fabs(y / x));
    switch (m) {
        case 0: return z;
        case 1: return -z;
        case 2: return AL_PI - (z - AL_PI_LO);
        default: return (z - AL_PI_LO) - AL_PI;
    }
}

static double al_asin_ratio(double t) {
    double p = al_rnd(t * (1.66666666666666657415e-01 + al_rnd(t * (-3.25565818622400915405e-01 + al_rnd(t * (2.01212532134862925881e-01
        + al_rnd(t * (-4.00555345006794114027e-02 + al_rnd(t * (7.91534994289814532176e-04 + al_rnd(t * 3.47933107596021167570e-05)))))))))));
    double q = 1.0 + al_rnd(t * (-2.40339491173441421878e+00 + al_rnd(t * (2.02094576023350569471e+00 + al_rnd(t * (-6.88283971605453293030e-01
        + al_rnd(t * 7.70381505559019352791e-02)))))));
    return p / q;
}

#define AL_PIO4_HI 7.85398163397448278999e-01

static double al_m_asin(double x) {
    int32_t hx = al_hiw(x), ix = hx & 0x7fffffff;
    double w, t, s, r, ws, c, p, q;
    if (ix >= 0x3ff00000) {
        if (((ix - 0x3ff00000) | al_low(x)) == 0) return al_rnd(x * AL_PIO2_HI) + al_rnd(x * AL_PIO2_LO);
        return NAN;
    }
    if (ix < 0x3fe00000) {
        if (ix < 0x3e400000) return x;
        return x + al_rnd(x * al_asin_ratio(al_rnd(x * x)));
    }
    w = 1.0 - fabs(x);
    t = al_rnd(w * 0.5);
    s = sqrt(t);
    if (ix >= 0x3FEF3333) {
        t = AL_PIO2_HI - (al_rnd(2.0 * (s + al_rnd(s * al_asin_ratio(t)))) - AL_PIO2_LO);
    } else {
        r = al_asin_ratio(t);
        ws = al_words(al_hiw(s), 0);
        c = (t - al_rnd(ws * ws)) / (s + ws);
        p = al_rnd(al_rnd(2.0 * s) * r) - (AL_PIO2_LO - al_rnd(2.0 * c));
        q = AL_PIO4_HI - al_rnd(2.0 * ws);
        t = AL_PIO4_HI - (p - q);
    }
    return hx > 0 ? t : -t;
}

static double al_m_acos(double x) {
    int32_t hx = al_hiw(x), ix = hx & 0x7fffffff;
    double z, s, w, df, c;
    if (ix >= 0x3ff00000) {
        if (((ix - 0x3ff00000) | al_low(x)) == 0) return hx > 0 ? 0.0 : AL_PI + al_rnd(2.0 * AL_PIO2_LO);
        return NAN;
    }
    if (ix < 0x3fe00000) {
        if (ix <= 0x3c600000) return AL_PIO2_HI + AL_PIO2_LO;
        return AL_PIO2_HI - (x - (AL_PIO2_LO - al_rnd(x * al_asin_ratio(al_rnd(x * x)))));
    }
    if (hx < 0) {
        z = al_rnd((1.0 + x) * 0.5);
        s = sqrt(z);
        w = al_rnd(al_asin_ratio(z) * s) - AL_PIO2_LO;
        return AL_PI - al_rnd(2.0 * (s + w));
    }
    z = al_rnd((1.0 - x) * 0.5);
    s = sqrt(z);
    df = al_words(al_hiw(s), 0);
    c = (z - al_rnd(df * df)) / (s + df);
    w = al_rnd(al_asin_ratio(z) * s) + c;
    return al_rnd(2.0 * (df + w));
}

/* ---- log2 and pow */

/* The exponent of a nonzero finite x: x = m * 2^e with 1 <= |m| < 2. */
static int al_exponent_of(double x) {
    int e = (int)((al_dbl_bits(x) >> 52) & 0x7ffu);
    if (e != 0) return e - 1023;
    return (int)((al_dbl_bits(al_rnd(x * AL_TWO54)) >> 52) & 0x7ffu) - 1023 - 54;
}

/* x * 2^k, exact where the result is normal. */
static double al_mul_pow2(double x, int k) {
    int half = k / 2;
    return al_rnd(al_rnd(x * al_pow2(half)) * al_pow2(k - half));
}

/* x * 2^e for a nonzero finite x, rounded once. */
static double al_scale(double x, int64_t e) {
    int k = al_exponent_of(x);
    x = al_mul_pow2(x, -k);
    e += k;
    if (e > 2100) return al_rnd(x * INFINITY);
    while (e > 1023) {
        x = al_rnd(x * al_pow2(1023));
        e -= 1023;
    }
    if (e >= -1022) return al_rnd(x * al_pow2((int)e));
    if (e < -2044) return al_rnd(x * 0.0);
    return al_rnd(al_rnd(x * al_pow2((int)(e + 1022))) * al_pow2(-1022));
}

static double al_pow_int(double ax, double y) {
    int e0 = al_exponent_of(ax), k;
    double m = al_mul_pow2(ax, -e0), bh = m, bl = 0.0, rh = 1.0, rl = 0.0, p, q;
    int64_t be = e0, re = 0;
    uint64_t n;
    if (y < 0) {
        bh = 1.0 / m;
        p = al_rnd(bh * m);
        bl = ((1.0 - p) - al_prod_err(bh, m, p)) / m;
        k = al_exponent_of(bh);
        bh = al_rnd(bh * al_pow2(-k));
        bl = al_rnd(bl * al_pow2(-k));
        be = k - e0;
    }
    n = (uint64_t)fabs(y);
    for (;;) {
        if ((n & 1u) != 0) {
            p = al_rnd(rh * bh);
            q = al_prod_err(rh, bh, p) + (al_rnd(rh * bl) + al_rnd(rl * bh));
            rh = p + q;
            rl = q - (rh - p);
            k = al_exponent_of(rh);
            rh = al_rnd(rh * al_pow2(-k));
            rl = al_rnd(rl * al_pow2(-k));
            re += be + k;
        }
        n >>= 1;
        if (n == 0) break;
        p = al_rnd(bh * bh);
        q = al_prod_err(bh, bh, p) + al_rnd(2.0 * (al_rnd(bh * bl)));
        bh = p + q;
        bl = q - (bh - p);
        k = al_exponent_of(bh);
        bh = al_rnd(bh * al_pow2(-k));
        bl = al_rnd(bl * al_pow2(-k));
        be = 2 * be + k;
        if (be > 4000) return INFINITY;
        if (be < -4000) return 0.0;
    }
    return al_scale(rh + rl, re);
}

/* log(x) for a positive finite x as out[0] + out[1], as FloatMath.logDD. */
static void al_log_dd(double x, double *out) {
    int k = 0, hx, i;
    double f, dh, dl, sh, p, sl, zh, zl, z2, ch, cl, c2, th, tl, z, rest, a, h, l, dk, kh, hh, ll;
    if (x < 0x1p-1022) {
        x = al_rnd(x * AL_TWO54);
        k = -54;
    }
    hx = al_hiw(x);
    k += (int)((uint32_t)hx >> 20) - 1023;
    hx &= 0x000fffff;
    i = (hx + 0x95f64) & 0x100000;
    x = al_with_hi(x, hx | (i ^ 0x3ff00000));
    k += (int)((uint32_t)i >> 20);
    f = x - 1.0;
    dh = 2.0 + f;
    dl = f - (dh - 2.0);
    sh = f / dh;
    p = al_rnd(sh * dh);
    sl = (((f - p) - al_prod_err(sh, dh, p)) - al_rnd(sh * dl)) / dh;
    zh = al_rnd(sh * sh);
    zl = al_prod_err(sh, sh, zh) + al_rnd(2.0 * (al_rnd(sh * sl)));
    z2 = zh + zl;
    zl = zl - (z2 - zh);
    zh = z2;
    ch = al_rnd(zh * sh);
    cl = al_prod_err(zh, sh, ch) + (al_rnd(zh * sl) + al_rnd(zl * sh));
    c2 = ch + cl;
    cl = cl - (c2 - ch);
    ch = c2;
    th = al_rnd(ch * 6.66666666666666629659e-01);
    tl = al_prod_err(ch, 6.66666666666666629659e-01, th) + (al_rnd(ch * 0x1.5555555555555p-55) + al_rnd(cl * 6.66666666666666629659e-01));
    z = zh;
    rest = al_rnd(al_rnd(ch * z) * (0.4 + al_rnd(z * (2.0 / 7 + al_rnd(z * (2.0 / 9 + al_rnd(z * (2.0 / 11 + al_rnd(z * (2.0 / 13 + al_rnd(z * (2.0 / 15
        + al_rnd(z * (2.0 / 17 + al_rnd(z * (2.0 / 19 + al_rnd(z * (2.0 / 21 + al_rnd(z * (2.0 / 23 + al_rnd(z * (2.0 / 25 + al_rnd(z * (2.0 / 27))))))))))))))))))))))));
    a = al_rnd(2.0 * sh);
    h = a + th;
    l = (th - (h - a)) + (al_rnd(2.0 * sl) + tl + rest);
    dk = k;
    kh = al_rnd(dk * AL_LN2_HI);
    hh = kh + h;
    ll = al_sum_err(kh, h, hh) + (l + al_rnd(dk * AL_LN2_LO));
    out[0] = hh + ll;
    out[1] = ll - (out[0] - hh);
}

static double al_m_log2(double x) {
    int k;
    double l[2], p;
    if (isnan(x) || x < 0.0) return NAN;
    if (x == 0.0) return -INFINITY;
    if (isinf(x)) return x;
    k = al_exponent_of(x);
    if (al_mul_pow2(x, -k) == 1.0) return k;
    al_log_dd(x, l);
    p = al_rnd(l[0] * 0x1.71547652b82fep0);
    return p + (al_prod_err(l[0], 0x1.71547652b82fep0, p) + (al_rnd(l[0] * 0x1.777d0ffda0d24p-56) + al_rnd(l[1] * 0x1.71547652b82fep0)));
}

static double al_exp_dd(double xh, double xl) {
    int xsb = (int)((uint32_t)al_hiw(xh) >> 31);
    int k = (int)(al_rnd(AL_INVLN2 * xh) + al_m_half[xsb]);
    double t = k, hi, lo, x, z, c, y;
    hi = xh - al_rnd(t * al_m_ln2hi[0]);
    lo = al_rnd(t * al_m_ln2lo[0]) - xl;
    x = hi - lo;
    z = al_rnd(x * x);
    c = x - al_rnd(z * (AL_EP1 + al_rnd(z * (AL_EP2 + al_rnd(z * (AL_EP3 + al_rnd(z * (AL_EP4 + al_rnd(z * AL_EP5)))))))));
    y = 1.0 - ((lo - (al_rnd(x * c)) / (2.0 - c)) - hi);
    return al_scale(y, k);
}

static double al_pow_general(double ax, double y) {
    double l[2], th, tl, t;
    if (fabs(y) > 0x1p900) return (ax > 1.0) == (y > 0) ? INFINITY : 0.0;
    al_log_dd(ax, l);
    th = al_rnd(y * l[0]);
    if (th > 710.0) return INFINITY;
    if (th < -746.0) return 0.0;
    tl = al_prod_err(y, l[0], th) + al_rnd(y * l[1]);
    t = th + tl;
    return al_exp_dd(t, tl - (t - th));
}

static int al_is_odd(double y) {
    return fabs(y) < 9007199254740992.0 && al_rnd(floor(al_rnd(y * 0.5)) * 2.0) != y;
}

static double al_m_pow(double x, double y) {
    double ax, r;
    int odd, negx, integer;
    if (y == 0.0 || x == 1.0) return 1.0;
    if (isnan(x) || isnan(y)) return NAN;
    ax = fabs(x);
    if (isinf(y)) {
        if (ax == 1.0) return 1.0;
        return (ax < 1.0) == (y < 0) ? INFINITY : 0.0;
    }
    integer = floor(y) == y;
    odd = integer && al_is_odd(y);
    negx = al_hiw(x) < 0;
    if (x == 0.0 || isinf(x)) {
        int inf = (y < 0) != (x != 0.0);
        r = inf ? INFINITY : 0.0;
        return odd && negx ? -r : r;
    }
    if (negx && !integer) return NAN;
    if (y == 0.5) return sqrt(x);
    r = integer && fabs(y) <= 9007199254740992.0 ? al_pow_int(ax, y) : al_pow_general(ax, y);
    return odd && negx ? -r : r;
}

/* ---- text */

static int al_is_space(uint32_t c) {
    return c == 32 || (c >= 9 && c <= 13);
}

/* The first position at or after `from` where n occurs in h, or -1. */
static int64_t al_find_bytes(const uint8_t *h, uint32_t hn, const uint8_t *n, uint32_t nn, uint32_t from) {
    uint32_t i, j;
    for (i = from; i <= hn && nn <= hn - i; i++) {
        for (j = 0; j < nn && h[i + j] == n[j]; j++) {
        }
        if (j == nn) return (int64_t)i;
    }
    return -1;
}

/* last_index_of() in a str: the last position where n occurs, or -1; hn for an empty n. */
static int64_t al_find_last_bytes(const uint8_t *h, uint32_t hn, const uint8_t *n, uint32_t nn) {
    uint32_t i, j;
    if (nn > hn) return -1;
    for (i = hn - nn + 1; i > 0; i--) {
        for (j = 0; j < nn && h[i - 1 + j] == n[j]; j++) {
        }
        if (j == nn) return (int64_t)i - 1;
    }
    return -1;
}

static bool al_starts_with(const uint8_t *s, uint32_t n, const uint8_t *p, uint32_t pn) {
    return pn <= n && al_eq_bytes(s, pn, p, pn);
}

static bool al_ends_with(const uint8_t *s, uint32_t n, const uint8_t *p, uint32_t pn) {
    return pn <= n && al_eq_bytes(s + (n - pn), pn, p, pn);
}

static uint32_t al_copy_bytes(uint8_t *dst, const uint8_t *src, uint32_t n) {
    uint32_t i;
    for (i = 0; i < n; i++) dst[i] = src[i];
    return n;
}

/* ---- UTF-8 */

/*
 * The code point that starts at byte i of s[0..n), as Stdlib.utf8Next decodes it: *len gets its length in
 * bytes and *ok whether it is well-formed. A byte that does not start a well-formed sequence stands for
 * U+FFFD on its own.
 */
static uint32_t al_utf8_next(const uint8_t *s, uint32_t n, uint32_t i, uint32_t *len, int *ok) {
    uint32_t b0 = s[i], cp, lo = 0x80u, hi = 0xBFu, k, c, l;
    *len = 1;
    *ok = 0;
    if (b0 < 0x80u) {
        *ok = 1;
        return b0;
    }
    if (b0 >= 0xC2u && b0 <= 0xDFu) {
        l = 2;
        cp = b0 & 0x1Fu;
    } else if (b0 >= 0xE0u && b0 <= 0xEFu) {
        l = 3;
        cp = b0 & 0x0Fu;
        if (b0 == 0xE0u) lo = 0xA0u;
        if (b0 == 0xEDu) hi = 0x9Fu;
    } else if (b0 >= 0xF0u && b0 <= 0xF4u) {
        l = 4;
        cp = b0 & 0x07u;
        if (b0 == 0xF0u) lo = 0x90u;
        if (b0 == 0xF4u) hi = 0x8Fu;
    } else {
        return 0xFFFDu;
    }
    if (n - i < l) return 0xFFFDu;
    for (k = 1; k < l; k++) {
        c = s[i + k];
        if (c < (k == 1 ? lo : 0x80u) || c > (k == 1 ? hi : 0xBFu)) return 0xFFFDu;
        cp = (cp << 6) | (c & 0x3Fu);
    }
    *len = l;
    *ok = 1;
    return cp;
}

static bool al_is_utf8(const uint8_t *s, uint32_t n) {
    uint32_t i = 0, l;
    int ok;
    while (i < n) {
        (void)al_utf8_next(s, n, i, &l, &ok);
        if (!ok) return false;
        i += l;
    }
    return true;
}

/*
 * to_json. A str as a JSON string: " \ and control bytes escaped, every other byte as it is; one that is not UTF-8
 * traps, as the interpreter's JsonText does.
 */
static void al_json_quote(al_out *o, const uint8_t *b, uint32_t n, int line, int col) {
    uint32_t i;
    if (!al_is_utf8(b, n)) {
        al_out e = al_trap_begin("R0013");
        AL_PUTS(&e, "to_json() cannot write a str that is not UTF-8 text; to write its bytes, make it a list[u8; N]");
        al_trap_end(&e, line, col);
    }
    AL_PUTS(o, "\"");
    for (i = 0; i < n; i++) {
        uint8_t c = b[i];
        if (c == '"') AL_PUTS(o, "\\\"");
        else if (c == '\\') AL_PUTS(o, "\\\\");
        else if (c == '\n') AL_PUTS(o, "\\n");
        else if (c == '\r') AL_PUTS(o, "\\r");
        else if (c == '\t') AL_PUTS(o, "\\t");
        else if (c < 0x20) {
            char u[6];
            u[0] = '\\';
            u[1] = 'u';
            u[2] = '0';
            u[3] = '0';
            u[4] = al_hex[c >> 4];
            u[5] = al_hex[c & 15];
            al_put(o, u, 6);
        } else {
            al_put(o, &c, 1);
        }
    }
    AL_PUTS(o, "\"");
}

/* The exact decimal digits of n * 2^e2 (e2 >= 0) or of n * 5^-e2 (e2 < 0, the digits of n * 2^e2 * 10^-e2), most
   significant first, for n >= 1: at most 790 of them for a double. Returns how many. */
#define AL_JD 900
static int al_json_digits(uint64_t n, int e2, char *out) {
    uint32_t d[AL_JD / 9 + 2];
    int nd = 0, i;
    while (n != 0) {
        d[nd++] = (uint32_t)(n % 1000000000u);
        n /= 1000000000u;
    }
    for (i = e2 >= 0 ? e2 : -e2; i > 0;) {
        int s = e2 >= 0 ? (i > 29 ? 29 : i) : (i > 13 ? 13 : i), t, k;
        uint64_t m = 1, carry = 0;
        for (t = 0; t < s; t++) m *= e2 >= 0 ? 2u : 5u;
        for (k = 0; k < nd; k++) {
            uint64_t v = (uint64_t)d[k] * m + carry;
            d[k] = (uint32_t)(v % 1000000000u);
            carry = v / 1000000000u;
        }
        while (carry != 0) {
            d[nd++] = (uint32_t)(carry % 1000000000u);
            carry /= 1000000000u;
        }
        i -= s;
    }
    return al_limbs_decimal(d, nd, out);
}

/* Compares two whole numbers written as digits without leading zeros. */
static int al_json_dcmp(const char *a, int an, const char *b, int bn) {
    int i;
    if (an != bn) return an < bn ? -1 : 1;
    for (i = 0; i < an; i++) {
        if (a[i] != b[i]) return a[i] < b[i] ? -1 : 1;
    }
    return 0;
}

static int al_json_inside(const char *x, int xn, const char *lo, int ln, const char *hi, int hn, int inclusive) {
    int a = al_json_dcmp(x, xn, lo, ln), b = al_json_dcmp(x, xn, hi, hn);
    return inclusive ? a >= 0 && b <= 0 : a > 0 && b < 0;
}

/*
 * A finite float as JSON, as JsonText.floatText writes it: the fewest significant digits that read back as the same
 * f64 (f32 with f32), the closest of those, the even one of two as close; plain from 1e-7 to below 1e21, with ".0"
 * when whole, otherwise with an exponent. NaN and infinity trap. The three numbers compared, the float and the
 * midpoints to its neighbours, are written out in full with the same power of ten, so comparing them is comparing
 * their digits.
 */
static void al_json_float(al_out *o, double d, int f32, int line, int col) {
    char lo[AL_JD], hi[AL_JD], v[AL_JD], c[AL_JD + 1];
    int ln, hn, vn, cn, e, expf, p, i, q, x, k, inclusive, lower;
    uint64_t m, frac;
    if (isnan(d) || isinf(d)) {
        al_out t = al_trap_begin("R0013");
        AL_PUTS(&t, "to_json() cannot write ");
        if (isnan(d)) AL_PUTS(&t, "nan");
        else if (d > 0) AL_PUTS(&t, "inf");
        else AL_PUTS(&t, "-inf");
        AL_PUTS(&t, ": JSON has no NaN or infinity");
        al_trap_end(&t, line, col);
    }
    if (d == 0) {
        if (signbit(d)) AL_PUTS(o, "-0.0");
        else AL_PUTS(o, "0.0");
        return;
    }
    if (d < 0) {
        AL_PUTS(o, "-");
        d = -d;
    }
    if (f32) {
        union { float f; uint32_t u; } b32;
        b32.f = (float)d;
        expf = (int)((b32.u >> 23) & 0xFFu);
        frac = b32.u & 0x7FFFFFu;
        m = expf != 0 ? frac | 0x800000u : frac;
        e = (expf != 0 ? expf : 1) - 150;
    } else {
        union { double f; uint64_t u; } b64;
        b64.f = d;
        expf = (int)((b64.u >> 52) & 0x7FFu);
        frac = b64.u & 0xFFFFFFFFFFFFFull;
        m = expf != 0 ? frac | ((uint64_t)1 << 52) : frac;
        e = (expf != 0 ? expf : 1) - 1075;
    }
    lower = frac == 0 && expf > 1;
    inclusive = (m & 1u) == 0;
    if (lower) {
        ln = al_json_digits(4 * m - 1, e - 2, lo);
        vn = al_json_digits(4 * m, e - 2, v);
        hn = al_json_digits(4 * m + 2, e - 2, hi);
        q = e - 2 < 0 ? e - 2 : 0;
    } else {
        ln = al_json_digits(2 * m - 1, e - 1, lo);
        vn = al_json_digits(2 * m, e - 1, v);
        hn = al_json_digits(2 * m + 1, e - 1, hi);
        q = e - 1 < 0 ? e - 1 : 0;
    }
    /* v * 10^q is the float. Try p significant digits, from 1: the p-digit numbers below and above it. */
    for (p = 1;; p++) {
        int zero = 1, in_down, in_up, carry;
        char up[AL_JD + 1];
        int un = vn;
        if (p >= vn) {
            for (i = 0; i < vn; i++) c[i] = v[i];
            cn = vn;
            break;
        }
        for (i = p; i < vn; i++) {
            if (v[i] != '0') zero = 0;
        }
        for (i = 0; i < vn; i++) c[i] = i < p ? v[i] : '0';
        cn = vn;
        if (zero) break;
        /* up: the first p digits plus one, then zeros */
        carry = 1;
        for (i = vn - 1; i >= 0; i--) {
            if (i >= p) {
                up[i] = '0';
                continue;
            }
            up[i] = (char)(v[i] + carry);
            carry = 0;
            if (up[i] > '9') {
                up[i] = '0';
                carry = 1;
            }
        }
        if (carry) {
            for (i = vn; i > 0; i--) up[i] = up[i - 1];
            up[0] = '1';
            un = vn + 1;
        }
        in_down = al_json_inside(c, cn, lo, ln, hi, hn, inclusive);
        in_up = al_json_inside(up, un, lo, ln, hi, hn, inclusive);
        if (!in_down && !in_up) continue;
        if (in_down && in_up) {
            /* the nearer: compare what is cut off with half of the last place */
            int cmp = 0;
            if (v[p] != '5') cmp = v[p] > '5' ? 1 : -1;
            for (i = p + 1; cmp == 0 && i < vn; i++) {
                if (v[i] != '0') cmp = 1;
            }
            if (cmp == 0) cmp = ((v[p - 1] - '0') & 1) ? 1 : -1;
            in_down = cmp < 0;
        }
        if (!in_down) {
            for (i = 0; i < un; i++) c[i] = up[i];
            cn = un;
        }
        break;
    }
    /* c * 10^q, without its trailing zeros */
    while (cn > 1 && c[cn - 1] == '0') {
        cn--;
        q++;
    }
    k = cn;
    x = q + k - 1;
    if (x >= -7 && x < 21) {
        if (q >= 0) {
            al_put(o, c, (uint32_t)k);
            for (i = 0; i < q; i++) AL_PUTS(o, "0");
            AL_PUTS(o, ".0");
        } else if (x >= 0) {
            al_put(o, c, (uint32_t)(k + q));
            AL_PUTS(o, ".");
            al_put(o, c + k + q, (uint32_t)(-q));
        } else {
            AL_PUTS(o, "0.");
            for (i = 0; i < -x - 1; i++) AL_PUTS(o, "0");
            al_put(o, c, (uint32_t)k);
        }
    } else {
        al_put(o, c, 1);
        if (k > 1) {
            AL_PUTS(o, ".");
            al_put(o, c + 1, (uint32_t)(k - 1));
        }
        if (x < 0) AL_PUTS(o, "e-");
        else AL_PUTS(o, "e+");
        al_fmt_u64(o, (uint64_t)(x < 0 ? -x : x));
    }
}

static int64_t al_char_count(const uint8_t *s, uint32_t n) {
    uint32_t i = 0, l;
    int ok;
    int64_t count = 0;
    while (i < n) {
        (void)al_utf8_next(s, n, i, &l, &ok);
        i += l;
        count++;
    }
    return count;
}

/* Appends the UTF-8 encoding of the code point c to b, whose length is *len and capacity cap. */
static void al_push_char(uint8_t *b, uint32_t *len, uint32_t cap, al_pos c, int line, int col) {
    uint64_t v = c.u ? c.v : (uint64_t)c.s;
    uint32_t n, k, lead;
    if ((!c.u && c.s < 0) || v > 0x10FFFFu || (v >= 0xD800u && v <= 0xDFFFu)) {
        al_out e = al_trap_begin("R0013");
        AL_PUTS(&e, "push_char needs a Unicode code point from 0 to 1114111 that is not a surrogate (55296 to 57343), found ");
        al_fmt_pos(&e, c);
        al_trap_end(&e, line, col);
    }
    n = v < 0x80u ? 1 : v < 0x800u ? 2 : v < 0x10000u ? 3 : 4;
    if (*len + n > cap) {
        al_out e = al_trap_begin("R0004");
        AL_PUTS(&e, "push_char exceeds str capacity ");
        al_fmt_u64(&e, cap);
        AL_PUTS(&e, " (length ");
        al_fmt_u64(&e, *len);
        AL_PUTS(&e, ", appending ");
        al_fmt_u64(&e, n);
        AL_PUTS(&e, " bytes)");
        al_trap_end(&e, line, col);
    }
    if (n == 1) {
        b[(*len)++] = (uint8_t)v;
        return;
    }
    lead = n == 2 ? 0xC0u : n == 3 ? 0xE0u : 0xF0u;
    b[(*len)++] = (uint8_t)(lead | (uint32_t)(v >> (6 * (n - 1))));
    for (k = n - 1; k-- > 0;) b[(*len)++] = (uint8_t)(0x80u | (uint32_t)((v >> (6 * k)) & 0x3Fu));
}

/* The code points f..t of s[0..n) into dst; returns the length in bytes. */
static uint32_t al_slice_chars(uint8_t *dst, const uint8_t *s, uint32_t n, al_pos f, al_pos t, int line, int col) {
    uint32_t count = (uint32_t)al_char_count(s, n), i = 0, start = 0, k, l, from, to;
    int ok;
    if (!al_pos_le(f, count) || !al_pos_le(t, count) || al_pos_get(f) > al_pos_get(t)) {
        al_out e = al_trap_begin("R0003");
        AL_PUTS(&e, "slice_chars ");
        al_fmt_pos(&e, f);
        AL_PUTS(&e, "..");
        al_fmt_pos(&e, t);
        AL_PUTS(&e, " is out of range for ");
        al_fmt_u64(&e, count);
        AL_PUTS(&e, " code points");
        al_trap_end(&e, line, col);
    }
    from = al_pos_get(f);
    to = al_pos_get(t);
    for (k = 0; k < to; k++) {
        if (k == from) start = i;
        (void)al_utf8_next(s, n, i, &l, &ok);
        i += l;
    }
    if (from == to) start = i;
    return al_copy_bytes(dst, s + start, i - start);
}

/* trim (both ends), trim_start (front only) or trim_end (back only) of s into dst. */
static uint32_t al_trim_into(uint8_t *dst, const uint8_t *s, uint32_t n, int front, int back) {
    uint32_t start = 0;
    while (front && start < n && al_is_space(s[start])) start++;
    while (back && n > start && al_is_space(s[n - 1])) n--;
    return al_copy_bytes(dst, s + start, n - start);
}

/* strip_prefix() (prefix != 0) or strip_suffix() of s into dst: s without p at that end, or all of s. */
static uint32_t al_strip_into(uint8_t *dst, const uint8_t *s, uint32_t n, const uint8_t *p, uint32_t pn, int prefix) {
    if (prefix) {
        if (al_starts_with(s, n, p, pn)) return al_copy_bytes(dst, s + pn, n - pn);
    } else if (al_ends_with(s, n, p, pn)) {
        return al_copy_bytes(dst, s, n - pn);
    }
    return al_copy_bytes(dst, s, n);
}

/*
 * split_once(): the bytes of s before and after the first p (found at `at`) into a and b, which hold acap and bcap
 * bytes, at least n each. The lengths are bounded by the capacities too, so that a compiler can see the copies fit.
 */
static void al_split_once_into(uint8_t *a, uint32_t *alen, uint32_t acap, uint8_t *b, uint32_t *blen, uint32_t bcap,
                               const uint8_t *s, uint32_t n, uint32_t at, uint32_t pn) {
    uint32_t before, after;
    if (at > n) at = n;
    if (pn > n - at) pn = n - at;
    before = at;
    after = n - at - pn;
    if (before > acap) before = acap;
    if (after > bcap) after = bcap;
    *alen = al_copy_bytes(a, s, before);
    *blen = al_copy_bytes(b, s + at + pn, after);
}

/* repeat(): traps (R0013) when n copies of pn bytes, n already at most 1048576, would make more than 1048576 bytes. */
static void al_repeat_check(uint32_t pn, uint64_t n, int line, int col) {
    al_out e;
    if ((uint64_t)pn * n <= 1048576u) return;
    e = al_trap_begin("R0013");
    AL_PUTS(&e, "repeat() would make ");
    al_fmt_u64(&e, (uint64_t)pn * n);
    AL_PUTS(&e, " bytes, more than 1048576");
    al_trap_end(&e, line, col);
}

/* repeat(): writes the pn bytes at p n times. */
static void al_repeat(al_out *o, const uint8_t *p, uint32_t pn, uint64_t n) {
    uint64_t i;
    for (i = 0; i < n; i++) al_put(o, p, pn);
}

static uint32_t al_case_into(uint8_t *dst, const uint8_t *s, uint32_t n, int upper) {
    uint32_t i;
    for (i = 0; i < n; i++) {
        uint8_t c = s[i];
        if (upper && c >= 97 && c <= 122) c = (uint8_t)(c - 32);
        else if (!upper && c >= 65 && c <= 90) c = (uint8_t)(c + 32);
        dst[i] = c;
    }
    return n;
}

/*
 * The next piece of split (words = 0) or words (words = 1) of s, from *pos on: sets [*from, *to) and
 * returns 1, or returns 0 when there are no more. After the last piece of split, *pos is n + 1.
 */
static int al_next_piece(const uint8_t *s, uint32_t n, uint32_t *pos, const uint8_t *sep, uint32_t sn, int words,
                         uint32_t *from, uint32_t *to) {
    uint32_t i = *pos;
    if (words) {
        while (i < n && al_is_space(s[i])) i++;
        *pos = i;
        if (i == n) return 0;
        *from = i;
        while (i < n && !al_is_space(s[i])) i++;
        *to = i;
        *pos = i;
        return 1;
    }
    if (i > n) return 0;
    {
        int64_t hit = al_find_bytes(s, n, sep, sn, i);
        *from = i;
        *to = hit < 0 ? n : (uint32_t)hit;
        *pos = hit < 0 ? n + 1 : (uint32_t)hit + sn;
    }
    return 1;
}

/* count() in a str: the non-overlapping occurrences of p, left to right. */
static int64_t al_count_bytes(const uint8_t *s, uint32_t n, const uint8_t *p, uint32_t pn, int line, int col) {
    int64_t hit, k = 0;
    if (pn == 0) AL_TRAP("R0013", "count pattern is empty", line, col);
    for (hit = al_find_bytes(s, n, p, pn, 0); hit >= 0; hit = al_find_bytes(s, n, p, pn, (uint32_t)hit + pn)) k++;
    return k;
}

/* str[N](s) or list[T; N](xs) given a longer value. */
static void al_resize_trap(int str, uint32_t n, const char *type, int line, int col) {
    al_out e = al_trap_begin("R0004");
    if (str) AL_PUTS(&e, "a str of ");
    else AL_PUTS(&e, "a list of ");
    al_fmt_u64(&e, n);
    if (str) AL_PUTS(&e, " bytes does not fit in ");
    else AL_PUTS(&e, " elements does not fit in ");
    al_puts_c(&e, type);
    al_trap_end(&e, line, col);
}

/* A piece of words, split, re_split or split_csv (name) of n bytes, more than the k of the strs of its list. */
static void al_named_piece_trap(const char *name, uint32_t n, uint32_t k, int line, int col) {
    al_out e = al_trap_begin("R0004");
    al_puts_c(&e, name);
    AL_PUTS(&e, " piece of ");
    al_fmt_u64(&e, n);
    AL_PUTS(&e, " bytes exceeds str capacity ");
    al_fmt_u64(&e, k);
    al_trap_end(&e, line, col);
}

/* The part of a piece check that does not depend on the list's type: a piece too long for its str. */
static void al_piece_trap(int words, uint32_t n, uint32_t k, int line, int col) {
    al_named_piece_trap(words ? "words" : "split", n, k, line, col);
}

/*
 * The next field of the CSV record s[0..n) at *pos (at most n), as the interpreter's Stdlib.csv reads it: decoded into
 * out, of which only the first cap bytes are written, with *flen its whole length. Moves *pos past the separator after
 * it, or to n + 1 after the last field. Returns 0, or -1 when a quoted field has no closing quote (*bad is where the
 * field starts) and -2 when text follows the closing quote (*bad is that byte).
 */
static int al_csv_field(const uint8_t *s, uint32_t n, uint32_t *pos, uint8_t sep, uint8_t *out, uint32_t cap,
                        uint32_t *flen, uint32_t *bad) {
    uint32_t i = *pos, len = 0;
    if (i < n && s[i] == '"') {
        i++;
        for (;;) {
            if (i >= n) {
                *bad = *pos;
                return -1;
            }
            if (s[i] == '"') {
                if (i + 1 < n && s[i + 1] == '"') {
                    if (len < cap) out[len] = '"';
                    len++;
                    i += 2;
                    continue;
                }
                i++;
                break;
            }
            if (len < cap) out[len] = s[i];
            len++;
            i++;
        }
        if (i < n && s[i] != sep) {
            *bad = i;
            return -2;
        }
    } else {
        while (i < n && s[i] != sep) {
            if (len < cap) out[len] = s[i];
            len++;
            i++;
        }
    }
    *flen = len;
    *pos = i < n ? i + 1 : n + 1;
    return 0;
}

static void al_csv_trap(int st, uint32_t at, int line, int col) {
    al_out e = al_trap_begin("R0013");
    if (st == -1) {
        AL_PUTS(&e, "split_csv: the quoted field at byte ");
        al_fmt_u64(&e, at);
        AL_PUTS(&e, " has no closing quote");
    } else {
        AL_PUTS(&e, "split_csv: text after the closing quote of a field, at byte ");
        al_fmt_u64(&e, at);
    }
    al_trap_end(&e, line, col);
}

/* More pieces than the list holds: the message says which function and list. */
static void al_pieces_trap(const char *message, int line, int col) {
    al_out e = al_trap_begin("R0004");
    al_puts_c(&e, message);
    al_trap_end(&e, line, col);
}

/* Writes n bytes of src at *need in dst, as many as fit its cap, and adds n to *need, the length of all the text. */
static void al_put_counted(uint8_t *dst, uint32_t cap, uint64_t *need, const uint8_t *src, uint32_t n) {
    uint32_t i;
    for (i = 0; i < n && *need + i < cap; i++) dst[*need + i] = src[i];
    *need += n;
}

static void al_need_trap(const char *what, uint64_t need, uint32_t cap, int line, int col) {
    al_out e = al_trap_begin("R0004");
    al_puts_c(&e, what);
    AL_PUTS(&e, " needs ");
    al_fmt_u64(&e, need);
    AL_PUTS(&e, " bytes, more than str capacity ");
    al_fmt_u64(&e, cap);
    al_trap_end(&e, line, col);
}

/* replace() into dst, which holds cap bytes; returns the length. */
static uint32_t al_replace_into(uint8_t *dst, uint32_t cap, const uint8_t *s, uint32_t n, const uint8_t *f, uint32_t fn,
                                const uint8_t *t, uint32_t tn, int line, int col) {
    int64_t hit;
    uint64_t need = n;
    uint32_t pos = 0, len = 0;
    if (fn == 0) AL_TRAP("R0013", "replace pattern is empty", line, col);
    for (hit = al_find_bytes(s, n, f, fn, 0); hit >= 0; hit = al_find_bytes(s, n, f, fn, (uint32_t)hit + fn)) {
        need = need - fn + tn;
    }
    if (need > cap) al_need_trap("replace", need, cap, line, col);
    for (hit = al_find_bytes(s, n, f, fn, 0); hit >= 0; hit = al_find_bytes(s, n, f, fn, pos)) {
        len += al_copy_bytes(dst + len, s + pos, (uint32_t)hit - pos);
        len += al_copy_bytes(dst + len, t, tn);
        pos = (uint32_t)hit + fn;
    }
    len += al_copy_bytes(dst + len, s + pos, n - pos);
    return len;
}

/*
 * Decimal text: an optional + or -, then at least one digit, nothing else. Returns 0 for any other text;
 * otherwise sets the sign and the magnitude, and *big when the magnitude is past UINT64_MAX.
 */
static int al_parse_dec(const uint8_t *b, uint32_t n, int *neg, uint64_t *mag, int *big) {
    uint32_t i = 0;
    *neg = 0;
    *mag = 0;
    *big = 0;
    if (n > 0 && (b[0] == '+' || b[0] == '-')) {
        *neg = b[0] == '-';
        i = 1;
    }
    if (i == n) return 0;
    for (; i < n; i++) {
        uint64_t d;
        if (b[i] < '0' || b[i] > '9') return 0;
        d = (uint64_t)(b[i] - '0');
        if (*mag > (UINT64_MAX - d) / 10) *big = 1;
        else *mag = *mag * 10 + d;
    }
    return 1;
}

static bool al_is_int(const uint8_t *b, uint32_t n) {
    int neg, big;
    uint64_t mag;
    if (!al_parse_dec(b, n, &neg, &mag, &big) || big) return false;
    return mag <= (neg ? (uint64_t)INT64_MAX + 1 : (uint64_t)INT64_MAX);
}

static void al_parse_trap(const uint8_t *b, uint32_t n, const char *type, int range, int line, int col) {
    al_out e = al_trap_begin("R0009");
    AL_PUTS(&e, "cannot convert ");
    al_fmt_str(&e, b, n, 1);
    AL_PUTS(&e, " to ");
    al_puts_c(&e, type);
    if (range) AL_PUTS(&e, ": out of range");
    else AL_PUTS(&e, ": not a decimal integer");
    al_trap_end(&e, line, col);
}

/*
 * Decimal text as a double, the algorithm of the interpreter's Stdlib.decimalFloat: an optional + or -,
 * then digits with at most one '.' among them, then optionally e or E, an optional sign and digits. With M the digits between the first and last that are not 0
 * and the value M * 10^E, it converts when M <= 2^53 and 10^E (or M * 10^(E - 22) and 10^22) is a double,
 * so that one multiplication or division rounds the exact value to the nearest double.
 * Returns 0 for text of another form, 1 for a number too precise to convert exactly, 2 with *out set.
 */
static const double al_pow10[23] = {
    1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18,
    1e19, 1e20, 1e21, 1e22};

static int al_parse_f64(const uint8_t *b, uint32_t n, double *out) {
    uint32_t i = 0, j, end = n;
    int negative = n > 0 && b[0] == '-';
    int64_t digits = 0, before = -1, first = -1, last = -1, k = 0, e, x = 0;
    uint64_t m = 0;
    double v;
    if (n > 0 && (b[0] == '+' || b[0] == '-')) i = 1;
    for (j = i; j < n; j++) {
        uint32_t p;
        int minus;
        if (b[j] != 'e' && b[j] != 'E') continue;
        end = j;
        p = j + 1;
        minus = p < n && b[p] == '-';
        if (p < n && (b[p] == '+' || b[p] == '-')) p++;
        if (p == n) return 0;
        for (; p < n; p++) {
            if (b[p] < '0' || b[p] > '9') return 0;
            /* Capped beyond what the digits before it can make up for: see Stdlib.decimalFloat. */
            if (x < 1000000000) x = x * 10 + (b[p] - '0');
        }
        if (minus) x = -x;
        break;
    }
    for (j = i; j < end; j++) {
        if (b[j] == '.') {
            if (before >= 0) return 0;
            before = digits;
        } else if (b[j] >= '0' && b[j] <= '9') {
            if (b[j] != '0') {
                if (first < 0) first = digits;
                last = digits;
            }
            digits++;
        } else {
            return 0;
        }
    }
    if (digits == 0) return 0;
    if (before < 0) before = digits;
    if (first < 0) {
        *out = negative ? -0.0 : 0.0;
        return 2;
    }
    if (last - first >= 16) return 1;
    for (j = i; j < end; j++) {
        if (b[j] == '.') continue;
        if (k >= first && k <= last) m = m * 10u + (uint64_t)(b[j] - '0');
        k++;
    }
    if (m > ((uint64_t)1 << 53)) return 1;
    e = before - 1 - last + x;
    if (e < 0) {
        if (e < -22) return 1;
        v = (double)m / al_pow10[-e];
    } else if (e <= 22) {
        v = al_rnd((double)m * al_pow10[e]);
    } else {
        if (e > 22 + 16) return 1;
        for (k = e - 22; k > 0; k--) {
            m *= 10u;
            if (m > ((uint64_t)1 << 53)) return 1;
        }
        v = al_rnd((double)m * al_pow10[22]);
    }
    *out = negative ? -v : v;
    return 2;
}

static bool al_is_float(const uint8_t *b, uint32_t n) {
    double v;
    return al_parse_f64(b, n, &v) == 2;
}

/* parse_i64(): whether the text is one that i64(s) converts, and then its value in *out. */
static bool al_parse_i64_opt(const uint8_t *b, uint32_t n, int64_t *out) {
    int neg, big;
    uint64_t mag;
    if (!al_is_int(b, n)) return false;
    al_parse_dec(b, n, &neg, &mag, &big);
    *out = !neg ? (int64_t)mag : mag == 0 ? 0 : -(int64_t)(mag - 1u) - 1;
    return true;
}

/*
 * parse_i64(s, base): an optional sign, then at least one digit of the base (0-9, a-z, A-Z); whether that is an
 * i64, and then its value in *out.
 */
static bool al_parse_i64_base_opt(const uint8_t *b, uint32_t n, int base, int64_t *out) {
    uint32_t i = 0;
    int neg = 0;
    uint64_t mag = 0;
    uint64_t limit;
    if (n > 0 && (b[0] == '+' || b[0] == '-')) {
        neg = b[0] == '-';
        i = 1;
    }
    if (i == n) return false;
    limit = neg ? (uint64_t)1 << 63 : ((uint64_t)1 << 63) - 1u;
    for (; i < n; i++) {
        int c = b[i];
        int d = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'z' ? c - 'a' + 10 : c >= 'A' && c <= 'Z' ? c - 'A' + 10 : 99;
        if (d >= base) return false;
        if (mag > (limit - (uint64_t)d) / (uint64_t)base) return false;
        mag = mag * (uint64_t)base + (uint64_t)d;
    }
    *out = !neg ? (int64_t)mag : mag == 0 ? 0 : -(int64_t)(mag - 1u) - 1;
    return true;
}

/* parse_f64(): whether the text is one that f64(s) converts, and then its value in *out. */
static bool al_parse_f64_opt(const uint8_t *b, uint32_t n, double *out) {
    return al_parse_f64(b, n, out) == 2;
}

static double al_str_to_f64(const uint8_t *b, uint32_t n, int line, int col) {
    double v = 0.0;
    int kind = al_parse_f64(b, n, &v);
    if (kind != 2) {
        al_out e = al_trap_begin("R0009");
        AL_PUTS(&e, "cannot convert ");
        al_fmt_str(&e, b, n, 1);
        if (kind == 0) AL_PUTS(&e, " to f64: not a decimal number");
        else AL_PUTS(&e, " to f64: too many digits, or too large or small, for an f64 to convert exactly");
        al_trap_end(&e, line, col);
    }
    return v;
}

/* Text to a signed type whose largest value is max (its smallest is -max - 1). */
static int64_t al_str_to_s(const uint8_t *b, uint32_t n, uint64_t max, const char *type, int line, int col) {
    int neg, big;
    uint64_t mag;
    if (!al_parse_dec(b, n, &neg, &mag, &big)) al_parse_trap(b, n, type, 0, line, col);
    if (big || mag > (neg ? max + 1 : max)) al_parse_trap(b, n, type, 1, line, col);
    if (!neg || mag == 0) return (int64_t)mag;
    return -(int64_t)(mag - 1) - 1;
}

static uint64_t al_str_to_u(const uint8_t *b, uint32_t n, uint64_t max, const char *type, int line, int col) {
    int neg, big;
    uint64_t mag;
    if (!al_parse_dec(b, n, &neg, &mag, &big)) al_parse_trap(b, n, type, 0, line, col);
    if (big || (neg && mag != 0) || mag > max) al_parse_trap(b, n, type, 1, line, col);
    return mag;
}

/* ---- collections */

/* The order of sort: -0.0 before 0.0, every NaN after everything else and equal to the others. */
static int al_cmp_f64(double a, double b) {
    if (a < b) return -1;
    if (a > b) return 1;
    if (a == b) return (signbit(b) != 0) - (signbit(a) != 0);
    return (a != a) - (b != b);
}

static int al_cmp_bytes(const uint8_t *a, uint32_t an, const uint8_t *b, uint32_t bn) {
    uint32_t i;
    for (i = 0; i < an && i < bn; i++) {
        if (a[i] != b[i]) return a[i] < b[i] ? -1 : 1;
    }
    return (an > bn) - (an < bn);
}

static void al_swap_bytes(uint8_t *a, uint8_t *b, size_t n) {
    while (n-- > 0) {
        uint8_t t = *a;
        *a++ = *b;
        *b++ = t;
    }
}

static void al_reverse(void *base, uint32_t n, size_t size) {
    uint8_t *v = (uint8_t *)base;
    uint32_t i = 0, j = n;
    while (j > i + 1) {
        j--;
        al_swap_bytes(v + (size_t)i * size, v + (size_t)j * size, size);
        i++;
    }
}

/*
 * Heapsort: in place, with no element copied to the stack, so the checker's memory bound holds. It is
 * not stable, but values that cmp calls equal cannot be told apart, so the result is the interpreter's.
 */
/* next_permutation(): the next order in the order of cmp and 1, or, after the last, the first (ascending) and 0. */
static bool al_next_perm(void *base, uint32_t n, size_t size, int (*cmp)(const void *, const void *)) {
    uint8_t *v = (uint8_t *)base;
    uint32_t i = n > 0 ? n - 1 : 0, j, a, b;
    while (i > 0 && cmp(v + (size_t)(i - 1) * size, v + (size_t)i * size) >= 0) i--;
    if (i > 0) {
        j = n - 1;
        while (cmp(v + (size_t)j * size, v + (size_t)(i - 1) * size) <= 0) j--;
        al_swap_bytes(v + (size_t)(i - 1) * size, v + (size_t)j * size, size);
    }
    for (a = i, b = n > 0 ? n - 1 : 0; a < b; a++, b--) al_swap_bytes(v + (size_t)a * size, v + (size_t)b * size, size);
    return i > 0;
}

/* next_combination(): the next k of n positions in lexicographic order and 1, or after the last the first and 0. */
static bool al_next_comb(int64_t *v, uint32_t k, int64_t n, int line, int col) {
    uint32_t i, j;
    if (n < 0 || (int64_t)k > n) {
        al_out e = al_trap_begin("R0013");
        AL_PUTS(&e, "next_combination() needs 0 <= len(idx) <= n, found ");
        al_fmt_u64(&e, k);
        AL_PUTS(&e, " positions and n ");
        al_fmt_i64(&e, n);
        al_trap_end(&e, line, col);
    }
    for (i = k; i > 0; i--) {
        if (v[i - 1] < n - (int64_t)k + (int64_t)(i - 1)) {
            v[i - 1]++;
            for (j = i; j < k; j++) v[j] = v[j - 1] + 1;
            return true;
        }
    }
    for (j = 0; j < k; j++) v[j] = (int64_t)j;
    return false;
}

/* unique() of a str: the first of each byte, in order. */
static void al_unique_bytes(uint8_t *b, uint32_t *len) {
    uint8_t seen[256];
    uint32_t i, w = 0;
    for (i = 0; i < 256; i++) seen[i] = 0;
    for (i = 0; i < *len; i++) {
        if (!seen[b[i]]) {
            seen[b[i]] = 1;
            b[w++] = b[i];
        }
    }
    *len = w;
}

static void al_heapsort(void *base, uint32_t n, size_t size, int (*cmp)(const void *, const void *)) {
    uint8_t *v = (uint8_t *)base;
    uint32_t start = n / 2, end = n, root, child;
    while (end > 1) {
        if (start > 0) {
            start--;
        } else {
            end--;
            al_swap_bytes(v, v + (size_t)end * size, size);
        }
        root = start;
        while ((child = 2 * root + 1) < end) {
            if (child + 1 < end && cmp(v + (size_t)child * size, v + (size_t)(child + 1) * size) < 0) child++;
            if (cmp(v + (size_t)root * size, v + (size_t)child * size) >= 0) break;
            al_swap_bytes(v + (size_t)root * size, v + (size_t)child * size, size);
            root = child;
        }
    }
}

/* ---------------------------------------------------------------- money: as the interpreter's Money */

/* parse_decimal(): 1 and the value in *out, or 0. places is 0 to 18. */
static int al_parse_decimal(const uint8_t *s, uint32_t n, int64_t places, int64_t *out) {
    const uint64_t limit = (uint64_t)1 << 63;
    uint64_t mag = 0;
    uint32_t i = 0, digits = 0;
    int64_t decimals = -1, d;
    int neg = 0;
    if (i < n && (s[i] == '+' || s[i] == '-')) neg = s[i++] == '-';
    for (; i < n; i++) {
        uint8_t c = s[i];
        if (c == '.') {
            if (decimals >= 0) return 0;
            decimals = 0;
            continue;
        }
        if (c < '0' || c > '9') return 0;
        digits++;
        if (decimals >= 0 && decimals == places) {
            if (c != '0') return 0;
            continue;
        }
        if (decimals >= 0) decimals++;
        if (mag > (limit - (uint64_t)(c - '0')) / 10u) return 0;
        mag = mag * 10u + (uint64_t)(c - '0');
    }
    if (digits == 0) return 0;
    for (d = decimals > 0 ? decimals : 0; d < places; d++) {
        if (mag > limit / 10u) return 0;
        mag *= 10u;
    }
    if (mag == limit) {
        if (!neg) return 0;
        *out = INT64_MIN;
        return 1;
    }
    *out = neg ? -(int64_t)mag : (int64_t)mag;
    return 1;
}

/* format_decimal(): the magnitude mag, after a - if neg, with places decimals. */
static void al_fmt_decimal(al_out *o, uint64_t mag, int neg, int64_t places) {
    uint8_t d[20];
    uint32_t n = 0, total, k, p = (uint32_t)places;
    do {
        d[n++] = (uint8_t)('0' + mag % 10u);
        mag /= 10u;
    } while (mag > 0);
    if (neg) AL_PUTS(o, "-");
    total = n > p ? n : p + 1u;
    for (k = total; k > 0; k--) {
        uint8_t c = k <= n ? d[k - 1] : (uint8_t)'0';
        if (p > 0 && k == p) AL_PUTS(o, ".");
        al_put(o, &c, 1);
    }
}

/* (a * b) / m, which must be below 2^64, and its remainder: the 128-bit product of 32-bit halves, divided bit by bit. */
static uint64_t al_mul_div(uint64_t a, uint64_t b, uint64_t m, uint64_t *rem) {
    uint64_t a0 = a & 0xFFFFFFFFu, a1 = a >> 32, b0 = b & 0xFFFFFFFFu, b1 = b >> 32;
    uint64_t p00 = a0 * b0, p01 = a0 * b1, p10 = a1 * b0, p11 = a1 * b1;
    uint64_t mid = (p00 >> 32) + (p01 & 0xFFFFFFFFu) + (p10 & 0xFFFFFFFFu);
    uint64_t lo = (mid << 32) | (p00 & 0xFFFFFFFFu);
    uint64_t hi = p11 + (p01 >> 32) + (p10 >> 32) + (mid >> 32);
    uint64_t q = 0, r = 0;
    int i;
    for (i = 127; i >= 0; i--) {
        uint64_t bit = i >= 64 ? hi >> (i - 64) & 1u : lo >> i & 1u;
        uint64_t carry = r >> 63;
        r = r << 1 | bit;
        q <<= 1;
        if (carry || r >= m) {
            r -= m;
            q |= 1u;
        }
    }
    *rem = r;
    return q;
}

/* allocate(): the n parts of total in proportion to w, using rem (n of them) for the remainders. */
static void al_allocate(int64_t *parts, uint64_t *rem, const int64_t *w, uint32_t n, int64_t total, int line, int col) {
    uint64_t sum = 0, mag = total < 0 ? 0u - (uint64_t)total : (uint64_t)total, given = 0, left, k;
    uint32_t i;
    int ovf = 0;
    for (i = 0; i < n; i++) {
        if (w[i] < 0) {
            al_out e = al_trap_begin("R0013");
            AL_PUTS(&e, "allocate() needs weights that are not negative, found ");
            al_fmt_i64(&e, w[i]);
            al_trap_end(&e, line, col);
        }
    }
    for (i = 0; i < n; i++) {
        if ((uint64_t)w[i] > (uint64_t)INT64_MAX - sum) ovf = 1;
        else sum += (uint64_t)w[i];
    }
    if (!ovf && sum == 0) AL_TRAP("R0013", "allocate() needs a weight above 0", line, col);
    if (ovf) al_overflow("+", "i64", line, col);
    for (i = 0; i < n; i++) {
        uint64_t q = al_mul_div(mag, (uint64_t)w[i], sum, &rem[i]);
        parts[i] = (int64_t)q;
        given += q;
    }
    left = mag - given;
    for (k = 0; k < left; k++) {
        uint32_t best = n;
        for (i = 0; i < n; i++) {
            if (rem[i] > 0 && (best == n || rem[i] > rem[best])) best = i;
        }
        parts[best] = (int64_t)((uint64_t)parts[best] + 1u);
        rem[best] = 0;
    }
    if (total < 0) {
        for (i = 0; i < n; i++) parts[i] = (int64_t)(0u - (uint64_t)parts[i]);
    }
}

/* ---------------------------------------------------------------- statistics and more math */

/* percentile() of the n numbers d, sorted: linear between the two nearest ranks. */
static double al_percentile(const double *d, uint32_t n, double p) {
    double h = al_rnd(p / 100.0 * (double)(n - 1u)), frac;
    uint32_t lo;
    double fl = floor(h);
    lo = (uint32_t)fl;
    if (lo >= n - 1u) return d[n - 1u];
    frac = h - (double)lo;
    if (frac == 0.0 || d[lo] == d[lo + 1u]) return d[lo];
    return d[lo] + al_rnd((d[lo + 1u] - d[lo]) * frac);
}

static double al_m_hypot(double x, double y) {
    double a = x < 0 ? -x : x, b = y < 0 ? -y : y, t, scale = 1.0;
    if (isinf(x) || isinf(y)) return HUGE_VAL;
    if (x != x || y != y) return NAN;
    if (a < b) {
        t = a;
        a = b;
        b = t;
    }
    if (a == 0.0) return 0.0;
    if (a > 0x1p500) {
        a = al_rnd(a * 0x1p-600);
        b = al_rnd(b * 0x1p-600);
        scale = 0x1p600;
    } else if (a < 0x1p-500) {
        a = al_rnd(a * 0x1p600);
        b = al_rnd(b * 0x1p600);
        scale = 0x1p-600;
    }
    return al_rnd(sqrt(al_rnd(a * a) + al_rnd(b * b)) * scale);
}

static double al_m_cbrt(double x) {
    double a, y;
    if (x == 0.0 || x != x || isinf(x)) return x;
    a = x < 0 ? -x : x;
    y = al_m_pow(a, 1.0 / 3.0);
    y = y - (y - a / al_rnd(y * y)) / 3.0;
    return x < 0 ? -y : y;
}

static double al_m_expm1(double x) {
    double u = al_m_exp(x), um1;
    if (u == 1.0) return x;
    um1 = u - 1.0;
    if (um1 == -1.0) return -1.0;
    return al_rnd(um1 * x) / al_m_log(u);
}

static double al_m_tanh(double x) {
    double a, t, e;
    if (x != x) return x;
    a = x < 0 ? -x : x;
    if (a < 0x1p-28) return x;
    if (a > 22.0) {
        t = 1.0;
    } else {
        e = al_m_expm1(al_rnd(2.0 * a));
        t = e / (e + 2.0);
    }
    return x < 0 ? -t : t;
}

/* ---------------------------------------------------------------- dates: as the interpreter's Stdlib */

/* parse_time(): HH:MM or HH:MM:SS. */
static int al_parse_time(const uint8_t *b, uint32_t n, int64_t *out) {
    int64_t t = 0, v;
    uint32_t i;
    if ((n != 5 && n != 8) || b[2] != ':' || (n == 8 && b[5] != ':')) return 0;
    for (i = 0; i < n; i += 3) {
        if (b[i] < '0' || b[i] > '9' || b[i + 1] < '0' || b[i + 1] > '9') return 0;
        v = (b[i] - '0') * 10 + (b[i + 1] - '0');
        if (v > (i == 0 ? 23 : 59)) return 0;
        t = t * 60 + v;
    }
    *out = n == 5 ? t * 60 : t;
    return 1;
}

static int64_t al_day_of_year(int64_t z, int line, int col) {
    int64_t y, m, d;
    if (z < -719162 || z > 2932896) al_days_range_trap("day_of_year", z, line, col);
    al_date_from_days(z, &y, &m, &d, line, col);
    return z - al_days_of(y, 1, 1) + 1;
}

static void al_iso_week(int64_t z, int64_t *year, int64_t *week, int line, int col) {
    int64_t y, m, d, thursday;
    if (z < -719162 || z > 2932896) al_days_range_trap("iso_week", z, line, col);
    thursday = z - al_weekday(z) + 4;
    al_date_from_days(thursday, &y, &m, &d, line, col);
    *year = y;
    *week = (thursday - al_days_of(y, 1, 1)) / 7 + 1;
}

/* ---------------------------------------------------------------- the web: as the interpreter's WebText */

static int al_alpha(uint8_t c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
}

static int al_digit(uint8_t c) {
    return c >= '0' && c <= '9';
}

static int al_hexd(uint8_t c) {
    return al_digit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
}

static uint32_t al_hexv(uint8_t c) {
    return al_digit(c) ? (uint32_t)(c - '0') : (uint32_t)((c | 0x20) - 'a' + 10);
}

/*
 * The URL in b: 1 and its parts in p, as offsets: the scheme 0..p[0], the host p[1]..p[2], the port p[3]..p[4], the path
 * p[5]..p[6], the query p[7]..p[8] (p[7] is n + 1 when there is no ?); or 0.
 */
static int al_url_parse(const uint8_t *b, uint32_t n, uint32_t *p) {
    uint32_t i, end, at = n, from, k, portFrom, portTo, pathTo, port = 0;
    for (i = 0; i < n; i++) {
        if (b[i] < 0x21 || b[i] > 0x7e || b[i] == '\\') return 0;
    }
    if (n == 0 || !al_alpha(b[0])) return 0;
    i = 1;
    while (i < n && (al_alpha(b[i]) || al_digit(b[i]) || b[i] == '+' || b[i] == '-' || b[i] == '.')) i++;
    if (i + 2 >= n || b[i] != ':' || b[i + 1] != '/' || b[i + 2] != '/') return 0;
    p[0] = i;
    from = i + 3;
    end = from;
    while (end < n && b[end] != '/' && b[end] != '?' && b[end] != '#') end++;
    for (k = from; k < end; k++) {
        if (b[k] == '@') {
            if (at != n) return 0;
            at = k;
        }
    }
    p[1] = at != n ? at + 1 : from;
    k = p[1];
    if (k < end && b[k] == '[') {
        k++;
        while (k < end && (al_hexd(b[k]) || b[k] == ':' || b[k] == '.')) k++;
        if (k >= end || b[k] != ']' || k == p[1] + 1) return 0;
        p[2] = ++k;
    } else {
        while (k < end && (al_alpha(b[k]) || al_digit(b[k]) || b[k] == '-' || b[k] == '.' || b[k] == '_')) k++;
        if (k == p[1]) return 0;
        p[2] = k;
    }
    portFrom = p[2];
    portTo = p[2];
    if (k < end) {
        if (b[k] != ':') return 0;
        portFrom = ++k;
        while (k < end && al_digit(b[k]) && k - portFrom < 5) port = port * 10u + (uint32_t)(b[k++] - '0');
        if (k < end || port > 65535u) return 0;
        portTo = k;
    }
    p[3] = portFrom;
    p[4] = portTo;
    pathTo = end;
    while (pathTo < n && b[pathTo] != '?' && b[pathTo] != '#') pathTo++;
    p[5] = end;
    p[6] = pathTo;
    p[7] = n + 1;
    p[8] = n + 1;
    if (pathTo < n && b[pathTo] == '?') {
        p[7] = pathTo + 1;
        p[8] = p[7];
        while (p[8] < n && b[p[8]] != '#') p[8]++;
    }
    return 1;
}

/* url_scheme (0), url_host (1) or url_path (2) of b into out: 1, or 0 if b is not a URL. */
static int al_url_part(uint8_t *out, uint32_t *len, const uint8_t *b, uint32_t n, int which) {
    uint32_t p[9], from, to, i;
    if (!al_url_parse(b, n, p)) return 0;
    from = which == 0 ? 0u : which == 1 ? p[1] : p[5];
    to = which == 0 ? p[0] : which == 1 ? p[2] : p[6];
    for (i = from; i < to; i++) out[i - from] = which < 2 && b[i] >= 'A' && b[i] <= 'Z' ? (uint8_t)(b[i] + 32) : b[i];
    *len = to - from;
    return 1;
}

static int al_scheme_is(const uint8_t *b, uint32_t n, const char *s) {
    uint32_t i;
    for (i = 0; i < n; i++) {
        uint8_t c = b[i] >= 'A' && b[i] <= 'Z' ? (uint8_t)(b[i] + 32) : b[i];
        if (s[i] == 0 || (uint8_t)s[i] != c) return 0;
    }
    return s[n] == 0;
}

/* url_port(): 1 and the port in *out, or 0. */
static int al_url_port(const uint8_t *b, uint32_t n, int64_t *out) {
    uint32_t p[9], i;
    int64_t port = 0;
    if (!al_url_parse(b, n, p)) return 0;
    if (p[4] > p[3]) {
        for (i = p[3]; i < p[4]; i++) port = port * 10 + (b[i] - '0');
        *out = port;
        return 1;
    }
    if (al_scheme_is(b, p[0], "http") || al_scheme_is(b, p[0], "ws")) {
        *out = 80;
        return 1;
    }
    if (al_scheme_is(b, p[0], "https") || al_scheme_is(b, p[0], "wss")) {
        *out = 443;
        return 1;
    }
    return 0;
}

/* b[from..to] with + as a space and %XX as its byte, into out: its length, or -1 for a bad %. */
static int64_t al_form_decode(const uint8_t *b, uint32_t from, uint32_t to, uint8_t *out) {
    uint32_t i, n = 0;
    for (i = from; i < to; i++) {
        if (b[i] == '%') {
            if (i + 2 >= to || !al_hexd(b[i + 1]) || !al_hexd(b[i + 2])) return -1;
            out[n++] = (uint8_t)(al_hexv(b[i + 1]) * 16u + al_hexv(b[i + 2]));
            i += 2;
        } else {
            out[n++] = b[i] == '+' ? (uint8_t)' ' : b[i];
        }
    }
    return (int64_t)n;
}

/* query_get(): 1 and the value in out, or 0. out holds n bytes. */
static int al_query_get(uint8_t *out, uint32_t *len, const uint8_t *b, uint32_t n, const uint8_t *key, uint32_t kn) {
    uint32_t p[9], i, end, eq;
    int64_t m;
    if (!al_url_parse(b, n, p) || p[7] > n) return 0;
    i = p[7];
    while (i <= p[8]) {
        end = i;
        while (end < p[8] && b[end] != '&') end++;
        eq = i;
        while (eq < end && b[eq] != '=') eq++;
        if (end > i) {
            m = al_form_decode(b, i, eq, out);
            uint32_t k = 0;
            while (m == (int64_t)kn && k < kn && out[k] == key[k]) k++;
            if (m == (int64_t)kn && k == kn) {
                m = eq < end ? al_form_decode(b, eq + 1, end, out) : 0;
                if (m < 0) return 0;
                *len = (uint32_t)m;
                return 1;
            }
        }
        i = end + 1;
    }
    return 0;
}

/* ---- json_get */

static uint32_t al_jws(const uint8_t *b, uint32_t n, uint32_t i) {
    while (i < n && (b[i] == ' ' || b[i] == '\t' || b[i] == '\n' || b[i] == '\r')) i++;
    return i;
}

static int64_t al_jhex4(const uint8_t *b, uint32_t n, uint32_t i) {
    int64_t v = 0;
    uint32_t k;
    if (i + 4 > n) return -1;
    for (k = 0; k < 4; k++) {
        if (!al_hexd(b[i + k])) return -1;
        v = v * 16 + (int64_t)al_hexv(b[i + k]);
    }
    return v;
}

static uint32_t al_jput_utf8(uint8_t *out, uint32_t o, uint32_t cp) {
    uint32_t n = cp < 0x80u ? 1u : cp < 0x800u ? 2u : cp < 0x10000u ? 3u : 4u, k;
    if (out != 0) {
        if (n == 1) {
            out[o] = (uint8_t)cp;
        } else {
            for (k = n - 1; k > 0; k--) {
                out[o + k] = (uint8_t)(0x80u | (cp & 0x3fu));
                cp >>= 6;
            }
            out[o] = (uint8_t)((n == 2 ? 0xc0u : n == 3 ? 0xe0u : 0xf0u) | cp);
        }
    }
    return o + n;
}

/* The escape at b[*i], a backslash: its code point, a surrogate pair joined, with *i moved past it; or -1. */
static int64_t al_jescape(const uint8_t *b, uint32_t n, uint32_t *at) {
    uint32_t i = *at;
    uint8_t e;
    int64_t cp, lo;
    if (i + 1 >= n) return -1;
    e = b[i + 1];
    i += 2;
    switch (e) {
    case '"': case '\\': case '/': cp = e; break;
    case 'b': cp = 8; break;
    case 'f': cp = 12; break;
    case 'n': cp = 10; break;
    case 'r': cp = 13; break;
    case 't': cp = 9; break;
    case 'u':
        cp = al_jhex4(b, n, i);
        if (cp < 0) return -1;
        i += 4;
        if (cp >= 0xdc00 && cp <= 0xdfff) return -1;
        if (cp >= 0xd800 && cp <= 0xdbff) {
            if (i + 1 >= n || b[i] != '\\' || b[i + 1] != 'u') return -1;
            lo = al_jhex4(b, n, i + 2);
            if (lo < 0xdc00 || lo > 0xdfff) return -1;
            i += 6;
            cp = 0x10000 + ((cp - 0xd800) << 10) + (lo - 0xdc00);
        }
        break;
    default: return -1;
    }
    *at = i;
    return cp;
}

/* The JSON string at b[i], decoded into out unless out is 0: the position after it, and its length in *len; or -1. */
static int64_t al_jstring(const uint8_t *b, uint32_t n, uint32_t i, uint8_t *out, uint32_t *len) {
    uint32_t o = 0;
    i++;
    while (i < n) {
        uint8_t c = b[i];
        int64_t cp;
        if (c == '"') {
            *len = o;
            return (int64_t)i + 1;
        }
        if (c < 0x20) return -1;
        if (c != '\\') {
            if (out != 0) out[o] = c;
            o++;
            i++;
            continue;
        }
        cp = al_jescape(b, n, &i);
        if (cp < 0) return -1;
        o = al_jput_utf8(out, o, (uint32_t)cp);
    }
    return -1;
}

static int64_t al_jnumber(const uint8_t *b, uint32_t n, uint32_t i) {
    if (i < n && b[i] == '-') i++;
    if (i >= n || !al_digit(b[i])) return -1;
    if (b[i] == '0') {
        i++;
    } else {
        while (i < n && al_digit(b[i])) i++;
    }
    if (i < n && b[i] == '.') {
        i++;
        if (i >= n || !al_digit(b[i])) return -1;
        while (i < n && al_digit(b[i])) i++;
    }
    if (i < n && (b[i] == 'e' || b[i] == 'E')) {
        i++;
        if (i < n && (b[i] == '+' || b[i] == '-')) i++;
        if (i >= n || !al_digit(b[i])) return -1;
        while (i < n && al_digit(b[i])) i++;
    }
    return (int64_t)i;
}

static int64_t al_jword(const uint8_t *b, uint32_t n, uint32_t i, const char *w) {
    uint32_t k;
    for (k = 0; w[k] != 0; k++) {
        if (i + k >= n || b[i + k] != (uint8_t)w[k]) return -1;
    }
    return (int64_t)(i + k);
}

/* A key of an object at b[i] and its ':': the position after the ':', or -1. */
static int64_t al_jkey(const uint8_t *b, uint32_t n, uint32_t i) {
    uint32_t len;
    int64_t r;
    if (i >= n || b[i] != '"') return -1;
    r = al_jstring(b, n, i, 0, &len);
    if (r < 0) return -1;
    i = al_jws(b, n, (uint32_t)r);
    if (i >= n || b[i] != ':') return -1;
    return (int64_t)i + 1;
}

/* The JSON value at b[i]: the position after it, or -1 if it is not well-formed or nested more than 64 deep. */
static int64_t al_jskip(const uint8_t *b, uint32_t n, uint32_t i) {
    uint64_t in_object = 0;
    int depth = 0, want = 1;
    uint32_t len;
    int64_t r;
    for (;;) {
        i = al_jws(b, n, i);
        if (want) {
            uint8_t c;
            if (i >= n) return -1;
            c = b[i];
            if (c == '[' || c == '{') {
                if (depth == 64) return -1;
                in_object = in_object << 1 | (c == '{' ? 1u : 0u);
                depth++;
                i = al_jws(b, n, i + 1);
                if (i < n && b[i] == (c == '[' ? ']' : '}')) {
                    i++;
                    depth--;
                    in_object >>= 1;
                    want = 0;
                } else if (c == '{') {
                    r = al_jkey(b, n, i);
                    if (r < 0) return -1;
                    i = (uint32_t)r;
                }
                continue;
            }
            r = c == '"' ? al_jstring(b, n, i, 0, &len) : c == 't' ? al_jword(b, n, i, "true")
                : c == 'f' ? al_jword(b, n, i, "false") : c == 'n' ? al_jword(b, n, i, "null") : al_jnumber(b, n, i);
            if (r < 0) return -1;
            i = (uint32_t)r;
            want = 0;
            continue;
        }
        if (depth == 0) return (int64_t)i;
        if (i >= n) return -1;
        if (b[i] == ((in_object & 1u) ? '}' : ']')) {
            i++;
            depth--;
            in_object >>= 1;
            continue;
        }
        if (b[i] != ',') return -1;
        i = al_jws(b, n, i + 1);
        if (in_object & 1u) {
            r = al_jkey(b, n, i);
            if (r < 0) return -1;
            i = (uint32_t)r;
        }
        want = 1;
    }
}

/* Whether the well-formed JSON string at b[i] decodes to the n bytes of t. */
static int al_jkey_is(const uint8_t *b, uint32_t bn, uint32_t i, const uint8_t *t, uint32_t n) {
    uint8_t one[4];
    uint32_t o = 0, m, k;
    i++;
    while (b[i] != '"') {
        if (b[i] != '\\') {
            if (o >= n || t[o] != b[i]) return 0;
            o++;
            i++;
            continue;
        }
        m = al_jput_utf8(one, 0, (uint32_t)al_jescape(b, bn, &i));
        for (k = 0; k < m; k++) {
            if (o >= n || t[o] != one[k]) return 0;
            o++;
        }
    }
    return o == n;
}

/*
 * Where the value at the pointer ptr starts in the JSON text b, as json_get finds it: 1 and its position in *where, or 0.
 * out, which holds n bytes, is where the tokens of the pointer are unescaped.
 */
static int al_json_at(uint8_t *out, const uint8_t *b, uint32_t n, const uint8_t *ptr, uint32_t pn, uint32_t *where) {
    uint32_t at, p = 0, i, len, tlen;
    int64_t r;
    if (!al_is_utf8(b, n) || (pn > 0 && ptr[0] != '/')) return 0;
    at = al_jws(b, n, 0);
    r = al_jskip(b, n, at);
    if (r < 0 || al_jws(b, n, (uint32_t)r) != n) return 0;
    while (p < pn) {
        /* The next token, unescaped into out. A token longer than the text matches no key and no index, and would
           not fit in out, which holds n bytes. */
        p++;
        tlen = 0;
        while (p < pn && ptr[p] != '/') {
            if (tlen == n) return 0;
            if (ptr[p] == '~') {
                if (p + 1 >= pn || (ptr[p + 1] != '0' && ptr[p + 1] != '1')) return 0;
                out[tlen++] = ptr[p + 1] == '0' ? (uint8_t)'~' : (uint8_t)'/';
                p += 2;
            } else {
                out[tlen++] = ptr[p++];
            }
        }
        if (b[at] == '{') {
            int64_t found = -1;
            i = al_jws(b, n, at + 1);
            while (b[i] == '"') {
                int match = al_jkey_is(b, n, i, out, tlen);
                r = al_jstring(b, n, i, 0, &len);
                i = al_jws(b, n, al_jws(b, n, (uint32_t)r) + 1);
                if (match) {
                    if (found >= 0) return 0;
                    found = (int64_t)i;
                }
                i = al_jws(b, n, (uint32_t)al_jskip(b, n, i));
                if (b[i] == ',') i = al_jws(b, n, i + 1);
            }
            if (found < 0) return 0;
            at = (uint32_t)found;
        } else if (b[at] == '[') {
            uint64_t index = 0, k;
            if (tlen == 0 || (tlen > 1 && out[0] == '0')) return 0;
            for (k = 0; k < tlen; k++) {
                if (!al_digit(out[k]) || index > 2147483647u) return 0;
                index = index * 10u + (uint64_t)(out[k] - '0');
            }
            i = al_jws(b, n, at + 1);
            if (b[i] == ']') return 0;
            for (k = 0; k < index; k++) {
                i = al_jws(b, n, (uint32_t)al_jskip(b, n, i));
                if (b[i] == ']') return 0;
                i = al_jws(b, n, i + 1);
            }
            at = i;
        } else {
            return 0;
        }
    }
    *where = at;
    return 1;
}

/* json_get(): 1 and the value in out (which holds n bytes), or 0. */
static int al_json_get(uint8_t *out, uint32_t *olen, const uint8_t *b, uint32_t n, const uint8_t *ptr, uint32_t pn) {
    uint32_t at, i;
    int64_t r;
    if (!al_json_at(out, b, n, ptr, pn, &at)) return 0;
    if (b[at] == '"') {
        (void)al_jstring(b, n, at, out, olen);
        return 1;
    }
    r = al_jskip(b, n, at);
    /* al_jskip also passes the whitespace after the value, which is not part of it: {"a": 1 } has a at "1". */
    while ((uint32_t)r > at && (b[r - 1] == ' ' || b[r - 1] == '\t' || b[r - 1] == '\n' || b[r - 1] == '\r')) r--;
    for (i = at; i < (uint32_t)r; i++) out[i - at] = b[i];
    *olen = (uint32_t)r - at;
    return 1;
}

/* ---- escaping */

static void al_fmt_html(al_out *o, const uint8_t *s, uint32_t n) {
    uint32_t i;
    for (i = 0; i < n; i++) {
        switch (s[i]) {
        case '&': AL_PUTS(o, "&amp;"); break;
        case '<': AL_PUTS(o, "&lt;"); break;
        case '>': AL_PUTS(o, "&gt;"); break;
        case '"': AL_PUTS(o, "&quot;"); break;
        case '\'': AL_PUTS(o, "&#39;"); break;
        default: al_put(o, s + i, 1); break;
        }
    }
}

static void al_fmt_csv(al_out *o, const uint8_t *s, uint32_t n, uint8_t sep) {
    uint32_t i;
    int quote = 0;
    int guard = n > 0 && (s[0] == '=' || s[0] == '+' || s[0] == '-' || s[0] == '@' || s[0] == '\t' || s[0] == '\r')
        && !al_is_float(s, n);
    for (i = 0; i < n; i++) {
        if (s[i] == sep || s[i] == '"' || s[i] == '\r' || s[i] == '\n') quote = 1;
    }
    if (quote) AL_PUTS(o, "\"");
    if (guard) AL_PUTS(o, "'");
    for (i = 0; i < n; i++) {
        if (s[i] == '"') AL_PUTS(o, "\"");
        al_put(o, s + i, 1);
    }
    if (quote) AL_PUTS(o, "\"");
}

/* ---- Base64 for URLs */

static void al_fmt_base64url(al_out *o, const uint8_t *d, uint32_t n) {
    al_fmt_b64(o, d, n, "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_", 1);
}

/* base64url_decode(): 1 and the bytes in out, or 0; with or without the = padding. */
static int al_b64url_decode(uint8_t *out, uint32_t *len, const uint8_t *s, uint32_t n) {
    uint32_t pad = (4u - n % 4u) % 4u, total = n + pad, i, w = 0;
    if (n % 4u == 1u) return 0;
    for (i = 0; i < total; i += 4) {
        int last = i + 4 == total, pads = 0, j;
        uint32_t v = 0;
        for (j = 0; j < 4; j++) {
            uint32_t idx = i + (uint32_t)j;
            uint8_t c = idx < n ? s[idx] : (uint8_t)'=';
            int x;
            if (c == '+' || c == '/' || (c == '=' && idx < n && pad > 0)) return 0;
            c = c == '-' ? (uint8_t)'+' : c == '_' ? (uint8_t)'/' : c;
            if (c == '=' && last && j >= 2) {
                pads++;
                v <<= 6;
                continue;
            }
            x = al_sextet(c);
            if (x < 0 || pads > 0) return 0;
            v = v << 6 | (uint32_t)x;
        }
        out[w++] = (uint8_t)(v >> 16);
        if (pads < 2) out[w++] = (uint8_t)(v >> 8);
        if (pads < 1) out[w++] = (uint8_t)v;
    }
    *len = w;
    return 1;
}

/* ---- fitting text */

/* truncate(): the bytes of s kept before the suffix when s is longer than max bytes. */
static uint32_t al_truncate_keep(const uint8_t *s, uint64_t max, uint32_t suffix) {
    uint32_t keep = (uint32_t)(max - suffix);
    while (keep > 0 && (s[keep] & 0xC0u) == 0x80u) keep--;
    return keep;
}

static uint32_t al_collapse_space(uint8_t *out, const uint8_t *s, uint32_t n) {
    uint32_t i, w = 0;
    int space = 0;
    for (i = 0; i < n; i++) {
        if (al_is_space(s[i])) {
            space = w > 0;
        } else {
            if (space) out[w++] = ' ';
            space = 0;
            out[w++] = s[i];
        }
    }
    return w;
}

/* ---------------------------------------------------------------- the toolkit: as the interpreter's Toolkit */

/* ---- IP addresses */

/* The IPv4 address in b[from..to] into out[0..4]: 1, or 0. */
static int al_ipv4(const uint8_t *b, uint32_t from, uint32_t to, uint8_t *out) {
    uint32_t i = from, start, v;
    int part;
    for (part = 0; part < 4; part++) {
        if (part > 0) {
            if (i >= to || b[i] != '.') return 0;
            i++;
        }
        start = i;
        v = 0;
        while (i < to && al_digit(b[i]) && i - start < 3) v = v * 10u + (uint32_t)(b[i++] - '0');
        if (i == start || v > 255u || (i - start > 1 && b[start] == '0')) return 0;
        out[part] = (uint8_t)v;
    }
    return i == to;
}

static int al_hexval(uint8_t c) {
    return al_hexd(c) ? (int)al_hexv(c) : -1;
}

/* The IPv6 address in b[from..to] into out[0..16]: 1, or 0. */
static int al_ipv6(const uint8_t *b, uint32_t from, uint32_t to, uint8_t *out) {
    uint32_t k = 0, i = from, start, v, tail, j;
    int64_t gap = -1;
    for (j = 0; j < 16; j++) out[j] = 0;
    if (i == to) return 0;
    if (b[i] == ':') {
        if (to - i < 2 || b[i + 1] != ':') return 0;
        gap = 0;
        i += 2;
    }
    while (i < to) {
        if (k == 16) return 0;
        start = i;
        v = 0;
        while (i < to && al_hexval(b[i]) >= 0 && i - start < 5) v = v * 16u + (uint32_t)al_hexval(b[i++]);
        if (i < to && b[i] == '.') {
            if (k > 12 || !al_ipv4(b, start, to, out + k)) return 0;
            k += 4;
            break;
        }
        if (i == start || i - start > 4) return 0;
        out[k++] = (uint8_t)(v >> 8);
        out[k++] = (uint8_t)v;
        if (i == to) break;
        if (b[i] != ':') return 0;
        i++;
        if (i < to && b[i] == ':') {
            if (gap >= 0) return 0;
            gap = (int64_t)k;
            i++;
        } else if (i == to) {
            return 0;
        }
    }
    if (gap < 0) return k == 16;
    if (k == 16) return 0;
    tail = k - (uint32_t)gap;
    for (j = 0; j < tail; j++) out[15 - j] = out[k - 1 - j];
    for (j = (uint32_t)gap; j < 16 - tail; j++) out[j] = 0;
    return 1;
}

/* is_ip(): 4 or 16 with the address in out, or 0. */
static int al_ip_parse(const uint8_t *b, uint32_t n, uint8_t *out) {
    uint32_t i;
    if (n >= 2 && b[0] == '[' && b[n - 1] == ']') return al_ipv6(b, 1, n - 1, out) ? 16 : 0;
    for (i = 0; i < n; i++) {
        if (b[i] == ':') return al_ipv6(b, 0, n, out) ? 16 : 0;
    }
    return al_ipv4(b, 0, n, out) ? 4 : 0;
}

static int al_public_v4(const uint8_t *a) {
    uint32_t a0 = a[0], a1 = a[1], a2 = a[2];
    return !(a0 == 0 || a0 == 10 || a0 == 127 || a0 >= 224
        || (a0 == 100 && (a1 & 0xc0u) == 64)
        || (a0 == 169 && a1 == 254)
        || (a0 == 172 && (a1 & 0xf0u) == 16)
        || (a0 == 192 && a1 == 0 && (a2 == 0 || a2 == 2))
        || (a0 == 192 && a1 == 88 && a2 == 99)
        || (a0 == 192 && a1 == 168)
        || (a0 == 198 && (a1 & 0xfeu) == 18)
        || (a0 == 198 && a1 == 51 && a2 == 100)
        || (a0 == 203 && a1 == 0 && a2 == 113));
}

static int al_zeros(const uint8_t *a, uint32_t from, uint32_t to) {
    uint32_t i;
    for (i = from; i < to; i++) {
        if (a[i] != 0) return 0;
    }
    return 1;
}

static bool al_is_public_ip(const uint8_t *b, uint32_t n) {
    uint8_t a[16];
    int kind = al_ip_parse(b, n, a);
    if (kind == 0) return false;
    if (kind == 4) return al_public_v4(a) != 0;
    if (al_zeros(a, 0, 10) && a[10] == 0xff && a[11] == 0xff) return al_public_v4(a + 12) != 0;
    if (a[0] == 0 && a[1] == 0x64 && a[2] == 0xff && a[3] == 0x9b && al_zeros(a, 4, 12)) return al_public_v4(a + 12) != 0;
    if ((a[0] & 0xe0u) != 0x20) return false;
    if (a[0] == 0x20 && a[1] == 0x01 && (a[2] & 0xfeu) == 0) return false;
    if (a[0] == 0x20 && a[1] == 0x01 && a[2] == 0x0d && a[3] == 0xb8) return false;
    if (a[0] == 0x20 && a[1] == 0x02) return false;
    return !(a[0] == 0x3f && a[1] == 0xff && (a[2] & 0xf0u) == 0);
}

/* An address of kind 4 or 16 in a as 16 bytes, an IPv4 one as ::ffff:a.b.c.d. */
static void al_as16(uint8_t *a, int kind) {
    int i;
    if (kind == 16) return;
    for (i = 3; i >= 0; i--) a[12 + i] = a[i];
    for (i = 0; i < 10; i++) a[i] = 0;
    a[10] = 0xff;
    a[11] = 0xff;
}

/* The network in b: 1 with its address as 16 bytes in net and its prefix length among them in net[16], or 0. */
static int al_cidr_parse(const uint8_t *b, uint32_t n, uint8_t *net) {
    int64_t slash = -1;
    uint32_t i, len = 0;
    int kind;
    for (i = 0; i < n; i++) {
        if (b[i] == '/') slash = (int64_t)i;
    }
    if (slash < 0 || (uint32_t)slash == n - 1 || n - (uint32_t)slash - 1 > 3 || (n - (uint32_t)slash - 1 > 1 && b[slash + 1] == '0')) {
        return 0;
    }
    for (i = (uint32_t)slash + 1; i < n; i++) {
        if (!al_digit(b[i])) return 0;
        len = len * 10u + (uint32_t)(b[i] - '0');
    }
    if (slash > 0 && b[0] == '[') return 0;
    kind = al_ip_parse(b, (uint32_t)slash, net);
    if (kind == 0 || len > (uint32_t)kind * 8u) return 0;
    al_as16(net, kind);
    net[16] = (uint8_t)(kind == 4 ? 96u + len : len);
    return 1;
}

static bool al_cidr_contains(const uint8_t *net, const uint8_t *b, uint32_t n) {
    uint8_t x[16];
    int kind = al_ip_parse(b, n, x), bits = net[16], i;
    if (kind == 0) return false;
    al_as16(x, kind);
    for (i = 0; i < 16 && bits > 0; i++, bits -= 8) {
        uint32_t mask = bits >= 8 ? 0xffu : (0xffu << (8 - bits)) & 0xffu;
        if (((uint32_t)(x[i] ^ net[i]) & mask) != 0) return false;
    }
    return true;
}

/* ---- SHA-1 and SHA-512, as running digests */

typedef struct {
    uint32_t h[5];
    uint8_t buf[64];
    uint32_t used;
    uint64_t total;
} al_sha1_ctx;

static uint32_t al_rol32(uint32_t x, int n) {
    return x << n | x >> (32 - n);
}

static void al_sha1_block(uint32_t *h, const uint8_t *p) {
    uint32_t w[80], a, b, c, d, e, f, k, t;
    int i;
    for (i = 0; i < 16; i++) {
        w[i] = (uint32_t)p[4 * i] << 24 | (uint32_t)p[4 * i + 1] << 16 | (uint32_t)p[4 * i + 2] << 8 | (uint32_t)p[4 * i + 3];
    }
    for (i = 16; i < 80; i++) w[i] = al_rol32(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
    a = h[0]; b = h[1]; c = h[2]; d = h[3]; e = h[4];
    for (i = 0; i < 80; i++) {
        if (i < 20) {
            f = (b & c) | (~b & d);
            k = 0x5a827999u;
        } else if (i < 40) {
            f = b ^ c ^ d;
            k = 0x6ed9eba1u;
        } else if (i < 60) {
            f = (b & c) | (b & d) | (c & d);
            k = 0x8f1bbcdcu;
        } else {
            f = b ^ c ^ d;
            k = 0xca62c1d6u;
        }
        t = al_rol32(a, 5) + f + e + k + w[i];
        e = d; d = c; c = al_rol32(b, 30); b = a; a = t;
    }
    h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e;
}

static void al_sha1_init(al_sha1_ctx *x) {
    x->h[0] = 0x67452301u;
    x->h[1] = 0xefcdab89u;
    x->h[2] = 0x98badcfeu;
    x->h[3] = 0x10325476u;
    x->h[4] = 0xc3d2e1f0u;
    x->used = 0;
    x->total = 0;
}

static void al_sha1_add(al_sha1_ctx *x, const uint8_t *d, uint32_t n) {
    uint32_t i;
    x->total += n;
    for (i = 0; i < n; i++) {
        x->buf[x->used++] = d[i];
        if (x->used == 64) {
            al_sha1_block(x->h, x->buf);
            x->used = 0;
        }
    }
}

/* The digest, 20 bytes, into out. */
static void al_sha1_end(al_sha1_ctx *x, uint8_t *out) {
    uint64_t bits = x->total * 8u;
    uint8_t one = 0x80, zero = 0, len[8];
    int i;
    al_sha1_add(x, &one, 1);
    while (x->used != 56) al_sha1_add(x, &zero, 1);
    for (i = 0; i < 8; i++) len[i] = (uint8_t)(bits >> (56 - 8 * i));
    al_sha1_add(x, len, 8);
    for (i = 0; i < 20; i++) out[i] = (uint8_t)(x->h[i / 4] >> (24 - 8 * (i % 4)));
}

typedef struct {
    uint64_t h[8];
    uint8_t buf[128];
    uint32_t used;
    uint64_t total;
} al_sha512_ctx;

static uint64_t al_ror64(uint64_t x, int n) {
    return x >> n | x << (64 - n);
}

static void al_sha512_block(uint64_t *h, const uint8_t *p) {
    static const uint64_t k[80] = {
        UINT64_C(0x428a2f98d728ae22), UINT64_C(0x7137449123ef65cd), UINT64_C(0xb5c0fbcfec4d3b2f), UINT64_C(0xe9b5dba58189dbbc),
        UINT64_C(0x3956c25bf348b538), UINT64_C(0x59f111f1b605d019), UINT64_C(0x923f82a4af194f9b), UINT64_C(0xab1c5ed5da6d8118),
        UINT64_C(0xd807aa98a3030242), UINT64_C(0x12835b0145706fbe), UINT64_C(0x243185be4ee4b28c), UINT64_C(0x550c7dc3d5ffb4e2),
        UINT64_C(0x72be5d74f27b896f), UINT64_C(0x80deb1fe3b1696b1), UINT64_C(0x9bdc06a725c71235), UINT64_C(0xc19bf174cf692694),
        UINT64_C(0xe49b69c19ef14ad2), UINT64_C(0xefbe4786384f25e3), UINT64_C(0x0fc19dc68b8cd5b5), UINT64_C(0x240ca1cc77ac9c65),
        UINT64_C(0x2de92c6f592b0275), UINT64_C(0x4a7484aa6ea6e483), UINT64_C(0x5cb0a9dcbd41fbd4), UINT64_C(0x76f988da831153b5),
        UINT64_C(0x983e5152ee66dfab), UINT64_C(0xa831c66d2db43210), UINT64_C(0xb00327c898fb213f), UINT64_C(0xbf597fc7beef0ee4),
        UINT64_C(0xc6e00bf33da88fc2), UINT64_C(0xd5a79147930aa725), UINT64_C(0x06ca6351e003826f), UINT64_C(0x142929670a0e6e70),
        UINT64_C(0x27b70a8546d22ffc), UINT64_C(0x2e1b21385c26c926), UINT64_C(0x4d2c6dfc5ac42aed), UINT64_C(0x53380d139d95b3df),
        UINT64_C(0x650a73548baf63de), UINT64_C(0x766a0abb3c77b2a8), UINT64_C(0x81c2c92e47edaee6), UINT64_C(0x92722c851482353b),
        UINT64_C(0xa2bfe8a14cf10364), UINT64_C(0xa81a664bbc423001), UINT64_C(0xc24b8b70d0f89791), UINT64_C(0xc76c51a30654be30),
        UINT64_C(0xd192e819d6ef5218), UINT64_C(0xd69906245565a910), UINT64_C(0xf40e35855771202a), UINT64_C(0x106aa07032bbd1b8),
        UINT64_C(0x19a4c116b8d2d0c8), UINT64_C(0x1e376c085141ab53), UINT64_C(0x2748774cdf8eeb99), UINT64_C(0x34b0bcb5e19b48a8),
        UINT64_C(0x391c0cb3c5c95a63), UINT64_C(0x4ed8aa4ae3418acb), UINT64_C(0x5b9cca4f7763e373), UINT64_C(0x682e6ff3d6b2b8a3),
        UINT64_C(0x748f82ee5defb2fc), UINT64_C(0x78a5636f43172f60), UINT64_C(0x84c87814a1f0ab72), UINT64_C(0x8cc702081a6439ec),
        UINT64_C(0x90befffa23631e28), UINT64_C(0xa4506cebde82bde9), UINT64_C(0xbef9a3f7b2c67915), UINT64_C(0xc67178f2e372532b),
        UINT64_C(0xca273eceea26619c), UINT64_C(0xd186b8c721c0c207), UINT64_C(0xeada7dd6cde0eb1e), UINT64_C(0xf57d4f7fee6ed178),
        UINT64_C(0x06f067aa72176fba), UINT64_C(0x0a637dc5a2c898a6), UINT64_C(0x113f9804bef90dae), UINT64_C(0x1b710b35131c471b),
        UINT64_C(0x28db77f523047d84), UINT64_C(0x32caab7b40c72493), UINT64_C(0x3c9ebe0a15c9bebc), UINT64_C(0x431d67c49c100d4c),
        UINT64_C(0x4cc5d4becb3e42b6), UINT64_C(0x597f299cfc657e2a), UINT64_C(0x5fcb6fab3ad6faec), UINT64_C(0x6c44198c4a475817)};
    uint64_t w[80], a, b, c, d, e, f, g, hh;
    int i, j;
    for (i = 0; i < 16; i++) {
        w[i] = 0;
        for (j = 0; j < 8; j++) w[i] = w[i] << 8 | p[8 * i + j];
    }
    for (i = 16; i < 80; i++) {
        uint64_t s0 = al_ror64(w[i - 15], 1) ^ al_ror64(w[i - 15], 8) ^ (w[i - 15] >> 7);
        uint64_t s1 = al_ror64(w[i - 2], 19) ^ al_ror64(w[i - 2], 61) ^ (w[i - 2] >> 6);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    a = h[0]; b = h[1]; c = h[2]; d = h[3]; e = h[4]; f = h[5]; g = h[6]; hh = h[7];
    for (i = 0; i < 80; i++) {
        uint64_t t1 = hh + (al_ror64(e, 14) ^ al_ror64(e, 18) ^ al_ror64(e, 41)) + ((e & f) ^ (~e & g)) + k[i] + w[i];
        uint64_t t2 = (al_ror64(a, 28) ^ al_ror64(a, 34) ^ al_ror64(a, 39)) + ((a & b) ^ (a & c) ^ (b & c));
        hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
    }
    h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
}

static void al_sha512_init(al_sha512_ctx *x) {
    x->h[0] = UINT64_C(0x6a09e667f3bcc908);
    x->h[1] = UINT64_C(0xbb67ae8584caa73b);
    x->h[2] = UINT64_C(0x3c6ef372fe94f82b);
    x->h[3] = UINT64_C(0xa54ff53a5f1d36f1);
    x->h[4] = UINT64_C(0x510e527fade682d1);
    x->h[5] = UINT64_C(0x9b05688c2b3e6c1f);
    x->h[6] = UINT64_C(0x1f83d9abfb41bd6b);
    x->h[7] = UINT64_C(0x5be0cd19137e2179);
    x->used = 0;
    x->total = 0;
}

static void al_sha512_add(al_sha512_ctx *x, const uint8_t *d, uint32_t n) {
    uint32_t i;
    x->total += n;
    for (i = 0; i < n; i++) {
        x->buf[x->used++] = d[i];
        if (x->used == 128) {
            al_sha512_block(x->h, x->buf);
            x->used = 0;
        }
    }
}

/* The digest, 64 bytes, into out. The length is below 2^64 bits, so its upper 64 bits are 0. */
static void al_sha512_end(al_sha512_ctx *x, uint8_t *out) {
    uint64_t bits = x->total * 8u;
    uint8_t one = 0x80, zero = 0, len[16];
    int i;
    al_sha512_add(x, &one, 1);
    while (x->used != 112) al_sha512_add(x, &zero, 1);
    for (i = 0; i < 8; i++) len[i] = 0;
    for (i = 0; i < 8; i++) len[8 + i] = (uint8_t)(bits >> (56 - 8 * i));
    al_sha512_add(x, len, 16);
    for (i = 0; i < 64; i++) out[i] = (uint8_t)(x->h[i / 8] >> (56 - 8 * (i % 8)));
}

/* sha1() (wide 0) or sha512() (wide 1) of n bytes, as hexadecimal digits in out. */
static void al_sha_hex(uint8_t *out, const uint8_t *d, uint32_t n, int wide) {
    uint8_t raw[64];
    if (wide) {
        al_sha512_ctx x;
        al_sha512_init(&x);
        al_sha512_add(&x, d, n);
        al_sha512_end(&x, raw);
        al_hex_into(out, raw, 64);
    } else {
        al_sha1_ctx x;
        al_sha1_init(&x);
        al_sha1_add(&x, d, n);
        al_sha1_end(&x, raw);
        al_hex_into(out, raw, 20);
    }
}

/* HMAC-SHA1 of n bytes under a key whose bk bytes are in k (at most 64, the rest 0), as 20 bytes in out. */
static void al_hmac_sha1_block(uint8_t *out, const uint8_t *k, const uint8_t *d, uint32_t n) {
    uint8_t pad[64], inner[20];
    al_sha1_ctx x;
    int i;
    for (i = 0; i < 64; i++) pad[i] = (uint8_t)(k[i] ^ 0x36u);
    al_sha1_init(&x);
    al_sha1_add(&x, pad, 64);
    al_sha1_add(&x, d, n);
    al_sha1_end(&x, inner);
    for (i = 0; i < 64; i++) pad[i] = (uint8_t)(k[i] ^ 0x5cu);
    al_sha1_init(&x);
    al_sha1_add(&x, pad, 64);
    al_sha1_add(&x, inner, 20);
    al_sha1_end(&x, out);
}

/* hmac_sha1() (wide 0) or hmac_sha512() (wide 1) of n bytes under a key of kn bytes, as hexadecimal digits in out. */
static void al_hmac_hex(uint8_t *out, const uint8_t *key, uint32_t kn, const uint8_t *d, uint32_t n, int wide) {
    uint8_t k[128], mac[64];
    uint32_t i;
    for (i = 0; i < 128; i++) k[i] = 0;
    if (wide) {
        uint8_t pad[128], inner[64];
        al_sha512_ctx x;
        if (kn > 128) {
            al_sha512_init(&x);
            al_sha512_add(&x, key, kn);
            al_sha512_end(&x, k);
        } else {
            for (i = 0; i < kn; i++) k[i] = key[i];
        }
        for (i = 0; i < 128; i++) pad[i] = (uint8_t)(k[i] ^ 0x36u);
        al_sha512_init(&x);
        al_sha512_add(&x, pad, 128);
        al_sha512_add(&x, d, n);
        al_sha512_end(&x, inner);
        for (i = 0; i < 128; i++) pad[i] = (uint8_t)(k[i] ^ 0x5cu);
        al_sha512_init(&x);
        al_sha512_add(&x, pad, 128);
        al_sha512_add(&x, inner, 64);
        al_sha512_end(&x, mac);
        al_hex_into(out, mac, 64);
    } else {
        if (kn > 64) {
            al_sha1_ctx x;
            al_sha1_init(&x);
            al_sha1_add(&x, key, kn);
            al_sha1_end(&x, k);
        } else {
            for (i = 0; i < kn; i++) k[i] = key[i];
        }
        al_hmac_sha1_block(mac, k, d, n);
        al_hex_into(out, mac, 20);
    }
}

/* ---- Base32 */

static void al_fmt_base32(al_out *o, const uint8_t *d, uint32_t n) {
    static const char chars[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    uint32_t i, k, j, nc;
    for (i = 0; i < n; i += 5) {
        uint64_t v = 0;
        uint8_t q[8];
        k = n - i < 5 ? n - i : 5;
        for (j = 0; j < 5; j++) v = v << 8 | (j < k ? (uint64_t)d[i + j] : 0u);
        nc = (8 * k + 4) / 5;
        for (j = 0; j < 8; j++) q[j] = j < nc ? (uint8_t)chars[(v >> (35 - 5 * j)) & 31u] : (uint8_t)'=';
        al_put(o, q, 8);
    }
}

static int al_b32v(uint8_t c) {
    return c >= 'A' && c <= 'Z' ? c - 'A' : c >= 'a' && c <= 'z' ? c - 'a' : c >= '2' && c <= '7' ? c - '2' + 26 : -1;
}

/*
 * The Base32 text s: its bytes without padding in *data and the number of bytes it encodes, or -1 if it is not
 * Base32 text.
 */
static int64_t al_b32_check(const uint8_t *s, uint32_t n, uint32_t *data) {
    uint32_t d = n, rem, i;
    while (d > 0 && s[d - 1] == '=') d--;
    rem = d % 8u;
    if (rem == 1 || rem == 3 || rem == 6) return -1;
    if (d < n && (n % 8u != 0 || n - d != (8u - rem) % 8u)) return -1;
    for (i = 0; i < d; i++) {
        if (al_b32v(s[i]) < 0) return -1;
    }
    *data = d;
    return (int64_t)((uint64_t)d * 5u / 8u);
}

/* Decodes the first d bytes of the Base32 text s, which al_b32_check accepted, into out. */
static void al_b32_into(uint8_t *out, const uint8_t *s, uint32_t d) {
    uint32_t i, w = 0;
    uint64_t acc = 0;
    int bits = 0;
    for (i = 0; i < d; i++) {
        acc = acc << 5 | (uint64_t)al_b32v(s[i]);
        bits += 5;
        if (bits >= 8) {
            bits -= 8;
            out[w++] = (uint8_t)(acc >> bits);
        }
    }
}

/* base32_decode(): 1 and the bytes in out, or 0. */
static int al_b32_decode(uint8_t *out, uint32_t *len, const uint8_t *s, uint32_t n) {
    uint32_t d;
    int64_t m = al_b32_check(s, n, &d);
    if (m < 0) return 0;
    al_b32_into(out, s, d);
    *len = (uint32_t)m;
    return 1;
}

/*
 * totp(): the six digits of the one-time password of the Base32 key at the time t >= 0 into out: 1, or 0 if the key is
 * not Base32 text of a byte or more. A key longer than 64 bytes is hashed as it is decoded, a block at a time.
 */
static int al_totp(uint8_t *out, const uint8_t *key, uint32_t kn, int64_t t) {
    uint8_t k[64], msg[8], mac[20], chunk[5];
    uint32_t d, i, j;
    uint64_t counter = (uint64_t)(t / 30), bin;
    int64_t m = al_b32_check(key, kn, &d);
    int o;
    if (m <= 0) return 0;
    for (i = 0; i < 64; i++) k[i] = 0;
    if (m <= 64) {
        al_b32_into(k, key, d);
    } else {
        al_sha1_ctx x;
        al_sha1_init(&x);
        for (i = 0; i < d; i += 8) {
            uint32_t take = d - i < 8 ? d - i : 8;
            uint32_t got = take * 5u / 8u;
            al_b32_into(chunk, key + i, take);
            al_sha1_add(&x, chunk, got);
        }
        al_sha1_end(&x, k);
    }
    for (j = 0; j < 8; j++) msg[j] = (uint8_t)(counter >> (56 - 8 * j));
    al_hmac_sha1_block(mac, k, msg, 8);
    o = mac[19] & 15;
    bin = ((uint64_t)(mac[o] & 0x7fu) << 24 | (uint64_t)mac[o + 1] << 16 | (uint64_t)mac[o + 2] << 8 | (uint64_t)mac[o + 3]) % 1000000u;
    for (i = 6; i > 0; i--) {
        out[i - 1] = (uint8_t)('0' + bin % 10u);
        bin /= 10u;
    }
    return 1;
}

/* ---- UUIDs */

static bool al_is_uuid(const uint8_t *b, uint32_t n) {
    uint32_t i;
    if (n != 36) return false;
    for (i = 0; i < 36; i++) {
        int dash = i == 8 || i == 13 || i == 18 || i == 23;
        if (dash ? b[i] != '-' : !al_hexd(b[i])) return false;
    }
    return true;
}

/* uuid_v5() of the namespace ns, a UUID, and the name: 36 bytes into out. */
static void al_uuid_v5(uint8_t *out, const uint8_t *ns, const uint8_t *name, uint32_t nn) {
    uint8_t raw[16], h[20];
    uint32_t i, k = 0;
    al_sha1_ctx x;
    for (i = 0; i < 16; i++) raw[i] = 0;
    for (i = 0; i < 36; i++) {
        if (ns[i] == '-') continue;
        raw[k / 2] |= (uint8_t)(al_hexv(ns[i]) << (k % 2 == 0 ? 4 : 0));
        k++;
    }
    al_sha1_init(&x);
    al_sha1_add(&x, raw, 16);
    al_sha1_add(&x, name, nn);
    al_sha1_end(&x, h);
    h[6] = (uint8_t)((h[6] & 0x0fu) | 0x50u);
    h[8] = (uint8_t)((h[8] & 0x3fu) | 0x80u);
    k = 0;
    for (i = 0; i < 36; i++) {
        if (i == 8 || i == 13 || i == 18 || i == 23) {
            out[i] = '-';
        } else {
            out[i] = (uint8_t)al_hex[(h[k / 2] >> (k % 2 == 0 ? 4 : 0)) & 15u];
            k++;
        }
    }
}

/* ---- glob patterns */

typedef struct {
    uint32_t m;
    uint8_t kind[256];
    uint8_t lit[256];
    uint8_t cls[256][32];
    uint8_t on[257];
    uint8_t next[257];
} al_glob;

/* Compiles the glob pattern p into g: 0, or why it is not valid. Kinds: 0 a byte, 1 ?, 2 a class, 3 *, 4 **, 5 the start
   of **slash, compiled as 5, 4 and the byte '/': it skips to after the slash, or goes on to the 4. */
static const char *al_glob_compile(al_glob *g, const uint8_t *p, uint32_t n) {
    uint32_t i = 0, j, x;
    g->m = 0;
    if (n > 256) return "it is longer than 256 bytes";
    while (i < n) {
        uint8_t c = p[i];
        if (c == '*') {
            j = i;
            while (j < n && p[j] == '*') j++;
            if (j - i == 1) {
                g->kind[g->m++] = 3;
            } else if (j < n && p[j] == '/') {
                g->kind[g->m++] = 5;
                g->kind[g->m++] = 4;
                g->kind[g->m] = 0;
                g->lit[g->m++] = '/';
                j++;
            } else {
                g->kind[g->m++] = 4;
            }
            i = j;
        } else if (c == '?') {
            g->kind[g->m++] = 1;
            i++;
        } else if (c == '[') {
            uint8_t *set = g->cls[g->m];
            int negate, first = 1;
            for (x = 0; x < 32; x++) set[x] = 0;
            i++;
            negate = i < n && (p[i] == '!' || p[i] == '^');
            if (negate) i++;
            while (i < n && (p[i] != ']' || first)) {
                uint32_t lo, hi;
                first = 0;
                lo = p[i];
                if (lo == '\\') {
                    if (++i >= n) return "a \\ ends it";
                    lo = p[i];
                }
                i++;
                hi = lo;
                if (i + 1 < n && p[i] == '-' && p[i + 1] != ']') {
                    i++;
                    hi = p[i];
                    if (hi == '\\') {
                        if (++i >= n) return "a \\ ends it";
                        hi = p[i];
                    }
                    i++;
                    if (hi < lo) return "a range goes down";
                }
                for (x = lo; x <= hi; x++) set[x >> 3] |= (uint8_t)(1u << (x & 7u));
            }
            if (i >= n) return "a [ has no ]";
            i++;
            if (negate) {
                for (x = 0; x < 32; x++) set[x] = (uint8_t)~set[x];
            }
            g->kind[g->m++] = 2;
        } else if (c == '\\') {
            if (++i >= n) return "a \\ ends it";
            g->kind[g->m] = 0;
            g->lit[g->m++] = p[i++];
        } else {
            g->kind[g->m] = 0;
            g->lit[g->m++] = c;
            i++;
        }
    }
    return 0;
}

static void al_glob_close(const al_glob *g, uint8_t *on) {
    uint32_t i;
    for (i = 0; i < g->m; i++) {
        if (on[i] && g->kind[i] >= 3) on[i + 1] = 1;
        if (on[i] && g->kind[i] == 5) on[i + 3] = 1;
    }
}

static bool al_glob_match(al_glob *g, const uint8_t *s, uint32_t n) {
    uint32_t k, i, m = g->m;
    for (i = 0; i <= m; i++) g->on[i] = 0;
    g->on[0] = 1;
    al_glob_close(g, g->on);
    for (k = 0; k < n; k++) {
        uint8_t c = s[k];
        int any = 0;
        for (i = 0; i <= m; i++) g->next[i] = 0;
        for (i = 0; i < m; i++) {
            if (!g->on[i]) continue;
            switch (g->kind[i]) {
            case 0: if (c == g->lit[i]) g->next[i + 1] = 1; break;
            case 1: if (c != '/') g->next[i + 1] = 1; break;
            case 2: if (c != '/' && (g->cls[i][c >> 3] >> (c & 7u) & 1u)) g->next[i + 1] = 1; break;
            case 3: if (c != '/') g->next[i] = 1; break;
            case 4: g->next[i] = 1; break;
            default: break; /* 5 takes no byte itself */
            }
        }
        al_glob_close(g, g->next);
        for (i = 0; i <= m; i++) {
            g->on[i] = g->next[i];
            any |= g->on[i];
        }
        if (!any) return false;
    }
    return g->on[m] != 0;
}

/* ---- edit distance */

/* The Levenshtein distance of a and b, with row[0..bn] to work in. */
static int64_t al_edit_distance(const uint8_t *a, uint32_t an, const uint8_t *b, uint32_t bn, uint32_t *row) {
    uint32_t i, j, diag, up, best;
    for (j = 0; j <= bn; j++) row[j] = j;
    for (i = 1; i <= an; i++) {
        diag = row[0];
        row[0] = i;
        for (j = 1; j <= bn; j++) {
            up = row[j];
            best = a[i - 1] == b[j - 1] ? diag : diag + 1;
            if (up + 1 < best) best = up + 1;
            if (row[j - 1] + 1 < best) best = row[j - 1] + 1;
            row[j] = best;
            diag = up;
        }
    }
    return (int64_t)row[bn];
}

/* ---- durations */

static const uint64_t al_dur_unit[5] = {604800u, 86400u, 3600u, 60u, 1u};

static int al_dur_add(uint64_t *acc, uint64_t v, uint64_t u, uint64_t limit) {
    if (v > limit / u) return 0;
    if (v * u > limit - *acc) return 0;
    *acc += v * u;
    return 1;
}

/* The digits at b[i..] as a number into *out, with their end; or -1 if there are none, or the number passes limit. */
static int64_t al_dur_number(const uint8_t *b, uint32_t n, uint32_t i, uint64_t limit, uint64_t *out) {
    uint32_t start = i;
    uint64_t v = 0;
    while (i < n && al_digit(b[i])) {
        uint64_t d = (uint64_t)(b[i] - '0');
        if (v > (limit - d) / 10u) return -1;
        v = v * 10u + d;
        i++;
    }
    *out = v;
    return i == start ? -1 : (int64_t)i;
}

/* parse_duration(): 1 and the seconds in *out, or 0. */
static int al_parse_duration(const uint8_t *b, uint32_t n, int64_t *out) {
    uint32_t i = 0;
    int neg = n > 0 && b[0] == '-', rank = -1, u;
    uint64_t limit, acc = 0, v = 0;
    int64_t r;
    if (neg) i = 1;
    if (i == n) return 0;
    limit = neg ? (uint64_t)1 << 63 : ((uint64_t)1 << 63) - 1u;
    if (b[i] == 'P') {
        int time = 0, any = 0, time_any = 0;
        i++;
        while (i < n) {
            if (b[i] == 'T') {
                if (time) return 0;
                time = 1;
                i++;
                continue;
            }
            r = al_dur_number(b, n, i, limit, &v);
            if (r < 0 || (uint32_t)r >= n) return 0;
            i = (uint32_t)r;
            switch (b[i]) {
            case 'W': u = time ? -1 : 0; break;
            case 'D': u = time ? -1 : 1; break;
            case 'H': u = time ? 2 : -1; break;
            case 'M': u = time ? 3 : -1; break;
            case 'S': u = time ? 4 : -1; break;
            default: u = -1; break;
            }
            if (u <= rank || !al_dur_add(&acc, v, al_dur_unit[u], limit)) return 0;
            rank = u;
            any = 1;
            if (time) time_any = 1;
            i++;
        }
        if (!any || (time && !time_any)) return 0;
    } else {
        for (;;) {
            r = al_dur_number(b, n, i, limit, &v);
            if (r < 0 || (uint32_t)r >= n) return 0;
            i = (uint32_t)r;
            switch (b[i]) {
            case 'w': u = 0; break;
            case 'd': u = 1; break;
            case 'h': u = 2; break;
            case 'm': u = 3; break;
            case 's': u = 4; break;
            default: u = -1; break;
            }
            if (u <= rank || !al_dur_add(&acc, v, al_dur_unit[u], limit)) return 0;
            rank = u;
            i++;
            if (i == n) break;
            if (b[i] == ' ') i++;
        }
    }
    *out = neg ? (int64_t)(0u - acc) : (int64_t)acc;
    return 1;
}

static void al_fmt_duration(al_out *o, int64_t s) {
    static const uint64_t units[4] = {86400u, 3600u, 60u, 1u};
    static const char names[] = "dhms";
    uint64_t mag = s < 0 ? 0u - (uint64_t)s : (uint64_t)s;
    int k;
    if (s < 0) AL_PUTS(o, "-");
    if (mag == 0) {
        AL_PUTS(o, "0s");
        return;
    }
    for (k = 0; k < 4; k++) {
        uint64_t q = mag / units[k];
        mag %= units[k];
        if (q != 0) {
            al_fmt_u64(o, q);
            al_put(o, names + k, 1);
        }
    }
}

/* format_time() of 0 <= s < 86400: HH:MM:SS into out. */
static void al_format_time(uint8_t *out, int64_t s) {
    int64_t parts[3];
    int k;
    parts[0] = s / 3600;
    parts[1] = s / 60 % 60;
    parts[2] = s % 60;
    for (k = 0; k < 3; k++) {
        out[3 * k] = (uint8_t)('0' + parts[k] / 10);
        out[3 * k + 1] = (uint8_t)('0' + parts[k] % 10);
        if (k < 2) out[3 * k + 2] = ':';
    }
}

/* ---- json_len and json_keys */

/* json_len(): 1 and the number of elements or members in *count, or 0. tok holds n bytes, for the pointer's tokens. */
static int al_json_len(uint8_t *tok, const uint8_t *b, uint32_t n, const uint8_t *ptr, uint32_t pn, int64_t *count) {
    uint32_t at, i, len;
    int object;
    int64_t c = 0;
    if (!al_json_at(tok, b, n, ptr, pn, &at) || (b[at] != '[' && b[at] != '{')) return 0;
    object = b[at] == '{';
    i = al_jws(b, n, at + 1);
    while (b[i] != (object ? '}' : ']')) {
        if (object) i = al_jws(b, n, al_jws(b, n, (uint32_t)al_jstring(b, n, i, 0, &len)) + 1);
        i = al_jws(b, n, (uint32_t)al_jskip(b, n, i));
        c++;
        if (b[i] == ',') i = al_jws(b, n, i + 1);
    }
    *count = c;
    return 1;
}

/*
 * The member of an object whose key is at b[*i] (well-formed JSON): 1 with the key unescaped into out, if it has at most
 * cap bytes, and *i moved to the next key or the closing }; 0 at the }; -1 for a key longer than cap.
 */
static int al_json_next_key(const uint8_t *b, uint32_t n, uint32_t *i, uint8_t *out, uint32_t *olen, uint32_t cap) {
    uint32_t len = 0, k = *i;
    int64_t r;
    if (b[k] == '}') return 0;
    r = al_jstring(b, n, k, 0, &len);
    if (len > cap) return -1;
    (void)al_jstring(b, n, k, out, olen);
    k = al_jws(b, n, al_jws(b, n, (uint32_t)r) + 1);
    k = al_jws(b, n, (uint32_t)al_jskip(b, n, k));
    if (b[k] == ',') k = al_jws(b, n, k + 1);
    *i = k;
    return 1;
}

/* ---- query_set and url_join */

static int al_is_url(const uint8_t *b, uint32_t n) {
    uint32_t p[9];
    return al_url_parse(b, n, p);
}

/* Whether b[from..to], with + as a space and %XX as its byte, is the n bytes of key. */
static int al_form_key_is(const uint8_t *b, uint32_t from, uint32_t to, const uint8_t *key, uint32_t n) {
    uint32_t i, o = 0;
    for (i = from; i < to; i++) {
        uint8_t c;
        if (b[i] == '%') {
            if (i + 2 >= to || !al_hexd(b[i + 1]) || !al_hexd(b[i + 2])) return 0;
            c = (uint8_t)(al_hexv(b[i + 1]) * 16u + al_hexv(b[i + 2]));
            i += 2;
        } else {
            c = b[i] == '+' ? (uint8_t)' ' : b[i];
        }
        if (o >= n || key[o] != c) return 0;
        o++;
    }
    return o == n;
}

/* query_set() of a URL (al_is_url holds) into o. */
static void al_fmt_query_set(al_out *o, const uint8_t *b, uint32_t n, const uint8_t *key, uint32_t kn, const uint8_t *val,
                             uint32_t vn) {
    uint32_t p[9], i, end, eq;
    int placed = 0, first = 1;
    (void)al_url_parse(b, n, p);
    if (p[7] > n) {
        al_put(o, b, p[6]);
        AL_PUTS(o, "?");
        al_fmt_url(o, key, kn);
        AL_PUTS(o, "=");
        al_fmt_url(o, val, vn);
        al_put(o, b + p[6], n - p[6]);
        return;
    }
    al_put(o, b, p[7]);
    if (p[8] == p[7]) {
        al_fmt_url(o, key, kn);
        AL_PUTS(o, "=");
        al_fmt_url(o, val, vn);
    } else {
        i = p[7];
        while (i <= p[8]) {
            int match = 0;
            end = i;
            while (end < p[8] && b[end] != '&') end++;
            eq = i;
            while (eq < end && b[eq] != '=') eq++;
            if (end > i) match = al_form_key_is(b, i, eq, key, kn);
            if (!match || !placed) {
                if (!first) AL_PUTS(o, "&");
                first = 0;
                if (match) {
                    al_fmt_url(o, key, kn);
                    AL_PUTS(o, "=");
                    al_fmt_url(o, val, vn);
                    placed = 1;
                } else {
                    al_put(o, b + i, end - i);
                }
            }
            i = end + 1;
        }
        if (!placed) {
            AL_PUTS(o, "&");
            al_fmt_url(o, key, kn);
            AL_PUTS(o, "=");
            al_fmt_url(o, val, vn);
        }
    }
    al_put(o, b + p[8], n - p[8]);
}

/* Appends in[from..to] to out at w with its . and .. segments taken out (RFC 3986 remove_dot_segments); the new end. */
static uint32_t al_remove_dots(uint8_t *out, uint32_t w, const uint8_t *in, uint32_t from, uint32_t to) {
    uint32_t w0 = w, i = from, left;
    while (i < to) {
        left = to - i;
        if (left >= 3 && in[i] == '.' && in[i + 1] == '.' && in[i + 2] == '/') {
            i += 3;
        } else if (left >= 2 && in[i] == '.' && in[i + 1] == '/') {
            i += 2;
        } else if (left >= 3 && in[i] == '/' && in[i + 1] == '.' && in[i + 2] == '/') {
            i += 2;
        } else if (left == 2 && in[i] == '/' && in[i + 1] == '.') {
            out[w++] = '/';
            i = to;
        } else if (left >= 4 && in[i] == '/' && in[i + 1] == '.' && in[i + 2] == '.' && in[i + 3] == '/') {
            while (w > w0 && out[w - 1] != '/') w--;
            if (w > w0) w--;
            i += 3;
        } else if (left == 3 && in[i] == '/' && in[i + 1] == '.' && in[i + 2] == '.') {
            while (w > w0 && out[w - 1] != '/') w--;
            if (w > w0) w--;
            out[w++] = '/';
            i = to;
        } else if ((left == 1 && in[i] == '.') || (left == 2 && in[i] == '.' && in[i + 1] == '.')) {
            i = to;
        } else {
            out[w++] = in[i++];
            while (i < to && in[i] != '/') out[w++] = in[i++];
        }
    }
    return w;
}

/* url_join(): 1 and the URL in out, or 0. out and tmp each hold bn + rn + 1 bytes. */
static int al_url_join(uint8_t *out, uint32_t *olen, uint8_t *tmp, const uint8_t *b, uint32_t bn, const uint8_t *r, uint32_t rn) {
    uint32_t bp[9], rp[9], k = 0, w = 0, end, path_to, i;
    if (!al_url_parse(b, bn, bp)) return 0;
    if (rn > 0 && al_alpha(r[0])) {
        k = 1;
        while (k < rn && (al_alpha(r[k]) || al_digit(r[k]) || r[k] == '+' || r[k] == '-' || r[k] == '.')) k++;
    }
    if (k > 0 && k < rn && r[k] == ':') {
        if (!al_url_parse(r, rn, rp)) return 0;
        w = al_copy_bytes(out, r, rp[5]);
        w = al_remove_dots(out, w, r, rp[5], rp[6]);
        w += al_copy_bytes(out + w, r + rp[6], rn - rp[6]);
    } else if (rn >= 2 && r[0] == '/' && r[1] == '/') {
        w = al_copy_bytes(out, b, bp[0] + 1);
        end = 2;
        while (end < rn && r[end] != '/' && r[end] != '?' && r[end] != '#') end++;
        path_to = end;
        while (path_to < rn && r[path_to] != '?' && r[path_to] != '#') path_to++;
        w += al_copy_bytes(out + w, r, end);
        w = al_remove_dots(out, w, r, end, path_to);
        w += al_copy_bytes(out + w, r + path_to, rn - path_to);
    } else {
        path_to = 0;
        while (path_to < rn && r[path_to] != '?' && r[path_to] != '#') path_to++;
        w = al_copy_bytes(out, b, bp[5]);
        if (path_to == 0) {
            w += al_copy_bytes(out + w, b + bp[5], bp[6] - bp[5]);
            if (!(rn > 0 && r[0] == '?')) {
                uint32_t query_to = bp[7] > bn ? bp[6] : bp[8];
                w += al_copy_bytes(out + w, b + bp[6], query_to - bp[6]);
            }
            w += al_copy_bytes(out + w, r, rn);
        } else {
            if (r[0] == '/') {
                w = al_remove_dots(out, w, r, 0, path_to);
            } else {
                uint32_t mn = 0, keep = 0;
                int64_t slash = (int64_t)bp[6] - 1;
                while (slash >= (int64_t)bp[5] && b[slash] != '/') slash--;
                if (bp[6] == bp[5]) tmp[mn++] = '/';
                else keep = (uint32_t)(slash + 1) - bp[5];
                for (i = 0; i < keep; i++) tmp[mn++] = b[bp[5] + i];
                for (i = 0; i < path_to; i++) tmp[mn++] = r[i];
                w = al_remove_dots(out, w, tmp, 0, mn);
            }
            w += al_copy_bytes(out + w, r + path_to, rn - path_to);
        }
    }
    if (!al_url_parse(out, w, bp)) return 0;
    *olen = w;
    return 1;
}

/* ---- try_convert, and the bytes of integers */

/* try_convert() of a double to an integer type whose doubles are [lo, hi_excl): 1 and the value truncated in *t, or 0. */
static int al_f2i_try(double d, double lo, double hi_excl, double *t) {
    double x;
    if (isnan(d)) return 0;
    x = d < 0 ? ceil(d) : floor(d);
    if (!(x >= lo && x < hi_excl)) return 0;
    *t = x;
    return 1;
}

/* try_convert() of text to a signed type whose largest value is max: 1 and the value in *out, or 0. */
static int al_try_str_s(const uint8_t *b, uint32_t n, uint64_t max, int64_t *out) {
    int neg, big;
    uint64_t mag;
    if (!al_parse_dec(b, n, &neg, &mag, &big) || big || mag > (neg ? max + 1 : max)) return 0;
    *out = !neg || mag == 0 ? (int64_t)mag : -(int64_t)(mag - 1) - 1;
    return 1;
}

static int al_try_str_u(const uint8_t *b, uint32_t n, uint64_t max, uint64_t *out) {
    int neg, big;
    uint64_t mag;
    if (!al_parse_dec(b, n, &neg, &mag, &big) || big || (neg && mag != 0) || mag > max) return 0;
    *out = mag;
    return 1;
}

/* The low size bytes of x in the other order. */
static uint64_t al_bswap(uint64_t x, int size) {
    uint64_t r = 0;
    int j;
    for (j = 0; j < size; j++) r = r << 8 | (x >> (8 * j) & 0xffu);
    return r;
}

/* The size bytes at d as an integer, least significant first if le. */
static uint64_t al_read_bytes(const uint8_t *d, int size, int le) {
    uint64_t v = 0;
    int j;
    for (j = 0; j < size; j++) v = v << 8 | d[le ? size - 1 - j : j];
    return v;
}

/* Writes the low size bytes of x at d, least significant first if le. */
static void al_write_bytes(uint8_t *d, uint64_t x, int size, int le) {
    int j;
    for (j = 0; j < size; j++) d[j] = (uint8_t)(x >> (8 * (le ? j : size - 1 - j)));
}

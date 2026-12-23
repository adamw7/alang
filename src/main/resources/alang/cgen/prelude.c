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

/*
 * GCC and Clang multiply and check for overflow without the division that portable C needs. Only on 64-bit targets:
 * elsewhere Clang calls its own runtime (__mulodi4) for a 64-bit product, which it may not link with. AL_PORTABLE
 * turns this off, to test the portable code.
 */
#if !defined(AL_PORTABLE) && (defined(__clang__) || (defined(__GNUC__) && __GNUC__ >= 5)) && UINTPTR_MAX > 0xFFFFFFFFu
#define AL_OVERFLOW_BUILTINS 1
#endif
/* A function that ends the program: the compiler moves the calls of it out of the way of the code that runs. */
#if defined(__GNUC__) || defined(__clang__)
#define AL_ENDS __attribute__((noreturn, cold))
#else
#define AL_ENDS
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
 * binary value rounded half to even (with away, half away from zero, as round(x, decimals) rounds), as the interpreter's Format.formatFixed does. With trim, trailing
 * zeros are dropped but one decimal is kept, print's form: 1.5, 2.0, 0.333333, -0.0. nan, inf, -inf.
 */
static void al_fmt_dec_mode(al_out *o, double d, int decimals, int trim, int away) {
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
        if (half && (away || sticky || (b.n > 0 && (b.d[0] & 1)))) al_big_inc(&b);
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

static void al_fmt_dec(al_out *o, double d, int decimals, int trim) {
    al_fmt_dec_mode(o, d, decimals, trim, 0);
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

static AL_ENDS void al_trap_end(al_out *e, int line, int col) {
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
static AL_ENDS void al_trap_n(const char *code, const char *msg, uint32_t n, int line, int col) {
    al_out e = al_trap_begin(code);
    al_put(&e, msg, n);
    al_trap_end(&e, line, col);
}

#define AL_TRAP(code, msg, line, col) al_trap_n((code), (msg), (uint32_t)(sizeof(msg) - 1), (line), (col))

static AL_ENDS void al_overflow(const char *op, const char *type, int line, int col) {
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

static AL_ENDS void al_div_zero(const char *what, int line, int col) {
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
 * Whether x to the power n is within lo..hi, and then the power in *out. |x| <= 1 needs no loop; otherwise every
 * step at least doubles |r|, so the loop overflows within 64 steps, and since |r| only grows, a step overflows
 * exactly when the result would.
 */
static bool al_checked_pow_s(int64_t x, uint64_t n, int64_t lo, int64_t hi, int64_t *out) {
    int64_t r = 1;
    if (x == 0) {
        r = n == 0 ? 1 : 0;
    } else if (x == -1) {
        r = (n & 1u) ? -1 : 1;
    } else if (x != 1) {
        while (n > 0) {
            if (al_mul_ovf_s(r, x) || r * x < lo || r * x > hi) return false;
            r *= x;
            n--;
        }
    }
    *out = r;
    return true;
}

static bool al_checked_pow_u(uint64_t x, uint64_t n, uint64_t hi, uint64_t *out) {
    uint64_t r = 1;
    if (x == 0) {
        r = n == 0 ? 1 : 0;
    } else if (x != 1) {
        while (n > 0) {
            if (r > UINT64_MAX / x || r * x > hi) return false;
            r *= x;
            n--;
        }
    }
    *out = r;
    return true;
}

static int64_t al_pow_s(int64_t x, uint64_t n, int64_t lo, int64_t hi, const char *type, int line, int col) {
    int64_t r = 0;
    if (!al_checked_pow_s(x, n, lo, hi, &r)) al_overflow("pow", type, line, col);
    return r;
}

static uint64_t al_pow_u(uint64_t x, uint64_t n, uint64_t hi, const char *type, int line, int col) {
    uint64_t r = 0;
    if (!al_checked_pow_u(x, n, hi, &r)) al_overflow("pow", type, line, col);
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
#define AL_RE_GROUPS 32
#define AL_RE_LOOKS 16
#define AL_RE_NAMES (AL_RE_PATTERN / 2 + 1)
#define AL_RE_BACKTRACK 1000000
#define AL_RE_CHOICES 4096
#define AL_RE_NODES (2 * AL_RE_PATTERN + 2)
/* The words re_captures keeps for s capture slots a thread: those of each place of the stack, of the two lists of
   threads, and of the match (see al_re_captures). */
#define AL_RE_CAPS_WORDS(s) ((4 * AL_RE_PROGRAM + 2) * (s))

enum { AL_RC_CHAR, AL_RC_ANY, AL_RC_CLASS, AL_RC_SPLIT, AL_RC_JMP, AL_RC_MATCH, AL_RC_BOL, AL_RC_EOL, AL_RC_SAVE, AL_RC_LOOK,
       AL_RC_BACKREF };
enum { AL_RN_LIT, AL_RN_ANY, AL_RN_CLASS, AL_RN_BOL, AL_RN_EOL, AL_RN_CAT, AL_RN_ALT, AL_RN_REPEAT, AL_RN_EMPTY, AL_RN_GROUP,
       AL_RN_LOOK, AL_RN_BACKREF };
/* The kinds of the entries of the backtracking stack. */
enum { AL_BT_BRANCH, AL_BT_SAVE, AL_BT_ITER };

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
    /* Where the name of each group starts in the pattern and how long it is (0: none), by its number. */
    uint16_t name_at[AL_RE_NAMES + 1];
    uint8_t name_len[AL_RE_NAMES + 1];
    /* The node of each lookaround and where its program starts; whether the parser is inside one; whether there are
       backreferences; whether the code written now reads the text backwards (a lookbehind). */
    int16_t look_node[AL_RE_LOOKS];
    uint16_t look_start[AL_RE_LOOKS];
    int nlooks, in_look, backrefs, reverse;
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
    /* The machine of lookarounds (see Regex.look). */
    uint16_t lcur[AL_RE_PROGRAM], lnext[AL_RE_PROGRAM], lstack[AL_RE_PROGRAM];
    uint32_t lmark[AL_RE_PROGRAM], lgen;
    /* The backtracking machine of a pattern with backreferences (see Regex.backtrack): the capture slots, where the
       iteration of each loop started, the choices to go back to, the steps taken, and whether it went past a limit. */
    uint32_t caps[2 * AL_RE_GROUPS];
    uint32_t iter[AL_RE_PROGRAM];
    uint8_t bt_kind[AL_RE_CHOICES];
    uint16_t bt_a[AL_RE_CHOICES];
    uint32_t bt_b[AL_RE_CHOICES];
    uint32_t steps;
    int overflow;
} al_re;
/* The checker counts an al_re as 81920 bytes of stack (Temporaries.RE_STATE): it must not be larger. */
typedef char al_re_fits_its_budget[sizeof(al_re) <= 81920 ? 1 : -1];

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

/* A group name and the > after it (see Regex.Parser.name): 0, or -1 after failing. */
static int al_re_name(al_re *r, uint32_t at) {
    uint32_t start = r->pos;
    while (r->pos < r->len) {
        int c = r->p[r->pos];
        int letter = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
        if (!letter && (r->pos == start || c < '0' || c > '9')) break;
        r->pos++;
    }
    if (r->pos == start || r->pos >= r->len || r->p[r->pos] != '>') return al_re_fail(r, "bad group name", at);
    r->pos++;
    return 0;
}

/* Whether the n bytes of the pattern at a are the m at b. */
static int al_re_same(const al_re *r, uint32_t a, uint32_t n, uint32_t b, uint32_t m) {
    uint32_t i;
    if (n != m) return 0;
    for (i = 0; i < n; i++) {
        if (r->p[a + i] != r->p[b + i]) return 0;
    }
    return 1;
}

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
        int inner, capture = 1, group = 0, look = -1, named = 0;
        uint32_t name = 0;
        if (++r->depth > AL_RE_DEPTH) return al_re_fail(r, "groups nested more than 32 deep", at);
        if (r->pos < r->len && r->p[r->pos] == '?') {
            int c1 = r->pos + 1 < r->len ? r->p[r->pos + 1] : -1;
            int c2 = r->pos + 2 < r->len ? r->p[r->pos + 2] : -1;
            if (c1 == ':') {
                capture = 0;
                r->pos += 2;
            } else if (c1 == '=' || c1 == '!') {
                look = c1 == '=' ? 0 : 1;
                r->pos += 2;
            } else if (c1 == '<' && (c2 == '=' || c2 == '!')) {
                look = c2 == '=' ? 2 : 3;
                r->pos += 3;
            } else if (c1 == '<') {
                r->pos += 2;
                name = r->pos;
                named = 1;
                if (al_re_name(r, at) < 0) return -1;
            } else {
                return al_re_fail(r, "unknown kind of group: after (? comes :, <name>, =, !, <= or <!", at);
            }
        }
        if (look >= 0) {
            int k;
            if (r->in_look) return al_re_fail(r, "a lookaround inside a lookaround", at);
            if (r->nlooks == AL_RE_LOOKS) return al_re_fail(r, "more than 16 lookarounds", at);
            r->in_look = 1;
            inner = al_re_alt(r);
            if (inner < 0) return -1;
            if (r->pos >= r->len || r->p[r->pos] != ')') return al_re_fail(r, "missing )", at);
            r->pos++;
            r->depth--;
            r->in_look = 0;
            k = al_re_node(r, AL_RN_LOOK, inner, look);
            r->max[k] = (int16_t)r->nlooks;
            r->look_node[r->nlooks++] = (int16_t)k;
            return k;
        }
        if (capture) {
            if (r->in_look) return al_re_fail(r, "a group inside a lookaround cannot capture: write (?:...)", at);
            group = ++r->groups;
            if (r->captures && group > AL_RE_GROUPS) return al_re_fail(r, "more than 32 groups that capture", at);
            r->name_len[group] = 0;
            if (named) {
                uint32_t n = r->pos - 1 - name;
                int g;
                for (g = 1; g < group; g++) {
                    if (al_re_same(r, r->name_at[g], r->name_len[g], name, n)) return al_re_fail(r, "two groups with the same name", at);
                }
                r->name_at[group] = (uint16_t)name;
                r->name_len[group] = (uint8_t)n;
            }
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
        if ((e >= '1' && e <= '9') || e == 'k') {
            int k;
            if (r->in_look) return al_re_fail(r, "a backreference inside a lookaround", at);
            r->backrefs = 1;
            if (e == 'k') {
                uint32_t name;
                if (r->pos >= r->len || r->p[r->pos] != '<') return al_re_fail(r, "bad group name", at);
                r->pos++;
                name = r->pos;
                if (al_re_name(r, at) < 0) return -1;
                k = al_re_node(r, AL_RN_BACKREF, (int)name, (int)(r->pos - 1 - name));
                r->min[k] = 1;
            } else {
                k = al_re_node(r, AL_RN_BACKREF, e - '0', 0);
                r->min[k] = 0;
            }
            r->max[k] = (int16_t)at;
            return k;
        }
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
    if (k == AL_RN_BOL || k == AL_RN_EOL || k == AL_RN_LOOK || (k == AL_RN_EMPTY && start == r->pos)) {
        return al_re_fail(r, "nothing to repeat", start);
    }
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
    case AL_RN_LOOK: return al_re_emit(r, AL_RC_LOOK, r->max[k], 0) < 0 ? -1 : 0;
    case AL_RN_BACKREF: return al_re_emit(r, AL_RC_BACKREF, r->a[k] - 1, 0) < 0 ? -1 : 0;
    case AL_RN_GROUP:
        return al_re_emit(r, AL_RC_SAVE, 2 * (r->b[k] - 1), 0) < 0 || al_re_code(r, r->a[k]) < 0
            || al_re_emit(r, AL_RC_SAVE, 2 * (r->b[k] - 1) + 1, 0) < 0 ? -1 : 0;
    case AL_RN_CAT: /* backwards in a lookbehind, which is matched backwards from where it is */
        return al_re_code(r, r->reverse ? r->b[k] : r->a[k]) < 0 || al_re_code(r, r->reverse ? r->a[k] : r->b[k]) < 0 ? -1 : 0;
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
/* Parses the pattern of r anew, with captures or not: its root node, or -1 after failing. */
static int al_re_parse(al_re *r, int captures) {
    r->captures = captures;
    r->groups = r->nodes = r->nclasses = r->depth = r->nlooks = r->in_look = r->backrefs = 0;
    r->pos = 0;
    return al_re_alt(r);
}

/* Sets each backreference to the number of its group (see Regex.Parser.resolve): 0, or -1 after failing. */
static int al_re_resolve(al_re *r) {
    int k, g;
    for (k = 0; k < r->nodes; k++) {
        if (r->kind[k] != AL_RN_BACKREF) continue;
        if (r->min[k] == 0) {
            if (r->a[k] > r->groups) {
                if (r->why == NULL) r->esc = '0' + r->a[k];
                return al_re_fail(r, "no group for the backreference \\", (uint32_t)r->max[k]);
            }
            continue;
        }
        for (g = 1; g <= r->groups && !al_re_same(r, r->name_at[g], r->name_len[g], (uint32_t)r->a[k], (uint32_t)r->b[k]); g++) {}
        if (g > r->groups) return al_re_fail(r, "no group with the name of the backreference", (uint32_t)r->max[k]);
        r->a[k] = (int16_t)g;
        r->min[k] = 0;
    }
    return 0;
}

static int al_re_compile(al_re *r, const uint8_t *p, uint32_t len, int captures) {
    int root, i;
    r->why = NULL;
    r->at = 0;
    r->esc = 0;
    r->n = 0;
    r->reverse = 0;
    r->p = p;
    r->len = len;
    if (len > AL_RE_PATTERN) return al_re_fail(r, "longer than 256 bytes", 0);
    root = al_re_parse(r, captures);
    if (root < 0) return -1;
    if (r->pos < len) return al_re_fail(r, "unmatched )", r->pos);
    /* A backreference needs what its group captured: the pattern is compiled to record that. */
    if (r->backrefs && !captures) {
        root = al_re_parse(r, 1);
        if (root < 0) return -1;
    }
    if (al_re_resolve(r) < 0) return -1;
    if (al_re_code(r, root) < 0 || al_re_emit(r, AL_RC_MATCH, 0, 0) < 0) return -1;
    /* The program of each lookaround follows that of the pattern, each ending in its own MATCH. */
    for (i = 0; i < r->nlooks; i++) {
        int k = r->look_node[i];
        r->look_start[i] = (uint16_t)r->n;
        r->reverse = r->b[k] >= 2;
        if (al_re_code(r, r->a[k]) < 0 || al_re_emit(r, AL_RC_MATCH, 0, 0) < 0) return -1;
    }
    r->reverse = 0;
    return 0;
}

/* The number of the group of r named by the n bytes at name, or -1 if there is none (see Regex.Program.group). */
static int al_re_group(const al_re *r, const uint8_t *name, uint32_t n) {
    int g;
    uint32_t i;
    for (g = 1; g <= r->groups; g++) {
        if (r->name_len[g] != n) continue;
        for (i = 0; i < n && r->p[r->name_at[g] + i] == name[i]; i++) {}
        if (i == n) return g;
    }
    return -1;
}

/* Whether the instruction at pc is the split of a loop x*: the jump just before where it leaves goes back to it. */
static int al_re_loop_at(const al_re *r, int pc) {
    int back = r->y[pc] - 1;
    return r->op[pc] == AL_RC_SPLIT && back > pc && r->op[back] == AL_RC_JMP && r->x[back] == pc;
}

/* Adds the instructions that consume a byte or match and that pc0 leads to at position p to the list l, of length ln
   (see Regex.closure): its new length, or -1 if a MATCH is reached. */
static int al_re_closure(al_re *r, int pc0, uint32_t p, uint32_t len, uint16_t *l, int ln, int fresh) {
    int sp = 0;
    if (fresh && ++r->lgen == 0) {
        int i;
        for (i = 0; i < r->n; i++) r->lmark[i] = 0;
        r->lgen = 1;
    }
    if (r->lmark[pc0] == r->lgen) return ln;
    r->lmark[pc0] = r->lgen;
    r->lstack[sp++] = (uint16_t)pc0;
    while (sp > 0) {
        int pc = r->lstack[--sp], to1 = -1, to2 = -1;
        switch (r->op[pc]) {
        case AL_RC_MATCH: return -1;
        case AL_RC_SPLIT:
            to1 = r->y[pc];
            to2 = r->x[pc];
            break;
        case AL_RC_JMP: to1 = r->x[pc]; break;
        case AL_RC_BOL: to1 = p == 0 ? pc + 1 : -1; break;
        case AL_RC_EOL: to1 = p == len ? pc + 1 : -1; break;
        default: l[ln++] = (uint16_t)pc;
        }
        if (to1 >= 0 && r->lmark[to1] != r->lgen) {
            r->lmark[to1] = r->lgen;
            r->lstack[sp++] = (uint16_t)to1;
        }
        if (to2 >= 0 && r->lmark[to2] != r->lgen) {
            r->lmark[to2] = r->lgen;
            r->lstack[sp++] = (uint16_t)to2;
        }
    }
    return ln;
}

/* Whether lookaround i holds at pos in the n bytes of s (see Regex.look). */
static int al_re_look(al_re *r, int i, const uint8_t *s, uint32_t len, uint32_t pos) {
    int kind = r->b[r->look_node[i]], behind = kind >= 2, negate = kind & 1, cn, found;
    uint16_t *cur = r->lcur, *next = r->lnext, *t;
    uint32_t p = pos;
    cn = al_re_closure(r, r->look_start[i], p, len, cur, 0, 1);
    found = cn < 0;
    while (!found && cn > 0 && (behind ? p > 0 : p < len)) {
        int c = behind ? s[p - 1] : s[p], fresh = 1, nn = 0, j;
        p = behind ? p - 1 : p + 1;
        for (j = 0; j < cn && nn >= 0; j++) {
            int pc = cur[j], step;
            switch (r->op[pc]) {
            case AL_RC_CHAR: step = c == r->x[pc]; break;
            case AL_RC_ANY: step = c != '\n'; break;
            default: step = (int)((r->classes[r->x[pc]][c >> 6] >> (c & 63)) & 1);
            }
            if (step) {
                nn = al_re_closure(r, pc + 1, p, len, next, nn, fresh);
                fresh = 0;
            }
        }
        found = nn < 0;
        t = cur;
        cur = next;
        next = t;
        cn = nn;
    }
    return found != negate;
}

/* Adds the thread at pc0 that started at start, with the capture slots of the thread, k of them, in caps, to the list
   of position pos (see Regex.add); each place of the stack has its own slots in scaps, and each thread added to the
   list takes those of its place in lcaps. */
static uint32_t al_re_add(al_re *r, uint16_t *lpc, uint32_t *lstart, uint32_t *lcaps, uint32_t ln, int pc0, uint32_t start,
                          const uint32_t *caps, uint32_t *scaps, int k, const uint8_t *s, uint32_t pos, uint32_t len) {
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
            for (j = 0; j < k; j++) cur[k + j] = cur[j];
            r->stack[sp++] = r->x[pc];
            break;
        case AL_RC_BOL: if (pos == 0) r->stack[sp++] = (uint16_t)(pc + 1); break;
        case AL_RC_EOL: if (pos == len) r->stack[sp++] = (uint16_t)(pc + 1); break;
        case AL_RC_LOOK: if (al_re_look(r, r->x[pc], s, len, pos)) r->stack[sp++] = (uint16_t)(pc + 1); break;
        default:
            lpc[ln] = (uint16_t)pc;
            lstart[ln] = start;
            for (j = 0; j < k; j++) lcaps[(size_t)ln * (size_t)k + j] = cur[j];
            ln++;
        }
    }
    return ln;
}

/* The backtracking machine of a pattern with backreferences (see Regex.backtrack): whether it matches, from begin on,
   and where, with the first k capture slots in best; sets r->overflow, and gives 0, past its limits. */
static int al_re_backtrack(al_re *r, const uint8_t *s, uint32_t len, int whole, uint32_t begin, int64_t no_empty_at, int k,
                           uint32_t *best, uint32_t *from, uint32_t *to) {
    int kk = 2 * r->groups, j;
    uint32_t start;
    r->steps = 0;
    for (start = begin; start <= len; start++) {
        int pc = 0, sp = 0;
        uint32_t pos = start;
        if (whole && start > 0) break;
        for (j = 0; j < kk; j++) r->caps[j] = UINT32_MAX;
        for (;;) {
            int ok = 1, resumed = 0;
            if (++r->steps > AL_RE_BACKTRACK) {
                r->overflow = 1;
                return 0;
            }
            switch (r->op[pc]) {
            case AL_RC_CHAR:
                ok = pos < len && s[pos] == r->x[pc];
                pos++;
                pc++;
                break;
            case AL_RC_ANY:
                ok = pos < len && s[pos] != '\n';
                pos++;
                pc++;
                break;
            case AL_RC_CLASS:
                ok = pos < len && ((r->classes[r->x[pc]][s[pos] >> 6] >> (s[pos] & 63)) & 1);
                pos++;
                pc++;
                break;
            case AL_RC_BOL:
                ok = pos == 0;
                pc++;
                break;
            case AL_RC_EOL:
                ok = pos == len;
                pc++;
                break;
            case AL_RC_LOOK:
                ok = al_re_look(r, r->x[pc], s, len, pos);
                pc++;
                break;
            case AL_RC_BACKREF: {
                uint32_t a = r->caps[2 * r->x[pc]], b = r->caps[2 * r->x[pc] + 1], i;
                ok = a != UINT32_MAX && b != UINT32_MAX && b >= a && b - a <= len - pos;
                for (i = 0; ok && i < b - a; i++) ok = s[a + i] == s[pos + i];
                if (ok) pos += b - a;
                pc++;
                break;
            }
            case AL_RC_SAVE:
                if (sp == AL_RE_CHOICES) {
                    r->overflow = 1;
                    return 0;
                }
                r->bt_kind[sp] = AL_BT_SAVE;
                r->bt_a[sp] = r->x[pc];
                r->bt_b[sp++] = r->caps[r->x[pc]];
                r->caps[r->x[pc]] = pos;
                pc++;
                break;
            case AL_RC_JMP: {
                int t = r->x[pc];
                /* The end of an iteration of a loop that matched the empty text: the loop ends, as in Perl. */
                pc = t < pc && al_re_loop_at(r, t) && r->iter[t] == pos ? r->y[t] : t;
                break;
            }
            case AL_RC_SPLIT:
                if (sp + 2 > AL_RE_CHOICES) {
                    r->overflow = 1;
                    return 0;
                }
                if (al_re_loop_at(r, pc)) {
                    r->bt_kind[sp] = AL_BT_ITER;
                    r->bt_a[sp] = (uint16_t)pc;
                    r->bt_b[sp++] = r->iter[pc];
                    r->iter[pc] = pos;
                }
                r->bt_kind[sp] = AL_BT_BRANCH;
                r->bt_a[sp] = r->y[pc];
                r->bt_b[sp++] = pos;
                pc = r->x[pc];
                break;
            default:
                if ((whole && pos != len) || ((int64_t)pos == no_empty_at && start == pos)) {
                    ok = 0;
                } else {
                    *from = start;
                    *to = pos;
                    for (j = 0; j < k; j++) best[j] = r->caps[j];
                    return 1;
                }
            }
            if (ok) continue;
            /* Back to the last choice, undoing what was recorded since it. */
            while (sp > 0 && !resumed) {
                sp--;
                switch (r->bt_kind[sp]) {
                case AL_BT_SAVE: r->caps[r->bt_a[sp]] = r->bt_b[sp]; break;
                case AL_BT_ITER: r->iter[r->bt_a[sp]] = r->bt_b[sp]; break;
                default:
                    pc = r->bt_a[sp];
                    pos = r->bt_b[sp];
                    resumed = 1;
                }
            }
            if (!resumed) break;
        }
    }
    return 0;
}

/* The machine of al_re_run and al_re_captures (see Regex.exec), with k capture slots a thread kept in buf, which holds
   AL_RE_CAPS_WORDS(k) words at least. */
static int al_re_exec(al_re *r, const uint8_t *s, uint32_t len, int whole, uint32_t begin, int64_t no_empty_at, int k,
                      uint32_t *buf, uint32_t *from, uint32_t *to, uint32_t **caps) {
    int j;
    uint16_t *cpc = r->cpc, *npc = r->npc, *tp;
    uint32_t *cstart = r->cstart, *nstart = r->nstart, *ts;
    uint32_t *scaps = buf, *ccaps = buf + (size_t)(2 * AL_RE_PROGRAM + 1) * (size_t)k;
    uint32_t *ncaps = ccaps + (size_t)AL_RE_PROGRAM * (size_t)k, *best = ncaps + (size_t)AL_RE_PROGRAM * (size_t)k, *tc;
    uint32_t none[2 * AL_RE_GROUPS];
    uint32_t cn = 0, pos, i;
    int matched = 0;
    for (j = 0; j < k; j++) none[j] = UINT32_MAX;
    for (i = 0; i < (uint32_t)r->n; i++) r->mark[i] = r->walked[i] = r->lmark[i] = 0;
    r->entered = 0;
    r->lgen = 0;
    r->overflow = 0;
    *caps = best;
    if (r->backrefs) return al_re_backtrack(r, s, len, whole, begin, no_empty_at, k, best, from, to);
    for (pos = begin; pos <= len; pos++) {
        uint32_t nn = 0;
        if (!matched && (!whole || pos == 0)) cn = al_re_add(r, cpc, cstart, ccaps, cn, 0, pos, none, scaps, k, s, pos, len);
        if (cn == 0) {
            if (matched || whole) break;
            continue;
        }
        for (i = 0; i < cn; i++) {
            int pc = cpc[i], next = -1;
            int c = pos < len ? s[pos] : -1;
            switch (r->op[pc]) {
            case AL_RC_MATCH:
                if (whole && pos != len) continue;
                /* re_replace and re_split pass over an empty match where the last one ended empty (see Regex.run). */
                if ((int64_t)pos == no_empty_at && cstart[i] == pos) continue;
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
                nn = al_re_add(r, npc, nstart, ncaps, nn, next, cstart[i], ccaps + (size_t)i * (size_t)k, scaps, k, s, pos + 1, len);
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

/* Runs the program of r on s: with whole, 1 if it matches all of s, else 0; otherwise whether it matches somewhere,
   at begin or after it, and where its leftmost match starts and ends; an empty match at no_empty_at is passed over. */
static int al_re_run(al_re *r, const uint8_t *s, uint32_t len, int whole, uint32_t begin, int64_t no_empty_at, uint32_t *from,
                     uint32_t *to) {
    uint32_t buf[1], *caps;
    return al_re_exec(r, s, len, whole, begin, no_empty_at, 0, buf, from, to, &caps);
}

/* Runs the program of r, compiled with captures, on s as al_re_run does from begin: whether it matches, and where the
   match and each group that captures start and end, in *from, *to and the 2 * r->groups words at *caps (UINT32_MAX for
   a group that took no part). buf holds AL_RE_CAPS_WORDS(2 * r->groups) words at least (see Regex.captures). */
static int al_re_captures(al_re *r, const uint8_t *s, uint32_t len, uint32_t begin, uint32_t *buf, uint32_t *from, uint32_t *to,
                          uint32_t **caps) {
    return al_re_exec(r, s, len, 0, begin, -1, 2 * r->groups, buf, from, to, caps);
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

/*
 * round(d, decimals) after its range check, as Stdlib.roundTo: the float (with f32, the f32) nearest to the exact
 * value of d rounded to that many decimals, halves away from zero, with the sign of d.
 */
static double al_round_to(double d, int64_t decimals, int f32) {
    uint8_t text[64];
    al_out o = {0, text, sizeof text, 0u};
    al_dec a;
    uint64_t bits;
    uint32_t i;
    int inf, seen = 0, point = 0, before = 0;
    if (!isfinite(d) || fabs(d) >= (f32 ? 8388608.0 : 4503599627370496.0)) return d;
    al_fmt_dec_mode(&o, fabs(d), (int)decimals, 0, 1);
    a.nd = 0;
    a.trunc = 0;
    for (i = 0; i < o.len && i < sizeof text; i++) {
        if (text[i] == '.') {
            point = 1;
            continue;
        }
        if (!seen && text[i] == '0') {
            if (point) before--;
            continue;
        }
        seen = 1;
        a.d[a.nd++] = (uint8_t)(text[i] - '0');
        if (!point) before++;
    }
    a.dp = before;
    al_dec_trim(&a);
    if (f32) {
        union { uint32_t u; float f; } b32;
        bits = al_dec_bits(&a, 23, 8, -127, &inf);
        b32.u = (uint32_t)bits;
        return copysign((double)b32.f, d);
    } else {
        union { uint64_t u; double d; } b64;
        bits = al_dec_bits(&a, 52, 11, -1023, &inf);
        b64.u = bits;
        return copysign(b64.d, d);
    }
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
 * checked_add, checked_sub, checked_mul and checked_div (op 0, 1, 2, 3) of two values of a signed type with limits lo..hi: whether
 * the result fits, and then the result in *r. The tests are al_sat_s's, which never overflow int64_t.
 */
static bool al_checked_s(int64_t a, int64_t b, int op, int64_t lo, int64_t hi, int64_t *r) {
    if (op == 0) {
        if ((b > 0 && a > hi - b) || (b < 0 && a < lo - b)) return false;
    } else if (op == 1) {
        if ((b < 0 && a > hi + b) || (b > 0 && a < lo + b)) return false;
    } else if (op == 3) {
        if (b == 0 || (b == -1 && a == lo)) return false;
    } else if (a != 0 && b != 0) {
        if (a > 0 ? (b > 0 ? a > hi / b : b < lo / a) : (b > 0 ? a < lo / b : b < hi / a)) return false;
    }
    *r = op == 0 ? a + b : op == 1 ? a - b : op == 2 ? a * b : a / b;
    return true;
}

static bool al_checked_u(uint64_t a, uint64_t b, int op, uint64_t hi, uint64_t *r) {
    if (op == 0 ? a > hi - b : op == 1 ? a < b : op == 2 ? a != 0 && b > hi / a : b == 0) return false;
    *r = op == 0 ? a + b : op == 1 ? a - b : op == 2 ? a * b : a / b;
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

static void al_modulus_trap(const char *fn, int neg, int64_t s, uint64_t u, int line, int col) {
    al_out e = al_trap_begin("R0013");
    al_puts_c(&e, fn);
    AL_PUTS(&e, "() needs a modulus above 0, found ");
    if (neg) al_fmt_i64(&e, s);
    else al_fmt_u64(&e, u);
    al_trap_end(&e, line, col);
}

/* mul_mod() of a signed type: a and b reduced to 0..m-1 first, as rem_euclid reduces them. */
static int64_t al_mul_mod_s(int64_t a, int64_t b, int64_t m, int line, int col) {
    int64_t ra, rb;
    if (m <= 0) al_modulus_trap("mul_mod", 1, m, 0, line, col);
    ra = a % m;
    rb = b % m;
    if (ra < 0) ra += m;
    if (rb < 0) rb += m;
    return (int64_t)al_mul_mod((uint64_t)ra, (uint64_t)rb, (uint64_t)m);
}

static uint64_t al_mul_mod_u(uint64_t a, uint64_t b, uint64_t m, int line, int col) {
    if (m == 0) al_modulus_trap("mul_mod", 0, 0, m, line, col);
    return al_mul_mod(a % m, b % m, m);
}

/*
 * mod_inverse() by Euclid's algorithm: r1 = +-t1 * a mod m at each step, the signs alternating and t1 at most m.
 * Whether a and m share no factor, and then the inverse, from 0 to m - 1, in *x.
 */
static bool al_mod_inverse(uint64_t a, uint64_t m, uint64_t *x) {
    uint64_t r0 = m, r1 = a, t0 = 0, t1 = 1, q, next;
    int negative = 1;
    while (r1 != 0) {
        q = r0 / r1;
        next = r0 - q * r1;
        r0 = r1;
        r1 = next;
        next = t0 + q * t1;
        t0 = t1;
        t1 = next;
        negative = !negative;
    }
    if (r0 != 1) return false;
    *x = m == 1 ? 0 : negative ? m - t0 : t0;
    return true;
}

static bool al_mod_inverse_s(int64_t a, int64_t m, uint64_t *x, int line, int col) {
    int64_t ra;
    if (m <= 0) al_modulus_trap("mod_inverse", 1, m, 0, line, col);
    ra = a % m;
    if (ra < 0) ra += m;
    return al_mod_inverse((uint64_t)ra, (uint64_t)m, x);
}

static bool al_mod_inverse_u(uint64_t a, uint64_t m, uint64_t *x, int line, int col) {
    if (m == 0) al_modulus_trap("mod_inverse", 0, 0, m, line, col);
    return al_mod_inverse(a % m, m, x);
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
static const double al_atan_poly[11] = {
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
    s1 = al_rnd(z * (al_atan_poly[0] + al_rnd(w * (al_atan_poly[2] + al_rnd(w * (al_atan_poly[4] + al_rnd(w * (al_atan_poly[6] + al_rnd(w * (al_atan_poly[8] + al_rnd(w * al_atan_poly[10])))))))))));
    s2 = al_rnd(w * (al_atan_poly[1] + al_rnd(w * (al_atan_poly[3] + al_rnd(w * (al_atan_poly[5] + al_rnd(w * (al_atan_poly[7] + al_rnd(w * al_atan_poly[9])))))))));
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

/* ---- Unicode: classes and case of code points, from the tables that alang.interp.Unicode has (Unicode 16.0) */

/* BEGIN GENERATED by tools/UnicodeTables.java */
static const uint32_t *al_uc_alpha(uint32_t *n) {
    static const uint32_t t[] = {
        0x41, 0x5a, 0x61, 0x7a, 0xaa, 0xaa, 0xb5, 0xb5,
        0xba, 0xba, 0xc0, 0xd6, 0xd8, 0xf6, 0xf8, 0x2c1,
        0x2c6, 0x2d1, 0x2e0, 0x2e4, 0x2ec, 0x2ec, 0x2ee, 0x2ee,
        0x370, 0x374, 0x376, 0x377, 0x37a, 0x37d, 0x37f, 0x37f,
        0x386, 0x386, 0x388, 0x38a, 0x38c, 0x38c, 0x38e, 0x3a1,
        0x3a3, 0x3f5, 0x3f7, 0x481, 0x48a, 0x52f, 0x531, 0x556,
        0x559, 0x559, 0x560, 0x588, 0x5d0, 0x5ea, 0x5ef, 0x5f2,
        0x620, 0x64a, 0x66e, 0x66f, 0x671, 0x6d3, 0x6d5, 0x6d5,
        0x6e5, 0x6e6, 0x6ee, 0x6ef, 0x6fa, 0x6fc, 0x6ff, 0x6ff,
        0x710, 0x710, 0x712, 0x72f, 0x74d, 0x7a5, 0x7b1, 0x7b1,
        0x7ca, 0x7ea, 0x7f4, 0x7f5, 0x7fa, 0x7fa, 0x800, 0x815,
        0x81a, 0x81a, 0x824, 0x824, 0x828, 0x828, 0x840, 0x858,
        0x860, 0x86a, 0x870, 0x887, 0x889, 0x88e, 0x8a0, 0x8c9,
        0x904, 0x939, 0x93d, 0x93d, 0x950, 0x950, 0x958, 0x961,
        0x971, 0x980, 0x985, 0x98c, 0x98f, 0x990, 0x993, 0x9a8,
        0x9aa, 0x9b0, 0x9b2, 0x9b2, 0x9b6, 0x9b9, 0x9bd, 0x9bd,
        0x9ce, 0x9ce, 0x9dc, 0x9dd, 0x9df, 0x9e1, 0x9f0, 0x9f1,
        0x9fc, 0x9fc, 0xa05, 0xa0a, 0xa0f, 0xa10, 0xa13, 0xa28,
        0xa2a, 0xa30, 0xa32, 0xa33, 0xa35, 0xa36, 0xa38, 0xa39,
        0xa59, 0xa5c, 0xa5e, 0xa5e, 0xa72, 0xa74, 0xa85, 0xa8d,
        0xa8f, 0xa91, 0xa93, 0xaa8, 0xaaa, 0xab0, 0xab2, 0xab3,
        0xab5, 0xab9, 0xabd, 0xabd, 0xad0, 0xad0, 0xae0, 0xae1,
        0xaf9, 0xaf9, 0xb05, 0xb0c, 0xb0f, 0xb10, 0xb13, 0xb28,
        0xb2a, 0xb30, 0xb32, 0xb33, 0xb35, 0xb39, 0xb3d, 0xb3d,
        0xb5c, 0xb5d, 0xb5f, 0xb61, 0xb71, 0xb71, 0xb83, 0xb83,
        0xb85, 0xb8a, 0xb8e, 0xb90, 0xb92, 0xb95, 0xb99, 0xb9a,
        0xb9c, 0xb9c, 0xb9e, 0xb9f, 0xba3, 0xba4, 0xba8, 0xbaa,
        0xbae, 0xbb9, 0xbd0, 0xbd0, 0xc05, 0xc0c, 0xc0e, 0xc10,
        0xc12, 0xc28, 0xc2a, 0xc39, 0xc3d, 0xc3d, 0xc58, 0xc5a,
        0xc5d, 0xc5d, 0xc60, 0xc61, 0xc80, 0xc80, 0xc85, 0xc8c,
        0xc8e, 0xc90, 0xc92, 0xca8, 0xcaa, 0xcb3, 0xcb5, 0xcb9,
        0xcbd, 0xcbd, 0xcdd, 0xcde, 0xce0, 0xce1, 0xcf1, 0xcf2,
        0xd04, 0xd0c, 0xd0e, 0xd10, 0xd12, 0xd3a, 0xd3d, 0xd3d,
        0xd4e, 0xd4e, 0xd54, 0xd56, 0xd5f, 0xd61, 0xd7a, 0xd7f,
        0xd85, 0xd96, 0xd9a, 0xdb1, 0xdb3, 0xdbb, 0xdbd, 0xdbd,
        0xdc0, 0xdc6, 0xe01, 0xe30, 0xe32, 0xe33, 0xe40, 0xe46,
        0xe81, 0xe82, 0xe84, 0xe84, 0xe86, 0xe8a, 0xe8c, 0xea3,
        0xea5, 0xea5, 0xea7, 0xeb0, 0xeb2, 0xeb3, 0xebd, 0xebd,
        0xec0, 0xec4, 0xec6, 0xec6, 0xedc, 0xedf, 0xf00, 0xf00,
        0xf40, 0xf47, 0xf49, 0xf6c, 0xf88, 0xf8c, 0x1000, 0x102a,
        0x103f, 0x103f, 0x1050, 0x1055, 0x105a, 0x105d, 0x1061, 0x1061,
        0x1065, 0x1066, 0x106e, 0x1070, 0x1075, 0x1081, 0x108e, 0x108e,
        0x10a0, 0x10c5, 0x10c7, 0x10c7, 0x10cd, 0x10cd, 0x10d0, 0x10fa,
        0x10fc, 0x1248, 0x124a, 0x124d, 0x1250, 0x1256, 0x1258, 0x1258,
        0x125a, 0x125d, 0x1260, 0x1288, 0x128a, 0x128d, 0x1290, 0x12b0,
        0x12b2, 0x12b5, 0x12b8, 0x12be, 0x12c0, 0x12c0, 0x12c2, 0x12c5,
        0x12c8, 0x12d6, 0x12d8, 0x1310, 0x1312, 0x1315, 0x1318, 0x135a,
        0x1380, 0x138f, 0x13a0, 0x13f5, 0x13f8, 0x13fd, 0x1401, 0x166c,
        0x166f, 0x167f, 0x1681, 0x169a, 0x16a0, 0x16ea, 0x16f1, 0x16f8,
        0x1700, 0x1711, 0x171f, 0x1731, 0x1740, 0x1751, 0x1760, 0x176c,
        0x176e, 0x1770, 0x1780, 0x17b3, 0x17d7, 0x17d7, 0x17dc, 0x17dc,
        0x1820, 0x1878, 0x1880, 0x1884, 0x1887, 0x18a8, 0x18aa, 0x18aa,
        0x18b0, 0x18f5, 0x1900, 0x191e, 0x1950, 0x196d, 0x1970, 0x1974,
        0x1980, 0x19ab, 0x19b0, 0x19c9, 0x1a00, 0x1a16, 0x1a20, 0x1a54,
        0x1aa7, 0x1aa7, 0x1b05, 0x1b33, 0x1b45, 0x1b4c, 0x1b83, 0x1ba0,
        0x1bae, 0x1baf, 0x1bba, 0x1be5, 0x1c00, 0x1c23, 0x1c4d, 0x1c4f,
        0x1c5a, 0x1c7d, 0x1c80, 0x1c8a, 0x1c90, 0x1cba, 0x1cbd, 0x1cbf,
        0x1ce9, 0x1cec, 0x1cee, 0x1cf3, 0x1cf5, 0x1cf6, 0x1cfa, 0x1cfa,
        0x1d00, 0x1dbf, 0x1e00, 0x1f15, 0x1f18, 0x1f1d, 0x1f20, 0x1f45,
        0x1f48, 0x1f4d, 0x1f50, 0x1f57, 0x1f59, 0x1f59, 0x1f5b, 0x1f5b,
        0x1f5d, 0x1f5d, 0x1f5f, 0x1f7d, 0x1f80, 0x1fb4, 0x1fb6, 0x1fbc,
        0x1fbe, 0x1fbe, 0x1fc2, 0x1fc4, 0x1fc6, 0x1fcc, 0x1fd0, 0x1fd3,
        0x1fd6, 0x1fdb, 0x1fe0, 0x1fec, 0x1ff2, 0x1ff4, 0x1ff6, 0x1ffc,
        0x2071, 0x2071, 0x207f, 0x207f, 0x2090, 0x209c, 0x2102, 0x2102,
        0x2107, 0x2107, 0x210a, 0x2113, 0x2115, 0x2115, 0x2119, 0x211d,
        0x2124, 0x2124, 0x2126, 0x2126, 0x2128, 0x2128, 0x212a, 0x212d,
        0x212f, 0x2139, 0x213c, 0x213f, 0x2145, 0x2149, 0x214e, 0x214e,
        0x2183, 0x2184, 0x2c00, 0x2ce4, 0x2ceb, 0x2cee, 0x2cf2, 0x2cf3,
        0x2d00, 0x2d25, 0x2d27, 0x2d27, 0x2d2d, 0x2d2d, 0x2d30, 0x2d67,
        0x2d6f, 0x2d6f, 0x2d80, 0x2d96, 0x2da0, 0x2da6, 0x2da8, 0x2dae,
        0x2db0, 0x2db6, 0x2db8, 0x2dbe, 0x2dc0, 0x2dc6, 0x2dc8, 0x2dce,
        0x2dd0, 0x2dd6, 0x2dd8, 0x2dde, 0x2e2f, 0x2e2f, 0x3005, 0x3006,
        0x3031, 0x3035, 0x303b, 0x303c, 0x3041, 0x3096, 0x309d, 0x309f,
        0x30a1, 0x30fa, 0x30fc, 0x30ff, 0x3105, 0x312f, 0x3131, 0x318e,
        0x31a0, 0x31bf, 0x31f0, 0x31ff, 0x3400, 0x4dbf, 0x4e00, 0xa48c,
        0xa4d0, 0xa4fd, 0xa500, 0xa60c, 0xa610, 0xa61f, 0xa62a, 0xa62b,
        0xa640, 0xa66e, 0xa67f, 0xa69d, 0xa6a0, 0xa6e5, 0xa717, 0xa71f,
        0xa722, 0xa788, 0xa78b, 0xa7cd, 0xa7d0, 0xa7d1, 0xa7d3, 0xa7d3,
        0xa7d5, 0xa7dc, 0xa7f2, 0xa801, 0xa803, 0xa805, 0xa807, 0xa80a,
        0xa80c, 0xa822, 0xa840, 0xa873, 0xa882, 0xa8b3, 0xa8f2, 0xa8f7,
        0xa8fb, 0xa8fb, 0xa8fd, 0xa8fe, 0xa90a, 0xa925, 0xa930, 0xa946,
        0xa960, 0xa97c, 0xa984, 0xa9b2, 0xa9cf, 0xa9cf, 0xa9e0, 0xa9e4,
        0xa9e6, 0xa9ef, 0xa9fa, 0xa9fe, 0xaa00, 0xaa28, 0xaa40, 0xaa42,
        0xaa44, 0xaa4b, 0xaa60, 0xaa76, 0xaa7a, 0xaa7a, 0xaa7e, 0xaaaf,
        0xaab1, 0xaab1, 0xaab5, 0xaab6, 0xaab9, 0xaabd, 0xaac0, 0xaac0,
        0xaac2, 0xaac2, 0xaadb, 0xaadd, 0xaae0, 0xaaea, 0xaaf2, 0xaaf4,
        0xab01, 0xab06, 0xab09, 0xab0e, 0xab11, 0xab16, 0xab20, 0xab26,
        0xab28, 0xab2e, 0xab30, 0xab5a, 0xab5c, 0xab69, 0xab70, 0xabe2,
        0xac00, 0xd7a3, 0xd7b0, 0xd7c6, 0xd7cb, 0xd7fb, 0xf900, 0xfa6d,
        0xfa70, 0xfad9, 0xfb00, 0xfb06, 0xfb13, 0xfb17, 0xfb1d, 0xfb1d,
        0xfb1f, 0xfb28, 0xfb2a, 0xfb36, 0xfb38, 0xfb3c, 0xfb3e, 0xfb3e,
        0xfb40, 0xfb41, 0xfb43, 0xfb44, 0xfb46, 0xfbb1, 0xfbd3, 0xfd3d,
        0xfd50, 0xfd8f, 0xfd92, 0xfdc7, 0xfdf0, 0xfdfb, 0xfe70, 0xfe74,
        0xfe76, 0xfefc, 0xff21, 0xff3a, 0xff41, 0xff5a, 0xff66, 0xffbe,
        0xffc2, 0xffc7, 0xffca, 0xffcf, 0xffd2, 0xffd7, 0xffda, 0xffdc,
        0x10000, 0x1000b, 0x1000d, 0x10026, 0x10028, 0x1003a, 0x1003c, 0x1003d,
        0x1003f, 0x1004d, 0x10050, 0x1005d, 0x10080, 0x100fa, 0x10280, 0x1029c,
        0x102a0, 0x102d0, 0x10300, 0x1031f, 0x1032d, 0x10340, 0x10342, 0x10349,
        0x10350, 0x10375, 0x10380, 0x1039d, 0x103a0, 0x103c3, 0x103c8, 0x103cf,
        0x10400, 0x1049d, 0x104b0, 0x104d3, 0x104d8, 0x104fb, 0x10500, 0x10527,
        0x10530, 0x10563, 0x10570, 0x1057a, 0x1057c, 0x1058a, 0x1058c, 0x10592,
        0x10594, 0x10595, 0x10597, 0x105a1, 0x105a3, 0x105b1, 0x105b3, 0x105b9,
        0x105bb, 0x105bc, 0x105c0, 0x105f3, 0x10600, 0x10736, 0x10740, 0x10755,
        0x10760, 0x10767, 0x10780, 0x10785, 0x10787, 0x107b0, 0x107b2, 0x107ba,
        0x10800, 0x10805, 0x10808, 0x10808, 0x1080a, 0x10835, 0x10837, 0x10838,
        0x1083c, 0x1083c, 0x1083f, 0x10855, 0x10860, 0x10876, 0x10880, 0x1089e,
        0x108e0, 0x108f2, 0x108f4, 0x108f5, 0x10900, 0x10915, 0x10920, 0x10939,
        0x10980, 0x109b7, 0x109be, 0x109bf, 0x10a00, 0x10a00, 0x10a10, 0x10a13,
        0x10a15, 0x10a17, 0x10a19, 0x10a35, 0x10a60, 0x10a7c, 0x10a80, 0x10a9c,
        0x10ac0, 0x10ac7, 0x10ac9, 0x10ae4, 0x10b00, 0x10b35, 0x10b40, 0x10b55,
        0x10b60, 0x10b72, 0x10b80, 0x10b91, 0x10c00, 0x10c48, 0x10c80, 0x10cb2,
        0x10cc0, 0x10cf2, 0x10d00, 0x10d23, 0x10d4a, 0x10d65, 0x10d6f, 0x10d85,
        0x10e80, 0x10ea9, 0x10eb0, 0x10eb1, 0x10ec2, 0x10ec4, 0x10f00, 0x10f1c,
        0x10f27, 0x10f27, 0x10f30, 0x10f45, 0x10f70, 0x10f81, 0x10fb0, 0x10fc4,
        0x10fe0, 0x10ff6, 0x11003, 0x11037, 0x11071, 0x11072, 0x11075, 0x11075,
        0x11083, 0x110af, 0x110d0, 0x110e8, 0x11103, 0x11126, 0x11144, 0x11144,
        0x11147, 0x11147, 0x11150, 0x11172, 0x11176, 0x11176, 0x11183, 0x111b2,
        0x111c1, 0x111c4, 0x111da, 0x111da, 0x111dc, 0x111dc, 0x11200, 0x11211,
        0x11213, 0x1122b, 0x1123f, 0x11240, 0x11280, 0x11286, 0x11288, 0x11288,
        0x1128a, 0x1128d, 0x1128f, 0x1129d, 0x1129f, 0x112a8, 0x112b0, 0x112de,
        0x11305, 0x1130c, 0x1130f, 0x11310, 0x11313, 0x11328, 0x1132a, 0x11330,
        0x11332, 0x11333, 0x11335, 0x11339, 0x1133d, 0x1133d, 0x11350, 0x11350,
        0x1135d, 0x11361, 0x11380, 0x11389, 0x1138b, 0x1138b, 0x1138e, 0x1138e,
        0x11390, 0x113b5, 0x113b7, 0x113b7, 0x113d1, 0x113d1, 0x113d3, 0x113d3,
        0x11400, 0x11434, 0x11447, 0x1144a, 0x1145f, 0x11461, 0x11480, 0x114af,
        0x114c4, 0x114c5, 0x114c7, 0x114c7, 0x11580, 0x115ae, 0x115d8, 0x115db,
        0x11600, 0x1162f, 0x11644, 0x11644, 0x11680, 0x116aa, 0x116b8, 0x116b8,
        0x11700, 0x1171a, 0x11740, 0x11746, 0x11800, 0x1182b, 0x118a0, 0x118df,
        0x118ff, 0x11906, 0x11909, 0x11909, 0x1190c, 0x11913, 0x11915, 0x11916,
        0x11918, 0x1192f, 0x1193f, 0x1193f, 0x11941, 0x11941, 0x119a0, 0x119a7,
        0x119aa, 0x119d0, 0x119e1, 0x119e1, 0x119e3, 0x119e3, 0x11a00, 0x11a00,
        0x11a0b, 0x11a32, 0x11a3a, 0x11a3a, 0x11a50, 0x11a50, 0x11a5c, 0x11a89,
        0x11a9d, 0x11a9d, 0x11ab0, 0x11af8, 0x11bc0, 0x11be0, 0x11c00, 0x11c08,
        0x11c0a, 0x11c2e, 0x11c40, 0x11c40, 0x11c72, 0x11c8f, 0x11d00, 0x11d06,
        0x11d08, 0x11d09, 0x11d0b, 0x11d30, 0x11d46, 0x11d46, 0x11d60, 0x11d65,
        0x11d67, 0x11d68, 0x11d6a, 0x11d89, 0x11d98, 0x11d98, 0x11ee0, 0x11ef2,
        0x11f02, 0x11f02, 0x11f04, 0x11f10, 0x11f12, 0x11f33, 0x11fb0, 0x11fb0,
        0x12000, 0x12399, 0x12480, 0x12543, 0x12f90, 0x12ff0, 0x13000, 0x1342f,
        0x13441, 0x13446, 0x13460, 0x143fa, 0x14400, 0x14646, 0x16100, 0x1611d,
        0x16800, 0x16a38, 0x16a40, 0x16a5e, 0x16a70, 0x16abe, 0x16ad0, 0x16aed,
        0x16b00, 0x16b2f, 0x16b40, 0x16b43, 0x16b63, 0x16b77, 0x16b7d, 0x16b8f,
        0x16d40, 0x16d6c, 0x16e40, 0x16e7f, 0x16f00, 0x16f4a, 0x16f50, 0x16f50,
        0x16f93, 0x16f9f, 0x16fe0, 0x16fe1, 0x16fe3, 0x16fe3, 0x17000, 0x187f7,
        0x18800, 0x18cd5, 0x18cff, 0x18d08, 0x1aff0, 0x1aff3, 0x1aff5, 0x1affb,
        0x1affd, 0x1affe, 0x1b000, 0x1b122, 0x1b132, 0x1b132, 0x1b150, 0x1b152,
        0x1b155, 0x1b155, 0x1b164, 0x1b167, 0x1b170, 0x1b2fb, 0x1bc00, 0x1bc6a,
        0x1bc70, 0x1bc7c, 0x1bc80, 0x1bc88, 0x1bc90, 0x1bc99, 0x1d400, 0x1d454,
        0x1d456, 0x1d49c, 0x1d49e, 0x1d49f, 0x1d4a2, 0x1d4a2, 0x1d4a5, 0x1d4a6,
        0x1d4a9, 0x1d4ac, 0x1d4ae, 0x1d4b9, 0x1d4bb, 0x1d4bb, 0x1d4bd, 0x1d4c3,
        0x1d4c5, 0x1d505, 0x1d507, 0x1d50a, 0x1d50d, 0x1d514, 0x1d516, 0x1d51c,
        0x1d51e, 0x1d539, 0x1d53b, 0x1d53e, 0x1d540, 0x1d544, 0x1d546, 0x1d546,
        0x1d54a, 0x1d550, 0x1d552, 0x1d6a5, 0x1d6a8, 0x1d6c0, 0x1d6c2, 0x1d6da,
        0x1d6dc, 0x1d6fa, 0x1d6fc, 0x1d714, 0x1d716, 0x1d734, 0x1d736, 0x1d74e,
        0x1d750, 0x1d76e, 0x1d770, 0x1d788, 0x1d78a, 0x1d7a8, 0x1d7aa, 0x1d7c2,
        0x1d7c4, 0x1d7cb, 0x1df00, 0x1df1e, 0x1df25, 0x1df2a, 0x1e030, 0x1e06d,
        0x1e100, 0x1e12c, 0x1e137, 0x1e13d, 0x1e14e, 0x1e14e, 0x1e290, 0x1e2ad,
        0x1e2c0, 0x1e2eb, 0x1e4d0, 0x1e4eb, 0x1e5d0, 0x1e5ed, 0x1e5f0, 0x1e5f0,
        0x1e7e0, 0x1e7e6, 0x1e7e8, 0x1e7eb, 0x1e7ed, 0x1e7ee, 0x1e7f0, 0x1e7fe,
        0x1e800, 0x1e8c4, 0x1e900, 0x1e943, 0x1e94b, 0x1e94b, 0x1ee00, 0x1ee03,
        0x1ee05, 0x1ee1f, 0x1ee21, 0x1ee22, 0x1ee24, 0x1ee24, 0x1ee27, 0x1ee27,
        0x1ee29, 0x1ee32, 0x1ee34, 0x1ee37, 0x1ee39, 0x1ee39, 0x1ee3b, 0x1ee3b,
        0x1ee42, 0x1ee42, 0x1ee47, 0x1ee47, 0x1ee49, 0x1ee49, 0x1ee4b, 0x1ee4b,
        0x1ee4d, 0x1ee4f, 0x1ee51, 0x1ee52, 0x1ee54, 0x1ee54, 0x1ee57, 0x1ee57,
        0x1ee59, 0x1ee59, 0x1ee5b, 0x1ee5b, 0x1ee5d, 0x1ee5d, 0x1ee5f, 0x1ee5f,
        0x1ee61, 0x1ee62, 0x1ee64, 0x1ee64, 0x1ee67, 0x1ee6a, 0x1ee6c, 0x1ee72,
        0x1ee74, 0x1ee77, 0x1ee79, 0x1ee7c, 0x1ee7e, 0x1ee7e, 0x1ee80, 0x1ee89,
        0x1ee8b, 0x1ee9b, 0x1eea1, 0x1eea3, 0x1eea5, 0x1eea9, 0x1eeab, 0x1eebb,
        0x20000, 0x2a6df, 0x2a700, 0x2b739, 0x2b740, 0x2b81d, 0x2b820, 0x2cea1,
        0x2ceb0, 0x2ebe0, 0x2ebf0, 0x2ee5d, 0x2f800, 0x2fa1d, 0x30000, 0x3134a,
        0x31350, 0x323af,
    };
    *n = (uint32_t)(sizeof t / sizeof t[0]);
    return t;
}

static const uint32_t *al_uc_digit(uint32_t *n) {
    static const uint32_t t[] = {
        0x30, 0x39, 0x660, 0x669, 0x6f0, 0x6f9, 0x7c0, 0x7c9,
        0x966, 0x96f, 0x9e6, 0x9ef, 0xa66, 0xa6f, 0xae6, 0xaef,
        0xb66, 0xb6f, 0xbe6, 0xbef, 0xc66, 0xc6f, 0xce6, 0xcef,
        0xd66, 0xd6f, 0xde6, 0xdef, 0xe50, 0xe59, 0xed0, 0xed9,
        0xf20, 0xf29, 0x1040, 0x1049, 0x1090, 0x1099, 0x17e0, 0x17e9,
        0x1810, 0x1819, 0x1946, 0x194f, 0x19d0, 0x19d9, 0x1a80, 0x1a89,
        0x1a90, 0x1a99, 0x1b50, 0x1b59, 0x1bb0, 0x1bb9, 0x1c40, 0x1c49,
        0x1c50, 0x1c59, 0xa620, 0xa629, 0xa8d0, 0xa8d9, 0xa900, 0xa909,
        0xa9d0, 0xa9d9, 0xa9f0, 0xa9f9, 0xaa50, 0xaa59, 0xabf0, 0xabf9,
        0xff10, 0xff19, 0x104a0, 0x104a9, 0x10d30, 0x10d39, 0x10d40, 0x10d49,
        0x11066, 0x1106f, 0x110f0, 0x110f9, 0x11136, 0x1113f, 0x111d0, 0x111d9,
        0x112f0, 0x112f9, 0x11450, 0x11459, 0x114d0, 0x114d9, 0x11650, 0x11659,
        0x116c0, 0x116c9, 0x116d0, 0x116e3, 0x11730, 0x11739, 0x118e0, 0x118e9,
        0x11950, 0x11959, 0x11bf0, 0x11bf9, 0x11c50, 0x11c59, 0x11d50, 0x11d59,
        0x11da0, 0x11da9, 0x11f50, 0x11f59, 0x16130, 0x16139, 0x16a60, 0x16a69,
        0x16ac0, 0x16ac9, 0x16b50, 0x16b59, 0x16d70, 0x16d79, 0x1ccf0, 0x1ccf9,
        0x1d7ce, 0x1d7ff, 0x1e140, 0x1e149, 0x1e2f0, 0x1e2f9, 0x1e4f0, 0x1e4f9,
        0x1e5f1, 0x1e5fa, 0x1e950, 0x1e959, 0x1fbf0, 0x1fbf9,
    };
    *n = (uint32_t)(sizeof t / sizeof t[0]);
    return t;
}

static const uint32_t *al_uc_upper(uint32_t *n) {
    static const uint32_t t[] = {
        0x41, 0x5a, 0xc0, 0xd6, 0xd8, 0xde, 0x100, 0x100,
        0x102, 0x102, 0x104, 0x104, 0x106, 0x106, 0x108, 0x108,
        0x10a, 0x10a, 0x10c, 0x10c, 0x10e, 0x10e, 0x110, 0x110,
        0x112, 0x112, 0x114, 0x114, 0x116, 0x116, 0x118, 0x118,
        0x11a, 0x11a, 0x11c, 0x11c, 0x11e, 0x11e, 0x120, 0x120,
        0x122, 0x122, 0x124, 0x124, 0x126, 0x126, 0x128, 0x128,
        0x12a, 0x12a, 0x12c, 0x12c, 0x12e, 0x12e, 0x130, 0x130,
        0x132, 0x132, 0x134, 0x134, 0x136, 0x136, 0x139, 0x139,
        0x13b, 0x13b, 0x13d, 0x13d, 0x13f, 0x13f, 0x141, 0x141,
        0x143, 0x143, 0x145, 0x145, 0x147, 0x147, 0x14a, 0x14a,
        0x14c, 0x14c, 0x14e, 0x14e, 0x150, 0x150, 0x152, 0x152,
        0x154, 0x154, 0x156, 0x156, 0x158, 0x158, 0x15a, 0x15a,
        0x15c, 0x15c, 0x15e, 0x15e, 0x160, 0x160, 0x162, 0x162,
        0x164, 0x164, 0x166, 0x166, 0x168, 0x168, 0x16a, 0x16a,
        0x16c, 0x16c, 0x16e, 0x16e, 0x170, 0x170, 0x172, 0x172,
        0x174, 0x174, 0x176, 0x176, 0x178, 0x179, 0x17b, 0x17b,
        0x17d, 0x17d, 0x181, 0x182, 0x184, 0x184, 0x186, 0x187,
        0x189, 0x18b, 0x18e, 0x191, 0x193, 0x194, 0x196, 0x198,
        0x19c, 0x19d, 0x19f, 0x1a0, 0x1a2, 0x1a2, 0x1a4, 0x1a4,
        0x1a6, 0x1a7, 0x1a9, 0x1a9, 0x1ac, 0x1ac, 0x1ae, 0x1af,
        0x1b1, 0x1b3, 0x1b5, 0x1b5, 0x1b7, 0x1b8, 0x1bc, 0x1bc,
        0x1c4, 0x1c4, 0x1c7, 0x1c7, 0x1ca, 0x1ca, 0x1cd, 0x1cd,
        0x1cf, 0x1cf, 0x1d1, 0x1d1, 0x1d3, 0x1d3, 0x1d5, 0x1d5,
        0x1d7, 0x1d7, 0x1d9, 0x1d9, 0x1db, 0x1db, 0x1de, 0x1de,
        0x1e0, 0x1e0, 0x1e2, 0x1e2, 0x1e4, 0x1e4, 0x1e6, 0x1e6,
        0x1e8, 0x1e8, 0x1ea, 0x1ea, 0x1ec, 0x1ec, 0x1ee, 0x1ee,
        0x1f1, 0x1f1, 0x1f4, 0x1f4, 0x1f6, 0x1f8, 0x1fa, 0x1fa,
        0x1fc, 0x1fc, 0x1fe, 0x1fe, 0x200, 0x200, 0x202, 0x202,
        0x204, 0x204, 0x206, 0x206, 0x208, 0x208, 0x20a, 0x20a,
        0x20c, 0x20c, 0x20e, 0x20e, 0x210, 0x210, 0x212, 0x212,
        0x214, 0x214, 0x216, 0x216, 0x218, 0x218, 0x21a, 0x21a,
        0x21c, 0x21c, 0x21e, 0x21e, 0x220, 0x220, 0x222, 0x222,
        0x224, 0x224, 0x226, 0x226, 0x228, 0x228, 0x22a, 0x22a,
        0x22c, 0x22c, 0x22e, 0x22e, 0x230, 0x230, 0x232, 0x232,
        0x23a, 0x23b, 0x23d, 0x23e, 0x241, 0x241, 0x243, 0x246,
        0x248, 0x248, 0x24a, 0x24a, 0x24c, 0x24c, 0x24e, 0x24e,
        0x370, 0x370, 0x372, 0x372, 0x376, 0x376, 0x37f, 0x37f,
        0x386, 0x386, 0x388, 0x38a, 0x38c, 0x38c, 0x38e, 0x38f,
        0x391, 0x3a1, 0x3a3, 0x3ab, 0x3cf, 0x3cf, 0x3d2, 0x3d4,
        0x3d8, 0x3d8, 0x3da, 0x3da, 0x3dc, 0x3dc, 0x3de, 0x3de,
        0x3e0, 0x3e0, 0x3e2, 0x3e2, 0x3e4, 0x3e4, 0x3e6, 0x3e6,
        0x3e8, 0x3e8, 0x3ea, 0x3ea, 0x3ec, 0x3ec, 0x3ee, 0x3ee,
        0x3f4, 0x3f4, 0x3f7, 0x3f7, 0x3f9, 0x3fa, 0x3fd, 0x42f,
        0x460, 0x460, 0x462, 0x462, 0x464, 0x464, 0x466, 0x466,
        0x468, 0x468, 0x46a, 0x46a, 0x46c, 0x46c, 0x46e, 0x46e,
        0x470, 0x470, 0x472, 0x472, 0x474, 0x474, 0x476, 0x476,
        0x478, 0x478, 0x47a, 0x47a, 0x47c, 0x47c, 0x47e, 0x47e,
        0x480, 0x480, 0x48a, 0x48a, 0x48c, 0x48c, 0x48e, 0x48e,
        0x490, 0x490, 0x492, 0x492, 0x494, 0x494, 0x496, 0x496,
        0x498, 0x498, 0x49a, 0x49a, 0x49c, 0x49c, 0x49e, 0x49e,
        0x4a0, 0x4a0, 0x4a2, 0x4a2, 0x4a4, 0x4a4, 0x4a6, 0x4a6,
        0x4a8, 0x4a8, 0x4aa, 0x4aa, 0x4ac, 0x4ac, 0x4ae, 0x4ae,
        0x4b0, 0x4b0, 0x4b2, 0x4b2, 0x4b4, 0x4b4, 0x4b6, 0x4b6,
        0x4b8, 0x4b8, 0x4ba, 0x4ba, 0x4bc, 0x4bc, 0x4be, 0x4be,
        0x4c0, 0x4c1, 0x4c3, 0x4c3, 0x4c5, 0x4c5, 0x4c7, 0x4c7,
        0x4c9, 0x4c9, 0x4cb, 0x4cb, 0x4cd, 0x4cd, 0x4d0, 0x4d0,
        0x4d2, 0x4d2, 0x4d4, 0x4d4, 0x4d6, 0x4d6, 0x4d8, 0x4d8,
        0x4da, 0x4da, 0x4dc, 0x4dc, 0x4de, 0x4de, 0x4e0, 0x4e0,
        0x4e2, 0x4e2, 0x4e4, 0x4e4, 0x4e6, 0x4e6, 0x4e8, 0x4e8,
        0x4ea, 0x4ea, 0x4ec, 0x4ec, 0x4ee, 0x4ee, 0x4f0, 0x4f0,
        0x4f2, 0x4f2, 0x4f4, 0x4f4, 0x4f6, 0x4f6, 0x4f8, 0x4f8,
        0x4fa, 0x4fa, 0x4fc, 0x4fc, 0x4fe, 0x4fe, 0x500, 0x500,
        0x502, 0x502, 0x504, 0x504, 0x506, 0x506, 0x508, 0x508,
        0x50a, 0x50a, 0x50c, 0x50c, 0x50e, 0x50e, 0x510, 0x510,
        0x512, 0x512, 0x514, 0x514, 0x516, 0x516, 0x518, 0x518,
        0x51a, 0x51a, 0x51c, 0x51c, 0x51e, 0x51e, 0x520, 0x520,
        0x522, 0x522, 0x524, 0x524, 0x526, 0x526, 0x528, 0x528,
        0x52a, 0x52a, 0x52c, 0x52c, 0x52e, 0x52e, 0x531, 0x556,
        0x10a0, 0x10c5, 0x10c7, 0x10c7, 0x10cd, 0x10cd, 0x13a0, 0x13f5,
        0x1c89, 0x1c89, 0x1c90, 0x1cba, 0x1cbd, 0x1cbf, 0x1e00, 0x1e00,
        0x1e02, 0x1e02, 0x1e04, 0x1e04, 0x1e06, 0x1e06, 0x1e08, 0x1e08,
        0x1e0a, 0x1e0a, 0x1e0c, 0x1e0c, 0x1e0e, 0x1e0e, 0x1e10, 0x1e10,
        0x1e12, 0x1e12, 0x1e14, 0x1e14, 0x1e16, 0x1e16, 0x1e18, 0x1e18,
        0x1e1a, 0x1e1a, 0x1e1c, 0x1e1c, 0x1e1e, 0x1e1e, 0x1e20, 0x1e20,
        0x1e22, 0x1e22, 0x1e24, 0x1e24, 0x1e26, 0x1e26, 0x1e28, 0x1e28,
        0x1e2a, 0x1e2a, 0x1e2c, 0x1e2c, 0x1e2e, 0x1e2e, 0x1e30, 0x1e30,
        0x1e32, 0x1e32, 0x1e34, 0x1e34, 0x1e36, 0x1e36, 0x1e38, 0x1e38,
        0x1e3a, 0x1e3a, 0x1e3c, 0x1e3c, 0x1e3e, 0x1e3e, 0x1e40, 0x1e40,
        0x1e42, 0x1e42, 0x1e44, 0x1e44, 0x1e46, 0x1e46, 0x1e48, 0x1e48,
        0x1e4a, 0x1e4a, 0x1e4c, 0x1e4c, 0x1e4e, 0x1e4e, 0x1e50, 0x1e50,
        0x1e52, 0x1e52, 0x1e54, 0x1e54, 0x1e56, 0x1e56, 0x1e58, 0x1e58,
        0x1e5a, 0x1e5a, 0x1e5c, 0x1e5c, 0x1e5e, 0x1e5e, 0x1e60, 0x1e60,
        0x1e62, 0x1e62, 0x1e64, 0x1e64, 0x1e66, 0x1e66, 0x1e68, 0x1e68,
        0x1e6a, 0x1e6a, 0x1e6c, 0x1e6c, 0x1e6e, 0x1e6e, 0x1e70, 0x1e70,
        0x1e72, 0x1e72, 0x1e74, 0x1e74, 0x1e76, 0x1e76, 0x1e78, 0x1e78,
        0x1e7a, 0x1e7a, 0x1e7c, 0x1e7c, 0x1e7e, 0x1e7e, 0x1e80, 0x1e80,
        0x1e82, 0x1e82, 0x1e84, 0x1e84, 0x1e86, 0x1e86, 0x1e88, 0x1e88,
        0x1e8a, 0x1e8a, 0x1e8c, 0x1e8c, 0x1e8e, 0x1e8e, 0x1e90, 0x1e90,
        0x1e92, 0x1e92, 0x1e94, 0x1e94, 0x1e9e, 0x1e9e, 0x1ea0, 0x1ea0,
        0x1ea2, 0x1ea2, 0x1ea4, 0x1ea4, 0x1ea6, 0x1ea6, 0x1ea8, 0x1ea8,
        0x1eaa, 0x1eaa, 0x1eac, 0x1eac, 0x1eae, 0x1eae, 0x1eb0, 0x1eb0,
        0x1eb2, 0x1eb2, 0x1eb4, 0x1eb4, 0x1eb6, 0x1eb6, 0x1eb8, 0x1eb8,
        0x1eba, 0x1eba, 0x1ebc, 0x1ebc, 0x1ebe, 0x1ebe, 0x1ec0, 0x1ec0,
        0x1ec2, 0x1ec2, 0x1ec4, 0x1ec4, 0x1ec6, 0x1ec6, 0x1ec8, 0x1ec8,
        0x1eca, 0x1eca, 0x1ecc, 0x1ecc, 0x1ece, 0x1ece, 0x1ed0, 0x1ed0,
        0x1ed2, 0x1ed2, 0x1ed4, 0x1ed4, 0x1ed6, 0x1ed6, 0x1ed8, 0x1ed8,
        0x1eda, 0x1eda, 0x1edc, 0x1edc, 0x1ede, 0x1ede, 0x1ee0, 0x1ee0,
        0x1ee2, 0x1ee2, 0x1ee4, 0x1ee4, 0x1ee6, 0x1ee6, 0x1ee8, 0x1ee8,
        0x1eea, 0x1eea, 0x1eec, 0x1eec, 0x1eee, 0x1eee, 0x1ef0, 0x1ef0,
        0x1ef2, 0x1ef2, 0x1ef4, 0x1ef4, 0x1ef6, 0x1ef6, 0x1ef8, 0x1ef8,
        0x1efa, 0x1efa, 0x1efc, 0x1efc, 0x1efe, 0x1efe, 0x1f08, 0x1f0f,
        0x1f18, 0x1f1d, 0x1f28, 0x1f2f, 0x1f38, 0x1f3f, 0x1f48, 0x1f4d,
        0x1f59, 0x1f59, 0x1f5b, 0x1f5b, 0x1f5d, 0x1f5d, 0x1f5f, 0x1f5f,
        0x1f68, 0x1f6f, 0x1fb8, 0x1fbb, 0x1fc8, 0x1fcb, 0x1fd8, 0x1fdb,
        0x1fe8, 0x1fec, 0x1ff8, 0x1ffb, 0x2102, 0x2102, 0x2107, 0x2107,
        0x210b, 0x210d, 0x2110, 0x2112, 0x2115, 0x2115, 0x2119, 0x211d,
        0x2124, 0x2124, 0x2126, 0x2126, 0x2128, 0x2128, 0x212a, 0x212d,
        0x2130, 0x2133, 0x213e, 0x213f, 0x2145, 0x2145, 0x2160, 0x216f,
        0x2183, 0x2183, 0x24b6, 0x24cf, 0x2c00, 0x2c2f, 0x2c60, 0x2c60,
        0x2c62, 0x2c64, 0x2c67, 0x2c67, 0x2c69, 0x2c69, 0x2c6b, 0x2c6b,
        0x2c6d, 0x2c70, 0x2c72, 0x2c72, 0x2c75, 0x2c75, 0x2c7e, 0x2c80,
        0x2c82, 0x2c82, 0x2c84, 0x2c84, 0x2c86, 0x2c86, 0x2c88, 0x2c88,
        0x2c8a, 0x2c8a, 0x2c8c, 0x2c8c, 0x2c8e, 0x2c8e, 0x2c90, 0x2c90,
        0x2c92, 0x2c92, 0x2c94, 0x2c94, 0x2c96, 0x2c96, 0x2c98, 0x2c98,
        0x2c9a, 0x2c9a, 0x2c9c, 0x2c9c, 0x2c9e, 0x2c9e, 0x2ca0, 0x2ca0,
        0x2ca2, 0x2ca2, 0x2ca4, 0x2ca4, 0x2ca6, 0x2ca6, 0x2ca8, 0x2ca8,
        0x2caa, 0x2caa, 0x2cac, 0x2cac, 0x2cae, 0x2cae, 0x2cb0, 0x2cb0,
        0x2cb2, 0x2cb2, 0x2cb4, 0x2cb4, 0x2cb6, 0x2cb6, 0x2cb8, 0x2cb8,
        0x2cba, 0x2cba, 0x2cbc, 0x2cbc, 0x2cbe, 0x2cbe, 0x2cc0, 0x2cc0,
        0x2cc2, 0x2cc2, 0x2cc4, 0x2cc4, 0x2cc6, 0x2cc6, 0x2cc8, 0x2cc8,
        0x2cca, 0x2cca, 0x2ccc, 0x2ccc, 0x2cce, 0x2cce, 0x2cd0, 0x2cd0,
        0x2cd2, 0x2cd2, 0x2cd4, 0x2cd4, 0x2cd6, 0x2cd6, 0x2cd8, 0x2cd8,
        0x2cda, 0x2cda, 0x2cdc, 0x2cdc, 0x2cde, 0x2cde, 0x2ce0, 0x2ce0,
        0x2ce2, 0x2ce2, 0x2ceb, 0x2ceb, 0x2ced, 0x2ced, 0x2cf2, 0x2cf2,
        0xa640, 0xa640, 0xa642, 0xa642, 0xa644, 0xa644, 0xa646, 0xa646,
        0xa648, 0xa648, 0xa64a, 0xa64a, 0xa64c, 0xa64c, 0xa64e, 0xa64e,
        0xa650, 0xa650, 0xa652, 0xa652, 0xa654, 0xa654, 0xa656, 0xa656,
        0xa658, 0xa658, 0xa65a, 0xa65a, 0xa65c, 0xa65c, 0xa65e, 0xa65e,
        0xa660, 0xa660, 0xa662, 0xa662, 0xa664, 0xa664, 0xa666, 0xa666,
        0xa668, 0xa668, 0xa66a, 0xa66a, 0xa66c, 0xa66c, 0xa680, 0xa680,
        0xa682, 0xa682, 0xa684, 0xa684, 0xa686, 0xa686, 0xa688, 0xa688,
        0xa68a, 0xa68a, 0xa68c, 0xa68c, 0xa68e, 0xa68e, 0xa690, 0xa690,
        0xa692, 0xa692, 0xa694, 0xa694, 0xa696, 0xa696, 0xa698, 0xa698,
        0xa69a, 0xa69a, 0xa722, 0xa722, 0xa724, 0xa724, 0xa726, 0xa726,
        0xa728, 0xa728, 0xa72a, 0xa72a, 0xa72c, 0xa72c, 0xa72e, 0xa72e,
        0xa732, 0xa732, 0xa734, 0xa734, 0xa736, 0xa736, 0xa738, 0xa738,
        0xa73a, 0xa73a, 0xa73c, 0xa73c, 0xa73e, 0xa73e, 0xa740, 0xa740,
        0xa742, 0xa742, 0xa744, 0xa744, 0xa746, 0xa746, 0xa748, 0xa748,
        0xa74a, 0xa74a, 0xa74c, 0xa74c, 0xa74e, 0xa74e, 0xa750, 0xa750,
        0xa752, 0xa752, 0xa754, 0xa754, 0xa756, 0xa756, 0xa758, 0xa758,
        0xa75a, 0xa75a, 0xa75c, 0xa75c, 0xa75e, 0xa75e, 0xa760, 0xa760,
        0xa762, 0xa762, 0xa764, 0xa764, 0xa766, 0xa766, 0xa768, 0xa768,
        0xa76a, 0xa76a, 0xa76c, 0xa76c, 0xa76e, 0xa76e, 0xa779, 0xa779,
        0xa77b, 0xa77b, 0xa77d, 0xa77e, 0xa780, 0xa780, 0xa782, 0xa782,
        0xa784, 0xa784, 0xa786, 0xa786, 0xa78b, 0xa78b, 0xa78d, 0xa78d,
        0xa790, 0xa790, 0xa792, 0xa792, 0xa796, 0xa796, 0xa798, 0xa798,
        0xa79a, 0xa79a, 0xa79c, 0xa79c, 0xa79e, 0xa79e, 0xa7a0, 0xa7a0,
        0xa7a2, 0xa7a2, 0xa7a4, 0xa7a4, 0xa7a6, 0xa7a6, 0xa7a8, 0xa7a8,
        0xa7aa, 0xa7ae, 0xa7b0, 0xa7b4, 0xa7b6, 0xa7b6, 0xa7b8, 0xa7b8,
        0xa7ba, 0xa7ba, 0xa7bc, 0xa7bc, 0xa7be, 0xa7be, 0xa7c0, 0xa7c0,
        0xa7c2, 0xa7c2, 0xa7c4, 0xa7c7, 0xa7c9, 0xa7c9, 0xa7cb, 0xa7cc,
        0xa7d0, 0xa7d0, 0xa7d6, 0xa7d6, 0xa7d8, 0xa7d8, 0xa7da, 0xa7da,
        0xa7dc, 0xa7dc, 0xa7f5, 0xa7f5, 0xff21, 0xff3a, 0x10400, 0x10427,
        0x104b0, 0x104d3, 0x10570, 0x1057a, 0x1057c, 0x1058a, 0x1058c, 0x10592,
        0x10594, 0x10595, 0x10c80, 0x10cb2, 0x10d50, 0x10d65, 0x118a0, 0x118bf,
        0x16e40, 0x16e5f, 0x1d400, 0x1d419, 0x1d434, 0x1d44d, 0x1d468, 0x1d481,
        0x1d49c, 0x1d49c, 0x1d49e, 0x1d49f, 0x1d4a2, 0x1d4a2, 0x1d4a5, 0x1d4a6,
        0x1d4a9, 0x1d4ac, 0x1d4ae, 0x1d4b5, 0x1d4d0, 0x1d4e9, 0x1d504, 0x1d505,
        0x1d507, 0x1d50a, 0x1d50d, 0x1d514, 0x1d516, 0x1d51c, 0x1d538, 0x1d539,
        0x1d53b, 0x1d53e, 0x1d540, 0x1d544, 0x1d546, 0x1d546, 0x1d54a, 0x1d550,
        0x1d56c, 0x1d585, 0x1d5a0, 0x1d5b9, 0x1d5d4, 0x1d5ed, 0x1d608, 0x1d621,
        0x1d63c, 0x1d655, 0x1d670, 0x1d689, 0x1d6a8, 0x1d6c0, 0x1d6e2, 0x1d6fa,
        0x1d71c, 0x1d734, 0x1d756, 0x1d76e, 0x1d790, 0x1d7a8, 0x1d7ca, 0x1d7ca,
        0x1e900, 0x1e921, 0x1f130, 0x1f149, 0x1f150, 0x1f169, 0x1f170, 0x1f189,
    };
    *n = (uint32_t)(sizeof t / sizeof t[0]);
    return t;
}

static const uint32_t *al_uc_lower(uint32_t *n) {
    static const uint32_t t[] = {
        0x61, 0x7a, 0xaa, 0xaa, 0xb5, 0xb5, 0xba, 0xba,
        0xdf, 0xf6, 0xf8, 0xff, 0x101, 0x101, 0x103, 0x103,
        0x105, 0x105, 0x107, 0x107, 0x109, 0x109, 0x10b, 0x10b,
        0x10d, 0x10d, 0x10f, 0x10f, 0x111, 0x111, 0x113, 0x113,
        0x115, 0x115, 0x117, 0x117, 0x119, 0x119, 0x11b, 0x11b,
        0x11d, 0x11d, 0x11f, 0x11f, 0x121, 0x121, 0x123, 0x123,
        0x125, 0x125, 0x127, 0x127, 0x129, 0x129, 0x12b, 0x12b,
        0x12d, 0x12d, 0x12f, 0x12f, 0x131, 0x131, 0x133, 0x133,
        0x135, 0x135, 0x137, 0x138, 0x13a, 0x13a, 0x13c, 0x13c,
        0x13e, 0x13e, 0x140, 0x140, 0x142, 0x142, 0x144, 0x144,
        0x146, 0x146, 0x148, 0x149, 0x14b, 0x14b, 0x14d, 0x14d,
        0x14f, 0x14f, 0x151, 0x151, 0x153, 0x153, 0x155, 0x155,
        0x157, 0x157, 0x159, 0x159, 0x15b, 0x15b, 0x15d, 0x15d,
        0x15f, 0x15f, 0x161, 0x161, 0x163, 0x163, 0x165, 0x165,
        0x167, 0x167, 0x169, 0x169, 0x16b, 0x16b, 0x16d, 0x16d,
        0x16f, 0x16f, 0x171, 0x171, 0x173, 0x173, 0x175, 0x175,
        0x177, 0x177, 0x17a, 0x17a, 0x17c, 0x17c, 0x17e, 0x180,
        0x183, 0x183, 0x185, 0x185, 0x188, 0x188, 0x18c, 0x18d,
        0x192, 0x192, 0x195, 0x195, 0x199, 0x19b, 0x19e, 0x19e,
        0x1a1, 0x1a1, 0x1a3, 0x1a3, 0x1a5, 0x1a5, 0x1a8, 0x1a8,
        0x1aa, 0x1ab, 0x1ad, 0x1ad, 0x1b0, 0x1b0, 0x1b4, 0x1b4,
        0x1b6, 0x1b6, 0x1b9, 0x1ba, 0x1bd, 0x1bf, 0x1c6, 0x1c6,
        0x1c9, 0x1c9, 0x1cc, 0x1cc, 0x1ce, 0x1ce, 0x1d0, 0x1d0,
        0x1d2, 0x1d2, 0x1d4, 0x1d4, 0x1d6, 0x1d6, 0x1d8, 0x1d8,
        0x1da, 0x1da, 0x1dc, 0x1dd, 0x1df, 0x1df, 0x1e1, 0x1e1,
        0x1e3, 0x1e3, 0x1e5, 0x1e5, 0x1e7, 0x1e7, 0x1e9, 0x1e9,
        0x1eb, 0x1eb, 0x1ed, 0x1ed, 0x1ef, 0x1f0, 0x1f3, 0x1f3,
        0x1f5, 0x1f5, 0x1f9, 0x1f9, 0x1fb, 0x1fb, 0x1fd, 0x1fd,
        0x1ff, 0x1ff, 0x201, 0x201, 0x203, 0x203, 0x205, 0x205,
        0x207, 0x207, 0x209, 0x209, 0x20b, 0x20b, 0x20d, 0x20d,
        0x20f, 0x20f, 0x211, 0x211, 0x213, 0x213, 0x215, 0x215,
        0x217, 0x217, 0x219, 0x219, 0x21b, 0x21b, 0x21d, 0x21d,
        0x21f, 0x21f, 0x221, 0x221, 0x223, 0x223, 0x225, 0x225,
        0x227, 0x227, 0x229, 0x229, 0x22b, 0x22b, 0x22d, 0x22d,
        0x22f, 0x22f, 0x231, 0x231, 0x233, 0x239, 0x23c, 0x23c,
        0x23f, 0x240, 0x242, 0x242, 0x247, 0x247, 0x249, 0x249,
        0x24b, 0x24b, 0x24d, 0x24d, 0x24f, 0x293, 0x295, 0x2b8,
        0x2c0, 0x2c1, 0x2e0, 0x2e4, 0x345, 0x345, 0x371, 0x371,
        0x373, 0x373, 0x377, 0x377, 0x37a, 0x37d, 0x390, 0x390,
        0x3ac, 0x3ce, 0x3d0, 0x3d1, 0x3d5, 0x3d7, 0x3d9, 0x3d9,
        0x3db, 0x3db, 0x3dd, 0x3dd, 0x3df, 0x3df, 0x3e1, 0x3e1,
        0x3e3, 0x3e3, 0x3e5, 0x3e5, 0x3e7, 0x3e7, 0x3e9, 0x3e9,
        0x3eb, 0x3eb, 0x3ed, 0x3ed, 0x3ef, 0x3f3, 0x3f5, 0x3f5,
        0x3f8, 0x3f8, 0x3fb, 0x3fc, 0x430, 0x45f, 0x461, 0x461,
        0x463, 0x463, 0x465, 0x465, 0x467, 0x467, 0x469, 0x469,
        0x46b, 0x46b, 0x46d, 0x46d, 0x46f, 0x46f, 0x471, 0x471,
        0x473, 0x473, 0x475, 0x475, 0x477, 0x477, 0x479, 0x479,
        0x47b, 0x47b, 0x47d, 0x47d, 0x47f, 0x47f, 0x481, 0x481,
        0x48b, 0x48b, 0x48d, 0x48d, 0x48f, 0x48f, 0x491, 0x491,
        0x493, 0x493, 0x495, 0x495, 0x497, 0x497, 0x499, 0x499,
        0x49b, 0x49b, 0x49d, 0x49d, 0x49f, 0x49f, 0x4a1, 0x4a1,
        0x4a3, 0x4a3, 0x4a5, 0x4a5, 0x4a7, 0x4a7, 0x4a9, 0x4a9,
        0x4ab, 0x4ab, 0x4ad, 0x4ad, 0x4af, 0x4af, 0x4b1, 0x4b1,
        0x4b3, 0x4b3, 0x4b5, 0x4b5, 0x4b7, 0x4b7, 0x4b9, 0x4b9,
        0x4bb, 0x4bb, 0x4bd, 0x4bd, 0x4bf, 0x4bf, 0x4c2, 0x4c2,
        0x4c4, 0x4c4, 0x4c6, 0x4c6, 0x4c8, 0x4c8, 0x4ca, 0x4ca,
        0x4cc, 0x4cc, 0x4ce, 0x4cf, 0x4d1, 0x4d1, 0x4d3, 0x4d3,
        0x4d5, 0x4d5, 0x4d7, 0x4d7, 0x4d9, 0x4d9, 0x4db, 0x4db,
        0x4dd, 0x4dd, 0x4df, 0x4df, 0x4e1, 0x4e1, 0x4e3, 0x4e3,
        0x4e5, 0x4e5, 0x4e7, 0x4e7, 0x4e9, 0x4e9, 0x4eb, 0x4eb,
        0x4ed, 0x4ed, 0x4ef, 0x4ef, 0x4f1, 0x4f1, 0x4f3, 0x4f3,
        0x4f5, 0x4f5, 0x4f7, 0x4f7, 0x4f9, 0x4f9, 0x4fb, 0x4fb,
        0x4fd, 0x4fd, 0x4ff, 0x4ff, 0x501, 0x501, 0x503, 0x503,
        0x505, 0x505, 0x507, 0x507, 0x509, 0x509, 0x50b, 0x50b,
        0x50d, 0x50d, 0x50f, 0x50f, 0x511, 0x511, 0x513, 0x513,
        0x515, 0x515, 0x517, 0x517, 0x519, 0x519, 0x51b, 0x51b,
        0x51d, 0x51d, 0x51f, 0x51f, 0x521, 0x521, 0x523, 0x523,
        0x525, 0x525, 0x527, 0x527, 0x529, 0x529, 0x52b, 0x52b,
        0x52d, 0x52d, 0x52f, 0x52f, 0x560, 0x588, 0x10d0, 0x10fa,
        0x10fc, 0x10ff, 0x13f8, 0x13fd, 0x1c80, 0x1c88, 0x1c8a, 0x1c8a,
        0x1d00, 0x1dbf, 0x1e01, 0x1e01, 0x1e03, 0x1e03, 0x1e05, 0x1e05,
        0x1e07, 0x1e07, 0x1e09, 0x1e09, 0x1e0b, 0x1e0b, 0x1e0d, 0x1e0d,
        0x1e0f, 0x1e0f, 0x1e11, 0x1e11, 0x1e13, 0x1e13, 0x1e15, 0x1e15,
        0x1e17, 0x1e17, 0x1e19, 0x1e19, 0x1e1b, 0x1e1b, 0x1e1d, 0x1e1d,
        0x1e1f, 0x1e1f, 0x1e21, 0x1e21, 0x1e23, 0x1e23, 0x1e25, 0x1e25,
        0x1e27, 0x1e27, 0x1e29, 0x1e29, 0x1e2b, 0x1e2b, 0x1e2d, 0x1e2d,
        0x1e2f, 0x1e2f, 0x1e31, 0x1e31, 0x1e33, 0x1e33, 0x1e35, 0x1e35,
        0x1e37, 0x1e37, 0x1e39, 0x1e39, 0x1e3b, 0x1e3b, 0x1e3d, 0x1e3d,
        0x1e3f, 0x1e3f, 0x1e41, 0x1e41, 0x1e43, 0x1e43, 0x1e45, 0x1e45,
        0x1e47, 0x1e47, 0x1e49, 0x1e49, 0x1e4b, 0x1e4b, 0x1e4d, 0x1e4d,
        0x1e4f, 0x1e4f, 0x1e51, 0x1e51, 0x1e53, 0x1e53, 0x1e55, 0x1e55,
        0x1e57, 0x1e57, 0x1e59, 0x1e59, 0x1e5b, 0x1e5b, 0x1e5d, 0x1e5d,
        0x1e5f, 0x1e5f, 0x1e61, 0x1e61, 0x1e63, 0x1e63, 0x1e65, 0x1e65,
        0x1e67, 0x1e67, 0x1e69, 0x1e69, 0x1e6b, 0x1e6b, 0x1e6d, 0x1e6d,
        0x1e6f, 0x1e6f, 0x1e71, 0x1e71, 0x1e73, 0x1e73, 0x1e75, 0x1e75,
        0x1e77, 0x1e77, 0x1e79, 0x1e79, 0x1e7b, 0x1e7b, 0x1e7d, 0x1e7d,
        0x1e7f, 0x1e7f, 0x1e81, 0x1e81, 0x1e83, 0x1e83, 0x1e85, 0x1e85,
        0x1e87, 0x1e87, 0x1e89, 0x1e89, 0x1e8b, 0x1e8b, 0x1e8d, 0x1e8d,
        0x1e8f, 0x1e8f, 0x1e91, 0x1e91, 0x1e93, 0x1e93, 0x1e95, 0x1e9d,
        0x1e9f, 0x1e9f, 0x1ea1, 0x1ea1, 0x1ea3, 0x1ea3, 0x1ea5, 0x1ea5,
        0x1ea7, 0x1ea7, 0x1ea9, 0x1ea9, 0x1eab, 0x1eab, 0x1ead, 0x1ead,
        0x1eaf, 0x1eaf, 0x1eb1, 0x1eb1, 0x1eb3, 0x1eb3, 0x1eb5, 0x1eb5,
        0x1eb7, 0x1eb7, 0x1eb9, 0x1eb9, 0x1ebb, 0x1ebb, 0x1ebd, 0x1ebd,
        0x1ebf, 0x1ebf, 0x1ec1, 0x1ec1, 0x1ec3, 0x1ec3, 0x1ec5, 0x1ec5,
        0x1ec7, 0x1ec7, 0x1ec9, 0x1ec9, 0x1ecb, 0x1ecb, 0x1ecd, 0x1ecd,
        0x1ecf, 0x1ecf, 0x1ed1, 0x1ed1, 0x1ed3, 0x1ed3, 0x1ed5, 0x1ed5,
        0x1ed7, 0x1ed7, 0x1ed9, 0x1ed9, 0x1edb, 0x1edb, 0x1edd, 0x1edd,
        0x1edf, 0x1edf, 0x1ee1, 0x1ee1, 0x1ee3, 0x1ee3, 0x1ee5, 0x1ee5,
        0x1ee7, 0x1ee7, 0x1ee9, 0x1ee9, 0x1eeb, 0x1eeb, 0x1eed, 0x1eed,
        0x1eef, 0x1eef, 0x1ef1, 0x1ef1, 0x1ef3, 0x1ef3, 0x1ef5, 0x1ef5,
        0x1ef7, 0x1ef7, 0x1ef9, 0x1ef9, 0x1efb, 0x1efb, 0x1efd, 0x1efd,
        0x1eff, 0x1f07, 0x1f10, 0x1f15, 0x1f20, 0x1f27, 0x1f30, 0x1f37,
        0x1f40, 0x1f45, 0x1f50, 0x1f57, 0x1f60, 0x1f67, 0x1f70, 0x1f7d,
        0x1f80, 0x1f87, 0x1f90, 0x1f97, 0x1fa0, 0x1fa7, 0x1fb0, 0x1fb4,
        0x1fb6, 0x1fb7, 0x1fbe, 0x1fbe, 0x1fc2, 0x1fc4, 0x1fc6, 0x1fc7,
        0x1fd0, 0x1fd3, 0x1fd6, 0x1fd7, 0x1fe0, 0x1fe7, 0x1ff2, 0x1ff4,
        0x1ff6, 0x1ff7, 0x2071, 0x2071, 0x207f, 0x207f, 0x2090, 0x209c,
        0x210a, 0x210a, 0x210e, 0x210f, 0x2113, 0x2113, 0x212f, 0x212f,
        0x2134, 0x2134, 0x2139, 0x2139, 0x213c, 0x213d, 0x2146, 0x2149,
        0x214e, 0x214e, 0x2170, 0x217f, 0x2184, 0x2184, 0x24d0, 0x24e9,
        0x2c30, 0x2c5f, 0x2c61, 0x2c61, 0x2c65, 0x2c66, 0x2c68, 0x2c68,
        0x2c6a, 0x2c6a, 0x2c6c, 0x2c6c, 0x2c71, 0x2c71, 0x2c73, 0x2c74,
        0x2c76, 0x2c7d, 0x2c81, 0x2c81, 0x2c83, 0x2c83, 0x2c85, 0x2c85,
        0x2c87, 0x2c87, 0x2c89, 0x2c89, 0x2c8b, 0x2c8b, 0x2c8d, 0x2c8d,
        0x2c8f, 0x2c8f, 0x2c91, 0x2c91, 0x2c93, 0x2c93, 0x2c95, 0x2c95,
        0x2c97, 0x2c97, 0x2c99, 0x2c99, 0x2c9b, 0x2c9b, 0x2c9d, 0x2c9d,
        0x2c9f, 0x2c9f, 0x2ca1, 0x2ca1, 0x2ca3, 0x2ca3, 0x2ca5, 0x2ca5,
        0x2ca7, 0x2ca7, 0x2ca9, 0x2ca9, 0x2cab, 0x2cab, 0x2cad, 0x2cad,
        0x2caf, 0x2caf, 0x2cb1, 0x2cb1, 0x2cb3, 0x2cb3, 0x2cb5, 0x2cb5,
        0x2cb7, 0x2cb7, 0x2cb9, 0x2cb9, 0x2cbb, 0x2cbb, 0x2cbd, 0x2cbd,
        0x2cbf, 0x2cbf, 0x2cc1, 0x2cc1, 0x2cc3, 0x2cc3, 0x2cc5, 0x2cc5,
        0x2cc7, 0x2cc7, 0x2cc9, 0x2cc9, 0x2ccb, 0x2ccb, 0x2ccd, 0x2ccd,
        0x2ccf, 0x2ccf, 0x2cd1, 0x2cd1, 0x2cd3, 0x2cd3, 0x2cd5, 0x2cd5,
        0x2cd7, 0x2cd7, 0x2cd9, 0x2cd9, 0x2cdb, 0x2cdb, 0x2cdd, 0x2cdd,
        0x2cdf, 0x2cdf, 0x2ce1, 0x2ce1, 0x2ce3, 0x2ce4, 0x2cec, 0x2cec,
        0x2cee, 0x2cee, 0x2cf3, 0x2cf3, 0x2d00, 0x2d25, 0x2d27, 0x2d27,
        0x2d2d, 0x2d2d, 0xa641, 0xa641, 0xa643, 0xa643, 0xa645, 0xa645,
        0xa647, 0xa647, 0xa649, 0xa649, 0xa64b, 0xa64b, 0xa64d, 0xa64d,
        0xa64f, 0xa64f, 0xa651, 0xa651, 0xa653, 0xa653, 0xa655, 0xa655,
        0xa657, 0xa657, 0xa659, 0xa659, 0xa65b, 0xa65b, 0xa65d, 0xa65d,
        0xa65f, 0xa65f, 0xa661, 0xa661, 0xa663, 0xa663, 0xa665, 0xa665,
        0xa667, 0xa667, 0xa669, 0xa669, 0xa66b, 0xa66b, 0xa66d, 0xa66d,
        0xa681, 0xa681, 0xa683, 0xa683, 0xa685, 0xa685, 0xa687, 0xa687,
        0xa689, 0xa689, 0xa68b, 0xa68b, 0xa68d, 0xa68d, 0xa68f, 0xa68f,
        0xa691, 0xa691, 0xa693, 0xa693, 0xa695, 0xa695, 0xa697, 0xa697,
        0xa699, 0xa699, 0xa69b, 0xa69d, 0xa723, 0xa723, 0xa725, 0xa725,
        0xa727, 0xa727, 0xa729, 0xa729, 0xa72b, 0xa72b, 0xa72d, 0xa72d,
        0xa72f, 0xa731, 0xa733, 0xa733, 0xa735, 0xa735, 0xa737, 0xa737,
        0xa739, 0xa739, 0xa73b, 0xa73b, 0xa73d, 0xa73d, 0xa73f, 0xa73f,
        0xa741, 0xa741, 0xa743, 0xa743, 0xa745, 0xa745, 0xa747, 0xa747,
        0xa749, 0xa749, 0xa74b, 0xa74b, 0xa74d, 0xa74d, 0xa74f, 0xa74f,
        0xa751, 0xa751, 0xa753, 0xa753, 0xa755, 0xa755, 0xa757, 0xa757,
        0xa759, 0xa759, 0xa75b, 0xa75b, 0xa75d, 0xa75d, 0xa75f, 0xa75f,
        0xa761, 0xa761, 0xa763, 0xa763, 0xa765, 0xa765, 0xa767, 0xa767,
        0xa769, 0xa769, 0xa76b, 0xa76b, 0xa76d, 0xa76d, 0xa76f, 0xa778,
        0xa77a, 0xa77a, 0xa77c, 0xa77c, 0xa77f, 0xa77f, 0xa781, 0xa781,
        0xa783, 0xa783, 0xa785, 0xa785, 0xa787, 0xa787, 0xa78c, 0xa78c,
        0xa78e, 0xa78e, 0xa791, 0xa791, 0xa793, 0xa795, 0xa797, 0xa797,
        0xa799, 0xa799, 0xa79b, 0xa79b, 0xa79d, 0xa79d, 0xa79f, 0xa79f,
        0xa7a1, 0xa7a1, 0xa7a3, 0xa7a3, 0xa7a5, 0xa7a5, 0xa7a7, 0xa7a7,
        0xa7a9, 0xa7a9, 0xa7af, 0xa7af, 0xa7b5, 0xa7b5, 0xa7b7, 0xa7b7,
        0xa7b9, 0xa7b9, 0xa7bb, 0xa7bb, 0xa7bd, 0xa7bd, 0xa7bf, 0xa7bf,
        0xa7c1, 0xa7c1, 0xa7c3, 0xa7c3, 0xa7c8, 0xa7c8, 0xa7ca, 0xa7ca,
        0xa7cd, 0xa7cd, 0xa7d1, 0xa7d1, 0xa7d3, 0xa7d3, 0xa7d5, 0xa7d5,
        0xa7d7, 0xa7d7, 0xa7d9, 0xa7d9, 0xa7db, 0xa7db, 0xa7f2, 0xa7f4,
        0xa7f6, 0xa7f6, 0xa7f8, 0xa7fa, 0xab30, 0xab5a, 0xab5c, 0xab69,
        0xab70, 0xabbf, 0xfb00, 0xfb06, 0xfb13, 0xfb17, 0xff41, 0xff5a,
        0x10428, 0x1044f, 0x104d8, 0x104fb, 0x10597, 0x105a1, 0x105a3, 0x105b1,
        0x105b3, 0x105b9, 0x105bb, 0x105bc, 0x10780, 0x10780, 0x10783, 0x10785,
        0x10787, 0x107b0, 0x107b2, 0x107ba, 0x10cc0, 0x10cf2, 0x10d70, 0x10d85,
        0x118c0, 0x118df, 0x16e60, 0x16e7f, 0x1d41a, 0x1d433, 0x1d44e, 0x1d454,
        0x1d456, 0x1d467, 0x1d482, 0x1d49b, 0x1d4b6, 0x1d4b9, 0x1d4bb, 0x1d4bb,
        0x1d4bd, 0x1d4c3, 0x1d4c5, 0x1d4cf, 0x1d4ea, 0x1d503, 0x1d51e, 0x1d537,
        0x1d552, 0x1d56b, 0x1d586, 0x1d59f, 0x1d5ba, 0x1d5d3, 0x1d5ee, 0x1d607,
        0x1d622, 0x1d63b, 0x1d656, 0x1d66f, 0x1d68a, 0x1d6a5, 0x1d6c2, 0x1d6da,
        0x1d6dc, 0x1d6e1, 0x1d6fc, 0x1d714, 0x1d716, 0x1d71b, 0x1d736, 0x1d74e,
        0x1d750, 0x1d755, 0x1d770, 0x1d788, 0x1d78a, 0x1d78f, 0x1d7aa, 0x1d7c2,
        0x1d7c4, 0x1d7c9, 0x1d7cb, 0x1d7cb, 0x1df00, 0x1df09, 0x1df0b, 0x1df1e,
        0x1df25, 0x1df2a, 0x1e030, 0x1e06d, 0x1e922, 0x1e943,
    };
    *n = (uint32_t)(sizeof t / sizeof t[0]);
    return t;
}

static const uint32_t *al_uc_punct(uint32_t *n) {
    static const uint32_t t[] = {
        0x21, 0x2f, 0x3a, 0x40, 0x5b, 0x60, 0x7b, 0x7e,
        0xa1, 0xa9, 0xab, 0xac, 0xae, 0xb1, 0xb4, 0xb4,
        0xb6, 0xb8, 0xbb, 0xbb, 0xbf, 0xbf, 0xd7, 0xd7,
        0xf7, 0xf7, 0x2c2, 0x2c5, 0x2d2, 0x2df, 0x2e5, 0x2eb,
        0x2ed, 0x2ed, 0x2ef, 0x2ff, 0x375, 0x375, 0x37e, 0x37e,
        0x384, 0x385, 0x387, 0x387, 0x3f6, 0x3f6, 0x482, 0x482,
        0x55a, 0x55f, 0x589, 0x58a, 0x58d, 0x58f, 0x5be, 0x5be,
        0x5c0, 0x5c0, 0x5c3, 0x5c3, 0x5c6, 0x5c6, 0x5f3, 0x5f4,
        0x606, 0x60f, 0x61b, 0x61b, 0x61d, 0x61f, 0x66a, 0x66d,
        0x6d4, 0x6d4, 0x6de, 0x6de, 0x6e9, 0x6e9, 0x6fd, 0x6fe,
        0x700, 0x70d, 0x7f6, 0x7f9, 0x7fe, 0x7ff, 0x830, 0x83e,
        0x85e, 0x85e, 0x888, 0x888, 0x964, 0x965, 0x970, 0x970,
        0x9f2, 0x9f3, 0x9fa, 0x9fb, 0x9fd, 0x9fd, 0xa76, 0xa76,
        0xaf0, 0xaf1, 0xb70, 0xb70, 0xbf3, 0xbfa, 0xc77, 0xc77,
        0xc7f, 0xc7f, 0xc84, 0xc84, 0xd4f, 0xd4f, 0xd79, 0xd79,
        0xdf4, 0xdf4, 0xe3f, 0xe3f, 0xe4f, 0xe4f, 0xe5a, 0xe5b,
        0xf01, 0xf17, 0xf1a, 0xf1f, 0xf34, 0xf34, 0xf36, 0xf36,
        0xf38, 0xf38, 0xf3a, 0xf3d, 0xf85, 0xf85, 0xfbe, 0xfc5,
        0xfc7, 0xfcc, 0xfce, 0xfda, 0x104a, 0x104f, 0x109e, 0x109f,
        0x10fb, 0x10fb, 0x1360, 0x1368, 0x1390, 0x1399, 0x1400, 0x1400,
        0x166d, 0x166e, 0x169b, 0x169c, 0x16eb, 0x16ed, 0x1735, 0x1736,
        0x17d4, 0x17d6, 0x17d8, 0x17db, 0x1800, 0x180a, 0x1940, 0x1940,
        0x1944, 0x1945, 0x19de, 0x19ff, 0x1a1e, 0x1a1f, 0x1aa0, 0x1aa6,
        0x1aa8, 0x1aad, 0x1b4e, 0x1b4f, 0x1b5a, 0x1b6a, 0x1b74, 0x1b7f,
        0x1bfc, 0x1bff, 0x1c3b, 0x1c3f, 0x1c7e, 0x1c7f, 0x1cc0, 0x1cc7,
        0x1cd3, 0x1cd3, 0x1fbd, 0x1fbd, 0x1fbf, 0x1fc1, 0x1fcd, 0x1fcf,
        0x1fdd, 0x1fdf, 0x1fed, 0x1fef, 0x1ffd, 0x1ffe, 0x2010, 0x2027,
        0x2030, 0x205e, 0x207a, 0x207e, 0x208a, 0x208e, 0x20a0, 0x20c0,
        0x2100, 0x2101, 0x2103, 0x2106, 0x2108, 0x2109, 0x2114, 0x2114,
        0x2116, 0x2118, 0x211e, 0x2123, 0x2125, 0x2125, 0x2127, 0x2127,
        0x2129, 0x2129, 0x212e, 0x212e, 0x213a, 0x213b, 0x2140, 0x2144,
        0x214a, 0x214d, 0x214f, 0x214f, 0x218a, 0x218b, 0x2190, 0x2429,
        0x2440, 0x244a, 0x249c, 0x24e9, 0x2500, 0x2775, 0x2794, 0x2b73,
        0x2b76, 0x2b95, 0x2b97, 0x2bff, 0x2ce5, 0x2cea, 0x2cf9, 0x2cfc,
        0x2cfe, 0x2cff, 0x2d70, 0x2d70, 0x2e00, 0x2e2e, 0x2e30, 0x2e5d,
        0x2e80, 0x2e99, 0x2e9b, 0x2ef3, 0x2f00, 0x2fd5, 0x2ff0, 0x2fff,
        0x3001, 0x3004, 0x3008, 0x3020, 0x3030, 0x3030, 0x3036, 0x3037,
        0x303d, 0x303f, 0x309b, 0x309c, 0x30a0, 0x30a0, 0x30fb, 0x30fb,
        0x3190, 0x3191, 0x3196, 0x319f, 0x31c0, 0x31e5, 0x31ef, 0x31ef,
        0x3200, 0x321e, 0x322a, 0x3247, 0x3250, 0x3250, 0x3260, 0x327f,
        0x328a, 0x32b0, 0x32c0, 0x33ff, 0x4dc0, 0x4dff, 0xa490, 0xa4c6,
        0xa4fe, 0xa4ff, 0xa60d, 0xa60f, 0xa673, 0xa673, 0xa67e, 0xa67e,
        0xa6f2, 0xa6f7, 0xa700, 0xa716, 0xa720, 0xa721, 0xa789, 0xa78a,
        0xa828, 0xa82b, 0xa836, 0xa839, 0xa874, 0xa877, 0xa8ce, 0xa8cf,
        0xa8f8, 0xa8fa, 0xa8fc, 0xa8fc, 0xa92e, 0xa92f, 0xa95f, 0xa95f,
        0xa9c1, 0xa9cd, 0xa9de, 0xa9df, 0xaa5c, 0xaa5f, 0xaa77, 0xaa79,
        0xaade, 0xaadf, 0xaaf0, 0xaaf1, 0xab5b, 0xab5b, 0xab6a, 0xab6b,
        0xabeb, 0xabeb, 0xfb29, 0xfb29, 0xfbb2, 0xfbc2, 0xfd3e, 0xfd4f,
        0xfdcf, 0xfdcf, 0xfdfc, 0xfdff, 0xfe10, 0xfe19, 0xfe30, 0xfe52,
        0xfe54, 0xfe66, 0xfe68, 0xfe6b, 0xff01, 0xff0f, 0xff1a, 0xff20,
        0xff3b, 0xff40, 0xff5b, 0xff65, 0xffe0, 0xffe6, 0xffe8, 0xffee,
        0xfffc, 0xfffd, 0x10100, 0x10102, 0x10137, 0x1013f, 0x10179, 0x10189,
        0x1018c, 0x1018e, 0x10190, 0x1019c, 0x101a0, 0x101a0, 0x101d0, 0x101fc,
        0x1039f, 0x1039f, 0x103d0, 0x103d0, 0x1056f, 0x1056f, 0x10857, 0x10857,
        0x10877, 0x10878, 0x1091f, 0x1091f, 0x1093f, 0x1093f, 0x10a50, 0x10a58,
        0x10a7f, 0x10a7f, 0x10ac8, 0x10ac8, 0x10af0, 0x10af6, 0x10b39, 0x10b3f,
        0x10b99, 0x10b9c, 0x10d6e, 0x10d6e, 0x10d8e, 0x10d8f, 0x10ead, 0x10ead,
        0x10f55, 0x10f59, 0x10f86, 0x10f89, 0x11047, 0x1104d, 0x110bb, 0x110bc,
        0x110be, 0x110c1, 0x11140, 0x11143, 0x11174, 0x11175, 0x111c5, 0x111c8,
        0x111cd, 0x111cd, 0x111db, 0x111db, 0x111dd, 0x111df, 0x11238, 0x1123d,
        0x112a9, 0x112a9, 0x113d4, 0x113d5, 0x113d7, 0x113d8, 0x1144b, 0x1144f,
        0x1145a, 0x1145b, 0x1145d, 0x1145d, 0x114c6, 0x114c6, 0x115c1, 0x115d7,
        0x11641, 0x11643, 0x11660, 0x1166c, 0x116b9, 0x116b9, 0x1173c, 0x1173f,
        0x1183b, 0x1183b, 0x11944, 0x11946, 0x119e2, 0x119e2, 0x11a3f, 0x11a46,
        0x11a9a, 0x11a9c, 0x11a9e, 0x11aa2, 0x11b00, 0x11b09, 0x11be1, 0x11be1,
        0x11c41, 0x11c45, 0x11c70, 0x11c71, 0x11ef7, 0x11ef8, 0x11f43, 0x11f4f,
        0x11fd5, 0x11ff1, 0x11fff, 0x11fff, 0x12470, 0x12474, 0x12ff1, 0x12ff2,
        0x16a6e, 0x16a6f, 0x16af5, 0x16af5, 0x16b37, 0x16b3f, 0x16b44, 0x16b45,
        0x16d6d, 0x16d6f, 0x16e97, 0x16e9a, 0x16fe2, 0x16fe2, 0x1bc9c, 0x1bc9c,
        0x1bc9f, 0x1bc9f, 0x1cc00, 0x1ccef, 0x1cd00, 0x1ceb3, 0x1cf50, 0x1cfc3,
        0x1d000, 0x1d0f5, 0x1d100, 0x1d126, 0x1d129, 0x1d164, 0x1d16a, 0x1d16c,
        0x1d183, 0x1d184, 0x1d18c, 0x1d1a9, 0x1d1ae, 0x1d1ea, 0x1d200, 0x1d241,
        0x1d245, 0x1d245, 0x1d300, 0x1d356, 0x1d6c1, 0x1d6c1, 0x1d6db, 0x1d6db,
        0x1d6fb, 0x1d6fb, 0x1d715, 0x1d715, 0x1d735, 0x1d735, 0x1d74f, 0x1d74f,
        0x1d76f, 0x1d76f, 0x1d789, 0x1d789, 0x1d7a9, 0x1d7a9, 0x1d7c3, 0x1d7c3,
        0x1d800, 0x1d9ff, 0x1da37, 0x1da3a, 0x1da6d, 0x1da74, 0x1da76, 0x1da83,
        0x1da85, 0x1da8b, 0x1e14f, 0x1e14f, 0x1e2ff, 0x1e2ff, 0x1e5ff, 0x1e5ff,
        0x1e95e, 0x1e95f, 0x1ecac, 0x1ecac, 0x1ecb0, 0x1ecb0, 0x1ed2e, 0x1ed2e,
        0x1eef0, 0x1eef1, 0x1f000, 0x1f02b, 0x1f030, 0x1f093, 0x1f0a0, 0x1f0ae,
        0x1f0b1, 0x1f0bf, 0x1f0c1, 0x1f0cf, 0x1f0d1, 0x1f0f5, 0x1f10d, 0x1f1ad,
        0x1f1e6, 0x1f202, 0x1f210, 0x1f23b, 0x1f240, 0x1f248, 0x1f250, 0x1f251,
        0x1f260, 0x1f265, 0x1f300, 0x1f6d7, 0x1f6dc, 0x1f6ec, 0x1f6f0, 0x1f6fc,
        0x1f700, 0x1f776, 0x1f77b, 0x1f7d9, 0x1f7e0, 0x1f7eb, 0x1f7f0, 0x1f7f0,
        0x1f800, 0x1f80b, 0x1f810, 0x1f847, 0x1f850, 0x1f859, 0x1f860, 0x1f887,
        0x1f890, 0x1f8ad, 0x1f8b0, 0x1f8bb, 0x1f8c0, 0x1f8c1, 0x1f900, 0x1fa53,
        0x1fa60, 0x1fa6d, 0x1fa70, 0x1fa7c, 0x1fa80, 0x1fa89, 0x1fa8f, 0x1fac6,
        0x1face, 0x1fadc, 0x1fadf, 0x1fae9, 0x1faf0, 0x1faf8, 0x1fb00, 0x1fb92,
        0x1fb94, 0x1fbef,
    };
    *n = (uint32_t)(sizeof t / sizeof t[0]);
    return t;
}

static const uint32_t *al_uc_space(uint32_t *n) {
    static const uint32_t t[] = {
        0x9, 0xd, 0x20, 0x20, 0x85, 0x85, 0xa0, 0xa0,
        0x1680, 0x1680, 0x2000, 0x200a, 0x2028, 0x2029, 0x202f, 0x202f,
        0x205f, 0x205f, 0x3000, 0x3000,
    };
    *n = (uint32_t)(sizeof t / sizeof t[0]);
    return t;
}

static const uint32_t *al_uc_to_upper(uint32_t *n) {
    static const uint32_t t[] = {
        0x61, 0x7a, (uint32_t)-0x20, 0x1, 0xb5, 0xb5, 0x2e7, 0x1,
        0xe0, 0xf6, (uint32_t)-0x20, 0x1, 0xf8, 0xfe, (uint32_t)-0x20, 0x1,
        0xff, 0xff, 0x79, 0x1, 0x101, 0x12f, (uint32_t)-0x1, 0x2,
        0x131, 0x131, (uint32_t)-0xe8, 0x1, 0x133, 0x137, (uint32_t)-0x1, 0x2,
        0x13a, 0x148, (uint32_t)-0x1, 0x2, 0x14b, 0x177, (uint32_t)-0x1, 0x2,
        0x17a, 0x17e, (uint32_t)-0x1, 0x2, 0x17f, 0x17f, (uint32_t)-0x12c, 0x1,
        0x180, 0x180, 0xc3, 0x1, 0x183, 0x185, (uint32_t)-0x1, 0x2,
        0x188, 0x188, (uint32_t)-0x1, 0x1, 0x18c, 0x18c, (uint32_t)-0x1, 0x1,
        0x192, 0x192, (uint32_t)-0x1, 0x1, 0x195, 0x195, 0x61, 0x1,
        0x199, 0x199, (uint32_t)-0x1, 0x1, 0x19a, 0x19a, 0xa3, 0x1,
        0x19b, 0x19b, 0xa641, 0x1, 0x19e, 0x19e, 0x82, 0x1,
        0x1a1, 0x1a5, (uint32_t)-0x1, 0x2, 0x1a8, 0x1a8, (uint32_t)-0x1, 0x1,
        0x1ad, 0x1ad, (uint32_t)-0x1, 0x1, 0x1b0, 0x1b0, (uint32_t)-0x1, 0x1,
        0x1b4, 0x1b6, (uint32_t)-0x1, 0x2, 0x1b9, 0x1b9, (uint32_t)-0x1, 0x1,
        0x1bd, 0x1bd, (uint32_t)-0x1, 0x1, 0x1bf, 0x1bf, 0x38, 0x1,
        0x1c5, 0x1c5, (uint32_t)-0x1, 0x1, 0x1c6, 0x1c6, (uint32_t)-0x2, 0x1,
        0x1c8, 0x1c8, (uint32_t)-0x1, 0x1, 0x1c9, 0x1c9, (uint32_t)-0x2, 0x1,
        0x1cb, 0x1cb, (uint32_t)-0x1, 0x1, 0x1cc, 0x1cc, (uint32_t)-0x2, 0x1,
        0x1ce, 0x1dc, (uint32_t)-0x1, 0x2, 0x1dd, 0x1dd, (uint32_t)-0x4f, 0x1,
        0x1df, 0x1ef, (uint32_t)-0x1, 0x2, 0x1f2, 0x1f2, (uint32_t)-0x1, 0x1,
        0x1f3, 0x1f3, (uint32_t)-0x2, 0x1, 0x1f5, 0x1f5, (uint32_t)-0x1, 0x1,
        0x1f9, 0x21f, (uint32_t)-0x1, 0x2, 0x223, 0x233, (uint32_t)-0x1, 0x2,
        0x23c, 0x23c, (uint32_t)-0x1, 0x1, 0x23f, 0x240, 0x2a3f, 0x1,
        0x242, 0x242, (uint32_t)-0x1, 0x1, 0x247, 0x24f, (uint32_t)-0x1, 0x2,
        0x250, 0x250, 0x2a1f, 0x1, 0x251, 0x251, 0x2a1c, 0x1,
        0x252, 0x252, 0x2a1e, 0x1, 0x253, 0x253, (uint32_t)-0xd2, 0x1,
        0x254, 0x254, (uint32_t)-0xce, 0x1, 0x256, 0x257, (uint32_t)-0xcd, 0x1,
        0x259, 0x259, (uint32_t)-0xca, 0x1, 0x25b, 0x25b, (uint32_t)-0xcb, 0x1,
        0x25c, 0x25c, 0xa54f, 0x1, 0x260, 0x260, (uint32_t)-0xcd, 0x1,
        0x261, 0x261, 0xa54b, 0x1, 0x263, 0x263, (uint32_t)-0xcf, 0x1,
        0x264, 0x264, 0xa567, 0x1, 0x265, 0x265, 0xa528, 0x1,
        0x266, 0x266, 0xa544, 0x1, 0x268, 0x268, (uint32_t)-0xd1, 0x1,
        0x269, 0x269, (uint32_t)-0xd3, 0x1, 0x26a, 0x26a, 0xa544, 0x1,
        0x26b, 0x26b, 0x29f7, 0x1, 0x26c, 0x26c, 0xa541, 0x1,
        0x26f, 0x26f, (uint32_t)-0xd3, 0x1, 0x271, 0x271, 0x29fd, 0x1,
        0x272, 0x272, (uint32_t)-0xd5, 0x1, 0x275, 0x275, (uint32_t)-0xd6, 0x1,
        0x27d, 0x27d, 0x29e7, 0x1, 0x280, 0x280, (uint32_t)-0xda, 0x1,
        0x282, 0x282, 0xa543, 0x1, 0x283, 0x283, (uint32_t)-0xda, 0x1,
        0x287, 0x287, 0xa52a, 0x1, 0x288, 0x288, (uint32_t)-0xda, 0x1,
        0x289, 0x289, (uint32_t)-0x45, 0x1, 0x28a, 0x28b, (uint32_t)-0xd9, 0x1,
        0x28c, 0x28c, (uint32_t)-0x47, 0x1, 0x292, 0x292, (uint32_t)-0xdb, 0x1,
        0x29d, 0x29d, 0xa515, 0x1, 0x29e, 0x29e, 0xa512, 0x1,
        0x345, 0x345, 0x54, 0x1, 0x371, 0x373, (uint32_t)-0x1, 0x2,
        0x377, 0x377, (uint32_t)-0x1, 0x1, 0x37b, 0x37d, 0x82, 0x1,
        0x3ac, 0x3ac, (uint32_t)-0x26, 0x1, 0x3ad, 0x3af, (uint32_t)-0x25, 0x1,
        0x3b1, 0x3c1, (uint32_t)-0x20, 0x1, 0x3c2, 0x3c2, (uint32_t)-0x1f, 0x1,
        0x3c3, 0x3cb, (uint32_t)-0x20, 0x1, 0x3cc, 0x3cc, (uint32_t)-0x40, 0x1,
        0x3cd, 0x3ce, (uint32_t)-0x3f, 0x1, 0x3d0, 0x3d0, (uint32_t)-0x3e, 0x1,
        0x3d1, 0x3d1, (uint32_t)-0x39, 0x1, 0x3d5, 0x3d5, (uint32_t)-0x2f, 0x1,
        0x3d6, 0x3d6, (uint32_t)-0x36, 0x1, 0x3d7, 0x3d7, (uint32_t)-0x8, 0x1,
        0x3d9, 0x3ef, (uint32_t)-0x1, 0x2, 0x3f0, 0x3f0, (uint32_t)-0x56, 0x1,
        0x3f1, 0x3f1, (uint32_t)-0x50, 0x1, 0x3f2, 0x3f2, 0x7, 0x1,
        0x3f3, 0x3f3, (uint32_t)-0x74, 0x1, 0x3f5, 0x3f5, (uint32_t)-0x60, 0x1,
        0x3f8, 0x3f8, (uint32_t)-0x1, 0x1, 0x3fb, 0x3fb, (uint32_t)-0x1, 0x1,
        0x430, 0x44f, (uint32_t)-0x20, 0x1, 0x450, 0x45f, (uint32_t)-0x50, 0x1,
        0x461, 0x481, (uint32_t)-0x1, 0x2, 0x48b, 0x4bf, (uint32_t)-0x1, 0x2,
        0x4c2, 0x4ce, (uint32_t)-0x1, 0x2, 0x4cf, 0x4cf, (uint32_t)-0xf, 0x1,
        0x4d1, 0x52f, (uint32_t)-0x1, 0x2, 0x561, 0x586, (uint32_t)-0x30, 0x1,
        0x10d0, 0x10fa, 0xbc0, 0x1, 0x10fd, 0x10ff, 0xbc0, 0x1,
        0x13f8, 0x13fd, (uint32_t)-0x8, 0x1, 0x1c80, 0x1c80, (uint32_t)-0x186e, 0x1,
        0x1c81, 0x1c81, (uint32_t)-0x186d, 0x1, 0x1c82, 0x1c82, (uint32_t)-0x1864, 0x1,
        0x1c83, 0x1c84, (uint32_t)-0x1862, 0x1, 0x1c85, 0x1c85, (uint32_t)-0x1863, 0x1,
        0x1c86, 0x1c86, (uint32_t)-0x185c, 0x1, 0x1c87, 0x1c87, (uint32_t)-0x1825, 0x1,
        0x1c88, 0x1c88, 0x89c2, 0x1, 0x1c8a, 0x1c8a, (uint32_t)-0x1, 0x1,
        0x1d79, 0x1d79, 0x8a04, 0x1, 0x1d7d, 0x1d7d, 0xee6, 0x1,
        0x1d8e, 0x1d8e, 0x8a38, 0x1, 0x1e01, 0x1e95, (uint32_t)-0x1, 0x2,
        0x1e9b, 0x1e9b, (uint32_t)-0x3b, 0x1, 0x1ea1, 0x1eff, (uint32_t)-0x1, 0x2,
        0x1f00, 0x1f07, 0x8, 0x1, 0x1f10, 0x1f15, 0x8, 0x1,
        0x1f20, 0x1f27, 0x8, 0x1, 0x1f30, 0x1f37, 0x8, 0x1,
        0x1f40, 0x1f45, 0x8, 0x1, 0x1f51, 0x1f57, 0x8, 0x2,
        0x1f60, 0x1f67, 0x8, 0x1, 0x1f70, 0x1f71, 0x4a, 0x1,
        0x1f72, 0x1f75, 0x56, 0x1, 0x1f76, 0x1f77, 0x64, 0x1,
        0x1f78, 0x1f79, 0x80, 0x1, 0x1f7a, 0x1f7b, 0x70, 0x1,
        0x1f7c, 0x1f7d, 0x7e, 0x1, 0x1f80, 0x1f87, 0x8, 0x1,
        0x1f90, 0x1f97, 0x8, 0x1, 0x1fa0, 0x1fa7, 0x8, 0x1,
        0x1fb0, 0x1fb1, 0x8, 0x1, 0x1fb3, 0x1fb3, 0x9, 0x1,
        0x1fbe, 0x1fbe, (uint32_t)-0x1c25, 0x1, 0x1fc3, 0x1fc3, 0x9, 0x1,
        0x1fd0, 0x1fd1, 0x8, 0x1, 0x1fe0, 0x1fe1, 0x8, 0x1,
        0x1fe5, 0x1fe5, 0x7, 0x1, 0x1ff3, 0x1ff3, 0x9, 0x1,
        0x214e, 0x214e, (uint32_t)-0x1c, 0x1, 0x2170, 0x217f, (uint32_t)-0x10, 0x1,
        0x2184, 0x2184, (uint32_t)-0x1, 0x1, 0x24d0, 0x24e9, (uint32_t)-0x1a, 0x1,
        0x2c30, 0x2c5f, (uint32_t)-0x30, 0x1, 0x2c61, 0x2c61, (uint32_t)-0x1, 0x1,
        0x2c65, 0x2c65, (uint32_t)-0x2a2b, 0x1, 0x2c66, 0x2c66, (uint32_t)-0x2a28, 0x1,
        0x2c68, 0x2c6c, (uint32_t)-0x1, 0x2, 0x2c73, 0x2c73, (uint32_t)-0x1, 0x1,
        0x2c76, 0x2c76, (uint32_t)-0x1, 0x1, 0x2c81, 0x2ce3, (uint32_t)-0x1, 0x2,
        0x2cec, 0x2cee, (uint32_t)-0x1, 0x2, 0x2cf3, 0x2cf3, (uint32_t)-0x1, 0x1,
        0x2d00, 0x2d25, (uint32_t)-0x1c60, 0x1, 0x2d27, 0x2d27, (uint32_t)-0x1c60, 0x1,
        0x2d2d, 0x2d2d, (uint32_t)-0x1c60, 0x1, 0xa641, 0xa66d, (uint32_t)-0x1, 0x2,
        0xa681, 0xa69b, (uint32_t)-0x1, 0x2, 0xa723, 0xa72f, (uint32_t)-0x1, 0x2,
        0xa733, 0xa76f, (uint32_t)-0x1, 0x2, 0xa77a, 0xa77c, (uint32_t)-0x1, 0x2,
        0xa77f, 0xa787, (uint32_t)-0x1, 0x2, 0xa78c, 0xa78c, (uint32_t)-0x1, 0x1,
        0xa791, 0xa793, (uint32_t)-0x1, 0x2, 0xa794, 0xa794, 0x30, 0x1,
        0xa797, 0xa7a9, (uint32_t)-0x1, 0x2, 0xa7b5, 0xa7c3, (uint32_t)-0x1, 0x2,
        0xa7c8, 0xa7ca, (uint32_t)-0x1, 0x2, 0xa7cd, 0xa7cd, (uint32_t)-0x1, 0x1,
        0xa7d1, 0xa7d1, (uint32_t)-0x1, 0x1, 0xa7d7, 0xa7db, (uint32_t)-0x1, 0x2,
        0xa7f6, 0xa7f6, (uint32_t)-0x1, 0x1, 0xab53, 0xab53, (uint32_t)-0x3a0, 0x1,
        0xab70, 0xabbf, (uint32_t)-0x97d0, 0x1, 0xff41, 0xff5a, (uint32_t)-0x20, 0x1,
        0x10428, 0x1044f, (uint32_t)-0x28, 0x1, 0x104d8, 0x104fb, (uint32_t)-0x28, 0x1,
        0x10597, 0x105a1, (uint32_t)-0x27, 0x1, 0x105a3, 0x105b1, (uint32_t)-0x27, 0x1,
        0x105b3, 0x105b9, (uint32_t)-0x27, 0x1, 0x105bb, 0x105bc, (uint32_t)-0x27, 0x1,
        0x10cc0, 0x10cf2, (uint32_t)-0x40, 0x1, 0x10d70, 0x10d85, (uint32_t)-0x20, 0x1,
        0x118c0, 0x118df, (uint32_t)-0x20, 0x1, 0x16e60, 0x16e7f, (uint32_t)-0x20, 0x1,
        0x1e922, 0x1e943, (uint32_t)-0x22, 0x1,
    };
    *n = (uint32_t)(sizeof t / sizeof t[0]);
    return t;
}

static const uint32_t *al_uc_to_lower(uint32_t *n) {
    static const uint32_t t[] = {
        0x41, 0x5a, 0x20, 0x1, 0xc0, 0xd6, 0x20, 0x1,
        0xd8, 0xde, 0x20, 0x1, 0x100, 0x12e, 0x1, 0x2,
        0x130, 0x130, (uint32_t)-0xc7, 0x1, 0x132, 0x136, 0x1, 0x2,
        0x139, 0x147, 0x1, 0x2, 0x14a, 0x176, 0x1, 0x2,
        0x178, 0x178, (uint32_t)-0x79, 0x1, 0x179, 0x17d, 0x1, 0x2,
        0x181, 0x181, 0xd2, 0x1, 0x182, 0x184, 0x1, 0x2,
        0x186, 0x186, 0xce, 0x1, 0x187, 0x187, 0x1, 0x1,
        0x189, 0x18a, 0xcd, 0x1, 0x18b, 0x18b, 0x1, 0x1,
        0x18e, 0x18e, 0x4f, 0x1, 0x18f, 0x18f, 0xca, 0x1,
        0x190, 0x190, 0xcb, 0x1, 0x191, 0x191, 0x1, 0x1,
        0x193, 0x193, 0xcd, 0x1, 0x194, 0x194, 0xcf, 0x1,
        0x196, 0x196, 0xd3, 0x1, 0x197, 0x197, 0xd1, 0x1,
        0x198, 0x198, 0x1, 0x1, 0x19c, 0x19c, 0xd3, 0x1,
        0x19d, 0x19d, 0xd5, 0x1, 0x19f, 0x19f, 0xd6, 0x1,
        0x1a0, 0x1a4, 0x1, 0x2, 0x1a6, 0x1a6, 0xda, 0x1,
        0x1a7, 0x1a7, 0x1, 0x1, 0x1a9, 0x1a9, 0xda, 0x1,
        0x1ac, 0x1ac, 0x1, 0x1, 0x1ae, 0x1ae, 0xda, 0x1,
        0x1af, 0x1af, 0x1, 0x1, 0x1b1, 0x1b2, 0xd9, 0x1,
        0x1b3, 0x1b5, 0x1, 0x2, 0x1b7, 0x1b7, 0xdb, 0x1,
        0x1b8, 0x1b8, 0x1, 0x1, 0x1bc, 0x1bc, 0x1, 0x1,
        0x1c4, 0x1c4, 0x2, 0x1, 0x1c5, 0x1c5, 0x1, 0x1,
        0x1c7, 0x1c7, 0x2, 0x1, 0x1c8, 0x1c8, 0x1, 0x1,
        0x1ca, 0x1ca, 0x2, 0x1, 0x1cb, 0x1db, 0x1, 0x2,
        0x1de, 0x1ee, 0x1, 0x2, 0x1f1, 0x1f1, 0x2, 0x1,
        0x1f2, 0x1f4, 0x1, 0x2, 0x1f6, 0x1f6, (uint32_t)-0x61, 0x1,
        0x1f7, 0x1f7, (uint32_t)-0x38, 0x1, 0x1f8, 0x21e, 0x1, 0x2,
        0x220, 0x220, (uint32_t)-0x82, 0x1, 0x222, 0x232, 0x1, 0x2,
        0x23a, 0x23a, 0x2a2b, 0x1, 0x23b, 0x23b, 0x1, 0x1,
        0x23d, 0x23d, (uint32_t)-0xa3, 0x1, 0x23e, 0x23e, 0x2a28, 0x1,
        0x241, 0x241, 0x1, 0x1, 0x243, 0x243, (uint32_t)-0xc3, 0x1,
        0x244, 0x244, 0x45, 0x1, 0x245, 0x245, 0x47, 0x1,
        0x246, 0x24e, 0x1, 0x2, 0x370, 0x372, 0x1, 0x2,
        0x376, 0x376, 0x1, 0x1, 0x37f, 0x37f, 0x74, 0x1,
        0x386, 0x386, 0x26, 0x1, 0x388, 0x38a, 0x25, 0x1,
        0x38c, 0x38c, 0x40, 0x1, 0x38e, 0x38f, 0x3f, 0x1,
        0x391, 0x3a1, 0x20, 0x1, 0x3a3, 0x3ab, 0x20, 0x1,
        0x3cf, 0x3cf, 0x8, 0x1, 0x3d8, 0x3ee, 0x1, 0x2,
        0x3f4, 0x3f4, (uint32_t)-0x3c, 0x1, 0x3f7, 0x3f7, 0x1, 0x1,
        0x3f9, 0x3f9, (uint32_t)-0x7, 0x1, 0x3fa, 0x3fa, 0x1, 0x1,
        0x3fd, 0x3ff, (uint32_t)-0x82, 0x1, 0x400, 0x40f, 0x50, 0x1,
        0x410, 0x42f, 0x20, 0x1, 0x460, 0x480, 0x1, 0x2,
        0x48a, 0x4be, 0x1, 0x2, 0x4c0, 0x4c0, 0xf, 0x1,
        0x4c1, 0x4cd, 0x1, 0x2, 0x4d0, 0x52e, 0x1, 0x2,
        0x531, 0x556, 0x30, 0x1, 0x10a0, 0x10c5, 0x1c60, 0x1,
        0x10c7, 0x10c7, 0x1c60, 0x1, 0x10cd, 0x10cd, 0x1c60, 0x1,
        0x13a0, 0x13ef, 0x97d0, 0x1, 0x13f0, 0x13f5, 0x8, 0x1,
        0x1c89, 0x1c89, 0x1, 0x1, 0x1c90, 0x1cba, (uint32_t)-0xbc0, 0x1,
        0x1cbd, 0x1cbf, (uint32_t)-0xbc0, 0x1, 0x1e00, 0x1e94, 0x1, 0x2,
        0x1e9e, 0x1e9e, (uint32_t)-0x1dbf, 0x1, 0x1ea0, 0x1efe, 0x1, 0x2,
        0x1f08, 0x1f0f, (uint32_t)-0x8, 0x1, 0x1f18, 0x1f1d, (uint32_t)-0x8, 0x1,
        0x1f28, 0x1f2f, (uint32_t)-0x8, 0x1, 0x1f38, 0x1f3f, (uint32_t)-0x8, 0x1,
        0x1f48, 0x1f4d, (uint32_t)-0x8, 0x1, 0x1f59, 0x1f5f, (uint32_t)-0x8, 0x2,
        0x1f68, 0x1f6f, (uint32_t)-0x8, 0x1, 0x1f88, 0x1f8f, (uint32_t)-0x8, 0x1,
        0x1f98, 0x1f9f, (uint32_t)-0x8, 0x1, 0x1fa8, 0x1faf, (uint32_t)-0x8, 0x1,
        0x1fb8, 0x1fb9, (uint32_t)-0x8, 0x1, 0x1fba, 0x1fbb, (uint32_t)-0x4a, 0x1,
        0x1fbc, 0x1fbc, (uint32_t)-0x9, 0x1, 0x1fc8, 0x1fcb, (uint32_t)-0x56, 0x1,
        0x1fcc, 0x1fcc, (uint32_t)-0x9, 0x1, 0x1fd8, 0x1fd9, (uint32_t)-0x8, 0x1,
        0x1fda, 0x1fdb, (uint32_t)-0x64, 0x1, 0x1fe8, 0x1fe9, (uint32_t)-0x8, 0x1,
        0x1fea, 0x1feb, (uint32_t)-0x70, 0x1, 0x1fec, 0x1fec, (uint32_t)-0x7, 0x1,
        0x1ff8, 0x1ff9, (uint32_t)-0x80, 0x1, 0x1ffa, 0x1ffb, (uint32_t)-0x7e, 0x1,
        0x1ffc, 0x1ffc, (uint32_t)-0x9, 0x1, 0x2126, 0x2126, (uint32_t)-0x1d5d, 0x1,
        0x212a, 0x212a, (uint32_t)-0x20bf, 0x1, 0x212b, 0x212b, (uint32_t)-0x2046, 0x1,
        0x2132, 0x2132, 0x1c, 0x1, 0x2160, 0x216f, 0x10, 0x1,
        0x2183, 0x2183, 0x1, 0x1, 0x24b6, 0x24cf, 0x1a, 0x1,
        0x2c00, 0x2c2f, 0x30, 0x1, 0x2c60, 0x2c60, 0x1, 0x1,
        0x2c62, 0x2c62, (uint32_t)-0x29f7, 0x1, 0x2c63, 0x2c63, (uint32_t)-0xee6, 0x1,
        0x2c64, 0x2c64, (uint32_t)-0x29e7, 0x1, 0x2c67, 0x2c6b, 0x1, 0x2,
        0x2c6d, 0x2c6d, (uint32_t)-0x2a1c, 0x1, 0x2c6e, 0x2c6e, (uint32_t)-0x29fd, 0x1,
        0x2c6f, 0x2c6f, (uint32_t)-0x2a1f, 0x1, 0x2c70, 0x2c70, (uint32_t)-0x2a1e, 0x1,
        0x2c72, 0x2c72, 0x1, 0x1, 0x2c75, 0x2c75, 0x1, 0x1,
        0x2c7e, 0x2c7f, (uint32_t)-0x2a3f, 0x1, 0x2c80, 0x2ce2, 0x1, 0x2,
        0x2ceb, 0x2ced, 0x1, 0x2, 0x2cf2, 0x2cf2, 0x1, 0x1,
        0xa640, 0xa66c, 0x1, 0x2, 0xa680, 0xa69a, 0x1, 0x2,
        0xa722, 0xa72e, 0x1, 0x2, 0xa732, 0xa76e, 0x1, 0x2,
        0xa779, 0xa77b, 0x1, 0x2, 0xa77d, 0xa77d, (uint32_t)-0x8a04, 0x1,
        0xa77e, 0xa786, 0x1, 0x2, 0xa78b, 0xa78b, 0x1, 0x1,
        0xa78d, 0xa78d, (uint32_t)-0xa528, 0x1, 0xa790, 0xa792, 0x1, 0x2,
        0xa796, 0xa7a8, 0x1, 0x2, 0xa7aa, 0xa7aa, (uint32_t)-0xa544, 0x1,
        0xa7ab, 0xa7ab, (uint32_t)-0xa54f, 0x1, 0xa7ac, 0xa7ac, (uint32_t)-0xa54b, 0x1,
        0xa7ad, 0xa7ad, (uint32_t)-0xa541, 0x1, 0xa7ae, 0xa7ae, (uint32_t)-0xa544, 0x1,
        0xa7b0, 0xa7b0, (uint32_t)-0xa512, 0x1, 0xa7b1, 0xa7b1, (uint32_t)-0xa52a, 0x1,
        0xa7b2, 0xa7b2, (uint32_t)-0xa515, 0x1, 0xa7b3, 0xa7b3, 0x3a0, 0x1,
        0xa7b4, 0xa7c2, 0x1, 0x2, 0xa7c4, 0xa7c4, (uint32_t)-0x30, 0x1,
        0xa7c5, 0xa7c5, (uint32_t)-0xa543, 0x1, 0xa7c6, 0xa7c6, (uint32_t)-0x8a38, 0x1,
        0xa7c7, 0xa7c9, 0x1, 0x2, 0xa7cb, 0xa7cb, (uint32_t)-0xa567, 0x1,
        0xa7cc, 0xa7cc, 0x1, 0x1, 0xa7d0, 0xa7d0, 0x1, 0x1,
        0xa7d6, 0xa7da, 0x1, 0x2, 0xa7dc, 0xa7dc, (uint32_t)-0xa641, 0x1,
        0xa7f5, 0xa7f5, 0x1, 0x1, 0xff21, 0xff3a, 0x20, 0x1,
        0x10400, 0x10427, 0x28, 0x1, 0x104b0, 0x104d3, 0x28, 0x1,
        0x10570, 0x1057a, 0x27, 0x1, 0x1057c, 0x1058a, 0x27, 0x1,
        0x1058c, 0x10592, 0x27, 0x1, 0x10594, 0x10595, 0x27, 0x1,
        0x10c80, 0x10cb2, 0x40, 0x1, 0x10d50, 0x10d65, 0x20, 0x1,
        0x118a0, 0x118bf, 0x20, 0x1, 0x16e40, 0x16e5f, 0x20, 0x1,
        0x1e900, 0x1e921, 0x22, 0x1,
    };
    *n = (uint32_t)(sizeof t / sizeof t[0]);
    return t;
}

/* END GENERATED */

/* Whether cp is in one of the ranges, pairs of first and last code point, of t[0..n). */
static bool al_uc_in(const uint32_t *t, uint32_t n, uint32_t cp) {
    uint32_t lo = 0, hi = n / 2;
    while (lo < hi) {
        uint32_t mid = lo + (hi - lo) / 2;
        if (cp < t[2 * mid]) hi = mid;
        else if (cp > t[2 * mid + 1]) lo = mid + 1;
        else return true;
    }
    return false;
}

/* cp mapped by the runs of t[0..n): first, last, the difference to add, the step between the code points. */
static uint32_t al_uc_map(const uint32_t *t, uint32_t n, uint32_t cp) {
    uint32_t lo = 0, hi = n / 4;
    while (lo < hi) {
        uint32_t mid = lo + (hi - lo) / 2;
        if (cp < t[4 * mid]) hi = mid;
        else if (cp > t[4 * mid + 1]) lo = mid + 1;
        else return (cp - t[4 * mid]) % t[4 * mid + 3] == 0 ? cp + t[4 * mid + 2] : cp;
    }
    return cp;
}

/* The class of a code point: 0 alpha, 1 digit, 2 upper, 3 lower, 4 punct, 5 space, 6 alnum. */
static bool al_uc_is(int cls, uint32_t cp) {
    uint32_t n = 0;
    const uint32_t *t;
    switch (cls) {
    case 0: t = al_uc_alpha(&n); break;
    case 1: t = al_uc_digit(&n); break;
    case 2: t = al_uc_upper(&n); break;
    case 3: t = al_uc_lower(&n); break;
    case 4: t = al_uc_punct(&n); break;
    case 5: t = al_uc_space(&n); break;
    default: return al_uc_is(0, cp) || al_uc_is(1, cp);
    }
    return al_uc_in(t, n, cp);
}

static uint32_t al_uc_case(uint32_t cp, int upper) {
    uint32_t n = 0;
    const uint32_t *t = upper ? al_uc_to_upper(&n) : al_uc_to_lower(&n);
    return al_uc_map(t, n, cp);
}

static uint32_t al_uc_len(uint32_t cp) {
    return cp < 0x80u ? 1u : cp < 0x800u ? 2u : cp < 0x10000u ? 3u : 4u;
}

/* Writes cp in UTF-8 at out, as al_uc_len(cp) bytes. */
static void al_uc_put(uint8_t *out, uint32_t cp) {
    uint32_t l = al_uc_len(cp), k;
    if (l == 1) {
        out[0] = (uint8_t)cp;
        return;
    }
    for (k = l - 1; k > 0; k--) {
        out[k] = (uint8_t)(0x80u | (cp & 0x3Fu));
        cp >>= 6;
    }
    out[0] = (uint8_t)((l == 2 ? 0xC0u : l == 3 ? 0xE0u : 0xF0u) | cp);
}

/*
 * s[0..n) with the case of each character changed (upper 1: to uppercase, 0: lowercase, 2: the first to uppercase and
 * the rest to lowercase) where its new case has as many bytes in UTF-8, so the text keeps its length; bytes that are
 * not UTF-8 are kept. As Stdlib.mapCase.
 */
static uint32_t al_case_into(uint8_t *dst, const uint8_t *s, uint32_t n, int upper) {
    uint32_t i = 0, l, cp, m, k;
    int ok;
    while (i < n) {
        cp = al_utf8_next(s, n, i, &l, &ok);
        m = ok ? al_uc_case(cp, upper == 2 ? i == 0 : upper) : cp;
        if (ok && al_uc_len(m) == l) {
            al_uc_put(dst + i, m);
        } else {
            for (k = 0; k < l; k++) dst[i + k] = s[i + k];
        }
        i += l;
    }
    return n;
}

/* The next character of s[0..n) from *i on, for eq_ignore_case: its fold, or 0x110000 + the byte that is not UTF-8. */
static uint32_t al_fold_next(const uint8_t *s, uint32_t n, uint32_t *i) {
    uint32_t l, cp;
    int ok;
    cp = al_utf8_next(s, n, *i, &l, &ok);
    if (!ok) cp = 0x110000u + s[*i];
    else cp = al_uc_case(al_uc_case(cp, 1), 0);
    *i += l;
    return cp;
}

static bool al_eq_ignore_case(const uint8_t *a, uint32_t an, const uint8_t *b, uint32_t bn) {
    uint32_t i = 0, j = 0;
    while (i < an && j < bn) {
        if (al_fold_next(a, an, &i) != al_fold_next(b, bn, &j)) return false;
    }
    return i == an && j == bn;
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

/* Whether the l bytes at c are one of the characters (as al_utf8_next reads them) of the pn bytes at p. */
static int al_has_char(const uint8_t *p, uint32_t pn, const uint8_t *c, uint32_t l) {
    uint32_t i = 0, k;
    int ok;
    while (i < pn) {
        (void)al_utf8_next(p, pn, i, &k, &ok);
        if (al_eq_bytes(p + i, k, c, l)) return 1;
        i += k;
    }
    return 0;
}

/*
 * trim(s, chars), trim_start and trim_end of s into dst, as Stdlib.trimChars: the characters of p removed at the
 * start (front) and end (back). One at the end is the shortest well-formed sequence that ends there, or the last byte.
 */
static uint32_t al_trim_chars_into(uint8_t *dst, const uint8_t *s, uint32_t n, const uint8_t *p, uint32_t pn, int front,
                                   int back) {
    uint32_t start = 0, l, k;
    int ok;
    while (front && start < n) {
        (void)al_utf8_next(s, n, start, &l, &ok);
        if (!al_has_char(p, pn, s + start, l)) break;
        start += l;
    }
    while (back && n > start) {
        uint32_t len = 1;
        for (k = 1; k <= 4 && n - start >= k; k++) {
            (void)al_utf8_next(s, n, n - k, &l, &ok);
            if (ok && l == k) {
                len = k;
                break;
            }
        }
        if (!al_has_char(p, pn, s + n - len, len)) break;
        n -= len;
    }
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

/* ---- character references of HTML */

typedef struct {
    char name[9];
    uint16_t cp;
} al_html_name;

/* The names of XHTML 1.0, in byte order: the interpreter's HtmlEntities.NAMES. */
static const al_html_name al_html_names[] = {
    {"AElig", 198}, {"Aacute", 193}, {"Acirc", 194}, {"Agrave", 192}, {"Alpha", 913}, {"Aring", 197},
    {"Atilde", 195}, {"Auml", 196}, {"Beta", 914}, {"Ccedil", 199}, {"Chi", 935}, {"Dagger", 8225}, {"Delta", 916},
    {"ETH", 208}, {"Eacute", 201}, {"Ecirc", 202}, {"Egrave", 200}, {"Epsilon", 917}, {"Eta", 919}, {"Euml", 203},
    {"Gamma", 915}, {"Iacute", 205}, {"Icirc", 206}, {"Igrave", 204}, {"Iota", 921}, {"Iuml", 207}, {"Kappa", 922},
    {"Lambda", 923}, {"Mu", 924}, {"Ntilde", 209}, {"Nu", 925}, {"OElig", 338}, {"Oacute", 211}, {"Ocirc", 212},
    {"Ograve", 210}, {"Omega", 937}, {"Omicron", 927}, {"Oslash", 216}, {"Otilde", 213}, {"Ouml", 214}, {"Phi", 934},
    {"Pi", 928}, {"Prime", 8243}, {"Psi", 936}, {"Rho", 929}, {"Scaron", 352}, {"Sigma", 931}, {"THORN", 222},
    {"Tau", 932}, {"Theta", 920}, {"Uacute", 218}, {"Ucirc", 219}, {"Ugrave", 217}, {"Upsilon", 933}, {"Uuml", 220},
    {"Xi", 926}, {"Yacute", 221}, {"Yuml", 376}, {"Zeta", 918}, {"aacute", 225}, {"acirc", 226}, {"acute", 180},
    {"aelig", 230}, {"agrave", 224}, {"alefsym", 8501}, {"alpha", 945}, {"amp", 38}, {"and", 8743}, {"ang", 8736},
    {"apos", 39}, {"aring", 229}, {"asymp", 8776}, {"atilde", 227}, {"auml", 228}, {"bdquo", 8222}, {"beta", 946},
    {"brvbar", 166}, {"bull", 8226}, {"cap", 8745}, {"ccedil", 231}, {"cedil", 184}, {"cent", 162}, {"chi", 967},
    {"circ", 710}, {"clubs", 9827}, {"cong", 8773}, {"copy", 169}, {"crarr", 8629}, {"cup", 8746}, {"curren", 164},
    {"dArr", 8659}, {"dagger", 8224}, {"darr", 8595}, {"deg", 176}, {"delta", 948}, {"diams", 9830}, {"divide", 247},
    {"eacute", 233}, {"ecirc", 234}, {"egrave", 232}, {"empty", 8709}, {"emsp", 8195}, {"ensp", 8194},
    {"epsilon", 949}, {"equiv", 8801}, {"eta", 951}, {"eth", 240}, {"euml", 235}, {"euro", 8364}, {"exist", 8707},
    {"fnof", 402}, {"forall", 8704}, {"frac12", 189}, {"frac14", 188}, {"frac34", 190}, {"frasl", 8260},
    {"gamma", 947}, {"ge", 8805}, {"gt", 62}, {"hArr", 8660}, {"harr", 8596}, {"hearts", 9829}, {"hellip", 8230},
    {"iacute", 237}, {"icirc", 238}, {"iexcl", 161}, {"igrave", 236}, {"image", 8465}, {"infin", 8734},
    {"int", 8747}, {"iota", 953}, {"iquest", 191}, {"isin", 8712}, {"iuml", 239}, {"kappa", 954}, {"lArr", 8656},
    {"lambda", 955}, {"lang", 9001}, {"laquo", 171}, {"larr", 8592}, {"lceil", 8968}, {"ldquo", 8220}, {"le", 8804},
    {"lfloor", 8970}, {"lowast", 8727}, {"loz", 9674}, {"lrm", 8206}, {"lsaquo", 8249}, {"lsquo", 8216}, {"lt", 60},
    {"macr", 175}, {"mdash", 8212}, {"micro", 181}, {"middot", 183}, {"minus", 8722}, {"mu", 956}, {"nabla", 8711},
    {"nbsp", 160}, {"ndash", 8211}, {"ne", 8800}, {"ni", 8715}, {"not", 172}, {"notin", 8713}, {"nsub", 8836},
    {"ntilde", 241}, {"nu", 957}, {"oacute", 243}, {"ocirc", 244}, {"oelig", 339}, {"ograve", 242}, {"oline", 8254},
    {"omega", 969}, {"omicron", 959}, {"oplus", 8853}, {"or", 8744}, {"ordf", 170}, {"ordm", 186}, {"oslash", 248},
    {"otilde", 245}, {"otimes", 8855}, {"ouml", 246}, {"para", 182}, {"part", 8706}, {"permil", 8240},
    {"perp", 8869}, {"phi", 966}, {"pi", 960}, {"piv", 982}, {"plusmn", 177}, {"pound", 163}, {"prime", 8242},
    {"prod", 8719}, {"prop", 8733}, {"psi", 968}, {"quot", 34}, {"rArr", 8658}, {"radic", 8730}, {"rang", 9002},
    {"raquo", 187}, {"rarr", 8594}, {"rceil", 8969}, {"rdquo", 8221}, {"real", 8476}, {"reg", 174}, {"rfloor", 8971},
    {"rho", 961}, {"rlm", 8207}, {"rsaquo", 8250}, {"rsquo", 8217}, {"sbquo", 8218}, {"scaron", 353}, {"sdot", 8901},
    {"sect", 167}, {"shy", 173}, {"sigma", 963}, {"sigmaf", 962}, {"sim", 8764}, {"spades", 9824}, {"sub", 8834},
    {"sube", 8838}, {"sum", 8721}, {"sup", 8835}, {"sup1", 185}, {"sup2", 178}, {"sup3", 179}, {"supe", 8839},
    {"szlig", 223}, {"tau", 964}, {"there4", 8756}, {"theta", 952}, {"thetasym", 977}, {"thinsp", 8201},
    {"thorn", 254}, {"tilde", 732}, {"times", 215}, {"trade", 8482}, {"uArr", 8657}, {"uacute", 250}, {"uarr", 8593},
    {"ucirc", 251}, {"ugrave", 249}, {"uml", 168}, {"upsih", 978}, {"upsilon", 965}, {"uuml", 252}, {"weierp", 8472},
    {"xi", 958}, {"yacute", 253}, {"yen", 165}, {"yuml", 255}, {"zeta", 950}, {"zwj", 8205}, {"zwnj", 8204},
};

/*
 * The character reference at s[i], a '&', in s[0..n): its length and its code point in *cp, or 0 when there is none.
 * As the interpreter's HtmlEntities.reference.
 */
static uint32_t al_html_reference(const uint8_t *s, uint32_t n, uint32_t i, uint32_t *cp) {
    /* What browsers read &#128; to &#159; as: the bytes 0x80 to 0x9F of Windows-1252. */
    static const uint16_t windows_1252[] = {
        0x20AC, 0x0081, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021, 0x02C6, 0x2030, 0x0160, 0x2039, 0x0152,
        0x008D, 0x017D, 0x008F, 0x0090, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014, 0x02DC, 0x2122,
        0x0161, 0x203A, 0x0153, 0x009D, 0x017E, 0x0178,
    };
    uint32_t from = i++, v = 0, first, base, d, lo, hi, mid, k;
    int order;
    if (i < n && s[i] == '#') {
        i++;
        base = i < n && (s[i] == 'x' || s[i] == 'X') ? 16u : 10u;
        if (base == 16u) i++;
        first = i;
        for (; i < n; i++) {
            if (s[i] >= '0' && s[i] <= '9') d = (uint32_t)(s[i] - '0');
            else if (base == 16u && s[i] >= 'a' && s[i] <= 'f') d = (uint32_t)(s[i] - 'a') + 10u;
            else if (base == 16u && s[i] >= 'A' && s[i] <= 'F') d = (uint32_t)(s[i] - 'A') + 10u;
            else break;
            v = v * base + d;
            if (v > 0x110000u) v = 0x110000u;
        }
        if (i == first) return 0;
        if (v == 0 || v > 0x10FFFFu || (v >= 0xD800u && v <= 0xDFFFu)) v = 0xFFFDu;
        else if (v >= 0x80u && v <= 0x9Fu) v = windows_1252[v - 0x80u];
        if (i >= n || s[i] != ';') return 0;
        *cp = v;
        return i + 1 - from;
    }
    first = i;
    while (i < n && s[i] != ';' && i - first < 9u) i++;
    if (i >= n || s[i] != ';') return 0;
    lo = 0;
    hi = (uint32_t)(sizeof al_html_names / sizeof al_html_names[0]);
    while (lo < hi) {
        mid = (lo + hi) / 2u;
        order = 0;
        for (k = 0; order == 0 && k < i - first && al_html_names[mid].name[k] != 0; k++) {
            order = (int)s[first + k] - (int)(uint8_t)al_html_names[mid].name[k];
        }
        if (order == 0) order = k < i - first ? 1 : al_html_names[mid].name[k] != 0 ? -1 : 0;
        if (order == 0) {
            *cp = al_html_names[mid].cp;
            return i + 1 - from;
        }
        if (order < 0) hi = mid;
        else lo = mid + 1u;
    }
    return 0;
}

/* html_unescape(): no reference is shorter than its character in UTF-8, so out needs no more room than s. */
static uint32_t al_html_unescape(uint8_t *out, const uint8_t *s, uint32_t n) {
    uint32_t i = 0, w = 0, cp = 0, len;
    while (i < n) {
        len = s[i] == '&' ? al_html_reference(s, n, i, &cp) : 0;
        if (len == 0) {
            out[w++] = s[i++];
        } else {
            w = al_jput_utf8(out, w, cp);
            i += len;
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

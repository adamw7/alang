// i128 and u128 division, remainder, multiplication and float conversions on seeded values of every size,
// alike in both backends: the C backend writes these out rather than call the C compiler's runtime.

/// A u128 of at most `bits` bits, from the generator.
fn sample(rng: mut u64, bits: i64) -> u128 {
    let hi: u64 = random_u64(mut rng);
    let lo: u64 = random_u64(mut rng);
    let v: u128 = (u128(hi) << 64) | u128(lo);
    return v >> (128 - bits);
}

fn main() {
    var rng: u64 = 7;
    var check: u128 = 0;
    var signed_check: i128 = 0;
    var floats: u128 = 0;
    for round in 0..400 {
        let abits: i64 = random_int(mut rng, 1, 128);
        let bbits: i64 = random_int(mut rng, 1, 128);
        let a: u128 = sample(mut rng, abits);
        let braw: u128 = sample(mut rng, bbits);
        let b: u128 = braw | 1;
        let q: u128 = a / b;
        let r: u128 = a % b;
        assert r < b;
        assert q * b + r == a;
        check = check ^ q ^ (r << 3);
        // Signed: every sign, the quotient toward zero and the remainder with the sign of a.
        let sa: i128 = i128(a >> 1) * (if round % 2 == 0 then i128(1) else i128(-1));
        let sb: i128 = i128((b >> 1) | 1) * (if round % 3 == 0 then i128(-1) else i128(1));
        let sq: i128 = sa / sb;
        let sr: i128 = sa % sb;
        assert sq * sb + sr == sa;
        signed_check = signed_check ^ sq ^ (sr << 2);
        // A product that fits: at most 128 bits in all for u128, 126 for i128.
        let x: u128 = a >> max(0, abits - 64);
        let y: u128 = sample(mut rng, min(bbits, 128 - min(abits, 64)));
        let p: u128 = x * y;
        if y != 0 {
            assert p / y == x;
        }
        let sp: i128 = i128(x >> 1) * i128(y >> 2) * (if round % 5 == 0 then i128(-1) else i128(1));
        check = check ^ p;
        signed_check = signed_check ^ sp;
        // To a float and back: both are whole and in range, so the round trip reads the rounding exactly.
        let d: f64 = f64(a);
        let f: f32 = f32(a >> 1);
        let sd: f64 = f64(sa);
        floats = floats ^ u128(d) ^ (u128(f) << 1) ^ u128(abs(i128(sd)));
        if round < 6 {
            print(a, " / ", b, " = ", q, " r ", r, "; ", sa, " / ", sb, " = ", sq, " r ", sr, "; ", p, " ", sp, "; ", d, " ", f);
        }
    }
    print(check, " ", signed_check, " ", floats);
    // Rounding at the edges: ties to even, just above and below them, and the largest values.
    print(f64(u128.MAX), " ", f32(u128(1) << 127), " ", f64(i128.MIN), " ", f64((u128(1) << 64) + 1));
    print(u128(f64((u128(1) << 100) + (u128(1) << 47))), " ", u128(f64((u128(1) << 100) + (u128(3) << 47))));
    print(u128(f64((u128(1) << 100) + (u128(1) << 47) + 1)), " ", u128(f32((u128(1) << 100) + (u128(1) << 76))));
    print(i128(-1.5e38), " ", u128(3.4e38), " ", i128(f64(i128.MIN)) == i128.MIN);
    print(u128.MAX / 3, " ", u128.MAX % 10, " ", i128.MIN / 7, " ", i128.MIN % 7, " ", i128.MAX / -1);
    print((u128(1) << 127) / ((u128(1) << 127) + 1), " ", u128.MAX / (u128(1) << 127), " ", u128.MAX / u128(u64.MAX));
    print(u128(u64.MAX) * u128(u64.MAX), " ", i128(u64.MAX) * i128(-4611686018427387904), " ", i128.MIN * 1);
}

// expect: E0203
fn main() {
    let n: i64 = declassify(42);
    let same: bool = secret_eq(seal(1), "1");
    let mac: str[64] = hmac_sha256(seal(5), "data");
    let bad: bool = secret_eq("a", 3);
}

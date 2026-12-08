// A shift by 128 or more is out of range for an i128.
fn main() {
    let one: i128 = 1;
    print(one << 127);
    let n: i128 = i128(200) * i128(u64.MAX);
    print(one << n);
}

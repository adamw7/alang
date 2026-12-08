// An i128 product past the type's range traps, as a narrower one does.
fn square(x: i128) -> i128 {
    return x * x;
}

fn main() {
    print(square(i128(9223372036854775807) * 2));
    print(square(i128.MAX / 1000));
}

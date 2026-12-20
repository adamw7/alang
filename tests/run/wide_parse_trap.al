// Text beyond u128 traps when converted.
fn main() {
    print(u128("340282366920938463463374607431768211455"));
    print(u128(opaque_str_39("340282366920938463463374607431768211456")));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_39(x: str[39]) -> str[39] {
    return x;
}

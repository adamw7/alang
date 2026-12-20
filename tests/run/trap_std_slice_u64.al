fn main() {
    let xs: [i32; 3] = [1, 2, 3];
    let big: u64 = 18446744073709551615;
    print(slice(opaque_array_i32_3(xs), opaque_u64(u64(0)), opaque_u64(big)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_u64(x: u64) -> u64 {
    return x;
}

fn opaque_array_i32_3(x: [i32; 3]) -> [i32; 3] {
    return x;
}

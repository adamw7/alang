fn main() {
    let zero: list[i64; 3] = allocate(10, [0, 0, 1]);
    print(zero);
    print(allocate(opaque_i64(10), opaque_array_i64_2([i64.MAX, 1])));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_array_i64_2(x: [i64; 2]) -> [i64; 2] {
    return x;
}

fn opaque_i64(x: i64) -> i64 {
    return x;
}

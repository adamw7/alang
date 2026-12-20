fn main() {
    print(allocate(10, [1, 2]));
    print(allocate(opaque_i64(10), opaque_array_i64_4([3, -1, i64.MAX, i64.MAX])));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_array_i64_4(x: [i64; 4]) -> [i64; 4] {
    return x;
}

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn main() {
    let xs: list[i64; 8] = [1, 2, 3];
    print(list[i64; 2](opaque_list_i64_8(xs)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i64_8(x: list[i64; 8]) -> list[i64; 8] {
    return x;
}

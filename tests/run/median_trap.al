fn main() {
    let xs: list[i64; 3] = [];
    print(median([1]));
    print(median(opaque_list_i64_3(xs)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i64_3(x: list[i64; 3]) -> list[i64; 3] {
    return x;
}

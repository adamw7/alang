fn main() {
    let xs: list[i64; 4] = [1, 2];
    for w in windows(xs, 1) {
        print(w);
    }
    for c in chunks(opaque_list_i64_4(xs), opaque_i64(0)) {
        print(c);
    }
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_list_i64_4(x: list[i64; 4]) -> list[i64; 4] {
    return x;
}

fn main() {
    let total: i64 = 7;
    let people: i64 = 0;
    print(total % 3);
    print(total / opaque_i64(people));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

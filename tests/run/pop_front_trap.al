// pop_front of an empty list traps.
fn main() {
    var q: list[i64; 2] = opaque_list_i64_2([1]);
    let a: i64 = pop_front(mut q);
    print(a);
    let b: i64 = pop_front(mut q);
    print(b);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i64_2(x: list[i64; 2]) -> list[i64; 2] {
    return x;
}

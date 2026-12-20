// extend traps before adding anything when the elements do not all fit.
fn main() {
    var xs: list[i64; 4] = [1, 2];
    extend(mut xs, [3, 4]);
    print(xs);
    extend(mut xs, opaque_list_i64_4([5]));
    print(xs);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i64_4(x: list[i64; 4]) -> list[i64; 4] {
    return x;
}

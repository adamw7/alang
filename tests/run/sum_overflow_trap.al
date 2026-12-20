fn main() {
    let xs: list[i8; 4] = [100, 27];
    print(sum(xs));
    let ys: list[i8; 4] = [100, 28];
    print(sum(opaque_list_i8_4(ys)));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i8_4(x: list[i8; 4]) -> list[i8; 4] {
    return x;
}

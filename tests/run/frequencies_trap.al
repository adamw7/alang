fn main() {
    let c: map[i64, i64; 2] = frequencies([1, 2, 1]);
    print(c);
    let d: map[i64, i64; 2] = frequencies(opaque_array_i64_3([1, 2, 3]));
    print(d);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_array_i64_3(x: [i64; 3]) -> [i64; 3] {
    return x;
}

// assert_eq shows both values when they differ.
fn main() {
    let words: list[str[8]; 4] = opaque_list_str_8_4(["a", "b"]);
    assert_eq(len(words), 2);
    assert_eq(words, ["a", "c"]);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_str_8_4(x: list[str[8]; 4]) -> list[str[8]; 4] {
    return x;
}

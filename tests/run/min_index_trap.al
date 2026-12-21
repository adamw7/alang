// min_index and max_index of an empty list trap, as min and max do.
fn main(input: str[1]) {
    let xs: list[f64; 4] = [2.5, 0.5];
    print(min_index(xs), " ", max_index(xs));
    let none: list[f64; 4] = [];
    print(max_index(opaque_list_f64_4(none, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_f64_4(x: list[f64; 4], _input: str[1]) -> list[f64; 4] {
    return x;
}

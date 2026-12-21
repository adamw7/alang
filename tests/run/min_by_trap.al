// min_by and max_by of an empty list trap.
fn later(a: str[4], b: str[4]) -> bool {
    return a > b;
}

fn main(input: str[1]) {
    let some: list[str[4]; 4] = ["b", "c", "a"];
    let none: list[str[4]; 4] = [];
    print(max_by(some, later), min_by(some, later));
    print(min_by(opaque_list_str_4_4(none, input), later));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_str_4_4(x: list[str[4]; 4], _input: str[1]) -> list[str[4]; 4] {
    return x;
}

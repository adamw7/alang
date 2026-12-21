// An integer product that does not fit its type traps, as * does.
fn main(input: str[1]) {
    let small: list[u8; 4] = [5, 10, 5];
    print(product(small));
    let big: list[u8; 4] = [5, 10, 6];
    print(product(opaque_list_u8_4(big, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_u8_4(x: list[u8; 4], _input: str[1]) -> list[u8; 4] {
    return x;
}

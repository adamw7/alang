fn main(input: str[1]) {
    var xs: list[u32; 4] = [7];
    print(min(xs), " ", max(xs));
    clear(mut xs);
    print(max(opaque_list_u32_4(xs, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_u32_4(x: list[u32; 4], _input: str[1]) -> list[u32; 4] {
    return x;
}

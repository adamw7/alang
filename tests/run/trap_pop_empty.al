fn main(input: str[1]) { var xs: list[i32; 2] = opaque_list_i32_2([], input); let v: i32 = pop(mut xs); print(v); }

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i32_2(x: list[i32; 2], _input: str[1]) -> list[i32; 2] {
    return x;
}

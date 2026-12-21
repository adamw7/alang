// pop_front of an empty list traps.
fn main(input: str[1]) {
    var q: list[i64; 2] = opaque_list_i64_2([1], input);
    let a: i64 = pop_front(mut q);
    print(a);
    let b: i64 = pop_front(mut q);
    print(b);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i64_2(x: list[i64; 2], _input: str[1]) -> list[i64; 2] {
    return x;
}

// A builtin's `mut` argument m[k] is evaluated first, as every first argument is: push to a missing key traps on
// the key before the value is computed, in C too, where the lookup used to run after the value.
fn main(input: str[1]) {
    var lists: map[str[4], list[i64; 2]; 4] = [("a", [1])];
    let zero: i64 = 0;
    push(mut lists["a"], 2);
    print(lists);
    push(mut lists[opaque_str_1("b", input)], 1 / opaque_i64(zero, input));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

fn opaque_str_1(x: str[1], _input: str[1]) -> str[1] {
    return x;
}

// rsplit_once on an empty separator traps.
fn main(input: str[1]) {
    let sep: str[4] = "";
    print(rsplit_once("a=b=c", "="));
    print(rsplit_once(opaque_str_3("a=b", input), opaque_str_4(sep, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_4(x: str[4], _input: str[1]) -> str[4] {
    return x;
}

fn opaque_str_3(x: str[3], _input: str[1]) -> str[3] {
    return x;
}

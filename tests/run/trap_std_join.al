fn main(input: str[1]) {
    let parts: [str[4]; 3] = ["abc", "def", "gh"];
    let ok: str[10] = join(parts, ",");
    print(ok);
    let short: str[9] = join(opaque_array_str_4_3(parts, input), opaque_str_1(",", input));
    print(short);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_1(x: str[1], _input: str[1]) -> str[1] {
    return x;
}

fn opaque_array_str_4_3(x: [str[4]; 3], _input: str[1]) -> [str[4]; 3] {
    return x;
}

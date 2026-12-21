fn main(input: str[1]) {
    let net: str[32] = "10.0.0.0/33";
    print(cidr_contains(opaque_str_32(net, input), opaque_str_8("10.0.0.1", input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_8(x: str[8], _input: str[1]) -> str[8] {
    return x;
}

fn opaque_str_32(x: str[32], _input: str[1]) -> str[32] {
    return x;
}

fn main(input: str[1]) {
    print(format_datetime(253402300799, "UTC"));
    print(format_datetime(253402297199, "Europe/Warsaw"));
    print(format_datetime(opaque_i64(253402300799, input), opaque_str_13("Europe/Warsaw", input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_13(x: str[13], _input: str[1]) -> str[13] {
    return x;
}

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

// append writes each part straight into the spare capacity; one that does not fit traps with its
// full length, and the parts before it stay appended.
struct Tag {
    name: str[8],
    weight: f64,
}

fn main(input: str[1]) {
    var s: str[24] = "";
    append(mut s, "ab", 12);
    print(s);
    append(mut s, opaque_str_1("-", input), opaque_tag(Tag(name: "x\ny", weight: 1.5), input), opaque_str_5("never", input));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_5(x: str[5], _input: str[1]) -> str[5] {
    return x;
}

fn opaque_tag(x: Tag, _input: str[1]) -> Tag {
    return x;
}

fn opaque_str_1(x: str[1], _input: str[1]) -> str[1] {
    return x;
}

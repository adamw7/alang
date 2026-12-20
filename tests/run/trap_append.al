// append writes each part straight into the spare capacity; one that does not fit traps with its
// full length, and the parts before it stay appended.
struct Tag {
    name: str[8],
    weight: f64,
}

fn main() {
    var s: str[24] = "";
    append(mut s, "ab", 12);
    print(s);
    append(mut s, opaque_str_1("-"), opaque_tag(Tag(name: "x\ny", weight: 1.5)), opaque_str_5("never"));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_5(x: str[5]) -> str[5] {
    return x;
}

fn opaque_tag(x: Tag) -> Tag {
    return x;
}

fn opaque_str_1(x: str[1]) -> str[1] {
    return x;
}

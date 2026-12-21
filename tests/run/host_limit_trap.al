// A call past a host fn's limit traps before the host is asked; a summed parameter counts as its absolute value.
host fn refund(to: str[16], cents: i64) -> bool
    limit calls <= 3
    limit sum(cents) <= 1000;

fn main(input: str[1]) {
    print("refunding");
    let ok: bool = refund(opaque_str_3("ann", input), opaque_i64(-2000, input));
    print(ok);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

fn opaque_str_3(x: str[3], _input: str[1]) -> str[3] {
    return x;
}

// A call past a host fn's limit traps before the host is asked; a summed parameter counts as its absolute value.
host fn refund(to: str[16], cents: i64) -> bool
    limit calls <= 3
    limit sum(cents) <= 1000;

fn main() {
    print("refunding");
    let ok: bool = refund(opaque_str_3("ann"), opaque_i64(-2000));
    print(ok);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64) -> i64 {
    return x;
}

fn opaque_str_3(x: str[3]) -> str[3] {
    return x;
}

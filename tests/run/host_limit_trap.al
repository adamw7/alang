// A call past a host fn's limit traps before the host is asked; a summed parameter counts as its absolute value.
host fn refund(to: str[16], cents: i64) -> bool
    limit calls <= 3
    limit sum(cents) <= 1000;

fn main() {
    print("refunding");
    let ok: bool = refund("ann", -2000);
    print(ok);
}

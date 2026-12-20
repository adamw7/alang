fn main() {
    let net: str[32] = "10.0.0.0/33";
    print(cidr_contains(opaque_str_32(net), opaque_str_8("10.0.0.1")));
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_8(x: str[8]) -> str[8] {
    return x;
}

fn opaque_str_32(x: str[32]) -> str[32] {
    return x;
}

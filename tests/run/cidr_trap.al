fn main() {
    let net: str[32] = "10.0.0.0/33";
    print(cidr_contains(net, "10.0.0.1"));
}

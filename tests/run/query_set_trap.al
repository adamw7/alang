fn main() {
    let u: str[32] = "/relative?q=1";
    print(query_set(u, "q", "2"));
}

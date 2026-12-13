// expect: E0201
fn main() {
    let url: str[32] = "https://example.com/a";
    let host: Option<str[64]> = url_host(url);
    print(host);
    let joined: Option<str[64]> = url_join("https://a.com/x/y", "../z");
    print(joined);
}

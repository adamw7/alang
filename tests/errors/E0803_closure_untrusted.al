// expect: E0803
host fn fetch(url: str[64]) -> untrusted str[256];
host fn send(to: str[256], body: str[64]);

tool fn notify(urls: list[str[64]; 4]) {
    let to: str[256] = fetch("https://example.com/contact");
    let sent: i64 = count_if(urls, fn(u: str[64]) -> bool {
        send(to, u);
        return true;
    });
    print(sent);
}

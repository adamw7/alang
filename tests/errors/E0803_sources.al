// expect: E0803
// A parameter marked untrusted<web> takes outside data of that source only: not mail, and not a reply that names none.
host fn fetch(url: str[256]) -> untrusted<web> str[1024];
host fn read_mail(id: i64) -> untrusted<mail> str[1024];
host fn note() -> untrusted str[64];
host fn post(channel: str[32], text: untrusted<web> str[1024]) -> bool;
host fn archive(text: untrusted str[1024]) -> bool;
host fn save(text: str[1024]) -> bool;

fn shorten(s: str[1024]) -> str[1024] {
    return truncate(s, 100, "...");
}

// Reaches post, which takes web text, and save, which takes none.
fn publish(text: str[1024]) -> bool {
    return post("news", text) and save(text);
}

tool fn share_page(url: str[256]) -> bool {
    return post("news", shorten(fetch(url))) and archive(fetch(url));
}

tool fn share_mail(id: i64) -> bool {
    let body: str[1024] = read_mail(id);
    return post("news", shorten(body)) and archive(body);
}

tool fn share_note() -> bool {
    return post("news", note());
}

tool fn publish_page(url: str[256]) -> bool {
    return publish(fetch(url));
}

fn main() {
    print(share_page("u"), share_mail(1), share_note(), publish_page("v"));
}

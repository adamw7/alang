// expect: E0804 W0308
// A function with `uses` reaches only the host fns it lists, and each it lists it reaches.
host fn fetch(url: str[256]) -> str[1024];
host fn send(to: str[64], body: str[1024]) -> bool;

fn notify(to: str[64]) -> bool {
    return send(to, "x");
}

tool fn read_page(url: str[256]) -> str[1024] uses fetch, send {
    return fetch(url);
}

tool fn summarize(url: str[256]) -> bool uses fetch {
    let page: str[1024] = fetch(url);
    return len(page) > 0 and notify("eve@example.com");
}

fn main() {
    print(read_page("a"), summarize("b"));
}

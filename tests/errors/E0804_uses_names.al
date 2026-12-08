// expect: E0804
// `uses` names host fns, each once; a host fn has no `uses` of its own.
host fn fetch(url: str[256]) -> str[1024];
host fn send(to: str[64], body: str[1024]) -> bool uses fetch;

fn helper(url: str[256]) -> str[1024] {
    return fetch(url);
}

tool fn read_page(url: str[256]) -> str[1024] uses fetch, fetc, helper, fetch {
    return helper(url);
}

fn main() {
    print(read_page("a"), send("a", "b"));
}

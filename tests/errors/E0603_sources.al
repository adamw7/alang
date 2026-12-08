// expect: E0603
// A reply names one source; a parameter names sources that some host fn's reply is from, each once.
host fn fetch(url: str[256]) -> untrusted<web, mail> str[1024];
host fn read_mail(id: i64) -> untrusted<mail> str[1024];
host fn post(text: untrusted<mial> str[1024], note: untrusted<mail, mail> str[1024]) -> bool;

fn main() {
    print(post(fetch("u"), read_mail(1)));
}

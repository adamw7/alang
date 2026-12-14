// expect: E0216
fn greet(s: str[32]) {
    print(s);
}

fn main() {
    let name: str[8] = "Ann";
    greet(f"hi {name}");
}

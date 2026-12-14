// expect: E0801
host fn api_key() -> Secret<str[32]>;

fn main() {
    print(f"key = {api_key()}");
}

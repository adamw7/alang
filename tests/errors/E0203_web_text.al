// expect: E0203 E0201
fn main() {
    print(url_host(42));
    print(json_get("{}", 0));
    print(csv_field("a", ","));
    print(truncate("abc", 2.0));
}

// expect: E0201
// A call that returns nothing has no value, so it has no JSON and no order.
fn nothing() { }
fn main() {
    print(to_json(nothing()));
    print(compare(nothing(), nothing()));
}

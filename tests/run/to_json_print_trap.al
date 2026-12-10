// The JSON of an infinity traps where to_json is called, before print writes anything and before the
// arguments after it are evaluated, on both backends.
fn main() {
    let big: f64 = 1e300;
    print("before ", to_json([1.0, big * big]), " ", str[4](123456789));
}

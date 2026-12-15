// expect: E0103
// A parameter whose type does not resolve binds no capacity parameter, so neither a call nor a function value
// can work out the result's type; only the unknown type is reported.
fn reversed<N>(a: [Item; N]) -> [i64; N] {
    var out: [i64; N] = a;
    return out;
}

fn main() {
    print(reversed([1, 2]));
    let f: fn([i64; 2]) -> [i64; 2] = reversed;
    print(f([1, 2]));
}

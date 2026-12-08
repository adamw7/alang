// expect: E0201 E0203
// to_bits, complement and from_bits work on sets of an enum whose variants carry no values.
enum Perm { Read, Write }
fn main() {
    var c: set[i64; 4] = [];
    print(to_bits(c));
    print(complement(c));
    let d: set[Perm] = from_bits(1);
    let f: Option<set[Perm]> = from_bits(i32(1));
    print(d, f);
}

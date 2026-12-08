// expect: E0220
// A distinct type is made from a primitive type, and has no type parameters.
type Email = distinct str[64];
type Ids<T> = distinct i64;
type UserId = distinct i64;
type Again = distinct UserId;

fn main() {
    let e: Email = "a@b.c";
    print(e);
}

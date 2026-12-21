// A failed `requires` of main is reported at its name, by the interpreter and by the C backend
// (whose generated C used to call main without the call-site arguments and did not compile).
fn main(input: str[1]) requires 1 > opaque_i64(2, input) {
    print("never printed");
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

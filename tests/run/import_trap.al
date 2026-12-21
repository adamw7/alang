// A trap in an imported file is reported there; the trace names the call in this file.
import "lib/units.al";

fn main(input: str[1]) {
    let none: list[i64; 4] = [];
    print(front(opaque_list_i64_4(none, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i64_4(x: list[i64; 4], _input: str[1]) -> list[i64; 4] {
    return x;
}

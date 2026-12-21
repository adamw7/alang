// extend traps before adding anything when the elements do not all fit.
fn main(input: str[1]) {
    var xs: list[i64; 4] = [1, 2];
    extend(mut xs, [3, 4]);
    print(xs);
    extend(mut xs, opaque_list_i64_4([5], input));
    print(xs);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i64_4(x: list[i64; 4], _input: str[1]) -> list[i64; 4] {
    return x;
}

fn main(input: str[1]) {
    let xs: list[i8; 4] = [100, 27];
    print(sum(xs));
    let ys: list[i8; 4] = [100, 28];
    print(sum(opaque_list_i8_4(ys, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i8_4(x: list[i8; 4], _input: str[1]) -> list[i8; 4] {
    return x;
}

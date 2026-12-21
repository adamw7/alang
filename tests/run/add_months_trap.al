fn main(input: str[1]) {
    let d: i64 = days_from_date(9999, 12, 31);
    print(format_date(add_months(d, -1)));
    print(add_months(opaque_i64(d, input), opaque_i64(i64.MAX, input)));
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_i64(x: i64, _input: str[1]) -> i64 {
    return x;
}

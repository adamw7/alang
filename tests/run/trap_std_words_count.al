fn main() {
    let ws: list[str[8]; 2] = words(opaque_str_18("  one   two three "));
    print(ws);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901). As the text
// is not known before the run, the checker warns that it may not fit (W0307).
// expect: W0307

fn opaque_str_18(x: str[18]) -> str[18] {
    return x;
}

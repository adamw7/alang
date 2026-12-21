// Reading a key the map does not have traps; get_or and contains avoid it.
fn main(input: str[1]) {
    var stock: map[str[8], i64; 4] = [("apple", 3)];
    for k, v in stock {
        stock[k] = v + 1;
        stock["pear"] = 1;
    }
    print(stock);
    print(stock[opaque_str_4("kiwi", input)]);
}

// The functions below take main's input, which the checker cannot know, so the values they return are known
// only when the program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_4(x: str[4], _input: str[1]) -> str[4] {
    return x;
}

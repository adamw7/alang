// expect: E0001
struct Item {
    n: i64,
}

fn main() {
    let xs: list[Item; 4] = [Item { n: 1 }];
}

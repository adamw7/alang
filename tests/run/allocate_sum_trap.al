fn main() {
    let zero: list[i64; 3] = allocate(10, [0, 0, 1]);
    print(zero);
    print(allocate(10, [i64.MAX, 1]));
}

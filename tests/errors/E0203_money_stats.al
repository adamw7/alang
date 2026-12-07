// expect: E0203 E0201
fn main() {
    let small: list[i32; 3] = [1, 2, 3];
    print(allocate(100, small));
    print(mode([1.5, 2.5]));
    print(div_round(7, 2.0));
}

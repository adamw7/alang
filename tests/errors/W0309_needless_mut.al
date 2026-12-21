// expect: W0309
fn total(xs: mut list[i64; _]) -> i64 {
    var sum: i64 = 0;
    for x in xs {
        sum += x;
    }
    return sum;
}

fn grow(xs: mut list[i64; 4], _spare: mut i64) {
    push(mut xs, 1);
}

fn main() {
    var never: i64 = 3;
    var (a, b): (i64, i64) = (1, 2);
    var (c, d): (i64, i64) = (1, 2);
    c += d;
    var given: list[i64; 4] = [never, a, b, c];
    let sum: i64 = total(mut given);
    print(sum);
    var grown: list[i64; 4] = [];
    var spare: i64 = 0;
    grow(mut grown, mut spare);
    var in_place: [i64; 2] = [1, 2];
    for x in mut in_place {
        x += 1;
    }
    var _kept: i64 = 1;
    print(grown, in_place);
}

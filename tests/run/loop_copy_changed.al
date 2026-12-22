// for x in xs goes through a copy of xs when the body changes xs, also when it does so in place, through a loop over
// its own elements, or in a function of a file imported with `as`.
import "lib/grow.al" as grow;

fn main() {
    var xs: list[i64; 4] = [1, 2, 3];
    for x in xs {
        for y in mut xs {
            y += 10;
        }
        print(x);
    }
    print(xs);
    for x in xs {
        grow.add_all(mut xs, 100);
        print(x);
    }
    print(xs);
}

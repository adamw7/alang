// expect: W0311
import "lib/names.al";
import "lib/unused_names.al" as nothing;

const UNUSED: i64 = 1;
const SIZE: i64 = 4;
const _LATER: i64 = 2;

struct Lonely {
    x: i64,
}

struct Pixel {
    x: i64,
}

enum Never {
    A,
    B,
}

enum Color {
    Red,
    Green,
}

type Row = [i64; SIZE];
type Column = [i64; 3];

interface Sized {
    fn size_of(x: Self) -> i64;
}

interface Named {
    fn name_of(x: Self) -> i64;
}

impl Named for Pixel {
    name_of = pixel_name;
}

fn pixel_name(p: Pixel) -> i64 {
    return p.x;
}

fn show<T: Named>(x: T) -> i64 {
    return name_of(x);
}

// Only a generic function that nothing instantiates with another type names Color.
fn is_red<T>(x: T, c: Color) -> bool {
    let _same: T = x;
    return c == Color.Red;
}

fn main() {
    let r: Row = [0; SIZE];
    print(r, show(Pixel(x: 1)), is_red(1, Color.Green));
}

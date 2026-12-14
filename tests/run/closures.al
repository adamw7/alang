// Closures: functions written where they are passed, which read a copy of the variables around them.
struct Person {
    name: str[16],
    age: i64,
}

fn apply(f: fn(i64) -> i64, x: i64) -> i64 {
    return f(x);
}

fn sum_of(xs: list[i64; _], f: fn(i64) -> i64) -> i64 {
    var total: i64 = 0;
    for x in xs {
        total += f(x);
    }
    return total;
}

fn each(xs: list[i64; _], f: fn(i64)) {
    for x in xs {
        f(x);
    }
}

fn twice<T>(f: fn(T) -> T, x: T) -> T {
    return f(apply_to(f, x));
}

fn apply_to<T>(g: fn(T) -> T, x: T) -> T {
    return g(x);
}

// A closure in a generic function, which calls the function the instance was given.
fn count_where<T>(xs: list[T; _], keep: fn(T) -> bool) -> i64 {
    return count_if(xs, fn(x: T) -> bool => keep(x));
}

fn count_over(xs: list[i64; _], limit: i64) -> i64 {
    return count_if(xs, fn(x: i64) -> bool => x > limit);
}

fn nearest(people: list[Person; _], target: i64) -> list[Person; 8] {
    var out: list[Person; 8] = list[Person; 8](people);
    sort_by(mut out, fn(a: Person, b: Person) -> bool => abs(a.age - target) < abs(b.age - target));
    return out;
}

const DOUBLE: fn(i64) -> i64 = fn(x: i64) -> i64 => x * 2;

fn main() {
    let k: i64 = 10;
    print(apply(fn(x: i64) -> i64 => x + k, 5), " ", twice(fn(x: i64) -> i64 => x * k, 3));
    let xs: list[i64; 8] = [3, 12, 7, 25, 10];
    print(count_over(xs, 9), " ", count_if(xs, fn(x: i64) -> bool => x % 2 == 1));
    print(count_where(xs, fn(x: i64) -> bool => x >= k), " ", count_where(["a", "bb"], fn(s: str[2]) -> bool => len(s) == 2));
    let people: list[Person; 4] = [Person(name: "Ann", age: 41), Person(name: "Bo", age: 25), Person(name: "Cy", age: 33)];
    for p in nearest(people, 30) {
        print(p.name, " ", p.age);
    }
    // Each evaluation copies the variables anew: here, once for each k2.
    var rows: list[i64; 4] = [];
    for k2 in 1..=3 {
        push(mut rows, sum_of(xs, fn(x: i64) -> i64 => x * k2));
    }
    print(rows);
    // Nested: the inner closure reads a variable of main and a parameter of the outer one.
    let base: i64 = 100;
    print(sum_of([1, 2], fn(x: i64) -> i64 => sum_of([3, 4], fn(y: i64) -> i64 => base + x * y)));
    // A closure that reads no variable is a function value.
    let inc: fn(i64) -> i64 = fn(x: i64) -> i64 {
        return x + 1;
    };
    let pick: fn(i64) -> i64 = DOUBLE;
    print(inc(1), " ", pick(21), " ", sum_of(xs, fn(x: i64) -> i64 => pick(x)), " ", inc);
    let words: list[str[16]; 4] = ["pear", "fig", "banana"];
    print(fold(words, 0, fn(m: i64, w: str[16]) -> i64 => max(m, len(w))), " ",
        min_by(words, fn(a: str[16], b: str[16]) -> bool => len(a) < len(b)), " ",
        any(words, fn(w: str[16]) -> bool => len(w) == 3), " ", transform(xs, fn(x: i64) -> i64 => x * k));
    var ys: list[i64; 8] = [5, 1, 4];
    let limit: i64 = 3;
    retain(mut ys, fn(y: i64) -> bool => y > limit);
    print(ys, " ", find_index(xs, fn(x: i64) -> bool => x * x > base));
    print(sum_of(xs, fn(x: i64) -> i64 {
        if x % 2 == 0 {
            return x;
        }
        return 0;
    }));
    let shown: fn(i64) -> i64 = fn(x: i64) -> i64 => x;
    each([1, 2], fn(x: i64) => print("each ", x, " ", shown(x)));
}

test "a closure reads a copy made when it is evaluated" {
    var n: i64 = 1;
    let first: i64 = sum_of([1, 2], fn(x: i64) -> i64 => x + n);
    n = 50;
    assert first == 5;
    assert sum_of([1], fn(x: i64) -> i64 => x + n) == 51;
}

test "a closure given to a builtin" {
    let target: str[8] = "fig";
    let names: list[str[8]; 4] = ["pear", "fig"];
    assert find_index(names, fn(w: str[8]) -> bool => w == target) == 1;
}

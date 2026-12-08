// expect: E0805
// A limit is `calls <= N` or `sum(p) <= N`, p an integer parameter, N a constant from 0 up, and only on a host fn.
const MOST: i64 = 4;
host fn note(line: str[80]) limit size <= 4 limit calls < 3 limit sum(line) <= 3;
host fn tick(n: i64) limit calls <= MOST limit calls <= 2 limit sum(nope) <= 1 limit sum(n) <= -1;

fn twice() limit calls <= 1 {
    tick(1);
    tick(2);
}

fn main() {
    note("a");
    twice();
}

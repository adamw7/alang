// rsplit_once on an empty separator traps.
fn main() {
    let sep: str[4] = "";
    print(rsplit_once("a=b=c", "="));
    print(rsplit_once("a=b", sep));
}

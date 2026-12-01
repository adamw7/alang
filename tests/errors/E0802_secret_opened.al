// expect: E0802
fn main() {
    let k: Secret<str[8]> = seal("hunter2");
    let t: str[8] = k.value;
    let m: Secret<str[8]> = Secret(value: "x");
    let n: Secret<str[8]> = Secret(..k);
    let Secret(value: v): Secret<str[8]> = k;
    print(len(declassify(k)));
}

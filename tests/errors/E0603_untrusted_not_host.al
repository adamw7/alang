// expect: E0603
// Only a host fn's parameters and reply are marked `untrusted`; elsewhere the checker follows the data itself.
fn shout(text: untrusted str[16]) -> i64 {
    return len(text);
}

fn main() {
    let untrusted: i64 = shout("hi");
    print(untrusted);
}

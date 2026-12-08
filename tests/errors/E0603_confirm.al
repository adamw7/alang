// expect: E0603
// Only a host fn can be `confirm`: the person approves what is asked of the host.
host fn pay(to: str[32], cents: i64) -> bool;

tool fn pay_bill(to: str[32], cents: i64) -> bool confirm {
    return pay(to, cents);
}

fn main() {
    print(pay_bill("a", 1));
}

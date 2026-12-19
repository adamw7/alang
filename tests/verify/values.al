// Structs, enums, matches, Options and strs.

struct Account {
    balance: i64,
    limit: i64,
}

enum Op {
    Deposit(i64),
    Withdraw(i64),
    Close,
}

fn apply(a: Account, op: Op) -> Account
    requires a.balance >= 0 and a.balance <= 1000000000
    requires a.limit >= 0 and a.limit <= 1000000000
    ensures result.balance >= 0
{
    match op {
        Op.Deposit(n) => {
            if n <= 0 or n > 1000000 {
                return a;
            }
            return Account(balance: a.balance + n, limit: a.limit);
        }
        Op.Withdraw(n) => {
            if n <= 0 or n > a.balance {
                return a;
            }
            return Account(..a, balance: a.balance - n);
        }
        Op.Close => {
            return Account(balance: 0, limit: 0);
        }
    }
}

fn day_kind(day: i64) -> i64
    requires day >= 0 and day < 7
    ensures result >= 1 and result <= 5
{
    return match day {
        0 | 6 => 5,
        1..=5 => day,
        _ => 1,
    };
}

fn first_byte(s: str[32]) -> Option<u8> {
    if len(s) == 0 {
        return Option.None;
    }
    return Option.Some(s[0]);
}

fn last_byte(s: str[32]) -> u8 {
    return s[len(s) - 1];
}

fn total(xs: list[i64; 8]) -> Option<i64>
    requires len(xs) > 0
{
    var t: i64 = 0;
    for x in xs {
        t = checked_add(t, x)?;
    }
    return Option.Some(t);
}

fn halve(x: i64) -> Option<i64>
    ensures is_none(result) or unwrap_or(result, 0) * 2 == x
{
    if x % 2 != 0 {
        return Option.None;
    }
    return Option.Some(x / 2);
}

fn quarter(x: i64) -> Option<i64>
    ensures is_none(result) or unwrap_or(result, 0) * 4 == x
{
    let h: i64 = halve(x)?;
    return halve(h);
}

fn main() {
    let a: Account = apply(Account(balance: 10, limit: 0), Op.Withdraw(4));
    print(a.balance, day_kind(3), first_byte("hi"), last_byte("hi"), total([1, 2]), quarter(8));
}

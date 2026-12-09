// A ledger that never loses a cent. Amounts arrive as text ("19.99") and become whole cents with
// `parse_decimal`, with no float on the way, so ten deposits of 0.10 make exactly 1.00. Cents are a
// distinct type: the checker refuses to add a count, an index or a raw i64 to them by mistake. An
// operation either happens in full or not at all, its outcome says which, and an `ensures` clause
// proves on every call that the money in the accounts is exactly what went in minus what came out.

const MAX_ACCOUNTS: i64 = 16;
const MAX_OPS: i64 = 32;
const MAX_SHARERS: i64 = 8;

/// An amount of money in cents.
type Cents = distinct i64;

enum Op {
    /// Open an account with a balance of 0.
    Open(str[16]),
    /// Put money into an account: the account, then the amount, such as "19.99".
    Deposit(str[16], str[24]),
    /// Take money out of an account.
    Withdraw(str[16], str[24]),
    /// Move money from the first account to the second.
    Transfer(str[16], str[16], str[24]),
    /// Move money from the first account to the others in even shares; the cents that do not divide
    /// evenly go to the first of them.
    Share(str[16], list[str[16]; MAX_SHARERS], str[24]),
}

enum Outcome {
    Done,
    UnknownAccount(str[16]),
    AlreadyOpen(str[16]),
    TooManyAccounts,
    /// Not a positive amount with at most two decimals.
    BadAmount(str[24]),
    /// The account holds less than the amount.
    Insufficient(str[16]),
    /// A balance would grow past what a ledger may hold.
    TooLarge,
}

struct Report {
    /// Every account and its balance in cents.
    balances: map[str[16], Cents; MAX_ACCOUNTS],
    /// What happened to each operation, in order.
    outcomes: list[Outcome; MAX_OPS],
}

fn amount(text: str[24]) -> Option<Cents> {
    let cents: i64 = parse_decimal(trim(text), 2)?;
    return if cents > 0 then Option.Some(Cents(cents)) else Option.None;
}

fn deposit(book: mut map[str[16], Cents; MAX_ACCOUNTS], account: str[16], c: Cents) -> Outcome {
    let Option.Some(have): Option<Cents> = get(book, account) else {
        return Outcome.UnknownAccount(account);
    };
    let Option.Some(total): Option<Cents> = checked_add(have, c) else {
        return Outcome.TooLarge;
    };
    book[account] = total;
    return Outcome.Done;
}

fn withdraw(book: mut map[str[16], Cents; MAX_ACCOUNTS], account: str[16], c: Cents) -> Outcome {
    let Option.Some(have): Option<Cents> = get(book, account) else {
        return Outcome.UnknownAccount(account);
    };
    if have < c {
        return Outcome.Insufficient(account);
    }
    book[account] = have - c;
    return Outcome.Done;
}

// Every check comes first: by the time a balance changes, nothing can fail any more.
fn share(book: mut map[str[16], Cents; MAX_ACCOUNTS], from: str[16], to: list[str[16]; MAX_SHARERS], c: Cents) -> Outcome {
    if len(to) == 0 {
        return Outcome.UnknownAccount("");
    }
    let Option.Some(have): Option<Cents> = get(book, from) else {
        return Outcome.UnknownAccount(from);
    };
    var weights: list[i64; MAX_SHARERS] = [];
    for name in to {
        if not contains(book, name) {
            return Outcome.UnknownAccount(name);
        }
        push(mut weights, 1);
    }
    if have < c {
        return Outcome.Insufficient(from);
    }
    // The parts add up to c exactly, whatever it is.
    let parts: list[i64; MAX_SHARERS] = allocate(i64(c), weights);
    var after: map[str[16], Cents; MAX_ACCOUNTS] = book;
    after[from] = have - c;
    for i, name in to {
        let Option.Some(grown): Option<Cents> = checked_add(after[name], Cents(parts[i])) else {
            return Outcome.TooLarge;
        };
        after[name] = grown;
    }
    book = after;
    return Outcome.Done;
}

fn step(book: mut map[str[16], Cents; MAX_ACCOUNTS], op: Op) -> Outcome {
    match op {
        Op.Open(name) => {
            if contains(book, name) {
                return Outcome.AlreadyOpen(name);
            }
            if len(book) == MAX_ACCOUNTS {
                return Outcome.TooManyAccounts;
            }
            book[name] = Cents(0);
            return Outcome.Done;
        }
        Op.Deposit(account, text) => {
            let Option.Some(c): Option<Cents> = amount(text) else {
                return Outcome.BadAmount(text);
            };
            let done: Outcome = deposit(mut book, account, c);
            return done;
        }
        Op.Withdraw(account, text) => {
            let Option.Some(c): Option<Cents> = amount(text) else {
                return Outcome.BadAmount(text);
            };
            let done: Outcome = withdraw(mut book, account, c);
            return done;
        }
        Op.Transfer(from, to, text) => {
            let Option.Some(c): Option<Cents> = amount(text) else {
                return Outcome.BadAmount(text);
            };
            let done: Outcome = share(mut book, from, [to], c);
            return done;
        }
        Op.Share(from, to, text) => {
            let Option.Some(c): Option<Cents> = amount(text) else {
                return Outcome.BadAmount(text);
            };
            let done: Outcome = share(mut book, from, to, c);
            return done;
        }
    }
}

// What went in minus what came out, counting only the operations that happened. Sums of up to 32
// amounts are kept in i128, where they cannot overflow.
fn net_flow(ops: list[Op; MAX_OPS], outcomes: list[Outcome; MAX_OPS]) -> i128 {
    var net: i128 = 0;
    for i, op in ops {
        if outcomes[i] == Outcome.Done {
            match op {
                Op.Deposit(_, text) => { net += i128(i64(unwrap_or(amount(text), Cents(0)))); }
                Op.Withdraw(_, text) => { net -= i128(i64(unwrap_or(amount(text), Cents(0)))); }
                _ => { }
            }
        }
    }
    return net;
}

fn held(balances: map[str[16], Cents; MAX_ACCOUNTS]) -> i128 {
    var total: i128 = 0;
    for c in values(balances) {
        total += i128(i64(c));
    }
    return total;
}

/// Applies the operations in order, each in full or not at all, and returns every balance and what happened
/// to each operation.
tool fn apply(ops: list[Op; MAX_OPS]) -> Report
    ensures len(result.outcomes) == len(ops)
    ensures held(result.balances) == net_flow(ops, result.outcomes)
{
    var book: map[str[16], Cents; MAX_ACCOUNTS] = [];
    var outcomes: list[Outcome; MAX_OPS] = [];
    for op in ops {
        let o: Outcome = step(mut book, op);
        push(mut outcomes, o);
    }
    return Report(balances: book, outcomes: outcomes);
}

fn main() {
    let r: Report = apply([
        Op.Open("ann"),
        Op.Open("bob"),
        Op.Open("cy"),
        Op.Deposit("ann", "100.00"),
        Op.Share("ann", ["ann", "bob", "cy"], "10.00"),
        Op.Transfer("bob", "cy", "1.50"),
        Op.Withdraw("cy", "50"),
        Op.Deposit("dan", "5"),
        Op.Deposit("bob", "0.001"),
        Op.Open("ann"),
    ]);
    for i, o in r.outcomes {
        print(pad_left(i + 1, 2, ' '), ". ", o);
    }
    for name, c in r.balances {
        print(pad_right(name, 4, ' '), format_decimal(i64(c), 2));
    }
}

test "ten dimes make exactly a dollar" {
    var ops: list[Op; MAX_OPS] = [Op.Open("a")];
    for _ in 0..10 {
        push(mut ops, Op.Deposit("a", "0.10"));
    }
    assert apply(ops).balances["a"] == Cents(100);
}

test "a shared bill adds up to the cent" {
    let r: Report = apply([
        Op.Open("a"),
        Op.Open("b"),
        Op.Open("c"),
        Op.Deposit("a", "10"),
        Op.Share("a", ["a", "b", "c"], "10.00"),
    ]);
    assert r.balances["a"] == Cents(334);
    assert r.balances["b"] == Cents(333);
    assert r.balances["c"] == Cents(333);
}

test "an operation that fails changes nothing" {
    let base: list[Op; MAX_OPS] = [Op.Open("a"), Op.Open("b"), Op.Deposit("a", "5")];
    let before: Report = apply(base);
    let bad: [Op; 5] = [
        Op.Withdraw("a", "5.01"),
        Op.Transfer("a", "zed", "1"),
        Op.Share("a", ["b", "nobody"], "1"),
        Op.Deposit("a", "-3"),
        Op.Deposit("a", "1.005"),
    ];
    for op in bad {
        var ops: list[Op; MAX_OPS] = base;
        push(mut ops, op);
        let after: Report = apply(ops);
        assert after.balances == before.balances;
        assert last(after.outcomes) != Option.Some(Outcome.Done);
    }
}

test "a balance past an i64 is refused, not wrapped" {
    let r: Report = apply([
        Op.Open("a"),
        Op.Deposit("a", "90000000000000000"),
        Op.Deposit("a", "90000000000000000"),
    ]);
    assert r.outcomes[2] == Outcome.TooLarge;
    assert r.balances["a"] == Cents(9_000_000_000_000_000_000);
}

// A thousand random runs of 32 operations each: the `ensures` on apply checks every one of them.
test "no run makes or loses money" {
    let names: [str[16]; 4] = ["a", "b", "c", "d"];
    let amounts: [str[24]; 6] = ["0.01", "1", "2.50", "19.99", "100", "x"];
    var rng: u64 = 2026;
    for _ in 0..1000 {
        var ops: list[Op; MAX_OPS] = [Op.Open("a"), Op.Open("b"), Op.Open("c")];
        while len(ops) < MAX_OPS limit MAX_OPS {
            let who: i64 = random_int(mut rng, 0, 3);
            let whom: i64 = random_int(mut rng, 0, 3);
            let much: i64 = random_int(mut rng, 0, 5);
            let kind: i64 = random_int(mut rng, 0, 3);
            let op: Op = match kind {
                0 => Op.Deposit(names[who], amounts[much]),
                1 => Op.Withdraw(names[who], amounts[much]),
                2 => Op.Transfer(names[who], names[whom], amounts[much]),
                _ => Op.Share(names[who], [names[who], names[whom]], amounts[much]),
            };
            push(mut ops, op);
        }
        let r: Report = apply(ops);
        assert len(r.outcomes) == MAX_OPS;
    }
}

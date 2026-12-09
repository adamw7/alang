// Retrying a flaky service without ever hammering it. The warehouse is a `host fn`; a busy or timed-out
// attempt is tried again, a refusal is not, and the order id travels with every attempt, so the warehouse
// can tell a retry from a new order and books it once. The tool's signature states its whole authority:
// `uses submit` (reaching any other host fn is E0804), and `limit calls <= 4` on the host fn is a backstop
// the runtime enforces: even a retry loop with a bug in it stops at the fifth call (R0017), before the
// warehouse is asked. Each attempt is recorded, so `alang call --replay` answers a run again exactly.

const MAX_ATTEMPTS: i64 = 4;

enum Failure {
    /// The warehouse is overloaded: try again.
    Busy,
    /// No answer in time: try again; the order id makes the retry safe.
    Timeout,
    /// The warehouse will not take the order, with its reason: trying again cannot help.
    Rejected(str[64]),
}

/// Books an order at the warehouse and returns its confirmation number. An order id it has already
/// booked returns the same confirmation without booking again.
host fn submit(order_id: str[16], sku: str[16], qty: i64, attempt: i64) -> Result<str[32], Failure>
    requires attempt >= 1 and attempt <= MAX_ATTEMPTS
    limit calls <= 4;

enum Placed {
    /// The confirmation number, and the attempt that got it.
    Confirmed(str[32], i64),
    /// The warehouse's reason for refusing.
    Refused(str[64]),
    /// Every attempt failed for a reason worth retrying; the last one.
    GaveUp(Failure),
}

type Sender = fn(str[16], str[16], i64, i64) -> Result<str[32], Failure>;

fn place(send: Sender, order_id: str[16], sku: str[16], qty: i64) -> Placed {
    var last: Failure = Failure.Timeout;
    for attempt in 1..=MAX_ATTEMPTS {
        match send(order_id, sku, qty, attempt) {
            Result.Ok(confirmation) => {
                return Placed.Confirmed(confirmation, attempt);
            }
            Result.Err(Failure.Rejected(why)) => {
                return Placed.Refused(why);
            }
            Result.Err(failure) => {
                last = failure;
            }
        }
    }
    return Placed.GaveUp(last);
}

/// Orders `qty` of an item from the warehouse under the caller's order id, retrying up to 4 times while
/// it is busy or slow. Sending the same order id again never books the order twice.
tool fn place_order(order_id: str[16], sku: str[16], qty: i64) -> Placed
    uses submit
    requires len(order_id) > 0 and len(sku) > 0
    requires qty >= 1 and qty <= 1000
{
    return place(submit, order_id, sku, qty);
}

// Warehouses to test against. A host fn has no state between calls, so the attempt number decides.
fn busy_twice(order_id: str[16], sku: str[16], qty: i64, attempt: i64) -> Result<str[32], Failure> {
    if attempt <= 2 {
        return Result.Err(Failure.Busy);
    }
    var confirmation: str[32] = "WH-";
    append(mut confirmation, order_id);
    return Result.Ok(confirmation);
}

fn never_answers(order_id: str[16], sku: str[16], qty: i64, attempt: i64) -> Result<str[32], Failure> {
    return Result.Err(Failure.Timeout);
}

fn sold_out(order_id: str[16], sku: str[16], qty: i64, attempt: i64) -> Result<str[32], Failure> {
    var why: str[64] = "";
    append(mut why, sku, " is sold out");
    return Result.Err(Failure.Rejected(why));
}

fn main() {
    print("busy twice:    ", place(busy_twice, "A-17", "tea", 3));
    print("never answers: ", place(never_answers, "A-18", "tea", 3));
    print("sold out:      ", place(sold_out, "A-19", "gold", 1));
}

test "a busy warehouse is tried again until it answers" with submit = busy_twice {
    assert place_order("A-17", "tea", 3) == Placed.Confirmed("WH-A-17", 3);
}

test "a slow warehouse is given up on after four attempts" with submit = never_answers {
    assert place_order("A-18", "tea", 3) == Placed.GaveUp(Failure.Timeout);
}

test "a refusal is final: one attempt only" with submit = sold_out {
    assert place_order("A-19", "gold", 1) == Placed.Refused("gold is sold out");
}

// A retry loop with a bug: it never stops trying. The limit on the host fn stops it at the fifth call,
// before the warehouse is asked again.
fn retry_forever(order_id: str[16]) -> str[32] {
    var attempt: i64 = 1;
    while true limit 1000 {
        if let Result.Ok(c) = submit(order_id, "tea", 1, min(attempt, MAX_ATTEMPTS)) {
            return c;
        }
        attempt += 1;
    }
    return "";
}

test "a runaway retry loop is stopped by the host fn's limit" traps R0017 with submit = never_answers {
    let c: str[32] = retry_forever("A-20");
    print(c);
}

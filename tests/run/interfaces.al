// An interface: functions that a bounded type parameter has, run as the impl for its type names.
/// Things with a price.
interface Priced {
    /// The price, in cents.
    fn cost(x: Self) -> i64;
    /// What it is called on a bill.
    fn label(x: Self) -> str[32];
}

struct Item {
    name: str[32],
    cents: i64,
}

enum Fee {
    Delivery,
    Service(i64),
}

fn item_cost(x: Item) -> i64 {
    return x.cents;
}

fn item_label(x: Item) -> str[32] {
    return x.name;
}

fn fee_cost(f: Fee) -> i64 {
    return match f {
        Fee.Delivery => 499,
        Fee.Service(c) => c,
    };
}

fn fee_label(f: Fee) -> str[32] {
    return match f {
        Fee.Delivery => "delivery",
        Fee.Service(_) => "service",
    };
}

impl Priced for Item {
    cost = item_cost;
    label = item_label;
}

impl Priced for Fee {
    cost = fee_cost;
    label = fee_label;
}

fn total<T: Priced>(xs: list[T; _]) -> i64 {
    var sum: i64 = 0;
    for x in xs {
        sum += cost(x);
    }
    return sum;
}

fn priciest<T: Priced>(xs: list[T; _]) -> str[32]
    requires len(xs) > 0
{
    var best: T = xs[0];
    for x in xs {
        if cost(x) > cost(best) {
            best = x;
        }
    }
    return label(best);
}

fn main() {
    let items: list[Item; 4] = [Item(name: "tea", cents: 350), Item(name: "cake", cents: 420)];
    let fees: list[Fee; 2] = [Fee.Delivery, Fee.Service(120)];
    print(total(items), " ", total(fees), " ", priciest(items), " ", priciest(fees));
    print(cost(Fee.Service(7)), " ", label(items[0]));
}

test "totals" {
    assert total([Item(name: "a", cents: 1), Item(name: "b", cents: 2)]) == 3;
}

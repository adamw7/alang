// type Name = distinct T; makes a type of its own from a primitive type: the same values and operations, but it
// mixes with no other type until converted, so a user id cannot be passed where an order id goes.
import "lib/ids.al" as ids;

type UserId = distinct i64;
type OrderId = distinct i64;
type Cents = distinct i64;
type Celsius = distinct f64;

struct Order {
    id: OrderId,
    user: UserId,
    total: Cents,
}

fn owner(o: Order) -> UserId {
    return o.user;
}

fn add_up(xs: list[Cents; _]) -> Cents {
    var t: Cents = Cents(0);
    for x in xs {
        t += x;
    }
    return t;
}

fn largest<T>(xs: list[T; _]) -> T {
    var best: T = xs[0];
    for x in xs {
        if compare(x, best) > 0 {
            best = x;
        }
    }
    return best;
}

fn main() {
    let o: Order = Order(id: OrderId(7), user: UserId(42), total: 250);
    let u: UserId = owner(o);
    print(u, " ", i64(u) + 1, " ", o);
    print(add_up([Cents(100), 250, o.total]), " ", sum([Cents(1), Cents(2)]));
    var users: list[UserId; 4] = [UserId(3), UserId(9), UserId(1)];
    print(largest(users), " ", largest([3, 9, 1]));
    sort(mut users);
    var spent: map[UserId, Cents; 4] = [];
    spent[u] = get_or(spent, u, Cents(0)) + o.total;
    print(users, " ", spent, " ", u == UserId(42), " ", u < UserId(40));
    let t: Celsius = Celsius(21.5);
    print(t, " ", f64(t) * 2.0, " ", to_json(o));
    let back: Option<Order> = from_json("{\"id\": 1, \"user\": 2, \"total\": 3}");
    print(back);
    let s: ids.Sku = ids.Sku(12);
    print(ids.describe(s), " ", ids.Sku("40"));
}

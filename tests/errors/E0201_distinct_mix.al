// expect: E0201 E0204
// Distinct types mix with no other type, their base included, until converted.
type UserId = distinct i64;
type OrderId = distinct i64;

fn orders_of(user: UserId) -> i64 {
    return i64(user) % 10;
}

fn main() {
    let order: OrderId = OrderId(5);
    print(orders_of(order));
    let n: i64 = 3;
    let u: UserId = n;
    let v: UserId = UserId(1) + n;
    print(u, v, UserId(1, 2));
}

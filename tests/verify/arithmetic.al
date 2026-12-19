// Overflow, division by zero, conversions and shifts: proved where the requires bound the inputs,
// and found, with a counterexample that a run confirms, where they do not.

fn midpoint(lo: i32, hi: i32) -> i32
    requires lo <= hi
{
    return (lo + hi) / 2;
}

fn index_midpoint(lo: i32, hi: i32) -> i32
    requires 0 <= lo and lo <= hi
    ensures lo <= result and result <= hi
{
    return lo + (hi - lo) / 2;
}

fn average(total: i64, count: i64) -> i64 {
    return total / count;
}

fn safe_average(total: i64, count: i64) -> i64
    requires count > 0
{
    return total / count;
}

fn small_percent(part: i64, whole: i64) -> i64
    requires whole > 0 and whole <= 1000000 and part >= 0 and part <= whole
    ensures result >= 0
{
    return part * 100 / whole;
}

fn percent(part: i64, whole: i64) -> i64
    requires whole > 0 and part >= 0 and part <= whole
    ensures result >= 0
{
    return part * 100 / whole;
}

fn to_byte(n: i64) -> u8
    requires n >= 0 and n < 256
{
    return u8(n);
}

fn truncate_byte(n: i64) -> u8 {
    return u8(n);
}

fn mask(x: u32, bits: i64) -> u32
    requires bits >= 0 and bits < 32
{
    return x & ((u32(1) << bits) - 1);
}

fn bucket(hash: u64, buckets: [i64; 16]) -> i64 {
    return buckets[hash % 16];
}

fn magnitude(x: i64) -> i64
    requires x > i64.MIN
    ensures result >= 0
{
    return abs(x);
}

fn main() {
    print(midpoint(1, 5), index_midpoint(1, 5), average(9, 3), safe_average(9, 3), percent(1, 4), small_percent(1, 4));
    print(to_byte(7), truncate_byte(7), mask(255, 4), bucket(17, [0; 16]), magnitude(-3));
}

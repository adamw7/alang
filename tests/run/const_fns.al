// A constant may call the program's functions: it is computed once, when the program is checked, so a table
// costs nothing at run time. Constants computed so may use each other, in any order.
import "lib/private.al" as p;

const POLY: u32 = 0xEDB88320;
const CRC_TABLE: [u32; 256] = crc_table();
const PRIMES: list[i64; 32] = primes_below(100);
const PRIME_SUM: i64 = sum(PRIMES) + twice(LAST_PRIME);
const LAST_PRIME: i64 = unwrap_or(last(PRIMES), 0);
const SHOUTED: i64 = p.shout(4);

fn crc_table() -> [u32; 256] {
    var t: [u32; 256] = [0; 256];
    for i in 0..256 {
        var c: u32 = u32(i);
        for k in 0..8 {
            if (c & 1) != 0 {
                c = POLY ^ (c >> 1);
            } else {
                c = c >> 1;
            }
        }
        t[i] = c;
    }
    return t;
}

fn primes_below(n: i64) -> list[i64; 32]
    requires n <= 128
{
    var composite: [bool; 128] = [false; 128];
    var out: list[i64; 32] = [];
    for i in 2..n {
        if not composite[i] {
            push(mut out, i);
            for j in (i * i)..n step i {
                composite[j] = true;
            }
        }
    }
    return out;
}

fn twice(x: i64) -> i64 {
    return 2 * x;
}

fn crc(s: str[64]) -> u32 {
    var c: u32 = 0xFFFFFFFF;
    for b in s {
        c = CRC_TABLE[i64((c ^ u32(b)) & 0xFF)] ^ (c >> 8);
    }
    return c ^ 0xFFFFFFFF;
}

fn main() {
    print(CRC_TABLE[1], " ", crc("hello") == crc32("hello"));
    print(len(PRIMES), " ", LAST_PRIME, " ", PRIME_SUM, " ", SHOUTED);
}

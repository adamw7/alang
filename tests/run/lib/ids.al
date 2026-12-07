/// A stock-keeping unit's number.
type Sku = distinct u32;

fn describe(s: Sku) -> str[16] {
    var out: str[16] = "SKU-";
    append(mut out, pad_left(u32(s), 4, '0'));
    return out;
}

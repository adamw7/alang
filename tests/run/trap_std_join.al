fn main() {
    let parts: [str[4]; 3] = ["abc", "def", "gh"];
    let ok: str[10] = join(parts, ",");
    print(ok);
    let short: str[9] = join(opaque_array_str_4_3(parts), opaque_str_1(","));
    print(short);
}

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_str_1(x: str[1]) -> str[1] {
    return x;
}

fn opaque_array_str_4_3(x: [str[4]; 3]) -> [str[4]; 3] {
    return x;
}

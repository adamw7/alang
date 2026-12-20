fn main() { var xs: list[i32; 2] = opaque_list_i32_2([]); let v: i32 = pop(mut xs); print(v); }

// The checker does not look into the functions below, so the values they return are known only when the
// program runs: the trap above happens then, as this test means, instead of being an error (E0901).

fn opaque_list_i32_2(x: list[i32; 2]) -> list[i32; 2] {
    return x;
}

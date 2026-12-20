// expect: E0403
// A type that contains itself, as a tool's parameter, is reported once, and looking for functions in it ends.
enum Tree {
    Leaf(i64),
    Node(Tree, Tree),
}

/// Counts the leaves.
tool fn leaves(t: Tree) -> i64 {
    return 0;
}

fn main(input: str[16]) {
    print(input);
}

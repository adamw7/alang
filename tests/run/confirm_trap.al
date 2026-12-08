// A host fn declared `confirm` asks the person before each call; with nobody to ask, the call is declined (R0018).
host fn delete_file(path: str[64]) -> bool confirm;

fn main() {
    print("deleting");
    let ok: bool = delete_file("notes.txt");
    print(ok);
}

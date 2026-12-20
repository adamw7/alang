struct User {
    name: str[8],
    is_admin: bool,
}

fn main(name: str[64]) {
    var u: User = User(name: "", is_admin: false);
    append(mut u.name, name);
    print("admin: ", u.is_admin);
}

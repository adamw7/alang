// The private parts of an imported file run for it, also from a generic function's copies made here.
import "lib/private.al";

fn main() {
    print(shout(1));
    print(largest([3, 9, 4]), " ", largest(["b", "a"]));
}

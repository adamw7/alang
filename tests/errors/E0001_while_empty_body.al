// expect: E0001
enum State {
    Busy,
    Done,
}

fn main() {
    let s: State = State.Busy;
    while s == State.Done {}
}

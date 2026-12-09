// Shortest routes with Dijkstra's algorithm on a binary heap (`heap_push`, `heap_pop`): the work grows
// with the edges times the log of the nodes, not with every path there is. Each way a request can go
// wrong comes back as a value the caller can act on (a place that is not on the map, too many places,
// no way through), and the tests compare every answer with a slow, simple search.

const MAX_PLACES: i64 = 32;
const MAX_EDGES: i64 = 64;
// The longest single connection, so that no route of at most MAX_PLACES - 1 legs can overflow.
const MAX_MINUTES: i64 = 100_000;

/// A connection that runs both ways.
struct Edge {
    from: str[16],
    to: str[16],
    /// How long it takes, in minutes: 0 to 100000.
    minutes: i64,
}

/// The fastest route, with every place it passes through.
struct Path {
    minutes: i64,
    stops: list[str[16]; MAX_PLACES],
}

enum Route {
    Found(Path),
    NoWay,
    /// A place named in the request that no connection reaches.
    UnknownPlace(str[16]),
    /// More than 32 different places in the connections.
    TooManyPlaces,
}

// A place still to settle, with the best time found to it so far. The heap keeps the smallest first:
// structs compare field by field, so by `minutes`.
struct Item {
    minutes: i64,
    place: i64,
}

// The connections in the compact form fast graph code uses: the arcs leaving place p are
// arcs[first[p]] up to arcs[first[p + 1]], each one (other end, minutes).
struct Graph {
    names: list[str[16]; MAX_PLACES],
    first: [i64; MAX_PLACES + 1],
    arcs: [(i64, i64); 2 * MAX_EDGES],
}

fn edge_ok(e: Edge) -> bool {
    return e.minutes >= 0 and e.minutes <= MAX_MINUTES;
}

fn place_of(g: Graph, name: str[16]) -> Option<i64> {
    let i: i64 = index_of(g.names, name);
    return if i < 0 then Option.None else Option.Some(i);
}

fn add_place(g: mut Graph, name: str[16]) -> bool {
    if contains(g.names, name) {
        return true;
    }
    if len(g.names) == MAX_PLACES {
        return false;
    }
    push(mut g.names, name);
    return true;
}

fn build(edges: list[Edge; MAX_EDGES]) -> Option<Graph> {
    var g: Graph = Graph(names: [], first: [0; MAX_PLACES + 1], arcs: [(0, 0); 2 * MAX_EDGES]);
    // Count the arcs that leave each place, then lay them out one place after another. A connection
    // from a place to itself never makes a route shorter, so it adds no arc.
    var degree: [i64; MAX_PLACES + 1] = [0; MAX_PLACES + 1];
    for e in edges {
        let a_ok: bool = add_place(mut g, e.from);
        let b_ok: bool = add_place(mut g, e.to);
        if not (a_ok and b_ok) {
            return Option.None;
        }
        if e.from != e.to {
            degree[index_of(g.names, e.from)] += 1;
            degree[index_of(g.names, e.to)] += 1;
        }
    }
    for p in 0..MAX_PLACES {
        g.first[p + 1] = g.first[p] + degree[p];
    }
    var fill: [i64; MAX_PLACES + 1] = g.first;
    for e in edges {
        if e.from != e.to {
            let a: i64 = index_of(g.names, e.from);
            let b: i64 = index_of(g.names, e.to);
            g.arcs[fill[a]] = (b, e.minutes);
            fill[a] += 1;
            g.arcs[fill[b]] = (a, e.minutes);
            fill[b] += 1;
        }
    }
    return Option.Some(g);
}

/// The fastest way from one place to another over the connections given, each of which runs both ways.
tool fn fastest(edges: list[Edge; MAX_EDGES], from: str[16], to: str[16]) -> Route
    requires all(edges, edge_ok)
{
    let Option.Some(g): Option<Graph> = build(edges) else {
        return Route.TooManyPlaces;
    };
    let Option.Some(start): Option<i64> = place_of(g, from) else {
        return Route.UnknownPlace(from);
    };
    let Option.Some(goal): Option<i64> = place_of(g, to) else {
        return Route.UnknownPlace(to);
    };
    let n: i64 = len(g.names);
    var best: [i64; MAX_PLACES] = [i64.MAX; MAX_PLACES];
    var came_from: [i64; MAX_PLACES] = [-1; MAX_PLACES];
    var done: [bool; MAX_PLACES] = [false; MAX_PLACES];
    // Each arc is followed at most once, from the place it leaves when that place is settled, and
    // pushes at most once: with the start, the heap never holds more.
    var heap: list[Item; 2 * MAX_EDGES + 1] = [];
    best[start] = 0;
    heap_push(mut heap, Item(minutes: 0, place: start));
    while len(heap) > 0 limit 2 * MAX_EDGES + 1 {
        let it: Item = heap_pop(mut heap);
        if done[it.place] {
            continue;
        }
        done[it.place] = true;
        if it.place == goal {
            break;
        }
        for k in g.first[it.place]..g.first[it.place + 1] {
            let (next, minutes): (i64, i64) = g.arcs[k];
            let t: i64 = it.minutes + minutes;
            if t < best[next] {
                best[next] = t;
                came_from[next] = it.place;
                heap_push(mut heap, Item(minutes: t, place: next));
            }
        }
    }
    if not done[goal] {
        return Route.NoWay;
    }
    // Walk back from the goal, then turn the stops around.
    var stops: list[str[16]; MAX_PLACES] = [];
    var at: i64 = goal;
    while at >= 0 limit n {
        push(mut stops, g.names[at]);
        at = came_from[at];
    }
    reverse(mut stops);
    return Route.Found(Path(minutes: best[goal], stops: stops));
}

// The slow answer, to check the fast one: relax every edge n times (Bellman-Ford). It finds the same
// shortest times whatever order things happen in.
fn slow_minutes(edges: list[Edge; MAX_EDGES], from: str[16], to: str[16]) -> i64 {
    let Option.Some(g): Option<Graph> = build(edges) else {
        return -1;
    };
    let start: i64 = index_of(g.names, from);
    let goal: i64 = index_of(g.names, to);
    var best: [i64; MAX_PLACES] = [-1; MAX_PLACES];
    best[start] = 0;
    for _ in 0..len(g.names) {
        for e in edges {
            let a: i64 = index_of(g.names, e.from);
            let b: i64 = index_of(g.names, e.to);
            if best[a] >= 0 and (best[b] < 0 or best[a] + e.minutes < best[b]) {
                best[b] = best[a] + e.minutes;
            }
            if best[b] >= 0 and (best[a] < 0 or best[b] + e.minutes < best[a]) {
                best[a] = best[b] + e.minutes;
            }
        }
    }
    return best[goal];
}

fn rail() -> list[Edge; MAX_EDGES] {
    return [
        Edge(from: "Lisbon", to: "Madrid", minutes: 540),
        Edge(from: "Madrid", to: "Barcelona", minutes: 150),
        Edge(from: "Barcelona", to: "Paris", minutes: 400),
        Edge(from: "Madrid", to: "Paris", minutes: 610),
        Edge(from: "Paris", to: "London", minutes: 140),
        Edge(from: "Paris", to: "Brussels", minutes: 85),
        Edge(from: "Brussels", to: "Amsterdam", minutes: 110),
        Edge(from: "Paris", to: "Frankfurt", minutes: 240),
        Edge(from: "Brussels", to: "Cologne", minutes: 110),
        Edge(from: "Cologne", to: "Frankfurt", minutes: 65),
        Edge(from: "Amsterdam", to: "Cologne", minutes: 160),
        Edge(from: "Frankfurt", to: "Berlin", minutes: 240),
        Edge(from: "Cologne", to: "Berlin", minutes: 260),
        Edge(from: "Berlin", to: "Warsaw", minutes: 330),
        Edge(from: "Frankfurt", to: "Munich", minutes: 195),
        Edge(from: "Munich", to: "Vienna", minutes: 240),
        Edge(from: "Vienna", to: "Budapest", minutes: 155),
        Edge(from: "Berlin", to: "Prague", minutes: 260),
        Edge(from: "Prague", to: "Vienna", minutes: 240),
        Edge(from: "Warsaw", to: "Krakow", minutes: 140),
        Edge(from: "Krakow", to: "Vienna", minutes: 400),
        Edge(from: "Reykjavik", to: "Akureyri", minutes: 300),
    ];
}

fn show(r: Route) {
    match r {
        Route.Found(p) => {
            // 32 names of at most 16 bytes, and 31 separators of 3.
            let line: str[608] = join(p.stops, " - ");
            print(p.minutes, " min: ", line);
        }
        Route.NoWay => {
            print("no way through");
        }
        Route.UnknownPlace(name) => {
            print("not on the map: ", name);
        }
        Route.TooManyPlaces => {
            print("too many places");
        }
    }
}

fn main() {
    show(fastest(rail(), "Lisbon", "Warsaw"));
    show(fastest(rail(), "Amsterdam", "Budapest"));
    show(fastest(rail(), "London", "Krakow"));
    show(fastest(rail(), "Paris", "Akureyri"));
    show(fastest(rail(), "Paris", "Rome"));
}

test "the route and its time" {
    let r: Route = fastest(rail(), "Lisbon", "Warsaw");
    let Route.Found(p): Route = r else {
        panic("no route");
    };
    // Through Barcelona, not on the direct train from Madrid to Paris.
    assert p.minutes == 540 + 150 + 400 + 85 + 110 + 260 + 330;
    assert p.stops == ["Lisbon", "Madrid", "Barcelona", "Paris", "Brussels", "Cologne", "Berlin", "Warsaw"];
}

test "the same times as the slow search, between every two places" {
    let edges: list[Edge; MAX_EDGES] = rail();
    var names: list[str[16]; MAX_PLACES] = [];
    for e in edges {
        if not contains(names, e.from) {
            push(mut names, e.from);
        }
        if not contains(names, e.to) {
            push(mut names, e.to);
        }
    }
    for a in names {
        for b in names {
            let slow: i64 = slow_minutes(edges, a, b);
            match fastest(edges, a, b) {
                Route.Found(p) => { assert_eq(p.minutes, slow); }
                Route.NoWay => { assert_eq(slow, -1); }
                _ => { panic("unexpected answer"); }
            }
        }
    }
}

test "a request that cannot be met is an answer, not a crash" {
    assert fastest(rail(), "Paris", "Rome") == Route.UnknownPlace("Rome");
    assert fastest(rail(), "Paris", "Reykjavik") == Route.NoWay;
    assert fastest([], "A", "B") == Route.UnknownPlace("A");
    let here: Route = fastest(rail(), "Paris", "Paris");
    assert here == Route.Found(Path(minutes: 0, stops: ["Paris"]));
}

test "64 connections from a place to itself fit" {
    var edges: list[Edge; MAX_EDGES] = [];
    for _ in 0..MAX_EDGES {
        push(mut edges, Edge(from: "A", to: "A", minutes: 7));
    }
    assert fastest(edges, "A", "A") == Route.Found(Path(minutes: 0, stops: ["A"]));
}

test "a 33rd place is refused" {
    var edges: list[Edge; MAX_EDGES] = [];
    for i in 0..33 {
        push(mut edges, Edge(from: "hub", to: str[16](i), minutes: 1));
    }
    assert fastest(edges, "hub", "1") == Route.TooManyPlaces;
}

test "a negative time breaks the contract" traps R0006 {
    fastest([Edge(from: "A", to: "B", minutes: -5)], "A", "B");
}

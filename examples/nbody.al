// The n-body benchmark: the Sun and the four giant planets, moved by gravity in small steps. Every
// float operation ALang has is correctly rounded, so the energies printed here are bit for bit the
// same on every machine, in the interpreter and in the C that `alang build` writes. A thousand steps
// run 185,000 statements, and `alang call` reports exactly that many every time.

const BODIES: i64 = 5;
const SOLAR_MASS: f64 = 4.0 * f64.PI * f64.PI;
const DAYS_PER_YEAR: f64 = 365.24;
// One step is a hundredth of a year: the speeds are in astronomical units per year.
const DT: f64 = 0.01;
// The most steps a tool call may ask for: under two million statements.
const MAX_STEPS: i64 = 10_000;

struct Body {
    x: f64,
    y: f64,
    z: f64,
    vx: f64,
    vy: f64,
    vz: f64,
    mass: f64,
}

/// Where a body is and how fast it moves, after a run.
struct State {
    /// Position, in astronomical units.
    x: f64,
    y: f64,
    z: f64,
    /// Speed, in astronomical units per year.
    speed: f64,
}

const JUPITER: Body = Body(
    x: 4.84143144246472090e+00,
    y: -1.16032004402742839e+00,
    z: -1.03622044471123109e-01,
    vx: 1.66007664274403694e-03 * DAYS_PER_YEAR,
    vy: 7.69901118419740425e-03 * DAYS_PER_YEAR,
    vz: -6.90460016972063023e-05 * DAYS_PER_YEAR,
    mass: 9.54791938424326609e-04 * SOLAR_MASS,
);

const SATURN: Body = Body(
    x: 8.34336671824457987e+00,
    y: 4.12479856412430479e+00,
    z: -4.03523417114321381e-01,
    vx: -2.76742510726862411e-03 * DAYS_PER_YEAR,
    vy: 4.99852801234917238e-03 * DAYS_PER_YEAR,
    vz: 2.30417297573763929e-05 * DAYS_PER_YEAR,
    mass: 2.85885980666130812e-04 * SOLAR_MASS,
);

const URANUS: Body = Body(
    x: 1.28943695621391310e+01,
    y: -1.51111514016986312e+01,
    z: -2.23307578892655734e-01,
    vx: 2.96460137564761618e-03 * DAYS_PER_YEAR,
    vy: 2.37847173959480950e-03 * DAYS_PER_YEAR,
    vz: -2.96589568540237556e-05 * DAYS_PER_YEAR,
    mass: 4.36624404335156298e-05 * SOLAR_MASS,
);

const NEPTUNE: Body = Body(
    x: 1.53796971148509165e+01,
    y: -2.59193146099879641e+01,
    z: 1.79258772950371181e-01,
    vx: 2.68067772490389322e-03 * DAYS_PER_YEAR,
    vy: 1.62824170038242295e-03 * DAYS_PER_YEAR,
    vz: -9.51592254519715870e-05 * DAYS_PER_YEAR,
    mass: 5.15138902046611451e-05 * SOLAR_MASS,
);

const PLANETS: [Body; BODIES] = [
    Body(x: 0.0, y: 0.0, z: 0.0, vx: 0.0, vy: 0.0, vz: 0.0, mass: SOLAR_MASS),
    JUPITER,
    SATURN,
    URANUS,
    NEPTUNE,
];

// The Sun moves against the planets' momentum, so that the system as a whole stands still.
fn offset_momentum(bodies: mut [Body; BODIES]) {
    var px: f64 = 0.0;
    var py: f64 = 0.0;
    var pz: f64 = 0.0;
    for b in bodies {
        px += b.vx * b.mass;
        py += b.vy * b.mass;
        pz += b.vz * b.mass;
    }
    bodies[0].vx = -px / SOLAR_MASS;
    bodies[0].vy = -py / SOLAR_MASS;
    bodies[0].vz = -pz / SOLAR_MASS;
}

fn start() -> [Body; BODIES] {
    var bodies: [Body; BODIES] = PLANETS;
    offset_momentum(mut bodies);
    return bodies;
}

// Kinetic energy plus the potential energy of every pair. Gravity neither makes nor loses energy, so
// this changes only by the small error of stepping in time.
fn energy(bodies: [Body; BODIES]) -> f64 {
    var e: f64 = 0.0;
    for i in 0..BODIES {
        let b: Body = bodies[i];
        e += 0.5 * b.mass * (b.vx * b.vx + b.vy * b.vy + b.vz * b.vz);
        for j in i + 1..BODIES {
            let dx: f64 = b.x - bodies[j].x;
            let dy: f64 = b.y - bodies[j].y;
            let dz: f64 = b.z - bodies[j].z;
            e -= b.mass * bodies[j].mass / sqrt(dx * dx + dy * dy + dz * dz);
        }
    }
    return e;
}

// One step: every pair pulls on each other, then every body moves at its new speed.
fn advance(bodies: mut [Body; BODIES]) {
    for i in 0..BODIES {
        for j in i + 1..BODIES {
            let dx: f64 = bodies[i].x - bodies[j].x;
            let dy: f64 = bodies[i].y - bodies[j].y;
            let dz: f64 = bodies[i].z - bodies[j].z;
            let d2: f64 = dx * dx + dy * dy + dz * dz;
            let mag: f64 = DT / (d2 * sqrt(d2));
            let mi: f64 = bodies[i].mass * mag;
            let mj: f64 = bodies[j].mass * mag;
            bodies[i].vx -= dx * mj;
            bodies[i].vy -= dy * mj;
            bodies[i].vz -= dz * mj;
            bodies[j].vx += dx * mi;
            bodies[j].vy += dy * mi;
            bodies[j].vz += dz * mi;
        }
    }
    for i in 0..BODIES {
        bodies[i].x += DT * bodies[i].vx;
        bodies[i].y += DT * bodies[i].vy;
        bodies[i].z += DT * bodies[i].vz;
    }
}

fn run(steps: i64) -> [Body; BODIES] {
    var bodies: [Body; BODIES] = start();
    for _ in 0..steps {
        advance(mut bodies);
    }
    return bodies;
}

/// The total energy of the Sun, Jupiter, Saturn, Uranus and Neptune after `steps` steps of a hundredth of
/// a day each, from their positions on 1 January 2000. The same on every machine, to the last bit.
tool fn energy_after(steps: i64) -> f64
    requires steps >= 0 and steps <= MAX_STEPS
{
    return energy(run(steps));
}

/// Where each body is, Sun first, after `steps` steps of a hundredth of a year each.
tool fn positions_after(steps: i64) -> [State; BODIES]
    requires steps >= 0 and steps <= MAX_STEPS
{
    let bodies: [Body; BODIES] = run(steps);
    var out: [State; BODIES] = [State(x: 0.0, y: 0.0, z: 0.0, speed: 0.0); BODIES];
    for i, b in bodies {
        out[i] = State(x: b.x, y: b.y, z: b.z, speed: sqrt(b.vx * b.vx + b.vy * b.vy + b.vz * b.vz));
    }
    return out;
}

fn main() {
    print("energy at the start:         ", fixed(energy(start()), 9));
    print("after 1000 steps (10 years): ", fixed(energy_after(1000), 9));
    let jupiter: State = positions_after(1000)[1];
    print("Jupiter is at (", fixed(jupiter.x, 6), ", ", fixed(jupiter.y, 6), ", ", fixed(jupiter.z, 6), ")");
}

test "matches the published n-body figures" {
    // The values every implementation of the benchmark prints, to nine decimals.
    let before: str[16] = fixed(energy(start()), 9);
    let after: str[16] = fixed(energy_after(1000), 9);
    assert before == "-0.169075164";
    assert after == "-0.169087605";
}

test "the system as a whole stands still" {
    var px: f64 = 0.0;
    for b in start() {
        px += b.vx * b.mass;
    }
    assert abs(px) < 1e-15;
}

test "energy drifts by less than a thousandth in 50 years" {
    let e0: f64 = energy(start());
    let e1: f64 = energy_after(5000);
    assert abs((e1 - e0) / e0) < 0.001;
}

test "the same run gives the same bits" {
    assert energy_after(777) == energy_after(777);
    assert positions_after(10) == positions_after(10);
}

test "too many steps break the contract" traps R0006 {
    energy_after(MAX_STEPS + 1);
}

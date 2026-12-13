// One invoice from three kinds of work. Hours, products and subscriptions are priced differently, and tax
// applies to some of them only; an `interface` names what every billable thing must have, an `impl` per
// type says which functions those are, and generic functions bounded by it (`<T: Billable>`) total any of
// them. There are no classes, methods or dynamic dispatch: each call is chosen while checking. Money is
// whole cents throughout (`parse_decimal`, `div_round`, `format_decimal`), and the due date is a number of
// days, moved off a weekend (`parse_date`, `weekday`, `format_date`).
//
//   bin/alang call examples/invoices.al invoice '{"issued": "2026-12-04", "tax": "23", "hours": [{"task": "Review", "minutes": 90, "rate_cents": 12000}], "products": [], "plans": []}'

const MAX_LINES: i64 = 24;

interface Billable {
    /// The price before tax, in cents.
    fn cents(x: Self) -> i64;
    /// One line of text for the invoice.
    fn label(x: Self) -> str[48];
    /// Whether tax is due on it.
    fn taxed(x: Self) -> bool;
}

/// Time spent, billed by the minute and rounded to the cent.
struct Hours {
    task: str[32],
    minutes: i64,
    /// The rate for an hour.
    rate_cents: i64,
}

/// Goods, at a price for each.
struct Product {
    sku: str[16],
    qty: i64,
    unit_cents: i64,
}

enum Plan {
    Basic,
    Pro,
    Team,
}

/// Months of a plan, paid ahead; a year or more is 2 months free. Subscriptions are not taxed here.
struct Subscription {
    plan: Plan,
    months: i64,
}

fn hours_cents(h: Hours) -> i64 {
    return div_round(h.minutes * h.rate_cents, 60);
}

fn hours_label(h: Hours) -> str[48] {
    var s: str[48] = "";
    append(mut s, str[24](truncate(h.task, 24, "...")), ", ", h.minutes / 60, "h");
    if h.minutes % 60 != 0 {
        append(mut s, " ", h.minutes % 60, "min");
    }
    return s;
}

fn always(h: Hours) -> bool {
    return true;
}

impl Billable for Hours {
    cents = hours_cents;
    label = hours_label;
    taxed = always;
}

fn product_cents(p: Product) -> i64 {
    return p.qty * p.unit_cents;
}

fn product_label(p: Product) -> str[48] {
    var s: str[48] = "";
    append(mut s, p.sku, " x ", p.qty);
    return s;
}

fn product_taxed(p: Product) -> bool {
    return true;
}

impl Billable for Product {
    cents = product_cents;
    label = product_label;
    taxed = product_taxed;
}

fn monthly(p: Plan) -> i64 {
    return match p {
        Plan.Basic => 900,
        Plan.Pro => 2900,
        Plan.Team => 9900,
    };
}

fn plan_cents(s: Subscription) -> i64 {
    let free: i64 = if s.months >= 12 then 2 * (s.months / 12) else 0;
    return (s.months - free) * monthly(s.plan);
}

fn plan_label(s: Subscription) -> str[48] {
    var t: str[48] = "";
    append(mut t, variant_name(s.plan), " plan, ", s.months, if s.months == 1 then " month" else " months");
    return t;
}

fn plan_taxed(s: Subscription) -> bool {
    return false;
}

impl Billable for Subscription {
    cents = plan_cents;
    label = plan_label;
    taxed = plan_taxed;
}

struct Line {
    text: str[48],
    cents: i64,
    taxed: bool,
}

/// Adds a line for each thing, of any type that is Billable.
fn add_lines<T: Billable>(lines: mut list[Line; MAX_LINES], xs: list[T; _]) {
    for x in xs {
        push(mut lines, Line(text: label(x), cents: cents(x), taxed: taxed(x)));
    }
}

/// The total of any Billable things: one function for all three types.
fn subtotal<T: Billable>(xs: list[T; _]) -> i64 {
    var sum: i64 = 0;
    for x in xs {
        sum += cents(x);
    }
    return sum;
}

struct Invoice {
    lines: list[Line; MAX_LINES],
    subtotal: i64,
    tax: i64,
    total: i64,
    /// When it must be paid: 30 days after it is issued, or the Monday after if that is a weekend.
    due: str[10],
}

/// The tax on the taxed lines, rounded half away from zero; the rate is in hundredths of a percent.
fn tax_on(lines: list[Line; MAX_LINES], rate_bp: i64) -> i64 {
    var base: i64 = 0;
    for l in lines {
        if l.taxed {
            base += l.cents;
        }
    }
    return div_round(base * rate_bp, 10000);
}

fn due_date(issued: i64) -> i64 {
    let due: i64 = issued + 30;
    return match weekday(due) {
        6 => due + 2,
        7 => due + 1,
        _ => due,
    };
}

/// Makes an invoice for hours worked, products sold and plans paid ahead. Hours and products are taxed at
/// the given rate; plans are not.
tool fn invoice(
    /// The date it is issued, YYYY-MM-DD.
    issued: str[10],
    /// The tax rate in percent, with up to 2 decimals: "23", "8.25".
    tax: str[8],
    hours: list[Hours; 8],
    products: list[Product; 8],
    plans: list[Subscription; 8],
) -> Result<Invoice, str[64]>
    requires all(hours, fair_hours)
    requires all(products, fair_product)
    requires all(plans, fair_plan)
{
    let day: i64 = ok_or(parse_date(issued), "issued is not a date: YYYY-MM-DD")?;
    let rate_bp: i64 = ok_or(parse_decimal(trim(tax), 2), "tax is not a number such as 23 or 8.25")?;
    if rate_bp < 0 or rate_bp > 10000 {
        return Result.Err("tax must be between 0 and 100 percent");
    }
    if day > days_from_date(9999, 11, 1) {
        return Result.Err("issued is too late for a due date");
    }
    var lines: list[Line; MAX_LINES] = [];
    add_lines(mut lines, hours);
    add_lines(mut lines, products);
    add_lines(mut lines, plans);
    let sub: i64 = subtotal(hours) + subtotal(products) + subtotal(plans);
    let t: i64 = tax_on(lines, rate_bp);
    return Result.Ok(Invoice(lines: lines, subtotal: sub, tax: t, total: sub + t, due: format_date(due_date(day))));
}

fn fair_hours(h: Hours) -> bool {
    return h.minutes > 0 and h.minutes <= 10000 and h.rate_cents >= 0 and h.rate_cents <= 1000000;
}

fn fair_product(p: Product) -> bool {
    return p.qty > 0 and p.qty <= 10000 and p.unit_cents >= 0 and p.unit_cents <= 10000000;
}

fn fair_plan(s: Subscription) -> bool {
    return s.months >= 1 and s.months <= 36;
}

/// 1234567 cents as "12,345.67".
fn money(cents: i64) -> str[32] {
    var s: str[32] = "";
    if cents < 0 {
        push(mut s, '-');
    }
    append(mut s, group_digits(abs(cents) / 100, ','), ".", pad_left(abs(cents) % 100, 2, '0'));
    return s;
}

fn render(inv: Invoice) {
    for l in inv.lines {
        print(pad_right(l.text, 34, ' '), pad_left(money(l.cents), 12, ' '), if l.taxed then "" else "  (no tax)");
    }
    print(repeat("-", 46));
    print(pad_right("Subtotal", 34, ' '), pad_left(money(inv.subtotal), 12, ' '));
    print(pad_right("Tax", 34, ' '), pad_left(money(inv.tax), 12, ' '));
    print(pad_right("Total", 34, ' '), pad_left(money(inv.total), 12, ' '));
    print("Due ", inv.due);
}

fn main() {
    let r: Result<Invoice, str[64]> = invoice("2026-12-04", "23",
        [Hours(task: "Code review", minutes: 90, rate_cents: 12000),
        Hours(task: "Moving the billing database over", minutes: 485, rate_cents: 12000)],
        [Product(sku: "YK-5C", qty: 3, unit_cents: 5500)],
        [Subscription(plan: Plan.Team, months: 12), Subscription(plan: Plan.Basic, months: 1)]);
    match r {
        Result.Ok(inv) => { render(inv); }
        Result.Err(why) => { print("error: ", why); }
    }
}

test "every kind of line is priced by its own impl" {
    assert cents(Hours(task: "a", minutes: 1, rate_cents: 100)) == 2;
    assert cents(Product(sku: "b", qty: 3, unit_cents: 250)) == 750;
    assert cents(Subscription(plan: Plan.Pro, months: 24)) == 20 * 2900;
    assert label(Hours(task: "Review", minutes: 125, rate_cents: 0)) == "Review, 2h 5min";
}

test "tax is due on hours and products, not on plans" {
    let inv: Invoice = unwrap_or(invoice("2026-01-05", "8.25",
        [Hours(task: "Setup", minutes: 60, rate_cents: 10000)],
        [Product(sku: "cable", qty: 2, unit_cents: 1000)],
        [Subscription(plan: Plan.Basic, months: 1)]), Invoice(lines: [], subtotal: 0, tax: 0, total: 0, due: ""));
    assert inv.subtotal == 10000 + 2000 + 900;
    assert inv.tax == 990;
    assert inv.total == inv.subtotal + inv.tax;
    assert len(inv.lines) == 3;
    assert not inv.lines[2].taxed;
}

test "the lines add up to the subtotal" {
    let inv: Invoice = unwrap_or(invoice("2026-12-04", "23", [Hours(task: "x", minutes: 7, rate_cents: 999)],
        [Product(sku: "y", qty: 9, unit_cents: 1)], []), Invoice(lines: [], subtotal: 0, tax: 0, total: 0, due: ""));
    var sum: i64 = 0;
    for l in inv.lines {
        sum += l.cents;
    }
    assert sum == inv.subtotal;
}

test "a due date on a weekend moves to the Monday" {
    // 2026-12-05 is a Saturday: 30 days later, 2027-01-04, is a Monday.
    assert due_date(unwrap_or(parse_date("2026-12-05"), 0)) == unwrap_or(parse_date("2027-01-04"), 0);
    // 2026-12-02 + 30 is Friday 2027-01-01; 2026-12-03 + 30 is a Saturday.
    assert format_date(due_date(unwrap_or(parse_date("2026-12-02"), 0))) == "2027-01-01";
    assert format_date(due_date(unwrap_or(parse_date("2026-12-03"), 0))) == "2027-01-04";
}

test "bad dates and rates are errors, not traps" {
    assert invoice("4 Dec", "23", [], [], []) == Result.Err("issued is not a date: YYYY-MM-DD");
    assert invoice("2026-12-04", "23%", [], [], []) == Result.Err("tax is not a number such as 23 or 8.25");
    assert invoice("2026-12-04", "120", [], [], []) == Result.Err("tax must be between 0 and 100 percent");
}

test "money is grouped and keeps its cents" {
    assert money(123456789) == "1,234,567.89";
    assert money(5) == "0.05";
    assert money(-1050) == "-10.50";
}

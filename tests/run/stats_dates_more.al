// hypot, cbrt, tanh, percentile, mode, parse_time, day_of_year and iso_week.
fn bits(x: f64) -> str[24] {
    let r: str[24] = fixed(x, 17);
    return r;
}

fn main() {
    print(hypot(3.0, 4.0), " ", hypot(-5.0, 12.0), " ", hypot(0.0, -0.0), " ", hypot(f64.INFINITY, f64.NAN), " ", is_nan(hypot(1.0, f64.NAN)));
    print(hypot(1e200, 1e200) / 1e200, " ", hypot(3e-200, 4e-200) * 1e200, " ", hypot(f32(3.0), f32(4.0)), " ", bits(hypot(1.0, 1.0)));
    print(hypot(f64.MAX, f64.MAX), " ", hypot(f64.MIN_POSITIVE, f64.MIN_POSITIVE) / f64.MIN_POSITIVE, " ", hypot(1e300, 1.0) / 1e300);
    print(cbrt(27.0), " ", cbrt(-8.0), " ", cbrt(1000.0), " ", cbrt(0.001), " ", cbrt(-0.0), " ", cbrt(f64.INFINITY), " ", is_nan(cbrt(f64.NAN)));
    print(cbrt(64.0) == 4.0, " ", cbrt(2.0), " ", bits(cbrt(3.0)), " ", cbrt(f32(125.0)), " ", cbrt(f64.MAX), " ", cbrt(5e-324) > 0.0);
    print(tanh(0.0), " ", tanh(-0.0), " ", tanh(1.0), " ", tanh(-0.5), " ", tanh(30.0), " ", tanh(-30.0), " ", bits(tanh(0.001)));
    print(bits(tanh(1e-10)), " ", bits(tanh(0.5)), " ", tanh(f32(0.25)), " ", is_nan(tanh(f64.NAN)), " ", tanh(f64.INFINITY), " ", tanh(-f64.INFINITY));
    let xs: list[i64; 8] = [15, 20, 35, 40, 50];
    print(percentile(xs, 0.0), " ", percentile(xs, 25.0), " ", percentile(xs, 40.0), " ", percentile(xs, 50.0), " ", percentile(xs, 90.0), " ", percentile(xs, 100.0));
    print(percentile([3.0, 1.0, 2.0], 50.0), " ", percentile([7], 33.0), " ", percentile([u64.MAX, 0], 50.0), " ", percentile([-1.0, f64.INFINITY], 0.0));
    print(percentile([1.0, 2.0], 75.0), " ", xs, " ", percentile([f64.INFINITY, f64.INFINITY], 50.0), " ", percentile([i8(-5), i8(5)], 50.0));
    print(mode([3, 1, 3, 1, 2]), " ", mode([7]), " ", mode([u64.MAX, 1, u64.MAX]), " ", mode([i8(-1), i8(-1), i8(2)]), " ", mode([5, 4, 3]));
    let arr: [u8; 4] = [200, 9, 200, 9];
    print(mode(arr), " ", arr);
    print(parse_time("09:30"), " ", parse_time("00:00"), " ", parse_time("23:59:59"), " ", parse_time("12:00:01"));
    print(parse_time("24:00"), " ", parse_time("12:60"), " ", parse_time("12:00:60"), " ", parse_time("9:30"), " ", parse_time(" 09:30"), " ", parse_time("09-30"), " ", parse_time("09:30:"));
    print(day_of_year(0), " ", day_of_year(days_from_date(2024, 12, 31)), " ", day_of_year(days_from_date(2026, 12, 31)), " ", day_of_year(days_from_date(2026, 3, 1)));
    print(day_of_year(days_from_date(1, 1, 1)), " ", day_of_year(days_from_date(9999, 12, 31)));
    print(iso_week(days_from_date(2027, 1, 1)), " ", iso_week(days_from_date(2026, 1, 1)), " ", iso_week(days_from_date(2024, 12, 30)), " ", iso_week(days_from_date(2021, 1, 3)));
    print(iso_week(days_from_date(2026, 12, 7)), " ", iso_week(days_from_date(1, 1, 1)), " ", iso_week(days_from_date(9999, 12, 31)), " ", iso_week(days_from_date(2020, 12, 31)));
    let (year, week): (i64, i64) = iso_week(unwrap_or(parse_date("2026-06-15"), 0));
    print(year, "-W", pad_left(week, 2, '0'));
}

test "percentiles at the ends are the extremes" {
    let xs: list[f64; 4] = [2.5, -1.0, 9.0];
    assert percentile(xs, 0.0) == -1.0;
    assert percentile(xs, 100.0) == 9.0;
    assert percentile(xs, 50.0) == median(xs);
}

test "a percentile above 100 traps" traps R0013 {
    assert percentile([1.0], 100.5) > 0.0;
}

test "the mode of nothing traps" traps R0013 {
    let none: list[i64; 2] = [];
    assert mode(none) == 0;
}

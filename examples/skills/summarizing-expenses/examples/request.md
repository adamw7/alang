# A request to summarize

```json
{"csv": "date,category,amount\n2026-11-01,rent,1450.00\n2026-11-02,groceries,82.17\n2026-11-03,groceries,14.5"}
```

gives `{"categories": [{"name": "rent", "cents": 145000, "rows": 1}, {"name": "groceries", "cents": 9667, "rows": 2}], "total_cents": 154667, "bad_lines": [], "skipped": 0}`.

# A line that is skipped

A refund is a negative amount. A thousands separator splits the line into four fields:

```json
{"csv": "date,category,amount\n2026-11-05,food,12.00\n2026-11-06,travel,1,204.30\n2026-11-07,food,-2.50"}
```

gives `{"categories": [{"name": "food", "cents": 950, "rows": 2}], "total_cents": 950, "bad_lines": [3], "skipped": 1}`.
Line 3 should have been sent as `2026-11-06,travel,1204.30`.

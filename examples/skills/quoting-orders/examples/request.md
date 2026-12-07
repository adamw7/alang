These come from the price list of `examples/orders_host.py`: `tea` 350, `cake` 420, `teapot` 9900 cents.

# An item the shop does not sell

```json
{"lines": [{"sku": "tea", "qty": 2}, {"sku": "cake", "qty": 1}, {"sku": "scones", "qty": 4}]}
```

gives `{"total_cents": 1120, "unknown": ["scones"], "note": null}`: 11.20 for the tea and the cake, and the shop
has no `scones`. `Tea` would be unknown too: codes are matched with their case.

# Free shipping

```json
{"lines": [{"sku": "teapot", "qty": 1}, {"sku": "tea", "qty": 1}]}
```

gives `{"total_cents": 10250, "unknown": [], "note": "free shipping"}`.

# The same item on two lines

```json
{"lines": [{"sku": "tea", "qty": 1}, {"sku": "tea", "qty": 2}]}
```

gives `{"total_cents": 1050, "unknown": [], "note": null}`: the lines add up.

# A quantity of 0

```json
{"lines": [{"sku": "tea", "qty": 0}, {"sku": "cake", "qty": 1}]}
```

fails with `{"code": "R0006", "title": "precondition failed"}`, the contract `requires all(lines, sensible)`
broken, and prices not even the cake: leave the tea out.

---
name: summarizing-expenses
description: "Sum a CSV export of expenses per category with the summarize tool of examples/expenses.al. Use when the user shares bank or card transactions, a budget sheet or receipts and asks where the money went."
license: MIT
---
# Summarizing expenses

1. Get the rows into the CSV `summarize` takes: a header line, then one `date,category,amount` line per
   expense. Always send the header `date,category,amount` first: the first line is never counted, so an
   export without one would lose its first expense without a word.
   - Fields are split at every comma, with no quoting: drop currency symbols and thousands separators
     (`$1,204.30` is `1204.30`), and take commas out of categories. Keep each field within 64 bytes.
   - The amount is in units with at most two decimals (`12.50`, `-3.07`). Give expenses as positive amounts
     and refunds as negative ones, even when the export writes them the other way round.
   - Put a category on rows that have none, and keep the user's own names for categories, at most 32 bytes
     each (a longer one is skipped, not cut). Names are matched exactly, so write each the same way every
     time: `Food` and `food` would be two categories.
2. Call `summarize` with `{"csv": "<the text>"}`. At most 16384 bytes go in one call: split a longer export
   by month and add the results up yourself; each call has its own limit of 32 categories.
3. Read the result: `categories` comes largest total first, in cents; `total_cents` is their sum. Write cents
   as money (`145000` is `1450.00`).
4. If `skipped` is not 0, say so, and show the lines in `bad_lines` (numbered from 1, the header being line 1)
   so the user can fix them. `bad_lines` keeps only the first 16: when `skipped` is larger, say that there are
   more. A line is skipped when it does not have three fields, its amount is not money, its category is over
   32 bytes, or it brings a 33rd category: merge small categories and call again.

See [examples of what to send](examples/request.md).

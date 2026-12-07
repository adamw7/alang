---
name: quoting-orders
description: "Price a shopping list with the quote tool of examples/orders.al, which asks the shop for each item's price. Use when the user asks what an order would cost, whether the shop sells something, or whether an order ships free."
license: MIT
---
# Quoting orders

`quote` only prices. It orders, reserves and charges nothing: never tell the user an order was placed.

1. Send one line per item: `sku`, the shop's code for it, and `qty`.
   - Codes are matched exactly, case included: `Tea` is not `tea`. Use the codes the user or the shop gives;
     with only an item's name, you may try the name as its code, and a code the shop does not know comes back
     in `unknown`.
   - `qty` is a whole number from 1 to 1000; one line outside that fails the whole call (`R0006`, precondition
     failed) and prices nothing. Leave out items the user wants none of, and split more than 1000 of one item
     into several lines of the same code: they add up.
   - At most 16 lines. With more items, quote them in several calls and add up the totals yourself; the note
     on free shipping then goes by the sum, which ships free from 100.00 (10000 cents).
2. Call `quote` with `{"lines": [...]}`.
3. Read the quote:
   - `total_cents` is in cents: write it as money (`1120` is `11.20`), with no currency sign the shop did not
     give. It counts only what the shop sells.
   - `unknown` lists the codes the shop does not sell, which the total leaves out. Name them and say so; do not
     swap in a similar item without asking.
   - `note` is `null` or a line for the buyer, such as `free shipping`: pass it on as it is.
   - Prices are the shop's at the time of the call, and a later call may differ: quote again rather than reuse
     an old total.
4. `R0015` (host call failed) means the shop did not answer: say the price could not be had, and give no
   estimate.

See [examples of what to send](examples/request.md).

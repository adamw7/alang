These come from a server whose host keeps the key `whsec_test`, the key webhook.al's tests use.

# A genuine body

```json
{"body": "{\"order\": 1042, \"paid\": 4200}", "signature": "98ea952d3ea39bc34e19d8e2efc2d840c5e5264a87ef2098754cb147984e1f46"}
```

gives `"Genuine"`.

# The same body, re-serialised

The JSON means the same, but its bytes are not the ones signed:

```json
{"body": "{\"order\":1042,\"paid\":4200}", "signature": "98ea952d3ea39bc34e19d8e2efc2d840c5e5264a87ef2098754cb147984e1f46"}
```

gives `"Forged"`. So does a changed amount, `{"order": 1042, "paid": 42000}`.

# A signature in the wrong form

The prefix of the header left on:

```json
{"body": "{\"order\": 1042, \"paid\": 4200}", "signature": "sha256=98ea952d3ea39bc34e19d8e2efc2d840c5e5264a87ef2098754cb147984e1f46"}
```

fails with `{"code": "bad_arguments", "message": "signature: string is 71 bytes, capacity is 64"}`.

In uppercase:

```json
{"body": "{\"order\": 1042, \"paid\": 4200}", "signature": "98EA952D3EA39BC34E19D8E2EFC2D840C5E5264A87EF2098754CB147984E1F46"}
```

gives `"Malformed"`.

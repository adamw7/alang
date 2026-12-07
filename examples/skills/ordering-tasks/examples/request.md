# Planning a party

"I need to book the venue and draw up the guest list, send the invites once both are done, collect RSVPs, and
order catering when I have the venue and the RSVPs":

```json
{"tasks": [{"name": "book venue", "deps": []}, {"name": "send invites", "deps": ["book venue", "guest list"]}, {"name": "guest list", "deps": []}, {"name": "order catering", "deps": ["book venue", "collect rsvps"]}, {"name": "collect rsvps", "deps": ["send invites"]}]}
```

gives `{"Order": [["book venue", "guest list", "send invites", "collect rsvps", "order catering"]]}`.

# A task that waits for more than 4

`launch` waits for five tasks, so a milestone, `prep done`, waits for four of them:

```json
{"tasks": [{"name": "launch", "deps": ["prep done", "press release"]}, {"name": "prep done", "deps": ["site", "docs", "pricing", "support"]}, {"name": "site", "deps": []}, {"name": "docs", "deps": []}, {"name": "pricing", "deps": []}, {"name": "support", "deps": []}, {"name": "press release", "deps": ["pricing"]}]}
```

gives `{"Order": [["site", "docs", "pricing", "support", "prep done", "press release", "launch"]]}`: shown to the
user without `prep done`.

# A loop

```json
{"tasks": [{"name": "write draft", "deps": ["get feedback"]}, {"name": "get feedback", "deps": ["write draft"]}, {"name": "pick topic", "deps": []}, {"name": "publish", "deps": ["write draft"]}]}
```

gives `{"Cycle": [["write draft", "get feedback", "publish"]]}`. The loop is `write draft` and `get feedback`;
`publish` only waits for it. `pick topic` is not stuck, so it can be ordered on its own:

```json
{"tasks": [{"name": "pick topic", "deps": []}]}
```

gives `{"Order": [["pick topic"]]}`.

# A name spelled two ways

```json
{"tasks": [{"name": "deploy", "deps": ["tests"]}, {"name": "test", "deps": []}]}
```

gives `{"UnknownDependency": ["deploy", "tests"]}`: `deploy` should wait for `test`.

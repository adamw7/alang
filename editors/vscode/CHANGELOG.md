# Changelog

## Unreleased

- Highlighting, hovers and completion know `div_ceil`, `checked_div`, `checked_pow`, `mod_inverse` and `html_unescape`.
- Highlighting, hovers and completion know `rsplit_once`; the hovers of `trim`, `trim_start`, `trim_end` and
  `round` describe their second argument (`trim(s, chars)`, `round(x, decimals)`).
- f-strings are highlighted, `f"n = {n}"`, with the code between braces highlighted as code and `{{` `}}` as
  escapes; highlighting, hovers and completion know `concat`, the builtin an f-string calls.
- Hovers of the character builtins (`is_alpha`, `is_digit`, `is_upper`, `to_upper`, `capitalize`,
  `eq_ignore_case`, ...) describe what they do with a `u32` code point and with Unicode text.
- Highlighting, hovers and completion know `re_group`; `re_match`'s hover describes named groups, lookarounds
  and backreferences.
- Highlighting, hovers and completion know `trust`, which vouches for the untrusted reply of a host fn.
- Highlighting, hovers and completion know the time-zone builtins (`utc_offset`, `from_local`); the hover of
  `format_datetime` describes its form with a zone.
- Hovers of the builtins that take a function (`sort_by`, `any`, `fold`, `transform`, ...) say it may be a
  closure.
- Highlighting, hovers and completion know the new builtins for regex groups and for moving between `Option`
  and `Result` (`re_captures`, `ok_or`, `ok`); `re_find`'s hover describes its optional starting position.
- Highlighting, hovers and completion know the new keywords (`priv`, `distinct`, `interface`, `impl`, `uses`,
  `confirm`, and `prints` after a test's name) and types (`i128`, `u128`, `deque`, `Self`).
- Highlighting, hovers and completion know the new builtins for addresses, hashes, UUIDs, globs and bytes
  (`is_ip`, `is_public_ip`, `cidr_contains`, `sha1`, `sha512`, `hmac_sha1`, `hmac_sha512`, `totp`,
  `base32_encode`, `base32_decode`, `is_uuid`, `uuid_v5`, `glob_match`, `edit_distance`, `json_len`,
  `json_keys`, `query_set`, `url_join`, `parse_duration`, `format_duration`, `format_time`, `try_convert`,
  `swap_bytes`, `read_le`, `read_be`, `push_le`, `push_be`).
- Highlighting, hovers and completion know the new builtins for money, URLs, JSON, escaping, text, statistics
  and dates (`format_decimal`, `parse_decimal`, `allocate`, `div_round`, `url_scheme`, `url_host`, `url_port`,
  `url_path`, `query_get`, `json_get`, `html_escape`, `base64url_encode`, `base64url_decode`, `csv_field`,
  `collapse_space`, `truncate`, `mode`, `percentile`, `cbrt`, `hypot`, `tanh`, `parse_time`, `day_of_year`,
  `iso_week`), those of deques (`push_front`) and those of flag sets (`complement`, `to_bits`, `from_bits`).
- Highlighting, hovers and completion know `Secret<T>` and its builtins (`seal`, `declassify`, `secret_eq`,
  `hmac_sha256`).
- Highlighting, hovers and completion know the new list, map and set builtins (`extend`, `fill`, `rotate`,
  `is_sorted`, `product`, `min_index`, `max_index`, `lower_bound`, `upper_bound`, `fold`, `transform`, `zip`,
  `get`, `first_key`, `last_key`, `floor_key`, `ceil_key`, `is_subset`, `symmetric_difference`).
- Highlighting, hovers and completion know the new builtins (`unwrap_or`, `is_some`, `is_none`, `is_ok`,
  `is_err`, `assert_eq`, `strip_prefix`, `strip_suffix`, `split_once`, `repeat`, `min_by`, `max_by`, `swap`,
  `pop_front`, `union`, `intersection`, `difference`), and the `?` that takes the value out of an Option or Result.
- Highlighting, hovers and completion know the new builtins (`count_ones`, `leading_zeros`, `trailing_zeros`,
  `rotl`, `rotr`, `keys`, `values`, `variants`, `hash`, `to_base`).
- *Apply every ALang fix* now runs from `"editor.codeActionsOnSave": {"source.fixAll.alang": "explicit"}`:
  a request for exactly that kind got no action before.
- A file's diagnostics no longer depend on which check finished last: saving re-checks every open file, and
  checking main.al (which reports on the lib.al it imports) could wipe what checking lib.al had just
  reported there, such as a warning. Each file now shows every check's latest report on it, once.
- An end-to-end suite (`npm run test:e2e`) runs the extension inside a real VS Code.

## 0.1.0

- First release: highlighting (also in Markdown ```` ```alang ```` blocks), snippets, `alang check` diagnostics
  on open and save with quick fixes and links to docs/ERRORS.md, formatting with `alang fmt`, hovers,
  completion and signature help for every builtin, an outline, and Run / Run test / Debug / Call / Fuzz code
  lenses.

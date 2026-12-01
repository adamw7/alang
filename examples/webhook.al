// Checking a webhook's signature with a key the caller must never see. The host keeps the key and hands it over as a
// Secret<str[64]>: the program signs with it (hmac_sha256) and compares in constant time (secret_eq), but cannot print,
// compare or return it; `alang call` records it as {"secret": "redacted"}.
//
//   bin/alang call examples/webhook.al verify '{"body": "{\"paid\": 42}", "signature": "..."}' --hosts hosts.json

/// The key the sender signs its webhooks with, which the host keeps.
host fn signing_key() -> Secret<str[64]>;

enum Verdict {
    /// The body is signed with the key: it comes from the sender, unchanged.
    Genuine,
    /// The signature is not the key's: the body was forged or changed on the way.
    Forged,
    /// The signature is not 64 hexadecimal digits.
    Malformed,
}

/// Whether `signature`, 64 lowercase hexadecimal digits, is the HMAC-SHA256 of `body` under `key`.
fn signed(key: Secret<str[64]>, body: str[_], signature: str[_]) -> Verdict {
    if len(signature) != 64 or not all_hex(signature) {
        return Verdict.Malformed;
    }
    // Constant time: how long it takes does not tell an attacker how much of a forged signature was right.
    return if secret_eq(hmac_sha256(key, body), signature) then Verdict.Genuine else Verdict.Forged;
}

fn all_hex(s: str[_]) -> bool {
    for c in s {
        if not is_hex_digit(c) or is_upper(c) {
            return false;
        }
    }
    return true;
}

/// Checks that a webhook's body carries the signature only the holder of the signing key can make.
tool fn verify(
    /// The body exactly as received.
    body: str[4096],
    /// The signature header: the HMAC-SHA256 of the body, in lowercase hexadecimal.
    signature: str[64],
) -> Verdict {
    return signed(signing_key(), body, signature);
}

fn main() {
    let key: Secret<str[64]> = seal("key");
    let body: str[64] = "The quick brown fox jumps over the lazy dog";
    print(signed(key, body, "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8"));
    print(signed(key, "The quick brown fox jumps over the lazy cat", "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8"));
    print(signed(key, body, "not hex"));
}

fn test_key() -> Secret<str[64]> {
    return seal("whsec_test");
}

test "a body signed with the key is genuine" with signing_key = test_key {
    let body: str[4096] = "{\"paid\": 42}";
    let mac: str[64] = hmac_sha256(test_key(), body);
    assert verify(body, mac) == Verdict.Genuine;
}

test "a changed body or another key is forged" with signing_key = test_key {
    let mac: str[64] = hmac_sha256(seal("another key"), "{\"paid\": 42}");
    assert verify("{\"paid\": 42}", mac) == Verdict.Forged;
    assert verify("{\"paid\": 4200}", hmac_sha256(test_key(), "{\"paid\": 42}")) == Verdict.Forged;
}

test "a signature that is not hex is malformed" with signing_key = test_key {
    assert verify("{}", "F7BC83F430538424B13298E6AA6FB143EF4D59A14946175997479DBC2D1A3CD8") == Verdict.Malformed;
    assert verify("{}", "") == Verdict.Malformed;
}

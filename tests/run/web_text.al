// The parts of URLs, json_get, html_escape, csv_field, Base64 for URLs, truncate and collapse_space.
fn url(s: str[128]) {
    print(url_scheme(s), " ", url_host(s), " ", url_port(s), " ", url_path(s));
}

fn main() {
    url("HTTPS://Example.COM:8080/a/b?q=1#top");
    url("https://good.com@evil.com/x");
    url("https://user:pw@[::1]:443");
    url("http://a.b?x");
    url("ws://h_1.example-2.org:65535/");
    url("ftp://files.example.com/pub");
    url("custom+v1.2-x://h/p#f?not-query");
    url("https://a.com:/p");
    // Not URLs: no //, a \, a space, a second @, a bad port or host, no host, bytes beyond ASCII.
    url("mailto:ann@example.com");
    url("https://evil.com\\@good.com/");
    url("https://a.com/b c");
    url("https://a@b@c.com/");
    url("https://a.com:65536/");
    url("https://a.com:80x/");
    url("https://a!b.com/");
    url("https:///path");
    url("https://[]/");
    url("https://[::1/");
    url("1http://a.com/");
    url("https://caf\u{e9}.com/");
    url("");
    let u: str[128] = "https://a.com/search?q=a+b%21&n=1&flag&e=&q=second&%71x=3&bad=%zz";
    print(query_get(u, "q"), " ", query_get(u, "n"), " ", query_get(u, "flag"), " ", query_get(u, "e"), " ", query_get(u, "qx"));
    print(query_get(u, "bad"), " ", query_get(u, "missing"), " ", query_get("https://a.com/p", "q"), " ", query_get("https://a.com/?#q=1", "q"));
    print(query_get("https://a.com/?a=1&&b=2#c=3", "b"), " ", query_get("https://a.com/?=v", ""), " ", query_get("not a url?q=1", "q"));

    let doc: str[256] = "{\"items\": [{\"name\": \"tea\", \"price\": 4.5}, {\"name\": \"caf\\u00e9 \\\"x\\\"\", \"tags\": []}], \"a/b\": true, \"m~n\": null, \"\": 0}";
    print(json_get(doc, "/items/0/name"), " ", json_get(doc, "/items/0/price"), " ", json_get(doc, "/items/1/name"));
    print(json_get(doc, "/items/1/tags"), " ", json_get(doc, "/a~1b"), " ", json_get(doc, "/m~0n"), " ", json_get(doc, "/"));
    print(json_get(doc, "/items/2"), " ", json_get(doc, "/items/01"), " ", json_get(doc, "/items/-"), " ", json_get(doc, "/nope"), " ", json_get(doc, "items"));
    print(json_get(doc, "/items/0/name/x"), " ", json_get(doc, "/a~2b"), " ", json_get("[1, [2, 3]]", ""), " ", json_get(" [1, [2, 3]] ", "/1/1"));
    print(json_get("{\"k\": 1, \"k\": 2}", "/k"), " ", json_get("{\"k\": 1, \"k\": 2}", ""), " ", json_get("{\"\\u006b\": 5}", "/k"), " ", json_get("\"\\ud83d\\ude00\"", ""));
    // A value ends where its text does, before the whitespace after it.
    let pretty: str[64] = "{\n  \"count\": 42 ,\n  \"list\": [ ]\n}\n";
    print(json_get(pretty, "/count"), " ", parse_i64(unwrap_or(json_get(pretty, "/count"), "")), " ", json_get(pretty, "/list"), " ", json_get("{ } ", ""));
    // Not JSON: a trailing comma, two values, a lone surrogate, a bad number, a control byte, too deep.
    print(json_get("[1,]", ""), " ", json_get("1 2", ""), " ", json_get("\"\\ud800\"", ""), " ", json_get("01", ""), " ", json_get("\"a\tb\"", ""), " ", json_get("", ""));
    var deep: str[256] = "";
    for i in 0..65 {
        push(mut deep, '[');
    }
    for i in 0..65 {
        push(mut deep, ']');
    }
    print(json_get(deep, ""), " ", json_get(str[256](deep[1..129]), "/0/0"));
    print(json_get("{\"a\": -1.5e+3, \"b\": false}", "/a"), " ", json_get("{\"a\": {}, \"b\": false}", "/a"), " ", json_get("{\"a\": 1}", "/b"));
    // A pointer longer than the text names nothing in it: in C its tokens are never written past the text's capacity.
    let small: str[4] = "{}";
    var far: str[256] = "/";
    for i in 0..200 {
        push(mut far, 'a');
    }
    print(json_get(small, far), " ", json_get(str[8]("{\"ab\":1}"), "/ab"), " ", json_get(str[4]("[7]"), "/0"), " ", json_get(str[4]("[7]"), "/00000"));

    print(html_escape("<a href=\"x\">Tom & 'Jerry'</a>"), " ", html_escape(""));
    print(csv_field("plain"), " ", csv_field("a,b"), " ", csv_field("say \"hi\""), " ", csv_field("two\nlines"), " ", csv_field("a;b", ';'), " ", csv_field("a,b", ';'));
    print(csv_field("=1+2"), " ", csv_field("+33"), " ", csv_field("-5"), " ", csv_field("-x"), " ", csv_field("@sum"), " ", csv_field("=a,b"), " ", csv_field(""));
    var row: str[64] = "";
    append(mut row, csv_field("Smith, Ann"), ",", csv_field("12.50"), ",", csv_field("=HYPERLINK()"));
    print(row);
    let fields: list[str[16]; 4] = split_csv(row);
    print(fields);
    print(base64url_encode(""), " ", base64url_encode("f"), " ", base64url_encode("fo"), " ", base64url_encode("foo"), " ", base64url_encode("hi?>"));
    let bytes: list[u8; 4] = [251, 255, 191];
    print(base64url_encode(bytes), " ", hex_encode(unwrap_or(base64url_decode("-_-_"), "")), " ", base64url_decode("aGk_"), " ", base64url_decode("Zg"), " ", base64url_decode("Zg=="));
    print(base64url_decode("Zg="), " ", base64url_decode("Z"), " ", base64url_decode("a+b/"), " ", base64url_decode(""), " ", base64url_decode("Zm9v"));
    let token: str[64] = base64url_encode(unwrap_or(hex_decode(hmac_sha256("key", "payload")), ""));
    print(token, " ", len(token));

    print(truncate("hello world", 8, "..."), "|", truncate("hello world", 11, "..."), "|", truncate("hello", 3), "|", truncate("hello", 0), "|");
    print(truncate("h\u{e9}llo", 2), "|", truncate("h\u{e9}llo", 3), "|", truncate("\u{e9}\u{e9}", 3, "~"), "|", truncate("abc", u8(2)), "|", truncate("abc", 3, "..."), "|");
    let page: str[64] = "a long page of text that a small field cannot hold";
    let summary: str[16] = str[16](truncate(page, 16, "..."));
    print(summary, " ", len(summary));
    print(collapse_space("  a \n\t b  c "), "|", collapse_space(""), "|", collapse_space(" \r\n "), "|", collapse_space("x"), "|");
}

test "the host decides, not the start" {
    assert url_host("https://api.example.com.evil.net/") == Option.Some("api.example.com.evil.net");
    assert url_host("https://api.example.com@evil.net/") == Option.Some("evil.net");
}

test "a max below the length of the suffix traps" traps R0013 {
    assert len(truncate("abc", 2, "...")) == 2;
}

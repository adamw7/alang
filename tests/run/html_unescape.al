// html_unescape: named, decimal and hexadecimal character references, and what is not one.
fn main() {
    print(html_unescape("a &lt; b &amp;amp; c&#39;s &quot;x&quot; &gt;&apos;"), "|", html_unescape(""), "|", html_unescape("&"));
    print(html_unescape("caf&eacute; &Eacute; &euro;5 &mdash; &thetasym;&AElig;&zwnj;&zwj;&yuml;&zeta;"));
    print(html_unescape("&#x27;&#X41;&#x1F600;&#128512;&#0065;&#10;&#x10FFFF;") == "'A\u{1f600}\u{1f600}A\n\u{10ffff}");
    // Read as Windows-1252, as browsers do; no character at all.
    print(html_unescape("&#146;&#x80;&#129;") == "\u{2019}\u{20ac}\u{81}", " ", html_unescape("&#0;&#xD800;&#x110000;&#99999999999999999999;"));
    // Not references: they stay as they are.
    print(html_unescape("&; &#; &#x; &#xg; &#12a; &#65 &amp &AMP; &nope; &thetasyms; &toolonganame; & amp; &&lt;"));
    print(html_unescape("a?b=1&copy=2&lt"), "|", html_unescape("&#x"), "|", html_unescape("&#"), "|", html_unescape("&am"), "|", html_unescape("&l\u{e9};"));
    let full: str[4] = "&lt;";
    print(html_unescape(full), " ", cap(html_unescape(full)));
    let s: str[64] = "<a href=\"x\">Tom & 'Jerry' &amp;</a>";
    let e: str[128] = html_escape(s);
    print(html_unescape(e) == s);
}

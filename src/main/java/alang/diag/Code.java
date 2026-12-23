package alang.diag;

/**
 * Every diagnostic and runtime trap has a stable code. Agents can look codes up with
 * {@code alang explain <CODE>}. Codes are never reused for a different meaning.
 */
public enum Code {
    // ---- syntax ----
    E0001("syntax error",
        "The source does not match the ALang grammar (grammar/ALang.g4). The hint usually names the fix.",
        "let x: i32 = 1 + 2 * 3;   // ok\nif (a && b) { }          // error: use `and`, parentheses are optional"),

    // ---- names ----
    E0101("unknown name",
        "A variable or constant is used but was never declared in scope.",
        "let y: i32 = x + 1;  // error if no `x` is in scope"),
    E0102("unknown function",
        "A call names a function, struct or builtin that does not exist.",
        "let n: i64 = length(xs);  // error: the builtin is `len`"),
    E0103("unknown type",
        "A type name is not a primitive type and no struct or enum with that name exists, or a struct or enum is given "
            + "the wrong number of type arguments: one per type parameter, as in Option<i64> or Pair<i64, str[8]>, and none "
            + "for one without type parameters.",
        "let p: Pointt = Point(x: 1, y: 2);  // typo\nlet m: Option = Option.None;      // error: write Option<i64>"),
    E0104("duplicate declaration",
        "Two top-level items (functions, structs, enums, constants) share a name, or a struct/enum declares the same field/variant twice.",
        "fn f() { }\nfn f() { }  // error"),
    E0105("name already in use",
        "ALang has no shadowing: a local name cannot reuse the name of another local in the same function, a parameter, a constant or a type.",
        "let x: i32 = 1;\nif c { let x: i32 = 2; }  // error: pick a new name"),
    E0106("unknown field",
        "The struct type has no field with this name, or a struct literal names a field that does not exist.",
        "struct P { x: i32 }\nlet v: i32 = p.y;  // error"),
    E0107("unknown enum variant",
        "The enum has no variant with this name.",
        "enum Color { Red, Green }\nlet c: Color = Color.Blue;  // error"),
    E0108("reserved name",
        "The name is reserved for a builtin function, or for a built-in type every program has (Option<T>, "
            + "Result<T, E> and Secret<T>), and cannot be used for a declaration.",
        "fn print() { }  // error: `print` is a builtin\nenum Option { None }  // error: Option<T> is built in"),
    E0109("private declaration",
        "A declaration marked `priv` belongs to the file that declares it: its constants, types and functions are its own "
            + "helpers, which no other file can name, call or use as a type, whether it imports the file plainly or with "
            + "`as`. Use one of the file's other declarations, or remove `priv` where the declaration is meant for other "
            + "files. A `tool fn` and `fn main` are entry points, and cannot be private.",
        "// lib.al\npriv fn clean(s: str[64]) -> str[64] { return trim(s); }\n// main.al\nimport \"lib.al\";\n"
            + "let t: str[64] = clean(\" a \");  // error: `clean` is private to lib.al"),

    // ---- types ----
    E0201("type mismatch",
        "A value of one type is used where another type is required. ALang never converts implicitly; convert explicitly with a conversion call such as i64(x) or f64(n).",
        "let a: i32 = 1;\nlet b: i64 = a;       // error\nlet c: i64 = i64(a);  // ok"),
    E0202("literal out of range",
        "An integer literal does not fit the type it is used as.",
        "let b: u8 = 300;  // error: u8 holds 0..255"),
    E0203("invalid operand",
        "The operator is not defined for the operand type(s), e.g. `+` on bool, `<` on structs, `%` on floats, or `-` on unsigned integers.",
        "let s: bool = true + false;  // error"),
    E0204("wrong number of arguments",
        "A call passes more or fewer arguments than the function, variant or builtin accepts.",
        "fn f(a: i32) { }\nf(1, 2);  // error"),
    E0205("cannot assign to immutable value",
        "Only `var` locals and `mut` parameters can be modified. `let` locals, loop variables, match bindings, plain parameters and constants are read-only.",
        "let x: i32 = 1;\nx = 2;  // error: declare with `var x: i32 = 1;`"),
    E0206("invalid assignment target",
        "The left side of an assignment must be a variable, field or element of a variable.",
        "Color.Red = Color.Green;  // error"),
    E0207("mut argument mismatch",
        "A `mut` parameter must receive `mut place` at the call site, with exactly the parameter's type; a plain parameter must not be marked `mut`.",
        "fn inc(x: mut i32) { x += 1; }\ninc(mut n);  // ok\ninc(n);      // error: write `mut n`"),
    E0208("aliased mut argument",
        "A variable passed as `mut` may not appear anywhere else in the same call. This guarantees the callee has exclusive access. "
            + "Likewise, the body of `for x in mut xs` changes xs only through x, and cannot use xs otherwise.",
        "append(mut s, s);            // error: copy first: let t: str[16] = s; append(mut s, t);\nswap(mut xs[i], mut xs[j]);  // error: i and j may be equal"),
    E0209("not a constant expression",
        "Constants, array sizes, capacities and repeat counts must be computable at compile time: literals, other "
            + "constants, operators, conversions and literals of structs, enums and arrays. A top-level constant may "
            + "also call the program's functions with constant arguments; it is then computed when the program is "
            + "checked, within 100 million steps, and that computation may not print, call a host fn, trap or depend "
            + "on the constant itself. Such a constant's value comes after the types are checked, so it cannot be a "
            + "size or a capacity, and default values cannot call functions.",
        "const TABLE: [u32; 256] = crc_table();  // ok: computed once, when checked\n"
            + "const N: i64 = f();\n"
            + "fn first(xs: [i64; N]) -> i64 { }       // error: N is known only after the types"),
    E0210("invalid size",
        "Array lengths and str/list capacities must be integer constants between 1 and 1048576. Only a set of an enum "
            + "whose variants carry no values, set[Perm], may leave its capacity out: it holds every variant.",
        "let a: [i32; 0] = [];  // error"),
    E0211("condition must be bool",
        "Conditions of `if`, `while`, `assert`, `requires`, `ensures` and operands of and/or/not must have type bool. There is no truthiness.",
        "if n { }       // error\nif n != 0 { }  // ok"),
    E0212("cannot index",
        "Only arrays, lists and strings can be indexed, and the index must be an integer.",
        "let p: Point = ...;\nlet v: i32 = p[0];  // error"),
    E0213("bad struct literal",
        "A struct literal names each field at most once and gives every field that has no default value: Point(x: 1, y: 2). "
            + "Point(..p, y: 0) takes the fields it does not name from p, which is a variable, a constant or a field of "
            + "one; P() builds a struct whose fields all have defaults.",
        "let p: Point = Point(x: 1);  // error: missing field `y`"),
    E0214("invalid conversion",
        "Conversions are written as a call to a primitive type, e.g. i32(x), f64(n), u8(c). Numeric types convert to each other; bool converts to integers; a str converts to integers and to f64 (i64(\"42\"), f64(\"2.5\")). Nothing converts to bool: compare instead (x != 0). str[N](s) and list[T; N](xs) change only the capacity of a str or of a list of T; str[N](x) of a number or bool is its text, as print writes it.",
        "let b: bool = bool(1);  // error: write 1 != 0"),
    E0215("mut call not allowed here",
        "A call that passes a `mut` argument must be a statement on its own, or the whole right-hand side of a let/var/assignment/return or of `while let P =`. This keeps evaluation order obvious.",
        "print(pop(mut xs));          // error\nlet top: i32 = pop(mut xs);  // ok\nprint(top);"),
    E0216("type cannot be inferred",
        "The expression needs a type annotation from context, e.g. an empty array literal `[]` must be assigned to a typed list. "
            + "split, words, join and replace take their type from the variable they are stored in; split and words may also be what a for loop goes through. "
            + "An f-string, f\"n = {n}\", and the other functions that make text (fixed, pad_left, to_json, ...) are written out by "
            + "print, append and panic, or take the type of the str they are stored in: let line: str[64] = f\"n = {n}\"; then pass line on. "
            + "A value of a struct or enum with type parameters takes their types from where it goes, or from its fields or payload: "
            + "Option.None needs a typed variable, parameter or comparison, and a type parameter must be in a field's or payload's type.",
        "print([]);  // error\nprint(Option.None);  // error\nlet m: Option<i64> = Option.None;  // ok"),
    E0217("`_` capacity not allowed here",
        "A `_` in place of a capacity or length, as in str[_], list[T; _] or [T; _], is allowed only in the type of a "
            + "function parameter: the function then takes a str, list or array of any capacity there, and each call "
            + "runs a copy of it made for the capacities of its arguments. Variables, fields, return values and "
            + "conversions need a constant, and so do the parameters of a tool fn (its JSON schema states them) and "
            + "of main.",
        "fn total(xs: list[i64; _]) -> i64 { ... }  // ok: takes any list of i64\nlet s: str[_] = \"a\";                 // error: write str[64]"),
    E0218("misplaced default value",
        "A parameter's default value, `n: i64 = 3`, is a constant that a call leaving the argument out passes instead. "
            + "A call leaves out arguments from the end only, so every parameter after one with a default needs one too. "
            + "A `mut` parameter refers to the caller's variable, so it has none, and neither has a parameter whose type "
            + "is not fixed (a `_` capacity, a type parameter or a function type) nor the input of `main`. A field's default "
            + "value, `retries: i64 = 3` in a struct, is a constant that a struct value leaving the field out takes; a field "
            + "whose type mentions a type parameter has none.",
        "fn greet(name: str[16], times: i64 = 1) { ... }  // ok: greet(\"ann\") passes times = 1\n"
            + "fn bad(times: i64 = 1, name: str[16]) { ... }  // error: name needs a default too"),
    E0219("missing type",
        "Every let and var states its type: there is no inference, so the type of a variable is always written where "
            + "it is declared. Where the type of the value is known, the diagnostic names it and `alang fix` writes it "
            + "in. A str or list literal says nothing about the capacity it needs, so choose that yourself.",
        "let n = len(xs);              // error: fix writes `let n: i64 = len(xs);`\n"
            + "var name: str[32] = \"ann\";   // ok: room for names of up to 32 bytes"),
    E0220("invalid distinct type",
        "`type UserId = distinct i64;` declares a type of its own with the values and operations of a primitive type "
            + "(an integer, a float, bool), which mixes with no other type until converted: UserId(x) makes one, i64(id) "
            + "takes the number back. Only a primitive type can be the base, and a distinct type has no type parameters; "
            + "for anything else, declare a struct.",
        "type Email = distinct str[64];      // error: the base is not a primitive type\n"
            + "struct Email { address: str[64], } // ok\n"
            + "type UserId = distinct i64;         // ok"),
    E0221("missing impl",
        "A function of an interface runs the function that the impl for its argument's type names, and a function with a "
            + "bound, fn total<T: Priced>, takes only types with an impl of each interface its bound names. Write the impl, "
            + "naming a function of the program for each function of the interface; inside a generic function, a value of a "
            + "type parameter has the functions of the interfaces in its bound only.",
        "interface Priced { fn cost(x: Self) -> i64; }\n"
            + "fn item_cost(x: Item) -> i64 { return x.cents; }\n"
            + "impl Priced for Item { cost = item_cost; }  // now cost(item) and total(items) work\n"
            + "fn total<T: Priced>(xs: list[T; _]) -> i64 { ... cost(x) ... }  // ok: T is bounded by Priced"),
    E0222("invalid interface or impl",
        "An interface lists functions whose first parameter is the type, `Self`, read-only, with types of fixed capacities and "
            + "no type parameters, defaults or functions. An impl names, for each of them, a function of the program whose "
            + "parameters and result have exactly those types, with the impl's type for `Self`; one type has at most one impl "
            + "of an interface. Only a function's type parameters have bounds.",
        "interface Shown { fn show(x: Self) -> str[32]; }\n"
            + "impl Shown for Point { show = point_text; }  // point_text(p: Point) -> str[32]\n"
            + "impl Shown for Point { show = other; }       // error: Point has an impl of Shown already"),

    // ---- control flow ----
    E0301("missing return",
        "A function with a return type must return a value on every path. Loops are not considered to always return.",
        "fn signum(x: i32) -> i32 { if x > 0 { return 1; } }  // error: add a final return"),
    E0302("break/continue outside loop",
        "`break` and `continue` can only be used inside `while` or `for` loops.",
        "fn f() { break; }  // error"),
    E0303("bad return",
        "A function without a return type cannot return a value, and a function with one must return a value.",
        "fn f() { return 1; }  // error"),
    E0305("statement has no effect",
        "Only calls can be used as expression statements.",
        "x + 1;  // error: did you mean x += 1;"),
    E0306("non-exhaustive match",
        "A match must cover every enum variant (or both bool values), or end with a `_ => { }` arm. Matches on integers and strings always need `_`.",
        "match c { Color.Red => { } }  // error: Color.Green not covered"),
    E0307("unreachable or duplicate match arm",
        "A pattern is listed twice, or appears after `_`.",
        "match n { _ => { } 1 => { } }  // error"),
    E0308("pattern mismatch",
        "The pattern does not fit the type of the matched value, or binds the wrong number of payload values.",
        "match shape { Shape.Circle => { } }  // error: write Shape.Circle(r) or Shape.Circle(_)"),
    E0309("let else does not leave",
        "The else block of `let P: T = e else { ... };` runs when the pattern does not match, and then the names of the "
            + "pattern have no value; so it must not reach its end: it returns, breaks, continues or panics.",
        "let Option.Some(n): Option<i64> = parse_i64(s) else { print(\"bad\"); };  // error: add return"),
    E0310("misplaced `?`",
        "`e?` takes the value out of e, an Option or a Result, and when there is none returns the Option.None or Result.Err "
            + "from the function at once. So e must be an Option or a Result, and the function must return the same kind: "
            + "an Option for an Option; for a Result, a Result whose error type can hold e's. Tests, contracts and default "
            + "values have nothing to return from.",
        "fn first_digit(s: str[8]) -> i64 { let n: i64 = parse_i64(s)?; return n; }  // error: return Option<i64>"),
    E0311("loop value",
        "A `for` or `while` loop gives a value when it is the whole value of a let, var, assignment or return and ends "
            + "with `else`: `let i: i64 = for i, x in xs { if x == 0 { break i; } } else -1;`. `break v;` leaves it with the "
            + "value v, and the value after `else` is its value when it ends without a break. Such a loop is left only "
            + "with a value, and a loop that is not one is left with a plain `break;`. A `break v;` leaves the innermost "
            + "loop around it that gives a value, and any loops inside that one.",
        "let i: i64 = for i, x in xs { if x == 0 { break; } } else -1;  // error: break i;"),

    // ---- memory, termination ----
    E0401("recursion is not allowed",
        "ALang forbids recursion (direct or indirect) so that every program has a stack bound known at compile time and always terminates. Rewrite the algorithm with a loop and an explicit, fixed-capacity work list.",
        "fn fact(n: u64) -> u64 { return n * fact(n - 1); }  // error"),
    E0402("stack bound exceeded",
        "The worst-case stack usage computed by the checker exceeds the memory budget: 8 MiB (8388608 bytes) unless --max-stack sets another, 0 for none. The figure for an entry point (main, a tool or a test) counts the parameters, locals, return values and aggregate temporaries of its deepest chain of calls; `alang check --memory` lists it per function. The budget keeps a checked program within the memory of the interpreter and of the default C stack. Reduce capacities, or pass large values as `mut` parameters instead of copying them.",
        "fn main() {\n    let grid: [[i64; 1024]; 1024] = [[0; 1024]; 1024];  // 8 MiB, plus 8 MiB to build it: error\n}"),
    E0403("recursive type",
        "A struct or enum contains itself (directly or through other types). Without pointers this would have infinite size. Use indexes into a fixed-capacity list instead.",
        "struct Node { next: Node }  // error"),
    E0404("nested too deeply",
        "A program may nest at most 128 levels deep. Each bracket and each operator chained in an expression (a field access `.f` and an index `[i]` included) counts one level, and a function, constant or type adds the levels of every function, constant and type it uses. The limit is the same on every machine: the toolchain recurses over the program, and without it the machine's stack size would decide whether a deeply nested program can be checked or run. Split deep expressions with intermediate `let` bindings and shorten long chains of declarations that use each other.",
        "let x: i64 = 1 + 1 + 1 + ... + 1;  // 200 chained `+`: error\nlet a: i64 = 1 + 1 + ... + 1;       // 100 of them\nlet x: i64 = a + 1 + ... + 1;       // and 100 more: ok"),
    E0405("constant too large",
        "Constants are evaluated while the program is checked and stay in memory for the whole run. Together they may hold at most the memory budget: 8 MiB (8388608 bytes) unless --max-stack sets another, 0 for none. Each constant counts its own size, the values its initializer builds on the way, and the constants checked before it. The capacities, array lengths and repeat counts in types and `[v; n]` are computed while checking too, and what they build counts the same way. Make the constant smaller, or build the data at run time in a function.",
        "const TABLE: [[i64; 1024]; 1024] = [[0; 1024]; 1024];  // 8 MiB, plus 8 MiB to build it: error"),

    // ---- contracts ----
    E0501("misplaced `result`",
        "`result` refers to the return value and can only be used inside `ensures` of a function that returns a value.",
        "fn f(x: i32) -> i32 ensures result > x { return x + 1; }"),

    // ---- entry points and tools ----
    E0601("invalid tool signature",
        "Tool functions are called with JSON arguments, so they cannot take `mut` parameters.",
        "tool fn f(x: mut i32) { }  // error"),
    E0602("invalid main",
        "`fn main()` returns nothing, and takes no parameters or one: a read-only `str[N]` that receives all of the "
            + "program's standard input, e.g. `alang run prog.al < data.txt`. Input longer than N bytes traps (R0004).",
        "fn main() { print(\"hello\"); }\nfn main(input: str[4096]) { print(len(input)); }"),
    E0603("invalid host fn",
        "A `host fn` has no body: the program's host answers each call, receiving the arguments as a JSON object and "
            + "replying with the JSON of the result. So its parameters cannot be `mut`, and its parameters and result have "
            + "fixed capacities and no functions. `main` cannot be one. Only a host fn can be `confirm`. Its reply names at "
            + "most one source, `-> untrusted<web> T`, and each source a parameter names, `untrusted<web, mail>`, is that of "
            + "some host fn's reply, named once.",
        "host fn price(sku: str[16]) -> Option<i64>;  // ok\nhost fn grow(xs: mut list[i64; 8]);  // error: `mut`"),
    E0604("invalid host binding",
        "`test \"...\" with price = fixed_price { }` runs fixed_price for each call of host fn price in that test. The name "
            + "before `=` must be a host fn, bound once per test, and the one after it a function with a body of exactly "
            + "its type: the same parameter types, the same result, no `mut`, no type parameters or `_` capacities.",
        "host fn price(sku: str[16]) -> i64;\nfn fixed_price(sku: str[16]) -> i64 { return 100; }\n"
            + "test \"priced\" with price = fixed_price { assert price(\"a\") == 100; }"),

    // ---- imports ----
    E0701("imported file not found",
        "An `import` names a file that cannot be read: it does not exist, it is not readable, or it is not UTF-8 text. "
            + "The path is relative to the file that has the import, not to the current directory.",
        "// in examples/report.al:\nimport \"helpers.al\";  // reads examples/helpers.al"),
    E0702("invalid import",
        "An import names a relative path to a .al file, with / between directories, at most once per file: no "
            + "absolute paths, no backslashes. Imports come before every other declaration of a file.",
        "import \"lib/text.al\";   // ok\nimport \"C:\\\\lib\\\\text.al\";  // error: write a relative path with /"),
    E0703("import cycle",
        "Files import each other, directly or through other files. Imports form a tree (a file may be imported "
            + "by several others); move what the files share into a file that both import.",
        "// a.al: import \"b.al\";\n// b.al: import \"a.al\";  // error"),
    E0704("unknown package",
        "An import \"@name/file.al\" names a package that no alang.json declares. The manifest that counts is the "
            + "nearest one: in the importing file's directory or the closest directory above it; for a file of a "
            + "package, the package's own. Declare the package under \"dependencies\" with the directory it is "
            + "vendored in.",
        "// alang.json: {\"dependencies\": {\"text\": {\"path\": \"vendor/text\", \"sha256\": \"...\"}}}\n"
            + "import \"@text/fmt.al\";   // reads vendor/text/fmt.al\nimport \"@txt/fmt.al\";    // error: no package `txt`"),
    E0705("invalid package manifest",
        "An alang.json is a JSON object with an optional \"name\" and \"version\" and a \"dependencies\" object: "
            + "each package name (lowercase letters, digits and _) maps to {\"path\": DIR, \"sha256\": HASH}, where "
            + "DIR is relative to alang.json, with /, and must exist. The toolchain never downloads: vendor each "
            + "package there, by copying it or as a git submodule.",
        "{\n  \"name\": \"report\",\n  \"version\": \"1.0.0\",\n  \"dependencies\": {\n"
            + "    \"text\": {\"path\": \"vendor/text\", \"sha256\": \"3f1c...\"}\n  }\n}"),
    E0706("package not pinned",
        "Each package is pinned by the SHA-256 of its .al files and alang.json, so that a program builds from "
            + "exactly the files it was written against. The error comes when the pin is missing, when the files "
            + "no longer match it, or when one program would use two different copies of a package (two "
            + "vendored versions); identical copies are one package. `alang deps prog.al --lock` writes the "
            + "hashes of the packages as they are now.",
        "alang deps report.al          # each package, its version and whether it matches its pin\n"
            + "alang deps report.al --lock   # pin every package to its files as they are now"),

    // ---- secrets ----
    E0801("secret could be revealed",
        "A Secret<T>, made by seal(x) or received from a host fn or a tool's caller, can be stored, copied, kept in lists, "
            + "maps, structs and enums and passed to functions and host fns, but nothing may reveal it, or anything of it: "
            + "no print, append, assert_eq or to_json; no ==, !=, <, compare, sort, contains, index_of, hash or sha256; no "
            + "map key or set element of it; no tool result that holds it. The same goes for every value that holds a "
            + "secret, a struct with a Secret field included. secret_eq(a, b) compares two texts in constant time, and "
            + "hmac_sha256(key, data) signs with a secret key; declassify(s) takes the value out where that is intended.",
        "host fn api_key() -> Secret<str[64]>;\nfn main() {\n    let key: Secret<str[64]> = api_key();\n"
            + "    print(key);                            // error\n    let ok: bool = secret_eq(key, \"abc\");  // ok\n}"),
    E0802("secret opened directly",
        "The value inside a Secret<T> is read only with declassify(s), and a Secret<T> is made only with seal(x): not "
            + "with s.value, Secret(value: x), Secret(..s) or a pattern Secret(value: v), so that every place that reads a "
            + "secret names declassify and can be found by searching for it.",
        "let k: Secret<str[8]> = seal(\"hunter2\");      // ok\nlet t: str[8] = k.value;                // error\n"
            + "let u: str[8] = declassify(k);           // ok, and easy to find"),
    E0803("untrusted data reaches a host fn",
        "The reply of a host fn declared `-> untrusted T` was written by someone other than the tool's caller: a web page, "
            + "an email, a document. It may hold instructions meant for the model or the program (a prompt injection), so "
            + "nothing computed from it may reach a host fn's parameter that is not declared `untrusted`: it must not choose "
            + "where an email goes, which URL is fetched next or which row is deleted. The checker follows the data through "
            + "variables, operators, builtins, fields, patterns and the program's functions, but not which branch of an if "
            + "or match runs: check the value and turn it into one of the program's own (match trim(reply) { \"yes\" => "
            + "Answer.Yes, _ => Answer.No }); declare the parameter `untrusted` when the host treats it as outside data; or "
            + "write trust(x) where vouching for the value is intended, so that a search finds every such place. A reply may "
            + "name its source, `-> untrusted<web> T`, and a parameter the sources it takes, `text: untrusted<web> str[N]`: "
            + "data of any other source, or of a reply that names none, is rejected there too.",
        "host fn fetch(url: str[256]) -> untrusted str[1024];\nhost fn send(to: str[64], body: untrusted str[1024]);\n"
            + "tool fn forward(url: str[256], to: str[64]) {\n    let page: str[1024] = fetch(url);\n"
            + "    send(to, page);            // ok: body takes untrusted data\n"
            + "    send(trim(page), \"hi\");    // error: the page would pick the address\n}"),

    // ---- warnings ----
    E0804("host fn not in uses",
        "A function declared with `uses h1, h2` may reach only those host fns: through the functions it calls, the "
            + "functions it passes as values and theirs. The clause states a tool's authority where a reviewer reads it, and "
            + "keeps it from growing unseen: a change that makes a read-only tool reach `send` fails to check. Each name "
            + "listed is a host fn, once; a host fn has no `uses` of its own. A host fn listed but never reached is W0308.",
        "host fn fetch(url: str[256]) -> str[1024];\nhost fn send(to: str[64], body: str[1024]) -> bool;\n"
            + "tool fn read_page(url: str[256]) -> str[1024] uses fetch {\n    send(\"a@b.c\", \"x\");  // error\n"
            + "    return fetch(url);\n}"),
    E0805("invalid host fn limit",
        "A host fn may bound what one run (a tool call, a run of main, a test) asks of it: `limit calls <= N`, at most N "
            + "calls, and `limit sum(p) <= N`, the values of the integer parameter p, each counted as its absolute value, "
            + "adding up to at most N. N is an integer constant from 0 up. A call past a limit traps (R0017) before the host "
            + "is asked. Only host fns have limits.",
        "host fn pay(to: str[64], cents: i64) -> bool limit calls <= 3 limit sum(cents) <= 10000;\n"
            + "host fn log(line: str[80]) limit size <= 4;  // error: calls or sum(p)"),
    // ---- traps known before the run ----
    E0901("always traps",
        "An operation traps (R....) every time it runs, which the checker knows before the run: ALang is deterministic, so "
            + "what is computed from literals, constants, variables set from them and calls of the program's functions with "
            + "such arguments has the same value on every run, and the checker evaluates it as a run would, loops included; "
            + "a trap inside a function is reported at the call that leads to it. So does an operation that traps whatever "
            + "its other operands are: a division or remainder by a known 0, a shift by a known amount outside 0 to the bit "
            + "width minus 1, a known index outside an array's length or a list's or str's capacity, a builtin given a known "
            + "argument outside its domain (R0013), a call whose known arguments fail the callee's `requires`, an assert "
            + "that is always false, a host fn call past its limit on its own, and a `while` whose condition is always "
            + "true with no break, return or `?` in it. Each is reported where it is written, also in a branch only some "
            + "inputs reach, but not in one a known condition rules out; not reported is what depends on the input, the "
            + "host or the step budget, and in a test written `traps CODE`, a trap of that code, which the test means. The "
            + "message names the trap, and `alang explain` explains it.",
        "let a: [i64; 3] = [1, 2, 3];\nlet x: i64 = a[3];        // error: R0003 on every run\n"
            + "let y: u8 = 200 + 100;    // error: R0001\nlet z: i64 = n / 0;       // error: R0002, whatever n is\n"
            + "let m: i32 = midpoint(2_000_000_000, 2_100_000_000);  // error: R0001 inside midpoint"),
    W0301("unreachable code",
        "The statement can never run because every path before it returns, breaks, continues or panics.",
        "return 1;\nprint(\"never\");  // warning"),
    W0302("unused result",
        "A call's return value is discarded. If this is intended, it is fine; otherwise store it.",
        "compute(x);  // warning: compute returns i32"),
    W0303("character literal printed as a number",
        "Character literals such as 'a' are u8 integers, so print() and append() write their decimal value (97). To add the character itself to a str, use push(mut s, 'a').",
        "append(mut s, 'a');  // appends \"97\"\npush(mut s, 'a');    // appends \"a\""),
    W0304("unused variable",
        "A local variable or match binding is never used. Remove it; in a match pattern, write _ in its place. "
            + "Unused-code warnings (W0304-W0306, W0309-W0315) come once the program has no errors, and leave alone names that "
            + "start with _.",
        "let total: i64 = 0;  // warning: never used"),
    W0305("variable changed but never read",
        "A variable is assigned or changed, but its value is never read, so the work is lost. Often it is a copy: "
            + "`var p: Item = items[0]; p.qty += 1;` changes the copy, not items[0]; write items[0].qty += 1 instead.",
        "var it: Item = items[0];\nit.qty += 1;  // warning: items[0] is unchanged"),
    W0306("unused function",
        "A function of the file being checked is never called: not by main, a tool, a test or another function. "
            + "Call it, test it, or remove it. Functions of imported files, `main` and tool fns are left alone.",
        "fn helper() -> i64 { return 1; }  // warning: never called"),
    W0307("split or words may trap",
        "split(s, sep) or words(s) is stored in a list that the pieces of s may not fit: there may be more of them than "
            + "its capacity, or one longer than its str capacity. That traps (R0004), so one unexpected line of input stops "
            + "the whole program. try_split and try_words fill a list without a trap and return false when the pieces do "
            + "not fit; a for loop over split(s, sep) or words(s) takes the pieces one at a time and never traps on their "
            + "number or size. Text that is a constant, and test blocks, are left alone.",
        "let parts: list[str[16]; 3] = split(line, ',');  // warning when line is a str[4096]\n"
            + "var parts: list[str[16]; 3] = [];\nlet ok: bool = try_split(mut parts, line, ',');  // false if it does not fit"),
    W0308("host fn in uses never reached",
        "A function's `uses` clause lists a host fn that nothing it calls reaches. The clause states the most authority "
            + "the function has; a name it does not need grants authority for nothing, which a reviewer must still weigh. "
            + "Remove it, or keep it while the code that will call it is written.",
        "tool fn price(sku: str[16]) -> i64 uses stock, send {  // warning when it never reaches send"),
    W0309("needless var or mut",
        "A variable declared with `var` is never changed, or a function never changes a parameter it takes as `mut`. `let` "
            + "tells a reader the value stays as it is; a parameter without `mut` tells a caller that the argument does, and "
            + "takes one that is not a variable. `alang fix` writes `let`. Names that start with _ are left alone.",
        "var n: i64 = len(xs);  // warning when nothing changes n\nfn total(xs: mut list[i64; 8]) -> i64 {  // warning when it only reads xs"),
    W0310("assigned value never read",
        "An assignment's value is lost: on every path after it the variable gets another value, or is not read again; or the "
            + "assignment gives a place its own value. Often the wrong variable is assigned, or a use of the value is missing. "
            + "The value a `var` starts with is left alone, as every variable needs one.",
        "total = price * count;  // warning: overwritten before it is read\ntotal = 0;\nx = x;                  // warning"),
    W0311("unused declaration",
        "A constant, struct, enum, type alias or interface of the file being checked is named nowhere, or none of the names an "
            + "import brings is used. Remove it, or use it. Declarations of imported files, and of a file with no main or tool fn, "
            + "are left alone, as other files may use them, except private ones; so are names that start with _.",
        "const LIMIT: i64 = 10;  // warning when nothing names LIMIT\nimport \"lib/text.al\";   // warning when nothing of it is used"),
    W0312("comparison always the same",
        "A comparison gives the same answer whatever its variables hold: an unsigned integer or a length is never below 0, no "
            + "integer is beyond the bounds of its type, a value equals itself, and NaN equals nothing, itself included. Often "
            + "the wrong variable or bound is compared. Use is_nan(x) to ask for NaN. Also `a and a` and `a or a`, which are a.",
        "if len(xs) >= 0 { }      // warning: always true; len(xs) > 0 was meant\nif a.x == a.x { }        // warning: always true\n"
            + "if ratio == f64.NAN { }  // warning: always false"),
    W0313("repeated condition",
        "A condition of an if ... else if chain is the same as an earlier one, so its branch never runs: when it holds, the "
            + "earlier branch was taken. Often a copy whose condition was not changed.",
        "if n > 10 { return 2; } else if n > 10 { return 1; }  // warning: the second branch never runs"),
    W0314("loop never repeats",
        "Every path through the body of a loop leaves it, so it runs at most once. Often a return or break belongs inside an "
            + "if. For code that runs at most once, use if; for the first element of a list, first(xs). Loops over a map, a set "
            + "or the pieces of a text, which have no other way to take one element, are left alone.",
        "for x in xs {\n    if x == want { return true; } else { return false; }  // warning: looks at the first x only\n}"),
    W0315("unused label",
        "A loop has a label that no break or continue in it names. Remove it, or name it where an outer loop was meant: a plain "
            + "break leaves only the innermost loop.",
        "outer: for row in grid {  // warning when no `break outer;` or `continue outer;` is in it"),

    // ---- runtime traps ----
    R0001("integer overflow",
        "An arithmetic result does not fit its type. ALang never wraps silently. Use a wider type, or check before computing.",
        "let x: u8 = 200;\nlet y: u8 = x + x;  // trap"),
    R0002("division by zero",
        "Integer division or remainder by zero, with /, %, div_euclid or rem_euclid.",
        "let z: i32 = 1 / n;  // trap when n == 0"),
    R0003("index out of bounds",
        "An index is negative or not smaller than the length of the array, list or string; or a position given to "
            + "slice, insert, index_of, re_find or re_captures is outside 0 to the length; or read_le or read_be reads past the end of the bytes.",
        "let a: [i32; 3] = [1, 2, 3];\nlet x: i32 = a[3];  // trap"),
    R0004("capacity exceeded",
        "A push/append does not fit in the list or string capacity, a union of sets does not fit in the capacity of the "
            + "first, a str[N](s) or list[T; N](xs) conversion gets more than N bytes or elements, the text of str[N](x) for a number or bool is longer than N bytes, or the standard input is longer than the `str[N]` parameter of fn main. "
            + "Capacities are part of the type: list[T; N], str[N].",
        "var s: str[4] = \"abc\";\nappend(mut s, \"de\");  // trap"),
    R0005("assertion failed",
        "An `assert` condition evaluated to false, or a test written `test \"...\" traps CODE { }` did not stop with "
            + "that trap: it ran to its end, or stopped with another one, whose code and message follow.",
        "assert 1 + 1 == 3;  // trap\ntest \"refuses zero\" traps R0006 { half(0); }  // R0005 if half(0) does not trap"),
    R0006("precondition failed",
        "A `requires` clause was false when the function was called. The caller is at fault.",
        "fn sqrt_int(x: i64) -> i64 requires x >= 0 { ... }"),
    R0007("postcondition failed",
        "An `ensures` clause was false when the function returned. The function is at fault.",
        "fn abs1(x: i32) -> i32 ensures result >= 0 { return x; }"),
    R0008("loop limit exceeded",
        "A `while` loop ran more iterations than its `limit`. Either the limit is too small or the loop does not make progress.",
        "while true limit 10 { }  // trap after 10 iterations"),
    R0009("conversion out of range",
        "A conversion such as u8(x), i32(f), i64(s) or f64(s) received a value that the target type cannot represent: a "
            + "number out of its range, NaN, a str that is not a decimal integer (check it first with is_int(s)), or one "
            + "that is not a decimal number f64 converts exactly (check it first with is_float(s)).",
        "let b: u8 = u8(-1);  // trap\nlet n: i64 = i64(\"12a\");  // trap\nlet x: f64 = f64(\"1,5\");  // trap: write 1.5"),
    R0010("panic",
        "The program called panic(message).",
        "panic(\"unreachable state\");"),
    R0011("step budget exhausted",
        "The run cost more steps than --max-steps allows. A step is a statement or a loop iteration, or about as much "
            + "time spent on data: copying, comparing, searching, sorting, splitting or writing strs and collections. "
            + "Raise the budget or reduce the work.",
        "alang run long.al --max-steps 1000000000"),
    R0012("invalid shift or empty pop",
        "A shift amount is negative or not smaller than the bit width, or pop() or pop_front() was called on an empty "
            + "list/string.",
        "let x: u32 = 1 << 32;  // trap"),
    R0013("invalid argument",
        "A standard library function received an argument outside its domain: a negative exponent for pow, bounds "
            + "with lo > hi for clamp, a negative number for isqrt, an empty separator or pattern for split, split_once, rsplit_once, "
            + "replace or count, an empty list for min(xs), max(xs), min_index, max_index, min_by or max_by, a count below "
            + "0 or text over 1048576 bytes for repeat, a width over 1048576 for pad_left or pad_right, decimals outside 0 "
            + "to 20 for fixed or round, a modulus that is not above 0 for mul_mod or mod_inverse, a number that is not a Unicode code point for "
            + "push_char, a base outside 2 to 36 for to_base or parse_i64, a pattern that is not valid for re_match, "
            + "re_find, re_replace, re_split, re_captures or re_group (or has more than 32 groups that capture, for re_captures, "
            + "or backtracks more than 1000000 steps, for one with backreferences), no group of the name for re_group, an exponent below 0 or a modulus not above 0 for pow_mod, lo > hi for random_int, an empty list for "
            + "mean, median, variance, stddev, percentile or mode, a percentile outside 0.0 to 100.0, decimals outside 0 "
            + "to 18 for parse_decimal or format_decimal, a negative weight or none above 0 for allocate, a max below the "
            + "length of the suffix for truncate, a size below 1 for windows or chunks, more positions than n for "
            + "next_combination, a month outside 1 to 12 for days_in_month, a date or time outside the years 1 to 9999 for "
            + "date_from_days, add_months, format_date, format_datetime, utc_offset, from_local, day_of_year or iso_week, "
            + "a time zone that is not one for format_datetime, seconds outside 0 to 86399 "
            + "for format_time, a time below 0 or a key that is not Base32 for totp, a network that is not one for "
            + "cidr_contains, a pattern that is not valid for glob_match, a namespace that is not a UUID for uuid_v5, text that is "
            + "not a URL for query_set, or a step of a range that is not positive.",
        "let p: i64 = pow(2, -1);  // trap\nlet c: i64 = clamp(x, 10, 0);  // trap"),
    R0014("input is not JSON of its type",
        "A fn main whose parameter is not a str, fn main(input: Config), receives its standard input as JSON for that type, "
            + "mapped as a tool's arguments are (see from_json). Input that is not, or longer than 1048576 bytes, stops the "
            + "program before main starts.",
        "fn main(input: Config) { ... }  // with stdin {\"name\": 3} where name is a str: trap"),
    R0015("host call failed",
        "A call of a host fn got no reply: no host answers it here (a test runs one bound with `with`, and `run`, `call` "
            + "and `serve` take --hosts or --replay), the host reported a failure, it did not answer in time, a "
            + "recording given with --replay holds a different call at that point, or, compiled to C, no al_host is linked "
            + "(-DAL_HOST). Return a Result from the host fn for failures the program should handle. (An argument JSON "
            + "cannot hold, a NaN or a str that is not UTF-8, traps R0013 before the call, as to_json does.)",
        "host fn price(sku: str[16]) -> i64;\ntest \"no host\" traps R0015 { let p: i64 = price(\"a\"); }"),
    R0016("host reply does not fit",
        "The host answered a call of a host fn with JSON that is not of the host fn's result type, mapped as a tool's "
            + "arguments are: a string longer than its str, too many items for a list, a missing field, a number out of "
            + "range. The reply is not used.",
        "host fn price(sku: str[16]) -> u8;  // a reply of 300, or of \"cheap\": trap"),
    R0017("host fn limit reached",
        "A call of a host fn would pass one of its limits: more calls in this run than `limit calls <= N` allows, or a "
            + "parameter's values adding up past `limit sum(p) <= N`. The host is not asked. A run is a tool call, a run of "
            + "main or a test, and each starts from nothing. Bound the input that drives the calls with requires, such as "
            + "requires len(items) <= 3, so that the caller learns the bound before calling.",
        "host fn pay(cents: i64) -> bool limit sum(cents) <= 1000;\n// pay(600) then pay(600) in one run: trap on the second"),
    R0018("call not approved",
        "A host fn declared `confirm` waits, at each call, for the person to approve it, shown its arguments (secrets "
            + "hidden); this call was declined, or nobody could be asked. The host is not asked. `alang run` and `call` ask "
            + "on the terminal, or take --approve NAMES (or --approve all) to approve those calls beforehand; `serve` asks "
            + "the person through the MCP client (elicitation) when the client offers it, and otherwise takes --approve; a "
            + "test approves the call of a host fn it binds; the C backend asks al_confirm.",
        "host fn pay(to: str[32], cents: i64) -> bool confirm;\n// alang call shop.al checkout '{...}' with no terminal: trap");

    public final String title;
    public final String explanation;
    public final String example;

    Code(String title, String explanation, String example) {
        this.title = title;
        this.explanation = explanation;
        this.example = example;
    }

    public boolean isWarning() {
        return name().startsWith("W");
    }

    public boolean isRuntime() {
        return name().startsWith("R");
    }
}

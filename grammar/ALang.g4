/*
 * ALang — an agent-first, heap-free programming language.
 *
 * This grammar is the single source of truth for ALang syntax. It contains no
 * target-specific actions, so any ANTLR 4 target (Java, Python, Go, JS, C#, ...)
 * can generate a parser from it.
 *
 * Design rules that are visible in the grammar:
 *   - Every statement starts with a keyword, or is an assignment / call.
 *   - Blocks always use braces. Conditions never need parentheses.
 *   - Types are always written out: `let x: i32 = 0;`.
 *   - There is no `new`, no pointer type, no reference type and no `null`.
 *     Every type has a size known at compile time; nothing is heap-allocated.
 *   - `while` loops must state an iteration limit: `while c limit 100 { }`.
 *     `for` loops iterate over finite ranges or fixed-capacity collections.
 *     Together with the ban on recursion (enforced by the checker), every
 *     ALang program terminates.
 *   - Operator precedence is shallow and explicit:
 *       * `* / %` bind tighter than `+ -` (ordinary arithmetic).
 *       * Comparisons take arithmetic operands and never chain.
 *       * `and` / `or` never mix without parentheses.
 *       * Bitwise operators (`& | ^ << >>`) never mix with anything without
 *         parentheses: write `(flags & MASK) == 0`.
 *   - Struct values are built with named arguments: `Point(x: 1, y: 2)`.
 *   - Enum variants are qualified: `Color.Red`, `Shape.Circle(2.0)`.
 *   - Arguments passed by reference are marked at the call site: `push(mut xs, 1)`.
 *   - Imports come first and name a file: `import "helpers.al";`.
 *
 * Semantic rules (types, mutability, exhaustiveness, ...) are described in
 * docs/SPEC.md and enforced by the checker.
 */
grammar ALang;

// =====================================================================
// Program structure
// =====================================================================

program
    : importDecl* item* EOF
    ;

// import "helpers.al";  (a path relative to this file; its declarations join the program)
// import "lib/text.al" as text;  keeps that file's declarations apart: text.trim_all(s), text.Point(x: 1)
importDecl
    : IMPORT STRING_LIT (AS identifier)? SEMI
    ;

// priv fn helper() { }: a declaration only its own file can use (priv const, struct, enum, type and fn).
item
    : PRIV? (constDecl
    | structDecl
    | enumDecl
    | typeAliasDecl
    | functionDecl
    | interfaceDecl)
    | implDecl
    | testDecl
    ;

// interface Priced { fn cost(x: Self) -> i64; }  what a type needs for a function with a bound, fn total<T: Priced>,
// to take it: functions, each called on a value of the type (`Self`), which `impl` names for each type.
interfaceDecl
    : INTERFACE identifier LBRACE interfaceFn* RBRACE
    ;

interfaceFn
    : FN identifier LPAREN paramList? RPAREN (ARROW type)? SEMI
    ;

// impl Priced for Item { cost = item_cost; }  the functions of the program that are Item's.
implDecl
    : IMPL identifier FOR type LBRACE implBinding* RBRACE
    ;

implBinding
    : identifier ASSIGN identifier SEMI
    ;

// type Grid = [[i64; 8]; 8];  another name for a type, which means exactly that type wherever it is written.
// type Pair<T> = (T, T);  with type parameters, which each use fixes: Pair<i64>.
typeAliasDecl
    : TYPE identifier typeParams? ASSIGN DISTINCT? type SEMI
    ;

// const MAX_USERS: i32 = 64;
constDecl
    : CONST identifier COLON type ASSIGN expression SEMI
    ;

// struct Point { x: i32, y: i32 }
// struct Pair<A, B> { first: A, second: B }: a type parameter stands for any type; Pair<i64, bool> fixes them.
structDecl
    : STRUCT identifier typeParams? LBRACE fieldDecl (COMMA fieldDecl)* COMMA? RBRACE
    ;

// `retries: i64 = 3` has a default: a constant that a struct value leaving the field out takes.
fieldDecl
    : identifier COLON type (ASSIGN expression)?
    ;

// enum Shape { Circle(f64), Rect(f64, f64), Empty }
// enum Maybe<T> { None, Some(T) }
enumDecl
    : ENUM identifier typeParams? LBRACE variantDecl (COMMA variantDecl)* COMMA? RBRACE
    ;

variantDecl
    : identifier (LPAREN type (COMMA type)* COMMA? RPAREN)?
    ;

// tool fn area(w: f64, h: f64) -> f64 requires w >= 0.0 ensures result >= 0.0 { ... }
// fn first<T>(xs: list[T; _]) -> T: a type parameter stands for any type; each call fixes it from the arguments.
functionDecl
    : TOOL? FN identifier typeParams? LPAREN paramList? RPAREN (ARROW type)? contract* block
    // host fn price(sku: str[16]) -> Option<i64>;  no body: the program's host answers each call, with JSON
    // host fn fetch(url: str[256]) -> untrusted str[4096];  a reply that someone other than the caller wrote
    | HOST FN identifier LPAREN paramList? RPAREN (ARROW untrustedMark? type)? contract* SEMI
    ;

// fn total<T: Priced + Named>: a bound names the interfaces T's type must have an impl of.
typeParams
    : LT typeParam (COMMA typeParam)* GT
    ;

typeParam
    : identifier (COLON identifier (PLUS identifier)*)?
    ;

paramList
    : param (COMMA param)* COMMA?
    ;

// `mut` parameters are passed by reference; all others are read-only values.
// `limit: i64 = 10` has a default: a constant that a call leaving the argument out passes instead.
// `body: untrusted str[1024]`, on a host fn only: the host takes outside data there (SPEC §10.3).
param
    : identifier COLON MUT? untrustedMark? type (ASSIGN expression)?
    ;

// untrusted: outside data of any source; untrusted<web, email>: of those sources only (SPEC §10.3)
untrustedMark
    : UNTRUSTED (LT identifier (COMMA identifier)* GT)?
    ;

// uses fetch, send: the host fns a call may reach, and no others (SPEC §10.4)
// limit calls <= 3, limit sum(cents) <= 10000: on a host fn, what one run may ask of it
// confirm: on a host fn, each call waits for the person to approve it
contract
    : kind=(REQUIRES | ENSURES) expression
    | USES usedFn (COMMA usedFn)*
    | LIMIT expression
    | CONFIRM
    ;

usedFn
    : (qual=identifier DOT)? identifier
    ;

// test "sum of empty list is zero" { assert sum([]) == 0; }
// test "zero is refused" traps R0006 { let _q: i64 = div(1, 0); }  passes only if the body stops with that trap
// test "priced" with price = fixed_price { }  each call to host fn price runs fixed_price instead
// test "greets" prints "hello\n" { greet(); }  passes only if the body prints exactly that text
testDecl
    : TEST STRING_LIT (TRAPS identifier)? (PRINTS STRING_LIT)? (WITH hostBinding (COMMA hostBinding)*)? block
    ;

hostBinding
    : identifier ASSIGN identifier
    ;

// =====================================================================
// Types
// =====================================================================

type
    : primitiveType                              # primitiveTypeRef
    | STR LBRACK capacity RBRACK                 # strTypeRef      // str[64]: text, up to 64 bytes
    | LIST LBRACK type SEMI capacity RBRACK      # listTypeRef     // list[i32; 16]: up to 16 items
    | LBRACK type SEMI capacity RBRACK           # arrayTypeRef    // [i32; 16]: exactly 16 items
    | LPAREN type (COMMA type)+ COMMA? RPAREN    # tupleTypeRef    // (i64, str[8]): a pair
    | MAP LBRACK type COMMA type SEMI capacity RBRACK  # mapTypeRef  // map[str[16], i64; 64]: up to 64 entries, in key order
    | SET LBRACK type (SEMI capacity)? RBRACK    # setTypeRef      // set[i64; 32]: up to 32 distinct values, in order; set[Color]: room for every variant
    | DEQUE LBRACK type SEMI capacity RBRACK     # dequeTypeRef    // deque[i64; 32]: up to 32 items, added and taken at either end
    | FN LPAREN (type (COMMA type)*)? RPAREN (ARROW type)?  # fnTypeRef  // fn(i64) -> bool: a function, as a value
    | (qual=identifier DOT)? identifier (LT type (COMMA type)* GT)?   # namedTypeRef  // struct or enum, or ns.Name; Pair<i64, bool>
    // Option<Option<i64>>: the lexer reads `>>` as one token, which closes the last type argument's list and this one.
    | (qual=identifier DOT)? identifier LT (type COMMA)* innerType SHR   # nestedTypeRef
    ;

// The last type argument of a nestedTypeRef, whose `>` is the first half of the `>>`.
innerType
    : (qual=identifier DOT)? identifier LT type (COMMA type)*
    ;

// A constant capacity or length. In the type of a function parameter, `_` accepts any:
// fn total(xs: list[i64; _]) takes a list of i64 of every capacity.
capacity
    : expression
    | UNDERSCORE
    ;

primitiveType
    : BOOL
    | I8 | I16 | I32 | I64 | I128
    | U8 | U16 | U32 | U64 | U128
    | F32 | F64
    ;

// =====================================================================
// Statements
// =====================================================================

block
    : LBRACE statement* RBRACE
    ;

statement
    : letStmt
    | assignStmt
    | ifStmt
    | whileStmt
    | forStmt
    | labeledStmt
    | matchStmt
    | breakStmt
    | continueStmt
    | returnStmt
    | assertStmt
    | exprStmt
    ;

// `let` is immutable, `var` is mutable. Both must be initialized.
// let (q, r): (i64, i64) = divmod(a, b);  takes a value apart with a pattern that always matches (`_` skips a part):
// let Point(x: px, y: _): Point = p;
// The type is required; the grammar lets it be left out only so that the checker can name the missing type (E0219).
// let Option.Some(n): Option<i64> = parse_i64(s) else { return 0; };  a pattern that can fail, with a block that
// runs when it does not match and must leave: return, break, continue or panic.
letStmt
    : kind=(LET | VAR) (identifier | pattern) (COLON type)? ASSIGN (loopValue | expression) (ELSE block)? SEMI
    ;

assignStmt
    : place op=(ASSIGN | PLUS_ASSIGN | MINUS_ASSIGN | STAR_ASSIGN | SLASH_ASSIGN | PERCENT_ASSIGN) (loopValue | expression) SEMI
    ;

// let i: i64 = for i, x in xs { if x == 0 { break i; } } else -1;  a loop as the whole value of a let, var,
// assignment or return: the value of the `break v;` that leaves it, or the value after `else` when it ends.
loopValue
    : (whileStmt | forStmt) ELSE expression
    ;

// A storage location: a variable, optionally followed by fields and indexes.
place
    : identifier placeSuffix*
    ;

placeSuffix
    : DOT identifier
    | DOT INT_LIT                        // t.0: an element of a tuple
    | DOT FLOAT_LIT                      // t.0.1, which the lexer reads as t . 0.1
    | LBRACK expression RBRACK
    ;

// if let Maybe.Some(x) = m { ... } else { ... }: the block runs when the pattern matches, with its names bound.
ifStmt
    : IF condition block (ELSE IF condition block)* (ELSE block)?
    ;

condition
    : LET pattern ASSIGN expression
    | expression
    ;

// The limit is evaluated once; exceeding it is a runtime trap.
// while let Option.Some(x) = next(xs) limit 64 { }: runs while the pattern matches, with its names bound.
whileStmt
    : WHILE (LET pattern ASSIGN)? expression LIMIT expression block
    ;

// for i in 0..n { }            (half-open integer range)
// for i in 0..=n step 2 { }    (inclusive, counting by 2)
// for i in rev 0..n { }        (the same values, last first)
// for item in items { }        (array, list or str; iterates over copies)
// for i, item in items { }     (with each element's index)
// for (k, v) in pairs { }      (each element taken apart by a pattern that always matches)
// for x in mut xs { x += 1; }  (each element itself, which the body may change; with a map, for k, v in mut m)
forStmt
    : FOR (index=identifier COMMA)? (identifier | pattern) IN REV? MUT? expression (range=(DOTDOT | DOTDOTEQ) expression (STEP expression)?)? block
    ;

// outer: for i in 0..n { ... break outer; ... }
labeledStmt
    : identifier COLON (whileStmt | forStmt)
    ;

// Arms are checked for exhaustiveness: together they cover every value, and none is covered by those above it.
matchStmt
    : MATCH expression LBRACE matchArm+ RBRACE
    ;

// A guard `if cond` makes the arm match only when cond holds too; guarded arms do not count toward exhaustiveness.
matchArm
    : pattern (IF expression)? FAT_ARROW block
    ;

// `1 | 2`: any of the alternatives, which bind the same names.
pattern
    : singlePattern (PIPE singlePattern)*
    ;

singlePattern
    : (qual=identifier DOT)? identifier DOT identifier (LPAREN pattern (COMMA pattern)* COMMA? RPAREN)?   # variantPattern
    | (qual=identifier DOT)? identifier LPAREN fieldPattern (COMMA fieldPattern)* COMMA? RPAREN          # structPattern
    | LPAREN pattern (COMMA pattern)+ COMMA? RPAREN                                                     # tuplePattern
    | LPAREN pattern RPAREN                                                                             # parenPattern
    | LBRACK (listPatternElem (COMMA listPatternElem)* COMMA?)? RBRACK                                  # listPattern
    | rangeBound op=(DOTDOT | DOTDOTEQ) rangeBound                                                      # rangePattern
    | MINUS? INT_LIT                                                              # intPattern
    | CHAR_LIT                                                                    # charPattern
    | STRING_LIT                                                                  # stringPattern
    | (TRUE | FALSE)                                                              # boolPattern
    | UNDERSCORE                                                                  # wildcardPattern
    | identifier                                                                  # bindingPattern
    ;

// [a, b]: exactly two elements; [first, ..], [.., last], [a, .., z]: at least the elements named, the `..` any others.
listPatternElem
    : pattern
    | DOTDOT
    ;

// Point(x: 0, y: py): the fields it names match their patterns; the others match anything.
fieldPattern
    : identifier COLON pattern
    ;

// 1..=9, 'a'..='z', -5..0: the integers from the first to the second (`..` leaves it out).
rangeBound
    : MINUS? INT_LIT
    | CHAR_LIT
    ;

// `break v;` leaves the innermost loop around it that gives a value (see loopValue) with the value v.
breakStmt
    : BREAK identifier? expression? SEMI
    ;

continueStmt
    : CONTINUE identifier? SEMI
    ;

returnStmt
    : RETURN (loopValue | expression)? SEMI
    ;

assertStmt
    : ASSERT expression (COMMA STRING_LIT)? SEMI
    ;

// Only calls are allowed as expression statements (enforced by the checker).
exprStmt
    : expression SEMI
    ;

// =====================================================================
// Expressions
// =====================================================================

// `if c then a else b` is a whole expression, never an operand: (if c then a else b) + 1.
// So is `match e { P => a, Q => b }`, the value of the first arm that matches.
expression
    : IF expression THEN expression ELSE expression   # ifExpr
    | MATCH expression LBRACE matchExprArm (COMMA matchExprArm)* COMMA? RBRACE   # matchExpr
    | unary (AMP unary)+                 # bitAndExpr
    | unary (PIPE unary)+                # bitOrExpr
    | unary (CARET unary)+               # bitXorExpr
    | unary op=(SHL | SHR) unary         # shiftExpr
    | logic                              # logicExpr
    ;

matchExprArm
    : pattern (IF expression)? FAT_ARROW expression
    ;

logic
    : notExpr (AND notExpr)+             # andChain
    | notExpr (OR notExpr)+              # orChain
    | notExpr                            # singleLogic
    ;

notExpr
    : NOT notExpr
    | comparison
    ;

comparison
    : additive (op=(EQ | NEQ | LT | LE | GT | GE) additive)?
    ;

additive
    : multiplicative (ops+=(PLUS | MINUS) multiplicative)*
    ;

multiplicative
    : unary (ops+=(STAR | SLASH | PERCENT) unary)*
    ;

unary
    : op=(MINUS | TILDE) unary
    | postfix
    ;

postfix
    : primary postfixOp*
    ;

postfixOp
    : DOT identifier                     # fieldAccess
    | DOT (INT_LIT | FLOAT_LIT)          # tupleAccess   // t.0, and t.0.1 (lexed as t . 0.1)
    | LBRACK expression RBRACK           # indexAccess
    | LBRACK (from=expression)? DOTDOT (to=expression)? RBRACK   # sliceAccess  // s[1..], xs[a..b]: the elements from..to
    | QUESTION                           # tryAccess    // parse_i64(s)?: the value, or return the Option.None or Result.Err
    | LPAREN argList? RPAREN             # callAccess   // ops[i](x), make_adder()(1): a call of a function value
    ;

primary
    : literal                                                           # literalExpr
    | primitiveType LPAREN expression RPAREN                            # conversionExpr
    | primitiveType DOT identifier                                      # typeConstExpr
    // i64.MAX, u8.MIN, f64.PI, f64.INFINITY: a constant of a number type.
    // str[16](s), list[i64; 8](xs): the same text or elements with another capacity; traps if too long.
    | STR LBRACK expression RBRACK LPAREN expression RPAREN               # strResizeExpr
    | LIST LBRACK type SEMI expression RBRACK LPAREN expression RPAREN    # listResizeExpr
    | identifier LPAREN structInit (COMMA structInit)* COMMA? RPAREN      # structExpr
    | identifier DOT identifier LPAREN structInit (COMMA structInit)* COMMA? RPAREN   # qualifiedStructExpr
    // f(x), Enum.Variant(x), ns.f(x) and ns.Enum.Variant(x) are a name with postfix fields and a call (callAccess),
    // which the AST builder turns into the call they are: one way to read them keeps prediction linear.
    | identifier                                                        # nameExpr
    | LPAREN expression RPAREN                                          # parenExpr
    | LPAREN expression (COMMA expression)+ COMMA? RPAREN               # tupleExpr
    | LBRACK expression SEMI expression RBRACK                          # repeatExpr
    | LBRACK (expression (COMMA expression)* COMMA?)? RBRACK            # arrayExpr
    // fn(a: i64, b: i64) -> bool => a < b, or with a block: a closure, which reads a copy of the variables it names
    | FN LPAREN paramList? RPAREN (ARROW type)? (block | FAT_ARROW expression)   # lambdaExpr
    ;

// The {...} of an f-string: one whole expression.
fstringExpr
    : expression EOF
    ;

// Point(..p, y: 0): the fields it does not name are those of p.
structInit
    : fieldInit
    | DOTDOT expression
    ;

fieldInit
    : identifier COLON expression
    ;

argList
    : arg (COMMA arg)* COMMA?
    ;

// `mut place` passes the place by reference; the callee may modify it.
arg
    : MUT place                          # mutArg
    | expression                         # valueArg
    ;

// f"x = {x}": the text of each {expression} in place, as print writes it; {{ and }} are a brace.
literal
    : INT_LIT
    | FLOAT_LIT
    | STRING_LIT
    | FSTRING_LIT
    | CHAR_LIT
    | TRUE
    | FALSE
    ;

// `limit`, `test`, `tool`, `host`, `with`, `import`, `step`, `rev`, `then`, `map`, `set`, `as`, `traps`, `prints`, `priv`, `distinct`, `deque`, `uses`, `confirm`, `type` and
// `untrusted` are contextual keywords and remain usable as names.
identifier
    : IDENT
    | TYPE
    | LIMIT
    | TEST
    | TOOL
    | HOST
    | WITH
    | IMPORT
    | STEP
    | REV
    | THEN
    | MAP
    | SET
    | AS
    | TRAPS
    | PRINTS
    | PRIV
    | DISTINCT
    | DEQUE
    | USES
    | CONFIRM
    | UNTRUSTED
    | INTERFACE
    | IMPL
    ;

// =====================================================================
// Lexer
// =====================================================================

// ---- keywords ----
IMPORT    : 'import' ;
FN        : 'fn' ;
TOOL      : 'tool' ;
HOST      : 'host' ;
UNTRUSTED : 'untrusted' ;
WITH      : 'with' ;
LET       : 'let' ;
VAR       : 'var' ;
CONST     : 'const' ;
STRUCT    : 'struct' ;
TYPE      : 'type' ;
ENUM      : 'enum' ;
IF        : 'if' ;
ELSE      : 'else' ;
WHILE     : 'while' ;
LIMIT     : 'limit' ;
STEP      : 'step' ;
AS        : 'as' ;
MAP       : 'map' ;
SET       : 'set' ;
THEN      : 'then' ;
REV       : 'rev' ;
FOR       : 'for' ;
IN        : 'in' ;
MATCH     : 'match' ;
BREAK     : 'break' ;
CONTINUE  : 'continue' ;
RETURN    : 'return' ;
ASSERT    : 'assert' ;
REQUIRES  : 'requires' ;
ENSURES   : 'ensures' ;
TEST      : 'test' ;
TRAPS     : 'traps' ;
PRINTS    : 'prints' ;
PRIV      : 'priv' ;
DISTINCT  : 'distinct' ;
DEQUE     : 'deque' ;
USES      : 'uses' ;
CONFIRM   : 'confirm' ;
INTERFACE : 'interface' ;
IMPL      : 'impl' ;
MUT       : 'mut' ;
AND       : 'and' ;
OR        : 'or' ;
NOT       : 'not' ;
TRUE      : 'true' ;
FALSE     : 'false' ;

// ---- type keywords ----
BOOL      : 'bool' ;
I8        : 'i8' ;
I16       : 'i16' ;
I32       : 'i32' ;
I64       : 'i64' ;
I128      : 'i128' ;
U8        : 'u8' ;
U16       : 'u16' ;
U32       : 'u32' ;
U64       : 'u64' ;
U128      : 'u128' ;
F32       : 'f32' ;
F64       : 'f64' ;
STR       : 'str' ;
LIST      : 'list' ;

// ---- multi-character operators ----
ARROW          : '->' ;
FAT_ARROW      : '=>' ;
DOTDOTEQ       : '..=' ;
DOTDOT         : '..' ;
EQ             : '==' ;
NEQ            : '!=' ;
LE             : '<=' ;
GE             : '>=' ;
SHL            : '<<' ;
SHR            : '>>' ;
PLUS_ASSIGN    : '+=' ;
MINUS_ASSIGN   : '-=' ;
STAR_ASSIGN    : '*=' ;
SLASH_ASSIGN   : '/=' ;
PERCENT_ASSIGN : '%=' ;

// ---- single-character operators and punctuation ----
LT         : '<' ;
GT         : '>' ;
ASSIGN     : '=' ;
PLUS       : '+' ;
MINUS      : '-' ;
STAR       : '*' ;
SLASH      : '/' ;
PERCENT    : '%' ;
AMP        : '&' ;
PIPE       : '|' ;
CARET      : '^' ;
TILDE      : '~' ;
LPAREN     : '(' ;
RPAREN     : ')' ;
LBRACE     : '{' ;
RBRACE     : '}' ;
LBRACK     : '[' ;
RBRACK     : ']' ;
COMMA      : ',' ;
SEMI       : ';' ;
COLON      : ':' ;
DOT        : '.' ;
UNDERSCORE : '_' ;

// ---- tokens that are never valid ALang; they exist so tools can explain the fix ----
AMPAMP     : '&&' ;   // use `and`
PIPEPIPE   : '||' ;   // use `or`
BANG       : '!' ;    // use `not`
COLONCOLON : '::' ;   // use `.`  (Color.Red)
PLUSPLUS   : '++' ;   // use `x += 1;`
QUESTION   : '?' ;    // e?: no ternary operator

// ---- literals ----
FLOAT_LIT
    : DIGITS '.' DIGITS EXPONENT?
    | DIGITS EXPONENT
    ;

INT_LIT
    : DIGITS
    | '0x' HEX_DIGIT ('_'? HEX_DIGIT)*
    | '0o' [0-7] ('_'? [0-7])*
    | '0b' [01] ('_'? [01])*
    ;

// "text\n" on one line, with escapes; r"C:\dir" raw, without escapes;
// """ on a line of its own, then lines of text, then """: several lines, with escapes, their common indentation
// removed (r""" ... """ without escapes). Every form is the same kind of literal, a str.
STRING_LIT
    : '"' (ESCAPE | ~["\\\r\n])* '"'
    | 'r"' ~["\r\n]* '"'
    | '"""' (ESCAPE | '\\' [\r\n] | ~[\\])*? '"""'
    | 'r"""' .*? '"""'
    ;

// f"total: {sum(xs)} of {len(xs)}": text with an expression between each { and }, which may hold no quotes,
// braces or line breaks; {{ and }} write a brace. The parser reads each expression; the checker types the whole.
FSTRING_LIT
    : 'f"' (ESCAPE | '{{' | '}}' | '{' FSTRING_PART '}' | ~["\\\r\n{}])* '"'
    ;

// One character: 'a', '\n', '\x41', or one beyond ASCII, 'é', '\u{20AC}', whose value is its code point.
// Its value is an integer constant.
CHAR_LIT
    : '\'' (ESCAPE | ~['\\\r\n]) '\''
    ;

IDENT
    : [a-zA-Z_] [a-zA-Z0-9_]*
    ;

// ---- trivia ----
// `///` doc comments document the next declaration (used for tool descriptions).
DOC_COMMENT
    : '///' ~[\r\n]* -> channel(HIDDEN)
    ;

// Kept off the parser's channel, like doc comments, so that `alang fmt` can keep them.
LINE_COMMENT
    : '//' ~[\r\n]* -> channel(HIDDEN)
    ;

// /* ... */, which may span lines; it ends at the first */ (block comments do not nest).
BLOCK_COMMENT
    : '/*' .*? '*/' -> channel(HIDDEN)
    ;

WS
    : [ \t\r\n]+ -> skip
    ;

// Anything else becomes a single error token so the parser can report it.
ERROR_CHAR
    : .
    ;

// The expression of an f-string: anything but quotes, braces and line breaks; a char literal may hold any of them
// but a line break, so f"{pad_left(n, 3, '0')}" and f"{count(s, '}')}" read as written.
fragment FSTRING_PART : (~["'{}\r\n] | '\'' (ESCAPE | ~['\\\r\n]) '\'')+ ;
fragment DIGITS    : [0-9] ('_'? [0-9])* ;
fragment EXPONENT  : [eE] [+-]? DIGITS ;
fragment HEX_DIGIT : [0-9a-fA-F] ;
fragment ESCAPE    : '\\' ( [ntr0\\"'] | 'x' HEX_DIGIT HEX_DIGIT | 'u{' HEX_DIGIT+ '}' ) ;

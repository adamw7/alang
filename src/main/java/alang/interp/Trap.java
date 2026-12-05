package alang.interp;

import alang.diag.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** A runtime error. ALang has no undefined behavior: every failure is a trap with a code. */
public final class Trap extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public final Code code;
    public final Span span;
    /** Call stack, innermost first: "fn name (line:col)". */
    public final List<String> trace = new ArrayList<>();

    /** The exact message: the text of a str value in it need not be valid UTF-8. */
    private final byte[] bytes;
    /** What to do about this trap at its place, or null for the code's explanation. */
    private final String hint;

    public Trap(Code code, Span span, String message) {
        this(code, span, message, null);
    }

    /** A trap with a hint of its own, for a cause that one fix answers (see TrapHints). */
    public Trap(Code code, Span span, String message, String hint) {
        super(message, null, false, false);
        this.code = code;
        this.span = span;
        this.bytes = message.getBytes(StandardCharsets.UTF_8);
        this.hint = hint;
    }

    /**
     * A trap whose message holds bytes of str values, which the C backend writes as they are. {@link
     * #getMessage()} then has U+FFFD for bytes that are not UTF-8; {@link #messageBytes()} has them all.
     */
    public Trap(Code code, Span span, byte[] message) {
        this(code, span, message, null);
    }

    /** A trap of str bytes with a hint of its own. */
    public Trap(Code code, Span span, byte[] message, String hint) {
        super(new String(message, StandardCharsets.UTF_8), null, false, false);
        this.code = code;
        this.span = span;
        this.bytes = message.clone();
        this.hint = hint;
    }

    /** What to do about the trap: its own hint, else the explanation of its code. */
    public String hint() {
        return hint != null ? hint : code.explanation;
    }

    /** The message exactly as the C backend writes it. */
    public byte[] messageBytes() {
        return bytes.clone();
    }
}

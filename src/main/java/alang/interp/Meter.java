package alang.interp;

import alang.diag.*;

/**
 * What a run costs, in steps, against its budget (`--max-steps`), and a way for another thread to stop it.
 *
 * <p>A statement or a loop iteration is a step. Work on data is counted in units, {@link #UNITS_PER_STEP} to
 * a step: a byte of a str, or a slot of a list, array, map or set that an operation makes, moves or clears
 * in bulk, is 1 unit (a str counts the bytes of its text, whatever its capacity, but in a secret its capacity, so
 * that the steps do not tell its length; a list, array, map or set counts its capacity, which it allocates); a byte handled on its own, as a hash does, is {@link #BYTE_BY_BYTE}; an element, field or
 * entry that it handles one at a time is {@link #ELEMENT}; a comparison of a sort, writing a number as text,
 * reading or writing a JSON value, and the float functions cost what they take (see the constants). The weights
 * make a step of work take about as long as a simple statement, measured on the reference interpreter, so the
 * budget bounds the time a run takes, not only the statements it runs. The
 * count depends only on the program and its input: the same run costs the same steps every time, and traps
 * at the same point when it runs out.
 *
 * <p>{@link #stop} is the exception: a host calls it from another thread, when the run's time is up or its
 * caller no longer wants the result, and the run then ends with {@link Stopped} at its next step. It is the
 * only part of a run that another thread touches.
 */
public final class Meter {
    /** The units of work that make one step. */
    public static final long UNITS_PER_STEP = 128;

    /** The units of an element, field, entry or value handled on its own: copied, compared or written. */
    static final long ELEMENT = 16;

    /**
     * The units of a byte handled on its own, each turn of the loop waiting on the one before: hashed, decoded, or
     * changed in case. Several times a byte copied, compared or searched in bulk.
     */
    static final long BYTE_BY_BYTE = 6;

    /**
     * The units of a value read from JSON text (from_json), besides its bytes: a number, string, array, object,
     * true, false or null, parsed, checked against its type and made.
     */
    static final long JSON_READ = 384;

    /**
     * The units of each digit of a number read from JSON text, and of each power of ten (to 400) its exponent moves
     * the point: turning a decimal into binary exactly takes longer the more digits, and the further from 1, it is.
     */
    static final long JSON_DIGIT = 8;

    /**
     * The units of a value written as JSON text (to_json), besides the bytes of a str and the digits of a float
     * ({@link #floatText}): its digits, quotes, brackets and separators.
     */
    static final long JSON_WRITE = 144;

    /** The units of one comparison of a sort, with the moves around it. */
    static final long COMPARISON = 56;

    /** The units of writing an integer as text. */
    static final long INT_TEXT = 128;

    /** The units of a float function: sqrt, sin, exp, pow and the like. */
    static final long FLOAT_MATH = 128;

    /**
     * The units of writing a float as text, which works out its exact decimal value first: more digits, and
     * so more work, the further its binary exponent is from 0. Zero, nan and the infinities are written as they are.
     */
    static long floatText(double d) {
        if (d == 0 || !Double.isFinite(d)) return INT_TEXT;
        return 2816 + 22L * Math.abs(Math.getExponent(d));
    }

    private final long maxSteps;
    private long steps;
    /** Units not yet counted as a step: always less than UNITS_PER_STEP between charges. */
    private long units;
    /** The statement being run, or the call being made: where an exhausted budget traps. */
    private Span at;
    /** Whether a line is being printed: its work is counted, and the budget applies once it is out. */
    private boolean holding;
    /** Set by {@link #stop}, from any thread; read at every step. */
    private volatile Stopped stopped;

    /** A meter for a run of at most {@code maxSteps} steps; 0 means no budget. */
    public Meter(long maxSteps) {
        this.maxSteps = maxSteps;
    }

    /** The steps so far. */
    public long steps() {
        return steps;
    }

    /**
     * Stops the run at its next step with {@link Stopped}, {@code code} ("timeout" or "cancelled") and
     * {@code message}. Safe to call from any thread, at any time, and more than once: the first reason is kept.
     */
    public synchronized void stop(String code, String message) {
        if (stopped == null) stopped = new Stopped(code, message);
    }

    /** Where an exhausted budget traps until the next statement starts. */
    void at(Span s) {
        at = s;
    }

    Span at() {
        return at;
    }

    /** The work so far, in units: what {@link #units} adds to, as steps and the units of the step not yet counted. */
    long spent() {
        return steps * UNITS_PER_STEP + units;
    }

    /**
     * The units of work that exhaust the budget from here, at the next check: the run goes on through any fewer. A run
     * with no budget, or one too large to count in units, has all the room there is.
     */
    long room() {
        if (maxSteps <= 0 || maxSteps >= Long.MAX_VALUE / UNITS_PER_STEP - 1) return Long.MAX_VALUE;
        return (maxSteps + 1) * UNITS_PER_STEP - spent();
    }

    /** Whether a line is being printed, during which the budget is not checked (see {@link #hold}). */
    boolean holding() {
        return holding;
    }

    /** A statement or a loop iteration at {@code s}. */
    void step(Span s) {
        at = s;
        steps++;
        check();
    }

    /** {@code n} units of work on data. */
    void units(long n) {
        units += n;
        if (units >= UNITS_PER_STEP) {
            steps += units / UNITS_PER_STEP;
            units %= UNITS_PER_STEP;
            if (!holding) check();
        }
    }

    /**
     * Counts the work that follows without stopping the run, until {@link #release}: print() writes its line
     * whole, so that a trap never leaves half a line. A line costs what its value costs, which the memory
     * bound limits.
     */
    void hold() {
        holding = true;
    }

    /** Ends {@link #hold}: the run stops here if the work since then has used up its budget. */
    void release() {
        holding = false;
        check();
    }

    /** {@code n} bytes made, copied, compared, searched or written. */
    void bytes(long n) {
        units(n);
    }

    /** {@code n} bytes handled one at a time ({@link #BYTE_BY_BYTE}). */
    void bytesOneByOne(long n) {
        units(n * BYTE_BY_BYTE);
    }

    /** {@code n} slots of a list, array, map or set made, moved or cleared in bulk. */
    void slots(long n) {
        units(n);
    }

    /** {@code n} elements, fields, entries or values handled one at a time. */
    void elements(long n) {
        units(n * ELEMENT);
    }

    /** Throws the {@link Stopped} that {@link #stop} set, if any: for a run that waits, as for a person's approval. */
    public void stopIfAsked() {
        Stopped s = stopped;
        if (s != null) throw s;
    }

    private void check() {
        if (steps > maxSteps && maxSteps > 0) throw new Trap(Code.R0011, at, "step budget of " + maxSteps + " steps exhausted");
        Stopped s = stopped;
        if (s != null) throw s;
    }
}

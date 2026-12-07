package alang.cli;

/**
 * The fuzzer's choices: SplitMix64 from a fixed seed, so a fuzz run makes the same calls in the same order on every run
 * and machine. It is not a {@link java.util.random.RandomGenerator}, which the toolchain does not use (ArchitectureTest).
 */
final class Seeded {
    private long state;

    Seeded(long seed) {
        state = seed;
    }

    private long next() {
        long z = state += 0x9e3779b97f4a7c15L;
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    /** A number from 0 to {@code bound} - 1. */
    int nextInt(int bound) {
        if (bound <= 0) throw new IllegalArgumentException("bound must be positive");
        return (int) Long.remainderUnsigned(next(), bound);
    }

    boolean nextBoolean() {
        return next() < 0;
    }

    /** A number from {@code from} to {@code to} - 1. */
    long nextLong(long from, long to) {
        if (from >= to) throw new IllegalArgumentException("empty range");
        return from + Long.remainderUnsigned(next(), to - from);
    }
}

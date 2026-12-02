package alang.interp;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Objects;

/**
 * A ByteArrayOutputStream without its locks, for text a builtin writes a few bytes at a time (to_json): one thread
 * writes it, and a lock for each write would cost several times the work the step meter charges for.
 */
final class Bytes extends ByteArrayOutputStream {
    @Override
    public void write(int b) {
        room(1);
        buf[count++] = (byte) b;
    }

    @Override
    public void write(byte[] b, int off, int len) {
        Objects.checkFromIndexSize(off, len, b.length);
        room(len);
        System.arraycopy(b, off, buf, count, len);
        count += len;
    }

    @Override
    public void writeBytes(byte[] b) {
        write(b, 0, b.length);
    }

    /** Grows the buffer, if need be, to take {@code more} bytes. */
    private void room(int more) {
        if (more > buf.length - count) buf = Arrays.copyOf(buf, Math.max(buf.length * 2, Math.addExact(count, more)));
    }
}

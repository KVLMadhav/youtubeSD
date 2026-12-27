package learning.youtube;

/**
 * Decides what to do with an HTTP "Range" header when a player asks for part of a video.
 * A video player rarely downloads the whole file: it asks for "bytes=0-1048575", then the
 * next piece, and jumps ahead with a new range when the viewer seeks.
 *
 * Supported forms (one range only):
 *   bytes=100-199   bytes 100 to 199 inclusive
 *   bytes=100-      from byte 100 to the end
 *   bytes=-500      the last 500 bytes
 *
 * HTTP lets a server ignore a Range header it does not understand and simply send the
 * whole file, so malformed or multi-range headers become FULL. A range that starts past
 * the end of the file is UNSATISFIABLE (HTTP 416), because ignoring it would hide a real
 * client bug.
 */
record ByteRange(long start, long end) {

    enum Kind { FULL, PARTIAL, UNSATISFIABLE }

    record Decision(Kind kind, ByteRange range) {}

    long length() {
        return end - start + 1;
    }

    static Decision decide(String header, long size) {
        Decision full = new Decision(Kind.FULL, new ByteRange(0, size - 1));
        if (header == null || header.isBlank()) {
            return full;
        }
        String value = header.trim();
        if (!value.startsWith("bytes=") || value.contains(",")) {
            return full;
        }
        String spec = value.substring("bytes=".length()).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return full;
        }
        String left = spec.substring(0, dash).trim();
        String right = spec.substring(dash + 1).trim();
        try {
            if (left.isEmpty()) {
                // Suffix form: the last N bytes.
                if (right.isEmpty()) {
                    return full;
                }
                long suffix = Long.parseLong(right);
                if (suffix <= 0) {
                    return new Decision(Kind.UNSATISFIABLE, null);
                }
                long start = Math.max(0, size - suffix);
                return new Decision(Kind.PARTIAL, new ByteRange(start, size - 1));
            }
            long start = Long.parseLong(left);
            // Check this before "end < start": for "bytes=1000-" on a 1000-byte file the
            // open end becomes 999, and we must answer 416, not quietly send the whole file.
            if (start >= size) {
                return new Decision(Kind.UNSATISFIABLE, null);
            }
            long end = right.isEmpty() ? size - 1 : Long.parseLong(right);
            if (start < 0 || end < start) {
                return full;
            }
            // Asking for more than exists is fine; we trim to the real end of the file.
            return new Decision(Kind.PARTIAL, new ByteRange(start, Math.min(end, size - 1)));
        } catch (NumberFormatException notANumber) {
            return full;
        }
    }
}

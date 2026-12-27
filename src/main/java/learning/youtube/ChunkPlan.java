package learning.youtube;

import java.util.ArrayList;
import java.util.List;

/**
 * The arithmetic of splitting one file into fixed-size chunks. No database, no HTTP,
 * so it is easy to unit-test and easy to reason about.
 *
 * Example: 600,000 bytes with 262,144-byte chunks gives 3 chunks:
 * index 0 and 1 are 262,144 bytes each, and index 2 (the last one) is 75,712 bytes.
 */
record ChunkPlan(long totalBytes, int chunkSize) {

    ChunkPlan {
        if (totalBytes <= 0 || chunkSize <= 0) {
            throw new IllegalArgumentException("totalBytes and chunkSize must be positive");
        }
    }

    int totalChunks() {
        // Round up: a 1-byte remainder still needs its own chunk.
        return Math.toIntExact((totalBytes + chunkSize - 1) / chunkSize);
    }

    /** Every chunk is full-sized except possibly the last one. */
    int expectedSize(int index) {
        if (index < 0 || index >= totalChunks()) {
            throw new IllegalArgumentException("chunk index out of range: " + index);
        }
        if (index < totalChunks() - 1) {
            return chunkSize;
        }
        long remainder = totalBytes - (long) chunkSize * (totalChunks() - 1);
        return Math.toIntExact(remainder);
    }

    /** Which chunk holds this byte? Used to serve a byte range from stored chunks. */
    int chunkOf(long byteOffset) {
        return Math.toIntExact(byteOffset / chunkSize);
    }

    /**
     * Turns the sorted list of received indexes into the gaps the client still has to send,
     * written compactly: received [0, 1, 4] out of 7 becomes ["2-3", "5-6"].
     * A resuming client reads this and sends only what is listed.
     */
    static List<String> missingRanges(int totalChunks, List<Integer> receivedSorted) {
        List<String> gaps = new ArrayList<>();
        int next = 0;
        for (int received : receivedSorted) {
            if (received > next) {
                gaps.add(label(next, received - 1));
            }
            next = Math.max(next, received + 1);
        }
        if (next < totalChunks) {
            gaps.add(label(next, totalChunks - 1));
        }
        return gaps;
    }

    private static String label(int from, int to) {
        return from == to ? Integer.toString(from) : from + "-" + to;
    }
}

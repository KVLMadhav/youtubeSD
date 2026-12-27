package learning.youtube;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ByteRangeTest {

    private static final long SIZE = 1000;

    private static ByteRange.Decision decide(String header) {
        return ByteRange.decide(header, SIZE);
    }

    @Test
    void noHeaderMeansWholeFile() {
        ByteRange.Decision d = decide(null);
        assertEquals(ByteRange.Kind.FULL, d.kind());
        assertEquals(new ByteRange(0, 999), d.range());
    }

    @Test
    void closedRange() {
        ByteRange.Decision d = decide("bytes=100-199");
        assertEquals(ByteRange.Kind.PARTIAL, d.kind());
        assertEquals(100, d.range().length());
    }

    @Test
    void openEndedAndOversizedRangesAreTrimmed() {
        assertEquals(new ByteRange(900, 999), decide("bytes=900-").range());
        assertEquals(new ByteRange(900, 999), decide("bytes=900-5000").range());
    }

    @Test
    void suffixRangeMeansLastBytes() {
        assertEquals(new ByteRange(800, 999), decide("bytes=-200").range());
        assertEquals(new ByteRange(0, 999), decide("bytes=-5000").range());
    }

    @Test
    void startingPastTheEndIsUnsatisfiable() {
        assertEquals(ByteRange.Kind.UNSATISFIABLE, decide("bytes=1000-").kind());
        assertEquals(ByteRange.Kind.UNSATISFIABLE, decide("bytes=-0").kind());
    }

    @Test
    void headersWeDoNotSupportFallBackToTheWholeFile() {
        assertEquals(ByteRange.Kind.FULL, decide("bytes=0-10,20-30").kind());
        assertEquals(ByteRange.Kind.FULL, decide("items=0-10").kind());
        assertEquals(ByteRange.Kind.FULL, decide("bytes=abc-").kind());
        assertEquals(ByteRange.Kind.FULL, decide("bytes=50-10").kind());
    }
}

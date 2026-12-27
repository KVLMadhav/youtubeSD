package learning.youtube;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Pure arithmetic, so these run during the Docker build without a database. */
class ChunkPlanTest {

    @Test
    void lastChunkHoldsTheRemainder() {
        ChunkPlan plan = new ChunkPlan(600_000, 262_144);
        assertEquals(3, plan.totalChunks());
        assertEquals(262_144, plan.expectedSize(0));
        assertEquals(262_144, plan.expectedSize(1));
        assertEquals(75_712, plan.expectedSize(2));
    }

    @Test
    void exactMultipleHasNoTinyExtraChunk() {
        ChunkPlan plan = new ChunkPlan(524_288, 262_144);
        assertEquals(2, plan.totalChunks());
        assertEquals(262_144, plan.expectedSize(1));
    }

    @Test
    void oneByteFileIsOneChunk() {
        ChunkPlan plan = new ChunkPlan(1, 262_144);
        assertEquals(1, plan.totalChunks());
        assertEquals(1, plan.expectedSize(0));
    }

    @Test
    void indexOutsideThePlanIsRejected() {
        ChunkPlan plan = new ChunkPlan(600_000, 262_144);
        assertThrows(IllegalArgumentException.class, () -> plan.expectedSize(3));
        assertThrows(IllegalArgumentException.class, () -> plan.expectedSize(-1));
    }

    @Test
    void byteOffsetsMapToTheirChunk() {
        ChunkPlan plan = new ChunkPlan(600_000, 262_144);
        assertEquals(0, plan.chunkOf(0));
        assertEquals(0, plan.chunkOf(262_143));
        assertEquals(1, plan.chunkOf(262_144));
        assertEquals(2, plan.chunkOf(599_999));
    }

    @Test
    void missingRangesAreCompact() {
        assertEquals(List.of("0-6"), ChunkPlan.missingRanges(7, List.of()));
        assertEquals(List.of("2-3", "5-6"), ChunkPlan.missingRanges(7, List.of(0, 1, 4)));
        assertEquals(List.of("1"), ChunkPlan.missingRanges(3, List.of(0, 2)));
        assertEquals(List.of(), ChunkPlan.missingRanges(3, List.of(0, 1, 2)));
    }
}

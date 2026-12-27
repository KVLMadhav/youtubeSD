package learning.youtube;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Runs the real services against a real PostgreSQL that already has db/schema.sql applied.
 * Skipped unless TEST_DB_URL is set, which is why the Docker build (no database) skips it:
 *   TEST_DB_URL=jdbc:postgresql://localhost:5433/youtube mvn test
 * WARNING: it deletes uploads and videos. Use the throw-away Compose database only.
 */
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class UploadIntegrationTest {

    private static final int CHUNK = 1024;          // small chunks keep the test fast
    private static final String ASHA = "cooking_with_asha";
    private static final String RAVI = "travel_ravi";

    private Db db;
    private UploadService uploads;
    private VideoService videos;

    @BeforeEach
    void setUp() throws SQLException {
        db = new Db(System.getenv("TEST_DB_URL"),
                System.getenv().getOrDefault("TEST_DB_USER", "youtube"),
                System.getenv().getOrDefault("TEST_DB_PASSWORD", "learning-only"));
        db.inTransaction(c -> {
            c.createStatement().execute("TRUNCATE videos, upload_chunks, upload_sessions");
            return null;
        });
        UploadRepository ur = new UploadRepository();
        VideoRepository vr = new VideoRepository();
        uploads = new UploadService(db, ur, vr, CHUNK, 10_000_000, 60);
        videos = new VideoService(db, ur, vr);
    }

    // ---- helpers ----

    private static byte[] file(int size) {
        byte[] data = new byte[size];
        new Random(42).nextBytes(data);
        return data;
    }

    private static byte[] chunk(byte[] file, int index) {
        int from = index * CHUNK;
        return Arrays.copyOfRange(file, from, Math.min(file.length, from + CHUNK));
    }

    private Models.UploadCreated start(byte[] file) throws SQLException {
        return uploads.create(ASHA, new Models.CreateUploadRequest("Masala dosa at home", "video/mp4",
                (long) file.length, UploadService.sha256Hex(file)));
    }

    private Models.ChunkReceipt send(UUID id, byte[] file, int index) throws SQLException {
        byte[] part = chunk(file, index);
        return uploads.putChunk(ASHA, id, index, UploadService.sha256Hex(part), part);
    }

    private byte[] play(UUID videoId, String range) throws SQLException {
        VideoService.Playback p = videos.prepare(videoId, range);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        videos.stream(p, out);
        return out.toByteArray();
    }

    private int count(String sql, UUID id) throws SQLException {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setObject(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
    }

    // ---- the core flow ----

    @Test
    void outOfOrderChunksCompleteIntoOnePlayableVideo() throws Exception {
        byte[] f = file(2500);                       // 1024 + 1024 + 452
        Models.UploadCreated u = start(f);
        assertEquals(3, u.totalChunks());

        send(u.uploadId(), f, 2);
        send(u.uploadId(), f, 0);
        send(u.uploadId(), f, 1);

        Models.CompleteResult done = uploads.complete(ASHA, u.uploadId());
        assertFalse(done.alreadyCompleted());
        assertArrayEquals(f, play(done.videoId(), null));
        // A range that crosses the 0/1 chunk boundary.
        assertArrayEquals(Arrays.copyOfRange(f, 1000, 1100), play(done.videoId(), "bytes=1000-1099"));
        assertArrayEquals(Arrays.copyOfRange(f, 2400, 2500), play(done.videoId(), "bytes=-100"));
    }

    // ---- the unique feature: resumable, retry-safe, publish-once ----

    @Test
    void progressListsExactlyTheMissingChunksForResume() throws Exception {
        byte[] f = file(7 * CHUNK);
        Models.UploadCreated u = start(f);
        send(u.uploadId(), f, 0);
        send(u.uploadId(), f, 1);
        send(u.uploadId(), f, 4);

        Models.UploadProgress p = uploads.progress(ASHA, u.uploadId());
        assertEquals("UPLOADING", p.state());
        assertEquals(3, p.receivedChunks());
        assertEquals(List.of("2-3", "5-6"), p.missingChunks());
    }

    @Test
    void identicalRetryIsAcknowledgedAndStoredOnce() throws Exception {
        byte[] f = file(2000);
        Models.UploadCreated u = start(f);
        assertEquals("STORED", send(u.uploadId(), f, 0).result());
        Models.ChunkReceipt again = send(u.uploadId(), f, 0);
        assertEquals("ALREADY_RECEIVED", again.result());
        assertEquals(1, again.receivedChunks());
        assertEquals(1, count("SELECT count(*) FROM upload_chunks WHERE upload_id = ?", u.uploadId()));
    }

    @Test
    void differentBytesForAStoredIndexAreAConflict() throws Exception {
        byte[] f = file(2000);
        Models.UploadCreated u = start(f);
        send(u.uploadId(), f, 0);
        byte[] other = file(3000);
        byte[] wrong = Arrays.copyOfRange(other, 1500, 1500 + CHUNK);
        Failure e = assertThrows(Failure.class,
                () -> uploads.putChunk(ASHA, u.uploadId(), 0, UploadService.sha256Hex(wrong), wrong));
        assertEquals("CHUNK_CONFLICT", e.code);
    }

    @Test
    void corruptedChunkIsRejectedBeforeStorage() throws Exception {
        byte[] f = file(2000);
        Models.UploadCreated u = start(f);
        byte[] part = chunk(f, 0);
        String sha = UploadService.sha256Hex(part);
        part[10] ^= 1;                               // one flipped bit "in transit"
        Failure e = assertThrows(Failure.class, () -> uploads.putChunk(ASHA, u.uploadId(), 0, sha, part));
        assertEquals("CHUNK_CHECKSUM_MISMATCH", e.code);
        assertEquals(0, count("SELECT count(*) FROM upload_chunks WHERE upload_id = ?", u.uploadId()));
    }

    @Test
    void wrongSizedChunkIsRejected() throws Exception {
        byte[] f = file(2000);
        Models.UploadCreated u = start(f);
        byte[] shortPart = Arrays.copyOfRange(f, 0, 500);
        Failure e = assertThrows(Failure.class,
                () -> uploads.putChunk(ASHA, u.uploadId(), 0, UploadService.sha256Hex(shortPart), shortPart));
        assertEquals("CHUNK_SIZE_MISMATCH", e.code);
    }

    @Test
    void completingEarlyReportsWhatIsMissing() throws Exception {
        byte[] f = file(3 * CHUNK);
        Models.UploadCreated u = start(f);
        send(u.uploadId(), f, 1);
        Failure e = assertThrows(Failure.class, () -> uploads.complete(ASHA, u.uploadId()));
        assertEquals("CHUNKS_MISSING", e.code);
        assertEquals(List.of("0", "2"), e.details.get("missingChunks"));
    }

    @Test
    void manySimultaneousCompletesPublishExactlyOneVideo() throws Exception {
        byte[] f = file(5 * CHUNK + 7);
        Models.UploadCreated u = start(f);
        for (int i = 0; i < u.totalChunks(); i++) {
            send(u.uploadId(), f, i);
        }
        List<Models.CompleteResult> results = race(8, () -> uploads.complete(ASHA, u.uploadId()));

        Set<UUID> ids = new HashSet<>();
        int fresh = 0;
        for (Models.CompleteResult r : results) {
            ids.add(r.videoId());
            if (!r.alreadyCompleted()) {
                fresh++;
            }
        }
        assertEquals(1, ids.size(), "every caller must see the same video");
        assertEquals(1, fresh, "exactly one caller actually published");
        assertEquals(1, count("SELECT count(*) FROM videos WHERE upload_id = ?", u.uploadId()));
    }

    @Test
    void simultaneousIdenticalChunkRetriesStoreOneRow() throws Exception {
        byte[] f = file(2 * CHUNK);
        Models.UploadCreated u = start(f);
        List<Models.ChunkReceipt> results = race(6, () -> send(u.uploadId(), f, 1));
        long stored = results.stream().filter(r -> r.result().equals("STORED")).count();
        assertEquals(1, stored);
        assertEquals(1, count("SELECT count(*) FROM upload_chunks WHERE upload_id = ?", u.uploadId()));
    }

    @Test
    void wrongWholeFileChecksumFailsAndTheFailureIsRemembered() throws Exception {
        byte[] f = file(2 * CHUNK);
        Models.UploadCreated u = uploads.create(ASHA, new Models.CreateUploadRequest("Oops", "video/mp4",
                (long) f.length, UploadService.sha256Hex(file(10))));   // declared hash of some other file
        send(u.uploadId(), f, 0);
        send(u.uploadId(), f, 1);
        Failure e = assertThrows(Failure.class, () -> uploads.complete(ASHA, u.uploadId()));
        assertEquals("FILE_CHECKSUM_MISMATCH", e.code);

        // The FAILED state was committed, so a retry does not try again or publish anything.
        assertEquals("FAILED", uploads.progress(ASHA, u.uploadId()).state());
        Failure again = assertThrows(Failure.class, () -> uploads.complete(ASHA, u.uploadId()));
        assertEquals("UPLOAD_FAILED", again.code);
        assertEquals(0, count("SELECT count(*) FROM videos WHERE upload_id = ?", u.uploadId()));
    }

    @Test
    void expiredSessionRefusesChunks() throws Exception {
        byte[] f = file(2 * CHUNK);
        Models.UploadCreated u = start(f);
        db.inTransaction(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE upload_sessions SET created_at = now() - interval '2 days', "
                            + "expires_at = now() - interval '1 minute' WHERE id = ?")) {
                ps.setObject(1, u.uploadId());
                ps.executeUpdate();
            }
            return null;
        });
        assertEquals("EXPIRED", uploads.progress(ASHA, u.uploadId()).state());
        Failure e = assertThrows(Failure.class, () -> send(u.uploadId(), f, 0));
        assertEquals("UPLOAD_EXPIRED", e.code);
        assertEquals(410, e.status);
    }

    @Test
    void anotherChannelCannotSeeOrWriteTheUpload() throws Exception {
        byte[] f = file(2 * CHUNK);
        Models.UploadCreated u = start(f);
        byte[] part = chunk(f, 0);
        Failure e = assertThrows(Failure.class,
                () -> uploads.putChunk(RAVI, u.uploadId(), 0, UploadService.sha256Hex(part), part));
        assertEquals(404, e.status);
        assertEquals("UPLOAD_NOT_FOUND", e.code);
    }

    @Test
    void completedUploadRefusesLateChunksAndRepeatCompleteIsHarmless() throws Exception {
        byte[] f = file(CHUNK);
        Models.UploadCreated u = start(f);
        send(u.uploadId(), f, 0);
        Models.CompleteResult first = uploads.complete(ASHA, u.uploadId());
        Models.CompleteResult second = uploads.complete(ASHA, u.uploadId());
        assertTrue(second.alreadyCompleted());
        assertEquals(first.videoId(), second.videoId());
        Failure e = assertThrows(Failure.class, () -> send(u.uploadId(), f, 0));
        assertEquals("UPLOAD_ALREADY_COMPLETED", e.code);
        assertNull(uploads.progress(ASHA, u.uploadId()).failureReason());
    }

    /** Starts n copies of the task at the same instant and collects their results. */
    private static <T> List<T> race(int n, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                return task.call();
            }));
        }
        go.countDown();
        List<T> results = new ArrayList<>();
        for (Future<T> f : futures) {
            results.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();
        return results;
    }
}

package learning.youtube;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The unique feature lives here: Resumable Upload Sessions.
 *
 * The rules, in one place:
 *  1. The client declares size and whole-file SHA-256 up front; the server picks the chunk size.
 *  2. Each chunk carries its own SHA-256. Bad bytes are rejected before they touch the database.
 *  3. A chunk index is stored once. Re-sending identical bytes is a harmless retry;
 *     sending different bytes for a stored index is a conflict.
 *  4. Progress shows exactly which chunks are missing, so a client resumes instead of restarting.
 *  5. "Complete" runs once per session: it checks every chunk is present, re-hashes the whole
 *     file, and publishes exactly one video. Calling it again returns the same video.
 */
final class UploadService {

    /** The biggest chunk size the server may be configured with. Api.java uses it as a body limit. */
    static final int MAX_CHUNK_SIZE = 8 * 1024 * 1024;

    private final Db db;
    private final UploadRepository uploads;
    private final VideoRepository videos;
    private final int chunkSize;
    private final long maxVideoBytes;
    private final int ttlMinutes;

    UploadService(Db db, UploadRepository uploads, VideoRepository videos,
                  int chunkSize, long maxVideoBytes, int ttlMinutes) {
        if (chunkSize < 1024 || chunkSize > MAX_CHUNK_SIZE) {
            throw new IllegalArgumentException("chunk size must be between 1 KiB and 8 MiB");
        }
        this.db = db;
        this.uploads = uploads;
        this.videos = videos;
        this.chunkSize = chunkSize;
        this.maxVideoBytes = maxVideoBytes;
        this.ttlMinutes = ttlMinutes;
    }

    // ---- 1. Start a session -------------------------------------------------------------

    Models.UploadCreated create(String channelHandle, Models.CreateUploadRequest request) throws SQLException {
        List<String> problems = new ArrayList<>();
        String title = request.title() == null ? "" : request.title().trim();
        if (title.isEmpty() || title.length() > 100) {
            problems.add("title must be 1 to 100 characters");
        }
        String contentType = request.contentType() == null ? "" : request.contentType().trim().toLowerCase(Locale.ROOT);
        if (!contentType.matches("video/[a-z0-9.+-]+")) {
            problems.add("contentType must look like video/mp4");
        }
        Long totalBytes = request.totalBytes();
        if (totalBytes == null || totalBytes <= 0 || totalBytes > maxVideoBytes) {
            problems.add("totalBytes must be between 1 and " + maxVideoBytes);
        }
        String fileSha = normalizeSha(request.fileSha256());
        if (fileSha == null) {
            problems.add("fileSha256 must be 64 hexadecimal characters");
        }
        if (!problems.isEmpty()) {
            throw new Failure(400, "VALIDATION_FAILED", String.join("; ", problems));
        }

        ChunkPlan plan = new ChunkPlan(totalBytes, chunkSize);
        UUID uploadId = UUID.randomUUID();
        String expiresAt = db.inTransaction(c -> {
            long channelId = requireChannel(c, channelHandle);
            return uploads.insertSession(c, uploadId, channelId, title, contentType, plan, fileSha, ttlMinutes);
        });
        return new Models.UploadCreated(uploadId, "UPLOADING", plan.totalBytes(), plan.chunkSize(),
                plan.totalChunks(), expiresAt, "/uploads/" + uploadId + "/chunks/{index}");
    }

    // ---- 2. Receive one chunk -----------------------------------------------------------

    Models.ChunkReceipt putChunk(String channelHandle, UUID uploadId, int index, String declaredSha, byte[] body)
            throws SQLException {
        String expectedSha = normalizeSha(declaredSha);
        if (expectedSha == null) {
            throw new Failure(400, "CHUNK_CHECKSUM_REQUIRED",
                    "send the chunk's SHA-256 as 64 hex characters in the X-Chunk-Sha256 header");
        }
        // Check integrity first and outside any transaction: a corrupted body should cost
        // us nothing in the database, and the client just re-sends this one chunk.
        String actualSha = sha256Hex(body);
        if (!actualSha.equals(expectedSha)) {
            throw new Failure(400, "CHUNK_CHECKSUM_MISMATCH",
                    "the bytes received do not match X-Chunk-Sha256; re-send this chunk",
                    Map.of("chunkIndex", index, "receivedSha256", actualSha));
        }

        return db.inTransaction(c -> {
            long channelId = requireChannel(c, channelHandle);
            Models.SessionRow session = owned(uploads.lockSessionShared(c, uploadId), channelId, uploadId);
            requireAcceptingChunks(session);

            ChunkPlan plan = session.plan();
            if (index < 0 || index >= plan.totalChunks()) {
                throw new Failure(400, "CHUNK_INDEX_OUT_OF_RANGE",
                        "chunk index must be between 0 and " + (plan.totalChunks() - 1));
            }
            int expectedSize = plan.expectedSize(index);
            if (body.length != expectedSize) {
                throw new Failure(400, "CHUNK_SIZE_MISMATCH",
                        "chunk " + index + " must be exactly " + expectedSize + " bytes, got " + body.length);
            }

            String result;
            if (uploads.insertChunkIfAbsent(c, uploadId, index, actualSha, body)) {
                result = "STORED";
            } else {
                String storedSha = uploads.findChunkSha(c, uploadId, index);
                if (!actualSha.equals(storedSha)) {
                    // Same index, different bytes: the client is confused (wrong file, wrong
                    // offset). Silently replacing a verified chunk could corrupt the video.
                    throw new Failure(409, "CHUNK_CONFLICT",
                            "chunk " + index + " was already stored with different bytes",
                            Map.of("chunkIndex", index, "storedSha256", storedSha));
                }
                result = "ALREADY_RECEIVED";
            }
            int received = uploads.receivedIndexes(c, uploadId).size();
            return new Models.ChunkReceipt(uploadId, index, result, received, plan.totalChunks());
        });
    }

    // ---- 3. Where am I? (used to resume) ------------------------------------------------

    Models.UploadProgress progress(String channelHandle, UUID uploadId) throws SQLException {
        return db.read(c -> {
            long channelId = requireChannel(c, channelHandle);
            Models.SessionRow s = owned(uploads.findSession(c, uploadId), channelId, uploadId);
            List<Integer> received = uploads.receivedIndexes(c, uploadId);
            long receivedBytes = uploads.receivedBytes(c, uploadId);
            Models.VideoRow video = "COMPLETED".equals(s.status()) ? videos.findByUploadId(c, uploadId) : null;
            return new Models.UploadProgress(uploadId, displayState(s), s.totalBytes(), s.chunkSize(),
                    s.totalChunks(), received.size(), receivedBytes,
                    ChunkPlan.missingRanges(s.totalChunks(), received), s.expiresAt(),
                    video == null ? null : video.id(), s.failureReason());
        });
    }

    // ---- 4. Finish and publish ----------------------------------------------------------

    /** What happened inside the transaction. A FAILED result is committed before we report it. */
    private record Completion(Models.VideoRow video, boolean alreadyCompleted, String failureReason) {}

    Models.CompleteResult complete(String channelHandle, UUID uploadId) throws SQLException {
        Completion outcome = db.inTransaction(c -> {
            long channelId = requireChannel(c, channelHandle);
            // FOR UPDATE: a second "complete" for this session waits here until the first commits,
            // then sees status COMPLETED and returns the same video instead of making another one.
            Models.SessionRow s = owned(uploads.lockSessionExclusive(c, uploadId), channelId, uploadId);

            if ("COMPLETED".equals(s.status())) {
                return new Completion(videos.findByUploadId(c, uploadId), true, null);
            }
            requireAcceptingChunks(s);

            List<Integer> received = uploads.receivedIndexes(c, uploadId);
            if (received.size() != s.totalChunks()) {
                List<String> missing = ChunkPlan.missingRanges(s.totalChunks(), received);
                throw new Failure(409, "CHUNKS_MISSING",
                        "upload is not complete yet; send the missing chunks first",
                        Map.of("missingChunks", missing));
            }

            // Every chunk matched its own checksum, but the client could still have sent the
            // right pieces of the wrong file, or put them at the wrong indexes. Hashing the
            // assembled bytes in index order is the only check that proves "this is the file
            // you promised".
            MessageDigest digest = newSha256();
            uploads.forEachChunk(c, uploadId, 0, s.totalChunks() - 1, (i, data) -> digest.update(data));
            String actual = HexFormat.of().formatHex(digest.digest());
            if (!actual.equals(s.fileSha256())) {
                String reason = "assembled file SHA-256 " + actual + " does not match declared " + s.fileSha256();
                uploads.markFailed(c, uploadId, reason);
                // Return instead of throwing, so the FAILED status commits and a retry sees it.
                return new Completion(null, false, reason);
            }

            Models.VideoRow video = videos.insertFromSession(c, UUID.randomUUID(), s);
            uploads.markCompleted(c, uploadId);
            return new Completion(video, false, null);
        });

        if (outcome.failureReason() != null) {
            throw new Failure(422, "FILE_CHECKSUM_MISMATCH", outcome.failureReason());
        }
        Models.VideoRow v = outcome.video();
        return new Models.CompleteResult(v.id(), uploadId, outcome.alreadyCompleted(), VideoService.view(v));
    }

    // ---- Shared rules -------------------------------------------------------------------

    private long requireChannel(Connection c, String handle) throws SQLException {
        if (handle == null || handle.isBlank()) {
            throw new Failure(401, "CHANNEL_REQUIRED", "send your channel handle in the X-Channel header");
        }
        Long id = uploads.findChannelId(c, handle.trim().toLowerCase(Locale.ROOT));
        if (id == null) {
            throw new Failure(401, "UNKNOWN_CHANNEL", "no channel with handle '" + handle.trim() + "'");
        }
        return id;
    }

    /**
     * Another channel's upload looks exactly like a missing one. Answering 403 would confirm
     * that the id exists, which leaks information for no benefit.
     */
    private static Models.SessionRow owned(Models.SessionRow s, long channelId, UUID uploadId) {
        if (s == null || s.channelId() != channelId) {
            throw new Failure(404, "UPLOAD_NOT_FOUND", "no upload " + uploadId + " for this channel");
        }
        return s;
    }

    private static void requireAcceptingChunks(Models.SessionRow s) {
        if ("FAILED".equals(s.status())) {
            throw new Failure(409, "UPLOAD_FAILED", "this upload failed and must be restarted: " + s.failureReason());
        }
        if ("COMPLETED".equals(s.status())) {
            throw new Failure(409, "UPLOAD_ALREADY_COMPLETED", "this upload is already published");
        }
        // Expiry is checked lazily, with PostgreSQL's clock, instead of by a background job.
        if (s.expired()) {
            throw new Failure(410, "UPLOAD_EXPIRED", "this upload expired at " + s.expiresAt() + "; start a new one");
        }
    }

    private static String displayState(Models.SessionRow s) {
        if ("UPLOADING".equals(s.status()) && s.expired()) {
            return "EXPIRED";
        }
        return s.status();
    }

    static String normalizeSha(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toLowerCase(Locale.ROOT);
        return v.matches("[0-9a-f]{64}") ? v : null;
    }

    static String sha256Hex(byte[] data) {
        return HexFormat.of().formatHex(newSha256().digest(data));
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            // Every Java runtime is required to ship SHA-256.
            throw new IllegalStateException(impossible);
        }
    }
}

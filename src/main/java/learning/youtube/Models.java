package learning.youtube;

import java.util.List;
import java.util.UUID;

/**
 * The shapes of data that cross a boundary: JSON in, JSON out, and rows read from the database.
 * Plain records, no behaviour. Jackson turns them into JSON field-by-field using the component
 * names, so the names here are exactly the names in the API documentation.
 * Timestamps are ISO-8601 strings to avoid an extra Jackson module.
 */
final class Models {

    private Models() {}

    // ---- Requests ---------------------------------------------------------------------

    /** Body of POST /uploads. */
    record CreateUploadRequest(String title, String contentType, Long totalBytes, String fileSha256) {}

    // ---- Responses --------------------------------------------------------------------

    record UploadCreated(UUID uploadId, String status, long totalBytes, int chunkSize, int totalChunks,
                         String expiresAt, String chunkUrlTemplate) {}

    /** result is STORED (first time) or ALREADY_RECEIVED (a safe retry of the same bytes). */
    record ChunkReceipt(UUID uploadId, int chunkIndex, String result, int receivedChunks, int totalChunks) {}

    /**
     * What a client needs to resume: how far it got and exactly which chunks are still missing.
     * state is UPLOADING, EXPIRED, COMPLETED or FAILED. EXPIRED is worked out at read time.
     */
    record UploadProgress(UUID uploadId, String state, long totalBytes, int chunkSize, int totalChunks,
                          int receivedChunks, long receivedBytes, List<String> missingChunks,
                          String expiresAt, UUID videoId, String failureReason) {}

    /** alreadyCompleted=true means this call was a retry and changed nothing. */
    record CompleteResult(UUID videoId, UUID uploadId, boolean alreadyCompleted, VideoView video) {}

    record VideoView(UUID id, String channel, String title, String contentType, long sizeBytes,
                     String sha256, String publishedAt, String contentUrl) {}

    record Health(String status, String database) {}

    // ---- Rows -------------------------------------------------------------------------

    /** An upload_sessions row plus "has it expired?" computed by PostgreSQL's clock. */
    record SessionRow(UUID id, long channelId, String title, String contentType, long totalBytes,
                      int chunkSize, int totalChunks, String fileSha256, String status,
                      String failureReason, String expiresAt, boolean expired) {

        ChunkPlan plan() {
            return new ChunkPlan(totalBytes, chunkSize);
        }
    }

    record VideoRow(UUID id, long channelId, String channelHandle, UUID uploadId, String title,
                    String contentType, long sizeBytes, int chunkSize, String sha256, String publishedAt) {}
}

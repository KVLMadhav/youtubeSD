package learning.youtube;

import java.io.IOException;
import java.io.OutputStream;
import java.sql.SQLException;
import java.util.UUID;

/**
 * The "watch" side: video metadata and byte-range playback.
 * Playback is split in two steps so Api.java can send correct headers before any bytes:
 *   prepare(...) checks the video, the Range header and that every needed chunk exists;
 *   stream(...)  then writes exactly those bytes.
 */
final class VideoService {

    /** Everything Api.java needs to answer a playback request. */
    record Playback(Models.VideoRow video, ByteRange.Kind kind, ByteRange range) {}

    private final Db db;
    private final UploadRepository uploads;
    private final VideoRepository videos;

    VideoService(Db db, UploadRepository uploads, VideoRepository videos) {
        this.db = db;
        this.uploads = uploads;
        this.videos = videos;
    }

    Models.VideoView get(UUID id) throws SQLException {
        return view(require(db.read(c -> videos.findById(c, id)), id));
    }

    Playback prepare(UUID id, String rangeHeader) throws SQLException {
        Models.VideoRow video = require(db.read(c -> videos.findById(c, id)), id);
        ByteRange.Decision decision = ByteRange.decide(rangeHeader, video.sizeBytes());
        if (decision.kind() == ByteRange.Kind.UNSATISFIABLE) {
            return new Playback(video, decision.kind(), null);
        }
        ByteRange range = decision.range();
        ChunkPlan plan = new ChunkPlan(video.sizeBytes(), video.chunkSize());
        int first = plan.chunkOf(range.start());
        int last = plan.chunkOf(range.end());
        int present = db.read(c -> uploads.countChunksBetween(c, video.uploadId(), first, last));
        // Should never happen (chunks of a published video cannot be deleted), but if it did we
        // would rather fail now with a clear 500 than send headers and then a truncated body.
        if (present != last - first + 1) {
            throw new IllegalStateException("video " + id + " is missing stored chunks " + first + ".." + last);
        }
        return new Playback(video, decision.kind(), range);
    }

    /**
     * Writes bytes range.start..range.end. Only the chunks that overlap the range are read,
     * so seeking to minute 40 of a long video does not read minutes 1 to 39.
     */
    void stream(Playback playback, OutputStream out) throws SQLException {
        Models.VideoRow v = playback.video();
        ByteRange range = playback.range();
        ChunkPlan plan = new ChunkPlan(v.sizeBytes(), v.chunkSize());
        int first = plan.chunkOf(range.start());
        int last = plan.chunkOf(range.end());
        // inTransaction only so the driver streams rows instead of loading them all (see forEachChunk).
        db.inTransaction(c -> {
            uploads.forEachChunk(c, v.uploadId(), first, last, (index, data) -> writeSlice(out, plan, range, index, data));
            return null;
        });
    }

    private static void writeSlice(OutputStream out, ChunkPlan plan, ByteRange range, int index, byte[] data)
            throws IOException {
        long chunkStart = (long) index * plan.chunkSize();
        long chunkEnd = chunkStart + data.length - 1;
        long from = Math.max(range.start(), chunkStart);
        long to = Math.min(range.end(), chunkEnd);
        out.write(data, (int) (from - chunkStart), (int) (to - from + 1));
    }

    private static Models.VideoRow require(Models.VideoRow video, UUID id) {
        if (video == null) {
            throw new Failure(404, "VIDEO_NOT_FOUND", "no video " + id);
        }
        return video;
    }

    static Models.VideoView view(Models.VideoRow v) {
        return new Models.VideoView(v.id(), v.channelHandle(), v.title(), v.contentType(), v.sizeBytes(),
                v.sha256(), v.publishedAt(), "/videos/" + v.id() + "/content");
    }
}

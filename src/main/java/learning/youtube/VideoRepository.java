package learning.youtube;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

/** SQL for published videos. The video's bytes are read through UploadRepository.forEachChunk. */
final class VideoRepository {

    private static final String SELECT_VIDEO = """
            SELECT v.id, v.channel_id, ch.handle, v.upload_id, v.title, v.content_type,
                   v.size_bytes, v.chunk_size, v.sha256, v.published_at
            FROM videos v JOIN channels ch ON ch.id = v.channel_id
            """;

    /** Copies the verified facts from the session into a video row and returns it. */
    Models.VideoRow insertFromSession(Connection c, UUID videoId, Models.SessionRow session) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO videos (id, channel_id, upload_id, title, content_type, size_bytes, chunk_size, sha256)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, videoId);
            ps.setLong(2, session.channelId());
            ps.setObject(3, session.id());
            ps.setString(4, session.title());
            ps.setString(5, session.contentType());
            ps.setLong(6, session.totalBytes());
            ps.setInt(7, session.chunkSize());
            ps.setString(8, session.fileSha256());
            ps.executeUpdate();
        }
        return findById(c, videoId);
    }

    Models.VideoRow findById(Connection c, UUID id) throws SQLException {
        return selectOne(c, SELECT_VIDEO + " WHERE v.id = ?", id);
    }

    Models.VideoRow findByUploadId(Connection c, UUID uploadId) throws SQLException {
        return selectOne(c, SELECT_VIDEO + " WHERE v.upload_id = ?", uploadId);
    }

    private Models.VideoRow selectOne(Connection c, String sql, UUID key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Models.VideoRow(
                        rs.getObject("id", UUID.class),
                        rs.getLong("channel_id"),
                        rs.getString("handle"),
                        rs.getObject("upload_id", UUID.class),
                        rs.getString("title"),
                        rs.getString("content_type"),
                        rs.getLong("size_bytes"),
                        rs.getInt("chunk_size"),
                        rs.getString("sha256"),
                        rs.getObject("published_at", OffsetDateTime.class).toInstant().toString());
            }
        }
    }
}

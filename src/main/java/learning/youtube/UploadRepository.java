package learning.youtube;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * All SQL for upload sessions and their chunks. No business rules here: it answers
 * questions and writes rows. Every method receives the Connection from the caller, so the
 * caller (a service) decides which statements share a transaction.
 */
final class UploadRepository {

    /** Called once per chunk, in index order. */
    @FunctionalInterface
    interface ChunkVisitor {
        void accept(int index, byte[] data) throws IOException;
    }

    private static final String SESSION_COLUMNS = """
            id, channel_id, title, content_type, total_bytes, chunk_size, total_chunks,
            file_sha256, status, failure_reason, expires_at, expires_at <= now() AS expired
            """;

    Long findChannelId(Connection c, String handle) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM channels WHERE handle = ?")) {
            ps.setString(1, handle);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    /** Creates the session and returns its expiry, computed with the database clock. */
    String insertSession(Connection c, UUID id, long channelId, String title, String contentType,
                         ChunkPlan plan, String fileSha256, int ttlMinutes) throws SQLException {
        String sql = """
                INSERT INTO upload_sessions
                    (id, channel_id, title, content_type, total_bytes, chunk_size, total_chunks,
                     file_sha256, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, now() + make_interval(mins => ?))
                RETURNING expires_at
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, id);
            ps.setLong(2, channelId);
            ps.setString(3, title);
            ps.setString(4, contentType);
            ps.setLong(5, plan.totalBytes());
            ps.setInt(6, plan.chunkSize());
            ps.setInt(7, plan.totalChunks());
            ps.setString(8, fileSha256);
            ps.setInt(9, ttlMinutes);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, java.time.OffsetDateTime.class).toInstant().toString();
            }
        }
    }

    /** Plain read, no lock. Good enough for showing progress. */
    Models.SessionRow findSession(Connection c, UUID id) throws SQLException {
        return selectSession(c, id, "");
    }

    /**
     * FOR SHARE: many chunk uploads for the same session may hold this at the same time,
     * but "complete" (which takes FOR UPDATE) has to wait for them, and they have to wait
     * for it. So a chunk can never sneak in while the file is being verified.
     */
    Models.SessionRow lockSessionShared(Connection c, UUID id) throws SQLException {
        return selectSession(c, id, " FOR SHARE");
    }

    /** FOR UPDATE: only one "complete" call per session can run at a time. */
    Models.SessionRow lockSessionExclusive(Connection c, UUID id) throws SQLException {
        return selectSession(c, id, " FOR UPDATE");
    }

    private Models.SessionRow selectSession(Connection c, UUID id, String lockClause) throws SQLException {
        String sql = "SELECT " + SESSION_COLUMNS + " FROM upload_sessions WHERE id = ?" + lockClause;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Models.SessionRow(
                        rs.getObject("id", UUID.class),
                        rs.getLong("channel_id"),
                        rs.getString("title"),
                        rs.getString("content_type"),
                        rs.getLong("total_bytes"),
                        rs.getInt("chunk_size"),
                        rs.getInt("total_chunks"),
                        rs.getString("file_sha256"),
                        rs.getString("status"),
                        rs.getString("failure_reason"),
                        rs.getObject("expires_at", java.time.OffsetDateTime.class).toInstant().toString(),
                        rs.getBoolean("expired"));
            }
        }
    }

    /**
     * Stores the chunk unless this index is already stored. Returns true if this call stored it.
     *
     * If two identical retries race, the second INSERT waits for the first transaction on the
     * primary key, then does nothing. The caller then reads the stored checksum to decide
     * between "same bytes, fine" and "different bytes, conflict".
     */
    boolean insertChunkIfAbsent(Connection c, UUID uploadId, int index, String sha256, byte[] data)
            throws SQLException {
        String sql = """
                INSERT INTO upload_chunks (upload_id, chunk_index, size_bytes, sha256, data)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (upload_id, chunk_index) DO NOTHING
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, uploadId);
            ps.setInt(2, index);
            ps.setInt(3, data.length);
            ps.setString(4, sha256);
            ps.setBytes(5, data);
            return ps.executeUpdate() == 1;
        }
    }

    String findChunkSha(Connection c, UUID uploadId, int index) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT sha256 FROM upload_chunks WHERE upload_id = ? AND chunk_index = ?")) {
            ps.setObject(1, uploadId);
            ps.setInt(2, index);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Sorted list of chunk indexes we hold. Served by the primary key index; no data is read. */
    List<Integer> receivedIndexes(Connection c, UUID uploadId) throws SQLException {
        List<Integer> indexes = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT chunk_index FROM upload_chunks WHERE upload_id = ? ORDER BY chunk_index")) {
            ps.setObject(1, uploadId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    indexes.add(rs.getInt(1));
                }
            }
        }
        return indexes;
    }

    long receivedBytes(Connection c, UUID uploadId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT coalesce(sum(size_bytes), 0) FROM upload_chunks WHERE upload_id = ?")) {
            ps.setObject(1, uploadId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    int countChunksBetween(Connection c, UUID uploadId, int from, int to) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT count(*) FROM upload_chunks WHERE upload_id = ? AND chunk_index BETWEEN ? AND ?")) {
            ps.setObject(1, uploadId);
            ps.setInt(2, from);
            ps.setInt(3, to);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /**
     * Walks chunks from..to in order without loading them all into memory.
     * The PostgreSQL driver only streams rows when auto-commit is off and a fetch size is set,
     * so callers run this inside db.inTransaction(...). With a fetch size of 4 and 256 KiB
     * chunks, about 1 MiB is buffered at a time.
     */
    void forEachChunk(Connection c, UUID uploadId, int from, int to, ChunkVisitor visitor) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT chunk_index, data FROM upload_chunks
                WHERE upload_id = ? AND chunk_index BETWEEN ? AND ?
                ORDER BY chunk_index
                """)) {
            ps.setFetchSize(4);
            ps.setObject(1, uploadId);
            ps.setInt(2, from);
            ps.setInt(3, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    try {
                        visitor.accept(rs.getInt(1), rs.getBytes(2));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            }
        }
    }

    void markCompleted(Connection c, UUID uploadId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE upload_sessions SET status = 'COMPLETED', completed_at = now() WHERE id = ?")) {
            ps.setObject(1, uploadId);
            ps.executeUpdate();
        }
    }

    void markFailed(Connection c, UUID uploadId, String reason) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE upload_sessions SET status = 'FAILED', failure_reason = ? WHERE id = ?")) {
            ps.setString(1, reason);
            ps.setObject(2, uploadId);
            ps.executeUpdate();
        }
    }
}

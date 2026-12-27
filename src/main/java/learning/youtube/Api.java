package learning.youtube;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The HTTP layer. It turns requests into service calls and results or Failures into responses.
 * No business rules live here; the only checks are "is this well-formed HTTP?" (path, JSON,
 * body size). We use the JDK's built-in HTTP server to keep the project free of a framework,
 * so every routing and header decision is visible in this one file.
 */
final class Api {

    private static final Pattern UPLOAD = Pattern.compile("^/uploads/([^/]+)$");
    private static final Pattern CHUNK = Pattern.compile("^/uploads/([^/]+)/chunks/([^/]+)$");
    private static final Pattern COMPLETE = Pattern.compile("^/uploads/([^/]+)/complete$");
    private static final Pattern VIDEO = Pattern.compile("^/videos/([^/]+)$");
    private static final Pattern CONTENT = Pattern.compile("^/videos/([^/]+)/content$");

    private static final int MAX_JSON_BYTES = 16 * 1024;

    private final UploadService uploads;
    private final VideoService videos;
    private final Db db;
    private final ObjectMapper json = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private HttpServer server;
    private ExecutorService threads;

    Api(UploadService uploads, VideoService videos, Db db) {
        this.uploads = uploads;
        this.videos = videos;
        this.db = db;
    }

    void start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        // A fixed pool caps concurrent requests, and therefore memory: each chunk upload
        // holds at most one chunk body (8 MiB worst case) in memory.
        threads = Executors.newFixedThreadPool(16);
        server.setExecutor(threads);
        server.createContext("/", this::handle);
        server.start();
    }

    void stop() {
        if (server != null) {
            server.stop(2);
            threads.shutdown();
        }
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            try {
                route(ex);
            } catch (Failure f) {
                sendError(ex, f.status, f.code, f.getMessage(), f.details);
            } catch (SQLException e) {
                if (isConnectionProblem(e)) {
                    sendError(ex, 503, "DATABASE_UNAVAILABLE", "the database is not reachable; try again shortly", Map.of());
                } else {
                    e.printStackTrace();
                    sendError(ex, 500, "INTERNAL_ERROR", "unexpected database error", Map.of());
                }
            } catch (UncheckedIOException clientWentAway) {
                // The viewer closed the player mid-download. Nothing to answer; just stop.
            } catch (RuntimeException e) {
                e.printStackTrace();
                sendError(ex, 500, "INTERNAL_ERROR", "unexpected error", Map.of());
            }
        }
    }

    private void route(HttpExchange ex) throws IOException, SQLException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        String channel = ex.getRequestHeaders().getFirst("X-Channel");
        Matcher m;

        if (path.equals("/health")) {
            requireMethod(method, "GET");
            sendHealth(ex);
        } else if (path.equals("/uploads")) {
            requireMethod(method, "POST");
            Models.CreateUploadRequest request = readJson(ex, Models.CreateUploadRequest.class);
            Models.UploadCreated created = uploads.create(channel, request);
            ex.getResponseHeaders().set("Location", "/uploads/" + created.uploadId());
            sendJson(ex, 201, created);
        } else if ((m = CHUNK.matcher(path)).matches()) {
            requireMethod(method, "PUT");
            UUID id = parseId(m.group(1));
            int index = parseIndex(m.group(2));
            byte[] body = readBody(ex, UploadService.MAX_CHUNK_SIZE, "CHUNK_TOO_LARGE");
            String sha = ex.getRequestHeaders().getFirst("X-Chunk-Sha256");
            Models.ChunkReceipt receipt = uploads.putChunk(channel, id, index, sha, body);
            // 201 the first time, 200 for a retry, so the client can tell them apart if it cares.
            sendJson(ex, "STORED".equals(receipt.result()) ? 201 : 200, receipt);
        } else if ((m = COMPLETE.matcher(path)).matches()) {
            requireMethod(method, "POST");
            Models.CompleteResult result = uploads.complete(channel, parseId(m.group(1)));
            sendJson(ex, result.alreadyCompleted() ? 200 : 201, result);
        } else if ((m = UPLOAD.matcher(path)).matches()) {
            requireMethod(method, "GET");
            sendJson(ex, 200, uploads.progress(channel, parseId(m.group(1))));
        } else if ((m = CONTENT.matcher(path)).matches()) {
            requireMethod(method, "GET");
            sendContent(ex, parseId(m.group(1)));
        } else if ((m = VIDEO.matcher(path)).matches()) {
            requireMethod(method, "GET");
            sendJson(ex, 200, videos.get(parseId(m.group(1))));
        } else {
            throw new Failure(404, "NOT_FOUND", "no route for " + path);
        }
    }

    // ---- Playback -----------------------------------------------------------------------

    private void sendContent(HttpExchange ex, UUID id) throws IOException, SQLException {
        VideoService.Playback playback = videos.prepare(id, ex.getRequestHeaders().getFirst("Range"));
        long size = playback.video().sizeBytes();
        var headers = ex.getResponseHeaders();
        headers.set("Accept-Ranges", "bytes");

        if (playback.kind() == ByteRange.Kind.UNSATISFIABLE) {
            headers.set("Content-Range", "bytes */" + size);
            sendError(ex, 416, "RANGE_NOT_SATISFIABLE", "the video is " + size + " bytes long", Map.of());
            return;
        }
        ByteRange range = playback.range();
        headers.set("Content-Type", playback.video().contentType());
        int status = 200;
        if (playback.kind() == ByteRange.Kind.PARTIAL) {
            status = 206;
            headers.set("Content-Range", "bytes " + range.start() + "-" + range.end() + "/" + size);
        }
        ex.sendResponseHeaders(status, range.length());
        try (OutputStream out = ex.getResponseBody()) {
            videos.stream(playback, out);
        }
    }

    // ---- Helpers ------------------------------------------------------------------------

    private void sendHealth(HttpExchange ex) throws IOException {
        try {
            db.read(c -> c.createStatement().execute("SELECT 1"));
            sendJson(ex, 200, new Models.Health("UP", "UP"));
        } catch (SQLException e) {
            sendJson(ex, 503, new Models.Health("DEGRADED", "DOWN"));
        }
    }

    private static void requireMethod(String actual, String expected) {
        if (!actual.equals(expected)) {
            throw new Failure(405, "METHOD_NOT_ALLOWED", "use " + expected + " for this path");
        }
    }

    private static UUID parseId(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new Failure(400, "INVALID_ID", "'" + raw + "' is not a valid id");
        }
    }

    private static int parseIndex(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new Failure(400, "INVALID_CHUNK_INDEX", "chunk index must be a whole number");
        }
    }

    /** Reads at most limit bytes. One byte more means the body is too big. */
    private static byte[] readBody(HttpExchange ex, int limit, String tooLargeCode) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] body = in.readNBytes(limit + 1);
            if (body.length > limit) {
                throw new Failure(413, tooLargeCode, "request body is larger than " + limit + " bytes");
            }
            return body;
        }
    }

    private <T> T readJson(HttpExchange ex, Class<T> type) throws IOException {
        byte[] body = readBody(ex, MAX_JSON_BYTES, "BODY_TOO_LARGE");
        try {
            return json.readValue(body, type);
        } catch (JsonProcessingException e) {
            throw new Failure(400, "INVALID_JSON", "request body must be a JSON object with the documented fields");
        }
    }

    private void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = json.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void sendError(HttpExchange ex, int status, String code, String message, Map<String, Object> details)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message);
        body.putAll(details);
        sendJson(ex, status, body);
    }

    /** SQLState class 08 means "could not talk to the database", which is worth a retry (503). */
    private static boolean isConnectionProblem(SQLException e) {
        String state = e.getSQLState();
        return state != null && state.startsWith("08");
    }
}

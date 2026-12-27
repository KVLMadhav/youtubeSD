package learning.youtube;

/**
 * Builds the objects, connects them, and starts the HTTP server. No logic of its own.
 * Every setting is an environment variable so compose.yaml can change it without a rebuild.
 */
public final class Main {

    private Main() {}

    public static void main(String[] args) throws Exception {
        Db db = new Db(
                env("DB_URL", "jdbc:postgresql://localhost:5432/youtube"),
                env("DB_USER", "youtube"),
                env("DB_PASSWORD", "learning-only"));

        UploadRepository uploadRepository = new UploadRepository();
        VideoRepository videoRepository = new VideoRepository();

        // 256 KiB chunks keep the demo small enough to follow by hand. Real uploaders use
        // several MiB per chunk so that per-request overhead is small compared with the data.
        int chunkSize = Integer.parseInt(env("CHUNK_SIZE_BYTES", "262144"));
        long maxVideoBytes = Long.parseLong(env("MAX_VIDEO_BYTES", "52428800"));   // 50 MiB
        int ttlMinutes = Integer.parseInt(env("UPLOAD_TTL_MINUTES", "1440"));       // 24 hours

        UploadService uploads = new UploadService(db, uploadRepository, videoRepository,
                chunkSize, maxVideoBytes, ttlMinutes);
        VideoService videos = new VideoService(db, uploadRepository, videoRepository);
        Api api = new Api(uploads, videos, db);

        int port = Integer.parseInt(env("PORT", "8080"));
        api.start(port);
        Runtime.getRuntime().addShutdownHook(new Thread(api::stop));
        System.out.println("YouTube upload service listening on port " + port
                + " (chunk size " + chunkSize + " bytes)");
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}

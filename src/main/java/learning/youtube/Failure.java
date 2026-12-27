package learning.youtube;

import java.util.Map;

/**
 * A request we refuse on purpose. It carries everything the API needs to answer:
 * the HTTP status, a stable machine-readable code, a human message, and optional extra
 * fields (for example the list of missing chunks).
 *
 * Services throw it; only Api.java turns it into JSON. That keeps HTTP details out of
 * the business rules while still letting the rules choose the right status.
 */
final class Failure extends RuntimeException {

    final int status;
    final String code;
    final Map<String, Object> details;

    Failure(int status, String code, String message) {
        this(status, code, message, Map.of());
    }

    Failure(int status, String code, String message, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }
}

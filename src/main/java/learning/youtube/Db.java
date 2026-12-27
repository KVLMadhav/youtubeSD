package learning.youtube;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/**
 * Opens connections and runs a piece of work either on its own or inside one transaction.
 * Repositories never start or end transactions; services decide by calling read(...) or
 * inTransaction(...). That way you can see every transaction boundary in UploadService.
 */
final class Db {

    @FunctionalInterface
    interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private final String url;
    private final Properties properties = new Properties();

    Db(String url, String user, String password) {
        this.url = url;
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        // If PostgreSQL is down we want a quick 503, not a request thread stuck for minutes.
        properties.setProperty("connectTimeout", "3");
        properties.setProperty("socketTimeout", "30");
    }

    // A fresh connection per request is slow under real load. A pool (HikariCP) is the
    // obvious upgrade, but it is left out so the code stays small and the boundaries obvious.
    Connection open() throws SQLException {
        return DriverManager.getConnection(url, properties);
    }

    /** Reads with auto-commit: each statement stands alone. */
    <T> T read(Work<T> work) throws SQLException {
        try (Connection connection = open()) {
            return work.run(connection);
        }
    }

    /**
     * Everything inside commits together or not at all. We keep PostgreSQL's default
     * READ COMMITTED isolation; the races in this project are settled by row locks
     * (FOR SHARE / FOR UPDATE) and by primary/unique keys, not by a stricter level.
     */
    <T> T inTransaction(Work<T> work) throws SQLException {
        try (Connection connection = open()) {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            }
        }
    }
}

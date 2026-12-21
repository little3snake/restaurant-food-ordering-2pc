package lab;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

final class Database {
    @FunctionalInterface
    interface Work<T> {
        T run(Connection db) throws SQLException;
    }

    private Database() {}

    static String schema(String name) {
        if (!name.matches("[a-z][a-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("Invalid PostgreSQL schema");
        }
        return name;
    }

    static Connection connect() throws SQLException {
        return DriverManager.getConnection(
            Main.env("LAB_JDBC_URL", "jdbc:postgresql://127.0.0.1:55432/restaurant_lab"),
            Main.env("LAB_DB_USER", "restaurant_lab"),
            Main.env("LAB_DB_PASSWORD", "restaurant_lab"));
    }

    static <T> T transaction(Work<T> work) throws SQLException {
        try (var db = connect()) {
            db.setAutoCommit(false);
            try {
                T result = work.run(db);
                db.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    db.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        }
    }

    static <T> T initialize(Work<T> work) throws SQLException {
        return transaction(db -> {
            try (var lock = db.createStatement()) {
                lock.execute("SELECT pg_advisory_xact_lock(130056151)");
            }
            return work.run(db);
        });
    }

    static void execute(Connection db, String sql) throws SQLException {
        try (var statement = db.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    static boolean lockLegacyTable(Connection db, String schema) throws SQLException {
        try (var query = db.prepareStatement("SELECT to_regclass(?)")) {
            query.setString(1, schema + ".state");
            try (var result = query.executeQuery()) {
                result.next();
                if (result.getString(1) == null) {
                    return false;
                }
            }
        }
        execute(db, "LOCK TABLE " + schema + ".state IN ACCESS EXCLUSIVE MODE");
        return true;
    }

    static void archiveLegacyTable(Connection db, String schema) throws SQLException {
        execute(db, "CREATE SCHEMA IF NOT EXISTS lab_migration");
        execute(db, "ALTER TABLE " + schema + ".state RENAME CONSTRAINT state_pkey TO "
            + schema + "_state_pkey");
        execute(db, "ALTER TABLE " + schema + ".state RENAME TO " + schema + "_state");
        execute(db, "ALTER TABLE " + schema + "." + schema + "_state SET SCHEMA lab_migration");
    }
}

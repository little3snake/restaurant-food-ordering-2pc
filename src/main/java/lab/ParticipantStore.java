package lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

final class ParticipantStore {
    record State(String decision, Integer resourceId, Long amount, String vote, String reason) {}

    private final String resources;
    private final String transactions;
    private final String identifier;
    private final String units;
    private final String value;
    private final boolean menu;

    ParticipantStore(String schema, String identifier, String units, String value,
                     ObjectNode initial) throws SQLException {
        String namespace = Database.schema(schema);
        menu = value.equals("stock");
        resources = namespace + (menu ? ".dishes" : ".accounts");
        transactions = namespace + (menu ? ".dish_transactions" : ".payment_transactions");
        this.identifier = identifier;
        this.units = units;
        this.value = value;
        Database.initialize(db -> {
            Database.execute(db, "CREATE SCHEMA IF NOT EXISTS " + namespace);
            Database.execute(db, "CREATE TABLE IF NOT EXISTS " + resources
                + " (id integer PRIMARY KEY, " + value + " bigint NOT NULL CHECK (" + value + " >= 0)"
                + (menu ? ", name text NOT NULL, price integer NOT NULL CHECK (price > 0)" : "") + ")");
            Database.execute(db, """
                CREATE TABLE IF NOT EXISTS %s (
                    transaction_id text PRIMARY KEY,
                    %s integer,
                    %s bigint CHECK (%s > 0),
                    vote text CHECK (vote IN ('YES', 'NO')),
                    reason text,
                    decision text CHECK (decision IN ('COMMIT', 'ABORT'))
                )
                """.formatted(transactions, identifier, units, units));
            Database.execute(db, "CREATE INDEX IF NOT EXISTS open_reservations ON "
                + transactions + " (" + identifier + ") WHERE vote = 'YES' AND decision IS NULL");
            if (Database.lockLegacyTable(db, namespace)) {
                migrate(db, namespace);
            }
            seed(db, initial);
            return null;
        });
    }

    private void migrate(Connection db, String schema) throws SQLException {
        Database.execute(db, "INSERT INTO " + resources + " (id, " + value
            + (menu ? ", name, price" : "") + ") SELECT (r.key)::int, (r.value->>'" + value
            + "')::bigint" + (menu ? ", r.value->>'name', (r.value->>'price')::int" : "")
            + " FROM " + schema + ".state CROSS JOIN LATERAL jsonb_each(body->'records') AS r");
        Database.execute(db, """
            INSERT INTO %s (transaction_id, %s, %s, vote, reason, decision)
            SELECT t.key, (t.value->>'key')::int, (t.value->>'amount')::bigint,
                   t.value->>'vote', t.value->>'reason', t.value->>'decision'
            FROM %s.state CROSS JOIN LATERAL jsonb_each(body->'transactions') AS t
            """.formatted(transactions, identifier, units, schema));
        Database.archiveLegacyTable(db, schema);
    }

    private void seed(Connection db, ObjectNode initial) throws SQLException {
        String columns = menu ? "id, stock, name, price" : "id, balance";
        String parameters = menu ? "?, ?, ?, ?" : "?, ?";
        try (var insert = db.prepareStatement("INSERT INTO " + resources + " (" + columns
                + ") VALUES (" + parameters + ") ON CONFLICT (id) DO NOTHING")) {
            for (JsonNode record : initial) {
                insert.setInt(1, record.path("id").asInt());
                insert.setLong(2, record.path(value).asLong());
                if (menu) {
                    insert.setString(3, record.path("name").asText());
                    insert.setInt(4, record.path("price").asInt());
                }
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    ObjectNode snapshot(int id) throws SQLException {
        try (var db = Database.connect()) {
            String sql = """
                SELECT r.*, COALESCE((
                    SELECT sum(t.%s) FROM %s t
                    WHERE t.%s = r.id AND t.vote = 'YES' AND t.decision IS NULL
                ), 0) AS reserved
                FROM %s r WHERE r.id = ?
                """.formatted(units, transactions, identifier, resources);
            try (var query = db.prepareStatement(sql)) {
                query.setInt(1, id);
                try (var row = query.executeQuery()) {
                    if (!row.next()) {
                        return null;
                    }
                    long total = row.getLong(value);
                    long reserved = row.getLong("reserved");
                    var result = Http.object().put("id", id).put(value, total)
                        .put("reserved", reserved).put("available", total - reserved);
                    if (menu) {
                        result.put("name", row.getString("name")).put("price", row.getInt("price"));
                    }
                    return result;
                }
            }
        }
    }

    State lockTransaction(Connection db, String tx, boolean create) throws SQLException {
        if (create) {
            try (var insert = db.prepareStatement("INSERT INTO " + transactions
                    + " (transaction_id) VALUES (?) ON CONFLICT DO NOTHING")) {
                insert.setString(1, tx);
                insert.executeUpdate();
            }
        }
        try (var query = db.prepareStatement("SELECT * FROM " + transactions
                + " WHERE transaction_id = ? FOR UPDATE")) {
            query.setString(1, tx);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) {
                    return null;
                }
                return new State(row.getString("decision"), row.getObject(identifier, Integer.class),
                    row.getObject(units, Long.class), row.getString("vote"), row.getString("reason"));
            }
        }
    }

    Long availableForUpdate(Connection db, int id) throws SQLException {
        long total;
        try (var query = db.prepareStatement("SELECT " + value + " FROM " + resources
                + " WHERE id = ? FOR UPDATE")) {
            query.setInt(1, id);
            try (var row = query.executeQuery()) {
                if (!row.next()) {
                    return null;
                }
                total = row.getLong(1);
            }
        }
        // A new statement sees reservations committed while waiting for the resource lock.
        try (var query = db.prepareStatement("SELECT COALESCE(sum(" + units + "), 0) FROM "
                + transactions + " WHERE " + identifier + " = ? AND vote = 'YES' AND decision IS NULL")) {
            query.setInt(1, id);
            try (var row = query.executeQuery()) {
                row.next();
                return total - row.getLong(1);
            }
        }
    }

    void saveVote(Connection db, String tx, int resourceId, long amount, String vote,
                  String reason) throws SQLException {
        try (var update = db.prepareStatement("UPDATE " + transactions + " SET " + identifier
                + " = ?, " + units + " = ?, vote = ?, reason = ? WHERE transaction_id = ?")) {
            update.setInt(1, resourceId);
            update.setLong(2, amount);
            update.setString(3, vote);
            update.setString(4, reason);
            update.setString(5, tx);
            update.executeUpdate();
        }
    }

    void debit(Connection db, int id, long amount) throws SQLException {
        try (PreparedStatement update = db.prepareStatement("UPDATE " + resources + " SET " + value
                + " = " + value + " - ? WHERE id = ?")) {
            update.setLong(1, amount);
            update.setInt(2, id);
            if (update.executeUpdate() != 1) {
                throw new SQLException("Reserved resource is missing");
            }
        }
    }

    void saveDecision(Connection db, String tx, String decision) throws SQLException {
        try (var update = db.prepareStatement("UPDATE " + transactions
                + " SET decision = ?, vote = COALESCE(vote, 'NO') WHERE transaction_id = ?")) {
            update.setString(1, decision);
            update.setString(2, tx);
            update.executeUpdate();
        }
    }
}

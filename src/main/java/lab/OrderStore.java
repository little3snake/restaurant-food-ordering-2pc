package lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

final class OrderStore {
    private static final List<String> PARTICIPANTS = List.of("restaurant", "payment");
    private final String orders;
    private final String deliveries;

    OrderStore(String schema) throws SQLException {
        String namespace = Database.schema(schema);
        orders = namespace + ".orders";
        deliveries = namespace + ".participant_deliveries";
        Database.initialize(db -> {
            Database.execute(db, "CREATE SCHEMA IF NOT EXISTS " + namespace);
            Database.execute(db, """
                CREATE TABLE IF NOT EXISTS %s (
                    transaction_id text PRIMARY KEY,
                    dish_id integer NOT NULL CHECK (dish_id > 0),
                    quantity integer NOT NULL CHECK (quantity > 0),
                    user_id integer NOT NULL CHECK (user_id > 0),
                    amount bigint NOT NULL CHECK (amount > 0),
                    status text NOT NULL CHECK (status IN ('PREPARING', 'DECISION_PENDING', 'COMMITTED', 'ABORTED')),
                    decision text CHECK (decision IN ('COMMIT', 'ABORT')),
                    CHECK ((status = 'PREPARING') = (decision IS NULL))
                )
                """.formatted(orders));
            Database.execute(db, """
                CREATE TABLE IF NOT EXISTS %s (
                    transaction_id text REFERENCES %s(transaction_id),
                    participant text CHECK (participant IN ('restaurant', 'payment')),
                    prepare_vote text CHECK (prepare_vote IN ('YES', 'NO')),
                    prepare_reason text,
                    prepare_error text,
                    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
                    acknowledged boolean NOT NULL DEFAULT false,
                    PRIMARY KEY (transaction_id, participant)
                )
                """.formatted(deliveries, orders));
            Database.execute(db, "CREATE INDEX IF NOT EXISTS pending_decisions ON "
                + orders + " (transaction_id) WHERE status = 'DECISION_PENDING'");
            if (Database.lockLegacyTable(db, namespace)) {
                migrate(db, namespace);
            }
            return null;
        });
    }

    private void migrate(Connection db, String schema) throws SQLException {
        Database.execute(db, """
            INSERT INTO %s (transaction_id, dish_id, quantity, user_id, amount, status, decision)
            SELECT o.key, (o.value->>'dish_id')::int, (o.value->>'quantity')::int,
                   (o.value->>'user_id')::int, (o.value->>'amount')::bigint,
                   o.value->>'status', o.value->>'decision'
            FROM %s.state CROSS JOIN LATERAL jsonb_each(body) AS o
            """.formatted(orders, schema));
        Database.execute(db, """
            INSERT INTO %s (transaction_id, participant, prepare_vote, prepare_reason,
                            prepare_error, attempts, acknowledged)
            SELECT o.key, p.name, o.value->'prepare'->p.name->>'vote',
                   o.value->'prepare'->p.name->>'reason', o.value->'prepare'->p.name->>'error',
                   COALESCE((o.value->'attempts'->>p.name)::int, 0),
                   COALESCE(o.value->'acknowledgements' ? p.name, false)
            FROM %s.state CROSS JOIN LATERAL jsonb_each(body) AS o
                 CROSS JOIN (VALUES ('restaurant'), ('payment')) AS p(name)
            """.formatted(deliveries, schema));
        Database.archiveLegacyTable(db, schema);
    }

    void abortInterruptedPrepares() throws SQLException {
        try (var db = Database.connect()) {
            Database.execute(db, "UPDATE " + orders
                + " SET status = 'DECISION_PENDING', decision = 'ABORT' WHERE status = 'PREPARING'");
        }
    }

    void create(String tx, int dish, int quantity, int user, long amount) throws SQLException {
        Database.transaction(db -> {
            try (var insert = db.prepareStatement("INSERT INTO " + orders
                    + " (transaction_id, dish_id, quantity, user_id, amount, status)"
                    + " VALUES (?, ?, ?, ?, ?, 'PREPARING')")) {
                insert.setString(1, tx);
                insert.setInt(2, dish);
                insert.setInt(3, quantity);
                insert.setInt(4, user);
                insert.setLong(5, amount);
                insert.executeUpdate();
            }
            try (var insert = db.prepareStatement("INSERT INTO " + deliveries
                    + " (transaction_id, participant) VALUES (?, ?)")) {
                insert.setString(1, tx);
                for (String name : PARTICIPANTS) {
                    insert.setString(2, name);
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            return null;
        });
    }

    ObjectNode decide(String tx, String decision, ObjectNode votes) throws SQLException {
        return Database.transaction(db -> {
            try (var update = db.prepareStatement("UPDATE " + orders
                    + " SET decision = ?, status = 'DECISION_PENDING'"
                    + " WHERE transaction_id = ? AND status = 'PREPARING'")) {
                update.setString(1, decision);
                update.setString(2, tx);
                if (update.executeUpdate() != 1) {
                    throw new SQLException("Order is no longer preparing: " + tx);
                }
            }
            try (var update = db.prepareStatement("UPDATE " + deliveries
                    + " SET prepare_vote = ?, prepare_reason = ?, prepare_error = ?"
                    + " WHERE transaction_id = ? AND participant = ?")) {
                for (String participant : PARTICIPANTS) {
                    JsonNode vote = votes.path(participant);
                    update.setString(1, vote.path("vote").asText(null));
                    update.setString(2, vote.path("reason").asText(null));
                    update.setString(3, vote.path("error").asText(null));
                    update.setString(4, tx);
                    update.setString(5, participant);
                    update.addBatch();
                }
                update.executeBatch();
            }
            return read(db, "WHERE o.transaction_id = ?", tx).get(0);
        });
    }

    ObjectNode find(String tx) throws SQLException {
        try (var db = Database.connect()) {
            var found = read(db, "WHERE o.transaction_id = ?", tx);
            return found.isEmpty() ? null : found.get(0);
        }
    }

    List<ObjectNode> pending() throws SQLException {
        try (var db = Database.connect()) {
            return read(db, "WHERE o.status = 'DECISION_PENDING'", null);
        }
    }

    int recordAttempt(String tx, String participant) throws SQLException {
        try (var db = Database.connect();
             var update = db.prepareStatement("UPDATE " + deliveries + " SET attempts = attempts + 1"
                 + " WHERE transaction_id = ? AND participant = ? RETURNING attempts")) {
            update.setString(1, tx);
            update.setString(2, participant);
            try (var row = update.executeQuery()) {
                if (!row.next()) {
                    throw new SQLException("Delivery row is missing: " + tx + " " + participant);
                }
                return row.getInt(1);
            }
        }
    }

    String acknowledge(String tx, String participant) throws SQLException {
        return Database.transaction(db -> {
            try (var update = db.prepareStatement("UPDATE " + deliveries
                    + " SET acknowledged = true WHERE transaction_id = ? AND participant = ?")) {
                update.setString(1, tx);
                update.setString(2, participant);
                update.executeUpdate();
            }
            try (var update = db.prepareStatement("""
                    UPDATE %s o
                    SET status = CASE decision WHEN 'COMMIT' THEN 'COMMITTED' ELSE 'ABORTED' END
                    WHERE o.transaction_id = ? AND o.status = 'DECISION_PENDING'
                      AND NOT EXISTS (SELECT FROM %s d
                                      WHERE d.transaction_id = o.transaction_id AND NOT d.acknowledged)
                    RETURNING status
                    """.formatted(orders, deliveries))) {
                update.setString(1, tx);
                try (var row = update.executeQuery()) {
                    return row.next() ? row.getString(1) : null;
                }
            }
        });
    }

    private List<ObjectNode> read(Connection db, String filter, String tx) throws SQLException {
        String sql = """
            SELECT o.*, d.participant, d.prepare_vote, d.prepare_reason, d.prepare_error,
                   d.attempts, d.acknowledged
            FROM %s o JOIN %s d USING (transaction_id)
            %s ORDER BY o.transaction_id, d.participant
            """.formatted(orders, deliveries, filter);
        var result = new LinkedHashMap<String, ObjectNode>();
        try (var query = db.prepareStatement(sql)) {
            if (tx != null) {
                query.setString(1, tx);
            }
            try (var row = query.executeQuery()) {
                while (row.next()) {
                    String id = row.getString("transaction_id");
                    ObjectNode order = result.get(id);
                    if (order == null) {
                        order = orderJson(id, row);
                        result.put(id, order);
                    }
                    addParticipant(order, row);
                }
            }
        }
        return new ArrayList<>(result.values());
    }

    private static ObjectNode orderJson(String tx, ResultSet row) throws SQLException {
        var order = Http.object().put("transaction_id", tx).put("dish_id", row.getInt("dish_id"))
            .put("quantity", row.getInt("quantity")).put("user_id", row.getInt("user_id"))
            .put("amount", row.getLong("amount")).put("status", row.getString("status"));
        String decision = row.getString("decision");
        if (decision != null) {
            order.put("decision", decision);
        }
        order.putObject("prepare");
        order.putObject("acknowledgements");
        order.putObject("attempts");
        return order;
    }

    private static void addParticipant(ObjectNode order, ResultSet row) throws SQLException {
        String name = row.getString("participant");
        String tx = order.path("transaction_id").asText();
        int attempts = row.getInt("attempts");
        if (attempts > 0) {
            ((ObjectNode) order.path("attempts")).put(name, attempts);
        }
        if (row.getBoolean("acknowledged")) {
            ((ObjectNode) order.path("acknowledgements")).putObject(name)
                .put("transaction_id", tx).put("decision", order.path("decision").asText());
        }
        var prepare = (ObjectNode) order.path("prepare");
        String error = row.getString("prepare_error");
        String vote = row.getString("prepare_vote");
        if (error != null) {
            prepare.putObject(name).put("error", error);
        } else if (vote != null) {
            prepare.putObject(name).put("transaction_id", tx)
                .put("vote", vote).put("reason", row.getString("prepare_reason"));
        }
    }
}

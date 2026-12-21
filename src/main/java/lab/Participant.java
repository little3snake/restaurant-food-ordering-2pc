package lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.concurrent.atomic.AtomicReference;

abstract class Participant {
    private final String service;
    private final String resource;
    private final String identifier;
    private final String units;
    private final String value;
    private final ParticipantStore store;
    private final AtomicReference<String> failFirstAck;

    Participant(String service, String schema, String resource, String identifier, String units,
                String value, ObjectNode records, String failFirstAck) throws Exception {
        this.service = service;
        this.resource = resource;
        this.identifier = identifier;
        this.units = units;
        this.value = value;
        this.failFirstAck = new AtomicReference<>(failFirstAck);
        store = new ParticipantStore(schema, identifier, units, value, records);
    }

    Http.Reply handle(String method, String path, JsonNode data) throws Exception {
        if (method.equals("GET")) {
            if (path.equals("/health")) {
                return new Http.Reply(200, Http.object().put("service", service).put("status", "ok"));
            }
            if (path.matches("/" + resource + "/[0-9]+")) {
                try {
                    int id = Integer.parseInt(path.substring(resource.length() + 2));
                    var snapshot = store.snapshot(id);
                    return snapshot == null ? Http.error(404, "Resource not found") : new Http.Reply(200, snapshot);
                } catch (NumberFormatException outOfRange) {
                    return Http.error(404, "Resource not found");
                }
            }
        }
        if (method.equals("POST") && (path.equals("/prepare") || path.equals("/commit") || path.equals("/abort"))) {
            var id = data.path("transaction_id");
            if (!id.isTextual() || id.asText().isBlank()) {
                return Http.error(400, "Expected transaction_id");
            }
            return switch (path) {
                case "/prepare" -> prepare(id.asText(), data);
                case "/commit" -> decide(id.asText(), "COMMIT");
                default -> decide(id.asText(), "ABORT");
            };
        }
        return Http.error(404, "Route not found");
    }

    private Http.Reply prepare(String tx, JsonNode data) throws Exception {
        var resourceId = data.path(identifier);
        var requested = data.path(units);
        if (!Http.positiveInt(resourceId) || !requested.isIntegralNumber()
                || !requested.canConvertToLong() || requested.longValue() < 1) {
            return Http.error(400, "Expected positive integer resource values");
        }
        int key = resourceId.intValue();
        long amount = requested.longValue();
        Http.Reply reply = Database.transaction(db -> {
            var previous = store.lockTransaction(db, tx, true);
            if (previous.decision() != null) {
                return Http.error(409, "Transaction already decided or payload conflicts");
            }
            if (previous.vote() != null) {
                if (previous.resourceId() != key || previous.amount() != amount) {
                    return Http.error(409, "Transaction already decided or payload conflicts");
                }
                return vote(tx, previous.vote(), previous.reason());
            }
            Long available = store.availableForUpdate(db, key);
            String rejection = available == null ? "resource not found"
                : amount > available ? "insufficient " + value : null;
            String vote = rejection == null ? "YES" : "NO";
            String reason = rejection == null ? "reserved" : rejection;
            store.saveVote(db, tx, key, amount, vote, reason);
            return vote(tx, vote, reason);
        });
        if (reply.code() == 200) {
            System.out.printf("[%s] %s PREPARE %s (%s)%n", service, tx,
                reply.body().path("vote").asText(), reply.body().path("reason").asText());
        }
        return reply;
    }

    private static Http.Reply vote(String tx, String vote, String reason) {
        return new Http.Reply(200, Http.object().put("transaction_id", tx)
            .put("vote", vote).put("reason", reason));
    }

    private Http.Reply decide(String tx, String decision) throws Exception {
        record Application(Http.Reply acknowledgement, boolean applied) {}
        boolean commit = decision.equals("COMMIT");
        Application result = Database.transaction(db -> {
            var record = store.lockTransaction(db, tx, !commit);
            var ack = new Http.Reply(200, Http.object().put("transaction_id", tx).put("decision", decision));
            if (record != null && record.decision() != null) {
                return new Application(decision.equals(record.decision())
                    ? ack : Http.error(409, "Conflicting decision"), false);
            }
            if (commit) {
                if (record == null || !"YES".equals(record.vote())) {
                    return new Application(Http.error(409, "No reservation to commit"), false);
                }
                store.debit(db, record.resourceId(), record.amount());
            }
            store.saveDecision(db, tx, decision);
            return new Application(ack, true);
        });

        if (result.acknowledgement().code() == 200) {
            System.out.printf("[%s] %s %s %s%n", service, tx, decision,
                result.applied() ? "applied" : "duplicate ACK");
        }
        if (result.applied() && failFirstAck.getAndUpdate(
                pending -> pending.equals(decision) ? "" : pending).equals(decision)) {
            System.out.printf("[%s] %s %s ACK failure injected after persistence%n", service, tx, decision);
            return Http.error(503, "Injected ACK failure");
        }
        return result.acknowledgement();
    }
}

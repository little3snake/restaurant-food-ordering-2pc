package lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class OrderService implements AutoCloseable {
    private record Peer(String name, String url) {}

    private final OrderStore store;
    private final List<Peer> peers;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();

    OrderService(String schema, String restaurant, String payment) throws Exception {
        peers = List.of(new Peer("restaurant", restaurant), new Peer("payment", payment));
        store = new OrderStore(schema);
        store.abortInterruptedPrepares();
        worker.scheduleWithFixedDelay(this::deliverPending, 0, 1, TimeUnit.SECONDS);
    }

    public static void main(String[] args) throws Exception {
        var order = new OrderService("orders",
            Main.env("RESTAURANT_URL", "http://127.0.0.1:5001"),
            Main.env("PAYMENT_URL", "http://127.0.0.1:5004"));
        try {
            var server = new Http(5003, "order", order::handle);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                server.close();
                order.close();
            }));
        } catch (Exception failure) {
            order.close();
            throw failure;
        }
    }

    Http.Reply handle(String method, String path, JsonNode data) throws Exception {
        if (method.equals("GET") && path.equals("/health")) {
            return new Http.Reply(200, Http.object().put("service", "order").put("status", "ok"));
        }
        if (method.equals("GET") && path.startsWith("/orders/")) {
            var order = store.find(path.substring("/orders/".length()));
            return order == null ? Http.error(404, "Order not found") : new Http.Reply(200, order);
        }
        if (method.equals("POST") && path.equals("/orders")) {
            return create(data);
        }
        return Http.error(404, "Route not found");
    }

    private Http.Reply create(JsonNode data) throws Exception {
        if (!Http.positiveInt(data.path("dish_id")) || !Http.positiveInt(data.path("quantity"))
                || !Http.positiveInt(data.path("user_id"))) {
            return Http.error(400, "Expected positive integer dish_id, quantity and user_id");
        }
        int dish = data.path("dish_id").intValue();
        int quantity = data.path("quantity").intValue();
        int user = data.path("user_id").intValue();

        Peer restaurant = peers.get(0);
        Peer payment = peers.get(1);
        int price;
        try {
            var menu = Http.call(restaurant.url() + "/dishes/" + dish, null);
            if (menu.code() == 404) {
                return Http.error(404, "Dish not found");
            }
            if (menu.code() != 200 || !Http.positiveInt(menu.body().path("price"))) {
                return Http.error(503, "Restaurant menu unavailable");
            }
            price = menu.body().path("price").intValue();
        } catch (IOException failure) {
            return Http.error(503, "Restaurant menu unavailable");
        }

        String tx = UUID.randomUUID().toString();
        long amount = (long) price * quantity;
        store.create(tx, dish, quantity, user, amount);

        var votes = Http.object();
        votes.set(restaurant.name(), send(restaurant, "prepare", tx,
            Http.object().put("dish_id", dish).put("quantity", quantity), "vote", Set.of("YES", "NO")));
        votes.set(payment.name(), send(payment, "prepare", tx,
            Http.object().put("user_id", user).put("amount", amount), "vote", Set.of("YES", "NO")));

        String decision = "COMMIT";
        for (var vote : votes) {
            if (!"YES".equals(vote.path("vote").asText())) {
                decision = "ABORT";
                break;
            }
        }
        var decided = store.decide(tx, decision, votes);
        System.out.printf("[order] %s decided %s%n", tx, decision);
        return new Http.Reply(202, decided, "/orders/" + tx);
    }

    private void deliverPending() {
        try {
            for (var order : store.pending()) {
                deliver(order);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            System.err.printf("[order] decision delivery pass failed: %s%n", failure);
        }
    }

    private void deliver(JsonNode order) throws Exception {
        String tx = order.path("transaction_id").asText();
        String decision = order.path("decision").asText();
        for (Peer peer : peers) {
            if (order.path("acknowledgements").has(peer.name())) {
                continue;
            }
            int attempt = store.recordAttempt(tx, peer.name());
            System.out.printf("[order] %s %s %s attempt=%d%n", tx, decision, peer.name(), attempt);
            var reply = send(peer, decision.toLowerCase(java.util.Locale.ROOT), tx,
                Http.object(), "decision", Set.of(decision));
            if (!reply.has("error")) {
                String status = store.acknowledge(tx, peer.name());
                if (status != null) {
                    System.out.printf("[order] %s %s%n", tx, status);
                }
            }
        }
    }

    private JsonNode send(Peer peer, String phase, String tx, ObjectNode payload, String field,
                          Set<String> expected) throws InterruptedException {
        try {
            var reply = Http.call(peer.url() + "/" + phase, payload.put("transaction_id", tx));
            if (reply.code() != 200 || !tx.equals(reply.body().path("transaction_id").asText())
                    || !expected.contains(reply.body().path(field).asText())) {
                throw new IOException("HTTP " + reply.code() + ": " + reply.body());
            }
            return reply.body();
        } catch (IOException failure) {
            System.out.printf("[order] %s %s %s failed: %s%n", tx, phase, peer.name(), failure.getMessage());
            return Http.object().put("error", failure.toString());
        }
    }

    @Override
    public void close() {
        worker.shutdownNow();
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }
}

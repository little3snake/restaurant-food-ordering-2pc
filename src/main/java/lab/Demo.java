package lab;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

final class Demo {
    private Demo() {}

    static void run() throws Exception {
        String prefix = "demo_" + UUID.randomUUID().toString().replace("-", "") + "_";
        String orderSchema = prefix + "orders";
        String restaurantSchema = prefix + "restaurant";
        String paymentSchema = prefix + "payment";
        try {
            scenarios(orderSchema, restaurantSchema, paymentSchema);
        } finally {
            try (var db = Database.connect(); var statement = db.createStatement()) {
                for (String schema : new String[] {orderSchema, restaurantSchema, paymentSchema}) {
                    statement.executeUpdate("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                }
            }
        }
        System.out.println("All scenarios passed.");
    }

    private static void scenarios(String orderSchema, String restaurantSchema, String paymentSchema)
            throws Exception {
        var restaurant = new RestaurantService(restaurantSchema, "ABORT");
        var payment = new PaymentService(paymentSchema, "COMMIT");
        var paymentOfflineForCommit = new AtomicBoolean();
        var paymentCommitDelay = new AtomicLong();
        String pendingLocation;
        try (var restaurantHttp = new Http(0, "restaurant", restaurant::handle);
             var paymentHttp = new Http(0, "payment", (method, path, data) -> {
                 if (paymentOfflineForCommit.get() && path.equals("/commit")) {
                     return Http.error(503, "Payment COMMIT temporarily unavailable");
                 }
                 if (path.equals("/commit")) {
                     long delay = paymentCommitDelay.getAndSet(0);
                     if (delay > 0) {
                         System.out.printf("[payment] COMMIT handler waiting %d ms%n", delay);
                         Thread.sleep(delay);
                     }
                 }
                 return payment.handle(method, path, data);
             })) {
            String restaurantUrl = restaurantHttp.url();
            String paymentUrl = paymentHttp.url();
            try (var order = new OrderService(orderSchema, restaurantUrl, paymentUrl);
                 var orderHttp = new Http(0, "order", order::handle)) {
                String orderUrl = orderHttp.url();
                requireResources(restaurantUrl, paymentUrl, 10, 10000, 0);
                var success = await(orderUrl, submit(orderUrl, 2, 1), "COMMITTED");
                verify(success, "COMMIT", "YES", "YES", 1, 2);
                requireResources(restaurantUrl, paymentUrl, 8, 7600, 0);
                System.out.println("PASS T01 successful order: stock=8, balance=7600");
                System.out.println("PASS T04 duplicate COMMIT: Payment attempts=2, one charge");

                var stock = await(orderUrl, submit(orderUrl, 9, 3), "ABORTED");
                verify(stock, "ABORT", "NO", "YES", 2, 1);
                requireResources(restaurantUrl, paymentUrl, 8, 7600, 0);
                System.out.println("PASS T02 out of stock: ABORT retry released payment reservation");

                var funds = await(orderUrl, submit(orderUrl, 1, 2), "ABORTED");
                verify(funds, "ABORT", "YES", "NO", 1, 1);
                requireResources(restaurantUrl, paymentUrl, 8, 7600, 0);
                System.out.println("PASS T03 insufficient funds: ABORT released restaurant reservation");

                paymentOfflineForCommit.set(true);
                pendingLocation = submit(orderUrl, 1, 1);
                var pending = await(orderUrl, pendingLocation, "DECISION_PENDING_WITH_ATTEMPT");
                require(pending.path("decision").asText().equals("COMMIT"), pending.toString());
                requireResources(restaurantUrl, paymentUrl, 7, 7600, 1200);
                System.out.println("PASS T06 Payment failure: COMMIT pending, stock=7, balance=7600, reserved=1200");
            }
            paymentOfflineForCommit.set(false);
            try (var restarted = new OrderService(orderSchema, restaurantUrl, paymentUrl);
                 var orderHttp = new Http(0, "order", restarted::handle)) {
                var recovered = await(orderHttp.url(), pendingLocation, "COMMITTED");
                require(recovered.path("attempts").path("restaurant").asInt() == 1, recovered.toString());
                require(recovered.path("attempts").path("payment").asInt() >= 2, recovered.toString());
                requireResources(restaurantUrl, paymentUrl, 7, 6400, 0);
                String tx = recovered.path("transaction_id").asText();
                var reopenedPayment = new PaymentService(paymentSchema, "");
                try (var reopenedHttp = new Http(0, "payment", reopenedPayment::handle)) {
                    var replay = Http.call(reopenedHttp.url() + "/commit", Http.object().put("transaction_id", tx));
                    require(replay.code() == 200, replay.body().toString());
                    requireResources(restaurantUrl, reopenedHttp.url(), 7, 6400, 0);
                }
                System.out.println("PASS T07 recovery: Order restarted, stock=7, balance=6400, duplicate ACK after reopening Payment");

                String base = orderHttp.url();
                var normal = await(base, submit(base, 2, 1, 1), "COMMITTED");
                verify(normal, "COMMIT", "YES", "YES", 1, 1);
                requireState(restaurantUrl + "/dishes/2", "stock", 5, 0);
                requireResources(restaurantUrl, paymentUrl, 7, 4800, 0);
                System.out.println("PASS T05 second normal order: risotto stock=5, balance=4800, one attempt each");

                paymentCommitDelay.set(800);
                long started = System.nanoTime();
                var delayed = await(base, submit(base, 1, 1), "COMMITTED");
                long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                verify(delayed, "COMMIT", "YES", "YES", 1, 1);
                require(elapsedMs >= 800 && paymentCommitDelay.get() == 0, "Delay was not observed");
                requireResources(restaurantUrl, paymentUrl, 6, 3600, 0);
                System.out.printf("PASS T08 delayed COMMIT: %d ms end to end, one attempt each, stock=6, balance=3600%n",
                    elapsedMs);

                var normalPizza = await(base, submit(base, 1, 1), "COMMITTED");
                verify(normalPizza, "COMMIT", "YES", "YES", 1, 1);
                requireResources(restaurantUrl, paymentUrl, 5, 2400, 0);
                System.out.println("PASS T09 normal pizza order: stock=5, balance=2400, one attempt each");

                verifyConcurrentOrders(base, restaurantUrl, paymentUrl);
            }
        }
    }

    private static String submit(String base, int quantity, int user) throws Exception {
        return submit(base, 1, quantity, user);
    }

    private static void verifyConcurrentOrders(String base, String restaurant, String payment) throws Exception {
        var clients = Executors.newFixedThreadPool(6);
        var submissions = new ArrayList<Future<String>>();
        try {
            for (int i = 0; i < 6; i++) {
                submissions.add(clients.submit(() -> submit(base, 1, 3)));
            }
            int committed = 0;
            int aborted = 0;
            for (Future<String> submission : submissions) {
                var order = await(base, submission.get(), "TERMINAL");
                if ("COMMITTED".equals(order.path("status").asText())) {
                    committed++;
                } else {
                    require("NO".equals(order.path("prepare").path("restaurant").path("vote").asText()),
                        order.toString());
                    aborted++;
                }
            }
            require(committed == 5 && aborted == 1, "Expected five commits and one stock ABORT");
            requireState(restaurant + "/dishes/1", "stock", 0, 0);
            requireState(payment + "/accounts/3", "balance", 14000, 0);
            System.out.println("PASS T11 six concurrent orders: five COMMIT, one ABORT, stock=0, balance=14000");
        } finally {
            clients.shutdownNow();
        }
    }

    private static String submit(String base, int dish, int quantity, int user) throws Exception {
        var reply = Http.call(base + "/orders", Http.object()
            .put("dish_id", dish).put("quantity", quantity).put("user_id", user));
        require(reply.code() == 202 && reply.location() != null, reply.body().toString());
        return reply.location();
    }

    private static JsonNode await(String base, String location, String target) throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            var reply = Http.call(base + location, null);
            require(reply.code() == 200, reply.body().toString());
            var body = reply.body();
            String status = body.path("status").asText();
            if (status.equals(target)) {
                return body;
            }
            if (target.equals("TERMINAL") && (status.equals("COMMITTED") || status.equals("ABORTED"))) {
                return body;
            }
            if (target.equals("DECISION_PENDING_WITH_ATTEMPT") && status.equals("DECISION_PENDING")
                    && body.path("acknowledgements").has("restaurant")
                    && body.path("attempts").path("payment").asInt() >= 1) {
                return body;
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("Timed out waiting for " + target + " at " + location);
    }

    private static void verify(JsonNode order, String decision, String restaurantVote, String paymentVote,
                               int restaurantAttempts, int paymentAttempts) {
        require(order.path("decision").asText().equals(decision), order.toString());
        require(order.path("prepare").path("restaurant").path("vote").asText().equals(restaurantVote),
            order.toString());
        require(order.path("prepare").path("payment").path("vote").asText().equals(paymentVote),
            order.toString());
        require(order.path("attempts").path("restaurant").asInt() == restaurantAttempts, order.toString());
        require(order.path("attempts").path("payment").asInt() == paymentAttempts, order.toString());
        require(order.path("acknowledgements").size() == 2, order.toString());
    }

    private static void requireResources(String restaurant, String payment, int stock, int balance,
                                         int reservedPayment) throws Exception {
        requireState(restaurant + "/dishes/1", "stock", stock, 0);
        requireState(payment + "/accounts/1", "balance", balance, reservedPayment);
        requireState(payment + "/accounts/2", "balance", 500, 0);
        requireState(payment + "/accounts/3", "balance", 20000, 0);
    }

    private static void requireState(String url, String field, int value, int reserved) throws Exception {
        var response = Http.call(url, null);
        require(response.code() == 200 && response.body().path(field).asInt(-1) == value
            && response.body().path("reserved").asInt(-1) == reserved, response.body().toString());
    }

    private static void require(boolean condition, String diagnostic) {
        if (!condition) {
            throw new IllegalStateException(diagnostic);
        }
    }
}

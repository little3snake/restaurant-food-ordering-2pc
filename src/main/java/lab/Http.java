package lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

final class Http implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2)).build();

    record Reply(int code, JsonNode body, String location) {
        Reply(int code, JsonNode body) {
            this(code, body, null);
        }
    }

    interface Handler {
        Reply handle(String method, String path, JsonNode data) throws Exception;
    }

    private final HttpServer server;
    private final ExecutorService threads = Executors.newFixedThreadPool(8);

    Http(int port, String service, Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.setExecutor(threads);
        server.createContext("/", exchange -> serve(exchange, service, handler));
        server.start();
        System.out.printf("[%s] listening on %s%n", service, url());
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void serve(HttpExchange exchange, String service, Handler handler) throws IOException {
        try (exchange) {
            Reply reply;
            try {
                String method = exchange.getRequestMethod();
                JsonNode payload = method.equals("POST")
                    ? JSON.readTree(exchange.getRequestBody().readNBytes(8193)) : null;
                reply = handler.handle(method, exchange.getRequestURI().getPath(),
                    payload == null ? object() : payload);
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                reply = error(400, "Invalid JSON");
            } catch (Exception failure) {
                System.err.printf("[%s] %s%n", service, failure);
                reply = error(500, "Service error");
            }
            byte[] body = JSON.writeValueAsBytes(reply.body());
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            if (reply.location() != null) {
                exchange.getResponseHeaders().set("Location", reply.location());
            }
            exchange.sendResponseHeaders(reply.code(), body.length);
            exchange.getResponseBody().write(body);
        }
    }

    static Reply call(String url, JsonNode payload) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3));
        if (payload != null) {
            request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()));
        }
        var response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), JSON.readTree(response.body()),
            response.headers().firstValue("Location").orElse(null));
    }

    static ObjectNode object() {
        return JSON.createObjectNode();
    }

    static Reply error(int code, String message) {
        return new Reply(code, object().put("error", message));
    }

    static boolean positiveInt(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0;
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}

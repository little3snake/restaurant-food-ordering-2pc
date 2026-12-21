package lab;

import java.util.Locale;

public final class Main {
    private Main() {}

    static String env(String name, String fallback) {
        return System.getenv().getOrDefault(name, fallback);
    }

    static String firstAckFault() {
        return env("FAIL_FIRST_ACK", "").toUpperCase(Locale.ROOT);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("Usage: java -jar restaurant-2pc-1.0.jar restaurant|payment|order|demo");
            System.exit(2);
        }
        String mode = args[0];
        if (mode.equals("demo")) {
            Demo.run();
            return;
        }

        switch (mode) {
            case "restaurant" -> RestaurantService.main(args);
            case "payment" -> PaymentService.main(args);
            case "order" -> OrderService.main(args);
            default -> {
                System.err.println("Unknown service: " + mode);
                System.exit(2);
            }
        }
    }

}

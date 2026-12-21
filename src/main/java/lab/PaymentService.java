package lab;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** Owns account balances and reservations in minor currency units. */
public final class PaymentService extends Participant {
    PaymentService(String schema, String failFirstAck) throws Exception {
        super("payment", schema, "accounts", "user_id", "amount",
            "balance", initialAccounts(), failFirstAck);
    }

    private static ObjectNode initialAccounts() {
        var accounts = Http.object();
        accounts.putObject("1").put("id", 1).put("balance", 10000);
        accounts.putObject("2").put("id", 2).put("balance", 500);
        accounts.putObject("3").put("id", 3).put("balance", 20000);
        return accounts;
    }

    public static void main(String[] args) throws Exception {
        var payment = new PaymentService("payment", Main.firstAckFault());
        var server = new Http(5004, "payment", payment::handle);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
    }
}

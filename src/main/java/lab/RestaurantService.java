package lab;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** Owns the dish menu, stock counts and stock reservations. */
public final class RestaurantService extends Participant {
    RestaurantService(String schema, String failFirstAck) throws Exception {
        super("restaurant", schema, "dishes", "dish_id", "quantity",
            "stock", initialMenu(), failFirstAck);
    }

    private static ObjectNode initialMenu() {
        var dishes = Http.object();
        dishes.putObject("1").put("id", 1).put("name", "Margherita pizza")
            .put("stock", 10).put("price", 1200);
        dishes.putObject("2").put("id", 2).put("name", "Mushroom risotto")
            .put("stock", 6).put("price", 1600);
        return dishes;
    }

    public static void main(String[] args) throws Exception {
        var restaurant = new RestaurantService("restaurant", Main.firstAckFault());
        var server = new Http(5001, "restaurant", restaurant::handle);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
    }
}

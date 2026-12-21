# Manual defence demo

Run from final_lab in PowerShell:

    powershell -NoProfile -ExecutionPolicy Bypass -File .\open-demo.ps1

This uses the installed PostgreSQL tools and a dedicated database on 127.0.0.1:56151. It opens three Java terminals, a PostgreSQL terminal and this HTTP demo terminal. The first new Payment COMMIT in a fresh Payment process is configured to return one HTTP 503 after applying the debit.

## pgAdmin and Postman

In pgAdmin, open **Servers → Restaurant Food Ordering - Lab 13 → Databases → restaurant_lab → Schemas**. The demo database listens at `127.0.0.1:56151`. Expand **Tables** under each service schema or run one of these queries in the Query Tool:

```sql
SELECT * FROM restaurant.dishes;
SELECT * FROM payment.accounts;
SELECT * FROM orders.orders;
SELECT * FROM orders.participant_deliveries;
```

Use [pgadmin.sql](pgadmin.sql) for the full set of queries, including outstanding reservations.

In Postman, open **Restaurant Food Ordering - 2PC Defence** in the personal workspace, or import [the collection](restaurant-2pc.postman_collection.json) on another computer. Use **Run → Functional → Local**, one iteration, with a 300 ms delay between requests. The collection creates four real orders in the lab database. A full first run on fresh data ends with pizza stock 8, risotto stock 5, and account 1 balance 6000. The first order's recorded Payment attempts are 2 when the injected acknowledgement failure is enabled.

| Scenario | HTTP requests | Expected |
| --- | --- | --- |
| Two pizzas | `POST /orders` with dish 1, quantity 2, account 1. Poll `GET /orders/{id}` | COMMITTED, two stock units consumed and one debit of 2400 |
| Decision replay | `POST /commit` on both participants with the successful order's transaction ID | Both return the original COMMIT acknowledgement. Stock and balance show one application |
| Stock unavailable | `POST /orders` with dish 1, quantity 9, account 3. Poll order | ABORTED, Restaurant NO and Payment YES, reservation released |
| Funds unavailable | `POST /orders` with dish 1, quantity 1, account 2. Poll order | ABORTED, Restaurant YES and Payment NO, reservation released |
| One risotto | `POST /orders` with dish 2, quantity 1, account 1. Poll order | COMMITTED, one stock unit consumed and one debit of 1600 |

The controlled 800 ms delay and coordinator recovery use the Java `demo` command and its fault controls.

## PowerShell alternative

In PostgreSQL, use:

    \dn
    \i show-state.sql

Send a two-pizza order from this PowerShell terminal:

    $body = '{"dish_id":1,"quantity":2,"user_id":1}'
    $order = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:5003/orders -ContentType application/json -Body $body
    $url = "http://127.0.0.1:5003/orders/$($order.transaction_id)"
    Invoke-RestMethod $url | ConvertTo-Json -Depth 8

Run the last command again until the result is COMMITTED. In the PostgreSQL window run \i show-state.sql again. On a fresh database the pizza stock goes from 10 to 8 and the balance for account 1 goes from 10000 to 7600. The Payment log shows the repeated COMMIT for the same transaction ID.

For insufficient stock, repeat the POST with body {"dish_id":1,"quantity":99,"user_id":3}. For insufficient funds, use {"dish_id":1,"quantity":1,"user_id":2}. Each reaches ABORTED. Inspect the prepare votes and compare the SQL state.

To stop the demo, press Ctrl+C in the three Java terminals. To stop its database without deleting data, run from final_lab:

    pg_ctl -D .manual-demo/postgres -m fast stop

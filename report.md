# Final report — Restaurant Food Ordering

**Variant 13 · Subbotina Tatiana · CSS4004-ENG-3**

## Architecture and protocol

```text
Postman → Order :5003
          ├─ HTTP → Restaurant :5001
          └─ HTTP → Payment :5004
```

Three separate JVMs use separate schemas in one PostgreSQL database. Order stores orders and deliveries, Restaurant stores dishes and reservations, and Payment stores accounts and reservations.

1. During **PREPARE**, Restaurant checks stock and Payment checks funds. A YES vote reserves the resource.
2. Order persists **COMMIT** after two YES votes. A NO or failed PREPARE produces **ABORT**. COMMIT consumes the reserves, while ABORT releases them.
3. Order retries delivery until both participants acknowledge. A matching repeated decision returns an ACK. Each participant applies its resource update and records the decision in one SQL transaction.

## API

| Request | Result |
| --- | --- |
| `GET /health` on each port | HTTP 200 and service status |
| `POST :5003/orders`, with `dish_id`, `quantity`, `user_id` | HTTP 202 and a transaction ID. Invalid input returns 400 and an unknown dish returns 404. |
| `GET :5003/orders/{id}` | Status, votes, decision and acknowledgements. An unknown ID returns 404. |
| `GET :5001/dishes/{id}`, `GET :5004/accounts/{id}` | Stock or balance and reservations |
| Participant `POST /prepare` with transaction ID and resource details | HTTP 200 with YES or NO and reason |
| Participant `POST /commit` or `POST /abort` with transaction ID | HTTP 200 and ACK. Conflicting decisions return 409. |

## Results

| Scenario | Expected | Observed |
| --- | --- | --- |
| Two pizzas | One debit of 2400 | COMMITTED, balance 10000 → 7600 |
| Duplicate COMMIT | No second debit | Both ACK, balance remains 7600 |
| One risotto | One debit of 1600 | COMMITTED, balance 7600 → 6000 |
| Insufficient stock or funds | ABORT and release holds | Both ABORTED, no active reservations |
| Delay and recovery | Finish after the delay or resume saved COMMIT | Java tests completed after an 800 ms delay and after restarting Order |
| Concurrent stock reservations | Five of six orders commit for five items | Five COMMIT, one ABORT, stock 0 |

The two debit amounts above follow the order in the updated collection. The earlier Postman run confirmed the same two committed orders and final balance. Full evidence is in [test_report.md](test_report.md) and [relational-experiments.log](relational-experiments.log).

The prototype adapts the Lab 6 coordinator and participant pattern. OpenAI Codex provided substantial assistance with implementation, testing, documentation and slides.

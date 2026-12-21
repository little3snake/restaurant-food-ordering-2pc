# Test report

Run the Java demo from the [README](README.md) against PostgreSQL 17. It allocates isolated schemas and loopback ports for each run. The results below use one sequential run. Integer balances are in minor currency units.

| ID | Setup | Expected | Actual | Evidence in raw log |
| --- | --- | --- | --- | --- |
| T01 | Account 1 orders two pizzas at 1,200 each | YES / YES, COMMIT, stock 8, balance 7,600 | COMMITTED, stock 8, balance 7,600 | `PASS T01`, both PREPARE votes |
| T02 | Account 3 orders nine pizzas with eight available. Restaurant returns one HTTP 503 after applying ABORT | NO / YES, ABORT, release payment reserve, stock 8 and account 3 balance 20,000 | ABORTED, zero reservations and unchanged resources. Restaurant acknowledged attempt 2 | `PASS T02`, Restaurant ABORT duplicate ACK |
| T03 | Account 2 orders one pizza with a balance of 500 | YES / NO, ABORT, release stock reserve | ABORTED, stock 8, account 2 balance 500, zero reservations | `PASS T03`, Payment PREPARE NO |
| T04 | During T01, Payment returns HTTP 503 after applying COMMIT | Order redelivers the same transaction ID. Payment acknowledges the duplicate and charges once | Payment acknowledged attempt 2. Balance 7,600 after exactly one 2,400 charge | `PASS T04`, 503 and COMMIT duplicate ACK |
| T05 | After recovery, account 1 orders one risotto at 1,600 | Ordinary COMMIT on first delivery to both participants. Risotto stock 6 to 5, balance 6,400 to 4,800 | COMMITTED on first delivery to both. Risotto stock 5, balance 4,800 | `PASS T05` |
| T06 | Payment COMMIT endpoint returns HTTP 503 during a new one-pizza order | Stored COMMIT remains pending after Restaurant ACK. Stock 7, balance 7,600, payment reserve 1,200 | DECISION_PENDING with stored COMMIT and Restaurant ACK. Stock, balance and reserve match | `PASS T06`, Payment COMMIT HTTP 503 |
| T07 | Restart Order against the same schema and restore Payment COMMIT | Retry Payment, reach COMMITTED, charge one 1,200 amount, clear reserve | Stock 7, balance 6,400 and reserve 0. Restaurant had one attempt. Payment accepted a later replay after reopening without another charge | `PASS T07`, second Payment attempt and duplicate ACK |
| T08 | Delay one Payment COMMIT by 800 ms, below the HTTP timeout of three seconds | COMMIT succeeds on the first delivery to each participant. End-to-end time at least 800 ms | COMMITTED in 1,918 ms, one attempt per participant, stock 6, balance 3,600 | `PASS T08` |
| T09 | After the delay test, account 1 orders one pizza with fault injection disabled | COMMITTED on first delivery to both participants. Pizza stock 6 to 5, balance 3,600 to 2,400 | COMMITTED on first delivery to both, pizza stock 5 and balance 2,400 | `PASS T09` |
| T10 | Use a fresh database and launch the three service commands from the README. Submit the two-pizza example | All three health checks succeed on ports 5001, 5003 and 5004. Order becomes COMMITTED | Three separate JVMs responded. The order reached COMMITTED with stock 8 and balance 7,600 | `PASS T10` includes the transaction ID |

[Raw Java log](java-experiments.log)

## Postman desktop and pgAdmin

The local Postman Runner executed the 23 collection requests, with polling requests repeated as needed. It reported 51 checks passed and zero failed or errors. The run covered two successful orders, both business rejections and explicit COMMIT replay to Restaurant and Payment. A query in pgAdmin showed two COMMITTED rows and two ABORTED rows. The first COMMIT took two Payment delivery attempts. PostgreSQL showed pizza stock 8, risotto stock 5, account 1 balance 6000, and zero outstanding reservations.

See [manual demo](manual-demo.md) for the workspace and database navigation.

## Relational storage regression

The Java demo ran again after the storage change. It ran against fresh, temporary PostgreSQL schemas so the orders from the Postman run could be migrated separately.

| ID | Setup | Expected | Actual and evidence |
| --- | --- | --- | --- |
| T11 | Six concurrent clients order one pizza each with five in stock and funds for all six | Five commits and one stock abort. No outstanding holds | Five COMMIT, one ABORT, stock 0, account 3 balance 14,000. `PASS T11` |
| T12 | Migrate the database used by Postman. Compare the six new tables with the archived source rows, then replay a migrated COMMIT at both participants | All orders, votes, balances and stock survive. Replay returns the original ACKs | Four existing orders preserved. Repeat delivery left pizza stock at 8 and account 1 balance at 6,000. `PASS T12` |

[Relational storage test log](relational-experiments.log)

T05 and T09 cover two normal cases with fault injection disabled. T04 isolates duplicate handling from T01's business outcome. T06 injects endpoint failure through HTTP and T07 reopens the coordinator and its HTTP server in the test JVM. See the README to launch the services as independent processes for the defence.

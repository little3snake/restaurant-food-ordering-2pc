# Restaurant Food Ordering

Distributed Systems, variant 13. Subbotina Tatiana, CSS4004-ENG-3.

Three Java 17 services use one PostgreSQL database with a schema per service. Order commits only when Restaurant can reserve stock and Payment can reserve funds. Redelivering the same COMMIT acknowledges the original decision without another debit.

| Service | Port | Data |
| --- | --- | --- |
| Order | 5003 | Orders, votes and acknowledgements |
| Restaurant | 5001 | Dishes and stock reservations |
| Payment | 5004 | Accounts and funds reservations |

## Run

From `final_lab` in PowerShell, with JDK 17+, Maven and PostgreSQL tools installed:

```powershell
mvn package
powershell -NoProfile -ExecutionPolicy Bypass -File .\open-demo.ps1 -ServicesOnly
```

In pgAdmin, connect to database `restaurant_lab` at `127.0.0.1:56151`. On a fresh database there are 10 pizzas at 1200, 6 risottos at 1600, and accounts with balances 10000, 500 and 20000. The script keeps existing data between runs.

## Postman demo

Import the [collection](restaurant-2pc.postman_collection.json). Start from fresh demo data and run it once in **Runner → Functional → Local**, with a 300 ms delay. For a manual run, send requests in collection order and repeat each **Poll** until the order is terminal.

| Step | Requests | Account 1 balance |
| --- | --- | ---: |
| Read initial state | **Before - Account 1** | 10000 |
| Order two pizzas | **Create two pizzas → Poll two pizzas** | 7600 |
| Replay the same decision | **Replay COMMIT** on both services → **After replay - Account 1** | 7600 |
| Order one risotto | **Create one risotto → Poll one risotto → Final - Account 1** | 6000 |
| Demonstrate stock and funds rejection | Run both **Create** and **Poll** pairs at the end | 6000 |

Compare the saved responses from one run. Both account-check requests read the current balance if you send them after the run.

[Report and API](report.md) · [Test evidence](test_report.md) · [SQL](pgadmin.sql) · [Defence slides](slides/Restaurant-Defence-Final.pptx)

SELECT id, name, stock, price
FROM restaurant.dishes
ORDER BY id;

SELECT id, balance
FROM payment.accounts
ORDER BY id;

SELECT transaction_id, dish_id, quantity, user_id, amount, status, decision
FROM orders.orders
ORDER BY transaction_id;

SELECT transaction_id, participant, prepare_vote, prepare_reason, attempts, acknowledged
FROM orders.participant_deliveries
ORDER BY transaction_id, participant;

SELECT transaction_id, dish_id, quantity
FROM restaurant.dish_transactions
WHERE vote = 'YES' AND decision IS NULL;

SELECT transaction_id, user_id, amount
FROM payment.payment_transactions
WHERE vote = 'YES' AND decision IS NULL;

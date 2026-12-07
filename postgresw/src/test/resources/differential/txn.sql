--# group txn fast
--# setup-from shop-setup.sql
--@ txn-01 SAME
BEGIN
--@ txn-02 SAME
UPDATE customers SET balance = 0 WHERE id = 1
--@ txn-03 SAME
SELECT balance FROM customers WHERE id = 1
--@ txn-04 SAME
ROLLBACK
--@ txn-05 SAME
SELECT balance FROM customers WHERE id = 1
--@ txn-06 SAME
BEGIN
--@ txn-07 SAME
UPDATE customers SET balance = 1 WHERE id = 1
--@ txn-08 SAME
COMMIT
--@ txn-09 SAME
SELECT balance FROM customers WHERE id = 1
--@ txn-10 SAME
BEGIN
--@ txn-11 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (70, 'p@example.com', 'P', '2024-01-01')
--@ txn-12 SAME
SAVEPOINT s1
--@ txn-13 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (71, 'q@example.com', 'Q', '2024-01-01')
--@ txn-14 SAME
ROLLBACK TO SAVEPOINT s1
--@ txn-15 SAME
SELECT id FROM customers WHERE id >= 70 ORDER BY id
--@ txn-16 SAME
RELEASE SAVEPOINT s1
--@ txn-17 SAME
COMMIT
--@ txn-18 SAME
SELECT id FROM customers WHERE id >= 70 ORDER BY id
--@ txn-19 SAME
BEGIN
--@ txn-20 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (70, 'dup@example.com', 'Dup', '2024-01-01')
--@ txn-21 SAME
SELECT 1
--@ txn-22 SAME
COMMIT
--@ txn-23 SAME
SELECT count(*) FROM customers WHERE id >= 70
--@ txn-24 SAME
BEGIN ISOLATION LEVEL SERIALIZABLE
--@ txn-25 SAME
SHOW transaction_isolation
--@ txn-26 SAME
END
--@ txn-27 SAME
COMMIT
--@ txn-28 SAME
ROLLBACK
--@ txn-29 SAME
BEGIN READ ONLY
--@ txn-30 SAME
UPDATE customers SET balance = 5
--@ txn-31 SAME
ROLLBACK
--@ txn-32 SAME
SET LOCAL statement_timeout = 1000
--@ txn-33 SAME
SET search_path = public
--@ txn-34 SAME
SHOW search_path
--@ txn-35 SAME
RESET search_path

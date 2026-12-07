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
INSERT INTO customers (id, email, name, created_at) VALUES (70, 'p@example.com', 'P', '2024-01-01')
--@ txn-11 SAME
BEGIN
--@ txn-12 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (70, 'dup@example.com', 'Dup', '2024-01-01')
--@ txn-13 SAME
SELECT 1
--@ txn-14 SAME
COMMIT
--@ txn-15 SAME
SELECT count(*) FROM customers WHERE id >= 70
--@ txn-16 SAME
COMMIT
--@ txn-17 SAME
ROLLBACK
--@ txn-18 SAME
BEGIN READ ONLY
--@ txn-19 SAME
UPDATE customers SET balance = 5
--@ txn-20 SAME
ROLLBACK
--@ txn-21 SAME
SET LOCAL statement_timeout = 1000
--@ txn-22 SAME
SET search_path = public
--@ txn-23 KNOWN-DIFFERENT issue:#502 the column type is varchar
SHOW search_path
--@ txn-24 SAME
RESET search_path
--@ txn-25 SAME
BEGIN
--@ txn-26 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (80, 'r@example.com', 'R', '2024-01-01') RETURNING id
--@ txn-27 SAME
END
--@ txn-28 SAME
SELECT count(*) FROM customers WHERE id = 80

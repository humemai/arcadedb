--# group txn-savepoint fast
--# setup-from shop-setup.sql
--@ txn-savepoint-01 SAME
BEGIN
--@ txn-savepoint-02 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (70, 'p@example.com', 'P', '2024-01-01')
--@ txn-savepoint-03 SAME
SAVEPOINT s1
--@ txn-savepoint-04 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (71, 'q@example.com', 'Q', '2024-01-01')
--@ txn-savepoint-05 SAME
ROLLBACK TO SAVEPOINT s1
--@ txn-savepoint-06 SAME
SELECT id FROM customers WHERE id >= 70 ORDER BY id
--@ txn-savepoint-07 SAME
RELEASE SAVEPOINT s1
--@ txn-savepoint-08 SAME
COMMIT
--@ txn-savepoint-09 SAME
SELECT id FROM customers WHERE id >= 70 ORDER BY id

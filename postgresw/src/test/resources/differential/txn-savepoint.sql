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
--@ txn-savepoint-05 REFUSED-EXPECTED issue:#238 ROLLBACK TO SAVEPOINT is refused and the transaction is then aborted
ROLLBACK TO SAVEPOINT s1
--@ txn-savepoint-06 REFUSED-EXPECTED issue:#238 ROLLBACK TO SAVEPOINT is refused and the transaction is then aborted
SELECT id FROM customers WHERE id >= 70 ORDER BY id
--@ txn-savepoint-07 REFUSED-EXPECTED issue:#238 ROLLBACK TO SAVEPOINT is refused and the transaction is then aborted
RELEASE SAVEPOINT s1
--@ txn-savepoint-08 SAME
COMMIT
--@ txn-savepoint-09 KNOWN-DIFFERENT issue:#238 ROLLBACK TO SAVEPOINT is refused and the transaction is then aborted
SELECT id FROM customers WHERE id >= 70 ORDER BY id

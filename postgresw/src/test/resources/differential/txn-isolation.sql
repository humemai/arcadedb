--# group txn-isolation fast
--# setup-from shop-setup.sql
--@ txn-isolation-01 REFUSED-EXPECTED issue:#498 the construct is refused with 0A000
BEGIN ISOLATION LEVEL SERIALIZABLE
--@ txn-isolation-02 REFUSED-EXPECTED issue:#498 the construct is refused with 0A000
SHOW transaction_isolation
--@ txn-isolation-03 SAME
COMMIT
--@ txn-isolation-04 SAME
BEGIN ISOLATION LEVEL READ COMMITTED
--@ txn-isolation-05 KNOWN-DIFFERENT issue:#502 the column type is varchar
SHOW transaction_isolation
--@ txn-isolation-06 SAME
COMMIT
--@ txn-isolation-07 SAME
BEGIN ISOLATION LEVEL REPEATABLE READ
--@ txn-isolation-08 KNOWN-DIFFERENT issue:#502 the column type is varchar
SHOW transaction_isolation
--@ txn-isolation-09 SAME
COMMIT

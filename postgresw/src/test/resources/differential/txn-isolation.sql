--# group txn-isolation fast
--# setup-from shop-setup.sql
--@ txn-isolation-01 SAME
BEGIN ISOLATION LEVEL SERIALIZABLE
--@ txn-isolation-02 SAME
SHOW transaction_isolation
--@ txn-isolation-03 SAME
COMMIT
--@ txn-isolation-04 SAME
BEGIN ISOLATION LEVEL READ COMMITTED
--@ txn-isolation-05 SAME
SHOW transaction_isolation
--@ txn-isolation-06 SAME
COMMIT
--@ txn-isolation-07 SAME
BEGIN ISOLATION LEVEL REPEATABLE READ
--@ txn-isolation-08 SAME
SHOW transaction_isolation
--@ txn-isolation-09 SAME
COMMIT

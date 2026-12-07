--# group errors fast
--# setup-from shop-setup.sql
--@ errors-01 SAME
SELECT * FROM no_such_table
--@ errors-02 SAME
SELECT no_such_column FROM customers
--@ errors-03 SAME
SELECT nofunc(1)
--@ errors-04 SAME
SELEC 1
--@ errors-05 SAME
SELECT 1 +
--@ errors-06 SAME
SELECT id FROM customers WHERE
--@ errors-07 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (1, 'dup@example.com', 'Dup', '2024-01-01')
--@ errors-08 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (50, 'ada@example.com', 'Dup', '2024-01-01')
--@ errors-09 SAME
INSERT INTO customers (id, email, created_at) VALUES (51, 'noname@example.com', '2024-01-01')
--@ errors-10 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (52, NULL, 'Nomail', '2024-01-01')
--@ errors-11 SAME
INSERT INTO orders (id, customer_id, status, placed_at) VALUES (100, 999, 'paid', '2024-01-01')
--@ errors-12 SAME
DELETE FROM customers WHERE id = 1
--@ errors-13 SAME
UPDATE orders SET customer_id = 999 WHERE id = 1
--@ errors-14 SAME
SELECT 'abc'::int
--@ errors-15 SAME
SELECT id FROM customers WHERE id = 'x'
--@ errors-16 SAME
SELECT id FROM customers WHERE name = 5
--@ errors-17 SAME
SELECT count(*) FROM customers GROUP BY nonexistent
--@ errors-18 SAME
SELECT name, count(*) FROM customers
--@ errors-19 SAME
SELECT id FROM customers c JOIN orders o ON c.id = o.customer_id
--@ errors-20 SAME
INSERT INTO customers (id, email, name, created_at) VALUES (53, 'a@example.com', 'A')
--@ errors-21 SAME
INSERT INTO customers (id, email, name, created_at, nope) VALUES (53, 'a@example.com', 'A', '2024-01-01', 1)
--@ errors-22 SAME
INSERT INTO customers (id, email, name, created_at) VALUES ('x', 'a@example.com', 'A', '2024-01-01')
--@ errors-23 SAME
INSERT INTO products (id, sku, name, price) VALUES (60, 'E-1', 'Overflow', 123456789012.50)
--@ errors-24 SAME
SELECT CAST('2024-02-30' AS date)
--@ errors-25 SAME
SELECT * FROM customers LIMIT 'x'
--@ errors-26 SAME
CREATE TABLE customers (id int)
--@ errors-27 SAME
DROP TABLE no_such_table
--@ errors-28 SAME
SELECT 1 FROM customers WHERE id IN ()
--@ errors-29 SAME
UPDATE customers SET nope = 1
--@ errors-30 REFUSED-EXPECTED issue:#488 an array subscript is refused with 0A000
SELECT (ARRAY[1, 2])[3], (ARRAY[1, 2])[0]
--@ errors-31 SAME
SELECT 1; SELECT 2
--@ errors-32 SAME
SELECT $1
--@ errors-33 SAME
SELECT id FROM customers ORDER BY 5
--@ errors-34 SAME
SELECT * FROM generate_series(1, 3) AS g(a) WHERE b = 1
--@ errors-35 SAME
SELECT customers.* FROM orders

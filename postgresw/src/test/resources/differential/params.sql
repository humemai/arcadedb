--# group params fast
--# setup-from shop-setup.sql
--@ params-01 SAME
--! param long 3
SELECT id, name FROM customers WHERE id = ?
--@ params-02 SAME
--! param string NL
SELECT id FROM customers WHERE country = ? ORDER BY id
--@ params-03 SAME
--! param string %a%
--! param long 5
SELECT id, name FROM customers WHERE name ILIKE ? AND id > ? ORDER BY id
--@ params-04 SAME
--! param long 20
--! param string p@example.com
--! param string Pat Param
--! param string DE
--! param timestamp 2024-05-05 05:05:05
INSERT INTO customers (id, email, name, country, created_at) VALUES (?, ?, ?, ?, ?) RETURNING id, name, created_at
--@ params-05 SAME
--! param null
SELECT id FROM customers WHERE country IS NOT DISTINCT FROM ?
--@ params-06 SAME
--! param double 10.5
SELECT id FROM products WHERE price < ? ORDER BY id
--@ params-07 SAME
--! param bool true
SELECT id FROM customers WHERE active = ? ORDER BY id
--@ params-08 SAME
--! param jsonb {"origin": "ES"}
SELECT id FROM products WHERE attrs @> ? ORDER BY id
--@ params-09 SAME
--! param int 2
--! param int 3
SELECT ? + ? AS s
--@ params-10 KNOWN-DIFFERENT issue:#502 the column type is varchar
--! param string x
SELECT ? AS v
--@ params-11 SAME
--! param long 1
--! param long 99
UPDATE orders SET status = 'shipped' WHERE customer_id = ? AND id < ? RETURNING id
--@ params-12 SAME
--! param long 5
DELETE FROM order_items WHERE order_id = ? RETURNING line
--@ params-13 SAME
--! extended
SELECT count(*) FROM orders
--@ params-14 SAME
--! param string abc
SELECT id FROM customers WHERE id = ?
--@ params-15 SAME
--! param long 1
--! param long 2
SELECT id FROM customers WHERE id = ?

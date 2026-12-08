--# group crud fast
--# setup-from shop-setup.sql
--@ crud-01 SAME
SELECT * FROM customers ORDER BY id
--@ crud-02 SAME
SELECT id, name FROM customers WHERE country = 'NL' ORDER BY id
--@ crud-03 SAME
SELECT id, email FROM customers WHERE active AND balance > 50 ORDER BY id
--@ crud-04 SAME
SELECT count(*) FROM orders WHERE status <> 'cancelled'
--@ crud-05 SAME
SELECT name, balance FROM customers WHERE name LIKE 'D%' OR name ILIKE '%wood' ORDER BY name
--@ crud-06 SAME
SELECT id FROM products WHERE price BETWEEN 10 AND 30 ORDER BY id
--@ crud-07 SAME
SELECT id FROM products WHERE category IN ('book', 'food') AND stock > 10 ORDER BY id
--@ crud-08 SAME
SELECT id, name FROM customers WHERE country IS NULL
--@ crud-09 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (9, 'ivy@example.com', 'Ivy Chen', 'US', '2024-01-01 00:00:00')
--@ crud-10 SAME
SELECT id, email, active, balance FROM customers WHERE id = 9
--@ crud-11 SAME
INSERT INTO customers (id, email, name, country, created_at, balance) VALUES (10, 'jo@example.com', 'Jo Bloggs', 'UK', '2024-02-01 12:00:00', 5.5) RETURNING id, active, balance
--@ crud-12 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (11, 'kai@example.com', 'Kai Ro', 'DE', '2024-03-01 00:00:00'), (12, 'lu@example.com', 'Lu Xun', 'CN', '2024-03-02 00:00:00'), (13, 'mo@example.com', 'Mo Farah', 'UK', '2024-03-03 00:00:00') RETURNING id
--@ crud-13 SAME
UPDATE customers SET balance = balance + 10 WHERE country = 'UK'
--@ crud-14 SAME
SELECT id, balance FROM customers WHERE country = 'UK' ORDER BY id
--@ crud-15 SAME
UPDATE customers SET active = false, country = 'FR' WHERE id = 9 RETURNING id, active, country
--@ crud-16 SAME
UPDATE products SET stock = stock - 1 WHERE id = 3 RETURNING stock
--@ crud-17 SAME
UPDATE orders SET status = 'paid', note = 'paid late' WHERE status = 'pending' RETURNING id, status, note
--@ crud-18 SAME
DELETE FROM customers WHERE id IN (10, 11) RETURNING id, name
--@ crud-19 SAME
DELETE FROM customers WHERE id = 12
--@ crud-20 SAME
SELECT count(*) FROM customers
--@ crud-21 SAME
INSERT INTO products (id, sku, name, category, price, stock, attrs) VALUES (11, 'TY-004', 'Robot', 'toy', 59.00, 3, '{"age": 6, "battery": true}') RETURNING id, attrs
--@ crud-22 SAME
INSERT INTO order_items (order_id, line, product_id, qty, unit_price) VALUES (5, 1, 11, 1, 59.00)
--@ crud-23 SAME
UPDATE orders SET total = (SELECT sum(qty * unit_price) FROM order_items WHERE order_id = 5) WHERE id = 5
--@ crud-24 SAME
SELECT id, total FROM orders WHERE id = 5
--@ crud-25 SAME
DELETE FROM order_items WHERE order_id = 14
--@ crud-26 SAME
UPDATE customers SET name = upper(name) WHERE id <= 2 RETURNING name
--@ crud-27 SAME
INSERT INTO customers (id, email, name, country, created_at) SELECT id + 100, 'x' || id || '@example.com', name, country, created_at FROM customers WHERE id <= 3 RETURNING id, email
--@ crud-28 SAME
SELECT id, email FROM customers WHERE id > 100 ORDER BY id
--@ crud-29 SAME
TRUNCATE order_items
--@ crud-30 SAME
SELECT count(*) FROM order_items
--@ crud-31 SAME
UPDATE customers SET (name, country) = ('Zed', 'XX') WHERE id = 2 RETURNING id, name, country
--@ crud-32 SAME
UPDATE customers SET (name, country) = ROW('Yan', NULL) WHERE id = 3 RETURNING name, country
--@ crud-33 SAME
UPDATE customers SET (country) = ROW('QQ') WHERE id = 4 RETURNING country
--@ crud-34 SAME
UPDATE customers SET (name, country) = (country, name) WHERE id = 6 RETURNING name, country
--@ crud-35 SAME
UPDATE customers SET (name, country) = ('a') WHERE id = 1
--@ crud-36 SAME
UPDATE customers SET (name, country) = ('a', 'b', 'c') WHERE id = 1
--@ crud-37 SAME
UPDATE customers SET (name) = (name || 'x') WHERE id = 1
--@ crud-38 SAME
SELECT id, name, country FROM customers WHERE id IN (1, 2, 3, 4, 6) ORDER BY id

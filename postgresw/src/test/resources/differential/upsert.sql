--# group upsert fast
--# setup-from shop-setup.sql
--@ upsert-01 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (1, 'ada@example.com', 'Ada Again', 'UK', '2024-01-01 00:00:00') ON CONFLICT (id) DO NOTHING
--@ upsert-02 SAME
SELECT name FROM customers WHERE id = 1
--@ upsert-03 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (1, 'ada@example.com', 'Ada Again', 'UK', '2024-01-01 00:00:00') ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name RETURNING id, name
--@ upsert-04 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (20, 'new@example.com', 'New One', 'FR', '2024-01-01 00:00:00') ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name RETURNING id, name
--@ upsert-05 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (21, 'bo@example.com', 'Dup Mail', 'NL', '2024-01-01 00:00:00') ON CONFLICT (email) DO NOTHING RETURNING id
--@ upsert-06 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (22, 'bo@example.com', 'Dup Mail', 'NL', '2024-01-01 00:00:00') ON CONFLICT (email) DO UPDATE SET name = EXCLUDED.name, country = EXCLUDED.country RETURNING id, name
--@ upsert-07 SAME
INSERT INTO products (id, sku, name, category, price, stock) VALUES (1, 'BK-001', 'Graph Theory 2e', 'book', 42.00, 5) ON CONFLICT (sku) DO UPDATE SET price = EXCLUDED.price, stock = products.stock + EXCLUDED.stock RETURNING id, price, stock
--@ upsert-08 SAME
INSERT INTO products (id, sku, name, category, price, stock) VALUES (30, 'NW-001', 'Nameless', 'toy', 1.00, 1), (31, 'NW-002', 'Nameless 2', 'toy', 2.00, 2) ON CONFLICT (id) DO NOTHING RETURNING id
--@ upsert-09 SAME
INSERT INTO products (id, sku, name, category, price, stock) VALUES (30, 'NW-001', 'Nameless', 'toy', 1.50, 1), (32, 'NW-003', 'Nameless 3', 'toy', 3.00, 3) ON CONFLICT (id) DO UPDATE SET price = EXCLUDED.price RETURNING id, price
--@ upsert-10 SAME
INSERT INTO products (id, sku, name, category, price, stock) VALUES (1, 'BK-001', 'Graph Theory', 'book', 39.90, 12) ON CONFLICT (id) DO UPDATE SET stock = 0 WHERE products.price > 100 RETURNING id
--@ upsert-11 SAME
SELECT id, price, stock FROM products WHERE id IN (1, 30, 31, 32) ORDER BY id
--@ upsert-12 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (1, 'other@example.com', 'X', 'UK', '2024-01-01 00:00:00') ON CONFLICT (email) DO NOTHING
--@ upsert-13 SAME
INSERT INTO order_items (order_id, line, product_id, qty, unit_price) VALUES (1, 1, 1, 5, 39.90) ON CONFLICT (order_id, line) DO UPDATE SET qty = EXCLUDED.qty RETURNING order_id, line, qty
--@ upsert-14 SAME
INSERT INTO customers AS c (id, email, name, country, created_at) VALUES (3, 'cy@example.com', 'Cy Old', 'US', '2024-01-01 00:00:00') ON CONFLICT (id) DO UPDATE SET balance = c.balance + 1 RETURNING c.id, c.balance
--@ upsert-15 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (1, 'ada2@example.com', 'Ada', 'UK', '2024-01-01 00:00:00')
--@ upsert-16 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (40, 'ada@example.com', 'Ada', 'UK', '2024-01-01 00:00:00')
--@ upsert-17 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (1, 'ada@example.com', 'Ada X', 'UK', '2024-01-01 00:00:00') ON CONFLICT (id) DO UPDATE SET (name, country) = (EXCLUDED.name, 'ZZ') RETURNING id, name, country
--@ upsert-18 SAME
INSERT INTO customers (id, email, name, country, created_at) VALUES (31, 'bo@example.com', 'Bo Again', 'DE', '2024-01-01 00:00:00') ON CONFLICT (email) DO UPDATE SET (name, country) = ROW(EXCLUDED.name || '!', EXCLUDED.country) RETURNING id, name, country

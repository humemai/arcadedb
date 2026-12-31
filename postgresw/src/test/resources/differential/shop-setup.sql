CREATE TABLE customers (id bigint PRIMARY KEY, email text NOT NULL UNIQUE, name text NOT NULL, country text, created_at timestamp NOT NULL, active boolean NOT NULL DEFAULT true, balance numeric(12,2) NOT NULL DEFAULT 0);
CREATE TABLE products (id bigint PRIMARY KEY, sku text NOT NULL UNIQUE, name text NOT NULL, category text, price numeric(10,2) NOT NULL, stock integer NOT NULL DEFAULT 0, attrs jsonb);
CREATE TABLE orders (id bigint PRIMARY KEY, customer_id bigint NOT NULL REFERENCES customers (id), status text NOT NULL, total numeric(12,2), placed_at timestamp NOT NULL, note text);
CREATE TABLE order_items (order_id bigint NOT NULL REFERENCES orders (id), line integer NOT NULL, product_id bigint NOT NULL REFERENCES products (id), qty integer NOT NULL, unit_price numeric(10,2) NOT NULL, PRIMARY KEY (order_id, line));
INSERT INTO customers (id, email, name, country, created_at, active, balance) VALUES
  (1, 'ada@example.com', 'Ada Lovelace', 'UK', '2023-01-15 10:00:00', true, 120.50),
  (2, 'bo@example.com', 'Bo Berg', 'NL', '2023-02-20 09:30:00', true, 0),
  (3, 'cy@example.com', 'Cy Young', 'US', '2023-03-05 14:45:00', false, 75.25),
  (4, 'di@example.com', 'Di Prince', 'NL', '2023-04-11 08:00:00', true, 300.00),
  (5, 'ed@example.com', 'Ed Wood', NULL, '2023-05-30 17:20:00', true, 0),
  (6, 'flo@example.com', 'Flo Rida', 'US', '2023-06-18 12:00:00', true, 15.75),
  (7, 'gus@example.com', 'Gus Fring', 'UK', '2023-07-22 23:59:59', false, 0),
  (8, 'hal@example.com', 'Hal Nine', 'DE', '2023-08-09 06:15:00', true, 42.00);
INSERT INTO products (id, sku, name, category, price, stock, attrs) VALUES
  (1, 'BK-001', 'Graph Theory', 'book', 39.90, 12, '{"pages": 320, "tags": ["math", "graphs"]}'),
  (2, 'BK-002', 'SQL Cookbook', 'book', 29.50, 40, '{"pages": 640, "tags": ["sql"]}'),
  (3, 'TY-001', 'Wooden Train', 'toy', 24.00, 5, '{"age": 3, "color": "red"}'),
  (4, 'TY-002', 'Puzzle 1000', 'toy', 15.99, 0, '{"age": 8, "pieces": 1000}'),
  (5, 'FD-001', 'Dark Chocolate', 'food', 3.49, 200, NULL),
  (6, 'FD-002', 'Olive Oil', 'food', 11.25, 30, '{"origin": "ES"}'),
  (7, 'FD-003', 'Green Tea', 'food', 6.80, 75, '{"origin": "JP", "organic": true}'),
  (8, 'GD-001', 'Desk Lamp', NULL, 45.00, 8, '{"watts": 9}'),
  (9, 'BK-003', 'Rust in Action', 'book', 44.95, 18, '{"pages": 456, "tags": ["rust", "systems"]}'),
  (10, 'TY-003', 'Kite', 'toy', 9.99, 60, NULL);
INSERT INTO orders (id, customer_id, status, total, placed_at, note) VALUES
  (1, 1, 'paid', 69.40, '2024-01-05 11:00:00', NULL),
  (2, 1, 'shipped', 24.00, '2024-01-20 15:30:00', 'gift wrap'),
  (3, 2, 'paid', 29.50, '2024-02-02 09:00:00', NULL),
  (4, 2, 'cancelled', 15.99, '2024-02-14 19:10:00', 'changed my mind'),
  (5, 3, 'pending', NULL, '2024-02-28 13:00:00', NULL),
  (6, 4, 'paid', 133.85, '2024-03-03 10:45:00', NULL),
  (7, 4, 'shipped', 11.25, '2024-03-18 16:00:00', NULL),
  (8, 4, 'paid', 44.95, '2024-04-01 08:20:00', 'express'),
  (9, 6, 'paid', 10.47, '2024-04-12 12:12:00', NULL),
  (10, 6, 'pending', NULL, '2024-04-30 21:00:00', NULL),
  (11, 8, 'shipped', 90.00, '2024-05-09 07:30:00', NULL),
  (12, 8, 'paid', 6.80, '2024-05-21 14:00:00', NULL),
  (13, 1, 'paid', 39.90, '2024-06-01 10:00:00', 'repeat'),
  (14, 5, 'cancelled', 3.49, '2024-06-15 18:45:00', NULL);
INSERT INTO order_items (order_id, line, product_id, qty, unit_price) VALUES
  (1, 1, 1, 1, 39.90), (1, 2, 2, 1, 29.50),
  (2, 1, 3, 1, 24.00),
  (3, 1, 2, 1, 29.50),
  (4, 1, 4, 1, 15.99),
  (6, 1, 1, 2, 39.90), (6, 2, 8, 1, 45.00), (6, 3, 5, 3, 3.49), (6, 4, 7, 1, 6.80), (6, 5, 10, 1, 9.99),
  (7, 1, 6, 1, 11.25),
  (8, 1, 9, 1, 44.95),
  (9, 1, 5, 3, 3.49),
  (11, 1, 8, 2, 45.00),
  (12, 1, 7, 1, 6.80),
  (13, 1, 1, 1, 39.90),
  (14, 1, 5, 1, 3.49);

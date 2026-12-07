--# scenario memory
--@ M01 schema
CREATE EXTENSION IF NOT EXISTS vector
--@ M02 schema
CREATE TABLE IF NOT EXISTS entities (
    id BIGSERIAL PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    type TEXT NOT NULL,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
)
--@ M03 schema
CREATE TABLE IF NOT EXISTS facts (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entity_id BIGINT NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
    content TEXT NOT NULL,
    confidence REAL DEFAULT 1.0 CHECK (confidence BETWEEN 0 AND 1),
    source TEXT,
    embedding vector(3),
    tags TEXT[] DEFAULT '{}',
    created_at TIMESTAMPTZ DEFAULT now()
)
--@ M04 schema
CREATE TABLE IF NOT EXISTS relations (
    id SERIAL PRIMARY KEY,
    source_id BIGINT NOT NULL REFERENCES entities(id),
    target_id BIGINT NOT NULL REFERENCES entities(id),
    relation_type TEXT NOT NULL,
    weight DOUBLE PRECISION DEFAULT 1,
    created_at TIMESTAMPTZ DEFAULT now(),
    UNIQUE (source_id, target_id, relation_type)
)
--@ M05 schema
CREATE INDEX IF NOT EXISTS idx_facts_entity ON facts (entity_id)
--@ M06 schema
CREATE INDEX IF NOT EXISTS idx_facts_embedding ON facts USING hnsw (embedding vector_cosine_ops)
--@ M07 schema
CREATE INDEX IF NOT EXISTS idx_entities_metadata ON entities USING gin (metadata)
--@ M08 schema
CREATE TABLE IF NOT EXISTS entities (id bigserial PRIMARY KEY, name text)
--@ M09 write
INSERT INTO entities (name, type, metadata) VALUES ('Alice', 'person', '{"role": "engineer", "city": "Berlin", "address": {"city": "Berlin", "zip": "10115"}, "aliases": ["Al", "Ally"]}') RETURNING id
--@ M10 write
INSERT INTO entities (name, type, metadata) VALUES ('Bob', 'person', '{"role": "designer"}'), ('Acme', 'organization', '{"industry": "software", "size": 120}') RETURNING id, name
--@ M11 write
INSERT INTO facts (entity_id, content, confidence, source, embedding, tags) VALUES (1, 'Alice prefers dark mode', 0.9, 'chat', '[0.1,0.2,0.3]', ARRAY['preference', 'ui'])
--@ M12 write
INSERT INTO facts (entity_id, content, confidence, source, embedding, tags) VALUES (1, 'Alice lives in Berlin', 0.8, 'profile', '[0.9,0.1,0.0]', '{location}'), (2, 'Bob likes coffee', 0.6, 'chat', '[0.2,0.8,0.1]', '{preference,food}'), (3, 'Acme was founded in 2012', 0.2, NULL, NULL, '{}') RETURNING id, entity_id
--@ M13 write volatile
INSERT INTO facts (entity_id, content) VALUES (2, 'Bob dislikes meetings') RETURNING *
--@ M14 write
INSERT INTO relations (source_id, target_id, relation_type) VALUES (1, 3, 'works_at'), (2, 3, 'works_at'), (1, 2, 'knows') RETURNING id, source_id, target_id
--@ M15 upsert
INSERT INTO entities (name, type, metadata) VALUES ('Alice', 'person', '{"team": "platform"}') ON CONFLICT (name) DO UPDATE SET metadata = entities.metadata || EXCLUDED.metadata, updated_at = now() RETURNING id, name, metadata
--@ M16 upsert
INSERT INTO relations (source_id, target_id, relation_type) VALUES (1, 2, 'knows') ON CONFLICT DO NOTHING
--@ M17 upsert
INSERT INTO relations (source_id, target_id, relation_type, weight) VALUES (1, 2, 'knows', 0.5) ON CONFLICT (source_id, target_id, relation_type) DO UPDATE SET weight = relations.weight + EXCLUDED.weight RETURNING weight
--@ M18 json
SELECT id, name, metadata->>'role' AS role FROM entities WHERE type = 'person' ORDER BY id
--@ M19 json
SELECT name FROM entities WHERE metadata @> '{"role": "engineer"}'
--@ M20 json
SELECT name FROM entities WHERE metadata ? 'city' ORDER BY name
--@ M21 json
SELECT name, metadata->'city' AS city FROM entities ORDER BY name
--@ M22 json
SELECT name FROM entities WHERE (metadata->>'size')::int > 100
--@ M23 json
SELECT name, metadata->'address'->>'zip' AS zip, metadata#>>'{address,city}' AS address_city FROM entities WHERE name = 'Alice'
--@ M24 json
UPDATE entities SET metadata = jsonb_set(metadata, '{city}', '"Munich"') WHERE name = 'Alice' RETURNING metadata->>'city' AS city
--@ M25 json
UPDATE entities SET metadata = metadata || '{"verified": true}'::jsonb WHERE name = 'Bob' RETURNING metadata
--@ M26 json
UPDATE entities SET metadata = metadata - 'verified' WHERE name = 'Bob'
--@ M27 array
SELECT content FROM facts WHERE 'preference' = ANY(tags) ORDER BY id
--@ M28 array
SELECT content FROM facts WHERE tags @> ARRAY['ui'] ORDER BY id
--@ M29 array
SELECT content FROM facts WHERE tags && ARRAY['ui', 'food'] ORDER BY id
--@ M30 array
SELECT name FROM entities WHERE id = ANY(ARRAY[1, 2]) ORDER BY id
--@ M31 array
SELECT name FROM entities WHERE id = ANY('{1,3}'::bigint[]) ORDER BY id
--@ M32 filter
SELECT name FROM entities WHERE name IN ('Alice', 'Bob') ORDER BY name
--@ M33 filter
SELECT content FROM facts WHERE content ILIKE '%DARK%'
--@ M34 vector
SELECT content, embedding <=> '[0.1,0.2,0.25]' AS distance FROM facts WHERE embedding IS NOT NULL ORDER BY embedding <=> '[0.1,0.2,0.25]' LIMIT 3
--@ M35 vector
SELECT content, 1 - (embedding <=> '[0.1,0.2,0.3]'::vector) AS similarity FROM facts WHERE embedding IS NOT NULL ORDER BY similarity DESC LIMIT 2
--@ M36 vector
SELECT e.name, f.content FROM facts f JOIN entities e ON e.id = f.entity_id WHERE f.embedding IS NOT NULL AND e.type = 'person' ORDER BY f.embedding <-> '[0.2,0.8,0.1]' LIMIT 2
--@ M37 join
SELECT e.name, f.content FROM facts f JOIN entities e ON e.id = f.entity_id ORDER BY f.id
--@ M38 join
SELECT t.name, r.relation_type FROM relations r JOIN entities s ON s.id = r.source_id JOIN entities t ON t.id = r.target_id WHERE s.name = 'Alice' ORDER BY t.name
--@ M39 join
SELECT DISTINCT t.name FROM entities s JOIN relations r1 ON r1.source_id = s.id JOIN relations r2 ON r2.source_id = r1.target_id JOIN entities t ON t.id = r2.target_id WHERE s.name = 'Alice'
--@ M40 join
SELECT CASE WHEN r.source_id = e.id THEN r.target_id ELSE r.source_id END AS neighbor_id, r.relation_type FROM relations r JOIN entities e ON e.id IN (r.source_id, r.target_id) WHERE e.name = 'Acme' ORDER BY neighbor_id
--@ M41 subquery
SELECT id, name FROM entities WHERE id IN (SELECT target_id FROM relations WHERE source_id = 1) ORDER BY id
--@ M42 cte
WITH RECURSIVE reachable AS (SELECT target_id, 1 AS depth FROM relations WHERE source_id = 1 UNION SELECT r.target_id, reachable.depth + 1 FROM relations r JOIN reachable ON r.source_id = reachable.target_id WHERE reachable.depth < 3) SELECT DISTINCT e.name FROM reachable JOIN entities e ON e.id = reachable.target_id ORDER BY e.name
--@ M43 aggregate
SELECT e.name, count(f.id) AS fact_count FROM entities e LEFT JOIN facts f ON f.entity_id = e.id GROUP BY e.id ORDER BY fact_count DESC, e.name
--@ M44 aggregate
SELECT e.name, array_agg(f.content ORDER BY f.id) AS facts FROM entities e JOIN facts f ON f.entity_id = e.id GROUP BY e.name ORDER BY e.name
--@ M45 aggregate
SELECT e.name, json_agg(json_build_object('content', f.content, 'confidence', f.confidence) ORDER BY f.id) AS facts FROM entities e JOIN facts f ON f.entity_id = e.id GROUP BY e.name ORDER BY e.name
--@ M46 json
SELECT jsonb_build_object('name', name, 'meta', metadata) AS doc FROM entities WHERE name = 'Bob'
--@ M47 json
SELECT row_to_json(t) FROM (SELECT id, name, type FROM entities WHERE name = 'Bob') t
--@ M48 aggregate
SELECT json_agg(t) FROM (SELECT name, type FROM entities ORDER BY name) t
--@ M49 aggregate
SELECT type, count(*) FILTER (WHERE metadata ? 'role') AS with_role, count(*) AS total FROM entities GROUP BY type ORDER BY type
--@ M50 array
SELECT unnest(tags) AS tag, count(*) FROM facts GROUP BY tag ORDER BY count(*) DESC, tag
--@ M51 time
SELECT content FROM facts WHERE created_at > now() - interval '7 days' ORDER BY id
--@ M52 time volatile
SELECT date_trunc('day', created_at) AS day, count(*) FROM facts GROUP BY 1 ORDER BY 1
--@ M53 window
SELECT DISTINCT ON (entity_id) entity_id, content FROM facts ORDER BY entity_id, confidence DESC, id
--@ M54 window
SELECT entity_id, content, row_number() OVER (PARTITION BY entity_id ORDER BY confidence DESC, id) AS rn FROM facts ORDER BY entity_id, rn
--@ M55 cte
WITH ranked AS (SELECT entity_id, content, row_number() OVER (PARTITION BY entity_id ORDER BY confidence DESC, id) AS rn FROM facts) SELECT e.name, r.content FROM ranked r JOIN entities e ON e.id = r.entity_id WHERE r.rn = 1 ORDER BY e.name
--@ M56 page
SELECT id, content, count(*) OVER () AS total FROM facts ORDER BY id LIMIT 2 OFFSET 2
--@ M57 page
SELECT id, content FROM facts WHERE (confidence, id) < (0.85, 100) ORDER BY confidence DESC, id DESC LIMIT 2
--@ M58 page
SELECT id, content FROM facts ORDER BY id FETCH FIRST 2 ROWS ONLY
--@ M59 aggregate
SELECT coalesce(source, 'unknown') AS source, count(*) FROM facts GROUP BY 1 ORDER BY 1
--@ M60 subquery
SELECT EXISTS (SELECT 1 FROM entities WHERE name = 'Alice') AS found
--@ M61 read volatile
SELECT * FROM entities WHERE name = 'Bob'
--@ M62 read volatile
SELECT * FROM relations ORDER BY id
--@ M63 search
SELECT content FROM facts WHERE to_tsvector('english', content) @@ plainto_tsquery('english', 'dark') ORDER BY id
--@ M64 join
SELECT e.name, f.content FROM entities e CROSS JOIN LATERAL (SELECT content FROM facts WHERE entity_id = e.id ORDER BY id DESC LIMIT 1) f ORDER BY e.name
--@ M65 aggregate
SELECT e.name, string_agg(f.content, '; ' ORDER BY f.id) AS summary FROM entities e JOIN facts f ON f.entity_id = e.id GROUP BY e.name ORDER BY e.name
--@ M66 aggregate
SELECT jsonb_agg(name ORDER BY name) AS names FROM entities
--@ M67 aggregate
SELECT jsonb_object_agg(name, type) AS types FROM entities
--@ M68 json
SELECT key, value FROM entities, jsonb_each_text(metadata) WHERE name = 'Bob' ORDER BY key
--@ M69 json
SELECT DISTINCT jsonb_object_keys(metadata) AS key FROM entities ORDER BY key
--@ M70 json
SELECT jsonb_array_elements_text(metadata->'aliases') AS alias FROM entities WHERE name = 'Alice'
--@ M71 write
UPDATE facts SET confidence = confidence + 0.05 WHERE entity_id = (SELECT id FROM entities WHERE name = 'Bob') AND confidence < 0.9 RETURNING id
--@ M72 write
UPDATE facts f SET source = e.type FROM entities e WHERE e.id = f.entity_id AND f.source IS NULL RETURNING f.id, f.source
--@ M73 write
DELETE FROM facts WHERE confidence < 0.3 RETURNING id, content
--@ M74 schema
CREATE TABLE IF NOT EXISTS facts_archive (LIKE facts INCLUDING ALL)
--@ M75 cte
WITH moved AS (DELETE FROM facts WHERE source = 'profile' RETURNING id, content) SELECT count(*) FROM moved
--@ M76 error
DELETE FROM entities WHERE name = 'Alice'
--@ M77 write
DELETE FROM relations WHERE source_id = 2 OR target_id = 2
--@ M78 write
DELETE FROM entities WHERE name = 'Bob' RETURNING id, name
--@ M79 read
SELECT count(*) AS facts_left FROM facts
--@ M80 schema
ALTER TABLE facts ADD COLUMN IF NOT EXISTS expires_at TIMESTAMPTZ
--@ M81 schema
ALTER TABLE entities ADD COLUMN importance INTEGER NOT NULL DEFAULT 0
--@ M82 write
UPDATE entities SET importance = 5 WHERE name = 'Alice' RETURNING name, importance
--@ M83 read
SELECT name, importance FROM entities ORDER BY importance DESC, name
--@ M84 write
INSERT INTO facts (entity_id, content, embedding) VALUES ((SELECT id FROM entities WHERE name = 'Acme'), 'Acme ships a CLI', '[0.3,0.3,0.4]') RETURNING entity_id, content

--# scenario web
--@ W01 schema
CREATE TABLE users (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    email text NOT NULL UNIQUE,
    full_name varchar(100),
    is_active boolean NOT NULL DEFAULT true,
    created_at timestamp with time zone NOT NULL DEFAULT CURRENT_TIMESTAMP
)
--@ W02 schema
CREATE TABLE products (
    id serial PRIMARY KEY,
    sku varchar(32) NOT NULL UNIQUE,
    name text NOT NULL,
    price numeric(10,2) NOT NULL CHECK (price >= 0),
    stock integer NOT NULL DEFAULT 0
)
--@ W03 schema
CREATE TYPE order_status AS ENUM ('pending', 'paid', 'shipped', 'cancelled')
--@ W04 schema
CREATE TABLE orders (
    id bigserial PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id),
    status order_status NOT NULL DEFAULT 'pending',
    total numeric(12,2) NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now()
)
--@ W05 schema
CREATE TABLE order_items (
    order_id bigint NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    product_id integer NOT NULL REFERENCES products(id),
    quantity integer NOT NULL CHECK (quantity > 0),
    unit_price numeric(10,2) NOT NULL,
    PRIMARY KEY (order_id, product_id)
)
--@ W06 schema
CREATE INDEX idx_orders_user_id ON orders(user_id)
--@ W07 schema
CREATE UNIQUE INDEX users_email_lower_idx ON users (lower(email))
--@ W08 schema
CREATE VIEW active_users AS SELECT id, email, full_name FROM users WHERE is_active
--@ W09 schema
ALTER TABLE users ADD COLUMN IF NOT EXISTS last_login timestamptz
--@ W10 schema
ALTER TABLE products ADD COLUMN description text
--@ W11 schema
ALTER TABLE products ALTER COLUMN price TYPE numeric(12,2)
--@ W12 schema
ALTER TABLE products ALTER COLUMN stock SET DEFAULT 0
--@ W13 schema
ALTER TABLE users ADD COLUMN nickname text
--@ W14 schema
ALTER TABLE users RENAME COLUMN nickname TO handle
--@ W15 schema
ALTER TABLE orders ADD CONSTRAINT orders_total_positive CHECK (total >= 0)
--@ W16 schema
CREATE TABLE audit_log (
    id bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    user_id uuid,
    action text NOT NULL,
    payload jsonb,
    at timestamp NOT NULL DEFAULT now()
)
--@ W17 schema
ALTER TABLE audit_log ADD CONSTRAINT audit_log_user_fk FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE SET NULL
--@ W18 schema
CREATE TABLE IF NOT EXISTS audit_log (id bigint)
--@ W19 schema
COMMENT ON TABLE users IS 'Application users'
--@ W20 schema
CREATE TEMP TABLE tmp_import (sku text, qty int)
--@ W21 schema
DROP TABLE IF EXISTS tmp_import
--@ W22 schema
CREATE OR REPLACE FUNCTION set_last_login() RETURNS trigger AS $$ BEGIN NEW.last_login = now(); RETURN NEW; END; $$ LANGUAGE plpgsql
--@ W23 write
INSERT INTO users (id, email, full_name) VALUES ('11111111-1111-1111-1111-111111111111', 'ann@example.com', 'Ann Lee') RETURNING id, email, is_active
--@ W24 write volatile
INSERT INTO users (email, full_name) VALUES ('ben@example.com', 'Ben Ode') RETURNING id
--@ W25 write
INSERT INTO users (id, email, full_name, is_active) VALUES ('33333333-3333-3333-3333-333333333333', 'cy@example.org', NULL, false)
--@ W26 write
INSERT INTO products (sku, name, price, stock) VALUES ('A-1', 'Keyboard', 49.90, 10), ('B-2', 'Mouse', 19.50, 25), ('C-3', 'Monitor', 229.00, 5) RETURNING id, sku
--@ W27 write
INSERT INTO orders (user_id) VALUES ('11111111-1111-1111-1111-111111111111') RETURNING id, status, total
--@ W28 write
INSERT INTO order_items (order_id, product_id, quantity, unit_price) SELECT 1, id, 2, price FROM products WHERE sku = 'A-1'
--@ W29 write
INSERT INTO order_items (order_id, product_id, quantity, unit_price) VALUES (1, 2, 1, 19.50) RETURNING *
--@ W30 write
INSERT INTO orders (user_id, status) VALUES ((SELECT id FROM users WHERE email = 'ben@example.com'), 'paid') RETURNING id
--@ W31 write
INSERT INTO order_items (order_id, product_id, quantity, unit_price) VALUES (2, 3, 1, 229.00), (2, 2, 3, 18.00)
--@ W32 write
UPDATE orders o SET total = (SELECT coalesce(sum(i.quantity * i.unit_price), 0) FROM order_items i WHERE i.order_id = o.id) WHERE o.id = 1 RETURNING total
--@ W33 write
UPDATE orders SET total = s.total FROM (SELECT order_id, sum(quantity * unit_price) AS total FROM order_items GROUP BY order_id) s WHERE orders.id = s.order_id RETURNING orders.id, orders.total
--@ W34 write
UPDATE products p SET stock = p.stock - i.quantity FROM order_items i WHERE i.product_id = p.id AND i.order_id = 1
--@ W35 write
UPDATE orders SET status = 'shipped' WHERE id = 2 AND status = 'paid' RETURNING id, status
--@ W36 write
UPDATE users SET last_login = now() WHERE email = 'ann@example.com'
--@ W37 join
SELECT u.email, count(o.id) AS orders, coalesce(sum(o.total), 0) AS revenue FROM users u LEFT JOIN orders o ON o.user_id = u.id GROUP BY u.email ORDER BY revenue DESC, u.email
--@ W38 join
SELECT p.name, sum(i.quantity) AS sold FROM order_items i JOIN products p ON p.id = i.product_id GROUP BY p.id, p.name ORDER BY sold DESC, p.name LIMIT 5
--@ W39 join
SELECT o.id AS order_id, u.email, p.name, i.quantity, i.quantity * i.unit_price AS line_total FROM orders o JOIN users u ON u.id = o.user_id JOIN order_items i ON i.order_id = o.id JOIN products p ON p.id = i.product_id ORDER BY o.id, p.name
--@ W40 time volatile
SELECT to_char(created_at, 'YYYY-MM') AS month, sum(total) FROM orders GROUP BY month ORDER BY month
--@ W41 time volatile
SELECT date_trunc('month', created_at)::date AS month, count(*) FROM orders GROUP BY 1 ORDER BY 1
--@ W42 time volatile
SELECT EXTRACT(YEAR FROM created_at) AS y, count(*) FROM orders GROUP BY y
--@ W43 subquery
SELECT name FROM products p WHERE NOT EXISTS (SELECT 1 FROM order_items i WHERE i.product_id = p.id) ORDER BY name
--@ W44 subquery
SELECT email FROM users WHERE id NOT IN (SELECT user_id FROM orders) ORDER BY email
--@ W45 expr
SELECT name, price, price * 1.19 AS gross, round(price * 1.19, 2) AS gross_rounded FROM products ORDER BY price DESC
--@ W46 expr
SELECT name, CASE WHEN stock = 0 THEN 'out' WHEN stock < 10 THEN 'low' ELSE 'ok' END AS level FROM products ORDER BY name
--@ W47 aggregate
SELECT avg(price)::numeric(10,2) AS avg_price, min(price), max(price), count(*) FROM products
--@ W48 filter
SELECT sku, price FROM products WHERE price BETWEEN 10 AND 100 ORDER BY price
--@ W49 filter
SELECT email FROM users WHERE email ILIKE '%@EXAMPLE.COM' ORDER BY email
--@ W50 expr
SELECT lower(email), upper(full_name), length(full_name), split_part(email, '@', 2) AS domain FROM users ORDER BY 1
--@ W51 expr
SELECT concat(coalesce(full_name, 'unknown'), ' <', email, '>') AS label FROM users ORDER BY 1
--@ W52 expr
SELECT full_name || ' (' || id || ')' AS label FROM users WHERE email = 'ann@example.com'
--@ W53 time volatile
SELECT d::date AS day, count(o.id) FROM generate_series(current_date - 6, current_date, interval '1 day') AS d LEFT JOIN orders o ON o.created_at::date = d::date GROUP BY 1 ORDER BY 1
--@ W54 expr
SELECT * FROM generate_series(1, 5) AS n
--@ W55 aggregate
SELECT count(*) AS total, count(*) FILTER (WHERE status = 'paid') AS paid, count(*) FILTER (WHERE status = 'shipped') AS shipped FROM orders
--@ W56 aggregate
SELECT status, count(*) FROM orders GROUP BY status ORDER BY status
--@ W57 window
SELECT rank() OVER (ORDER BY price DESC) AS rank, name FROM products ORDER BY rank
--@ W58 window
SELECT name, price, sum(price) OVER (ORDER BY price) AS running_total FROM products ORDER BY price
--@ W59 window
SELECT id, total, lag(total) OVER (PARTITION BY user_id ORDER BY id) AS previous_total FROM orders ORDER BY id
--@ W60 aggregate
SELECT user_id, json_agg(json_build_object('id', id, 'total', total) ORDER BY id) AS orders FROM orders GROUP BY user_id ORDER BY user_id
--@ W61 aggregate
SELECT u.email, coalesce(json_agg(o.id ORDER BY o.id) FILTER (WHERE o.id IS NOT NULL), '[]') AS order_ids FROM users u LEFT JOIN orders o ON o.user_id = u.id GROUP BY u.email ORDER BY u.email
--@ W62 aggregate
SELECT u.email, array_agg(DISTINCT p.sku) AS skus FROM users u JOIN orders o ON o.user_id = u.id JOIN order_items i ON i.order_id = o.id JOIN products p ON p.id = i.product_id GROUP BY u.email ORDER BY u.email
--@ W63 cte
WITH spend AS (SELECT user_id, sum(total) AS spent FROM orders GROUP BY user_id) SELECT u.email, s.spent FROM spend s JOIN users u ON u.id = s.user_id ORDER BY s.spent DESC
--@ W64 page volatile
SELECT * FROM orders ORDER BY created_at DESC LIMIT 10 OFFSET 0
--@ W65 page
SELECT count(*) OVER () AS full_count, id, sku FROM products ORDER BY id LIMIT 2 OFFSET 2
--@ W66 uuid
SELECT email FROM users WHERE id = '11111111-1111-1111-1111-111111111111'::uuid
--@ W67 uuid
SELECT email FROM users WHERE id::text LIKE '3333%'
--@ W68 uuid
SELECT email FROM users WHERE id = ANY(ARRAY['11111111-1111-1111-1111-111111111111', '33333333-3333-3333-3333-333333333333']::uuid[]) ORDER BY email
--@ W69 upsert
INSERT INTO users (email, full_name) VALUES ('ann@example.com', 'Ann B. Lee') ON CONFLICT (email) DO UPDATE SET full_name = EXCLUDED.full_name RETURNING email, full_name, (xmax = 0) AS inserted
--@ W70 upsert
INSERT INTO products (sku, name, price) VALUES ('A-1', 'Keyboard', 59.90) ON CONFLICT ON CONSTRAINT products_sku_key DO UPDATE SET price = EXCLUDED.price RETURNING sku, price
--@ W71 upsert
INSERT INTO products AS p (sku, name, price, stock) VALUES ('B-2', 'Mouse', 19.50, 5) ON CONFLICT (sku) DO UPDATE SET stock = p.stock + EXCLUDED.stock RETURNING sku, stock
--@ W72 write
DELETE FROM orders WHERE id = 999 RETURNING *
--@ W73 write
DELETE FROM order_items USING orders o WHERE order_items.order_id = o.id AND o.status = 'cancelled'
--@ W74 read
SELECT email FROM active_users ORDER BY email
--@ W75 join
SELECT u.email, latest.id AS latest_order FROM users u LEFT JOIN LATERAL (SELECT id FROM orders o WHERE o.user_id = u.id ORDER BY id DESC LIMIT 1) latest ON true ORDER BY u.email
--@ W76 aggregate
SELECT user_id, count(*) AS n FROM orders GROUP BY user_id HAVING count(*) >= 1 ORDER BY n DESC, user_id
--@ W77 read
SELECT DISTINCT status FROM orders ORDER BY status
--@ W78 aggregate
SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY price) AS median_price FROM products
--@ W79 expr
SELECT name, greatest(stock, 10) AS restock_to, least(price, 100) AS capped FROM products ORDER BY name
--@ W80 time
SELECT count(*) FROM orders WHERE created_at + interval '30 days' > now()
--@ W81 time volatile
SELECT email, age(now(), created_at) AS account_age FROM users ORDER BY email
--@ W82 expr
SELECT email, coalesce(nullif(trim(full_name), ''), split_part(email, '@', 1)) AS display FROM users ORDER BY email
--@ W83 set
SELECT 'user' AS kind, email AS label FROM users UNION ALL SELECT 'product', sku FROM products ORDER BY kind, label
--@ W84 subquery
SELECT t.sku, t.sold FROM (SELECT p.sku, coalesce(sum(i.quantity), 0) AS sold FROM products p LEFT JOIN order_items i ON i.product_id = p.id GROUP BY p.sku) t WHERE t.sold > 0 ORDER BY t.sold DESC, t.sku
--@ W85 write
INSERT INTO products (sku, name, price) SELECT 'D-4', 'Cable', 5.00 WHERE NOT EXISTS (SELECT 1 FROM products WHERE sku = 'D-4') RETURNING id, sku, stock
--@ W86 write
INSERT INTO audit_log (user_id, action, payload) VALUES ('11111111-1111-1111-1111-111111111111', 'login', jsonb_build_object('ip', '10.0.0.1', 'ok', true))
--@ W87 json
SELECT action, payload->>'ip' AS ip, (payload->>'ok')::boolean AS ok FROM audit_log ORDER BY id
--@ W88 read volatile
SELECT version()
--@ W89 read volatile
SELECT current_user, current_database(), current_schema()
--@ W90 expr
SELECT now()::date = current_date AS same_day
--@ W91 subquery
SELECT p.sku, (SELECT count(*) FROM order_items i WHERE i.product_id = p.id) AS times_ordered FROM products p ORDER BY p.sku
--@ W92 join
SELECT a.sku AS a, b.sku AS b FROM order_items x JOIN order_items y ON x.order_id = y.order_id AND x.product_id < y.product_id JOIN products a ON a.id = x.product_id JOIN products b ON b.id = y.product_id ORDER BY 1, 2

--# scenario web-transactions
--@ T01 txn
BEGIN
--@ T02 txn
INSERT INTO orders (user_id, total) VALUES ('11111111-1111-1111-1111-111111111111', 19.50) RETURNING id
--@ T03 txn
UPDATE products SET stock = stock - 1 WHERE sku = 'B-2' AND stock > 0 RETURNING stock
--@ T04 txn
COMMIT
--@ T05 txn
BEGIN
--@ T06 txn
SAVEPOINT before_item
--@ T07 txn
INSERT INTO order_items (order_id, product_id, quantity, unit_price) VALUES (3, 1, 1, 49.90)
--@ T08 txn
ROLLBACK TO SAVEPOINT before_item
--@ T09 txn
RELEASE SAVEPOINT before_item
--@ T10 txn
COMMIT
--@ T11 txn
BEGIN ISOLATION LEVEL SERIALIZABLE
--@ T12 txn
SELECT stock FROM products WHERE sku = 'A-1' FOR UPDATE
--@ T13 txn
ROLLBACK
--@ T14 txn
START TRANSACTION
--@ T15 txn
SELECT id FROM orders WHERE status = 'pending' ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
--@ T16 txn
ROLLBACK
--@ T17 txn
BEGIN
--@ T18 txn
SELECT 1/0
--@ T19 txn
SELECT 1
--@ T20 txn
ROLLBACK
--@ T21 session
SET statement_timeout = '5s'
--@ T22 session
SET search_path TO public
--@ T23 session
SET TIME ZONE 'UTC'
--@ T24 schema
TRUNCATE TABLE audit_log RESTART IDENTITY
--@ T25 read
SELECT count(*) FROM audit_log

--# scenario web-discovery
--@ C01 discovery
SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name
--@ C02 discovery
SELECT table_schema, table_name, table_type FROM information_schema.tables WHERE table_schema NOT IN ('pg_catalog', 'information_schema') ORDER BY 1, 2
--@ C03 discovery
SELECT column_name, data_type, is_nullable, column_default FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'products' ORDER BY ordinal_position
--@ C04 discovery
SELECT table_name, column_name, data_type, udt_name FROM information_schema.columns WHERE table_schema = 'public' ORDER BY table_name, ordinal_position
--@ C05 discovery
SELECT tc.table_name, kcu.column_name, ccu.table_name AS foreign_table_name, ccu.column_name AS foreign_column_name FROM information_schema.table_constraints AS tc JOIN information_schema.key_column_usage AS kcu ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema JOIN information_schema.constraint_column_usage AS ccu ON ccu.constraint_name = tc.constraint_name AND ccu.table_schema = tc.table_schema WHERE tc.constraint_type = 'FOREIGN KEY' AND tc.table_schema = 'public' ORDER BY 1, 2
--@ C06 discovery
SELECT kcu.column_name FROM information_schema.table_constraints tc JOIN information_schema.key_column_usage kcu USING (constraint_name, table_schema) WHERE tc.constraint_type = 'PRIMARY KEY' AND tc.table_name = 'order_items' ORDER BY kcu.ordinal_position
--@ C07 discovery
SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename
--@ C08 discovery
SELECT indexname, indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'products' ORDER BY indexname
--@ C09 discovery
SELECT c.relname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'public' AND c.relkind = 'r' ORDER BY 1
--@ C10 discovery
SELECT a.attname, format_type(a.atttypid, a.atttypmod) AS type, a.attnotnull FROM pg_attribute a WHERE a.attrelid = 'products'::regclass AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum
--@ C11 discovery
SELECT to_regclass('public.users') IS NOT NULL AS users_exists, to_regclass('public.nope') IS NOT NULL AS nope_exists
--@ C12 discovery
SELECT EXISTS (SELECT FROM information_schema.tables WHERE table_schema = 'public' AND table_name = 'users')
--@ C13 discovery
SELECT conname, contype, pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = 'order_items'::regclass ORDER BY conname
--@ C14 discovery
SELECT schema_name FROM information_schema.schemata WHERE schema_name NOT LIKE 'pg_%' ORDER BY 1
--@ C15 discovery
SELECT t.typname, e.enumlabel FROM pg_type t JOIN pg_enum e ON t.oid = e.enumtypid ORDER BY t.typname, e.enumsortorder
--@ C16 discovery volatile
SELECT extname FROM pg_extension ORDER BY 1
--@ C17 discovery
SELECT obj_description('public.users'::regclass) AS comment
--@ C18 discovery volatile
SELECT pg_size_pretty(pg_total_relation_size('products'))
--@ C19 discovery volatile
SELECT relname, reltuples::bigint AS estimate FROM pg_class WHERE relname = 'products'
--@ C20 discovery volatile
SHOW server_version
--@ C21 discovery volatile
SHOW search_path
--@ C22 orm
SELECT pg_catalog.pg_class.relname FROM pg_catalog.pg_class JOIN pg_catalog.pg_namespace ON pg_catalog.pg_namespace.oid = pg_catalog.pg_class.relnamespace WHERE pg_catalog.pg_class.relkind = ANY (ARRAY['r', 'p']) AND pg_catalog.pg_class.relpersistence != 't' AND pg_catalog.pg_table_is_visible(pg_catalog.pg_class.oid) AND pg_catalog.pg_namespace.nspname != 'pg_catalog' ORDER BY 1
--@ C23 orm
SELECT n.nspname AS table_schema, c.relname AS table_name, CASE WHEN c.relkind = 'r' THEN 'table' WHEN c.relkind = 'v' THEN 'view' WHEN c.relkind = 'm' THEN 'materialized_view' END AS type, c.relrowsecurity AS rls_enabled FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE c.relkind IN ('r', 'v', 'm') AND n.nspname = 'public' ORDER BY 2
--@ C24 orm
SELECT tbl.relname AS table_name, namespace.nspname AS namespace, (tbl.relhassubclass AND tbl.relkind = 'p') AS is_partition, tbl.relrowsecurity AS has_row_level_security, obj_description(tbl.oid, 'pg_class') AS description FROM pg_class AS tbl INNER JOIN pg_namespace AS namespace ON namespace.oid = tbl.relnamespace WHERE tbl.relkind IN ('r', 'p') AND namespace.nspname = ANY (ARRAY['public']) ORDER BY namespace, table_name
--@ C25 orm
SELECT i.relname AS index_name, ix.indisunique, a.attname AS column_name FROM pg_class t, pg_class i, pg_index ix, pg_attribute a WHERE t.oid = ix.indrelid AND i.oid = ix.indexrelid AND a.attrelid = t.oid AND a.attnum = ANY(ix.indkey) AND t.relkind = 'r' AND t.relname = 'products' ORDER BY i.relname, a.attname
--@ C26 orm
SELECT info.table_name, info.column_name, format_type(att.atttypid, att.atttypmod) AS formatted_type, info.data_type, info.udt_name, pg_get_expr(attdef.adbin, attdef.adrelid) AS column_default, info.is_nullable, info.is_identity, info.character_maximum_length FROM information_schema.columns info JOIN pg_attribute att ON att.attname = info.column_name AND att.attrelid = (quote_ident(info.table_schema) || '.' || quote_ident(info.table_name))::regclass LEFT OUTER JOIN pg_attrdef attdef ON attdef.adrelid = att.attrelid AND attdef.adnum = att.attnum WHERE info.table_schema = 'public' AND info.table_name = 'users' ORDER BY info.ordinal_position
--@ C27 discovery
SELECT rc.constraint_name, rc.delete_rule, rc.update_rule FROM information_schema.referential_constraints rc ORDER BY 1
--@ C28 discovery
SELECT constraint_name, constraint_type FROM information_schema.table_constraints WHERE table_name = 'users' AND constraint_type <> 'CHECK' ORDER BY 1
--@ C29 discovery
SELECT c.oid IS NOT NULL AS found, n.nspname, c.relname FROM pg_catalog.pg_class c LEFT JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE c.relname OPERATOR(pg_catalog.~) '^(users)$' COLLATE pg_catalog.default AND pg_catalog.pg_table_is_visible(c.oid) ORDER BY 2, 3
--@ C30 discovery
SELECT column_name FROM information_schema.columns WHERE table_name = 'no_such_table'
--@ C31 discovery volatile
SELECT current_setting('server_version_num')::int >= 120000 AS modern
--@ C32 discovery
SELECT table_name, count(*) AS columns FROM information_schema.columns WHERE table_schema = 'public' GROUP BY table_name ORDER BY table_name

--# scenario web-mistakes
--@ E01 mistake
SELECT nme FROM products
--@ E02 mistake
SELECT p.nam FROM products p
--@ E03 mistake
SELECT * FROM usr
--@ E04 mistake
SELECT * FROM user
--@ E05 mistake
SELECT email FROM users WHERE id = 1
--@ E06 mistake
SELECT sku FROM products WHERE price = 'cheap'
--@ E07 mistake
SELECT sku FROM products WHERE name = "Mouse"
--@ E08 mistake
SELECT `name` FROM products
--@ E09 mistake
SELECT name, count(*) FROM products
--@ E10 mistake
SELECT id FROM users, orders
--@ E11 mistake
SELECT IFNULL(full_name, '') FROM users
--@ E12 mistake
SELECT GETDATE()
--@ E13 mistake
SELECT id FROM orders WHERE created_at > NOW() - INTERVAL 7 DAY
--@ E14 mistake
SELECT id FROM orders WHERE created_at > DATE_SUB(NOW(), INTERVAL '7 days')
--@ E15 mistake
SELECT sku FROM products ORDER BY id LIMIT 1, 2
--@ E16 mistake
INSERT INTO products (sku, name, price) VALUES ('A-1', 'Duplicate', 1)
--@ E17 mistake
INSERT INTO order_items (order_id, product_id, quantity, unit_price) VALUES (9999, 1, 1, 1)
--@ E18 mistake
INSERT INTO products (name, price) VALUES ('No sku', 1)
--@ E19 mistake
INSERT INTO products (sku, name, price) VALUES ('Z-9', 'Negative', -1)
--@ E20 mistake
INSERT INTO products (sku, name, price, color) VALUES ('Y-8', 'Colored', 1, 'red')
--@ E21 mistake
INSERT INTO products (sku, name, price) VALUES ('X-7', 'Short')
--@ E22 mistake
SELECT 'abc'::int
--@ E23 mistake
SELECT sku FROM products WHERE stock > '5' ORDER BY sku
--@ E24 mistake
SELECT sum(name) FROM products
--@ E25 mistake
SELECT sku FROM products ORDER BY nme
--@ E26 mistake
UPDATE products SET prise = 1 WHERE id = 1
--@ E27 mistake
SELECT "Name" FROM products
--@ E28 mistake
SELECT Name FROM Products ORDER BY SKU LIMIT 1
--@ E29 mistake
INSERT INTO users (email) VALUES (NULL)
--@ E30 mistake
SELECT * FROM public.products WHERE sku = 'A-1' AND
--@ E31 mistake
SELECT sku FROM products WHERE id = 'abc'
--@ E32 mistake
INSERT INTO orders (user_id, status) VALUES ('11111111-1111-1111-1111-111111111111', 'refunded')
--@ E33 mistake
SELECT u.email FROM users u JOIN orders o ON o.userid = u.id
--@ E34 mistake
DELETE FROM users WHERE email = 'ann@example.com'

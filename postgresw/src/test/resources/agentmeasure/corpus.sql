-- SPDX-FileCopyrightText: 2021-present Arcade Data Ltd (info@arcadedata.com)
-- SPDX-License-Identifier: Apache-2.0
--
-- The statements of the agent measure (PostgreSQLAgentMeasureTest, .github/scripts/pg_agent_measure.py, the page
-- docs/postgresql-agent-measure.md, fork issue #265). An LLM wrote them for the audit of fork issue #248.
--
-- The agent scripts are the groups memory, web, web-transactions, web-discovery, and web-mistakes: what an agent writes when
-- it is told "PostgreSQL 18". The group tasks holds memory tasks by kind, and the group tools what Python libraries send.
-- The other groups are probes of single features and of known cases.
--
-- Directives, each on a line of its own:
--   --# group NAME      the statements that follow belong to NAME
--   --@ ID TAGS         a statement starts. The tag volatile: its values depend on the clock, a random id, the server, or
--                       an order that PostgreSQL does not fix, so only its column names and row count are compared, and it
--                       does not count in M1. The tag own-value with it: the values are the server's own (its version, its
--                       search path) and are compared all the same
--   --! pg              the text that follows is what PostgreSQL runs instead
--   --! via-sql         the language side runs the statement in ArcadeDB sql: a setup step, not counted
--   --! rollback        the statement runs between BEGIN and ROLLBACK
--   --! param TYPE V    a bound parameter of the statement
--                       null binds NULL, pg:NAME binds a value of that type, and '' is an empty string
--# group memory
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
--! rollback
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
--# group web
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
--@ W88 read volatile own-value
SELECT version()
--@ W89 read volatile
SELECT current_user, current_database(), current_schema()
--@ W90 expr
SELECT now()::date = current_date AS same_day
--@ W91 subquery
SELECT p.sku, (SELECT count(*) FROM order_items i WHERE i.product_id = p.id) AS times_ordered FROM products p ORDER BY p.sku
--@ W92 join
SELECT a.sku AS a, b.sku AS b FROM order_items x JOIN order_items y ON x.order_id = y.order_id AND x.product_id < y.product_id JOIN products a ON a.id = x.product_id JOIN products b ON b.id = y.product_id ORDER BY 1, 2
--# group web-transactions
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
--# group web-discovery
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
--@ C20 discovery volatile own-value
SHOW server_version
--@ C21 discovery volatile own-value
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
--# group web-mistakes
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
--! rollback
--@ E17 mistake
INSERT INTO order_items (order_id, product_id, quantity, unit_price) VALUES (9999, 1, 1, 1)
--! rollback
--@ E18 mistake
INSERT INTO products (name, price) VALUES ('No sku', 1)
--! rollback
--@ E19 mistake
INSERT INTO products (sku, name, price) VALUES ('Z-9', 'Negative', -1)
--! rollback
--@ E20 mistake
INSERT INTO products (sku, name, price, color) VALUES ('Y-8', 'Colored', 1, 'red')
--! rollback
--@ E21 mistake
INSERT INTO products (sku, name, price) VALUES ('X-7', 'Short')
--! rollback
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
--! rollback
--@ E27 mistake
SELECT "Name" FROM products
--@ E28 mistake
SELECT Name FROM Products ORDER BY SKU LIMIT 1
--@ E29 mistake
INSERT INTO users (email) VALUES (NULL)
--! rollback
--@ E30 mistake
SELECT * FROM public.products WHERE sku = 'A-1' AND
--@ E31 mistake
SELECT sku FROM products WHERE id = 'abc'
--@ E32 mistake
INSERT INTO orders (user_id, status) VALUES ('11111111-1111-1111-1111-111111111111', 'refunded')
--! rollback
--@ E33 mistake
SELECT u.email FROM users u JOIN orders o ON o.userid = u.id
--@ E34 mistake
DELETE FROM users WHERE email = 'ann@example.com'
--! rollback
--# group ddl-probes
--@ P01 probe
CREATE TABLE p01 (id serial PRIMARY KEY, v text)
--@ P02 probe
CREATE TABLE p02 (id bigserial PRIMARY KEY, v text)
--@ P03 probe
CREATE TABLE p03 (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, v text)
--@ P04 probe
CREATE TABLE p04 (id int GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, v text)
--@ P05 probe
CREATE TABLE p05 (id uuid PRIMARY KEY DEFAULT gen_random_uuid(), v text)
--@ P06 probe
CREATE TABLE p06 (id int PRIMARY KEY, at timestamptz DEFAULT now())
--@ P07 probe
CREATE TABLE p07 (id int PRIMARY KEY, at timestamp DEFAULT CURRENT_TIMESTAMP)
--@ P08 probe
CREATE TABLE p08 (id int PRIMARY KEY, meta jsonb DEFAULT '{}')
--@ P09 probe
CREATE TABLE p09 (id int PRIMARY KEY, tags text[] DEFAULT '{}')
--@ P10 probe
CREATE TABLE p10 (id int PRIMARY KEY, active boolean NOT NULL DEFAULT true, n int NOT NULL DEFAULT 0, s text DEFAULT 'x', price numeric DEFAULT 0)
--@ P11 probe
CREATE TABLE p11 (id int PRIMARY KEY, name varchar(255))
--@ P12 probe
CREATE TABLE p12 (id int PRIMARY KEY, price numeric(10,2))
--@ P13 probe
CREATE TABLE p13 (id int PRIMARY KEY, n int CHECK (n > 0))
--@ P14 probe
CREATE TABLE p14 (id int PRIMARY KEY, a int, b int, CHECK (a < b))
--@ P15 probe
CREATE TABLE p15 (id int PRIMARY KEY, a int, b int, UNIQUE (a, b))
--@ P16 probe
CREATE TABLE p16 (a int, b int, PRIMARY KEY (a, b))
--@ P17 setup
CREATE TABLE parent (id bigint PRIMARY KEY, name text)
--@ P18 probe
CREATE TABLE p18 (id int PRIMARY KEY, parent_id bigint REFERENCES parent(id))
--@ P19 probe
CREATE TABLE p19 (id int PRIMARY KEY, parent_id bigint, FOREIGN KEY (parent_id) REFERENCES parent(id) ON DELETE CASCADE)
--@ P20 probe
CREATE TABLE p20 (source_id bigint NOT NULL REFERENCES parent(id), target_id bigint NOT NULL REFERENCES parent(id))
--@ P21 probe
CREATE TABLE p21 (source_id bigint NOT NULL REFERENCES parent(rid) ON DELETE CASCADE, target_id bigint NOT NULL REFERENCES parent(rid) ON DELETE CASCADE)
--@ P22 probe
CREATE TABLE p22 (source_id text NOT NULL REFERENCES parent(rid), target_id text NOT NULL REFERENCES parent(rid))
--@ P23 probe
CREATE TABLE p23 (follower_id text NOT NULL REFERENCES parent(rid) ON DELETE CASCADE, followee_id text NOT NULL REFERENCES parent(rid) ON DELETE CASCADE)
--@ P24 probe
CREATE TABLE p24 (source_id text NOT NULL REFERENCES parent(rid) ON DELETE CASCADE, target_id text NOT NULL REFERENCES parent(rid) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))
--@ P25 probe
CREATE TABLE p25 (name text)
--@ P26 probe
CREATE TABLE p26 (user_id bigint PRIMARY KEY, name text)
--@ P27 probe
CREATE TABLE p27 (id int PRIMARY KEY, doc json)
--@ P28 probe
CREATE TABLE p28 (id int PRIMARY KEY, u uuid)
--@ P29 probe
CREATE TABLE p29 (id int PRIMARY KEY, at timestamptz)
--@ P30 probe
CREATE TABLE p30 (id int PRIMARY KEY, at timestamp with time zone)
--@ P31 probe
CREATE TABLE p31 (id int PRIMARY KEY, t time)
--@ P32 probe
CREATE TABLE p32 (id int PRIMARY KEY, d date, ts timestamp without time zone)
--@ P33 probe
CREATE TABLE p33 (id int PRIMARY KEY, i interval)
--@ P34 probe
CREATE TABLE p34 (id int PRIMARY KEY, c char(2))
--@ P35 probe
CREATE TABLE p35 (id int PRIMARY KEY, a double precision, b real, c smallint, d integer, e bigint, f decimal, g boolean, h bytea)
--@ P36 probe
CREATE TABLE p36 (id int PRIMARY KEY, a int[], b bigint[], c numeric[])
--@ P37 probe
CREATE TABLE p37 (id int PRIMARY KEY, a int, b int GENERATED ALWAYS AS (a * 2) STORED)
--@ P38 probe
CREATE TABLE p38 AS SELECT * FROM parent
--@ P39 probe
CREATE SCHEMA app
--@ P40 probe
CREATE SEQUENCE order_seq
--@ P41 probe
ALTER TABLE parent ADD COLUMN extra text
--@ P42 probe
ALTER TABLE parent DROP COLUMN IF EXISTS extra
--@ P43 probe
DROP TABLE p25
--@ P44 probe
DROP TABLE IF EXISTS no_such_table
--@ P45 probe
CREATE EXTENSION IF NOT EXISTS pgcrypto
--@ P46 probe
CREATE EXTENSION IF NOT EXISTS "uuid-ossp"
--@ P47 probe
INSERT INTO p26 DEFAULT VALUES
--@ P48 probe
CREATE TABLE IF NOT EXISTS public.p48 (id int PRIMARY KEY)
--@ P49 probe
CREATE TABLE "User" (id int PRIMARY KEY, "createdAt" timestamp)
--@ P50 probe
CREATE TABLE p50 (id int PRIMARY KEY, name text NOT NULL, CONSTRAINT p50_name_key UNIQUE (name))
--@ P51 probe
ALTER TABLE parent ADD CONSTRAINT parent_name_key UNIQUE (name)
--@ P52 probe
DROP INDEX IF EXISTS some_index
--@ P53 probe
TRUNCATE parent
--@ P54 probe
MERGE INTO parent p USING (VALUES (1, 'a')) AS v(id, name) ON p.id = v.id WHEN NOT MATCHED THEN INSERT (id, name) VALUES (v.id, v.name)
--@ P55 probe
DO $$ BEGIN RAISE NOTICE 'hi'; END $$

--# group features
--@ F00 setup
CREATE TABLE f (id bigint PRIMARY KEY, name text, n int, price numeric, at timestamp, meta jsonb, tags text[], emb vector(3))
--! pg
CREATE EXTENSION IF NOT EXISTS vector; CREATE TABLE f (id bigint PRIMARY KEY, name text, n int, price numeric, at timestamp, meta jsonb, tags text[], emb vector(3))
--@ F01 setup
INSERT INTO f (id, name, n, price, at, meta, tags, emb) VALUES (1, 'ann', 10, 1.50, '2026-01-05 10:00:00', '{"a": 1, "b": {"c": "x"}, "l": ["p", "q"]}', '{red,blue}', '[1,0,0]'), (2, 'bob', 20, 2.25, '2026-02-10 11:30:00', '{"a": 2}', '{blue}', '[0,1,0]'), (3, 'cy', NULL, NULL, NULL, NULL, NULL, NULL)
--@ F02 feature
SELECT array_agg(name ORDER BY id) FROM f
--@ F03 feature
SELECT json_agg(name ORDER BY id) FROM f
--@ F04 feature volatile
SELECT jsonb_agg(n) FROM f
--@ F05 feature
SELECT json_build_object('id', id, 'name', name) FROM f ORDER BY id
--@ F06 feature
SELECT jsonb_build_object('id', id) FROM f ORDER BY id
--@ F07 feature
SELECT row_to_json(t) FROM (SELECT id, name FROM f ORDER BY id) t
--@ F08 feature
SELECT to_jsonb(name) FROM f ORDER BY id
--@ F09 feature
SELECT meta->>'a' FROM f ORDER BY id
--@ F10 feature
SELECT meta->'b' FROM f ORDER BY id
--@ F11 feature
SELECT meta#>>'{b,c}' FROM f ORDER BY id
--@ F12 feature
SELECT id FROM f WHERE meta @> '{"a": 1}'
--@ F13 feature
SELECT id FROM f WHERE meta ? 'b'
--@ F14 feature
SELECT id FROM f WHERE meta['a'] = '1'
--@ F15 feature
SELECT jsonb_set(meta, '{a}', '5') FROM f WHERE id = 1
--@ F16 feature
SELECT meta || '{"z": 1}'::jsonb FROM f WHERE id = 1
--@ F17 feature
SELECT meta - 'a' FROM f WHERE id = 1
--@ F18 feature
SELECT jsonb_typeof(meta) FROM f ORDER BY id
--@ F19 feature
SELECT id, k.key, k.value FROM f, jsonb_each(meta) k WHERE id = 2
--@ F20 feature
SELECT jsonb_object_keys(meta) FROM f WHERE id = 1 ORDER BY 1
--@ F21 feature
SELECT jsonb_array_elements_text(meta->'l') FROM f WHERE id = 1
--@ F22 feature
SELECT id FROM f WHERE id = ANY(ARRAY[1, 2]) ORDER BY id
--@ F23 feature
SELECT id FROM f WHERE 'red' = ANY(tags) ORDER BY id
--@ F24 feature
SELECT id FROM f WHERE id <> ALL(ARRAY[1, 2]) ORDER BY id
--@ F25 feature
SELECT id FROM f WHERE tags @> ARRAY['red'] ORDER BY id
--@ F26 feature
SELECT id FROM f WHERE tags && ARRAY['red', 'green'] ORDER BY id
--@ F27 feature
SELECT unnest(tags) FROM f WHERE id = 1
--@ F28 feature
SELECT t.x FROM unnest(ARRAY[1, 2, 3]) AS t(x)
--@ F29 feature
SELECT array_length(tags, 1), cardinality(tags) FROM f ORDER BY id
--@ F30 feature
SELECT tags[1] FROM f ORDER BY id
--@ F31 feature
SELECT array_to_string(tags, ',') FROM f ORDER BY id
--@ F32 feature
SELECT string_to_array('a,b', ',')
--@ F33 feature
SELECT string_agg(name, ',' ORDER BY name) FROM f
--@ F34 feature volatile
SELECT string_agg(name, ',') FROM f
--@ F35 feature
SELECT now() - interval '7 days' < now()
--@ F36 feature volatile
SELECT now()
--@ F37 feature volatile
SELECT CURRENT_TIMESTAMP
--@ F38 feature volatile
SELECT LOCALTIMESTAMP, current_date
--@ F39 feature
SELECT id FROM f WHERE at > now() - interval '3650 days' ORDER BY id
--@ F40 feature
SELECT id FROM f WHERE at > LOCALTIMESTAMP - interval '3650 days' ORDER BY id
--@ F41 feature
SELECT id FROM f WHERE at > current_date - interval '3650 days' ORDER BY id
--@ F42 feature
SELECT date_trunc('month', at) FROM f ORDER BY id
--@ F43 feature
SELECT EXTRACT(YEAR FROM at), date_part('month', at) FROM f ORDER BY id
--@ F44 feature
SELECT to_char(at, 'YYYY-MM-DD HH24:MI') FROM f ORDER BY id
--@ F45 feature
SELECT at::date, at::time FROM f ORDER BY id
--@ F46 feature
SELECT current_date - at::date FROM f WHERE id = 99
--@ F47 feature
SELECT make_interval(days => 3)
--@ F48 feature
SELECT age(timestamp '2026-03-01', at) FROM f WHERE id = 1
--@ F49 feature
SELECT '2026-03-01T10:00:00Z'::timestamptz
--@ F50 feature
SELECT id FROM f WHERE at >= '2026-01-01T00:00:00Z' ORDER BY id
--@ F51 feature
SELECT id FROM f WHERE at BETWEEN '2026-01-01' AND '2026-01-31' ORDER BY id
--@ F52 feature
SELECT DISTINCT ON (n > 0) n FROM f ORDER BY n > 0, n
--@ F53 feature
SELECT id FROM f WHERE (n, id) < (20, 5) ORDER BY id
--@ F54 feature
SELECT id FROM f ORDER BY id FETCH FIRST 2 ROWS ONLY
--@ F55 feature
SELECT count(*) FILTER (WHERE n > 10) FROM f
--@ F56 feature
SELECT sum(n) OVER (ORDER BY id ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM f
--@ F57 feature
SELECT ntile(2) OVER (ORDER BY id) FROM f
--@ F58 feature
SELECT id, count(*) OVER (), row_number() OVER w FROM f WINDOW w AS (ORDER BY id)
--@ F59 feature
SELECT name, rank() OVER (ORDER BY sum(n)) FROM f GROUP BY name ORDER BY name
--@ F60 feature
WITH RECURSIVE t(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM t WHERE x < 3) SELECT x FROM t
--@ F61 feature
SELECT * FROM generate_series(1, 3) g(x)
--@ F62 feature
SELECT d::date FROM generate_series('2026-01-01'::timestamp, '2026-01-03'::timestamp, interval '1 day') d
--@ F63 feature
SELECT f.id, x.m FROM f, LATERAL (SELECT f.n * 2 AS m) x ORDER BY f.id
--@ F64 feature
SELECT bool_or(n > 10), bool_and(n > 0) FROM f
--@ F65 feature
SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY n), stddev(n) FROM f
--@ F66 feature
SELECT round(avg(price), 2), round(2.5), ceil(1.2), floor(1.8), abs(-3), mod(7, 3), power(2, 10), sqrt(16) FROM f
--@ F67 feature
SELECT lower(name), upper(name), length(name), substr(name, 1, 2), substring(name FROM 1 FOR 2), position('o' IN name), strpos(name, 'o'), replace(name, 'o', '0'), trim('  x '), left(name, 1), right(name, 1), lpad(name, 5, '*'), initcap(name), reverse(name) FROM f ORDER BY id
--@ F68 feature
SELECT concat(name, '-', n), concat_ws(', ', name, n), format('%s=%s', name, n), name || '-' || n FROM f ORDER BY id
--@ F69 feature
SELECT split_part('a@b.com', '@', 2), regexp_replace('a1b2', '[0-9]', '', 'g'), starts_with(name, 'a'), left(md5(name), 6) FROM f WHERE id = 1
--@ F70 feature
SELECT id FROM f WHERE name ~* '^A'
--@ F71 feature
SELECT id FROM f WHERE name SIMILAR TO 'a%'
--@ F72 feature
SELECT coalesce(n, 0), nullif(n, 10), greatest(n, 15), least(n, 15) FROM f ORDER BY id
--@ F73 feature
SELECT n::text, '42'::int, price::int, CAST(id AS varchar), 1.5::numeric(10,1) FROM f ORDER BY id
--@ F74 feature
SELECT gen_random_uuid() IS NOT NULL
--@ F75 feature
SELECT 'a3bb189e-8bf9-3888-9912-ace4e6543002'::uuid
--@ F76 feature
SELECT to_tsvector('english', 'dark modes') @@ plainto_tsquery('english', 'mode')
--@ F77 feature
SELECT similarity('abc', 'abd')
--@ F78 feature
SELECT id, emb <=> '[1,0,0]' FROM f WHERE emb IS NOT NULL ORDER BY 2, 1
--@ F79 feature
SELECT id FROM f ORDER BY emb <=> '[1,0,0]'::vector LIMIT 2
--@ F80 feature
SELECT l2_distance(emb, '[1,0,0]'), cosine_distance(emb, '[1,0,0]') FROM f WHERE id = 1
--@ F81 feature
SELECT avg(emb) FROM f
--@ F82 feature
SELECT id FROM f ORDER BY n NULLS FIRST, id
--@ F83 feature
SELECT n FROM f ORDER BY n DESC NULLS LAST
--@ F84 feature
SELECT count(DISTINCT n), count(n), count(*) FROM f
--@ F85 feature
SELECT version() LIKE 'PostgreSQL%'
--@ F86 feature volatile
SELECT current_user, current_database(), current_schema(), current_schema, session_user
--@ F87 feature volatile own-value
SHOW server_version_num
--@ F88 feature
SHOW TIME ZONE
--@ F89 feature
SELECT set_config('app.user', 'x', false)
--@ F90 feature
SELECT pg_advisory_lock(1)
--@ F91 feature
SELECT nextval('f_id_seq')
--@ F92 feature
SELECT currval(pg_get_serial_sequence('f', 'id'))
--@ F93 feature
SELECT * FROM f WHERE id = 1 FOR UPDATE
--@ F94 feature
SELECT * FROM f WHERE id = 1 FOR SHARE
--@ F95 feature
EXPLAIN SELECT * FROM f WHERE id = 1
--@ F96 feature volatile
EXPLAIN ANALYZE SELECT * FROM f WHERE id = 1
--@ F97 feature
SELECT * FROM f NATURAL JOIN f g
--@ F98 feature
SELECT t.id FROM f AS t WHERE EXISTS (SELECT 1 FROM f u WHERE u.id = t.id AND u.n > 10) ORDER BY t.id
--@ F99 feature volatile
SELECT (SELECT array_agg(g.name) FROM f g) AS names
--@ F100 feature
SELECT ARRAY(SELECT name FROM f ORDER BY id)
--@ F101 feature
SELECT f FROM f WHERE id = 1
--@ F102 feature
SELECT 1 AS one WHERE NOT EXISTS (SELECT 1 FROM f WHERE id = 100)
--@ F103 feature
INSERT INTO f (id, name) VALUES (10, 'x') ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name || '!' RETURNING id, name
--@ F104 feature
INSERT INTO f (id, name) VALUES (10, 'x') ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name || '!' RETURNING id, name
--@ F105 feature
INSERT INTO f (id, name) VALUES (11, 'y') RETURNING *
--@ F106 feature
UPDATE f SET n = COALESCE(n, 0) + 1 WHERE id = 3 RETURNING id, n
--@ F107 feature
UPDATE f SET meta = '{"k": 1}' WHERE id = 3 RETURNING meta
--@ F108 feature
UPDATE f SET tags = array_append(tags, 'new') WHERE id = 2 RETURNING tags
--@ F109 feature
UPDATE f SET tags = tags || ARRAY['more'] WHERE id = 2 RETURNING tags
--@ F110 feature
UPDATE f SET at = now() WHERE id = 3
--@ F111 feature
INSERT INTO f (id, name, at) VALUES (12, 'z', '2026-03-01T10:00:00Z')
--@ F112 feature
INSERT INTO f (id, name, at) VALUES (13, 'z', '2026-03-01 10:00:00+09')
--@ F113 feature
INSERT INTO f (id, name, meta) VALUES (14, 'z', '[1, 2]')
--@ F114 feature
DELETE FROM f WHERE id = ANY(ARRAY[10, 11]) RETURNING id
--@ F115 feature
DELETE FROM f WHERE id IN (10, 11, 12, 13, 14) RETURNING id
--@ F116 param
SELECT name FROM f WHERE id = ?
--! param long 2
--@ F117 param
SELECT name FROM f WHERE id = ANY(?) ORDER BY id
--! param bigint-array 1,2
--@ F118 param
SELECT id FROM f WHERE name IN (?, ?) ORDER BY id
--! param string ann
--! param string bob
--@ F119 param
SELECT id FROM f ORDER BY id LIMIT ? OFFSET ?
--! param int 2
--! param int 1
--@ F120 param
SELECT id FROM f ORDER BY emb <=> ?::vector LIMIT 1
--! param string [0,1,0]
--@ F121 param
INSERT INTO f (id, name, meta) VALUES (?, ?, ?::jsonb) RETURNING id, name, meta
--! param long 20
--! param string param
--! param string {"a": 3}
--@ F122 param
INSERT INTO f (id, name, meta) VALUES (?, ?, ?) RETURNING id, meta
--! param long 21
--! param string param2
--! param jsonb {"a": 4}
--@ F123 param
SELECT id FROM f WHERE at > ? ORDER BY id
--! param timestamp 2026-01-31 00:00:00
--@ F124 param
SELECT id FROM f WHERE meta @> ?::jsonb
--! param string {"a": 1}
--@ F125 param
SELECT id FROM f WHERE name ILIKE '%' || ? || '%' ORDER BY id
--! param string AN
--@ F126 param
SELECT id FROM f WHERE ? = ANY(tags) ORDER BY id
--! param string red

--# group design
--@ D01 setup
CREATE TABLE person (id bigint PRIMARY KEY, name text)
--! pg
CREATE TABLE person (rid bigint GENERATED ALWAYS AS IDENTITY UNIQUE, id bigint PRIMARY KEY, name text)
--@ D02 setup
CREATE TABLE knows (source_id text NOT NULL REFERENCES person (rid) ON DELETE CASCADE, target_id text NOT NULL REFERENCES person (rid) ON DELETE CASCADE, since int)
--! pg
CREATE TABLE knows (source_id bigint NOT NULL REFERENCES person (rid) ON DELETE CASCADE, target_id bigint NOT NULL REFERENCES person (rid) ON DELETE CASCADE, since int)
--@ D03 setup
INSERT INTO person (id, name) VALUES (1, 'Ada'), (2, 'Bo'), (3, 'Cy')
--@ D04 design
INSERT INTO knows (source_id, target_id, since) VALUES (1, 2, 2022)
--@ D05 design
INSERT INTO knows (source_id, target_id, since) VALUES ('1', '2', 2022)
--@ D06 design
INSERT INTO knows (source_id, target_id, since) SELECT a.rid, b.rid, 2022 FROM person a, person b WHERE a.id = 1 AND b.id = 2
--@ D07 design
INSERT INTO knows (source_id, target_id, since) VALUES ((SELECT rid FROM person WHERE id = 2), (SELECT rid FROM person WHERE id = 3), 2023) RETURNING source_id, target_id
--@ D08 design
SELECT q.name FROM person p JOIN knows k ON k.source_id = p.id JOIN person q ON q.id = k.target_id
--@ D09 design
SELECT q.name FROM person p JOIN knows k ON k.source_id = p.rid JOIN person q ON q.rid = k.target_id ORDER BY q.name
--@ D10 design
SELECT * FROM knows ORDER BY since
--@ D11 design
SELECT rid, id, name FROM person ORDER BY id
--@ D12 design
SELECT * FROM person ORDER BY id
--@ D13 design
SELECT name FROM person WHERE rid = 1
--@ D14 design
SELECT name FROM person WHERE rid = '1'
--@ D15 design
SELECT source_id, count(*) FROM knows WHERE source_id IN (SELECT id FROM person) GROUP BY source_id
--@ D16 design
SELECT p.name FROM person p WHERE p.id IN (SELECT source_id FROM knows)
--@ D17 setup
CREATE TABLE tag (label text)
--! pg
CREATE TABLE tag (id bigint GENERATED ALWAYS AS IDENTITY, label text)
--@ D18 setup
INSERT INTO tag (label) VALUES ('t01'), ('t02'), ('t03'), ('t04'), ('t05'), ('t06'), ('t07'), ('t08'), ('t09'), ('t10'), ('t11'), ('t12'), ('t13'), ('t14'), ('t15'), ('t16'), ('t17'), ('t18'), ('t19'), ('t20'), ('t21'), ('t22'), ('t23'), ('t24'), ('t25'), ('t26'), ('t27'), ('t28'), ('t29'), ('t30')
--@ D19 design
SELECT id, label FROM tag ORDER BY id LIMIT 8
--@ D20 design
SELECT id, label FROM tag ORDER BY id DESC LIMIT 3
--@ D21 design
SELECT max(id), min(id) FROM tag
--@ D22 design
SELECT * FROM tag ORDER BY label LIMIT 2
--@ D23 design
INSERT INTO tag (id, label) VALUES (100, 'x')
--@ D24 design
SELECT label FROM tag WHERE id = 5
--@ D25 design
INSERT INTO tag (label) VALUES ('late') RETURNING id
--@ D26 setup
CREATE TABLE noted (id bigint, label text)
--@ D27 design
INSERT INTO noted (label) VALUES ('no id given') RETURNING id, label
--@ D30 design
CREATE VERTEX TYPE City
--! via-sql
--! pg
CREATE TABLE city (zip text, name text)
--@ D31 design
CREATE PROPERTY City.zip STRING
--! via-sql
--! pg
SELECT 1
--@ D32 design
INSERT INTO City SET name = 'Delft', zip = '2611'
--! via-sql
--! pg
INSERT INTO city (zip, name) VALUES ('2611', 'Delft')
--@ D33 design
SELECT name FROM City
--@ D34 design
SELECT * FROM City
--@ D35 design
INSERT INTO City (zip, name) VALUES ('1012', 'Amsterdam')
--@ D36 design
SELECT zip FROM "city" ORDER BY zip
--@ D40 design
CREATE DOCUMENT TYPE memo
--! via-sql
--! pg
CREATE TABLE person_ref (marker int)
--@ D41 design
CREATE PROPERTY memo.title STRING
--! via-sql
--! pg
CREATE TABLE memo (title text, author bigint REFERENCES person (rid))
--@ D42 design
CREATE PROPERTY memo.author LINK OF person
--! via-sql
--! pg
SELECT 1
--@ D43 design
INSERT INTO memo (title, author) VALUES ('hello', (SELECT rid FROM person WHERE id = 3))
--@ D44 design
DELETE FROM person WHERE id = 3
--@ D45 design
INSERT INTO person (id, name) VALUES (4, 'Dee') RETURNING rid, id, name
--@ D46 design
SELECT m.title, p.name FROM memo m LEFT JOIN person p ON p.rid = m.author
--@ D47 design
SELECT count(*) FROM knows
--@ D48 design
SELECT constraint_name, table_name, enforced FROM information_schema.table_constraints WHERE constraint_type = 'FOREIGN KEY' ORDER BY 1
--@ D50 design
UPDATE knows SET target_id = (SELECT rid FROM person WHERE id = 1)
--@ D51 design
SELECT column_name, data_type, is_nullable, column_default, is_identity FROM information_schema.columns WHERE table_name = 'person' ORDER BY ordinal_position
--@ D60 setup
CREATE TABLE acct (id bigint PRIMARY KEY, v text)
--@ D61 setup
INSERT INTO acct (id, v) VALUES (1, 'a')
--@ D62 savepoint
BEGIN
--@ D63 savepoint
INSERT INTO acct (id, v) VALUES (2, 'b')
--@ D64 savepoint
SAVEPOINT sp1
--@ D65 savepoint
INSERT INTO acct (id, v) VALUES (1, 'dup')
--@ D66 savepoint
ROLLBACK TO SAVEPOINT sp1
--@ D67 savepoint
INSERT INTO acct (id, v) VALUES (3, 'c')
--@ D68 savepoint
COMMIT
--@ D69 savepoint
SELECT id, v FROM acct ORDER BY id
--@ D70 savepoint
BEGIN
--@ D71 savepoint
SAVEPOINT sp2
--@ D72 savepoint
INSERT INTO acct (id, v) VALUES (4, 'd')
--@ D73 savepoint
ROLLBACK TO SAVEPOINT sp2
--@ D74 savepoint
COMMIT
--@ D75 savepoint
SELECT id, v FROM acct ORDER BY id

--# group followups
--@ G00 setup
CREATE TABLE t (id bigint PRIMARY KEY, name text, n int, at timestamp, meta jsonb, tags text[])
--@ G01 setup
INSERT INTO t (id, name, n, at, meta, tags) VALUES (1, 'ann', 10, '2026-01-05 10:00:00', '{"a": 1}', '{red,blue}'), (2, 'bob', 20, '2026-02-10 11:30:00', '{"a": 2}', '{blue}')
--@ G02 time volatile
SELECT now()
--@ G03 time volatile
SELECT CURRENT_TIMESTAMP
--@ G04 time volatile
SELECT LOCALTIMESTAMP
--@ G05 time volatile
SELECT current_date
--@ G06 time volatile
SELECT now() AS server_time
--@ G07 time volatile
SELECT clock_timestamp()
--@ G08 session volatile
SELECT current_database()
--@ G09 session volatile
SELECT current_schema()
--@ G10 session volatile
SELECT current_user
--@ G11 session volatile own-value
SELECT version()
--@ G12 session volatile
SELECT current_database(), count(*) FROM t
--@ G13 iso
INSERT INTO t (id, at) VALUES (10, '2026-03-01T10:00:00')
--@ G14 iso
INSERT INTO t (id, at) VALUES (11, '2026-03-01T10:00:00.000Z')
--@ G15 iso
INSERT INTO t (id, at) VALUES (12, '2026-03-01T10:00:00+00:00')
--@ G16 iso
INSERT INTO t (id, at) VALUES (13, '2026-03-01 10:00:00.123456')
--@ G17 iso
SELECT id FROM t WHERE at > '2026-01-31T00:00:00Z' ORDER BY id
--@ G20 json
SELECT jsonb_extract_path_text(meta, 'a') FROM t ORDER BY id
--@ G21 json
SELECT id, meta::text FROM t WHERE meta IS NOT NULL ORDER BY id
--@ G22 json
SELECT id FROM t WHERE meta::text LIKE '%"a"%' ORDER BY id
--@ G23 json
SELECT json_extract_path_text(meta::json, 'a') FROM t ORDER BY id
--@ G24 json
SELECT id, meta FROM t ORDER BY id
--@ G25 array
SELECT id FROM t WHERE array_position(tags, 'red') IS NOT NULL
--@ G26 array
SELECT id FROM t WHERE tags::text LIKE '%red%' ORDER BY id
--@ G27 array
SELECT id FROM t WHERE 'red' IN (SELECT unnest(tags))
--@ G28 array
SELECT id FROM t WHERE tags = '{blue}'
--@ G30 group
SELECT n > 10 AS big, count(*) FROM t GROUP BY big ORDER BY big
--@ G31 group
SELECT n > 10 AS big, count(*) FROM t GROUP BY 1 ORDER BY 1
--@ G32 group
SELECT n > 10 AS big, count(*) FROM t GROUP BY n > 10 ORDER BY big
--@ G33 group
SELECT id, name, count(*) FROM t GROUP BY id ORDER BY id
--@ G34 group
SELECT name, count(*) AS n FROM t GROUP BY name ORDER BY n DESC, name
--@ G40 exists
SELECT EXISTS (SELECT FROM t WHERE id = 1)
--@ G41 exists
SELECT EXISTS (SELECT 1 FROM t WHERE id = 1)
--@ G50 txn-ddl
BEGIN
--@ G51 txn-ddl
CREATE TABLE mig1 (id bigint PRIMARY KEY)
--@ G52 txn-ddl
ROLLBACK
--@ G53 txn-ddl
BEGIN
--@ G54 txn-ddl
CREATE INDEX t_name_idx ON t (name)
--@ G55 txn-ddl
ROLLBACK
--@ G56 txn-ddl
CREATE TABLE mig2 (id bigint PRIMARY KEY); CREATE TABLE mig3 (id bigint PRIMARY KEY)
--@ G57 txn-ddl
SELECT table_name FROM information_schema.tables WHERE table_name LIKE 'mig%' ORDER BY 1
--@ G60 set
SET statement_timeout = '5s'
--@ G61 set volatile
SHOW statement_timeout
--@ G62 set
SET TIME ZONE 'Asia/Seoul'
--@ G63 set
SHOW TIME ZONE
--@ G64 set
SET search_path TO no_such_schema
--@ G65 set
SELECT count(*) FROM t WHERE id < 3
--@ G66 set
SET search_path TO public
--@ G67 set
SET no_such_setting = 'x'
--@ G68 set
BEGIN READ ONLY
--@ G69 set
INSERT INTO t (id, name) VALUES (20, 'written in a read only transaction')
--@ G70 set
COMMIT
--@ G71 set
SELECT count(*) FROM t WHERE id = 20
--@ G72 set
SET default_transaction_read_only = on
--@ G73 set
INSERT INTO t (id, name) VALUES (21, 'written with default read only')
--@ G74 set
SET default_transaction_read_only = off
--@ G75 set
SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL SERIALIZABLE
--@ G76 set
BEGIN ISOLATION LEVEL REPEATABLE READ
--@ G77 set
ROLLBACK
--@ G78 set
SET CONSTRAINTS ALL DEFERRED
--@ G80 misc
LOCK TABLE t IN EXCLUSIVE MODE
--@ G81 misc
ANALYZE t
--@ G82 misc
VACUUM t
--@ G83 misc
PREPARE q AS SELECT name FROM t WHERE id = $1
--@ G84 misc
EXECUTE q(1)
--@ G85 misc
DEALLOCATE q
--@ G86 misc
GRANT SELECT ON t TO PUBLIC
--@ G87 misc
COPY t (id, name) TO STDOUT
--@ G88 misc
LISTEN events
--@ G89 misc
DISCARD ALL
--@ G90 rid setup
CREATE TABLE doc (title text)
--@ G91 rid setup
INSERT INTO doc (title) VALUES ('x'), ('y')
--@ G92 rid
SELECT title FROM doc WHERE id = 'abc'
--@ G93 rid
SELECT title FROM doc WHERE id = '#999:999'
--@ G94 rid
UPDATE doc SET title = 'z' WHERE id = '1'
--@ G95 rid
DELETE FROM doc WHERE id = '12'
--@ G96 rid
SELECT title FROM doc WHERE id = ANY(ARRAY['#1:0'])
--@ G97 rid
SELECT title FROM doc WHERE id::bigint = 1
--@ G100 hint setup
CREATE TABLE price (id bigint PRIMARY KEY, amount int)
--@ G101 hint setup
INSERT INTO price (id, amount) VALUES (1, 10)
--@ G102 hint
UPDATE price SET amont = 99 WHERE id = 1
--@ G103 hint setup
CREATE PROPERTY price.amont INTEGER
--! via-sql
--! pg
ALTER TABLE price ADD COLUMN amont integer
--@ G104 hint
UPDATE price SET amont = 99 WHERE id = 1
--@ G105 hint
SELECT * FROM price
--@ G110 error
SELECT * FROM t WHERE name = 'ann' AND n = 'ten'
--@ G111 error
SELECT nam, n FROM t
--@ G112 error
INSERT INTO t (id, n) VALUES (30, 'many')
--@ G113 error
INSERT INTO t (id, name) VALUES (1, 'dup')
--@ G114 fk setup
CREATE TABLE author (id bigint PRIMARY KEY, name text)
--@ G115 fk
CREATE TABLE book (id bigint PRIMARY KEY, author_id bigint NOT NULL REFERENCES author (id), title text)
--@ G116 fk
CREATE TABLE wrote (source_id bigint REFERENCES author (id), target_id bigint REFERENCES author (id))
--@ G117 fk
CREATE TABLE wrote2 (source_id text REFERENCES author (rid), target_id text REFERENCES author (rid))
--@ G118 identity
CREATE TABLE auto1 (name text)
--@ G119 identity
INSERT INTO auto1 (name) VALUES ('first') RETURNING id
--@ G120 identity
CREATE TABLE auto2 (id bigint PRIMARY KEY, name text)
--@ G121 identity
INSERT INTO auto2 (id, name) VALUES ((SELECT coalesce(max(id), 0) + 1 FROM auto2), 'first') RETURNING id
--@ G122 uuid
CREATE TABLE auto3 (id text PRIMARY KEY DEFAULT gen_random_uuid(), name text)
--@ G123 uuid
CREATE TABLE auto4 (id text PRIMARY KEY, name text)
--@ G124 uuid volatile
INSERT INTO auto4 (id, name) VALUES (gen_random_uuid()::text, 'first') RETURNING id

--# group followups2
--@ H00 setup
CREATE TABLE acc (id bigint PRIMARY KEY, amount int)
--@ H01 setup
INSERT INTO acc (id, amount) VALUES (1, 100)
--@ H02 refused-begin
BEGIN ISOLATION LEVEL SERIALIZABLE
--@ H03 refused-begin
UPDATE acc SET amount = 0 WHERE id = 1
--@ H04 refused-begin
ROLLBACK
--@ H05 refused-begin
SELECT amount FROM acc WHERE id = 1
--@ H10 timezone
SET TIME ZONE 'Asia/Seoul'
--@ H11 timezone volatile
SELECT date_part('hour', LOCALTIMESTAMP) AS local_hour
--@ H12 timezone
SET TIME ZONE 'UTC'
--@ H13 timezone volatile
SELECT date_part('hour', LOCALTIMESTAMP) AS local_hour
--@ H20 marker
{sql} CREATE PROPERTY acc.note STRING
--! pg
ALTER TABLE acc ADD COLUMN note text
--@ H21 marker
SELECT id, amount, note FROM acc
--@ H22 marker
{sql} ALTER TABLE acc ADD COLUMN extra text
--! pg
ALTER TABLE acc ADD COLUMN extra text
--@ H23 marker
{sql} DROP TYPE acc UNSAFE
--! pg
DROP TABLE acc
--@ H24 marker
SELECT count(*) FROM acc
--@ H30 setup
CREATE TABLE js (id bigint PRIMARY KEY, meta jsonb)
--@ H31 setup
INSERT INTO js (id, meta) VALUES (1, '{"a": 1}')
--@ H32 json
SELECT id FROM js WHERE meta = '{"a": 1}'
--@ H33 json
SELECT id, meta FROM js
--# group tasks
-- Memory tasks of an agent: schema setup and migration, upserts, soft deletes, time windows, string and date functions,
-- JSON, pagination, transactions with errors and retries, and introspection. An LLM wrote them for fork issue #248.
-- The second tag of a statement names its task.
--@ K001 schema migration
CREATE TABLE IF NOT EXISTS schema_migrations (version text PRIMARY KEY, applied_at timestamptz NOT NULL DEFAULT now())
--@ K002 write migration
INSERT INTO schema_migrations (version) VALUES ('001_init') ON CONFLICT (version) DO NOTHING
--@ K003 write migration
INSERT INTO schema_migrations (version) VALUES ('001_init') ON CONFLICT ON CONSTRAINT schema_migrations_pkey DO NOTHING
--@ K004 read migration
SELECT version FROM schema_migrations ORDER BY version
--@ K005 read migration
SELECT EXISTS (SELECT 1 FROM schema_migrations WHERE version = '001_init') AS applied
--@ K006 schema migration
CREATE TABLE IF NOT EXISTS memories (
    id BIGSERIAL PRIMARY KEY,
    user_id TEXT NOT NULL,
    kind TEXT NOT NULL DEFAULT 'note',
    content TEXT NOT NULL,
    metadata JSONB NOT NULL DEFAULT '{}',
    importance SMALLINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at TIMESTAMPTZ
)
--@ K007 schema migration
CREATE UNIQUE INDEX IF NOT EXISTS memories_live_content ON memories (user_id, content) WHERE deleted_at IS NULL
--@ K008 schema migration
CREATE INDEX IF NOT EXISTS memories_user_created ON memories (user_id, created_at DESC)
--@ K009 schema migration
CREATE INDEX IF NOT EXISTS memories_lower_content ON memories (lower(content))
--@ K010 schema migration
CREATE INDEX CONCURRENTLY IF NOT EXISTS memories_kind ON memories (kind)
--@ K011 schema migration
ALTER TABLE memories ADD COLUMN IF NOT EXISTS origin TEXT
--@ K012 schema migration
ALTER TABLE memories ADD COLUMN IF NOT EXISTS expires_at timestamptz, ADD COLUMN IF NOT EXISTS access_count integer NOT NULL DEFAULT 0
--@ K013 schema migration
ALTER TABLE memories ADD CONSTRAINT memories_importance_check CHECK (importance BETWEEN 0 AND 10)
--@ K014 schema migration
DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name = 'memories' AND column_name = 'pinned') THEN ALTER TABLE memories ADD COLUMN pinned boolean NOT NULL DEFAULT false; END IF; END $$
--@ K015 schema migration
CREATE TYPE memory_kind AS ENUM ('note', 'preference', 'fact')
--@ K016 schema migration
CREATE OR REPLACE FUNCTION touch_updated_at() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN NEW.updated_at = now(); RETURN NEW; END $$
--@ K017 schema migration
CREATE TRIGGER memories_touch BEFORE UPDATE ON memories FOR EACH ROW EXECUTE FUNCTION touch_updated_at()
--@ K018 schema migration
COMMENT ON TABLE memories IS 'long-term memory of the agent'
--@ K019 schema migration
CREATE VIEW live_memories AS SELECT * FROM memories WHERE deleted_at IS NULL
--@ K020 schema migration
CREATE TABLE IF NOT EXISTS memory_tags (memory_id bigint NOT NULL REFERENCES memories(id) ON DELETE CASCADE, tag text NOT NULL, PRIMARY KEY (memory_id, tag))
--@ K021 schema migration
CREATE TABLE IF NOT EXISTS sessions (id uuid PRIMARY KEY DEFAULT gen_random_uuid(), user_id text NOT NULL, started_at timestamptz NOT NULL DEFAULT now(), ended_at timestamptz, summary text, tags text[] NOT NULL DEFAULT '{}')
--@ K022 schema migration
DROP INDEX IF EXISTS memories_lower_content
--@ K023 read migration
SELECT to_regclass('public.memories') IS NOT NULL AS has_table
--@ K024 discovery migration
SELECT column_name, data_type FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'schema_migrations' ORDER BY ordinal_position
--@ K030 write upsert
INSERT INTO memories (user_id, kind, content, metadata, importance, created_at, updated_at) VALUES
    ('u1', 'preference', 'prefers dark mode', '{"source": "chat", "topics": ["ui", "theme"], "score": 0.9}', 3, '2026-02-20 09:00:00+00', '2026-02-20 09:00:00+00'),
    ('u1', 'fact', 'lives in Berlin', '{"source": "profile", "topics": ["location"]}', 2, '2026-02-27 18:30:00+00', '2026-02-27 18:30:00+00'),
    ('u1', 'event', 'met Bob at the conference', '{"source": "chat", "topics": ["people"]}', 1, '2026-03-01 11:15:00+00', '2026-03-01 11:15:00+00'),
    ('u2', 'note', 'likes strong coffee', '{"source": "chat", "topics": ["food"], "score": 0.4}', 1, '2026-01-15 07:45:00+00', '2026-01-15 07:45:00+00'),
    ('u2', 'fact', 'works at Acme', '{"source": "import", "topics": []}', 5, '2025-01-10 12:00:00+00', '2025-01-10 12:00:00+00')
RETURNING id, user_id
--@ K031 write upsert
INSERT INTO memory_tags (memory_id, tag) VALUES (1, 'ui'), (1, 'theme'), (2, 'location') ON CONFLICT DO NOTHING
--@ K032 write upsert
INSERT INTO memory_tags (memory_id, tag) SELECT id, kind FROM memories ON CONFLICT (memory_id, tag) DO NOTHING
--@ K033 upsert
INSERT INTO memories (user_id, kind, content) VALUES ('u1', 'fact', 'lives in Berlin') ON CONFLICT (user_id, content) WHERE deleted_at IS NULL DO UPDATE SET importance = memories.importance + 1, updated_at = now() RETURNING id, importance
--@ K034 upsert
INSERT INTO sessions (id, user_id, summary) VALUES ('aaaaaaaa-0000-0000-0000-000000000001', 'u1', 'first') ON CONFLICT (id) DO UPDATE SET summary = EXCLUDED.summary RETURNING id, summary, (xmax = 0) AS inserted
--@ K035 upsert
INSERT INTO sessions (id, user_id, summary) VALUES ('aaaaaaaa-0000-0000-0000-000000000001', 'u1', 'second') ON CONFLICT (id) DO UPDATE SET summary = concat_ws('; ', sessions.summary, EXCLUDED.summary) RETURNING summary
--@ K036 upsert
INSERT INTO sessions (id, user_id, summary) VALUES ('aaaaaaaa-0000-0000-0000-000000000001', 'u1', 'third') ON CONFLICT (id) DO UPDATE SET summary = COALESCE(EXCLUDED.summary, sessions.summary) WHERE sessions.summary IS DISTINCT FROM EXCLUDED.summary RETURNING summary
--@ K037 upsert
MERGE INTO memory_tags t USING (VALUES (1, 'ui')) AS s(memory_id, tag) ON t.memory_id = s.memory_id AND t.tag = s.tag WHEN NOT MATCHED THEN INSERT (memory_id, tag) VALUES (s.memory_id, s.tag)
--@ K038 upsert
WITH existing AS (SELECT id FROM memories WHERE user_id = 'u1' AND content = 'lives in Berlin'), added AS (INSERT INTO memories (user_id, content) SELECT 'u1', 'lives in Berlin' WHERE NOT EXISTS (SELECT 1 FROM existing) RETURNING id) SELECT id FROM existing UNION ALL SELECT id FROM added
--@ K040 read time
SELECT content FROM memories WHERE created_at >= timestamptz '2026-03-01' - interval '7 days' ORDER BY created_at
--@ K041 read time
SELECT content FROM memories WHERE created_at BETWEEN '2026-02-01' AND '2026-03-01' ORDER BY created_at
--@ K042 read time
SELECT content FROM memories WHERE created_at > now() - interval '100 years' ORDER BY id
--@ K043 read time
SELECT content FROM memories WHERE created_at > now() - make_interval(days => 36500) ORDER BY id
--@ K044 read time
SELECT content FROM memories WHERE created_at > now() - 36500 * interval '1 day' ORDER BY id
--@ K045 read time
SELECT content FROM memories WHERE created_at > now() - ?::interval ORDER BY id
--! param string 36500 days
--@ K046 read time
SELECT content FROM memories WHERE created_at > now() - (? || ' days')::interval ORDER BY id
--! param string 36500
--@ K047 read time
SELECT content FROM memories WHERE created_at > ?::timestamptz ORDER BY id
--! param string 2026-02-01T00:00:00Z
--@ K048 read time
SELECT date_trunc('month', created_at) AS month, count(*) FROM memories GROUP BY 1 ORDER BY 1
--@ K049 read time
SELECT date_trunc('week', created_at)::date AS week, count(*) FROM memories GROUP BY week ORDER BY week
--@ K050 read time
SELECT created_at::date AS day, count(*) FROM memories GROUP BY day ORDER BY day
--@ K051 read time
SELECT to_char(created_at, 'YYYY-MM-DD HH24:MI') AS at, content FROM memories ORDER BY created_at
--@ K052 read time
SELECT to_char(created_at, 'Mon DD, YYYY') AS day FROM memories ORDER BY id
--@ K053 read time
SELECT extract(year FROM created_at) AS y, count(*) FROM memories GROUP BY y ORDER BY y
--@ K054 read time
SELECT id, extract(epoch FROM (timestamptz '2026-04-01' - created_at)) / 86400 AS age_days FROM memories ORDER BY id
--@ K055 read time
SELECT id, round((importance * exp(-extract(epoch FROM (timestamptz '2026-04-01' - created_at)) / (86400 * 30)))::numeric, 4) AS score FROM memories ORDER BY score DESC, id
--@ K056 read time
SELECT id, age(timestamptz '2026-04-01', created_at) AS age FROM memories ORDER BY id
--@ K057 read time
SELECT id, date_part('hour', created_at) AS hour FROM memories ORDER BY id
--@ K058 read time
SELECT date_bin('1 day', created_at, timestamptz '2001-01-01') AS bucket, count(*) FROM memories GROUP BY bucket ORDER BY bucket
--@ K059 read time
SELECT d::date AS day, count(m.id) AS n FROM generate_series(date '2026-02-26', date '2026-03-02', interval '1 day') d LEFT JOIN memories m ON m.created_at::date = d::date GROUP BY d ORDER BY d
--@ K060 read time
SELECT user_id, max(created_at) AS last_seen FROM memories GROUP BY user_id HAVING max(created_at) < now() - interval '1 day' ORDER BY user_id
--@ K061 read time
SELECT id FROM memories WHERE created_at AT TIME ZONE 'Europe/Berlin' >= '2026-03-01' ORDER BY id
--@ K062 read time volatile
SELECT now() - created_at AS age, current_date - created_at::date AS days FROM memories ORDER BY id
--@ K063 read time
SELECT id, created_at + interval '90 days' AS expires FROM memories ORDER BY id
--@ K064 read time
SELECT id, EXTRACT(DOW FROM created_at) AS weekday, EXTRACT(WEEK FROM created_at) AS week FROM memories ORDER BY id
--@ K065 write time
UPDATE memories SET expires_at = created_at + interval '90 days' WHERE kind = 'note' RETURNING id, expires_at
--@ K066 write time
UPDATE memories SET expires_at = now() + make_interval(secs => ?) WHERE id = ? RETURNING id
--! param int 3600
--! param long 4
--@ K067 read time
SELECT to_timestamp(1767225600) AS at, extract(epoch FROM timestamptz '2026-01-01')::bigint AS seconds
--@ K068 read time
SELECT id FROM memories WHERE created_at >= date_trunc('day', now()) ORDER BY id
--@ K080 read soft-delete
SELECT id, content FROM memories WHERE user_id = 'u1' AND deleted_at IS NULL ORDER BY importance DESC, created_at DESC LIMIT 5
--@ K081 write soft-delete
UPDATE memories SET deleted_at = now(), updated_at = now() WHERE id = 4 AND deleted_at IS NULL RETURNING id
--@ K082 write soft-delete
UPDATE memories SET deleted_at = now() WHERE id = 4 AND deleted_at IS NULL
--@ K083 read soft-delete
SELECT count(*) FILTER (WHERE deleted_at IS NULL) AS live, count(*) FILTER (WHERE deleted_at IS NOT NULL) AS deleted FROM memories
--@ K084 read soft-delete
SELECT id, deleted_at IS NOT NULL AS is_deleted FROM memories ORDER BY id
--@ K085 read soft-delete
SELECT id, content FROM live_memories WHERE user_id = 'u2' ORDER BY id
--@ K086 write soft-delete
UPDATE memories SET deleted_at = NULL, updated_at = now() WHERE id = 4 RETURNING id, deleted_at
--@ K087 write soft-delete
UPDATE memories SET deleted_at = now() WHERE user_id = ? AND id = ANY(?) RETURNING id
--! param string u2
--! param bigint-array 4,5
--@ K088 write soft-delete
WITH gone AS (UPDATE memories SET deleted_at = NULL WHERE deleted_at IS NOT NULL RETURNING id) SELECT count(*) AS restored FROM gone
--@ K089 write soft-delete
DELETE FROM memories WHERE deleted_at < now() - interval '30 days'
--@ K090 read soft-delete
SELECT m.id, t.tag FROM memories m LEFT JOIN memory_tags t ON t.memory_id = m.id AND t.tag <> 'ui' WHERE m.deleted_at IS NULL ORDER BY m.id, t.tag
--@ K100 read string
SELECT id, lower(content) AS lower, upper(user_id) AS upper FROM memories ORDER BY id
--@ K101 read string
SELECT user_id || ': ' || content AS line FROM memories ORDER BY id
--@ K102 read string
SELECT concat(user_id, '/', kind, '/', importance) AS k FROM memories ORDER BY id
--@ K103 read string
SELECT concat_ws(' | ', user_id, kind, content) AS line FROM memories ORDER BY id
--@ K104 read string
SELECT format('%s remembers: %s', user_id, content) AS line FROM memories ORDER BY id
--@ K105 read string
SELECT left(content, 10) AS preview, right(content, 5) AS tail, length(content) AS n FROM memories ORDER BY id
--@ K106 read string
SELECT substring(content FROM 1 FOR 5) AS a, substr(content, 3, 4) AS b, substring(content, 2) AS c FROM memories ORDER BY id
--@ K107 read string
SELECT id, position('in' IN content) AS p, strpos(content, 'in') AS s FROM memories ORDER BY id
--@ K108 read string
SELECT split_part(content, ' ', 1) AS word FROM memories ORDER BY id
--@ K109 read string
SELECT trim(both ' ' FROM '  padded  ') AS a, btrim('xxyxx', 'x') AS b, ltrim('  a') AS c, rtrim('a  ') AS d
--@ K110 read string
SELECT lpad(id::text, 5, '0') AS code, rpad(kind, 10, '.') AS k FROM memories ORDER BY id
--@ K111 read string
SELECT initcap(content) AS title, replace(content, 'Berlin', 'Munich') AS moved FROM memories ORDER BY id
--@ K112 read string
SELECT regexp_replace(content, '\s+', '_', 'g') AS slug FROM memories ORDER BY id
--@ K113 read string
SELECT id FROM memories WHERE content ~* 'berlin|coffee' ORDER BY id
--@ K114 read string
SELECT id FROM memories WHERE content ILIKE ANY (ARRAY['%berlin%', '%coffee%']) ORDER BY id
--@ K115 read string
SELECT id FROM memories WHERE content ILIKE '%' || ? || '%' ORDER BY id
--! param string dark
--@ K116 read string
SELECT id, regexp_split_to_array(content, '\s+') AS words FROM memories ORDER BY id
--@ K117 read string
SELECT string_to_array('a,b,c', ',') AS parts, array_to_string(ARRAY['a', 'b'], ', ') AS joined
--@ K118 read string
SELECT id FROM memories WHERE starts_with(content, 'lives') ORDER BY id
--@ K119 read string
SELECT id, md5(content) AS digest FROM memories ORDER BY id
--@ K120 read string
SELECT id FROM memories WHERE to_tsvector('english', content) @@ websearch_to_tsquery('english', 'dark mode') ORDER BY id
--@ K121 read string
SELECT id, ts_rank(to_tsvector('english', content), plainto_tsquery('english', 'coffee')) AS rank FROM memories ORDER BY rank DESC, id LIMIT 3
--@ K122 read string
SELECT repeat('-', 10) AS line, reverse('abc') AS r, chr(65) AS c, ascii('A') AS a
--@ K123 read string
SELECT id, (regexp_match(content, '(\w+) at (\w+)'))[2] AS place FROM memories ORDER BY id
--@ K124 read string
SELECT char_length(content) AS c, octet_length(content) AS o, translate(content, 'el', 'ip') AS t FROM memories ORDER BY id
--@ K125 read string
SELECT to_char(1234567.891, 'FM9,999,999.00') AS money, to_char(42, 'FM00000') AS code
--@ K126 read string
SELECT id, content FROM memories WHERE lower(content) LIKE lower(?) ORDER BY id
--! param string %acme%
--@ K127 read string
SELECT string_agg(DISTINCT kind, ', ' ORDER BY kind) AS kinds FROM memories
--@ K128 read string
SELECT id, greatest(importance, 2) AS g, least(length(content), 12) AS l, nullif(kind, 'note') AS k FROM memories ORDER BY id
--@ K140 read json
SELECT metadata->>'source' AS source, count(*) FROM memories GROUP BY 1 ORDER BY 1
--@ K141 read json
SELECT id, metadata->'topics' AS topics, metadata->'topics'->>0 AS first FROM memories ORDER BY id
--@ K142 read json
SELECT id FROM memories WHERE metadata->'topics' ? 'ui' ORDER BY id
--@ K143 read json
SELECT id FROM memories WHERE metadata ?| ARRAY['score', 'rank'] ORDER BY id
--@ K144 read json
SELECT id FROM memories WHERE metadata ?& ARRAY['source', 'topics'] ORDER BY id
--@ K145 read json
SELECT id FROM memories WHERE metadata @> ?::jsonb ORDER BY id
--! param string {"source": "chat"}
--@ K146 read json
SELECT id FROM memories WHERE metadata->>? = ? ORDER BY id
--! param string source
--! param string chat
--@ K147 read json
SELECT id FROM memories WHERE (metadata->>'score')::numeric > 0.5 ORDER BY id
--@ K148 read json
SELECT id, jsonb_typeof(metadata->'topics') AS t, jsonb_array_length(coalesce(metadata->'topics', '[]'::jsonb)) AS n FROM memories ORDER BY id
--@ K149 read json
SELECT t.topic, count(*) FROM memories m, jsonb_array_elements_text(m.metadata->'topics') AS t(topic) GROUP BY t.topic ORDER BY count(*) DESC, t.topic
--@ K150 read json
SELECT elem FROM memories, jsonb_array_elements(metadata->'topics') AS elem WHERE id = 1
--@ K151 write json
UPDATE memories SET metadata = jsonb_set(metadata, '{reviewed}', 'true', true) WHERE id = 1 RETURNING metadata
--@ K152 write json
UPDATE memories SET metadata = metadata || jsonb_build_object('seen_at', '2026-03-01') WHERE id = 1 RETURNING metadata->>'seen_at' AS seen
--@ K153 write json
UPDATE memories SET metadata = jsonb_set(metadata, '{topics}', (metadata->'topics') || '"new"'::jsonb) WHERE id = 1 RETURNING metadata->'topics' AS topics
--@ K154 write json
UPDATE memories SET metadata = metadata #- '{topics,0}' WHERE id = 1 RETURNING metadata->'topics' AS topics
--@ K155 write json
UPDATE memories SET metadata['reviewed'] = 'false' WHERE id = 1 RETURNING metadata->>'reviewed' AS reviewed
--@ K156 read json
SELECT id, metadata['source'] AS source FROM memories ORDER BY id
--@ K157 read json
SELECT jsonb_strip_nulls('{"a": 1, "b": null}'::jsonb) AS doc
--@ K158 read json
SELECT to_jsonb(m) AS doc FROM (SELECT id, user_id, kind FROM memories ORDER BY id LIMIT 2) m
--@ K159 read json
SELECT user_id, jsonb_agg(jsonb_build_object('id', id, 'content', content) ORDER BY id) AS items FROM memories GROUP BY user_id ORDER BY user_id
--@ K160 read json
SELECT coalesce(json_agg(row_to_json(m) ORDER BY m.id), '[]') AS items FROM (SELECT id, content FROM memories WHERE user_id = 'nobody') m
--@ K161 read json
SELECT jsonb_path_query(metadata, '$.topics[*]') AS topic FROM memories WHERE id = 2
--@ K162 read json
SELECT id FROM memories WHERE metadata @? '$.score ? (@ > 0.5)' ORDER BY id
--@ K163 read json
SELECT id FROM memories WHERE jsonb_path_exists(metadata, '$.topics[*] ? (@ == "food")') ORDER BY id
--@ K164 read json
SELECT jsonb_pretty(metadata) AS text FROM memories WHERE id = 2
--@ K165 read json
SELECT e.key, e.value FROM memories m, jsonb_each(m.metadata) AS e WHERE m.id = 2 ORDER BY e.key
--@ K166 read json
SELECT id, json_build_object('id', id, 'tags', ARRAY(SELECT tag FROM memory_tags t WHERE t.memory_id = memories.id ORDER BY tag)) AS doc FROM memories WHERE id <= 2 ORDER BY id
--@ K167 read json
SELECT id FROM memories WHERE metadata->'topics' @> '["ui"]' ORDER BY id
--@ K168 read json
SELECT metadata#>>'{topics,0}' AS first, metadata->'topics'->-1 AS last FROM memories WHERE id = 2
--@ K169 read json
SELECT id, metadata - 'topics' - 'score' AS rest FROM memories ORDER BY id
--@ K180 read pagination
SELECT id, content FROM memories WHERE user_id = ? AND deleted_at IS NULL ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
--! param string u1
--! param int 2
--! param int 0
--@ K181 read pagination
SELECT count(*) AS total FROM memories WHERE user_id = ? AND deleted_at IS NULL
--! param string u1
--@ K182 read pagination
SELECT id, content FROM memories WHERE (created_at, id) < (?::timestamptz, ?) ORDER BY created_at DESC, id DESC LIMIT 2
--! param string 2026-02-27 18:30:00+00
--! param long 100
--@ K183 read pagination
SELECT id, content, count(*) OVER () AS total_count FROM memories WHERE deleted_at IS NULL ORDER BY id LIMIT 2 OFFSET 1
--@ K184 read pagination
SELECT id, content FROM (SELECT id, content, row_number() OVER (ORDER BY id) AS rn FROM memories) t WHERE rn BETWEEN 3 AND 4 ORDER BY rn
--@ K185 read pagination
SELECT id FROM memories ORDER BY deleted_at DESC NULLS LAST, id LIMIT 3
--@ K186 read pagination
SELECT id FROM memories ORDER BY id LIMIT ALL OFFSET 3
--@ K187 read pagination
SELECT id FROM memories WHERE id > ? ORDER BY id LIMIT ?
--! param long 2
--! param int 2
--@ K188 read pagination volatile
SELECT id FROM memories ORDER BY random() LIMIT 2
--@ K189 read pagination
WITH page AS (SELECT id, content FROM memories ORDER BY id LIMIT 2) SELECT (SELECT count(*) FROM memories) AS total, json_agg(page ORDER BY page.id) AS items FROM page
--@ K200 transaction errors
BEGIN
--@ K201 write errors
INSERT INTO memories (user_id, content) VALUES ('u3', 'temporary one')
--@ K202 write errors
INSERT INTO memories (user_id, content) VALUES ('u3', NULL)
--@ K203 read errors
SELECT 1 AS one
--@ K204 transaction errors
ROLLBACK
--@ K205 read errors
SELECT count(*) AS n FROM memories WHERE user_id = 'u3'
--@ K206 write errors
INSERT INTO memory_tags (memory_id, tag) VALUES (999999, 'x')
--@ K207 write errors
INSERT INTO memory_tags (memory_id, tag) VALUES (1, 'ui')
--@ K208 write errors
INSERT INTO memories (user_id, content) VALUES ('u1', 'prefers dark mode')
--@ K209 write errors
UPDATE memories SET importance = 99 WHERE id = 1
--@ K210 read errors
SELECT content::int FROM memories WHERE id = 1
--@ K211 transaction retry
BEGIN ISOLATION LEVEL REPEATABLE READ
--@ K212 read retry
SELECT importance FROM memories WHERE id = 1 FOR UPDATE
--@ K213 write retry
UPDATE memories SET access_count = access_count + 1 WHERE id = 1
--@ K214 transaction retry
COMMIT
--@ K215 transaction retry
BEGIN
--@ K216 read retry
SELECT id FROM memories WHERE deleted_at IS NULL ORDER BY id FOR UPDATE SKIP LOCKED LIMIT 1
--@ K217 read retry
SELECT pg_advisory_xact_lock(hashtext('u1'))
--@ K218 read retry
SELECT pg_try_advisory_xact_lock(?) AS locked
--! param long 42
--@ K219 transaction retry
SET LOCAL lock_timeout = '2s'
--@ K220 transaction retry
SET LOCAL statement_timeout = '5s'
--@ K221 read retry
SELECT id FROM memories WHERE id = 1 FOR NO KEY UPDATE NOWAIT
--@ K222 transaction retry
COMMIT
--@ K223 transaction retry
SET statement_timeout = '10s'
--@ K224 transaction retry
SET idle_in_transaction_session_timeout = '60s'
--@ K225 transaction retry
SET lock_timeout = '5s'
--@ K226 transaction retry
SET application_name = 'memory-agent'
--@ K227 read retry
SELECT pg_try_advisory_lock(42) AS locked
--@ K228 read retry
SELECT pg_advisory_unlock(42) AS unlocked
--@ K229 transaction savepoint
BEGIN
--@ K230 transaction savepoint
SAVEPOINT before_tag
--@ K231 write savepoint
INSERT INTO memory_tags (memory_id, tag) VALUES (1, 'ui')
--@ K232 transaction savepoint
ROLLBACK TO SAVEPOINT before_tag
--@ K233 write savepoint
INSERT INTO memory_tags (memory_id, tag) VALUES (1, 'dark')
--@ K234 transaction savepoint
RELEASE SAVEPOINT before_tag
--@ K235 transaction savepoint
COMMIT
--@ K236 read savepoint
SELECT tag FROM memory_tags WHERE memory_id = 1 ORDER BY tag
--@ K237 transaction cursor
BEGIN
--@ K238 read cursor
DECLARE mem_cursor CURSOR FOR SELECT id FROM memories ORDER BY id
--@ K239 read cursor
FETCH 2 FROM mem_cursor
--@ K240 read cursor
CLOSE mem_cursor
--@ K241 transaction cursor
COMMIT
--@ K242 transaction retry
BEGIN
--@ K243 transaction retry
SET TRANSACTION ISOLATION LEVEL READ COMMITTED
--@ K244 transaction retry
LOCK TABLE memories IN SHARE ROW EXCLUSIVE MODE
--@ K245 transaction retry
END
--@ K246 read retry
SHOW transaction_isolation
--@ K247 read retry volatile
SELECT txid_current() AS tx
--@ K260 discovery introspection
SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE' AND table_name <> 'live_memories' ORDER BY table_name
--@ K261 discovery introspection
SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'memories') AS found
--@ K262 discovery introspection
SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'memory_tags' ORDER BY indexname
--@ K263 discovery introspection volatile
SELECT pg_size_pretty(pg_total_relation_size('memories')) AS size
--@ K264 discovery introspection volatile
SELECT reltuples::bigint AS estimate FROM pg_class WHERE relname = 'memories'
--@ K265 discovery introspection
SELECT obj_description('memories'::regclass) AS comment
--@ K266 read introspection volatile own-value
SELECT current_database() AS db, current_schema() AS schema, current_user AS name
--@ K267 discovery introspection
SELECT 1 AS found FROM pg_database WHERE datname = current_database()
--@ K268 read introspection
SELECT set_config('app.user_id', 'u1', false) AS value
--@ K269 read introspection
SELECT current_setting('app.user_id', true) AS value
--@ K270 read introspection volatile
SELECT current_setting('server_version_num')::int >= 150000 AS recent
--@ K271 read introspection
SELECT extname FROM pg_extension WHERE extname = 'vector'
--@ K272 discovery introspection
SELECT c.column_name, c.is_nullable, c.column_default IS NOT NULL AS has_default FROM information_schema.columns c WHERE c.table_name = 'memory_tags' ORDER BY c.ordinal_position
--@ K273 discovery introspection
SELECT tc.constraint_type, kcu.column_name FROM information_schema.table_constraints tc JOIN information_schema.key_column_usage kcu USING (constraint_schema, constraint_name) WHERE tc.table_name = 'memory_tags' ORDER BY tc.constraint_type, kcu.column_name
--@ K274 discovery introspection
SELECT to_regclass('memory_tags')::text AS name, to_regclass('missing') IS NULL AS missing
--@ K280 schema maintenance
VACUUM ANALYZE memories
--@ K281 schema maintenance
ANALYZE memories
--@ K282 read maintenance volatile
EXPLAIN ANALYZE SELECT * FROM memories WHERE user_id = 'u1'
--@ K283 write maintenance
TRUNCATE TABLE memory_tags
--@ K284 read maintenance
SELECT count(*) AS n FROM memory_tags
--@ K285 write maintenance
TRUNCATE memories RESTART IDENTITY CASCADE
--@ K286 read maintenance
SELECT count(*) AS n FROM memories
--# group tools
-- What common Python libraries send, taken from the statement log of PostgreSQL 18 while each ran a memory task:
-- SQLAlchemy 2.1.9, Alembic 1.20.1, pandas 3.1.1, psycopg 3.3.9, pgvector 0.3.6, asyncpg 0.32.0,
-- langgraph-checkpoint-postgres 3.2.1, and langchain-postgres 0.0.19. $n is written as the ? of JDBC.
--@ L01 connect volatile own-value
select pg_catalog.version()
--@ L02 connect
select current_schema()
--@ L03 connect
show transaction isolation level
--@ L04 connect
show standard_conforming_strings
--@ L05 connect volatile
SELECT
    typname AS name, oid, typarray AS array_oid,
    oid::regtype::text AS regtype, typdelim AS delimiter
FROM pg_type t
WHERE t.oid = to_regtype(?)
ORDER BY t.oid
--! param string vector
--@ L06 connect volatile
SELECT
    t.oid,
    t.typelem     AS elemtype,
    t.typtype     AS kind
FROM
    pg_catalog.pg_type AS t
    INNER JOIN pg_catalog.pg_namespace ns ON (ns.oid = t.typnamespace)
WHERE
    t.typname = ? AND ns.nspname = ?
--! param string jsonb
--! param string pg_catalog
--@ L07 introspection
SELECT pg_catalog.pg_class.relname
FROM pg_catalog.pg_class JOIN pg_catalog.pg_namespace ON pg_catalog.pg_namespace.oid = pg_catalog.pg_class.relnamespace
WHERE pg_catalog.pg_class.relname IN (?::VARCHAR) AND pg_catalog.pg_class.relkind = ANY (ARRAY[?::VARCHAR, ?::VARCHAR, ?::VARCHAR, ?::VARCHAR, ?::VARCHAR]) AND pg_catalog.pg_table_is_visible(pg_catalog.pg_class.oid) AND pg_catalog.pg_namespace.nspname != ?::VARCHAR
--! param string memories
--! param string r
--! param string p
--! param string f
--! param string v
--! param string m
--! param string pg_catalog
--@ L08 schema
CREATE TABLE memories (
	id BIGSERIAL NOT NULL,
	user_id VARCHAR(64) NOT NULL,
	content TEXT NOT NULL,
	meta JSONB DEFAULT '{}'::jsonb NOT NULL,
	importance FLOAT NOT NULL,
	created_at TIMESTAMP WITH TIME ZONE DEFAULT now() NOT NULL,
	updated_at TIMESTAMP WITH TIME ZONE DEFAULT now() NOT NULL,
	deleted_at TIMESTAMP WITH TIME ZONE,
	PRIMARY KEY (id)
)
--@ L09 schema
CREATE INDEX ix_memories_user_id ON memories (user_id)
--@ L10 write volatile
INSERT INTO memories (user_id, content, meta, importance, deleted_at) VALUES (?::VARCHAR, ?::VARCHAR, ?::JSONB, ?, ?::TIMESTAMP WITH TIME ZONE) RETURNING memories.id, memories.created_at, memories.updated_at
--! param string u1
--! param string likes tea
--! param string {"k": "v"}
--! param double 0.5
--! param null -
--@ L11 write volatile
INSERT INTO memories (user_id, content, importance, deleted_at) SELECT p0::VARCHAR, p1::VARCHAR, p2::FLOAT, p3::TIMESTAMP WITH TIME ZONE FROM (VALUES (?::VARCHAR, ?::VARCHAR, ?, ?::TIMESTAMP WITH TIME ZONE, 0), (?::VARCHAR, ?::VARCHAR, ?, ?::TIMESTAMP WITH TIME ZONE, 1)) AS imp_sen(p0, p1, p2, p3, sen_counter) ORDER BY sen_counter RETURNING memories.id, memories.meta, memories.created_at, memories.updated_at, memories.id AS id__1
--! param string u1
--! param string a
--! param double 0.5
--! param null -
--! param string u2
--! param string b
--! param double 0.5
--! param null -
--@ L12 read pagination volatile
SELECT memories.id, memories.user_id, memories.content, memories.meta, memories.importance, memories.created_at, memories.updated_at, memories.deleted_at
FROM memories
WHERE memories.user_id = ?::VARCHAR AND memories.deleted_at IS NULL ORDER BY memories.created_at DESC
 LIMIT ?::INTEGER OFFSET ?::INTEGER
--! param string u1
--! param int 10
--! param int 0
--@ L13 read
SELECT count(*) AS count_1
FROM memories
--@ L14 read volatile
SELECT memories.id, memories.user_id, memories.content, memories.meta, memories.importance, memories.created_at, memories.updated_at, memories.deleted_at
FROM memories
WHERE memories.id = ?::BIGINT
--! param long 1
--@ L15 write
UPDATE memories SET content=?::VARCHAR, updated_at=now() WHERE memories.id = ?::BIGINT
--! param string likes green tea
--! param long 1
--@ L16 read json volatile
SELECT memories.id, memories.user_id, memories.content, memories.meta, memories.importance, memories.created_at, memories.updated_at, memories.deleted_at
FROM memories
WHERE (memories.meta ->> ?::TEXT) = ?::VARCHAR
--! param string k
--! param string v
--@ L17 read string volatile
SELECT memories.id, memories.user_id, memories.content, memories.meta, memories.importance, memories.created_at, memories.updated_at, memories.deleted_at
FROM memories
WHERE memories.content ILIKE ?::VARCHAR
--! param string %tea%
--@ L18 read time volatile
SELECT memories.id, memories.user_id, memories.content, memories.meta, memories.importance, memories.created_at, memories.updated_at, memories.deleted_at
FROM memories
WHERE memories.created_at > now() - ?
--! param pg:interval 7 days
--@ L19 read volatile
SELECT memories.id, memories.user_id, memories.content, memories.meta, memories.importance, memories.created_at, memories.updated_at, memories.deleted_at
FROM memories
WHERE memories.id IN (?::BIGINT, ?::BIGINT, ?::BIGINT)
--! param long 1
--! param long 2
--! param long 3
--@ L20 read time volatile
SELECT date_trunc(?::VARCHAR, memories.created_at) AS day, count(*) AS count_1
FROM memories GROUP BY day ORDER BY day
--! param string day
--@ L21 upsert
INSERT INTO memories (id, user_id, content, importance) VALUES (?::BIGINT, ?::VARCHAR, ?::VARCHAR, ?) ON CONFLICT (id) DO UPDATE SET content = excluded.content, updated_at = now()
--! param long 1
--! param string u1
--! param string x
--! param double 0.5
--@ L22 write soft-delete
UPDATE memories SET updated_at=now(), deleted_at=now() WHERE memories.id = ?::BIGINT RETURNING memories.id
--! param long 2
--@ L23 write soft-delete
DELETE FROM memories WHERE memories.deleted_at < now() - ? RETURNING memories.id
--! param pg:interval 30 days
--@ L24 transaction
BEGIN
--@ L25 transaction
SAVEPOINT sa_savepoint_1
--@ L26 write transaction volatile
INSERT INTO memories (user_id, content, importance, deleted_at) VALUES (?::VARCHAR, ?::VARCHAR, ?, ?::TIMESTAMP WITH TIME ZONE) RETURNING memories.id, memories.meta, memories.created_at, memories.updated_at
--! param string u3
--! param string nested
--! param double 0.5
--! param null -
--@ L27 transaction
RELEASE SAVEPOINT sa_savepoint_1
--@ L28 transaction
COMMIT
--@ L29 read transaction volatile
SELECT memories.id, memories.user_id, memories.content, memories.meta, memories.importance, memories.created_at, memories.updated_at, memories.deleted_at
FROM memories
 LIMIT ?::INTEGER FOR UPDATE SKIP LOCKED
--! param int 1
--@ L30 introspection
SELECT pg_catalog.pg_namespace.nspname
FROM pg_catalog.pg_namespace
WHERE (pg_catalog.pg_namespace.nspname NOT LIKE ?::VARCHAR || '%' ESCAPE '/') ORDER BY pg_catalog.pg_namespace.nspname
--! param string pg/_
--@ L31 introspection
SELECT pg_catalog.pg_class.relname
FROM pg_catalog.pg_class JOIN pg_catalog.pg_namespace ON pg_catalog.pg_namespace.oid = pg_catalog.pg_class.relnamespace
WHERE pg_catalog.pg_class.relkind = ANY (ARRAY[?::VARCHAR, ?::VARCHAR]) AND pg_catalog.pg_class.relpersistence != ?::VARCHAR AND pg_catalog.pg_table_is_visible(pg_catalog.pg_class.oid) AND pg_catalog.pg_namespace.nspname != ?::VARCHAR
--! param string r
--! param string p
--! param string t
--! param string pg_catalog
--@ L32 introspection
SELECT pg_catalog.pg_attribute.attname AS name, pg_catalog.format_type(pg_catalog.pg_attribute.atttypid, pg_catalog.pg_attribute.atttypmod) AS format_type, CASE WHEN pg_catalog.pg_attribute.atthasdef THEN (SELECT pg_catalog.pg_get_expr(pg_catalog.pg_attrdef.adbin, pg_catalog.pg_attrdef.adrelid) AS pg_get_expr_1
FROM pg_catalog.pg_attrdef
WHERE pg_catalog.pg_attribute.atthasdef AND pg_catalog.pg_attrdef.adrelid = pg_catalog.pg_attribute.attrelid AND pg_catalog.pg_attrdef.adnum = pg_catalog.pg_attribute.attnum) ELSE NULL END AS "default", pg_catalog.pg_attribute.attnotnull AS not_null, pg_catalog.pg_class.relname AS table_name, pg_catalog.pg_description.description AS comment, pg_catalog.pg_attribute.attgenerated AS generated, CASE WHEN (pg_catalog.pg_attribute.attidentity != ?::VARCHAR) THEN (SELECT json_build_object(?::VARCHAR, pg_catalog.pg_attribute.attidentity = ?::VARCHAR, ?::VARCHAR, pg_catalog.pg_sequence.seqstart, ?::VARCHAR, pg_catalog.pg_sequence.seqincrement, ?::VARCHAR, pg_catalog.pg_sequence.seqmin, ?::VARCHAR, pg_catalog.pg_sequence.seqmax, ?::VARCHAR, pg_catalog.pg_sequence.seqcache, ?::VARCHAR, pg_catalog.pg_sequence.seqcycle) AS json_build_object_1
FROM pg_catalog.pg_sequence
WHERE pg_catalog.pg_attribute.attidentity != ?::VARCHAR AND pg_catalog.pg_sequence.seqrelid = CAST(CAST(pg_catalog.pg_get_serial_sequence(CAST(CAST(pg_catalog.pg_attribute.attrelid AS REGCLASS) AS TEXT), pg_catalog.pg_attribute.attname) AS REGCLASS) AS OID)) ELSE NULL END AS identity_options, CASE WHEN (pg_catalog.pg_attribute.attcollation != ?::INTEGER AND (SELECT pg_catalog.pg_type.typcollation
FROM pg_catalog.pg_type
WHERE pg_catalog.pg_type.oid = pg_catalog.pg_attribute.atttypid) != pg_catalog.pg_attribute.attcollation) THEN (SELECT json_build_object(?::VARCHAR, pg_catalog.pg_collation.collname, ?::VARCHAR, CASE WHEN pg_catalog.pg_collation_is_visible(pg_catalog.pg_collation.oid) THEN NULL ELSE pg_catalog.pg_namespace.nspname END) AS json_build_object_9
FROM pg_catalog.pg_collation JOIN pg_catalog.pg_namespace ON pg_catalog.pg_namespace.oid = pg_catalog.pg_collation.collnamespace
WHERE pg_catalog.pg_collation.oid = pg_catalog.pg_attribute.attcollation) ELSE NULL END AS collation
FROM pg_catalog.pg_class LEFT OUTER JOIN pg_catalog.pg_attribute ON pg_catalog.pg_class.oid = pg_catalog.pg_attribute.attrelid AND pg_catalog.pg_attribute.attnum > ?::SMALLINT AND NOT pg_catalog.pg_attribute.attisdropped LEFT OUTER JOIN pg_catalog.pg_description ON pg_catalog.pg_description.objoid = pg_catalog.pg_attribute.attrelid AND pg_catalog.pg_description.objsubid = pg_catalog.pg_attribute.attnum JOIN pg_catalog.pg_namespace ON pg_catalog.pg_namespace.oid = pg_catalog.pg_class.relnamespace
WHERE pg_catalog.pg_class.relkind = ANY (ARRAY[?::VARCHAR, ?::VARCHAR, ?::VARCHAR, ?::VARCHAR, ?::VARCHAR]) AND pg_catalog.pg_table_is_visible(pg_catalog.pg_class.oid) AND pg_catalog.pg_namespace.nspname != ?::VARCHAR AND pg_catalog.pg_class.relname IN (?::VARCHAR) ORDER BY pg_catalog.pg_class.relname, pg_catalog.pg_attribute.attnum
--! param string ''
--! param string always
--! param string a
--! param string start
--! param string increment
--! param string minvalue
--! param string maxvalue
--! param string cache
--! param string cycle
--! param string ''
--! param int 0
--! param string name
--! param string schema
--! param string 0
--! param string r
--! param string p
--! param string f
--! param string v
--! param string m
--! param string pg_catalog
--! param string memories
--@ L33 introspection
SELECT attr.conrelid, array_agg(CAST(attr.attname AS TEXT) ORDER BY attr.ord) AS cols, attr.conname, min(attr.description) AS description, min(attr.indnkeyatts) AS indnkeyatts, bool_and(attr.indnullsnotdistinct) AS indnullsnotdistinct
FROM (SELECT con.conrelid AS conrelid, con.conname AS conname, con.description AS description, con.ord AS ord, con.indnkeyatts AS indnkeyatts, con.indnullsnotdistinct AS indnullsnotdistinct, pg_catalog.pg_attribute.attname AS attname
FROM pg_catalog.pg_attribute JOIN (SELECT pg_catalog.pg_constraint.conrelid AS conrelid, pg_catalog.pg_constraint.conname AS conname, unnest(pg_catalog.pg_index.indkey) AS attnum, generate_subscripts(pg_catalog.pg_index.indkey, ?::INTEGER) AS ord, pg_catalog.pg_index.indnkeyatts AS indnkeyatts, pg_catalog.pg_index.indnullsnotdistinct AS indnullsnotdistinct, pg_catalog.pg_description.description AS description
FROM pg_catalog.pg_constraint JOIN pg_catalog.pg_index ON pg_catalog.pg_constraint.conindid = pg_catalog.pg_index.indexrelid LEFT OUTER JOIN pg_catalog.pg_description ON pg_catalog.pg_description.objoid = pg_catalog.pg_constraint.oid AND pg_catalog.pg_description.classoid = CAST(? AS REGCLASS)
WHERE pg_catalog.pg_constraint.contype = ?::VARCHAR AND pg_catalog.pg_constraint.conrelid IN (?)) AS con ON pg_catalog.pg_attribute.attnum = con.attnum AND pg_catalog.pg_attribute.attrelid = con.conrelid
WHERE con.conrelid IN (?)) AS attr GROUP BY attr.conrelid, attr.conname ORDER BY attr.conrelid, attr.conname
--! param int 1
--! param string pg_constraint
--! param string p
--! param string 16390
--! param string 16390
--@ L34 introspection
SELECT pg_catalog.pg_class.relname, pg_catalog.pg_constraint.conname, CASE WHEN (pg_catalog.pg_constraint.oid IS NOT NULL) THEN pg_catalog.pg_get_constraintdef(pg_catalog.pg_constraint.oid, ?) END AS anon_1, nsp_ref.nspname, pg_catalog.pg_description.description
FROM pg_catalog.pg_class LEFT OUTER JOIN pg_catalog.pg_constraint ON pg_catalog.pg_class.oid = pg_catalog.pg_constraint.conrelid AND pg_catalog.pg_constraint.contype = ?::VARCHAR LEFT OUTER JOIN pg_catalog.pg_class AS cls_ref ON cls_ref.oid = pg_catalog.pg_constraint.confrelid LEFT OUTER JOIN pg_catalog.pg_namespace AS nsp_ref ON cls_ref.relnamespace = nsp_ref.oid LEFT OUTER JOIN pg_catalog.pg_description ON pg_catalog.pg_description.objoid = pg_catalog.pg_constraint.oid AND pg_catalog.pg_description.classoid = CAST(? AS REGCLASS) JOIN pg_catalog.pg_namespace ON pg_catalog.pg_namespace.oid = pg_catalog.pg_class.relnamespace
WHERE pg_catalog.pg_class.relkind = ANY (ARRAY[?::VARCHAR, ?::VARCHAR, ?::VARCHAR, ?::VARCHAR, ?::VARCHAR]) AND pg_catalog.pg_table_is_visible(pg_catalog.pg_class.oid) AND pg_catalog.pg_namespace.nspname != ?::VARCHAR AND pg_catalog.pg_class.relname IN (?::VARCHAR) ORDER BY pg_catalog.pg_class.relname, pg_catalog.pg_constraint.conname
--! param bool true
--! param string f
--! param string pg_constraint
--! param string r
--! param string p
--! param string f
--! param string v
--! param string m
--! param string pg_catalog
--! param string memories
--@ L35 introspection
SELECT pg_catalog.pg_index.indrelid, pg_catalog.pg_class.relname, pg_catalog.pg_index.indisunique, pg_catalog.pg_index.indisvalid, pg_catalog.pg_constraint.conrelid IS NOT NULL AS has_constraint, pg_catalog.pg_index.indoption, pg_catalog.pg_class.reloptions, pg_catalog.pg_class.relam, CASE WHEN (pg_catalog.pg_index.indpred IS NOT NULL) THEN pg_catalog.pg_get_expr(pg_catalog.pg_index.indpred, pg_catalog.pg_index.indrelid) END AS filter_definition, pg_catalog.pg_index.indnkeyatts, pg_catalog.pg_index.indnullsnotdistinct, idx_cols.elements, idx_cols.elements_is_expr, idx_cols.elements_opclass
FROM pg_catalog.pg_index JOIN pg_catalog.pg_class ON pg_catalog.pg_index.indexrelid = pg_catalog.pg_class.oid LEFT OUTER JOIN (SELECT idx_attr.indexrelid AS indexrelid, min(idx_attr.indrelid) AS min_1, array_agg(idx_attr.element ORDER BY idx_attr.ord) AS elements, array_agg(idx_attr.is_expr ORDER BY idx_attr.ord) AS elements_is_expr, array_agg(idx_attr.att_opclass ORDER BY idx_attr.ord) AS elements_opclass
FROM (SELECT idx.indexrelid AS indexrelid, idx.indrelid AS indrelid, idx.ord AS ord, CASE WHEN (idx.attnum = ?::INTEGER) THEN pg_catalog.pg_get_indexdef(idx.indexrelid, idx.ord + ?::INTEGER, ?) ELSE CAST(pg_catalog.pg_attribute.attname AS TEXT) END AS element, idx.attnum = ?::INTEGER AS is_expr, CAST(idx.att_opclass AS BIGINT) AS att_opclass
FROM (SELECT pg_catalog.pg_index.indexrelid AS indexrelid, pg_catalog.pg_index.indrelid AS indrelid, unnest(pg_catalog.pg_index.indkey) AS attnum, unnest(pg_catalog.pg_index.indclass) AS att_opclass, generate_subscripts(pg_catalog.pg_index.indkey, ?::INTEGER) AS ord
FROM pg_catalog.pg_index
WHERE NOT pg_catalog.pg_index.indisprimary AND pg_catalog.pg_index.indrelid IN (?)) AS idx LEFT OUTER JOIN pg_catalog.pg_attribute ON pg_catalog.pg_attribute.attnum = idx.attnum AND pg_catalog.pg_attribute.attrelid = idx.indrelid
WHERE idx.indrelid IN (?)) AS idx_attr GROUP BY idx_attr.indexrelid) AS idx_cols ON pg_catalog.pg_index.indexrelid = idx_cols.indexrelid LEFT OUTER JOIN pg_catalog.pg_constraint ON pg_catalog.pg_index.indrelid = pg_catalog.pg_constraint.conrelid AND pg_catalog.pg_index.indexrelid = pg_catalog.pg_constraint.conindid AND pg_catalog.pg_constraint.contype = ANY (ARRAY[?::VARCHAR, ?::VARCHAR, ?::VARCHAR])
WHERE pg_catalog.pg_index.indrelid IN (?) AND NOT pg_catalog.pg_index.indisprimary ORDER BY pg_catalog.pg_index.indrelid, pg_catalog.pg_class.relname
--! param int 0
--! param int 1
--! param string t
--! param int 0
--! param int 1
--! param string 16390
--! param string 16390
--! param string p
--! param string u
--! param string x
--! param string 16390
--@ L36 introspection
SELECT pg_catalog.pg_am.oid, pg_catalog.pg_am.amname
FROM pg_catalog.pg_am
WHERE pg_catalog.pg_am.amname = ?::VARCHAR
--! param string btree
--@ L37 introspection
SELECT pg_catalog.pg_opclass.oid, pg_catalog.pg_opclass.opcname
FROM pg_catalog.pg_opclass
WHERE NOT pg_catalog.pg_opclass.opcdefault
--@ L38 introspection
SELECT pg_catalog.pg_class.relname, pg_catalog.pg_description.description
FROM pg_catalog.pg_class LEFT OUTER JOIN pg_catalog.pg_description ON pg_catalog.pg_class.oid = pg_catalog.pg_description.objoid AND pg_catalog.pg_description.objsubid = ?::INTEGER AND pg_catalog.pg_description.classoid = CAST(? AS REGCLASS) JOIN pg_catalog.pg_namespace ON pg_catalog.pg_namespace.oid = pg_catalog.pg_class.relnamespace
WHERE pg_catalog.pg_class.relkind = ANY (ARRAY[?::VARCHAR, ?::VARCHAR, ?::VARCHAR, ?::VARCHAR, ?::VARCHAR]) AND pg_catalog.pg_table_is_visible(pg_catalog.pg_class.oid) AND pg_catalog.pg_namespace.nspname != ?::VARCHAR AND pg_catalog.pg_class.relname IN (?::VARCHAR)
--! param int 0
--! param string pg_class
--! param string r
--! param string p
--! param string f
--! param string v
--! param string m
--! param string pg_catalog
--! param string memories
--@ L39 introspection
SELECT pg_catalog.pg_class.oid, pg_catalog.pg_class.relname, pg_catalog.pg_class.reloptions, NULL AS relhasoids, CASE WHEN (pg_catalog.pg_am.amname IS NOT NULL AND pg_catalog.pg_am.amname != current_setting(?::VARCHAR)) THEN pg_catalog.pg_am.amname ELSE NULL END AS access_method_name, pg_catalog.pg_tablespace.spcname AS tablespace_name, inherits.parent_table_names
FROM pg_catalog.pg_class LEFT OUTER JOIN pg_catalog.pg_am ON pg_catalog.pg_class.relam = pg_catalog.pg_am.oid LEFT OUTER JOIN (SELECT pg_catalog.pg_inherits.inhrelid AS inhrelid, array_agg(pg_catalog.pg_class.relname ORDER BY pg_catalog.pg_inherits.inhseqno) AS parent_table_names
FROM pg_catalog.pg_inherits JOIN pg_catalog.pg_class ON pg_catalog.pg_inherits.inhparent = pg_catalog.pg_class.oid GROUP BY pg_catalog.pg_inherits.inhrelid) AS inherits ON pg_catalog.pg_class.oid = inherits.inhrelid LEFT OUTER JOIN pg_catalog.pg_tablespace ON pg_catalog.pg_tablespace.oid = pg_catalog.pg_class.reltablespace JOIN pg_catalog.pg_namespace ON pg_catalog.pg_namespace.oid = pg_catalog.pg_class.relnamespace
WHERE pg_catalog.pg_class.relkind = ANY (ARRAY[?::VARCHAR, ?::VARCHAR, ?::VARCHAR]) AND pg_catalog.pg_table_is_visible(pg_catalog.pg_class.oid) AND pg_catalog.pg_namespace.nspname != ?::VARCHAR AND pg_catalog.pg_class.relname IN (?::VARCHAR)
--! param string default_table_access_method
--! param string r
--! param string p
--! param string f
--! param string pg_catalog
--! param string memories
--@ L40 schema migration
CREATE TABLE alembic_version (
	version_num VARCHAR(32) NOT NULL,
	CONSTRAINT alembic_version_pkc PRIMARY KEY (version_num)
)
--@ L41 migration
SELECT alembic_version.version_num
FROM alembic_version
--@ L42 schema migration
CREATE TABLE tags_t (
	id SERIAL NOT NULL,
	name VARCHAR(50) NOT NULL,
	PRIMARY KEY (id),
	UNIQUE (name)
)
--@ L43 schema migration
ALTER TABLE tags_t ADD COLUMN color TEXT
--@ L44 schema migration
CREATE INDEX ix_tags_name_lower ON tags_t (lower(name))
--@ L45 schema migration
ALTER TABLE tags_t RENAME color TO colour
--@ L46 schema migration
ALTER TABLE tags_t DROP COLUMN colour
--@ L47 write migration
INSERT INTO alembic_version (version_num) VALUES ('abc123')
--@ L48 write migration
UPDATE alembic_version SET version_num='def456' WHERE alembic_version.version_num = 'abc123'
--@ L49 introspection migration
select c.relname, a.attname from pg_class as c join pg_depend d on d.objid=c.oid and d.classid='pg_class'::regclass and d.refclassid='pg_class'::regclass join pg_class t on t.oid=d.refobjid join pg_attribute a on a.attrelid=t.oid and a.attnum=d.refobjsubid where c.relkind='S' and c.oid=cast(? as regclass)
--! param string tags_t_id_seq
--@ L50 schema
CREATE TABLE events_df (
	id BIGINT,
	name TEXT,
	at TIMESTAMP WITHOUT TIME ZONE,
	score FLOAT(53),
	ok BOOLEAN
)
--@ L51 write
INSERT INTO events_df (id, name, at, score, ok) VALUES (?::BIGINT, ?::VARCHAR, ?::TIMESTAMP WITHOUT TIME ZONE, ?, ?)
--! param long 1
--! param string a
--! param string 2026-01-01 00:00:00
--! param double 0.5
--! param bool t
--@ L52 read
SELECT * FROM events_df ORDER BY id
--@ L53 schema
CREATE TABLE IF NOT EXISTS notes (id bigserial primary key, body text, meta jsonb, tags text[])
--@ L54 write json
INSERT INTO notes (body, meta, tags) VALUES (?, ?, ?) RETURNING id
--! param string a
--! param jsonb {"a": 1}
--! param text-array x
--@ L55 read
SELECT * FROM notes WHERE id = ANY(?)
--! param bigint-array 1,2
--@ L60 schema migration
CREATE TABLE IF NOT EXISTS checkpoint_migrations (
    v INTEGER PRIMARY KEY
);
--@ L61 migration
SELECT v FROM checkpoint_migrations ORDER BY v DESC LIMIT 1
--@ L62 write migration
INSERT INTO checkpoint_migrations (v) VALUES (?)
--! param int 0
--@ L63 schema
CREATE TABLE IF NOT EXISTS checkpoints (
    thread_id TEXT NOT NULL,
    checkpoint_ns TEXT NOT NULL DEFAULT '',
    checkpoint_id TEXT NOT NULL,
    parent_checkpoint_id TEXT,
    type TEXT,
    checkpoint JSONB NOT NULL,
    metadata JSONB NOT NULL DEFAULT '{}',
    PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id)
);
--@ L64 schema
CREATE TABLE IF NOT EXISTS checkpoint_blobs (
    thread_id TEXT NOT NULL,
    checkpoint_ns TEXT NOT NULL DEFAULT '',
    channel TEXT NOT NULL,
    version TEXT NOT NULL,
    type TEXT NOT NULL,
    blob BYTEA,
    PRIMARY KEY (thread_id, checkpoint_ns, channel, version)
);
--@ L65 schema
CREATE TABLE IF NOT EXISTS checkpoint_writes (
    thread_id TEXT NOT NULL,
    checkpoint_ns TEXT NOT NULL DEFAULT '',
    checkpoint_id TEXT NOT NULL,
    task_id TEXT NOT NULL,
    idx INTEGER NOT NULL,
    channel TEXT NOT NULL,
    type TEXT,
    blob BYTEA NOT NULL,
    PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id, task_id, idx)
);
--@ L66 schema migration
ALTER TABLE checkpoint_blobs ALTER COLUMN blob DROP not null;
--@ L67 connect
DEALLOCATE ALL
--@ L68 schema migration
CREATE INDEX CONCURRENTLY IF NOT EXISTS checkpoints_thread_id_idx ON checkpoints(thread_id);
--@ L69 schema migration
ALTER TABLE checkpoint_writes ADD COLUMN IF NOT EXISTS task_path TEXT NOT NULL DEFAULT '';
--@ L70 upsert
INSERT INTO checkpoint_blobs (thread_id, checkpoint_ns, channel, version, type, blob)
VALUES (?, ?, ?, ?, ?, ?)
ON CONFLICT (thread_id, checkpoint_ns, channel, version) DO NOTHING
--! param string t1
--! param string ''
--! param string messages
--! param string 1
--! param string msgpack
--! param bytea hi
--@ L71 upsert json
INSERT INTO checkpoints (thread_id, checkpoint_ns, checkpoint_id, parent_checkpoint_id, checkpoint, metadata)
VALUES (?, ?, ?, ?, ?, ?)
ON CONFLICT (thread_id, checkpoint_ns, checkpoint_id)
DO UPDATE SET
    checkpoint = EXCLUDED.checkpoint,
    metadata = EXCLUDED.metadata;
--! param string t1
--! param string ''
--! param string 1f000000-0000-6000-8000-000000000001
--! param null -
--! param jsonb {"v": 2, "id": "1f000000-0000-6000-8000-000000000001", "channel_versions": {"messages": "1"}}
--! param jsonb {"source": "input", "step": 1}
--@ L72 upsert
INSERT INTO checkpoint_writes (thread_id, checkpoint_ns, checkpoint_id, task_id, task_path, idx, channel, type, blob)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT (thread_id, checkpoint_ns, checkpoint_id, task_id, idx) DO NOTHING
--! param string t1
--! param string ''
--! param string 1f000000-0000-6000-8000-000000000001
--! param string task1
--! param string ''
--! param int 0
--! param string messages
--! param string msgpack
--! param bytea x
--@ L73 read json
select
    thread_id,
    checkpoint,
    checkpoint_ns,
    checkpoint_id,
    parent_checkpoint_id,
    metadata,
    (
        select array_agg(array[bl.channel::bytea, bl.type::bytea, bl.blob])
        from jsonb_each_text(checkpoint -> 'channel_versions')
        inner join checkpoint_blobs bl
            on bl.thread_id = checkpoints.thread_id
            and bl.checkpoint_ns = checkpoints.checkpoint_ns
            and bl.channel = jsonb_each_text.key
            and bl.version = jsonb_each_text.value
    ) as channel_values,
    (
        select
        array_agg(array[cw.task_id::text::bytea, cw.channel::bytea, cw.type::bytea, cw.blob, convert_to(cw.task_path, 'UTF8'), cw.idx::text::bytea])
        from checkpoint_writes cw
        where cw.thread_id = checkpoints.thread_id
            and cw.checkpoint_ns = checkpoints.checkpoint_ns
            and cw.checkpoint_id = checkpoints.checkpoint_id
    ) as pending_writes
from checkpoints WHERE thread_id = ? AND checkpoint_ns = ? ORDER BY checkpoint_id DESC LIMIT 1
--! param string t1
--! param string ''
--@ L74 read json
select
    thread_id,
    checkpoint,
    checkpoint_ns,
    checkpoint_id,
    parent_checkpoint_id,
    metadata,
    (
        select array_agg(array[bl.channel::bytea, bl.type::bytea, bl.blob])
        from jsonb_each_text(checkpoint -> 'channel_versions')
        inner join checkpoint_blobs bl
            on bl.thread_id = checkpoints.thread_id
            and bl.checkpoint_ns = checkpoints.checkpoint_ns
            and bl.channel = jsonb_each_text.key
            and bl.version = jsonb_each_text.value
    ) as channel_values,
    (
        select
        array_agg(array[cw.task_id::text::bytea, cw.channel::bytea, cw.type::bytea, cw.blob, convert_to(cw.task_path, 'UTF8'), cw.idx::text::bytea])
        from checkpoint_writes cw
        where cw.thread_id = checkpoints.thread_id
            and cw.checkpoint_ns = checkpoints.checkpoint_ns
            and cw.checkpoint_id = checkpoints.checkpoint_id
    ) as pending_writes
from checkpoints WHERE thread_id = ?  AND checkpoint_ns = ? AND metadata @> ?  AND checkpoint_id < ?  ORDER BY checkpoint_id DESC LIMIT ?
--! param string t1
--! param string ''
--! param jsonb {"source": "input"}
--! param string 1f000000-0000-6000-8000-000000000001
--! param int 5
--@ L75 write
DELETE FROM checkpoint_writes WHERE thread_id = ?
--! param string t1
--@ L80 schema migration
CREATE TABLE IF NOT EXISTS store_migrations (
    v INTEGER PRIMARY KEY
)
--@ L81 schema
CREATE TABLE IF NOT EXISTS store (
    -- 'prefix' represents the doc's 'namespace'
    prefix text NOT NULL,
    key text NOT NULL,
    value jsonb NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (prefix, key)
);
--@ L82 schema migration
-- For faster lookups by prefix
CREATE INDEX CONCURRENTLY IF NOT EXISTS store_prefix_idx ON store USING btree (prefix text_pattern_ops);
--@ L83 schema migration
-- Add expires_at column to store table
ALTER TABLE store
ADD COLUMN IF NOT EXISTS expires_at TIMESTAMP WITH TIME ZONE,
ADD COLUMN IF NOT EXISTS ttl_minutes INT;
--@ L84 schema migration
-- Add indexes for efficient TTL sweeping
CREATE INDEX IF NOT EXISTS idx_store_expires_at ON store (expires_at)
WHERE expires_at IS NOT NULL;
--@ L85 upsert json
INSERT INTO store (prefix, key, value, created_at, updated_at, expires_at, ttl_minutes)
VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, NULL, ?)
ON CONFLICT (prefix, key) DO UPDATE
SET value = EXCLUDED.value,
    updated_at = CURRENT_TIMESTAMP,
    expires_at = EXCLUDED.expires_at,
    ttl_minutes = EXCLUDED.ttl_minutes
--! param string users.u1
--! param string k1
--! param jsonb {"text": "likes tea", "n": 3}
--! param null -
--@ L86 read json
WITH passed_in AS (
    SELECT unnest(?::text[]) AS key,
        unnest(?::bool[])  AS do_refresh
),
updated AS (
    UPDATE store s
    SET expires_at = NOW() + (s.ttl_minutes || ' minutes')::interval
    FROM passed_in p
    WHERE s.prefix = ?
    AND s.key    = p.key
    AND p.do_refresh = TRUE
    AND s.ttl_minutes IS NOT NULL
    RETURNING s.key
)
SELECT s.key, s.value, s.created_at, s.updated_at
FROM store s
JOIN passed_in p ON s.key = p.key
WHERE s.prefix = ?
--! param text-array k1
--! param bool-array true
--! param string users.u1
--! param string users.u1
--@ L87 read json
WITH search_results AS (
SELECT store.prefix, store.key, store.value, store.created_at, store.updated_at, NULL AS score
FROM store
WHERE (store.prefix = ? OR store.prefix LIKE ? ESCAPE '\')  AND value->>? > ?
ORDER BY store.updated_at DESC
LIMIT ?
OFFSET ?
),
updated AS (
    UPDATE store s
    SET expires_at = NOW() + (s.ttl_minutes || ' minutes')::interval
    FROM search_results sr
    WHERE s.prefix = sr.prefix
    AND s.key = sr.key
    AND s.ttl_minutes IS NOT NULL
)
SELECT sr.prefix, sr.key, sr.value, sr.created_at, sr.updated_at, sr.score
FROM search_results sr
--! param string users
--! param string users.%
--! param string n
--! param string 2
--! param int 5
--! param int 0
--@ L88 read json
WITH search_results AS (
SELECT store.prefix, store.key, store.value, store.created_at, store.updated_at, NULL AS score
FROM store
WHERE (store.prefix = ? OR store.prefix LIKE ? ESCAPE '\')  AND value->? = ?::jsonb
ORDER BY store.updated_at DESC
LIMIT ?
OFFSET ?
),
updated AS (
    UPDATE store s
    SET expires_at = NOW() + (s.ttl_minutes || ' minutes')::interval
    FROM search_results sr
    WHERE s.prefix = sr.prefix
    AND s.key = sr.key
    AND s.ttl_minutes IS NOT NULL
)
SELECT sr.prefix, sr.key, sr.value, sr.created_at, sr.updated_at, sr.score
FROM search_results sr
--! param string users
--! param string users.%
--! param string text
--! param string "likes tea"
--! param int 10
--! param int 0
--@ L89 read string
SELECT DISTINCT ON (truncated_prefix) truncated_prefix, prefix
   FROM (
       SELECT
           prefix,
           CASE
               WHEN ?::integer IS NOT NULL THEN
                   (SELECT STRING_AGG(part, '.' ORDER BY idx)
                    FROM (
                        SELECT part, ROW_NUMBER() OVER () AS idx
                        FROM UNNEST(REGEXP_SPLIT_TO_ARRAY(prefix, '\.')) AS part
                        LIMIT ?::integer
                    ) subquery
                   )
               ELSE prefix
           END AS truncated_prefix
       FROM store
WHERE prefix ~ ?) AS subquery  ORDER BY truncated_prefix LIMIT ? OFFSET ?
--! param int 2
--! param int 2
--! param string ^users(\.|\Z)
--! param int 100
--! param int 0
--@ L90 write
DELETE FROM store WHERE prefix = ? AND key IN (?)
--! param string users.u1
--! param string k2
--@ L91 write time soft-delete
DELETE FROM store
WHERE expires_at IS NOT NULL AND expires_at < NOW()
--@ L95 schema
SELECT pg_advisory_xact_lock(1573678846307946496);CREATE EXTENSION IF NOT EXISTS vector;
--@ L96 schema
CREATE TABLE langchain_pg_collection (
	uuid UUID NOT NULL,
	name VARCHAR NOT NULL,
	cmetadata JSON,
	PRIMARY KEY (uuid),
	UNIQUE (name)
)
--@ L97 schema
CREATE TABLE langchain_pg_embedding (
	id VARCHAR NOT NULL,
	collection_id UUID,
	embedding VECTOR,
	document VARCHAR,
	cmetadata JSONB,
	PRIMARY KEY (id),
	FOREIGN KEY(collection_id) REFERENCES langchain_pg_collection (uuid) ON DELETE CASCADE
)
--@ L98 schema
CREATE INDEX ix_cmetadata_gin ON langchain_pg_embedding USING gin (cmetadata jsonb_path_ops)
--@ L99 read
SELECT langchain_pg_collection.uuid AS langchain_pg_collection_uuid, langchain_pg_collection.name AS langchain_pg_collection_name, langchain_pg_collection.cmetadata AS langchain_pg_collection_cmetadata
FROM langchain_pg_collection
WHERE langchain_pg_collection.name = ?::VARCHAR
 LIMIT ?::INTEGER
--! param string mem
--! param int 1
--@ L100 write
INSERT INTO langchain_pg_collection (uuid, name, cmetadata) VALUES (?::UUID, ?::VARCHAR, ?::JSON)
--! param string 11111111-1111-1111-1111-111111111111
--! param string mem
--! param string null
--@ L101 upsert vector
INSERT INTO langchain_pg_embedding (id, collection_id, embedding, document, cmetadata) VALUES (?::VARCHAR, ?::UUID, ?, ?::VARCHAR, ?::JSONB) ON CONFLICT (id) DO UPDATE SET embedding = excluded.embedding, document = excluded.document, cmetadata = excluded.cmetadata
--! param string d1
--! param string 11111111-1111-1111-1111-111111111111
--! param pg:vector [0.1,0.2,0.3]
--! param string likes tea
--! param string {"n": 1, "user": "u1"}
--@ L102 read vector json
SELECT langchain_pg_embedding.id AS langchain_pg_embedding_id, langchain_pg_embedding.collection_id AS langchain_pg_embedding_collection_id, langchain_pg_embedding.embedding AS langchain_pg_embedding_embedding, langchain_pg_embedding.document AS langchain_pg_embedding_document, langchain_pg_embedding.cmetadata AS langchain_pg_embedding_cmetadata, langchain_pg_embedding.embedding <=> ? AS distance
FROM langchain_pg_embedding JOIN langchain_pg_collection ON langchain_pg_embedding.collection_id = langchain_pg_collection.uuid
WHERE langchain_pg_embedding.collection_id = ?::UUID AND jsonb_path_match(langchain_pg_embedding.cmetadata, CAST(? AS JSONPATH), CAST(?::JSONB AS JSONB)) ORDER BY distance ASC
 LIMIT ?::INTEGER
--! param pg:vector [0.1,0.2,0.3]
--! param string 11111111-1111-1111-1111-111111111111
--! param string ($."user" == $"value")
--! param string {"value": "u1"}
--! param int 2
--@ L103 read
SELECT langchain_pg_embedding.id, langchain_pg_embedding.collection_id, langchain_pg_embedding.embedding, langchain_pg_embedding.document, langchain_pg_embedding.cmetadata
FROM langchain_pg_embedding
WHERE langchain_pg_embedding.id IN (?::VARCHAR) AND langchain_pg_embedding.collection_id = ?::UUID
--! param string d1
--! param string 11111111-1111-1111-1111-111111111111
--@ L104 write
DELETE FROM langchain_pg_embedding WHERE langchain_pg_embedding.id IN (?::VARCHAR)
--! param string d1

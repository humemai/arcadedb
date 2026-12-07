--# group ddl fast
--# setup-from shop-setup.sql
--@ ddl-01 SAME
CREATE TABLE notes (id bigint PRIMARY KEY, body text NOT NULL, author_id bigint REFERENCES customers (id), created_at timestamp DEFAULT '2024-01-01 00:00:00')
--@ ddl-02 SAME
INSERT INTO notes (id, body, author_id) VALUES (1, 'first', 1), (2, 'second', NULL) RETURNING id, created_at
--@ ddl-03 SAME
ALTER TABLE notes ADD COLUMN pinned boolean NOT NULL DEFAULT false
--@ ddl-04 SAME
SELECT id, pinned FROM notes ORDER BY id
--@ ddl-05 SAME
ALTER TABLE notes ADD COLUMN score integer
--@ ddl-06 SAME
UPDATE notes SET score = id * 10 RETURNING id, score
--@ ddl-07 SAME
ALTER TABLE notes RENAME COLUMN score TO points
--@ ddl-08 SAME
SELECT id, points FROM notes ORDER BY id
--@ ddl-09 SAME
ALTER TABLE notes DROP COLUMN points
--@ ddl-10 SAME
SELECT * FROM notes ORDER BY id
--@ ddl-11 SAME
CREATE INDEX notes_author_idx ON notes (author_id)
--@ ddl-12 SAME
CREATE UNIQUE INDEX notes_body_key ON notes (body)
--@ ddl-13 SAME
INSERT INTO notes (id, body) VALUES (3, 'first')
--@ ddl-14 KNOWN-DIFFERENT issue:#502 the column type is varchar
SELECT indexname FROM pg_indexes WHERE tablename = 'notes' ORDER BY indexname
--@ ddl-15 SAME
DROP INDEX notes_author_idx
--@ ddl-16 SAME
ALTER TABLE notes RENAME TO memos
--@ ddl-17 SAME
SELECT count(*) FROM memos
--@ ddl-18 SAME
CREATE TABLE IF NOT EXISTS memos (id int)
--@ ddl-19 SAME
CREATE TABLE tags (id serial PRIMARY KEY, label text NOT NULL UNIQUE)
--@ ddl-20 SAME
INSERT INTO tags (label) VALUES ('a'), ('b') RETURNING id, label
--@ ddl-21 SAME
CREATE TABLE gen (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, v text)
--@ ddl-22 SAME
INSERT INTO gen (v) VALUES ('x'), ('y') RETURNING id
--@ ddl-23 SAME
INSERT INTO gen (id, v) VALUES (10, 'z')
--@ ddl-24 SAME
ALTER TABLE memos ADD CONSTRAINT memos_body_len CHECK (length(body) < 10)
--@ ddl-25 SAME
INSERT INTO memos (id, body) VALUES (9, 'this body is far too long')
--@ ddl-26 SAME
CREATE TABLE checked (id int PRIMARY KEY, qty int CHECK (qty > 0), kind text DEFAULT 'x')
--@ ddl-27 SAME
INSERT INTO checked (id, qty) VALUES (1, 0)
--@ ddl-28 SAME
INSERT INTO checked (id, qty) VALUES (1, 5) RETURNING kind
--@ ddl-29 SAME
DROP TABLE checked
--@ ddl-30 SAME
DROP TABLE IF EXISTS checked
--@ ddl-31 SAME
CREATE TABLE typed (a smallint, b integer, c bigint, d real, e double precision, f numeric(8,3), g varchar(5), h varchar(3), i boolean, j date, k timestamp, l timestamptz, m jsonb, n text[])
--@ ddl-32 SAME
INSERT INTO typed VALUES (1, 2, 3, 1.5, 2.5, 3.14159, 'abc', 'xy', true, '2024-01-02', '2024-01-02 03:04:05', '2024-01-02 03:04:05+00', '{"k": 1}', ARRAY['p', 'q']) RETURNING *
--@ ddl-33 SAME
SELECT column_name, data_type FROM information_schema.columns WHERE table_name = 'typed' ORDER BY ordinal_position
--@ ddl-34 REFUSED-EXPECTED issue:#491 CREATE VIEW is refused
CREATE VIEW paid_orders AS SELECT id, customer_id, total FROM orders WHERE status = 'paid'

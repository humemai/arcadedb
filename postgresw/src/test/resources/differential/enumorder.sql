--# group enumorder fast
--@ enumorder-01 SAME
CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')
--@ enumorder-02 SAME
CREATE TABLE person (id int PRIMARY KEY, name text NOT NULL, m mood, n mood)
--@ enumorder-03 SAME
INSERT INTO person VALUES (1, 'ann', 'happy', 'sad'), (2, 'bob', 'sad', 'sad'), (3, 'cy', 'ok', 'happy'), (4, 'di', NULL, 'ok'), (5, 'ed', 'happy', NULL), (6, 'flo', 'sad', 'ok')
--@ enumorder-04 SAME
SELECT id FROM person WHERE m = 'ok'
--@ enumorder-05 SAME
SELECT id FROM person WHERE m <> 'ok' ORDER BY id
--@ enumorder-06 SAME
SELECT id FROM person WHERE m > 'sad' ORDER BY id
--@ enumorder-07 SAME
SELECT id FROM person WHERE m <= 'ok' ORDER BY id
--@ enumorder-08 SAME
SELECT id FROM person WHERE m < n ORDER BY id
--@ enumorder-09 SAME
SELECT id FROM person WHERE m IN ('sad', 'happy') ORDER BY id
--@ enumorder-10 SAME
SELECT id FROM person WHERE m BETWEEN 'sad' AND 'ok' ORDER BY id
--@ enumorder-11 SAME
SELECT id, name, m::text FROM person ORDER BY m, id
--@ enumorder-12 SAME
SELECT id, m::text FROM person ORDER BY m DESC, id
--@ enumorder-13 SAME
SELECT id, m::text FROM person ORDER BY m DESC NULLS LAST, id
--@ enumorder-14 SAME
SELECT min(m)::text AS lo, max(m)::text AS hi FROM person
--@ enumorder-15 SAME
SELECT m::text, count(*) FROM person GROUP BY m ORDER BY m
--@ enumorder-16 SAME
SELECT DISTINCT ON (m) id, m::text FROM person ORDER BY m, id
--@ enumorder-17 SAME
SELECT id, rank() OVER (ORDER BY m) AS r FROM person ORDER BY id
--@ enumorder-18 SAME
SELECT id FROM person WHERE m = 'angry'
--@ enumorder-19 SAME
SELECT id FROM person WHERE m = 1
--@ enumorder-20 SAME
SELECT id FROM person WHERE m = 'ok'::text
--@ enumorder-21 SAME
CREATE INDEX person_m ON person (m)
--@ enumorder-22 SAME
SELECT id FROM person WHERE m = 'happy' ORDER BY id
--@ enumorder-23 SAME
SELECT id, m::text FROM person ORDER BY m, id
--@ enumorder-24 SAME
ALTER TYPE mood ADD VALUE 'ecstatic' BEFORE 'ok'
--@ enumorder-25 SAME
UPDATE person SET m = 'ecstatic' WHERE id = 3
--@ enumorder-26 SAME
SELECT id, m::text FROM person ORDER BY m, id
--@ enumorder-27 SAME
SELECT id FROM person WHERE m > 'ecstatic' ORDER BY id

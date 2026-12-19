--# group enums fast
--@ enums-01 SAME
CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')
--@ enums-02 SAME
CREATE TABLE person (id int PRIMARY KEY, name text NOT NULL, m mood, n mood NOT NULL DEFAULT 'ok')
--@ enums-03 SAME
INSERT INTO person (id, name, m) VALUES (1, 'ann', 'sad'), (2, 'bob', 'happy'), (3, 'cy', NULL) RETURNING id, m::text
--@ enums-04 SAME
INSERT INTO person (id, name, m, n) VALUES (4, 'di', 'ok'::mood, 'happy')
--@ enums-05 SAME
SELECT id, m::text AS m, n::text AS n FROM person ORDER BY id
--@ enums-06 SAME
SELECT id FROM person WHERE m IS NULL
--@ enums-07 SAME
SELECT id, name FROM person WHERE m IS NOT NULL ORDER BY id
--@ enums-08 SAME
INSERT INTO person (id, name, m) VALUES (5, 'ed', 'angry')
--@ enums-09 SAME
INSERT INTO person (id, name, m) VALUES (5, 'ed', 'Sad')
--@ enums-10 SAME
INSERT INTO person (id, name, m) VALUES (5, 'ed', 1)
--@ enums-11 SAME
INSERT INTO person (id, name, m) VALUES (5, 'ed', 'x'::text)
--@ enums-12 SAME
UPDATE person SET m = 'ok' WHERE id = 1 RETURNING id, m::text
--@ enums-13 SAME
UPDATE person SET m = 'angry' WHERE id = 1
--@ enums-14 SAME
UPDATE person SET m = NULL WHERE id = 2
--@ enums-15 SAME
SELECT 'happy'::mood::text AS s, NULL::mood IS NULL AS isnull
--@ enums-16 SAME
SELECT 'angry'::mood
--@ enums-17 SAME
SELECT 1::mood
--@ enums-18 SAME
SELECT m::text || '!' AS s FROM person WHERE id = 1
--@ enums-19 KNOWN-DIFFERENT diff:CREATE TYPE ... AS ENUM a result column of an enum type is announced as varchar, PostgreSQL announces the OID of the type
SELECT id, m FROM person WHERE id = 1
--@ enums-20 SAME
ALTER TYPE mood ADD VALUE 'elated'
--@ enums-21 SAME
INSERT INTO person (id, name, m) VALUES (6, 'flo', 'elated')
--@ enums-22 SAME
ALTER TYPE mood RENAME VALUE 'elated' TO 'ecstatic'
--@ enums-23 SAME
SELECT id, m::text AS m FROM person WHERE id = 6
--@ enums-24 SAME
INSERT INTO person (id, name, m) VALUES (7, 'gus', 'elated')
--@ enums-25 SAME
ALTER TABLE person ADD COLUMN o mood DEFAULT 'sad'
--@ enums-26 SAME
SELECT id, o::text AS o FROM person ORDER BY id
--@ enums-27 SAME
ALTER TABLE person ADD COLUMN p mood DEFAULT 'nope'
--@ enums-28 SAME
SELECT column_name, data_type, udt_name FROM information_schema.columns WHERE table_name = 'person' AND column_name IN ('m', 'n', 'o') ORDER BY column_name
--@ enums-29 KNOWN-DIFFERENT diff:CREATE TYPE ... AS ENUM enumlabel of pg_enum is varchar where PostgreSQL has name
SELECT enumlabel FROM pg_enum e JOIN pg_type t ON t.oid = e.enumtypid WHERE t.typname = 'mood' ORDER BY e.enumsortorder
--@ enums-30 SAME
DROP TYPE mood
--@ enums-31 SAME
CREATE TYPE mood AS ENUM ('again')
--@ enums-32 SAME
CREATE TYPE tiny AS ENUM ()
--@ enums-33 SAME
DROP TYPE tiny
--@ enums-34 SAME
DROP TYPE IF EXISTS tiny
--@ enums-35 SAME
DROP TABLE person
--@ enums-36 SAME
DROP TYPE mood
--@ enums-37 SAME
DROP TYPE mood

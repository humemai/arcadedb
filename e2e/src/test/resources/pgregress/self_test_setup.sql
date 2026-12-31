--
-- The setup file of the self-test of the rules (fork issue #617, class PgRegressIT). It is no file of PostgreSQL: it makes what the
-- language refuses, as rangetypes does for multirangetypes.
--
CREATE TYPE setup_range AS RANGE (subtype = int4);
CREATE FUNCTION setup_fn(int) RETURNS int LANGUAGE sql AS 'SELECT 1';

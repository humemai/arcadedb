--# group catalog fast
--# setup-from shop-setup.sql
--@ catalog-01 SAME
SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name
--@ catalog-02 SAME
SELECT table_name, table_type FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name
--@ catalog-03 SAME
SELECT column_name, data_type, is_nullable FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'customers' ORDER BY ordinal_position
--@ catalog-04 SAME
SELECT column_name, column_default FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'customers' AND column_default IS NOT NULL ORDER BY ordinal_position
--@ catalog-05 SAME
SELECT column_name, character_maximum_length, numeric_precision, numeric_scale FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'products' ORDER BY ordinal_position
--@ catalog-06 SAME
SELECT table_name, column_name, ordinal_position FROM information_schema.columns WHERE table_schema = 'public' AND table_name IN ('orders', 'order_items') ORDER BY table_name, ordinal_position
--@ catalog-07 SAME
SELECT constraint_name, constraint_type FROM information_schema.table_constraints WHERE table_schema = 'public' AND table_name = 'customers' ORDER BY constraint_type, constraint_name
--@ catalog-08 SAME
SELECT table_name, constraint_type FROM information_schema.table_constraints WHERE table_schema = 'public' AND constraint_type IN ('PRIMARY KEY', 'FOREIGN KEY') ORDER BY table_name, constraint_type
--@ catalog-09 SAME
SELECT table_name, column_name, ordinal_position FROM information_schema.key_column_usage WHERE table_schema = 'public' ORDER BY table_name, constraint_name, ordinal_position
--@ catalog-10 SAME
SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public'
--@ catalog-11 SAME
SELECT schema_name FROM information_schema.schemata WHERE schema_name = 'public'
--@ catalog-12 SAME
SELECT c.relname, c.relkind FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'public' AND c.relkind = 'r' ORDER BY c.relname
--@ catalog-13 SAME
SELECT a.attname, format_type(a.atttypid, a.atttypmod) AS type, a.attnotnull FROM pg_catalog.pg_attribute a WHERE a.attrelid = 'public.customers'::regclass AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum
--@ catalog-14 SAME
SELECT indexname, indexdef FROM pg_catalog.pg_indexes WHERE schemaname = 'public' AND tablename = 'customers' ORDER BY indexname
--@ catalog-15 SAME
SELECT tablename FROM pg_catalog.pg_tables WHERE schemaname = 'public' ORDER BY tablename
--@ catalog-16 SAME
SELECT current_database(), current_schema(), current_user, version() LIKE 'PostgreSQL 18%'
--@ catalog-17 SAME
SELECT current_setting('server_version_num')::int >= 180000, current_setting('standard_conforming_strings'), current_setting('search_path')
--@ catalog-18 SAME
SHOW server_encoding
--@ catalog-19 SAME
SHOW transaction_isolation
--@ catalog-20 SAME
SELECT to_regclass('public.orders') IS NOT NULL, to_regclass('public.nope') IS NULL, 'public.orders'::regclass::text
--@ catalog-21 SAME
SELECT pg_get_constraintdef(oid) FROM pg_catalog.pg_constraint WHERE conrelid = 'public.orders'::regclass AND contype = 'f'
--@ catalog-22 SAME
SELECT pg_typeof(1), pg_typeof(1.5), pg_typeof('a'), pg_typeof(now()), pg_typeof(true), pg_typeof(1::bigint)
--@ catalog-23 SAME
SELECT table_name FROM information_schema.views WHERE table_schema = 'public'
--@ catalog-24 SAME
SELECT table_name, column_name FROM information_schema.columns WHERE table_schema = 'public' AND data_type = 'jsonb'

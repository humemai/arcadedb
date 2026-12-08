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
--@ catalog-12 KNOWN-DIFFERENT issue:#502 the column type is varchar
SELECT c.relname, c.relkind FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'public' AND c.relkind = 'r' ORDER BY c.relname
--@ catalog-13 KNOWN-DIFFERENT issue:#502 the column type is varchar
SELECT a.attname, format_type(a.atttypid, a.atttypmod) AS type, a.attnotnull FROM pg_catalog.pg_attribute a WHERE a.attrelid = 'public.customers'::regclass AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum
--@ catalog-14 KNOWN-DIFFERENT issue:#502 the column type is varchar
SELECT indexname, indexdef FROM pg_catalog.pg_indexes WHERE schemaname = 'public' AND tablename = 'customers' ORDER BY indexname
--@ catalog-15 KNOWN-DIFFERENT issue:#502 the column type is varchar
SELECT tablename FROM pg_catalog.pg_tables WHERE schemaname = 'public' ORDER BY tablename
--@ catalog-16 KNOWN-DIFFERENT diff:Session functions current_database() is text where PostgreSQL has name
SELECT current_database(), current_schema(), version() LIKE 'PostgreSQL 18%'
--@ catalog-17 SAME
SELECT current_setting('server_version_num')::int >= 180000, current_setting('standard_conforming_strings'), current_setting('search_path')
--@ catalog-18 KNOWN-DIFFERENT issue:#502 the column type is varchar
SHOW server_encoding
--@ catalog-19 KNOWN-DIFFERENT issue:#502 the column type is varchar
SHOW transaction_isolation
--@ catalog-20 SAME
SELECT to_regclass('public.orders') IS NOT NULL, to_regclass('public.nope') IS NULL, 'public.orders'::regclass::text
--@ catalog-21 KNOWN-DIFFERENT issue:#502 the column type is varchar
SELECT pg_get_constraintdef(oid) FROM pg_catalog.pg_constraint WHERE conrelid = 'public.orders'::regclass AND contype = 'f'
--@ catalog-22 KNOWN-DIFFERENT issue:#500 regtype is answered as text, the values are the same
SELECT pg_typeof(1), pg_typeof(1.5), pg_typeof('a'), pg_typeof(now()), pg_typeof(true), pg_typeof(1::bigint)
--@ catalog-23 SAME
SELECT table_name FROM information_schema.views WHERE table_schema = 'public'
--@ catalog-24 SAME
SELECT table_name, column_name FROM information_schema.columns WHERE table_schema = 'public' AND data_type = 'jsonb'
--@ catalog-25 SAME
SELECT pg_typeof(1::int2)::text, pg_typeof(1.5::float4)::text, pg_typeof(NULL)::text, pg_typeof(NULL::int)::text, pg_typeof(DATE '2024-01-01')::text, pg_typeof(INTERVAL '1 day')::text, pg_typeof('{}'::jsonb)::text, pg_typeof(1 + 1.5)::text, pg_typeof('a'::varchar)::text, pg_typeof(now() - now())::text, pg_typeof(ARRAY[1, 2]::int[])::text, pg_typeof(1 = 1)::text
--@ catalog-26 SAME
SELECT conname LIKE 'order_items%', contype = 'p', contype = 'f', contype = 'c', contype = 'n', pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = 'order_items'::regclass ORDER BY conname
--@ catalog-27 SAME
SELECT conname LIKE 'customers%', conkey::text, conislocal, coninhcount, connoinherit, conenforced, convalidated FROM pg_constraint WHERE conrelid = 'customers'::regclass AND contype = 'n' ORDER BY conname
--@ catalog-28 SAME
SELECT constraint_name, check_clause FROM information_schema.check_constraints WHERE constraint_schema = 'public' ORDER BY constraint_name
--@ catalog-29 SAME
SELECT table_name, column_name, constraint_name FROM information_schema.constraint_column_usage WHERE table_name = 'orders' ORDER BY constraint_name, column_name
--@ catalog-30 SAME
SELECT count(*) FROM pg_constraint c JOIN pg_class t ON t.oid = c.conrelid WHERE c.contype = 'n' AND t.relname IN ('customers', 'orders', 'products', 'order_items')

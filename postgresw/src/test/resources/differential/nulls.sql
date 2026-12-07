--# group nulls fast
--# setup-from shop-setup.sql
--@ nulls-01 SAME
SELECT NULL IS NULL, NULL IS NOT NULL, 1 IS NULL
--@ nulls-02 SAME
SELECT NULL = NULL, NULL <> NULL, NULL AND false, NULL OR true, NOT NULL::boolean
--@ nulls-03 SAME
SELECT coalesce(NULL, NULL, 3), coalesce(country, 'n/a') FROM customers WHERE id = 5
--@ nulls-04 SAME
SELECT nullif(1, 1), nullif(1, 2), nullif('a', 'a')
--@ nulls-05 SAME
SELECT id, country IS DISTINCT FROM 'NL' AS d, country IS NOT DISTINCT FROM NULL AS n FROM customers ORDER BY id
--@ nulls-06 SAME
SELECT count(*) FROM customers WHERE country <> 'NL'
--@ nulls-07 SAME
SELECT count(*) FROM customers WHERE country <> 'NL' OR country IS NULL
--@ nulls-08 SAME
SELECT id FROM orders WHERE total IS NULL ORDER BY id
--@ nulls-09 SAME
SELECT sum(total) + 1 AS s, count(total) AS c, count(*) AS n FROM orders
--@ nulls-10 SAME
SELECT id, total + 1 AS t, total * 2 AS d, total || 'x' AS s FROM orders WHERE id IN (4, 5) ORDER BY id
--@ nulls-11 SAME
SELECT id, CASE WHEN total IS NULL THEN 'none' WHEN total > 50 THEN 'big' ELSE 'small' END AS size FROM orders ORDER BY id
--@ nulls-12 SAME
SELECT id, CASE status WHEN 'paid' THEN 1 WHEN 'shipped' THEN 2 END AS code FROM orders ORDER BY id
--@ nulls-13 SAME
SELECT greatest(1, NULL, 3), least(1, NULL, 3), greatest('a', 'b')
--@ nulls-14 SAME
SELECT 1 IN (1, NULL), 2 IN (1, NULL), 2 NOT IN (1, NULL)
--@ nulls-15 SAME
SELECT id, coalesce(note, '-') AS note FROM orders WHERE id <= 4 ORDER BY id
--@ nulls-16 SAME
SELECT NULL::int, NULL::text, NULL::boolean, NULL::numeric, NULL::timestamp
--@ nulls-17 SAME
SELECT count(*) FROM orders WHERE total = NULL
--@ nulls-18 SAME
SELECT id FROM customers WHERE country IN ('NL', NULL) ORDER BY id

--# group jsonb fast
--# setup-from shop-setup.sql
--@ jsonb-01 SAME
SELECT id, attrs FROM products WHERE id <= 3 ORDER BY id
--@ jsonb-02 SAME
SELECT id, attrs -> 'pages' AS pages, attrs ->> 'pages' AS pages_text FROM products WHERE attrs ? 'pages' ORDER BY id
--@ jsonb-03 SAME
SELECT id, attrs -> 'tags' -> 0 AS first_tag, attrs #>> '{tags,1}' AS second_tag FROM products WHERE id IN (1, 2, 9) ORDER BY id
--@ jsonb-04 SAME
SELECT id FROM products WHERE attrs @> '{"origin": "JP"}' ORDER BY id
--@ jsonb-05 SAME
SELECT id FROM products WHERE attrs @> '{"tags": ["sql"]}' ORDER BY id
--@ jsonb-06 SAME
SELECT id FROM products WHERE (attrs ->> 'pages')::int > 400 ORDER BY id
--@ jsonb-07 SAME
SELECT id FROM products WHERE attrs IS NULL ORDER BY id
--@ jsonb-08 SAME
SELECT jsonb_build_object('id', id, 'name', name, 'price', price) FROM products WHERE id = 1
--@ jsonb-09 SAME
SELECT jsonb_build_array(1, 'two', true, NULL)
--@ jsonb-10 SAME
SELECT jsonb_agg(name ORDER BY id) FROM products WHERE category = 'book'
--@ jsonb-11 SAME
SELECT jsonb_object_agg(sku, price) FROM products WHERE id <= 3
--@ jsonb-12 REFUSED-EXPECTED issue:#489 a set-returning function in a select list is refused
SELECT jsonb_array_elements_text(attrs -> 'tags') AS tag FROM products WHERE id = 1 ORDER BY tag
--@ jsonb-13 SAME
SELECT key, value FROM products, jsonb_each(attrs) WHERE id = 3 ORDER BY key
--@ jsonb-14 SAME
SELECT jsonb_typeof(attrs -> 'pages'), jsonb_typeof(attrs -> 'tags'), jsonb_typeof(attrs -> 'missing') FROM products WHERE id = 1
--@ jsonb-15 SAME
SELECT attrs || '{"extra": 1}'::jsonb, attrs - 'pages' FROM products WHERE id = 2
--@ jsonb-16 SAME
SELECT jsonb_set(attrs, '{pages}', '999') FROM products WHERE id = 2
--@ jsonb-17 SAME
SELECT jsonb_array_length(attrs -> 'tags') FROM products WHERE id = 1
--@ jsonb-18 SAME
SELECT '{"a": {"b": [1, 2, {"c": 3}]}}'::jsonb #> '{a,b,2,c}', '{"a": 1}'::jsonb = '{"a": 1}'::jsonb
--@ jsonb-19 SAME
SELECT to_jsonb(t) FROM (SELECT id, name FROM customers WHERE id = 1) t
--@ jsonb-20 SAME
SELECT jsonb_pretty('{"a": [1, 2]}'::jsonb), '{"a":1,"a":2}'::jsonb
--@ jsonb-21 SAME
UPDATE products SET attrs = jsonb_set(coalesce(attrs, '{}'::jsonb), '{reviewed}', 'true') WHERE id IN (5, 10) RETURNING id, attrs
--@ jsonb-22 SAME
SELECT '{bad json}'::jsonb
--@ jsonb-23 SAME
SELECT '[1, 2, 3]'::jsonb @> '[2]', '{"a": 1}'::jsonb ?| ARRAY['a', 'z'], '{"a": 1}'::jsonb ?& ARRAY['a', 'z']
--@ jsonb-24 SAME
SELECT '{"a": 1, "b": null}'::jsonb ->> 'b', '{"a": 1, "b": null}'::jsonb -> 'b', jsonb_strip_nulls('{"a": 1, "b": null}'::jsonb)
--@ jsonb-25 SAME
SELECT DISTINCT jsonb_object_keys(attrs) AS key FROM products ORDER BY key
--@ jsonb-26 SAME
SELECT id, jsonb_array_elements_text(attrs -> 'tags') AS tag FROM products ORDER BY id, tag
--@ jsonb-27 SAME
SELECT id, generate_series(1, stock % 3) AS g FROM products ORDER BY id, g

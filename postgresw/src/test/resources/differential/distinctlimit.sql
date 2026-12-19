--# group distinct-limit fast
--# setup-from shop-setup.sql
--@ distinct-limit-01 SAME
SELECT DISTINCT country FROM customers ORDER BY country NULLS LAST
--@ distinct-limit-02 SAME
SELECT DISTINCT status, customer_id FROM orders ORDER BY customer_id, status
--@ distinct-limit-03 SAME
SELECT DISTINCT ON (customer_id) customer_id, id, placed_at FROM orders ORDER BY customer_id, placed_at DESC
--@ distinct-limit-04 SAME
SELECT id FROM orders ORDER BY id LIMIT 3
--@ distinct-limit-05 SAME
SELECT id FROM orders ORDER BY id LIMIT 3 OFFSET 2
--@ distinct-limit-06 SAME
SELECT id FROM orders ORDER BY id OFFSET 12
--@ distinct-limit-07 SAME
SELECT id FROM orders ORDER BY id FETCH FIRST 2 ROWS ONLY
--@ distinct-limit-08 SAME
SELECT id FROM orders ORDER BY id OFFSET 1 ROWS FETCH NEXT 2 ROWS ONLY
--@ distinct-limit-09 SAME
SELECT id, total FROM orders ORDER BY total DESC NULLS LAST, id LIMIT 4
--@ distinct-limit-10 SAME
SELECT id, total FROM orders ORDER BY total NULLS FIRST, id LIMIT 4
--@ distinct-limit-11 SAME
SELECT id, total FROM orders ORDER BY total, id LIMIT 3
--@ distinct-limit-12 SAME
SELECT id FROM orders ORDER BY id LIMIT 0
--@ distinct-limit-13 SAME
SELECT id FROM orders ORDER BY id LIMIT 3 + 1 OFFSET 1 * 2
--@ distinct-limit-14 SAME
SELECT id FROM orders ORDER BY id LIMIT ALL OFFSET 11
--@ distinct-limit-15 SAME
SELECT country FROM customers UNION SELECT country FROM customers WHERE id > 5 ORDER BY country NULLS LAST
--@ distinct-limit-16 SAME
SELECT country FROM customers UNION ALL SELECT country FROM customers WHERE id > 5
--@ distinct-limit-17 SAME
SELECT customer_id FROM orders INTERSECT SELECT id FROM customers WHERE active ORDER BY 1
--@ distinct-limit-18 SAME
SELECT id FROM customers EXCEPT SELECT customer_id FROM orders ORDER BY 1
--@ distinct-limit-19 SAME
SELECT name, price FROM products ORDER BY category DESC NULLS LAST, price DESC, name LIMIT 5
--@ distinct-limit-20 SAME
SELECT name FROM customers ORDER BY length(name), name
--@ distinct-limit-21 SAME
SELECT DISTINCT lower(country) AS c FROM customers WHERE country IS NOT NULL ORDER BY c
--@ distinct-limit-22 SAME
SELECT count(DISTINCT status) FROM orders
--@ distinct-limit-23 SAME
SELECT id FROM orders ORDER BY id LIMIT -1

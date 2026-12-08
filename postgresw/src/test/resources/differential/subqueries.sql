--# group subqueries fast
--# setup-from shop-setup.sql
--@ subqueries-01 SAME
SELECT name FROM customers WHERE id IN (SELECT customer_id FROM orders WHERE status = 'paid') ORDER BY id
--@ subqueries-02 SAME
SELECT name FROM customers c WHERE EXISTS (SELECT 1 FROM orders o WHERE o.customer_id = c.id AND o.total > 100) ORDER BY id
--@ subqueries-03 SAME
SELECT name FROM customers c WHERE NOT EXISTS (SELECT 1 FROM orders o WHERE o.customer_id = c.id) ORDER BY id
--@ subqueries-04 SAME
SELECT name, (SELECT count(*) FROM orders o WHERE o.customer_id = c.id) AS n FROM customers c ORDER BY id
--@ subqueries-05 SAME
SELECT id, name FROM products WHERE price > (SELECT avg(price) FROM products) ORDER BY id
--@ subqueries-06 SAME
SELECT id FROM orders WHERE total >= ALL (SELECT total FROM orders WHERE total IS NOT NULL)
--@ subqueries-07 SAME
SELECT id FROM orders WHERE total > ANY (SELECT total FROM orders WHERE customer_id = 4) ORDER BY id
--@ subqueries-08 SAME
SELECT id FROM customers WHERE id NOT IN (SELECT customer_id FROM orders) ORDER BY id
--@ subqueries-09 SAME
WITH paid AS (SELECT customer_id, sum(total) AS spent FROM orders WHERE status = 'paid' GROUP BY customer_id) SELECT c.name, paid.spent FROM customers c JOIN paid ON paid.customer_id = c.id ORDER BY paid.spent DESC, c.name
--@ subqueries-10 SAME
WITH a AS (SELECT id FROM customers WHERE active), b AS (SELECT customer_id, count(*) AS n FROM orders GROUP BY customer_id) SELECT a.id, coalesce(b.n, 0) AS n FROM a LEFT JOIN b ON b.customer_id = a.id ORDER BY a.id
--@ subqueries-11 REFUSED-EXPECTED issue:#498 the construct is refused with 0A000
WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 5) SELECT n FROM t ORDER BY n
--@ subqueries-12 SAME
SELECT t.country, t.n FROM (SELECT country, count(*) AS n FROM customers GROUP BY country) t WHERE t.n > 1 ORDER BY t.country
--@ subqueries-13 SAME
SELECT c.name, x.top FROM customers c, LATERAL (SELECT max(total) AS top FROM orders o WHERE o.customer_id = c.id) x ORDER BY c.id
--@ subqueries-14 SAME
SELECT c.name, x.id FROM customers c LEFT JOIN LATERAL (SELECT id FROM orders o WHERE o.customer_id = c.id ORDER BY placed_at DESC LIMIT 1) x ON true ORDER BY c.id
--@ subqueries-15 SAME
SELECT id, (SELECT name FROM customers WHERE customers.id = orders.customer_id) AS customer FROM orders ORDER BY id
--@ subqueries-16 SAME
WITH moved AS (UPDATE products SET stock = stock + 1 WHERE category = 'toy' RETURNING id, stock) SELECT id, stock FROM moved ORDER BY id
--@ subqueries-17 SAME
SELECT * FROM (VALUES (1, 'a'), (2, 'b'), (3, 'c')) AS v (n, s) WHERE n > 1 ORDER BY n
--@ subqueries-18 SAME
SELECT name FROM products WHERE id = (SELECT product_id FROM order_items GROUP BY product_id ORDER BY sum(qty) DESC, product_id LIMIT 1)
--@ subqueries-19 REFUSED-EXPECTED issue:#498 the construct is refused with 0A000
SELECT id FROM orders WHERE (customer_id, status) IN (SELECT id, 'paid' FROM customers WHERE country = 'NL') ORDER BY id
--@ subqueries-20 SAME
SELECT (SELECT max(price) FROM products) - (SELECT min(price) FROM products) AS spread
--@ subqueries-21 SAME
SELECT id FROM customers WHERE id = (SELECT customer_id FROM orders)
--@ subqueries-22 SAME
SELECT id FROM orders WHERE total < ALL (SELECT total FROM orders) ORDER BY id
--@ subqueries-23 SAME
SELECT id FROM orders WHERE total < ANY (SELECT total FROM orders) ORDER BY id
--@ subqueries-24 SAME
SELECT id FROM products WHERE price <> ALL (SELECT price FROM products WHERE category = 'toy') AND price <= ANY (SELECT price FROM products WHERE category = 'book') ORDER BY id
--@ subqueries-25 SAME
SELECT id, total > ALL (SELECT total FROM orders WHERE customer_id = 99) AS v FROM orders ORDER BY id
--@ subqueries-26 SAME
SELECT c.id FROM customers c WHERE c.balance >= ALL (SELECT o.total FROM orders o WHERE o.customer_id = c.id) ORDER BY c.id

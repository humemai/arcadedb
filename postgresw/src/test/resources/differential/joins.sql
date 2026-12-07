--# group joins fast
--# setup-from shop-setup.sql
--@ joins-01 SAME
SELECT c.name, o.id, o.status FROM customers c JOIN orders o ON o.customer_id = c.id ORDER BY o.id
--@ joins-02 SAME
SELECT c.name, count(o.id) AS n FROM customers c LEFT JOIN orders o ON o.customer_id = c.id GROUP BY c.name ORDER BY c.name
--@ joins-03 SAME
SELECT c.id, c.name FROM customers c LEFT JOIN orders o ON o.customer_id = c.id WHERE o.id IS NULL ORDER BY c.id
--@ joins-04 SAME
SELECT o.id, p.name, i.qty, i.unit_price FROM orders o JOIN order_items i ON i.order_id = o.id JOIN products p ON p.id = i.product_id ORDER BY o.id, i.line
--@ joins-05 SAME
SELECT c.name, p.name AS product FROM customers c JOIN orders o ON o.customer_id = c.id JOIN order_items i ON i.order_id = o.id JOIN products p ON p.id = i.product_id WHERE p.category = 'book' ORDER BY c.name, p.name
--@ joins-06 SAME
SELECT a.id AS a_id, b.id AS b_id FROM customers a JOIN customers b ON a.country = b.country AND a.id < b.id ORDER BY a.id, b.id
--@ joins-07 SAME
SELECT o.id, c.name FROM orders o JOIN customers c USING (id) ORDER BY o.id
--@ joins-08 SAME
SELECT c.name, o.total FROM customers c LEFT JOIN orders o ON o.customer_id = c.id AND o.status = 'paid' ORDER BY c.id, o.id
--@ joins-09 SAME
SELECT c.name, o.id FROM orders o RIGHT JOIN customers c ON o.customer_id = c.id ORDER BY c.id, o.id
--@ joins-10 SAME
SELECT c.id AS cid, o.id AS oid FROM customers c FULL JOIN orders o ON o.customer_id = c.id AND o.status = 'cancelled' ORDER BY c.id, o.id
--@ joins-11 SAME
SELECT c.id, p.id FROM customers c CROSS JOIN products p WHERE c.id <= 2 AND p.id <= 3 ORDER BY c.id, p.id
--@ joins-12 SAME
SELECT c.id, o.id FROM customers c, orders o WHERE o.customer_id = c.id AND o.total > 40 ORDER BY o.id
--@ joins-13 SAME
SELECT p.category, sum(i.qty * i.unit_price) AS revenue FROM products p JOIN order_items i ON i.product_id = p.id GROUP BY p.category ORDER BY p.category
--@ joins-14 SAME
SELECT c.country, count(DISTINCT c.id) AS customers, count(o.id) AS orders FROM customers c LEFT JOIN orders o ON o.customer_id = c.id GROUP BY c.country ORDER BY c.country NULLS LAST
--@ joins-15 SAME
SELECT o.id, o.total, sum(i.qty * i.unit_price) AS computed FROM orders o JOIN order_items i ON i.order_id = o.id GROUP BY o.id, o.total ORDER BY o.id
--@ joins-16 SAME
SELECT c.name FROM customers c JOIN orders o ON o.customer_id = c.id JOIN order_items i ON i.order_id = o.id GROUP BY c.name HAVING sum(i.qty) > 2 ORDER BY c.name
--@ joins-17 SAME
SELECT i.order_id, p.name FROM order_items i JOIN products p ON p.id = i.product_id AND p.stock = 0
--@ joins-18 SAME
SELECT c.name, o.id FROM customers c JOIN orders o ON o.customer_id = c.id AND o.placed_at >= '2024-04-01' ORDER BY o.id
--@ joins-19 SAME
SELECT x.name, y.name AS other FROM customers x JOIN customers y ON x.id = y.id + 1 ORDER BY x.id
--@ joins-20 SAME
SELECT o.id, c.name, p.name AS first_product FROM orders o JOIN customers c ON c.id = o.customer_id JOIN order_items i ON i.order_id = o.id AND i.line = 1 JOIN products p ON p.id = i.product_id ORDER BY o.id
--@ joins-21 REFUSED-EXPECTED issue:#498 the construct is refused with 0A000
SELECT * FROM customers c NATURAL JOIN (SELECT id, status FROM orders) t ORDER BY id

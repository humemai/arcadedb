--# group windows slow
--# setup-from shop-setup.sql
--@ windows-01 SAME
SELECT id, customer_id, row_number() OVER (PARTITION BY customer_id ORDER BY placed_at) AS rn FROM orders ORDER BY id
--@ windows-02 SAME
SELECT id, status, rank() OVER (ORDER BY status) AS r, dense_rank() OVER (ORDER BY status) AS d FROM orders ORDER BY id
--@ windows-03 SAME
SELECT id, total, lag(total) OVER (ORDER BY id) AS prev, lead(total) OVER (ORDER BY id) AS next FROM orders ORDER BY id
--@ windows-04 SAME
SELECT id, customer_id, sum(total) OVER (PARTITION BY customer_id) AS customer_total FROM orders ORDER BY id
--@ windows-05 SAME
SELECT id, sum(total) OVER (ORDER BY id) AS running FROM orders ORDER BY id
--@ windows-06 SAME
SELECT id, total, round(total / sum(total) OVER (), 4) AS share FROM orders WHERE total IS NOT NULL ORDER BY id
--@ windows-07 SAME
SELECT name, price, row_number() OVER (ORDER BY price DESC) AS rn FROM products ORDER BY rn
--@ windows-08 SAME
SELECT category, name, price, max(price) OVER (PARTITION BY category) AS top FROM products ORDER BY category NULLS LAST, name
--@ windows-09 SAME
SELECT id, count(*) OVER (PARTITION BY customer_id) AS n FROM orders ORDER BY id
--@ windows-10 REFUSED-EXPECTED issue:#483 window frames and ntile are refused
SELECT id, first_value(id) OVER (PARTITION BY customer_id ORDER BY placed_at) AS first_id, last_value(id) OVER (PARTITION BY customer_id ORDER BY placed_at ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) AS last_id FROM orders ORDER BY id
--@ windows-11 SAME
SELECT * FROM (SELECT id, customer_id, row_number() OVER (PARTITION BY customer_id ORDER BY placed_at DESC) AS rn FROM orders) t WHERE rn = 1 ORDER BY id
--@ windows-12 REFUSED-EXPECTED issue:#483 window frames and ntile are refused
SELECT id, ntile(3) OVER (ORDER BY id) AS bucket FROM orders ORDER BY id
--@ windows-13 REFUSED-EXPECTED issue:#483 window frames and ntile are refused
SELECT id, avg(total) OVER (ORDER BY id ROWS BETWEEN 1 PRECEDING AND 1 FOLLOWING) AS moving FROM orders ORDER BY id
--@ windows-14 SAME
SELECT id, lag(id, 2, -1) OVER (ORDER BY id) AS back2 FROM orders ORDER BY id
--@ windows-15 SAME
SELECT status, count(*) AS n, rank() OVER (ORDER BY count(*) DESC) AS r FROM orders GROUP BY status ORDER BY r, status
--@ windows-16 SAME
SELECT status, sum(total) AS s, sum(sum(total)) OVER () AS grand FROM orders GROUP BY status ORDER BY status
--@ windows-17 SAME
SELECT customer_id, count(*) AS n, row_number() OVER (ORDER BY customer_id) AS rn, lag(count(*)) OVER (ORDER BY customer_id) AS prev FROM orders GROUP BY customer_id ORDER BY customer_id
--@ windows-18 SAME
SELECT status, customer_id, count(*) AS n, rank() OVER (PARTITION BY status ORDER BY count(*) DESC, customer_id) AS r FROM orders GROUP BY status, customer_id ORDER BY status, r
--@ windows-19 SAME
SELECT status FROM orders GROUP BY status HAVING rank() OVER (ORDER BY count(*)) = 1

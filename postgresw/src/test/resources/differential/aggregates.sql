--# group aggregates fast
--# setup-from shop-setup.sql
--@ aggregates-01 SAME
SELECT count(*), count(country), count(DISTINCT country) FROM customers
--@ aggregates-02 SAME
SELECT sum(balance), avg(balance), min(balance), max(balance) FROM customers
--@ aggregates-03 SAME
SELECT country, count(*) AS n FROM customers GROUP BY country ORDER BY country NULLS FIRST
--@ aggregates-04 SAME
SELECT country, count(*) AS n FROM customers GROUP BY country HAVING count(*) > 1 ORDER BY country
--@ aggregates-05 SAME
SELECT status, count(*) AS n, sum(total) AS total FROM orders GROUP BY status ORDER BY status
--@ aggregates-06 SAME
SELECT category, avg(price) AS avg_price, max(price) AS top FROM products GROUP BY category ORDER BY category NULLS LAST
--@ aggregates-07 SAME
SELECT category, string_agg(name, ', ' ORDER BY name) AS names FROM products GROUP BY category ORDER BY category NULLS LAST
--@ aggregates-08 SAME
SELECT country, array_agg(id ORDER BY id) AS ids FROM customers GROUP BY country ORDER BY country NULLS LAST
--@ aggregates-09 SAME
SELECT count(*) FILTER (WHERE active) AS active, count(*) FILTER (WHERE NOT active) AS inactive FROM customers
--@ aggregates-10 SAME
SELECT customer_id, sum(total) AS spent FROM orders WHERE status = 'paid' GROUP BY customer_id HAVING sum(total) > 40 ORDER BY spent DESC
--@ aggregates-11 SAME
SELECT date_trunc('month', placed_at) AS month, count(*) FROM orders GROUP BY date_trunc('month', placed_at) ORDER BY month
--@ aggregates-12 SAME
SELECT extract(year FROM created_at) AS y, count(*) FROM customers GROUP BY y ORDER BY y
--@ aggregates-13 SAME
SELECT 1 AS one, count(*) FROM orders GROUP BY 1
--@ aggregates-14 SAME
SELECT country, active, count(*) FROM customers GROUP BY country, active ORDER BY country NULLS LAST, active
--@ aggregates-15 SAME
SELECT count(*) FROM orders WHERE false
--@ aggregates-16 SAME
SELECT sum(total), max(total), avg(total) FROM orders WHERE false
--@ aggregates-17 SAME
SELECT customer_id, count(*) FROM orders GROUP BY customer_id HAVING count(*) >= 2 AND max(total) IS NOT NULL ORDER BY customer_id
--@ aggregates-18 SAME
SELECT bool_and(active), bool_or(active) FROM customers
--@ aggregates-19 REFUSED-EXPECTED issue:#485 ROLLUP, CUBE and GROUPING SETS are refused
SELECT category, count(*) FROM products GROUP BY ROLLUP (category) ORDER BY category NULLS LAST
--@ aggregates-20 SAME
SELECT p.category, count(DISTINCT i.order_id) AS orders FROM products p JOIN order_items i ON i.product_id = p.id GROUP BY p.category ORDER BY p.category NULLS LAST
--@ aggregates-21 SAME
SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY price) FROM products
--@ aggregates-22 SAME
SELECT stddev(price), variance(price) FROM products
--@ aggregates-23 SAME
SELECT sum(qty * unit_price) AS revenue, sum(qty) AS units FROM order_items
--@ aggregates-24 SAME
SELECT count(*) AS n FROM (SELECT customer_id FROM orders GROUP BY customer_id) t
--@ aggregates-25 SAME
SELECT random() >= 0 AND random() < 1 AS in_range, r IS NOT NULL AS has_value FROM (SELECT random() AS r) t
--@ aggregates-26 SAME
SELECT count(*) AS n, count(DISTINCT random()) AS distinct_values FROM customers
--@ aggregates-27 SAME
SELECT count(*) AS n FROM (SELECT id FROM customers ORDER BY random() LIMIT 3) s
--@ aggregates-28 SAME
SELECT count(*) AS n FROM customers WHERE random() < 2 AND random() >= 0
--@ aggregates-29 SAME
SELECT id, random() * 0 AS jitter FROM customers WHERE id <= 2 ORDER BY id
--@ aggregates-30 SAME
SELECT bool_and(active), bool_or(active), every(active), bool_and(active) FILTER (WHERE false) FROM customers
--@ aggregates-31 SAME
SELECT category, bool_or(price > 100), bool_and(price > 1) FROM products GROUP BY category ORDER BY category NULLS LAST
--@ aggregates-32 SAME
SELECT variance(price), stddev(price), var_pop(price), stddev_pop(price), var_samp(price), stddev_samp(price) FROM products
--@ aggregates-33 SAME
SELECT variance(id), stddev(id), var_pop(id), stddev_pop(id), variance(id::int), stddev(id::smallint) FROM customers
--@ aggregates-34 SAME
SELECT variance(balance::float8), stddev(balance::float8), var_pop(balance::float8), stddev_pop(balance::float8), variance(balance::float4) FROM customers
--@ aggregates-35 SAME
SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY price), percentile_cont(0.25) WITHIN GROUP (ORDER BY price DESC), percentile_disc(0.5) WITHIN GROUP (ORDER BY price), percentile_disc(0) WITHIN GROUP (ORDER BY name), percentile_disc(1) WITHIN GROUP (ORDER BY id), percentile_cont(0.9) WITHIN GROUP (ORDER BY id) FROM products
--@ aggregates-36 SAME
SELECT mode() WITHIN GROUP (ORDER BY status), mode() WITHIN GROUP (ORDER BY total DESC) FROM orders
--@ aggregates-37 SAME
SELECT corr(total, id ORDER BY id), covar_pop(total, id ORDER BY id), covar_samp(total, id ORDER BY id), regr_slope(total, id ORDER BY id), regr_intercept(total, id ORDER BY id), regr_r2(total, id ORDER BY id), regr_count(total, id ORDER BY id), regr_avgx(total, id ORDER BY id), regr_avgy(total, id ORDER BY id), regr_sxx(total, id ORDER BY id), regr_syy(total, id ORDER BY id), regr_sxy(total, id ORDER BY id) FROM orders
--@ aggregates-38 SAME
SELECT bit_and(id), bit_or(id), bit_xor(id), bit_and(id::smallint), any_value(name) FROM customers WHERE id IN (3, 5, 6)
--@ aggregates-39 SAME
SELECT percentile_cont(1.5) WITHIN GROUP (ORDER BY price) FROM products
--@ aggregates-40 SAME
SELECT variance(price), stddev(price), bool_and(active), percentile_cont(0.5) WITHIN GROUP (ORDER BY price), mode() WITHIN GROUP (ORDER BY price), corr(price, id), regr_count(price, id) FROM products, customers WHERE price > 1000000
--@ aggregates-41 SAME
SELECT variance(price), var_pop(price), stddev_pop(price), var_pop(price::float8), covar_samp(price, id) FROM products WHERE id = 1
--@ aggregates-42 SAME
SELECT category, percentile_cont(0.5) WITHIN GROUP (ORDER BY price) AS median, stddev(price) AS spread FROM products GROUP BY category ORDER BY category NULLS LAST

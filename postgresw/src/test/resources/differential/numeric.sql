--# group numeric fast
--# setup-from shop-setup.sql
--@ numeric-01 SAME
SELECT 1 + 2, 5 - 7, 3 * 4, 7 / 2, 7 % 3, -7 / 2, -7 % 3
--@ numeric-02 SAME
SELECT 7 / 2.0, 1 / 3.0, 7::numeric / 2, 7::float8 / 2
--@ numeric-03 SAME
SELECT round(2.5), round(3.5), round(-2.5), round(2.567, 2), round(1234.5, -2), trunc(2.99), trunc(-2.99, 1)
--@ numeric-04 REFUSED-EXPECTED issue:#500 the function is refused with 0A000
SELECT ceil(2.1), floor(2.9), ceil(-2.1), floor(-2.9), abs(-5), sign(-3)
--@ numeric-05 REFUSED-EXPECTED issue:#500 the function is refused with 0A000
SELECT power(2, 10), sqrt(16), cbrt(27), mod(10, 3), div(7, 2), exp(0), ln(1), log(100), log(2, 8)
--@ numeric-06 REFUSED-EXPECTED issue:#500 the function is refused with 0A000
SELECT pi(), degrees(pi()), sin(0), cos(0), atan2(1, 1)
--@ numeric-07 SAME
SELECT 2147483647 + 1
--@ numeric-08 SAME
SELECT 2147483647::bigint + 1, 9223372036854775807::bigint
--@ numeric-09 SAME
SELECT 1.10 + 2.205, 0.1 + 0.2, 0.1::float8 + 0.2::float8, 1e3, 1.5e-2
--@ numeric-10 SAME
SELECT '12'::int + 1, '1.5'::numeric * 2, 3::text || 'x', 4.0::int, 4.6::int, 4.5::int, 5.5::int
--@ numeric-11 SAME
SELECT price, price * 1.21 AS with_vat, round(price * 1.21, 2) AS rounded FROM products WHERE id <= 4 ORDER BY id
--@ numeric-12 SAME
SELECT sum(price), avg(price), sum(price) / count(*) FROM products
--@ numeric-13 REFUSED-EXPECTED issue:#489 a set-returning function in a select list is refused
SELECT generate_series(1, 5)
--@ numeric-14 SAME
SELECT n, n * n AS sq FROM generate_series(1, 5) AS n ORDER BY n DESC
--@ numeric-15 SAME
SELECT * FROM generate_series(10, 1, -3)
--@ numeric-16 SAME
SELECT 10 BETWEEN 1 AND 10, 10 NOT BETWEEN 1 AND 9, 5 > 3 AND 2 > 3, NOT (1 = 1)
--@ numeric-17 SAME
SELECT 1 = 1.0, 1::float8 = 1::numeric, 0.1::float4 = 0.1::float8, 'NaN'::float8 = 'NaN'::float8
--@ numeric-18 REFUSED-EXPECTED issue:#498 the construct is refused with 0A000
SELECT 5 & 3, 5 | 3, 5 # 3, ~5, 1 << 4, 256 >> 2
--@ numeric-19 SAME
SELECT 1 / 0
--@ numeric-20 SAME
SELECT 1.0 / 0
--@ numeric-21 SAME
SELECT 1.5::numeric(3,1), 12.345::numeric(4,2), 0.005::numeric(3,2)
--@ numeric-22 REFUSED-EXPECTED diff:Not built yet numeric ^ numeric takes an integer exponent only
SELECT 123456789012345678901234567890::numeric + 1, (2 ^ 70)::numeric, 2 ^ 0.5
--@ numeric-23 REFUSED-EXPECTED issue:#500 the function is refused with 0A000
SELECT width_bucket(5.5, 0, 10, 5), gcd(12, 18), lcm(4, 6), factorial(5)
--@ numeric-24 SAME
SELECT 'Infinity'::float8, '-Infinity'::float8, 1e308 * 10
--@ numeric-25 SAME
SELECT to_char(1234567.891, 'FM9,999,999.99'), to_char(0.5, 'FM0.00'), to_char(42, 'FM0000')
--@ numeric-26 SAME
SELECT balance, balance::int, balance::float8, balance::text FROM customers WHERE id IN (1, 3) ORDER BY id

--# group numeric fast
--# setup-from shop-setup.sql
--@ numeric-01 SAME
SELECT 1 + 2, 5 - 7, 3 * 4, 7 / 2, 7 % 3, -7 / 2, -7 % 3
--@ numeric-02 SAME
SELECT 7 / 2.0, 1 / 3.0, 7::numeric / 2, 7::float8 / 2
--@ numeric-03 SAME
SELECT round(2.5), round(3.5), round(-2.5), round(2.567, 2), round(1234.5, -2), trunc(2.99), trunc(-2.99, 1)
--@ numeric-04 SAME
SELECT ceil(2.1), floor(2.9), ceil(-2.1), floor(-2.9), abs(-5), sign(-3)
--@ numeric-05 SAME
SELECT power(2, 10), sqrt(16), cbrt(27), mod(10, 3), div(7, 2), exp(0), ln(1), log(100), log(2, 8)
--@ numeric-06 SAME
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
--@ numeric-22 SAME
SELECT 123456789012345678901234567890::numeric + 1, (2 ^ 70)::numeric, 2 ^ 0.5
--@ numeric-23 SAME
SELECT width_bucket(5.5, 0, 10, 5), gcd(12, 18), lcm(4, 6), factorial(5)
--@ numeric-24 SAME
SELECT 'Infinity'::float8, '-Infinity'::float8, 1e308 * 10
--@ numeric-25 SAME
SELECT to_char(1234567.891, 'FM9,999,999.99'), to_char(0.5, 'FM0.00'), to_char(42, 'FM0000')
--@ numeric-26 SAME
SELECT balance, balance::int, balance::float8, balance::text FROM customers WHERE id IN (1, 3) ORDER BY id
--@ numeric-27 SAME
SELECT sign(-3), sign(0), sign(2.5), sign(-0.0), sign(2.5::float8), sign(-2.5::float8), sign(NULL::int)
--@ numeric-28 SAME
SELECT exp(1), exp(0), exp(-1), exp(1.5), exp(0.0), exp(10.25), exp(-2.5), exp(100), exp(NULL::int)
--@ numeric-29 SAME
SELECT ln(10), ln(1), ln(2.5), ln(1.0), ln(0.5), ln(1.05), ln(1000000), ln(123456.789), ln(0.000123)
--@ numeric-30 SAME
SELECT log(100), log10(100), log(100.0), log10(1000.5), log(0.01), log(2, 8), log(2.0, 64), log(10, 1000), log(3, 7), log(0.5, 8), log(1.5, 123.456)
--@ numeric-31 SAME
SELECT cbrt(8), cbrt(-27), cbrt(2.0), cbrt(0), div(7, 2), div(-7, 2), div(7.9, 2.1), div(0, 5), div(10, -3)
--@ numeric-32 SAME
SELECT gcd(4, 6), lcm(4, 6), gcd(0, 5), lcm(0, 5), gcd(-12, 18), lcm(-4, 6), gcd(12::bigint, 18), gcd(1.5, 0.5), lcm(1.5, 0.25), gcd(NULL, 1)
--@ numeric-33 SAME
SELECT pi(), degrees(1.0), radians(1.0), degrees(pi()), radians(180), degrees(0), radians(-90.5)
--@ numeric-34 SAME
SELECT sin(1.0), cos(1.0), tan(1.0), asin(0.5), acos(0.5), atan(1.0), atan2(1.0, 1.0), atan2(-1, -1), cot(1.0), sin(0), cos(0), tan(0)
--@ numeric-35 SAME
SELECT sinh(1.0), cosh(1.0), tanh(1.0), asinh(1.0), acosh(2.0), atanh(0.5), sinh(0), cosh(0), tanh(0), asinh(-1.5), atanh(-0.25)
--@ numeric-36 SAME
SELECT width_bucket(5, 0, 10, 5), width_bucket(5.5, 0, 10, 5), width_bucket(-1, 0, 10, 5), width_bucket(10, 0, 10, 5), width_bucket(11, 0, 10, 5), width_bucket(3, 10, 0, 5), width_bucket(7.5::float8, 0, 10, 4), width_bucket(0, 0, 10, 3)
--@ numeric-37 SAME
SELECT factorial(0), factorial(1), factorial(5), factorial(20), factorial(25), factorial(30)
--@ numeric-38 SAME
SELECT scale(1.50), min_scale(1.50), trim_scale(1.50), scale(0), min_scale(0.000), trim_scale(100), trim_scale(1.000), scale(12.345), min_scale(NULL::numeric)
--@ numeric-39 SAME
SELECT to_hex(255), to_hex(0), to_hex(-1), to_hex(2147483647), to_hex(255::bigint), to_hex(-1::bigint)
--@ numeric-40 SAME
SELECT 2 ^ 0.5, 2.0 ^ 0.5, 10 ^ -2, 2.5 ^ 1.5, 9 ^ 0.5, 0.5 ^ 3.5, 100.0 ^ -0.5, 2 ^ -3, 1.1 ^ 20.5, 7.25 ^ 2.75
--@ numeric-41 SAME
SELECT power(2, 0.5), power(2.0, 0.5), power(2.0, -2), power(27, 1.0/3), power(10.0, 15.5), power(0.0, 0.0), power(0, 2.5)
--@ numeric-42 SAME
SELECT ln(0)
--@ numeric-43 SAME
SELECT ln(-1)
--@ numeric-44 SAME
SELECT log(-1.5)
--@ numeric-45 SAME
SELECT log(1, 5)
--@ numeric-46 SAME
SELECT asin(2)
--@ numeric-47 SAME
SELECT acosh(0.5)
--@ numeric-48 SAME
SELECT atanh(2)
--@ numeric-49 SAME
SELECT div(1, 0)
--@ numeric-50 SAME
SELECT factorial(-1)
--@ numeric-51 SAME
SELECT width_bucket(1, 5, 5, 3)
--@ numeric-52 SAME
SELECT width_bucket(1, 0, 10, 0)
--@ numeric-53 SAME
SELECT gcd(-2147483648, 0)
--@ numeric-54 SAME
SELECT lcm(2147483647, 2)
--@ numeric-55 SAME
SELECT (-8) ^ 0.5
--@ numeric-56 SAME
SELECT 0 ^ -0.5
--@ numeric-57 SAME
SELECT exp(1000000)
--@ numeric-58 SAME
SELECT exp(1000::float8), exp(-1000::float8)
--@ numeric-59 SAME
SELECT sin(1e400::numeric::float8), tan(0.5), cosh(1000), sinh(1000)
--@ numeric-60 SAME
SELECT 0.5 ^ -3, 3 ^ -2, (-2.5) ^ -3, 10.0 ^ -20, 1.0000001 ^ -100000000, 0.9999999 ^ 123.456, 12345678901.5 ^ 0.001, 0.0001 ^ -0.75
--@ numeric-61 SAME
SELECT 2.0 ^ 100.5, 10.0 ^ 300.25, 1.5 ^ 1000.75, 0.001 ^ 50.5, 1000000 ^ 0.5, 17 ^ 0.333
--@ numeric-62 SAME
SELECT exp(-100.5), exp(50.25), exp(0.000001), exp(-0.000001), exp(-5000), exp(700), exp(NULL::numeric)
--@ numeric-63 SAME
SELECT ln(0.000001), ln(1.0000001), ln(0.9999999), ln(99999999999.99), ln(1e30), ln(2), ln(12345678901234567890.123)
--@ numeric-64 SAME
SELECT log(0.001), log(100000), log(2.5, 1000), log(1000, 2.5), log(10, 1), log(5.5, 5.5), log(0.1, 0.01), log(123456789, 987654321)
--@ numeric-65 SAME
SELECT width_bucket(5.35, 0.024, 10.06, 5), width_bucket(-5, -10, 0, 10), width_bucket(1.5::float8, 1.5, 3.5, 7), width_bucket(3, 5, 1, 4)
--@ numeric-66 SAME
SELECT gcd(NULL, 1), lcm(2, NULL), gcd(9223372036854775807, 3), gcd(24::bigint, 36::bigint), lcm(123456789::bigint, 1000::bigint)

--# group datetime fast
--# setup-from shop-setup.sql
--@ datetime-01 REFUSED-EXPECTED issue:#481 the time type is refused
SELECT DATE '2024-03-15', TIMESTAMP '2024-03-15 13:45:10', TIME '13:45:10', INTERVAL '1 day 2 hours'
--@ datetime-02 SAME
SELECT DATE '2024-03-15' + 30, DATE '2024-03-15' - DATE '2024-01-01', DATE '2024-03-15' - 1
--@ datetime-03 SAME
SELECT TIMESTAMP '2024-03-15 13:45:10' + INTERVAL '1 month 3 days', TIMESTAMP '2024-03-15 13:45:10' - INTERVAL '2 hours'
--@ datetime-04 SAME
SELECT TIMESTAMP '2024-03-15 13:45:10' - TIMESTAMP '2024-03-14 12:00:00'
--@ datetime-05 SAME
SELECT extract(year FROM TIMESTAMP '2024-03-15 13:45:10'), extract(month FROM DATE '2024-03-15'), extract(dow FROM DATE '2024-03-15'), extract(doy FROM DATE '2024-03-15'), extract(hour FROM TIMESTAMP '2024-03-15 13:45:10')
--@ datetime-06 SAME
SELECT extract(epoch FROM TIMESTAMP '2024-03-15 13:45:10'), extract(quarter FROM DATE '2024-03-15'), extract(week FROM DATE '2024-03-15')
--@ datetime-07 SAME
SELECT date_trunc('day', TIMESTAMP '2024-03-15 13:45:10'), date_trunc('month', TIMESTAMP '2024-03-15 13:45:10'), date_trunc('year', DATE '2024-03-15')
--@ datetime-08 SAME
SELECT date_part('year', DATE '2024-03-15'), date_part('minute', TIMESTAMP '2024-03-15 13:45:10')
--@ datetime-09 SAME
SELECT to_char(TIMESTAMP '2024-03-15 13:45:10', 'YYYY-MM-DD HH24:MI:SS'), to_char(DATE '2024-03-05', 'DD Mon YYYY'), to_char(DATE '2024-03-05', 'Day')
--@ datetime-10 SAME
SELECT to_date('2024-03-15', 'YYYY-MM-DD'), to_timestamp('2024-03-15 10:00:00', 'YYYY-MM-DD HH24:MI:SS')::timestamp
--@ datetime-11 REFUSED-EXPECTED issue:#500 the function is refused with 0A000
SELECT make_date(2024, 3, 15), make_timestamp(2024, 3, 15, 1, 2, 3), make_interval(days => 3, hours => 2)
--@ datetime-12 SAME
SELECT age(TIMESTAMP '2024-03-15', TIMESTAMP '2023-01-10'), age(DATE '2024-03-15', DATE '2024-03-15')
--@ datetime-13 REFUSED-EXPECTED issue:#481 the time type is refused
SELECT id, created_at::date AS d, created_at::time AS t FROM customers WHERE id <= 3 ORDER BY id
--@ datetime-14 SAME
SELECT id FROM orders WHERE placed_at >= '2024-03-01' AND placed_at < '2024-04-01' ORDER BY id
--@ datetime-15 SAME
SELECT id FROM orders WHERE placed_at BETWEEN '2024-01-01' AND '2024-01-31 23:59:59' ORDER BY id
--@ datetime-16 SAME
SELECT id, placed_at + INTERVAL '7 days' AS due FROM orders WHERE id <= 3 ORDER BY id
--@ datetime-17 SAME
SELECT id, extract(month FROM placed_at)::int AS m, to_char(placed_at, 'YYYY-MM') AS ym FROM orders ORDER BY id LIMIT 5
--@ datetime-18 SAME
SELECT '2024-02-29'::date + INTERVAL '1 year', '2024-01-31'::date + INTERVAL '1 month'
--@ datetime-19 SAME
SELECT '2024-13-01'::date
--@ datetime-20 SAME
SELECT TIMESTAMPTZ '2024-03-15 13:45:10+02', TIMESTAMPTZ '2024-03-15 13:45:10+02' AT TIME ZONE 'UTC'
--@ datetime-21 SAME
SELECT INTERVAL '90 minutes', INTERVAL '1 year 2 months', justify_hours(INTERVAL '50 hours'), extract(epoch FROM INTERVAL '1 hour')
--@ datetime-22 SAME
SELECT date '2024-03-15' < date '2024-03-16', timestamp '2024-03-15 00:00' = date '2024-03-15', (DATE '2024-01-01', DATE '2024-02-01') OVERLAPS (DATE '2024-01-15', DATE '2024-03-01')
--@ datetime-23 REFUSED-EXPECTED issue:#489 a set-returning function in a select list is refused
SELECT generate_series(DATE '2024-01-01', DATE '2024-01-04', INTERVAL '1 day')::date
--@ datetime-24 SAME
SELECT date_trunc('week', TIMESTAMP '2024-03-15 13:45:10'), isfinite(DATE '2024-03-15')
--@ datetime-25 SAME
SELECT (DATE '2024-01-01', DATE '2024-02-01') OVERLAPS (DATE '2024-02-01', DATE '2024-03-01'), (DATE '2024-01-01', DATE '2024-02-01') OVERLAPS (DATE '2024-03-01', DATE '2024-04-01'), (DATE '2024-02-01', DATE '2024-01-01') OVERLAPS (DATE '2024-01-15', DATE '2024-01-16'), (DATE '2024-01-01', DATE '2024-01-01') OVERLAPS (DATE '2024-01-01', DATE '2024-01-01'), (DATE '2024-01-01', DATE '2024-01-01') OVERLAPS (DATE '2024-01-01', DATE '2024-01-02')
--@ datetime-26 SAME
SELECT (TIMESTAMP '2024-01-01 10:00', TIMESTAMP '2024-01-01 12:00') OVERLAPS (TIMESTAMP '2024-01-01 11:00', TIMESTAMP '2024-01-01 13:00'), (TIMESTAMP '2024-01-01 10:00', INTERVAL '2 hours') OVERLAPS (TIMESTAMP '2024-01-01 12:00', INTERVAL '1 hour'), (TIMESTAMP '2024-01-01 10:00', INTERVAL '3 hours') OVERLAPS (TIMESTAMP '2024-01-01 12:00', TIMESTAMP '2024-01-01 14:00'), (DATE '2024-01-01', INTERVAL '10 days') OVERLAPS (DATE '2024-01-05', DATE '2024-01-06')
--@ datetime-27 SAME
SELECT (TIMESTAMPTZ '2024-01-01 10:00+00', TIMESTAMPTZ '2024-01-01 12:00+00') OVERLAPS (TIMESTAMPTZ '2024-01-01 11:00+00', TIMESTAMPTZ '2024-01-01 13:00+00'), (TIMESTAMPTZ '2024-01-01 10:00+00', INTERVAL '1 hour') OVERLAPS (TIMESTAMPTZ '2024-01-01 11:00+00', INTERVAL '1 hour'), (TIMESTAMP '2024-01-01 10:00', TIMESTAMP '2024-01-01 12:00') OVERLAPS (TIMESTAMPTZ '2024-01-01 11:00+00', TIMESTAMPTZ '2024-01-01 13:00+00')
--@ datetime-28 SAME
SELECT (DATE '2024-01-01', NULL::date) OVERLAPS (DATE '2024-01-05', DATE '2024-01-06'), (NULL::date, DATE '2024-01-10') OVERLAPS (DATE '2024-01-05', DATE '2024-01-06'), (DATE '2024-01-01', DATE '2024-01-10') OVERLAPS (DATE '2024-01-05', NULL::date), (NULL::date, NULL::date) OVERLAPS (DATE '2024-01-05', DATE '2024-01-06'), (DATE '2024-01-10', NULL::date) OVERLAPS (DATE '2024-01-05', DATE '2024-01-06'), (DATE '2024-01-01', NULL::date) OVERLAPS (DATE '2024-01-01', DATE '2024-01-06')
--@ datetime-29 SAME
SELECT id FROM orders WHERE (placed_at, INTERVAL '1 day') OVERLAPS (TIMESTAMP '2023-01-01 00:00', TIMESTAMP '2023-06-01 00:00') ORDER BY id
--@ datetime-30 SAME
SELECT (1, 2) OVERLAPS (3, 4)
--@ datetime-31 SAME
SELECT (DATE '2024-01-01', DATE '2024-02-01', DATE '2024-03-01') OVERLAPS (DATE '2024-01-05', DATE '2024-01-06')
--@ datetime-32 SAME
SELECT DATE '2024-01-01' OVERLAPS (DATE '2024-01-05', DATE '2024-01-06')
<<<<<<< HEAD
--@ datetime-33 SAME
SELECT make_interval(days => 3, hours => 2), make_interval(1, 2, 3, 4, 5, 6, 7.5), make_interval(secs => 1.5), make_interval(mins => 90), make_interval(weeks => -1, days => 1), make_interval(), make_interval(years := 2)
--@ datetime-34 SAME
SELECT justify_days(INTERVAL '35 days'), justify_days(INTERVAL '1 month -5 days'), justify_hours(INTERVAL '1 day -2 hours'), justify_hours(INTERVAL '-1 day 2 hours'), justify_interval(INTERVAL '1 month -1 hour'), justify_interval(INTERVAL '-36 hours 40 days'), justify_interval(NULL::interval)
--@ datetime-35 SAME
SELECT isfinite(DATE '2024-03-15'), isfinite(TIMESTAMP '2024-03-15 00:00'), isfinite(TIMESTAMPTZ '2024-03-15 00:00+00'), isfinite(INTERVAL '1 day'), isfinite(NULL::date)
--@ datetime-36 SAME
SELECT make_interval(foo => 1)
--@ datetime-37 SAME
SELECT make_interval(days => 1, days => 2)
--@ datetime-38 SAME
SELECT make_interval(days => 1, 2)
--@ datetime-39 REFUSED-EXPECTED issue:#480 the special input infinity is refused with 0A000
SELECT 'infinity'::timestamp::text
=======
--@ datetime-40 SAME
SELECT TIMESTAMPTZ '2026-01-01 00:00:00+00' AT TIME ZONE 'Asia/Seoul', TIMESTAMP '2026-07-01 12:00' AT TIME ZONE 'America/New_York', timezone('UTC', TIMESTAMPTZ '2024-03-15 13:45:10+02'), TIMESTAMP '2024-03-10 02:30' AT TIME ZONE 'America/New_York', TIMESTAMP '2024-11-03 01:30' AT TIME ZONE 'America/New_York', TIMESTAMPTZ '2024-01-01 00:00+00' AT TIME ZONE INTERVAL '+05:30', TIMESTAMPTZ '2024-01-01 00:00+00' AT TIME ZONE 'UTC+3', NULL::timestamptz AT TIME ZONE 'UTC'
--@ datetime-41 SAME
SELECT TIMESTAMPTZ '2024-01-01 00:00+00' AT TIME ZONE 'Nowhere/Land'
--@ datetime-42 SAME
SELECT age(TIMESTAMP '2026-03-01', TIMESTAMP '2026-01-01'), age(TIMESTAMP '2026-01-31', TIMESTAMP '2025-12-31 12:00'), age(TIMESTAMP '2025-12-31 12:00', TIMESTAMP '2026-01-31'), age(DATE '2024-03-01', DATE '2024-02-29'), age(TIMESTAMP '2000-02-29 13:00', TIMESTAMP '1999-03-31 14:30:15.5'), age(TIMESTAMPTZ '2024-03-15 00:00+00', TIMESTAMPTZ '2023-01-01 00:00+00'), age(TIMESTAMP '2024-01-01', NULL)
--@ datetime-43 SAME
SELECT make_date(2026, 1, 2), make_timestamp(2026, 1, 2, 3, 4, 5), make_timestamp(2026, 1, 2, 3, 4, 5.678901), make_timestamptz(2026, 1, 2, 3, 4, 5), make_timestamptz(2026, 1, 2, 3, 4, 5, 'Asia/Seoul'), make_date(2024, 2, 29)
--@ datetime-44 SAME
SELECT make_date(2023, 2, 29)
--@ datetime-45 SAME
SELECT make_date(0, 1, 1)
--@ datetime-46 SAME
SELECT make_timestamp(2026, 1, 2, 25, 0, 0)
--@ datetime-47 SAME
SELECT to_date('2026-01-02', 'YYYY-MM-DD'), to_date('20240315', 'YYYYMMDD'), to_date('15/03/24', 'DD/MM/YY'), to_date('March 5 2024', 'Month DD YYYY'), to_date('5-Mar-2024', 'DD-Mon-YYYY'), to_timestamp('2026-01-02 15:04:05', 'YYYY-MM-DD HH24:MI:SS'), to_timestamp('01/02/2026 03:04 PM', 'MM/DD/YYYY HH12:MI AM'), to_timestamp('2026-01-02 12:30:45.123', 'YYYY-MM-DD HH24:MI:SS.MS')
--@ datetime-48 SAME
SELECT to_date('2024-02-30', 'YYYY-MM-DD')
--@ datetime-49 SAME
SELECT to_date('abc', 'YYYY')
--@ datetime-50 SAME
SELECT date_bin('15 minutes', TIMESTAMP '2026-01-01 00:20:30', TIMESTAMP '2026-01-01'), date_bin('1 day', TIMESTAMP '2025-12-30 10:00', TIMESTAMP '2026-01-01'), date_bin(INTERVAL '2 hours', TIMESTAMPTZ '2026-01-01 05:10+00', TIMESTAMPTZ '2026-01-01 00:00+00')
--@ datetime-51 SAME
SELECT clock_timestamp() > TIMESTAMPTZ '2020-01-01', statement_timestamp() > TIMESTAMPTZ '2020-01-01', clock_timestamp() >= now()
>>>>>>> 3ca7a6ba3c (postgresql language: AT TIME ZONE, timezone, age, make_date, make_timestamp, make_timestamptz, to_date, to_timestamp with a format, date_bin, clock_timestamp and statement_timestamp (#480))

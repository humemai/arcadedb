-- TPC-H Q1, Q6, Q14 and Q19 of tpch.tsv of the engine tests (fork issue #13), unchanged, over a small data set of
-- the two tables (tpch-setup.sql, seeded: 20 parts and 120 line items). Written by .github/scripts/pg_differential_import.py.
--# group tpch fast
--# setup-from tpch-setup.sql
--@ tpch-q1 SAME
SELECT l_returnflag, l_linestatus, sum(l_quantity) AS sum_qty,
       sum(l_extendedprice) AS sum_base,
       sum(l_extendedprice * (1 - l_discount)) AS sum_disc,
       sum(l_extendedprice * (1 - l_discount) * (1 + l_tax)) AS sum_charge,
       avg(l_quantity) AS avg_qty, avg(l_extendedprice) AS avg_price,
       avg(l_discount) AS avg_disc, count(*) AS n
FROM lineitem WHERE l_shipdate <= DATE '1998-09-02'
GROUP BY l_returnflag, l_linestatus ORDER BY l_returnflag, l_linestatus
--@ tpch-q6 SAME
SELECT sum(l_extendedprice * l_discount) AS revenue, count(*) AS n FROM lineitem
WHERE l_shipdate >= DATE '1994-01-01' AND l_shipdate < DATE '1995-01-01'
  AND l_discount BETWEEN 0.05 AND 0.07 AND l_quantity < 24
--@ tpch-q14 SAME
select
         100.00 * sum(case
                  when p_type like 'PROMO%'
                  then l_extendedprice*(1-l_discount)
                  else 0
         end) / sum(l_extendedprice * (1 - l_discount)) as promo_revenue
from
         lineitem,
         part
where
         l_partkey = p_partkey
         and l_shipdate >= date '1995-09-01'
         and l_shipdate < date '1995-09-01' + interval '1' month
--@ tpch-q19 SAME
select
         sum(l_extendedprice * (1 - l_discount) ) as revenue
from
         lineitem,
         part
where
         (
                     p_partkey = l_partkey
                     and p_brand = 'Brand#12'
                     and p_container in ( 'SM CASE', 'SM BOX', 'SM PACK', 'SM PKG')
                     and l_quantity >= 1 and l_quantity <= 1 + 10
                     and p_size between 1 and 5
                     and l_shipmode in ('AIR', 'AIR REG')
                     and l_shipinstruct = 'DELIVER IN PERSON'
         )
         or
         (
                     p_partkey = l_partkey
                     and p_brand = 'Brand#23'
                     and p_container in ('MED BAG', 'MED BOX', 'MED PKG', 'MED PACK')
                     and l_quantity >= 10 and l_quantity <= 10 + 10
                     and p_size between 1 and 10
                     and l_shipmode in ('AIR', 'AIR REG')
                     and l_shipinstruct = 'DELIVER IN PERSON'
         )
         or
                     (
                     p_partkey = l_partkey
                     and p_brand = 'Brand#34'
                     and p_container in ( 'LG CASE', 'LG BOX', 'LG PACK', 'LG PKG')
                     and l_quantity >= 20 and l_quantity <= 20 + 10
                     and p_size between 1 and 15
                     and l_shipmode in ('AIR', 'AIR REG')
                     and l_shipinstruct = 'DELIVER IN PERSON'
         )

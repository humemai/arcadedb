<!--
Written by .github/scripts/pg_regress_page.py from e2e/src/test/resources/pgregress/result. Do not edit by hand.

The quoted statements are from PostgreSQL's regression tests, under the PostgreSQL License.

SPDX-FileCopyrightText: 2021-present Arcade Data Ltd (info@arcadedata.com)
SPDX-FileCopyrightText: 1996-2026 PostgreSQL Global Development Group
SPDX-FileCopyrightText: 1994 The Regents of the University of California
SPDX-License-Identifier: Apache-2.0 AND PostgreSQL
-->

# PostgreSQL's regression files on the `postgresql` language

Each statement of PostgreSQL's regression files ran on PostgreSQL and on the `postgresql` language of this fork, and got one verdict by the [rules](postgresql-regression-rules.md). This page holds the counts of one run. Fork only (`humemai/arcadedb`, a prototype).

| | |
| --- | --- |
| PostgreSQL | PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5), `C` collation |
| regression files | tag `REL_18_7`, commit `f5c41f6681`, 237 files |
| engine | [`6f84ec4bdc`](https://github.com/humemai/arcadedb/commit/6f84ec4bdcee5cb4da168cb6f35a530dfda01e17) |
| CI run | none, a host job of the mini |
| date | 2026-12-12 (UTC) |

## Counts

| verdict | statements | share of all statements |
| --- | ---: | ---: |
| passed | 9,559 | 18.5% |
| refused, `0A000` | 13,703 | 26.6% |
| refused, other code | 671 | 1.3% |
| wrong | 397 | 0.8% |
| blocked | 22,666 | 43.9% |
| out of scope | 4,602 | 8.9% |
| all | 51,598 | 100% |

| verdict | rule, in short |
| --- | --- |
| passed | the same result on both, or the same SQLSTATE on both |
| refused | an error where PostgreSQL succeeds, or `0A000` where PostgreSQL raises another error |
| wrong | another result or other table contents, success where PostgreSQL raises an error, another code than PostgreSQL (`0A000` aside), a crash, or a timeout |
| blocked | not judged: the two sides cannot be made to agree on what the statement uses or depends on |
| out of scope | one of the entries of a closed list |

24,330 statements were judged, and 4,181 of them on a table that the harness had copied from PostgreSQL into ArcadeDB through the engine's own API. 2,813 `psql` commands never reach a server and are not statements, and 477 statements that `psql` does not send are not counted either.

A check of the harness: not repeated in this run; in the CI run [48109756421](https://github.com/humemai/arcadedb/actions/runs/48109756421) of engine [`7313fd6ace`](https://github.com/humemai/arcadedb/commit/7313fd6acee74784cb3d3f56d82b800cc59a489b), with a second PostgreSQL server as the side under test, all 237 files gave only passed (46,995 statements) and out of scope (4,603).

## Wrong statements, by cause

397 statements are wrong, in 23 groups of one cause each. Each group has the issue that tracks it, with an example. A statement is named by its file and the line of the file where it starts, and is quoted on one line, cut after 120 characters. The two codes are the SQLSTATE of PostgreSQL and the one of `postgresql`; `00000` is success.

| cause | issue | wrong statements |
| --- | --- | ---: |
| Another answer than PostgreSQL's for a single statement (one-off differences, to split) | [#550](https://github.com/humemai/arcadedb/issues/550) | 133 |
| A statement that PostgreSQL refuses for a missing privilege succeeds (kept as a [listed difference](postgresql-differences.md#kept-differences)) | [#176](https://github.com/humemai/arcadedb/issues/176) | 67 |
| A statement that PostgreSQL refuses succeeds (one-off differences, to split) | [#559](https://github.com/humemai/arcadedb/issues/559) | 30 |
| Another SQLSTATE than PostgreSQL's where both refuse (one-off differences, to split) | [#557](https://github.com/humemai/arcadedb/issues/557) | 30 |
| A sequence made by `serial` answers other values than PostgreSQL after DDL on its table | [#561](https://github.com/humemai/arcadedb/issues/561) | 29 |
| A DROP or ALTER that other objects depend on succeeds where PostgreSQL refuses it | [#555](https://github.com/humemai/arcadedb/issues/555) | 22 |
| FETCH and CLOSE of a cursor that the statements declared answer that the cursor does not exist | [#556](https://github.com/humemai/arcadedb/issues/556) | 19 |
| A call of a function that a test file creates answers 42883 where PostgreSQL raises another error | [#260](https://github.com/humemai/arcadedb/issues/260) | 13 |
| The `jsonpath` type is not a type of the language: values answer as text and bad input is not refused | [#564](https://github.com/humemai/arcadedb/issues/564) | 9 |
| ON CONFLICT on a table named excluded answers 42702 | [#207](https://github.com/humemai/arcadedb/issues/207) | 6 |
| A `json` or `jsonb` value reads back as another text than PostgreSQL's | [#567](https://github.com/humemai/arcadedb/issues/567) | 6 |
| A `timestamptz` value answers as ISO text with `T` and `Z` where PostgreSQL answers its session format with the session's zone | [#558](https://github.com/humemai/arcadedb/issues/558) | 6 |
| `to_char` of a number answers other text than PostgreSQL | [#562](https://github.com/humemai/arcadedb/issues/562) | 6 |
| An outer aggregate over a nested WITH succeeds where PostgreSQL refuses it | [#194](https://github.com/humemai/arcadedb/issues/194) | 5 |
| After a refused SET of a setting that changes answers, a statement answers as without it | [#261](https://github.com/humemai/arcadedb/issues/261) | 3 |
| Typed tables (`CREATE TABLE ... OF type`) are not refused as PostgreSQL refuses their ALTER | [#552](https://github.com/humemai/arcadedb/issues/552) | 3 |
| A set-returning function beside other select items or with DISTINCT ON answers other rows | [#554](https://github.com/humemai/arcadedb/issues/554) | 2 |
| Combinations of VACUUM options that PostgreSQL refuses succeed | [#551](https://github.com/humemai/arcadedb/issues/551) | 2 |
| A reference to a whole row answers 42703 instead of 0A000 | [#205](https://github.com/humemai/arcadedb/issues/205) | 2 |
| A constant division by zero in a branch that never runs succeeds | [#196](https://github.com/humemai/arcadedb/issues/196) | 1 |
| CREATE TABLE accepts two constraints of one name | [#195](https://github.com/humemai/arcadedb/issues/195) | 1 |
| jsonb_path_query and its relatives answer other rows or errors than PostgreSQL | [#566](https://github.com/humemai/arcadedb/issues/566) | 1 |
| Numeric `^` with a huge exponent crashes | [#563](https://github.com/humemai/arcadedb/issues/563) | 1 |
| all | | 397 |

<details>
<summary>#550: 133 statements</summary>

Another answer than PostgreSQL's for a single statement (one-off differences, to split)

| file and line | codes | statement |
| --- | --- | --- |
| [text:32](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/text.sql#L32) | 00000 / 00000 | `select concat(1,2,3,'hello',true, false, to_date('20100309','YYYYMMDD'));` |
| [text:34](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/text.sql#L34) | 00000 / 00000 | `select concat_ws('#',1,2,3,'hello',true, false, to_date('20100309','YYYYMMDD'));` |
| [numeric:939](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L939) | 00000 / 00000 | `SELECT width_bucket(0, -1e100::float8, 1, 10);` |
| [numeric:941](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L941) | 00000 / 00000 | `SELECT width_bucket(1, 1e100::float8, 0, 10);` |
| [numeric:944](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L944) | 00000 / 00000 | `SELECT oper, low, high, cnt, width_bucket(oper, low, high, cnt) FROM (SELECT 1.797e+308::float8 AS big, 5e-324::float8 A ...` |
| [numeric:1242](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L1242) | 00000 / 00000 | `select trim_scale((0.1 - 2e-16383) * (0.1 - 3e-16383));` |
| [timestamp:41](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamp.sql#L41) | 00000 / 00000 | `SELECT count(*) AS two FROM TIMESTAMP_TBL WHERE d1 = timestamp(2) without time zone 'now';` |
| [timestamptz:391](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L391) | 00000 / 00000 | `SELECT to_char(now(), 'OF') as "OF", to_char(now(), 'TZH:TZM') as "TZH:TZM";` |
| [timestamptz:393](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L393) | 00000 / 00000 | `SELECT to_char(now(), 'OF') as "OF", to_char(now(), 'TZH:TZM') as "TZH:TZM";` |
| [timestamptz:395](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L395) | 00000 / 00000 | `SELECT to_char(now(), 'OF') as "OF", to_char(now(), 'TZH:TZM') as "TZH:TZM";` |
| [timestamptz:397](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L397) | 00000 / 00000 | `SELECT to_char(now(), 'OF') as "OF", to_char(now(), 'TZH:TZM') as "TZH:TZM";` |
| [timestamptz:399](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L399) | 00000 / 00000 | `SELECT to_char(now(), 'OF') as "OF", to_char(now(), 'TZH:TZM') as "TZH:TZM";` |
| [timestamptz:401](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L401) | 00000 / 00000 | `SELECT to_char(now(), 'OF') as "OF", to_char(now(), 'TZH:TZM') as "TZH:TZM";` |
| [timestamptz:403](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L403) | 00000 / 00000 | `SELECT to_char(now(), 'OF') as "OF", to_char(now(), 'TZH:TZM') as "TZH:TZM";` |
| [timestamptz:405](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L405) | 00000 / 00000 | `SELECT to_char(now(), 'OF') as "OF", to_char(now(), 'TZH:TZM') as "TZH:TZM";` |
| [timestamptz:412](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L412) | 00000 / 00000 | `SELECT to_char(now(), 'of') as "of", to_char(now(), 'tzh:tzm') as "tzh:tzm";` |
| [timestamptz:414](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L414) | 00000 / 00000 | `SELECT to_char(now(), 'of') as "of", to_char(now(), 'tzh:tzm') as "tzh:tzm";` |
| [timestamptz:416](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L416) | 00000 / 00000 | `SELECT to_char(now(), 'of') as "of", to_char(now(), 'tzh:tzm') as "tzh:tzm";` |
| [timestamptz:418](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L418) | 00000 / 00000 | `SELECT to_char(now(), 'of') as "of", to_char(now(), 'tzh:tzm') as "tzh:tzm";` |
| [timestamptz:420](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L420) | 00000 / 00000 | `SELECT to_char(now(), 'of') as "of", to_char(now(), 'tzh:tzm') as "tzh:tzm";` |
| [timestamptz:422](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L422) | 00000 / 00000 | `SELECT to_char(now(), 'of') as "of", to_char(now(), 'tzh:tzm') as "tzh:tzm";` |
| [timestamptz:424](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L424) | 00000 / 00000 | `SELECT to_char(now(), 'of') as "of", to_char(now(), 'tzh:tzm') as "tzh:tzm";` |
| [timestamptz:426](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L426) | 00000 / 00000 | `SELECT to_char(now(), 'of') as "of", to_char(now(), 'tzh:tzm') as "tzh:tzm";` |
| [horology:577](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L577) | 00000 / 00000 | `SELECT to_date('-44-02-01','YYYY-MM-DD');` |
| [horology:672](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L672) | 00000 / 00000 | `SELECT to_date('0000-02-01','YYYY-MM-DD');` |
| [horology:694](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L694) | 00000 / 00000 | `SELECT to_char('2012-12-12 12:00'::timestamptz, 'YYYY-MM-DD HH:MI:SS TZ');` |
| [horology:700](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L700) | 00000 / 00000 | `SELECT to_char('2012-12-12 12:00'::timestamptz, 'YYYY-MM-DD HH:MI:SS TZ');` |
| [expressions:40](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/expressions.sql#L40) | 00000 / 00000 | `SELECT current_schema;` |
| [expressions:42](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/expressions.sql#L42) | 00000 / 00000 | `SELECT current_schema;` |
| [constraints:133](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/constraints.sql#L133) | 00000 / 00000 | `SELECT 'seven' AS one, nextval('insert_seq');` |
| [constraints:137](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/constraints.sql#L137) | 00000 / 00000 | `SELECT 'eight' AS one, currval('insert_seq');` |
| [constraints:634](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/constraints.sql#L634) | 00000 / 00000 | `ALTER TABLE notnull_tbl1 ALTER a DROP NOT NULL;` |
| [random:262](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/random.sql#L262) | 00000 / 00000 | `SELECT random() FROM generate_series(1, 10);` |
| [groupingsets:151](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/groupingsets.sql#L151) | 00000 / 00000 | `select g as alias1, g as alias2 from generate_series(1,3) g group by alias1, rollup(alias2);` |
| [identity:253](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/identity.sql#L253) | 00000 / 00000 | `SELECT table_name, column_name, is_identity, identity_generation FROM information_schema.columns WHERE table_name = 'ite ...` |
| [tsrf:153](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/tsrf.sql#L153) | 00000 / 00000 | `SELECT DISTINCT ON (g) a, b, generate_series(1,3) g FROM (VALUES (3, 2), (3,1), (1,1), (1,4), (5,3), (5,1)) AS t(a, b);` |
| [stats_ext:226](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/stats_ext.sql#L226) | 00000 / 00000 | `INSERT INTO ab1 SELECT x / 10, x / 3, '2020-10-01'::timestamp + x * interval '1 day', '2020-10-01'::timestamptz + x * in ...` |
| [window:484](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L484) | 00000 / 00000 | `select x, y, first_value(y) over w, last_value(y) over w from (select x, x as y from generate_series(1,5) as x union all ...` |
| [window:986](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L986) | 00000 / 00000 | `select first_value(salary) over(order by enroll_date groups between 1 preceding and 1 following), lead(salary) over(orde ...` |
| [window:991](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L991) | 00000 / 00000 | `select last_value(salary) over(order by enroll_date groups between 1 preceding and 1 following), lag(salary) over(order ...` |
| [window:995](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L995) | 00000 / 00000 | `select first_value(salary) over(order by enroll_date groups between 1 following and 3 following exclude current row), le ...` |
| [window:1002](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L1002) | 00000 / 00000 | `select last_value(salary) over(order by enroll_date groups between 1 following and 3 following exclude group), lag(salar ...` |
| [window:1415](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L1415) | 00000 / 00000 | `SELECT * FROM (SELECT *, count(salary) OVER (PARTITION BY depname \|\| '') c1, -- w1 row_number() OVER (PARTITION BY depna ...` |
| [window:2038](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L2038) | 00000 / 00000 | `SELECT to_char(SUM(n::float8) OVER (ORDER BY i ROWS BETWEEN CURRENT ROW AND 1 FOLLOWING),'999999999999999999999D9') FROM ...` |
| [jsonpath:6](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L6) | 00000 / 00000 | `select 'lax $'::jsonpath;` |
| [jsonpath:7](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L7) | 00000 / 00000 | `select '$.a'::jsonpath;` |
| [jsonpath:8](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L8) | 00000 / 00000 | `select '$.a.v'::jsonpath;` |
| [jsonpath:9](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L9) | 00000 / 00000 | `select '$.a.*'::jsonpath;` |
| [jsonpath:11](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L11) | 00000 / 00000 | `select '$.a[*]'::jsonpath;` |
| [jsonpath:12](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L12) | 00000 / 00000 | `select '$.a[*][*]'::jsonpath;` |
| [jsonpath:16](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L16) | 00000 / 00000 | `select '$[*].a'::jsonpath;` |
| [jsonpath:17](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L17) | 00000 / 00000 | `select '$[*][0].a.b'::jsonpath;` |
| [jsonpath:32](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L32) | 00000 / 00000 | `select '"\b\f\r\n\t\v\"\''\\"'::jsonpath;` |
| [jsonpath:33](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L33) | 00000 / 00000 | `select '"\x50\u0067\u{53}\u{051}\u{00004C}"'::jsonpath;` |
| [jsonpath:35](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L35) | 00000 / 00000 | `select '"\z"'::jsonpath;` |
| [jsonpath:37](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L37) | 00000 / 00000 | `select '$.g ? ($.a == 1)'::jsonpath;` |
| [jsonpath:38](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L38) | 00000 / 00000 | `select '$.g ? (@ == 1)'::jsonpath;` |
| [jsonpath:39](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L39) | 00000 / 00000 | `select '$.g ? (@.a == 1)'::jsonpath;` |
| [jsonpath:40](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L40) | 00000 / 00000 | `select '$.g ? (@.a == 1 \|\| @.a == 4)'::jsonpath;` |
| [jsonpath:41](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L41) | 00000 / 00000 | `select '$.g ? (@.a == 1 && @.a == 4)'::jsonpath;` |
| [jsonpath:42](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L42) | 00000 / 00000 | `select '$.g ? (@.a == 1 \|\| @.a == 4 && @.b == 7)'::jsonpath;` |
| [jsonpath:43](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L43) | 00000 / 00000 | `select '$.g ? (@.a == 1 \|\| !(@.a == 4) && @.b == 7)'::jsonpath;` |
| [jsonpath:44](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L44) | 00000 / 00000 | `select '$.g ? (@.a == 1 \|\| !(@.x >= 123 \|\| @.a == 4) && @.b == 7)'::jsonpath;` |
| [jsonpath:45](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L45) | 00000 / 00000 | `select '$.g ? (@.x >= @[*]?(@.a > "abc"))'::jsonpath;` |
| [jsonpath:47](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L47) | 00000 / 00000 | `select '$.g ? (exists (@.x))'::jsonpath;` |
| [jsonpath:48](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L48) | 00000 / 00000 | `select '$.g ? (exists (@.x ? (@ == 14)))'::jsonpath;` |
| [jsonpath:49](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L49) | 00000 / 00000 | `select '$.g ? ((@.x >= 123 \|\| @.a == 4) && exists (@.x ? (@ == 14)))'::jsonpath;` |
| [jsonpath:52](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L52) | 00000 / 00000 | `select '$a'::jsonpath;` |
| [jsonpath:53](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L53) | 00000 / 00000 | `select '$a.b'::jsonpath;` |
| [jsonpath:54](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L54) | 00000 / 00000 | `select '$a[*]'::jsonpath;` |
| [jsonpath:55](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L55) | 00000 / 00000 | `select '$.g ? (@.zip == $zip)'::jsonpath;` |
| [jsonpath:61](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L61) | 00000 / 00000 | `select '$.last'::jsonpath;` |
| [jsonpath:90](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L90) | 00000 / 00000 | `select '$ ? (@ starts with "abc")'::jsonpath;` |
| [jsonpath:91](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L91) | 00000 / 00000 | `select '$ ? (@ starts with $var)'::jsonpath;` |
| [jsonpath:105](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L105) | 00000 / 00000 | `select '$ < 1'::jsonpath;` |
| [jsonpath:106](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L106) | 00000 / 00000 | `select '($ < 1) \|\| $.a.b <= $x'::jsonpath;` |
| [jsonpath:115](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L115) | 00000 / 00000 | `select '($)'::jsonpath;` |
| [jsonpath:116](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L116) | 00000 / 00000 | `select '(($))'::jsonpath;` |
| [jsonpath:119](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L119) | 00000 / 00000 | `select '$ ? (@.a < 1)'::jsonpath;` |
| [jsonpath:120](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L120) | 00000 / 00000 | `select '$ ? (@.a < -1)'::jsonpath;` |
| [jsonpath:122](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L122) | 00000 / 00000 | `select '$ ? (@.a < .1)'::jsonpath;` |
| [jsonpath:123](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L123) | 00000 / 00000 | `select '$ ? (@.a < -.1)'::jsonpath;` |
| [jsonpath:125](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L125) | 00000 / 00000 | `select '$ ? (@.a < 0.1)'::jsonpath;` |
| [jsonpath:126](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L126) | 00000 / 00000 | `select '$ ? (@.a < -0.1)'::jsonpath;` |
| [jsonpath:128](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L128) | 00000 / 00000 | `select '$ ? (@.a < 10.1)'::jsonpath;` |
| [jsonpath:129](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L129) | 00000 / 00000 | `select '$ ? (@.a < -10.1)'::jsonpath;` |
| [jsonpath:131](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L131) | 00000 / 00000 | `select '$ ? (@.a < 1e1)'::jsonpath;` |
| [jsonpath:132](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L132) | 00000 / 00000 | `select '$ ? (@.a < -1e1)'::jsonpath;` |
| [jsonpath:134](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L134) | 00000 / 00000 | `select '$ ? (@.a < .1e1)'::jsonpath;` |
| [jsonpath:135](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L135) | 00000 / 00000 | `select '$ ? (@.a < -.1e1)'::jsonpath;` |
| [jsonpath:137](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L137) | 00000 / 00000 | `select '$ ? (@.a < 0.1e1)'::jsonpath;` |
| [jsonpath:138](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L138) | 00000 / 00000 | `select '$ ? (@.a < -0.1e1)'::jsonpath;` |
| [jsonpath:140](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L140) | 00000 / 00000 | `select '$ ? (@.a < 10.1e1)'::jsonpath;` |
| [jsonpath:141](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L141) | 00000 / 00000 | `select '$ ? (@.a < -10.1e1)'::jsonpath;` |
| [jsonpath:143](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L143) | 00000 / 00000 | `select '$ ? (@.a < 1e-1)'::jsonpath;` |
| [jsonpath:144](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L144) | 00000 / 00000 | `select '$ ? (@.a < -1e-1)'::jsonpath;` |
| [jsonpath:146](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L146) | 00000 / 00000 | `select '$ ? (@.a < .1e-1)'::jsonpath;` |
| [jsonpath:147](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L147) | 00000 / 00000 | `select '$ ? (@.a < -.1e-1)'::jsonpath;` |
| [jsonpath:149](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L149) | 00000 / 00000 | `select '$ ? (@.a < 0.1e-1)'::jsonpath;` |
| [jsonpath:150](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L150) | 00000 / 00000 | `select '$ ? (@.a < -0.1e-1)'::jsonpath;` |
| [jsonpath:152](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L152) | 00000 / 00000 | `select '$ ? (@.a < 10.1e-1)'::jsonpath;` |
| [jsonpath:153](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L153) | 00000 / 00000 | `select '$ ? (@.a < -10.1e-1)'::jsonpath;` |
| [jsonpath:155](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L155) | 00000 / 00000 | `select '$ ? (@.a < 1e+1)'::jsonpath;` |
| [jsonpath:156](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L156) | 00000 / 00000 | `select '$ ? (@.a < -1e+1)'::jsonpath;` |
| [jsonpath:158](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L158) | 00000 / 00000 | `select '$ ? (@.a < .1e+1)'::jsonpath;` |
| [jsonpath:159](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L159) | 00000 / 00000 | `select '$ ? (@.a < -.1e+1)'::jsonpath;` |
| [jsonpath:161](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L161) | 00000 / 00000 | `select '$ ? (@.a < 0.1e+1)'::jsonpath;` |
| [jsonpath:162](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L162) | 00000 / 00000 | `select '$ ? (@.a < -0.1e+1)'::jsonpath;` |
| [jsonpath:164](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L164) | 00000 / 00000 | `select '$ ? (@.a < 10.1e+1)'::jsonpath;` |
| [jsonpath:165](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L165) | 00000 / 00000 | `select '$ ? (@.a < -10.1e+1)'::jsonpath;` |
| [jsonpath:175](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L175) | 00000 / 00000 | `select '0.000e1'::jsonpath;` |
| [jsonpath:176](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L176) | 00000 / 00000 | `select '0.000e2'::jsonpath;` |
| [jsonpath:177](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L177) | 00000 / 00000 | `select '0.000e3'::jsonpath;` |
| [jsonpath:179](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L179) | 00000 / 00000 | `select '0.0010e-1'::jsonpath;` |
| [jsonpath:180](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L180) | 00000 / 00000 | `select '0.0010e+1'::jsonpath;` |
| [jsonpath:181](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L181) | 00000 / 00000 | `select '0.0010e+2'::jsonpath;` |
| [jsonpath:182](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L182) | 00000 / 00000 | `select '.001'::jsonpath;` |
| [jsonpath:183](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L183) | 00000 / 00000 | `select '.001e1'::jsonpath;` |
| [jsonpath:184](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L184) | 00000 / 00000 | `select '1.'::jsonpath;` |
| [jsonpath:185](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L185) | 00000 / 00000 | `select '1.e1'::jsonpath;` |
| [jsonpath:193](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L193) | 00000 / 00000 | `select '1e3'::jsonpath;` |
| [jsonpath:194](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L194) | 00000 / 00000 | `select '1.e3'::jsonpath;` |
| [jsonpath:197](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L197) | 00000 / 00000 | `select '1.2e3'::jsonpath;` |
| [jsonpath_encoding:22](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath_encoding.sql#L22) | 00000 / 00000 | `SELECT '"\uaBcD"'::jsonpath;` |
| [jsonpath_encoding:25](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath_encoding.sql#L25) | 00000 / 00000 | `select '"\ud83d\ude04\ud83d\udc36"'::jsonpath as correct_in_utf8;` |
| [jsonpath_encoding:32](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath_encoding.sql#L32) | 00000 / 00000 | `select '"the Copyright \u00a9 sign"'::jsonpath as correct_in_utf8;` |
| [jsonpath_encoding:33](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath_encoding.sql#L33) | 00000 / 00000 | `select '"dollar \u0024 character"'::jsonpath as correct_everywhere;` |
| [jsonpath_encoding:45](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath_encoding.sql#L45) | 00000 / 00000 | `SELECT '$."\uaBcD"'::jsonpath;` |
| [jsonpath_encoding:48](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath_encoding.sql#L48) | 00000 / 00000 | `select '$."\ud83d\ude04\ud83d\udc36"'::jsonpath as correct_in_utf8;` |
| [jsonpath_encoding:55](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath_encoding.sql#L55) | 00000 / 00000 | `select '$."the Copyright \u00a9 sign"'::jsonpath as correct_in_utf8;` |
| [jsonpath_encoding:56](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath_encoding.sql#L56) | 00000 / 00000 | `select '$."dollar \u0024 character"'::jsonpath as correct_everywhere;` |
| [sqljson_queryfuncs:378](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sqljson_queryfuncs.sql#L378) | 00000 / 00000 | `SELECT check_clause FROM information_schema.check_constraints WHERE constraint_name LIKE 'test_jsonb_constraint%' ORDER ...` |
| [with:1218](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1218) | 00000 / 00000 | `WITH RECURSIVE tab(id_key,link) AS (VALUES (1,17), (2,17), (3,17), (4,17), (6,17), (5,17)), iter (id_key, row_type, link ...` |

</details>

<details>
<summary>#176: 67 statements</summary>

A statement that PostgreSQL refuses for a missing privilege succeeds (kept as a [listed difference](postgresql-differences.md#kept-differences))

| file and line | codes | statement |
| --- | --- | --- |
| [privileges:249](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L249) | 42501 / 00000 | `INSERT INTO atest2 VALUES ('foo', true);` |
| [privileges:252](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L252) | 42501 / 00000 | `UPDATE atest2 SET col2 = NOT col2;` |
| [privileges:255](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L255) | 42501 / 00000 | `DELETE FROM atest2;` |
| [privileges:256](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L256) | 42501 / 00000 | `TRUNCATE atest2;` |
| [privileges:271](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L271) | 42501 / 00000 | `INSERT INTO atest2 VALUES ('foo', true);` |
| [privileges:274](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L274) | 42501 / 00000 | `SELECT * FROM atest1;` |
| [privileges:275](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L275) | 42501 / 00000 | `SELECT * FROM atest2;` |
| [privileges:289](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L289) | 42501 / 00000 | `SELECT * FROM atest2;` |
| [privileges:290](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L290) | 42501 / 00000 | `INSERT INTO atest1 VALUES (2, 'two');` |
| [privileges:291](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L291) | 42501 / 00000 | `INSERT INTO atest2 VALUES ('foo', true);` |
| [privileges:292](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L292) | 42501 / 00000 | `INSERT INTO atest1 SELECT 1, b FROM atest1;` |
| [privileges:293](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L293) | 42501 / 00000 | `UPDATE atest1 SET a = 1 WHERE a = 2;` |
| [privileges:295](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L295) | 42501 / 00000 | `UPDATE atest2 SET col2 = NOT col2;` |
| [privileges:299](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L299) | 42501 / 00000 | `DELETE FROM atest2;` |
| [privileges:300](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L300) | 42501 / 00000 | `TRUNCATE atest2;` |
| [privileges:308](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L308) | 42501 / 00000 | `SELECT * FROM atest1 WHERE ( b IN ( SELECT col1 FROM atest2 ) );` |
| [privileges:309](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L309) | 42501 / 00000 | `SELECT * FROM atest2 WHERE ( col1 IN ( SELECT b FROM atest1 ) );` |
| [privileges:411](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L411) | 42501 / 00000 | `SELECT * FROM atest3;` |
| [privileges:424](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L424) | 42501 / 00000 | `DELETE FROM atest3;` |
| [privileges:429](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L429) | 42501 / 00000 | `DELETE FROM atest3;` |
| [privileges:456](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L456) | 42501 / 00000 | `select * from ((select a.q1 as x from int8_tbl a offset 0) union all (select b.q2 as x from int8_tbl b offset 0)) ss whe ...` |
| [privileges:463](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L463) | 42501 / 00000 | `select * from ((select a.q1 as x, random() from int8_tbl a where q1 > 0) union all (select b.q2 as x, random() from int8 ...` |
| [privileges:499](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L499) | 42501 / 00000 | `SELECT * FROM atest5;` |
| [privileges:502](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L502) | 42501 / 00000 | `SELECT two FROM atest5;` |
| [privileges:508](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L508) | 42501 / 00000 | `SELECT 1 FROM atest5 a JOIN atest5 b USING (two);` |
| [privileges:509](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L509) | 42501 / 00000 | `SELECT 1 FROM atest5 a NATURAL JOIN atest5 b;` |
| [privileges:519](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L519) | 42501 / 00000 | `SELECT * FROM (atest5 a JOIN atest5 b USING (one));` |
| [privileges:520](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L520) | 42501 / 00000 | `SELECT a.* FROM (atest5 a JOIN atest5 b USING (one));` |
| [privileges:530](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L530) | 42501 / 00000 | `SELECT 1 FROM atest5 WHERE two = 2;` |
| [privileges:531](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L531) | 42501 / 00000 | `SELECT * FROM atest1, atest5;` |
| [privileges:534](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L534) | 42501 / 00000 | `SELECT atest1.*,atest5.one FROM atest1 JOIN atest5 ON (atest1.a = atest5.two);` |
| [privileges:536](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L536) | 42501 / 00000 | `SELECT one, two FROM atest5;` |
| [privileges:542](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L542) | 42501 / 00000 | `SELECT one, two FROM atest5 NATURAL JOIN atest6;` |
| [privileges:557](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L557) | 42501 / 00000 | `INSERT INTO atest5 (three) VALUES (4);` |
| [privileges:558](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L558) | 42501 / 00000 | `INSERT INTO atest5 VALUES (5,5,5);` |
| [privileges:560](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L560) | 42501 / 00000 | `UPDATE atest5 SET one = 8;` |
| [privileges:561](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L561) | 42501 / 00000 | `UPDATE atest5 SET three = 5, one = 2;` |
| [privileges:566](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L566) | 42501 / 00000 | `INSERT INTO atest5(two) VALUES (6) ON CONFLICT (two) DO UPDATE set three = 10 RETURNING atest5.three;` |
| [privileges:573](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L573) | 42501 / 00000 | `INSERT INTO atest5(two) VALUES (6) ON CONFLICT (two) DO UPDATE set three = EXCLUDED.three;` |
| [privileges:574](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L574) | 42501 / 00000 | `INSERT INTO atest5(two) VALUES (6) ON CONFLICT (two) DO UPDATE set one = 8;` |
| [privileges:575](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L575) | 42501 / 00000 | `INSERT INTO atest5(three) VALUES (4) ON CONFLICT (two) DO UPDATE set three = 10;` |
| [privileges:578](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L578) | 42501 / 00000 | `INSERT INTO atest5(four) VALUES (4);` |
| [privileges:584](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L584) | 42501 / 00000 | `INSERT INTO atest5(four) VALUES (4) ON CONFLICT (four) DO UPDATE set three = 3;` |
| [privileges:585](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L585) | 42501 / 00000 | `INSERT INTO atest5(four) VALUES (4) ON CONFLICT ON CONSTRAINT atest5_four_key DO UPDATE set three = 3;` |
| [privileges:600](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L600) | 42501 / 00000 | `SELECT one FROM atest5;` |
| [privileges:601](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L601) | 42501 / 00000 | `UPDATE atest5 SET one = 1;` |
| [privileges:699](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L699) | 42501 / 00000 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED AND t.b IS NOT NULL THEN DELETE;` |
| [privileges:786](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L786) | 42501 / 00000 | `SELECT one FROM atest5 NATURAL JOIN atest6;` |
| [privileges:800](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L800) | 42501 / 00000 | `SELECT * FROM atest6;` |
| [privileges:801](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L801) | 42501 / 00000 | `SELECT 1 FROM atest6;` |
| [privileges:804](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L804) | 42501 / 00000 | `DELETE FROM atest5 WHERE one = 1;` |
| [privileges:895](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L895) | 42501 / 00000 | `SELECT col1 FROM atest2 WHERE col2 = true;` |
| [privileges:919](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L919) | 42501 / 00000 | `SELECT '{1}'::int4[]::int8[];` |
| [privileges:1109](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L1109) | 42501 / 00000 | `TRUNCATE atest3;` |
| [privileges:1583](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L1583) | 42501 / 00000 | `DELETE FROM datdba_only;` |
| [privileges:1586](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L1586) | 42501 / 00000 | `INSERT INTO datdba_only DEFAULT VALUES;` |
| [merge:127](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/merge.sql#L127) | 42501 / 00000 | `MERGE INTO target USING (SELECT 1) ON true WHEN MATCHED THEN DO NOTHING;` |
| [merge:134](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/merge.sql#L134) | 42501 / 00000 | `MERGE INTO target USING source2 ON target.tid = source2.sid WHEN MATCHED THEN UPDATE SET balance = 0;` |
| [merge:143](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/merge.sql#L143) | 42501 / 00000 | `MERGE INTO target USING source2 ON target.tid = source2.sid WHEN MATCHED THEN UPDATE SET balance = 0;` |
| [merge:152](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/merge.sql#L152) | 42501 / 00000 | `MERGE INTO target2 USING source ON target2.tid = source.sid WHEN MATCHED THEN DELETE;` |
| [merge:158](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/merge.sql#L158) | 42501 / 00000 | `MERGE INTO target2 USING source ON target2.tid = source.sid WHEN NOT MATCHED THEN INSERT DEFAULT VALUES;` |
| [create_role:119](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/create_role.sql#L119) | 42501 / 00000 | `DROP INDEX tenant_idx;` |
| [create_role:120](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/create_role.sql#L120) | 42501 / 00000 | `ALTER TABLE tenant_table ADD COLUMN t text;` |
| [create_role:121](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/create_role.sql#L121) | 42501 / 00000 | `DROP TABLE tenant_table;` |
| [sequence:304](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L304) | 42501 / 00000 | `SELECT nextval('seq3');` |
| [sequence:339](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L339) | 42501 / 00000 | `SELECT currval('seq3');` |
| [sequence:367](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L367) | 42501 / 00000 | `SELECT lastval();` |

</details>

<details>
<summary>#559: 30 statements</summary>

A statement that PostgreSQL refuses succeeds (one-off differences, to split)

| file and line | codes | statement |
| --- | --- | --- |
| [horology:637](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L637) | 22007 / 00000 | `SELECT to_timestamp('1997-11-Jan-16', 'YYYY-MM-Mon-DD');` |
| [horology:656](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L656) | 22008 / 00000 | `SELECT to_timestamp('2015-02-11 86400', 'YYYY-MM-DD SSSS');` |
| [constraints:667](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/constraints.sql#L667) | XX000 / 00000 | `create table notnull_tbl_fail (a serial constraint foo not null constraint bar not null);` |
| [constraints:774](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/constraints.sql#L774) | 55000 / 00000 | `alter table cnn_pk add primary key (a);` |
| [drop_if_exists:23](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/drop_if_exists.sql#L23) | 42P01 / 00000 | `DROP VIEW test_view_exists;` |
| [drop_if_exists:47](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/drop_if_exists.sql#L47) | 42P01 / 00000 | `DROP SEQUENCE test_sequence_exists;` |
| [join:4078](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/join.sql#L4078) | 42P10 / 00000 | `update xx1 set x2 = f1 from lateral (select * from int4_tbl where f1 = x1) ss;` |
| [join:4085](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/join.sql#L4085) | 42P10 / 00000 | `delete from xx1 using lateral (select * from int4_tbl where f1 = x1) ss;` |
| [replica_identity:103](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/replica_identity.sql#L103) | 42P16 / 00000 | `ALTER TABLE test_replica_identity3 ALTER COLUMN id DROP NOT NULL;` |
| [replica_identity:136](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/replica_identity.sql#L136) | 42P16 / 00000 | `ALTER TABLE test_replica_identity5 ALTER b DROP NOT NULL;` |
| [identity:24](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/identity.sql#L24) | 42601 / 00000 | `ALTER TABLE itest4 ALTER COLUMN a DROP NOT NULL;` |
| [identity:216](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/identity.sql#L216) | 22023 / 00000 | `ALTER TABLE itest3 ALTER COLUMN a TYPE text;` |
| [merge:432](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/merge.sql#L432) | 42P01 / 00000 | `MERGE INTO target t USING source AS s ON t.tid = s.sid WHEN NOT MATCHED THEN INSERT (tid, balance) VALUES (t.tid, s.delt ...` |
| [merge:440](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/merge.sql#L440) | 42P01 / 00000 | `MERGE INTO target t USING source AS s ON (SELECT true) WHEN NOT MATCHED THEN INSERT (tid, balance) VALUES (t.tid, s.delt ...` |
| [merge:462](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/merge.sql#L462) | 42601 / 00000 | `MERGE INTO target t USING source AS s ON t.tid = s.sid WHEN MATCHED THEN /* Terminal WHEN clause for MATCHED */ DELETE W ...` |
| [alter_column_type:92](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L92) | XX000 / 00000 | `alter table attbl alter column a type bigint;` |
| [temp:383](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/temp.sql#L383) | 55006 / 00000 | `DROP TABLE test_temp;` |
| [temp:389](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/temp.sql#L389) | 55006 / 00000 | `TRUNCATE test_temp;` |
| [truncate:235](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/truncate.sql#L235) | 42P01 / 00000 | `SELECT nextval('truncate_a_id1');` |
| [alter_table:1644](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L1644) | 42804 / 00000 | `alter table anothertab alter column atcol1 type boolean using case when atcol1 % 2 = 0 then true else false end;` |
| [alter_table:1647](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L1647) | 42883 / 00000 | `alter table anothertab alter column atcol1 type boolean using case when atcol1 % 2 = 0 then true else false end;` |
| [with:978](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L978) | 42P19 / 00000 | `WITH RECURSIVE x(n) AS (SELECT a FROM y WHERE a = 1 UNION ALL SELECT x.n+1 FROM y LEFT JOIN x ON x.n = y.a WHERE n < 10) ...` |
| [with:984](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L984) | 42P19 / 00000 | `WITH RECURSIVE x(n) AS (SELECT a FROM y WHERE a = 1 UNION ALL SELECT x.n+1 FROM x RIGHT JOIN y ON x.n = y.a WHERE n < 10 ...` |
| [with:990](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L990) | 42P19 / 00000 | `WITH RECURSIVE x(n) AS (SELECT a FROM y WHERE a = 1 UNION ALL SELECT x.n+1 FROM x FULL JOIN y ON x.n = y.a WHERE n < 10) ...` |
| [with:996](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L996) | 42P19 / 00000 | `WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM x WHERE n IN (SELECT * FROM x)) SELECT * FROM x;` |
| [with:1032](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1032) | 42P19 / 00000 | `WITH RECURSIVE foo(i) AS (values (1) UNION ALL (SELECT i+1 FROM foo WHERE i < 10 UNION ALL SELECT i+1 FROM foo WHERE i < ...` |
| [with:1049](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1049) | 42P19 / 00000 | `WITH RECURSIVE foo(i) AS (values (1) UNION ALL (SELECT i+1 FROM foo WHERE i < 10 EXCEPT SELECT i+1 FROM foo WHERE i < 5) ...` |
| [with:1057](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1057) | 42P19 / 00000 | `WITH RECURSIVE foo(i) AS (values (1) UNION ALL (SELECT i+1 FROM foo WHERE i < 10 INTERSECT SELECT i+1 FROM foo WHERE i < ...` |
| [with:1073](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1073) | 42804 / 00000 | `WITH RECURSIVE foo(i) AS (SELECT i::numeric(3,0) FROM (VALUES(1),(2)) t(i) UNION ALL SELECT (i+1)::numeric(10,0) FROM fo ...` |
| [event_trigger:417](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/event_trigger.sql#L417) | P0001 / 00000 | `alter table rewriteme alter column foo type numeric;` |

</details>

<details>
<summary>#557: 30 statements</summary>

Another SQLSTATE than PostgreSQL's where both refuse (one-off differences, to split)

| file and line | codes | statement |
| --- | --- | --- |
| [enum:289](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/enum.sql#L289) | 55P04 / 22P02 | `SELECT 'new'::bogus;` |
| [horology:660](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L660) | 22008 / 22007 | `SELECT to_timestamp('0.-2147483648', 'SS.MS');` |
| [create_table:46](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/create_table.sql#L46) | 42P07 / 42601 | `CREATE TABLE as_select1 AS EXECUTE select1;` |
| [create_index:614](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/create_index.sql#L614) | 2BP01 / 42704 | `DROP INDEX cwi_replaced_pkey;` |
| [create_view:138](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/create_view.sql#L138) | 42P16 / 3F000 | `CREATE VIEW temp_view_test.v3_temp AS SELECT * FROM temp_table;` |
| [select_into:116](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/select_into.sql#L116) | 0A000 / 42601 | `CREATE VIEW foo AS SELECT 1 INTO int4_tbl;` |
| [join:4065](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/join.sql#L4065) | 42P09 / 42712 | `select * from int8_tbl x cross join (int4_tbl x cross join lateral (select x.f1) ss);` |
| [arrays:132](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/arrays.sql#L132) | 54000 / 42804 | `SELECT ('{}'::int[])[1][2][3][4][5][6][7];` |
| [arrays:707](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/arrays.sql#L707) | 0A000 / 42804 | `select array_remove('{{1,2,2},{1,4,3}}', 2);` |
| [merge:341](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/merge.sql#L341) | 23505 / 42804 | `MERGE INTO target t USING source AS s ON t.tid = s.sid WHEN NOT MATCHED THEN INSERT VALUES (4, NULL);` |
| [alter_table:537](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L537) | 2BP01 / 42704 | `DROP INDEX onek_unique1_constraint;` |
| [alter_table:539](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L539) | 2BP01 / 42704 | `DROP INDEX onek_unique1_constraint_foo;` |
| [with:916](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L916) | 42P19 / 42P01 | `WITH RECURSIVE x(n) AS (SELECT 1 INTERSECT SELECT n+1 FROM x) SELECT * FROM x;` |
| [with:919](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L919) | 42P19 / 42P01 | `WITH RECURSIVE x(n) AS (SELECT 1 INTERSECT ALL SELECT n+1 FROM x) SELECT * FROM x;` |
| [with:923](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L923) | 42P19 / 42P01 | `WITH RECURSIVE x(n) AS (SELECT 1 EXCEPT SELECT n+1 FROM x) SELECT * FROM x;` |
| [with:926](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L926) | 42P19 / 42P01 | `WITH RECURSIVE x(n) AS (SELECT 1 EXCEPT ALL SELECT n+1 FROM x) SELECT * FROM x;` |
| [with:930](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L930) | 42P19 / 42P01 | `WITH RECURSIVE x(n) AS (SELECT n FROM x) SELECT * FROM x;` |
| [with:934](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L934) | 42P19 / 42P01 | `WITH RECURSIVE x(n) AS (SELECT n FROM x UNION ALL SELECT 1) SELECT * FROM x;` |
| [with:946](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L946) | 42P19 / 42P01 | `WITH RECURSIVE x(n) AS ( WITH x1 AS (SELECT 1 FROM x) SELECT 0 UNION SELECT * FROM x1) SELECT * FROM x;` |
| [with:954](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L954) | 42P19 / 42P01 | `WITH RECURSIVE x(n) AS ( (WITH x1 AS (SELECT 1 FROM x) SELECT * FROM x1) UNION SELECT 0) SELECT * FROM x;` |
| [with:1001](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1001) | 42P19 / 42804 | `WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT count(*) FROM x) SELECT * FROM x;` |
| [with:1004](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1004) | 42P19 / 42804 | `WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT sum(n) FROM x) SELECT * FROM x;` |
| [with:1020](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1020) | 42P19 / 53200 | `WITH RECURSIVE x(id) AS (values (1) UNION ALL SELECT (SELECT * FROM x) FROM x WHERE id < 5 ) SELECT * FROM x;` |
| [with:1040](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1040) | 42P19 / 53200 | `WITH RECURSIVE foo(i) AS (values (1) UNION ALL SELECT * FROM (SELECT i+1 FROM foo WHERE i < 10 UNION ALL SELECT i+1 FROM ...` |
| [with:1167](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1167) | 42P19 / 42P01 | `WITH RECURSIVE outermost(x) AS ( WITH innermost as (SELECT 2 FROM outermost) -- fail SELECT * FROM innermost UNION SELEC ...` |
| [with:1698](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1698) | 42P19 / 42P01 | `WITH RECURSIVE t AS ( INSERT INTO y SELECT * FROM t ) VALUES(FALSE);` |
| [indexing:94](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/indexing.sql#L94) | 2BP01 / 42704 | `drop index idxpart1_a_idx;` |
| [indexing:110](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/indexing.sql#L110) | 2BP01 / 42704 | `drop index idxpart1_temp_a_idx;` |
| [indexing:672](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/indexing.sql#L672) | 2BP01 / 42704 | `drop index idxpart0_pkey;` |
| [indexing:673](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/indexing.sql#L673) | 2BP01 / 42704 | `drop index idxpart1_pkey;` |

</details>

<details>
<summary>#561: 29 statements</summary>

A sequence made by `serial` answers other values than PostgreSQL after DDL on its table

| file and line | codes | statement |
| --- | --- | --- |
| [sequence:33](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L33) | 42704 / 22023 | `CREATE SEQUENCE sequence_testx AS nosuchtype;` |
| [sequence:128](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L128) | 55000 / 00000 | `SELECT currval('sequence_test'::regclass);` |
| [sequence:176](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L176) | 42809 / 42P01 | `ALTER SEQUENCE serialTest1 CYCLE;` |
| [sequence:185](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L185) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:193](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L193) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:194](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L194) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:195](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L195) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:196](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L196) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:197](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L197) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:201](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L201) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:202](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L202) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:203](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L203) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:204](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L204) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:205](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L205) | 2200H / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:209](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L209) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:210](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L210) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:211](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L211) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:212](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L212) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:213](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L213) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:217](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L217) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:218](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L218) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:219](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L219) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:220](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L220) | 00000 / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:221](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L221) | 2200H / 00000 | `SELECT nextval('sequence_test2');` |
| [sequence:228](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L228) | 22003 / 00000 | `SELECT setval('sequence_test2', 100);` |
| [sequence:262](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L262) | 00000 / 00000 | `SELECT lastval();` |
| [sequence:264](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L264) | 55000 / 00000 | `SELECT lastval();` |
| [sequence:272](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L272) | 55000 / 00000 | `SELECT lastval();` |
| [sequence:385](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L385) | 42501 / 42P01 | `SELECT setval('seq3', 5);` |

</details>

<details>
<summary>#555: 22 statements</summary>

A DROP or ALTER that other objects depend on succeeds where PostgreSQL refuses it

| file and line | codes | statement |
| --- | --- | --- |
| [triggers:284](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/triggers.sql#L284) | 2BP01 / 00000 | `ALTER TABLE main_table DROP COLUMN b;` |
| [publication:492](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/publication.sql#L492) | 2BP01 / 00000 | `ALTER TABLE testpub_tbl5 DROP COLUMN c;` |
| [alter_column_type:10](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L10) | 0A000 / 00000 | `alter table at_tab1 alter column b type bigint;` |
| [alter_column_type:16](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L16) | 0A000 / 00000 | `alter table attbl alter column a type bigint;` |
| [alter_column_type:21](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L21) | 0A000 / 00000 | `alter table attbl alter column a type bigint;` |
| [alter_column_type:26](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L26) | 0A000 / 00000 | `alter table attbl alter column a type bigint;` |
| [alter_column_type:55](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L55) | 0A000 / 00000 | `alter table attbl alter column a type text;` |
| [alter_column_type:76](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L76) | 0A000 / 00000 | `alter table attbl alter column a type text;` |
| [alter_column_type:83](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L83) | 0A000 / 00000 | `alter table attbl alter column a type text;` |
| [alter_column_type:120](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L120) | 0A000 / 00000 | `alter table attbl alter column a type bigint;` |
| [alter_column_type:142](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L142) | 0A000 / 00000 | `alter table attbl alter column a type text;` |
| [alter_column_type:219](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L219) | 0A000 / 00000 | `alter table at_tab1 alter column b type bigint;` |
| [alter_column_type:225](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L225) | 0A000 / 00000 | `alter table at_tab1 alter column b type text;` |
| [alter_column_type:278](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L278) | 0A000 / 00000 | `alter table attbl alter column a type text;` |
| [alter_column_type:296](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L296) | 0A000 / 00000 | `alter table at_gt alter column x type bigint;` |
| [alter_column_type:311](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L311) | 0A000 / 00000 | `alter table at_tab1 alter column b type text;` |
| [rangefuncs:707](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rangefuncs.sql#L707) | 0A000 / 00000 | `alter table users alter column seq type numeric;` |
| [alter_table:175](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L175) | 0A000 / 00000 | `ALTER TABLE attmp ADD COLUMN b int4 DEFAULT 100;` |
| [alter_table:192](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L192) | 0A000 / 00000 | `ALTER TABLE attmp ADD COLUMN c int DEFAULT 0;` |
| [alter_table:1714](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L1714) | 0A000 / 00000 | `alter table at_tab1 alter column b type varchar;` |
| [alter_table:1718](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L1718) | 0A000 / 00000 | `alter table at_tab1 alter column b type varchar;` |
| [rowtypes:59](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rowtypes.sql#L59) | 0A000 / 00000 | `alter table fullname add column suffix text default '';` |

</details>

<details>
<summary>#556: 19 statements</summary>

FETCH and CLOSE of a cursor that the statements declared answer that the cursor does not exist

| file and line | codes | statement |
| --- | --- | --- |
| [transactions:287](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/transactions.sql#L287) | 22012 / 34000 | `FETCH 10 FROM c;` |
| [transactions:290](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/transactions.sql#L290) | 55000 / 34000 | `FETCH 10 FROM c;` |
| [transactions:293](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/transactions.sql#L293) | 55000 / 34000 | `FETCH 10 FROM c;` |
| [transactions:432](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/transactions.sql#L432) | 22012 / 34000 | `FETCH ctt;` |
| [transactions:435](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/transactions.sql#L435) | 55000 / 34000 | `FETCH ctt;` |
| [portals:189](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/portals.sql#L189) | 55000 / 34000 | `FETCH BACKWARD 1 FROM foo24;` |
| [portals:201](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/portals.sql#L201) | 55000 / 34000 | `FETCH ABSOLUTE 1 FROM foo24;` |
| [portals:246](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/portals.sql#L246) | 55000 / 34000 | `FETCH ABSOLUTE 4 FROM foo25ns;` |
| [portals:418](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/portals.sql#L418) | 55000 / 34000 | `FETCH RELATIVE 0 FROM c1;` |
| [rowtypes_alter:30](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rowtypes_alter.sql#L30) | 22P07 / 34000 | `FETCH ALL FROM rta_cur;` |
| [rowtypes_alter:40](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rowtypes_alter.sql#L40) | 22P07 / 34000 | `FETCH ALL FROM rta_cur;` |
| [rowtypes_alter:74](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rowtypes_alter.sql#L74) | 22P07 / 34000 | `FETCH NEXT FROM rta_cur;` |
| [rowtypes_alter:84](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rowtypes_alter.sql#L84) | 22P07 / 34000 | `FETCH NEXT FROM rta_cur;` |
| [rowtypes_alter:96](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rowtypes_alter.sql#L96) | 22P07 / 34000 | `FETCH NEXT FROM rta_cur_const;` |
| [rowtypes_alter:97](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rowtypes_alter.sql#L97) | 22P07 / 34000 | `FETCH NEXT FROM rta_cur_row;` |
| [rowtypes_alter:108](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rowtypes_alter.sql#L108) | 22P07 / 34000 | `FETCH NEXT FROM rta_cur;` |
| [rowtypes_alter:120](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rowtypes_alter.sql#L120) | 22P07 / 34000 | `FETCH NEXT FROM rta_cur;` |
| [attribute_version:224](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/attribute_version.sql#L224) | 22P07 / 34000 | `FETCH FIRST FROM c2_ver0;` |
| [attribute_version:281](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/attribute_version.sql#L281) | 22P07 / 34000 | `FETCH FIRST FROM c_ignore;` |

</details>

<details>
<summary>#260: 13 statements</summary>

A call of a function that a test file creates answers 42883 where PostgreSQL raises another error

| file and line | codes | statement |
| --- | --- | --- |
| [enum:292](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/enum.sql#L292) | 55P04 / 42883 | `SELECT enum_last(null::bogus);` |
| [enum:294](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/enum.sql#L294) | 55P04 / 42883 | `SELECT enum_range(null::bogus);` |
| [multirangetypes:817](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/multirangetypes.sql#L817) | 22000 / 42883 | `select arraymultirange(arrayrange(ARRAY[2,1], ARRAY[1,2]));` |
| [window:914](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L914) | 0A000 / 42883 | `select max(enroll_date) over (order by salary range between '1 year'::interval preceding and '2 years'::interval followi ...` |
| [jsonb:1340](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb.sql#L1340) | 42804 / 42883 | `select ('[1, "2", null]'::jsonb)[1.0];` |
| [hash_part:18](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/hash_part.sql#L18) | 22023 / 42883 | `SELECT satisfies_hash_partition('tenk1'::regclass, 4, 0, NULL);` |
| [hash_part:21](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/hash_part.sql#L21) | 22023 / 42883 | `SELECT satisfies_hash_partition('mchash1'::regclass, 4, 0, NULL);` |
| [hash_part:24](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/hash_part.sql#L24) | 22023 / 42883 | `SELECT satisfies_hash_partition('mchash'::regclass, 0, 0, NULL);` |
| [hash_part:27](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/hash_part.sql#L27) | 22023 / 42883 | `SELECT satisfies_hash_partition('mchash'::regclass, 1, -1, NULL);` |
| [hash_part:30](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/hash_part.sql#L30) | 22023 / 42883 | `SELECT satisfies_hash_partition('mchash'::regclass, 1, 1, NULL);` |
| [hash_part:42](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/hash_part.sql#L42) | 22023 / 42883 | `SELECT satisfies_hash_partition('mchash'::regclass, 4, 0, NULL::int, NULL::text, NULL::json);` |
| [hash_part:45](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/hash_part.sql#L45) | 22023 / 42883 | `SELECT satisfies_hash_partition('mchash'::regclass, 3, 1, NULL::int);` |
| [hash_part:48](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/hash_part.sql#L48) | 22023 / 42883 | `SELECT satisfies_hash_partition('mchash'::regclass, 2, 1, NULL::int, NULL::int);` |

</details>

<details>
<summary>#564: 9 statements</summary>

The `jsonpath` type is not a type of the language: values answer as text and bad input is not refused

| file and line | codes | statement |
| --- | --- | --- |
| [jsonpath:3](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L3) | 22P02 / 42601 | `select ''::jsonpath;` |
| [jsonpath:171](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L171) | 42601 / 00000 | `select '00'::jsonpath;` |
| [jsonpath:172](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonpath.sql#L172) | 42601 / 00000 | `select '0755'::jsonpath;` |
| [jsonb_jsonpath:25](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb_jsonpath.sql#L25) | 22033 / 00000 | `select jsonb_path_query('[1]', 'lax $[10000000000000000]');` |
| [jsonb_jsonpath:62](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb_jsonpath.sql#L62) | 22033 / 42601 | `select jsonb_path_query('[]', 'strict $["a"]');` |
| [jsonb_jsonpath:96](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb_jsonpath.sql#L96) | 22033 / 42601 | `select jsonb_path_query('[1,2,3]', '$[last ? (@.type() == "string")]');` |
| [jsonb_jsonpath:222](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb_jsonpath.sql#L222) | 22012 / 42601 | `select jsonb_path_query('0', '-(3 + 1 % $)');` |
| [jsonb_jsonpath:225](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb_jsonpath.sql#L225) | 2203B / 42601 | `select jsonb_path_query('"a"', '-$');` |
| [jsonb_jsonpath:226](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb_jsonpath.sql#L226) | 2203B / 42601 | `select jsonb_path_query('[1,"2",3]', '+$');` |

</details>

<details>
<summary>#207: 6 statements</summary>

ON CONFLICT on a table named excluded answers 42702

| file and line | codes | statement |
| --- | --- | --- |
| [privileges:624](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L624) | 42501 / 42702 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = s.b WHEN NOT MATCHED THEN INSERT VALU ...` |
| [privileges:631](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L631) | 42501 / 42702 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = 'x' WHEN NOT MATCHED THEN INSERT VALU ...` |
| [privileges:638](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L638) | 42501 / 42702 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED AND s.b = 'x' THEN UPDATE SET b = 'x' WHEN NOT MATCHED TH ...` |
| [privileges:671](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L671) | 42501 / 42702 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = t.b WHEN NOT MATCHED THEN INSERT VALU ...` |
| [privileges:678](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L678) | 42501 / 42702 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = s.b, a = t.a + 1 WHEN NOT MATCHED THE ...` |
| [privileges:685](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L685) | 42501 / 42702 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED AND t.b IS NOT NULL THEN UPDATE SET b = s.b WHEN NOT MATC ...` |

</details>

<details>
<summary>#567: 6 statements</summary>

A `json` or `jsonb` value reads back as another text than PostgreSQL's

| file and line | codes | statement |
| --- | --- | --- |
| [json:155](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/json.sql#L155) | 00000 / 00000 | `select to_json(timestamptz '2014-05-28 12:22:35.614298-04');` |
| [json:157](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/json.sql#L157) | 00000 / 00000 | `select to_json(timestamptz '2014-05-28 12:22:35.614298-04');` |
| [jsonb:118](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb.sql#L118) | 00000 / 00000 | `select to_jsonb(timestamptz '2014-05-28 12:22:35.614298-04');` |
| [jsonb:120](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb.sql#L120) | 00000 / 00000 | `select to_jsonb(timestamptz '2014-05-28 12:22:35.614298-04');` |
| [jsonb:146](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb.sql#L146) | 00000 / 00000 | `SELECT jsonb_agg(q ORDER BY x NULLS FIRST, y) FROM rows q;` |
| [jsonb:1339](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb.sql#L1339) | 00000 / 00000 | `select ('[1, "2", null]'::jsonb)['1'];` |

</details>

<details>
<summary>#558: 6 statements</summary>

A `timestamptz` value answers as ISO text with `T` and `Z` where PostgreSQL answers its session format with the session's zone

| file and line | codes | statement |
| --- | --- | --- |
| [date:323](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/date.sql#L323) | 00000 / 00000 | `SELECT DATE_TRUNC('DECADE', DATE '0004-12-25');` |
| [timestamptz:124](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L124) | 00000 / 00000 | `SELECT '1912-01-01 00:00'::timestamptz;` |
| [timestamptz:448](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L448) | 00000 / 00000 | `SELECT make_timestamptz(1973, 07, 15, 08, 15, 55.33);` |
| [horology:580](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L580) | 00000 / 00000 | `SELECT to_timestamp('-44-02-01 11:12:13','YYYY-MM-DD HH24:MI:SS');` |
| [horology:655](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L655) | 00000 / 00000 | `SELECT to_timestamp('2015-02-11 86000', 'YYYY-MM-DD SSSS');` |
| [horology:691](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L691) | 00000 / 00000 | `SELECT '2012-12-12 12:00'::timestamptz;` |

</details>

<details>
<summary>#562: 6 statements</summary>

`to_char` of a number answers other text than PostgreSQL

| file and line | codes | statement |
| --- | --- | --- |
| [int8:124](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/int8.sql#L124) | 00000 / 00000 | `SELECT to_char(q2, E'99999 "text" 9999 "9999" 999 "\\"text between quote marks\\"" 9999') FROM INT8_TBL;` |
| [numeric:995](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L995) | 00000 / 00000 | `SELECT to_char(val, E'99999 "text" 9999 "9999" 999 "\\"text between quote marks\\"" 9999') FROM num_data;` |
| [numeric:1033](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L1033) | 00000 / 00000 | `SELECT to_char('100'::numeric, 'FM999.');` |
| [numeric:1035](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L1035) | 00000 / 00000 | `SELECT to_char('12345678901'::float8, 'FM9999999999D9999900000000000000000');` |
| [numeric:1054](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L1054) | 00000 / 00000 | `SELECT to_char('100'::numeric, 'f\"oo999');` |
| [numeric:1055](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L1055) | 00000 / 00000 | `SELECT to_char('100'::numeric, 'f\\"oo999');` |

</details>

<details>
<summary>#194: 5 statements</summary>

An outer aggregate over a nested WITH succeeds where PostgreSQL refuses it

| file and line | codes | statement |
| --- | --- | --- |
| [with:1726](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1726) | 0A000 / 00000 | `WITH t AS ( INSERT INTO y VALUES(0) ) VALUES(FALSE);` |
| [with:1731](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1731) | 0A000 / 00000 | `WITH t AS ( INSERT INTO y VALUES(0) ) VALUES(FALSE);` |
| [with:1736](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1736) | 0A000 / 00000 | `WITH t AS ( INSERT INTO y VALUES(0) ) VALUES(FALSE);` |
| [with:1741](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1741) | 0A000 / 00000 | `WITH t AS ( INSERT INTO y VALUES(0) ) VALUES(FALSE);` |
| [with:1747](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1747) | 0A000 / 00000 | `WITH t AS ( INSERT INTO y VALUES(0) ) VALUES(FALSE);` |

</details>

<details>
<summary>#261: 3 statements</summary>

After a refused SET of a setting that changes answers, a statement answers as without it

| file and line | codes | statement |
| --- | --- | --- |
| [transactions:106](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/transactions.sql#L106) | 25006 / 00000 | `DROP TABLE writetest;` |
| [transactions:107](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/transactions.sql#L107) | 25006 / 00000 | `INSERT INTO writetest VALUES (1);` |
| [transactions:114](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/transactions.sql#L114) | 25006 / 00000 | `CREATE TABLE test AS SELECT * FROM writetest;` |

</details>

<details>
<summary>#552: 3 statements</summary>

Typed tables (`CREATE TABLE ... OF type`) are not refused as PostgreSQL refuses their ALTER

| file and line | codes | statement |
| --- | --- | --- |
| [typed_table:18](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/typed_table.sql#L18) | 42809 / 00000 | `ALTER TABLE persons ADD COLUMN comment text;` |
| [typed_table:19](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/typed_table.sql#L19) | 42809 / 00000 | `ALTER TABLE persons DROP COLUMN name;` |
| [typed_table:20](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/typed_table.sql#L20) | 42809 / 00000 | `ALTER TABLE persons RENAME COLUMN id TO num;` |

</details>

<details>
<summary>#554: 2 statements</summary>

A set-returning function beside other select items or with DISTINCT ON answers other rows

| file and line | codes | statement |
| --- | --- | --- |
| [join:2691](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/join.sql#L2691) | 00000 / 00000 | `select d.* from d left join (select distinct on (id) id, generate_series(1, 2) as g from b order by id) s on d.a = s.id ...` |
| [tsrf:138](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/tsrf.sql#L138) | 00000 / 00000 | `SELECT DISTINCT ON (a) a, b, generate_series(1,3) g FROM (VALUES (3, 2), (3,1), (1,1), (1,4), (5,3), (5,1)) AS t(a, b) O ...` |

</details>

<details>
<summary>#551: 2 statements</summary>

Combinations of VACUUM options that PostgreSQL refuses succeed

| file and line | codes | statement |
| --- | --- | --- |
| [vacuum:55](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/vacuum.sql#L55) | 0A000 / 00000 | `ANALYZE vaccluster;` |
| [vacuum:102](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/vacuum.sql#L102) | 0A000 / 00000 | `VACUUM FULL vaccluster;` |

</details>

<details>
<summary>#205: 2 statements</summary>

A reference to a whole row answers 42703 instead of 0A000

| file and line | codes | statement |
| --- | --- | --- |
| [typed_table:21](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/typed_table.sql#L21) | 42809 / 42703 | `ALTER TABLE persons ALTER COLUMN name TYPE varchar;` |
| [with:1026](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1026) | 0A000 / 42703 | `WITH RECURSIVE x (id) AS (SELECT 1 UNION ALL SELECT id+1 FROM y WHERE id < 5), y (id) AS (SELECT 1 UNION ALL SELECT id+1 ...` |

</details>

<details>
<summary>#196: 1 statements</summary>

A constant division by zero in a branch that never runs succeeds

| file and line | codes | statement |
| --- | --- | --- |
| [case:72](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/case.sql#L72) | 22012 / 00000 | `SELECT CASE WHEN i > 100 THEN 1/0 ELSE 0 END FROM case_tbl;` |

</details>

<details>
<summary>#195: 1 statements</summary>

CREATE TABLE accepts two constraints of one name

| file and line | codes | statement |
| --- | --- | --- |
| [constraints:632](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/constraints.sql#L632) | 42710 / 00000 | `ALTER TABLE notnull_tbl1 ADD COLUMN b INT CONSTRAINT notnull_tbl1_a_not_null NOT NULL;` |

</details>

<details>
<summary>#566: 1 statements</summary>

jsonb_path_query and its relatives answer other rows or errors than PostgreSQL

| file and line | codes | statement |
| --- | --- | --- |
| [jsonb_jsonpath:23](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb_jsonpath.sql#L23) | 00000 / 00000 | `select jsonb '[1]' @? 'lax $[10000000000000000]';` |

</details>

<details>
<summary>#563: 1 statements</summary>

Numeric `^` with a huge exponent crashes

| file and line | codes | statement |
| --- | --- | --- |
| [jsonb:57](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb.sql#L57) | 54001 / - | `SELECT repeat('{"a":', 10000)::jsonb;` |

</details>

## Why statements are refused

The messages are the language's own, with names, values, and numbers taken out.

### With `0A000`

| message | statements |
| --- | ---: |
| `SET is not supported by the postgresql language` | 1,647 |
| `CREATE FUNCTION is not supported by the postgresql language` | 682 |
| `RESET is not supported by the postgresql language` | 623 |
| `A table option (INHERITS, PARTITION BY, USING, WITH, ON COMMIT or TABLESPACE) is not supported by the postgresql language` | 584 |
| `A temporary or unlogged table is not supported by the postgresql language` | 382 |
| `EXECUTE is not supported by the postgresql language` | 227 |
| `GRANT is not supported by the postgresql language` | 199 |
| `CREATE OR REPLACE FUNCTION is not supported by the postgresql language` | 198 |
| `This action of ALTER TABLE (SET, RESET, OWNER, VALIDATE, ENABLE and the like) is not supported by the postgresql language` | 196 |
| `DROP ROLE is not supported by the postgresql language` | 183 |
| `CREATE ROLE is not supported by the postgresql language` | 167 |
| `CREATE DOMAIN is not supported by the postgresql language` | 164 |
| `COPY is not supported by the postgresql language` | 145 |
| `The function pg_input_is_valid(unknown, unknown) is not supported by the postgresql language` | 120 |
| `COLLATE is not supported by the postgresql language` | 119 |
| `SAVEPOINT is not supported by the postgresql language` | 114 |
| `CREATE AGGREGATE is not supported by the postgresql language` | 113 |
| `CREATE SCHEMA is not supported by the postgresql language` | 113 |
| `This column option (CHECK, a generated column, COLLATE, storage, a deferrable or unenforced constraint and the like) is not supported by the postgresql language` | 106 |
| `This form of a timestamp with time zone is not supported: "...". Write year-month-day, such as n-n-n, with a time as n:n:n, and a time zone as Z or an offset...` | 106 |
| `This form of FROM (ROWS FROM, XMLTABLE, JSON_TABLE and the like) is not supported by the postgresql language` | 104 |
| `REINDEX is not supported by the postgresql language` | 103 |
| `The function pg_input_error_info(unknown, unknown) is not supported by the postgresql language` | 100 |
| `ALTER OPERATOR is not supported by the postgresql language` | 99 |
| `JSON_QUERY is not supported by the postgresql language` | 98 |
| every other one | 7,011 |
| all | 13,703 |

### With another code

| message | statements |
| --- | ---: |
| `cursor "..." does not exist` | 246 |
| `syntax error at or near "..." of jsonpath input` | 81 |
| `function does not exist` | 59 |
| `relation "..." does not exist` | 57 |
| `schema "..." does not exist` | 56 |
| `index "..." does not exist` | 40 |
| `time zone "..." not recognized` | 33 |
| `missing FROM-clause entry for table "..."` | 11 |
| `syntax error at or near "..."` | 11 |
| `invalid input syntax for type timestamp with time zone: "..."` | 6 |
| `relation "..." already exists` | 6 |
| `column reference "..." is ambiguous, it matches "...", "..."` | 5 |
| `invalid value "..." for "...". Detail: Value must be a month name.` | 5 |
| `out of memory: a common table expression holds more than n bytes of rows in memory (estimated)` | 5 |
| `argument of LIMIT or OFFSET must not contain variables` | 3 |
| `arguments to GROUPING must be grouping expressions of the associated query level` | 3 |
| `operator does not exist` | 3 |
| `type "..." does not exist` | 3 |
| `cannot drop table atacc1 because other objects depend on it: view myview depends on table atacc1` | 2 |
| `column "..." must appear in the GROUP BY clause or be used in an aggregate function` | 2 |
| every other one | 34 |
| all | 671 |

The functions that are missing most often, among the statements refused with another code:

| function | statements |
| --- | ---: |
| `pg_get_indexdef` | 12 |
| `enum_range` | 6 |
| `obj_description` | 6 |
| `satisfies_hash_partition` | 5 |
| `textrange` | 5 |
| `arrayrange` | 3 |
| `col_description` | 3 |
| `enum_last` | 3 |
| `pg_stat_reset_single_table_counters` | 3 |
| `enum_first` | 2 |
| `tt14f` | 2 |
| `fipshash` | 1 |
| `functest_s_14` | 1 |
| `pg_get_acl` | 1 |
| `pg_get_function_arg_default` | 1 |
| `pg_get_viewdef` | 1 |
| `pg_sequence_parameters` | 1 |
| `textmultirange` | 1 |
| `unbounded_syntax_test1a` | 1 |
| `unbounded_syntax_test2a` | 1 |
| all | 59 |

## Why statements are blocked

A statement with several reasons is counted under the first one. 659 statements are blocked first by a column of type `name`, and 452 by a column of type `char(n)`; whether the language gets the two types is [open](https://github.com/humemai/arcadedb/issues/119).

| reason | statements |
| --- | ---: |
| `inheritance and partitions are not copied` | 4,678 |
| `the language refused the statement that makes it` | 3,170 |
| `only tables of public and temporary tables are copied` | 2,660 |
| `the other side cannot hold a view` | 1,173 |
| `runs while extra_float_digits differs: the language refused the statement that sets it` | 1,169 |
| `runs while datestyle differs: the language refused the statement that sets it` | 1,149 |
| `a column of type name cannot be held` | 659 |
| `a column of type int4range cannot be held` | 605 |
| `the copy differs from the table in information_schema` | 492 |
| `runs while bytea_output differs: the language refused the statement that sets it` | 484 |
| `a column of type character(n) cannot be held` | 452 |
| `for a write: the copy does not carry a default, identity or generated column` | 400 |
| `a value of type numeric cannot be held` | 354 |
| `the search path puts it outside of public, and only tables of public and temporary tables are held` | 320 |
| `runs while standard_conforming_strings differs: the language refused the statement that sets it` | 271 |
| `a column of type point cannot be held` | 234 |
| `a column of type box cannot be held` | 224 |
| `for a write: a table of the language has a default, identity or generated column` | 218 |
| `a column of type tsvector cannot be held` | 183 |
| `for a write: the copy does not carry a unique index` | 171 |
| every other one | 3,600 |
| all | 22,666 |

## Out of scope

The [list](../e2e/src/test/resources/pgregress/out-of-scope.tsv) is closed, and a change to it goes through a pull request.

| reason | statements |
| --- | ---: |
| PostgreSQL does not fix the answer | 174 |
| PostgreSQL internals | 3,750 |
| server administration | 678 |
| all | 4,602 |

| entry of the list | reason | statements |
| --- | --- | ---: |
| `explain` | PostgreSQL internals | 2,202 |
| `catalog-relation` | PostgreSQL internals | 1,194 |
| `publication` | server administration | 434 |
| `system-column` | PostgreSQL internals | 253 |
| `two-runs` | PostgreSQL does not fix the answer | 161 |
| `c-function-call` | server administration | 113 |
| `catalog-qualified` | PostgreSQL internals | 101 |
| `c-function` | server administration | 83 |
| `tablespace` | server administration | 16 |
| `language-handler` | server administration | 14 |
| `access-method` | server administration | 13 |
| `tied-order` | PostgreSQL does not fix the answer | 9 |
| `tied-rows` | PostgreSQL does not fix the answer | 4 |
| `extension` | server administration | 2 |
| `load` | server administration | 2 |
| `replication-function` | server administration | 1 |
| all | | 4,602 |

## What the missing C library changes

`pg_regress` builds a library of C functions, `regress.so`, for the suite. The harness does not. A statement that defines a function of that code, or calls one, is out of scope. What else changes is that PostgreSQL itself fails where the suite expects success, when a type or another object needs such a function; both sides are then compared with that error. The table has every file that defines or calls such a function. Compare the two last columns: they are not the same measure, because the suite runs all files in one database with its own settings.

| file | statements | defines C code | calls C code | wrong | errors of PostgreSQL | `ERROR` lines the suite expects |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `test_setup` | 71 | 4 | 0 | 0 | 4 | 0 |
| `float4` | 100 | 2 | 0 | 0 | 30 | 30 |
| `float8` | 184 | 2 | 0 | 0 | 45 | 45 |
| `type_sanity` | 63 | 1 | 1 | 0 | 2 | 0 |
| `opr_sanity` | 131 | 0 | 14 | 0 | 14 | 0 |
| `expressions` | 79 | 3 | 1 | 2 | 1 | 1 |
| `encoding` | 75 | 6 | 17 | 0 | 32 | 18 |
| `create_function_c` | 5 | 3 | 0 | 0 | 5 | 3 |
| `create_type` | 95 | 24 | 3 | 0 | 46 | 27 |
| `create_view` | 310 | 1 | 1 | 1 | 21 | 19 |
| `create_cast` | 24 | 2 | 0 | 0 | 3 | 3 |
| `triggers` | 1,073 | 1 | 2 | 1 | 75 | 72 |
| `privileges` | 1,402 | 1 | 1 | 62 | 244 | 244 |
| `lock` | 131 | 1 | 1 | 0 | 6 | 4 |
| `alter_generic` | 333 | 1 | 2 | 0 | 111 | 108 |
| `alter_operator` | 70 | 1 | 1 | 0 | 12 | 12 |
| `misc` | 61 | 2 | 3 | 0 | 5 | 0 |
| `misc_functions` | 150 | 6 | 32 | 0 | 47 | 12 |
| `psql` | 480 | 1 | 0 | 0 | 54 | 31 |
| `foreign_data` | 539 | 1 | 1 | 0 | 131 | 126 |
| `window` | 400 | 1 | 2 | 8 | 40 | 40 |
| `indirect_toast` | 28 | 1 | 1 | 0 | 7 | 0 |
| `equivclass` | 96 | 11 | 2 | 0 | 0 | 0 |
| `sqljson` | 233 | 2 | 0 | 0 | 55 | 55 |
| `conversion` | 65 | 2 | 1 | 0 | 38 | 3 |
| `rowtypes` | 294 | 0 | 5 | 1 | 37 | 32 |
| `rowtypes_alter` | 495 | 0 | 2 | 8 | 84 | 83 |
| `attribute_version` | 107 | 1 | 6 | 2 | 10 | 11 |
| `compression_pglz` | 18 | 2 | 14 | 0 | 18 | 11 |
| these files | 7,112 | 83 | 113 | 85 | 1,177 | 990 |

What differs in four of them, read from the statements on which PostgreSQL fails:

- `create_type`: the input and output functions of its new types are C code, so the types are not completed, and statements about them fail on PostgreSQL, many with `42704` (undefined object).
- `conversion`: `test_enc_setup` and `test_enc_conversion` are C code, and the calls of `test_conv`, which the file tests the conversions with, fail on PostgreSQL with `42883` (undefined function).
- `misc_functions`: the functions of the library are not made, so calls of them fail with `42883`.
- `psql`: it defines one such function. Part of its difference has another cause: it reads back files that `psql` would have written, and the harness writes none (`58P01`).

## By file

| file | statements | passed | refused, `0A000` | refused, other code | wrong | blocked | out of scope |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `test_setup` | 71 | 19 | 15 | 0 | 0 | 32 | 5 |
| `boolean` | 98 | 84 | 14 | 0 | 0 | 0 | 0 |
| `char` | 32 | 0 | 13 | 0 | 0 | 19 | 0 |
| `name` | 40 | 0 | 21 | 0 | 0 | 19 | 0 |
| `varchar` | 22 | 0 | 3 | 0 | 0 | 19 | 0 |
| `text` | 74 | 58 | 14 | 0 | 2 | 0 | 0 |
| `int2` | 76 | 67 | 9 | 0 | 0 | 0 | 0 |
| `int4` | 101 | 90 | 11 | 0 | 0 | 0 | 0 |
| `int8` | 174 | 155 | 17 | 0 | 1 | 0 | 1 |
| `oid` | 37 | 0 | 11 | 0 | 0 | 26 | 0 |
| `float4` | 100 | 65 | 25 | 1 | 0 | 7 | 2 |
| `float8` | 184 | 64 | 22 | 1 | 0 | 95 | 2 |
| `bit` | 132 | 0 | 81 | 0 | 0 | 51 | 0 |
| `numeric` | 1,057 | 657 | 134 | 0 | 9 | 257 | 0 |
| `txid` | 47 | 10 | 20 | 0 | 0 | 8 | 9 |
| `uuid` | 68 | 1 | 19 | 0 | 0 | 28 | 20 |
| `enum` | 170 | 72 | 29 | 15 | 3 | 41 | 10 |
| `money` | 113 | 0 | 58 | 0 | 0 | 55 | 0 |
| `rangetypes` | 419 | 6 | 172 | 2 | 0 | 223 | 16 |
| `pg_lsn` | 31 | 2 | 19 | 0 | 0 | 9 | 1 |
| `regproc` | 105 | 2 | 103 | 0 | 0 | 0 | 0 |
| `strings` | 505 | 2 | 16 | 0 | 0 | 476 | 11 |
| `md5` | 14 | 14 | 0 | 0 | 0 | 0 | 0 |
| `numerology` | 89 | 77 | 10 | 2 | 0 | 0 | 0 |
| `point` | 43 | 0 | 1 | 0 | 0 | 42 | 0 |
| `lseg` | 16 | 0 | 3 | 0 | 0 | 13 | 0 |
| `line` | 35 | 0 | 12 | 0 | 0 | 23 | 0 |
| `box` | 101 | 2 | 20 | 1 | 0 | 64 | 14 |
| `path` | 23 | 0 | 5 | 0 | 0 | 18 | 0 |
| `polygon` | 62 | 1 | 17 | 0 | 0 | 31 | 13 |
| `circle` | 22 | 0 | 1 | 0 | 0 | 21 | 0 |
| `date` | 271 | 73 | 50 | 0 | 1 | 147 | 0 |
| `time` | 44 | 2 | 25 | 0 | 0 | 17 | 0 |
| `timetz` | 57 | 3 | 30 | 0 | 0 | 24 | 0 |
| `timestamp` | 177 | 36 | 43 | 1 | 1 | 93 | 3 |
| `timestamptz` | 404 | 79 | 142 | 39 | 18 | 122 | 4 |
| `interval` | 446 | 0 | 17 | 0 | 0 | 428 | 1 |
| `inet` | 116 | 1 | 28 | 3 | 0 | 78 | 6 |
| `macaddr` | 35 | 0 | 5 | 0 | 0 | 30 | 0 |
| `macaddr8` | 71 | 0 | 26 | 0 | 0 | 45 | 0 |
| `multirangetypes` | 622 | 0 | 399 | 9 | 1 | 213 | 0 |
| `geometry` | 162 | 0 | 1 | 0 | 0 | 159 | 2 |
| `horology` | 399 | 54 | 124 | 7 | 10 | 200 | 4 |
| `tstypes` | 238 | 0 | 1 | 0 | 0 | 237 | 0 |
| `regex` | 105 | 0 | 1 | 0 | 0 | 95 | 9 |
| `type_sanity` | 63 | 0 | 0 | 0 | 0 | 0 | 63 |
| `opr_sanity` | 131 | 0 | 0 | 0 | 0 | 0 | 131 |
| `misc_sanity` | 5 | 0 | 0 | 0 | 0 | 0 | 5 |
| `comments` | 6 | 6 | 0 | 0 | 0 | 0 | 0 |
| `expressions` | 79 | 14 | 20 | 0 | 2 | 35 | 8 |
| `unicode` | 29 | 0 | 29 | 0 | 0 | 0 | 0 |
| `xid` | 84 | 10 | 52 | 0 | 0 | 13 | 9 |
| `mvcc` | 11 | 4 | 7 | 0 | 0 | 0 | 0 |
| `database` | 27 | 2 | 23 | 0 | 0 | 0 | 2 |
| `stats_import` | 179 | 5 | 30 | 3 | 0 | 19 | 122 |
| `encoding` | 75 | 40 | 10 | 0 | 0 | 2 | 23 |
| `euc_kr` | 2 | 0 | 2 | 0 | 0 | 0 | 0 |
| `copy` | 107 | 24 | 39 | 0 | 0 | 40 | 4 |
| `copyselect` | 40 | 12 | 12 | 0 | 0 | 16 | 0 |
| `copydml` | 59 | 17 | 1 | 0 | 0 | 41 | 0 |
| `copyencoding` | 17 | 2 | 15 | 0 | 0 | 0 | 0 |
| `insert` | 390 | 25 | 42 | 0 | 0 | 308 | 15 |
| `insert_conflict` | 261 | 48 | 26 | 1 | 0 | 160 | 26 |
| `create_function_c` | 5 | 1 | 0 | 0 | 0 | 0 | 4 |
| `create_misc` | 88 | 0 | 1 | 0 | 0 | 86 | 1 |
| `create_operator` | 115 | 44 | 60 | 1 | 0 | 8 | 2 |
| `create_procedure` | 107 | 12 | 40 | 0 | 0 | 55 | 0 |
| `create_table` | 335 | 36 | 82 | 4 | 1 | 196 | 16 |
| `create_type` | 95 | 2 | 39 | 0 | 0 | 22 | 32 |
| `create_schema` | 27 | 0 | 24 | 0 | 0 | 3 | 0 |
| `create_index` | 696 | 139 | 153 | 19 | 1 | 279 | 105 |
| `create_index_spgist` | 202 | 32 | 30 | 0 | 0 | 60 | 80 |
| `create_view` | 310 | 16 | 92 | 4 | 1 | 178 | 19 |
| `index_including` | 135 | 7 | 27 | 0 | 0 | 72 | 29 |
| `index_including_gist` | 50 | 0 | 12 | 0 | 0 | 29 | 9 |
| `create_aggregate` | 59 | 0 | 45 | 0 | 0 | 11 | 3 |
| `create_function_sql` | 181 | 1 | 93 | 1 | 0 | 73 | 13 |
| `create_cast` | 24 | 0 | 5 | 0 | 0 | 16 | 3 |
| `constraints` | 568 | 150 | 131 | 2 | 6 | 267 | 12 |
| `triggers` | 1,073 | 112 | 140 | 1 | 1 | 786 | 33 |
| `select` | 87 | 27 | 19 | 0 | 0 | 30 | 11 |
| `inherit` | 884 | 95 | 136 | 2 | 0 | 500 | 151 |
| `typed_table` | 31 | 6 | 8 | 0 | 4 | 13 | 0 |
| `vacuum` | 328 | 132 | 52 | 0 | 2 | 117 | 25 |
| `drop_if_exists` | 161 | 18 | 113 | 5 | 2 | 17 | 6 |
| `updatable_views` | 1,185 | 0 | 1 | 0 | 0 | 1,139 | 45 |
| `roleattributes` | 80 | 0 | 48 | 0 | 0 | 0 | 32 |
| `create_am` | 142 | 28 | 45 | 0 | 0 | 32 | 37 |
| `hash_func` | 43 | 2 | 35 | 0 | 0 | 5 | 1 |
| `errors` | 87 | 38 | 36 | 0 | 0 | 5 | 8 |
| `infinite_recurse` | 3 | 1 | 1 | 0 | 0 | 1 | 0 |
| `sanity_check` | 3 | 1 | 0 | 0 | 0 | 0 | 2 |
| `select_into` | 67 | 30 | 15 | 4 | 1 | 7 | 10 |
| `select_distinct` | 101 | 35 | 41 | 0 | 0 | 10 | 15 |
| `select_distinct_on` | 23 | 10 | 2 | 0 | 0 | 4 | 7 |
| `select_implicit` | 44 | 4 | 1 | 0 | 0 | 39 | 0 |
| `select_having` | 23 | 0 | 1 | 0 | 0 | 22 | 0 |
| `subselect` | 361 | 127 | 54 | 7 | 0 | 70 | 103 |
| `union` | 198 | 68 | 65 | 0 | 0 | 21 | 44 |
| `case` | 64 | 46 | 7 | 1 | 1 | 6 | 3 |
| `join` | 1,022 | 364 | 192 | 12 | 4 | 115 | 335 |
| `aggregates` | 559 | 8 | 3 | 0 | 0 | 483 | 65 |
| `transactions` | 490 | 245 | 138 | 8 | 8 | 87 | 4 |
| `random` | 48 | 2 | 31 | 0 | 1 | 14 | 0 |
| `portals` | 354 | 126 | 27 | 100 | 4 | 80 | 17 |
| `arrays` | 515 | 148 | 210 | 1 | 2 | 152 | 2 |
| `btree_index` | 129 | 35 | 37 | 0 | 0 | 21 | 36 |
| `hash_index` | 100 | 63 | 23 | 0 | 0 | 13 | 1 |
| `update` | 286 | 31 | 34 | 0 | 0 | 189 | 32 |
| `delete` | 10 | 3 | 0 | 0 | 0 | 7 | 0 |
| `namespace` | 42 | 5 | 14 | 0 | 0 | 19 | 4 |
| `prepared_xacts` | 1 | 0 | 1 | 0 | 0 | 0 | 0 |
| `brin` | 77 | 18 | 38 | 0 | 0 | 18 | 3 |
| `gin` | 59 | 29 | 22 | 0 | 0 | 1 | 7 |
| `gist` | 84 | 2 | 19 | 4 | 0 | 46 | 13 |
| `spgist` | 41 | 2 | 11 | 0 | 0 | 27 | 1 |
| `privileges` | 1,402 | 192 | 832 | 16 | 62 | 238 | 62 |
| `init_privs` | 4 | 0 | 0 | 0 | 0 | 0 | 4 |
| `security_label` | 28 | 4 | 20 | 1 | 0 | 3 | 0 |
| `collate` | 146 | 1 | 42 | 0 | 0 | 98 | 5 |
| `matview` | 179 | 25 | 42 | 0 | 0 | 93 | 19 |
| `lock` | 131 | 38 | 19 | 0 | 0 | 64 | 10 |
| `replica_identity` | 76 | 14 | 11 | 0 | 2 | 37 | 12 |
| `rowsecurity` | 1,242 | 10 | 371 | 5 | 0 | 731 | 125 |
| `object_address` | 82 | 0 | 68 | 2 | 0 | 6 | 6 |
| `tablesample` | 58 | 5 | 22 | 13 | 0 | 12 | 6 |
| `groupingsets` | 217 | 70 | 43 | 5 | 1 | 46 | 52 |
| `drop_operator` | 12 | 0 | 8 | 0 | 0 | 0 | 4 |
| `password` | 53 | 0 | 47 | 0 | 0 | 0 | 6 |
| `identity` | 271 | 63 | 33 | 0 | 3 | 159 | 13 |
| `generated_stored` | 440 | 5 | 36 | 0 | 0 | 381 | 18 |
| `join_hash` | 279 | 58 | 172 | 0 | 0 | 19 | 30 |
| `brin_bloom` | 40 | 3 | 24 | 0 | 0 | 11 | 2 |
| `brin_multi` | 179 | 56 | 45 | 1 | 0 | 66 | 11 |
| `create_table_like` | 183 | 47 | 70 | 1 | 0 | 54 | 11 |
| `alter_generic` | 333 | 14 | 260 | 0 | 0 | 31 | 28 |
| `alter_operator` | 70 | 0 | 43 | 0 | 0 | 11 | 16 |
| `misc` | 61 | 7 | 10 | 0 | 0 | 39 | 5 |
| `async` | 11 | 0 | 11 | 0 | 0 | 0 | 0 |
| `dbsize` | 25 | 0 | 25 | 0 | 0 | 0 | 0 |
| `merge` | 572 | 323 | 67 | 3 | 9 | 153 | 17 |
| `misc_functions` | 150 | 5 | 84 | 0 | 0 | 15 | 46 |
| `sysviews` | 29 | 4 | 2 | 0 | 0 | 0 | 23 |
| `tsrf` | 74 | 31 | 32 | 2 | 2 | 0 | 7 |
| `tid` | 41 | 15 | 15 | 0 | 0 | 7 | 4 |
| `tidscan` | 49 | 9 | 5 | 7 | 0 | 0 | 28 |
| `tidrangescan` | 55 | 8 | 2 | 12 | 0 | 0 | 33 |
| `collate.utf8` | 58 | 4 | 54 | 0 | 0 | 0 | 0 |
| `collate.icu.utf8` | 703 | 11 | 189 | 0 | 0 | 435 | 68 |
| `incremental_sort` | 120 | 43 | 33 | 0 | 0 | 7 | 37 |
| `create_role` | 146 | 6 | 132 | 1 | 3 | 3 | 1 |
| `without_overlaps` | 658 | 8 | 2 | 0 | 0 | 634 | 14 |
| `generated_virtual` | 466 | 8 | 34 | 1 | 0 | 404 | 19 |
| `rules` | 619 | 187 | 77 | 10 | 0 | 336 | 9 |
| `psql` | 480 | 204 | 209 | 0 | 0 | 62 | 5 |
| `psql_crosstab` | 30 | 30 | 0 | 0 | 0 | 0 | 0 |
| `psql_pipeline` | 154 | 127 | 15 | 0 | 0 | 12 | 0 |
| `amutils` | 10 | 0 | 7 | 0 | 0 | 0 | 3 |
| `stats_ext` | 876 | 121 | 206 | 5 | 1 | 510 | 33 |
| `collate.linux.utf8` | 1 | 0 | 0 | 0 | 0 | 0 | 1 |
| `collate.windows.win1252` | 1 | 0 | 0 | 0 | 0 | 0 | 1 |
| `select_parallel` | 250 | 13 | 113 | 1 | 0 | 73 | 50 |
| `write_parallel` | 22 | 5 | 4 | 1 | 0 | 8 | 4 |
| `vacuum_parallel` | 14 | 6 | 6 | 0 | 0 | 0 | 2 |
| `maintain_every` | 16 | 1 | 8 | 0 | 0 | 5 | 2 |
| `publication` | 710 | 45 | 168 | 8 | 1 | 166 | 322 |
| `subscription` | 172 | 14 | 36 | 0 | 0 | 2 | 120 |
| `select_views` | 52 | 2 | 12 | 0 | 0 | 30 | 8 |
| `portals_p2` | 41 | 2 | 0 | 26 | 0 | 13 | 0 |
| `foreign_key` | 1,313 | 165 | 131 | 3 | 0 | 969 | 45 |
| `portals_inflight` | 35 | 12 | 10 | 0 | 0 | 11 | 2 |
| `cluster` | 218 | 74 | 45 | 1 | 0 | 81 | 17 |
| `dependency` | 62 | 7 | 49 | 0 | 0 | 4 | 2 |
| `guc` | 223 | 15 | 88 | 0 | 0 | 109 | 11 |
| `bitmapops` | 12 | 8 | 4 | 0 | 0 | 0 | 0 |
| `combocid` | 62 | 40 | 9 | 0 | 0 | 0 | 13 |
| `tsearch` | 446 | 1 | 225 | 3 | 0 | 202 | 15 |
| `tsdicts` | 131 | 0 | 128 | 0 | 0 | 0 | 3 |
| `foreign_data` | 539 | 6 | 338 | 12 | 0 | 164 | 19 |
| `window` | 400 | 67 | 50 | 2 | 8 | 219 | 54 |
| `xmlmap` | 40 | 0 | 31 | 2 | 0 | 7 | 0 |
| `functional_deps` | 40 | 15 | 14 | 0 | 0 | 11 | 0 |
| `advisory_lock` | 38 | 8 | 14 | 0 | 0 | 0 | 16 |
| `indirect_toast` | 28 | 3 | 7 | 0 | 0 | 16 | 2 |
| `equivclass` | 96 | 3 | 27 | 0 | 0 | 29 | 37 |
| `alter_column_type` | 215 | 50 | 52 | 3 | 15 | 91 | 4 |
| `json` | 470 | 87 | 249 | 0 | 2 | 130 | 2 |
| `jsonb` | 1,098 | 638 | 259 | 6 | 6 | 184 | 5 |
| `json_encoding` | 44 | 34 | 8 | 2 | 0 | 0 | 0 |
| `jsonpath` | 224 | 42 | 48 | 52 | 82 | 0 | 0 |
| `jsonpath_encoding` | 32 | 22 | 2 | 0 | 8 | 0 | 0 |
| `jsonb_jsonpath` | 836 | 118 | 397 | 26 | 7 | 288 | 0 |
| `sqljson` | 233 | 10 | 178 | 0 | 0 | 18 | 27 |
| `sqljson_queryfuncs` | 356 | 10 | 278 | 0 | 1 | 66 | 1 |
| `sqljson_jsontable` | 133 | 5 | 92 | 0 | 0 | 29 | 7 |
| `plancache` | 97 | 9 | 48 | 0 | 0 | 30 | 10 |
| `limit` | 80 | 32 | 4 | 10 | 0 | 26 | 8 |
| `plpgsql` | 941 | 35 | 242 | 2 | 0 | 656 | 6 |
| `copy2` | 284 | 92 | 94 | 0 | 0 | 98 | 0 |
| `temp` | 207 | 101 | 41 | 5 | 2 | 53 | 5 |
| `domain` | 482 | 10 | 99 | 2 | 0 | 365 | 6 |
| `rangefuncs` | 428 | 47 | 77 | 36 | 1 | 243 | 24 |
| `prepare` | 33 | 0 | 18 | 0 | 0 | 7 | 8 |
| `conversion` | 65 | 16 | 14 | 0 | 0 | 32 | 3 |
| `truncate` | 193 | 44 | 10 | 0 | 1 | 138 | 0 |
| `alter_table` | 1,778 | 527 | 280 | 24 | 8 | 869 | 70 |
| `sequence` | 261 | 112 | 29 | 5 | 32 | 81 | 2 |
| `polymorphism` | 423 | 17 | 147 | 0 | 0 | 255 | 4 |
| `rowtypes` | 294 | 36 | 108 | 0 | 1 | 129 | 20 |
| `returning` | 149 | 24 | 14 | 1 | 0 | 86 | 24 |
| `largeobject` | 127 | 13 | 2 | 0 | 0 | 103 | 9 |
| `with` | 307 | 103 | 91 | 10 | 29 | 58 | 16 |
| `xml` | 272 | 3 | 206 | 0 | 0 | 55 | 8 |
| `rowtypes_alter` | 495 | 90 | 195 | 7 | 8 | 189 | 6 |
| `partition_join` | 640 | 0 | 60 | 1 | 0 | 441 | 138 |
| `partition_prune` | 853 | 40 | 130 | 2 | 0 | 378 | 303 |
| `reloptions` | 66 | 8 | 39 | 0 | 0 | 0 | 19 |
| `hash_part` | 29 | 0 | 10 | 5 | 8 | 6 | 0 |
| `indexing` | 615 | 59 | 130 | 12 | 4 | 354 | 56 |
| `partition_aggregate` | 137 | 1 | 23 | 0 | 0 | 72 | 41 |
| `partition_info` | 73 | 3 | 45 | 0 | 0 | 17 | 8 |
| `tuplesort` | 108 | 21 | 16 | 28 | 0 | 27 | 16 |
| `explain` | 60 | 4 | 18 | 0 | 0 | 38 | 0 |
| `memoize` | 87 | 11 | 30 | 0 | 0 | 39 | 7 |
| `stats` | 475 | 118 | 154 | 3 | 0 | 49 | 151 |
| `predicate` | 42 | 15 | 1 | 0 | 0 | 4 | 22 |
| `numa` | 2 | 0 | 1 | 0 | 0 | 0 | 1 |
| `attribute_version` | 107 | 11 | 26 | 11 | 2 | 49 | 8 |
| `compression` | 87 | 28 | 35 | 0 | 0 | 24 | 0 |
| `compression_pglz` | 18 | 0 | 2 | 0 | 0 | 0 | 16 |
| `oidjoins` | 1 | 0 | 1 | 0 | 0 | 0 | 0 |
| `event_trigger` | 230 | 23 | 110 | 10 | 1 | 83 | 3 |
| `event_trigger_login` | 11 | 1 | 4 | 0 | 0 | 3 | 3 |
| `fast_default` | 275 | 5 | 20 | 0 | 0 | 222 | 28 |
| `tablespace` | 204 | 14 | 64 | 3 | 0 | 81 | 42 |
| `numeric_big` | 552 | 394 | 4 | 0 | 0 | 154 | 0 |
| `reindex_catalog` | 20 | 2 | 13 | 0 | 0 | 0 | 5 |
| all | 51,598 | 9,559 | 13,703 | 671 | 397 | 22,666 | 4,602 |

## Write this page again

```sh
.github/scripts/pg_regress.sh --subject postgresql all
.github/scripts/pg_regress.sh --skip-build all
uv run --no-project python .github/scripts/pg_regress_page.py collect e2e/target/pgregress
```

CI fails when this page and the [result](../e2e/src/test/resources/pgregress/result) disagree.

## Licence of the quoted statements

The statements quoted above are from `src/test/regress/sql` of PostgreSQL at tag `REL_18_7`, under the PostgreSQL License. The notice is in [`ATTRIBUTIONS.md`](../ATTRIBUTIONS.md) and in [`LICENSES/PostgreSQL.txt`](../LICENSES/PostgreSQL.txt).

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
| engine | [`7951c94d46`](https://github.com/humemai/arcadedb/commit/7951c94d461b4f96ddb40993a9e725fa5c3f15a8) |
| CI run | [50493074091](https://github.com/humemai/arcadedb/actions/runs/50493074091) |
| date | 2026-12-19 (UTC) |

## Counts

| verdict | statements | share of all statements |
| --- | ---: | ---: |
| passed | 9,967 | 19.3% |
| refused, `0A000` | 13,750 | 26.6% |
| refused, other code | 705 | 1.4% |
| wrong | 164 | 0.3% |
| blocked | 22,411 | 43.4% |
| out of scope | 4,601 | 8.9% |
| all | 51,598 | 100% |

| verdict | rule, in short |
| --- | --- |
| passed | the same result on both, or the same SQLSTATE on both |
| refused | an error where PostgreSQL succeeds, or `0A000` where PostgreSQL raises another error |
| wrong | another result or other table contents, success where PostgreSQL raises an error, another code than PostgreSQL (`0A000` aside), a crash, or a timeout |
| blocked | not judged: the two sides cannot be made to agree on what the statement uses or depends on |
| out of scope | one of the entries of a closed list |

24,586 statements were judged, and 4,327 of them on a table that the harness had copied from PostgreSQL into ArcadeDB through the engine's own API. 2,813 `psql` commands never reach a server and are not statements, and 477 statements that `psql` does not send are not counted either.

A check of the harness: in the same CI run, with a second PostgreSQL server as the side under test, all 237 files gave only passed (46,997 statements) and out of scope (4,601).

## Wrong statements, by cause

164 statements are wrong, in 15 groups of one cause each. Each group has the issue that tracks it, with an example. A statement is named by its file and the line of the file where it starts, and is quoted on one line, cut after 120 characters. The two codes are the SQLSTATE of PostgreSQL and the one of `postgresql`; `00000` is success.

72 of them, in 3 groups, are differences that are kept by decision and listed in [Kept differences](postgresql-differences.md#kept-differences); they count as wrong here and are marked "kept" in the cause.

| cause | issue | wrong statements |
| --- | --- | ---: |
| A statement that PostgreSQL refuses for a missing privilege succeeds (kept as a [listed difference](postgresql-differences.md#kept-differences)) | [#176](https://github.com/humemai/arcadedb/issues/176) | 70 |
| FETCH and CLOSE of a cursor that the statements declared answer that the cursor does not exist | [#556](https://github.com/humemai/arcadedb/issues/556) | 19 |
| Another SQLSTATE than PostgreSQL's where both refuse (one-off differences, to split) | [#557](https://github.com/humemai/arcadedb/issues/557) | 15 |
| A call of a PostgreSQL function with a regclass, regtype, enum, or VARIADIC any argument answers 42883 instead of 0A000 | [#616](https://github.com/humemai/arcadedb/issues/616) | 12 |
| A DROP or ALTER that other objects depend on succeeds where PostgreSQL refuses it | [#555](https://github.com/humemai/arcadedb/issues/555) | 12 |
| Another answer than PostgreSQL's for a single statement (one-off differences, to split) | [#550](https://github.com/humemai/arcadedb/issues/550) | 9 |
| A statement that PostgreSQL refuses succeeds (one-off differences, to split) | [#559](https://github.com/humemai/arcadedb/issues/559) | 5 |
| A sequence made by `serial` answers other values than PostgreSQL after DDL on its table | [#561](https://github.com/humemai/arcadedb/issues/561) | 5 |
| `to_char` of a number answers other text than PostgreSQL | [#562](https://github.com/humemai/arcadedb/issues/562) | 5 |
| Typed tables (`CREATE TABLE ... OF type`) are not refused as PostgreSQL refuses their ALTER | [#552](https://github.com/humemai/arcadedb/issues/552) | 4 |
| A `WITH RECURSIVE` query that PostgreSQL refuses with `42P19` answers `42P01` or succeeds | [#613](https://github.com/humemai/arcadedb/issues/613) | 2 |
| A set-returning function beside other select items or with DISTINCT ON answers other rows | [#554](https://github.com/humemai/arcadedb/issues/554) | 2 |
| A `timestamptz` value answers as ISO text with `T` and `Z` where PostgreSQL answers its session format with the session's zone | [#558](https://github.com/humemai/arcadedb/issues/558) | 2 |
| A constant division by zero in a branch that never runs succeeds (kept as a [listed difference](postgresql-differences.md#kept-differences)) | [#196](https://github.com/humemai/arcadedb/issues/196) | 1 |
| An internal error that only PostgreSQL's code raises (`unexpected object depending on column`) has no behaviour here to match (kept as a [listed difference](postgresql-differences.md#kept-differences)) | [#638](https://github.com/humemai/arcadedb/issues/638) | 1 |
| all | | 164 |

<details>
<summary>#176: 70 statements</summary>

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
| [privileges:624](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L624) | 42501 / 00000 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = s.b WHEN NOT MATCHED THEN INSERT VALU ...` |
| [privileges:631](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L631) | 42501 / 00000 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = 'x' WHEN NOT MATCHED THEN INSERT VALU ...` |
| [privileges:638](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L638) | 42501 / 00000 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED AND s.b = 'x' THEN UPDATE SET b = 'x' WHEN NOT MATCHED TH ...` |
| [privileges:671](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L671) | 42501 / 00000 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = t.b WHEN NOT MATCHED THEN INSERT VALU ...` |
| [privileges:678](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L678) | 42501 / 00000 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = s.b, a = t.a + 1 WHEN NOT MATCHED THE ...` |
| [privileges:685](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/privileges.sql#L685) | 42501 / 00000 | `MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED AND t.b IS NOT NULL THEN UPDATE SET b = s.b WHEN NOT MATC ...` |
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
<summary>#557: 15 statements</summary>

Another SQLSTATE than PostgreSQL's where both refuse (one-off differences, to split)

| file and line | codes | statement |
| --- | --- | --- |
| [enum:289](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/enum.sql#L289) | 55P04 / 22P02 | `SELECT 'new'::bogus;` |
| [horology:660](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/horology.sql#L660) | 22008 / 22007 | `SELECT to_timestamp('0.-2147483648', 'SS.MS');` |
| [create_table:46](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/create_table.sql#L46) | 42P07 / 42601 | `CREATE TABLE as_select1 AS EXECUTE select1;` |
| [create_view:138](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/create_view.sql#L138) | 42P16 / 3F000 | `CREATE VIEW temp_view_test.v3_temp AS SELECT * FROM temp_table;` |
| [select_into:116](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/select_into.sql#L116) | 0A000 / 42601 | `CREATE VIEW foo AS SELECT 1 INTO int4_tbl;` |
| [join:4065](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/join.sql#L4065) | 42P09 / 42712 | `select * from int8_tbl x cross join (int4_tbl x cross join lateral (select x.f1) ss);` |
| [arrays:132](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/arrays.sql#L132) | 54000 / 42804 | `SELECT ('{}'::int[])[1][2][3][4][5][6][7];` |
| [arrays:707](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/arrays.sql#L707) | 0A000 / 42804 | `select array_remove('{{1,2,2},{1,4,3}}', 2);` |
| [merge:341](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/merge.sql#L341) | 23505 / 42804 | `MERGE INTO target t USING source AS s ON t.tid = s.sid WHEN NOT MATCHED THEN INSERT VALUES (4, NULL);` |
| [window:914](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L914) | 0A000 / 42883 | `select max(enroll_date) over (order by salary range between '1 year'::interval preceding and '2 years'::interval followi ...` |
| [jsonb:1340](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/jsonb.sql#L1340) | 42804 / 42883 | `select ('[1, "2", null]'::jsonb)[1.0];` |
| [indexing:94](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/indexing.sql#L94) | 2BP01 / 42704 | `drop index idxpart1_a_idx;` |
| [indexing:110](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/indexing.sql#L110) | 2BP01 / 42704 | `drop index idxpart1_temp_a_idx;` |
| [indexing:672](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/indexing.sql#L672) | 2BP01 / 42704 | `drop index idxpart0_pkey;` |
| [indexing:673](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/indexing.sql#L673) | 2BP01 / 42704 | `drop index idxpart1_pkey;` |

</details>

<details>
<summary>#616: 12 statements</summary>

A call of a PostgreSQL function with a regclass, regtype, enum, or VARIADIC any argument answers 42883 instead of 0A000

| file and line | codes | statement |
| --- | --- | --- |
| [enum:292](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/enum.sql#L292) | 55P04 / 42883 | `SELECT enum_last(null::bogus);` |
| [enum:294](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/enum.sql#L294) | 55P04 / 42883 | `SELECT enum_range(null::bogus);` |
| [polymorphism:656](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/polymorphism.sql#L656) | 42804 / 42883 | `select * from array_in('{1,2,3}','int4'::regtype,-1);` |
| [polymorphism:657](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/polymorphism.sql#L657) | 0A000 / 42883 | `select anyrange_in('[10,20)','int4range'::regtype,-1);` |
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
<summary>#555: 12 statements</summary>

A DROP or ALTER that other objects depend on succeeds where PostgreSQL refuses it

| file and line | codes | statement |
| --- | --- | --- |
| [alter_column_type:10](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L10) | 0A000 / 00000 | `alter table at_tab1 alter column b type bigint;` |
| [alter_column_type:16](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L16) | 0A000 / 00000 | `alter table attbl alter column a type bigint;` |
| [alter_column_type:21](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L21) | 0A000 / 00000 | `alter table attbl alter column a type bigint;` |
| [alter_column_type:26](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L26) | 0A000 / 00000 | `alter table attbl alter column a type bigint;` |
| [alter_column_type:83](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L83) | 0A000 / 00000 | `alter table attbl alter column a type text;` |
| [alter_column_type:219](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L219) | 0A000 / 00000 | `alter table at_tab1 alter column b type bigint;` |
| [alter_column_type:225](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L225) | 0A000 / 00000 | `alter table at_tab1 alter column b type text;` |
| [alter_column_type:311](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L311) | 0A000 / 00000 | `alter table at_tab1 alter column b type text;` |
| [alter_table:175](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L175) | 0A000 / 00000 | `ALTER TABLE attmp ADD COLUMN b int4 DEFAULT 100;` |
| [alter_table:1714](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L1714) | 0A000 / 00000 | `alter table at_tab1 alter column b type varchar;` |
| [alter_table:1718](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_table.sql#L1718) | 0A000 / 00000 | `alter table at_tab1 alter column b type varchar;` |
| [rowtypes:59](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/rowtypes.sql#L59) | 0A000 / 00000 | `alter table fullname add column suffix text default '';` |

</details>

<details>
<summary>#550: 9 statements</summary>

Another answer than PostgreSQL's for a single statement (one-off differences, to split)

| file and line | codes | statement |
| --- | --- | --- |
| [date:328](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/date.sql#L328) | 00000 / 00000 | `select 'infinity'::date, '-infinity'::date;` |
| [timestamp:48](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamp.sql#L48) | 00000 / 00000 | `INSERT INTO TIMESTAMP_TBL VALUES ('-infinity');` |
| [tsrf:153](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/tsrf.sql#L153) | 00000 / 00000 | `SELECT DISTINCT ON (g) a, b, generate_series(1,3) g FROM (VALUES (3, 2), (3,1), (1,1), (1,4), (5,3), (5,1)) AS t(a, b);` |
| [window:484](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L484) | 00000 / 00000 | `select x, y, first_value(y) over w, last_value(y) over w from (select x, x as y from generate_series(1,5) as x union all ...` |
| [window:986](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L986) | 00000 / 00000 | `select first_value(salary) over(order by enroll_date groups between 1 preceding and 1 following), lead(salary) over(orde ...` |
| [window:991](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L991) | 00000 / 00000 | `select last_value(salary) over(order by enroll_date groups between 1 preceding and 1 following), lag(salary) over(order ...` |
| [window:995](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L995) | 00000 / 00000 | `select first_value(salary) over(order by enroll_date groups between 1 following and 3 following exclude current row), le ...` |
| [window:1002](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L1002) | 00000 / 00000 | `select last_value(salary) over(order by enroll_date groups between 1 following and 3 following exclude group), lag(salar ...` |
| [window:1415](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/window.sql#L1415) | 00000 / 00000 | `SELECT * FROM (SELECT *, count(salary) OVER (PARTITION BY depname \|\| '') c1, -- w1 row_number() OVER (PARTITION BY depna ...` |

</details>

<details>
<summary>#559: 5 statements</summary>

A statement that PostgreSQL refuses succeeds (one-off differences, to split)

| file and line | codes | statement |
| --- | --- | --- |
| [date:363](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/date.sql#L363) | 22023 / 00000 | `SELECT EXTRACT(MICROSEC FROM DATE 'infinity');` |
| [timestamp:181](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamp.sql#L181) | 22023 / 00000 | `SELECT date_trunc( 'ago', timestamp 'infinity' ) AS invalid_trunc;` |
| [timestamptz:223](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L223) | 22023 / 00000 | `SELECT date_trunc( 'ago', timestamp with time zone 'infinity' ) AS invalid_trunc;` |
| [constraints:774](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/constraints.sql#L774) | 55000 / 00000 | `alter table cnn_pk add primary key (a);` |
| [truncate:235](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/truncate.sql#L235) | 42P01 / 00000 | `SELECT nextval('truncate_a_id1');` |

</details>

<details>
<summary>#561: 5 statements</summary>

A sequence made by `serial` answers other values than PostgreSQL after DDL on its table

| file and line | codes | statement |
| --- | --- | --- |
| [sequence:304](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L304) | 42501 / 42P01 | `SELECT nextval('seq3');` |
| [sequence:339](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L339) | 42501 / 42P01 | `SELECT currval('seq3');` |
| [sequence:367](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L367) | 42501 / 55000 | `SELECT lastval();` |
| [sequence:385](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L385) | 42501 / 42P01 | `SELECT setval('seq3', 5);` |
| [sequence:395](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/sequence.sql#L395) | 42501 / 22023 | `ALTER SEQUENCE sequence_test2 START WITH 1;` |

</details>

<details>
<summary>#562: 5 statements</summary>

`to_char` of a number answers other text than PostgreSQL

| file and line | codes | statement |
| --- | --- | --- |
| [int8:124](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/int8.sql#L124) | 00000 / 00000 | `SELECT to_char(q2, E'99999 "text" 9999 "9999" 999 "\\"text between quote marks\\"" 9999') FROM INT8_TBL;` |
| [numeric:995](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L995) | 00000 / 00000 | `SELECT to_char(val, E'99999 "text" 9999 "9999" 999 "\\"text between quote marks\\"" 9999') FROM num_data;` |
| [numeric:1033](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L1033) | 00000 / 00000 | `SELECT to_char('100'::numeric, 'FM999.');` |
| [numeric:1054](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L1054) | 00000 / 00000 | `SELECT to_char('100'::numeric, 'f\"oo999');` |
| [numeric:1055](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/numeric.sql#L1055) | 00000 / 00000 | `SELECT to_char('100'::numeric, 'f\\"oo999');` |

</details>

<details>
<summary>#552: 4 statements</summary>

Typed tables (`CREATE TABLE ... OF type`) are not refused as PostgreSQL refuses their ALTER

| file and line | codes | statement |
| --- | --- | --- |
| [typed_table:18](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/typed_table.sql#L18) | 42809 / 00000 | `ALTER TABLE persons ADD COLUMN comment text;` |
| [typed_table:19](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/typed_table.sql#L19) | 42809 / 00000 | `ALTER TABLE persons DROP COLUMN name;` |
| [typed_table:20](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/typed_table.sql#L20) | 42809 / 00000 | `ALTER TABLE persons RENAME COLUMN id TO num;` |
| [typed_table:21](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/typed_table.sql#L21) | 42809 / 42703 | `ALTER TABLE persons ALTER COLUMN name TYPE varchar;` |

</details>

<details>
<summary>#613: 2 statements</summary>

A `WITH RECURSIVE` query that PostgreSQL refuses with `42P19` answers `42P01` or succeeds

| file and line | codes | statement |
| --- | --- | --- |
| [with:1073](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1073) | 42804 / 00000 | `WITH RECURSIVE foo(i) AS (SELECT i::numeric(3,0) FROM (VALUES(1),(2)) t(i) UNION ALL SELECT (i+1)::numeric(10,0) FROM fo ...` |
| [with:1218](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/with.sql#L1218) | 00000 / 00000 | `WITH RECURSIVE tab(id_key,link) AS (VALUES (1,17), (2,17), (3,17), (4,17), (6,17), (5,17)), iter (id_key, row_type, link ...` |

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
<summary>#558: 2 statements</summary>

A `timestamptz` value answers as ISO text with `T` and `Z` where PostgreSQL answers its session format with the session's zone

| file and line | codes | statement |
| --- | --- | --- |
| [timestamp:178](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamp.sql#L178) | 00000 / 00000 | `SELECT date_trunc( 'week', timestamp 'infinity' ) AS inf_trunc;` |
| [timestamptz:220](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/timestamptz.sql#L220) | 00000 / 00000 | `SELECT date_trunc( 'week', timestamp with time zone 'infinity' ) AS inf_trunc;` |

</details>

<details>
<summary>#196: 1 statements</summary>

A constant division by zero in a branch that never runs succeeds (kept as a [listed difference](postgresql-differences.md#kept-differences))

| file and line | codes | statement |
| --- | --- | --- |
| [case:72](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/case.sql#L72) | 22012 / 00000 | `SELECT CASE WHEN i > 100 THEN 1/0 ELSE 0 END FROM case_tbl;` |

</details>

<details>
<summary>#638: 1 statements</summary>

An internal error that only PostgreSQL's code raises (`unexpected object depending on column`) has no behaviour here to match (kept as a [listed difference](postgresql-differences.md#kept-differences))

| file and line | codes | statement |
| --- | --- | --- |
| [alter_column_type:92](https://github.com/postgres/postgres/blob/REL_18_7/src/test/regress/sql/alter_column_type.sql#L92) | XX000 / 00000 | `alter table attbl alter column a type bigint;` |

</details>

## Why statements are refused

The messages are the language's own, with names, values, and numbers taken out.

### With `0A000`

| message | statements |
| --- | ---: |
| `SET is not supported by the postgresql language` | 1,647 |
| `CREATE FUNCTION is not supported by the postgresql language` | 679 |
| `RESET is not supported by the postgresql language` | 623 |
| `A table option (INHERITS, PARTITION BY, USING, WITH, ON COMMIT or TABLESPACE) is not supported by the postgresql language` | 584 |
| `A temporary or unlogged table is not supported by the postgresql language` | 382 |
| `EXECUTE is not supported by the postgresql language` | 226 |
| `GRANT is not supported by the postgresql language` | 200 |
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
| `This form of FROM (ROWS FROM, XMLTABLE, JSON_TABLE and the like) is not supported by the postgresql language` | 104 |
| `REINDEX is not supported by the postgresql language` | 103 |
| `The function pg_input_error_info(unknown, unknown) is not supported by the postgresql language` | 100 |
| `ALTER OPERATOR is not supported by the postgresql language` | 99 |
| `JSON_QUERY is not supported by the postgresql language` | 98 |
| `REVOKE is not supported by the postgresql language` | 97 |
| every other one | 7,070 |
| all | 13,750 |

### With another code

| message | statements |
| --- | ---: |
| `cursor "..." does not exist` | 246 |
| `index "..." does not exist` | 70 |
| `syntax error at or near "..." of jsonpath input` | 67 |
| `function does not exist` | 65 |
| `relation "..." does not exist` | 62 |
| `schema "..." does not exist` | 56 |
| `time zone "..." not recognized` | 33 |
| `missing FROM-clause entry for table "..."` | 11 |
| `syntax error at or near "..."` | 11 |
| `invalid input syntax for type timestamp with time zone: "..."` | 6 |
| `relation "..." already exists` | 6 |
| `invalid value "..." for "...". Detail: Value must be a month name.` | 5 |
| `out of memory: a common table expression holds more than n bytes of rows in memory (estimated)` | 5 |
| `cannot drop table atacc1 because other objects depend on it: view myview depends on table atacc1` | 4 |
| `cannot drop table my_table because other objects depend on it: view my_view depends on table my_table` | 4 |
| `argument of LIMIT or OFFSET must not contain variables` | 3 |
| `arguments to GROUPING must be grouping expressions of the associated query level` | 3 |
| `operator does not exist` | 3 |
| `type "..." does not exist` | 3 |
| `column "..." must appear in the GROUP BY clause or be used in an aggregate function` | 2 |
| every other one | 40 |
| all | 705 |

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
| `format_type` | 3 |
| `pg_stat_reset_single_table_counters` | 3 |
| `enum_first` | 2 |
| `pg_basetype` | 2 |
| `tt14f` | 2 |
| `array_in` | 1 |
| `fipshash` | 1 |
| `functest_s_14` | 1 |
| `pg_get_acl` | 1 |
| `pg_get_function_arg_default` | 1 |
| `pg_get_viewdef` | 1 |
| `pg_sequence_parameters` | 1 |
| `textmultirange` | 1 |
| `unbounded_syntax_test1a` | 1 |
| `unbounded_syntax_test2a` | 1 |
| all | 65 |

## Why statements are blocked

A statement with several reasons is counted under the first one. 659 statements are blocked first by a column of type `name`, and 452 by a column of type `char(n)`; whether the language gets the two types is [open](https://github.com/humemai/arcadedb/issues/119).

| reason | statements |
| --- | ---: |
| `inheritance and partitions are not copied` | 4,677 |
| `the language refused the statement that makes it` | 3,166 |
| `only tables of public and temporary tables are copied` | 2,612 |
| `the other side cannot hold a view` | 1,173 |
| `runs while extra_float_digits differs: the language refused the statement that sets it` | 1,169 |
| `runs while datestyle differs: the language refused the statement that sets it` | 1,149 |
| `a column of type name cannot be held` | 659 |
| `a column of type int4range cannot be held` | 605 |
| `the copy differs from the table in information_schema` | 489 |
| `runs while bytea_output differs: the language refused the statement that sets it` | 484 |
| `a column of type character(n) cannot be held` | 452 |
| `a value of type numeric cannot be held` | 354 |
| `for a write: the copy does not carry a default, identity or generated column` | 344 |
| `the search path puts it outside of public, and only tables of public and temporary tables are held` | 320 |
| `runs while standard_conforming_strings differs: the language refused the statement that sets it` | 271 |
| `a column of type point cannot be held` | 234 |
| `a column of type box cannot be held` | 224 |
| `for a write: a table of the language has a default, identity or generated column` | 190 |
| `a column of type tsvector cannot be held` | 183 |
| `for a write: the copy does not carry a foreign key that refers to it` | 130 |
| every other one | 3,526 |
| all | 22,411 |

## Out of scope

The [list](../e2e/src/test/resources/pgregress/out-of-scope.tsv) is closed, and a change to it goes through a pull request.

| reason | statements |
| --- | ---: |
| PostgreSQL does not fix the answer | 173 |
| PostgreSQL internals | 3,750 |
| server administration | 678 |
| all | 4,601 |

| entry of the list | reason | statements |
| --- | --- | ---: |
| `explain` | PostgreSQL internals | 2,202 |
| `catalog-relation` | PostgreSQL internals | 1,194 |
| `publication` | server administration | 434 |
| `system-column` | PostgreSQL internals | 253 |
| `two-runs` | PostgreSQL does not fix the answer | 160 |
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
| all | | 4,601 |

## What the missing C library changes

`pg_regress` builds a library of C functions, `regress.so`, for the suite. The harness does not. A statement that defines a function of that code, or calls one, is out of scope. What else changes is that PostgreSQL itself fails where the suite expects success, when a type or another object needs such a function; both sides are then compared with that error. The table has every file that defines or calls such a function. Compare the two last columns: they are not the same measure, because the suite runs all files in one database with its own settings.

| file | statements | defines C code | calls C code | wrong | errors of PostgreSQL | `ERROR` lines the suite expects |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `test_setup` | 71 | 4 | 0 | 0 | 4 | 0 |
| `float4` | 100 | 2 | 0 | 0 | 30 | 30 |
| `float8` | 184 | 2 | 0 | 0 | 45 | 45 |
| `type_sanity` | 63 | 1 | 1 | 0 | 2 | 0 |
| `opr_sanity` | 131 | 0 | 14 | 0 | 14 | 0 |
| `expressions` | 79 | 3 | 1 | 0 | 1 | 1 |
| `encoding` | 75 | 6 | 17 | 0 | 32 | 18 |
| `create_function_c` | 5 | 3 | 0 | 0 | 5 | 3 |
| `create_type` | 95 | 24 | 3 | 0 | 46 | 27 |
| `create_view` | 310 | 1 | 1 | 1 | 21 | 19 |
| `create_cast` | 24 | 2 | 0 | 0 | 3 | 3 |
| `triggers` | 1,073 | 1 | 2 | 0 | 75 | 72 |
| `privileges` | 1,402 | 1 | 1 | 62 | 244 | 244 |
| `lock` | 131 | 1 | 1 | 0 | 6 | 4 |
| `alter_generic` | 333 | 1 | 2 | 0 | 111 | 108 |
| `alter_operator` | 70 | 1 | 1 | 0 | 12 | 12 |
| `misc` | 61 | 2 | 3 | 0 | 5 | 0 |
| `misc_functions` | 150 | 6 | 32 | 0 | 47 | 12 |
| `psql` | 480 | 1 | 0 | 0 | 54 | 31 |
| `foreign_data` | 539 | 1 | 1 | 0 | 131 | 126 |
| `window` | 400 | 1 | 2 | 7 | 40 | 40 |
| `indirect_toast` | 28 | 1 | 1 | 0 | 7 | 0 |
| `equivclass` | 96 | 11 | 2 | 0 | 0 | 0 |
| `sqljson` | 233 | 2 | 0 | 0 | 55 | 55 |
| `conversion` | 65 | 2 | 1 | 0 | 38 | 3 |
| `rowtypes` | 294 | 0 | 5 | 1 | 37 | 32 |
| `rowtypes_alter` | 495 | 0 | 2 | 8 | 84 | 83 |
| `attribute_version` | 107 | 1 | 6 | 2 | 10 | 11 |
| `compression_pglz` | 18 | 2 | 14 | 0 | 18 | 11 |
| these files | 7,112 | 83 | 113 | 81 | 1,177 | 990 |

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
| `name` | 40 | 2 | 19 | 0 | 0 | 19 | 0 |
| `varchar` | 22 | 0 | 3 | 0 | 0 | 19 | 0 |
| `text` | 74 | 60 | 14 | 0 | 0 | 0 | 0 |
| `int2` | 76 | 67 | 9 | 0 | 0 | 0 | 0 |
| `int4` | 101 | 90 | 11 | 0 | 0 | 0 | 0 |
| `int8` | 174 | 155 | 17 | 0 | 1 | 0 | 1 |
| `oid` | 37 | 0 | 11 | 0 | 0 | 26 | 0 |
| `float4` | 100 | 65 | 25 | 1 | 0 | 7 | 2 |
| `float8` | 184 | 64 | 22 | 1 | 0 | 95 | 2 |
| `bit` | 132 | 0 | 81 | 0 | 0 | 51 | 0 |
| `numeric` | 1,057 | 662 | 134 | 0 | 4 | 257 | 0 |
| `txid` | 47 | 10 | 20 | 0 | 0 | 8 | 9 |
| `uuid` | 68 | 1 | 19 | 0 | 0 | 28 | 20 |
| `enum` | 170 | 72 | 29 | 16 | 3 | 40 | 10 |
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
| `date` | 271 | 87 | 35 | 0 | 2 | 147 | 0 |
| `time` | 44 | 6 | 21 | 0 | 0 | 17 | 0 |
| `timetz` | 57 | 3 | 30 | 0 | 0 | 24 | 0 |
| `timestamp` | 177 | 42 | 34 | 1 | 3 | 94 | 3 |
| `timestamptz` | 404 | 103 | 134 | 39 | 2 | 122 | 4 |
| `interval` | 446 | 0 | 17 | 0 | 0 | 428 | 1 |
| `inet` | 116 | 1 | 28 | 3 | 0 | 78 | 6 |
| `macaddr` | 35 | 0 | 5 | 0 | 0 | 30 | 0 |
| `macaddr8` | 71 | 0 | 26 | 0 | 0 | 45 | 0 |
| `multirangetypes` | 622 | 0 | 399 | 9 | 0 | 214 | 0 |
| `geometry` | 162 | 0 | 1 | 0 | 0 | 159 | 2 |
| `horology` | 399 | 65 | 122 | 7 | 1 | 200 | 4 |
| `tstypes` | 238 | 0 | 1 | 0 | 0 | 237 | 0 |
| `regex` | 105 | 0 | 1 | 0 | 0 | 95 | 9 |
| `type_sanity` | 63 | 0 | 0 | 0 | 0 | 0 | 63 |
| `opr_sanity` | 131 | 0 | 0 | 0 | 0 | 0 | 131 |
| `misc_sanity` | 5 | 0 | 0 | 0 | 0 | 0 | 5 |
| `comments` | 6 | 6 | 0 | 0 | 0 | 0 | 0 |
| `expressions` | 79 | 19 | 17 | 0 | 0 | 35 | 8 |
| `unicode` | 29 | 0 | 29 | 0 | 0 | 0 | 0 |
| `xid` | 84 | 10 | 52 | 0 | 0 | 13 | 9 |
| `mvcc` | 11 | 4 | 7 | 0 | 0 | 0 | 0 |
| `database` | 27 | 2 | 23 | 0 | 0 | 0 | 2 |
| `stats_import` | 179 | 5 | 31 | 3 | 0 | 18 | 122 |
| `encoding` | 75 | 40 | 10 | 0 | 0 | 2 | 23 |
| `euc_kr` | 2 | 0 | 2 | 0 | 0 | 0 | 0 |
| `copy` | 107 | 24 | 39 | 0 | 0 | 40 | 4 |
| `copyselect` | 40 | 13 | 12 | 1 | 0 | 14 | 0 |
| `copydml` | 59 | 5 | 14 | 0 | 0 | 40 | 0 |
| `copyencoding` | 17 | 2 | 15 | 0 | 0 | 0 | 0 |
| `insert` | 390 | 29 | 42 | 0 | 0 | 304 | 15 |
| `insert_conflict` | 261 | 50 | 26 | 17 | 0 | 142 | 26 |
| `create_function_c` | 5 | 1 | 0 | 0 | 0 | 0 | 4 |
| `create_misc` | 88 | 0 | 1 | 0 | 0 | 86 | 1 |
| `create_operator` | 115 | 44 | 60 | 1 | 0 | 8 | 2 |
| `create_procedure` | 107 | 12 | 40 | 0 | 0 | 55 | 0 |
| `create_table` | 335 | 37 | 82 | 4 | 1 | 195 | 16 |
| `create_type` | 95 | 2 | 36 | 3 | 0 | 22 | 32 |
| `create_schema` | 27 | 0 | 27 | 0 | 0 | 0 | 0 |
| `create_index` | 696 | 148 | 156 | 25 | 0 | 262 | 105 |
| `create_index_spgist` | 202 | 32 | 30 | 0 | 0 | 60 | 80 |
| `create_view` | 310 | 16 | 94 | 4 | 1 | 176 | 19 |
| `index_including` | 135 | 7 | 27 | 0 | 0 | 72 | 29 |
| `index_including_gist` | 50 | 0 | 12 | 0 | 0 | 29 | 9 |
| `create_aggregate` | 59 | 0 | 45 | 0 | 0 | 11 | 3 |
| `create_function_sql` | 181 | 1 | 94 | 1 | 0 | 72 | 13 |
| `create_cast` | 24 | 0 | 5 | 0 | 0 | 16 | 3 |
| `constraints` | 568 | 161 | 131 | 2 | 1 | 261 | 12 |
| `triggers` | 1,073 | 133 | 155 | 4 | 0 | 748 | 33 |
| `select` | 87 | 27 | 19 | 0 | 0 | 30 | 11 |
| `inherit` | 884 | 100 | 136 | 2 | 0 | 495 | 151 |
| `typed_table` | 31 | 6 | 8 | 0 | 4 | 13 | 0 |
| `vacuum` | 328 | 132 | 52 | 0 | 0 | 119 | 25 |
| `drop_if_exists` | 161 | 20 | 115 | 5 | 0 | 15 | 6 |
| `updatable_views` | 1,185 | 0 | 1 | 0 | 0 | 1,139 | 45 |
| `roleattributes` | 80 | 0 | 48 | 0 | 0 | 0 | 32 |
| `create_am` | 142 | 28 | 45 | 0 | 0 | 32 | 37 |
| `hash_func` | 43 | 2 | 35 | 0 | 0 | 5 | 1 |
| `errors` | 87 | 38 | 36 | 0 | 0 | 5 | 8 |
| `infinite_recurse` | 3 | 1 | 1 | 0 | 0 | 1 | 0 |
| `sanity_check` | 3 | 1 | 0 | 0 | 0 | 0 | 2 |
| `select_into` | 67 | 30 | 16 | 4 | 1 | 6 | 10 |
| `select_distinct` | 101 | 35 | 41 | 0 | 0 | 10 | 15 |
| `select_distinct_on` | 23 | 10 | 2 | 0 | 0 | 4 | 7 |
| `select_implicit` | 44 | 4 | 1 | 0 | 0 | 39 | 0 |
| `select_having` | 23 | 0 | 1 | 0 | 0 | 22 | 0 |
| `subselect` | 361 | 129 | 52 | 7 | 0 | 70 | 103 |
| `union` | 198 | 68 | 65 | 0 | 0 | 21 | 44 |
| `case` | 64 | 46 | 7 | 1 | 1 | 6 | 3 |
| `join` | 1,022 | 367 | 193 | 14 | 2 | 111 | 335 |
| `aggregates` | 559 | 8 | 3 | 0 | 0 | 483 | 65 |
| `transactions` | 490 | 239 | 135 | 8 | 5 | 99 | 4 |
| `random` | 48 | 4 | 30 | 0 | 0 | 14 | 0 |
| `portals` | 354 | 126 | 27 | 100 | 4 | 80 | 17 |
| `arrays` | 515 | 148 | 210 | 1 | 2 | 152 | 2 |
| `btree_index` | 129 | 35 | 37 | 1 | 0 | 20 | 36 |
| `hash_index` | 100 | 63 | 23 | 0 | 0 | 13 | 1 |
| `update` | 286 | 32 | 34 | 0 | 0 | 188 | 32 |
| `delete` | 10 | 4 | 0 | 0 | 0 | 6 | 0 |
| `namespace` | 42 | 5 | 16 | 0 | 0 | 17 | 4 |
| `prepared_xacts` | 1 | 0 | 1 | 0 | 0 | 0 | 0 |
| `brin` | 77 | 18 | 38 | 0 | 0 | 18 | 3 |
| `gin` | 59 | 29 | 22 | 0 | 0 | 1 | 7 |
| `gist` | 84 | 2 | 19 | 4 | 0 | 46 | 13 |
| `spgist` | 41 | 2 | 11 | 0 | 0 | 27 | 1 |
| `privileges` | 1,402 | 198 | 836 | 17 | 62 | 227 | 62 |
| `init_privs` | 4 | 0 | 0 | 0 | 0 | 0 | 4 |
| `security_label` | 28 | 4 | 20 | 1 | 0 | 3 | 0 |
| `collate` | 146 | 1 | 43 | 0 | 0 | 97 | 5 |
| `matview` | 179 | 25 | 42 | 0 | 0 | 93 | 19 |
| `lock` | 131 | 38 | 19 | 0 | 0 | 64 | 10 |
| `replica_identity` | 76 | 19 | 11 | 0 | 0 | 34 | 12 |
| `rowsecurity` | 1,242 | 10 | 372 | 5 | 0 | 730 | 125 |
| `object_address` | 82 | 0 | 69 | 2 | 0 | 5 | 6 |
| `tablesample` | 58 | 5 | 22 | 13 | 0 | 12 | 6 |
| `groupingsets` | 217 | 71 | 43 | 5 | 0 | 46 | 52 |
| `drop_operator` | 12 | 0 | 8 | 0 | 0 | 0 | 4 |
| `password` | 53 | 0 | 47 | 0 | 0 | 0 | 6 |
| `identity` | 271 | 71 | 33 | 0 | 0 | 154 | 13 |
| `generated_stored` | 440 | 5 | 36 | 0 | 0 | 381 | 18 |
| `join_hash` | 279 | 58 | 172 | 0 | 0 | 19 | 30 |
| `brin_bloom` | 40 | 3 | 24 | 0 | 0 | 11 | 2 |
| `brin_multi` | 179 | 58 | 44 | 2 | 0 | 64 | 11 |
| `create_table_like` | 183 | 55 | 71 | 1 | 0 | 45 | 11 |
| `alter_generic` | 333 | 14 | 261 | 0 | 0 | 30 | 28 |
| `alter_operator` | 70 | 0 | 43 | 0 | 0 | 11 | 16 |
| `misc` | 61 | 7 | 10 | 0 | 0 | 39 | 5 |
| `async` | 11 | 0 | 11 | 0 | 0 | 0 | 0 |
| `dbsize` | 25 | 0 | 25 | 0 | 0 | 0 | 0 |
| `merge` | 572 | 330 | 68 | 2 | 6 | 149 | 17 |
| `misc_functions` | 150 | 5 | 84 | 0 | 0 | 15 | 46 |
| `sysviews` | 29 | 4 | 2 | 0 | 0 | 0 | 23 |
| `tsrf` | 74 | 31 | 32 | 2 | 2 | 0 | 7 |
| `tid` | 41 | 16 | 15 | 0 | 0 | 6 | 4 |
| `tidscan` | 49 | 9 | 5 | 7 | 0 | 0 | 28 |
| `tidrangescan` | 55 | 8 | 2 | 12 | 0 | 0 | 33 |
| `collate.utf8` | 58 | 4 | 54 | 0 | 0 | 0 | 0 |
| `collate.icu.utf8` | 703 | 11 | 191 | 0 | 0 | 433 | 68 |
| `incremental_sort` | 120 | 43 | 33 | 0 | 0 | 7 | 37 |
| `create_role` | 146 | 6 | 132 | 1 | 3 | 3 | 1 |
| `without_overlaps` | 658 | 8 | 2 | 0 | 0 | 634 | 14 |
| `generated_virtual` | 466 | 8 | 34 | 1 | 0 | 404 | 19 |
| `rules` | 619 | 181 | 75 | 10 | 0 | 344 | 9 |
| `psql` | 480 | 206 | 210 | 0 | 0 | 59 | 5 |
| `psql_crosstab` | 30 | 30 | 0 | 0 | 0 | 0 | 0 |
| `psql_pipeline` | 154 | 128 | 15 | 0 | 0 | 11 | 0 |
| `amutils` | 10 | 0 | 7 | 0 | 0 | 0 | 3 |
| `stats_ext` | 876 | 125 | 209 | 5 | 0 | 504 | 33 |
| `collate.linux.utf8` | 1 | 0 | 0 | 0 | 0 | 0 | 1 |
| `collate.windows.win1252` | 1 | 0 | 0 | 0 | 0 | 0 | 1 |
| `select_parallel` | 250 | 13 | 113 | 1 | 0 | 73 | 50 |
| `write_parallel` | 22 | 5 | 4 | 1 | 0 | 8 | 4 |
| `vacuum_parallel` | 14 | 6 | 6 | 0 | 0 | 0 | 2 |
| `maintain_every` | 16 | 2 | 8 | 0 | 0 | 4 | 2 |
| `publication` | 710 | 59 | 174 | 8 | 0 | 147 | 322 |
| `subscription` | 172 | 14 | 36 | 0 | 0 | 2 | 120 |
| `select_views` | 52 | 2 | 12 | 0 | 0 | 30 | 8 |
| `portals_p2` | 41 | 2 | 0 | 26 | 0 | 13 | 0 |
| `foreign_key` | 1,313 | 169 | 140 | 3 | 0 | 956 | 45 |
| `portals_inflight` | 35 | 12 | 10 | 0 | 0 | 11 | 2 |
| `cluster` | 218 | 75 | 45 | 1 | 0 | 80 | 17 |
| `dependency` | 62 | 8 | 52 | 0 | 0 | 0 | 2 |
| `guc` | 223 | 15 | 88 | 0 | 0 | 109 | 11 |
| `bitmapops` | 12 | 8 | 4 | 0 | 0 | 0 | 0 |
| `combocid` | 62 | 40 | 9 | 0 | 0 | 0 | 13 |
| `tsearch` | 446 | 1 | 225 | 3 | 0 | 202 | 15 |
| `tsdicts` | 131 | 0 | 128 | 0 | 0 | 0 | 3 |
| `foreign_data` | 539 | 6 | 338 | 12 | 0 | 164 | 19 |
| `window` | 400 | 68 | 50 | 2 | 7 | 219 | 54 |
| `xmlmap` | 40 | 0 | 31 | 2 | 0 | 7 | 0 |
| `functional_deps` | 40 | 15 | 14 | 0 | 0 | 11 | 0 |
| `advisory_lock` | 38 | 8 | 14 | 0 | 0 | 0 | 16 |
| `indirect_toast` | 28 | 4 | 7 | 0 | 0 | 15 | 2 |
| `equivclass` | 96 | 3 | 27 | 1 | 0 | 28 | 37 |
| `alter_column_type` | 215 | 54 | 52 | 3 | 9 | 93 | 4 |
| `json` | 470 | 95 | 243 | 0 | 0 | 130 | 2 |
| `jsonb` | 1,098 | 649 | 253 | 6 | 1 | 184 | 5 |
| `json_encoding` | 44 | 34 | 8 | 2 | 0 | 0 | 0 |
| `jsonpath` | 224 | 124 | 50 | 50 | 0 | 0 | 0 |
| `jsonpath_encoding` | 32 | 30 | 2 | 0 | 0 | 0 | 0 |
| `jsonb_jsonpath` | 836 | 121 | 413 | 14 | 0 | 288 | 0 |
| `sqljson` | 233 | 10 | 178 | 0 | 0 | 18 | 27 |
| `sqljson_queryfuncs` | 356 | 11 | 278 | 0 | 0 | 66 | 1 |
| `sqljson_jsontable` | 133 | 5 | 92 | 0 | 0 | 29 | 7 |
| `plancache` | 97 | 9 | 50 | 0 | 0 | 28 | 10 |
| `limit` | 80 | 32 | 4 | 10 | 0 | 26 | 8 |
| `plpgsql` | 941 | 35 | 242 | 2 | 0 | 656 | 6 |
| `copy2` | 284 | 95 | 94 | 0 | 0 | 95 | 0 |
| `temp` | 207 | 104 | 41 | 5 | 0 | 52 | 5 |
| `domain` | 482 | 11 | 97 | 4 | 0 | 364 | 6 |
| `rangefuncs` | 428 | 47 | 77 | 36 | 0 | 244 | 24 |
| `prepare` | 33 | 0 | 18 | 0 | 0 | 7 | 8 |
| `conversion` | 65 | 16 | 14 | 0 | 0 | 32 | 3 |
| `truncate` | 193 | 46 | 12 | 0 | 1 | 134 | 0 |
| `alter_table` | 1,778 | 550 | 281 | 27 | 3 | 847 | 70 |
| `sequence` | 261 | 161 | 39 | 12 | 5 | 42 | 2 |
| `polymorphism` | 423 | 16 | 145 | 1 | 2 | 255 | 4 |
| `rowtypes` | 294 | 36 | 108 | 0 | 1 | 129 | 20 |
| `returning` | 149 | 24 | 14 | 1 | 0 | 86 | 24 |
| `largeobject` | 127 | 13 | 2 | 0 | 0 | 103 | 9 |
| `with` | 307 | 124 | 95 | 10 | 2 | 60 | 16 |
| `xml` | 272 | 3 | 206 | 0 | 0 | 55 | 8 |
| `rowtypes_alter` | 495 | 93 | 195 | 7 | 8 | 186 | 6 |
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
| `stats` | 475 | 120 | 154 | 3 | 0 | 48 | 150 |
| `predicate` | 42 | 15 | 1 | 0 | 0 | 4 | 22 |
| `numa` | 2 | 0 | 1 | 0 | 0 | 0 | 1 |
| `attribute_version` | 107 | 11 | 26 | 11 | 2 | 49 | 8 |
| `compression` | 87 | 28 | 35 | 0 | 0 | 24 | 0 |
| `compression_pglz` | 18 | 0 | 2 | 0 | 0 | 0 | 16 |
| `oidjoins` | 1 | 0 | 1 | 0 | 0 | 0 | 0 |
| `event_trigger` | 230 | 25 | 112 | 10 | 0 | 80 | 3 |
| `event_trigger_login` | 11 | 2 | 4 | 0 | 0 | 2 | 3 |
| `fast_default` | 275 | 5 | 20 | 0 | 0 | 222 | 28 |
| `tablespace` | 204 | 14 | 65 | 3 | 0 | 80 | 42 |
| `numeric_big` | 552 | 394 | 4 | 0 | 0 | 154 | 0 |
| `reindex_catalog` | 20 | 2 | 13 | 0 | 0 | 0 | 5 |
| all | 51,598 | 9,967 | 13,750 | 705 | 164 | 22,411 | 4,601 |

## Write this page again

```sh
.github/scripts/pg_regress.sh --subject postgresql all
.github/scripts/pg_regress.sh --skip-build all
uv run --no-project python .github/scripts/pg_regress_page.py collect e2e/target/pgregress
```

CI fails when this page and the [result](../e2e/src/test/resources/pgregress/result) disagree.

## Licence of the quoted statements

The statements quoted above are from `src/test/regress/sql` of PostgreSQL at tag `REL_18_7`, under the PostgreSQL License. The notice is in [`ATTRIBUTIONS.md`](../ATTRIBUTIONS.md) and in [`LICENSES/PostgreSQL.txt`](../LICENSES/PostgreSQL.txt).

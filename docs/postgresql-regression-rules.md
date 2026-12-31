# Rules of the PostgreSQL regression harness

The harness runs the files of PostgreSQL's `src/test/regress/sql` at tag `REL_18_7` statement by statement, on a PostgreSQL 18.7 server and on the `postgresql` language of this fork, and gives each statement one verdict. These rules were written before the first published run, so that a count cannot be shaped afterwards (fork issue #119). A change to them goes through a pull request with self-tests. The rules that name an issue below were added after the first run, for causes of wrong statements that the run showed (fork issue #121).

## Run it

```sh
.github/scripts/pg_regress.sh                       # the eight files of the syntax corpus
.github/scripts/pg_regress.sh case,join             # these files
.github/scripts/pg_regress.sh all                   # every file
.github/scripts/pg_regress.sh --subject postgresql  # PostgreSQL on both sides
```

It needs git, a JDK 21, and a container runtime. In CI it is the workflow "PostgreSQL prototype - regression files": it runs the eight files of the syntax corpus on every push to `feat/postgresql-prototype`, for a pull request that changes the harness or carries the label `run-slow`, and any other set by hand. The result is in `e2e/target/pgregress/<subject>/`: one `<file>.tsv` for each file, with one line for each statement (file, line, verdict, the SQLSTATE of PostgreSQL, the SQLSTATE of the other side, the reason, and the statement), and `summary.md` with the counts.

PostgreSQL's files are fetched by the script at the pinned tag and are not committed.

## The published page

[`postgresql-regression.md`](postgresql-regression.md) holds the counts of one run over every file. A script writes it, never a hand:

```sh
uv run --no-project python .github/scripts/pg_regress_page.py collect e2e/target/pgregress  # or the downloaded artifact
uv run --no-project python .github/scripts/pg_regress_page.py check
```

`collect` reads both sides of the run and fails unless the run with PostgreSQL on both sides holds only passed and out of scope, and unless its counts equal those of the run's `summary.md`. It keeps what the page needs in [`result`](../e2e/src/test/resources/pgregress/result); the only statement text there is that of the wrong statements, under the licence that [`ATTRIBUTIONS.md`](../ATTRIBUTIONS.md) names. CI runs `check`, which fails when the page and the result disagree, when a row does not add up, or when a wrong statement has no cause with an issue. [`causes.tsv`](../e2e/src/test/resources/pgregress/causes.tsv) gives each wrong statement the cause of the first rule that matches it, and each cause its issue. A new cause is a pull request with its issue.

## Verdicts

| verdict | rule |
| --- | --- |
| passed | the same result on both, or the same SQLSTATE on both |
| refused | `postgresql` raises an error where PostgreSQL succeeds, or raises `0A000` where PostgreSQL raises another error. `0A000` and other codes are counted apart |
| wrong | `postgresql` succeeds with another result or other table contents, succeeds where PostgreSQL raises an error, raises another code than PostgreSQL (`0A000` aside), crashes, or times out |
| tied order | the values differ from PostgreSQL's only because rows that tie in a sort come in another order, which SQL does not fix (fork issue #635). It is judged and counted apart, and it is not wrong |
| blocked | not judged: the two sides cannot be made to agree on what the statement uses or depends on |
| out of scope | one of the three reasons below |

"The same result" means:

- the same column names and types, row count, and values, with numbers compared by value;
- the same row order where the statement has `ORDER BY`, with rows that tie on the sort keys in any order;
- after a write, the same row count and the same contents of every table it touched;
- after `CREATE TABLE`, the same columns, types, nullability, and keys in `information_schema`.

In every run, passed + refused + wrong + tied order + blocked + out of scope equals the number of statements, and the harness fails otherwise.

## Out of scope is a closed list

1. PostgreSQL itself answers differently in two runs on two fresh databases (`now()`, `random()`, object ids), or its answer depends on an order that it does not fix (rows that tie).
2. The statement shows PostgreSQL internals that the language does not model: `EXPLAIN` plan text, `pg_catalog`, system columns such as `ctid`, and the size of a table on disk when the statement returns it (`pg_relation_size(...)`, also in `pg_size_pretty`), which follows from the page size. An error or a `NULL` of such a statement, and a comparison such as `pg_relation_size(...) = 0` are still judged (fork issue #1053).
3. The statement administers the PostgreSQL server: tablespaces, replication, and server-side C code.

The entries are in [`e2e/src/test/resources/pgregress/out-of-scope.tsv`](../e2e/src/test/resources/pgregress/out-of-scope.tsv), each with its reason, and each has its own count. Everything else that the language cannot do is refused. A function of `pg_catalog` that is called without the schema name is not in the list. The library of the C code of the suite is not built: a statement that defines such a function, and a later call of it, are out of scope.

## How the rules are applied

### Statements

- A statement is what `psql` sends to the server. A semicolon ends it outside of quotes, comments, parentheses, and the `BEGIN ... END` body of a function.
- A line that starts with a backslash is a `psql` command and is counted apart. The commands that decide which statements are sent are carried out: variables, `\if`, `\gset`, `\gexec`, `\g`, `\bind`, `\connect`, `\copy`, and `\quit`.
- `\;` separates two statements, and the harness sends them one after the other. `\gdesc` and `\parse` execute nothing, so their text is not a statement.
- A statement in a branch of `\if` that is not taken, or after `\quit`, is not sent. It is counted apart. A statement that `\gexec` makes is a statement.

### Two runs of PostgreSQL

- Each file runs twice on PostgreSQL, on two servers and on a new database each time. The second run is the reference that the other side is compared with, statement by statement.
- A statement whose outcome or changed table contents differ between the two runs is out of scope, entry `two-runs`. So is a statement whose text differs, because `psql` put an answer of the server into it, such as an object id.
- The entry `tied-order` is for a statement that numbers rows which tie on a distance: PostgreSQL gave it another order only in a third run.
- The entry `tied-rows` is measured on every query that calls `row_number()` in a window with `ORDER BY`: PostgreSQL runs it once more with `rank()` in its place, which numbers tied rows alike. When the rows differ, rows tie in the order of the window, and the statement is out of scope (fork issue #192).
- A table that PostgreSQL itself cannot read, such as one with a virtual column that overflows, is not compared.
- The server has the `C` collation, the `UTF8` encoding, no automatic vacuum, and otherwise the defaults of the image. `pg_regress` sets another date style and time zone; the harness does not.

### The shared setup

Each file starts on a fresh database on both sides. The files listed in [`setup.tsv`](../e2e/src/test/resources/pgregress/setup.tsv) run first, without being judged: `test_setup`, and the dependencies that the comments of `parallel_schedule` name. The summary shows the errors of PostgreSQL beside the `ERROR` lines of the suite's expected output, so that a missing dependency is visible. The expected output decides no verdict.

### One refusal must not hide the rest

- When the tables of the two sides differ after a statement, the harness copies the table from PostgreSQL into ArcadeDB through the engine's own API, never through the language under test.
- A copy is checked: its `information_schema` and its rows must equal PostgreSQL's. Otherwise the table is blocked, with the reason.
- A copy has the comments of the table and of its columns, and rows that PostgreSQL only added are added to the table that is there. So a second copy loses no comment, and does not change the order of a scan, which a `LIMIT` without `ORDER BY` shows (fork issue #1055).
- These tables are not copied, so they are blocked: a column type that ArcadeDB cannot hold, a foreign key of its own (the copy would differ in its keys), inheritance or partitions, a schema other than `public` (temporary tables excepted), and more than 200,000 rows.
- A relation that the other side cannot hold is blocked like such a table: a view, a materialized view, a foreign table, a sequence, or a TOAST table (fork issue #199).
- A sequence that `CREATE SEQUENCE` made on both sides is held, so a statement that uses it is judged (fork issue #643). One that the language refused, or that a `serial` column owns, stays blocked. A blocked write into a table advances the sequences that its defaults read on PostgreSQL only: the harness sets them on the other side to where PostgreSQL left them, and `currval` and `lastval` with them. A `DROP TABLE` is not blocked for what a write into the table would do.
- A table that has something that decides what a write does is blocked for writes only: a check constraint, a foreign key (its own, in a table of the language, or one that refers to it), an exclusion constraint, a deferrable key, a unique index that is no constraint, a unique key with `NULLS NOT DISTINCT` (fork issue #180), a default, an identity or generated column, a trigger, a rule, row security, a publication that lists it (fork issue #177), or, for a temporary table, `ON COMMIT DELETE ROWS` (fork issue #178). A statement that only reads it is judged. This holds for a copy, which does not carry these things, and for a table that the language made itself (fork issue #182).
- The relations a statement uses are those of the plan that PostgreSQL makes for it, and those its text names after `FROM`, `JOIN`, `INTO`, `UPDATE`, `ONLY`, `TABLE`, or a comma of a `FROM` list, because a plan leaves out a table that it does not have to read, and names the tables of a view instead of the view. A statement without a plan (DDL, utility statements, statements that PostgreSQL refuses before planning) uses the relations whose names are among its words, except a `CREATE TABLE`, which uses those it names after `FROM`, `JOIN`, `REFERENCES`, `LIKE`, `PARTITION OF`, and in `INHERITS`. The relations an `INSERT`, `UPDATE`, `DELETE`, `MERGE`, `TRUNCATE`, or `COPY ... FROM` writes are also read from its words, because a rule can rewrite a write so that the plan no longer names its target.
- A name without a schema means what the search path of PostgreSQL's session finds (fork issue #199).
- A statement that makes a table outside of `public` (temporary tables excepted) without naming the schema, because the search path says so, is blocked: the other side refuses the setting and would make the table in `public` (fork issue #181).
- A statement that calls or names a function, procedure, aggregate, type, or domain that a statement the language refused would have made is blocked (fork issue #260, rule of 2026-12-03): both sides must have it to be judged. The statement that makes it is judged as a refusal. This holds in part for the files of the shared setup (fork issue #617): once the tables are copied, the harness gives the language each definition that the server took in a setup file, in order, and what the language takes is there, as in the file. For one that it refuses, a statement that calls it is blocked only when it would be answered wrong (PostgreSQL raises an error, the language answers that the function or type does not exist, `42883` or `42704`), so that a call that PostgreSQL answers stays a refusal.
- Three more things that a statement can need and that the other side was never given (fork issue #1055). A statement that names a relation as a string of type `regclass` (`'t'::regclass`, `regclass 't'`) and is answered wrong is blocked when the other side cannot hold the relation that PostgreSQL finds for the name. A refused `CREATE TYPE ... AS RANGE` would also have made the multirange type, so that name counts as one of its definitions. A call of `current_schemas` is blocked when the two answers are the same without the schemas whose `CREATE SCHEMA` was refused.
- A statement that runs while a setting that changes answers differs between the sides is blocked (fork issue #261, rule of 2026-12-03): the server took a `SET` of `datestyle`, `extra_float_digits`, `standard_conforming_strings` or the like, or a read only transaction, and the language refused it. A `RESET` of the setting, `RESET ALL`, or `DISCARD ALL` ends it, the end of the transaction ends a read only transaction, and a `SET` of the same setting again is judged as the refusal it is.
- `SET TimeZone` and `SET TIME ZONE` are not blocked (fork issue #614): the language refuses them as a statement, as it refuses every `SET`, and is judged as a refusal, but the harness gives the language the time zone of the server's session before each following statement, as the Postgres wire does with `SessionTimeZone.set`. The harness reads the zone with `SHOW TimeZone` after a `SET`, `RESET`, `DISCARD`, the end of a transaction, or a statement that names the setting, so `RESET`, `SET LOCAL`, and a rolled back `SET` follow PostgreSQL. A zone that the language does not read gives the statement its `0A000` or `22023`, as on the wire.
- `SET SESSION CHARACTERISTICS AS TRANSACTION ... READ ONLY` is the setting `default_transaction_read_only` for this rule (fork issue #618), like `SET TRANSACTION READ ONLY` for the transaction. A `SET SESSION CHARACTERISTICS ... READ WRITE`, a `RESET default_transaction_read_only`, `RESET ALL`, or `DISCARD ALL` ends it. A write that PostgreSQL then refuses with `25006` is blocked, not wrong.
- A statement that PostgreSQL refuses with `cannot alter table ... because ... uses its row type` is blocked when it would be answered wrong and the message names a table or a function that a `CREATE TABLE` or `CREATE FUNCTION` statement would have made and the language did not carry out (fork issue #704): a table's row type as a column type, in a `CHECK`, a default, a partition key, or a function. The reason names that statement. When the same name is later made on both sides, the rule ends for it.
- A statement that writes a table which has a rule that a refused `CREATE RULE` would have made is blocked (fork issue #619): `INSERT`, `UPDATE`, `DELETE`, `MERGE`, `TRUNCATE`, and `COPY` of the table, and a `WITH` statement with such a part, which the plan does not show as a write. PostgreSQL answers such a statement with what the rule says, such as `0A000` for a conditional `DO INSTEAD` rule in a `WITH`, which the language cannot. Only rules `ON INSERT`, `ON UPDATE`, and `ON DELETE` count; a `DROP` of the rule or the table ends it. The statement that makes the rule is judged as a refusal.
- A statement that PostgreSQL ran and the language did not carry out (blocked, out of scope, or refused) leaves something differing between the sides (fork issue #637). The harness notes what: the relations that are no tables and that the statement made, dropped, or changed (a view, a sequence, an index), and the tables that a refused `CREATE` or `ALTER` named. A later statement that is answered wrong, because it names what was noted (as a word, or as a string, which may be a `LIKE` pattern), is blocked and names the earlier statement as the cause. For a table that a refused statement named, only a DDL statement or a query of `information_schema` counts, so that a read or a write of its rows stays judged. Only an answer that would be wrong becomes blocked: a pass, a refusal, and a crash stay as they are. The earlier statement that makes the difference is judged as what it is: a refusal, or blocked.
- The copy of a table lacks what the engine API cannot give it, and a statement of PostgreSQL's can leave what the language has not (fork issue #630). The rule above applies to these too, with the same limit that only an answer that would be wrong becomes blocked: (1) a sequence that a blocked write advanced on PostgreSQL only (the harness reads the last value of every sequence after each statement), a constraint that a refused `CREATE TABLE` or `ALTER TABLE` named, an event trigger that the language did not create (for a DDL statement), and a cursor that a statement the language did not carry out opened in the block (for an answer of `55006`, an object in use), are noted like the relations above; (2) a statement on a copied table that has a column of type `timestamp`, `timestamptz`, `time`, `timetz`, or `interval` with a precision, and that writes the type with that precision (`timestamp(2)`), is blocked, because PostgreSQL rounds the value and the copy does not (a write that does not name the precision is judged, and its table differs when the copy keeps what PostgreSQL rounds); (3) a DDL statement or a query of `information_schema` on a copied table that has a default, an identity or generated column, or a constraint is blocked, because PostgreSQL answers by what the copy lacks. A read or a write of the rows of such a table is judged as before, and writes stay blocked by the rule for what decides a write. When a statement is blocked this way after the language ran it, the tables it touched are made again as PostgreSQL has them, so that what the language did does not stay.
- A `COMMIT` or `END` of a transaction block that holds a blocked write is blocked: what that write changes can be checked at the end of the transaction (fork issue #179). A blocked write is a blocked statement that writes or changes a table. It counts until the block ends, also after `ROLLBACK TO SAVEPOINT`. `AND CHAIN` ends the block too.
- A blocked write to a table with a deferrable unique or primary key can also affect `SET CONSTRAINTS`, whether the table is copied without the key or not copied at all. The written tables are those that the statement names and those that it changed. When PostgreSQL reports a duplicate key (`23505`) on the same schema and table, the check is blocked. Other checks, including foreign key violations, are still judged (fork issue #1051).
- A query that names `information_schema` is blocked when it is about an object that differs between the sides (fork issues #183 and #184): a string of the query is the name of such an object, or a column of PostgreSQL's answer that holds object names (`table_name`, `table_schema`, `view_name`, `view_schema`, `schema_name`, `sequence_name`, `sequence_schema`, `foreign_table_name`, `foreign_table_schema`) names one. Such objects are a blocked table, a copy that lacks something, a temporary table, a relation that the other side cannot hold, and a schema other than `public`.
- The transaction block of ArcadeDB follows the one of PostgreSQL, so that a refused statement inside a block does not turn every later statement of the block into an error.
- The summary counts the judged statements that used a copied table.

### Comparing

- Both SQLSTATEs equal is passed. If ArcadeDB then holds other table contents, the reason says so.
- A crash is an exception without a SQLSTATE of the language, or `XX000`. A statement has 30 seconds on ArcadeDB. When PostgreSQL itself answers `XX000` and ArcadeDB ends in `XX000` with the same message, the answer is the same and the statement passes (fork issue #638); any other `XX000` is a crash.
- With `ORDER BY`, a sort key that is no column of the answer is read from PostgreSQL by adding it to the select list. Where that is not possible (set operations, `DISTINCT`), the order must be the same.
- The verdict tied order (fork issue #635, rule of 2026-12-23) is measured, not assumed. PostgreSQL's sort does not keep the order of the input for rows that tie, and a window function (`first_value`, `lag`, a `GROUPS` frame) or `DISTINCT ON` reads that order. When a query that changes no table would be wrong for its rows, the harness asks PostgreSQL the same query once more with its tied rows in the order of the input: the one item of `FROM` that the first window reads is sorted by the `PARTITION BY` and `ORDER BY` of that window and then by its own row number, and a `DISTINCT ON` keeps the first row of each group in the order of the input. Only when ArcadeDB gave exactly that answer is the verdict tied order. Any other answer stays wrong, and so does a statement that cannot be written this way: a join, a `GROUP BY` beside the window, a window inside another expression, a sort only in a later entry of the `WINDOW` clause, a `DISTINCT ON` with an `ORDER BY` of its own, a sort key that is a number or is named like a frame (`rows`, `range`, `groups`), columns with the same name, `nextval`, or bound parameters.
- Rows are compared as written. A `LIMIT` that cuts through rows which tie, or that has no `ORDER BY`, is not given any freedom: other rows than PostgreSQL's are wrong.
- Floating point values are equal within a relative difference of 1e-9.

## The two tiers of CI

The checks of a pull request are the fast tier: 10 to 15 minutes of run time, sharded where needed, and they block the merge. A workflow that runs longer, up to about an hour, is the slow tier and is not on the check list of every pull request: it runs on every push to `feat/postgresql-prototype`, on a pull request only through its paths or the label `run-slow`, and by hand. A failed run of the slow tier that is not a pull request opens one issue "slow CI: <workflow> failed" (`.github/actions/pg-slow-ci-report`) and comments on it while it is open. This workflow is the first one of the slow tier. A schedule every 4 to 6 hours is not possible for a file that lives only on the prototype branch, because GitHub runs a schedule from the default branch (fork issue #473).

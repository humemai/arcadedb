# How `postgresql` differs from PostgreSQL

The `postgresql` language (a prototype in the fork `humemai/arcadedb`) aims to give PostgreSQL 18's answer or to refuse with an error. It is for tables: rows, keys, and joins. Questions about connections, such as paths of any length or graph patterns, belong in openCypher. It cannot match PostgreSQL in everything, because ArcadeDB stores records rather than tables, so the aim is that most PostgreSQL use works as it does there, and that every known difference is listed here. The page has four groups: what comes from the ArcadeDB engine, what is a choice and open to change, what is not built yet, and the answers that are still wrong. **Which of the choices would you change?**

How many statements of PostgreSQL's own regression files pass, are refused, or are answered wrong, and which ones, is on the [regression page](postgresql-regression.md).

## Example: a join through an edge type

The tested [examples page](postgresql-examples.md) runs the same query text on both systems, over these PostgreSQL tables:

```sql
CREATE TABLE person (rid bigint GENERATED ALWAYS AS IDENTITY UNIQUE, id bigint PRIMARY KEY, name text, age int, city text, created bigint);
CREATE TABLE knows (rid bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, source_id bigint NOT NULL REFERENCES person (rid) ON DELETE CASCADE, target_id bigint NOT NULL REFERENCES person (rid) ON DELETE CASCADE, since int);
```

```sql
SELECT q.id AS qid, q.name AS name, k.since AS since FROM person p JOIN knows k ON k.source_id = p.rid JOIN person q ON k.target_id = q.rid WHERE p.id = 1 ORDER BY since;
```

Here the two ends of the edge hold record ids, so the join is on `rid`, the record id of every table. A PostgreSQL schema would usually point `knows.source_id` at `person (id)` and join on `p.id`, which an end that refers to a key allows, as the next section shows.

## Ends that refer to a key

An end of a link table can refer to a column that is alone a unique key of the table at that end, so the link table is declared and joined as in PostgreSQL:

```sql
CREATE TABLE person (id bigint PRIMARY KEY, name text);
CREATE TABLE knows (source_id bigint NOT NULL REFERENCES person (id), target_id bigint NOT NULL REFERENCES person, since int);
INSERT INTO person VALUES (1, 'Ada'), (2, 'Bo');
INSERT INTO knows VALUES (1, 2, 2022);
SELECT q.name FROM person p JOIN knows k ON k.source_id = p.id JOIN person q ON q.id = k.target_id WHERE p.id = 1;
```

`source_id` and `target_id` are the `id` of the two rows, with its type. The key is a primary key, a unique constraint, or the index of `CREATE UNIQUE INDEX`; `REFERENCES person` is the primary key. Each end is chosen on its own, so one can refer to a key and the other to `rid`. The engine still stores a link between the two records, and from a start that a key binds the two joins walk it, as the joins on record ids do.

An edge type made in ArcadeDB `sql` declares the same in its custom metadata:

```sql
CREATE EDGE TYPE knows CUSTOM source_table = 'person', source_column = 'id', target_table = 'person', target_column = 'id';
```

| custom entry, for `source_` and for `target_` | values | when it is absent |
| --- | --- | --- |
| `source_column`, `target_column` | a column that is alone a unique key | the end holds record ids |
| `source_on_delete`, `target_on_delete` | `CASCADE`, `NO ACTION`, `RESTRICT` | `CASCADE`, which is what the engine does |
| `source_on_update`, `target_on_update` | `NO ACTION`, `CASCADE` | `NO ACTION` |

`CREATE TABLE` writes the same entries, with PostgreSQL's default of `NO ACTION` for both rules.

| area | PostgreSQL | `postgresql` |
| --- | --- | --- |
| Who holds `ON DELETE` and `ON UPDATE` | every writer | the writes of this language only. `sql` and openCypher do not read the declaration: they delete a linked record together with its links, and a key that they change shows its new value on every link, as `ON UPDATE CASCADE` would |
| `ON DELETE RESTRICT` | cannot wait for the end of the statement | checked as `NO ACTION`, after what the statement cascades, with PostgreSQL's `23001` |
| `CREATE TABLE` | | makes a table with a nullable end an ordinary table with two foreign keys, not a link table, and says so in a `NOTICE` (fork issue [#1100](https://github.com/humemai/arcadedb/issues/1100); a nullable end that refers to a record id is `0A000`). It refuses with `0A000` a `DEFAULT` on an end, a reference over several columns, `SET NULL`, `SET DEFAULT`, and `ON UPDATE RESTRICT` |
| The type of an end | any type that compares with the key's | the type of the key (`text` and `varchar` count as one). Another type that PostgreSQL accepts, such as `int` for a `bigint` key, is `0A000`, and the hint writes the column |
| A delete or a change of a key that races the insert of a link to the same row | one of the two waits | one of the two commits fails as a conflict (`40001`). Run again, which the server does for a write in autocommit ([write conflicts](#write-conflicts)), it answers from what the other committed: `23503` for the delete, the key change, and the insert alike. Under `ON UPDATE CASCADE` both commit when the link is committed first, and the link follows the key; a key change committed first refuses the insert (`PostgreSQLLinkKeyRaceTest`, `LinkKeyRaceTest`). One case is still open: for a lightweight link type (declared in `sql`), a key change in a block that has already written something can miss a link committed while the statement reads the row, and both commit (from reading the code, not tested) |
| On a replica of a high availability cluster | | a transaction block, or a run of several statements, that inserts a link by its keys, or changes a key that links refer to, is refused at `COMMIT` or at the `Sync`: run it on the leader (from reading the code, not tested) |
| A one-way (`UNIDIRECTIONAL`) edge type | | the records at its target end do not know their links, so a delete or a key change of such a record reads every link of the type, once for each statement |
| A link to a record without the key, or of another table | cannot exist | `sql` and openCypher can write one. A statement that reads that end fails with `23503` and names the link; it is never shown as `NULL` or with another table's value. The hint gives the statement of `sql` or openCypher that repairs it |
| A declared column that is no unique key anymore | the unique index cannot be dropped | every statement on the link table fails with `55000`, whose hint says how to repair it. Record ids are not shown in place of the key |
| Reading a key end | reads the column | reads the record at that end, so it needs read permission on the referenced table (from reading the code, not tested) |
| Cost of reading an end | the column is in the row | the record at that end is read, where a record id comes from the link alone. A walk from a bound start reads each far record once; a scan or a hash join over all links reads one record for each link and end that it reads |
| Join through a supertype of the declared table | | answers on the value, as written, without the walk |

## From the engine

Changing these means changing the ArcadeDB engine.

| area | PostgreSQL | `postgresql` |
| --- | --- | --- |
| Record ids | none | every record has one, given by the engine and read as the column `rid`; a statement cannot set it (`428C9`). It says nothing about the order in which records were made, so `max()` and `min()` of a column of record ids are those of a `text` column, in the code point order of every text of this language (the `C` collation): `#9:2` is larger than `#9:14`. For the newest row, order by a column that grows with each row. (fork issue [#577](https://github.com/humemai/arcadedb/issues/577)). A text that a statement writes or binds and compares with such a column has to be a record id, such as `#12:3` (`22P02`) |
| Deleting a vertex | follows the `ON DELETE` rule of each foreign key | the engine always deletes its edges, so a foreign key on record ids is listed as `ON DELETE CASCADE` and no other rule can be chosen for it. An end that [refers to a key](#ends-that-refer-to-a-key) can say `NO ACTION` or `RESTRICT`, which the writes of this language check |
| Two writers on one row | by default the second waits, then writes | neither waits; the commit that comes last fails with `40001` and has to be retried. Over the PostgreSQL protocol a single autocommit write is retried by the server, see [write conflicts](#write-conflicts) |
| `SERIALIZABLE` | supported | not available. Over the wire, `BEGIN ISOLATION LEVEL SERIALIZABLE` is `0A000` and leaves a failed block, so every statement is `25P02` until `ROLLBACK` and none is committed on its own; write `BEGIN ISOLATION LEVEL REPEATABLE READ`. Through HTTP and the engine API it is `0A000` too, and a refused `BEGIN` opens no block (fork issue [#236](https://github.com/humemai/arcadedb/issues/236)). `SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL SERIALIZABLE` and `SET default_transaction_isolation = 'serializable'` are `0A000` too, and a connection that asks for `serializable` at its start is refused; the other levels are taken. Set the program to `REPEATABLE READ`: `TRANSACTION_REPEATABLE_READ` in JDBC (in BenchBase `<isolation>TRANSACTION_REPEATABLE_READ</isolation>`, whose sample files say `SERIALIZABLE`), `--trx_level=RR` in sysbench-tpcc, `--isolation 4` in go-tpc (fork issue [#873](https://github.com/humemai/arcadedb/issues/873)) |
| `SET TRANSACTION ISOLATION LEVEL` with no block open | a warning, and nothing changes | `0A000` when the level is another one than that of the session. In a block, before its first query, it sets the level of the block as in PostgreSQL; a query of the system catalogs alone does not count as one here. The level of the session is that of its blocks and of the statements of the `postgresql` language: a single statement of `sql` or another language outside a block runs at the level of the database (fork issue [#873](https://github.com/humemai/arcadedb/issues/873)) |
| `BEGIN` over HTTP and the engine API | one session per connection | Through `database.command()` with no transaction open, `BEGIN ISOLATION LEVEL ...` opens one at that level. When one is open (`database.begin()`, or an HTTP session, which keeps the level of `/api/v1/begin` also after `COMMIT`), a level other than its own is `25001`: give it as `isolationLevel` there. An HTTP request without a session and an asynchronous command have no transaction of their own to open, so `BEGIN` there is `0A000`: open a session with `/api/v1/begin` (fork issue [#934](https://github.com/humemai/arcadedb/issues/934)) |
| `READ ONLY` | a transaction mode, a session default, and a setting | `BEGIN READ ONLY` and `START TRANSACTION READ ONLY` work over the wire, HTTP, and the engine API. Writes in `postgresql` return `25006`, including calls to `nextval` or `setval` in a `SELECT`. You can still read `currval` and `lastval`. Outside the wire the restriction does not cover `sql` or openCypher statements in the same transaction. The other spellings (`SET TRANSACTION READ ONLY`, `SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY`, `default_transaction_read_only`) are `0A000` |
| An unknown column (`42703`) | the hint names a close column, except for the column that an `INSERT` or an `UPDATE` writes to | the hint names a close column there too, and lists the columns the statement can name. Only declared properties are columns (choice 7), so a property that records carry but the type does not declare is unknown (fork issue [#220](https://github.com/humemai/arcadedb/issues/220)) |
| Savepoints | supported | `SAVEPOINT`, `RELEASE`, and `ROLLBACK TO SAVEPOINT` take back records, index entries, deferred checks, and, over the wire, settings, portals, cursors, and locks, in every language of the wire. `ROLLBACK TO` also takes back the schema changes that statements of this language made since the savepoint, as a `ROLLBACK` of the block takes them back, with the same differences as under [`CREATE TABLE`](#create-table) (other sessions see a change at once). Differences: `ROLLBACK TO` is `0A000`, and the block stays failed until `ROLLBACK`, after an `ALTER TABLE` or a `CREATE INDEX` on a table that holds rows written before the savepoint and not yet committed, and after a schema change made in ArcadeDB `sql` or openCypher (one made through the Java API is not noticed); the locks taken after a savepoint are released by `ROLLBACK TO`, not already by the statement that fails; and a savepoint over HTTP needs a session (fork issue [#968](https://github.com/humemai/arcadedb/issues/968)) |
| A `COMMIT` or `ROLLBACK` sent behind a failing statement, with no `Sync` between them | skipped with every other message up to the `Sync`, so the block stays failed and the next statement is `25P02` | with a `Parse` message of its own it is not skipped: it runs and ends the block, always as a rollback, and the messages behind it run again, before the `Sync` too. This is the behaviour of ArcadeDB in every language, and it stays. `ROLLBACK TO SAVEPOINT` is skipped as in PostgreSQL (fork issue [#970](https://github.com/humemai/arcadedb/issues/970)) |
| Ends of an edge type | a foreign key is declared | the schema does not record which types an edge type connects, so the foreign key of an end is the declared one (choice 11). For an edge type of `sql` or openCypher that declares none, the catalog also lists a key for an end at which every edge is at one vertex type (fork issue [#1098](https://github.com/humemai/arcadedb/issues/1098)). It is read from the records of the type, once, and again by `ANALYZE`. No write is checked against it, in any language, and the catalog lists it as not enforced (`enforced` `NO`, `conenforced` false, `NOT ENFORCED`). A key that only the edges of subtypes support is not listed to a user who may read none of them. Lightweight edges give none |
| `date[]` and `timestamp[]` | any array | the columns of a `LIST OF DATE` and of a `LIST OF DATETIME` (any precision), declared in ArcadeDB `sql` or by `CREATE TABLE`, where `timestamp[]` is a `LIST OF DATETIME_MICROS`. A null element is refused (`0A000`), as in every typed list. A list of links is `text[]` and is not written |
| A foreign key on a `LINK` column | enforced: the referenced row cannot be deleted, or the declared `ON DELETE` rule runs | listed as not enforced (`enforced` `NO`, `NOT ENFORCED`), because the delete of the referenced row succeeds, and a later insert can take the freed record id, so the link then points at another record, in `sql` and openCypher too (seen on `dc591c4d1c`). Unlike a `NOT ENFORCED` key in PostgreSQL, an `INSERT` or `UPDATE` through this language still refuses a link to a missing record (`23503`) |

## Write conflicts

Over the PostgreSQL protocol, an `UPDATE` or `DELETE` of one table waits for the transaction that locked or changed the row, as in PostgreSQL (see [Row locks](#row-locks)). Every other write waits for nobody: of two transactions that change the same data, the one that commits last fails. The server runs a statement again when it is a transaction of its own, so a single `INSERT`, `UPDATE`, or `DELETE` in autocommit needs no retry loop (fork issue [#239](https://github.com/humemai/arcadedb/issues/239)). Nothing of a run that failed is sent to the client, so a row of `RETURNING` arrives once.

| what the client sends | on a write conflict |
| --- | --- |
| one `INSERT`, `UPDATE`, or `DELETE` in autocommit: the only statement of a simple query, or the only `Execute` before its `Sync` | run again in a new transaction, at most 50 more times (`arcadedb.postgresql.autocommitRetries`, `0` turns it off), after a random wait that grows from 2 ms to 100 ms (`arcadedb.txRetryDelayBase`, `arcadedb.txRetryDelay`). `40001` when every run fails, `57014` when `statement_timeout` passes first |
| statements in a transaction block | `40001`: send `ROLLBACK` if the block is still open, then run the whole transaction again |
| a simple query with several statements, several `Execute` messages before one `Sync` (a JDBC batch, a pipeline), or an `Execute` followed by `Flush` | `40001`, and none of them is applied: send them again. To have one retried, send it on its own |
| any write on a database that has a trigger (made in ArcadeDB `sql`) | `40001`: run the statement again. A trigger can do work that a rollback does not take back |
| one write in autocommit on a follower of a replicated database: the only statement of a simple query, or the only `Execute` before its `Sync` | the leader runs it, with each bound value as the follower received it, and the follower does not run it again. A bound value of a type that the language does not have (`timetz`) is `0A000`, as on the leader (`PostgresFollowerForwardingIT`, `ForwardedParametersTest`, fork issue [#341](https://github.com/humemai/arcadedb/issues/341)) |
| a transaction block, or a run of several statements (a simple query with several statements, a JDBC batch, a pipeline) on a follower | the follower runs the writes in one transaction, which commits at `COMMIT` or at the `Sync`: `40001`, and none of them is applied (`PostgresFollowerForwardingIT`, fork issue [#338](https://github.com/humemai/arcadedb/issues/338)). A commit that has a [foreign key](#foreign-keys) or a link key to check is refused there, and none of them is applied: send each write on its own, or connect to the leader. The `sql` writes of a batch or a pipeline do the same (fork issue [#343](https://github.com/humemai/arcadedb/issues/343)). A `sql` schema change ahead of them runs on the leader and stays when a later statement fails, as on the leader. One that follows them is `0A000` on a follower, and none of them is applied |

What stays different from PostgreSQL:

- A statement that waits in PostgreSQL and takes no row lock here (see [Row locks](#row-locks)) can still fail with `40001`, when many sessions write the same rows and every run meets a conflict.
- Each run is a new transaction, so `now()` and the clock defaults give the time of the run that commits, not the time the statement arrived.
- Each run takes new values from the counter of a `serial` or identity column, so the gaps are larger. PostgreSQL has gaps too.
- A record listener of a plugin, or of an application that embeds the server, runs once for each run.
- `INSERT ... ON CONFLICT` is also run again when another transaction inserted its key in the meantime, and then does what its clause says, as PostgreSQL does after it waited. In a transaction block, or in a message of several statements, it fails with `23505` or `40001` instead. Every other duplicate key is `23505` at once, as in PostgreSQL.
- Through the engine API (`db.command`) a statement runs once.

### Row locks

Over the PostgreSQL protocol, a `SELECT` with `FOR UPDATE`, `FOR NO KEY UPDATE`, `FOR SHARE`, or `FOR KEY SHARE` locks each row that it returns until the transaction ends, of every table of its join or of those that `OF` names. An `UPDATE`, a `DELETE`, a `MERGE`, and an `INSERT ... ON CONFLICT DO UPDATE` lock each row that they change (fork issue [#854](https://github.com/humemai/arcadedb/issues/854)). Another session that locks or changes such a row waits, and then goes on with the committed row, or without it when the row is gone or does not match any more. A plain `SELECT` waits for nobody. The four modes conflict as in PostgreSQL. `NOWAIT` fails with `55P03` at a held row, and `SKIP LOCKED` leaves it out, so that many workers can each take the next free row of a queue (`ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED`). The queue can also be one statement: `UPDATE job SET ... WHERE id = (SELECT id FROM job ... FOR UPDATE SKIP LOCKED)`, the same with `IN (SELECT ...)`, with `= ANY (ARRAY(SELECT ...))`, and with `DELETE`, and a query of a `WITH` that locks its rows, as in `WITH next AS (SELECT id FROM job ... FOR UPDATE SKIP LOCKED) UPDATE job SET ... FROM next WHERE job.id = next.id`. Such a query runs once for the statement, before anything else is read, and keeps its rows when the write waits for a row and looks for its rows again. A query of a `WITH` that nothing reads does not run, and locks nothing. A locking clause needs the permission to update the table. A program that reads a row, computes, and writes the result back therefore loses no update at `READ COMMITTED`. The locks are in the table of the [advisory locks](#advisory-locks): the same queue, `lock_timeout` (`55P03`), `statement_timeout` (`57014`), and deadlock check (`40P01`). The scenarios are compared with PostgreSQL 18 (`PostgreSQLRowLockAgainstPostgresTest`).

| | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| `FOR READ ONLY` | does nothing | `0A000` |
| A locking clause of a table that an outer join may leave out | `0A000`, unless `WHERE` makes the join an inner one | `0A000` |
| A locking clause of a view, of a subquery in `FROM`, or of a cursor, and on the query behind a `WITH` | supported | `0A000` |
| A locking clause in a subquery | supported | Only in a term `x = (SELECT ...)`, `x IN (SELECT ...)`, or `x = ANY (ARRAY(SELECT ...))` that every row of an `UPDATE` or `DELETE` of one table has to pass, in a statement without a `WITH`, and in a query of the `WITH` of the statement without `RECURSIVE`. The subquery reads no column of the query around it. `0A000` elsewhere |
| How often a subquery with a locking clause runs | the plan decides: `x IN (SELECT ... LIMIT n FOR UPDATE)` can run again for each row of a join, and then takes more than `n` rows. When no other row of the table is left to compare, it may not run | once, also when the write has no row to compare. Not at all with a constant false in the `WHERE` |
| `WITH n AS (SELECT ... FOR UPDATE) SELECT * FROM n LIMIT 2` | locks the rows that are read, here two | locks every row of `n`: put the `LIMIT` inside |
| A second `INSERT` of a key that another transaction has inserted and not committed, and an `INSERT` that refers to a locked row by a foreign key | waits | waits for nobody, and is checked at the commit |
| Writes that take no row lock: `sql`, openCypher, the engine API, and other servers | (no such writes) | they do not wait. A transaction that locked a row that such a write changed fails at its `COMMIT` with `40001`; after `FOR KEY SHARE` only when the row was deleted |
| An `UPDATE` that sets a key column to the value it has | locks as `FOR NO KEY UPDATE` | locks as `FOR UPDATE`, so it waits for a `FOR KEY SHARE` too |
| A row that changed while the statement waited for it | only that row is read again | the whole query runs again, so it can also return other rows that were committed in the meantime, and a volatile function is evaluated again. A write inside a `WITH` is `40001` instead |
| A session that waited after it wrote to other rows of the same table | goes on | goes on, but `40001` when what it wrote cannot be combined with the committed page: what a transaction wrote is over 16 MB (`arcadedb.txPageSlotMergeMaxBytes`), or a row that it made longer has no room left on its page, or another transaction changed the same row without a row lock |
| Two transactions that change different rows of one page | both commit | both commit, also when the rows grow and the page has room for only one of them (fork issue [#944](https://github.com/humemai/arcadedb/issues/944)). Two cases are `40001`. One is `Concurrent modification on page`: a row that is so long that it is in parts on several pages already is changed again, and another transaction changed a row on one of those pages. The other is `40001` (`Slot rebase not possible`): the page is full, and the row was too short to leave the start of a longer row in its place, or another transaction took the room for the rest of the row |
| The rows that `OFFSET` skips | locked too | locked only with `SKIP LOCKED` |
| More than 100,000 locked rows in one transaction | allowed | A `SELECT` with a locking clause is `53200`. An `UPDATE` or `DELETE` goes on without locks for the rows past the limit: `40001` when another transaction changed one of them |
| A follower of a cluster | (a standby is read only) | A locking clause is `0A000`, and the hint names the leader. The writes of a follower wait for nobody. A transaction that locked rows on a server that is not the leader any more fails at its `COMMIT` with `40001` |
| Through the engine API (`db.query`) | (no such API) | `0A000`: a lock needs a connection that ends |
| `pg_locks` | lists the row locks | not listed |

### Advisory locks

To make two sessions wait for each other where no row stands for what they share, take an advisory lock: `SELECT pg_advisory_xact_lock(key)` at the start of the transaction. Over the PostgreSQL protocol the server keeps a lock table as PostgreSQL 18 does (`PostgreSQLAdvisoryLockTest`, fork issue [#382](https://github.com/humemai/arcadedb/issues/382)): `pg_advisory_lock`, `pg_try_advisory_lock`, `pg_advisory_unlock`, their `_shared` forms, the `_xact_` forms of the first two, and `pg_advisory_unlock_all`, with a `bigint` key or two `integer` keys. Session locks end with the connection, transaction locks with the transaction, and when a block fails, at the error and not at the `ROLLBACK` after it (fork issue [#871](https://github.com/humemai/arcadedb/issues/871)). A statement that waits for a lock holds no slot of `arcadedb.queryMaxConcurrent`. A wait that closes a cycle fails with `40P01` after one second, a wait longer than `lock_timeout` with `55P03`, one that outlasts `statement_timeout` or is cancelled with `57014`. The lock functions without a value answer a `void` column, and `pg_advisory_unlock` of a lock the session does not hold answers `false` with PostgreSQL's warning (`01000`, `you don't own a lock of type ExclusiveLock`). A write that the server runs again after a write conflict (see above) takes each lock once, as its one run on PostgreSQL does (fork issue [#422](https://github.com/humemai/arcadedb/issues/422)).

| | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| Where the locks are | one table for the database | one table for each database of each server: in a cluster, sessions on different servers do not see each other's locks |
| Through the engine API (`db.command`) | (no such API) | `0A000`: a lock needs a connection that ends |
| `deadlock_timeout` | a setting, one second by default | one second, whatever the setting says |
| A write run again after a write conflict, whose run before released a lock | runs once | the lock stays released, also when the run again does not release it: another session may hold it by then |
| `pg_locks` | lists the advisory locks | not listed |

## Databases

`CREATE DATABASE` and `DROP DATABASE` run over the PostgreSQL protocol (fork issue [#1010](https://github.com/humemai/arcadedb/issues/1010), `PostgreSQLDatabaseStatementsTest`, compared with PostgreSQL 18). Over HTTP and through the engine API the language refuses them with `0A000`: use the server commands there.

A server has no database named `postgres` of its own. The test runners of Rails and Django connect to it to create and drop their test database, so create it once, as `root`: connect to any database and run `CREATE DATABASE postgres`, or start a new server with `-Darcadedb.server.defaultDatabases=postgres[]`.

| | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| Who may run them | `CREATE DATABASE`: a role with `CREATEDB`; `DROP DATABASE`: the owner or a superuser | `root` only, as for `create database` over HTTP. Every other user gets `42501`, also for a name that does not exist, with `IF EXISTS` too, so the answer does not tell which databases exist |
| What a new database holds | a copy of `template1` | nothing. `TEMPLATE` takes `template0` or `template1`. Another database as the template is `0A000`, so `manage.py test --parallel` of Django does not work. `rails test` with parallel workers does |
| Options of `CREATE DATABASE` | all of them | `ENCODING` `UTF8` (another encoding is `22023`), `OWNER` the current user, `CONNECTION LIMIT -1`, or `DEFAULT` for any of them. Every other value or option is `0A000` |
| Names | any name, cut at 63 bytes | the name is a directory of the server: a name with `/`, `\`, `..`, `*`, or `?`, the name `.`, and a reserved name are `42602`. A name is not cut |
| Other sessions on the database that is dropped | `55006` after five seconds; `WITH (FORCE)` ends them | the same for sessions of the PostgreSQL protocol. Sessions of HTTP, Bolt, gRPC, and the other protocols are not counted, and the database is dropped under them |
| `DROP DATABASE` in a cluster (HA) | | needs `WITH (FORCE)`, else `0A000`, also on a cluster of one server: the sessions on the other servers cannot be checked. `FORCE` ends the sessions on the leader only, and the database is dropped under the others |
| A connection that arrives while the database is dropped | waits, then `3D000` | `57P03`, `database "d" is being dropped` |
| A connection to a database that does not exist | `3D000`, `database "d" does not exist` | the same. Rails reads the name in the message to know that it has to create the database |
| On a replica | `25006` | `25006`: connect to the leader |

## Timeouts and cancel

`statement_timeout` and a cancel (`Ctrl-C` in `psql`, `Statement.cancel()` in JDBC, `pg_cancel_backend`) stop a statement at the places where PostgreSQL 18 is stopped, with its errors: `57014`, `canceling statement due to statement timeout` or `canceling statement due to user request` (`PostgreSQLStatementTimeoutTest`, `StatementTimeoutTest`, fork issue [#875](https://github.com/humemai/arcadedb/issues/875)). This holds for queries, writes, `CREATE TABLE AS`, `CREATE INDEX`, `ALTER TABLE`, `TRUNCATE`, `DROP TABLE`, and a wait for an advisory lock. What the statement did is taken back, and a transaction block is aborted until its `ROLLBACK`.

The setting works as in PostgreSQL with `SET`, `SET LOCAL`, `RESET`, `set_config`, and the startup option `-c statement_timeout=5s`. Each statement of a message and each `Execute` has a time of its own.

| | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| Over HTTP, and through the engine API (`db.command`) | (no such API) | there is no `SET`: the setting `arcadedb.command.timeout` of the database gives the time, and the message names it. Over the PostgreSQL protocol it counts too, when it is the shorter one |
| Sending the rows to a client that reads slowly | counts | counts, but not in a simple message of several statements, nor for a portal that a `Describe` has run |
| When the statement stops | at once in most places | after some more rows. One call of a function (a regular expression over a very long text) and a commit that has begun run to their end |
| `Describe` of a portal | runs nothing | can run the query, in the time of one statement; the `Execute` after it has its own |
| A value below half a millisecond, as `'400us'` | `0`, which turns the timeout off | `1ms` |
| A unit in capital letters, as `'5 S'` | `22023` | taken |
| A value in hexadecimal or with an exponent, as `'0x10'` or `'1e3'` | taken | `22023` |

## MERGE

A plain `WITH` can precede `MERGE`. The planner rejects `WITH RECURSIVE` before `MERGE` with `42601` even when no query refers to itself ([#1047](https://github.com/humemai/arcadedb/issues/1047)). Unsupported syntax such as `MERGE ... RETURNING` and errors resolving the session search path can fail earlier.

`MERGE` runs as PostgreSQL 18 runs it, with these differences (`PostgreSQLMergeTest`, fork issue [#391](https://github.com/humemai/arcadedb/issues/391)).

| case | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| `RETURNING` and `merge_action()` | rows of what the statement did | `0A000`: read the rows with a `SELECT`, or write `INSERT ... ON CONFLICT ... RETURNING` |
| A link table or a table without a record id column as the target | runs | `0A000` |
| A column of the table in a `NOT MATCHED` clause | `42703`, since the table has no row there | reads `NULL` |
| A value that fails in a clause that does not fire for the row | no error, as only the clause that fires is evaluated | the error, as every condition and value is read for every row with the rows |
| `MERGE` inside `WITH` | runs | `0A000` |
| Locks and concurrent writers | a concurrent change makes the clauses run again on the new row | the later commit fails with `40001`, as for every write of the language |

## `xmax` of an upsert

`INSERT ... ON CONFLICT DO UPDATE ... RETURNING (xmax = 0) AS inserted` tells an inserted row from a changed one. The column `xmax` reads `0` for an inserted row and `1` for a changed row, where PostgreSQL gives the number of the transaction. It is typed `int8`, where PostgreSQL types it `xid`, and `*` leaves it out. Only the `RETURNING` of an `INSERT` reads it: in `UPDATE` and `DELETE` it is `42703`, and no other system column (`xmin`, `ctid`, `tableoid`) is read.

## The `vector` type on the wire

A `vector` column is announced as pgvector's type `vector`, as PostgreSQL with pgvector does (fork issue [#463](https://github.com/humemai/arcadedb/issues/463), `PostgreSQLVectorWireTest`, `PostgreSQLLangchainTest`). A client with no pgvector driver reads the text `[1,2,3]`; pgvector-python and `langchain-postgres` read and write the type after `register_vector`, in text and in binary.

| case | PostgreSQL with pgvector | `postgresql` |
| --- | --- | --- |
| The OID of `vector` | assigned when the extension is made, differs per database | the fixed `1100001`, which `pg_type` lists under the name `vector`; a client looks the type up by name |
| `vector` before `CREATE EXTENSION vector` | no row in `pg_type`, and `to_regtype('vector')` is `NULL` | the type is built in, so `pg_type` lists it from the first statement and `to_regtype('vector')` is `1100001`; psycopg's lookup `SELECT typname, oid, ... FROM pg_type t WHERE t.oid = to_regtype(?)` for `vector` answers one row where PostgreSQL answers none (`L05` of the [agent measure](postgresql-agent-measure.md)). After the extension is made, PostgreSQL answers the same row, so a client that asks for the type does not run into the difference |
| `halfvec`, `sparsevec` | types of the extension | no row in `pg_type` and no type |
| `bit` | a type | a row in `pg_type`, so `register_vector` finds it; no column has the type |
| An array of `vector` | `_vector` | announced as `text[]` |

## Cursors

`DECLARE`, `FETCH`, `MOVE`, and `CLOSE` of a cursor answer as PostgreSQL 18 does, over the simple and the extended protocol, and for the named cursors of psycopg (`PostgreSQLCursorTest`, fork issue [#392](https://github.com/humemai/arcadedb/issues/392)).

| case | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| The rows of a cursor | read as the cursor moves, from the snapshot of the `DECLARE` | all read at `DECLARE` and kept until the cursor ends, in memory up to the memory cap and in one temporary file over it (`StoredCursorTest`, fork issue [#698](https://github.com/humemai/arcadedb/issues/698)), so `DECLARE` takes the time of the whole query, and an error of the query (a division by zero in a later row, a failed cast) shows at `DECLARE` and not at the first `FETCH`. The cursor is then not declared, so a later `FETCH` or `CLOSE` of it is `34000` (cursor does not exist) where PostgreSQL answers the error of the query (such as `22012`) at the `FETCH`. The rows are those of the `DECLARE` too (fork issue [#556](https://github.com/humemai/arcadedb/issues/556)) |
| `DECLARE` outside a transaction block | `25P01` | the same. `WITH HOLD` is the exception, and keeps the rows after the commit until `CLOSE` or `DISCARD ALL` |
| A cursor with no `SCROLL` option | scrolls back only when its plan can, else `55000` `cursor can only scan forward` | always scrolls, as its rows are kept. `NO SCROLL` refuses a backward move with that error and hint, as PostgreSQL does |
| `DECLARE ... BINARY` | rows in the binary format | `0A000`: ask for the binary format in `Bind` instead |
| A cursor in the extended protocol | a portal of its own name | `Describe` of the name answers with the columns of the cursor; `Execute` of the name is not built |

## Writes inside `WITH`

In PostgreSQL every part of a statement with `INSERT`, `UPDATE`, or `DELETE` inside `WITH` reads the rows as they were before the statement. A transaction of the engine reads its own changes, so the language runs the parts in an order in which none reads a change, in one transaction: the plain queries of the `WITH` first, then the main query when it reads no write, then the writes in the order written, and the main query last when it reads a write. A write after `WITH` is the last of those writes. Where no such order exists, the statement is refused before anything runs (fork issue [#381](https://github.com/humemai/arcadedb/issues/381)).

| statement | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| `WITH u AS (UPDATE t SET v = 5 WHERE id = 1 RETURNING id) SELECT t.v FROM t JOIN u ON t.id = u.id`: a part after a write reads the table it changes | the old `v` | `0A000`; read the changed rows through `RETURNING`, or run the read as a statement of its own in the same transaction |
| `WITH a AS (UPDATE t SET v = 7 WHERE id = 1 RETURNING id), b AS (DELETE FROM t WHERE id = 1 RETURNING id) SELECT count(*) FROM a`: two writes change one row | one of the two changes, and the manual says which is not predictable | `21000`, and nothing is changed |
| `WITH a AS (INSERT INTO t VALUES (9, 0) RETURNING id) INSERT INTO u SELECT id FROM t`: the statement after `WITH` reads a table that a write in it changes | the old rows | `0A000`; read the changed rows through `RETURNING` |
| `MERGE` inside `WITH` | runs | `0A000`; `MERGE` runs as a statement of its own, and inside `WITH` write `INSERT ... ON CONFLICT DO UPDATE` |

A later write skips the rows that an earlier write of the same statement inserted, as PostgreSQL does.

## `CREATE TABLE`

A table is a vertex type, so openCypher matches its rows. A table that declares both ends of an edge is an edge type. Every refusal below is `0A000`.

```sql
CREATE TABLE person (id bigint PRIMARY KEY, name text);
CREATE TABLE knows (
  source_id text NOT NULL REFERENCES person (rid) ON DELETE CASCADE,
  target_id text NOT NULL REFERENCES person (rid) ON DELETE CASCADE,
  since int
);
```

| area | PostgreSQL | `postgresql` |
| --- | --- | --- |
| Foreign keys | any columns | checked, see [Foreign keys](#foreign-keys). A table with `REFERENCES` on both `source_id` and `target_id` is a link table: each end is written as above, or [refers to a key](#ends-that-refer-to-a-key); any other form of the two is refused |
| A foreign key of one column | a constraint | also a relationship of openCypher, named after the column, see [Tables as a graph](postgresql-graph-tables.md) (fork issue [#1137](https://github.com/humemai/arcadedb/issues/1137)) |
| A table that an edge table refers to by its record id | declares a column `rid` itself | declares nothing when `CREATE TABLE` made it: its record id answers to `rid`, a `text`. A table that declares its own column `rid` cannot be referred to by record id. A type that ArcadeDB `sql` made can be referred to in the same way |
| The record id | none | readable by name as `rid`. A type that `CREATE TABLE` did not make and that declares no property `id`, in any letter case (one of openCypher or `sql`), also shows it as the column `id` (fork issue [#1097](https://github.com/humemai/arcadedb/issues/1097)): `id` is then in `*`, is the primary key in the catalog, is what foreign keys on record ids refer to, and is left out of an `INSERT` without a column list; `rid` is still read by name there, as a system column is, and the catalog does not list it. A type that declares a property `id` keeps that column, and its record id is `rid`. In a table that `CREATE TABLE` made without a column `id`, `id` is `42703` as in PostgreSQL, with the hint `no column id: read rid, or declare id bigserial PRIMARY KEY` (fork issue [#240](https://github.com/humemai/arcadedb/issues/240)). A property `rid` takes that name. `rid` is left out of `*` and of an `INSERT` without a column list. The catalog lists it only once an end of an edge table or a `LINK` property refers to the record id of the table: an ordinary foreign key, and an end that refers to a key of the table, do not. An unqualified name in one `FROM` reads a column that the catalog lists before a record id that it does not list, so a listed record id and a declared column of the same name are `42702`, as in PostgreSQL (fork issue [#163](https://github.com/humemai/arcadedb/issues/163)) |
| An end of an edge | any row of the referenced table | checked by writes of this language only: `sql` and openCypher do not read the declaration |
| Keys over an end of an edge | any | any `UNIQUE` or `PRIMARY KEY` in `CREATE TABLE`. `(source_id, target_id)` alone makes the edge type unique; a key that holds an end and other columns, such as `UNIQUE (source_id, target_id, relation_type)`, is a unique index of the engine over the endpoints `@out` and `@in` and those properties, so writes of `sql` and openCypher keep it too, and `information_schema` shows it over `source_id` and `target_id` (fork issue [#228](https://github.com/humemai/arcadedb/issues/228), `PgLinkWideKeyParityIT`). `INSERT ... ON CONFLICT` takes these keys as its arbiters, as PostgreSQL does: `source_id` and `target_id` in the target name the ends, and `DO NOTHING` skips the link that holds the key, `DO UPDATE` changes its other columns (fork issue [#429](https://github.com/humemai/arcadedb/issues/429), `PgLinkUpsertParityIT`). A `DO UPDATE` that sets `source_id` or `target_id` is `0A000`; a plain `UPDATE` of them moves the link, see the next row. `ADD CONSTRAINT` and `DROP CONSTRAINT` of such a key are `0A000` |
| `UPDATE` of `source_id` or `target_id` | changes the column of the row; the row keeps its place and its primary key | moves the link: the ends are looked up as an `INSERT` looks them up (`23503` for a row that is not there, `23502` for `NULL` or `DEFAULT`), the old edge is deleted and a new one is made between the ends in the same transaction, with the other columns of the old one and the other values of the `SET` list. **The `rid` of the edge changes** (an edge cannot change its vertices), and `RETURNING rid` gives the new one; a column that the link table declares as its key, `id` for example, stays. An end set to the value it already has keeps the edge and its `rid`. A key over the ends is checked as an `INSERT` checks it (`23505`). `UPDATE ... FROM` on a link table and `DO UPDATE` of an end are `0A000`. Fork issue [#576](https://github.com/humemai/arcadedb/issues/576) |
| Transactions | nobody else sees a new table before the commit, and a rollback takes it back | the engine's schema is not transactional: `CREATE TABLE` runs at once, in a transaction block too, and **other sessions see the table before the commit** and can write to it. When the block rolls back, the table is dropped if it is still empty; a table that another session has written stays. A transaction that ends without the language or the PostgreSQL protocol, a `rollback()` of the Java API for example, leaves the drop to the next statement of the language. A server that stops inside a block leaves the table |
| Names | `person` and `"Person"` are two tables | an unquoted name that finds a table in another case counts as taken (`42P07`) |
| A user who may not change the schema | `42501`, with `IF NOT EXISTS` too | an ArcadeDB user without the permission to change the schema is refused (`42501`) before anything is looked up, so with `IF NOT EXISTS` for a table that is there too, and `CREATE INDEX` the same way (`CreatePermissionTest`, `PostgreSQLSchemaPermissionTest`) |
| A statement that reads a table the user may not read | `42501` `permission denied for table t`, after the names in it were resolved, so a column that is not there is `42703` | `SELECT`, `UPDATE`, `DELETE`, and `INSERT` with `RETURNING` or `ON CONFLICT` are refused with the same answer, written with the name as the statement has it, before any column or row is looked up (`ReadPermissionNamesTest`) |
| An `INSERT` or a schema change on such a table | an `INSERT` needs no `SELECT` privilege, and a schema change needs ownership | both run when they are right. When one is wrong, the answer is `42501` instead of what is wrong: for an `INSERT`, in place of an error of the class `42`; for `ALTER TABLE` and `CREATE INDEX`, in place of every error of the language. An error about a row that the statement writes, such as `23505` or `23502`, is answered as in PostgreSQL, with the names of the constraint and the column |
| Names of such tables in other answers | the system catalogs are readable by every role | `information_schema`, hints, ambiguous names, dependency errors of `DROP` and `ALTER TABLE`, and plans leave them out or write `(a table you may not read)`. An error of the engine about a delete or a key change that a link or a foreign key of such a table stops names that table |
| A taken name | `42P07`, or `42710` for a constraint | the same SQLSTATE, also from `CREATE INDEX`. As for a taken name in `sql`, every protocol of ArcadeDB answers it as a conflict: HTTP with 409 and `AlreadyExistsException` |
| The name of a `NOT NULL` | every one has a name, which goes with the constraint | only a name that a statement writes is kept and taken (`42710`, or `23505` beside a check of the same new table, as PostgreSQL answers; fork issue [#195](https://github.com/humemai/arcadedb/issues/195)). The catalogs list a `NOT NULL` with the name a statement gave it, else with the name PostgreSQL would choose (`t_a_not_null`, fork issue [#519](https://github.com/humemai/arcadedb/issues/519)): `pg_constraint` (`contype = 'n'`), `information_schema.table_constraints` (`CHECK`), `check_constraints` and `constraint_column_usage`, for every column that is not nullable, a primary key's columns included. A name PostgreSQL would choose, as `t_a_not_null`, is still free for a statement to take. A table made by an earlier build of this branch keeps its names without their columns, so such a name stays taken after its column is dropped |
| Column types | all, with modifiers | `bool`, `int2`, `int4`, `int8`, `float4`, `float8`, `numeric` and [`numeric(p,s)`](#lengths-and-precision), `text`, `varchar` and [`varchar(n)`](#lengths-and-precision), [`char(n)`](#lengths-and-precision), `bytea`, `date`, `time`, `interval`, `timestamp`, `timestamptz`, `uuid`, `json`, `jsonb`, `vector` and `vector(n)`, and arrays of `bool`, `int4`, `int8`, `float4`, `float8`, `numeric`, `bytea`, `text`, `date`, and `timestamp`. `timestamp(6)` and `timestamptz(6)`, or a larger number, which is every such column (the catalog shows the type without it). `timestamp(3)` and `timestamp(0)`, with or without a time zone, make `DATETIME` and `DATETIME_SECOND` properties, as the ones `sql` declares are shown; PostgreSQL rounds the extra digits of a value written to such a column, and this cuts them, as the engine and `sql` do (`12:00:00.600` is `12:00:00` in a `timestamp(0)`); a cast such as `::timestamp(0)` rounds as in PostgreSQL. Such a column takes no `infinity` (`0A000`). A foreign key from a column of another precision than its key is refused, whatever its actions, and a bare `timestamp` there is one of microseconds; a bare `timestamp` end of an edge table takes the key's precision, and an end written with another is refused. A literal of more than six digits of a second is first rounded to microseconds, as every `timestamp` literal is, and then cut. No other modifier on an array, and no other type modifier: a `timestamp` of precision 1, 2, 4, or 5 is refused |
| A `jsonb` column | any JSON value | any JSON value, the JSON `null` apart from SQL `NULL`; what differs is under [`jsonb` columns](#jsonb-columns) |
| Constraints | all | `NULL`, `NOT NULL`, `UNIQUE`, `PRIMARY KEY`, `DEFAULT`, and [`serial` and identity columns](#serial-and-identity-columns). [`CHECK`](#check-constraints). [Stored generated columns](#generated-columns). No `EXCLUDE`, deferrable unique or primary key constraints (for foreign keys, see [Foreign keys](#foreign-keys)), `NULLS NOT DISTINCT`, or table options (`TEMP`, `INHERITS`, `PARTITION BY`, `LIKE`, `AS`, `WITH`) |
| Defaults | any expression | a constant, for `bool`, the number types, `text`, `varchar`, and `char(n)`; a constant JSON value for `jsonb` (`'{}'`, `'[]'`, `'"new"'`), but not the JSON `null` (leave the default out and write `'null'` in the `INSERT`) and with no key that starts with `@`; for an array, `'{}'`, `ARRAY[]::type[]`, or `'{...}'` with elements of `bool`, `int4`, `int8`, `float8`, or `text` and no `NULL` (fork issue [#224](https://github.com/humemai/arcadedb/issues/224)); a constant for `uuid`; a constant for `date`, `timestamp`, and `timestamptz` in the years 1 to 9999, which `column_default` of a `timestamptz` shows in UTC whatever the time zone of the session (fork issue [#412](https://github.com/humemai/arcadedb/issues/412)); `gen_random_uuid()` for `uuid`, `text`, and `varchar`; and `now()`, `CURRENT_TIMESTAMP`, `transaction_timestamp()`, `LOCALTIMESTAMP`, or `CURRENT_DATE` without a precision, for `date`, `timestamp`, and `timestamptz` |
| Keys | any type with an index | `bool`, the number types, `text`, `varchar`, `char(n)`, `uuid`, `date`, `time`, `timestamp`, and `timestamptz` |
| A `uuid` from another language | not applicable | the property is a `STRING` with a pattern: `sql` and openCypher write the 36 characters in lower case, and any other text is refused |
| A `time` from another language | not applicable | the property is a `STRING` with a pattern: `sql` and openCypher write `HH:MM:SS`, with up to six digits of a second and no zero at their end (`09:00:00`, `17:30:00.5`), and any other text is refused. A `time` column is `STRING` in a `sql` schema; the cast to `time` and the comparisons read it as a time |
| An `interval` from another language | not applicable | the property is a `STRING` with a pattern: `sql` and openCypher write the text that PostgreSQL prints (`1 day 01:00:00`, `25:00:00`, `-1 mons +5 days`), and any other text is refused. The order of that text is not the order of the intervals (a month is 30 days and a day 24 hours, so `1 mon` equals `30 days` and `25:00:00` equals `1 day 01:00:00`): the `postgresql` language compares, sorts, and groups an `interval` column as intervals, while `sql` and openCypher see a string. An `interval` column has no key and no index (`0A000`), because the index of the engine would order the text; a `DEFAULT` takes a constant |
| A `json` from another language | not applicable | the property is a `STRING` that holds the text as written. The `postgresql` language checks it as JSON when it writes it (`22P02`); a text that another language wrote and that is not JSON fails when it is read (`22P02`) |
| `23505` | names the constraint | names the index of the engine |
| A name in a subquery that its tables do not declare | read from a query around it | the same, also where a table of the subquery reads its record id under that name: a record id that the catalog does not list gives way to a column of that name in a query around the subquery. In a join condition of an `EXISTS` subquery, in a subquery inside it, and beside another `EXISTS` in its `WHERE`, such a name is refused |

`NOT NULL`, unique keys, foreign keys, check constraints, defaults, the length of a `varchar(n)` or a `char(n)`, the precision and scale of a `numeric(p,s)`, and the dimensions of a `vector(n)` are kept by the schema of the engine, so they hold for writes of every language.

A unique key over several columns takes any number of rows with a `NULL` in one of them, as PostgreSQL's `NULLS DISTINCT` does (fork issue [#982](https://github.com/humemai/arcadedb/issues/982), `PostgreSQLUniqueNullsTest`); `NULLS NOT DISTINCT` is `0A000`. The rule is part of the index that this language makes, so writes of every language follow it. Two kinds of index keep the older rule of the engine, which refuses a second such row unless the key is `NULL` in every column: one that `sql` or another interface made, and one that an earlier build made. To change either, drop the key and declare it again. In a cluster with a node that does not know the rule, a new key keeps the older rule. A build without the rule that opens such a database answers lookups of the key with one row of several, and a transaction that deletes two of those rows leaves an entry in the index behind: do not open it with an older build.

### Lengths and precision

The engine applies the length of a `varchar(n)` or a `char(n)` and the precision and scale of a `numeric(p,s)` to every record that any language creates or updates (fork issue [#226](https://github.com/humemai/arcadedb/issues/226), `PostgreSQLTypeModifierTest`).

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| Writes of `sql`, openCypher, and the Java API | not applicable | the same rule as in this language: a number is rounded half away from zero to the scale, spaces over a length are cut off, and a value that does not fit fails the write (SQLSTATE `22001` or `22003` over the PostgreSQL protocol, a validation error elsewhere) |
| A `DEFAULT` that does not fit its column | the table is made, and each row that takes the default fails | `CREATE TABLE` is `0A000` |
| `NULL`, a literal, or a value of another type in the recursive term of `WITH RECURSIVE`, for a `numeric`, `varchar`, time, `vector`, or array column that the first term reads from a scalar subquery, a `LATERAL` subquery that is run for each row, a column of the query around a correlated subquery, or a `vector` column of a table | takes the type of the column when it has no type modifier | `42804`, because the modifier is not known there: write a cast, as in `NULL::numeric` (fork issue [#826](https://github.com/humemai/arcadedb/issues/826)) |
| A recursive term of `WITH RECURSIVE` whose value comes from a scalar subquery, from a `LATERAL` subquery that is run for each row, or from a column of the query around, in a column that has a type modifier (`SELECT (SELECT x * 1000)` for a `numeric(5,2)` column `x`) | `42804` when that value has no modifier or another one | runs, and keeps the values as they are: the modifier of such a value is not known there (fork issue [#861](https://github.com/humemai/arcadedb/issues/861)) |
| The type modifier in a result description (`RowDescription`) | the one of the column | `-1`: a driver reads the length and the precision from the catalog, not from the description of a result |
| `char(n)` in a record | kept with spaces up to the length | the record keeps the text without the spaces at its end. The `postgresql` language shows them and compares without them, as PostgreSQL does, and every other language reads the text without them (fork issue [#872](https://github.com/humemai/arcadedb/issues/872), `PostgreSQLCharacterTest`) |
| `bpchar` with no length, `CREATE TABLE ... AS` with a `char(n)` in its query, `char(n)[]`, an array of `char(n)` values (`array_agg`), and a link table that refers to a `char(n)` key | allowed | `0A000`: write `char(n)`, or cast to `text` (fork issue [#872](https://github.com/humemai/arcadedb/issues/872)) |
| An end of a link table | any compatible type | the length or precision of its key, or `text` |
| Removing a limit | `ALTER TABLE ... ALTER COLUMN ... TYPE` | the same, see [`ALTER TABLE`](#alter-table). In `sql`, `ALTER PROPERTY t.c CUSTOM arcadedb_typeModifier = null` removes it too; a limit set by editing the custom value does not change or check the rows that exist until they are written again |

### `jsonb` columns

A `jsonb` column holds an object, an array, a string, a number, a boolean, or the JSON `null`. The JSON `null` is not SQL `NULL`: a `NOT NULL` column takes the first and refuses the second. The engine holds the column as a property of its type `JSON`, which only this fork has, so an older build cannot open a database that has one (fork issue [#288](https://github.com/humemai/arcadedb/issues/288), `PostgreSQLJsonbTest`, `JsonbAnyValueTest`).

`data['k']`, `data['a']['b']`, `data[0]`, and `(expr)['k']` read a member or an element and answer `jsonb`, as PostgreSQL 18 does, so SQLAlchemy 2 works against a server that reports version 18. A position of a value that is no array is `NULL`, where `->` answers the scalar for `0` and `-1`. An element of an array (`tags[1]`, counted from 1) is read as PostgreSQL does and is `NULL` outside the array, for a `NULL` array and for a `NULL` position (fork issue [#488](https://github.com/humemai/arcadedb/issues/488), `ArraySubscriptTest`). A slice of an array (`tags[1:2]`, `tags[:2]`, `tags[2:]`) is cut to the array and is `{}` when empty, as in PostgreSQL; `array_ndims`, `array_dims`, `array_length`, `array_lower`, `array_upper`, and `cardinality` answer as PostgreSQL does for one dimension. A slice of `jsonb` is `42804` as in PostgreSQL, and a subscript on the left of `SET` works for `jsonb` (`JsonbAssignmentTest`, fork issue [#852](https://github.com/humemai/arcadedb/issues/852)) and is `0A000` for an array (fork issue [#289](https://github.com/humemai/arcadedb/issues/289), `PostgreSQLJsonbSubscriptTest`).

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| The written form of a number | `1.50` stays `1.50`, and `1e2` is `100` | in a column, a double when a double holds the number, in a scalar as in an object: a stored `1.50` reads as `1.5`, and `1e2` as `100.0`. A number that no double holds keeps its digits. A cast to `jsonb` in a query (`doc::jsonb` of a `json` column, `'1.50'::jsonb`) writes them as PostgreSQL does |
| A string, number, boolean, or `null` in an answer outside the PostgreSQL protocol (HTTP among them) | not applicable | an answer of this language holds it as a string with its JSON text (`"\"new\""`, `"5"`, `"null"`), and SQL `NULL` as null. An object or an array is JSON |
| What `sql` reads | not applicable | an array as a list, an object as a map. The JSON `null` is not `IS NULL`, `=` matches it with itself only (not with the string `'null'`), `<`, `>`, `<=`, and `>=` are false between it and another value, and `ORDER BY` puts it after SQL `NULL` and before a string. Over HTTP, `sql` answers it as null |
| What openCypher reads | not applicable | the same lists and maps. The JSON `null` is not `IS NULL` and equals itself only; `ORDER BY` puts it after the values of every other type and before null |
| What `sql` and openCypher send over the PostgreSQL protocol | not applicable | a column that reads the property of a record (`SELECT v FROM t`, `SELECT FROM t`, openCypher `RETURN n`) is `json` and holds the JSON text of every value, a string between quotes and the JSON `null` as `null`. A value that openCypher returns by itself (`RETURN n.v`) types its column as any other value does: a string is `varchar` and sent as it is, a boolean `bool`, a number a number type, an array of scalars an array, and an object, an array of objects or of arrays, or the JSON `null` `json` (fork issue [#352](https://github.com/humemai/arcadedb/issues/352), `PostgreSQLJsonPropertyWireTest`) |
| A copy in openCypher | not applicable | the JSON `null` stays itself in a `jsonb` column and is null in any other property. openCypher writes no map as the value of a property, in a `jsonb` column neither |
| Writing the JSON `null` | `'null'` | the same in this language. A null that `sql` writes is SQL `NULL` |
| Indexes | `btree` and `gin` | none. In `sql`, a `JSON` property takes no index, `OF`, `MIN`, `MAX`, or `REGEXP` |
| A column made before the `JSON` type | not applicable | stays a `MAP` property that takes objects only, and refuses another value (`0A000`). To let it hold any value: `ALTER TABLE t ADD COLUMN w jsonb`, `UPDATE t SET w = v`, `ALTER TABLE t DROP COLUMN v`, and `ALTER TABLE t RENAME COLUMN w TO v` |

### SQL/JSON path

Fork issue [#390](https://github.com/humemai/arcadedb/issues/390), `JsonPathTest`. `jsonb_path_exists`, `jsonb_path_match`, `jsonb_path_query` (in `FROM`, and as an item of a select list as `unnest` is), `jsonb_path_query_array`, `jsonb_path_query_first`, `@?`, `@@`, and `jsonb_pretty` give PostgreSQL's answers, with its `lax` and `strict` modes and its errors (`2203A`, `22038`, `42704`, `42601`), for this part of the path language: `$`, `@`, `$var`, `.key`, `."key"`, `.*`, `[*]`, subscripts (`[n]`, `[last]`, `[last - n]`, and a path or a signed number, as in `[$.a]` and `[-1]`), filters `? (...)`, a sign (`-$.a`), an accessor behind brackets or a literal (`($.a).b`), `==`, `!=`, `<>`, `<`, `<=`, `>`, `>=`, `&&`, `||`, `!`, `exists (...)`, and `starts with`, with numbers also written as `0x1F`, `0o17`, `0b1`, or `1_000`. LangChain's PGVector filters (`jsonb_path_match` of `$.key == $value`) are in it.

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| Item methods (`.size()`, `.type()`, `.double()`, `.datetime()`, and the others), arithmetic with two operands, `**`, ranges (`[0 to 2]`), `like_regex`, `is unknown` | run | `0A000`, with what to write instead |
| The type `jsonpath` | a type of its own | a type of its own (OID 4072, fork issue [#564](https://github.com/humemai/arcadedb/issues/564)): a cast, a column, and a parameter declared `jsonpath` check the path with the errors of PostgreSQL (`42601`). A path is shown in PostgreSQL's normal form (`$.a` as `$."a"`), except that an operator before an accessor always keeps its brackets: `$ ? ((-@).a < 1)` is shown as `$?((-@)."a" < 1)`, where PostgreSQL shows `$?(-@."a" < 1)`, which is another path when it is read again (fork issue [#823](https://github.com/humemai/arcadedb/issues/823)). A path whose conditions, filters, subscripts, and signs nest more than 250 levels deep is refused (`54001`); a chain of `&&` and `||` is one level, however long. A `text` path is still taken where PostgreSQL wants `jsonpath`, so an agent that writes a string works |
| Arithmetic with two operands in a path (`$.a + 1`, `$[last - $.n]`) | evaluated | `0A000` with a hint to compute in SQL, except `[last - n]` with a number; a string subscript and a subscript beyond the range of an integer fail when the path runs with `22033`, as in PostgreSQL (`JsonPathTest`, fork issue [#566](https://github.com/humemai/arcadedb/issues/566)) |
| The `_tz` functions | run | `0A000` |
| `jsonb_path_query`, `generate_series`, `jsonb_array_elements` and the other functions that return rows, beside another function that returns rows in a select list | run in step, the shorter padded with `NULL` | `0A000`: write one of them in `FROM` |

### ALTER TABLE

`ADD [COLUMN] [IF NOT EXISTS]` with `NULL`, `NOT NULL`, and `DEFAULT`, `ALTER [COLUMN] c SET` and `DROP DEFAULT`, and `SET` and `DROP NOT NULL`, one or several in a statement (fork issue [#230](https://github.com/humemai/arcadedb/issues/230), `PostgreSQLAlterTableTest`). The rows that exist end up as PostgreSQL 18 leaves them, and the change is in the schema of the engine, so `sql` and openCypher see it.

A type that openCypher or ArcadeDB `sql` made takes `ADD COLUMN`, which comes after its other columns, and no other change (`0A000`). A type with subtypes takes no `ADD COLUMN` (`0A000`), which would move the columns of the subtypes, and a table that `CREATE TABLE` made takes none once a subtype of it got a column that way. A `UNIQUE`, `PRIMARY KEY`, `CHECK`, or `REFERENCES` constraint on the added column is `0A000` there too (fork issue [#1099](https://github.com/humemai/arcadedb/issues/1099)).

`ADD COLUMN` of a name that records hold already, as a property that openCypher or `sql` wrote and the table does not declare, takes the values over (fork issue [#1135](https://github.com/humemai/arcadedb/issues/1135), `PostgreSQLAddColumnTakeOverTest`). It takes a value only when it is of the column's kind and the column holds it exactly, and stores it in the column's type, in the same transaction: a number from a stored number that fits the range and scale (`2.0` fits an `integer`); `text`, `varchar`, `char`, and an enum from a stored string that fits the length as it is, spaces at the end included; `boolean` from a boolean; `date`, `timestamp`, and `timestamptz` from a stored time with nothing to cut (no time of day for a `date`, no offset other than UTC for a `date` or a `timestamp`, no digits below the precision of the column), converted in UTC whatever the time zone of the session; `jsonb` from a map, a list, or a stored JSON `null`; an array or a vector element by element by the same rules; any other type from a value of that type. Nothing is read from a text into another kind. Every other value, such as `'42'` for an `integer`, `1.7` for an `integer`, or a link, fails the statement with `42804` and changes nothing; the `HINT` says how to convert: on a table that `CREATE TABLE` made, add the column with the type of the values and then `ALTER COLUMN ... TYPE ... USING`; on a type that another language made, which takes no `ALTER COLUMN`, add a column of another name and copy with `UPDATE`. A takeover that changes the type of a column that a view reads is `0A000`, as `ALTER COLUMN TYPE` is. A before-update listener that vetoes a rewrite fails the statement. `DEFAULT` fills, and `NOT NULL` without a default refuses (`23502`), the rows that had no value. A `serial`, identity, or generated column over values that are there is `0A000`. The name is matched exactly, so a property `nickName` is not taken over by the column `nickname`. Values that a `DROP PROPERTY` of `sql` left in the records are taken over too.

A property that openCypher or `sql` wrote without declaring it is a column of the table of its type, after the declared ones (fork issue [#1096](https://github.com/humemai/arcadedb/issues/1096), `PostgreSQLUndeclaredColumnTest`). Writing a record costs nothing more for this: the language reads the records of such a type once, when it first needs the columns (its first statement in a database reads every such type, within the time of that statement), saves the names in the custom value `postgresql_undeclared` of the type, and reads again only at `ANALYZE t`, or `ANALYZE` for every table. **A property written after that is not a column until the next `ANALYZE`**, and a value of another type than its column, written since, is `42804` when it is read. A type with no record is read again each time. A table that `CREATE TABLE` made has its declared columns only, until `ADD COLUMN` takes a property over (below).

- The type follows the values: integers of several widths are the widest (`int4`, `int8`), any other mix is `jsonb`, and a link, a duration, a geometry, or a time with an offset alone is `text` that this language reads and does not write (`0A000`). In a `jsonb` column a value that is no JSON value, such as a date, reads as what JSON holds for it. A write that gives a property the value its row already shows, such as `SET v = v`, leaves the stored value as it was, so a date or a link stays one. A write of another value stores the JSON form. A property that a subtype declares counts for the type of the column of its supertype. A `date` of a database whose date class is `java.util.Date` shows as `timestamp`.
- `SELECT`, `INSERT`, `UPDATE`, and `DELETE` take the column, and the value is stored once, as `sql` stores it. A JSON `null` is not written to it (`0A000`). It takes no `ALTER`, constraint, index, or comment (`0A000`): declare it with `CREATE PROPERTY`, or with `ADD COLUMN`, which takes the values over.
- A property `id` is the column `id`. Where a view reads the table and no record had an `id` before, the record id stays `id`, so that the view keeps its meaning, and the property is `id_`. A property `rid` or `source_id` is `rid_` or `source_id_`. While a view reads the table, a property `id` that no record has any more stays a column, of NULL.
- The list is part of the schema, so it survives a restart and reaches the replicas of a high availability cluster, and a new leader has the list of the old one. Where the schema refuses it (a read-only database, a replica), it is used from memory; a change of the schema that fails after it was made is an error of the statement. On a replica, `ANALYZE` refreshes that replica only: run it on the leader to refresh the cluster.
- In a transaction that has uncommitted changes to the type, `ANALYZE` adds names and drops none.
- `ANALYZE` refreshes the list of a type only for a user who may read its records or change the schema. A table that it names and the user may not analyze is skipped with a warning, as in PostgreSQL.
- The catalog does not show a user a column that only records of subtypes have, none of which the user may read.

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| A transaction block | allowed; other sessions wait for the lock on the table, and see the change at `COMMIT` | allowed, and a rollback takes the change back. The schema of the engine is not transactional, so **other sessions see the change at once**, and nothing is locked: a write of another session to a row that the block wrote makes the `COMMIT` fail with `40001` and takes the change back (`PostgreSQLAlterTableInBlockTest`). A statement in a block that fails after it dropped an index and rewrote rows, such as a type change of a column with a key, has its schema change taken back when the block ends, so other sessions see the change until then. A `rollback()` of the Java API leaves the schema to the next statement of the language, and a server that stops inside a block leaves the change. On a replica of a high availability cluster every schema change of the language inside a transaction block (`CREATE TABLE`, `CREATE INDEX`, `ALTER TABLE`, and `DROP`, a message with several statements among them) is `0A000`, because it would run on the leader at once, outside the block: run it outside a block, or on the leader (`PostgresFollowerForwardingIT`, fork issue [#316](https://github.com/humemai/arcadedb/issues/316)). The same holds for a schema change that more statements follow before the same `Sync`: send it on its own (fork issue [#335](https://github.com/humemai/arcadedb/issues/335)), and for one that follows writes of its run (fork issue [#338](https://github.com/humemai/arcadedb/issues/338)) |
| `ALTER TABLE` that drops an index, in an asynchronous transaction of the engine API | no such thing | on a worker of `database.async()`, a block of `transaction()` or a command of a batch, `0A000` for `ALTER COLUMN ... TYPE`, `RENAME COLUMN`, or `DROP COLUMN` of an indexed column, `DROP CONSTRAINT` of a key that drops its index, and a `UNIQUE` or `PRIMARY KEY` constraint that replaces an index: a worker cannot build the index again when the change is taken back. Run the statement outside the asynchronous executor (`AsyncDroppedIndexRefusalTest`, fork issue [#953](https://github.com/humemai/arcadedb/issues/953)) |
| A table | any table | one that `CREATE TABLE` of this language made; for another type the hint names the `sql` statement |
| A user who may not change it | `42501` for a table that the user does not own | an ArcadeDB user without the permission to change the schema is refused (`42501`) before anything is looked up, so for a table or column that is not there and for `IF EXISTS` too, as with `CREATE TABLE`, `CREATE INDEX`, `DROP TABLE`, and `DROP INDEX` (`AlterTablePermissionTest`) |
| An added column with a default | the rows are usually not rewritten | each row is written, in one transaction, so a very large table needs the memory for it |
| A record that already has an undeclared property of the new name, written by `sql` or openCypher | not applicable | `0A000`: remove the property first |
| An added serial or identity column | allowed | allowed, as PostgreSQL 18 answers it (`PostgreSQLAlterTableCountedTest`): the rows that exist take 1, 2, and so on in the order the engine reads them, each written in the one transaction of the statement, and the counter is taken back with the column. An added column that is not an integer type is `22023`, as for `CREATE TABLE` |
| `SET DEFAULT` on a column that the same statement adds | the rows take the default of the definition, later rows the new one | the same |
| `SET NOT NULL` on an inherited column (a type that `sql` put under another) | the child has its own `NOT NULL` from then on | `0A000`, also when the column is `NOT NULL` already: the engine keeps one declaration of an inherited column, so the child's would be lost when the parent drops its own. `ADD CHECK (c IS NOT NULL)` on the child holds for it alone |
| `ADD CONSTRAINT` | the table is locked while the rows are read | the constraint is registered first and the rows are then read, with nothing locked, so other sessions meet it before the statement has finished. A key over columns that have an index that is not unique replaces that index with a unique one. a deferrable key other than a foreign key, `USING INDEX`, `EXCLUDE`, and a key or check over an end of a link table are `0A000`. The detail of an error names no row |
| `NOT VALID` and `VALIDATE CONSTRAINT` | a `CHECK` or a foreign key added `NOT VALID` checks every new write and leaves the rows that are there unread until `VALIDATE` | the same, with `convalidated` and `pg_get_constraintdef` to match (fork issue [#971](https://github.com/humemai/arcadedb/issues/971)). As the rest of `ADD CONSTRAINT`, `VALIDATE` locks nothing while it reads |
| `DROP COLUMN` | the values stay on disk and are hidden; the statement takes the same time for any table | **the value is removed from every record**, in one transaction, so a very large table needs the memory for it. As in PostgreSQL, the indexes, keys, and checks that involve the column go with it, and a foreign key that refers to it needs `CASCADE` (`2BP01`). The columns of one statement are dropped first, then the others are added, as in PostgreSQL, so `DROP COLUMN a, ADD COLUMN a text` works. A table that has one column loses it only in a statement that adds another (`0A000` otherwise, because the engine has no table without a column). A column that a link table refers to, an end of a link table, and the only column of a table are not dropped (`2BP01` or `0A000`) |
| `RENAME COLUMN` | changes the catalog only | **every record is rewritten**, because the engine renames no property, and the indexes over the column are built again. Indexes, keys, checks, and link tables follow the new name under their own names. Queries of `sql` and openCypher have to use the new name |
| The time of `DROP COLUMN` and `RENAME COLUMN` | `DROP COLUMN` takes the same time for any table; `RENAME COLUMN` changes the catalog only | the time and the memory grow with the table, because every record is written. No figure is given until it is measured on a quiet machine (fork issues [#397](https://github.com/humemai/arcadedb/issues/397) and [#820](https://github.com/humemai/arcadedb/issues/820)), so do not extrapolate a rate. |
| `DROP CONSTRAINT [IF EXISTS] name [CASCADE]` of a primary key, unique constraint, check, or foreign key | allowed | allowed, as PostgreSQL 18 answers it (`PostgreSQLDropConstraintTest`). `0A000` for the foreign key of an end of a link table; for a key that a link table refers to, with `CASCADE`; and for one of two unique keys over columns that something refers to. The name of a `NOT NULL` drops that `NOT NULL`, as `ALTER COLUMN ... DROP NOT NULL` does. A table made before the language stored the names of `NOT NULL` constraints has none, so there `DROP CONSTRAINT IF EXISTS` of such a name does nothing, where PostgreSQL drops the `NOT NULL` |
| `RENAME TO` | changes the catalog only | allowed, as PostgreSQL 18 answers it (`PostgreSQLAlterTypeRenameTableTest`): constraints, indexes, and sequences keep their names, and foreign keys, checks, and link tables follow the new one. The engine renames the files of the table, and refuses a table whose per-type permissions would change with its name. A user who may not read the table is refused (`42501`). Queries of `sql` and openCypher have to use the new name |
| `ALTER COLUMN c [SET DATA] TYPE t [USING e]` | rewrites the table when it has to | **the column is made again and every record is rewritten**, in one transaction, with the new values held in memory. Indexes and checks over the column are made again, and the rows are checked against them (`23505`, `23514`). A column of a foreign key takes only a change that keeps how it is stored, such as another length; for another one, drop the constraint, change both sides, and add it again (`0A000`). `0A000` also for a column that a link table refers to, a column with a vector or full-text index, a `serial` column that would stop being an integer, and `COLLATE` |
| `RENAME CONSTRAINT a TO b` | allowed | allowed, as PostgreSQL 18 answers it (`PostgreSQLRenameConstraintTest`): a primary key, unique constraint, foreign key, check, or the name of a `NOT NULL`. Only the name changes, so no record is rewritten. The name of a key is the one of its index, so a table, index, or key of that name is `42P07`; another constraint of the table of that name is `42710` |
| A prepared statement whose columns the change made others, such as `SELECT *` after `ADD COLUMN` | `0A000` `cached plan must not change result type` at the next `Bind`, and a driver prepares it again | the same for a statement that the client has described. One that was never described goes on with the new columns, and a change of the length or precision of a type alone, such as `varchar(5)` to `varchar(10)`, is not refused. In a statement with parameters, neither is a computed column that was announced as `text`: its values go on as text |
| `ALTER COLUMN c SET DEFAULT nextval('s')` | any sequence on any column | allowed on the `smallint`, `integer`, or `bigint` column that owns the sequence (`ALTER SEQUENCE s OWNED BY t.c`): the column is then a [`serial` column](#serial-and-identity-columns). A sequence that the column does not own, or that does not count from 1 in steps of 1, is `0A000` |
| `OWNER TO role`, also of `ALTER VIEW`, `ALTER SEQUENCE`, and `ALTER TYPE` | the role owns the object, and only the owner and a superuser may change it | **ignored: it changes nothing and protects nothing.** There are no owners, and who may read or change a table is decided by the ArcadeDB server's users and permissions alone. The statement is accepted because `pg_dump` writes it after each object. It needs the permission to change the schema, the object has to exist (`42P01`, `42704` for a type, `42809` for another kind), and the role is not looked up, so one that does not exist is no error. Beside another action in one `ALTER TABLE` it is `0A000` (`OwnedSequenceTest`, fork issue [#828](https://github.com/humemai/arcadedb/issues/828)) |
| The other actions (`SET`, `VALIDATE` and the like) | allowed | `0A000`; the hint names the `sql` statement where there is one |

### DROP TABLE and DROP INDEX

Fork issue [#230](https://github.com/humemai/arcadedb/issues/230), `PostgreSQLDropTest`. A statement is checked whole before anything changes.

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| A transaction block | allowed, and a rollback brings the table or index back | `DROP TABLE` is allowed and set aside as in a message (next row): `COMMIT` drops it, `ROLLBACK` gives it back with its rows, and a table that the block made and dropped is gone at `COMMIT`. **Other sessions see the name free as soon as the `DROP` runs**. A link table, and a table that declares a foreign key or that one refers to, are still `0A000`: send that `DROP` in autocommit (fork issue [#578](https://github.com/humemai/arcadedb/issues/578), `PostgreSQLDropTest`). For `DROP INDEX` see the row of its own below |
| A `COMMIT` in high availability whose outcome is not known, as when the leader does not answer in time | does not apply: one server | a transaction that writes and changes the schema is settled before a later statement of the language on that server: the server asks a record that the commit writes, and finishes the changes when the commit happened, and takes them back when it did not, which it also makes certain (fork issue [#899](https://github.com/humemai/arcadedb/issues/899)). The record costs such a `COMMIT` two more small commits, one before it and one after. What a server that stops meanwhile had still to do is lost: a table it made stays, and a table it dropped is settled when the database is opened. A `COMMIT` that is known to have failed takes its schema changes back at once (`ReplicatedCommitOutcomeTest`, fork issue [#864](https://github.com/humemai/arcadedb/issues/864)) |
| `DROP TABLE` with more statements in its message: a simple query with several statements (`psql -c`), a JDBC statement string with several statements, a JDBC batch, a psycopg pipeline | one transaction, and the failure of a later statement brings the table back; only a `COMMIT` inside the message ends that transaction early | the same answers. The table is set aside: renamed to a hidden name with its rows, keys, and indexes, which the catalogs skip, so a `CREATE TABLE` of the same name later in the message gets the names PostgreSQL gives it (`t_pkey`). When the message ends with every statement done, the hidden table is dropped; when a statement fails, the table gets its name back with its rows. A `COMMIT` inside the message ends that unit, as in PostgreSQL. **Other sessions see the name free as soon as the `DROP` runs**, where PostgreSQL makes them wait for the lock until the message ends; if one of them makes a table of that name and the message then fails, the old table cannot get its name back while the other one has it: it stays hidden with its rows, which no catalog lists. The rename is tried again before later statements for more than an hour, and when the database opens, and the log names the table. A server that stops inside the message leaves the hidden table, and when the database opens it is dropped if the transaction of the message committed, and given its name back with its rows if it did not, as in PostgreSQL (fork issue [#442](https://github.com/humemai/arcadedb/issues/442)). A user whose permissions are set for each type needs to create records of `_postgresql_dropped_marks` to send such a message. Still `0A000` before anything is dropped, in such a message: a link table, and a table that declares a foreign key or that one refers to; send that `DROP` on its own, in autocommit (`PostgreSQLDropInMessageTest`, `DropInMessageTest`, `PostgreSQLDropInRunTest`, fork issues [#335](https://github.com/humemai/arcadedb/issues/335) and [#339](https://github.com/humemai/arcadedb/issues/339)) |
| `DROP INDEX` in a transaction block, or with more statements in its message | one transaction: a rollback or the failure of a later statement brings the index back | allowed for an index that is not unique: the name goes at once, for other sessions too, and the index of the engine is dropped at `COMMIT`, so a rollback has nothing to build. `0A000` before anything is dropped for a unique index, also that of a primary key or a constraint, and for a name that shares its index with a unique one: send that `DROP` on its own, in autocommit. Until the `COMMIT`, `CREATE INDEX` over the same columns, and `ALTER TABLE ... RENAME COLUMN` or `ALTER COLUMN ... TYPE` of one of them, are `0A000`. The `COMMIT` drops the index that was named, so one that `sql` or the Java API made in its place in the meantime stays. Another session that changes the indexes of the table is `55P03`, and one that takes the name is `42P07`. On a replica set of a high availability cluster it is `0A000`. A server that stops inside the block, or right after its `COMMIT`, may keep the index under its name (`DropIndexInTransactionTest`, `PostgreSQLDropInRunTest`, fork issue [#1056](https://github.com/humemai/arcadedb/issues/1056)) |
| A table | any table | one that `CREATE TABLE` of this language made; for another type the hint names the `sql` statement |
| The rows | go with the table | every edge, and every row that an edge holds, is deleted first, in one transaction of its own, so a large table needs the memory for it; then the type is dropped. A server that stops between the two leaves the table without some of its rows |
| An edge that `sql` or openCypher made at a row | not applicable | deleted with the row |
| `CASCADE` of a table that a link table refers to | drops the foreign key, and the rows of the link table stay | `0A000`: an edge cannot stay without its ends, so name both tables in one statement |
| The index behind a foreign key, which `CREATE TABLE` made over the referring columns | not there | `pg_indexes`, `pg_index`, and `\d` leave it out too, until `CREATE INDEX` names an index over the same columns in the same order; a non-unique `sql` index over the referring columns is left out the same way. `DROP INDEX` refuses its name (`0A000`). A name that `CREATE INDEX` gave to it goes, and the index stays |
| The index of a primary key or unique constraint | `2BP01`; `ALTER TABLE ... DROP CONSTRAINT` removes it | the same |
| The notice of `IF EXISTS` | `NOTICE: table "t" does not exist, skipping` | no notice |

### TRUNCATE, VACUUM, and ANALYZE

Fork issue [#386](https://github.com/humemai/arcadedb/issues/386), `TruncateVacuumAnalyzeTest` and `TruncatePermissionTest`. `TRUNCATE` runs in the transaction of the statement, as in PostgreSQL: a rollback brings the rows back, `RESTART IDENTITY` starts the serial and identity columns at 1 again, and a table that a foreign key or a link table refers to is `0A000` unless the referring table is in the same statement or `CASCADE` is written.

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| How rows go | the table gets a new, empty file | each row is deleted, as `DELETE` does, so a large table takes as long and needs the memory of its transaction |
| Permission | the `TRUNCATE` privilege, which `DELETE` does not give | the permission to delete the records of the type, which `DELETE` asks for too |
| `RESTART IDENTITY` and a rollback | the counters go back with the transaction | the counters are set back at once, and go back when the transaction does not commit, before the next statement of the language runs. A counter that has given a value past its old one since, in this session or another, stays where it is, so that no value is given twice (fork issue [#897](https://github.com/humemai/arcadedb/issues/897)); one that was restarted again since stays too (fork issue [#935](https://github.com/humemai/arcadedb/issues/935)), as does one that another session set with `setval` (fork issue [#949](https://github.com/humemai/arcadedb/issues/949)) |
| The notice of `CASCADE` | `NOTICE: truncate cascades to table "t"` | no notice |
| `VACUUM` and `ANALYZE` | give space back and gather the statistics of the planner; neither changes an answer | check the tables and columns they name. The engine gives back the space of deleted records itself, and the planner chooses by indexes, not by statistics, so `VACUUM` changes nothing, and `ANALYZE` (`VACUUM ANALYZE` too) only reads the [undeclared properties](#alter-table) again. `VACUUM` in a transaction block is `25001`, as in PostgreSQL. Options that exclude each other (`FULL` with `PROCESS_TOAST false`, `PARALLEL`, or `BUFFER_USAGE_LIMIT`; `ONLY_DATABASE_STATS` with a table) are `0A000`, and a `BUFFER_USAGE_LIMIT` outside 0 and 128 kB to 16 GB is `22023`, as in PostgreSQL. A nested `ANALYZE` or `VACUUM` through an index expression is a [kept difference](#kept-differences) |
| `VERBOSE` | `INFO` messages | no message |

### Check constraints

The engine evaluates each `CHECK` for every record that any language creates or updates, always as the `postgresql` language reads the expression (fork issue [#227](https://github.com/humemai/arcadedb/issues/227), `PostgreSQLCheckConstraintTest`).

| area | PostgreSQL | `postgresql` |
| --- | --- | --- |
| What a check may read | any immutable or volatile function, the clock, the session | the columns of the row: no clock, no `random()`, no session function, and a `timestamptz` value only in a comparison of two `timestamptz` columns or `IS NULL`. The record id and the ends of a link table are refused too (`0A000`) |
| `sql`, openCypher, Java API | not applicable | the same check at each record write, a validation error that names the constraint. openCypher saves a node built in two steps twice, and each save is checked |
| A column that a check reads is dropped | the constraint goes with it | writes to the type are refused until the column is back, or `ALTER TYPE t CUSTOM arcadedb_checkConstraints = null` in `sql` removes the checks |
| An edge type with a check | not applicable | cannot be `LIGHTWEIGHT`: a lightweight edge has no record |
| The text of a check in `pg_get_constraintdef`, `pg_get_expr`, and `information_schema.check_constraints` | any expression, written back as PostgreSQL analysed it | the same text for columns, number, text, boolean, date, timestamp, and uuid constants, comparisons, `+ - * / %`, `\|\|`, `AND`, `OR`, `NOT`, `IS [NOT] NULL`, `BETWEEN`, `IN`, `LIKE`, `ILIKE`, `->`, `->>`, `COALESCE`, `GREATEST`, `LEAST`, and `length`, `char_length`, `character_length`, `octet_length`, `lower`, `upper`, `btrim`, `ltrim`, `rtrim`, `abs`, `jsonb_typeof`, `jsonb_array_length`. Any other shape (a cast, `CASE`, another function), and a check that reads a dropped column, is shown as it was written when it was declared, without the casts and parentheses that PostgreSQL adds |
| The detail of a `23514` | the failing row | no detail |

### Generated columns

A stored expression cannot read its whole row because that includes the column being computed. For a bare row or a direct null test such as `num_nulls(t)` on table `t`, ArcadeDB reports `42P17`. A column named `t` takes precedence over the row. More complex expressions can still report a missing column.

`GENERATED ALWAYS AS (expression) STORED` computes a column from the other columns of the row, in `CREATE TABLE` and `ADD COLUMN`, as PostgreSQL 18 does: the same errors (`428C9`, `42P17`), `DROP EXPRESSION`, and the answers of `information_schema.columns`, `pg_attribute`, and `pg_attrdef`. `COPY` without a column list leaves such a column out, one that names it is `42P10`, and a row that `COPY ... FROM` loads gets its value.

| | PostgreSQL 18 | ArcadeDB |
|---|---|---|
| Neither `STORED` nor `VIRTUAL` written | a virtual column | `0A000`: write `STORED` |
| `VIRTUAL` | computed when read | `0A000` |
| A value for the column from the `sql` or openCypher language | | replaced by the computed one, not refused: the engine computes the column in every record it writes |
| The expression | any immutable one | what a [check constraint](#check-constraints) can hold |
| A generated column of a link table | | `0A000` |
| `ALTER TYPE ... RENAME VALUE` of a label that the expression or a check names | renamed in the expression too | `0A000` |

## Foreign keys

A foreign key between ordinary tables is written and checked as in PostgreSQL: `REFERENCES t [(columns)]` as a column or table constraint, over one or several columns, also to the table itself, with `ON DELETE` and `ON UPDATE` `NO ACTION`, `RESTRICT`, `CASCADE`, or `SET NULL`. The language checks it at the end of each statement. A row with `NULL` in a referring column is not checked.

A key declared `DEFERRABLE` is put off as in PostgreSQL: with `INITIALLY DEFERRED`, or after `SET CONSTRAINTS { ALL | name, ... } DEFERRED`, it is checked at `COMMIT`, and `SET CONSTRAINTS ... IMMEDIATE` checks pending writes at once. If a referenced row is missing, `PostgreSQLErrors.sqlState(error)` and the wire protocol both report `23503`. `ALTER TABLE ... ALTER CONSTRAINT` changes the deferral. `RESTRICT` is never put off, and the referential actions run at the end of each statement. `ALTER TABLE`, `TRUNCATE`, and `DROP TABLE` of a table with a check that waits are `55006`.

```sql
CREATE TABLE users (id bigint PRIMARY KEY);
CREATE TABLE orders (id bigint PRIMARY KEY, user_id bigint NOT NULL REFERENCES users ON DELETE CASCADE);
INSERT INTO orders VALUES (1, 99);  -- 23503
```

| area | PostgreSQL | `postgresql` |
| --- | --- | --- |
| A parent delete or key change against a child insert, in two transactions | the second waits for the first, then `23503` | both statements run, and the commit that comes second fails, normally with `40001` (`23503` when its check had not run before the first commit). Run again, it gets PostgreSQL's answer. Two inserts that refer to one row do not conflict |
| `MATCH`, `NOT ENFORCED` | supported | `0A000` |
| `DEFERRABLE` on a unique or primary key constraint | supported | `0A000`: the unique index cannot hold two equal keys until `COMMIT` |
| `DEFERRABLE` on a key of an end of a link table | supported | `0A000` |
| `SET CONSTRAINTS` outside a transaction block | a warning (`25P01`) | no warning |
| `SET DEFAULT`, a column list after `SET NULL` | supported | `0A000` |
| Referenced columns | a primary key, a unique constraint, or a unique index | the same (`42830`). A record id (`rid`) can be referred to only by the two ends of a link table (`0A000`). The ends of a link table have rules of their own, [above](#ends-that-refer-to-a-key) |
| Permission to declare a key | `REFERENCES` on the referenced table, else `42501` `permission denied for table t` | ArcadeDB has no `REFERENCES` permission: `CREATE TABLE` and `ALTER TABLE` ask for read access to the referenced table, its subtypes included, and answer the same, before anything about the table is looked up, so a column that is not there is not reported either. The ends of a link table too (`ForeignKeyReadPermissionTest`) |
| A write by a user without privileges on the referenced table | the check runs as the owner of the table: a role with only `INSERT` on the referring table succeeds for a value that is there and gets `23503` for one that is not | a user who may not read the referenced table is refused (`42501`, `permission denied for table t`) before the lookup, for a value that is there and for one that is not. A key with a `NULL` is not checked, so it is allowed. The same in `sql`, openCypher, and the Java API for a foreign key, and in this language for the ends of a link table and for a `LINK` column with a linked type |
| Column types | any pair that compares | the same type, or both of `smallint`, `integer`, and `bigint`, or both of `text` and `varchar`. Other pairs that PostgreSQL accepts are `0A000`, the rest `42804` |
| Indexes | none over the referring columns | `CREATE TABLE` adds one unless a key covers exactly those columns. `CREATE UNIQUE INDEX` over those columns is then `0A000`: declare `UNIQUE` in `CREATE TABLE` |
| `ALTER TABLE ... ADD CONSTRAINT` | the key is checked while the table is locked | supported, the rows are read after the key is registered, see [`ALTER TABLE`](#alter-table) |
| Writes of `sql`, openCypher, and the Java API | | the engine checks the same keys at commit and runs the same actions then, so rows that a cascade will remove are visible until the commit. A violation refuses the commit |
| `sql` schema changes | | `ALTER TYPE orders CUSTOM arcadedb_foreignKeys = null` removes the keys of a table, and a key declared through that custom value does not check the rows that exist. Dropping or renaming a referenced type is refused. When an index that a key needs is dropped, writes to both tables are `55000` until it is created again |
| `LOCK TYPE` in `sql` | | the lock list must include the referenced type, or the commit is refused |
| High availability | | a commit that starts on a replica and has a key to check is refused: run it on the leader. A transaction block and a run of several statements (a batch, a pipeline) that reach a replica commit there; one write in autocommit runs on the leader |

For every distinct key value that a statement writes, a foreign key costs up to two index lookups at the end of the statement and two at commit, and the referring table has one more index to maintain. Commits that refer to rows in one bucket wait for each other while they commit. These costs have not been measured.

### `serial` and identity columns

```sql
CREATE TABLE users (id serial PRIMARY KEY, name text NOT NULL);
CREATE TABLE events (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, user_id int NOT NULL);
INSERT INTO users (name) VALUES ('Ada'), ('Bo') RETURNING id;
```

`serial`, `bigserial`, `smallserial`, and `GENERATED { ALWAYS | BY DEFAULT } AS IDENTITY` give 1, 2, and so on, and gaps are possible, as in PostgreSQL. The engine has no sequence: each such column has a counter, one record of the document type `_postgresql_sequences`, and the default of its property (`postgresql_nextval('...')`) takes the next value.

| area | PostgreSQL | `postgresql` |
| --- | --- | --- |
| Writes of another language | a sequence fills a `serial` column of any `INSERT` | an `INSERT` of `sql` or openCypher, or a record of the Java API, that leaves the column out takes the next value. `sql` and openCypher can also write any value, to a `GENERATED ALWAYS` column too |
| A value that a statement gives | the sequence does not move | the same: a later generated value can meet it (`23505` on a key) |
| Rollback | the value is not given again | the same: the counter is committed in a transaction of its own |
| The cost of a value | a sequence call | one commit of the counter for each value. In one server process the commits of all counters of a database follow one another |
| Sequences | objects of their own, with `nextval`, `setval`, `ALTER SEQUENCE` | `CREATE SEQUENCE [IF NOT EXISTS] name [AS smallint|integer|bigint] [INCREMENT [BY] n] [MINVALUE n | NO MINVALUE] [MAXVALUE n | NO MAXVALUE] [START [WITH] n] [CACHE n] [[NO] CYCLE]`, `ALTER SEQUENCE` (the same options, `RESTART [WITH n]`, `RENAME TO`) and `DROP SEQUENCE [IF EXISTS]` run (`SequenceTest`, fork issue [#477](https://github.com/humemai/arcadedb/issues/477)): a sequence is a counter record, in `pg_class` as `relkind 'S'`, in `pg_sequence`, and in `information_schema.sequences`. `nextval` honours increment, bounds and `CYCLE`, `currval` and `lastval` answer the value `nextval` gave last in the connection, also through the default of a serial or identity column (`55000` before any, after `DISCARD SEQUENCES`, and for `lastval` after its sequence is dropped), and `setval` with the value called (the default) sets `currval` of its sequence (`lastval` only when it is the one `nextval` used last), `setval(.., false)` sets neither. `CACHE` is read and ignored (every value is one commit), a definition is taken back by a rollback and a value is not. Every session sees `ALTER SEQUENCE` at once, where PostgreSQL makes them wait: a rolled back `RESTART` stays where it is once a value past the old one was given or a later `RESTART` was made (fork issue [#935](https://github.com/humemai/arcadedb/issues/935)) or another session ran `setval` (fork issue [#949](https://github.com/humemai/arcadedb/issues/949)), and a rolled back `RENAME TO` leaves the new name when another relation or sequence took the old one (fork issue [#897](https://github.com/humemai/arcadedb/issues/897)). The same holds for the other options, for a comment, a view, and the labels of an enum type: a rollback puts back only what is still as the statement made it (fork issue [#899](https://github.com/humemai/arcadedb/issues/899)). The name of a sequence, a view, or an enum type that a transaction dropped stays taken until that transaction ends: another session that creates something of the name is refused with `42P07`, where PostgreSQL makes it wait (fork issues [#918](https://github.com/humemai/arcadedb/issues/918) and [#936](https://github.com/humemai/arcadedb/issues/936)). An index may take the name of a dropped type (fork issue [#951](https://github.com/humemai/arcadedb/issues/951)). `ALTER SEQUENCE s OWNED BY t.c` gives the sequence to the column: it is dropped with the column or the table, and `ALTER TABLE t ALTER c SET DEFAULT nextval('s')` then makes it the counter of the column, the same state as `serial`, so that `ALTER SEQUENCE` takes no option but `RESTART` and `RENAME TO` for it. `DROP DEFAULT` or another default makes it a sequence of its own again, which the column still owns (the sequence of a `serial` column is dropped with its default, where PostgreSQL keeps it). So a file of `pg_dump --inserts` with `serial` columns loads (`OwnedSequenceTest`, `PostgreSQLDumpWithSerialTest`, fork issue [#828](https://github.com/humemai/arcadedb/issues/828)). A column owns one sequence. A `CREATE SEQUENCE` that is taken back also takes `OWNED BY` off a column that another session gave it to in the meantime; a sequence that another session made the default of a column stays. Refused with a way out: a temporary or unlogged sequence, `OWNED BY NONE`, `OWNED BY` in `CREATE SEQUENCE`, `SET SCHEMA`. [`OWNER TO`](#alter-table) is ignored. The sequence behind a `serial` or identity column is reachable: `nextval('users_id_seq')`, `setval('users_id_seq', n [, is_called])`, and `pg_get_serial_sequence('users', 'id')` answer as PostgreSQL 18 does (`SequenceFunctionTest`, fork issue [#477](https://github.com/humemai/arcadedb/issues/477)), so `SELECT setval(pg_get_serial_sequence('users', 'id'), max(id)) FROM users` repairs the counter after rows were loaded with chosen ids. The sequence is called `table_column_seq`, with a number when a relation has that name, and keeps the name when the table or the column is renamed; the sequence of an identity column of a table made before fork issue [#822](https://github.com/humemai/arcadedb/issues/822) is called after what they are called until one of them is renamed, and keeps that name from then on. `ALTER SEQUENCE` of it takes `RESTART [WITH n]`, which a rollback takes back, and `RENAME TO`; any other option is `0A000` (`ColumnSequenceTest`, fork issue [#857](https://github.com/humemai/arcadedb/issues/857)). `column_default` of a `serial` column shows `nextval('users_id_seq'::regclass)`, and the catalog lists that sequence as PostgreSQL 18 does, so that Alembic autogenerate finds it (`PostgreSQLSerialSequenceTest`, fork issue [#247](https://github.com/humemai/arcadedb/issues/247)): `pg_class` has a row of `relkind 'S'`, `pg_depend` ties it to its column (`'a'`), and a `regclass` cast of a catalog query finds it. `pg_attribute` has no rows for the columns of a sequence, `pg_sequence` and `information_schema.sequences` list the sequences made by `CREATE SEQUENCE` and not those of `serial` or identity columns. The sequence of an identity column is in `pg_class` too, tied to its column with `pg_depend` `'i'`. On a follower of a cluster, `currval` and `lastval` see the values that a write it forwards to the leader took, over the PostgreSQL protocol and in an embedded application, not for an HTTP client, and not those of a statement that failed |
| Identity options | start, increment, bounds, cycle | `START WITH` from 1 up to the largest of the type (fork issue [#954](https://github.com/humemai/arcadedb/issues/954)), and those that restate the defaults (`INCREMENT BY 1`, `MINVALUE 1`, `NO MINVALUE`, `NO MAXVALUE`, `NO CYCLE`, `CACHE 1`), anything else is `0A000` |
| `ALTER TABLE ... ALTER COLUMN c ADD GENERATED ... AS IDENTITY` | adds a sequence to a `NOT NULL` column without a default | the same, as `pg_dump` writes an identity column, with `SEQUENCE NAME` (`AlterTableIdentityTest`, `PostgreSQLDumpWithIdentityTest`). `SEQUENCE NAME` in `CREATE TABLE` or `ADD COLUMN` is `0A000` |
| `INSERT ... OVERRIDING { SYSTEM \| USER } VALUE` | stores the value of an identity column, or takes the next one | the same. The record id `rid` takes no value under `OVERRIDING SYSTEM VALUE` (`428C9`). With `USER`, a query of `INSERT ... SELECT` is evaluated also in the columns that are not used |
| Permissions | `USAGE` on the sequence of a `serial` column | an ArcadeDB user whose permissions are set for each type needs to read and update `_postgresql_sequences` to insert |
| A dropped table | drops its sequences | `DROP TYPE` in `sql` leaves the counter record; a table made again counts from 1 |

## Embedded documents

A property declared `EMBEDDED OF address`, `LIST OF address`, or `MAP OF address`, for a document type `address`, is a `jsonb` column. `CREATE TABLE` does not declare one; use ArcadeDB `sql`.

```sql
INSERT INTO person (name, home) VALUES ('Fay', '{"city": "Delft", "zip": "1000AA"}');
SELECT home FROM person WHERE name = 'Fay';
```

| area | `jsonb` in PostgreSQL | `postgresql` |
| --- | --- | --- |
| What is stored | the JSON | an embedded document of the type for the object, for each element of the array (`LIST`), or for each value of the object (`MAP`), which `sql` and openCypher read as such |
| Reading | the JSON | the object, without `@type` and `@cat`. A document of a subtype, which only another language writes, keeps both keys |
| What can be written | any JSON | an object that reads back as written. Refused with `0A000`: a value that the type converts to another one (a number for a text property, `"2026-1-5"` for a date), a `null` in place of a document in an array or a map, and the keys `@type` and `@cat` |
| Constraints | `CHECK` | those of the document type hold, so a missing `MANDATORY` property is `23502` |
| Not written | | an `EMBEDDED` property with no declared type, and a collection of links (`0A000`) |

## `CREATE INDEX`

```sql
CREATE UNIQUE INDEX ON person (id);
CREATE INDEX ON memory USING hnsw (embedding vector_l2_ops);
```

Every refusal below is `0A000`.

| area | PostgreSQL and pgvector | `postgresql` |
| --- | --- | --- |
| Methods | `btree`, `hash`, `gin`, `gist`, `brin`, `hnsw`, `ivfflat` and more | the default and `btree` make the tree index of the engine, `hnsw` an `LSM_VECTOR` index. `gin` over `jsonb` columns, with `jsonb_ops` or `jsonb_path_ops`, is accepted and **no index is built**: answers are the same, and a query on the column scans every row. The catalog (`pg_indexes`, `pg_get_indexdef`, `pg_index`) shows it as written, and `DROP INDEX`, `DROP COLUMN`, and `RENAME COLUMN` follow it (fork issue [#411](https://github.com/humemai/arcadedb/issues/411)). `gin` over another type gives PostgreSQL's `42704` or `42804`, and over an array, which PostgreSQL indexes, `0A000`; `UNIQUE` and `DESC` are PostgreSQL's `0A000`. Every other method is refused |
| Operator classes of `hnsw` | one per type and distance | `vector_l2_ops`, `vector_cosine_ops`, `vector_ip_ops`; others are refused |
| Dimensions of an `hnsw` index | from the column | from a column declared `vector(n)`; a column without is refused |
| `WITH (m = ..., ef_construction = ...)` | `m` neighbours per node on an upper layer, `2 * m` on the base layer | `ef_construction` is the beam width of the engine; its graph degree is one number for every layer, set to `2 * m`. Other parameters are refused |
| An index on `source_id`, `target_id`, or a record id | an index | only the name is recorded, because the engine reaches the edges of a vertex without one; a unique one is refused unless the columns are unique already |
| Several indexes over the same columns | each is an index | one index of the engine serves them, and the catalog lists it once, under the first name; a unique one over columns with an index that is not unique, and a second vector index over a column, are refused |
| The name of an index | in `pg_indexes` | the same: `pg_indexes`, `pg_class`, `pg_get_indexdef`, `\d`, and a `regclass` cast show the name that `CREATE INDEX` gave, and the name of the engine's index stays internal. An index that no `CREATE INDEX` of the language names, one that `sql` made, shows the engine's name, such as `store[expires_at]` (fork issue [#424](https://github.com/humemai/arcadedb/issues/424)) |
| What it takes | expressions, `WHERE`, `INCLUDE`, `DESC`, `NULLS`, `COLLATE`, `CONCURRENTLY`, `TABLESPACE` | plain columns, with `INCLUDE` ([no effect](#options-that-have-no-effect)), `ASC` or `DESC`, `COLLATE "C"`, `"POSIX"`, `ucs_basic`, or `"default"`, `CONCURRENTLY`, and a `WHERE` condition, below. Expressions, `NULLS FIRST` or `LAST`, `NULLS NOT DISTINCT`, another collation, and `TABLESPACE` are refused; for an expression, keep its value in a column of its own and index that column |
| `CONCURRENTLY` | builds the index without blocking writes; `25001` in a transaction block | builds the index as without it. `25001` with PostgreSQL's message in a transaction block, in a simple query message with several statements, after a write before the same `Sync`, and when statements follow it before the `Sync`. PostgreSQL runs one that comes first before a `Sync` (a JDBC statement string, a pipeline); the language refuses it, as it does `DROP`. One that follows only reads before the same `Sync` runs, where PostgreSQL answers `25001` (`PostgreSQLCreateIndexOptionsTest`, fork issue [#380](https://github.com/humemai/arcadedb/issues/380)) |
| `ASC` and `DESC` | the order the index keeps | the engine keeps one order and reads it both ways, so `ORDER BY` answers the same. `pg_indexes`, `pg_get_indexdef`, and `indoption` show the column as written. `hnsw` refuses both, as pgvector does (`0A000`) |
| `WHERE` (a partial index) | indexes the rows that meet the condition | A **unique** index holds its key over those rows only, as PostgreSQL does (see below the table). Without `UNIQUE`, **the engine indexes every row**, which answers every query the same. The condition is checked as PostgreSQL checks it: its columns exist (`42703`), it is a boolean (`42804`), it has no aggregate (`42803`), window function (`42P20`), or subquery (`0A000`), and every function is immutable (`42P17`, so `now()` and `CURRENT_DATE` are refused). The catalog shows it as PostgreSQL writes it back where it can, as written otherwise: in `pg_get_indexdef`, and in `pg_get_expr(indpred, indrelid)`, which SQLAlchemy reflects as `postgresql_where`. `pg_index.indpred` holds that text, not PostgreSQL's node tree. Refused for `hnsw` |
| Operator classes of a tree index | one per type, and `text_pattern_ops` and the like for `LIKE 'a%'` | `text_pattern_ops` and `varchar_pattern_ops` over `text` and `varchar` build the tree index; over another type they are `42804`, as in PostgreSQL. Other operator classes are refused |
| Keys | any type with an operator class | tree indexes over `bool`, the number types, `text`, `varchar`, `char(n)`, `date`, and `timestamp` |
| `pg_opclass` and `pg_index.indclass` | the operator classes, and the class of each key column | `pg_opclass` lists the 177 classes of PostgreSQL 18.7, and `pg_am` lists `spgist`, which some of them name. `indclass` is 0 for every column, so SQLAlchemy reflects no `postgresql_ops` for a column declared with `text_pattern_ops` (fork issue [#247](https://github.com/humemai/arcadedb/issues/247)) |
| `pg_stat_user_tables`, `pg_statio_user_tables`, `pg_stat_user_indexes`, `pg_statio_user_indexes`, `pg_stat_database`, `pg_stat_database_conflicts`, `pg_stat_bgwriter`, `pg_stat_archiver` | counters of the server since they were last reset | the same columns, with a row for each table, index, database, or server. The server keeps none of these counters for them, so **every counter and time is NULL**, not 0; only `n_live_tup` has a value, the number of records of the table. `pg_stat_database` has no row for the shared objects (fork issue [#946](https://github.com/humemai/arcadedb/issues/946)) |
| `pg_extension` | `plpgsql` in every database, and `vector` once `CREATE EXTENSION vector` made it | `vector` alone, in `public`, relocatable, version `0.8.7` (pgvector's on the `pgvector/pgvector:pg18` image the tests compare with), as the language has it built in. `plpgsql` is not listed, because it names a language that the language does not have (`DO` is refused). So `SELECT extname FROM pg_extension` answers `vector` where PostgreSQL answers `plpgsql`, and a test for `vector` finds it before any `CREATE EXTENSION` (fork issue [#247](https://github.com/humemai/arcadedb/issues/247), decided). Another language refuses `pg_extension` with `0A000` |
| Transactions | a rollback takes the index back, and nobody else sees it before the commit | On an existing table, a rollback removes the new index, including in an explicit transaction, a simple query with several statements, or a run of messages before one `Sync`. Other sessions can see the index and are subject to its uniqueness checks before commit. On a new table the index goes with the table under the rules of [`CREATE TABLE`](#create-table). A table that another session has written stays with its indexes. See `PostgreSQLCreateTableInBlockTest` and fork issues [#293](https://github.com/humemai/arcadedb/issues/293) and [#1007](https://github.com/humemai/arcadedb/issues/1007). |

While an index build runs, even in autocommit, a competing build or schema change that could reuse the physical index fails immediately with `55P03`. This includes builds on an ancestor or descendant table. After a successful build or rename in a transaction, the restriction lasts until the transaction settles. It covers changing the table or its indexes and adding a foreign key that references the table. `CREATE INDEX IF NOT EXISTS` skips a committed relation name but refuses an index name that another transaction has created with `CREATE INDEX` and has yet to commit. This check does not cover a constraint name added by `ALTER TABLE`. Rolling back to a savepoint releases the names acquired after it.

The same restriction applies during `ALTER TABLE` and until its schema changes commit or roll back. An index created by another session could otherwise disappear when the first session restores the old constraints or index names.

On a high availability cluster, run `CREATE INDEX` on an existing table outside the transaction on the leader. A leader change can replace the schema objects needed for rollback, so an explicit transaction still gets `0A000` for a new index or an additional name. `IF NOT EXISTS` can still skip an index already committed on that table.

Like `ALTER TABLE`, the index change is written to the schema immediately. Its undo lives in memory. A server crash or a sweep of an abandoned Java transaction can leave the index in place. Check the index definition before retrying the migration. An ordinary `ROLLBACK` and `ROLLBACK TO` run the undo.

A physical index build waits for the asynchronous workers to finish. Run it synchronously. An asynchronous worker can assign another name to an existing index, but a build that would wait for that same worker returns `0A000` without retrying.

If a failed `ALTER TABLE` needs to restore an index after a Java transaction ends, even that transaction and its nested transactions must wait to build another index on the table. Finish the transaction first, then retry the build.

A new unique index on an existing table checks committed rows first. Commit changes to that table before building the index, including inserts sent in the same JDBC batch. Under a savepoint, a physical build also requires that there are no pending writes on the table and no pending index entries on other tables. Both refusals return `0A000`. Another name for an existing unique index needs no build.

A nested Java transaction cannot build an index on a table with uncommitted writes in an enclosing transaction. This returns `0A000` even for a newly created table because the nested build cannot see those rows. Build the index before writing rows or after committing them.

Commit a new unique index on an existing table before using it as the target of a foreign key or a link endpoint. Until then, `CREATE TABLE` and `ALTER TABLE` reject that dependency with `55P03`. Another session can insert into a new table before commit. If that table survives rollback, its references must still work. You can still create the parent table, its index, and the child table in one transaction. An independent nested Java transaction that commits rows to a table also keeps the schema changes those rows were committed under, including new indexes.

A unique index with a `WHERE` (fork issue [#978](https://github.com/humemai/arcadedb/issues/978), `PostgreSQLUniquePartialTest`) is kept by writes of every language, and `ON CONFLICT (columns) WHERE condition` finds it. It differs from PostgreSQL in these ways:

- `SELECT`, `UPDATE`, and `DELETE` read it when the `WHERE` has `=` on every column of the key and repeats every part of the condition that is joined with `AND`, as in `WHERE email = $1 AND deleted_at IS NULL`. `EXPLAIN` shows `FETCH FROM INDEX account[email] (email = key) of the index WHERE ...`. No statement reads it for a key with a `numeric`, `boolean`, `real`, or `double precision` column, or on a table with subtables without `ONLY`. PostgreSQL also reads it when it can derive the condition from the statement, and for a range or a part of the key; the language reads the table or another index then, and answers the same. A parameter in place of a constant of the condition (`state = $1`) does not count, as in a generic plan of PostgreSQL.
- `ON CONFLICT` takes it only when the `WHERE` of the statement repeats every part of the condition that is joined with `AND` (else `42P10`). PostgreSQL also proves other implications, such as `x > 5` for `x > 0`.
- `ALTER TABLE ... RENAME COLUMN` of a column that the condition reads is `0A000`: drop the index, rename, and create it again.
- A condition that writes a column with the table name is `0A000`: write the column alone.
- In a cluster with a node that does not know such an index, `CREATE UNIQUE INDEX ... WHERE` is refused until every node is upgraded. A build without this rule that opens the database ignores the condition: do not open a database that has such an index with an older build.

## Options that have no effect

Fork issue [#966](https://github.com/humemai/arcadedb/issues/966), `StorageOptionsTest`. In PostgreSQL 18 these change no answer of a query, and the language takes them so that a schema written for PostgreSQL loads. An option or a value that PostgreSQL does not take is refused with its SQLSTATE and message.

| Statement | PostgreSQL | postgresql language |
|---|---|---|
| `INCLUDE (columns)` of `CREATE INDEX` | the index holds the columns too, so a query can read them from it | **no effect**: the columns have to exist (`42703`), and the catalog does not list them. Dropping one keeps the index, where PostgreSQL drops it. `INCLUDE` in a constraint of a table is refused |
| `WITH (...)` of `CREATE TABLE`, `SET (...)` and `RESET (...)` of `ALTER TABLE` | how the rows are stored and vacuumed | **no effect**: not kept, and `reloptions` of `pg_class` does not show them |
| `WITH (...)` of a `btree` or `gin` index: `fillfactor`, `deduplicate_items`, `fastupdate`, `gin_pending_list_limit` | how the index is stored | **no effect** |
| `ALTER TABLE ... ALTER COLUMN ... SET STATISTICS` | how much `ANALYZE` samples for the planner | **no effect**: the column has to exist. A target above 10000 is taken without the warning of PostgreSQL |

## `CREATE VIEW`

Fork issue [#491](https://github.com/humemai/arcadedb/issues/491), `PostgreSQLCreateViewTest` (against PostgreSQL 18) and `CreateViewTest`.

```sql
CREATE VIEW paid_orders AS SELECT id, customer_id, total FROM orders WHERE status = 'paid';
CREATE OR REPLACE VIEW paid_orders AS SELECT id, customer_id, total, status FROM orders WHERE status = 'paid';
DROP VIEW IF EXISTS paid_orders;
```

A view is a plain view: a stored query that reads like a table, and no copy of its rows. The query is planned when the view is made, so a name that does not exist is an error of `CREATE VIEW`, and the text is kept in the schema (the custom values of the hidden type `_postgresql_views`, which holds no record), so it is there after a restart, and it goes with the schema.

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| A write to a view | runs for a simple view (one table, no `GROUP BY`, no `DISTINCT`, no aggregate) | `55000` for every view, with the hint to write to the table that the view reads |
| `TEMPORARY`, `RECURSIVE`, `WITH (options)`, `WITH CHECK OPTION` | allowed | `0A000` with a hint |
| `MATERIALIZED` | `CREATE MATERIALIZED VIEW` | `0A000`; the `sql` language has `CREATE MATERIALIZED VIEW` |
| `ALTER VIEW ... RENAME TO` | the views that read it follow | runs, `0A000` when another view reads it: a view is kept as the text of its query (fork issue [#960](https://github.com/humemai/arcadedb/issues/960)) |
| `ALTER TABLE ... RENAME TO` of a table that a view reads | the view follows | `0A000` (fork issue [#961](https://github.com/humemai/arcadedb/issues/961)) |
| `ALTER INDEX ... RENAME TO` | any index | an index that `CREATE INDEX` named, the index of a key (its constraint is renamed too), a table, or a view; another relation is `0A000` |
| Columns of `SELECT *` | fixed when the view is made | the names and types are kept, and a column that the table gains later is not shown. For a type that `sql` or openCypher made, or added properties to, whose new columns are ordered by name, the `*` is written into the view as the columns it stands for (fork issue [#1080](https://github.com/humemai/arcadedb/issues/1080)). A column that the table loses is an error at the read (`42703`, or `55000` with the hint to drop the view and make it again); PostgreSQL refuses the `DROP COLUMN` (`2BP01`) |
| `DROP TABLE` of a table that a view reads | `2BP01` without `CASCADE`, which drops the view | the same. Inside a transaction block `DROP TABLE` of a table that a view reads is refused, as for a table with a foreign key |
| `DROP VIEW` of a view that another view reads | `2BP01` without `CASCADE`, which drops the reader | the same |
| A transaction block | `CREATE VIEW` and `DROP VIEW` follow the transaction | the same: a rollback takes back a new view, a replaced one, and a dropped one |
| `information_schema.views`, `pg_views` | list the view, with the query as it is parsed back | list it, with the text as it was written, followed by `;` |
| `information_schema.tables`, `.columns` | the view, `table_type` `VIEW` | the same; `character_maximum_length` and the numeric precision of a view column are not filled in |
| `pg_get_viewdef` under a `search_path` without `public` (as `pg_dump` sets it) | the names in the query are qualified | `0A000`: the query is kept as written, and its names without a schema would read other tables there (fork issue [#991](https://github.com/humemai/arcadedb/issues/991)) |
| `restrict_nonsystem_relation_kind` with `view` | a query of a view is `55000` | the same; `foreign-table` changes nothing, as there is none |
| `SET TRANSACTION READ ONLY` in a block | the block refuses writes | the same, as for `BEGIN READ ONLY`; `SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY` stays `0A000` |
| `pg_init_privs` | the initial privileges of system objects | no row: nothing here has an ACL |
| `pg_class`, `pg_attribute` | a row of kind `v` | no row: `psql` `\dv` and the view listing of an ORM's inspector do not show the view yet |
| `ALTER TABLE`, `TRUNCATE`, `CREATE INDEX` on a view | `42809` | the same |
| The other languages | a view is a relation | `sql`, openCypher, and the Java API do not see a view: it is no type, so `SELECT FROM paid_orders` in `sql` is an error, and a record cannot be written to it. They see the hidden type `_postgresql_views` in the schema, with no record |
| A view that reads itself, a name that a table has | `42P16`, `42P07` | the same |
| `ALTER VIEW`, `COMMENT ON COLUMN` of a view, `GRANT` on a view | allowed | `0A000`, except [`OWNER TO`](#alter-table), which is ignored |
| The notice of `IF EXISTS` | `NOTICE: view "v" does not exist, skipping` | no notice |

## `CREATE TYPE ... AS ENUM`

Fork issue [#492](https://github.com/humemai/arcadedb/issues/492), `PostgreSQLEnumTypeTest` (against PostgreSQL 18) and `EnumTypeTest`.

```sql
CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy');
ALTER TYPE mood ADD VALUE 'elated' AFTER 'happy';
ALTER TYPE mood ADD VALUE IF NOT EXISTS 'angry' BEFORE 'sad';
ALTER TYPE mood RENAME VALUE 'ok' TO 'fine';
DROP TYPE IF EXISTS mood;
```

An enum type is a list of labels in a fixed order. It is kept in the schema as the custom values of the hidden type `_postgresql_types`, which holds no record, so it is there after a restart and goes with the schema. The order is the position in that list, so `ADD VALUE ... BEFORE | AFTER` is an insert into it. A column can take the type ([below](#a-column-of-an-enum-type)), and its values compare and sort in the order of the labels ([below](#comparison-and-order-of-an-enum)).

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| A name that a type, a table, or a view has | `42710` for `CREATE TYPE`, and for `CREATE TABLE` or `CREATE VIEW` of the name of a type | the same |
| Two equal labels in `CREATE TYPE` | `23505` | the same |
| A label of more than 63 bytes | `42602` | the same |
| `ADD VALUE` of a label that is there | `42710`, skipped with `IF NOT EXISTS` | the same |
| `BEFORE` or `AFTER` a label that is not there, `RENAME VALUE` of one | `22023` | the same |
| `RENAME VALUE` to a label that is there | `42710` | the same |
| `ALTER TYPE` or `DROP TYPE` of a type that is not there | `42704`, `DROP TYPE IF EXISTS` skips it | the same |
| `ALTER TYPE` of a table, `DROP TYPE` of a table or a view | `42809`, `2BP01` | the same |
| `pg_type` | a row of kind `e` for each type, and one for the array of it | the same, in `public`, and the row types of tables and views have their array types too (fork issue [#952](https://github.com/humemai/arcadedb/issues/952)). A column of an enum array type is not supported; [values](#comparison-and-order-of-an-enum) of one are (fork issue [#999](https://github.com/humemai/arcadedb/issues/999)) |
| `pg_enum` | a row for each label, `enumsortorder` a real number that takes fractions when a label is put in between | a row for each label, `enumsortorder` the position, `1` to `n`, which changes when a label is put in between. Read the order, not the number |
| A transaction block | the change follows the transaction. A label that the block added cannot be used before the commit (`55P04`) | the change follows the transaction, a rollback takes it back. A label that the block added can be used at once, which PostgreSQL refuses |
| `CREATE TYPE ... AS (...)`, `AS RANGE`, a shell type, `ALTER TYPE ... RENAME TO`, `SET SCHEMA`, `ADD ATTRIBUTE` | allowed | `0A000` with a hint: write `CREATE TYPE name AS ENUM`, or declare the column `jsonb`; `ALTER TYPE` adds and renames labels, and for any other change the type is dropped and made again |
| A type in a schema other than `public` | allowed | `3F000` for a schema that is not there, as for a table |
| The other languages | | `sql`, openCypher, and the Java API do not see an enum type. They see the hidden type `_postgresql_types` in the schema, with no record |

### A column of an enum type

`PostgreSQLEnumColumnTest` (against PostgreSQL 18) and `EnumColumnTest`. The order and the comparison are in [the next section](#comparison-and-order-of-an-enum).

```sql
CREATE TABLE person (id int PRIMARY KEY, m mood NOT NULL DEFAULT 'ok');
ALTER TABLE person ADD COLUMN n mood;
INSERT INTO person (id, m) VALUES (1, 'sad'), (2, 'happy'::mood);
SELECT id, m::text FROM person;
```

The record holds the label as a `STRING` property, with a regular expression of the labels that the engine checks for every language, and a custom value that names the type. A write of the `sql` language or of the Java API with a label that the type has is a value of the column, and one with another label is refused by the engine. `ADD VALUE` changes the expression of the columns that use the type, and `RENAME VALUE` rewrites the rows that hold the label, in the same transaction.

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| A label that the type has not, in `INSERT`, `UPDATE`, a `DEFAULT`, or a cast `'x'::mood` | `22P02` | the same |
| A value of another type in a column of the type (an integer, `text`, another enum type) | `42804` | the same |
| A value that a query gives: `INSERT ... SELECT`, `CREATE TABLE ... AS`, `UPDATE ... FROM`, `MERGE`, a `RETURNING` list that a `WITH` reads | keeps its enum type, so another enum type is `42804` | the same (fork issue [#1015](https://github.com/humemai/arcadedb/issues/1015)) |
| `1::mood`, a cast from another enum type | `42846` | the same |
| `'x'::text::mood`, a parameter | reads the label | the same |
| `DROP TYPE` of a type that a column uses | `2BP01`, with the columns in the detail | the same |
| `DROP TYPE ... CASCADE` | drops the columns that use the type | `0A000` with a hint: drop the table or the column first |
| A column of `mood[]` | allowed | `0A000` with a hint: use a column of `text[]` |
| `ALTER COLUMN ... TYPE` to or from an enum type | allowed | `0A000` with a hint: add a column of the new type, copy with `UPDATE`, drop the old column |
| `information_schema.columns` | `data_type` is `USER-DEFINED`, `udt_name` the type | the same |
| `pg_attribute`, `format_type` | the OID and the name of the type | the same |
| The type of a result column on the wire | the OID of the enum type | `varchar`: the OID of an enum type is not one that a client can look up by name, and a client reads the label as text |
| A type that PostgreSQL has not (`CREATE TABLE u (m nope)`) | `42704` | `0A000`: the language cannot tell a typo from a PostgreSQL type that it lacks. The hint says `CREATE TYPE nope AS ENUM (...)` |
| A bare label as the operand of a function, `coalesce(m, 'ok')`, `CASE` | the label is read as the type | refused with a hint: write `'ok'::mood` |
| The other languages | | `sql` sees a `STRING` property with the labels as its regular expression |

### Comparison and order of an enum

**Upgrading a prototype database.** Earlier builds treated enum array elements as text. For views or stored expressions that need text, cast the subscript to `text`. Otherwise a view using `upper` can fail when read, and `CREATE OR REPLACE VIEW` can reject a changed result type. To use declaration order, recheck existing rows against affected constraints, recompute stored generated columns, and rebuild affected partial indexes before accepting writes.

For **any array type**, a cast around a subscript can change the default column name. Preserve names used by views and clients with explicit aliases, including inside subqueries, for example `('{sad,ok}'::mood[])[1]::text AS mood` or `('{1,2}'::int[])[1]::text AS int4`.

`PostgreSQLEnumOrderTest` (against PostgreSQL 18), the differential groups `enums` and `enumorder`, and `EnumColumnTest`.

```sql
SELECT id FROM person WHERE m > 'ok' ORDER BY m DESC;
SELECT m, count(*) FROM person GROUP BY m ORDER BY m;
SELECT min(m), max(m) FROM person;
CREATE INDEX person_m ON person (m);
```

The value that a scan returns is read with its position in the type as the type has it now, so `ADD VALUE ... BEFORE` and `RENAME VALUE` change the order of the rows at once and a row is not rewritten for it. Rows that hold `'ok'` and `'happy'` are ordered by the position of the label in the type (`sad`, `ok`, `happy`), not by the label as text (`happy`, `ok`, `sad`). The index on an enum column answers `=`; a range is read from the rows, so the order of the labels as text, which is the order of the index, is never the answer.

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| `=`, `<>`, `<`, `<=`, `>`, `>=`, `IN`, `BETWEEN`, `IS DISTINCT FROM` with an enum column and a string constant, a parameter, or another column of the type | in the order of the type | the same |
| `ORDER BY` an enum column, `ASC`, `DESC`, `NULLS FIRST`, `NULLS LAST`, with a window | in the order of the type | the same |
| `min`, `max`, `greatest`, `least`, `GROUP BY`, `DISTINCT`, `UNION` | in the order of the type | the same |
| A label that the type has not as the operand (`m = 'angry'`) | `22P02` | the same |
| An enum column and a number, `text`, or another enum type (`m = 1`, `m = 'ok'::text`) | `42883` | the same |
| A bare string as the branch of `coalesce` or `CASE` next to an enum column | read as the type | `0A000` with a hint: write `'ok'::mood` |
| An array of labels, such as `'{sad,ok}'::mood[]` | allowed | Supports subscripts, `= ANY`, `<> ALL`, `cardinality`, `array_length`, `unnest`, and casts to `text` or `text[]`. A result column is `text[]` on the wire. |
| Binding enum labels | Uses the enum type OID | In embedded queries cast Java strings and lists explicitly with `$1::mood` and `$2::mood[]`. The wire protocol can report OID 0 (unspecified) for inferred enum parameters. |
| Comparing elements or arrays of the same enum type | declaration order | The same for labels and arrays of one or two dimensions. Equal sequences of labels are ordered by array shape. |
| An array made from enum values (`ARRAY[m]`, `array_agg(m)`) | allowed | Keeps the enum type. For `CREATE TABLE AS`, cast the result to `text[]` because enum array columns are unsupported. |
| `UNIQUE` and `PRIMARY KEY` over an enum column | allowed | the same |
| `FOREIGN KEY` over an enum column | allowed | `0A000` with a hint: use a text column |
| [`COPY`](#copy) | allowed | the same |

## `COPY`

```sql
COPY person (id, name) TO STDOUT;
COPY (SELECT id, name FROM person ORDER BY id) TO STDOUT WITH (FORMAT csv, HEADER);
COPY person FROM STDIN WITH (FORMAT csv, HEADER MATCH);
```

`COPY ... TO STDOUT` and `COPY ... FROM STDIN` run in the text and the CSV format, with the older spelling without parentheses too, over both protocols, so `\copy` of `psql`, `copy()` of psycopg, `CopyManager` of pgjdbc, and the data of a `pg_dump` file work (`PostgreSQLCopyTest`, against PostgreSQL 18). A value is written in the text that an answer has, and is read as a string constant of `INSERT ... VALUES` is, so types, defaults, identity columns, constraints, foreign keys, and permissions are those of an `INSERT`. Without a column list, the record id `rid` is left out both ways. An error names the line, and a load that fails or that the client gives up keeps no row. The rows of a load go to the transaction one by one and are not held as text. `pgbench -i` runs with all its default steps, and so do the built-in scripts of `pgbench`. Transactions that change the same rows do not wait for each other, so some of them fail with `40001` at `COMMIT`: run `pgbench` with `--max-tries` when it has several clients.

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| The `binary` format | allowed | `0A000` with a hint |
| A file of the server, `PROGRAM` | for a superuser and some roles | `0A000` |
| `FROM ... WHERE`, `ON_ERROR ignore`, `DEFAULT`, `REJECT_LIMIT` | allowed | `0A000` |
| `FROM` on a replica | a replica is read only | `0A000`: connect to the leader, because a replica would send each row to the leader and the leader would commit it by itself |
| The order of the rows of `COPY table TO` | not defined; a new table gives them as written | not defined; a table has several buckets, so they are often not in the order of writing |
| `COPY view TO STDOUT` | `42809` | reads the view |
| `COPY view FROM STDIN` | `42809` | `55000`, as `INSERT` |
| `FROM` without a column list | needs `INSERT` | needs `INSERT` and `SELECT` |
| A foreign key | checked at the end of the statement, so a row may refer to a later row of the same data | checked at each row, so write the row referred to first. The error names the line. A key that waits for the `COMMIT` (`DEFERRABLE INITIALLY DEFERRED`) is checked there in both, so its parents may be loaded later in the same block |
| The `CONTEXT` of a value that cannot be read | the line and the column | the line and its text |
| The size of a load | the rows are written as they come | the transaction holds the rows in memory until it commits: a load of 1,000,000 rows of about 19 bytes held about 0.7 GB of heap, and about 0.95 GB into a table with a primary key, so a large file is better loaded in parts |

## `CREATE EXTENSION`

```sql
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pgcrypto;
```

What these two bring is built in (the `vector` type, its distance operators and indexes, and `gen_random_uuid()`), so the statement runs and changes nothing. It runs in a transaction block too.

| area | PostgreSQL | `postgresql` |
| --- | --- | --- |
| Extensions | any installed one | `vector` and `pgcrypto`; every other name is `0A000`. No other function of `pgcrypto` runs |
| Without `IF NOT EXISTS` | installs the extension, `42710` when it is there | `0A000`: write `IF NOT EXISTS` |
| Options | `SCHEMA`, `VERSION`, `CASCADE` | `SCHEMA public` only; the rest is `0A000` |
| The notice for an extension that is there | `NOTICE: extension "vector" already exists, skipping` | no notice |
| `pg_extension` | lists the installed extensions | not changed by the statement |
| What `vector` brings | pgvector 0.8.7: the types `vector`, `halfvec`, `sparsevec`, and `bit` vectors, the operators `<->`, `<#>`, `<=>`, `<+>`, `<~>`, and `<%>`, functions such as `l2_distance` and `vector_dims`, and `hnsw` and `ivfflat` indexes | the type `vector` and `vector(n)`, the operators `<->`, `<#>`, and `<=>`, and `hnsw` indexes with `vector_l2_ops`, `vector_cosine_ops`, and `vector_ip_ops` (see `CREATE INDEX`). `halfvec`, `sparsevec`, `bit` vectors, `<+>`, `<~>`, `<%>`, and `ivfflat` are not there, and of pgvector's functions only `l2_distance`, `cosine_distance`, `inner_product`, `l1_distance`, and `avg` and `sum` of a `vector` are (fork issue [#852](https://github.com/humemai/arcadedb/issues/852); `vector_dims` is `42883`), although `pg_extension` names version `0.8.7`, the number tools read to choose what they use (fork issue [#247](https://github.com/humemai/arcadedb/issues/247), decided) |

## Time series types

Fork issue [#36](https://github.com/humemai/arcadedb/issues/36), `TimeSeriesTableTest`. A time series type is a table of the language: the catalog lists it with its `TIMESTAMP` column (`timestamp without time zone`), its `TAGS` and its `FIELDS`, and `SELECT` reads its samples, with `WHERE`, `GROUP BY`, `date_trunc`, and joins as for any table. It has no `rid`, because a sample is no record.

| | PostgreSQL | here |
| --- | --- | --- |
| Timestamp precision | microseconds | microseconds: a type that stores finer digits (nanoseconds) shows them truncated (decided on issue #36) |
| `SELECT` | any plan | the engine reads less for the comparisons that the `WHERE` clause joins by `AND` with a value known when the table is read: a time range on the timestamp (`=`, `<`, `<=`, `>`, `>=`, `BETWEEN`, with a `timestamp` or a `date`), an equality of a text tag, and a range of a `DOUBLE`, `LONG`, `INTEGER`, `SHORT`, or `BYTE` field (of a `DOUBLE` only with an upper bound) (`TimeSeriesPushdownTest`). Anything else reads the whole series and filters it, among them a bound from `now()` or of type `timestamptz`, `IN`, and `OR`. `GROUP BY` does not use the engine's bucket aggregation |
| A value that was not written | `NULL` | `NULL`. The engine keeps no null for a `DOUBLE`, a `FLOAT`, or text: it holds `NaN` or the empty text, so a `NaN` or an empty text that was written reads as `NULL` too, and `IS NULL` finds it. The catalog shows a text, `DOUBLE`, or `FLOAT` column as nullable, also one declared `NOTNULL`. The `sql` language reads a stored empty text as it is (fork issue [#1070](https://github.com/humemai/arcadedb/issues/1070)) |
| `INSERT`, `UPDATE`, `DELETE` | write | refused (`0A000`) with a hint: write samples with the `sql` language (`INSERT INTO name SET ...`) or the line protocol |

## Errors

A very long expression, such as a condition of a few thousand `OR`s, is computed over the PostgreSQL protocol, as PostgreSQL computes it. One that is too deep for the server is `54001 stack depth limit exceeded`, and the session goes on (fork issue [#998](https://github.com/humemai/arcadedb/issues/998)). PostgreSQL sets that limit with `max_stack_depth`; here it is the stack of the session's thread, and a statement whose parentheses, brackets, and `CASE`s are nested more than 1,000 deep, or that has more than 1,000 set operations, is refused before it is read, where PostgreSQL may run it.

Read the hint. It is sent in the protocol's hint field, which `psql` and drivers show on its own line, and over other protocols it ends the message after `. Hint: `. Every `0A000` has one: what to write instead, or a text that starts with "There is no way to write this in the postgresql language yet". A hint that names a statement of another language ends with it, from `{sql}` or `{opencypher}` on, so that the statement can be sent as it is.

On a replica of a high availability cluster, a write that the replica sends to the leader and the leader refuses reaches the client with the SQLSTATE, the message, and the hint that a client of the leader reads (`PostgresFollowerForwardingIT`, fork issue [#344](https://github.com/humemai/arcadedb/issues/344)). A write conflict (`40001`) can carry another message.

| statement | SQLSTATE | hint |
| --- | --- | --- |
| `SELECT n FROM t FOR READ ONLY` | `0A000` | Leave FOR READ ONLY out: it does nothing |
| `JOIN knows k ON k.source_id = p.id` | `42883` | k.source_id holds record ids, which are text such as '#12:3', not the values of p.id: join on p.rid. A cast will not match them |
| `SELECT v FROM acc LIMIT 1, 2` | `42601`, as PostgreSQL | Use separate LIMIT and OFFSET clauses: LIMIT 1, 2 is LIMIT 2 OFFSET 1 |

## Functions

Each function below gives PostgreSQL 18's answers, in a side-by-side test against a PostgreSQL 18 server, except where a row says otherwise.

| function | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| `format(formatstr [, arg ...])` (fork issue [#242](https://github.com/humemai/arcadedb/issues/242), `PostgreSQLFormatTest`) | `%s`, `%I`, `%L`, `%%`, positional arguments, the flag `-`, widths | the same text: each argument as the output function of its type writes it, `%I` quoted as `quote_ident` quotes (the keywords of PostgreSQL 18 that are not unreserved), `%L` as `quote_literal` quotes, and the errors of a format string with PostgreSQL's codes. `VARIADIC` with an array is `0A000`: pass the values one by one |
| `to_char` of a `date`, a `timestamp`, a `timestamptz`, an `interval`, or a number (fork issue [#242](https://github.com/humemai/arcadedb/issues/242), `PostgreSQLToCharTest` and `PostgreSQLToCharIntervalTest`) | every pattern | the same text for every date pattern, and for the number patterns `9`, `0`, `.`, `D`, `,`, `G`, `S`, `MI`, `PL`, `SG`, and `FM`, with `.` and `,` as in the C locale. The number patterns `PR`, `EEEE`, `RN`, `V`, `L`, `TH`, `B`, `C`, and `SP` are `0A000` with what to write. `TZ` writes the abbreviation of the time zone database of PostgreSQL 18, from the list that `.github/scripts/pg_catalog_list.sh` writes, for the offsets that a named zone has now and from the time they held on: an earlier instant, such as one in Amsterdam in 1930, is `0A000` (write `OF`). An `interval` writes its fields as PostgreSQL does, and the patterns of a calendar date and of a time zone are `22007`, as in PostgreSQL |
| `regexp_replace(source, pattern, replacement [, flags])` and `regexp_replace(source, pattern, replacement, start [, N [, flags]])` (fork issue [#242](https://github.com/humemai/arcadedb/issues/242), `PostgreSQLRegexpReplaceTest`) | every flag | the same text with the flags `g`, `i`, and `c` (`s` and `t` change nothing, as in PostgreSQL), `\1` to `\9`, `\&`, and `\\` in the replacement, and a start position and the number of the match. The pattern reads as `~` reads it: a form that Java reads otherwise and that has no translation is `0A000`. The flags that change how the pattern reads (`x`, `n`, `q`, `b`, `e`, `p`, `w`, and `m`) are `0A000` with what to write; a letter that PostgreSQL does not know is `22023`, as in PostgreSQL |

## `oid`, `regclass`, `regtype`, and `regnamespace`

`to_regclass('public.users')` and `'users'::regclass` find a table, a view, an index that `CREATE INDEX` named, or the sequence of a `serial` column, as PostgreSQL 18 does (`PostgreSQLRegclassTest`, fork issue [#247](https://github.com/humemai/arcadedb/issues/247)). A name that names none is NULL for `to_regclass` and `42P01` for the cast.

A statement that joins a view of `information_schema` with a relation of the catalog answers as PostgreSQL 18 does, with the rows of the language's own view: an ORM reads the formatted type and the default of each column with `information_schema.columns info JOIN pg_attribute att ON att.attname = info.column_name AND att.attrelid = (quote_ident(info.table_schema) || '.' || quote_ident(info.table_name))::regclass LEFT OUTER JOIN pg_attrdef ...` (`PostgreSQLInformationSchemaJoinTest`, fork issue [#247](https://github.com/humemai/arcadedb/issues/247)).

The tables of a run of inner joins (a comma list, `INNER JOIN`, `CROSS JOIN`) are joined in an order the planner chooses, as PostgreSQL does: a table that a condition links to the tables joined so far comes before one that nothing links to them, and among those the one expected to leave the fewest rows (the type counts, the conditions on the table, its unique keys) comes first, the written order on a tie. The answer is the same and so is the order of the columns of `SELECT *`; the order of the rows without `ORDER BY` may differ. `LEFT`, `RIGHT` and `FULL` joins, `LATERAL`, functions in `FROM` and `USING` or `NATURAL` joins stay where they are written. When a key names a vertex and the run has an edge table that can be walked from it, the join starts at that vertex, or at another table when that is expected to cost less (an index lookup that finds a few rows, or a scan when a list names many vertices), and the tables that the walk reaches come next, wherever they are written, also in a join of two tables (`WalkOrderTest`, fork issue [#834](https://github.com/humemai/arcadedb/issues/834)). A join of a table and a `WITH` query or a derived table with a small `LIMIT`, as in `UPDATE job ... FROM next WHERE job.id = next.id`, starts at that query and looks its rows up in the index of the table (`InSubqueryByIndexTest`, fork issue [#947](https://github.com/humemai/arcadedb/issues/947)). A join through an index reads the index that covers the most join columns, a composite one by its first columns that are keys, and the rest of the condition stays a residual (`JoinReorderTest`, fork issue [#682](https://github.com/humemai/arcadedb/issues/682)).

| | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| A value of `regclass`, `regtype`, or `regnamespace` | an OID that prints as the name | the same: it prints as the name, casts to `oid`, `integer`, and `bigint`, and compares as its OID, with the numbers that `pg_class`, `pg_type`, and `pg_namespace` list (`ObjectIdentifierTypeTest`, fork issue [#1011](https://github.com/humemai/arcadedb/issues/1011)). As in PostgreSQL, a literal beside it is read as an `oid`, so `'users'::regclass = 'users'` is `22P02`, and a text beside it has no operator (`42883`) |
| `ORDER BY`, `min`, and `max` of such a value | by the OID | by the name; cast it to `oid` for the order of the OIDs |
| An array of `oid`, `regclass`, `regtype`, or `regnamespace` | a type of its own | `ARRAY['a'::regclass]` is an array of `text`, and `::oid[]` is `0A000` |
| `abs`, `sum`, and `avg` of an `oid` | `42883` | computed as of a `bigint` |
| `regproc` | the OID of a function | `0A000`: the functions of the language have no OIDs |
| A column declared `oid`, `regclass`, `regtype`, `name`, or `regnamespace` | stored | refused |
| `'x'::name` | `name` cut to 63 bytes | cut to 63 bytes at a character boundary, the text value with the type name `name` (OID 19 on the wire); a value of another type is `42846` (fork issue [#560](https://github.com/humemai/arcadedb/issues/560)) |
| A relation of PostgreSQL's catalog (`pg_class`, `information_schema.tables`) | found | `0A000` in a statement of the language. A query that reads the catalog (`FROM pg_class`) finds it |
| `obj_description('users'::regclass)` | the comment | the comment that `COMMENT ON` gave (`CommentTest`, fork issue [#852](https://github.com/humemai/arcadedb/issues/852)) |

## Sizes and comments

| | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| `pg_relation_size('users')`, `pg_table_size` | the main fork; `pg_table_size` adds the free space map, the visibility map, and TOAST | both are the pages of the table's buckets, with the values stored outside the record and the edge lists; the forks `fsm`, `vm`, and `init` are 0, and any other name is `22023`, as in PostgreSQL |
| `pg_indexes_size`, `pg_relation_size('an_index')` | the pages of the indexes | the files of the indexes |
| `pg_database_size(name)` | any database | the files of the database of the session; any other name is `3D000` |
| `pg_size_pretty(5)` | `42725`, not unique | the same; cast it: `5::bigint` |
| `COMMENT ON` | every kind of object | a table, a column, a view, an index that `CREATE INDEX` named, a constraint of a table, and a sequence; `0A000` for any other |

Tests: `RelationSizeTest` and `PostgreSQLCommentAndSizeTest` (fork issue [#852](https://github.com/humemai/arcadedb/issues/852)).

## Missing functions and operators

A call of a function or operator that PostgreSQL 18 has and `postgresql` lacks is `0A000` (not supported). A call that PostgreSQL would not find either keeps PostgreSQL's code, `42883`. The language knows what PostgreSQL has from a [list of its catalog](../engine/src/main/resources/com/arcadedb/query/postgresql/eval/postgresql-18-catalog.tsv) (names and argument types), which [`pg_catalog_list.sh`](../.github/scripts/pg_catalog_list.sh) writes from a PostgreSQL 18.7 server and CI compares with a server again.

| statement | `postgresql` | why |
| --- | --- | --- |
| `SELECT make_time(1, 2, 3)` | `0A000` | PostgreSQL has the function |
| `SELECT substr('a'::bytea, 1, 1)` | `0A000` | the language has `substr` for text only |
| `SELECT 'a'::bytea \|\| 'b'::bytea` | `0A000` | PostgreSQL has the operator |
| `SELECT lower(1)` | `42883` | PostgreSQL has no `lower(integer)` either |
| `SELECT no_such_function(1)` | `42883` | PostgreSQL has no such name |

Limits:

- An extension is not in the list: `vector_dims` of pgvector, which the language lacks, is `42883`.
- The match is simpler than PostgreSQL's. The element type of an array is not compared, and the polymorphic arguments of one call need not agree, so `width_bucket('5'::text, ARRAY[3, 4])` is `0A000` where PostgreSQL answers `42883`.
- The list says only whether PostgreSQL has a candidate. A call that PostgreSQL refuses as ambiguous (`42725`) or for another reason is `0A000` too (from reading the code, not tested).
- The language answers for the first call that it cannot make, whatever PostgreSQL finds later. In `SELECT f1(point(3, 4))` that is `point` (`0A000`), while PostgreSQL answers `42883` for `f1`. `regproc('know')` is `0A000` too, while PostgreSQL has the cast and answers `42883` for the name `know`.
- A function that a script makes with `CREATE FUNCTION`, which is refused, is not in the list, so a later call of it is `42883`.

### Session functions

Older prototype views can declare `current_schemas()` as `text[]` or its elements as `text`. Recreate affected views to adopt `name[]` and `name`. `CREATE OR REPLACE VIEW` rejects a change of column type.

`current_user`, `session_user`, `user`, `current_role`, `current_database()`, `current_catalog`, and `version()` run inside a query too (fork issue [#242](https://github.com/humemai/arcadedb/issues/242), `PostgreSQLSessionFunctionTest`), with the values that the wire answers for them alone.

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| The values | the role, the database, the server | the user of the connection (`root` in the tests), the name of the ArcadeDB database, and `PostgreSQL 18.7 (ArcadeDB ...)` |
| The type | `name` (`text` for `version()`) | `text` |
| `current_database()`, `current_catalog`, `current_schema()`, and `current_schemas()` (`name[]`, stored as `text[]` by `CREATE TABLE AS`) | the name of the database, which `pg_database.datname` and the `*_catalog` columns of `information_schema` hold, and the schemas of the `search_path` | the same, so `WHERE datname = current_database()` and `WHERE table_catalog = current_database()` find their rows (`PostgreSQLCatalogNameFilterTest`, fork issue [#851](https://github.com/humemai/arcadedb/issues/851)) |
| `system_user` | the authentication method and identity | `0A000`: write `current_user` |
| `current_setting(name)` and `current_setting(name, missing_ok)` (fork issue [#247](https://github.com/humemai/arcadedb/issues/247), `PostgreSQLCurrentSettingTest`) | the setting of the session | the same: the value that `SHOW` answers on the connection, read when the statement runs, NULL or `42704` for a name that no setting has. `server_version_num` is `120000` (see Server version). Outside a connection over the PostgreSQL protocol `0A000` |
| `inet_server_addr()` (fork issue [#242](https://github.com/humemai/arcadedb/issues/242), `PostgreSQLInetServerAddrTest`) | the address of the server on the connection, of type `inet` | the same address, written as `inet` writes one host (`127.0.0.1`, `::1`), of type `text`: the language has no `inet` type, so a cast to `text` has no `/32`. NULL outside a connection over the PostgreSQL protocol |

## Choices, open to change

| # | choice | the main alternative |
| ---: | --- | --- |
| 1 | The record id is the column `rid` of every table, and `id` is only a column that the type declares (the primary key when a unique index covers it). The record id of a type without a declared `id` is its primary key, and a type that `sql` or openCypher made lists it in the catalog. It is left out of `*` and of an `INSERT` without a column list, unless the table has no other column (fork issue [#1077](https://github.com/humemai/arcadedb/issues/1077)) | the record id as `id` in a table that declares no `id` |
| 2 | A record id is `text`, such as `#12:3` | a number |
| 3 | `source_id` and `target_id` hold record ids, unless the end declares a unique column of the table at that end, whose value it then shows ([above](#ends-that-refer-to-a-key)) | the key always, which reads the record at the end for each edge row |
| 4 | Edge ends are declared on the edge type: `CREATE EDGE TYPE knows CUSTOM source_table = 'person', target_table = 'person'`. Foreign keys come only from this and from link properties | a schema feature of the engine, or ends inferred from the data |
| 5 | `UPDATE` of an end of an edge deletes the edge and makes another between the new ends in the same transaction, with the same columns; the new edge has another `rid`. An end that is set to the value it has changes nothing, and the edge keeps its `rid` | refuse it, which the first versions did |
| 6 | An unquoted name is folded to lower case, and then one name that differs only in case is accepted (`person` finds `Person`) | lower case only, as PostgreSQL does, with quotes for `Person` |
| 7 | Only declared properties are columns | one more `jsonb` column for the rest |
| 8 | Maps are `jsonb`, lists are arrays | keep ArcadeDB's own type names |
| 9 | A `jsonb` object is stored in the order its keys were written, and a decimal of a `jsonb` value, a scalar too, as a double when a double holds it, so `sql` and openCypher read what was written. In an answer over the PostgreSQL protocol and in a text made from it (`->>`, `::text`), the keys are in PostgreSQL's order. A value that holds a part that is no JSON value, such as a date in a map that `sql` wrote, is sent in the stored order and without spaces. A stored `1.50` reads as `1.5` | sort keys and store decimals, as PostgreSQL does |
| 10 | A record id column is reported as an identity column in `information_schema` and `pg_attribute`, so clients leave it out of an `INSERT`. Unlike an identity column in PostgreSQL, it also has a default in `pg_attrdef`, `arcadedb_record_id()` (`atthasdef` true, a label and not a function a statement can call), so that the SQLAlchemy ORM reads a new key back with `RETURNING`; `column_default` stays `NULL` (fork issue [#137](https://github.com/humemai/arcadedb/issues/137)) | report a plain column, and declare the key in each ORM class |
| 11 | A separate language with its own grammar and evaluator; `sql` is unchanged | extend `sql` |

### Array functions and the text of an array

`string_to_array`, `array_to_string`, `array_length`, `cardinality`, `array_upper`, `array_lower`, `array_append`, `array_prepend`, `array_cat`, `array_remove`, and `array_position` give PostgreSQL 18's answers for arrays of one dimension (fork issue [#242](https://github.com/humemai/arcadedb/issues/242), `PostgreSQLArrayFunctionTest`). A cast of an array to `text` or `varchar` (`tags::text`) writes it as `array_out` does, for one and two dimensions, with its quoting and `NULL` for a null element (fork issue [#417](https://github.com/humemai/arcadedb/issues/417)).

| topic | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| An array of two dimensions in one of these functions | runs | `0A000` |
| An array literal in place of the array (`array_to_string('{a,b}', ',')`) | `42804` | `42804` |

## Conditions on a query in `FROM`

A condition of the outer query on a derived table, a view, or a `WITH` query that is read once moves into that query by the rules of PostgreSQL 18, and is also tested again outside, so it changes what is read and never the answer (`InnerConditionsTest`, `PostgreSQLInnerConditionsAgainstPostgresTest`, fork issue [#990](https://github.com/humemai/arcadedb/issues/990)). These cases read more than PostgreSQL does:

| case | PostgreSQL 18 | `postgresql` |
| --- | --- | --- |
| A condition that can raise an error for a value of a column, as `WHERE s::int = 5`, `WHERE 10 / x > 1`, or `WHERE x + 1 > 5` | moves, and can meet a row that a join of the query would have taken away, which is then an error | stays outside, so it only meets the rows of the query. The functions and casts that never fail are in one list, `NeverFails`, which `PostgreSQLNeverFailsAgainstPostgresTest` runs over the edge values of their types (fork issue [#997](https://github.com/humemai/arcadedb/issues/997)). `extract(year FROM ...)` is not in it, as it is `0A000` for an infinite date; `date_part('year', ...)` and `date_trunc('year', ...)` are. A comparison counts too when it converts the column: a `date` or a `timestamp` beside a `timestamptz` such as `now()`, which the year 9999 can fail. To let that one move, write the other side in the type of the column: `created_at < now()::timestamp` |
| A condition that also reads a column of a query around, or that has `EXISTS` | moves | stays outside |
| A condition with a subquery on a query that has a `WITH` of its own | moves | stays outside |
| A `WHERE` that a null-filled row of a `FULL JOIN` cannot pass | the join becomes a one-sided or an inner join and the condition moves | stays outside |
| A join on an indexed column of a query in `FROM` whose own `WHERE` is answered by another index | the cheaper of the two indexes | the index of the join when it is unique and the other side has at most an eighth of the rows that the `WHERE` finds, or when it has the columns of both; else the index of the `WHERE` |
| A query in `FROM` inside the recursive term of `WITH RECURSIVE` | moves | stays outside |
| A `WITH` in front of a write, or with a write or a locking clause in it | moves into a plain query of it that is read once | stays outside |
| A term of `HAVING` on keys of `GROUP BY` that has a subquery or can raise an error, and every one beside `ROLLUP`, `CUBE`, or `GROUPING SETS` | tested before the grouping, with grouping sets when the key is in all of them | tested after the grouping; write it in `WHERE` |

## Not built yet

| area | state |
| --- | --- |
| Options of `EXPLAIN` | `COSTS`, `VERBOSE`, and `SETTINGS` are taken and change nothing: the plan is this language's own text, without costs. `ANALYZE`, `BUFFERS`, `TIMING`, `WAL`, `SUMMARY`, `MEMORY`, `GENERIC_PLAN`, `SERIALIZE`, and `FORMAT` other than `TEXT` are `0A000`, as `JSON`, `XML`, and `YAML` would need PostgreSQL's plan nodes (fork issue [#964](https://github.com/humemai/arcadedb/issues/964)) |
| `ALTER` other than [`ALTER TABLE` of columns](#alter-table), [`ALTER TYPE` of an enum](#create-type--as-enum), and `ALTER SEQUENCE`, `DROP` other than [`DROP TABLE`, `DROP INDEX`](#drop-table-and-drop-index), [`DROP VIEW`](#create-view), [`DROP TYPE`](#create-type--as-enum), and `DROP SEQUENCE`, and every `CREATE` but `CREATE TABLE`, `CREATE INDEX`, [`CREATE VIEW`](#create-view), [`CREATE TYPE ... AS ENUM`](#create-type--as-enum), `CREATE SEQUENCE`, and `CREATE EXTENSION IF NOT EXISTS` of [what is built in](#create-extension) | refused; use ArcadeDB `sql`. `GRANT` is refused too, and [`COPY`](#copy) runs ([`TRUNCATE`, `VACUUM`, and `ANALYZE`](#truncate-vacuum-and-analyze) run) |
| Types | no `timetz`, `uuid[]`, `timestamptz[]`, `time[]`, `interval[]`, `varchar[]`, `smallint[]`, `json[]`, or `jsonb[]` columns |
| Syntax | a whole-row value such as `(t.*)`, `WITHOUT OVERLAPS`, `COALESCE`, `GREATEST`, `LEAST`, and `NULLIF` as functions in `FROM`, and an index parameter with a namespace are read and refused (`0A000`; fork issue [#202](https://github.com/humemai/arcadedb/issues/202)) |
| Queries | refused: `array_agg` of `jsonb`, arrays of three or more dimensions, and an array of two dimensions in a column, a function, or an operator of arrays: such an array is a value that a query answers or builds JSON of, from `ARRAY[ARRAY[...], ...]`, `array_agg` of an array, or `ARRAY(SELECT ...)` of an array (fork issue [#389](https://github.com/humemai/arcadedb/issues/389)), the operators of `json`, `ANY` and `ALL` with an operator that is not a comparison, `LIKE`, or `ILIKE`, sorting by an array (`ORDER BY`), the order of `jsonb` values, a `RANGE` frame with an offset over keys that are not numbers, such as `date` or `timestamp` keys (not built, `0A000`), functions that return rows outside `FROM` (write them there; as a whole item of a select list, `unnest`, `generate_series`, `jsonb_array_elements`, `jsonb_array_elements_text`, `jsonb_object_keys`, and `jsonb_path_query` also work, without window functions or a bare `*`, and without grouping or aggregates unless the query groups by the item, by its alias or its place in the select list as in `SELECT unnest(tags) AS tag, count(*) FROM t GROUP BY tag` (fork issue [#242](https://github.com/humemai/arcadedb/issues/242), `PostgreSQLGroupedUnnestTest`); of these functions, only several `unnest` calls may stand together in one select list), `ROWS FROM`, `substring(a SIMILAR b ESCAPE c)`, the forms of a regular expression of `~`, `~*`, `!~`, and `!~*` that Java reads otherwise and that are not translated (collating elements and equivalence classes in brackets, embedded options, named groups, possessive quantifiers, the `***` directors, and escapes of a letter or a digit other than `\d`, `\s`, `\w`, their capitals, `\A`, `\Z`, `\m`, `\M`, `\y`, `\Y`, `\n`, `\t`, `\r`, `\f`, `\v`, `\e`, and back references; fork issue [#385](https://github.com/humemai/arcadedb/issues/385)), a reference to a whole row, as in `SELECT p FROM person AS p` or `count(p)`, where `p` is not a function in `FROM` with one column (fork issue [#205](https://github.com/humemai/arcadedb/issues/205)), except as the one argument of `to_jsonb`, `to_json`, `row_to_json`, `json_agg`, and `jsonb_agg` with a relation of the query itself, where a row whose columns are all `NULL` is refused because the language cannot tell it from the `NULL` row of an outer join (fork issue [#387](https://github.com/humemai/arcadedb/issues/387)), and an aggregate in a subquery that reads only columns of the outer query, which PostgreSQL computes over the outer rows (fork issue [#194](https://github.com/humemai/arcadedb/issues/194)), also when the subquery has a `FROM` clause and a query inside the aggregate reads the outer columns, and in an operand of `UNION`, `INTERSECT`, or `EXCEPT` (fork issue [#372](https://github.com/humemai/arcadedb/issues/372), `PostgreSQLOuterAggregateTest`) |
| `numeric ^ numeric` | every exponent. The bases `1`, `-1`, and `0` take every integer; another base takes a positive integer exponent by repeated multiplication (`0` to `2147483647`, or a larger one when `numeric` cannot hold the result: `22003`, or zero), and any other exponent (a fraction, or a negative number) through `exp(exponent * ln(base))` at the scale of PostgreSQL 18. The result, its scale, and these errors are those of PostgreSQL 18 (`PostgreSQLNumericPowerTest`, the `numeric` group of the differential job, fork issues [#161](https://github.com/humemai/arcadedb/issues/161) and [#478](https://github.com/humemai/arcadedb/issues/478)). A positive integer exponent above `2147483647` with a result that `numeric` holds is still refused (`0A000`) |
| A binary `numeric` parameter | read as PostgreSQL 18 reads it, up to all that `numeric` holds, 131,072 digits before the decimal point and 16,383 after it, which results hold in the text and in the binary format too (`PostgreSQLNumericParameterTest`, fork issue [#174](https://github.com/humemai/arcadedb/issues/174), and `PostgreSQLLargeNumericTest`, fork issue [#171](https://github.com/humemai/arcadedb/issues/171)). PostgreSQL takes two things that are refused here: `NaN` and `Infinity` (`0A000`), and digits beyond the scale that the value declares, which PostgreSQL drops (`22P03`). A `numeric` parameter in the text format is read up to 4,096 characters (`NumberUtils.MAX_DECIMAL_TEXT_LENGTH`, the upstream bound of ArcadeData/arcadedb#14614, which the shared wire module applies to every language); a longer one is refused where PostgreSQL 18 accepts up to 147,455 digits. A statement's own `numeric` literal keeps the full width |
| A long statement over the PostgreSQL protocol | at most `arcadedb.postgres.maxParamSize` bytes of text for one statement (never less than 32,767) (16 MB by default), in every language of the wire, where PostgreSQL takes up to about 1 GB. A longer one is `54000`: a simple Query is refused and the connection goes on, a Parse is refused and the connection closes (`PostgresStatementTextLengthIT`, `PostgreSQLLongStatementTest`, fork issues [#175](https://github.com/humemai/arcadedb/issues/175) and [#367](https://github.com/humemai/arcadedb/issues/367)). A 1 MB `INSERT ... VALUES` and the largest `numeric` literal answer as on PostgreSQL 18 over both query protocols. Before a connection has authenticated, a string of a message stays at 32,767 bytes |
| Large operations | a hash join, a `GROUP BY`, a derived table, a `WITH` query, a set operation, a correlated `EXISTS` or `NOT EXISTS` of `WHERE`, the groups of a correlated aggregate that is computed once for all keys (all of them together write at most half of what is left of the limit when the first one begins), `DISTINCT`, `DISTINCT ON`, `ORDER BY`, a window function, and the answer of a query over its memory limit write to temporary files, at most `arcadedb.postgresql.temporaryFileLimit` MiB per statement (`53400`). The rows of an answer without `ORDER BY` can then come in another order, but those of a query with a window function keep the order of its windows (see the next row). Except for what the last part of this paragraph says about the answer, a statement still fails with `53200` when the rows of one join key, or one group, are over the limit, when one partition of a window is over four times the limit (at least 64 MiB; there is no such limit for a window of the statement itself whose input did not come from files, nor when every function over the window is `row_number`, `rank`, `dense_rank`, `lag` with a constant offset of 0 or more, or an aggregate with the default frame or `ROWS UNBOUNDED PRECEDING`, and no key of its `PARTITION BY` is `jsonb`, `jsonpath`, `bytea`, a vector, or an array, except for the rows that the offset of `lag` spans), when a row holds a value the file cannot keep (such as a whole vertex or edge), when a join key, a grouping key, or an aggregate call has a subquery or calls `currval`, `lastval`, or `current_setting`, when a grouping key calls a volatile function such as `random`, when the data is encrypted, or when the directory of the database cannot be written. The answer of a query is complete before its first row is given, and its file is removed when the last row is read or the result is closed. A client that reads an answer in parts (a fetch size) keeps its file until then, and the limit is one of each statement, so the files of several open portals add up. The values that an aggregate such as `array_agg`, `string_agg`, or `count(DISTINCT ...)` collects have the same limit once the statement has written files. Nested loop joins, other subqueries (and an `EXISTS` that is not a term of `WHERE` or has no key equality), and `WITH RECURSIVE` fail with `53200` instead of spilling to disk. The answer, and the `DISTINCT`, `DISTINCT ON`, `ORDER BY`, and window functions of the statement itself, are not refused where no file can be written: they stay in memory, however large (`StoredAnswerTest`, fork issue [#698](https://github.com/humemai/arcadedb/issues/698)). An `INSERT` from a query, an `UPDATE`, a `DELETE`, and a `MERGE` find all their rows before they write the first one: those rows and the ones of `RETURNING`, also of an `INSERT ... VALUES`, fail with `53200` over four times the limit (at least 64 MiB). The query of such a write can write temporary files for its own `DISTINCT` and `ORDER BY` too. `CREATE TABLE AS` and `SELECT INTO` run their query before they make the table, and its rows go to temporary files over the limit, or fail over four times the limit where no file may be written |
| The order of the rows of a query with a window function and no `ORDER BY` of its own | the same as in PostgreSQL 18, although SQL does not say it: the order of the window that is computed last, by its `PARTITION BY` and then its `ORDER BY`. Of several windows that is mostly the first one written, those of the `WINDOW` clause before the others, and rows that tie keep the order of the window before it. Rows that tie in every window come in the order they are read in, which can differ from PostgreSQL, and so can the order of partitions by a type that has no order here, such as `jsonb`. An expression that one place writes with the name of the table and another without it, `a + 1` and `t.a + 1`, counts as two keys here (a column alone does not). An `ORDER BY` of the query itself is not looked at when the windows are put in order, which PostgreSQL does; it can only show among rows that tie in it (`WindowRowOrderTest`, fork issue [#851](https://github.com/humemai/arcadedb/issues/851)) |
| A number in quotes beside a plain number in an `IN` list | read as a value of the type of the column. PostgreSQL reads it in the common type of the list: `id IN ('32768', 17)` on a `smallint` column finds the row 17 there, and is `22003` here. |
| Date and timestamp text | read as year-month-day with an optional time (`2026-03-09 10:11:12`), and after the time `Z`, `UTC`, or an offset. For a `date` the time and the zone are read and dropped, and no zone moves the day: `DATE '2026-03-09 23:30-05'` is `2026-03-09` (`DateTimeTextTest`, fork issue [#987](https://github.com/humemai/arcadedb/issues/987)). `24:00:00` is midnight of the next day, and the second `60` is the next minute. A first field of one or two digits is the month, as with PostgreSQL's default `DateStyle`, and a two-digit year is one of 1970 to 2069: `01-02-03` is `2003-01-02`, and `99-12-31` is `22008` (fork issue [#193](https://github.com/humemai/arcadedb/issues/193)). Another form that PostgreSQL may read is refused (`0A000`): `1/8/1999`, `08-Jan-99`, `19990108`, a zone name or abbreviation, a time zone after a day without a time, `AM` and `PM`, a date BC, a year above 9999. The words `now`, `today`, `tomorrow`, `yesterday`, and `epoch` are read as PostgreSQL reads them, in any case and with spaces around: `now` is the time of the transaction, as `now()` answers in the same statement, the three day words are midnight of the session's day (in the session's time zone, also for `timestamptz`), and `epoch` is 1970-01-01 00:00:00 (UTC for `timestamptz`) (`RelativeDateTimeInputTest`, fork issue [#481](https://github.com/humemai/arcadedb/issues/481)). `infinity`, `+infinity`, and `-infinity` are read for `date`, `timestamp`, and `timestamptz` and are kept as the extreme day or instant that the engine stores, and written as the word in the answers of the wire and of the HTTP JSON (see the infinity row of the supported syntax; `InfinityTypeTest`, fork issue [#481](https://github.com/humemai/arcadedb/issues/481)). `inf` is `22007`, as in PostgreSQL. A word with more after it (`today 10:00`) and `allballs` are still refused, and `CURRENT_TIME` waits for a `timetz` type. In a `CHECK`, a generated column, and the `WHERE` of a unique index the four words that move become their value when the definition is made, as in PostgreSQL (a `timestamptz` word in the condition of an index that is not unique stays in its listing). A statement that writes such a word does not name the condition of that index (`ON CONFLICT ... WHERE`, a lookup), where PostgreSQL does on the same day; a definition stored by an earlier build keeps the word and reads it at each write (fork issue [#1016](https://github.com/humemai/arcadedb/issues/1016)). A text that PostgreSQL reads in no way is `22007`, and a date that it does not have is `22008`, with the month before the day as in its default `DateStyle`, `ISO, MDY` (fork issue [#200](https://github.com/humemai/arcadedb/issues/200)) |
| Interval text | pairs of a number and a unit up to `millennium`, and a time. `infinity`, `1-2`, the ISO 8601 form, and a fraction of a day or of a larger unit are refused (`0A000`). A unit given twice is `22007`, a field that does not fit is `22015`, and years and months that do not fit together are `22008`. A sum with a date or a timestamp outside PostgreSQL's range is `22008`, and one before the year 1 or after 9999 is refused. An interval is also the difference of two timestamps, a number times an interval, an interval divided by a number, and the sum or difference of two intervals; it is compared and sorted by its length, written in the text and binary formats of PostgreSQL, and `extract` and `date_part` read its fields, with the answers and errors of PostgreSQL 18 (`PostgreSQLIntervalArithmeticTest`, fork issue [#384](https://github.com/humemai/arcadedb/issues/384)). A parameter of type `interval` is read in the text and the binary format, and a statement describes `$1::interval` as `interval`, so a Python `timedelta` binds with psycopg and asyncpg (`PostgreSQLIntervalParameterTest`, fork issue [#383](https://github.com/humemai/arcadedb/issues/383)). Still refused: an interval in `json_agg`, `jsonb_agg`, and the aggregates that build a JSON object |
| Time zone | any spelling of a zone, used by every time value | the zone of the session, from the startup parameter or `SET TIME ZONE`, is read and applied as in PostgreSQL: a name, a number of hours east of UTC, an interval, or a POSIX offset (west of UTC), with `22023` for a value that names no zone (fork issue [#270](https://github.com/humemai/arcadedb/issues/270)). Refused (`0A000`): a POSIX rule with daylight saving time (`EST5EDT4,M3.2.0,M11.1.0`) and an offset of more than 18 hours. The rules of the zones are those of the time zone database of Java, so a recent change of a rule can differ until Java and PostgreSQL carry the same release. A constant of a prepared statement, such as `'2026-01-01'::timestamptz`, is read in the zone of the execution, where PostgreSQL reads it in the zone of the preparation. Only a connection whose language is `postgresql` refuses such a value at `SET` and at connect; a connection of another language takes any value, as before. A connection that changes to the `postgresql` language works at once when the value that it holds names a supported zone. When the value does not, every statement of the language is refused until `SET TIME ZONE` names one. Through the engine API, which has no session, a `timestamptz` is read and written in UTC and the clock is that of the Java virtual machine (fork issue [#237](https://github.com/humemai/arcadedb/issues/237)). Still refused: a zone name or abbreviation in a timestamp text, and a time before the year 1 or after 9999 in UTC (fork issue [#223](https://github.com/humemai/arcadedb/issues/223)) |
| `SET search_path` | names resolve in the listed schemas | there is one schema, `public`, which `current_schema()` answers the first schema of the path that exists (`public`, `pg_catalog`, or `information_schema`), and NULL when none does, as PostgreSQL does, alone and inside a query. `pg_namespace` and `information_schema.schemata` list it with `pg_catalog` and `information_schema`, as PostgreSQL does, and without `pg_toast` (fork issue [#247](https://github.com/humemai/arcadedb/issues/247)). Over the wire, a path that names neither it nor the database, such as the empty one at the head of a `pg_dump` file, finds no name without a schema, as in PostgreSQL: `42P01` for a table, view, or sequence, also inside `nextval` or `regclass`, `42704` for an index or an enum type, `3F000` for a `CREATE`, and `IF EXISTS` skips. Views keep the names they were made with. On a replica of a high availability cluster a statement that goes to the leader runs there under the settings of its session, the path, the time zone, and what `current_setting` reads among them (`EmptySearchPathTest`, `PostgresFollowerForwardingIT`, `PostgresFollowerSessionSettingsIT`, fork issue [#720](https://github.com/humemai/arcadedb/issues/720)) |

## Kept differences

These answer differently from PostgreSQL and stay so, by decision. The [regression page](postgresql-regression.md) counts their statements as wrong, in a row of their own.

| case | difference |
| --- | --- |
| Privileges and roles | `CREATE ROLE`, `GRANT`, `SET ROLE`, and `SET SESSION AUTHORIZATION` are refused (`0A000`). The statements after them are not checked against that role or that grant, so one that PostgreSQL refuses with `42501` can succeed (fork issue [#176](https://github.com/humemai/arcadedb/issues/176)) |
| Server version | PostgreSQL 18.7 answers `18.7` to `SHOW server_version` and `180007` to `SHOW server_version_num`. A connection of the `postgresql` language answers the same, and `PostgreSQL 18.7 (ArcadeDB ...)` to `SELECT version()`, so that tools send the statements of version 18: SQLAlchemy 2 reads a `jsonb` key as `data['k']` (see [`jsonb` subscripts](#jsonb-columns)), Django, which needs 15 or later, connects, and `psql` 18 answers `\d table`, `\d+ table`, and `\l`. The other languages of the same port still answer `12.0` and `120000`, because the catalog they use answers the statements of `psql` at that version. `\d+` prints no `Not-null constraints` block, because `pg_constraint` has no row for a `NOT NULL`, and `\l` lists the databases of this server (`PostgreSQLPsqlCorpusTest`, `PostgreSQLJsonbSubscriptTest`, fork issue [#289](https://github.com/humemai/arcadedb/issues/289)) |
| A constant division by zero in a branch that never runs | PostgreSQL computes the constant while planning, so `SELECT CASE WHEN i > 100 THEN 1 / 0 ELSE 0 END FROM t` raises `22012`; here the branch is evaluated only when it runs, so the statement succeeds (fork issue [#196](https://github.com/humemai/arcadedb/issues/196)) |
| A nested `ANALYZE` or `VACUUM` through an index expression | in PostgreSQL an index on an expression whose function runs `ANALYZE` or `VACUUM` makes `ANALYZE t` and `VACUUM FULL t` raise `0A000` (`ANALYZE cannot be executed from VACUUM or ANALYZE`); here `CREATE FUNCTION` and an index on an expression are refused (`0A000`), so such a table cannot exist and `ANALYZE t` and `VACUUM FULL t` succeed on it (`vacuum` of the regression files, after the refused setup; fork issue [#551](https://github.com/humemai/arcadedb/issues/551)) |
| A call of a built-in function after a refused `CREATE FUNCTION` of the same name | in PostgreSQL the new function answers; here `CREATE FUNCTION` is refused (`0A000`), so the built-in function answers, for example `concat('a', 'b')` is `ab` and not `a-b` (fork issue [#191](https://github.com/humemai/arcadedb/issues/191)) |
| An internal error of PostgreSQL with no behaviour behind it | `alter table attbl alter column a type bigint` in `alter_column_type`, when the partition key of another table reads the column, raises `XX000` (`unexpected object depending on column: table atref`) in PostgreSQL 18.7: its code meets an object of a kind that it does not expect, and there is nothing to match. `PARTITION BY` is refused here (`0A000`), so that table does not exist and the statement succeeds (fork issue [#638](https://github.com/humemai/arcadedb/issues/638)) |
| The order of rows that tie in a `DISTINCT ON` over a set-returning function | `SELECT DISTINCT ON (g) a, b, generate_series(1,3) g FROM (VALUES (3, 2), (3,1), (1,1), (1,4), (5,3), (5,1)) AS t(a, b)` has no `ORDER BY`, so which row of each `g` is kept is not defined. PostgreSQL 18 keeps `(3, 2, 1)`, `(5, 1, 2)` and `(3, 1, 3)`, what its own quicksort leaves first; here the sort is another one and keeps another row of the same ties for `g` = 2 (`regression files: tsrf`) |
| The error of a parent delete that a child table the user may not read refuses | PostgreSQL answers `23503`, naming the constraint and the child table; here a permission error that names the child table (`User 'writer' is not allowed to read records on type 'secretchild'`). The answer depends on the child's data in both systems (a referenced row is refused, one nothing refers to is deleted), and no row of the child is shown (fork issue [#363](https://github.com/humemai/arcadedb/issues/363)) |
| A query that fails when a cursor reads it | PostgreSQL reads a cursor as `FETCH` moves it, so a query that fails in a later row (`22012`, `22P07`, `55000`) fails at the `FETCH`, and the `FETCH` after it and the `CLOSE` find the cursor. Here a cursor reads all its rows at `DECLARE`, so the same query fails at `DECLARE`, the cursor is not declared, and the later `FETCH` and `CLOSE` are `34000` (fork issues [#556](https://github.com/humemai/arcadedb/issues/556) and [#593](https://github.com/humemai/arcadedb/issues/593); see [Cursors](#cursors)) |
| `ALTER TABLE` of a table that `CREATE TABLE ... OF type` made | PostgreSQL has typed tables, and `ALTER TABLE persons ADD COLUMN ...`, `DROP COLUMN`, `RENAME COLUMN` and `ALTER COLUMN ... TYPE` of one raise `42809`. Here there are no typed tables: `CREATE TABLE ... OF type` is refused (`0A000`), so the table does not exist and each of those statements is `42P01` (fork issues [#552](https://github.com/humemai/arcadedb/issues/552) and [#592](https://github.com/humemai/arcadedb/issues/592)) |
| Which of two errors a statement answers | Both refuse, with another code (fork issue [#557](https://github.com/humemai/arcadedb/issues/557)). `SELECT * FROM int8_tbl x CROSS JOIN (int4_tbl x CROSS JOIN LATERAL (SELECT x.f1) ss)` names two tables `x` and reads one: PostgreSQL answers the ambiguous reference (`42P09`), here the name that is used twice comes first (`42712`). `to_timestamp('0.-2147483648', 'SS.MS')`: `22008` in PostgreSQL (out of range), here `22007` (`Value must be an integer`) |
| A new label of an enum type in the block that added it | PostgreSQL refuses to use a label before the `ALTER TYPE ... ADD VALUE` is committed (`55P04`); here the block can use it at once (see [`CREATE TYPE ... AS ENUM`](#create-type--as-enum)). (fork issue [#557](https://github.com/humemai/arcadedb/issues/557)) |
| The size of an empty table after a refused `INSERT` | when an earlier row of the statement went in before the failure, PostgreSQL keeps the page that row took, so `pg_relation_size` answers more than 0; here a refused statement leaves no pages, so a table that had none still answers 0 (fork issue [#1061](https://github.com/humemai/arcadedb/issues/1061)) |

## Known wrong answers

These should match PostgreSQL and do not yet.

| case | difference |
| --- | --- |
| `ILIKE`, `~*`, `upper()`, `lower()`, and `initcap()` on non-ASCII letters | fold them, while PostgreSQL with the `C` collation does not. The same holds for a column declared `COLLATE "C"`, `"POSIX"`, or `ucs_basic`, whose collation is not kept: `information_schema.columns.collation_name` is `NULL`. A `COLLATE` written inside one of these is refused with `0A000` |

More detail: [supported syntax](postgresql-supported-syntax.md), the [decisions](postgresql-decisions.md), and the design issues [#1](https://github.com/humemai/arcadedb/issues/1), [#240](https://github.com/humemai/arcadedb/issues/240), [#29](https://github.com/humemai/arcadedb/issues/29), and [#10](https://github.com/humemai/arcadedb/issues/10).

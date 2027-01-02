# Which tables openCypher sees as a graph

Fork only (`humemai/arcadedb`, branch `feat/postgresql-prototype`). The `postgresql` language, ArcadeDB `sql`, and openCypher work on the same records. openCypher matches vertex and edge types only, so what a `CREATE TABLE` makes decides what a `MATCH` finds.

| `CREATE TABLE` | makes | openCypher sees |
| --- | --- | --- |
| a [join table](#join-tables-are-relationships) | an edge type (a link table) | each row as a relationship, named after the table |
| every other table | a vertex type | each row as a node with the table name as its label, and each [foreign key of one column](#foreign-keys-are-relationships) as a relationship |

## Join tables are relationships

A table is a relationship when it has exactly two foreign keys, no table refers to it, and

- the two key columns are its primary key, or
- it has a primary key of its own, such as `id`, and the two columns are `UNIQUE` together.

The columns can have any names. The arrow starts at the first column of that primary key or unique key. The other columns, `id` included, are properties of the relationship.

```sql
CREATE TABLE person (id int PRIMARY KEY, name text);
CREATE TABLE city (id int PRIMARY KEY, name text);
CREATE TABLE visited (person_id int NOT NULL REFERENCES person, city_id int NOT NULL REFERENCES city,
                      PRIMARY KEY (person_id, city_id));
INSERT INTO person VALUES (1, 'Ada');
INSERT INTO city VALUES (7, 'Delft');
INSERT INTO visited VALUES (1, 7);
```

In openCypher:

```cypher
MATCH (p:person)-[r:visited]->(c:city) RETURN p.name, type(r), c.name
```

| `p.name` | `type(r)` | `c.name` |
| --- | --- | --- |
| Ada | visited | Delft |

`postgresql` reads and writes `visited` as the table it declared: `SELECT * FROM visited` shows the columns in the declared order, and `UPDATE` of a key column moves the relationship. `sql` and openCypher see an edge, so they write it with `CREATE EDGE` and `CREATE (a)-[:visited]->(b)`, and the two columns are its ends and not properties.

### Only `CREATE TABLE` makes a link table

A table becomes a link table only in `CREATE TABLE`, so write the primary key, the unique key, and both foreign keys there. A link table stays one unless another table refers to it while it is empty:

- `ALTER TABLE` that gives an ordinary table the keys of a join table leaves its rows nodes, and says so in a `NOTICE`. This includes a dump or a migration tool that creates a table first and adds its constraints later.
- `DROP CONSTRAINT` leaves a link table a relationship. A foreign key of an end cannot be dropped, and neither can the primary key over the two ends.
- A foreign key that refers to an empty link table, in `CREATE TABLE` or `ALTER TABLE`, turns it into an ordinary table, with its columns, defaults, constraints, indexes, comments, and grants, and says so in a `NOTICE`. A schema such as TPC-C (`stock`) or TPC-H (`partsupp`) loads as written. A block that rolls back leaves it a link table. A write of another session to the link table is not lost: one that committed by then keeps it a link table, and every other transaction that had begun by then and wrote any record fails at its commit with a write conflict and can run again. This costs a retry also to transactions that wrote other tables. In a replicated database, a commit that is being replicated at that moment is not covered.
- A link table with rows stays a relationship. A foreign key to another column of it, such as its own `id`, is checked but gets no relationship, with a `NOTICE`. A foreign key to its two key columns is refused (`0A000`), which PostgreSQL accepts: delete the rows, declare the foreign key, and insert them again.
- A link table stays one also when an end refers to a record id (`rid`), when it has an index that is partial or not a B-tree or hash index, when a trigger or a materialized view is on it, or when per-type grants would change with a rename. The error of a refused foreign key says which of these holds.

### Join tables that stay nodes

An edge cannot hold every join table. These stay ordinary tables, and a `NOTICE` says why:

- A key column is nullable.
- A key column has another type, length, or precision than the key it refers to, or is named `id` or `rid`.
- A key column has a `DEFAULT`, or its foreign key is deferrable, or has `SET NULL`, `SET DEFAULT`, or `ON UPDATE RESTRICT`.
- The table has a generated column, or a `CHECK` that reads a key column.
- A foreign key refers to a table that is not a vertex type, such as another link table.

A key column can refer to the record id (`rid`) only in a link table, with `ON DELETE CASCADE`.

`DROP TABLE ... CASCADE` of a table that a link table refers to is refused, because the rows of the link table cannot stay without their ends. Drop both in one statement.

An edge type that you create in `sql` shows its ends as `source_id` and `target_id`.

## Foreign keys are relationships

A foreign key of one column is also a relationship, from the referring row to the referenced row, named after the column (fork issue [#1137](https://github.com/humemai/arcadedb/issues/1137)).

```
postgresql> CREATE TABLE person (id int PRIMARY KEY, name text)
postgresql> CREATE TABLE orders (id int PRIMARY KEY, person_id int REFERENCES person)
postgresql> INSERT INTO person VALUES (1, 'Ada')
postgresql> INSERT INTO orders VALUES (10, 1)
opencypher> MATCH (o:orders)-[:person_id]->(p:person) RETURN o.id, p.name
            10, Ada
```

The column is the data. The engine keeps the relationship in step with it, in the same transaction, for writes from `sql`, openCypher, `postgresql`, and the Java API. A `NULL` means no relationship. To change a relationship, change the column: openCypher and `sql` cannot create or delete it directly. Deleting a node still works.

The relationship is an ordinary edge without properties. Its edge type is not a table of `postgresql`. Tables with a foreign key column of the same name share the edge type, and the type goes with the last such constraint. An edge type that you create as a subtype of it is yours: the engine leaves its edges alone, and keeps the type.

## Name the column `person_id`

The relationship takes the name of the column, as it is. A table and a relationship type cannot share a name, so a column `person` that refers to the table `person` gets no relationship, and the statement says so in a `NOTICE`. Name the column `person_id`. Renaming the column later gives it the relationship. A rename keeps what the setting said when the key was declared.

## What gets no relationship

- A foreign key of several columns (a `NOTICE` says so).
- A key whose referring or referenced type is not a vertex type.
- A column whose name another type has.
- A column whose name no relationship type can have, such as one with a comma. The key itself works, and a `NOTICE` says so.

A [join table](#join-tables-are-relationships) is a relationship already.

Dropping or replacing the last constraint of a column removes its relationship type. A transaction of another session that wrote to a table which loses such a constraint, and has not committed, fails with a write conflict and can run again.

## Turning it off

The database setting `arcadedb.postgresql.foreignKeyRelationships` is on by default. It is read when a constraint is declared: changing it leaves the constraints that exist as they are.

## Cost

Each write of a row with such a key, and each change of a referenced key, also writes the edge lists of both nodes. Rows that refer to the same row all write that row's node, so concurrent writers can meet there.

## Adding or dropping a constraint on a table with rows

The relationships of a large table do not fit one transaction, so `ADD CONSTRAINT`, `DROP CONSTRAINT`, and `DROP TABLE` make or remove them in batches, each committed in a transaction of its own. The database is held meanwhile, as while an index is built: other sessions wait, and one that wrote the table during that time without committing gets a write conflict and can run again.

A statement that fails takes back the batches it committed. A process that stops in the middle cannot: the constraint can then be declared with some rows not yet linked. Drop it and add it again.

A transaction that has written rows is the only one that sees them, so there the relationships are made in that transaction, within its heap budget (`arcadedb.queryMaxHeapRAM`). The same holds for `ADD COLUMN ... DEFAULT ... REFERENCES`, which fills the rows and links them in one statement and needs about twice the heap of the fill alone. On a large table, add the column first and the constraint in a statement of its own.

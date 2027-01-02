# Which tables openCypher sees as a graph

Fork only (`humemai/arcadedb`, branch `feat/postgresql-prototype`). The `postgresql` language, ArcadeDB `sql`, and openCypher work on the same records. openCypher matches vertex and edge types only, so what a `CREATE TABLE` makes decides what a `MATCH` finds.

| `CREATE TABLE` | makes | openCypher sees |
| --- | --- | --- |
| a table that is none of the below | a vertex type | each row as a node with the table name as its label, and each [foreign key of one column](#foreign-keys-are-relationships) as a relationship |
| `source_id` and `target_id`, both `NOT NULL`, each with `REFERENCES` | an edge type (a link table) | each row as a relationship from the `source_id` row to the `target_id` row |
| the same with `source_id` or `target_id` nullable | a vertex type, with a `NOTICE` | nodes, and a relationship for each foreign key |
| a join table with other column names: two `NOT NULL` foreign keys that together are its primary key or a unique key | a vertex type, with a `NOTICE` | nodes, and a relationship for each foreign key, none for the row |

## Example

In `postgresql`:

```sql
CREATE TABLE person (id int PRIMARY KEY, name text);
CREATE TABLE city (id int PRIMARY KEY, name text);
CREATE TABLE visited (person_id int NOT NULL REFERENCES person, city_id int NOT NULL REFERENCES city,
                      PRIMARY KEY (person_id, city_id));
CREATE TABLE loves (source_id int NOT NULL REFERENCES person, target_id int NOT NULL REFERENCES city);
INSERT INTO person VALUES (1, 'Ada');
INSERT INTO city VALUES (7, 'Delft');
INSERT INTO visited VALUES (1, 7);
INSERT INTO loves VALUES (1, 7);
```

The third statement answers with this notice:

```text
table "visited" is an ordinary table, not a link table, so openCypher does not see it as a relationship: name person_id source_id and city_id target_id to make it a link table
```

In openCypher:

```cypher
MATCH (a:person)-[r]->(b:city) RETURN a.name, type(r), b.name
```

| `a.name` | `type(r)` | `b.name` |
| --- | --- | --- |
| Ada | loves | Delft |

`visited` is not there: its one row is a node with the label `visited`, with the relationships `person_id` and `city_id` to the person and the city. Both tables answer the same joins in `postgresql`.

To make a join table a relationship, name its columns `source_id` and `target_id` when you create it. The columns of a link table also follow stricter rules than a foreign key, for example each has the type of the key it refers to. When a join table breaks one of them, its notice says which. Renaming the columns of a table that exists does not turn it into a link table.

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

A link table is a relationship already.

Dropping or replacing the last constraint of a column removes its relationship type. A transaction of another session that wrote to a table which loses such a constraint, and has not committed, fails with a write conflict and can run again.

## Turning it off

The database setting `arcadedb.postgresql.foreignKeyRelationships` is on by default. It is read when a constraint is declared: changing it leaves the constraints that exist as they are.

## Cost

Each write of a row with such a key, and each change of a referenced key, also writes the edge lists of both nodes. Rows that refer to the same row all write that row's node, so concurrent writers can meet there.

## Adding or dropping a constraint on a table with rows

The relationships of a large table do not fit one transaction, so `ADD CONSTRAINT`, `DROP CONSTRAINT`, and `DROP TABLE` make or remove them in batches, each committed in a transaction of its own. The database is held meanwhile, as while an index is built: other sessions wait, and one that wrote the table during that time without committing gets a write conflict and can run again.

A statement that fails takes back the batches it committed. A process that stops in the middle cannot: the constraint can then be declared with some rows not yet linked. Drop it and add it again.

A transaction that has written rows is the only one that sees them, so there the relationships are made in that transaction, within its heap budget (`arcadedb.queryMaxHeapRAM`). The same holds for `ADD COLUMN ... DEFAULT ... REFERENCES`, which fills the rows and links them in one statement and needs about twice the heap of the fill alone. On a large table, add the column first and the constraint in a statement of its own.

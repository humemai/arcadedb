# Which tables openCypher sees as a graph

Fork only (`humemai/arcadedb`, branch `feat/postgresql-prototype`). The `postgresql` language, ArcadeDB `sql`, and openCypher work on the same records. openCypher matches vertex and edge types only, so what a `CREATE TABLE` makes decides what a `MATCH` finds.

| `CREATE TABLE` | makes | openCypher sees |
| --- | --- | --- |
| a table that is none of the below | a vertex type | each row as a node with the table name as its label |
| `source_id` and `target_id`, both `NOT NULL`, each with `REFERENCES` | an edge type (a link table) | each row as a relationship from the `source_id` row to the `target_id` row |
| the same with `source_id` or `target_id` nullable | a vertex type, with a `NOTICE` | nodes, and no relationship |
| a join table with other column names: two `NOT NULL` foreign keys that together are its primary key or a unique key | a vertex type, with a `NOTICE` | nodes, and no relationship |

A foreign key of an ordinary table is not a relationship either: openCypher sees the column as a property of the node.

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

`visited` is not there: its one row is a node with the label `visited`. Both tables answer the same joins in `postgresql`.

To make a join table a relationship, name its columns `source_id` and `target_id` when you create it. The columns of a link table also follow stricter rules than a foreign key, for example each has the type of the key it refers to. When a join table breaks one of them, its notice says which. Renaming the columns of a table that exists does not turn it into a link table.

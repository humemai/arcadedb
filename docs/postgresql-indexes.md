# Choosing indexes for PostgreSQL queries in ArcadeDB

Use the `postgresql` language in the HumemAI fork on `feat/postgresql-prototype`. Run these statements in order in a fresh database with autocommit on.

On a standalone database, a migration can also run `CREATE INDEX` inside a transaction on an existing table. On a high availability cluster, create the index outside the transaction on the leader. If the migration rolls back, ArcadeDB removes the new index. Other sessions can see it before commit, so a unique index can reject a concurrent insert even if the migration later rolls back. Keep `CREATE INDEX CONCURRENTLY` outside the transaction. See [PostgreSQL differences](postgresql-differences.md#create-index).

If a foreign key or link endpoint depends on a new unique index on an existing table, commit the index first. Adding the reference sooner returns `55P03`. You can still create both tables and the index together when the parent table is new.

## Start with the constraints

A primary key or a unique constraint already gives you a unique index. ArcadeDB also indexes the referring columns of a foreign key when no key covers them. PostgreSQL does not automatically add that last index.

```sql
CREATE TABLE customers (id int PRIMARY KEY, email text UNIQUE);
CREATE TABLE orders (
  id int PRIMARY KEY,
  customer_id int REFERENCES customers (id),
  region text,
  reference_code text,
  state text,
  details jsonb
);
INSERT INTO customers VALUES (1, 'ada@example.org'), (2, 'sam@example.org');
INSERT INTO orders VALUES
  (11, 1, 'west', 'A7', 'open', '{}'),
  (12, 2, 'east', 'A7', 'open', '{}'),
  (13, 1, 'east', 'B9', 'closed', '{}');
EXPLAIN SELECT id FROM customers WHERE id = 1;
EXPLAIN SELECT id FROM customers WHERE email = 'ada@example.org';
EXPLAIN SELECT id FROM orders WHERE customer_id = 1;
```

Look for `FETCH FROM INDEX` followed by `customers[id]`, `customers[email]`, or `orders[customer_id]`. You can already look up the orders for one customer without creating another index for that join key.

## Add an index for a frequent lookup

Suppose an order number is reused across regions. A region and a reference together pick out very few rows. Compare the plan before and after creating the index.

```sql
EXPLAIN SELECT id FROM orders WHERE region = 'east' AND reference_code = 'A7';
CREATE INDEX by_region_reference ON orders (region, reference_code);
EXPLAIN SELECT id FROM orders WHERE region = 'east' AND reference_code = 'A7';
SELECT id FROM orders WHERE region = 'east' AND reference_code = 'A7';
EXPLAIN SELECT id FROM orders WHERE reference_code = 'A7';
```

The first plan scans `orders`. The second uses `FETCH FROM INDEX orders[region, reference_code]` and the query returns order 12. The last plan scans again. A reference alone skips the leading column. Put the column you often search by itself first, then check the plan for that query.

Every insert must maintain each index. A scan can be cheaper for a small table, or when most rows match. For example, an index on `state` would do little to narrow a search for open orders here. On a table that gets many writes, add an index only when the reads justify that cost.

## Match the vector operator to the index

For Euclidean distance, use `vector_l2_ops` with `<->`. A nearest-neighbor query orders by distance and limits the number of results.

```sql
CREATE TABLE items (id int PRIMARY KEY, embedding vector(3));
CREATE INDEX nearest_items ON items USING hnsw (embedding vector_l2_ops);
INSERT INTO items VALUES (1, '[1,0,0]'), (2, '[0,1,0]'), (3, '[0,0,1]');
EXPLAIN SELECT id FROM items ORDER BY embedding <-> '[0,1,0]' LIMIT 1;
SELECT id FROM items ORDER BY embedding <-> '[0,1,0]' LIMIT 1;
```

Look for `VECTOR INDEX SEARCH`. The nearest item is 2.

## Check migrations for unsupported indexes

The fork accepts this PostgreSQL statement for compatibility and builds no index over the JSON data.

```sql
CREATE INDEX by_details ON orders USING gin (details);
```

An expression index raises SQLSTATE `0A000`. The following statement deliberately shows that error.

```sql
CREATE INDEX by_lower_email ON customers (lower(email));
```

See the [index syntax](postgresql-supported-syntax.md) and [differences from PostgreSQL](postgresql-differences.md) for other options.

Generic examples; the type and property names are only illustrations.
Query:
  SELECT FROM Profile WHERE name LIKE 'Luk%' AND age > 30 ORDER BY name DESC SKIP 10 LIMIT 5
  SELECT name, age FROM Account WHERE nick IS NULL      -- also IS NOT NULL; compare with =, <>, <, >, IN [..]
  SELECT type, count(*) AS n, max(salary) FROM Account GROUP BY type
  SELECT FROM #10:3                                     -- @rid is the record id (type id and position, e.g. #10:3); a rid can be used as a target
  SELECT @rid, name FROM Profile ORDER BY @rid DESC
Graph traversal (edges are records of an edge type; the edge type name is the argument):
  SELECT name, out('Friend').name AS friends FROM Person    -- out() = targets, in() = sources, both() = either way
  SELECT expand(out('Friend')) FROM Person WHERE name = 'John'   -- expand() turns a list of records into rows
  SELECT expand(out('follow').out('follow')) FROM #10:1234
  MATCH {type: Person, as: p, where: (name = 'John')}.out('Friend') {as: f} RETURN p, f
Functions and methods:
  name.toLowerCase(), name.substring(0,3), name.left(3), format("%d - %s", id, name), ifnull(salary, 0)
  SELECT FROM Account WHERE created <= date('2012-07-02', 'yyyy-MM-dd')     -- also sysdate(), duration(7, 'day')
Write (one statement per kind):
  CREATE VERTEX Account SET id = 7, name = 'Luke', city = 'London'
  CREATE VERTEX Employee CONTENT { "name" : "Jay", "surname" : "Miner" }
  CREATE EDGE Lives FROM (SELECT FROM Account WHERE id = 7) TO (SELECT FROM City WHERE name = 'London')
  CREATE EDGE Lives FROM #10:3 TO #11:4 SET since = '2020-01-01'
  UPDATE Profile SET nick = 'Luca' WHERE nick IS NULL
  UPDATE Account SET stats.clicks += 1 WHERE id = 7
  DELETE FROM Profile WHERE surname = 'unknown'
  DELETE VERTEX FROM Account WHERE id = 7           -- deletes the vertex and its edges
  DELETE FROM Lives WHERE since = '2020-01-01'       -- an edge type is deleted from like any type
Scripts (several statements in one call run in order):
  BEGIN;
  LET account = CREATE VERTEX Account SET id = 8, name = 'Ann';
  LET city = SELECT FROM City WHERE name = 'London';
  CREATE EDGE Lives FROM $account TO $city;
  COMMIT;
  LET hubs = SELECT FROM City WHERE category = 'hub';   -- use the variable as $hubs, e.g. $hubs.size() or FROM $hubs
Notes: string literals use single quotes; a type name is used like a table in FROM; SELECT without a list returns whole records.

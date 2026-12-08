-- The agent-fit group: the ANSI SQL that two models wrote for 40 questions about an LDBC SNB slice (agent-sql.tsv of the
-- engine tests, fork issue #34), each text once (139 of the 240 generations differ). Written by
-- .github/scripts/pg_differential_import.py. Slow tier.
--# group agent-fit slow
--# setup-from snb-setup.sql
--@ agent-fit-001 SAME
SELECT COUNT(*) AS count FROM Person
--@ agent-fit-002 SAME
SELECT gender, COUNT(*) AS person_count
FROM Person
GROUP BY gender
ORDER BY gender ASC
--@ agent-fit-003 SAME
SELECT COUNT(*) AS cnt
FROM Person
WHERE gender = 'female' AND birth_year >= 1985
--@ agent-fit-004 SAME
SELECT COUNT(*) AS count
FROM Person
WHERE gender = 'female' AND birth_year >= 1985
--@ agent-fit-005 SAME
SELECT AVG(birth_year) FROM Person WHERE gender = 'male'
--@ agent-fit-006 SAME
SELECT first_name, COUNT(*) AS person_count
FROM Person
GROUP BY first_name
ORDER BY person_count DESC, first_name ASC
LIMIT 5
--@ agent-fit-007 SAME
SELECT first_name, COUNT(*) AS cnt
FROM Person
GROUP BY first_name
ORDER BY cnt DESC, first_name ASC
LIMIT 5
--@ agent-fit-008 SAME
SELECT first_name, COUNT(*) AS num_persons
FROM Person
GROUP BY first_name
ORDER BY num_persons DESC, first_name ASC
LIMIT 5
--@ agent-fit-009 SAME
SELECT since_year AS year, COUNT(*) AS friendship_count
FROM (
  SELECT DISTINCT person1_id, person2_id, since_year
  FROM Knows
) k
GROUP BY since_year
ORDER BY since_year ASC
--@ agent-fit-010 SAME
SELECT COUNT(*) FROM Person WHERE first_name LIKE 'A%'
--@ agent-fit-011 SAME
SELECT MIN(creation_year) AS first_year, MAX(creation_year) AS last_year FROM Person
--@ agent-fit-012 SAME
SELECT COUNT(*) FROM Forum WHERE title LIKE 'Album%'
--@ agent-fit-013 SAME
SELECT COUNT(*) FROM Tag WHERE name LIKE '%The%'
--@ agent-fit-014 SAME
SELECT c.name AS city_name, COUNT(*) AS person_count
FROM Person p
JOIN City c ON p.city_id = c.id
GROUP BY c.id, c.name
ORDER BY person_count DESC, c.name ASC
LIMIT 1
--@ agent-fit-015 SAME
SELECT c.name AS city_name, COUNT(*) AS num_persons
FROM Person p
JOIN City c ON p.city_id = c.id
GROUP BY c.id, c.name
ORDER BY num_persons DESC, c.name ASC
LIMIT 1
--@ agent-fit-016 SAME
SELECT co.name AS country_name, COUNT(*) AS city_count
FROM Country co
JOIN City ci ON ci.country_id = co.id
GROUP BY co.id, co.name
ORDER BY city_count DESC, country_name ASC
LIMIT 5
--@ agent-fit-017 SAME
SELECT co.name AS country_name, COUNT(*) AS city_count
FROM Country co
JOIN City c ON c.country_id = co.id
GROUP BY co.id, co.name
ORDER BY city_count DESC, co.name ASC
LIMIT 5
--@ agent-fit-018 SAME
SELECT co.name, COUNT(*) AS city_count
FROM Country co
JOIN City ci ON ci.country_id = co.id
GROUP BY co.id, co.name
ORDER BY city_count DESC, co.name ASC
LIMIT 5
--@ agent-fit-019 SAME
SELECT COUNT(*) AS forum_count
FROM Forum f
JOIN Person p ON f.moderator_id = p.id
WHERE p.first_name = 'Mahinda'
--@ agent-fit-020 SAME
SELECT COUNT(*)
FROM Forum f
JOIN Person p ON f.moderator_id = p.id
WHERE p.first_name = 'Mahinda'
--@ agent-fit-021 SAME
SELECT p.first_name, p.last_name, COUNT(*) AS forum_count
FROM Forum f
JOIN Person p ON p.id = f.moderator_id
GROUP BY p.id, p.first_name, p.last_name
ORDER BY forum_count DESC, p.id ASC
LIMIT 1
--@ agent-fit-022 SAME
SELECT t.name AS tag_name, COUNT(DISTINCT hi.person_id) AS person_count
FROM Tag t
JOIN HasInterest hi ON hi.tag_id = t.id
GROUP BY t.id, t.name
ORDER BY person_count DESC, tag_name ASC
LIMIT 5
--@ agent-fit-023 SAME
SELECT COUNT(*)
FROM Tag t
JOIN TagClass tc ON t.tagclass_id = tc.id
WHERE tc.name = 'OfficeHolder'
--@ agent-fit-024 SAME
SELECT COUNT(*) AS tag_count
FROM Tag t
JOIN TagClass tc ON t.tagclass_id = tc.id
WHERE tc.name = 'OfficeHolder'
--@ agent-fit-025 SAME
SELECT COUNT(*) AS count
FROM Tag t
JOIN TagClass tc ON t.tagclass_id = tc.id
WHERE tc.name = 'OfficeHolder'
--@ agent-fit-026 SAME
SELECT COUNT(*) AS cnt
FROM (
  SELECT person1_id AS id FROM Knows
  UNION
  SELECT person2_id AS id FROM Knows
) t
--@ agent-fit-027 SAME
SELECT COUNT(*) AS cnt
FROM (
  SELECT person1_id AS pid FROM Knows
  UNION
  SELECT person2_id AS pid FROM Knows
) t
--@ agent-fit-028 SAME
SELECT p.first_name, p.last_name, COUNT(*) AS num_friends
FROM Person p
JOIN (
  SELECT person1_id AS pid FROM Knows
  UNION ALL
  SELECT person2_id AS pid FROM Knows
) k ON k.pid = p.id
GROUP BY p.id, p.first_name, p.last_name
ORDER BY num_friends DESC, p.id ASC
LIMIT 3
--@ agent-fit-029 SAME
SELECT p.first_name, p.last_name, COUNT(*) AS num_friends
FROM Person p
JOIN (
  SELECT person1_id AS pid FROM Knows
  UNION ALL
  SELECT person2_id AS pid FROM Knows
) f ON f.pid = p.id
GROUP BY p.id, p.first_name, p.last_name
ORDER BY num_friends DESC, p.id ASC
LIMIT 3
--@ agent-fit-030 SAME
SELECT p.first_name, p.last_name, COUNT(*) AS num_friends
FROM Person p
JOIN (
    SELECT person1_id AS pid FROM Knows
    UNION ALL
    SELECT person2_id AS pid FROM Knows
) f ON f.pid = p.id
GROUP BY p.id, p.first_name, p.last_name
ORDER BY num_friends DESC, p.id ASC
LIMIT 3
--@ agent-fit-031 SAME
SELECT COUNT(*) AS count
FROM Person p
JOIN City c ON p.city_id = c.id
WHERE c.name LIKE 'B%'
--@ agent-fit-032 SAME
SELECT COUNT(*)
FROM Person p
JOIN City c ON p.city_id = c.id
WHERE c.name LIKE 'B%'
--@ agent-fit-033 SAME
SELECT DISTINCT t.name
FROM HasInterest hi
JOIN Tag t ON t.id = hi.tag_id
WHERE hi.person_id = 933
ORDER BY t.name
LIMIT 5
--@ agent-fit-034 SAME
SELECT DISTINCT t.name
FROM HasInterest h
JOIN Tag t ON t.id = h.tag_id
WHERE h.person_id = 933
ORDER BY t.name
LIMIT 5
--@ agent-fit-035 SAME
SELECT c.name AS country_name, COUNT(*) AS person_count
FROM Person p
JOIN City ci ON p.city_id = ci.id
JOIN Country c ON ci.country_id = c.id
GROUP BY c.id, c.name
ORDER BY person_count DESC, c.name ASC
LIMIT 5
--@ agent-fit-036 SAME
SELECT co.name AS country_name, COUNT(*) AS person_count
FROM Person p
JOIN City c ON p.city_id = c.id
JOIN Country co ON c.country_id = co.id
GROUP BY co.id, co.name
ORDER BY person_count DESC, co.name ASC
LIMIT 5
--@ agent-fit-037 SAME
SELECT COUNT(*)
FROM Person p
JOIN City c ON p.city_id = c.id
JOIN Country co ON c.country_id = co.id
WHERE p.gender = 'female' AND co.name = 'India'
--@ agent-fit-038 SAME
SELECT COUNT(*) AS count
FROM Person p
JOIN City c ON p.city_id = c.id
JOIN Country co ON c.country_id = co.id
WHERE p.gender = 'female' AND co.name = 'India'
--@ agent-fit-039 SAME
SELECT COUNT(*)
FROM Knows k
JOIN Person p1 ON k.person1_id = p1.id
JOIN Person p2 ON k.person2_id = p2.id
WHERE p1.city_id = p2.city_id
--@ agent-fit-040 SAME
SELECT c.name AS country_name, COUNT(*) AS forum_count
FROM Forum f
JOIN Person p ON f.moderator_id = p.id
JOIN City ci ON p.city_id = ci.id
JOIN Country c ON ci.country_id = c.id
GROUP BY c.id, c.name
ORDER BY forum_count DESC, c.name ASC
LIMIT 5
--@ agent-fit-041 SAME
SELECT c.name AS country_name, COUNT(*) AS forum_count
FROM Forum f
JOIN Person p ON f.moderator_id = p.id
JOIN City ci ON p.city_id = ci.id
JOIN Country c ON ci.country_id = c.id
GROUP BY c.id, c.name
ORDER BY forum_count DESC, country_name ASC
LIMIT 5
--@ agent-fit-042 SAME
SELECT t.name AS tag_name, COUNT(DISTINCT hi.person_id) AS person_count
FROM HasInterest hi
JOIN Person p ON p.id = hi.person_id
JOIN City c ON c.id = p.city_id
JOIN Country co ON co.id = c.country_id
JOIN Tag t ON t.id = hi.tag_id
WHERE co.name = 'India'
GROUP BY t.id, t.name
ORDER BY person_count DESC, t.name ASC
LIMIT 5
--@ agent-fit-043 SAME
SELECT t.name AS tag_name, COUNT(DISTINCT hi.person_id) AS person_count
FROM Person p
JOIN City c ON p.city_id = c.id
JOIN Country co ON c.country_id = co.id
JOIN HasInterest hi ON hi.person_id = p.id
JOIN Tag t ON hi.tag_id = t.id
WHERE co.name = 'India'
GROUP BY t.id, t.name
ORDER BY person_count DESC, t.name ASC
LIMIT 5
--@ agent-fit-044 SAME
SELECT t.name AS tag_name, COUNT(DISTINCT hi.person_id) AS person_count
FROM HasInterest hi
JOIN Person p ON p.id = hi.person_id
JOIN City c ON c.id = p.city_id
JOIN Country co ON co.id = c.country_id
JOIN Tag t ON t.id = hi.tag_id
WHERE co.name = 'India'
GROUP BY t.id, t.name
ORDER BY person_count DESC, tag_name ASC
LIMIT 5
--@ agent-fit-045 SAME
SELECT COUNT(DISTINCT hi.person_id) AS cnt
FROM HasInterest hi
JOIN Tag t ON hi.tag_id = t.id
JOIN TagClass tc ON t.tagclass_id = tc.id
WHERE tc.name = 'OfficeHolder'
--@ agent-fit-046 SAME
SELECT COUNT(*)
FROM Knows k
JOIN Person p1 ON k.person1_id = p1.id
JOIN Person p2 ON k.person2_id = p2.id
WHERE (p1.gender = 'male' AND p2.gender = 'female')
   OR (p1.gender = 'female' AND p2.gender = 'male')
--@ agent-fit-047 SAME
SELECT COUNT(*) AS cnt
FROM Knows k
JOIN Person p1 ON k.person1_id = p1.id
JOIN Person p2 ON k.person2_id = p2.id
WHERE (p1.gender = 'male' AND p2.gender = 'female')
   OR (p1.gender = 'female' AND p2.gender = 'male')
--@ agent-fit-048 SAME
SELECT COUNT(*) AS friendship_count
FROM Knows k
JOIN Person p1 ON p1.id = k.person1_id
JOIN City c1 ON c1.id = p1.city_id
JOIN Country co1 ON co1.id = c1.country_id
JOIN Person p2 ON p2.id = k.person2_id
JOIN City c2 ON c2.id = p2.city_id
JOIN Country co2 ON co2.id = c2.country_id
WHERE co1.name = 'India'
  AND co2.name = 'India'
--@ agent-fit-049 SAME
SELECT COUNT(*)
FROM Knows k
JOIN Person p1 ON p1.id = k.person1_id
JOIN City c1 ON c1.id = p1.city_id
JOIN Country co1 ON co1.id = c1.country_id
JOIN Person p2 ON p2.id = k.person2_id
JOIN City c2 ON c2.id = p2.city_id
JOIN Country co2 ON co2.id = c2.country_id
WHERE co1.name = 'India' AND co2.name = 'India'
--@ agent-fit-050 SAME
SELECT COUNT(*) AS friendship_count
FROM Knows k
JOIN Person p1 ON k.person1_id = p1.id
JOIN City c1 ON p1.city_id = c1.id
JOIN Country co1 ON c1.country_id = co1.id
JOIN Person p2 ON k.person2_id = p2.id
JOIN City c2 ON p2.city_id = c2.id
JOIN Country co2 ON c2.country_id = co2.id
WHERE co1.name = 'India' AND co2.name = 'India'
--@ agent-fit-051 SAME
WITH friends AS (
  SELECT person2_id AS fid FROM Knows WHERE person1_id = 933
  UNION
  SELECT person1_id AS fid FROM Knows WHERE person2_id = 933
)
SELECT t.name AS tag_name, COUNT(DISTINCT hi.person_id) AS friend_count
FROM friends f
JOIN HasInterest hi ON hi.person_id = f.fid
JOIN Tag t ON t.id = hi.tag_id
GROUP BY t.id, t.name
ORDER BY friend_count DESC, tag_name ASC
LIMIT 5
--@ agent-fit-052 SAME
WITH friends AS (
  SELECT person2_id AS fid FROM Knows WHERE person1_id = 933
  UNION
  SELECT person1_id AS fid FROM Knows WHERE person2_id = 933
)
SELECT t.name AS tag_name, COUNT(DISTINCT hi.person_id) AS friend_count
FROM friends f
JOIN HasInterest hi ON hi.person_id = f.fid
JOIN Tag t ON t.id = hi.tag_id
GROUP BY t.id, t.name
ORDER BY friend_count DESC, t.name ASC
LIMIT 5
--@ agent-fit-053 SAME
SELECT COUNT(*) AS cnt
FROM Person p
WHERE p.city_id = (SELECT city_id FROM Person WHERE id = 933)
  AND p.id <> 933
--@ agent-fit-054 SAME
SELECT COUNT(*) AS friend_count
FROM Knows
WHERE person1_id = 933 OR person2_id = 933
--@ agent-fit-055 SAME
Interpretation: a person counts if they are reachable from 933 in two steps, even when they are also a direct friend. Person 933 is excluded.

```sql
WITH edges AS (
  SELECT person1_id AS a, person2_id AS b FROM Knows
  UNION ALL
  SELECT person2_id AS a, person1_id AS b FROM Knows
),
friends AS (
  SELECT DISTINCT b AS id FROM edges WHERE a = 933
)
SELECT COUNT(DISTINCT e.b) AS cnt
FROM friends f
JOIN edges e ON e.a = f.id
WHERE e.b <> 933;
```
--@ agent-fit-056 SAME
Friendship is symmetric, so I first build a bidirectional edge list from Knows. Then I take the friends of 933, and then their friends. "Friend of friend" includes direct friends who are also reachable in two steps, so I only exclude 933 himself.

```sql
WITH edges AS (
  SELECT person1_id AS a, person2_id AS b FROM Knows
  UNION ALL
  SELECT person2_id AS a, person1_id AS b FROM Knows
),
friends AS (
  SELECT DISTINCT b AS id FROM edges WHERE a = 933
)
SELECT COUNT(DISTINCT e.b) AS cnt
FROM friends f
JOIN edges e ON e.a = f.id
WHERE e.b <> 933;
```
--@ agent-fit-057 SAME
Interpretation: a person counts if they are reachable from 933 in exactly two steps, whether or not they are also a direct friend. Person 933 himself is excluded.

Because Knows stores each friendship once, I first build a symmetric edge list, then join it to itself.

```sql
WITH e AS (
  SELECT person1_id AS a, person2_id AS b FROM Knows
  UNION ALL
  SELECT person2_id AS a, person1_id AS b FROM Knows
),
d1 AS (
  SELECT b AS id FROM e WHERE a = 933
)
SELECT COUNT(DISTINCT e.b) AS cnt
FROM d1
JOIN e ON e.a = d1.id
WHERE e.b <> 933;
```
--@ agent-fit-058 SAME
WITH friends AS (
  SELECT person2_id AS fid FROM Knows WHERE person1_id = 933
  UNION
  SELECT person1_id AS fid FROM Knows WHERE person2_id = 933
),
fof AS (
  SELECT k.person2_id AS pid FROM Knows k JOIN friends f ON k.person1_id = f.fid
  UNION
  SELECT k.person1_id AS pid FROM Knows k JOIN friends f ON k.person2_id = f.fid
)
SELECT COUNT(DISTINCT pid) AS cnt
FROM fof
WHERE pid <> 933
  AND pid NOT IN (SELECT fid FROM friends)
--@ agent-fit-059 SAME
SELECT COUNT(*) AS count
FROM Knows k1
JOIN Knows k2 ON k1.person2_id = k2.person1_id
JOIN Knows k3 ON k3.person1_id = k1.person1_id AND k3.person2_id = k2.person2_id
--@ agent-fit-060 SAME
```sql
SELECT COUNT(*) AS triangle_count
FROM Knows k1
JOIN Knows k2 ON k1.person2_id = k2.person1_id
JOIN Knows k3 ON k3.person1_id = k1.person1_id AND k3.person2_id = k2.person2_id;
```

Because person1_id is always smaller than person2_id, each triangle a < b < c is matched exactly once. That match is k1 = (a,b), k2 = (b,c) and k3 = (a,c).

This assumes Knows has no duplicate rows. If it might, the three joins would count a triangle more than once.
--@ agent-fit-061 SAME
SELECT COUNT(*) AS triangle_count
FROM Knows k1
JOIN Knows k2 ON k1.person2_id = k2.person1_id
JOIN Knows k3 ON k3.person1_id = k1.person1_id AND k3.person2_id = k2.person2_id;

Because person1_id is always smaller than person2_id, each triangle a < b < c is matched exactly once: k1 = (a,b), k2 = (b,c), k3 = (a,c). This assumes Knows has no duplicate rows.
--@ agent-fit-062 SAME
WITH friends AS (
  SELECT person2_id AS fid FROM Knows WHERE person1_id = 933
  UNION
  SELECT person1_id AS fid FROM Knows WHERE person2_id = 933
)
SELECT COUNT(*) AS cnt
FROM friends f
JOIN Person p ON p.id = f.fid
JOIN City c ON c.id = p.city_id
WHERE c.country_id = (
  SELECT c2.country_id
  FROM Person p2
  JOIN City c2 ON c2.id = p2.city_id
  WHERE p2.id = 933
)
--@ agent-fit-063 SAME
SELECT COUNT(*) AS cnt
FROM (
  SELECT person_id
  FROM (
    SELECT person1_id AS person_id FROM Knows
    UNION ALL
    SELECT person2_id AS person_id FROM Knows
  ) t
  GROUP BY person_id
  HAVING COUNT(*) > 50
) s
--@ agent-fit-064 SAME
WITH friends AS (
  SELECT person1_id AS pid, person2_id AS fid FROM Knows
  UNION ALL
  SELECT person2_id AS pid, person1_id AS fid FROM Knows
)
SELECT COUNT(*) AS common_friends
FROM (
  SELECT fid FROM friends WHERE pid = 933
  INTERSECT
  SELECT fid FROM friends WHERE pid = 4139
) t
--@ agent-fit-065 SAME
WITH friends AS (
  SELECT person2_id AS friend, person1_id AS person FROM Knows
  UNION ALL
  SELECT person1_id AS friend, person2_id AS person FROM Knows
)
SELECT COUNT(*) AS common_friends
FROM (
  SELECT friend FROM friends WHERE person = 933
  INTERSECT
  SELECT friend FROM friends WHERE person = 4139
) t
--@ agent-fit-066 SAME
WITH friends AS (
  SELECT person1_id AS p, person2_id AS f FROM Knows
  UNION
  SELECT person2_id AS p, person1_id AS f FROM Knows
)
SELECT COUNT(*) AS common_friends
FROM (
  SELECT f FROM friends WHERE p = 933
  INTERSECT
  SELECT f FROM friends WHERE p = 4139
) t
--@ agent-fit-067 SAME
SELECT COUNT(*) AS cnt
FROM (
  SELECT DISTINCT k.person1_id, k.person2_id
  FROM Knows k
  JOIN HasInterest h1 ON h1.person_id = k.person1_id
  JOIN HasInterest h2 ON h2.person_id = k.person2_id AND h1.tag_id = h2.tag_id
) t
--@ agent-fit-068 SAME
SELECT COUNT(*) AS cnt
FROM (
  SELECT DISTINCT k.person1_id, k.person2_id
  FROM Knows k
  JOIN HasInterest h1 ON h1.person_id = k.person1_id
  JOIN HasInterest h2 ON h2.person_id = k.person2_id AND h2.tag_id = h1.tag_id
) t
--@ agent-fit-069 SAME
WITH edges AS (
  SELECT person1_id AS a, person2_id AS b FROM Knows
  UNION ALL
  SELECT person2_id AS a, person1_id AS b FROM Knows
),
friends AS (
  SELECT b AS fid FROM edges WHERE a = 933
),
counts AS (
  SELECT a AS pid, COUNT(*) AS cnt
  FROM edges
  WHERE a IN (SELECT fid FROM friends)
  GROUP BY a
)
SELECT p.first_name, p.last_name, c.cnt
FROM counts c
JOIN Person p ON p.id = c.pid
ORDER BY c.cnt DESC, p.id ASC
LIMIT 3
--@ agent-fit-070 SAME
WITH friends AS (
  SELECT CASE WHEN person1_id = 933 THEN person2_id ELSE person1_id END AS fid
  FROM Knows
  WHERE person1_id = 933 OR person2_id = 933
),
all_edges AS (
  SELECT person1_id AS pid, person2_id AS other FROM Knows
  UNION ALL
  SELECT person2_id AS pid, person1_id AS other FROM Knows
),
counts AS (
  SELECT pid, COUNT(*) AS cnt
  FROM all_edges
  WHERE pid IN (SELECT fid FROM friends)
  GROUP BY pid
)
SELECT p.first_name, p.last_name, c.cnt
FROM counts c
JOIN Person p ON p.id = c.pid
ORDER BY c.cnt DESC, p.id ASC
LIMIT 3
--@ agent-fit-071 SAME
SELECT p.first_name, p.last_name, p.birth_year
FROM Person p
JOIN (
  SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 933
  UNION
  SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 933
) f ON p.id = f.friend_id
ORDER BY p.birth_year ASC, p.id ASC
LIMIT 1
--@ agent-fit-072 SAME
SELECT p.first_name, p.last_name, p.birth_year
FROM Person p
JOIN (
    SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 933
    UNION
    SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 933
) f ON f.friend_id = p.id
ORDER BY p.birth_year ASC, p.id ASC
LIMIT 1
--@ agent-fit-073 SAME
SELECT COUNT(*) AS person_count FROM Person
--@ agent-fit-074 SAME
SELECT gender, COUNT(*) AS count
FROM Person
GROUP BY gender
ORDER BY gender ASC
--@ agent-fit-075 SAME
SELECT COUNT(*) AS count
FROM Person
WHERE gender = 'female'
  AND birth_year >= 1985
--@ agent-fit-076 SAME
SELECT AVG(birth_year) AS avg_birth_year
FROM Person
WHERE gender = 'male'
--@ agent-fit-077 SAME
SELECT AVG(birth_year) AS avg_birth_year FROM Person WHERE gender = 'male'
--@ agent-fit-078 SAME
SELECT since_year AS year, COUNT(*) AS friendship_count
FROM Knows
GROUP BY since_year
ORDER BY since_year ASC
--@ agent-fit-079 SAME
SELECT COUNT(*) AS count
FROM Person
WHERE UPPER(first_name) LIKE 'A%'
--@ agent-fit-080 SAME
SELECT COUNT(*) AS forum_count
FROM Forum
WHERE title LIKE 'Album%'
--@ agent-fit-081 SAME
SELECT COUNT(*) AS tag_count
FROM Tag
WHERE name LIKE '%The%'
--@ agent-fit-082 SAME
SELECT COUNT(*) AS count
FROM Tag
WHERE name LIKE '%The%'
--@ agent-fit-083 SAME
SELECT c.name AS city_name, COUNT(p.id) AS person_count
FROM City c
JOIN Person p ON p.city_id = c.id
GROUP BY c.id, c.name
ORDER BY person_count DESC, city_name ASC
LIMIT 1
--@ agent-fit-084 SAME
SELECT c.name AS city_name, COUNT(p.id) AS person_count
FROM City c
JOIN Person p ON p.city_id = c.id
GROUP BY c.id, c.name
ORDER BY person_count DESC, c.name ASC
LIMIT 1
--@ agent-fit-085 SAME
SELECT co.name AS country_name, COUNT(ci.id) AS city_count
FROM Country co
JOIN City ci ON ci.country_id = co.id
GROUP BY co.id, co.name
ORDER BY city_count DESC, country_name ASC
LIMIT 5
--@ agent-fit-086 SAME
lacks: count cities per country, including countries with zero cities? "Most cities" - top 5 by count of cities, countries with zero would not be top 5 unless fewer than 5 countries have cities. Use LEFT JOIN from Country to be safe? Top 5 with zeros included would only matter if fewer than 5 countries have cities; using a LEFT JOIN with COUNT(City.id) handles that correctly.

```sql
SELECT co.name AS country_name, COUNT(ci.id) AS city_count
FROM Country co
LEFT JOIN City ci ON ci.country_id = co.id
GROUP BY co.id, co.name
ORDER BY city_count DESC, country_name ASC
LIMIT 5;
```
--@ agent-fit-087 SAME
SELECT p.first_name, p.last_name, COUNT(*) AS forums_moderated
FROM Forum f
JOIN Person p ON p.id = f.moderator_id
GROUP BY p.id, p.first_name, p.last_name
ORDER BY forums_moderated DESC, p.id ASC
LIMIT 1
--@ agent-fit-088 SAME
SELECT t.name AS tag_name, COUNT(DISTINCT hi.person_id) AS num_persons
FROM Tag t
JOIN HasInterest hi ON hi.tag_id = t.id
GROUP BY t.id, t.name
ORDER BY num_persons DESC, tag_name ASC
LIMIT 5
--@ agent-fit-089 SAME
SELECT t.name AS tag_name,
       COUNT(DISTINCT hi.person_id) AS interested_persons
FROM Tag t
JOIN HasInterest hi ON hi.tag_id = t.id
GROUP BY t.id, t.name
ORDER BY interested_persons DESC, tag_name ASC
LIMIT 5
--@ agent-fit-090 SAME
SELECT COUNT(*) AS count
FROM (
    SELECT person1_id AS person_id FROM Knows
    UNION
    SELECT person2_id AS person_id FROM Knows
) AS friends
--@ agent-fit-091 SAME
SELECT COUNT(*) AS person_count
FROM (
    SELECT person1_id AS person_id FROM Knows
    UNION
    SELECT person2_id AS person_id FROM Knows
) AS friends
--@ agent-fit-092 SAME
SELECT COUNT(*) AS friend_count
FROM (
    SELECT person1_id AS person_id FROM Knows
    UNION
    SELECT person2_id AS person_id FROM Knows
) AS friends
--@ agent-fit-093 SAME
WITH friendships AS (
    SELECT person1_id AS pid, person2_id AS fid FROM Knows
    UNION ALL
    SELECT person2_id AS pid, person1_id AS fid FROM Knows
)
SELECT p.first_name, p.last_name, COUNT(DISTINCT f.fid) AS friend_count
FROM friendships f
JOIN Person p ON p.id = f.pid
GROUP BY p.id, p.first_name, p.last_name
ORDER BY friend_count DESC, p.id ASC
LIMIT 3
--@ agent-fit-094 SAME
WITH friendships AS (
    SELECT person1_id AS person_id, person2_id AS friend_id FROM Knows
    UNION ALL
    SELECT person2_id AS person_id, person1_id AS friend_id FROM Knows
),
friend_counts AS (
    SELECT person_id, COUNT(*) AS num_friends
    FROM friendships
    GROUP BY person_id
)
SELECT p.first_name, p.last_name, fc.num_friends
FROM friend_counts fc
JOIN Person p ON p.id = fc.person_id
ORDER BY fc.num_friends DESC, p.id ASC
LIMIT 3
--@ agent-fit-095 SAME
WITH friends AS (
    SELECT person1_id AS person_id, person2_id AS friend_id FROM Knows
    UNION ALL
    SELECT person2_id AS person_id, person1_id AS friend_id FROM Knows
),
friend_counts AS (
    SELECT person_id, COUNT(*) AS num_friends
    FROM friends
    GROUP BY person_id
)
SELECT p.first_name, p.last_name, fc.num_friends
FROM friend_counts fc
JOIN Person p ON p.id = fc.person_id
ORDER BY fc.num_friends DESC, p.id ASC
LIMIT 3
--@ agent-fit-096 SAME
SELECT t.name
FROM HasInterest hi
JOIN Tag t ON t.id = hi.tag_id
WHERE hi.person_id = 933
ORDER BY t.name
LIMIT 5
--@ agent-fit-097 SAME
SELECT co.name AS country_name, COUNT(p.id) AS person_count
FROM Person p
JOIN City ci ON p.city_id = ci.id
JOIN Country co ON ci.country_id = co.id
GROUP BY co.id, co.name
ORDER BY person_count DESC, country_name ASC
LIMIT 5
--@ agent-fit-098 SAME
SELECT COUNT(*) AS count
FROM Person p
JOIN City c ON p.city_id = c.id
JOIN Country co ON c.country_id = co.id
WHERE p.gender = 'female'
  AND co.name = 'India'
--@ agent-fit-099 SAME
SELECT COUNT(*) AS count
FROM Person p
JOIN City c ON p.city_id = c.id
JOIN Country co ON c.country_id = co.id
WHERE co.name = 'India'
  AND p.gender = 'female'
--@ agent-fit-100 SAME
SELECT COUNT(*) AS friendship_count
FROM Knows k
JOIN Person p1 ON k.person1_id = p1.id
JOIN Person p2 ON k.person2_id = p2.id
WHERE p1.city_id = p2.city_id
--@ agent-fit-101 SAME
SELECT co.name AS country,
       COUNT(DISTINCT f.id) AS forum_count
FROM Forum f
JOIN Person p ON f.moderator_id = p.id
JOIN City c ON p.city_id = c.id
JOIN Country co ON c.country_id = co.id
GROUP BY co.id, co.name
ORDER BY forum_count DESC, country ASC
LIMIT 5
--@ agent-fit-102 SAME
SELECT c.name AS country_name,
       COUNT(DISTINCT f.id) AS forum_count
FROM Forum f
JOIN Person p ON f.moderator_id = p.id
JOIN City ci ON p.city_id = ci.id
JOIN Country c ON ci.country_id = c.id
GROUP BY c.id, c.name
ORDER BY forum_count DESC, country_name ASC
LIMIT 5
--@ agent-fit-103 SAME
SELECT t.name AS tag_name,
       COUNT(DISTINCT p.id) AS person_count
FROM Person p
JOIN City c ON p.city_id = c.id
JOIN Country co ON c.country_id = co.id
JOIN HasInterest hi ON hi.person_id = p.id
JOIN Tag t ON hi.tag_id = t.id
WHERE co.name = 'India'
GROUP BY t.id, t.name
ORDER BY person_count DESC, tag_name ASC
LIMIT 5
--@ agent-fit-104 SAME
SELECT t.name AS tag_name,
       COUNT(DISTINCT p.id) AS person_count
FROM Person p
JOIN City c ON p.city_id = c.id
JOIN Country co ON c.country_id = co.id
JOIN HasInterest hi ON hi.person_id = p.id
JOIN Tag t ON t.id = hi.tag_id
WHERE co.name = 'India'
GROUP BY t.id, t.name
ORDER BY person_count DESC, t.name ASC
LIMIT 5
--@ agent-fit-105 SAME
SELECT COUNT(DISTINCT hi.person_id) AS count
FROM HasInterest hi
JOIN Tag t ON hi.tag_id = t.id
JOIN TagClass tc ON t.tagclass_id = tc.id
WHERE tc.name = 'OfficeHolder'
--@ agent-fit-106 SAME
SELECT COUNT(*) AS friendship_count
FROM Knows k
JOIN Person p1 ON k.person1_id = p1.id
JOIN Person p2 ON k.person2_id = p2.id
WHERE (p1.gender = 'male' AND p2.gender = 'female')
   OR (p1.gender = 'female' AND p2.gender = 'male')
--@ agent-fit-107 SAME
SELECT COUNT(*) AS count
FROM Knows k
JOIN Person p1 ON k.person1_id = p1.id
JOIN Person p2 ON k.person2_id = p2.id
WHERE (p1.gender = 'male' AND p2.gender = 'female')
   OR (p1.gender = 'female' AND p2.gender = 'male')
--@ agent-fit-108 SAME
SELECT COUNT(*) AS friendship_count
FROM Knows k
JOIN Person p1 ON k.person1_id = p1.id
JOIN Person p2 ON k.person2_id = p2.id
JOIN City c1 ON p1.city_id = c1.id
JOIN City c2 ON p2.city_id = c2.id
JOIN Country co1 ON c1.country_id = co1.id
JOIN Country co2 ON c2.country_id = co2.id
WHERE co1.name = 'India' AND co2.name = 'India'
--@ agent-fit-109 SAME
SELECT COUNT(*) AS count
FROM Knows k
JOIN Person p1 ON k.person1_id = p1.id
JOIN Person p2 ON k.person2_id = p2.id
JOIN City c1 ON p1.city_id = c1.id
JOIN City c2 ON p2.city_id = c2.id
JOIN Country co1 ON c1.country_id = co1.id
JOIN Country co2 ON c2.country_id = co2.id
WHERE co1.name = 'India'
  AND co2.name = 'India'
--@ agent-fit-110 SAME
SELECT COUNT(*) AS count
FROM Knows k
JOIN Person p1 ON k.person1_id = p1.id
JOIN City c1 ON p1.city_id = c1.id
JOIN Country co1 ON c1.country_id = co1.id AND co1.name = 'India'
JOIN Person p2 ON k.person2_id = p2.id
JOIN City c2 ON p2.city_id = c2.id
JOIN Country co2 ON c2.country_id = co2.id AND co2.name = 'India'
--@ agent-fit-111 SAME
WITH friends AS (
    SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 933
    UNION
    SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 933
)
SELECT t.name AS tag_name,
       COUNT(DISTINCT f.friend_id) AS friend_count
FROM friends f
JOIN HasInterest hi ON hi.person_id = f.friend_id
JOIN Tag t ON t.id = hi.tag_id
GROUP BY t.id, t.name
ORDER BY friend_count DESC, tag_name ASC
LIMIT 5
--@ agent-fit-112 SAME
WITH friends AS (
    SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 933
    UNION
    SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 933
)
SELECT t.name, COUNT(DISTINCT hi.person_id) AS friend_count
FROM friends f
JOIN HasInterest hi ON hi.person_id = f.friend_id
JOIN Tag t ON t.id = hi.tag_id
GROUP BY t.id, t.name
ORDER BY friend_count DESC, t.name ASC
LIMIT 5
--@ agent-fit-113 SAME
SELECT COUNT(*) AS count
FROM Person p
WHERE p.city_id = (SELECT city_id FROM Person WHERE id = 933)
  AND p.id <> 933
--@ agent-fit-114 SAME
SELECT COUNT(DISTINCT friend_id) AS friend_count
FROM (
    SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 933
    UNION
    SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 933
) AS friends
--@ agent-fit-115 SAME
SELECT COUNT(*) AS friend_count
FROM (
    SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 933
    UNION
    SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 933
) AS friends
--@ agent-fit-116 SAME
WITH edges AS (
    SELECT person1_id AS a, person2_id AS b FROM Knows
    UNION ALL
    SELECT person2_id AS a, person1_id AS b FROM Knows
),
friends AS (
    SELECT DISTINCT b AS f FROM edges WHERE a = 933
),
fof AS (
    SELECT DISTINCT e.b AS p
    FROM edges e
    JOIN friends fr ON e.a = fr.f
)
SELECT COUNT(*) AS count
FROM fof
WHERE p <> 933
--@ agent-fit-117 SAME
WITH e AS (
    SELECT person1_id AS a, person2_id AS b FROM Knows
    UNION ALL
    SELECT person2_id AS a, person1_id AS b FROM Knows
),
f1 AS (
    SELECT DISTINCT b AS p FROM e WHERE a = 933
),
f2 AS (
    SELECT DISTINCT e.b AS p
    FROM f1
    JOIN e ON e.a = f1.p
)
SELECT COUNT(*) AS count
FROM f2
WHERE p <> 933
--@ agent-fit-118 SAME
WITH e AS (
    SELECT person1_id AS a, person2_id AS b FROM Knows
    UNION ALL
    SELECT person2_id AS a, person1_id AS b FROM Knows
),
f AS (
    SELECT b AS friend FROM e WHERE a = 933
)
SELECT COUNT(DISTINCT e2.b) AS count
FROM e AS e2
JOIN f ON e2.a = f.friend
WHERE e2.b <> 933
--@ agent-fit-119 SAME
WITH edges AS (
    SELECT person1_id AS a, person2_id AS b FROM Knows
    UNION ALL
    SELECT person2_id AS a, person1_id AS b FROM Knows
),
friends AS (
    SELECT DISTINCT b AS f FROM edges WHERE a = 933
),
friends_of_friends AS (
    SELECT DISTINCT e.b AS p
    FROM edges e
    JOIN friends fr ON e.a = fr.f
)
SELECT COUNT(*) AS count
FROM friends_of_friends fof
WHERE fof.p <> 933
  AND NOT EXISTS (SELECT 1 FROM friends fr WHERE fr.f = fof.p)
--@ agent-fit-120 SAME
WITH edges AS (
    SELECT person1_id AS a, person2_id AS b FROM Knows
    UNION ALL
    SELECT person2_id AS a, person1_id AS b FROM Knows
),
friends AS (
    SELECT DISTINCT b AS f FROM edges WHERE a = 933
),
fof AS (
    SELECT DISTINCT e.b AS p
    FROM edges e
    JOIN friends fr ON e.a = fr.f
)
SELECT COUNT(*) AS count
FROM fof
WHERE p <> 933
  AND p NOT IN (SELECT f FROM friends)
--@ agent-fit-121 SAME
WITH edges AS (
    SELECT person1_id AS a, person2_id AS b FROM Knows
    UNION ALL
    SELECT person2_id AS a, person1_id AS b FROM Knows
),
friends AS (
    SELECT b AS id FROM edges WHERE a = 933
)
SELECT COUNT(DISTINCT e.b) AS count
FROM edges e
WHERE e.a IN (SELECT id FROM friends)
  AND e.b <> 933
  AND e.b NOT IN (SELECT id FROM friends)
--@ agent-fit-122 SAME
SELECT COUNT(*) AS triangle_count
FROM Knows k1
JOIN Knows k2 ON k1.person2_id = k2.person1_id
JOIN Knows k3 ON k1.person1_id = k3.person1_id
             AND k2.person2_id = k3.person2_id
--@ agent-fit-123 SAME
SELECT COUNT(*) AS count
FROM Knows k1
JOIN Knows k2 ON k2.person1_id = k1.person2_id
JOIN Knows k3 ON k3.person1_id = k1.person1_id
             AND k3.person2_id = k2.person2_id
--@ agent-fit-124 SAME
WITH friends AS (
    SELECT CASE WHEN person1_id = 933 THEN person2_id ELSE person1_id END AS friend_id
    FROM Knows
    WHERE person1_id = 933 OR person2_id = 933
),
home AS (
    SELECT c.country_id
    FROM Person p
    JOIN City c ON p.city_id = c.id
    WHERE p.id = 933
)
SELECT COUNT(DISTINCT f.friend_id) AS count
FROM friends f
JOIN Person p ON p.id = f.friend_id
JOIN City c ON c.id = p.city_id
WHERE c.country_id = (SELECT country_id FROM home)
--@ agent-fit-125 SAME
WITH me AS (
  SELECT c.country_id
  FROM Person p
  JOIN City c ON p.city_id = c.id
  WHERE p.id = 933
),
friends AS (
  SELECT person2_id AS fid FROM Knows WHERE person1_id = 933
  UNION
  SELECT person1_id AS fid FROM Knows WHERE person2_id = 933
)
SELECT COUNT(DISTINCT f.fid) AS count
FROM friends f
JOIN Person p ON p.id = f.fid
JOIN City c ON c.id = p.city_id
JOIN me ON me.country_id = c.country_id
--@ agent-fit-126 SAME
WITH me AS (
    SELECT c.country_id
    FROM Person p
    JOIN City c ON p.city_id = c.id
    WHERE p.id = 933
),
friends AS (
    SELECT person2_id AS fid FROM Knows WHERE person1_id = 933
    UNION
    SELECT person1_id AS fid FROM Knows WHERE person2_id = 933
)
SELECT COUNT(*) AS friend_count
FROM friends f
JOIN Person p ON p.id = f.fid
JOIN City c ON c.id = p.city_id
JOIN me ON c.country_id = me.country_id
--@ agent-fit-127 SAME
WITH friends AS (
    SELECT person1_id AS pid, person2_id AS fid FROM Knows
    UNION ALL
    SELECT person2_id AS pid, person1_id AS fid FROM Knows
)
SELECT COUNT(*) AS count
FROM (
    SELECT pid
    FROM friends
    GROUP BY pid
    HAVING COUNT(DISTINCT fid) > 50
) AS t
--@ agent-fit-128 SAME
WITH friendships AS (
    SELECT person1_id AS pid, person2_id AS fid FROM Knows
    UNION ALL
    SELECT person2_id AS pid, person1_id AS fid FROM Knows
),
friend_counts AS (
    SELECT pid, COUNT(DISTINCT fid) AS friend_count
    FROM friendships
    GROUP BY pid
)
SELECT COUNT(*) AS count
FROM friend_counts
WHERE friend_count > 50
--@ agent-fit-129 SAME
WITH friends AS (
    SELECT person1_id AS pid FROM Knows
    UNION ALL
    SELECT person2_id AS pid FROM Knows
)
SELECT COUNT(*) AS count
FROM (
    SELECT pid
    FROM friends
    GROUP BY pid
    HAVING COUNT(*) > 50
) AS t
--@ agent-fit-130 SAME
WITH f1 AS (
    SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 933
    UNION
    SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 933
),
f2 AS (
    SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 4139
    UNION
    SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 4139
)
SELECT COUNT(*) AS common_friends
FROM f1
INNER JOIN f2 USING (friend_id)
--@ agent-fit-131 SAME
WITH f1 AS (
    SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 933
    UNION
    SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 933
),
f2 AS (
    SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 4139
    UNION
    SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 4139
)
SELECT COUNT(*) AS common_friends
FROM (
    SELECT friend_id FROM f1
    INTERSECT
    SELECT friend_id FROM f2
) AS common
--@ agent-fit-132 SAME
SELECT COUNT(*) AS friendship_count
FROM Knows k
WHERE EXISTS (
    SELECT 1
    FROM HasInterest h1
    JOIN HasInterest h2 ON h1.tag_id = h2.tag_id
    WHERE h1.person_id = k.person1_id
      AND h2.person_id = k.person2_id
)
--@ agent-fit-133 SAME
SELECT COUNT(*) AS count
FROM Knows k
WHERE EXISTS (
    SELECT 1
    FROM HasInterest h1
    JOIN HasInterest h2 ON h1.tag_id = h2.tag_id
    WHERE h1.person_id = k.person1_id
      AND h2.person_id = k.person2_id
)
--@ agent-fit-134 SAME
SELECT COUNT(*) AS friendship_count
FROM Knows k
WHERE EXISTS (
    SELECT 1
    FROM HasInterest h1
    JOIN HasInterest h2
      ON h1.tag_id = h2.tag_id
    WHERE h1.person_id = k.person1_id
      AND h2.person_id = k.person2_id
)
--@ agent-fit-135 SAME
WITH friends AS (
    SELECT CASE WHEN person1_id = 933 THEN person2_id ELSE person1_id END AS friend_id
    FROM Knows
    WHERE person1_id = 933 OR person2_id = 933
),
edges AS (
    SELECT person1_id AS a, person2_id AS b FROM Knows
    UNION ALL
    SELECT person2_id AS a, person1_id AS b FROM Knows
),
degrees AS (
    SELECT a AS person_id, COUNT(*) AS num_friends
    FROM edges
    GROUP BY a
)
SELECT p.first_name, p.last_name, d.num_friends
FROM friends f
JOIN Person p ON p.id = f.friend_id
JOIN degrees d ON d.person_id = f.friend_id
ORDER BY d.num_friends DESC, p.id ASC
LIMIT 3
--@ agent-fit-136 SAME
WITH friends AS (
    SELECT CASE WHEN person1_id = 933 THEN person2_id ELSE person1_id END AS friend_id
    FROM Knows
    WHERE person1_id = 933 OR person2_id = 933
),
degree AS (
    SELECT id, COUNT(*) AS cnt
    FROM (
        SELECT person1_id AS id FROM Knows
        UNION ALL
        SELECT person2_id AS id FROM Knows
    ) t
    GROUP BY id
)
SELECT p.first_name, p.last_name, COALESCE(d.cnt, 0) AS friend_count
FROM friends f
JOIN Person p ON p.id = f.friend_id
LEFT JOIN degree d ON d.id = f.friend_id
ORDER BY friend_count DESC, p.id ASC
LIMIT 3
--@ agent-fit-137 SAME
WITH edges AS (
    SELECT person1_id AS a, person2_id AS b FROM Knows
    UNION ALL
    SELECT person2_id AS a, person1_id AS b FROM Knows
),
friends AS (
    SELECT DISTINCT b AS friend_id FROM edges WHERE a = 933
),
degrees AS (
    SELECT a AS id, COUNT(*) AS num_friends FROM edges GROUP BY a
)
SELECT p.first_name, p.last_name, d.num_friends
FROM friends f
JOIN Person p ON p.id = f.friend_id
JOIN degrees d ON d.id = f.friend_id
ORDER BY d.num_friends DESC, p.id ASC
LIMIT 3
--@ agent-fit-138 SAME
SELECT p.first_name, p.last_name, p.birth_year
FROM Person p
WHERE p.id IN (
    SELECT person2_id FROM Knows WHERE person1_id = 933
    UNION
    SELECT person1_id FROM Knows WHERE person2_id = 933
)
ORDER BY p.birth_year ASC, p.id ASC
LIMIT 1
--@ agent-fit-139 SAME
SELECT p.first_name, p.last_name, p.birth_year
FROM Person p
JOIN (
    SELECT person2_id AS friend_id FROM Knows WHERE person1_id = 933
    UNION
    SELECT person1_id AS friend_id FROM Knows WHERE person2_id = 933
) f ON p.id = f.friend_id
ORDER BY p.birth_year ASC, p.id ASC
LIMIT 1

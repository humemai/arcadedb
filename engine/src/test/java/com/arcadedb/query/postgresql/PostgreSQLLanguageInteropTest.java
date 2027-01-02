/*
 * Copyright © 2021-present Arcade Data Ltd (info@arcadedata.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * SPDX-FileCopyrightText: 2021-present Arcade Data Ltd (info@arcadedata.com)
 * SPDX-License-Identifier: Apache-2.0
 */
package com.arcadedb.query.postgresql;

import com.arcadedb.TestHelper;
import com.arcadedb.query.opencypher.temporal.CypherDate;
import com.arcadedb.query.opencypher.temporal.CypherLocalDateTime;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code sql}, openCypher, and the {@code postgresql} language over one copy of the data: every language reads what each of them
 * inserts, updates, and deletes, the constraints that {@code CREATE TABLE} declares hold for every writer, values keep their
 * meaning across languages, and one transaction can hold statements of all three. A disabled test is a known wrong answer.
 */
class PostgreSQLLanguageInteropTest extends TestHelper {
  private static final String SQL        = "sql";
  private static final String CYPHER     = "opencypher";
  private static final String POSTGRESQL = "postgresql";

  private static final List<String> LANGUAGES = List.of(SQL, CYPHER, POSTGRESQL);

  // DOCUMENTS (openCypher HAS NONE)

  @ParameterizedTest
  @CsvSource({ "sql,sql", "sql,postgresql", "postgresql,sql", "postgresql,postgresql" })
  void documentsWrittenByOneLanguageAreReadAndChangedByAnother(final String inserter, final String changer) {
    write(SQL, "CREATE DOCUMENT TYPE doc");
    write(SQL, "CREATE PROPERTY doc.id INTEGER");
    write(SQL, "CREATE PROPERTY doc.name STRING");

    write(inserter, "INSERT INTO doc (id, name) VALUES (1, 'a'), (2, 'b')");
    assertDocuments("1|'a'", "2|'b'");

    write(changer, "UPDATE doc SET name = 'c' WHERE id = 1");
    assertDocuments("1|'c'", "2|'b'");

    write(changer, "DELETE FROM doc WHERE id = 2");
    assertDocuments("1|'c'");
  }

  private void assertDocuments(final String... expected) {
    for (final String language : List.of(SQL, POSTGRESQL))
      assertThat(lines(language, "SELECT id, name FROM doc ORDER BY id", "id", "name")).as(language).containsExactly(expected);
  }

  // VERTICES

  @ParameterizedTest
  @CsvSource({ "postgresql,sql,sql", "postgresql,sql,opencypher", "postgresql,sql,postgresql", "postgresql,opencypher,sql",
      "postgresql,opencypher,opencypher", "postgresql,opencypher,postgresql", "postgresql,postgresql,sql",
      "postgresql,postgresql,opencypher", "postgresql,postgresql,postgresql", "sql,sql,sql", "sql,sql,opencypher",
      "sql,sql,postgresql", "sql,opencypher,sql", "sql,opencypher,opencypher", "sql,opencypher,postgresql", "sql,postgresql,sql",
      "sql,postgresql,opencypher", "sql,postgresql,postgresql" })
  void verticesWrittenByOneLanguageAreReadAndChangedByAnother(final String schema, final String inserter, final String changer) {
    if (POSTGRESQL.equals(schema))
      write(POSTGRESQL, "CREATE TABLE person (id integer PRIMARY KEY, name text)");
    else {
      write(SQL, "CREATE VERTEX TYPE person");
      write(SQL, "CREATE PROPERTY person.id INTEGER");
      write(SQL, "CREATE PROPERTY person.name STRING");
    }

    insertPerson(inserter, 1, "a");
    insertPerson(inserter, 2, "b");
    assertPeople("1|'a'", "2|'b'");

    write(changer, CYPHER.equals(changer) ? "MATCH (p:person {id: 1}) SET p.name = 'c'" : "UPDATE person SET name = 'c' WHERE id = 1");
    assertPeople("1|'c'", "2|'b'");

    write(changer, CYPHER.equals(changer) ? "MATCH (p:person {id: 2}) DELETE p" : "DELETE FROM person WHERE id = 2");
    assertPeople("1|'c'");
  }

  private void insertPerson(final String language, final int id, final String name) {
    write(language, CYPHER.equals(language) ? "CREATE (:person {id: " + id + ", name: '" + name + "'})"
        : "INSERT INTO person (id, name) VALUES (" + id + ", '" + name + "')");
  }

  private void assertPeople(final String... expected) {
    for (final String language : LANGUAGES)
      assertThat(lines(language, CYPHER.equals(language) ? "MATCH (p:person) RETURN p.id AS id, p.name AS name ORDER BY id"
          : "SELECT id, name FROM person ORDER BY id", "id", "name")).as(language).containsExactly(expected);
  }

  // EDGES

  @ParameterizedTest
  @CsvSource({ "sql,sql", "sql,opencypher", "sql,postgresql", "opencypher,sql", "opencypher,opencypher", "opencypher,postgresql",
      "postgresql,sql", "postgresql,opencypher", "postgresql,postgresql" })
  void edgesWrittenByOneLanguageAreReadAndChangedByAnother(final String inserter, final String changer) {
    createEdgeTables();

    insertEdge(inserter, 1, 2, 2001);
    insertEdge(inserter, 2, 3, 2002);
    assertEdges("1|2|2001", "2|3|2002");

    write(changer, CYPHER.equals(changer) ? "MATCH ()-[k:knows {since: 2001}]->() SET k.since = 2010"
        : "UPDATE knows SET since = 2010 WHERE since = 2001");
    assertEdges("2|3|2002", "1|2|2010");

    write(changer, CYPHER.equals(changer) ? "MATCH ()-[k:knows {since: 2002}]->() DELETE k" : "DELETE FROM knows WHERE since = 2002");
    assertEdges("1|2|2010");
  }

  @ParameterizedTest
  @ValueSource(strings = { SQL, CYPHER, POSTGRESQL })
  void deletingAVertexInAnyLanguageRemovesItsEdgesForEveryLanguage(final String deleter) {
    createEdgeTables();
    insertEdge(CYPHER, 1, 2, 2001);
    insertEdge(CYPHER, 2, 3, 2002);

    write(deleter, CYPHER.equals(deleter) ? "MATCH (p:person {id: 1}) DETACH DELETE p" : "DELETE FROM person WHERE id = 1");

    assertPeople("2|'b'", "3|'c'");
    assertEdges("2|3|2002");
  }

  @ParameterizedTest
  @ValueSource(strings = { SQL, CYPHER, POSTGRESQL })
  void theUniqueEndsAndTheCheckOfAnEdgeTableHoldForEveryWriter(final String writer) {
    createEdgeTables();
    insertEdge(POSTGRESQL, 1, 2, 2001);

    assertRefused(() -> insertEdge(writer, 1, 2, 2002), "Duplicated key", "duplicate key value");
    assertRefused(() -> insertEdge(writer, 1, 3, 1800), "violates check constraint");

    assertEdges("1|2|2001");
  }

  private void createEdgeTables() {
    write(POSTGRESQL, "CREATE TABLE person (id integer PRIMARY KEY, name text)");
    write(POSTGRESQL, "CREATE TABLE knows (source_id text NOT NULL REFERENCES person (rid) ON DELETE CASCADE, "
        + "target_id text NOT NULL REFERENCES person (rid) ON DELETE CASCADE, since integer CHECK (since > 1900), "
        + "PRIMARY KEY (source_id, target_id))");
    write(POSTGRESQL, "INSERT INTO person (id, name) VALUES (1, 'a'), (2, 'b'), (3, 'c')");
  }

  private void insertEdge(final String language, final int from, final int to, final int since) {
    write(language, switch (language) {
      case SQL -> "CREATE EDGE knows FROM (SELECT FROM person WHERE id = " + from + ") TO (SELECT FROM person WHERE id = " + to
          + ") SET since = " + since;
      case CYPHER -> "MATCH (a:person {id: " + from + "}), (b:person {id: " + to + "}) CREATE (a)-[:knows {since: " + since + "}]->(b)";
      default -> "INSERT INTO knows (source_id, target_id, since) SELECT a.rid, b.rid, " + since + " FROM person a, person b "
          + "WHERE a.id = " + from + " AND b.id = " + to;
    });
  }

  private void assertEdges(final String... expected) {
    for (final String language : LANGUAGES)
      assertThat(lines(language, switch (language) {
        case SQL -> "SELECT @out.id AS a, @in.id AS b, since FROM knows ORDER BY since";
        case CYPHER -> "MATCH (a:person)-[k:knows]->(b:person) RETURN a.id AS a, b.id AS b, k.since AS since ORDER BY since";
        default -> "SELECT p.id AS a, q.id AS b, k.since AS since FROM knows k JOIN person p ON k.source_id = p.rid "
            + "JOIN person q ON k.target_id = q.rid ORDER BY since";
      }, "a", "b", "since")).as(language).containsExactly(expected);
  }

  @Test
  void aRelationshipTypeThatOpenCypherMadeIsReadAndWrittenByTheTableLanguage() {
    write(SQL, "CREATE VERTEX TYPE v");
    write(SQL, "CREATE PROPERTY v.id INTEGER");
    write(CYPHER, "CREATE (:v {id: 1})-[:rel {w: 1}]->(:v {id: 2})");
    write(SQL, "CREATE PROPERTY rel.w INTEGER");

    final String ends = "SELECT a.id AS a, b.id AS b, r.w AS w FROM rel r JOIN v a ON r.source_id = a.rid "
        + "JOIN v b ON r.target_id = b.rid ORDER BY w";
    final String match = "MATCH (a)-[r:rel]->(b) RETURN a.id AS a, b.id AS b, r.w AS w ORDER BY w";
    assertThat(lines(POSTGRESQL, "SELECT w FROM rel", "w")).containsExactly("1");

    write(POSTGRESQL, "UPDATE rel SET w = 2 WHERE w = 1");
    assertThat(lines(CYPHER, match, "a", "b", "w")).containsExactly("1|2|2");

    // the ends of an INSERT and of a join need the declaration
    write(SQL, "ALTER TYPE rel CUSTOM source_table = 'v'");
    write(SQL, "ALTER TYPE rel CUSTOM target_table = 'v'");
    write(POSTGRESQL, "INSERT INTO rel (source_id, target_id, w) SELECT a.rid, b.rid, 3 FROM v a, v b WHERE a.id = 2 AND b.id = 1");
    assertThat(lines(CYPHER, match, "a", "b", "w")).containsExactly("1|2|2", "2|1|3");
    assertThat(lines(POSTGRESQL, ends, "a", "b", "w")).containsExactly("1|2|2", "2|1|3");

    write(POSTGRESQL, "DELETE FROM rel WHERE w = 2");
    assertThat(lines(CYPHER, match, "a", "b", "w")).containsExactly("2|1|3");
  }

  // CONSTRAINTS OF CREATE TABLE AGAINST EVERY WRITER

  @ParameterizedTest
  @ValueSource(strings = { SQL, CYPHER, POSTGRESQL })
  void theKeysAndNotNullOfATableHoldForEveryWriter(final String writer) {
    write(POSTGRESQL, "CREATE TABLE item (id integer PRIMARY KEY, code text UNIQUE, name text NOT NULL)");
    write(POSTGRESQL, "INSERT INTO item VALUES (1, 'x', 'a'), (2, 'y', 'b')");
    final boolean cypher = CYPHER.equals(writer);

    assertRefused(() -> write(writer, cypher ? "CREATE (:item {id: 1, code: 'z', name: 'd'})"
        : "INSERT INTO item (id, code, name) VALUES (1, 'z', 'd')"), "Duplicated key", "duplicate key value");
    assertRefused(() -> write(writer, cypher ? "CREATE (:item {id: 3, code: 'x', name: 'd'})"
        : "INSERT INTO item (id, code, name) VALUES (3, 'x', 'd')"), "Duplicated key", "duplicate key value");
    assertRefused(() -> write(writer, cypher ? "MATCH (i:item {id: 2}) SET i.code = 'x'" : "UPDATE item SET code = 'x' WHERE id = 2"),
        "Duplicated key", "duplicate key value");
    assertRefused(() -> write(writer, cypher ? "CREATE (:item {id: 3, code: 'z'})" : "INSERT INTO item (id, code) VALUES (3, 'z')"),
        "mandatory", "null value");
    assertRefused(() -> write(writer, cypher ? "CREATE (:item {code: 'z', name: 'd'})"
        : "INSERT INTO item (code, name) VALUES ('z', 'd')"), "mandatory", "null value");
    assertRefused(() -> write(writer, cypher ? "MATCH (i:item {id: 2}) SET i.name = null" : "UPDATE item SET name = null WHERE id = 2"),
        "cannot be null", "not-null");
    if (cypher)
      assertRefused(() -> write(CYPHER, "MATCH (i:item {id: 2}) REMOVE i.name"), "mandatory");

    assertThat(lines(POSTGRESQL, "SELECT id, code, name FROM item ORDER BY id", "id", "code", "name")).containsExactly("1|'x'|'a'",
        "2|'y'|'b'");
  }

  @ParameterizedTest
  @ValueSource(strings = { SQL, CYPHER, POSTGRESQL })
  void theActionsOfForeignKeysRunForEveryWriter(final String writer) {
    write(POSTGRESQL, "CREATE TABLE parent (id integer PRIMARY KEY)");
    write(POSTGRESQL, "CREATE TABLE gone (id integer PRIMARY KEY, pid integer REFERENCES parent (id) ON DELETE CASCADE)");
    write(POSTGRESQL, "CREATE TABLE kept (id integer PRIMARY KEY, pid integer REFERENCES parent (id) ON DELETE SET NULL)");
    write(POSTGRESQL, "CREATE TABLE moved (id integer PRIMARY KEY, pid integer REFERENCES parent (id) ON UPDATE CASCADE)");
    write(POSTGRESQL, "INSERT INTO parent VALUES (1), (2)");
    write(POSTGRESQL, "INSERT INTO gone VALUES (1, 1)");
    write(POSTGRESQL, "INSERT INTO kept VALUES (1, 1)");
    write(POSTGRESQL, "INSERT INTO moved VALUES (1, 2)");
    final boolean cypher = CYPHER.equals(writer);

    write(writer, cypher ? "MATCH (p:parent {id: 1}) DETACH DELETE p" : "DELETE FROM parent WHERE id = 1");
    write(writer, cypher ? "MATCH (p:parent {id: 2}) SET p.id = 5" : "UPDATE parent SET id = 5 WHERE id = 2");

    assertThat(lines(POSTGRESQL, "SELECT id FROM gone", "id")).isEmpty();
    assertThat(lines(POSTGRESQL, "SELECT id, pid FROM kept", "id", "pid")).containsExactly("1|null");
    assertThat(lines(POSTGRESQL, "SELECT id, pid FROM moved", "id", "pid")).containsExactly("1|5");
  }

  @Test
  void aReferencedTableCannotBeEmptiedOrDroppedBySql() {
    write(POSTGRESQL, "CREATE TABLE parent (id integer PRIMARY KEY)");
    write(POSTGRESQL, "CREATE TABLE child (id integer PRIMARY KEY, pid integer REFERENCES parent (id))");
    write(POSTGRESQL, "INSERT INTO parent VALUES (1)");
    write(POSTGRESQL, "INSERT INTO child VALUES (1, 1)");

    assertRefused(() -> write(SQL, "TRUNCATE TYPE parent UNSAFE"), "violates foreign key constraint");
    assertRefused(() -> write(SQL, "DELETE FROM parent"), "violates foreign key constraint");
    assertRefused(() -> write(SQL, "DROP TYPE parent UNSAFE"), "depends on table parent");

    assertThat(lines(POSTGRESQL, "SELECT id FROM parent", "id")).containsExactly("1");
  }

  @Test
  void aNodeWithASecondLabelIsARowOfTheTableWithItsConstraints() {
    write(POSTGRESQL, "CREATE TABLE person (id integer PRIMARY KEY, name text NOT NULL, age integer CHECK (age > 0))");
    write(POSTGRESQL, "INSERT INTO person VALUES (1, 'a', 1)");
    write(CYPHER, "CREATE (:person:admin {id: 2, name: 'b', age: 2})");

    assertRefused(() -> write(CYPHER, "CREATE (:person:admin {id: 1, name: 'c', age: 1})"), "Duplicated key");
    assertRefused(() -> write(CYPHER, "CREATE (:person:admin {id: 3, name: 'c', age: -1})"), "violates check constraint");
    assertRefused(() -> write(CYPHER, "CREATE (:person:admin {id: 3, age: 1})"), "mandatory");
    assertThat(lines(POSTGRESQL, "SELECT id, name FROM person ORDER BY id", "id", "name")).containsExactly("1|'a'", "2|'b'");

    write(POSTGRESQL, "UPDATE person SET age = 9 WHERE id = 2");
    assertThat(lines(CYPHER, "MATCH (p:admin) RETURN p.age AS age", "age")).containsExactly("9");
  }

  // VALUES

  @ParameterizedTest
  @ValueSource(strings = { SQL, CYPHER, POSTGRESQL })
  void valuesOfEveryWriterAreTheSameForEveryReader(final String writer) {
    write(POSTGRESQL, "CREATE TABLE vals (id integer PRIMARY KEY, i integer, big bigint, n numeric(10,2), t text, b boolean, d date, "
        + "ts timestamp, j jsonb, tags text[], nums integer[])");
    write(writer, switch (writer) {
      case SQL -> "INSERT INTO vals SET id = 1, i = -5, big = 9223372036854775807, n = 1.005, t = 'héllo \\'q\\'', b = false, "
          + "d = '2026-03-04', ts = '2026-03-04 05:06:07.123456', j = [1, 'x', true], tags = ['a', 'b'], nums = [1, 2]";
      case CYPHER -> "CREATE (:vals {id: 1, i: -5, big: 9223372036854775807, n: 1.005, t: 'héllo \\'q\\'', b: false, "
          + "d: date('2026-03-04'), ts: localdatetime('2026-03-04T05:06:07.123456'), j: [1, 'x', true], tags: ['a', 'b'], "
          + "nums: [1, 2]})";
      default -> "INSERT INTO vals VALUES (1, -5, 9223372036854775807, 1.005, 'héllo ''q''', false, '2026-03-04', "
          + "'2026-03-04 05:06:07.123456', '[1, \"x\", true]', ARRAY['a', 'b'], ARRAY[1, 2])";
    });

    assertValues("1|-5|9223372036854775807|1.01|'héllo ''q'''|false|2026-03-04|2026-03-04T05:06:07.123456|[1, 'x', true]|['a', 'b']|[1, 2]");

    write(writer, CYPHER.equals(writer) ? "MATCH (v:vals {id: 1}) SET v.i = null, v.big = null, v.n = null, v.t = null, "
        + "v.b = null, v.d = null, v.ts = null, v.j = null, v.tags = null, v.nums = null"
        : "UPDATE vals SET i = null, big = null, n = null, t = null, b = null, d = null, ts = null, j = null, tags = null, "
            + "nums = null WHERE id = 1");

    assertValues("1|null|null|null|null|null|null|null|null|null|null");
  }

  private void assertValues(final String expected) {
    final String[] columns = { "id", "i", "big", "n", "t", "b", "d", "ts", "j", "tags", "nums" };
    final String list = String.join(", ", columns);
    for (final String language : LANGUAGES) {
      final String query = CYPHER.equals(language) ? "MATCH (v:vals) RETURN v.id AS id, v.i AS i, v.big AS big, v.n AS n, v.t AS t, "
          + "v.b AS b, v.d AS d, v.ts AS ts, v.j AS j, v.tags AS tags, v.nums AS nums" : "SELECT " + list + " FROM vals";
      assertThat(lines(language, query, columns)).as(language).containsExactly(expected);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { SQL, POSTGRESQL })
  void aJsonObjectIsAMapForEveryReader(final String writer) {
    write(POSTGRESQL, "CREATE TABLE vals (id integer PRIMARY KEY, j jsonb)");
    // openCypher writes no map as the value of a property
    write(writer, POSTGRESQL.equals(writer) ? "INSERT INTO vals VALUES (1, '{\"a\": {\"b\": 2}}')"
        : "INSERT INTO vals SET id = 1, j = {\"a\": {\"b\": 2}}");

    assertThat(lines(SQL, "SELECT j.a.b AS b FROM vals", "b")).containsExactly("2");
    assertThat(lines(CYPHER, "MATCH (v:vals) RETURN v.j.a.b AS b", "b")).containsExactly("2");
    // ->> answers text
    assertThat(lines(POSTGRESQL, "SELECT j->'a'->>'b' AS b FROM vals", "b")).containsExactly("'2'");
  }

  @ParameterizedTest
  @ValueSource(strings = { SQL, CYPHER })
  void aValueThatDoesNotFitItsColumnIsRefused(final String writer) {
    write(POSTGRESQL, "CREATE TABLE vals (id integer PRIMARY KEY, i integer, sm smallint, b boolean, t varchar(3), d date)");
    // the column, the value, and the reason of the refusal
    for (final String[] refused : new String[][] { //
        { "i", "3000000000", "is out of range for type INTEGER" }, //
        { "sm", "40000", "is out of range for type SHORT" }, //
        { "b", "'abc'", "Value is not boolean" }, //
        { "t", "'abcd'", "value too long for type character varying(3)" }, //
        { "d", "'2026-02-30'", "Text '2026-02-30' could not be parsed" } }) {
      final String column = refused[0];
      final String value = refused[1];
      assertRefused(() -> write(writer, CYPHER.equals(writer) ? "CREATE (:vals {id: 1, " + column + ": " + value + "})"
          : "INSERT INTO vals SET id = 1, " + column + " = " + value), refused[2]);
    }
    assertThat(lines(POSTGRESQL, "SELECT id FROM vals", "id")).isEmpty();
  }

  // TRANSACTIONS

  @Test
  void statementsOfThreeLanguagesCommitAndRollBackTogether() {
    write(POSTGRESQL, "CREATE TABLE item (id integer PRIMARY KEY)");

    for (final boolean commit : new boolean[] { false, true }) {
      database.begin();
      write(SQL, "INSERT INTO item SET id = 1");
      write(CYPHER, "CREATE (:item {id: 2})");
      write(POSTGRESQL, "INSERT INTO item VALUES (3)");
      // each language reads what the others have not committed yet
      assertItems("1", "2", "3");
      if (commit)
        database.commit();
      else
        database.rollback();
      assertThat(database.isTransactionActive()).isFalse();
      if (commit)
        assertItems("1", "2", "3");
      else
        assertItems();
    }
  }

  @Test
  void aBlockOfTheTableLanguageHoldsTheWritesOfTheOthers() {
    write(POSTGRESQL, "CREATE TABLE item (id integer PRIMARY KEY)");

    run(POSTGRESQL, "BEGIN");
    write(SQL, "INSERT INTO item SET id = 1");
    write(CYPHER, "CREATE (:item {id: 2})");
    run(POSTGRESQL, "ROLLBACK");
    assertItems();

    run(POSTGRESQL, "BEGIN");
    write(SQL, "INSERT INTO item SET id = 1");
    run(POSTGRESQL, "SAVEPOINT s");
    write(CYPHER, "CREATE (:item {id: 2})");
    write(SQL, "INSERT INTO item SET id = 3");
    assertItems("1", "2", "3");
    run(POSTGRESQL, "ROLLBACK TO SAVEPOINT s");
    write(CYPHER, "CREATE (:item {id: 4})");
    run(POSTGRESQL, "COMMIT");
    // the block is over: what is read now is what was committed
    assertThat(database.isTransactionActive()).isFalse();
    assertItems("1", "4");
  }

  @Test
  void aKeyTakenTwiceByTwoLanguagesIsNeverCommittedTwice() {
    write(POSTGRESQL, "CREATE TABLE item (id integer PRIMARY KEY, name text)");
    write(POSTGRESQL, "INSERT INTO item VALUES (1, 'old')");

    assertRefused(() -> database.transaction(() -> {
      write(CYPHER, "CREATE (:item {id: 2})");
      // the first write went through, so the refusal below is about the second
      assertThat(lines(CYPHER, "MATCH (i:item {id: 2}) RETURN i.id AS id", "id")).containsExactly("2");
      write(SQL, "INSERT INTO item SET id = 2");
    }), "Duplicated key");
    assertItems("1");

    // a key that one language frees is free for the next statement of another
    database.transaction(() -> {
      write(SQL, "DELETE FROM item WHERE id = 1");
      write(CYPHER, "CREATE (:item {id: 1, name: 'new'})");
    });
    assertItems("1");
    for (final String language : LANGUAGES)
      assertThat(lines(language, CYPHER.equals(language) ? "MATCH (i:item) RETURN i.name AS name" : "SELECT name FROM item",
          "name")).as(language).containsExactly("'new'");
  }

  private void assertItems(final String... expected) {
    for (final String language : LANGUAGES)
      assertThat(lines(language, CYPHER.equals(language) ? "MATCH (i:item) RETURN i.id AS id ORDER BY id"
          : "SELECT id FROM item ORDER BY id", "id")).as(language).containsExactly(expected);
  }

  @Test
  void aStatementDoesNotReportTheViolationOfAnEarlierStatementOfAnotherLanguage() {
    write(POSTGRESQL, "CREATE TABLE parent (id integer PRIMARY KEY)");
    write(POSTGRESQL, "CREATE TABLE child (id integer PRIMARY KEY, pid integer REFERENCES parent (id))");
    write(POSTGRESQL, "CREATE TABLE other (id integer PRIMARY KEY)");

    database.begin();
    try {
      write(SQL, "INSERT INTO child SET id = 1, pid = 7");
      write(POSTGRESQL, "INSERT INTO other VALUES (1)");
      write(POSTGRESQL, "WITH added AS (INSERT INTO other VALUES (2) RETURNING id) SELECT id FROM added");
      write(POSTGRESQL, "TRUNCATE other");
      // the violation is still pending: the commit is what reports it
      assertRefused(database::commit, "violates foreign key constraint");
    } finally {
      if (database.isTransactionActive())
        database.rollback();
    }

    assertThat(lines(POSTGRESQL, "SELECT id FROM child", "id")).isEmpty();
    assertThat(lines(POSTGRESQL, "SELECT id FROM other", "id")).isEmpty();
  }

  @Test
  void anActionOwedByAnEarlierStatementDoesNotReachRowsWrittenLater() {
    write(POSTGRESQL, "CREATE TABLE parent (id integer PRIMARY KEY)");
    write(POSTGRESQL, "CREATE TABLE child (id integer PRIMARY KEY, pid integer REFERENCES parent (id) ON UPDATE CASCADE)");
    write(POSTGRESQL, "INSERT INTO parent VALUES (1)");
    write(POSTGRESQL, "INSERT INTO child VALUES (1, 1)");

    database.transaction(() -> {
      write(SQL, "UPDATE parent SET id = 2 WHERE id = 1");
      write(POSTGRESQL, "INSERT INTO parent VALUES (1)");
      write(POSTGRESQL, "INSERT INTO child VALUES (2, 1)");
    });

    assertThat(lines(POSTGRESQL, "SELECT id, pid FROM child ORDER BY id", "id", "pid")).containsExactly("1|2", "2|1");
  }

  @Test
  void aDeferredCheckOfAnotherLanguageStillRefusesASchemaChange() {
    write(POSTGRESQL, "CREATE TABLE parent (id integer PRIMARY KEY)");
    write(POSTGRESQL,
        "CREATE TABLE child (id integer PRIMARY KEY, pid integer REFERENCES parent (id) DEFERRABLE INITIALLY DEFERRED)");
    write(POSTGRESQL, "CREATE TABLE other (id integer PRIMARY KEY)");

    database.begin();
    try {
      write(SQL, "INSERT INTO child SET id = 1, pid = 7");
      write(POSTGRESQL, "INSERT INTO other VALUES (1)");
      assertRefused(() -> write(POSTGRESQL, "TRUNCATE child"), "pending trigger events");
    } finally {
      database.rollback();
    }
  }

  @Test
  void aCheckThatHoldsIsNotCarriedPastARenameOfItsTable() {
    write(POSTGRESQL, "CREATE TABLE parent (id integer PRIMARY KEY)");
    write(POSTGRESQL, "CREATE TABLE child (id integer PRIMARY KEY, pid integer REFERENCES parent (id))");
    write(POSTGRESQL, "CREATE TABLE other (id integer PRIMARY KEY)");
    write(POSTGRESQL, "INSERT INTO parent VALUES (1)");

    database.transaction(() -> {
      write(SQL, "INSERT INTO child SET id = 1, pid = 1");
      write(POSTGRESQL, "INSERT INTO other VALUES (1)");
      write(POSTGRESQL, "ALTER TABLE parent RENAME TO renamed");
    });

    assertThat(lines(POSTGRESQL, "SELECT pid FROM child", "pid")).containsExactly("1");
  }

  // KNOWN WRONG ANSWERS

  @Test
  @Disabled("humemai/arcadedb#1106: sql and openCypher cut 1.7 to 1 and take 5 for a boolean; PostgreSQL gives 2 and refuses")
  void sqlAndOpenCypherConvertNumbersAsPostgreSqlDoes() {
    write(POSTGRESQL, "CREATE TABLE vals (id integer PRIMARY KEY, i integer, b boolean)");
    write(SQL, "INSERT INTO vals SET id = 1, i = 1.7");
    write(CYPHER, "CREATE (:vals {id: 2, i: 1.7})");

    assertThat(lines(POSTGRESQL, "SELECT i FROM vals ORDER BY id", "i")).containsExactly("2", "2");
    assertRefused(() -> write(SQL, "INSERT INTO vals SET id = 3, b = 5"), "boolean", "Boolean", "BOOLEAN");
    assertRefused(() -> write(CYPHER, "CREATE (:vals {id: 4, b: 5})"), "boolean", "Boolean", "BOOLEAN");
  }

  @Test
  @Disabled("humemai/arcadedb#1107: a DATETIME property of sql is listed with precision 6 and keeps milliseconds")
  void aDatetimeOfSqlKeepsThePrecisionThatTheCatalogReports() {
    write(SQL, "CREATE VERTEX TYPE event");
    write(SQL, "CREATE PROPERTY event.at DATETIME");
    write(POSTGRESQL, "INSERT INTO event (at) VALUES ('2026-03-04 05:06:07.123956')");

    final List<String> precision = lines(POSTGRESQL,
        "SELECT datetime_precision FROM information_schema.columns WHERE table_name = 'event' AND column_name = 'at'",
        "datetime_precision");
    assertThat(precision).hasSize(1).first().isIn("3", "6");
    // listed with milliseconds the value is what the storage keeps of it, listed with microseconds it is the value itself
    assertThat(lines(POSTGRESQL, "SELECT at FROM event", "at")).containsExactly(
        precision.contains("3") ? "2026-03-04T05:06:07.123" : "2026-03-04T05:06:07.123956");
  }

  // HELPERS

  /** Runs the statement in the open transaction, or in one of its own. */
  private void write(final String language, final String statement) {
    if (database.isTransactionActive())
      run(language, statement);
    else
      database.transaction(() -> run(language, statement));
  }

  private void run(final String language, final String statement) {
    try (final ResultSet resultSet = database.command(language, statement)) {
      while (resultSet.hasNext())
        resultSet.next();
    }
  }

  private List<String> lines(final String language, final String query, final String... columns) {
    final List<String> lines = new ArrayList<>();
    try (final ResultSet resultSet = database.query(language, query)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> values = new ArrayList<>(columns.length);
        for (final String column : columns) {
          assertThat(row.getPropertyNames()).as(query).contains(column);
          values.add(text(row.getProperty(column)));
        }
        lines.add(String.join("|", values));
      }
    }
    return lines;
  }

  /**
   * One spelling for a value and its type: the numeric classes are alike, so are arrays and lists, and so are the classes of one
   * date or time, but a string is quoted, so that it never passes for a boolean, a number, a null, a date, or a list.
   */
  private static String text(final Object value) {
    if (value == null)
      return "null";
    if (value instanceof String || value instanceof Character)
      return "'" + value.toString().replace("'", "''") + "'";
    if (value instanceof Number number)
      return new BigDecimal(number.toString()).stripTrailingZeros().toPlainString();
    // openCypher answers dates and times in classes of its own
    if (value instanceof CypherDate date)
      return date.getValue().toString();
    if (value instanceof CypherLocalDateTime dateTime)
      return dateTime.getValue().toString();
    if (value instanceof Boolean || value instanceof Temporal)
      return value.toString();
    if (value instanceof Collection<?> collection)
      return collection.stream().map(PostgreSQLLanguageInteropTest::text).toList().toString();
    if (value.getClass().isArray()) {
      final List<String> items = new ArrayList<>();
      for (int i = 0; i < Array.getLength(value); i++)
        items.add(text(Array.get(value, i)));
      return items.toString();
    }
    if (value instanceof Map<?, ?> map) {
      final Map<String, String> sorted = new TreeMap<>();
      map.forEach((key, item) -> sorted.put(text(key), text(item)));
      return sorted.toString();
    }
    return value.getClass().getName() + ":" + value;
  }

  private static void assertRefused(final Runnable write, final String... fragments) {
    assertThatThrownBy(write::run).satisfies(error -> {
      final StringBuilder messages = new StringBuilder();
      for (Throwable cause = error; cause != null; cause = cause.getCause())
        messages.append(cause.getMessage()).append('\n');
      assertThat(messages.toString()).containsAnyOf(fragments);
    });
  }
}

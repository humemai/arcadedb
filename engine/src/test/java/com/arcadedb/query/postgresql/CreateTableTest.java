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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.exception.AlreadyExistsException;
import com.arcadedb.exception.ErrorCategory;
import com.arcadedb.query.OperationType;
import com.arcadedb.query.QueryEngine;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.Type;
import com.arcadedb.schema.VertexType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code CREATE TABLE} (fork issue #118): the type each accepted form makes, what the schema keeps for every language, and the
 * SQLSTATE of each refusal. The comparison of the answers with PostgreSQL 18 is {@code PostgreSQLCreateTableTest} of the
 * {@code postgresw} module.
 */
class CreateTableTest extends TestHelper {
  private static final String PERSON = "CREATE TABLE person (id bigint PRIMARY KEY, name text NOT NULL, city varchar DEFAULT 'Delft')";
  private static final String KNOWS = "CREATE TABLE knows (source_id text NOT NULL REFERENCES person (rid) ON DELETE CASCADE,"
      + " target_id text NOT NULL REFERENCES person (rid) ON DELETE CASCADE, since int, PRIMARY KEY (source_id, target_id))";

  @Test
  void aTableIsAVertexTypeThatOpenCypherMatches() {
    run(PERSON);
    run("INSERT INTO person VALUES (1, 'Ada')");

    assertThat(database.getSchema().getType("person")).isInstanceOf(VertexType.class);
    assertThat(columns("SELECT * FROM person")).containsExactly("id", "name", "city");
    assertThat(lines("SELECT * FROM person")).containsExactly("1|Ada|Delft");
    assertThat(rows("SELECT rid FROM person").get(0).<String>getProperty("rid")).startsWith("#");
    try (final ResultSet matched = database.query("opencypher", "MATCH (p:person) RETURN p.name AS name")) {
      assertThat(matched.next().<String>getProperty("name")).isEqualTo("Ada");
    }
  }

  @Test
  void theSchemaKeepsTheConstraintsForEveryLanguage() {
    run(PERSON);
    database.transaction(() -> database.command("sql", "INSERT INTO person SET id = 1, name = 'Ada'").close());

    assertThat(lines("SELECT city FROM person")).containsExactly("Delft");
    assertThatThrownBy(() -> database.transaction(() -> database.command("sql", "INSERT INTO person SET id = 2").close()))
        .hasMessageContaining("name");
    assertThatThrownBy(() -> database.transaction(
        () -> database.command("sql", "INSERT INTO person SET id = 1, name = 'Bob'").close())).hasMessageContaining("Duplicated");
    assertState("INSERT INTO person (id, name) VALUES (1, 'Bob')", "23505");
    assertState("INSERT INTO person (id) VALUES (2)", "23502");
    assertState("INSERT INTO person (name) VALUES ('Cy')", "23502");
  }

  @Test
  void theCatalogDescribesTheDeclarationAfterAReopen() {
    run("CREATE TABLE t (b int, a text DEFAULT 'it''s \\ here', c int8 DEFAULT -5, d bool DEFAULT true, e numeric DEFAULT 1.5,"
        + " f float8 DEFAULT 2, g text[], h jsonb, i timestamp, j date, k bytea, l smallint, m real,"
        + " CONSTRAINT t_key PRIMARY KEY (b, a), UNIQUE (c))");
    reopenDatabase();
    run("INSERT INTO t (b) VALUES (1)");

    assertThat(lines("SELECT a, c, d, e, f FROM t")).containsExactly("it's \\ here|-5|true|1.5|2.0");
    assertThat(lines("SELECT column_name, data_type, is_nullable, column_default FROM information_schema.columns"
        + " WHERE table_name = 't' ORDER BY ordinal_position")).containsExactly(
        "b|integer|NO|null", "a|text|NO|'it''s \\ here'::text", "c|bigint|YES|'-5'::integer", "d|boolean|YES|true",
        "e|numeric|YES|1.5", "f|double precision|YES|2", "g|ARRAY|YES|null", "h|jsonb|YES|null",
        "i|timestamp without time zone|YES|null", "j|date|YES|null", "k|bytea|YES|null", "l|smallint|YES|null",
        "m|real|YES|null");
    assertThat(lines("SELECT constraint_name, constraint_type FROM information_schema.table_constraints"
        + " WHERE table_name = 't' AND constraint_type <> 'CHECK' ORDER BY constraint_name")).containsExactly("t_c_key|UNIQUE",
        "t_key|PRIMARY KEY");
    assertState("INSERT INTO t (b, a) VALUES (1, 'it''s \\ here')", "23505");
    run("INSERT INTO t (b, a, c) VALUES (2, 'x', NULL), (3, 'y', NULL)");
  }

  @Test
  void aTableThatDeclaresBothEndsIsAnEdgeType() {
    run(PERSON);
    run(KNOWS);
    assertThat(database.getSchema().getType("knows")).isInstanceOf(EdgeType.class);
    run("INSERT INTO person (id, name) VALUES (1, 'Ada'), (2, 'Bob')");
    run("INSERT INTO knows SELECT a.rid, b.rid, 2020 FROM person a, person b WHERE a.id = 1 AND b.id = 2");

    assertThat(columns("SELECT * FROM knows")).containsExactly("source_id", "target_id", "since");
    assertState("INSERT INTO knows SELECT a.rid, b.rid, 2021 FROM person a, person b WHERE a.id = 1 AND b.id = 2", "23505");
    try (final ResultSet matched = database.query("opencypher", "MATCH (:person {id: 1})-[k:knows]->(q:person) RETURN q.id AS id")) {
      assertThat(matched.next().<Long>getProperty("id")).isEqualTo(2L);
    }
    assertThat(lines("SELECT table_name, constraint_name, constraint_type FROM information_schema.table_constraints"
        + " WHERE constraint_type <> 'CHECK' ORDER BY table_name, constraint_name")).containsExactly("knows|knows_pkey|PRIMARY KEY",
        "knows|knows_source_id_fkey|FOREIGN KEY", "knows|knows_target_id_fkey|FOREIGN KEY", "person|person_pkey|PRIMARY KEY",
        "person|person_rid_key|UNIQUE");
    // the record id is listed once an edge table refers to the table, and stays out of *
    assertThat(lines("SELECT column_name FROM information_schema.columns WHERE table_name = 'person' ORDER BY ordinal_position"))
        .containsExactly("id", "name", "city", "rid");
    assertThat(columns("SELECT * FROM person")).containsExactly("id", "name", "city");

    run("DELETE FROM person WHERE id = 2");
    assertThat(lines("SELECT count(*) FROM knows")).containsExactly("0");
  }

  @Test
  void theEndsCanBeTableConstraintsWithNames() {
    run(PERSON);
    run("CREATE TABLE likes (id bigint PRIMARY KEY, source_id text NOT NULL, target_id text NOT NULL,"
        + " CONSTRAINT likes_from FOREIGN KEY (source_id) REFERENCES public.person (rid) ON DELETE CASCADE,"
        + " FOREIGN KEY (target_id) REFERENCES person (rid) ON UPDATE NO ACTION ON DELETE CASCADE, UNIQUE (source_id, target_id))");

    assertThat(columns("SELECT * FROM likes")).containsExactly("id", "source_id", "target_id");
    assertThat(lines("SELECT constraint_name FROM information_schema.table_constraints WHERE table_name = 'likes'"
        + " AND constraint_type <> 'CHECK' ORDER BY constraint_name")).containsExactly("likes_from", "likes_pkey",
        "likes_source_id_target_id_key", "likes_target_id_fkey");
  }

  @Test
  void anEdgeTableCanReferToATableWithoutAColumnId() {
    run("CREATE TABLE tag (name text)");
    run("CREATE TABLE topic (tid bigint PRIMARY KEY)");
    run("INSERT INTO tag (name) VALUES ('red')");
    run("INSERT INTO topic (tid) VALUES (7)");
    // the record id reads as rid and not as id (fork issue #240), and the catalog lists it only once a foreign key refers to
    // the table
    assertThat(lines("SELECT rid IS NOT NULL, name FROM tag")).containsExactly("true|red");
    assertState("SELECT id FROM tag", "42703");
    assertThat(lines("SELECT column_name FROM information_schema.columns WHERE table_name = 'tag' ORDER BY ordinal_position"))
        .containsExactly("name");

    run("CREATE TABLE tagged (source_id text NOT NULL REFERENCES tag (rid) ON DELETE CASCADE,"
        + " target_id text NOT NULL REFERENCES topic (rid) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))");
    run("INSERT INTO tagged SELECT t.rid, p.rid FROM tag t, topic p");

    assertThat(columns("SELECT * FROM tag")).containsExactly("name");
    assertThat(lines("SELECT t.name, p.tid FROM tag t JOIN tagged x ON x.source_id = t.rid JOIN topic p ON x.target_id = p.rid"))
        .containsExactly("red|7");
    // the catalog lists the column that the foreign keys refer to
    assertThat(lines("SELECT table_name, column_name FROM information_schema.columns WHERE table_name IN ('tag', 'topic')"
        + " ORDER BY table_name, ordinal_position")).containsExactly("tag|name", "tag|rid", "topic|tid", "topic|rid");
    assertThat(lines("SELECT constraint_name, unique_constraint_name FROM information_schema.referential_constraints"
        + " ORDER BY constraint_name")).containsExactly("tagged_source_id_fkey|tag_rid_key", "tagged_target_id_fkey|topic_rid_key");
    // the engine gives the record id, and there is no column id to write
    assertState("INSERT INTO tag (rid, name) VALUES ('#1:0', 'x')", "428C9");
    assertState("UPDATE tag SET rid = '#1:0'", "428C9");
    assertState("INSERT INTO tag (id, name) VALUES ('#1:0', 'x')", "42703");
    assertState("UPDATE tag SET id = '#1:0'", "42703");
    // a record id needs no index: CREATE INDEX keeps the name only (fork issue #125)
    run("CREATE UNIQUE INDEX tag_by_rid ON tag (rid)");
    assertState("CREATE INDEX tag_by_rid ON tag (rid)", "42P07");
    assertState("CREATE INDEX tag_by_id ON tag (id)", "42703");
    assertThat(database.getSchema().getType("tag").getAllIndexes(true)).isEmpty();

    run("DELETE FROM tag WHERE name = 'red'");
    assertThat(lines("SELECT count(*) FROM tagged")).containsExactly("0");
  }

  @Test
  void aTableWithAColumnRidOfItsOwnCannotBeReferredTo() {
    run("CREATE TABLE tag (rid int, name text)");

    // that rid is a column like another, and a key an end refers to has to be unique (fork issue #213)
    assertState("CREATE TABLE tagged (source_id text NOT NULL REFERENCES tag (rid) ON DELETE CASCADE,"
        + " target_id text NOT NULL REFERENCES tag (rid) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))", "42830");
  }

  @Test
  void anEndThatRefersToADocumentTypeOrALinkTableMakesNoEdge() {
    database.command("sql", "CREATE DOCUMENT TYPE note");
    database.command("sql", "CREATE PROPERTY note.id INTEGER");
    database.command("sql", "CREATE INDEX ON note (id) UNIQUE");
    run("CREATE TABLE city (id int PRIMARY KEY)");
    run("CREATE TABLE road (id int PRIMARY KEY, source_id int NOT NULL REFERENCES city, target_id int NOT NULL REFERENCES city, UNIQUE (source_id, target_id))");
    // with a row it stays a link table when another table refers to it
    run("INSERT INTO city VALUES (1)");
    run("INSERT INTO road VALUES (1, 1, 1)");

    run("CREATE TABLE cites (source_id int NOT NULL REFERENCES note (id),"
        + " target_id int NOT NULL REFERENCES city (id), PRIMARY KEY (source_id, target_id))");
    run("CREATE TABLE closes (source_id int NOT NULL REFERENCES city (id),"
        + " target_id int NOT NULL REFERENCES road (id), PRIMARY KEY (source_id, target_id))");
    // an edge ends at a vertex, so these two are ordinary tables
    assertThat(database.getSchema().getType("cites")).isInstanceOf(VertexType.class);
    assertThat(database.getSchema().getType("closes")).isInstanceOf(VertexType.class);
  }

  @Test
  void aTypeThatSqlMadeWithoutAPropertyIdHasTheRecordIdAsId() {
    database.command("sql", "CREATE VERTEX TYPE tag");
    database.command("sql", "CREATE PROPERTY tag.name STRING");

    run("CREATE TABLE tagged (source_id text NOT NULL REFERENCES tag (rid) ON DELETE CASCADE,"
        + " target_id text NOT NULL REFERENCES tag (rid) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))");
    try (final var inserted = database.command("postgresql", "INSERT INTO tag (name) VALUES ('red') RETURNING rid")) {
      assertThat(inserted.next().<String>getProperty("rid")).startsWith("#");
    }
    run("INSERT INTO tagged SELECT rid, rid FROM tag");

    assertThat(columns("SELECT * FROM tag")).containsExactly("id", "name");
    assertThat(lines("SELECT t.name FROM tagged x JOIN tag t ON x.source_id = t.rid")).containsExactly("red");
    assertThat(lines("SELECT column_name FROM information_schema.key_column_usage WHERE constraint_name = 'tag_pkey'"))
        .containsExactly("id");
    assertThat(lines("SELECT t.name FROM tagged x JOIN tag t ON x.source_id = t.id")).containsExactly("red");
  }

  @Test
  void aVectorKeepsItsDimensionsInEveryLanguage() {
    run("CREATE TABLE memory (id int PRIMARY KEY, embedding vector(3))");
    run("INSERT INTO memory VALUES (1, '[1,0,0]')");

    assertState("INSERT INTO memory VALUES (2, '[1,0]')", "22000");
    assertState("UPDATE memory SET embedding = '[1,0,0,0]'", "22000");
    assertThatThrownBy(() -> database.transaction(
        () -> database.command("sql", "INSERT INTO memory SET id = 3, embedding = [1.0, 2.0]").close())).hasMessageContaining(
        "embedding");
  }

  /** {@code date[]} and {@code timestamp[]} are the lists that {@code sql} declares for them (fork issue #155). */
  @Test
  void aListOfDatesOrOfTimestampsIsAColumn() {
    run("CREATE TABLE calendar (cid int PRIMARY KEY, days date[], moments timestamp[] NOT NULL)");

    final DocumentType calendar = database.getSchema().getType("calendar");
    assertThat(calendar.getProperty("days").getType()).isEqualTo(Type.LIST);
    assertThat(calendar.getProperty("days").getOfType()).isEqualTo("DATE");
    assertThat(calendar.getProperty("moments").getType()).isEqualTo(Type.LIST);
    assertThat(calendar.getProperty("moments").getOfType()).isEqualTo("DATETIME_MICROS");
    assertThat(lines("SELECT column_name, udt_name, is_nullable FROM information_schema.columns"
        + " WHERE table_name = 'calendar' ORDER BY ordinal_position"))
        .containsExactly("cid|int4|NO", "days|_date|YES", "moments|_timestamp|NO");

    run("INSERT INTO calendar VALUES (1, '{2026-01-05,2026-02-01}', ARRAY['2026-01-05 10:20:30.123456'::timestamp])");
    final Result row = rows("SELECT days, moments FROM calendar").get(0);
    assertThat(row.<List<Object>>getProperty("days")).containsExactly(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 2, 1));
    // the record keeps the microsecond
    assertThat(row.<List<Object>>getProperty("moments"))
        .containsExactly(LocalDateTime.of(2026, 1, 5, 10, 20, 30, 123_456_000));
    assertState("INSERT INTO calendar (cid, moments) VALUES (2, NULL)", "23502");
    assertState("INSERT INTO calendar (cid) VALUES (2)", "23502");
  }

  @Test
  void aNameThatIsTakenIsRefusedUnlessTheStatementAllowsIt() {
    database.getSchema().createVertexType("Person");

    assertTaken("CREATE TABLE person (a int)", "42P07", AlreadyExistsException.Kind.TYPE);
    assertTaken("CREATE TABLE \"Person\" (a int)", "42P07", AlreadyExistsException.Kind.TYPE);
    run("CREATE TABLE IF NOT EXISTS person (a int)");
    assertThat(database.getSchema().getType("Person").getPropertyNames()).isEmpty();
    run("CREATE TABLE other (a int CONSTRAINT other_a UNIQUE)");
    assertTaken("CREATE TABLE t (a int CONSTRAINT other UNIQUE)", "42P07", AlreadyExistsException.Kind.TYPE);
    assertTaken("CREATE TABLE t (a int CONSTRAINT k UNIQUE, b int CONSTRAINT k UNIQUE)", "42P07",
        AlreadyExistsException.Kind.INDEX);
    assertThat(database.getSchema().existsType("t")).isFalse();
  }

  @Test
  void aConstraintNameThatIsTakenIsAConflict() {
    run("CREATE TABLE tag (name text)");

    assertTaken("CREATE TABLE tagged (source_id text NOT NULL CONSTRAINT ends REFERENCES tag (rid) ON DELETE CASCADE,"
            + " target_id text NOT NULL CONSTRAINT ends REFERENCES tag (rid) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))", "42710",
        AlreadyExistsException.Kind.CONSTRAINT);
    assertThat(database.getSchema().existsType("tagged")).isFalse();
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
      "CREATE TABLE t (a int, a text); 42701",
      "CREATE TABLE t (xmin int); 42701",
      "CREATE TABLE t (a int, UNIQUE (b)); 42703",
      "CREATE TABLE t (a int, UNIQUE (a, a)); 42701",
      "CREATE TABLE t (a int PRIMARY KEY, b int PRIMARY KEY); 42P16",
      "CREATE TABLE t (a int NULL NOT NULL); 42601",
      "CREATE TABLE t (a int NULL PRIMARY KEY); 42601",
      "CREATE TABLE t (a int DEFAULT 1 DEFAULT 2); 42601",
      "CREATE TABLE t (a int,); 42601",
      "CREATE TABLE t (a int DEFAULT 'x'); 22P02",
      "CREATE TABLE t (a smallint DEFAULT '100000'); 22003",
      "CREATE TABLE t (a int DEFAULT true); 42804",
      "CREATE TABLE t (a vector(0)); 22023", "CREATE TABLE t (a varchar(0)); 22023",
      "CREATE TABLE t (a numeric(1001)); 22023", "CREATE TABLE t (a numeric(1, 2, 3)); 22023",
      "CREATE TABLE nowhere.t (a int); 3F000",
      "CREATE TABLE t (source_id text NOT NULL REFERENCES nobody (rid) ON DELETE CASCADE, target_id text NOT NULL REFERENCES nobody (rid) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id)); 42P01" })
  void anErrorOfPostgreSqlKeepsItsState(final String statement, final String sqlState) {
    assertState(statement, sqlState);
    assertThat(database.getSchema().existsType("t")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = { "CREATE TEMP TABLE t (a int)", "CREATE UNLOGGED TABLE t (a int)", "CREATE TABLE t ()",
      "CREATE TABLE t (a serial[])", "CREATE TABLE t (a timetz)", "CREATE TABLE t (a char(3)[])",
      "CREATE TABLE t (a varchar(5)[])", "CREATE TABLE t (a numeric(10, 2)[])", "CREATE TABLE t (a int[][])",
      "CREATE TABLE t (a varchar(2) DEFAULT 'abc')", "CREATE TABLE t (a numeric(3, 1) DEFAULT 1234)",
      "CREATE TABLE t (a timestamptz[])", "CREATE TABLE t (a date[][])", "CREATE TABLE t (a date[] UNIQUE)",
      "CREATE TABLE t (a int CHECK (a > 0) NO INHERIT)", "CREATE TABLE t (a int, CHECK (a > 0) NOT ENFORCED)",
      "CREATE TABLE t (a timestamptz CHECK (a < now()))",
      "CREATE TABLE t (a int GENERATED ALWAYS AS (1) VIRTUAL)",
      "CREATE TABLE t (a int GENERATED BY DEFAULT AS IDENTITY (INCREMENT BY 100))", "CREATE TABLE t (a text COLLATE \"en_US\")",
      "CREATE TABLE t (a int UNIQUE DEFERRABLE)", "CREATE TABLE t (a int, UNIQUE (a) DEFERRABLE)",
      "CREATE TABLE t (a int UNIQUE NULLS NOT DISTINCT)", "CREATE TABLE t (a int) INHERITS (u)",
      "CREATE TABLE t (a int) PARTITION BY RANGE (a)",
      "CREATE TABLE t (LIKE u)", "CREATE TABLE t OF u",
      "CREATE TABLE t PARTITION OF u FOR VALUES IN (1)", "CREATE TABLE t (a text DEFAULT now())",
      "CREATE TABLE t (a timestamp DEFAULT CURRENT_TIMESTAMP(0))",
      "CREATE TABLE t (a int DEFAULT 1 + 1)", "CREATE TABLE t (a smallint DEFAULT 100000)", "CREATE TABLE t (a jsonb UNIQUE)",
      "CREATE TABLE t (a int REFERENCES person ON DELETE SET DEFAULT)",
      "CREATE TABLE t (a int REFERENCES person ON DELETE SET NULL (a))",
      "CREATE TABLE t (a numeric REFERENCES person (id) MATCH FULL)",
      "CREATE TABLE t (a int, FOREIGN KEY (a) REFERENCES person (rid) ON DELETE CASCADE)",
      "CREATE TABLE t (source_id text NOT NULL REFERENCES person (rid) ON DELETE CASCADE)",
      "CREATE TABLE t (source_id text NOT NULL REFERENCES person (rid), target_id text NOT NULL REFERENCES person (rid), PRIMARY KEY (source_id, target_id))",
      "CREATE TABLE t (source_id text REFERENCES person (rid) ON DELETE CASCADE, target_id text REFERENCES person (rid) ON DELETE CASCADE)",
      "CREATE TABLE t (source_id text NOT NULL REFERENCES person (rid) MATCH FULL, target_id text NOT NULL)" })
  void whatTheEngineCannotKeepIsNotSupportedWithItsPosition(final String statement) {
    run(PERSON);

    assertThatThrownBy(() -> run(statement)).isInstanceOfSatisfying(PostgreSQLFeatureNotSupportedException.class, e -> {
      assertThat(e.getSqlState()).isEqualTo("0A000");
      assertThat(e.getMessage()).contains("(line 1, column ");
    });
    assertThat(database.getSchema().existsType("t")).isFalse();
  }

  /** Fork issue #552: a typed table is refused, and the hint says there are none and what to write. */
  @Test
  void aTypedTableIsRefusedWithAHint() {
    assertThatThrownBy(() -> run("CREATE TABLE persons OF person_type")).isInstanceOfSatisfying(
        PostgreSQLFeatureNotSupportedException.class, e -> {
          assertThat(e.getSqlState()).isEqualTo("0A000");
          assertThat(e.getHint()).contains("There are no typed tables").contains("CREATE TABLE name (column type");
        });
    assertThat(database.getSchema().existsType("persons")).isFalse();
  }

  /** Fork issue #229: it runs in a transaction block, and a rollback drops what it made and nobody wrote. */
  @Test
  void aRollbackDropsTheEmptyTablesOfItsBlock() {
    run("BEGIN");
    run("CREATE TABLE t (id serial PRIMARY KEY, a int)");
    run("CREATE TABLE knows (source_id text NOT NULL REFERENCES t (rid) ON DELETE CASCADE,"
        + " target_id text NOT NULL REFERENCES t (rid) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))");
    run("INSERT INTO t (a) VALUES (1), (2)");
    run("INSERT INTO knows (source_id, target_id) SELECT x.rid, y.rid FROM t x, t y WHERE x.a = 1 AND y.a = 2");
    assertThat(lines("SELECT id, a FROM t ORDER BY id")).containsExactly("1|1", "2|2");
    run("ROLLBACK");

    assertThat(database.getSchema().existsType("t")).isFalse();
    assertThat(database.getSchema().existsType("knows")).isFalse();
    assertThat(database.countType(Sequences.TYPE_NAME, false)).isZero();
  }

  @Test
  void aCommitKeepsTheTablesOfItsBlock() {
    run("BEGIN");
    run("CREATE TABLE t (id serial PRIMARY KEY, a int)");
    run("INSERT INTO t (a) VALUES (1)");
    run("COMMIT");
    run("BEGIN");
    run("ROLLBACK");

    assertThat(lines("SELECT id, a FROM t")).containsExactly("1|1");
  }

  @Test
  void aFailedBlockAndATransactionOfTheCallerDropThemToo() {
    run("BEGIN");
    run("CREATE TABLE t (a int)");
    assertState("SELECT nope FROM t", "42703");
    // the commit of a failed block is a rollback
    run("COMMIT");
    assertThat(database.getSchema().existsType("t")).isFalse();

    database.begin();
    run("CREATE TABLE u (a int)");
    database.rollback();
    // a rollback that did not pass through the language: its next statement looks at the table
    run("CREATE TABLE IF NOT EXISTS u (b int)");
    assertThat(columns("SELECT * FROM u")).containsExactly("b");

    database.transaction(() -> {
      ((DatabaseInternal) database).getTransaction().setImplicit(true);
      run("CREATE TABLE v (a int PRIMARY KEY)");
    });
    assertThat(database.getSchema().existsType("v")).isTrue();
  }

  @Test
  void aTableThatAnotherSessionWroteIsKept() throws InterruptedException {
    run("BEGIN");
    run("CREATE TABLE t (a int)");
    final Thread other = new Thread(() -> run("INSERT INTO t VALUES (1)"));
    other.start();
    other.join();
    run("ROLLBACK");

    assertThat(lines("SELECT a FROM t")).containsExactly("1");
  }

  /** Fork issue #277: an index of a table that the block made runs, also over rows of the block, and goes with the table. */
  @Test
  void anIndexOfATableOfTheBlockRunsAndARollbackDropsBoth() {
    run("BEGIN");
    run("CREATE TABLE t (id serial PRIMARY KEY, a int, b text, e vector(3))");
    run("CREATE INDEX t_a ON t (a)");
    run("INSERT INTO t (a, b, e) VALUES (1, 'x', '[1,0,0]'), (2, 'y', '[0,1,0]')");
    run("CREATE UNIQUE INDEX t_b ON t (b)");
    run("CREATE INDEX t_e ON t USING hnsw (e vector_l2_ops)");
    assertThat(lines("SELECT b FROM t WHERE a = 2")).containsExactly("y");
    assertState("INSERT INTO t (a, b) VALUES (3, 'x')", "23505");
    run("ROLLBACK");

    assertThat(database.getSchema().existsType("t")).isFalse();
    assertThat(database.getSchema().getIndexes()).noneMatch(index -> "t".equals(index.getTypeName()));
    assertThat(database.countType(Sequences.TYPE_NAME, false)).isZero();

    // the names are free again, and the indexes of a committed block answer for the rows written before and after them
    run("BEGIN");
    run("CREATE TABLE t (id serial PRIMARY KEY, a int, b text, e vector(3))");
    run("INSERT INTO t (a, b, e) VALUES (1, 'x', '[1,0,0]'), (2, 'y', '[0,1,0]')");
    run("CREATE INDEX t_a ON t (a)");
    run("CREATE UNIQUE INDEX t_b ON t (b)");
    run("CREATE INDEX t_e ON t USING hnsw (e vector_l2_ops)");
    run("INSERT INTO t (a, b, e) VALUES (1, 'z', '[0,0,1]')");
    run("COMMIT");

    assertThat(lines("SELECT b FROM t WHERE a = 1 ORDER BY b")).containsExactly("x", "z");
    assertThat(lines("SELECT a FROM t WHERE b = 'y'")).containsExactly("2");
    assertThat(lines("SELECT b FROM t ORDER BY e <-> '[0,0,0.9]' LIMIT 1")).containsExactly("z");
    assertState("INSERT INTO t (a, b) VALUES (3, 'x')", "23505");
  }

  @Test
  void aUniqueIndexOverRowsOfTheBlockThatRepeatAKeyFailsTheBlock() {
    run("BEGIN");
    run("CREATE TABLE t (a int)");
    run("INSERT INTO t VALUES (1), (1)");
    assertState("CREATE UNIQUE INDEX ON t (a)", "23505");
    assertState("SELECT 1", "25P02");
    run("ROLLBACK");

    assertThat(database.getSchema().existsType("t")).isFalse();
  }

  @Test
  void rollbackUndoesIndexesOnExistingTablesAlongsideNewTables() {
    run("CREATE TABLE old (a int)");
    run("BEGIN");
    run("CREATE TABLE t (a int)");
    run("CREATE INDEX ON old (a)");
    run("ROLLBACK");
    assertThat(database.getSchema().existsType("t")).isFalse();
    assertThat(database.getSchema().getType("old").getPolymorphicIndexByProperties("a")).isNull();

    // a name that is taken answers as outside a block, since nothing is changed
    run("CREATE INDEX old_a ON old (a)");
    run("BEGIN");
    run("CREATE INDEX IF NOT EXISTS old_a ON old (a)");
    assertState("CREATE INDEX old_a ON old (a)", "42P07");
    run("ROLLBACK");

    // a table that an earlier transaction of the caller made, and one that the caller's own transaction makes
    database.begin();
    run("CREATE TABLE u (a int)");
    database.commit();
    database.begin();
    run("CREATE INDEX ON u (a)");
    run("CREATE TABLE v (a int)");
    run("CREATE INDEX ON v (a)");
    database.rollback();
    assertThat(database.getSchema().getType("u").getPolymorphicIndexByProperties("a")).isNull();
    run("CREATE TABLE IF NOT EXISTS v (b int)");
    assertThat(columns("SELECT * FROM v")).containsExactly("b");
  }

  @Test
  void aCompositeForeignKeyChecksTheWholeKeyInEitherOrder() {
    run("CREATE TABLE t (a int, b int)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON t (b, a)");
    assertState("CREATE TABLE c (x int, y int, FOREIGN KEY (x, y) REFERENCES t (a, b))", "55P03");
    run("ROLLBACK");
    run("INSERT INTO t VALUES (1, 2), (1, 2)");
  }

  @Test
  void aCommittedNestedWriteKeepsTheIndexBehindItsForeignKey() {
    run("CREATE TABLE p (id int PRIMARY KEY)");
    run("INSERT INTO p VALUES (1)");
    run("CREATE TABLE c (a int)");
    database.begin();
    run("CREATE INDEX i ON c (a)");
    run("ALTER TABLE c ADD FOREIGN KEY (a) REFERENCES p (id)");
    database.transaction(() -> run("INSERT INTO c VALUES (1)"), false);
    database.rollback();
    run("INSERT INTO p VALUES (2)");
    run("INSERT INTO c VALUES (2)");
    assertState("INSERT INTO c VALUES (3)", "23503");
  }

  @Test
  void aNestedWriteKeepsTheDeclarationOfTheRenamedColumnIndex() {
    run("CREATE TABLE t (a int)");
    database.begin();
    run("CREATE UNIQUE INDEX i ON t (a)");
    run("ALTER TABLE t RENAME COLUMN a TO b");
    database.transaction(() -> run("INSERT INTO t VALUES (1)"), false);
    database.rollback();
    assertState("INSERT INTO t VALUES (1)", "23505");
    run("DROP INDEX i");
    run("INSERT INTO t VALUES (1)");
  }

  @Test
  void aSettledIndexNeedsNoBuildWhileADifferentOneIsPending() throws Exception {
    run("CREATE TABLE t (a int, b int, CONSTRAINT t_a_key UNIQUE (a))");
    run("CREATE INDEX original ON t (a)");
    run("BEGIN");
    run("CREATE INDEX other_i ON t (b)");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> {
        run("CREATE INDEX IF NOT EXISTS original ON t (a)");
        run("CREATE INDEX IF NOT EXISTS t_a_key ON t (a)");
        run("CREATE INDEX IF NOT EXISTS t ON t (a)");
      }).get(30, TimeUnit.SECONDS);
    } finally {
      run("ROLLBACK");
    }
  }

  @Test
  void anOlderForeignKeyDoesNotKeepARolledBackIndexWithReversedColumns() {
    run("CREATE TABLE t (a int, b int, PRIMARY KEY (a, b))");
    run("CREATE TABLE c (x int, y int, FOREIGN KEY (x, y) REFERENCES t (a, b))");
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON t (b, a)");
    run("ROLLBACK");
    run("CREATE UNIQUE INDEX i ON t (b, a)");
  }

  @Test
  void anEdgeCanUseTheNewUniqueKeyAfterCommit() {
    run("CREATE TABLE t (a int)");
    run("INSERT INTO t VALUES (1)");
    final String edge = "CREATE TABLE e (source_id int NOT NULL REFERENCES t (a), target_id int NOT NULL REFERENCES t (a), PRIMARY KEY (source_id, target_id))";
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON t (a)");
    run("SAVEPOINT s");
    assertState(edge, "55P03");
    run("ROLLBACK TO s");
    run("COMMIT");
    run(edge);
    run("INSERT INTO e VALUES (1, 1)");
    assertThat(rows("SELECT * FROM e")).hasSize(1);
  }

  @Test
  void anEdgeCannotDependOnAPendingKeyOfASupertype() {
    database.command("sql", "CREATE VERTEX TYPE parent").close();
    database.command("sql", "CREATE PROPERTY parent.a INTEGER").close();
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS parent").close();
    run("INSERT INTO child (a) VALUES (1)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON parent (a)");
    assertState("CREATE TABLE e (source_id int NOT NULL REFERENCES child (a), target_id int NOT NULL REFERENCES child (a), PRIMARY KEY (source_id, target_id))", "55P03");
    run("ROLLBACK");
    assertThat(database.getSchema().existsType("e")).isFalse();
    run("INSERT INTO child (a) VALUES (1)");
  }

  @Test
  void anEdgeCanUseACommittedKeyOfAnotherSupertype() {
    createParents();
    run("CREATE UNIQUE INDEX second_key ON otherparent (k)");
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS firstparent, otherparent").close();
    run("BEGIN");
    run("CREATE UNIQUE INDEX first_key ON firstparent (k)");
    run("CREATE TABLE e (source_id int NOT NULL REFERENCES child (k), target_id int NOT NULL REFERENCES child (k), PRIMARY KEY (source_id, target_id))");
    run("COMMIT");
    run("INSERT INTO child (k) VALUES (1)");
    run("INSERT INTO e VALUES (1, 1)");
    assertThat(rows("SELECT * FROM e")).hasSize(1);
  }

  @Test
  void anEdgeCannotDependOnTwoPendingInheritedKeys() {
    createParents();
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS firstparent, otherparent").close();
    run("BEGIN");
    run("CREATE UNIQUE INDEX first_key ON firstparent (k)");
    run("CREATE UNIQUE INDEX second_key ON otherparent (k)");
    assertState("CREATE TABLE e (source_id int NOT NULL REFERENCES child (k), target_id int NOT NULL REFERENCES child (k), PRIMARY KEY (source_id, target_id))", "55P03");
    run("ROLLBACK");
    assertThat(database.getSchema().existsType("e")).isFalse();
  }

  private void createParents() {
    for (final String parent : List.of("firstparent", "otherparent")) {
      database.command("sql", "CREATE VERTEX TYPE " + parent).close();
      database.command("sql", "CREATE PROPERTY " + parent + ".k INTEGER").close();
    }
  }

  @Test
  void aCommittedNestedWriteKeepsTheIndexBehindItsUniqueConstraint() {
    run("CREATE TABLE t (a int)");
    database.begin();
    run("CREATE UNIQUE INDEX i ON t (a)");
    run("ALTER TABLE t ADD CONSTRAINT uk UNIQUE (a)");
    database.transaction(() -> run("INSERT INTO t VALUES (1)"), false);
    database.rollback();
    assertState("INSERT INTO t VALUES (1)", "23505");
  }

  @Test
  void similarlyNamedTablesDoNotShareIndexes() throws Exception {
    run("CREATE TABLE foo (a int)");
    run("CREATE TABLE \"Foo\" (a int)");
    run("BEGIN");
    run("CREATE INDEX i ON foo (a)");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> run("CREATE INDEX j ON \"Foo\" (a)")).get(30, TimeUnit.SECONDS);
    } finally {
      run("ROLLBACK");
    }
    run("DROP INDEX j");
  }

  @Test
  void anExistingTableNeedsACommittedUniqueIndexBeforeAReference() {
    run("CREATE TABLE p (id int PRIMARY KEY)");
    run("CREATE TABLE c (a int, b int)");
    run("INSERT INTO c (b) VALUES (1)");
    run("BEGIN");
    run("ALTER TABLE c ADD FOREIGN KEY (a) REFERENCES p (id)");
    run("CREATE UNIQUE INDEX j ON c (b)");
    assertState("CREATE TABLE d (x int REFERENCES c (b))", "55P03");
    run("ROLLBACK");
    assertThat(database.getSchema().existsType("d")).isFalse();
    run("BEGIN");
    run("CREATE UNIQUE INDEX j ON c (b)");
    run("COMMIT");
    run("CREATE TABLE d (x int REFERENCES c (b))");
    run("INSERT INTO d VALUES (1)");
    assertState("INSERT INTO d VALUES (2)", "23503");
  }

  @Test
  void aReferenceCannotKeepAnAddedColumnAfterRollback() {
    run("CREATE TABLE t (id int)");
    run("BEGIN");
    run("ALTER TABLE t ADD COLUMN b int");
    run("CREATE UNIQUE INDEX i ON t (b)");
    assertState("CREATE TABLE d (x int REFERENCES t (b))", "55P03");
    run("ROLLBACK");
    run("ALTER TABLE t ADD COLUMN b int");
  }

  @Test
  void aReferenceAddedByAlterTableAlsoRequiresACommittedKey() {
    run("CREATE TABLE t (a int)");
    run("CREATE TABLE c (x int)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON t (a)");
    run("ALTER INDEX i RENAME TO j");
    assertState("ALTER TABLE c ADD FOREIGN KEY (x) REFERENCES t (a)", "55P03");
    run("ROLLBACK");
    run("INSERT INTO c VALUES (3)");
  }

  @Test
  void rollingBackARepairDoesNotKeepAnIndexForAnOlderBrokenReference() {
    run("CREATE TABLE p (a int UNIQUE)");
    run("CREATE TABLE c (x int REFERENCES p (a))");
    database.command("sql", "DROP INDEX `p[a]`").close();
    run("BEGIN");
    run("SAVEPOINT s");
    run("CREATE UNIQUE INDEX i ON p (a)");
    run("ROLLBACK TO s");
    assertThat(database.getSchema().getType("p").getAllIndexes(false)).isEmpty();
    run("CREATE UNIQUE INDEX i ON p (a)");
    run("ROLLBACK");
    run("CREATE UNIQUE INDEX i ON p (a)");
    assertState("INSERT INTO c VALUES (1)", "23503");
  }

  @Test
  void anOlderBrokenConstraintDoesNotKeepANonUniqueIndexOnRollback() {
    run("CREATE TABLE p (a int UNIQUE)");
    database.command("sql", "DROP INDEX `p[a]`").close();
    run("BEGIN");
    run("CREATE INDEX i ON p (a)");
    run("ROLLBACK");
    assertThat(database.getSchema().getType("p").getAllIndexes(false)).isEmpty();
    run("CREATE UNIQUE INDEX i ON p (a)");
  }

  @Test
  void aNestedRollbackCannotLeaveAnIndexUnderAnAlreadyHeldName() {
    database.begin();
    run("CREATE TABLE p (x int, y int)");
    run("CREATE INDEX i ON p (x)");
    run("ALTER INDEX i RENAME TO j");
    assertThatThrownBy(() -> database.transaction(() -> {
      run("CREATE UNIQUE INDEX i ON p (y)");
      throw new IllegalStateException("trigger rollback");
    }, false)).isInstanceOf(IllegalStateException.class).hasMessage("trigger rollback");
    assertThatThrownBy(database::commit).hasMessageContaining("nested transaction");
    database.rollbackAllNested();
    assertThat(database.getSchema().existsType("p")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(booleans = { true, false })
  void aTableWithNestedCommittedRowsSurvivesWithoutTheOuterIndex(final boolean createdInside) {
    database.begin();
    if (!createdInside)
      run("CREATE TABLE q (x int)");
    database.transaction(() -> {
      if (createdInside)
        run("CREATE TABLE q (x int)");
      run("INSERT INTO q VALUES (1)");
    }, false);
    run("CREATE UNIQUE INDEX j ON q (x)");
    database.rollback();
    assertThat(database.countType("q", false)).isOne();
    assertThat(database.getSchema().getType("q").getAllIndexes(false)).isEmpty();
    run("INSERT INTO q VALUES (1)");
  }

  @Test
  void aPendingParentKeyDoesNotHideTheChildsOwnCommittedKey() {
    database.command("sql", "CREATE VERTEX TYPE parent").close();
    database.command("sql", "CREATE PROPERTY parent.a INTEGER").close();
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS parent").close();
    run("CREATE UNIQUE INDEX child_i ON child (a)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX parent_i ON parent (a)");
    run("CREATE TABLE c (x int REFERENCES child (a))");
    run("CREATE TABLE e (source_id int NOT NULL REFERENCES child (a), target_id int NOT NULL REFERENCES child (a), PRIMARY KEY (source_id, target_id))");
    run("ROLLBACK");
    assertThat(database.getSchema().getType("parent").getAllIndexes(false)).isEmpty();
    assertThat(database.getSchema().getType("child").getAllIndexes(false)).hasSize(1);
  }

  @Test
  void aNestedBuildCannotMissDuplicatesInItsCallersNewTable() {
    database.begin();
    run("CREATE TABLE p (x int)");
    run("INSERT INTO p VALUES (1), (1)");
    database.transaction(() -> assertState("CREATE UNIQUE INDEX i ON p (x)", "0A000"), false);
    run("INSERT INTO p VALUES (2)");
    database.commit();
    assertThat(database.countType("p", false)).isEqualTo(3);
    assertThat(database.getSchema().getType("p").getAllIndexes(false)).isEmpty();
  }

  @Test
  void aTableAndItsIndexCanBeCreatedAtDifferentTransactionLevels() {
    database.begin();
    run("CREATE TABLE p (x int)");
    database.transaction(() -> run("CREATE UNIQUE INDEX i ON p (x)"), false);
    run("INSERT INTO p VALUES (1)");
    run("CREATE TABLE c (x int REFERENCES p (x))");
    database.transaction(() -> run("CREATE TABLE q (x int)"), false);
    run("CREATE UNIQUE INDEX j ON q (x)");
    run("CREATE TABLE d (x int REFERENCES q (x))");
    database.commit();
    run("INSERT INTO c VALUES (1)");
    assertState("INSERT INTO d VALUES (1)", "23503");
  }

  @Test
  void anOuterSavepointTakesBackAnIndexCreatedAtANestedLevel() {
    run("BEGIN");
    run("CREATE TABLE p (x int)");
    run("SAVEPOINT s");
    database.transaction(() -> run("CREATE UNIQUE INDEX i ON p (x)"), false);
    run("ROLLBACK TO s");
    assertThat(database.getSchema().getType("p").getAllIndexes(false)).isEmpty();
    run("ROLLBACK");
  }

  @Test
  void reusingAnIndexNameDoesNotHideTheFirstPendingKey() {
    run("CREATE TABLE t (a int, b int)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON t (a)");
    run("ALTER INDEX i RENAME TO j");
    run("CREATE UNIQUE INDEX i ON t (b)");
    assertState("CREATE TABLE c (x int REFERENCES t (a))", "55P03");
    run("ROLLBACK");
    run("CREATE UNIQUE INDEX i ON t (a)");
    run("CREATE UNIQUE INDEX j ON t (b)");
  }

  @Test
  void aSurvivingTableCanOccupyTheOriginalIndexName() throws Exception {
    run("CREATE TABLE t (a int)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON t (a)");
    run("ALTER INDEX i RENAME TO j");
    run("CREATE TABLE i (x int)");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> run("INSERT INTO i VALUES (1)")).get(30, TimeUnit.SECONDS);
    } finally {
      run("ROLLBACK");
    }
    assertThat(rows("SELECT * FROM i")).hasSize(1);
    run("INSERT INTO t VALUES (1), (1)");
    run("CREATE INDEX j ON t (a)");
  }

  @Test
  void renamesAndDroppedColumnsDoNotHideACommittedKey() {
    run("CREATE TABLE t (id int PRIMARY KEY, a int)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON t (a)");
    run("SAVEPOINT s");
    run("ALTER INDEX i RENAME TO j");
    run("ALTER TABLE t RENAME COLUMN a TO b");
    run("CREATE TABLE c (x int REFERENCES t (id))");
    assertState("CREATE TABLE d (x int REFERENCES t (b))", "55P03");
    run("ROLLBACK TO s");
    assertState("CREATE TABLE d (x int REFERENCES t (a))", "55P03");
    run("ROLLBACK TO s");
    run("ALTER TABLE t DROP COLUMN a");
    run("CREATE UNIQUE INDEX i ON t (id)");
    run("CREATE TABLE d (x int REFERENCES t (id))");
    run("ROLLBACK");
    run("CREATE INDEX i ON t (a)");
  }

  @Test
  void aCommittedCompositeKeyCanSupplyAReferenceDespiteAPendingPermutation() throws Exception {
    run("CREATE TABLE t (a int, b int, PRIMARY KEY (a, b))");
    run("INSERT INTO t VALUES (1, 2)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON t (b, a)");
    run("CREATE TABLE c (x int, y int, FOREIGN KEY (x, y) REFERENCES t (a, b))");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> run("INSERT INTO c VALUES (1, 2)")).get(30, TimeUnit.SECONDS);
    } finally {
      run("ROLLBACK");
    }
    run("CREATE UNIQUE INDEX i ON t (b, a)");
    assertState("INSERT INTO c VALUES (2, 1)", "23503");
    run("INSERT INTO c VALUES (1, 2)");
    assertState("DELETE FROM t", "23503");
  }

  @Test
  void existingKeysAndTablesCreatedTogetherRemainUsable() {
    run("CREATE TABLE t (id int PRIMARY KEY, b int)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX b_key ON t (b)");
    run("CREATE UNIQUE INDEX alias_i ON t (id)");
    run("CREATE TABLE child (id int REFERENCES t (id))");
    run("CREATE TABLE p (x int)");
    run("CREATE UNIQUE INDEX p_x ON p (x)");
    run("CREATE TABLE c (x int REFERENCES p (x))");
    run("COMMIT");
    assertState("INSERT INTO child VALUES (1)", "23503");
    assertState("INSERT INTO c VALUES (1)", "23503");
  }

  @Test
  void outerPendingKeysAreNotAvailableInNestedTransactions() {
    run("CREATE TABLE t (a int)");
    database.begin();
    run("CREATE UNIQUE INDEX i ON t (a)");
    database.transaction(() -> assertState("CREATE TABLE d (a int REFERENCES t (a))", "55P03"), false);
    database.rollback();
    assertThat(database.getSchema().existsType("d")).isFalse();
  }

  @Test
  void anInheritedIndexCannotBeClaimedBeforeItsOwnerCommits() throws Exception {
    database.command("sql", "CREATE VERTEX TYPE parent").close();
    database.command("sql", "CREATE PROPERTY parent.a INTEGER").close();
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS parent").close();
    run("BEGIN");
    run("CREATE UNIQUE INDEX parent_i ON parent (a)");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> assertState("CREATE UNIQUE INDEX child_i ON child (a)", "55P03")).get(30, TimeUnit.SECONDS);
    } finally {
      run("ROLLBACK");
    }
    run("CREATE UNIQUE INDEX child_i ON child (a)");
  }

  @ParameterizedTest
  @ValueSource(booleans = { true, false })
  void aFailedSerialAlterDoesNotHoldTheTableOrAbortAnUnrelatedWrite(final boolean nested) throws Exception {
    run("CREATE TABLE t (id serial, v int)");
    run("INSERT INTO t (v) VALUES (-1)");
    run("CREATE TABLE o (i int)");
    database.begin();
    run("INSERT INTO o VALUES (1)");
    if (nested)
      assertThatThrownBy(() -> database.transaction(() ->
          run("ALTER TABLE t ALTER COLUMN id SET DEFAULT 5, ADD CHECK (v > 0)"), false))
          .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("23514"));
    else
      assertState("ALTER TABLE t DROP COLUMN id, ADD CHECK (v > 0)", "23514");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> run("CREATE INDEX i ON t (v)")).get(30, TimeUnit.SECONDS);
    }
    database.commit();
    assertThat(database.countType("o", false)).isOne();
    run("INSERT INTO t (v) VALUES (2)");
    assertThat(database.countType("t", false)).isEqualTo(2);
  }

  @Test
  void anUncommittedConstraintCannotSupplyAnotherSessionsIndex() throws Exception {
    run("CREATE TABLE t (a int)");
    run("BEGIN");
    run("ALTER TABLE t ADD CONSTRAINT uk UNIQUE (a)");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> {
        run("BEGIN");
        try {
          assertState("CREATE UNIQUE INDEX i ON t (a)", "55P03");
        } finally {
          run("ROLLBACK");
        }
      }).get(30, TimeUnit.SECONDS);
    } finally {
      run("ROLLBACK");
    }
    run("CREATE UNIQUE INDEX i ON t (a)");
    assertState("INSERT INTO t VALUES (1), (1)", "23505");
  }

  @Test
  void rollingBackADroppedColumnCannotEraseAnotherSessionsIndexName() throws Exception {
    run("CREATE TABLE t (a int, b int, c int)");
    run("CREATE INDEX ib ON t (b)");
    run("CREATE INDEX ic ON t (c)");
    run("BEGIN");
    run("SAVEPOINT s");
    run("ALTER TABLE t DROP COLUMN b");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> {
        assertState("CREATE UNIQUE INDEX i ON t (a)", "55P03");
        assertState("ALTER INDEX ic RENAME TO new_c", "55P03");
      }).get(30, TimeUnit.SECONDS);
      run("ROLLBACK TO s");
      other.submit(() -> run("CREATE UNIQUE INDEX i ON t (a)")).get(30, TimeUnit.SECONDS);
    } finally {
      run("ROLLBACK");
    }
    assertThat(DeclaredIndexes.of(database.getSchema().getType("t"))).containsKeys("ib", "ic", "i");
    assertState("INSERT INTO t VALUES (1, 1, 1), (1, 2, 2)", "23505");
  }

  @Test
  void anAlterProtectsTheParentIndexWhileItScansTheChild() {
    run("CREATE TABLE parent (id int)");
    run("CREATE UNIQUE INDEX parent_key ON parent (id)");
    run("CREATE TABLE child (pid int)");
    run("INSERT INTO parent VALUES (1)");
    run("INSERT INTO child VALUES (1)");
    final var parent = database.getSchema().getType("parent");
    final AtomicBoolean checked = new AtomicBoolean();
    try (final var other = Executors.newSingleThreadExecutor()) {
      final AfterRecordReadListener listener = record -> {
        if (record.asDocument().getTypeName().equals("child") && checked.compareAndSet(false, true))
          try {
            other.submit(() -> assertThatThrownBy(() -> {
              try (final var writer = new PostgreSQLQueryEngine.IndexGuard(database)) {
                writer.hold("parent", parent);
              }
            })
                .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("55P03"))).get(10, TimeUnit.SECONDS);
          } catch (final Exception failure) {
            throw new AssertionError(failure);
          }
        return record;
      };
      database.getEvents().registerListener(listener);
      try {
        run("ALTER TABLE child ADD FOREIGN KEY (pid) REFERENCES parent (id)");
      } finally {
        database.getEvents().unregisterListener(listener);
      }
    }
    assertThat(checked).isTrue();
    assertState("DROP INDEX parent_key", "2BP01");
    assertState("INSERT INTO child VALUES (2)", "23503");
  }

  @ParameterizedTest
  @ValueSource(strings = { "CREATE VIEW i AS SELECT 1 AS n", "COMMENT ON INDEX j IS 'new'" })
  void aDeferredViewOrCommentIsUndoneBeforeAnIndexRename(final String change) throws Exception {
    run("CREATE TABLE t (a int)");
    run("CREATE TABLE x (a int)");
    run("CREATE INDEX i ON t (a)");
    run("COMMENT ON INDEX i IS 'old'");
    run("BEGIN");
    run("ALTER INDEX i RENAME TO j");
    run(change);
    run("DROP TABLE x");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> run("CREATE TABLE x (n int)")).get(30, TimeUnit.SECONDS);
      try {
        run("ROLLBACK");
      } finally {
        other.submit(() -> run("DROP TABLE x")).get(30, TimeUnit.SECONDS);
      }
    }
    // A schema change retries the postponed steps without waiting for the backoff.
    run("CREATE INDEX restored ON x (a)");
    assertThat(lines("SELECT obj_description('public.i'::regclass, 'pg_class') AS v")).containsExactly("old");
    run("DROP INDEX i");
  }

  @Test
  void aDeferredConstraintOnAnotherTableCanStillReleaseTheOriginalIndexName() throws Exception {
    run("CREATE TABLE t (a int)");
    run("CREATE INDEX i ON t (a)");
    run("CREATE TABLE u (b int, c int, CONSTRAINT k UNIQUE (c))");
    run("INSERT INTO u VALUES (1, 1)");
    run("BEGIN");
    run("ALTER INDEX i RENAME TO j");
    run("ALTER TABLE u ADD CONSTRAINT i UNIQUE (b)");
    run("ALTER TABLE u DROP CONSTRAINT k");
    try (final var other = Executors.newSingleThreadExecutor()) {
      // The duplicate keeps k from coming back and postpones the removal of constraint i.
      other.submit(() -> run("INSERT INTO u VALUES (2, 1)")).get(30, TimeUnit.SECONDS);
      try {
        run("ROLLBACK");
      } finally {
        other.submit(() -> run("DELETE FROM u WHERE b = 2")).get(30, TimeUnit.SECONDS);
      }
    }
    run("CREATE TABLE recovered (z int)");
    run("DROP INDEX i");
    assertState("INSERT INTO u VALUES (2, 1)", "23505");
  }

  @ParameterizedTest
  @ValueSource(strings = { "", "CREATE VIEW v AS SELECT 1 AS n", "COMMENT ON TABLE t IS 'new'", "CREATE TABLE i (n int)" })
  void anUnrelatedTableAwaitingRestoreDoesNotDelayIndexRollback(final String change) throws Exception {
    run("CREATE TABLE t (a int)");
    run("CREATE TABLE x (a int)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON t (a)");
    run("ALTER INDEX i RENAME TO j");
    if (!change.isEmpty())
      run(change);
    run("DROP TABLE x");
    try (final var other = Executors.newSingleThreadExecutor()) {
      if (change.startsWith("CREATE TABLE"))
        other.submit(() -> run("INSERT INTO i VALUES (1)")).get(30, TimeUnit.SECONDS);
      other.submit(() -> run("CREATE TABLE x (n int)")).get(30, TimeUnit.SECONDS);
      run("ROLLBACK");
      try {
        run("INSERT INTO t VALUES (1), (1)");
        other.submit(() -> run("CREATE INDEX j ON t (a)")).get(30, TimeUnit.SECONDS);
      } finally {
        other.submit(() -> run("DROP TABLE x")).get(30, TimeUnit.SECONDS);
      }
    }
    // Schema changes retry the restore immediately. SELECT alone may observe the retry backoff.
    run("CREATE INDEX restored ON x (a)");
    run("SELECT a FROM x");
    // A delayed undo must never rename the other session's committed index.
    run("DROP INDEX j");
  }

  @Test
  void independentChildrenShareTheParentButCannotDropItsIndex() {
    run("CREATE TABLE parent (id int)");
    run("CREATE UNIQUE INDEX i ON parent (id)");
    try (final var first = new PostgreSQLQueryEngine.IndexGuard(database)) {
      first.reference("parent", database.getSchema().getType("parent"));
      run("CREATE TABLE child (pid int REFERENCES parent (id))");
      assertState("DROP INDEX i", "55P03");
    }
    assertState("DROP INDEX i", "2BP01");
  }

  @Test
  void aSecondSchemaStatementCannotDropOrRenameAnIndexBeingChanged() {
    run("CREATE TABLE t (a int)");
    run("CREATE UNIQUE INDEX i ON t (a)");
    try (final var guard = new PostgreSQLQueryEngine.IndexGuard(database)) {
      guard.hold("t", database.getSchema().getType("t"));
      run("CREATE INDEX IF NOT EXISTS i ON t (a)");
      assertState("DROP INDEX i", "55P03");
      assertState("ALTER INDEX i RENAME TO j", "55P03");
    }
    run("ALTER INDEX i RENAME TO j");
    run("DROP INDEX j");
    run("INSERT INTO t VALUES (1), (1)");
  }

  @Test
  void aPrimaryKeyScanExcludesAConcurrentBuildBeforeTheConstraintIsDeclared() {
    run("CREATE TABLE t (a int)");
    run("INSERT INTO t VALUES (1)");
    final Thread owner = Thread.currentThread();
    final AtomicBoolean checked = new AtomicBoolean();
    try (final var other = Executors.newSingleThreadExecutor()) {
      final AfterRecordReadListener listener = record -> {
        if (Thread.currentThread() == owner && record.asDocument().getTypeName().equals("t") && checked.compareAndSet(false, true))
          try {
            other.submit(() -> assertState("CREATE UNIQUE INDEX i ON t (a)", "55P03")).get(10, TimeUnit.SECONDS);
          } catch (final Exception failure) {
            throw new AssertionError(failure);
          }
        return record;
      };
      database.getEvents().registerListener(listener);
      try {
        run("ALTER TABLE t ADD PRIMARY KEY (a)");
      } finally {
        database.getEvents().unregisterListener(listener);
      }
    }
    assertThat(checked).isTrue();
    assertState("INSERT INTO t VALUES (1)", "23505");
  }

  @Test
  void anUncommittedIndexCannotSupplyAnotherSessionsKeyOrIndex() throws Exception {
    run("CREATE TABLE t (a int)");
    run("CREATE TABLE u (a int)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX i ON t (a)");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> {
        assertState("ALTER TABLE t ADD CONSTRAINT uk UNIQUE (a)", "55P03");
        assertState("ALTER TABLE t RENAME COLUMN a TO c", "55P03");
        assertState("CREATE TABLE child (a int REFERENCES t (a))", "55P03");
        assertState("CREATE INDEX b ON t (a)", "55P03");
        assertState("CREATE INDEX IF NOT EXISTS i ON t (a)", "55P03");
        assertState("CREATE INDEX IF NOT EXISTS i ON u (a)", "55P03");
        assertState("DROP TABLE t", "55P03");
        run("CREATE INDEX u_a ON u (a)");
      }).get(30, TimeUnit.SECONDS);
    } finally {
      run("ROLLBACK");
    }
    run("INSERT INTO t VALUES (1), (1)");
    run("DROP INDEX u_a");
  }

  @Test
  void rollbackCannotLeaveAnUndeclaredUniqueIndexAfterAnAliasIsAdded() throws Exception {
    run("CREATE TABLE t (a int)");
    run("CREATE UNIQUE INDEX original ON t (a)");
    run("BEGIN");
    run("CREATE INDEX alias_i ON t (a)");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> assertState("DROP INDEX original", "55P03")).get(30, TimeUnit.SECONDS);
    } finally {
      run("ROLLBACK");
    }
    run("DROP INDEX original");
    run("INSERT INTO t VALUES (1), (1)");
  }

  @Test
  void aSecondSessionCannotReplaceAnIndexWhileRollbackStillOwnsItsName() throws Exception {
    run("CREATE TABLE old (a int, b int)");
    database.begin();
    ((DatabaseInternal) database).getTransaction().setImplicit(true);
    run("CREATE INDEX old_i ON old (a)");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> {
        assertState("DROP INDEX old_i", "55P03");
        final String physical = database.getSchema().getType("old").getPolymorphicIndexByProperties("a").getName();
        assertThatThrownBy(() -> run("DROP INDEX \"" + physical + "\"")).hasMessageNotContaining("old_i")
            .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("55P03"));
        assertState("ALTER INDEX old_i RENAME TO new_i", "55P03");
      }).get(30, TimeUnit.SECONDS);
    } finally {
      database.rollback();
    }
    run("SELECT 1");
    run("CREATE INDEX old_i ON old (b)");
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> run("ALTER INDEX old_i RENAME TO reused")).get(30, TimeUnit.SECONDS);
    }
    run("ALTER INDEX reused RENAME TO old_i");
    final DocumentType old = database.getSchema().getType("old");
    assertThat(DeclaredIndexes.of(old)).containsKey("old_i");
    assertThat(DeclaredIndexes.of(old).get("old_i").columns()).containsExactly("b");
    assertThat(old.getPolymorphicIndexByProperties("b")).isNotNull();
    assertThat(old.getPolymorphicIndexByProperties("a")).isNull();
  }

  @Test
  void settingATableAsideDoesNotBlockAnotherTablesIndexOfTheSameName() throws Exception {
    run("CREATE TABLE b (x int)");
    try (final var other = Executors.newSingleThreadExecutor()) {
      run("BEGIN");
      run("CREATE TABLE a (x int)");
      run("CREATE INDEX i ON a (x)");
      run("DROP TABLE a");
      other.submit(() -> {
        run("CREATE INDEX i ON b (x)");
        run("ALTER INDEX i RENAME TO j");
        run("ALTER INDEX j RENAME TO i");
        run("DROP INDEX i");
      }).get(30, TimeUnit.SECONDS);
      run("ROLLBACK");
    }
    assertThat(database.getSchema().existsType("a")).isFalse();
    assertThat(database.getSchema().getType("b").getPolymorphicIndexByProperties("x")).isNull();
  }

  @Test
  void aRollbackOfAServerTransactionTakesBackTheIndexOfATableThatWasThere() {
    run("CREATE TABLE old (a int, b text, e vector(3))");
    run("CREATE INDEX old_b ON old (b)");

    database.begin();
    ((DatabaseInternal) database).getTransaction().setImplicit(true);
    run("CREATE UNIQUE INDEX old_a ON old (a)");
    run("CREATE INDEX old_e ON old USING hnsw (e vector_l2_ops)");
    // a second name over columns that have an index: only the name is taken back
    run("CREATE INDEX old_b2 ON old (b)");
    database.rollback();
    run("SELECT 1");

    final DocumentType old = database.getSchema().getType("old");
    assertThat(old.getPolymorphicIndexByProperties("a")).isNull();
    assertThat(old.getPolymorphicIndexByProperties("e")).isNull();
    assertThat(old.getPolymorphicIndexByProperties("b")).isNotNull();
    run("INSERT INTO old (a) VALUES (1), (1)");
    // the name that was there stays, and the others are free
    assertState("CREATE INDEX old_b ON old (b)", "42P07");
    run("CREATE INDEX old_b2 ON old (b)");

    run("DELETE FROM old");
    database.begin();
    ((DatabaseInternal) database).getTransaction().setImplicit(true);
    run("CREATE INDEX old_a ON old (a)");
    database.commit();
    run("SELECT 1");
    assertThat(database.getSchema().getType("old").getPolymorphicIndexByProperties("a")).isNotNull();
    assertState("CREATE INDEX old_a ON old (a)", "42P07");
  }

  @Test
  void itIsASchemaChangeThatAQueryRefuses() {
    final QueryEngine.AnalyzedQuery analyzed = ((DatabaseInternal) database).getQueryEngine("postgresql")
        .analyze("CREATE TABLE t (a int)");

    assertThat(analyzed.isDDL()).isTrue();
    assertThat(analyzed.isIdempotent()).isFalse();
    assertThat(analyzed.getOperationTypes()).containsExactly(OperationType.SCHEMA);
    assertThatThrownBy(() -> database.query("postgresql", "CREATE TABLE t (a int)")).isInstanceOfSatisfying(
        PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("25006"));
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<Result> rows(final String statement) {
    final List<Result> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", statement)) {
      while (resultSet.hasNext())
        rows.add(resultSet.next());
    }
    return rows;
  }

  private List<String> columns(final String statement) {
    return ((PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql")).describe(statement).stream()
        .map(column -> column.name()).toList();
  }

  private List<String> lines(final String statement) {
    final List<String> columns = columns(statement);
    return rows(statement).stream()
        .map(row -> String.join("|", columns.stream().map(column -> String.valueOf(row.<Object>getProperty(column))).toList()))
        .toList();
  }

  private void assertState(final String statement, final String sqlState) {
    assertThatThrownBy(() -> run(statement)).as(statement)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(sqlState));
  }

  /** A taken name keeps PostgreSQL's SQLSTATE and is the conflict that every protocol answers (fork issue #160). */
  private void assertTaken(final String statement, final String sqlState, final AlreadyExistsException.Kind holder) {
    assertThatThrownBy(() -> run(statement)).as(statement).satisfies(e -> {
      assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(sqlState);
      assertThat(ErrorCategory.of(e)).isEqualTo(ErrorCategory.ALREADY_EXISTS);
      assertThat(e.getCause()).isInstanceOfSatisfying(AlreadyExistsException.class,
          taken -> assertThat(taken.getKind()).isEqualTo(holder));
    });
  }
}

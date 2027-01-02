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

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.security.SecurityDatabaseUser;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A user who may not read a table is told nothing about it: no column, key, index, or stored name, in a hint or in an error, and
 * not whether it holds a value (fork issue #361). The tables whose name starts with {@code secret} are those.
 */
class ReadPermissionNamesTest {
  private static final String PATH = "target/databases/ReadPermissionNamesTest";

  private DatabaseFactory factory;
  private Database        database;

  @BeforeEach
  void setUp() {
    factory = new DatabaseFactory(PATH).setSecurity(db -> {
    });
    if (factory.exists())
      factory.open().drop();

    database = factory.create();
    run("CREATE TABLE secret (id int PRIMARY KEY, code varchar(7) UNIQUE, plain text)");
    run("CREATE INDEX secret_plain_idx ON secret (plain)");
    run("INSERT INTO secret VALUES (1, 'present', 'x')");
    run("CREATE TABLE \"SecretNotes\" (id int)");
    run("CREATE TABLE \"SecretCase\" (id int)");
    run("CREATE TABLE \"SECRETCASE\" (id int)");
    run("CREATE TABLE own (v text)");
    run("CREATE TABLE parent (id int PRIMARY KEY)");
    run("CREATE TABLE \"SecretChild\" (pid int REFERENCES parent)");
    run("CREATE TABLE node (id int PRIMARY KEY)");
    run("CREATE TABLE \"SecretLink\" (source_id int NOT NULL REFERENCES node (id), target_id int NOT NULL REFERENCES node (id), PRIMARY KEY (source_id, target_id))");
  }

  @AfterEach
  void tearDown() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    if (database != null && database.isOpen())
      database.drop();
    factory.close();
  }

  @Test
  void aStatementAboutATableTheUserMayNotReadIsRefused() {
    bind();

    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of(
        "SELECT nothing FROM secret", //
        "SELECT * FROM secret", //
        "SELECT id FROM secret WHERE code = 'present'", //
        "SELECT id FROM secret WHERE code = 'absent'", //
        "SELECT nothing FROM own, secret", //
        "SELECT v FROM own WHERE EXISTS (SELECT nothing FROM secret)", //
        "EXPLAIN SELECT nothing FROM secret", //
        "INSERT INTO own SELECT nothing FROM secret", //
        "UPDATE secret SET nothing = 1", //
        "DELETE FROM secret WHERE nothing = 1", //
        // an insert is allowed without the permission to read, so only what is wrong with one is not said
        "INSERT INTO secret (nothing) VALUES (1)", //
        "INSERT INTO secret VALUES (true)", //
        // these read the table
        "INSERT INTO secret (id) VALUES (5) RETURNING nothing", //
        "INSERT INTO secret (id) VALUES (1) ON CONFLICT (id) DO NOTHING", //
        "INSERT INTO secret (id) VALUES (9) ON CONFLICT (id) DO NOTHING", //
        // and these may change the schema, and are not told what is wrong
        "ALTER TABLE secret DROP COLUMN nothing", //
        "ALTER TABLE secret ADD CONSTRAINT probe UNIQUE (nothing)", //
        "CREATE INDEX ON secret (nothing)", //
        // and one that reads the rows, which the engine refuses with the stored name
        "ALTER TABLE secret ADD CHECK (id > 0)"))
      softly.assertThat(answer(statement)).as(statement).isEqualTo("SecurityException: permission denied for table secret");
    // an unquoted name that several stored names match, and one that a stored name writes otherwise
    for (final String name : List.of("secretcase", "secretnotes"))
      softly.assertThat(answer("SELECT * FROM " + name)).as(name)
          .isEqualTo("SecurityException: permission denied for table " + name);
    softly.assertThat(answer("DROP INDEX secret_pkey")).as("DROP INDEX")
        .isEqualTo("SecurityException: permission denied for index secret_pkey");
    softly.assertAll();
  }

  @Test
  void noAnswerWritesAStoredNameOfATableTheUserMayNotRead() {
    bind();

    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of(
        "ALTER TABLE secretnotes RENAME TO other", //
        "DROP TABLE parent", //
        "ALTER TABLE parent DROP CONSTRAINT parent_pkey", //
        "ALTER TABLE parent DROP COLUMN id", //
        "DROP TABLE node", //
        "ALTER TABLE node DROP CONSTRAINT node_pkey"))
      softly.assertThat(answer(statement)).as(statement).isNotEqualTo("not refused")
          .doesNotContain("SecretNotes", "SecretChild", "SecretLink");
    softly.assertAll();
  }

  /** The vertices that a scan of lightweight edges walks are counted for the plan, but not for a user who may not read them (fork issue #833). */
  @Test
  void aJoinThatDoesNotReadTheOtherEndOfAnEdgeNeedsNoPermissionForIt() {
    for (final String command : List.of("CREATE VERTEX TYPE SecretPeople", "CREATE VERTEX TYPE town", "CREATE PROPERTY town.num INTEGER",
        "CREATE INDEX ON town (num) UNIQUE", "CREATE EDGE TYPE lives LIGHTWEIGHT", "ALTER TYPE lives CUSTOM source_table = 'SecretPeople'",
        "ALTER TYPE lives CUSTOM target_table = 'town'"))
      database.command("sql", command).close();
    run("INSERT INTO town (num) SELECT g FROM generate_series(100, 1599) g");
    database.transaction(() -> database.newVertex("SecretPeople").save().newEdge("lives", database.newVertex("town").set("num", 5).save()));
    bind();

    final SoftAssertions softly = new SoftAssertions();
    for (final String from : List.of("town c, lives e", "lives e, town c", "town c, lives e, own o", "lives e, own o, town c"))
      softly.assertThat(answer("SELECT count(*) FROM " + from + " WHERE e.target_id = c.rid AND c.num = 5")).as(from)
          .isEqualTo("not refused");
    // a list of many keys is not joined by a scan of the edges, which reads them
    final String list = String.join(", ", IntStream.range(0, 1000).mapToObj(String::valueOf).toList());
    for (final String from : List.of("town c, lives e", "lives e, town c"))
      softly.assertThat(answer("SELECT count(*) FROM " + from + " WHERE e.target_id = c.rid AND c.num IN (" + list + ")")).as(from)
          .isEqualTo("not refused");
    // a scan of the edges does read them
    softly.assertThat(answer("SELECT count(*) FROM lives e JOIN town c ON e.target_id = c.rid")).startsWith("SecurityException");
    softly.assertAll();
  }

  /**
   * A scan of lightweight edges walks the vertices at their sources, a table that the statement need not mention. A refusal there
   * names the table of the statement, as PostgreSQL names a table that the user may not read (fork issue #870).
   */
  @Test
  void aRefusedWalkForAScanOfLightweightEdgesNamesTheTableOfTheStatement() {
    for (final String command : List.of("CREATE VERTEX TYPE SecretPeople", "CREATE VERTEX TYPE town", "CREATE EDGE TYPE lives LIGHTWEIGHT",
        "ALTER TYPE lives CUSTOM source_table = 'SecretPeople'", "ALTER TYPE lives CUSTOM target_table = 'town'"))
      database.command("sql", command).close();
    database.transaction(() -> database.newVertex("SecretPeople").save().newEdge("lives", database.newVertex("town").save()));
    bind();

    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of("SELECT count(*) FROM lives", "SELECT * FROM lives", "SELECT source_id FROM lives ORDER BY 1",
        "SELECT count(*) FROM lives e JOIN town c ON e.target_id = c.rid",
        "SELECT c.rid, e.source_id FROM town c JOIN lives e ON e.target_id = c.rid", "UPDATE lives SET target_id = target_id",
        "DELETE FROM lives"))
      softly.assertThat(answer(statement)).as(statement).isEqualTo("SecurityException: permission denied for table lives");
    softly.assertAll();
  }

  @Test
  void anInsertThatIsRightNeedsNoPermissionToRead() {
    bind();
    run("INSERT INTO secret (id, code) VALUES (2, 'new')");
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    assertThat(database.countType("secret", false)).isEqualTo(2);
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  /** The refusal as one string, so that a failure shows what the user was answered, also when the statement was not refused. */
  private String answer(final String statement) {
    final Throwable refusal = catchThrowable(() -> database.command("postgresql", statement).stream().toList());
    return refusal == null ? "not refused" : refusal.getClass().getSimpleName() + ": " + refusal.getMessage();
  }

  /** A user who may change the schema, and may do anything with every table but read those whose name starts with secret. */
  private void bind() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(new SecurityDatabaseUser() {
      @Override
      public String getName() {
        return "writer";
      }

      @Override
      public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
        return true;
      }

      @Override
      public boolean requestAccessOnFile(final int fileId, final ACCESS access) {
        final DocumentType type = database.getSchema().getInvolvedTypeByBucketId(fileId);
        return type == null || requestAccessOnType(type.getName(), access);
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return access != ACCESS.READ_RECORD || !typeName.toLowerCase(Locale.ROOT).startsWith("secret");
      }

      @Override
      public long getResultSetLimit() {
        return -1L;
      }

      @Override
      public long getReadTimeout() {
        return -1L;
      }
    });
  }
}

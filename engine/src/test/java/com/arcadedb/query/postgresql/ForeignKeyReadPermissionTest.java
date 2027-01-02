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
import com.arcadedb.schema.Type;
import com.arcadedb.security.SecurityDatabaseUser;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A foreign key says whether the referenced table holds a value (fork issue #359). So declaring one takes the permission to read that table, as
 * PostgreSQL takes {@code REFERENCES} on it, and a write that has to check one is refused to a user who may not read the table,
 * with one answer for a value that is there and for one that is not.
 */
class ForeignKeyReadPermissionTest {
  private static final String PATH = "target/databases/ForeignKeyReadPermissionTest";

  /** A write that gives a reference a value, with the table it refers to and a value that is there and one that is not. */
  private record Probe(String language, String statement, String table, String present, String absent) {
  }

  private DatabaseFactory factory;
  private Database        database;
  private String          person;
  private String          secretRow;
  private String          secretPerson;

  @BeforeEach
  void setUp() {
    factory = new DatabaseFactory(PATH).setSecurity(db -> {
    });
    if (factory.exists())
      factory.open().drop();

    database = factory.create();
    run("CREATE TABLE secret (id int PRIMARY KEY, code varchar(7) UNIQUE)");
    run("INSERT INTO secret VALUES (1, 'present')");
    run("CREATE TABLE person (id int PRIMARY KEY)");
    run("INSERT INTO person VALUES (1)");
    run("CREATE TABLE secretperson (id int PRIMARY KEY)");
    run("INSERT INTO secretperson VALUES (1)");
    run("CREATE TABLE child (n int, v varchar(7) REFERENCES secret (code))");
    run("INSERT INTO child VALUES (1, NULL)");
    run("CREATE TABLE knows (source_id int NOT NULL REFERENCES person (id), target_id int NOT NULL REFERENCES secretperson (id), PRIMARY KEY (source_id, target_id))");
    run("CREATE TABLE likes (source_id text NOT NULL REFERENCES person (rid) ON DELETE CASCADE,"
        + " target_id text NOT NULL REFERENCES secretperson (rid) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))");
    run("CREATE TABLE own (v varchar(7))");
    run("CREATE TABLE secretcase (\"Code\" int UNIQUE, \"CODE\" int UNIQUE)");
    database.getSchema().createDocumentType("linked").createProperty("ref", Type.LINK, "secret");
    person = rid("person");
    secretRow = rid("secret");
    secretPerson = rid("secretperson");
  }

  @AfterEach
  void tearDown() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    if (database != null && database.isOpen())
      database.drop();
    factory.close();
  }

  @Test
  void declaringAForeignKeyTakesThePermissionToReadTheReferencedTable() {
    bind(true, true);

    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of(
        "CREATE TABLE probe (v varchar(7) REFERENCES secret (code))", //
        "CREATE TABLE probe (v varchar(7) REFERENCES secret (nothing))", //
        "CREATE TABLE probe (v boolean REFERENCES secret (code))", //
        "CREATE TABLE probe (v int REFERENCES secret)", //
        "CREATE TABLE probe (v int, FOREIGN KEY (v) REFERENCES secret (id))", //
        "ALTER TABLE own ADD FOREIGN KEY (v) REFERENCES secret (code)", //
        "ALTER TABLE own ADD CONSTRAINT own_probe FOREIGN KEY (v) REFERENCES secret (nothing)", //
        "ALTER TABLE own ADD COLUMN w varchar(7) REFERENCES secret (code)"))
      softly.assertThat(answer("postgresql", statement)).as(statement)
          .isEqualTo("SecurityException: permission denied for table secret");
    for (final String statement : List.of(
        "CREATE TABLE probe (source_id int NOT NULL REFERENCES person (id), target_id int NOT NULL REFERENCES secretperson (id), PRIMARY KEY (source_id, target_id))",
        "CREATE TABLE probe (source_id int NOT NULL REFERENCES person (id),"
            + " target_id int NOT NULL REFERENCES secretperson (nothing), PRIMARY KEY (source_id, target_id))",
        "CREATE TABLE probe (source_id int NOT NULL REFERENCES person (id),"
            + " target_id text NOT NULL REFERENCES secretperson (rid) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))"))
      softly.assertThat(answer("postgresql", statement)).as(statement)
          .isEqualTo("SecurityException: permission denied for table secretperson");
    // with a nullable end the columns are looked at to tell which kind of table this is
    final String nullable = "CREATE TABLE probe (source_id int REFERENCES person (id), target_id int REFERENCES secretcase (code))";
    softly.assertThat(answer("postgresql", nullable)).as(nullable)
        .isEqualTo("SecurityException: permission denied for table secretcase");
    softly.assertAll();

    assertThat(database.getSchema().existsType("probe")).isFalse();
    assertThat(database.getSchema().getType("own").getPropertyNames()).containsExactly("v");
    assertThat(database.getSchema().getType("own").getAllIndexes(false)).isEmpty();
  }

  @Test
  void aWriterWhoMayNotReadTheReferencedTableLearnsNothingAboutItsValues() {
    final String noRow = secretRow.substring(0, secretRow.indexOf(':')) + ":999";
    final String noPerson = secretPerson.substring(0, secretPerson.indexOf(':')) + ":999";
    final List<Probe> probes = new ArrayList<>();
    probes.add(new Probe("postgresql", "INSERT INTO child (v) VALUES ('%s')", "secret", "present", "absent"));
    probes.add(new Probe("postgresql", "UPDATE child SET v = '%s' WHERE n = 1", "secret", "present", "absent"));
    probes.add(new Probe("sql", "INSERT INTO child SET v = '%s'", "secret", "present", "absent"));
    probes.add(new Probe("sql", "UPDATE child SET v = '%s' WHERE n = 1", "secret", "present", "absent"));
    probes.add(new Probe("postgresql", "INSERT INTO knows (source_id, target_id) VALUES (1, %s)", "secretperson", "1", "99"));
    probes.add(new Probe("postgresql", "INSERT INTO likes (source_id, target_id) VALUES ('" + person + "', '%s')", "secretperson",
        secretPerson, noPerson));
    probes.add(new Probe("postgresql", "INSERT INTO linked (ref) VALUES ('%s')", "secret", secretRow, noRow));

    bind(false, true);
    final SoftAssertions softly = new SoftAssertions();
    for (final Probe probe : probes)
      for (final String value : List.of(probe.present(), probe.absent())) {
        final String statement = probe.statement().formatted(value);
        softly.assertThat(answer(probe.language(), statement)).as(probe.language() + ": " + statement)
            .isEqualTo("SecurityException: permission denied for table " + probe.table());
      }
    softly.assertAll();

    // a null refers to nothing, so there is nothing to check
    run("INSERT INTO child VALUES (2, NULL)");
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    assertThat(count("child")).isEqualTo(2);
    assertThat(count("knows") + count("likes") + count("linked")).isZero();
  }

  @Test
  void aWriterWhoMayReadTheReferencedTableIsAnsweredByWhatIsThere() {
    bind(false, false);

    run("INSERT INTO child (v) VALUES ('present')");
    assertThatThrownBy(() -> run("INSERT INTO child (v) VALUES ('absent')")).hasMessageContaining("is not present in table");
    run("INSERT INTO knows (source_id, target_id) VALUES (1, 1)");
    assertThatThrownBy(() -> run("INSERT INTO knows (source_id, target_id) VALUES (1, 99)")).hasMessageContaining(
        "is not present in table");
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  /** The refusal as one string, so that a failure shows what the user was answered, also when the statement was not refused. */
  private String answer(final String language, final String statement) {
    final Throwable refusal = catchThrowable(() -> database.transaction(() -> database.command(language, statement).close()));
    return refusal == null ? "not refused" : refusal.getClass().getSimpleName() + ": " + refusal.getMessage();
  }

  private String rid(final String type) {
    return database.iterateType(type, false).next().getIdentity().toString();
  }

  private long count(final String type) {
    return database.countType(type, false);
  }

  /**
   * A user who may do anything with every table but those whose name starts with {@code secret}, which it may not read when
   * {@code denied}, and who may change the schema when {@code schema}.
   */
  private void bind(final boolean schema, final boolean denied) {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(new SecurityDatabaseUser() {
      @Override
      public String getName() {
        return "writer";
      }

      @Override
      public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
        return schema;
      }

      @Override
      public boolean requestAccessOnFile(final int fileId, final ACCESS access) {
        final DocumentType type = database.getSchema().getInvolvedTypeByBucketId(fileId);
        return type == null || requestAccessOnType(type.getName(), access);
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return !denied || access != ACCESS.READ_RECORD || !typeName.toLowerCase(Locale.ROOT).startsWith("secret");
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

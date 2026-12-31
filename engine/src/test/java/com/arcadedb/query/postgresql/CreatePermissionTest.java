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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * {@code CREATE TABLE} and {@code CREATE INDEX} ask for the permission to change the schema before they look anything up, as
 * {@code ALTER TABLE} and {@code DROP} do (fork issue #357): their answers say which tables, columns, keys, and indexes there are,
 * which a user without the permission is not told.
 */
class CreatePermissionTest {
  private static final String PATH = "target/databases/CreatePermissionTest";

  private DatabaseFactory factory;
  private Database        database;

  @BeforeEach
  void setUp() {
    factory = new DatabaseFactory(PATH).setSecurity(db -> {
    });
    if (factory.exists())
      factory.open().drop();

    database = factory.create();
    run("CREATE TABLE parent (id int PRIMARY KEY, v text)");
    run("CREATE TABLE secret (id int PRIMARY KEY, code varchar(7) UNIQUE, plain text, vec vector(3))");
    run("CREATE INDEX secret_plain_idx ON secret (plain)");
  }

  @AfterEach
  void tearDown() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    if (database != null && database.isOpen())
      database.drop();
    factory.close();
  }

  @Test
  void aUserWithoutTheSchemaPermissionIsToldNothingByCreate() {
    bindUserWithoutSchemaPermission();

    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of(
        // these say whether a table is there
        "CREATE TABLE secret (a int)", //
        "CREATE TABLE IF NOT EXISTS secret (a int)", //
        "CREATE TABLE child (a int REFERENCES nothing)", //
        // and these what its columns, keys, and types are
        "CREATE TABLE child (a int REFERENCES secret (nothing))", //
        "CREATE TABLE child (a text REFERENCES secret (plain))", //
        "CREATE TABLE child (a boolean REFERENCES secret (code))", //
        "CREATE TABLE child (source_id int NOT NULL REFERENCES secret (id), target_id text REFERENCES secret (code))", //
        "CREATE INDEX ON nothing (v)", //
        "CREATE INDEX IF NOT EXISTS secret_plain_idx ON parent (v)", //
        "CREATE INDEX IF NOT EXISTS secret_pkey ON parent (v)", //
        "CREATE INDEX secret ON parent (v)", //
        "CREATE INDEX ON secret (nothing)", //
        "CREATE INDEX ON secret USING hnsw (plain vector_l2_ops)", //
        "CREATE UNIQUE INDEX ON secret (plain)", //
        // and these change the schema
        "CREATE TABLE child (a int)", //
        "CREATE TABLE child (a int REFERENCES secret (id))", //
        "CREATE INDEX ON parent (v)", //
        "CREATE INDEX ON secret (plain)", //
        "CREATE INDEX ON secret USING hnsw (vec vector_l2_ops)")) {
      final Throwable refusal = catchThrowable(() -> run(statement));
      // one string, so that a failure shows what the user was answered, also when the statement was not refused
      softly.assertThat(refusal == null ? "not refused" : refusal.getClass().getSimpleName() + ": " + refusal.getMessage())
          .as(statement).startsWith("SecurityException: ").contains("not allowed to update schema");
    }
    softly.assertAll();

    assertThat(database.getSchema().getTypes().stream().map(DocumentType::getName)).filteredOn(name -> !name.startsWith("arcadedb"))
        .contains("parent", "secret").doesNotContain("child");
    assertThat(database.getSchema().getType("parent").getAllIndexes(false)).hasSize(1);
  }

  @Test
  void aUserWithTheSchemaPermissionIsToldWhatIsWrong() {
    assertThatThrownBy(() -> run("CREATE TABLE child (a boolean REFERENCES secret (code))")).hasMessageContaining(
        "incompatible types");
    assertThatThrownBy(() -> run("CREATE INDEX ON secret (nothing)")).hasMessageContaining("does not exist");
    run("CREATE INDEX IF NOT EXISTS secret_plain_idx ON parent (v)");
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  /** A user who may not change the schema, and may read every table but those whose name starts with {@code secret}. */
  private void bindUserWithoutSchemaPermission() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(new SecurityDatabaseUser() {
      @Override
      public String getName() {
        return "writer";
      }

      @Override
      public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
        return false;
      }

      @Override
      public boolean requestAccessOnFile(final int fileId, final ACCESS access) {
        final DocumentType type = database.getSchema().getInvolvedTypeByBucketId(fileId);
        return type == null || requestAccessOnType(type.getName(), access);
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return !typeName.toLowerCase(Locale.ROOT).startsWith("secret");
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

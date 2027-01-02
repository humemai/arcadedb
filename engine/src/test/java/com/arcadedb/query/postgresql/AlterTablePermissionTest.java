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
import com.arcadedb.security.SecurityDatabaseUser;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * {@code ALTER TABLE} asks for the permission to change the schema before it looks anything up, as {@code DROP} does (fork issue
 * #355): a refusal names tables and constraints that depend on the table, which a user without the permission is not told.
 */
class AlterTablePermissionTest {
  private static final String PATH = "target/databases/AlterTablePermissionTest";

  private DatabaseFactory factory;
  private Database        database;

  @BeforeEach
  void setUp() {
    factory = new DatabaseFactory(PATH).setSecurity(db -> {
    });
    if (factory.exists())
      factory.open().drop();

    database = factory.create();
    run("CREATE TABLE parent (id int PRIMARY KEY, code text UNIQUE, v text)");
    run("CREATE TABLE secret_child (code text REFERENCES parent (code))");
    run("CREATE TABLE secret_link (source_id int NOT NULL REFERENCES parent (id), target_id int NOT NULL REFERENCES parent (id), PRIMARY KEY (source_id, target_id))");
    run("CREATE SEQUENCE s");
  }

  @AfterEach
  void tearDown() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    if (database != null && database.isOpen())
      database.drop();
    factory.close();
  }

  @Test
  void aUserWithoutTheSchemaPermissionIsToldNothingAboutTheSchema() {
    bindUserWithoutSchemaPermission();

    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of(
        // each of these is refused for what depends on the column or the constraint
        "ALTER TABLE parent DROP COLUMN code", //
        "ALTER TABLE parent DROP COLUMN id", //
        "ALTER TABLE parent DROP COLUMN id CASCADE", //
        "ALTER TABLE parent DROP CONSTRAINT parent_code_key", //
        "ALTER TABLE parent DROP CONSTRAINT parent_pkey", //
        "ALTER TABLE parent DROP CONSTRAINT parent_pkey CASCADE", //
        // and these say whether a table, a column or a constraint is there
        "ALTER TABLE nothing DROP COLUMN v", //
        "ALTER TABLE IF EXISTS nothing DROP COLUMN v", //
        "ALTER TABLE parent DROP COLUMN nothing", //
        "ALTER TABLE parent DROP COLUMN IF EXISTS nothing", //
        "ALTER TABLE parent DROP CONSTRAINT nothing", //
        "ALTER TABLE parent RENAME COLUMN nothing TO other", //
        "ALTER TABLE parent ALTER COLUMN nothing DROP DEFAULT", //
        // and these change the schema
        "ALTER TABLE parent DROP COLUMN v", //
        "ALTER TABLE parent RENAME COLUMN v TO w", //
        "ALTER TABLE parent ADD COLUMN w int", //
        "ALTER TABLE parent ALTER COLUMN v SET NOT NULL", //
        "ALTER TABLE parent ADD CONSTRAINT v_key UNIQUE (v)", //
        "ALTER SEQUENCE s OWNED BY parent.id", //
        "ALTER SEQUENCE s OWNED BY secret_child.nothing", //
        "ALTER TABLE parent ALTER COLUMN id SET DEFAULT nextval('s')", //
        // this one changes nothing, and would say whether the object is there
        "ALTER TABLE parent OWNER TO writer", //
        "ALTER TABLE nothing OWNER TO writer")) {
      final Throwable refusal = catchThrowable(() -> run(statement));
      // one string, so that a failure shows what the user was answered, also when the statement was not refused
      softly.assertThat(refusal == null ? "not refused" : refusal.getClass().getSimpleName() + ": " + refusal.getMessage())
          .as(statement).startsWith("SecurityException: ").contains("not allowed to update schema").doesNotContain("secret");
    }
    softly.assertAll();

    assertThat(database.getSchema().getType("parent").getPropertyNames()).containsExactlyInAnyOrder("id", "code", "v");
  }

  @Test
  void aUserWithTheSchemaPermissionIsToldWhatDepends() {
    assertThatThrownBy(() -> run("ALTER TABLE parent DROP COLUMN code")).hasMessageContaining("on table secret_child");
    assertThatThrownBy(() -> run("ALTER TABLE parent DROP CONSTRAINT parent_pkey")).hasMessageContaining(
        "link table secret_link");
  }

  /** {@code ALTER INDEX} of the index of a key does not say which table has it to a user who may not read that table. */
  @Test
  void aRenameOfTheIndexOfAKeyDoesNotNameItsTable() {
    run("CREATE TABLE secret_keyed (k int CONSTRAINT hush PRIMARY KEY)");
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(new SecurityDatabaseUser() {
      @Override
      public String getName() {
        return "changer";
      }

      @Override
      public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
        return true;
      }

      @Override
      public boolean requestAccessOnFile(final int fileId, final ACCESS access) {
        return false;
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return false;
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
    assertThatThrownBy(() -> run("ALTER INDEX hush RENAME TO parent")).isInstanceOf(SecurityException.class)
        .hasMessage("permission denied for index hush");
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  /** A user who may neither change the schema nor read the tables that depend on {@code parent}. */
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
        return database.getSchema().getType("parent").getBucketIds(false).contains(fileId);
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return "parent".equals(typeName);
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

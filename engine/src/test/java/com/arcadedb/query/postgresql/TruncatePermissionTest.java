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
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.security.SecurityDatabaseUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * {@code TRUNCATE} deletes rows, so a user who may not delete the rows of a table may not truncate it (fork issue #386). PostgreSQL
 * asks for its own {@code TRUNCATE} privilege, which a role with {@code SELECT} and {@code DELETE} lacks; the engine has no such
 * privilege, and the permission to delete records is the one it asks for, as {@code DELETE} does.
 */
class TruncatePermissionTest {
  private static final String PATH = "target/databases/TruncatePermissionTest";

  private DatabaseFactory factory;
  private Database        database;

  @BeforeEach
  void setUp() {
    factory = new DatabaseFactory(PATH).setSecurity(db -> {
    });
    if (factory.exists())
      factory.open().drop();
    database = factory.create();
    run("CREATE TABLE notes (id int PRIMARY KEY, body text)");
    run("INSERT INTO notes VALUES (1, 'a'), (2, 'b')");
  }

  @AfterEach
  void tearDown() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    if (database != null && database.isOpen())
      database.drop();
    factory.close();
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private long count() {
    try (final ResultSet rows = database.query("postgresql", "SELECT count(*) AS n FROM notes")) {
      return ((Number) rows.next().getProperty("n")).longValue();
    }
  }

  @Test
  void aUserWhoMayNotDeleteMayNotTruncate() {
    bindReader();
    for (final String statement : List.of("DELETE FROM notes", "TRUNCATE notes", "TRUNCATE notes RESTART IDENTITY")) {
      Throwable root = catchThrowable(() -> run(statement));
      assertThat(root).as(statement).isNotNull();
      while (root.getCause() != null && !(root instanceof SecurityException))
        root = root.getCause();
      assertThat(root).as(statement).isInstanceOf(SecurityException.class);
      assertThat(count()).as(statement).isEqualTo(2);
    }
  }

  /** A user who reads every table and changes nothing. */
  private void bindReader() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(new SecurityDatabaseUser() {
      @Override
      public String getName() {
        return "reader";
      }

      @Override
      public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
        return false;
      }

      @Override
      public boolean requestAccessOnFile(final int fileId, final ACCESS access) {
        return access == ACCESS.READ_RECORD;
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return access == ACCESS.READ_RECORD;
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

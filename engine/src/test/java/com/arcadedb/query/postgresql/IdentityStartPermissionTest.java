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
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** A user who may read a table and not the counters can still read {@code information_schema.columns} (fork issue #954). */
class IdentityStartPermissionTest {
  private Database database;

  @AfterEach
  void tearDown() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    database.drop();
  }

  @Test
  void theStartIsNotToldAndTheColumnsAre() {
    final DatabaseFactory factory = new DatabaseFactory("target/databases/IdentityStartPermissionTest").setSecurity(db -> {
    });
    if (factory.exists())
      factory.open().drop();
    database = factory.create();
    database.command("postgresql", "CREATE TABLE t (id int GENERATED ALWAYS AS IDENTITY (START WITH 5))").close();
    final String query = "SELECT identity_start FROM information_schema.columns WHERE table_name = 't'";
    try (final ResultSet result = database.query("postgresql", query)) {
      assertThat(result.next().<String>getProperty("identity_start")).isEqualTo("5");
    }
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
        return database.getSchema().getType("t").getBucketIds(false).contains(fileId);
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return "t".equals(typeName);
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
    try (final ResultSet result = database.query("postgresql", query)) {
      assertThat(result.next().<String>getProperty("identity_start")).isNull();
    }
  }
}

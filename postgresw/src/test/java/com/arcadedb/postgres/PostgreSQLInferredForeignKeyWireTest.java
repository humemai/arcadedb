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
package com.arcadedb.postgres;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** What a client reads of the foreign keys of an edge type that openCypher made (fork issue #1098). */
class PostgreSQLInferredForeignKeyWireTest extends PostgresWireProtocolTestBase {

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  @Test
  void jdbcReadsTheImportedKeysOfAnEdgeTypeOfOpenCypher() throws Exception {
    final Database database = getServerDatabase(0, getDatabaseName());
    database.transaction(() -> database.command("opencypher", "CREATE (:person {name: 'Ada'})-[:likes]->(:movie {title: 'Heat'})")
        .close());

    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    try (final Connection connection = DriverManager.getConnection(getServerPostgresJdbcUrl(), properties)) {
      final List<String> imported = new ArrayList<>();
      try (final ResultSet keys = connection.getMetaData().getImportedKeys(null, null, "likes")) {
        while (keys.next())
          imported.add(keys.getString("FKCOLUMN_NAME") + " -> " + keys.getString("PKTABLE_NAME") + "."
              + keys.getString("PKCOLUMN_NAME") + " " + keys.getString("FK_NAME") + " " + keys.getShort("DELETE_RULE"));
      }
      assertThat(imported).containsExactlyInAnyOrder("source_id -> person.id likes_source_id_fkey 0",
          "target_id -> movie.id likes_target_id_fkey 0");

      final List<String> constraints = new ArrayList<>();
      try (final Statement statement = connection.createStatement();
          final ResultSet result = statement.executeQuery("SELECT conname, conenforced, convalidated, pg_get_constraintdef(oid)"
              + " FROM pg_constraint WHERE contype = 'f' AND conrelid = 'likes'::regclass ORDER BY conname")) {
        while (result.next())
          constraints.add(result.getString(1) + " " + result.getString(2) + " " + result.getString(3) + " " + result.getString(4));
      }
      assertThat(constraints).containsExactly(
          "likes_source_id_fkey f f FOREIGN KEY (source_id) REFERENCES person(id) ON DELETE CASCADE NOT ENFORCED",
          "likes_target_id_fkey f f FOREIGN KEY (target_id) REFERENCES movie(id) ON DELETE CASCADE NOT ENFORCED");
    }
  }
}

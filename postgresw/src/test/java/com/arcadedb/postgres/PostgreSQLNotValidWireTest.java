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
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** What the catalog shows of a constraint that was added {@code NOT VALID} (fork issue #971), as PostgreSQL 18 shows it. */
class PostgreSQLNotValidWireTest extends PostgresWireProtocolTestBase {

  // of the one table: the database of the tests has edges, whose foreign keys are listed too (fork issue #1098)
  private static final String CONSTRAINTS = "SELECT conname, convalidated, pg_get_constraintdef(oid) FROM pg_constraint"
      + " WHERE contype IN ('c', 'f') AND conrelid = 't'::regclass ORDER BY conname";

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  @Test
  void theCatalogShowsWhetherAConstraintIsValidated() throws Exception {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    try (final Connection connection = DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
        final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE p (id int PRIMARY KEY)");
      statement.execute("CREATE TABLE t (a int, b int)");
      statement.execute("ALTER TABLE t ADD CONSTRAINT c CHECK (a > 0) NOT VALID");
      statement.execute("ALTER TABLE t ADD CONSTRAINT f FOREIGN KEY (b) REFERENCES p ON DELETE CASCADE NOT VALID");
      assertThat(rows(statement)).containsExactly("c f CHECK ((a > 0)) NOT VALID",
          "f f FOREIGN KEY (b) REFERENCES p(id) ON DELETE CASCADE NOT VALID");
      statement.execute("ALTER TABLE t ADD CONSTRAINT g FOREIGN KEY (a) REFERENCES p DEFERRABLE NOT VALID");
      statement.execute("ALTER TABLE t ADD CONSTRAINT h FOREIGN KEY (a) REFERENCES p NOT VALID INITIALLY DEFERRED DEFERRABLE");
      assertThat(rows(statement)).contains("g f FOREIGN KEY (a) REFERENCES p(id) DEFERRABLE NOT VALID",
          "h f FOREIGN KEY (a) REFERENCES p(id) DEFERRABLE INITIALLY DEFERRED NOT VALID");
      statement.execute("ALTER TABLE t DROP CONSTRAINT g");
      statement.execute("ALTER TABLE t DROP CONSTRAINT h");

      statement.execute("ALTER TABLE t VALIDATE CONSTRAINT c");
      statement.execute("ALTER TABLE t VALIDATE CONSTRAINT f");
      assertThat(rows(statement)).containsExactly("c t CHECK ((a > 0))", "f t FOREIGN KEY (b) REFERENCES p(id) ON DELETE CASCADE");
    }
  }

  private static List<String> rows(final Statement statement) throws SQLException {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = statement.executeQuery(CONSTRAINTS)) {
      while (result.next())
        rows.add(result.getString(1) + " " + result.getString(2) + " " + result.getString(3));
    }
    return rows;
  }
}

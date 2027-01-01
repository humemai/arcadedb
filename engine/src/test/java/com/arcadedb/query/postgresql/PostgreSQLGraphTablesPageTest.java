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
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs the example of {@code docs/postgresql-graph-tables.md}, so that the page cannot drift from what runs. */
class PostgreSQLGraphTablesPageTest extends TestHelper {

  @Test
  void theExampleAnswersAsThePageSays() throws IOException {
    final String page = Files.readString(Path.of("..", "docs", "postgresql-graph-tables.md"));

    final List<String> notices = new ArrayList<>();
    for (final String statement : block(page, "sql").split(";"))
      if (!statement.isBlank())
        database.transaction(() -> {
          try (final ResultSet answer = database.command("postgresql", statement.strip())) {
            notices.addAll(((PostgreSQLResultSet) answer).notices());
          }
        });
    assertThat(notices).containsExactly(block(page, "text").strip());

    final List<String> rows = new ArrayList<>();
    try (final ResultSet answer = database.query("opencypher", block(page, "cypher"))) {
      while (answer.hasNext()) {
        final Result row = answer.next();
        rows.add("| " + row.getProperty("a.name") + " | " + row.getProperty("type(r)") + " | " + row.getProperty("b.name") + " |");
      }
    }
    assertThat(rows).hasSize(1);
    assertThat(page).contains(rows.get(0));
  }

  private static String block(final String page, final String language) {
    final Matcher matcher = Pattern.compile("```" + language + "\n(.*?)```", Pattern.DOTALL).matcher(page);
    assertThat(matcher.find()).isTrue();
    return matcher.group(1);
  }
}

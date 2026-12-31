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
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Schema;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Execute the SQL in the guide in order, including the deliberate refusal at the end. */
class PostgreSQLIndexGuideTest extends TestHelper {
  @Test
  void theGuideShowsThePlansTheReaderGets() throws IOException {
    final Path root = Path.of(System.getProperty("basedir", "."));
    final Path guide = Path.of("docs", "postgresql-indexes.md");
    final String page = Files.readString(root.resolve(Files.exists(root.resolve(guide)) ? guide : Path.of("..").resolve(guide)));
    final var blocks = Pattern.compile("(?ms)^```sql\\R(.*?)^```[ \\t]*\\r?$").matcher(page);
    final List<String> plans = new ArrayList<>();
    final List<Object> answers = new ArrayList<>();
    int refusals = 0;
    while (blocks.find())
      for (final String statement : blocks.group(1).split(";")) {
        final String sql = statement.strip();
        if (sql.isEmpty())
          continue;
        if (sql.startsWith("CREATE INDEX by_lower_email ")) {
          assertThatThrownBy(() -> database.command("postgresql", sql).close())
              .isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
              .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("0A000"));
          refusals++;
          continue;
        }
        try (final ResultSet rows = database.command("postgresql", sql)) {
          if (sql.startsWith("EXPLAIN "))
            plans.add(String.join("\n", rows.stream().map(row -> row.<String>getProperty("QUERY PLAN")).toList()));
          else if (sql.startsWith("SELECT "))
            rows.forEachRemaining(row -> answers.add(row.getProperty("id")));
        }
      }

    assertThat(plans).hasSize(7);
    assertThat(plans.get(0)).contains("FETCH FROM INDEX customers[id]");
    assertThat(plans.get(1)).contains("FETCH FROM INDEX customers[email]");
    assertThat(plans.get(2)).contains("FETCH FROM INDEX orders[customer_id]");
    assertThat(plans.get(3)).contains("SCAN TYPE orders");
    assertThat(plans.get(4)).contains("FETCH FROM INDEX orders[region, reference_code]");
    assertThat(plans.get(5)).contains("SCAN TYPE orders");
    assertThat(plans.get(6)).contains("VECTOR INDEX SEARCH");
    assertThat(answers).containsExactly(12, 2);
    final var orders = database.getSchema().getType("orders");
    assertThat(orders.getPolymorphicIndexByProperties("details")).isNull();
    assertThat(orders.getPolymorphicIndexByProperties("state")).isNull();
    assertThat(database.getSchema().getType("items").getPolymorphicIndexByProperties("embedding").getType())
        .isEqualTo(Schema.INDEX_TYPE.LSM_VECTOR);
    assertThat(refusals).isOne();
  }
}

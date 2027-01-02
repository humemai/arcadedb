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
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.VertexType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Fork issue #1136: a join table whose columns are not source_id and target_id says that it is no relationship. */
class PostgreSQLJoinTableNoticeTest extends TestHelper {

  private List<String> run(final String statement) {
    try (final ResultSet result = database.command("postgresql", statement)) {
      return ((PostgreSQLResultSet) result).notices();
    }
  }

  @BeforeEach
  void tables() {
    run("CREATE TABLE person (id int PRIMARY KEY)");
    run("CREATE TABLE city (id int PRIMARY KEY)");
  }

  @Test
  void aJoinTableSaysSo() {
    final String notice = "table \"visited\" is an ordinary table, not a link table, so openCypher does not see it as a"
        + " relationship: name person_id source_id and city_id target_id to make it a link table";

    assertThat(run("CREATE TABLE visited (person_id int NOT NULL REFERENCES person, city_id int NOT NULL REFERENCES city,"
        + " PRIMARY KEY (person_id, city_id))")).containsExactly(notice);
    assertThat(database.getSchema().getType("visited")).isInstanceOf(VertexType.class);
    assertThat(run("CREATE TABLE u (a int REFERENCES person, b int REFERENCES city, UNIQUE (b, a), PRIMARY KEY (a, b))"))
        .singleElement().asString().contains("name a source_id and b target_id");
    assertThat(run("CREATE TABLE v (a int NOT NULL REFERENCES person, b int NOT NULL REFERENCES city, UNIQUE (a, b))")).hasSize(1);
  }

  @Test
  void aJoinTableThatCannotBeALinkTableSaysWhy() {
    final String[] tables = {
        "f (a bigint NOT NULL REFERENCES person, b int NOT NULL REFERENCES city, PRIMARY KEY (a, b))",
        "g (a int NOT NULL DEFAULT 1 REFERENCES person, b int NOT NULL REFERENCES city, PRIMARY KEY (a, b))",
        "h (a int NOT NULL REFERENCES person DEFERRABLE, b int NOT NULL REFERENCES city, PRIMARY KEY (a, b))",
        "i (a int NOT NULL REFERENCES person, b int NOT NULL REFERENCES city, PRIMARY KEY (a, b), CHECK (a <> b))" };
    for (final String table : tables)
      assertThat(run("CREATE TABLE " + table)).as(table).singleElement().asString()
          .contains("Naming a source_id and b target_id is not enough to make it a link table: ")
          .doesNotContain(": name a source_id");
  }

  @Test
  void aTakenEndNameIsNotRecommendedAsItIs() {
    assertThat(run("CREATE TABLE j (a int NOT NULL REFERENCES person, b int NOT NULL REFERENCES city, source_id text,"
        + " PRIMARY KEY (a, b))")).singleElement().asString()
        .contains("give the other column source_id another name, then name a source_id and b target_id");
  }

  @Test
  void otherTablesSayNothing() {
    // no key over the two, a nullable column, a key with a third column, and one foreign key
    assertThat(run("CREATE TABLE t_a (a int NOT NULL REFERENCES person, b int NOT NULL REFERENCES city)")).isEmpty();
    assertThat(run("CREATE TABLE t_b (a int NOT NULL REFERENCES person, b int REFERENCES city, UNIQUE (a, b))")).isEmpty();
    assertThat(run("CREATE TABLE t_c (a int REFERENCES person, b int REFERENCES city, n int, PRIMARY KEY (a, b, n))")).isEmpty();
    assertThat(run("CREATE TABLE t_d (a int REFERENCES person, n int, PRIMARY KEY (a, n))")).isEmpty();
    assertThat(run("CREATE TABLE t_e (source_id int NOT NULL REFERENCES person, target_id int NOT NULL REFERENCES city,"
        + " PRIMARY KEY (source_id, target_id))")).isEmpty();
  }
}

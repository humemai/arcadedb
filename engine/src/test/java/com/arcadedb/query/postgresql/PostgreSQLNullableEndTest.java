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
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.VertexType;
import com.arcadedb.serializer.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Fork issue #1100: a join table with a nullable end is an ordinary table with two foreign keys. */
class PostgreSQLNullableEndTest extends TestHelper {

  private List<String> run(final String statement) {
    try (final ResultSet result = database.command("postgresql", statement)) {
      return ((PostgreSQLResultSet) result).notices();
    }
  }

  @Test
  void nullableEndsMakeAnOrdinaryTable() {
    assertThat(run("CREATE TABLE person (id int PRIMARY KEY, name text)")).isEmpty();

    assertThat(run("CREATE TABLE knows (id serial PRIMARY KEY, source_id int  REFERENCES person, target_id int  REFERENCES person, UNIQUE (source_id, target_id))")).containsExactly(
        "table \"knows\" is an ordinary table, not a link table, so openCypher does not see it as a relationship:"
            + " source_id and target_id are nullable, so declare them NOT NULL");
    assertThat(database.getSchema().getType("knows")).isInstanceOf(VertexType.class);
    run("INSERT INTO person VALUES (1, 'Ada')");
    run("INSERT INTO knows (source_id, target_id) VALUES (1, NULL)");
    assertThatThrownBy(() -> run("INSERT INTO knows (source_id, target_id) VALUES (1, 2)"))
        .hasMessageContaining("knows_target_id_fkey");
    assertThatThrownBy(() -> run("DELETE FROM person")).hasMessageContaining("knows_source_id_fkey");
  }

  @Test
  void oneNullableEndIsEnoughAndAPrimaryKeyMakesBothNotNull() {
    run("CREATE TABLE person (id int PRIMARY KEY)");

    assertThat(run("CREATE TABLE a (id int PRIMARY KEY, source_id int NOT NULL REFERENCES person, "
        + "target_id int REFERENCES person ON DELETE SET NULL, UNIQUE (source_id, target_id))"))
        .singleElement().asString().contains("target_id is nullable");
    assertThat(run("CREATE TABLE c (source_id int REFERENCES person, target_id int REFERENCES person, PRIMARY KEY (source_id, target_id))"))
        .isEmpty();
    assertThat(database.getSchema().getType("c")).isInstanceOf(EdgeType.class);
  }

  @Test
  void theNoticeReachesAReplicaThatForwardsTheStatement() {
    run("CREATE TABLE person (id int PRIMARY KEY)");

    try (final ResultSet answer = database.command("postgresql",
        "CREATE TABLE knows (id int PRIMARY KEY, source_id int REFERENCES person, target_id int REFERENCES person, "
            + "UNIQUE (source_id, target_id))")) {
      final JSONObject sent = new JSONObject().put(ForwardedAnswer.FIELD,
          ForwardedAnswer.toJSON((PostgreSQLResultSet) answer, 0, row -> {
          }));
      assertThat(ForwardedAnswer.fromJSON(new JSONObject(sent.toString())).notices())
          .isEqualTo(((PostgreSQLResultSet) answer).notices()).hasSize(1);
    }
  }

  @Test
  void aNullableEndOnARecordIdIsRefused() {
    database.command("sql", "CREATE VERTEX TYPE v").close();

    assertThatThrownBy(() -> run("CREATE TABLE a (source_id text REFERENCES v (rid), target_id text REFERENCES v (rid))"))
        .isInstanceOf(PostgreSQLFeatureNotSupportedException.class);
    assertThatThrownBy(() -> run("CREATE TABLE a (source_id text REFERENCES v, target_id text REFERENCES v)"))
        .isInstanceOf(PostgreSQLFeatureNotSupportedException.class);
  }
}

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

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code data['k']} on a {@code jsonb} column, against PostgreSQL 18 (fork issue #289): a member, a nested member, an element,
 * a subscript in a condition and in a parenthesis, the answers of values that have no such member, and the SQLAlchemy 2 dialect,
 * which writes {@code data['k']} for a server that reports version 14 or later.
 */
class PostgreSQLJsonbSubscriptTest extends PostgreSQLSideBySideTestBase {
  private static final String SCRIPT = """
      import sys
      import psycopg
      import sqlalchemy as sa
      from sqlalchemy.dialects.postgresql import JSONB

      engine = sa.create_engine("postgresql+psycopg://", creator=lambda: psycopg.connect(sys.argv[1]))
      print(engine.connect().connection.dbapi_connection.info.server_version // 10000)
      meta = sa.MetaData()
      docs = sa.Table("docs_sa", meta, sa.Column("id", sa.Integer, primary_key=True), sa.Column("data", JSONB))
      meta.create_all(engine)
      with engine.begin() as c:
          c.execute(docs.insert(), [
              {"id": 1, "data": {"k": "v", "n": 1, "a": {"b": [10, {"x": "deep"}]}}},
              {"id": 2, "data": {"k": "w", "n": 2}},
              {"id": 3, "data": [5, 6]},
          ])
      with engine.connect() as c:
          def show(statement):
              print(c.execute(statement).all())
          show(sa.select(docs.c.id, docs.c.data["k"]).order_by(docs.c.id))
          show(sa.select(docs.c.id, docs.c.data["a"]["b"][1]["x"]).order_by(docs.c.id))
          show(sa.select(docs.c.id, docs.c.data[0]).order_by(docs.c.id))
          show(sa.select(docs.c.id).where(docs.c.data["k"].as_string() == "v"))
          show(sa.select(docs.c.id).where(docs.c.data["n"].as_integer() > 1))
          show(sa.select(docs.c.id).where(docs.c.data["a"]["b"][0].as_integer() == 10))
      """;

  @Test
  void aSubscriptOfJsonbAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String setup : List.of("CREATE TABLE docs (id int PRIMARY KEY, data jsonb)",
            "INSERT INTO docs VALUES (1, '{\"k\": \"v\", \"n\": 1, \"a\": {\"b\": [10, {\"x\": \"deep\"}]}}'),"
                + " (2, '{\"k\": \"w\", \"n\": 2}'), (3, '[5, 6, {\"y\": 1}]'), (4, '\"text\"'), (5, NULL), (6, 'null')"))
          both(postgres, arcade, setup);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        for (final String query : List.of("SELECT id, data['k'] FROM docs ORDER BY id",
            "SELECT id, data['a']['b'] FROM docs ORDER BY id", "SELECT id, data['a']['b'][1]['x'] FROM docs ORDER BY id",
            "SELECT id, data[0], data[1], data[2]['y'], data[-1] FROM docs ORDER BY id",
            "SELECT docs.id, docs.data['k'], d.data['n'] FROM docs d, docs WHERE d.id = docs.id ORDER BY docs.id",
            "SELECT id FROM docs WHERE data['k'] = '\"v\"'", "SELECT id FROM docs WHERE data['n'] <> '1'",
            "SELECT id FROM docs WHERE data['a']['b'][0] = '10'::jsonb",
            "SELECT id, (data['a'])['b'], (data)['k'] FROM docs ORDER BY id",
            "SELECT id, data['k'] ->> 0, data['a'] ->> 'b' FROM docs ORDER BY id",
            "SELECT id, data['missing'], data['k']['z'], data['k'][0] FROM docs ORDER BY id",
            "SELECT id FROM docs WHERE data['k'] IS NOT NULL ORDER BY id",
            "SELECT id, ('{\"q\": [1, 2]}'::jsonb)['q'][1] FROM docs WHERE id = 1"))
          sameValues(postgres, arcade, query);
        // what cannot be subscripted, and what the language does not read yet
        sameError(postgres, arcade, "SELECT id[1] FROM docs", "42804");
        sameValues(postgres, arcade, "SELECT (ARRAY[1, 2])[1]");
        sameError(postgres, arcade, "SELECT data[1:2] FROM docs", "42804");
        for (final String query : List.of("SELECT (ARRAY[1, 2, 3])[2:5], (ARRAY[1, 2, 3])[:2], (ARRAY[1, 2, 3])[3:2]",
            "SELECT (ARRAY[1, 2, 3])[0:1], (ARRAY[1, 2, 3])[4:5], (ARRAY[1, 2, 3])[:], (ARRAY[1, 2, 3])[NULL:2]",
            "SELECT array_ndims(ARRAY[1, 2]), array_ndims('{}'::int[]), array_dims(ARRAY[1, 2]), array_dims('{}'::int[])",
            "SELECT array_length(ARRAY[1, 2], 1), array_length(ARRAY[1, 2], 2), array_length('{}'::int[], 1), cardinality('{}'::int[])",
            "SELECT array_lower(ARRAY[1, 2], 1), array_upper(ARRAY[1, 2], 1), array_upper(ARRAY[1, 2], 0)"))
          sameValues(postgres, arcade, query);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
      python(container, SCRIPT);
    }
  }
}

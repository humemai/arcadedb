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

import java.util.List;

/**
 * A {@code vector} column over the wire against PostgreSQL 18 with pgvector (fork issue #463): the text that a client without a
 * pgvector driver reads, and the values that pgvector-python reads and writes after {@code register_vector}. The script runs
 * once against each server and has to print the same lines.
 */
class PostgreSQLVectorWireTest extends PostgreSQLSideBySideTestBase {
  private static final String SCRIPT = """
      import sys
      import numpy as np
      import psycopg
      from pgvector.psycopg import register_vector

      CONNINFO = sys.argv[1]

      with psycopg.connect(CONNINFO, autocommit=True) as plain:
          plain.execute("CREATE EXTENSION IF NOT EXISTS vector")
          plain.execute("CREATE TABLE items (id int PRIMARY KEY, embedding vector(3))")
          # a text parameter, read back as text: what a client without a pgvector driver sees
          plain.execute("INSERT INTO items VALUES (1, '[1,2,3]'), (2, '[0.5,-1.25,0.00001]')")
          print(plain.execute("SELECT id, embedding FROM items ORDER BY id").fetchall())
          print(plain.execute("SELECT embedding::text FROM items ORDER BY id").fetchall())
          print([d.type_code == plain.execute("SELECT embedding FROM items").description[0].type_code
                 for d in plain.execute("SELECT embedding, embedding FROM items").description])

          # pgvector-python: its loaders and dumpers, in text and in binary
          register_vector(plain)
          plain.execute("INSERT INTO items VALUES (3, %s), (4, %s)", (np.array([3, 2, 1]), np.array([0.25, 0.125, 8.5])))
          print(plain.execute("SELECT id, embedding FROM items ORDER BY id").fetchall())
          binary = plain.cursor(binary=True)
          print(binary.execute("SELECT id, embedding FROM items ORDER BY id").fetchall())
          print(plain.execute("SELECT id FROM items ORDER BY embedding <-> %s LIMIT 2", (np.array([1, 2, 3]),)).fetchall())
          plain.execute("INSERT INTO items VALUES (5, %s)", (np.array([9, 9, 9]),), binary=True)
          print(plain.execute("SELECT embedding FROM items WHERE id = 5").fetchall())
      """;

  @Test
  void aVectorColumnIsReadAndWrittenAsPgvectorDoes() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      python(container, SCRIPT, List.of("pgvector", "numpy"));
    }
  }
}

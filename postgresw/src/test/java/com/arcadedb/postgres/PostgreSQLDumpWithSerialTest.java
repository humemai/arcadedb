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

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A file that {@code pg_dump --inserts} of PostgreSQL 18 wrote with its default options, sent over the PostgreSQL protocol statement
 * by statement (fork issue #828): {@code serial} keys, a foreign key, a view, an enum type, and the owner of each.
 */
class PostgreSQLDumpWithSerialTest extends PostgreSQLSideBySideTestBase {

  @Test
  void aDumpWithSerialColumnsLoads() throws Exception {
    final String dump;
    try (final InputStream file = getClass().getResourceAsStream("/pg18-dump-serial.sql")) {
      // the comments, and the commands of psql, which it does not send
      dump = new String(file.readAllBytes(), StandardCharsets.UTF_8).lines()
          .filter(line -> !line.startsWith("--") && !line.startsWith("\\")).collect(Collectors.joining("\n"));
    }
    try (final Connection arcade = arcade("")) {
      for (final String statement : dump.split(";\n"))
        if (!statement.isBlank())
          run(arcade, statement);
      run(arcade, "RESET search_path");
      assertThat(answer(arcade, "SELECT * FROM titles ORDER BY name", false)).contains("Ann|One|", "Bo|Two|");

      // three, two, and no rows were in the file
      run(arcade, "INSERT INTO author (name) VALUES ('Di')");
      run(arcade, "INSERT INTO book (author_id, title) VALUES (4, 'Four')");
      run(arcade, "INSERT INTO review (stars) VALUES (5)");
      assertThat(answer(arcade, "SELECT id FROM author WHERE name = 'Di'", false)).contains("4|");
      assertThat(answer(arcade, "SELECT id FROM book WHERE title = 'Four'", false)).contains("3|");
      assertThat(answer(arcade, "SELECT id FROM review", false)).contains("1|");
      assertThat(answer(arcade, "SELECT pg_get_serial_sequence('book', 'id')", false)).contains("public.book_id_seq|");
      // by their full names, as pg_dump writes setval
      assertThat(answer(arcade, "SELECT pg_catalog.pg_get_serial_sequence('review', 'id')", false)).contains("public.review_id_seq|");
      assertThat(answer(arcade, "SELECT pg_catalog.nextval('review_id_seq')", false)).contains("2|");
      assertThat(answer(arcade, "SELECT pg_catalog.currval('review_id_seq'), pg_catalog.lastval()", false)).contains("2|2|");
      assertThat(state(arcade, "INSERT INTO book (author_id) VALUES (99)")).isEqualTo("23503");

      run(arcade, "DROP TABLE review");
      assertThat(state(arcade, "SELECT nextval('review_id_seq')")).isEqualTo("42P01");
    }
  }
}

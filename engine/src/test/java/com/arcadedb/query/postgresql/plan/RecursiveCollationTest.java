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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A column of {@code WITH RECURSIVE} whose collation is another than that of the non-recursive term is refused. The answers and the
 * messages are those of PostgreSQL 18, except where a test says that this language cannot tell the collation.
 */
class RecursiveCollationTest extends TestHelper {
  private static final String FROM_C = "SELECT x FROM (VALUES('a' COLLATE \"C\"),('b')) t(x)";

  @Test
  void anotherCollationInTheRecursiveTermIsRefused() {
    assertRefused(FROM_C, "(x || 'c') COLLATE \"POSIX\"", "C", "POSIX");
    assertRefused(FROM_C, "(x || 'c') COLLATE \"default\"", "C", "default");
    assertRefused("SELECT 'a'", "(x || 'c') COLLATE pg_catalog.\"C\"", "default", "C");
    assertRefused("SELECT 'a'::text", "x || 'c' COLLATE \"C\"", "default", "C");
    assertRefused("SELECT 'a'::varchar", "((x || 'c') COLLATE \"C\")::varchar", "default", "C");
    assertRefused("SELECT true::text", "x || 'c' COLLATE \"C\"", "default", "C");
    assertRefused("SELECT 1.5::text", "x || 'c' COLLATE \"C\"", "default", "C");
    assertRefused("SELECT NULL::text", "x || 'c' COLLATE ucs_basic", "default", "ucs_basic");
  }

  @Test
  void twoExplicitCollationsOfTheTermsDoNotMatch() {
    assertMismatch("SELECT 'a' COLLATE \"C\"", "SELECT (n || 'c') COLLATE \"POSIX\" FROM r", "UNION ALL",
        "collation mismatch between explicit collations \"C\" and \"POSIX\"");
  }

  @Test
  void theSameCollationOnBothSidesIsTaken() {
    assertTaken(FROM_C, "(n || 'c') COLLATE \"C\"");
    assertTaken(FROM_C, "n || 'c'");
    assertTaken("SELECT 'a'", "n || 'c'");
    assertTaken("SELECT 'a'", "(n || 'c') COLLATE \"default\"");
    assertTaken("SELECT 'a' COLLATE \"C\"", "(n || 'c') COLLATE \"C\"");
    // COLLATE of the first term beats the collation that the recursive term gets from a column
    assertTaken("SELECT 'a' COLLATE \"C\"", "n || 'c'");
    assertTaken("SELECT v FROM (SELECT 'a' COLLATE \"POSIX\" AS v) s", "(n || 'c') COLLATE \"POSIX\"");
    assertTaken("SELECT s.v FROM (SELECT 'a' COLLATE \"POSIX\" AS v UNION ALL SELECT 'b') s", "n || 'c'");
    // COLLATE of the first term decides the first operation only: its column yields to the C of the last term
    assertTaken("SELECT 'a' COLLATE \"default\" UNION ALL SELECT 'b'::text UNION ALL SELECT x FROM (VALUES ('c' COLLATE \"C\")) v(x)",
        "(n || 'c') COLLATE \"C\"");
    assertTaken("VALUES ('a'::text COLLATE \"default\") UNION ALL SELECT x FROM (VALUES ('b'::text COLLATE \"C\")) v(x)",
        "(n || 'c') COLLATE \"C\"");
    // the name type has the C collation
    assertTaken("SELECT 'a'::name", "(n || 'c')::name COLLATE \"C\"");
    assertThat(rows("SELECT 1", "SELECT n + 1 FROM r WHERE n < 3", "UNION ALL")).isEqualTo(3);
  }

  /** Each level names the column of the one below twice: a level that is read again for each of them takes for ever. */
  @Test
  @Timeout(30)
  void aColumnThatIsReadTwiceAtEachLevelIsReadOnce() {
    String nested = "SELECT x FROM (VALUES ('a' COLLATE \"C\")) v(x) WHERE false";
    for (int i = 0; i < 40; i++)
      nested = "SELECT x || x AS x FROM (" + nested + ") s";
    assertMismatch(nested, "SELECT (n || 'c') COLLATE \"POSIX\" FROM r", "UNION ALL", "has collation \"C\" in non-recursive term");
  }

  /** PostgreSQL refuses the second, where the column keeps its collation: here it does not, so nothing can be told. */
  @Test
  void aColumnOfATableRefusesNothing() {
    database.command("postgresql", "CREATE TABLE words (w text COLLATE \"POSIX\")");
    database.transaction(() -> database.command("postgresql", "INSERT INTO words VALUES ('a')"));
    assertTaken("SELECT w FROM words", "(n || 'c') COLLATE \"POSIX\"");
    assertTaken("SELECT w FROM words", "(n || 'c') COLLATE \"C\"");
    assertTaken("VALUES ('a'::text COLLATE \"default\") UNION ALL SELECT w FROM words", "(n || 'c') COLLATE \"POSIX\"");
  }

  private void assertTaken(final String first, final String next) {
    assertThat(rows(first, "SELECT " + next + " FROM r WHERE length(n) < 3", "UNION ALL")).as(first + ", " + next).isPositive();
  }

  private void assertRefused(final String first, final String next, final String anchor, final String overall) {
    for (final String union : new String[] { "UNION", "UNION ALL" })
      assertMismatch(first, "SELECT " + next.replace("x ", "n ") + " FROM r", union, "recursive query \"r\" column 1 has collation \""
          + anchor + "\" in non-recursive term but collation \"" + overall + "\" overall");
  }

  private void assertMismatch(final String first, final String next, final String union, final String message) {
    assertThatThrownBy(() -> rows(first, next, union)).as(first + ", " + next)
        .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("42P21"))
        .hasMessageContaining(message);
  }

  private int rows(final String first, final String next, final String union) {
    int count = 0;
    try (final ResultSet resultSet = database.command("postgresql",
        "WITH RECURSIVE r(n) AS (" + first + " " + union + " " + next + ") SELECT n FROM r")) {
      while (resultSet.hasNext()) {
        resultSet.next();
        ++count;
      }
    }
    return count;
  }
}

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
import com.arcadedb.query.postgresql.Answers;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code SIMILAR TO} (fork issue #852). Each expected value is what PostgreSQL 18 answers. */
class SimilarToTest extends TestHelper {
  @Test
  void thePatternIsMatchedAgainstTheWholeText() {
    assertAll("true", "'abc' SIMILAR TO 'abc'", "'abc' SIMILAR TO '%(b|d)%'", "'a' SIMILAR TO 'a|c'", "'a%c' SIMILAR TO 'a\\%c'",
        "'aab' SIMILAR TO 'a{2}b'", "'a.c' SIMILAR TO 'a.c'", "'a^c' SIMILAR TO 'a^c'", "'ab' SIMILAR TO '[a-c]+'",
        "'a_c' SIMILAR TO 'a[_%]c'", "'a' || E'\\n' SIMILAR TO 'a_'", "'ab' SIMILAR TO 'a%' ESCAPE ''", "'a$' SIMILAR TO 'a$'",
        "'aa' SIMILAR TO 'a?a*'");
    assertAll("false", "'abc' SIMILAR TO 'a'", "'abc' SIMILAR TO '(b|c)%'", "'abc' NOT SIMILAR TO 'a_c'", "'a|c' SIMILAR TO 'a|c'",
        "'abc' SIMILAR TO 'a#%c' ESCAPE '#'", "'abc' SIMILAR TO 'a.c'", "'x1' SIMILAR TO '[[:alpha:]][a-z]'");
  }

  @Test
  void anEscapeAndABracketTakeAwayTheMeaningOfACharacter() {
    assertAll("true", "'a\"b' SIMILAR TO 'a\"b'", "'a\\b' SIMILAR TO 'a\\\\b'", "'[' SIMILAR TO '\\['", "'a]' SIMILAR TO 'a[]]'",
        "'b' SIMILAR TO '[^a]'", "'a^' SIMILAR TO 'a[a^]'", "'x1' SIMILAR TO '[[:alpha:]][0-9]'");
    assertAll("false", "']' SIMILAR TO '[^]]'");
  }

  @Test
  void aNullIsNull() {
    assertAll("null", "NULL SIMILAR TO 'a'", "'a' SIMILAR TO NULL", "'a' SIMILAR TO 'a' ESCAPE NULL");
  }

  @Test
  void aConditionOnAColumn() {
    database.command("postgresql", "CREATE TABLE s (name text)").close();
    database.command("postgresql", "INSERT INTO s VALUES ('ann'), ('bob'), (NULL), ('al')").close();
    assertThat(Answers.rows(database, "SELECT name FROM s WHERE name SIMILAR TO 'a(n|l)+' ORDER BY name")).containsExactly("al", "ann");
    assertThat(Answers.rows(database, "SELECT name FROM s WHERE name NOT SIMILAR TO '(a|z)%'")).containsExactly("bob");
    assertThat(Answers.rows(database, "SELECT name FROM s WHERE name SIMILAR TO $1", "b_b")).containsExactly("bob");
  }

  @Test
  void theErrorsOfPostgreSQL() {
    Answers.assertRefused(database, "SELECT 'a' SIMILAR TO 'a' ESCAPE 'xx'", "22025", "invalid escape string");
    Answers.assertRefused(database, "SELECT 'a' SIMILAR TO '(a'", "2201B", "invalid regular expression");
    Answers.assertRefused(database, "SELECT 1 SIMILAR TO 'a'", "42883", "operator does not exist: integer ~ text");
  }

  private void assertAll(final String expected, final String... conditions) {
    for (final String condition : conditions)
      assertThat(Answers.rows(database, "SELECT " + condition)).as(condition).containsExactly(expected);
  }
}

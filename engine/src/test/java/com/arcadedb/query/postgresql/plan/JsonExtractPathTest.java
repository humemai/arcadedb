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

/** {@code json_extract_path} and {@code json_extract_path_text} (fork issue #852), with the answers of PostgreSQL 18. */
class JsonExtractPathTest extends TestHelper {
  private static final String VALUE = "'{\"a\": {\"b\" :  [1, 2]}, \"n\": null, \"s\": \"x\\u0041\", \"p\":1.50 , \"t\":true}'";

  @Test
  void theMemberIsTheTextThatTheValueHasThere() {
    assertExtract("json_extract_path", "'a', 'b'", "[1, 2]");
    assertExtract("json_extract_path", "'a'", "{\"b\" :  [1, 2]}");
    assertExtract("json_extract_path", "'n'", "null");
    assertExtract("json_extract_path", "'s'", "\"x\\u0041\"");
    assertExtract("json_extract_path", "'p'", "1.50");
  }

  @Test
  void theTextOfAStringIsItsCharactersAndNullIsNull() {
    assertExtract("json_extract_path_text", "'a', 'b'", "[1, 2]");
    assertExtract("json_extract_path_text", "'s'", "xA");
    assertExtract("json_extract_path_text", "'t'", "true");
    assertThat(Answers.rows(database, "SELECT json_extract_path_text(" + VALUE + ", 'n') IS NULL")).containsExactly("true");
  }

  @Test
  void anElementIsCountedFromEitherEnd() {
    assertExtract("json_extract_path_text", "'a', 'b', '0'", "1");
    assertExtract("json_extract_path_text", "'a', 'b', '-1'", "2");
  }

  @Test
  void aPathThatLeadsNowhereIsNull() {
    for (final String path : new String[] { "'zz'", "'a', 'zz'", "'a', 'b', '2'", "'a', 'b', '-3'", "'a', 'b', 'x'", "'p', 'x'", "'a', NULL" })
      assertThat(Answers.rows(database, "SELECT json_extract_path(" + VALUE + ", " + path + ") IS NULL")).as(path).containsExactly("true");
    assertThat(Answers.rows(database, "SELECT json_extract_path('[]', '0') IS NULL, json_extract_path('{}', '0') IS NULL"))
        .containsExactly("true|true");
  }

  @Test
  void ofTwoMembersWithOneNameTheLastCounts() {
    assertThat(Answers.rows(database, "SELECT json_extract_path_text('{\"a\":1,\"a\":2}', 'a')")).containsExactly("2");
    assertThat(Answers.rows(database, "SELECT json_extract_path_text('{\"q\\\"}\":[{\"k\":\"]\"}],\"b\":3}', 'q\"}', '0', 'k')")).containsExactly("]");
  }

  @Test
  void aJsonbValueAndACallWithNoPathAreNoSuchFunction() {
    Answers.assertRefused(database, "SELECT json_extract_path_text('{}'::jsonb, 'a')", "42883", "json_extract_path_text(jsonb, unknown)");
    Answers.assertRefused(database, "SELECT json_extract_path('{}'::json)", "42883", "json_extract_path(json)");
  }

  private void assertExtract(final String function, final String path, final String expected) {
    assertThat(Answers.rows(database, "SELECT " + function + "(" + VALUE + "::json, " + path + ")")).as(path).containsExactly(expected);
  }
}

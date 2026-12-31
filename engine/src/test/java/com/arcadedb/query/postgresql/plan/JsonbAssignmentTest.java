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

/** {@code SET j['k'] = v} of a {@code jsonb} column (fork issue #852), with the answers of PostgreSQL 18. */
class JsonbAssignmentTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE d (id int PRIMARY KEY, j jsonb, n int, a text[])").close();
    database.command("postgresql", "INSERT INTO d VALUES (1, '{\"a\":{\"b\":1}}', 7, '{x}'), (2, NULL, 0, NULL), (3, '[1,2]', 0, NULL),"
        + " (4, '5', 0, NULL)").close();
  }

  @Test
  void aMemberIsSetAndTheRestStays() {
    assertSet("j['k'] = '\"v\"'", 1, "{\"a\": {\"b\": 1}, \"k\": \"v\"}");
    assertSet("j['a']['c'] = '2'", 1, "{\"a\": {\"b\": 1, \"c\": 2}, \"k\": \"v\"}");
    assertSet("j['a'] = to_jsonb(n)", 1, "{\"a\": 7, \"k\": \"v\"}");
    assertSet("j['k'] = NULL", 1, "{\"a\": 7, \"k\": null}");
    assertSet("j[3] = '9'", 3, "[1, 2, null, 9]");
    assertSet("j[-1] = '8'", 3, "[1, 2, null, 8]");
  }

  @Test
  void whatThePathLacksIsMade() {
    assertSet("j['z'][2]['y'] = '1'", 1, "{\"a\": {\"b\": 1}, \"z\": [null, null, {\"y\": 1}]}");
    assertSet("j['k'] = '1'", 2, "{\"k\": 1}");
    database.command("postgresql", "UPDATE d SET j = NULL WHERE id = 2").close();
    assertSet("j[1] = '1'", 2, "[null, 1]");
  }

  @Test
  void severalMembersOfOneColumn() {
    assertSet("j['q'] = to_jsonb(5), n = 1, j['r'] = to_jsonb(n), j['q']['s'] = NULL", 0, null);
    assertSet("j['q'] = to_jsonb(5), n = 1, j['r'] = to_jsonb(n)", 1, "{\"a\": {\"b\": 1}, \"q\": 5, \"r\": 7}");
  }

  @Test
  void theOtherStatementsThatHaveASet() {
    database.command("postgresql", "INSERT INTO d AS t (id, j) VALUES (1, '\"new\"') ON CONFLICT (id) DO UPDATE SET j['k'] = excluded.j")
        .close();
    assertThat(value(1)).isEqualTo("{\"a\": {\"b\": 1}, \"k\": \"new\"}");
    database.command("postgresql", "UPDATE d AS t SET j['f'] = to_jsonb(s.j) FROM (SELECT 1 AS id, 2 AS j) AS s WHERE s.id = t.id").close();
    assertThat(value(1)).isEqualTo("{\"a\": {\"b\": 1}, \"f\": 2, \"k\": \"new\"}");
    database.command("postgresql", "MERGE INTO d USING (SELECT 1 AS k) AS s ON d.id = s.k WHEN MATCHED THEN UPDATE SET j['m'] = '3'").close();
    assertThat(value(1)).isEqualTo("{\"a\": {\"b\": 1}, \"f\": 2, \"k\": \"new\", \"m\": 3}");
    assertThat(Answers.rows(database, "UPDATE d SET j['a']['b'] = $1::jsonb WHERE id = 1 RETURNING j['a']", "\"p\"")).containsExactly("{\"b\": \"p\"}");
  }

  @Test
  void theErrorsOfPostgreSQL() {
    assertRefused("j['x'] = '9'", 3, "22P02", "path element at position 1 is not an integer: \"x\"");
    assertRefused("j[-9] = '9'", 3, "22023", "path element at position 1 is out of range: -9");
    assertRefused("j['x'] = '9'", 4, "22023", "cannot replace existing key");
    assertRefused("j['a']['b']['c'] = '9'", 1, "22023", "cannot replace existing key");
    assertRefused("j['q'] = 5", 1, "42804", "subscripted assignment to \"j\" requires type jsonb but expression is of type integer");
    assertRefused("j['q'] = 'nojson'", 1, "22P02", "invalid input syntax for type json");
    assertRefused("n['q'] = '1'", 1, "42804", "cannot subscript type integer because it does not support subscripting");
    assertRefused("j['q'] = '1', j = '{}'", 1, "42601", "multiple assignments to");
    assertRefused("j[NULL] = '1'", 1, "22004", "jsonb subscript in assignment must not be null");
    Answers.assertRefused(database, "SELECT \"set subscript\"(j) FROM d", "42883", "does not exist");
    Answers.assertRefused(database, "SELECT \"set subscript\"('{}'::jsonb, 1, 'a')", "42883", "does not exist");
    assertRefused("a[1] = 'y'", 1, "0A000", "The assignment of one element of an array is not supported");
  }

  private void assertSet(final String assignments, final int id, final String expected) {
    database.command("postgresql", "UPDATE d SET " + assignments + " WHERE id = " + id).close();
    if (expected != null)
      assertThat(value(id)).as(assignments).isEqualTo(expected);
  }

  private String value(final int id) {
    return Answers.rows(database, "SELECT j::text FROM d WHERE id = " + id).getFirst();
  }

  private void assertRefused(final String assignments, final int id, final String state, final String message) {
    Answers.assertRefused(database, "UPDATE d SET " + assignments + " WHERE id = " + id, state, message);
  }
}

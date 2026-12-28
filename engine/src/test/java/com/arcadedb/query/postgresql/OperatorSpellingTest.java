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
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The spellings of operators that psql, pg_dump and ORMs send: {@code OPERATOR(pg_catalog.op)}, {@code ~~}, the default collation. */
class OperatorSpellingTest extends TestHelper {
  private static final String LANGUAGE = "postgresql";

  private void people() {
    database.command(LANGUAGE, "CREATE TABLE person (name text, age int)");
    database.command(LANGUAGE, "INSERT INTO person VALUES ('anna', 1), ('Bob', 2), ('carl', 3)");
  }

  private List<String> names(final String condition) {
    final List<String> names = new ArrayList<>();
    try (final ResultSet rows = database.query(LANGUAGE, "SELECT name FROM person WHERE " + condition + " ORDER BY age")) {
      while (rows.hasNext()) {
        final Result row = rows.next();
        names.add(row.getProperty("name"));
      }
    }
    return names;
  }

  @Test
  void anOperatorNamedWithItsSchema() {
    people();
    assertThat(names("name OPERATOR(pg_catalog.~) '^(anna|carl)$'")).containsExactly("anna", "carl");
    assertThat(names("name OPERATOR(pg_catalog.!~) 'a'")).containsExactly("Bob");
    assertThat(names("name OPERATOR(pg_catalog.~*) 'b'")).containsExactly("Bob");
    assertThat(names("age OPERATOR(pg_catalog.=) 2")).containsExactly("Bob");
    assertThat(names("age OPERATOR(>) 1 AND age OPERATOR(pg_catalog.<>) 3")).containsExactly("Bob");
    assertThat(names("name OPERATOR(pg_catalog.||) 'x' = 'annax'")).containsExactly("anna");
    assertThat(names("age OPERATOR(pg_catalog.=) ANY (ARRAY[1, 3])")).containsExactly("anna", "carl");
    assertThat(names("age OPERATOR(pg_catalog.<>) ALL (ARRAY[1, 3])")).containsExactly("Bob");
    assertThat(names("age OPERATOR(pg_catalog.=) ANY (SELECT age FROM person WHERE age > 2)")).containsExactly("carl");
    assertThatThrownBy(() -> names("age OPERATOR(public.=) 1")).hasMessageContaining("schema other than pg_catalog");
  }

  @Test
  void anOperatorWithItsSchemaGroupsAsAPlainOne() {
    people();
    assertThat(names("name OPERATOR(pg_catalog.||) 'x' || 'y' = 'annaxy'")).containsExactly("anna");
    assertThat(names("age OPERATOR(pg_catalog.+) 1 = 3")).containsExactly("Bob");
    assertThat(names("age OPERATOR(pg_catalog.*) 2 OPERATOR(pg_catalog.>) 4")).containsExactly("carl");
    assertThat(names("(name, age) OPERATOR(pg_catalog.=) ('Bob', 2)")).containsExactly("Bob");
    assertThat(names("'abc' OPERATOR(pg_catalog.~~) 'a%' AND age = 1")).containsExactly("anna");
  }

  @Test
  void theOperatorsBehindLike() {
    people();
    assertThat(names("name ~~ 'a%'")).containsExactly("anna");
    assertThat(names("name !~~ '%a%'")).containsExactly("Bob");
    assertThat(names("name ~~* 'b%'")).containsExactly("Bob");
    assertThat(names("name !~~* '%A%'")).containsExactly("Bob");
    assertThat(names("name ~~ ANY (ARRAY['a%', 'c%'])")).containsExactly("anna", "carl");
    assertThat(names("name !~~ ALL (ARRAY['a%', 'c%'])")).containsExactly("Bob");
    assertThat(names("name OPERATOR(pg_catalog.~~*) ANY (ARRAY['b%'])")).containsExactly("Bob");
    assertThatThrownBy(() -> names("name || ANY (ARRAY['a'])")).hasMessageContaining("operator that is not a comparison");
  }

  /** The bounds of BETWEEN are {@code b_expr} of the grammar. */
  @Test
  void anOperatorWithItsSchemaInABound() {
    people();
    assertThat(names("age BETWEEN 1 OPERATOR(pg_catalog.+) 1 AND 2 OPERATOR(pg_catalog.*) 1")).containsExactly("Bob");
  }

  @Test
  void theDefaultCollation() {
    people();
    assertThat(names("name OPERATOR(pg_catalog.~) '^a' COLLATE pg_catalog.default")).containsExactly("anna");
    assertThat(names("name COLLATE \"default\" = 'Bob'")).containsExactly("Bob");
    assertThatThrownBy(() -> names("age COLLATE \"default\" = 1")).hasMessageContaining("collations are not supported");
    assertThatThrownBy(() -> names("name COLLATE \"C\" = name COLLATE \"default\"")).hasMessageContaining("collation mismatch");
    assertThatThrownBy(() -> names("name COLLATE \"en_US\" = 'Bob'")).hasMessageContaining("COLLATE with another collation");
  }
}

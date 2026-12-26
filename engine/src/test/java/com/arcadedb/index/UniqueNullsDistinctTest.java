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
package com.arcadedb.index;

import com.arcadedb.TestHelper;
import com.arcadedb.exception.DuplicatedKeyException;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Schema;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The rule of the {@code postgresql} language that two {@code NULL}s are never equal to a unique key is part of the definition of
 * its index, and an index that {@code sql} makes keeps the rule of the engine (fork issue #982).
 */
class UniqueNullsDistinctTest extends TestHelper {
  private static final String TWO_NULLS = "INSERT INTO t VALUES (1, NULL)";

  @Test
  void theRuleStaysWithTheIndex() {
    database.command("postgresql", "CREATE TABLE t (a int, b int, UNIQUE (a, b))");
    takesNulls("t", 2);

    reopenDatabase();
    takesNulls("t", 4);

    database.command("sql", "REBUILD INDEX *");
    takesNulls("t", 6);

    // a new bucket, and a subtype
    database.command("sql", "ALTER TYPE t BUCKET +t_more");
    database.command("sql", "CREATE BUCKET t_of_sub");
    takesNulls("t", 8);
    database.command("sql", "CREATE VERTEX TYPE sub EXTENDS t");
    for (int i = 0; i < 40; i++)
      database.transaction(() -> database.command("sql", "INSERT INTO sub SET a = 1"));
    assertThat(count("sub")).isEqualTo(40);

    database.command("sql", "ALTER TYPE t NAME u");
    database.transaction(() -> database.command("sql", "INSERT INTO u SET a = 1"));
    database.transaction(() -> database.command("sql", "INSERT INTO u SET a = 2, b = 2"));
    assertThatThrownBy(() -> database.transaction(() -> database.command("sql", "INSERT INTO u SET a = 2, b = 2")))
        .isInstanceOf(DuplicatedKeyException.class);
  }

  @Test
  void anIndexOfSqlKeepsTheRuleOfTheEngine() {
    database.command("sql", "CREATE DOCUMENT TYPE s");
    database.command("sql", "CREATE PROPERTY s.a INTEGER");
    database.command("sql", "CREATE PROPERTY s.b INTEGER");
    database.command("sql", "CREATE INDEX ON s (a, b) UNIQUE");
    database.transaction(() -> database.command("sql", "INSERT INTO s SET a = 1"));
    assertThatThrownBy(() -> database.transaction(() -> database.command("sql", "INSERT INTO s SET a = 1")))
        .isInstanceOf(DuplicatedKeyException.class);
  }

  /** More rows with one such key than a page of the index holds, compacted: every one of them is found and can be removed. */
  @Test
  void manyRowsOfOneKeyWithNullAreAllRead() throws Exception {
    database.command("sql", "CREATE DOCUMENT TYPE m BUCKETS 1");
    database.command("sql", "CREATE PROPERTY m.a INTEGER");
    database.command("sql", "CREATE PROPERTY m.b INTEGER");
    database.getSchema().buildTypeIndex("m", new String[] { "a", "b" }).withNullsDistinct(true)
        .withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(true).withPageSize(1024).create();
    final int rows = 4_000;
    for (int from = 0; from < rows; from += 200) {
      database.begin();
      for (int i = 0; i < 200; i++)
        database.newDocument("m").set("a", 1).save();
      database.newDocument("m").set("a", 2).set("b", from).save();
      database.commit();
    }
    final TypeIndex index = database.getSchema().getType("m").getAllIndexes(false).iterator().next();
    for (final boolean compacted : new boolean[] { false, true }) {
      if (compacted) {
        assertThat(index.scheduleCompaction()).isTrue();
        assertThat(index.compact()).isTrue();
      }
      assertThat(entries(index, new Object[] { 1, null })).as("compacted " + compacted).isEqualTo(rows);
      assertThat(entries(index, new Object[] { 2, 200 })).isEqualTo(1);
    }
    database.transaction(() -> database.command("sql", "DELETE FROM m WHERE a = 1"));
    assertThat(entries(index, new Object[] { 1, null })).isZero();
    assertThat(count("m")).isEqualTo(rows / 200);
  }

  private static int entries(final TypeIndex index, final Object[] keys) {
    int found = 0;
    for (final IndexCursor cursor = index.get(keys); cursor.hasNext(); cursor.next())
      found++;
    return found;
  }

  private void takesNulls(final String type, final int expected) {
    database.command("postgresql", TWO_NULLS);
    database.command("postgresql", TWO_NULLS);
    assertThat(count(type)).isEqualTo(expected);
  }

  private long count(final String type) {
    try (final ResultSet result = database.query("sql", "SELECT count(*) AS n FROM " + type)) {
      return result.next().<Number>getProperty("n").longValue();
    }
  }
}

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
package com.arcadedb.query.postgresql.plan.join;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.engine.PageManager;
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rows that one lookup returns count in the choice between an index nested loop and a hash join (fork issue #1095): 100
 * suppliers with 25 different numbers, and 6000 lines of which each of 20 numbers of a supplier has 300, and each of 2000 parts
 * has 3. In a table that the page cache cannot hold, the lookups count against the pages of the table (fork issue #1132).
 */
class JoinRowsPerKeyTest extends TestHelper {
  private static final int SUPPLIERS = 100;
  private static final int LINES     = 6000;

  @Override
  protected void beginTest() {
    final DocumentType supplier = database.getSchema().createDocumentType("supplier");
    supplier.createProperty("sid", Type.INTEGER);
    supplier.createProperty("no", Type.INTEGER);
    supplier.createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, "no");
    final DocumentType line = database.getSchema().createDocumentType("line");
    line.createProperty("lid", Type.INTEGER);
    line.createProperty("supp", Type.INTEGER);
    line.createProperty("part", Type.INTEGER);
    line.createProperty("mode", Type.INTEGER);
    line.createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, false, "supp");
    line.createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, false, "part");
    line.createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, false, "mode", "lid");
    line.createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, "lid");

    database.transaction(() -> {
      for (int i = 0; i < SUPPLIERS; i++)
        database.newDocument("supplier").set("sid", i % 25).set("no", i).save();
      for (int i = 0; i < LINES; i++)
        database.newDocument("line").set("lid", i).set("supp", i % 20).set("part", i % 2000).set("mode", i % 4).save();
    });
  }

  private String plan(final String sql) {
    try (final PostgreSQLResultSet resultSet = (PostgreSQLResultSet) database.query("postgresql", sql)) {
      return resultSet.getExecutionPlan().orElseThrow().prettyPrint(0, 2);
    }
  }

  private long count(final String sql) {
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      return resultSet.next().<Long>getProperty("count");
    }
  }

  private long recordsRead(final String sql) {
    final long before = (Long) database.getStats().get("readRecord");
    count(sql);
    return (Long) database.getStats().get("readRecord") - before;
  }

  @Test
  void manyRowsForEachKeyAreReadByAHashJoin() {
    final String sql = "SELECT count(*) FROM supplier s JOIN line l ON l.supp = s.sid";
    assertThat(plan(sql)).contains("HASH JOIN INNER").doesNotContain("INDEX NESTED LOOP");
    assertThat(count(sql)).isEqualTo(4 * LINES);
    // the lookups would read 24,000 lines: the scan reads each line once, and the sample a few of them
    assertThat(recordsRead(sql)).isLessThan(LINES + SUPPLIERS + 100);

    final String left = "SELECT count(*) FROM supplier s LEFT JOIN line l ON l.supp = s.sid";
    assertThat(plan(left)).contains("HASH JOIN LEFT").doesNotContain("INDEX NESTED LOOP");
    assertThat(count(left)).isEqualTo(4 * LINES + 20);
  }

  @Test
  void theFirstColumnOfAWiderIndexCountsTheRowsOfItsPrefix() {
    final String sql = "SELECT count(*) FROM supplier s JOIN line l ON l.mode = s.sid";
    assertThat(plan(sql)).contains("HASH JOIN INNER").doesNotContain("INDEX NESTED LOOP");
    assertThat(count(sql)).isEqualTo(4 * LINES);
  }

  @Test
  void fewRowsForEachKeyAreStillLookedUp() {
    final String sql = "SELECT count(*) FROM supplier s JOIN line l ON l.part = s.sid";
    assertThat(plan(sql)).contains("INDEX NESTED LOOP INNER").contains("FETCH FROM INDEX line[part]");
    assertThat(count(sql)).isEqualTo(SUPPLIERS * 3);
    // the lookups and a sample of at most 32 lines, not the table
    assertThat(recordsRead(sql)).isLessThan(SUPPLIERS * 4 + 100);
  }

  @Test
  void aFewLeftRowsAreStillLookedUp() {
    final String sql = "SELECT count(*) FROM supplier s JOIN line l ON l.supp = s.sid WHERE s.no = 7";
    assertThat(plan(sql)).contains("INDEX NESTED LOOP INNER").contains("FETCH FROM INDEX line[supp]");
    assertThat(count(sql)).isEqualTo(300);
  }

  @Test
  void withoutTemporaryFilesTheLookupStays() {
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
    try {
      final String sql = "SELECT count(*) FROM supplier s JOIN line l ON l.supp = s.sid";
      assertThat(plan(sql)).contains("INDEX NESTED LOOP");
      assertThat(count(sql)).isEqualTo(4 * LINES);
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT,
          GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT.getDefValue());
    }
  }

  @Test
  void moreRandomRowsThanPagesAreScannedWhenTheCacheCannotHoldTheTable() {
    // 100 suppliers with 3 lines each: too few rows of one key to count, but 300 records at random in the few pages of the lines
    final String sql = "SELECT count(*) FROM supplier s JOIN line l ON l.part = s.sid";
    final String oneSupplier = sql + " WHERE s.no = 7";
    final String unique = "SELECT count(*) FROM supplier s JOIN line l ON l.lid = s.no";
    final String derived = "SELECT count(*) FROM (SELECT sid FROM supplier) s JOIN line l ON l.part = s.sid";

    // the page manager reads its size when the first database opens
    GlobalConfiguration.MAX_PAGE_RAM.setValue(0L);
    try {
      reopenDatabase();
      assertThat(PageManager.INSTANCE.getStats().maxRAM).isZero();
      assertThat(plan(sql)).contains("HASH JOIN INNER").doesNotContain("INDEX NESTED LOOP");
      assertThat(count(sql)).isEqualTo(SUPPLIERS * 3);
      // 3 records are fewer than the pages, one row of a unique key is not counted, and the rows of a derived table may be few
      assertThat(plan(oneSupplier)).contains("INDEX NESTED LOOP INNER");
      assertThat(plan(unique)).contains("INDEX NESTED LOOP INNER");
      assertThat(plan(derived)).contains("INDEX NESTED LOOP INNER");
    } finally {
      GlobalConfiguration.MAX_PAGE_RAM.reset();
      reopenDatabase();
    }
  }

  /** A hash join writes no temporary files for such a key, and would have to hold all rows of one in memory. */
  @Test
  void aKeyThatMayChangeKeepsTheLookup() {
    final String sql = "SELECT count(*) FROM supplier s JOIN line l ON l.supp = s.sid "
        + "AND l.mode = s.sid + (SELECT max(0))";
    assertThat(plan(sql)).contains("INDEX NESTED LOOP");
  }

  @Test
  void aTransactionThatWroteTheTableKeepsTheLookup() {
    database.transaction(() -> {
      database.newDocument("line").set("lid", LINES).set("supp", 0).set("part", 0).set("mode", 0).save();
      final String sql = "SELECT count(*) FROM supplier s JOIN line l ON l.supp = s.sid";
      assertThat(plan(sql)).contains("INDEX NESTED LOOP");
      assertThat(count(sql)).isEqualTo(4 * (LINES + 1));
    });
  }
}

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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.database.MutableEmbeddedDocument;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An embedded document of a row in the hash table of a join is one object in all the rows that the join makes of it, and the engine reads
 * its properties from a buffer with one position: two workers of a scan must not do that at once. It is such a document when the property
 * does not declare its type.
 */
class SharedDocumentsTest extends TestHelper {
  @Test
  void theWorkersDoNotReadOneDocumentAtOnce() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    database.getSchema().createDocumentType("place");
    final DocumentType few = database.getSchema().createDocumentType("few");
    few.createProperty("id", Type.INTEGER);
    few.createProperty("doc", Type.EMBEDDED);
    few.createProperty("same", Type.EMBEDDED);
    few.createProperty("list", Type.LIST);
    database.transaction(() -> {
      for (int id = 0; id < 3; id++) {
        final MutableDocument row = database.newDocument("few").set("id", id);
        fill(row.newEmbeddedDocument("place", "doc"), id);
        fill(row.newEmbeddedDocument("place", "same"), 7);
        final MutableEmbeddedDocument item = database.newDocument("few").newEmbeddedDocument("place", "doc");
        fill(item, id);
        row.set("list", List.of(item)).save();
      }
    });
    database.transaction(() -> database.command("postgresql", "CREATE TABLE many (id integer, k integer)").close());
    database.transaction(
        () -> database.command("postgresql", "INSERT INTO many SELECT g, g % 3 FROM generate_series(0, 89999) g").close());

    final String join = " FROM many m JOIN few f ON m.k = f.id";
    same("SELECT count(g.id)" + join + " LEFT JOIN few g ON g.doc = f.doc", "90000");
    // both sides have many rows, for which several threads make the hash table of other keys, and all rows have one of three documents
    final String large = "(SELECT m.id, f.doc" + join + " LIMIT 60000)";
    same("SELECT count(*) FROM " + large + " a JOIN " + large + " b ON a.id = b.id AND a.doc = b.doc", "60000");
    same("SELECT count(g.id)" + join + " LEFT JOIN few g ON g.id = f.id AND g.doc IS NOT DISTINCT FROM f.doc", "90000");
    same("SELECT count(*) FROM (SELECT f.doc" + join + " GROUP BY f.doc HAVING count(*) = 30000) t", "3");
    same("SELECT count(*) FROM (SELECT f.list" + join + " GROUP BY f.list HAVING count(*) = 30000) t", "3");
    same("SELECT count(*) FROM (SELECT f.same" + join + " GROUP BY f.same HAVING count(*) = 90000) t", "1");
  }

  private static void fill(final MutableEmbeddedDocument document, final int id) {
    for (int i = 0; i < 40; i++)
      document.set("p" + i, "value " + i + " of " + id);
  }

  private void same(final String query, final String expected) {
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    for (int i = 0; i < 3; i++) {
      final long scans = engine.parallelScans();
      try (final ResultSet rows = database.query("postgresql", query)) {
        final Result row = rows.next();
        assertThat((Object) row.getProperty("count")).as(query).hasToString(expected);
      }
      assertThat(engine.parallelScans()).as("parallel scans of %s", query).isGreaterThan(scans);
    }
  }
}

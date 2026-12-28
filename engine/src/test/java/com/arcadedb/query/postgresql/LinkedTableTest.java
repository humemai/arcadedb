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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.DatabaseLinks;
import com.arcadedb.database.RID;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Type;
import com.arcadedb.utility.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A PostgreSQL table covers the rows stored here, even when a linked database has the same types and keys. */
class LinkedTableTest {
  private static final String ROOT = "target/databases/LinkedTableTest";

  private Database local;
  private Database remote;
  private RID      here;
  private RID      there;

  @BeforeEach
  void setUp() {
    FileUtils.deleteRecursively(new File(ROOT));
    local = new DatabaseFactory(ROOT + "/local").create();
    remote = new DatabaseFactory(ROOT + "/remote").create();
    for (final Database db : List.of(local, remote))
      db.command("sqlscript", """
          CREATE VERTEX TYPE person;
          CREATE PROPERTY person.id LONG;
          CREATE INDEX ON person (id) UNIQUE;
          CREATE EDGE TYPE knows CUSTOM source_table = 'person', source_column = 'id', target_table = 'person', target_column = 'id';
          """).close();
    DatabaseLinks.create(local, "remote");
    local.transaction(() -> here = local.newVertex("person").set("id", 1L).save().getIdentity());
    remote.transaction(() -> there = remote.newVertex("person").set("id", 1L).save().getIdentity());
  }

  @AfterEach
  void tearDown() {
    for (final Database db : new Database[] { local, remote })
      if (db != null && db.isOpen())
        db.drop();
    FileUtils.deleteRecursively(new File(ROOT));
  }

  private RID linked() {
    return DatabaseLinks.newRID(local, "remote", there);
  }

  private List<Result> rows(final String sql) {
    try (final ResultSet result = local.query("postgresql", sql)) {
      return result.stream().toList();
    }
  }

  private String plan(final String sql) {
    try (final ResultSet result = local.query("postgresql", sql)) {
      return result.getExecutionPlan().orElseThrow().prettyPrint(0, 2);
    }
  }

  private void write(final String sql) {
    local.command("postgresql", sql).close();
  }

  private static void assertForeignKeyViolation(final Runnable statement) {
    assertThatThrownBy(statement::run).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        error -> assertThat(error.getSqlState()).isEqualTo("23503"));
  }

  @Test
  void directLookupsAndWritesSeeOnlyLocalRows() {
    final String filter = " FROM person WHERE rid = '" + linked() + "'";
    assertThat(plan("SELECT id" + filter)).contains("READ RECORD BY ID");
    assertThat(rows("SELECT id" + filter)).isEmpty();
    assertThat(rows("SELECT id FROM person WHERE rid LIKE '" + linked() + "'")).isEmpty();
    write("UPDATE person SET id = 2 WHERE rid = '" + linked() + "'");
    write("DELETE" + filter);
    assertThat(rows("SELECT rid FROM person")).extracting(row -> row.<String>getProperty("rid")).containsExactly(here.toString());
    remote.transaction(() -> assertThat(there.asVertex().getLong("id")).isEqualTo(1L));
  }

  @Test
  void incomingEdgesOfTheSameTypeAreNotLocalRowsOrReferences() {
    final RID[] edge = new RID[1];
    remote.transaction(() -> edge[0] = there.asVertex().newEdge("knows", DatabaseLinks.newRID(remote, "local", here)).getIdentity());
    final RID remoteEdge = DatabaseLinks.newRID(local, "remote", edge[0]);
    assertThat(rows("SELECT rid FROM knows WHERE rid = '" + remoteEdge + "'")).isEmpty();
    assertThat(rows("SELECT rid FROM knows")).isEmpty();

    final String join = "SELECT k.rid FROM person p JOIN knows k ON k.target_id = p.id WHERE p.rid = '" + here + "'";
    assertThat(plan(join)).contains("TRAVERSE INNER");
    assertThat(rows(join)).isEmpty();
    local.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TRAVERSAL_RULE, false);
    assertThat(plan(join)).doesNotContain("TRAVERSE");
    assertThat(rows(join)).isEmpty();

    write("UPDATE person SET id = 2 WHERE rid = '" + here + "'");
    assertThat(rows("SELECT id FROM person")).extracting(row -> row.<Long>getProperty("id")).containsExactly(2L);
    write("INSERT INTO knows (source_id, target_id) VALUES (2, 2)");
    assertForeignKeyViolation(() -> write("UPDATE person SET id = 3 WHERE rid = '" + here + "'"));
  }

  @Test
  void aRemoteKeyCannotStandInForALocalOne() {
    local.transaction(() -> here.asVertex().newEdge("knows", linked()));
    assertForeignKeyViolation(() -> rows("SELECT target_id FROM knows"));
    final String join = "SELECT q.rid FROM person p JOIN knows k ON k.source_id = p.id JOIN person q ON q.id = k.target_id "
        + "WHERE p.rid = '" + here + "'";
    assertForeignKeyViolation(() -> rows(join));
    local.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TRAVERSAL_RULE, false);
    assertForeignKeyViolation(() -> rows(join));
  }

  @Test
  void typedReferencesRequireLocalRowsButUntypedLinksKeepTheirRemoteIds() {
    local.getSchema().createDocumentType("note").createProperty("author", Type.LINK, "person");
    local.getSchema().getType("note").createProperty("ref", Type.LINK);
    local.command("sql", "CREATE EDGE TYPE met CUSTOM source_table = 'person', target_table = 'person'").close();
    local.getSchema().createEdgeType("saw");
    assertForeignKeyViolation(() -> write("INSERT INTO note (author) VALUES ('" + linked() + "')"));
    assertForeignKeyViolation(() -> write("INSERT INTO met (source_id, target_id) VALUES ('" + here + "', '" + linked() + "')"));
    assertForeignKeyViolation(() -> write("INSERT INTO saw (source_id, target_id) VALUES ('" + linked() + "', '" + here + "')"));

    write("INSERT INTO note (ref) VALUES ('" + linked() + "')");
    write("INSERT INTO saw (source_id, target_id) VALUES ('" + here + "', '" + linked() + "')");
    assertThat(rows("SELECT ref FROM note")).extracting(row -> row.<String>getProperty("ref")).containsExactly(linked().toString());
    assertThat(rows("SELECT target_id FROM saw")).extracting(row -> row.<String>getProperty("target_id")).containsExactly(linked().toString());
    assertThat(rows("SELECT p.rid FROM saw s JOIN person p ON p.rid = s.target_id")).isEmpty();
  }
}

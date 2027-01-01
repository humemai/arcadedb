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
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.DatabaseLinks;
import com.arcadedb.database.RID;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.security.SecurityDatabaseUser;
import com.arcadedb.utility.FileUtils;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Fork issue #1098: the foreign keys of edge types whose edges connect one pair of vertex types. */
class PostgreSQLInferredForeignKeyTest extends TestHelper {

  private List<String> keys() {
    return keys(database);
  }

  private static List<String> keys(final Database db) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = db.query("postgresql",
        "SELECT kcu.table_name AS t, kcu.column_name AS c, ccu.table_name AS r, ccu.column_name AS k"
            + " FROM information_schema.table_constraints tc"
            + " JOIN information_schema.key_column_usage kcu ON kcu.constraint_name = tc.constraint_name"
            + " JOIN information_schema.constraint_column_usage ccu ON ccu.constraint_name = tc.constraint_name"
            + " WHERE tc.constraint_type = 'FOREIGN KEY' ORDER BY 1, 2")) {
      while (result.hasNext()) {
        final Result row = result.next();
        rows.add(row.getProperty("t") + "." + row.getProperty("c") + " -> " + row.getProperty("r") + "." + row.getProperty("k"));
      }
    }
    return rows;
  }

  private void cypher(final String statement) {
    database.transaction(() -> database.command("opencypher", statement).close());
  }

  private void sql(final String statement) {
    database.transaction(() -> database.command("sql", statement).close());
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  @Test
  void oneTypeAtEachEndGivesTwoForeignKeysAsThoseOfCreateTable() {
    cypher("CREATE (:person {name: 'Ada'})-[:likes]->(:movie {title: 'Heat'})");

    assertThat(keys()).containsExactly("likes.source_id -> person.id", "likes.target_id -> movie.id");
    try (final ResultSet result = database.query("postgresql",
        "SELECT constraint_name, delete_rule, update_rule FROM information_schema.referential_constraints ORDER BY 1")) {
      final Result row = result.next();
      assertThat(row.<String>getProperty("constraint_name")).isEqualTo("likes_source_id_fkey");
      assertThat(row.<String>getProperty("delete_rule")).isEqualTo("CASCADE");
      assertThat(row.<String>getProperty("update_rule")).isEqualTo("NO ACTION");
    }
  }

  @Test
  void aNewPairOfTypesShowsAtAnalyzeAndNoWriteIsRefused() {
    sql("CREATE VERTEX TYPE person");
    sql("CREATE VERTEX TYPE movie");
    sql("CREATE EDGE TYPE likes");
    assertThat(keys()).isEmpty();
    sql("CREATE EDGE likes FROM (INSERT INTO person) TO (INSERT INTO movie)");
    assertThat(keys()).hasSize(2);

    cypher("CREATE (:person)-[:likes]->(:book)");
    assertThat(keys()).hasSize(2);
    run("ANALYZE likes");
    assertThat(keys()).containsExactly("likes.source_id -> person.id");

    cypher("CREATE (:robot)-[:likes]->(:book)");
    run("ANALYZE");
    assertThat(keys()).isEmpty();
  }

  @Test
  void anInsertTakesEndsOfAnyTypeAsBefore() {
    cypher("CREATE (:person)-[:likes]->(:movie)");
    cypher("CREATE (:book)");
    assertThat(keys()).hasSize(2);

    run("INSERT INTO likes (source_id, target_id) SELECT b.id, m.id FROM book b CROSS JOIN movie m");
    run("ANALYZE likes");

    assertThat(keys()).containsExactly("likes.target_id -> movie.id");
  }

  @Test
  void theSubtypesOfAnEdgeTypeCountForItsTable() {
    sql("CREATE VERTEX TYPE person");
    sql("CREATE VERTEX TYPE movie");
    sql("CREATE EDGE TYPE likes");
    sql("CREATE EDGE TYPE loves EXTENDS likes");
    sql("CREATE EDGE likes FROM (INSERT INTO person) TO (INSERT INTO movie)");
    sql("CREATE EDGE loves FROM (INSERT INTO movie) TO (INSERT INTO movie)");

    assertThat(keys()).containsExactly("likes.target_id -> movie.id", "loves.source_id -> movie.id",
        "loves.target_id -> movie.id");
  }

  @Test
  void aTableOfCreateTableIsReferredToAndADeclaredEndStays() {
    run("CREATE TABLE city (name text)");
    sql("CREATE VERTEX TYPE person");
    sql("CREATE VERTEX TYPE company");
    sql("CREATE EDGE TYPE lives CUSTOM source_table = 'company'");
    cypher("CREATE (:person)-[:lives]->(:city)");

    assertThat(keys()).containsExactly("lives.source_id -> company.id", "lives.target_id -> city.rid");
  }

  @Test
  void lightweightEdgesHaveNone() {
    sql("CREATE VERTEX TYPE person");
    sql("CREATE EDGE TYPE knows LIGHTWEIGHT");
    sql("CREATE EDGE knows FROM (INSERT INTO person) TO (INSERT INTO person)");

    assertThat(keys()).isEmpty();
  }

  @Test
  void anEdgeIntoALinkedDatabaseLeavesThatEndWithout() {
    final String path = "target/databases/PostgreSQLInferredForeignKeyTest_linked";
    FileUtils.deleteRecursively(new File(path));
    final Database remote = new DatabaseFactory(path).create();
    try {
      remote.command("sql", "CREATE VERTEX TYPE person").close();
      final RID[] there = new RID[1];
      remote.transaction(() -> there[0] = remote.newVertex("person").save().getIdentity());
      sql("CREATE VERTEX TYPE person");
      sql("CREATE EDGE TYPE knows");
      DatabaseLinks.create(database, "PostgreSQLInferredForeignKeyTest_linked");
      database.transaction(() -> database.newVertex("person").save()
          .newEdge("knows", DatabaseLinks.newRID(database, "PostgreSQLInferredForeignKeyTest_linked", there[0])));

      assertThat(keys()).containsExactly("knows.source_id -> person.id");
    } finally {
      // the check of the database after the test cannot follow an edge into a database that is gone
      sql("DELETE FROM knows");
      remote.drop();
    }
  }

  @Test
  void aUserIsShownNoKeyToATableAndIsNotStoppedByASubtypeThatItCannotRead() {
    sql("CREATE VERTEX TYPE person");
    sql("CREATE VERTEX TYPE movie");
    sql("CREATE EDGE TYPE likes");
    sql("CREATE EDGE TYPE loves EXTENDS likes");
    sql("CREATE EDGE likes FROM (INSERT INTO person) TO (INSERT INTO movie)");
    sql("CREATE EDGE loves FROM (INSERT INTO person) TO (INSERT INTO movie)");

    asUser(Set.of("movie", "loves"), () -> assertThat(keys()).containsExactly("likes.source_id -> person.id"));
    assertThat(keys()).hasSize(4);
  }

  @Test
  void anInferredKeyIsListedAsNotEnforcedAndADeclaredOneAsEnforced() {
    sql("CREATE VERTEX TYPE person");
    sql("CREATE VERTEX TYPE company");
    sql("CREATE EDGE TYPE lives CUSTOM source_table = 'company'");
    cypher("CREATE (:person)-[:lives]->(:person)");

    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql",
        "SELECT constraint_name, enforced FROM information_schema.table_constraints"
            + " WHERE constraint_type = 'FOREIGN KEY' ORDER BY 1")) {
      while (result.hasNext()) {
        final Result row = result.next();
        rows.add(row.getProperty("constraint_name") + " " + row.getProperty("enforced"));
      }
    }
    assertThat(rows).containsExactly("lives_source_id_fkey YES", "lives_target_id_fkey NO");
  }

  @Test
  void aKeyThatOnlyTheEdgesOfASubtypeSupportIsNotShownToAUserWhoCannotReadIt() {
    sql("CREATE VERTEX TYPE person");
    sql("CREATE VERTEX TYPE movie");
    sql("CREATE EDGE TYPE likes");
    sql("CREATE EDGE TYPE loves EXTENDS likes");
    sql("CREATE EDGE TYPE adores EXTENDS likes");
    sql("CREATE EDGE loves FROM (INSERT INTO person) TO (INSERT INTO movie)");

    asUser(Set.of("loves"), () -> assertThat(keys()).isEmpty());
    asUser(Set.of("adores"), () -> assertThat(keys()).containsExactly("likes.source_id -> person.id",
        "likes.target_id -> movie.id", "loves.source_id -> person.id", "loves.target_id -> movie.id"));
  }

  @Test
  void anInferredKeyDoesNotChangeWhatAnUnqualifiedRidReads() {
    run("CREATE TABLE person (name text)");
    sql("CREATE VERTEX TYPE thing");
    sql("CREATE VERTEX TYPE movie");
    sql("CREATE EDGE TYPE likes");
    run("INSERT INTO person (name) VALUES ('Ada')");
    sql("INSERT INTO thing");
    final String statement = "SELECT (SELECT rid FROM person) AS r, rid AS own FROM thing";
    final List<String> before = ridsOf(statement);

    sql("CREATE EDGE likes FROM (SELECT FROM person) TO (INSERT INTO movie)");

    assertThat(keys()).contains("likes.source_id -> person.rid");
    assertThat(ridsOf(statement)).isEqualTo(before);
    assertThat(before.get(0)).isEqualTo(before.get(1));
  }

  private List<String> ridsOf(final String statement) {
    try (final ResultSet result = database.query("postgresql", statement)) {
      final Result row = result.next();
      return List.of(String.valueOf(row.<Object>getProperty("r")), String.valueOf(row.<Object>getProperty("own")));
    }
  }

  @Test
  void theSavedEndsNameNoTypeAndFollowARename() {
    sql("CREATE VERTEX TYPE person");
    sql("CREATE VERTEX TYPE movie");
    sql("CREATE EDGE TYPE likes");
    sql("CREATE EDGE likes FROM (INSERT INTO person) TO (INSERT INTO movie)");
    assertThat(keys()).hasSize(2);

    try (final ResultSet result = database.query("sql", "SELECT custom FROM schema:types WHERE name = 'likes'")) {
      assertThat(result.next().toJSON().toString()).contains("from").doesNotContain("person", "movie");
    }

    sql("ALTER TYPE movie NAME film");
    sql("CREATE VERTEX TYPE movie");
    assertThat(keys()).containsExactly("likes.source_id -> person.id", "likes.target_id -> film.id");
  }

  @Test
  void anInferredKeyTakesNoNameThatAnotherConstraintOfTheTableHas() {
    sql("CREATE VERTEX TYPE person");
    sql("CREATE EDGE TYPE likes");
    sql("CREATE PROPERTY likes.stars INTEGER");
    sql("CREATE PROPERTY likes.since INTEGER");
    // named NOT NULL constraints, as the language keeps their names: no statement of it names one on a type that sql made
    sql("ALTER PROPERTY likes.stars NOTNULL true");
    sql("ALTER PROPERTY likes.since NOTNULL true");
    database.getSchema().getType("likes").setCustomValue("postgresql_not_null_columns",
        "{\"likes_source_id_fkey\":\"stars\",\"likes_target_id_fkey\":\"since\"}");
    sql("CREATE EDGE likes FROM (INSERT INTO person) TO (INSERT INTO person) SET stars = 1, since = 2027");

    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql",
        "SELECT constraint_name, constraint_type FROM information_schema.table_constraints"
            + " WHERE table_name = 'likes' ORDER BY 1")) {
      while (result.hasNext()) {
        final Result row = result.next();
        rows.add(row.getProperty("constraint_name") + " " + row.getProperty("constraint_type"));
      }
    }
    assertThat(rows).contains("likes_source_id_fkey CHECK", "likes_source_id_fkey1 FOREIGN KEY", "likes_target_id_fkey CHECK",
        "likes_target_id_fkey1 FOREIGN KEY").doesNotContain("likes_source_id_fkey FOREIGN KEY", "likes_target_id_fkey FOREIGN KEY");
  }

  private void asUser(final Set<String> unreadable, final Runnable work) {
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(((DatabaseInternal) database)
        .getDatabasePath());
    context.setCurrentUser(new SecurityDatabaseUser() {
      @Override
      public String getName() {
        return "reader";
      }

      @Override
      public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
        return false;
      }

      @Override
      public boolean requestAccessOnFile(final int fileId, final ACCESS access) {
        final DocumentType type = database.getSchema().getInvolvedTypeByBucketId(fileId);
        return type == null || requestAccessOnType(type.getName(), access);
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return access != ACCESS.READ_RECORD || !unreadable.contains(typeName);
      }

      @Override
      public long getResultSetLimit() {
        return -1L;
      }

      @Override
      public long getReadTimeout() {
        return -1L;
      }
    });
    try {
      work.run();
    } finally {
      context.setCurrentUser(null);
    }
  }
}

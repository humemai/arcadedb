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
import com.arcadedb.database.MutableDocument;
import com.arcadedb.exception.DuplicatedKeyException;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.LocalDocumentType;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A unique index with a condition holds the records for which the condition is true, and only those (fork issue #978). */
class UniquePartialIndexTest extends TestHelper {
  private static final String INDEX = "account_live_email";

  @Override
  protected void beginTest() {
    final DocumentType type = database.getSchema().buildDocumentType().withName("account").withTotalBuckets(3).create();
    type.createProperty("id", Type.INTEGER);
    type.createProperty("email", Type.STRING);
    type.createProperty("deleted", Type.BOOLEAN);
  }

  @Test
  void aKeyIsUniqueAmongTheRowsOfTheCondition() {
    create();
    insert(1, "a", false);
    assertThatThrownBy(() -> insert(2, "a", false)).isInstanceOf(DuplicatedKeyException.class);
    // false and unknown leave a row out
    insert(3, "a", true);
    insert(4, "a", null);
    insert(5, "a", true);
    assertThat(holders("a")).containsExactly(1);

    // out of the index and the key is free, back in and it is taken
    write("UPDATE account SET deleted = true WHERE id = 1");
    assertThat(holders("a")).isEmpty();
    write("UPDATE account SET deleted = false WHERE id = 3");
    assertThat(holders("a")).containsExactly(3);
    assertThatThrownBy(() -> write("UPDATE account SET deleted = false WHERE id = 1")).isInstanceOf(DuplicatedKeyException.class);
    assertThat(holders("a")).containsExactly(3);

    // a key that changes outside the condition changes nothing in the index
    write("UPDATE account SET email = 'z' WHERE id = 1");
    assertThat(holders("z")).isEmpty();
    write("DELETE FROM account WHERE id = 1");
    write("DELETE FROM account WHERE id = 3");
    assertThat(holders("a")).isEmpty();
    insert(6, "a", false);
    assertThat(holders("a")).containsExactly(6);
    assertNoDamage();
  }

  @Test
  void theWritesOfOneTransactionAreTakenInTurn() {
    create();
    insert(1, "a", false);
    database.transaction(() -> {
      final MutableDocument row = database.iterateType("account", false).next().asDocument().modify();
      row.set("deleted", true).save();
      row.set("email", "b").save();
      row.set("deleted", false).save();
      row.set("email", "c").save();
      row.set("deleted", true).save();
      row.set("deleted", false).save();
      database.newDocument("account").set("id", 2).set("email", "a").set("deleted", false).save();
    });
    assertThat(holders("a")).containsExactly(2);
    assertThat(holders("b")).isEmpty();
    assertThat(holders("c")).containsExactly(1);

    database.begin();
    write("UPDATE account SET deleted = true WHERE id = 1");
    write("DELETE FROM account WHERE id = 2");
    database.rollback();
    assertThat(holders("a")).containsExactly(2);
    assertThat(holders("c")).containsExactly(1);

    // changed out of the condition and deleted by the same transaction
    database.transaction(() -> {
      write("UPDATE account SET deleted = true WHERE id = 1");
      write("DELETE FROM account WHERE id = 1");
    });
    assertThat(holders("c")).isEmpty();
    assertNoDamage();
  }

  @Test
  void theIndexIsNoIndexOfTheTypeForAReader() {
    create();
    final DocumentType type = database.getSchema().getType("account");
    assertThat(type.getAllIndexes(true)).isEmpty();
    assertThat(type.getIndexByProperties("email")).isNull();
    assertThat(type.getMaintainedIndexes(true)).extracting(TypeIndex::getName).containsExactly(INDEX);
    insert(1, "a", false);
    insert(2, "a", true);
    assertThat(count("SELECT FROM account WHERE email = 'a'")).isEqualTo(2);

    // an index of every record sits beside it, and so does a second condition
    database.getSchema().buildTypeIndex("account", new String[] { "email" }).withType(Schema.INDEX_TYPE.LSM_TREE).create();
    database.getSchema().buildTypeIndex("account", new String[] { "email" })
        .withCondition("deleted").withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(true).withIndexName("account_dead_email").create();
    assertThat(count("SELECT FROM account WHERE email = 'a'")).isEqualTo(2);
    assertThat(holders("a")).containsExactly(1);
    assertThatThrownBy(() -> insert(3, "a", true)).isInstanceOf(DuplicatedKeyException.class);

    database.getSchema().dropIndex(INDEX);
    insert(3, "a", false);
    assertThat(type.getMaintainedIndexes(true)).extracting(TypeIndex::getName)
        .containsExactlyInAnyOrder("account[email]", "account_dead_email");
    assertNoDamage();
  }

  @Test
  void theIndexIsBuiltOverTheRowsOfTheCondition() {
    insert(1, "a", false);
    insert(2, "a", true);
    insert(3, "a", false);
    assertThatThrownBy(this::create).hasStackTraceContaining("Duplicated key");
    assertThat(database.getSchema().existsIndex(INDEX)).isFalse();
    write("DELETE FROM account WHERE id = 3");
    create();
    assertThat(holders("a")).containsExactly(1);
    assertNoDamage();
  }

  @Test
  void theConditionSurvivesWhatRecreatesTheIndex() {
    create();
    insert(1, "a", false);
    insert(2, "a", true);
    reopenDatabase();
    check();
    for (final String statement : new String[] { "REBUILD INDEX `" + INDEX + "`", "REBUILD INDEX *", "TRUNCATE TYPE account UNSAFE" }) {
      database.command("sql", statement).close();
      if (statement.startsWith("TRUNCATE")) {
        insert(1, "a", false);
        insert(2, "a", true);
      }
      check();
    }
    database.command("sql", "ALTER TYPE account NAME member").close();
    assertThatThrownBy(() -> database.transaction(
        () -> database.newDocument("member").set("id", 9).set("email", "a").set("deleted", false).save())).isInstanceOf(
        DuplicatedKeyException.class);
    database.command("sql", "ALTER TYPE member NAME account").close();
    database.getSchema().createBucket("account_more");
    database.getSchema().getType("account").addBucket(database.getSchema().getBucketByName("account_more"));
    for (int i = 10; i < 30; i++)
      insert(i, "k" + i, false);
    for (int i = 10; i < 30; i++) {
      final int id = i;
      assertThatThrownBy(() -> insert(100 + id, "k" + id, false)).isInstanceOf(DuplicatedKeyException.class);
    }
    check();
    database.command("sql", "DROP TYPE account UNSAFE").close();
    assertThat(database.getSchema().existsIndex(INDEX)).isFalse();
  }

  @Test
  void aCopyOfTheTypeHasItsOwnOne() {
    create();
    insert(1, "a", false);
    insert(2, "a", true);
    database.getSchema().copyType("account", "copied", LocalDocumentType.class, 1, 65_536, 1_000);
    assertThat(database.getSchema().getType("copied").getMaintainedIndexes(false)).extracting(index -> index.getCondition())
        .containsExactly("deleted = false");
    assertThatThrownBy(
        () -> database.transaction(() -> database.newDocument("copied").set("id", 3).set("email", "a").set("deleted", false).save()))
        .isInstanceOf(DuplicatedKeyException.class);
    assertNoDamage();
  }

  @Test
  void aForcedDropOfTheKeyPropertyTakesTheIndex() {
    create();
    assertThatThrownBy(() -> database.command("sql", "DROP PROPERTY account.email").close()).hasStackTraceContaining(INDEX);
    database.command("sql", "DROP PROPERTY account.email FORCE").close();
    assertThat(database.getSchema().existsIndex(INDEX)).isFalse();
    insert(1, "a", false);
    insert(2, "a", false);
  }

  @Test
  void aPropertyThatTheConditionReadsStaysUnlessForced() {
    create();
    assertThatThrownBy(() -> database.command("sql", "DROP PROPERTY account.deleted").close()).hasStackTraceContaining(INDEX);
    assertThatThrownBy(() -> database.command("sql", "ALTER PROPERTY account.deleted NAME removed").close())
        .hasStackTraceContaining(INDEX);
    database.command("sql", "DROP PROPERTY account.deleted FORCE").close();
    assertThat(database.getSchema().existsIndex(INDEX)).isFalse();
    insert(1, "a", false);
    insert(2, "a", false);
  }

  @Test
  void anInsertThatSkipsDuplicatesSkipsThoseOfTheCondition() {
    create();
    insert(1, "a", false);
    write("INSERT INTO account SET id = 2, email = 'a', deleted = false ON DUPLICATE KEY SKIP");
    write("INSERT INTO account SET id = 3, email = 'a', deleted = true ON DUPLICATE KEY SKIP");
    assertThat(count("SELECT FROM account")).isEqualTo(2);
    assertNoDamage();
  }

  @Test
  void aSupertypeThatDeclaresWhatTheConditionReadsStays() {
    database.command("sql", "CREATE DOCUMENT TYPE marked").close();
    database.command("sql", "CREATE PROPERTY marked.gone BOOLEAN").close();
    database.command("sql", "CREATE DOCUMENT TYPE note EXTENDS marked").close();
    database.command("sql", "CREATE PROPERTY note.code STRING").close();
    database.transaction(() -> database.getSchema().buildTypeIndex("note", new String[] { "code" }).withCondition("gone IS NULL")
        .withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(true).withIndexName("note_live").create());
    assertThatThrownBy(() -> database.command("sql", "ALTER TYPE note SUPERTYPE -marked")).hasMessageContaining("note_live");
    assertThatThrownBy(() -> database.command("sql", "DROP TYPE marked UNSAFE")).hasMessageContaining("note_live");
    database.transaction(() -> database.newDocument("note").set("code", "a").save());
  }

  @Test
  void anInsertThatSkipsDuplicatesAsksTheConditionOfTheDefaults() {
    database.command("sql", "CREATE DOCUMENT TYPE job").close();
    database.command("sql", "CREATE PROPERTY job.code STRING").close();
    database.command("sql", "CREATE PROPERTY job.open BOOLEAN (default true)").close();
    database.transaction(() -> database.getSchema().buildTypeIndex("job", new String[] { "code" }).withCondition("open")
        .withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(true).withIndexName("job_open").create());
    write("INSERT INTO job SET code = 'a'");
    write("INSERT INTO job SET code = 'a' ON DUPLICATE KEY SKIP");
    assertThat(count("SELECT FROM job")).isEqualTo(1);
  }

  @Test
  void anInsertThatSkipsDuplicatesAsksTheConditionOfAGeneratedColumn() {
    database.command("postgresql",
        "CREATE TABLE job (code text, done boolean DEFAULT false, open boolean GENERATED ALWAYS AS (NOT done) STORED)").close();
    database.transaction(() -> database.getSchema().buildTypeIndex("job", new String[] { "code" }).withCondition("open")
        .withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(true).withIndexName("job_open").create());
    write("INSERT INTO job SET code = 'a'");
    write("INSERT INTO job SET code = 'a' ON DUPLICATE KEY SKIP");
    assertThat(count("SELECT FROM job")).isEqualTo(1);
  }

  @Test
  void theSubtypesAreHeldToIt() {
    database.command("sql", "CREATE DOCUMENT TYPE early EXTENDS account").close();
    insert(1, "a", false);
    database.transaction(() -> database.newDocument("early").set("id", 2).set("email", "e").set("deleted", false).save());
    create();
    database.command("sql", "CREATE DOCUMENT TYPE late EXTENDS account").close();
    for (final String type : new String[] { "early", "late" }) {
      assertThatThrownBy(() -> database.transaction(
          () -> database.newDocument(type).set("id", 3).set("email", "a").set("deleted", false).save())).isInstanceOf(
          DuplicatedKeyException.class);
      database.transaction(() -> database.newDocument(type).set("id", 4).set("email", "a").set("deleted", true).save());
    }
    reopenDatabase();
    assertThat(holders("a")).containsExactly(1);
    assertThat(holders("e")).containsExactly(2);
    assertNoDamage();
    database.command("sql", "DROP TYPE late UNSAFE").close();
    database.command("sql", "ALTER TYPE early SUPERTYPE -account").close();
    database.transaction(() -> database.newDocument("early").set("id", 5).set("email", "a").set("deleted", false).save());
    assertThat(holders("a")).containsExactly(1);
    assertNoDamage();
  }

  @Test
  void aRefusedSaveLeavesTheRecordAsTheIndexHoldsIt() {
    create();
    insert(1, "a", false);
    insert(2, "a", true);
    database.transaction(() -> {
      final MutableDocument row = database.query("sql", "SELECT FROM account WHERE id = 2").next().getRecord().get().asDocument().modify();
      row.set("email", "b").save();
      // a save is refused at once for a key that the same transaction has taken
      database.newDocument("account").set("id", 3).set("email", "c").set("deleted", false).save();
      assertThatThrownBy(() -> row.set("email", "c").set("deleted", false).save()).isInstanceOf(DuplicatedKeyException.class);
    });
    assertThat(holders("a")).containsExactly(1);
    assertThat(holders("b")).isEmpty();
    assertThat(holders("c")).containsExactly(3);
    assertThat(count("SELECT FROM account WHERE id = 2 AND deleted = true AND email = 'b'")).isEqualTo(1);
    assertNoDamage();
  }

  @Test
  void onlyAUniqueIndexOfKeysWithItsOwnNameHasACondition() {
    assertThatThrownBy(() -> database.getSchema().buildTypeIndex("account", new String[] { "email" })
        .withCondition("deleted").withType(Schema.INDEX_TYPE.LSM_TREE).withIndexName("x").create())
        .hasMessageContaining("only a unique LSM_TREE index");
    assertThatThrownBy(() -> database.getSchema().buildTypeIndex("account", new String[] { "email" })
        .withCondition("deleted").withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(true).create())
        .hasMessageContaining("a name of its own");
    assertThatThrownBy(() -> database.getSchema().buildTypeIndex("account", new String[] { "email" })
        .withCondition("missing").withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(true).withIndexName("x").create())
        .hasStackTraceContaining("missing");
    assertThat(database.getSchema().existsIndex("x")).isFalse();
  }

  private void create() {
    database.getSchema().buildTypeIndex("account", new String[] { "email" })
        .withCondition("deleted = false").withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(true).withIndexName(INDEX).create();
  }

  private void insert(final int id, final String email, final Boolean deleted) {
    database.transaction(() -> database.newDocument("account").set("id", id).set("email", email).set("deleted", deleted).save());
  }

  private void write(final String statement) {
    database.transaction(() -> database.command("sql", statement).close());
  }

  private long count(final String query) {
    try (final ResultSet result = database.query("sql", query)) {
      return result.stream().count();
    }
  }

  /** The ids of the records that the index holds under {@code email}. */
  private List<Integer> holders(final String email) {
    final List<Integer> ids = new ArrayList<>();
    final IndexCursor cursor = database.getSchema().getIndexByName(INDEX).get(new Object[] { email });
    while (cursor.hasNext())
      ids.add(cursor.next().asDocument().getInteger("id"));
    return ids;
  }

  private void check() {
    assertThat(database.getSchema().getType("account").getAllIndexes(true)).isEmpty();
    assertThat(holders("a")).containsExactly(1);
    assertThatThrownBy(() -> insert(3, "a", false)).isInstanceOf(DuplicatedKeyException.class);
    assertNoDamage();
  }

  private void assertNoDamage() {
    try (final ResultSet result = database.command("sql", "CHECK DATABASE")) {
      assertThat(result.next().<Long>getProperty("totalErrors")).isZero();
    }
  }
}

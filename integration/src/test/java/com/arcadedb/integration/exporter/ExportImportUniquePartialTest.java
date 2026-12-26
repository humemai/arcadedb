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
package com.arcadedb.integration.exporter;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.exception.DuplicatedKeyException;
import com.arcadedb.utility.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A partial unique index (fork issue #978) keeps its condition and its name through an export and an import. */
class ExportImportUniquePartialTest {
  private static final String SOURCE = "target/databases/uniquePartial";
  private static final String TARGET = "target/databases/uniquePartialImported";
  private static final String FILE   = "unique-partial.jsonl.tgz";

  @BeforeEach
  @AfterEach
  void clean() {
    FileUtils.deleteRecursively(new File(SOURCE));
    FileUtils.deleteRecursively(new File(TARGET));
    new File("./exports/" + FILE).delete();
  }

  @Test
  void aConditionThatNeedsTheTypeOfItsColumnIsImported() {
    try (final Database database = new DatabaseFactory(SOURCE).create()) {
      database.command("postgresql", "CREATE TABLE t (a int, tenant uuid)");
      database.command("postgresql",
          "CREATE UNIQUE INDEX t_tenant ON t (a) WHERE tenant <> '00000000-0000-0000-0000-000000000000'::uuid");
      database.command("postgresql", "INSERT INTO t VALUES (1, '00000000-0000-0000-0000-000000000001')");
      database.command("sql", "export database file://" + FILE + " with `overwrite` = true");
    }
    try (final Database database = new DatabaseFactory(TARGET).create()) {
      database.command("sql", "import database file://" + new File("./exports/" + FILE).getAbsolutePath());
      assertThat(database.countType("t", true)).isEqualTo(1);
      assertThatThrownBy(() -> database.command("postgresql", "INSERT INTO t VALUES (1, '00000000-0000-0000-0000-000000000002')"))
          .rootCause().isInstanceOf(DuplicatedKeyException.class);
    }
  }

  @Test
  void theConditionOfTheIndexIsImported() {
    try (final Database database = new DatabaseFactory(SOURCE).create()) {
      database.command("postgresql", "CREATE TABLE t (a int, gone int)");
      database.command("postgresql", "CREATE UNIQUE INDEX t_live ON t (a) WHERE gone IS NULL");
      database.command("postgresql", "INSERT INTO t VALUES (1, NULL), (1, 1), (1, 2)");
      database.command("sql", "export database file://" + FILE + " with `overwrite` = true");
    }
    try (final Database database = new DatabaseFactory(TARGET).create()) {
      database.command("sql", "import database file://" + new File("./exports/" + FILE).getAbsolutePath());
      database.command("postgresql", "INSERT INTO t VALUES (1, 3)");
      assertThat(database.countType("t", true)).isEqualTo(4);
      assertThatThrownBy(() -> database.command("postgresql", "INSERT INTO t VALUES (1, NULL)"))
          .rootCause().isInstanceOf(DuplicatedKeyException.class);
      database.command("postgresql", "DROP INDEX t_live");
      database.command("postgresql", "INSERT INTO t VALUES (1, NULL)");
      assertThat(database.countType("t", true)).isEqualTo(5);
    }
  }
}

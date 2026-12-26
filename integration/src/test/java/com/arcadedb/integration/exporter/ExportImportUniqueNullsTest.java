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

/** A unique key that takes several rows with a {@code NULL} (fork issue #982) still does after an export and an import. */
class ExportImportUniqueNullsTest {
  private static final String SOURCE = "target/databases/uniqueNulls";
  private static final String TARGET = "target/databases/uniqueNullsImported";
  private static final String FILE   = "unique-nulls.jsonl.tgz";

  @BeforeEach
  @AfterEach
  void clean() {
    FileUtils.deleteRecursively(new File(SOURCE));
    FileUtils.deleteRecursively(new File(TARGET));
    new File("./exports/" + FILE).delete();
  }

  @Test
  void theRuleOfTheKeyIsImported() {
    try (final Database database = new DatabaseFactory(SOURCE).create()) {
      database.command("postgresql", "CREATE TABLE t (a int, b int, UNIQUE (a, b))");
      database.command("postgresql", "INSERT INTO t VALUES (1, NULL), (1, NULL), (1, 2)");
      database.command("sql", "export database file://" + FILE + " with `overwrite` = true");
    }
    try (final Database database = new DatabaseFactory(TARGET).create()) {
      database.command("sql", "import database file://" + new File("./exports/" + FILE).getAbsolutePath());
      database.command("postgresql", "INSERT INTO t VALUES (1, NULL)");
      assertThat(database.countType("t", true)).isEqualTo(4);
      assertThatThrownBy(() -> database.command("postgresql", "INSERT INTO t VALUES (1, 2)"))
          .rootCause().isInstanceOf(DuplicatedKeyException.class);
    }
  }
}

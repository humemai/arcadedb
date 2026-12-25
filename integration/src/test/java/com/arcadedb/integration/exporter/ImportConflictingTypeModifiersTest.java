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
import com.arcadedb.schema.LocalSchema;
import com.arcadedb.utility.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;

/** A database that holds two type modifiers for one property in a hierarchy, made before fork issue #642, still imports. */
class ImportConflictingTypeModifiersTest {
  private static final String SOURCE = "target/databases/conflictingModifiers";
  private static final String TARGET = "target/databases/conflictingModifiersImported";
  private static final String FILE   = "conflicting-modifiers.jsonl.tgz";

  @BeforeEach
  @AfterEach
  void clean() {
    FileUtils.deleteRecursively(new File(SOURCE));
    FileUtils.deleteRecursively(new File(TARGET));
    new File("./exports/" + FILE).delete();
  }

  @Test
  void exportOfAConflictingHierarchyImports() throws IOException {
    try (final Database database = new DatabaseFactory(SOURCE).create()) {
      for (final String type : new String[] { "A", "B" }) {
        database.command("sql", "CREATE DOCUMENT TYPE " + type);
        database.command("sql", "CREATE PROPERTY " + type + ".price DECIMAL");
        database.command("sql", "ALTER PROPERTY " + type + ".price CUSTOM arcadedb_typeModifier = '3,2'");
      }
      database.command("sql", "CREATE DOCUMENT TYPE C EXTENDS A, B");
    }
    // as a database written before the check holds it
    final File schema = new File(SOURCE, LocalSchema.SCHEMA_FILE_NAME);
    final String json = Files.readString(schema.toPath(), StandardCharsets.UTF_8);
    final int at = json.lastIndexOf("\"3,2\"");
    Files.writeString(schema.toPath(), json.substring(0, at) + "\"3,0\"" + json.substring(at + 5), StandardCharsets.UTF_8);

    try (final Database database = new DatabaseFactory(SOURCE).open()) {
      database.command("sql", "export database file://" + FILE + " with `overwrite` = true");
    }
    try (final Database database = new DatabaseFactory(TARGET).create()) {
      database.command("sql", "import database file://" + new File("./exports/" + FILE).getAbsolutePath());
      assertThat(database.getSchema().getType("C").getSuperTypes()).hasSize(2);
    }
  }
}

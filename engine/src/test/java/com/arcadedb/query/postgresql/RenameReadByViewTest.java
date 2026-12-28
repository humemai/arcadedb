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
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A view holds its query as text, so a table that it reads keeps its name (fork issue #961). */
class RenameReadByViewTest extends TestHelper {
  @Test
  void aTableThatAViewReadsIsNotRenamed() {
    database.command("postgresql", "CREATE TABLE t (id integer)");
    database.command("postgresql", "CREATE VIEW v AS SELECT id FROM t");

    assertThatThrownBy(() -> database.command("postgresql", "ALTER TABLE t RENAME TO t2"))
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("0A000"));
    database.query("postgresql", "SELECT * FROM v").close();

    database.command("postgresql", "DROP VIEW v");
    database.command("postgresql", "ALTER TABLE t RENAME TO t2");
  }
}

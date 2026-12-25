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
package com.arcadedb.database.async;

import com.arcadedb.TestHelper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A task of the asynchronous executor begins with nothing of PostgreSQL's session state, whatever the thread ran before (fork
 * issue #752).
 */
class AsyncTaskSessionStateTest extends TestHelper {

  @Test
  void aBlockDoesNotFindTheValuesOfTheOneBeforeIt() {
    database.command("postgresql", "CREATE SEQUENCE s").close();
    // one thread of the executor runs both blocks
    database.async().setParallelLevel(1);
    final AtomicReference<Throwable> failure = new AtomicReference<>();

    database.async().transaction(() -> database.command("postgresql", "SELECT nextval('s')").close(), 0, null, failure::set);
    assertThat(database.async().waitCompletion(30_000)).isTrue();
    assertThat(failure.get()).isNull();

    database.async().transaction(() -> database.command("postgresql", "SELECT currval('s')").close(), 0, null, failure::set);
    assertThat(database.async().waitCompletion(30_000)).isTrue();
    assertThat(failure.get()).hasStackTraceContaining("not yet defined in this session");
  }

  /** As a task that is neither a command nor a block: here the callback of a record that is created. */
  @Test
  void aCallbackDoesNotFindTheValuesOfTheOneBeforeIt() {
    database.command("sql", "CREATE DOCUMENT TYPE Doc BUCKETS 1").close();
    database.command("postgresql", "CREATE SEQUENCE s").close();
    database.async().setParallelLevel(1);
    final List<String> found = new CopyOnWriteArrayList<>();

    database.async().createRecord(database.newDocument("Doc"), created -> found.add(run("SELECT nextval('s')")));
    database.async().createRecord(database.newDocument("Doc"), created -> found.add(run("SELECT currval('s')")));
    assertThat(database.async().waitCompletion(30_000)).isTrue();

    assertThat(found).hasSize(2);
    assertThat(found.get(0)).isEqualTo("done");
    assertThat(found.get(1)).contains("not yet defined in this session");
  }

  private String run(final String sql) {
    try {
      database.command("postgresql", sql).close();
      return "done";
    } catch (final RuntimeException e) {
      return e.toString();
    }
  }
}

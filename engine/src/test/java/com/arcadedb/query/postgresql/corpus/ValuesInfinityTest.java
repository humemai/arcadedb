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
package com.arcadedb.query.postgresql.corpus;

import com.arcadedb.query.postgresql.eval.PgInfinity;
import com.arcadedb.query.postgresql.eval.PgType;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An infinity of {@code date}, {@code timestamp} and {@code timestamptz} is the extreme value in the engine API (fork issue #481), and
 * the text PostgreSQL writes for it in the answers that the corpus and the regression run compare (fork issue #670).
 */
class ValuesInfinityTest {
  @Test
  void anInfinityIsTheWordPostgreSqlWrites() {
    for (final PgType type : List.of(PgType.DATE, PgType.TIMESTAMP, PgType.TIMESTAMPTZ)) {
      assertThat(Values.normalize(PgInfinity.of(type, 1))).as("infinity of %s", type).isEqualTo("infinity");
      assertThat(Values.normalize(PgInfinity.of(type, -1))).as("-infinity of %s", type).isEqualTo("-infinity");
    }
  }

  @Test
  void aValueInAnArrayAndAFiniteValueKeepTheirForm() {
    assertThat(Values.normalize(List.of(PgInfinity.DATE_POSITIVE, LocalDate.of(2020, 1, 1)))).isEqualTo(List.of("infinity", "2020-01-01"));
    assertThat(Values.normalize(LocalDate.of(-44, 2, 1))).isEqualTo("0045-02-01 BC");
  }
}

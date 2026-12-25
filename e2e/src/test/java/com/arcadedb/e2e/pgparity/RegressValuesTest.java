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
package com.arcadedb.e2e.pgparity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How the harness reads a {@code timestamptz} of the server (fork issue #558): as the instant it names, so that the two sides are
 * compared by instant and not by the zone that wrote the text. The texts are PostgreSQL 18.7's with {@code DateStyle = 'ISO, YMD'}.
 */
class RegressValuesTest {
  private static Object instant(final String text) {
    return RegressValues.fromServer("timestamptz", text, null);
  }

  @Test
  void anOffsetWithSecondsOrWithoutMinutesIsRead() {
    assertThat(instant("1912-01-01 00:00:00-03:44:51")).isEqualTo("1912-01-01T03:44:51Z");
    assertThat(instant("1912-01-01 00:00:00-08")).isEqualTo("1912-01-01T08:00:00Z");
    assertThat(instant("1973-07-15 08:15:55.33-07")).isEqualTo("1973-07-15T15:15:55.330Z");
    assertThat(instant("2020-01-01 05:30:00+05:30")).isEqualTo("2020-01-01T00:00:00Z");
  }

  @Test
  void aYearBeforeOneEndsInBCAndIsTheYearBeforeItInTheCalendarOfTheEngine() {
    // date:323 and horology:580: 1 BC is the year 0 of the calendar, 44 BC the year -43
    assertThat(instant("0001-01-01 00:00:00+00 BC")).isEqualTo("0000-01-01T00:00:00Z");
    assertThat(instant("0044-02-01 11:12:13+00 BC")).isEqualTo("-0043-02-01T11:12:13Z");
    assertThat(instant("0001-01-01 00:00:00-08 BC")).isEqualTo("0000-01-01T08:00:00Z");
    // 29 February of 1 BC, a leap year of the calendar of the engine
    assertThat(instant("0001-02-29 00:00:00+00 BC")).isEqualTo("0000-02-29T00:00:00Z");
  }

  @Test
  void textThatIsNoInstantStaysTheText() {
    assertThat(instant("infinity")).isEqualTo("infinity");
    assertThat(instant("-infinity")).isEqualTo("-infinity");
  }
}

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
package com.arcadedb.postgres;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The text of a {@code vector} as pgvector writes and reads it (fork issue #463). */
class PostgresVectorTypeTest {
  @Test
  void aVectorIsWrittenAsPgvectorWritesIt() {
    assertThat(PostgresType.vectorText(List.of(1f, 0.5f, -2f))).isEqualTo("[1,0.5,-2]");
    assertThat(PostgresType.vectorText(List.of(0.1f, 100000f, 1e-5f, 1.5e20f, -3e-7f, 0f)))
        .isEqualTo("[0.1,100000,1e-05,1.5e+20,-3e-07,0]");
    assertThat(PostgresType.vectorText(List.of(Float.NaN, Float.POSITIVE_INFINITY))).isEqualTo("[NaN,Infinity]");
    assertThat(PostgresType.vectorText(List.of(1, 2.5d))).isEqualTo("[1,2.5]");
  }

  @Test
  void aVectorIsReadFromItsText() {
    assertThat(PostgresType.parseVectorText("[1,2,3]")).containsExactly(1f, 2f, 3f);
    assertThat(PostgresType.parseVectorText(" [ 1 , -2.5e1 ] ")).containsExactly(1f, -25f);
    assertThatThrownBy(() -> PostgresType.parseVectorText("{1,2}")).isInstanceOf(PostgresProtocolException.class);
    assertThatThrownBy(() -> PostgresType.parseVectorText("[]")).isInstanceOf(PostgresProtocolException.class)
        .hasMessageContaining("at least 1 dimension");
    assertThatThrownBy(() -> PostgresType.parseVectorText("[1,x]")).isInstanceOf(PostgresProtocolException.class);
  }
}

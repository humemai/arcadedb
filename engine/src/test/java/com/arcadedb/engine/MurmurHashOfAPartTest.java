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
package com.arcadedb.engine;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class MurmurHashOfAPartTest {
  @Test
  void aPartHashesAsItsCopyDoes() {
    final byte[] data = new byte[200];
    new Random(747).nextBytes(data);
    for (int from = 0; from < 20; from++)
      for (int length = 0; length <= data.length - from; length++)
        assertThat(MurmurHash.hash64(data, from, length, 7)).as(from + " " + length)
            .isEqualTo(MurmurHash.hash64(Arrays.copyOfRange(data, from, from + length), length, 7));
  }
}

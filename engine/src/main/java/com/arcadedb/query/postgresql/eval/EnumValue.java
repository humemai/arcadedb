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
package com.arcadedb.query.postgresql.eval;

/**
 * A value of an enum type (fork issue #492) as the language computes with it: the label, and its position in the order of the type.
 * The position is what comparison and sorting use, so an enum sorts in the order it was declared in and not by its text. The value
 * is written as its label, and a record keeps the label only.
 *
 * @param type     the name of the enum type
 * @param label    the label
 * @param position the position of the label in the order of the type, 0 for the first
 */
public record EnumValue(String type, String label, int position) implements Comparable<EnumValue> {
  @Override
  public int compareTo(final EnumValue other) {
    return Integer.compare(position, other.position);
  }

  @Override
  public String toString() {
    return label;
  }
}

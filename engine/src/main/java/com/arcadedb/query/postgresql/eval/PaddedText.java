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

import com.arcadedb.schema.TypeModifier;

/**
 * A value of the type {@code character(n)} (fork issue #872): its text without the spaces at the end, and the length that the
 * spaces fill. The spaces are part of the value where it is shown, and no operator of the type sees them, so two values are equal
 * when their texts are. A record keeps the text only.
 *
 * @param text the text without spaces at the end
 * @param size the length in characters that the value is shown with
 */
public record PaddedText(String text, int size) implements Comparable<PaddedText> {
  /** The value {@code text}, whose spaces at the end only make it longer, shown with at least {@code size} characters. */
  public static PaddedText of(final String text, final int size) {
    return new PaddedText(TypeModifier.withoutBlanks(text), Math.max(size, text.codePointCount(0, text.length())));
  }

  /** The value as {@code character(size)}: characters over the length are cut off, as an explicit cast does. */
  PaddedText cast(final int size) {
    return new PaddedText(text.codePointCount(0, text.length()) > size ?
        TypeModifier.withoutBlanks(text.substring(0, text.offsetByCodePoints(0, size))) : text, size);
  }

  @Override
  public int compareTo(final PaddedText other) {
    return Text.compare(text, other.text);
  }

  @Override
  public boolean equals(final Object other) {
    return other instanceof PaddedText padded && text.equals(padded.text);
  }

  @Override
  public int hashCode() {
    return text.hashCode();
  }

  /** The value as it is shown, with its spaces. */
  @Override
  public String toString() {
    return text + " ".repeat(size - text.codePointCount(0, text.length()));
  }
}

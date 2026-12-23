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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How the {@code postgresql} language reads a {@code search_path}: the statements that set it and the names in its value, one rule
 * for the wire and for the regression harness (fork issue #550).
 */
public final class SearchPath {
  private static final Pattern SET   = Pattern.compile(
      "(?is)^SET\\s+(?:(SESSION|LOCAL)\\s+)?(?:search_path(?:\\s*=|\\s+TO(?=[\\s'\"]))|SCHEMA(?=\\s*'))\\s*(.*?)\\s*;?\\s*$");
  private static final Pattern RESET = Pattern.compile("(?is)^RESET\\s+search_path\\s*;?$");

  /**
   * What a statement does to the {@code search_path}.
   *
   * @param value the value as it was written, or {@code null} for the default (SET to DEFAULT)
   * @param local whether it holds for the open transaction only
   */
  public record Assignment(String value, boolean local) {
  }

  private SearchPath() {
  }

  /** Whether the statement is {@code RESET search_path}. */
  public static boolean resets(final String statement) {
    return RESET.matcher(statement.trim()).matches();
  }

  /** The assignment that a {@code SET} makes, or {@code null} when it is none, or its value cannot be read. */
  public static Assignment parse(final String statement) {
    final Matcher path = SET.matcher(statement.trim());
    if (!path.matches())
      return null;
    final boolean local = "LOCAL".equalsIgnoreCase(path.group(1));
    final String value = path.group(2);
    if ("DEFAULT".equalsIgnoreCase(value))
      return new Assignment(null, local);
    return !value.isEmpty() && names(value) != null ? new Assignment(value, local) : null;
  }

  /**
   * The schema names of the value of a {@code search_path} as it was written: a list separated by commas, whose names in single
   * or double quotes are taken as they are, and whose other names are folded to lower case. {@code null} for a value with a
   * quote that nothing closes, or with text after a closing quote.
   */
  public static List<String> names(final String value) {
    final List<String> names = new ArrayList<>();
    final int length = value.length();
    int i = 0;
    while (i < length) {
      while (i < length && Character.isWhitespace(value.charAt(i)))
        ++i;
      if (i == length)
        break;
      final char first = value.charAt(i);
      final StringBuilder name = new StringBuilder();
      if (first == '\'' || first == '"' || first == '`') {
        boolean closed = false;
        for (++i; i < length && !closed; ++i) {
          final char c = value.charAt(i);
          if (c != first)
            name.append(c);
          else if (i + 1 < length && value.charAt(i + 1) == first)
            name.append(value.charAt(i++));
          else
            closed = true;
        }
        while (i < length && Character.isWhitespace(value.charAt(i)))
          ++i;
        if (!closed || i < length && value.charAt(i) != ',')
          return null;
        names.add(name.toString());
      } else {
        while (i < length && value.charAt(i) != ',')
          name.append(value.charAt(i++));
        final String bare = name.toString().trim();
        if (!bare.isEmpty())
          names.add(bare.toLowerCase(Locale.ENGLISH));
      }
      // past the comma
      ++i;
    }
    return names;
  }
}

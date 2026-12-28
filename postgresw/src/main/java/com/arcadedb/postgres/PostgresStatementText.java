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

/**
 * What the parsers of a statement's text agree on, for the ones that read it character by character rather than with a regular
 * expression: a statement is the client's text, up to the 32 KB the wire takes, and may be made of little else than blanks, so
 * each of them reads it once, front to back.
 *
 * @author lvca (l.garulli@arcadedata.com)
 */
final class PostgresStatementText {
  private PostgresStatementText() {
  }

  /** What the regular expression {@code \s} reads: space, tab, line feed, vertical tab, form feed and carriage return. */
  static boolean isBlank(final char c) {
    return c == ' ' || c >= '\t' && c <= '\r';
  }

  /** The first position at or after {@code from} that is not a blank, which is the length of {@code text} when there is none. */
  static int skipBlanks(final String text, final int from) {
    int i = from;
    while (i < text.length() && isBlank(text.charAt(i)))
      i++;
    return i;
  }

  /**
   * A {@code SET}, {@code SHOW}, {@code RESET}, {@code DISCARD}, or {@code DEALLOCATE} with each comment replaced by a space, and
   * any other statement as it is. These
   * statements are read by the wire itself, word by word, and PostgreSQL reads no comment as a word (fork issue #1002).
   */
  static String withoutSessionComments(final String text) {
    return isSessionStatement(text, PostgresTransactionStatement.firstWord(text)) ? withoutComments(text) : text;
  }

  /**
   * The statement with each comment replaced by a space, trimmed and without a trailing {@code ;}. Strings and quoted identifiers
   * are kept as they are. A text with a dollar quote or an unterminated quote or comment is given back as it is.
   */
  static String withoutComments(final String text) {
    if (text.indexOf("--") < 0 && text.indexOf("/*") < 0)
      return text;
    final StringBuilder kept = new StringBuilder(text.length());
    int depth = 0;
    for (int i = 0; i < text.length(); i++) {
      final char c = text.charAt(i);
      final char next = i + 1 < text.length() ? text.charAt(i + 1) : 0;
      if (c == '/' && next == '*') {
        // PostgreSQL nests block comments
        ++depth;
        ++i;
      } else if (depth > 0) {
        if (c == '*' && next == '/') {
          if (--depth == 0)
            kept.append(' ');
          ++i;
        }
      } else if (c == '-' && next == '-') {
        while (i + 1 < text.length() && text.charAt(i + 1) != '\n' && text.charAt(i + 1) != '\r')
          ++i;
        kept.append(' ');
      } else if (c == '\'' || c == '"' || c == '`') {
        final boolean escapes = c == '\'' && i > 0 && (text.charAt(i - 1) == 'e' || text.charAt(i - 1) == 'E');
        int end = i + 1;
        while (end < text.length() && text.charAt(end) != c)
          end += escapes && text.charAt(end) == '\\' ? 2 : 1;
        if (end >= text.length())
          return text;
        // a doubled quote starts the next quoted part
        kept.append(text, i, end + 1);
        i = end;
      } else if (c == '$' && (i == 0 || !Character.isLetterOrDigit(text.charAt(i - 1)) && text.charAt(i - 1) != '_'))
        return text;
      else
        kept.append(c);
    }
    // an unterminated comment is a syntax error, which the statement answers as it was written
    return depth > 0 ? text : PostgresNetworkExecutor.normalizeStatementText(kept.toString());
  }

  private static boolean isSessionStatement(final String text, final int word) {
    for (final String keyword : new String[] { "SET", "SHOW", "RESET", "DISCARD", "DEALLOCATE" })
      if (text.regionMatches(true, word, keyword, 0, keyword.length())) {
        final int after = word + keyword.length();
        return after < text.length() && !Character.isLetterOrDigit(text.charAt(after)) && text.charAt(after) != '_';
      }
    return false;
  }
}

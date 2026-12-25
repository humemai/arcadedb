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

import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.DuplicatedKeyException;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a client that speaks PostgreSQL's protocol needs from an error of the {@code postgresql} language: the SQLSTATE, the
 * message, and the position in the statement. The exceptions of the language each carry a SQLSTATE ({@link #sqlState}); the
 * messages of the parser end with {@code (line L, column C)}, which PostgreSQL does not put in the message but in a field of its
 * own, the character position, which {@link #position} reads off and {@link #message} takes out of the message.
 */
public final class PostgreSQLErrors {
  /** The words {@code SourcePosition.toString()} ends a message with. */
  private static final Pattern POSITION = Pattern.compile(" \\(line (\\d+), column (\\d+)\\)$");

  private PostgreSQLErrors() {
  }

  /**
   * @return the SQLSTATE of an error of the language, looking through the causes of {@code error}, or {@code null} when none of
   *     them is one
   */
  public static String sqlState(final Throwable error) {
    final Throwable found = languageError(error);
    return found == null ? null : ownSqlState(found);
  }

  /**
   * The SQLSTATE of a conflict the engine reports, at a statement or at COMMIT, with an error that is of no language. A server
   * tells it to a session that has run this language, whose client retries on the state.
   *
   * @return {@code 23505} for a duplicated key, {@code 40001} for a concurrent modification, else {@code null}
   */
  public static String conflictSqlState(final Throwable error) {
    return switch (error) {
      case DuplicatedKeyException ignored -> "23505";
      case ConcurrentModificationException ignored -> "40001";
      default -> null;
    };
  }

  /**
   * @return the message, as {@link Throwable#getMessage()} gives it (with its hint and its position), of the error that
   *     {@link #sqlState} reads the state of, or {@code null} when none is of the language. A server sends it to the replica that
   *     forwarded the statement, which rebuilds the error from it and the state (fork issue #344)
   */
  public static String languageMessage(final Throwable error) {
    final Throwable found = languageError(error);
    return found == null ? null : found.getMessage();
  }

  /** The first error of the language in the chain of {@code error}, or {@code null}. */
  private static Throwable languageError(final Throwable error) {
    for (Throwable current = error; current != null; current = current.getCause()) {
      if (ownSqlState(current) != null)
        return current;
      if (current.getCause() == current)
        break;
    }
    return null;
  }

  /** The SQLSTATE of {@code error} itself, {@code null} when it is not of the language. */
  private static String ownSqlState(final Throwable error) {
    return switch (error) {
      case PostgreSQLSyntaxException e -> e.getSqlState();
      case PostgreSQLFeatureNotSupportedException e -> e.getSqlState();
      case PostgreSQLInvalidEscapeException e -> e.getSqlState();
      case PostgreSQLCatalogException e -> e.getSqlState();
      case PostgreSQLEvaluationException e -> e.getSqlState();
      default -> null;
    };
  }

  /**
   * @return the hint of an error of the language, looking through the causes of {@code error}, or {@code null} when it has none
   */
  public static String hint(final Throwable error) {
    for (Throwable current = error; current != null; current = current.getCause()) {
      if (current instanceof PostgreSQLError e)
        return e.getHint();
      if (current.getCause() == current)
        break;
    }
    return null;
  }

  /**
   * @return the message of {@code error} without its hint ({@link #hint}) and without the {@code (line L, column C)} that ends
   *     the messages of the parser
   */
  public static String message(final Throwable error) {
    final String message = error.getMessage() == null ? error.getClass().getSimpleName() : withoutHint(error);
    final Matcher matcher = POSITION.matcher(message);
    return matcher.find() ? message.substring(0, matcher.start()) : message;
  }

  private static String withoutHint(final Throwable error) {
    final String message = error.getMessage();
    final String hint = hint(error);
    final String end = hint == null ? null : PostgreSQLError.HINT + hint;
    return end != null && message.endsWith(end) ? message.substring(0, message.length() - end.length()) : message;
  }

  /**
   * @param text the statement the error is about, exactly as it was handed to the language
   *
   * @return the position of the error in {@code text} as PostgreSQL reports it: counted in characters from 1, or 0 when the
   *     message names none
   */
  public static int position(final Throwable error, final String text) {
    if (error.getMessage() == null || text == null)
      return 0;
    final Matcher matcher = POSITION.matcher(withoutHint(error));
    if (!matcher.find())
      return 0;
    final int line = Integer.parseInt(matcher.group(1));
    final int column = Integer.parseInt(matcher.group(2));
    // the lexer counts code points, and a line ends at a line feed
    int offset = 0;
    int currentLine = 1;
    final int length = text.codePointCount(0, text.length());
    while (currentLine < line && offset < length) {
      if (text.codePointAt(text.offsetByCodePoints(0, offset)) == '\n')
        ++currentLine;
      ++offset;
    }
    return currentLine == line ? offset + column : 0;
  }
}

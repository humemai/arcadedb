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

import java.util.Set;

/**
 * {@code format(formatstr [, arg ...])} of PostgreSQL 18, and the quoting of {@code quote_ident} and {@code quote_literal} that its
 * {@code %I} and {@code %L} use (fork issue #242).
 */
public final class Format {
  /** The keywords of PostgreSQL 18 that are not unreserved, which {@code quote_ident} quotes ({@code pg_get_keywords()}). */
  private static final Set<String> QUOTED_KEYWORDS = Set.of(("all analyse analyze and any array as asc asymmetric authorization between"
      + " bigint binary bit boolean both case cast char character check coalesce collate collation column concurrently constraint"
      + " create cross current_catalog current_date current_role current_schema current_time current_timestamp current_user dec"
      + " decimal default deferrable desc distinct do else end except exists extract false fetch float for foreign freeze from full"
      + " grant greatest group grouping having ilike in initially inner inout int integer intersect interval into is isnull join"
      + " json json_array json_arrayagg json_exists json_object json_objectagg json_query json_scalar json_serialize json_table"
      + " json_value lateral leading least left like limit localtime localtimestamp merge_action national natural nchar none"
      + " normalize not notnull null nullif numeric offset on only or order out outer overlaps overlay placing position precision"
      + " primary real references returning right row select session_user setof similar smallint some substring symmetric"
      + " system_user table tablesample then time timestamp to trailing treat trim true union unique user using values varchar"
      + " variadic verbose when where window with xmlattributes xmlconcat xmlelement xmlexists xmlforest xmlnamespaces xmlparse"
      + " xmlpi xmlroot xmlserialize xmltable").split(" "));

  private static final String SINGLE_PERCENT = ". Hint: For a single \"%\" use \"%%\".";

  private Format() {
  }

  /**
   * The format with its specifiers replaced. {@code values} are the arguments after the format, each as the output function of its
   * type writes it, {@code null} for a null. A width that an argument gives is that argument read as an integer.
   */
  static String format(final String format, final String[] values) {
    final StringBuilder out = new StringBuilder(format.length() + 16);
    final int n = format.length();
    int next = 0;
    int i = 0;
    while (i < n) {
      final char c = format.charAt(i++);
      if (c != '%') {
        out.append(c);
        continue;
      }
      if (i >= n)
        throw unterminated();
      if (format.charAt(i) == '%') {
        out.append('%');
        i++;
        continue;
      }
      int position = -1;
      int widthPosition = -2;
      boolean minus = false;
      int width = 0;
      boolean widthGiven = false;
      if (digit(format.charAt(i))) {
        final int end = digitsEnd(format, i);
        final int number = number(format, i, end);
        if (end >= n)
          throw unterminated();
        i = end;
        if (format.charAt(i) == '$') {
          position = argument(number);
          if (++i >= n)
            throw unterminated();
        } else {
          width = number;
          widthGiven = true;
        }
      }
      if (!widthGiven) {
        while (i < n && format.charAt(i) == '-') {
          minus = true;
          i++;
        }
        if (i >= n)
          throw unterminated();
        if (format.charAt(i) == '*') {
          if (++i >= n)
            throw unterminated();
          if (digit(format.charAt(i))) {
            final int end = digitsEnd(format, i);
            final int number = number(format, i, end);
            if (end >= n)
              throw unterminated();
            if (format.charAt(end) != '$')
              throw new PostgreSQLEvaluationException("22023", "width argument position must be ended by \"$\"");
            widthPosition = argument(number);
            i = end + 1;
          } else
            widthPosition = -1;
        } else if (digit(format.charAt(i))) {
          final int end = digitsEnd(format, i);
          width = number(format, i, end);
          i = end;
        }
        if (i >= n)
          throw unterminated();
      }
      final char type = format.charAt(i++);
      if (type != 's' && type != 'I' && type != 'L')
        throw new PostgreSQLEvaluationException("22023", "unrecognized format() type specifier \"" + type + "\"" + SINGLE_PERCENT);
      if (widthPosition != -2) {
        final int at = widthPosition >= 0 ? widthPosition : next;
        if (at >= values.length)
          throw tooFew();
        final String text = values[at];
        long value = text == null ? 0 : integer(text);
        if (value < 0) {
          minus = true;
          value = -value;
        }
        if (value > Integer.MAX_VALUE)
          throw new PostgreSQLEvaluationException("22003", "number is out of range");
        width = (int) value;
        next = at + 1;
      }
      final int at = position >= 0 ? position : next;
      if (at >= values.length)
        throw tooFew();
      next = at + 1;
      final String value = values[at];
      final String piece = switch (type) {
        case 's' -> value == null ? "" : value;
        case 'I' -> {
          if (value == null)
            throw new PostgreSQLEvaluationException("22004", "null values cannot be formatted as an SQL identifier");
          yield quoteIdent(value);
        }
        default -> value == null ? "NULL" : quoteLiteral(value);
      };
      final int pad = width - piece.codePointCount(0, piece.length());
      if (pad > 0 && !minus)
        out.repeat(' ', pad);
      out.append(piece);
      if (pad > 0 && minus)
        out.repeat(' ', pad);
    }
    return out.toString();
  }

  /** {@code quote_ident}: the name as it is when it reads back as itself without quotes, else in double quotes. */
  public static String quoteIdent(final String name) {
    boolean safe = !name.isEmpty() && (name.charAt(0) >= 'a' && name.charAt(0) <= 'z' || name.charAt(0) == '_');
    for (int i = 1; safe && i < name.length(); i++) {
      final char c = name.charAt(i);
      safe = c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_';
    }
    if (safe && !QUOTED_KEYWORDS.contains(name))
      return name;
    return '"' + name.replace("\"", "\"\"") + '"';
  }

  /** {@code quote_literal}: the text in single quotes, a quote doubled; with a backslash, each one doubled and an {@code E} first. */
  static String quoteLiteral(final String text) {
    final String quoted = '\'' + text.replace("'", "''").replace("\\", "\\\\") + '\'';
    return text.indexOf('\\') >= 0 ? "E" + quoted : quoted;
  }

  private static boolean digit(final char c) {
    return c >= '0' && c <= '9';
  }

  private static int digitsEnd(final String format, final int start) {
    int end = start;
    while (end < format.length() && digit(format.charAt(end)))
      end++;
    return end;
  }

  private static int number(final String format, final int start, final int end) {
    long value = 0;
    for (int i = start; i < end; i++) {
      value = value * 10 + format.charAt(i) - '0';
      if (value > Integer.MAX_VALUE)
        throw new PostgreSQLEvaluationException("22003", "number is out of range");
    }
    return (int) value;
  }

  /** An argument position of the format, from 1, as an index of the values. */
  private static int argument(final int number) {
    if (number == 0)
      throw new PostgreSQLEvaluationException("22023", "format specifies argument 0, but arguments are numbered from 1");
    return number - 1;
  }

  private static long integer(final String text) {
    try {
      return Integer.parseInt(text.strip());
    } catch (final NumberFormatException e) {
      throw new PostgreSQLEvaluationException("22P02", "invalid input syntax for type integer: \"" + text + "\"");
    }
  }

  private static PostgreSQLEvaluationException unterminated() {
    return new PostgreSQLEvaluationException("22023", "unterminated format() type specifier" + SINGLE_PERCENT);
  }

  private static PostgreSQLEvaluationException tooFew() {
    return new PostgreSQLEvaluationException("22023", "too few arguments for format()");
  }
}

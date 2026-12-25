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

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The text, regular expression and {@code bytea} functions beyond the first set (fork issue #479): {@code regexp_match},
 * {@code regexp_count}, {@code regexp_instr}, {@code regexp_substr}, {@code regexp_split_to_array}, {@code overlay},
 * {@code quote_ident}, {@code quote_literal}, {@code quote_nullable}, {@code encode}, {@code decode}, {@code convert_from},
 * {@code convert_to}, {@code sha256}, and {@code sha512}.
 */
final class TextFunctions {
  private static final Set<String> NOT_UNRESERVED = Set.of("all", "analyse", "analyze", "and", "any", "array", "as", "asc",
      "asymmetric", "both", "case", "cast", "check", "collate", "column", "constraint", "create", "current_catalog", "current_date",
      "current_role", "current_time", "current_timestamp", "current_user", "default", "deferrable", "desc", "distinct", "do", "else",
      "end", "except", "false", "fetch", "for", "foreign", "from", "grant", "group", "having", "in", "initially", "intersect", "into",
      "lateral", "leading", "limit", "localtime", "localtimestamp", "not", "null", "offset", "on", "only", "or", "order", "placing",
      "primary", "references", "returning", "select", "session_user", "some", "symmetric", "system_user", "table", "then", "to",
      "trailing", "true", "union", "unique", "user", "using", "variadic", "when", "where", "window", "with",
      // type_func_name_keyword
      "authorization", "binary", "collation", "concurrently", "cross", "current_schema", "freeze", "full", "ilike", "inner", "is",
      "isnull", "join", "left", "like", "natural", "notnull", "outer", "overlaps", "right", "similar", "tablesample", "verbose",
      // col_name_keyword
      "between", "bigint", "bit", "boolean", "char", "character", "coalesce", "dec", "decimal", "exists", "extract", "float",
      "greatest", "grouping", "inout", "int", "integer", "interval", "json", "json_array", "json_arrayagg", "json_exists",
      "json_object", "json_objectagg", "json_query", "json_scalar", "json_serialize", "json_table", "json_value", "least",
      "merge_action", "national", "nchar", "none", "normalize", "nullif", "numeric", "out", "overlay", "position", "precision",
      "real", "row", "setof", "smallint", "substring", "time", "timestamp", "treat", "trim", "values", "varchar", "xmlattributes",
      "xmlconcat", "xmlelement", "xmlexists", "xmlforest", "xmlnamespaces", "xmlparse", "xmlpi", "xmlroot", "xmlserialize",
      "xmltable");

  private TextFunctions() {
  }

  // ---- regular expressions ----

  static Pattern pattern(final String pattern, final String flags, final boolean allowGlobal, final String function) {
    final Text.RegexFlags read = Text.regexFlags(flags == null ? "" : flags, false);
    if (read.global() && !allowGlobal)
      throw new PostgreSQLEvaluationException("22023", function + "() does not support the \"global\" option. Hint: Use the"
          + " regexp_matches function instead.");
    return Text.regex(pattern, read.ignoreCase());
  }

  private static List<Object> groups(final Matcher matcher) {
    final List<Object> out = new ArrayList<>();
    if (matcher.groupCount() == 0)
      out.add(matcher.group());
    else
      for (int i = 1; i <= matcher.groupCount(); i++)
        out.add(matcher.group(i));
    return out;
  }

  /** {@code regexp_match}: the first match as an array of its groups (the whole match when the pattern has none), or NULL. */
  static List<Object> match(final String source, final Pattern pattern) {
    final Matcher matcher = pattern.matcher(source);
    return matcher.find() ? groups(matcher) : null;
  }

  private static int from(final String source, final int start) {
    if (start <= 0)
      throw new PostgreSQLEvaluationException("22023", "invalid value for parameter \"start\": " + start);
    final int points = source.codePointCount(0, source.length());
    return start - 1 > points ? -1 : source.offsetByCodePoints(0, start - 1);
  }

  private static Matcher nth(final String source, final Pattern pattern, final int start, final int n) {
    if (n <= 0)
      throw new PostgreSQLEvaluationException("22023", "invalid value for parameter \"n\": " + n);
    final int begin = from(source, start);
    if (begin < 0)
      return null;
    final Matcher matcher = pattern.matcher(source);
    int at = begin;
    int found = 0;
    while (at <= source.length() && matcher.find(at)) {
      if (++found == n)
        return matcher;
      at = matcher.end() > matcher.start() ? matcher.end()
          : matcher.end() < source.length() ? source.offsetByCodePoints(matcher.end(), 1) : source.length() + 1;
    }
    return null;
  }

  static int count(final String source, final Pattern pattern, final int start) {
    final int begin = from(source, start);
    if (begin < 0)
      return 0;
    final Matcher matcher = pattern.matcher(source);
    int at = begin;
    int found = 0;
    while (at <= source.length() && matcher.find(at)) {
      found++;
      at = matcher.end() > matcher.start() ? matcher.end()
          : matcher.end() < source.length() ? source.offsetByCodePoints(matcher.end(), 1) : source.length() + 1;
    }
    return found;
  }

  private static void checkGroup(final Matcher matcher, final int subexpr) {
    if (subexpr < 0)
      throw new PostgreSQLEvaluationException("22023", "invalid value for parameter \"subexpr\": " + subexpr);
  }

  static int instr(final String source, final Pattern pattern, final int start, final int n, final int endOption,
      final int subexpr) {
    final Matcher matcher = nth(source, pattern, start, n);
    if (endOption != 0 && endOption != 1)
      throw new PostgreSQLEvaluationException("22023", "invalid value for parameter \"endoption\": " + endOption);
    if (matcher == null)
      return 0;
    checkGroup(matcher, subexpr);
    if (subexpr > matcher.groupCount() || matcher.start(subexpr) < 0)
      return 0;
    final int index = endOption == 0 ? matcher.start(subexpr) : matcher.end(subexpr);
    return source.codePointCount(0, index) + 1;
  }

  static String substr(final String source, final Pattern pattern, final int start, final int n, final int subexpr) {
    final Matcher matcher = nth(source, pattern, start, n);
    if (matcher == null)
      return null;
    checkGroup(matcher, subexpr);
    if (subexpr > matcher.groupCount())
      return null;
    return matcher.group(subexpr);
  }

  /** {@code regexp_split_to_array}: the pieces of the text between the matches; an empty match splits after one character. */
  static List<Object> split(final String source, final Pattern pattern) {
    final List<Object> out = new ArrayList<>();
    final int length = source.length();
    final Matcher matcher = pattern.matcher(source);
    int position = 0;
    boolean lastWasChar = false;
    while (position < length && matcher.find(position)) {
      final int start = matcher.start();
      final int end = matcher.end();
      if (end == start) {
        if (start >= length)
          break;
        // an empty match: one character of the text is a piece
        final int next = source.offsetByCodePoints(position, 1);
        if (start > position) {
          out.add(source.substring(position, start));
          position = start;
        } else {
          out.add(source.substring(position, next));
          position = next;
        }
        lastWasChar = true;
        continue;
      }
      out.add(source.substring(position, start));
      position = end;
      lastWasChar = false;
    }
    if (position < length || !lastWasChar)
      out.add(source.substring(Math.min(position, length)));
    return out;
  }

  // ---- text ----

  static String overlay(final String source, final String placing, final int from, final Integer count) {
    final int length = count != null ? count : Text.length(placing);
    final String head = Text.substring(source, 1, (long) from - 1);
    final String tail = Text.substring(source, (long) from + length, null);
    return head + placing + tail;
  }

  static String quoteIdent(final String name) {
    boolean simple = !name.isEmpty() && (name.charAt(0) >= 'a' && name.charAt(0) <= 'z' || name.charAt(0) == '_');
    for (int i = 0; simple && i < name.length(); i++) {
      final char c = name.charAt(i);
      simple = c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_';
    }
    if (simple && !NOT_UNRESERVED.contains(name.toLowerCase(Locale.ROOT)))
      return name;
    return '"' + name.replace("\"", "\"\"") + '"';
  }

  static String quoteLiteral(final String value) {
    final String escaped = value.replace("'", "''");
    return value.indexOf('\\') >= 0 ? "E'" + escaped.replace("\\", "\\\\") + "'" : "'" + escaped + "'";
  }

  // ---- bytea ----

  static String encode(final byte[] data, final String format) {
    switch (format.toLowerCase(Locale.ROOT)) {
    case "hex": {
      final StringBuilder out = new StringBuilder(data.length * 2);
      for (final byte b : data)
        out.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
      return out.toString();
    }
    case "base64": {
      final String all = Base64.getEncoder().encodeToString(data);
      final StringBuilder out = new StringBuilder(all.length() + all.length() / 76);
      for (int i = 0; i < all.length(); i += 76) {
        if (i > 0)
          out.append('\n');
        out.append(all, i, Math.min(all.length(), i + 76));
      }
      return out.toString();
    }
    case "escape": {
      final StringBuilder out = new StringBuilder();
      for (final byte b : data) {
        final int c = b & 255;
        if (c == '\\')
          out.append("\\\\");
        else if (c < 32 || c > 126)
          out.append('\\').append((char) ('0' + (c >> 6))).append((char) ('0' + (c >> 3 & 7))).append((char) ('0' + (c & 7)));
        else
          out.append((char) c);
      }
      return out.toString();
    }
    default:
      throw new PostgreSQLEvaluationException("22023", "unrecognized encoding: \"" + format + "\"");
    }
  }

  static byte[] decode(final String text, final String format) {
    switch (format.toLowerCase(Locale.ROOT)) {
    case "hex": {
      final String clean = text;
      if (clean.length() % 2 != 0)
        throw new PostgreSQLEvaluationException("22023", "invalid hexadecimal data: odd number of digits");
      final byte[] out = new byte[clean.length() / 2];
      for (int i = 0; i < out.length; i++) {
        final int hi = Character.digit(clean.charAt(2 * i), 16);
        final int lo = Character.digit(clean.charAt(2 * i + 1), 16);
        if (hi < 0 || lo < 0)
          throw new PostgreSQLEvaluationException("22023", "invalid hexadecimal digit: \"" + clean.charAt(hi < 0 ? 2 * i : 2 * i + 1)
              + "\"");
        out[i] = (byte) (hi << 4 | lo);
      }
      return out;
    }
    case "base64":
      try {
        return Base64.getMimeDecoder().decode(text);
      } catch (final IllegalArgumentException e) {
        throw new PostgreSQLEvaluationException("22023", "invalid symbol in base64 data");
      }
    case "escape": {
      final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      final byte[] in = text.getBytes(StandardCharsets.UTF_8);
      for (int i = 0; i < in.length; i++) {
        if (in[i] != '\\') {
          out.write(in[i]);
        } else if (i + 1 < in.length && in[i + 1] == '\\') {
          out.write('\\');
          i++;
        } else if (i + 3 < in.length + 0 && in[i + 1] >= '0' && in[i + 1] <= '3' && in[i + 2] >= '0' && in[i + 2] <= '7'
            && in[i + 3] >= '0' && in[i + 3] <= '7') {
          out.write((in[i + 1] - '0') << 6 | (in[i + 2] - '0') << 3 | in[i + 3] - '0');
          i += 3;
        } else
          throw new PostgreSQLEvaluationException("22P02", "invalid input syntax for type bytea");
      }
      return out.toByteArray();
    }
    default:
      throw new PostgreSQLEvaluationException("22023", "unrecognized encoding: \"" + format + "\"");
    }
  }

  static byte[] sha(final String algorithm, final byte[] data) {
    try {
      return MessageDigest.getInstance(algorithm).digest(data);
    } catch (final NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static String fromUtf8(final byte[] bytes) {
    final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
    final ByteBuffer in = ByteBuffer.wrap(bytes);
    final CharBuffer out = CharBuffer.allocate(bytes.length);
    final CoderResult result = decoder.decode(in, out, true);
    // PostgreSQL's text holds no zero byte
    int bad = result.isError() ? in.position() : -1;
    int length = result.isError() ? result.length() : 1;
    for (int i = 0; i < (bad < 0 ? bytes.length : bad); i++)
      if (bytes[i] == 0) {
        bad = i;
        length = 1;
        break;
      }
    if (bad < 0)
      return out.flip().toString();
    // as report_invalid_encoding: the bytes that the lead byte announces, as far as the value has them
    final int lead = bytes[bad] & 0xFF;
    final int announced = lead >= 0xF0 ? 4 : lead >= 0xE0 ? 3 : lead >= 0xC0 ? 2 : length;
    final StringBuilder shown = new StringBuilder();
    for (int i = bad; i < Math.min(bad + announced, bytes.length); i++)
      shown.append(i > bad ? " " : "").append(String.format("0x%02x", bytes[i] & 0xFF));
    throw new PostgreSQLEvaluationException("22021", "invalid byte sequence for encoding \"UTF8\": " + shown);
  }

  static void requireUtf8(final String encoding) {
    final String name = encoding.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
    if (!name.equals("utf8"))
      throw PostgreSQLEvaluationException.unsupported("Only the encoding UTF8 is supported by the postgresql language. Hint: Write UTF8 as the encoding");
  }
}

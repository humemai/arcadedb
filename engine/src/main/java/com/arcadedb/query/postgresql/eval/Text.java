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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Text rules of PostgreSQL: the collation, {@code LIKE} and {@code ILIKE}, and the text functions of the subset.
 *
 * <p><b>Collation.</b> PostgreSQL orders text by the collation of the database, which depends on the server. This language
 * orders by code point, which is the byte order of UTF-8 and therefore the {@code C} collation ({@code LC_COLLATE=C}):
 * {@code 'Z' < 'a'}, and every upper case letter sorts before every lower case one. The answer corpus of the prototype is
 * recorded from a PostgreSQL server that runs with the {@code C} collation. {@link String#compareTo} is not that order for
 * characters outside the Basic Multilingual Plane (it compares UTF-16 code units), so {@link #compare} walks code points.
 */
public final class Text {
  private Text() {
  }

  /** The {@code C} collation: code point order, equal to the byte order of the UTF-8 encoding. */
  public static int compare(final String a, final String b) {
    final int lengthA = a.length();
    final int lengthB = b.length();
    int i = 0;
    int j = 0;
    while (i < lengthA && j < lengthB) {
      final int cpA = a.codePointAt(i);
      final int cpB = b.codePointAt(j);
      if (cpA != cpB)
        return cpA < cpB ? -1 : 1;
      i += Character.charCount(cpA);
      j += Character.charCount(cpB);
    }
    if (i < lengthA)
      return 1;
    if (j < lengthB)
      return -1;
    return 0;
  }

  // ---- LIKE ----

  /**
   * {@code text LIKE pattern [ESCAPE escape]}. {@code %} matches any sequence of characters, {@code _} any single character, the
   * escape character makes the next character literal. The default escape is the backslash, an empty escape string turns the
   * escaping off.
   *
   * @param escape    {@code null} for the default, otherwise one character or the empty string
   * @param ignoreCase true for {@code ILIKE}
   */
  public static boolean like(final String text, final String pattern, final String escape, final boolean ignoreCase) {
    int escapeCodePoint = '\\';
    if (escape != null) {
      if (escape.isEmpty())
        escapeCodePoint = -1;
      else if (escape.codePointCount(0, escape.length()) == 1)
        escapeCodePoint = escape.codePointAt(0);
      else
        throw new PostgreSQLEvaluationException("22025", "invalid escape string. Hint: Escape string must be empty or one character.");
    }

    // the pattern as tokens: a literal code point, or one of two wildcards
    final int any = -2;
    final int one = -3;
    // an escape character that ends the pattern: PostgreSQL raises the error only when the match reaches it with text left (like_match.c)
    final int endsWithEscape = -4;
    final List<Integer> tokens = new ArrayList<>();
    final int[] patternCodePoints = pattern.codePoints().toArray();
    for (int i = 0; i < patternCodePoints.length; i++) {
      final int cp = patternCodePoints[i];
      if (cp == escapeCodePoint) {
        if (i + 1 >= patternCodePoints.length)
          tokens.add(endsWithEscape);
        else
          tokens.add(fold(patternCodePoints[++i], ignoreCase));
      } else if (cp == '%')
        tokens.add(any);
      else if (cp == '_')
        tokens.add(one);
      else
        tokens.add(fold(cp, ignoreCase));
    }

    final int[] input = text.codePoints().map(cp -> fold(cp, ignoreCase)).toArray();
    int t = 0;
    int p = 0;
    int starToken = -1;
    int starInput = 0;
    while (t < input.length) {
      if (p < tokens.size() && tokens.get(p) == any) {
        starToken = p++;
        starInput = t;
      } else if (p < tokens.size() && tokens.get(p) == endsWithEscape) {
        throw new PostgreSQLEvaluationException("22025", "LIKE pattern must not end with escape character");
      } else if (p < tokens.size() && (tokens.get(p) == one || tokens.get(p) == input[t])) {
        ++p;
        ++t;
      } else if (starToken >= 0) {
        p = starToken + 1;
        t = ++starInput;
      } else
        return false;
    }
    while (p < tokens.size() && tokens.get(p) == any)
      ++p;
    return p == tokens.size();
  }

  private static int fold(final int codePoint, final boolean ignoreCase) {
    return ignoreCase ? Character.toLowerCase(codePoint) : codePoint;
  }

  // ---- functions ----

  public static String lower(final String text) {
    return text.toLowerCase(Locale.ROOT);
  }

  public static String upper(final String text) {
    return text.toUpperCase(Locale.ROOT);
  }

  /** {@code initcap}: the first letter of every word upper case and the rest lower case; a word is a run of letters and digits. */
  public static String initcap(final String text) {
    final StringBuilder out = new StringBuilder(text.length());
    boolean startOfWord = true;
    for (int i = 0; i < text.length();) {
      final int cp = text.codePointAt(i);
      i += Character.charCount(cp);
      if (Character.isLetterOrDigit(cp)) {
        out.appendCodePoint(startOfWord ? Character.toUpperCase(cp) : Character.toLowerCase(cp));
        startOfWord = false;
      } else {
        out.appendCodePoint(cp);
        startOfWord = true;
      }
    }
    return out.toString();
  }

  /** {@code length}, {@code char_length}: characters, not bytes and not UTF-16 units. */
  public static int length(final String text) {
    return text.codePointCount(0, text.length());
  }

  public static int octetLength(final String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }

  /**
   * {@code substring(text, start [, count])} with the 1-based, clamping rules of PostgreSQL: a start before 1 uses up the count
   * ({@code substring('hello', 0, 2)} is {@code 'h'}), a negative count is SQLSTATE {@code 22011}.
   *
   * @param count {@code null} for no count
   */
  public static String substring(final String text, final long start, final Long count) {
    final int n = length(text);
    long end = Long.MAX_VALUE;
    if (count != null) {
      if (count < 0)
        throw new PostgreSQLEvaluationException("22011", "negative substring length not allowed");
      end = start > Long.MAX_VALUE - count ? Long.MAX_VALUE : start + count;
    }
    final long from = Math.max(start, 1L);
    final long to = Math.min(end, (long) n + 1L);
    if (to <= from)
      return "";
    final int beginIndex = text.offsetByCodePoints(0, (int) (from - 1));
    final int endIndex = text.offsetByCodePoints(beginIndex, (int) (to - from));
    return text.substring(beginIndex, endIndex);
  }

  /** {@code position(needle in haystack)} and {@code strpos}: 1-based, 0 when absent, 1 for an empty needle. */
  public static int position(final String haystack, final String needle) {
    final int index = haystack.indexOf(needle);
    return index < 0 ? 0 : haystack.codePointCount(0, index) + 1;
  }

  /** {@code btrim}, {@code ltrim}, {@code rtrim}: removes the characters of {@code characters} (a space by default). */
  public static String trim(final String text, final String characters, final boolean leading, final boolean trailing) {
    int begin = 0;
    int end = text.length();
    if (leading)
      while (begin < end && characters.indexOf(text.charAt(begin)) >= 0)
        ++begin;
    if (trailing)
      while (end > begin && characters.indexOf(text.charAt(end - 1)) >= 0)
        --end;
    return text.substring(begin, end);
  }

  public static String replace(final String text, final String from, final String to) {
    return from.isEmpty() ? text : text.replace(from, to);
  }

  public static String reverse(final String text) {
    return new StringBuilder(text).reverse().toString();
  }

  /** {@code left(text, n)}: the first n characters, all but the last |n| for a negative n. */
  public static String left(final String text, final int n) {
    final int length = length(text);
    final int count = n >= 0 ? Math.min(n, length) : Math.max(length + n, 0);
    return text.substring(0, text.offsetByCodePoints(0, count));
  }

  /** {@code right(text, n)}: the last n characters, all but the first |n| for a negative n. */
  public static String right(final String text, final int n) {
    final int length = length(text);
    final int count = n >= 0 ? Math.min(n, length) : Math.max(length + n, 0);
    return text.substring(text.offsetByCodePoints(0, length - count));
  }

  /**
   * {@code split_part(text, delimiter, n)}: the n-th field, from the end for a negative n, and the empty string where there is
   * none. With an empty delimiter the whole text is the only field.
   */
  public static String splitPart(final String text, final String delimiter, final int n) {
    if (n == 0)
      throw new PostgreSQLEvaluationException("22023", "field position must not be zero");
    final List<String> fields = new ArrayList<>();
    if (!text.isEmpty()) {
      int begin = 0;
      if (!delimiter.isEmpty())
        for (int at = text.indexOf(delimiter); at >= 0; at = text.indexOf(delimiter, begin)) {
          fields.add(text.substring(begin, at));
          begin = at + delimiter.length();
        }
      fields.add(text.substring(begin));
    }
    final long index = n > 0 ? n - 1L : (long) fields.size() + n;
    return index >= 0 && index < fields.size() ? fields.get((int) index) : "";
  }

  /** {@code lpad} and {@code rpad}: the text cut or filled to {@code length} characters. A longer text keeps its start. */
  public static String pad(final String text, final int length, final String fill, final boolean atStart) {
    if (length <= 0)
      return "";
    final int has = length(text);
    if (has >= length)
      return left(text, length);
    if (fill.isEmpty())
      return text;
    if (length > 250_000_000)
      throw new PostgreSQLEvaluationException("54000", "requested length too large");
    final int missing = length - has;
    final int step = length(fill);
    final StringBuilder padding = new StringBuilder(repeat(fill, missing / step));
    padding.append(left(fill, missing % step));
    return atStart ? padding.append(text).toString() : text + padding;
  }

  /**
   * {@code translate(text, from, to)}: each character of {@code from} becomes the one at its place in {@code to}, and is removed
   * when {@code to} is shorter. The first place of a character counts.
   */
  public static String translate(final String text, final String from, final String to) {
    final int[] source = from.codePoints().toArray();
    final int[] target = to.codePoints().toArray();
    final Map<Integer, Integer> places = new HashMap<>();
    for (int i = 0; i < source.length; i++)
      places.putIfAbsent(source[i], i);
    final StringBuilder out = new StringBuilder(text.length());
    text.codePoints().forEach(c -> {
      final Integer place = places.get(c);
      if (place == null)
        out.appendCodePoint(c);
      else if (place < target.length)
        out.appendCodePoint(target[place]);
    });
    return out.toString();
  }

  /** {@code ascii}: the code point of the first character, 0 for an empty text. */
  public static int ascii(final String text) {
    return text.isEmpty() ? 0 : text.codePointAt(0);
  }

  /** {@code chr}: the character of a code point. */
  public static String chr(final int codePoint) {
    if (codePoint < 0)
      throw new PostgreSQLEvaluationException("22023", "character number must be positive");
    if (codePoint == 0)
      throw new PostgreSQLEvaluationException("54000", "null character not permitted");
    if (codePoint > Character.MAX_CODE_POINT)
      throw new PostgreSQLEvaluationException("54000", "requested character too large for encoding: " + codePoint);
    if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
      throw new PostgreSQLEvaluationException("54000", "requested character not valid for encoding: " + codePoint);
    return Character.toString(codePoint);
  }

  /** {@code md5}: the digest as 32 hexadecimal digits in lower case. */
  public static String md5(final byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
    } catch (final NoSuchAlgorithmException e) {
      throw new IllegalStateException("Every Java runtime has MD5", e);
    }
  }

  public static String repeat(final String text, final int times) {
    if (times <= 0 || text.isEmpty())
      return "";
    if ((long) text.length() * times > 1_000_000_000L)
      throw new PostgreSQLEvaluationException("54000", "requested length too large");
    return text.repeat(times);
  }

  // ---- regular expressions (fork issue #385) ----

  private static final Map<String, String> POSIX_CLASSES = Map.ofEntries(Map.entry("alnum", "\\p{Alnum}"),
      Map.entry("alpha", "\\p{Alpha}"), Map.entry("blank", "\\p{Blank}"), Map.entry("cntrl", "\\p{Cntrl}"),
      Map.entry("digit", "\\p{Digit}"), Map.entry("graph", "\\p{Graph}"), Map.entry("lower", "\\p{Lower}"),
      Map.entry("print", "\\p{Print}"), Map.entry("punct", "\\p{Punct}"), Map.entry("space", "\\p{Space}"),
      Map.entry("upper", "\\p{Upper}"), Map.entry("xdigit", "\\p{XDigit}"), Map.entry("word", "\\w"));

  /** The escapes that PostgreSQL's advanced regular expressions and Java's read alike, outside brackets and in them. */
  private static final String SAME_ESCAPES = "AdDsSwWntrfe";

  /**
   * A regular expression of PostgreSQL (an advanced regular expression, as {@code ~} reads it) as a Java pattern. The forms that
   * differ are translated: {@code .} matches a newline and {@code $} only the end of the text, {@code \m}, {@code \M}, {@code \y},
   * {@code \Y}, {@code \Z}, and {@code \v}, a bracket that starts with {@code ]}, and {@code [} and {@code &} in brackets, which
   * Java reads as operators of classes. A form that Java reads otherwise and that has no translation is refused with
   * {@code 0A000}: collating elements and equivalence classes, embedded options and named groups, possessive quantifiers, the
   * {@code ***} directors, and any other escape of a letter or a digit than the ones above and back references. A pattern that
   * is no regular expression is {@code 2201B}. Letters are folded for {@code ~*} as the {@code C} collation folds them, ASCII only.
   */
  public static Pattern regex(final String pattern, final boolean ignoreCase) {
    if (pattern.startsWith("***"))
      throw notTranslated("the director ***");
    final StringBuilder out = new StringBuilder(pattern.length() + 8);
    final int n = pattern.length();
    int i = 0;
    while (i < n) {
      final char c = pattern.charAt(i);
      if (c == '\\' && i + 1 < n) {
        final char next = pattern.charAt(i + 1);
        switch (next) {
        case 'm' -> out.append("\\b(?=\\w)");
        case 'M' -> out.append("\\b(?<=\\w)");
        case 'y' -> out.append("\\b");
        case 'Y' -> out.append("\\B");
        case 'Z' -> out.append("\\z");
        case 'v' -> out.append("\\x0B");
        default -> out.append(escape(next));
        }
        i += 2;
      } else if (c == '[') {
        i = bracket(pattern, i, out);
      } else if (c == '$') {
        out.append("\\z");
        i++;
      } else if (c == '(' && i + 1 < n && pattern.charAt(i + 1) == '?') {
        final String rest = pattern.substring(i + 2, Math.min(n, i + 4));
        if (!(rest.startsWith(":") || rest.startsWith("=") || rest.startsWith("!") || rest.startsWith("<=") || rest.startsWith("<!")))
          throw notTranslated("(?" + rest);
        out.append("(?");
        i += 2;
      } else if ((c == '*' || c == '+' || c == '?' || c == '}') && i + 1 < n && pattern.charAt(i + 1) == '+') {
        throw notTranslated(c + "+");
      } else {
        out.append(c);
        i++;
      }
    }
    try {
      return Pattern.compile(out.toString(), Pattern.DOTALL | (ignoreCase ? Pattern.CASE_INSENSITIVE : 0));
    } catch (final PatternSyntaxException e) {
      throw new PostgreSQLEvaluationException("2201B", "invalid regular expression: " + e.getDescription());
    }
  }

  /**
   * {@code similar_to_escape(pattern, escape)}: the regular expression of a pattern of {@code SIMILAR TO}, as PostgreSQL 18 writes it
   * (fork issue #852). It matches the whole text, {@code %} is any text, {@code _} any character, and a character that only a regular
   * expression gives a meaning ({@code .}, {@code ^}, {@code $}, a backslash) stands for itself.
   *
   * @param escape one character, or empty for none
   */
  static String similarToRegex(final String pattern, final String escape) {
    if (escape.codePointCount(0, escape.length()) > 1)
      throw new PostgreSQLEvaluationException("22025",
          "invalid escape string. Hint: Escape string must be empty or one character.");
    final int escaping = escape.isEmpty() ? -1 : escape.codePointAt(0);
    final StringBuilder out = new StringBuilder("^(?:");
    int depth = 0;
    // where a bracket expression is: 1 at its start, 2 after its ^, 3 later; a ] ends it only later
    int inBracket = 0;
    int separators = 0;
    boolean escaped = false;
    for (int i = 0; i < pattern.length(); ) {
      final int c = pattern.codePointAt(i);
      i += Character.charCount(c);
      if (escaped) {
        escaped = false;
        // the two escaped quotes that enclose the part that SUBSTRING gives; SIMILAR TO passes over them
        if (c == '"' && depth == 0) {
          if (++separators > 2)
            throw new PostgreSQLEvaluationException("2200C",
                "SQL regular expression may not contain more than two escape-double-quote separators");
          out.append(separators == 1 ? "){1,1}?(" : "){1,1}(?:");
        } else {
          out.append('\\').appendCodePoint(c);
          inBracket = 3;
        }
      } else if (c == escaping)
        escaped = true;
      else if (depth > 0) {
        if (c == '\\')
          out.append('\\');
        out.appendCodePoint(c);
        if (c == ']' && inBracket > 2)
          depth--;
        else if (c == '[')
          depth++;
        inBracket = c == '^' ? inBracket + 1 : 3;
      } else
        switch (c) {
        case '[' -> {
          out.append('[');
          depth = 1;
          inBracket = 1;
        }
        case '%' -> out.append(".*");
        case '_' -> out.append('.');
        case '(' -> out.append("(?:");
        case '\\', '.', '^', '$' -> out.append('\\').append((char) c);
        default -> out.appendCodePoint(c);
        }
    }
    return out.append(")$").toString();
  }

  /** An escape of the character that follows a backslash, the same in both, or refused. */
  private static String escape(final char next) {
    if (SAME_ESCAPES.indexOf(next) >= 0 || next >= '1' && next <= '9' || !Character.isLetterOrDigit(next))
      return "\\" + next;
    throw notTranslated("\\" + next);
  }

  /** The bracket expression that starts at {@code start}, written to {@code out}; the index after it. */
  private static int bracket(final String pattern, final int start, final StringBuilder out) {
    final int n = pattern.length();
    int i = start + 1;
    out.append('[');
    if (i < n && pattern.charAt(i) == '^') {
      out.append('^');
      i++;
    }
    // a ] first is an element in PostgreSQL
    if (i < n && pattern.charAt(i) == ']') {
      out.append("\\]");
      i++;
    }
    while (i < n) {
      final char c = pattern.charAt(i);
      if (c == ']') {
        out.append(']');
        return i + 1;
      }
      if (c == '[' && i + 1 < n && ":.=".indexOf(pattern.charAt(i + 1)) >= 0) {
        final char kind = pattern.charAt(i + 1);
        final int end = pattern.indexOf(kind + "]", i + 2);
        final String name = end < 0 ? null : pattern.substring(i + 2, end);
        if (kind != ':' || name == null || !POSIX_CLASSES.containsKey(name))
          throw notTranslated("[" + kind + (name == null ? "" : name) + kind + "] in brackets");
        out.append(POSIX_CLASSES.get(name));
        i = end + 2;
      } else if (c == '\\' && i + 1 < n) {
        final char next = pattern.charAt(i + 1);
        out.append(next == 'v' ? "\\x0B" : escape(next));
        i += 2;
      } else if (c == '[' || c == '&') {
        out.append('\\').append(c);
        i++;
      } else {
        out.append(c);
        i++;
      }
    }
    throw new PostgreSQLEvaluationException("2201B", "invalid regular expression: brackets [] not balanced");
  }

  /** The flags of {@code regexp_replace} that the language reads: whether all matches are replaced and whether case is folded. */
  public record RegexFlags(boolean global, boolean ignoreCase) {
  }

  /** The flags that PostgreSQL knows and that change how the pattern reads, which the language does not translate. */
  private static final String UNTRANSLATED_FLAGS = "bemnpqwx";

  /**
   * The flags of {@code regexp_replace}: {@code g}, and {@code i} and {@code c}, of which the last decides; {@code s} and
   * {@code t} are what the language does anyway. A letter that PostgreSQL does not know is {@code 22023}, as in PostgreSQL, and
   * one that changes how the pattern reads is refused with {@code 0A000}.
   *
   * @param startHint whether a flag that starts with a digit gets PostgreSQL's hint about a start position
   */
  public static RegexFlags regexFlags(final String flags, final boolean startHint) {
    for (int i = 0; i < flags.length(); i++) {
      final char c = flags.charAt(i);
      if ("cgist".indexOf(c) < 0 && UNTRANSLATED_FLAGS.indexOf(c) < 0)
        throw new PostgreSQLEvaluationException("22023", "invalid regular expression option: \"" + c + "\""
            + (startHint && i == 0 && c >= '0' && c <= '9' ? ". Hint: If you meant to use regexp_replace() with a start parameter,"
            + " cast the fourth argument to integer explicitly." : ""));
    }
    boolean global = false;
    boolean ignoreCase = false;
    for (int i = 0; i < flags.length(); i++) {
      final char c = flags.charAt(i);
      if (UNTRANSLATED_FLAGS.indexOf(c) >= 0)
        throw PostgreSQLEvaluationException.unsupported("The regular expression flag " + c + " is not supported by the postgresql"
            + " language, which takes the flags g, i, and c. Write the pattern without the flag: in place of x, without white space"
            + " and comments; in place of n, with [^\\n] in place of a dot; in place of q, with a backslash before each special"
            + " character");
      if (c == 'g')
        global = true;
      else if (c == 'i')
        ignoreCase = true;
      else if (c == 'c')
        ignoreCase = false;
    }
    return new RegexFlags(global, ignoreCase);
  }

  /**
   * {@code regexp_replace}: the text with the {@code n}th match of the pattern at or after the character {@code start} (from 1)
   * replaced, or every match when {@code n} is 0. After a match of no characters the search goes on one character later, as in
   * PostgreSQL. The replacement reads {@code \1} to {@code \9} as the groups (empty when the group took no part or does not
   * exist), {@code \&} as the match, and {@code \\} as one backslash; any other backslash, and a {@code $}, is a character.
   */
  public static String regexpReplace(final String source, final Pattern pattern, final String replacement, final int start,
      final int n) {
    final int length = source.length();
    if (start - 1 > source.codePointCount(0, length))
      return source;
    int from = source.offsetByCodePoints(0, start - 1);
    final Matcher matcher = pattern.matcher(source);
    StringBuilder out = null;
    int copied = 0;
    int found = 0;
    while (from <= length && matcher.find(from)) {
      found++;
      if (n == 0 || found == n) {
        if (out == null)
          out = new StringBuilder(length + 16);
        out.append(source, copied, matcher.start());
        appendReplacement(out, replacement, matcher, source);
        copied = matcher.end();
        if (n != 0)
          break;
      }
      final int end = matcher.end();
      from = end > matcher.start() ? end : end < length ? source.offsetByCodePoints(end, 1) : length + 1;
    }
    if (out == null)
      return source;
    return out.append(source, copied, length).toString();
  }

  private static void appendReplacement(final StringBuilder out, final String replacement, final Matcher matcher,
      final String source) {
    final int n = replacement.length();
    for (int i = 0; i < n; i++) {
      final char c = replacement.charAt(i);
      if (c != '\\' || i + 1 == n) {
        out.append(c);
        continue;
      }
      final char next = replacement.charAt(i + 1);
      if (next >= '1' && next <= '9' || next == '&') {
        final int group = next == '&' ? 0 : next - '0';
        if (group <= matcher.groupCount() && matcher.start(group) >= 0)
          out.append(source, matcher.start(group), matcher.end(group));
        i++;
      } else if (next == '\\') {
        out.append('\\');
        i++;
      } else
        out.append('\\');
    }
  }

  private static PostgreSQLEvaluationException notTranslated(final String form) {
    return PostgreSQLEvaluationException.unsupported("The regular expression form " + form + " is not supported by the postgresql"
        + " language, because Java reads it differently. Write the pattern without it, or match with LIKE or ILIKE");
  }
}

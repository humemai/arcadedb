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
package com.arcadedb.e2e.pgparity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The query that PostgreSQL answers when rows which tie in a sort keep the order of the input (fork issue #635). Its own sort
 * keeps no such order, and the functions of a window and {@code DISTINCT ON} read it, so another engine can give other values
 * without a fault. When the side under test gives the answer of this query, only the order of the tied rows differs. A statement
 * of another shape than the ones below has no such query, and its verdict stays what it was.
 */
final class RegressTies {
  private static final String      ROW        = "pgregress_row";
  private static final Set<String> AFTER_FROM = Set.of("where", "window", "order", "limit", "offset", "fetch", "for");
  private static final Set<String> FRAME      = Set.of("rows", "range", "groups");
  private static final Set<String> NOT_PLAIN  = Set.of("order", "limit", "offset", "fetch", "for", "union", "intersect", "except");

  private RegressTies() {
  }

  /**
   * @param labels the columns of the answer of PostgreSQL
   * @param peek   the answer of another query on the same data, {@code null} when it is refused
   *
   * @return the statement with the ties in the order of the input, {@code null} when it cannot be written that way
   */
  static String inputOrder(final String sql, final List<RegressSql.Token> tokens, final List<String> labels,
      final Function<String, RegressSubject.Answer> peek) {
    // a second run would give the next value of a sequence
    if (tokens.stream().anyMatch(token -> token.is("nextval") || token.is("setval")))
      return null;
    final String first = RegressSql.firstWord(tokens);
    if (!first.equals("select") && !first.equals("with"))
      return null;
    if (tokens.size() > 4 && tokens.get(0).is("select") && tokens.get(1).is("distinct") && tokens.get(2).is("on"))
      return distinctOn(sql, tokens, labels);
    return window(sql, tokens, peek);
  }

  /** {@code SELECT DISTINCT ON (columns of the answer) ...} without an order of its own: the first row of each group is kept. */
  private static String distinctOn(final String sql, final List<RegressSql.Token> tokens, final List<String> labels) {
    if (tokens.stream().anyMatch(token -> token.depth() == 0 && token.type() == RegressSql.Type.WORD
        && NOT_PLAIN.contains(token.name())))
      return null;
    final int close = closing(tokens, 3);
    if (close < 0 || !unique(labels))
      return null;
    final List<String> keys = new ArrayList<>();
    for (int i = 4; i < close; i++) {
      final String name = tokens.get(i).name();
      if ((i - 4) % 2 == 1 ? !tokens.get(i).isSymbol(",") : name == null || !labels.contains(name))
        return null;
      if (name != null)
        keys.add(quoted(name));
    }
    final int last = tokens.get(tokens.size() - 1).isSymbol(";") ? tokens.size() - 2 : tokens.size() - 1;
    if (keys.isEmpty() || last <= close)
      return null;
    final String by = String.join(", ", keys);
    return "SELECT DISTINCT ON (" + by + ") " + list(labels) + " FROM (SELECT *, row_number() OVER () AS " + ROW + " FROM (SELECT "
        + sql.substring(tokens.get(close + 1).start(), tokens.get(last).end()) + ") AS pgregress_all) AS pgregress_numbered ORDER BY "
        + by + ", " + ROW;
  }

  /** A query whose first window with a sort reads one item of {@code FROM}: the item comes sorted for that window. */
  private static String window(final String sql, final List<RegressSql.Token> tokens,
      final Function<String, RegressSubject.Answer> peek) {
    for (int i = 0; i + 1 < tokens.size(); i++) {
      final boolean over = tokens.get(i).is("over") && tokens.get(i + 1).isSymbol("(");
      final boolean named = tokens.get(i).is("window") && i + 3 < tokens.size() && tokens.get(i + 2).is("as")
          && tokens.get(i + 3).isSymbol("(");
      if (!over && !named)
        continue;
      final String keys = keys(sql, tokens, over ? i + 1 : i + 3);
      if (keys != null)
        return sorted(sql, tokens, from(tokens, i, over ? 1 : -1), keys, peek);
    }
    return null;
  }

  /** What the window of the parentheses that open at {@code open} sorts by, {@code null} for nothing or for what is not read here. */
  private static String keys(final String sql, final List<RegressSql.Token> tokens, final int open) {
    final int close = closing(tokens, open);
    final int depth = tokens.get(open).depth() + 1;
    final List<String> parts = new ArrayList<>();
    int i = open + 1;
    while (i + 2 < close && (tokens.get(i).is("partition") || tokens.get(i).is("order")) && tokens.get(i + 1).is("by")) {
      final int start = i + 2;
      i = start;
      while (i < close && !(tokens.get(i).depth() == depth && tokens.get(i).type() == RegressSql.Type.WORD
          && (tokens.get(i).is("order") || FRAME.contains(tokens.get(i).name()))))
        i++;
      if (i == start)
        return null;
      parts.add(sql.substring(tokens.get(start).start(), tokens.get(i - 1).end()));
      // a number is a constant in a window, and the position of a column in the ORDER BY of a query
      for (int j = start; j < i; j++)
        if (tokens.get(j).type() == RegressSql.Type.NUMBER && (j == start || tokens.get(j - 1).isSymbol(",")))
          return null;
    }
    return parts.isEmpty() ? null : String.join(", ", parts);
  }

  /** The {@code FROM} of the query that holds the token at {@code at}, {@code -1} when it is not found in that direction. */
  private static int from(final List<RegressSql.Token> tokens, final int at, final int step) {
    final int depth = tokens.get(at).depth();
    for (int i = at + step; i >= 0 && i < tokens.size() && tokens.get(i).depth() >= depth; i += step)
      if (tokens.get(i).depth() == depth) {
        // the parenthesis of the query itself, and the start of another part of a set operation
        if (tokens.get(i).is("union") || tokens.get(i).is("intersect") || tokens.get(i).is("except"))
          return -1;
        if (tokens.get(i).is("from") && !tokens.get(i - 1).is("distinct"))
          return i;
      }
    return -1;
  }

  /** The statement with the one item after {@code from} sorted by {@code keys} and then by its own order. */
  private static String sorted(final String sql, final List<RegressSql.Token> tokens, final int from, final String keys,
      final Function<String, RegressSubject.Answer> peek) {
    if (from < 0 || from + 1 >= tokens.size())
      return null;
    final int depth = tokens.get(from).depth();
    int i = from + 1;
    RegressSql.Token alias = null;
    if (!tokens.get(i).isSymbol("(")) {
      if (tokens.get(i).name() == null || tokens.get(i).is("only") || tokens.get(i).is("lateral"))
        return null;
      while (i + 2 < tokens.size() && tokens.get(i + 1).isSymbol(".") && tokens.get(i + 2).name() != null)
        i += 2;
      alias = tokens.get(i);
      if (i + 1 < tokens.size() && tokens.get(i + 1).isSymbol("("))
        i++;
    }
    if (tokens.get(i).isSymbol("("))
      i = closing(tokens, i);
    if (i < 0)
      return null;
    i++;
    if (i < tokens.size() && tokens.get(i).is("as"))
      i++;
    if (i < tokens.size() && tokens.get(i).depth() == depth && tokens.get(i).name() != null
        && !(tokens.get(i).type() == RegressSql.Type.WORD && AFTER_FROM.contains(tokens.get(i).name()))) {
      alias = tokens.get(i++);
      if (i < tokens.size() && tokens.get(i).isSymbol("(")) {
        i = closing(tokens, i) + 1;
        if (i == 0)
          return null;
      }
    }
    // a join, a list of items, or a GROUP BY: the rows of the window are not those of the one item
    if (alias == null || i < tokens.size() && tokens.get(i).depth() == depth && !tokens.get(i).isSymbol(";")
        && !tokens.get(i).isSymbol(")") && !(tokens.get(i).type() == RegressSql.Type.WORD && AFTER_FROM.contains(tokens.get(i).name())))
      return null;
    for (int j = i; j < tokens.size() && tokens.get(j).depth() >= depth; j++)
      if (tokens.get(j).depth() == depth && (tokens.get(j).is("group") || tokens.get(j).is("having")))
        return null;
    final int start = tokens.get(from + 1).start();
    final int end = tokens.get(i - 1).end();
    final String item = sql.substring(start, end);
    final RegressSubject.Answer empty = peek.apply("SELECT * FROM " + item + " LIMIT 0");
    if (empty == null || empty.columns() == null || !unique(empty.columns()))
      return null;
    final String name = sql.substring(alias.start(), alias.end());
    return sql.substring(0, start) + "(SELECT " + list(empty.columns()) + " FROM (SELECT *, row_number() OVER () AS " + ROW + " FROM "
        + item + ") AS " + name + " ORDER BY " + keys + ", " + ROW + ") AS " + name + sql.substring(end);
  }

  /** The place of the parenthesis that closes the one at {@code open}, {@code -1} when there is none. */
  private static int closing(final List<RegressSql.Token> tokens, final int open) {
    if (!tokens.get(open).isSymbol("("))
      return -1;
    for (int i = open + 1; i < tokens.size(); i++)
      if (tokens.get(i).depth() == tokens.get(open).depth())
        return i;
    return -1;
  }

  private static boolean unique(final List<String> labels) {
    return !labels.isEmpty() && labels.stream().allMatch(label -> Collections.frequency(labels, label) == 1);
  }

  private static String list(final List<String> labels) {
    return labels.stream().map(RegressTies::quoted).collect(Collectors.joining(", "));
  }

  private static String quoted(final String name) {
    return '"' + name.replace("\"", "\"\"") + '"';
  }
}

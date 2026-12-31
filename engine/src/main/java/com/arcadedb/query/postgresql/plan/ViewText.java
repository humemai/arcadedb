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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.database.Database;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SelectItem;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.grammar.PostgreSQLLexer;
import com.arcadedb.query.postgresql.parser.StatementParser;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.Token;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * The text that a view keeps. A view has the columns that it was made with, and they are read from its query by position. So a
 * {@code *} over a table whose columns may move, when a type gets a property, is written as the columns it stands for when the view
 * is made, as PostgreSQL does for every {@code *} (fork issue #1080). The rest of the text stays as written, and so does a
 * {@code *} whose columns cannot be named one by one.
 */
final class ViewText {
  private ViewText() {
  }

  static String withColumnsForStars(final Database database, final RelationalCatalog catalog, final String query) {
    // most views have no * to plan for
    if (query.indexOf('*') < 0)
      return query;
    final SelectPlanner planner = new SelectPlanner(database, catalog, Parameters.NONE);
    final Map<SelectItem.Star, List<Expression.ColumnRef>> stars = planner.recordStars();
    final List<String> columns = columns(planner, query);
    if (stars.isEmpty())
      return query;
    final StringBuilder text = new StringBuilder(query);
    // from the last to the first, so that the positions before one stay as they are
    stars.entrySet().stream()
        .sorted(Comparator.comparingInt((Map.Entry<SelectItem.Star, List<Expression.ColumnRef>> each) -> each.getKey().position()
            .offset()).reversed())
        .forEach(each -> {
          // the parser counts code points, a String counts chars
          final int from = query.offsetByCodePoints(0, each.getKey().position().offset());
          final int star = starFrom(query, from);
          if (star >= 0 && !each.getValue().isEmpty())
            text.replace(from, star + 1, spaced(text, from, star + 1,
                String.join(", ", each.getValue().stream().map(ViewText::written).toList())));
        });
    final String written = text.toString();
    try {
      // the text stays as written when the new one does not plan to the same columns
      return columns.equals(columns(new SelectPlanner(database, catalog, Parameters.NONE), written)) ? written : query;
    } catch (final RuntimeException e) {
      return query;
    }
  }

  /** The columns with a space where the text around the {@code *} has none, as {@code SELECT*FROM t} has. */
  private static String spaced(final StringBuilder text, final int from, final int to, final String columns) {
    return (from == 0 || Character.isWhitespace(text.charAt(from - 1)) ? "" : " ") + columns
        + (to == text.length() || Character.isWhitespace(text.charAt(to)) || text.charAt(to) == ',' ? "" : " ");
  }

  private static List<String> columns(final SelectPlanner planner, final String query) {
    final List<String> columns = new ArrayList<>();
    planner.planQuery(StatementParser.parse(query)).columns().forEach(column -> columns.add(column.name() + " " + column.typeName()));
    return columns;
  }

  private static String written(final Expression.ColumnRef reference) {
    final List<String> parts = new ArrayList<>();
    for (final Name qualifier : reference.qualifier())
      if (!qualifier.value().isEmpty())
        parts.add(quoted(qualifier));
    parts.add(quoted(reference.column()));
    return String.join(".", parts);
  }

  private static String quoted(final Name name) {
    return '"' + name.value().replace("\"", "\"\"") + '"';
  }

  /**
   * Where the {@code *} is that ends {@code *} or {@code relation.*}, which begins at {@code from}; -1 when there is none. The
   * lexer of the language reads it, so that a {@code *} in a comment or in a quoted name is not it.
   */
  private static int starFrom(final String text, final int from) {
    final String rest = text.substring(from);
    final PostgreSQLLexer lexer = new PostgreSQLLexer(CharStreams.fromString(rest));
    for (Token token = lexer.nextToken(); token.getType() != Token.EOF; token = lexer.nextToken())
      if ("*".equals(token.getText()))
        return from + rest.offsetByCodePoints(0, token.getStartIndex());
    return -1;
  }
}

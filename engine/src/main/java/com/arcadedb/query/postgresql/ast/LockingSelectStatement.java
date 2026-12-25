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
package com.arcadedb.query.postgresql.ast;

import com.arcadedb.query.postgresql.AdvisoryLocks.RowMode;
import com.arcadedb.query.postgresql.AdvisoryLocks.RowWait;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * A {@code SELECT} with a locking clause (fork issue #854). A statement of its own and not a flag of {@link SelectStatement}: whatever
 * rewrites or copies a query would drop a flag without a word, and a lock that is accepted and not taken is a wrong answer.
 *
 * @param position where the first locking clause starts
 */
public record LockingSelectStatement(SourcePosition position, SelectStatement query, List<Clause> clauses) implements Statement {
  public LockingSelectStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(query, "query");
    clauses = List.copyOf(clauses);
  }

  /**
   * One locking clause.
   *
   * @param tables the names after {@code OF}, empty for a clause of every table of {@code FROM}
   */
  public record Clause(RowMode mode, RowWait held, List<Name> tables) {
    public Clause {
      Objects.requireNonNull(mode, "mode");
      Objects.requireNonNull(held, "held");
      tables = List.copyOf(tables);
    }
  }

  /**
   * The queries of a statement that may have a locking clause: each of them runs once for the statement, before anything reads its rows.
   * They are the statement itself, the queries of its {@code WITH}, and in the {@code WHERE} of an {@code UPDATE} or {@code DELETE} of
   * one table a subquery that a term {@code x = (SELECT ...)}, {@code x IN (SELECT ...)}, or {@code x = ANY (ARRAY(SELECT ...))} compares
   * with, which every row has to pass.
   */
  public static List<Statement> placesIn(final Statement statement) {
    final List<Statement> places = new ArrayList<>();
    switch (statement) {
    case LockingSelectStatement locking -> places.add(locking);
    case ExplainStatement explain -> places.addAll(placesIn(explain.select()));
    case ExplainWriteStatement explain -> places.addAll(placesIn(explain.statement()));
    case WithStatement with when !with.recursive() -> with.ctes().forEach(cte -> places.add(cte.query()));
    case WithWriteStatement with when !with.recursive() -> with.ctes().forEach(cte -> places.add(cte.query()));
    case UpdateStatement update when update.from().isEmpty() -> compared(update.where(), places);
    case DeleteStatement delete when delete.using().isEmpty() -> compared(delete.where(), places);
    default -> {
    }
    }
    return places;
  }

  private static void compared(final Expression where, final List<Statement> places) {
    if (where instanceof Expression.BinaryOp and && and.operator() == Expression.BinaryOperator.AND) {
      compared(and.left(), places);
      compared(and.right(), places);
    } else if (where instanceof Expression.BinaryOp equal && equal.operator() == Expression.BinaryOperator.EQUAL) {
      for (final Expression side : List.of(equal.left(), equal.right()))
        if (side instanceof Expression.ScalarSubquery subquery && !subquery.array())
          places.add(subquery.query());
    } else if (where instanceof Expression.InSubquery in && !in.negated() && in.comparison() == null)
      places.add(in.query());
    else if (where instanceof Expression.Quantified any && !any.all() && any.operator() == Expression.BinaryOperator.EQUAL) {
      // a cast of the array, as in ANY (ARRAY(SELECT ...)::int[]), changes nothing of how often the query runs
      Expression array = any.array();
      while (array instanceof Expression.Cast cast)
        array = cast.operand();
      if (array instanceof Expression.ScalarSubquery subquery && subquery.array())
        places.add(subquery.query());
    }
  }

  /** The clauses as they are written. */
  public String text() {
    return clauses.stream().map(clause -> clause.mode().clause() + (clause.tables().isEmpty() ? ""
        : clause.tables().stream().map(AstPrinter::print).collect(Collectors.joining(", ", " OF ", ""))) + clause.held().clause())
        .collect(Collectors.joining(" "));
  }
}

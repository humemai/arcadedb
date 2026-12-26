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
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;

import java.util.List;
import java.util.function.Consumer;

/**
 * A planned query of any shape: a {@link SelectPlan}, or a set operation over two other plans. {@link #execute} answers the
 * statement; {@link #rows} gives the same rows as arrays, for the plan that reads them: a derived table, a common table
 * expression or a set operation.
 */
public interface QueryPlan {
  /** The name and the type name of every column of the answer. */
  List<PostgreSQLResultSet.Column> columns();

  /** The lines of the plan, the way the source reads first. */
  List<String> steps();

  /** The warnings of the plan: one sentence for each join that no edge, link or index supports. */
  List<String> warnings();

  PostgreSQLResultSet execute(Database database);

  /**
   * The {@code LIMIT} of the query itself, not one of a query inside it, as the run that has given the rows evaluated it; -1 when
   * it has none, or {@code LIMIT ALL} or {@code NULL}.
   */
  default long statementLimit() {
    return -1;
  }

  /** The most rows that the query can give, as its {@code LIMIT} says before it runs; -1 when nothing says it. */
  default long mostRows() {
    return -1;
  }

  /**
   * The type of every column as the evaluator computes with it. A plan that is an operand of a set operation keeps the type
   * {@code unknown} of a column that is only a string literal or {@code NULL}, so that the set operation can resolve it with
   * the other operand, as PostgreSQL does; every other plan has resolved it to {@code text}.
   */
  List<PgType> outputTypes();

  /**
   * Whether output column {@code index}, counted from 0, is a column of record ids of the query, so that a query that reads
   * this one as a derived table or as a {@code WITH} query knows it too (fork issue #240).
   */
  boolean holdsRecordIds(int index);

  /**
   * The place that reads output column {@code index}, counted from 0, converts it to {@code type}: a parameter of a described
   * statement that is that whole column, and has no type yet, takes it.
   *
   * @param typeName the name of the type, which says what an array holds ({@code _text})
   */
  void inferParameter(int index, PgType type, String typeName);

  /** The string literal that is output column {@code index}, counted from 0, {@code null} when the column is none. */
  default String literal(final int index) {
    return null;
  }

  /** Gives the column that {@link #literal} answers for the type it is read in, and its value of that type. */
  default void typeLiteral(final int index, final PgType type, final Object value) {
    throw new IllegalStateException("No literal to type in column " + index);
  }

  /**
   * The rows of the answer, each as wide as {@link #columns()}. The rows that stay in memory are charged to the memory, which stops
   * the statement with SQLSTATE {@code 53200} when the cap is over.
   */
  List<Object[]> rows(BuildMemory memory);

  /**
   * Whether {@link #forEachRow} gives the rows one at a time and itself limits what it keeps, in memory and in temporary files:
   * not so for a query that keeps all of its rows in a list (a recursive query, and one with a window that may not write files).
   */
  default boolean streams() {
    return false;
  }

  /**
   * The rows of {@link #rows}, one at a time. The caller keeps them and limits what it keeps.
   *
   * @param memory as for {@link #rows}, for a plan that does not stream. One that is {@link BuildMemory#goingOn} says that the rows are
   *               the answer of the statement: the steps that keep rows for it alone then go on in memory too where they cannot write
   */
  default void forEachRow(final BuildMemory memory, final Consumer<Object[]> sink) {
    rows(memory).forEach(sink);
  }
}

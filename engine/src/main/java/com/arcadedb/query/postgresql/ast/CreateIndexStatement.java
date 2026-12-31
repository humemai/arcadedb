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

import java.util.List;
import java.util.Objects;

/**
 * {@code CREATE [UNIQUE] INDEX [CONCURRENTLY] [[IF NOT EXISTS] name] ON [ONLY] table [USING method]
 * (column [operator_class] [ASC | DESC], ...) [INCLUDE (column, ...)] [WITH (parameter = number, ...)] [WHERE condition]}: {@code IndexStmt} of
 * {@code gram.y} over plain columns (fork issues #125 and #380). Everything else a {@code CREATE INDEX} can say is refused with
 * SQLSTATE 0A000 before a tree exists.
 *
 * @param position      where the statement starts
 * @param unique        whether the index is a unique one
 * @param concurrently  whether the statement says {@code CONCURRENTLY}
 * @param ifNotExists   whether an index of that name makes the statement do nothing; the statement then names it
 * @param name          the name of the index, {@code null} when the statement gives none
 * @param table         the name of the table: one part, or schema and name
 * @param method        the name after {@code USING}, {@code null} when there is none
 * @param elements      the columns of the index in order
 * @param included      the columns of {@code INCLUDE}, which have no effect (fork issue #966)
 * @param parameters    the parameters after {@code WITH} of an {@code hnsw} index, in order
 * @param predicate     the condition after {@code WHERE}, {@code null} when there is none
 * @param predicateText the text of that condition as it was written, {@code null} when there is none
 */
public record CreateIndexStatement(SourcePosition position, boolean unique, boolean concurrently, boolean ifNotExists, Name name,
    List<Name> table, Name method, List<Element> elements, List<Name> included, List<Parameter> parameters, Expression predicate,
    String predicateText) implements Statement {
  public CreateIndexStatement {
    Objects.requireNonNull(position, "position");
    table = List.copyOf(table);
    elements = List.copyOf(elements);
    included = List.copyOf(included);
    parameters = List.copyOf(parameters);
  }

  /** The order of a column, as written: {@code ASC} and {@code DESC} are written ones. */
  public enum Order {
    DEFAULT, ASC, DESC
  }

  /**
   * {@code index_elem} of {@code gram.y} over a column.
   *
   * @param collation     the {@code COLLATE} clause of the column, {@code null} when there is none
   * @param operatorClass the name of the operator class, {@code null} when there is none
   * @param order         the order written after the column
   */
  public record Element(SourcePosition position, Name column, Expression.UnaryOperator collation, Name operatorClass, Order order)
      implements Node {
    public Element {
      Objects.requireNonNull(order, "order");
    }
  }

  /**
   * One parameter of {@code WITH}.
   *
   * @param value the integer written after the {@code =}
   */
  public record Parameter(SourcePosition position, Name name, long value) implements Node {
  }
}

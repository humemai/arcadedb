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

import com.arcadedb.query.postgresql.ast.AlterOwnerStatement;
import com.arcadedb.query.postgresql.ast.AlterSequenceStatement;
import com.arcadedb.query.postgresql.ast.AlterTableStatement;
import com.arcadedb.query.postgresql.ast.AlterTypeStatement;
import com.arcadedb.query.postgresql.ast.CommentStatement;
import com.arcadedb.query.postgresql.ast.CreateIndexStatement;
import com.arcadedb.query.postgresql.ast.CreateSequenceStatement;
import com.arcadedb.query.postgresql.ast.CreateTableAsStatement;
import com.arcadedb.query.postgresql.ast.CreateTableStatement;
import com.arcadedb.query.postgresql.ast.CreateTypeStatement;
import com.arcadedb.query.postgresql.ast.CreateViewStatement;
import com.arcadedb.query.postgresql.ast.DeleteStatement;
import com.arcadedb.query.postgresql.ast.DropStatement;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.InsertStatement;
import com.arcadedb.query.postgresql.ast.MergeStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.Node;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.ast.UpdateStatement;
import com.arcadedb.query.postgresql.ast.WithStatement;
import com.arcadedb.query.postgresql.ast.WithWriteStatement;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.RegClass;

import java.lang.reflect.RecordComponent;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Refuses the names without a schema of a statement whose {@code search_path} leaves out the schema of the tables, as PostgreSQL
 * does (fork issue #720): there is no relation of such a name, and no schema to create one in. Only the text of the client is
 * looked at: the query of a view, and a default or a check of a table, name what they named when they were made. A name that the
 * query of a new view holds in a string is looked up as the view is made (fork issue #840).
 */
final class UnqualifiedNames {
  private final Predicate<String> relation;
  private final Predicate<String> enumType;
  private final Set<String>       ctes = new HashSet<>();
  /** whether the statement is also checked for the leader of a replica, see {@link #requireSchemaInStrings} */
  private boolean                 forOtherNode;
  /** whether the walk is in the query of a view that is being made */
  private boolean                 inNewView;

  private UnqualifiedNames(final Predicate<String> relation, final Predicate<String> enumType) {
    this.relation = relation;
    this.enumType = enumType;
  }

  /**
   * Refuses a statement that names something without a schema.
   *
   * @return the statement to run: with {@code IF EXISTS} what such a name stands for is not there, so it is left out of what the
   * statement does, as PostgreSQL skips it with a notice
   *
   * @param relation whether the schema of the tables has a relation of this name, which tells one that starts with {@code pg_} from
   *                 a relation of {@code pg_catalog}, a schema that is searched whatever the path says
   * @param enumType whether the name is one of an enum type, the types of the schema of the tables
   */
  static Statement resolve(final Statement statement, final Predicate<String> relation, final Predicate<String> enumType) {
    final Statement left = withoutMissing(statement);
    new UnqualifiedNames(relation, enumType).walk(left);
    return left;
  }

  /** The functions whose first argument names a relation. */
  private static final Set<String> NAMING_FUNCTIONS = Set.of("nextval", "currval", "setval", "pg_get_serial_sequence");

  /** The functions whose answer is another one under another {@code search_path}. */
  private static final Set<String> PATH_FUNCTIONS = Set.of("current_schema", "current_schemas", "to_regclass");

  /**
   * For a statement that goes to another node, which reads it without the {@code search_path}: the name a sequence function looks
   * up has to be written in the statement with its schema, and nothing may answer by the path, such as {@code current_schema()}
   * or a printed {@code regclass}.
   *
   * @throws PostgreSQLFeatureNotSupportedException otherwise
   */
  static void requireSchemaInStrings(final Statement statement, final Predicate<String> relation,
      final Predicate<String> enumType) {
    final UnqualifiedNames names = new UnqualifiedNames(relation, enumType);
    names.forOtherNode = true;
    names.walk(statement);
  }

  /** Whether {@code IF EXISTS} left nothing of a statement that {@link #resolve} answered. */
  static boolean doesNothing(final Statement statement) {
    return statement instanceof DropStatement drop && drop.names().isEmpty()
        || statement instanceof AlterTableStatement alter && alter.skipped()
        || statement instanceof AlterSequenceStatement sequence && sequence.skipped()
        || statement instanceof AlterOwnerStatement owner && owner.skipped();
  }

  private static Statement withoutMissing(final Statement statement) {
    if (statement instanceof DropStatement drop && drop.ifExists() && drop.names().stream().anyMatch(name -> name.size() == 1))
      return new DropStatement(drop.position(), drop.kind(), true, drop.names().stream().filter(name -> name.size() != 1).toList(),
          drop.cascade());
    if (statement instanceof AlterTableStatement alter && alter.ifExists() && alter.table().size() == 1)
      return new AlterTableStatement(alter.position(), alter.table(), true, alter.actions(), true);
    if (statement instanceof AlterSequenceStatement alter && alter.ifExists() && alter.name().size() == 1)
      return new AlterSequenceStatement(alter.position(), true, alter.name(), alter.rename(), alter.ownedBy(), alter.options(), true);
    if (statement instanceof AlterOwnerStatement alter && alter.ifExists() && alter.name().size() == 1)
      return new AlterOwnerStatement(alter.position(), alter.kind(), true, alter.name(), alter.owner(), true);
    return statement;
  }

  private void walk(final Object node) {
    switch (node) {
    case null -> {
    }
    case List<?> list -> list.forEach(this::walk);
    case TableReference.Table table -> {
      if (table.name().size() != 1 || !ctes.contains(table.name().get(0).value()))
        existing(table.name());
    }
    // the target of a write is a table, never an item of a WITH
    case InsertStatement insert -> {
      existing(insert.table().name());
      components(insert, insert.table());
    }
    case UpdateStatement update -> {
      existing(update.table().name());
      components(update, update.table());
    }
    case DeleteStatement delete -> {
      existing(delete.table().name());
      components(delete, delete.table());
    }
    case MergeStatement merge -> {
      existing(merge.table().name());
      components(merge, merge.table());
    }
    case WithStatement with -> with(with.ctes(), with.recursive(), with.body());
    case WithWriteStatement with -> with(with.ctes(), with.recursive(), with.write());
    case CreateTableStatement create -> {
      created(create.table());
      components(create, null);
    }
    case CreateTableAsStatement create -> {
      created(create.table());
      components(create, null);
    }
    case CreateViewStatement create -> {
      created(create.name());
      inNewView = true;
      components(create, null);
      inNewView = false;
    }
    case CreateSequenceStatement create -> created(create.name());
    case CreateTypeStatement create -> created(create.name());
    case CreateIndexStatement create -> {
      existing(create.table());
      components(create, null);
    }
    // with IF EXISTS a name without a schema has been marked as skipped by withoutMissing, and the actions of a skipped table name nothing
    case AlterTableStatement alter -> {
      if (!alter.ifExists())
        existing(alter.table());
      if (!alter.skipped())
        components(alter, null);
    }
    case AlterSequenceStatement alter -> {
      if (!alter.ifExists())
        existing(alter.name());
      if (!alter.skipped() && alter.ownedBy() != null && alter.ownedBy().size() > 1)
        existing(alter.ownedBy().subList(0, alter.ownedBy().size() - 1));
    }
    case AlterOwnerStatement alter -> {
      if (alter.kind() == DropStatement.Kind.TYPE && alter.name().size() == 1)
        throw noObject("type", alter.name());
      if (!alter.ifExists())
        existing(alter.name());
    }
    case AlterTypeStatement alter -> {
      if (alter.name().size() == 1)
        throw noObject("type", alter.name());
    }
    // the last part of the name of a column is the column
    case CommentStatement comment -> existing(comment.kind() == CommentStatement.Kind.COLUMN
        ? comment.name().subList(0, comment.name().size() - 1) : comment.name());
    case DropStatement drop -> drop.names().forEach(name -> dropped(drop.kind(), name));
    case CreateTableStatement.Reference reference -> existing(reference.table());
    // the built-in types are of pg_catalog, an enum type is of the schema of the tables
    case TypeName type -> {
      if (type.name().size() == 1 && enumType.test(type.name().get(0)))
        throw new PostgreSQLEvaluationException("42704",
            "type \"" + type.name().get(0) + (type.arrayDimensions() > 0 ? "[]" : "") + "\" does not exist");
      components(type, null);
    }
    case Expression.FunctionCall call when inNewView && !forOtherNode && !call.args().isEmpty()
        && NAMING_FUNCTIONS.contains(call.name().getLast().value())
        // its arguments are texts, which it looks up when it runs
        && !"pg_get_serial_sequence".equals(call.name().getLast().value()) -> {
      lookedUp(call.args().getFirst());
      walk(call.args());
    }
    case Expression.Cast cast when inNewView && !forOtherNode && isRegclass(cast) -> {
      lookedUp(cast.operand());
      components(cast, null);
    }
    case Expression.FunctionCall call when forOtherNode && !call.args().isEmpty()
        && NAMING_FUNCTIONS.contains(call.name().getLast().value()) -> {
      namedInStatement(call.args().getFirst());
      walk(call.args().subList(1, call.args().size()));
    }
    case Expression.FunctionCall call when forOtherNode && PATH_FUNCTIONS.contains(call.name().getLast().value()) ->
        throw answersByPath(call.name().getLast().value() + "()");
    case Expression.Cast cast when forOtherNode && isRegclass(cast) -> throw answersByPath("a cast to regclass");
    case Record record -> components(record, null);
    default -> {
    }
    }
  }

  /** Refuses a relation that a string names without a schema, which PostgreSQL does not find as it makes the view. */
  private void lookedUp(final Expression argument) {
    // digits and "-" are an OID, not a name
    if (argument instanceof Expression.StringLiteral string && !"-".equals(string.value())
        && !string.value().chars().allMatch(c -> c >= '0' && c <= '9')) {
      final String name = RegClass.unqualifiedName(string.value());
      if (name != null && (!name.startsWith("pg_") || relation.test(name)))
        throw new PostgreSQLUndefinedTableException(name);
    }
  }

  /** What a sequence function looks up: a cast to {@code regclass} there is read and not printed. */
  private void namedInStatement(final Expression argument) {
    switch (argument) {
    case Expression.StringLiteral string when RegClass.isQualified(string.value()) -> {
    }
    case Expression.Cast cast -> namedInStatement(cast.operand());
    // it answers a name with its schema, and its own argument is looked at
    case Expression.FunctionCall call when "pg_get_serial_sequence".equals(call.name().getLast().value()) -> walk(call);
    default -> throw new PostgreSQLFeatureNotSupportedException("A replica of a high availability cluster cannot send the leader"
        + " a statement that looks up a name which is not written in it with its schema",
        "Write the name in the statement, with its schema, as in nextval('public.s')");
    }
  }

  private static boolean isRegclass(final Expression.Cast cast) {
    return "regclass".equalsIgnoreCase(cast.type().name().getLast());
  }

  private static PostgreSQLFeatureNotSupportedException answersByPath(final String what) {
    return new PostgreSQLFeatureNotSupportedException("A replica of a high availability cluster cannot send the leader a"
        + " statement with " + what + ", which answers by the search_path", "Write the value itself, or connect to the leader");
  }

  private void components(final Object node, final Object skip) {
    for (final RecordComponent component : node.getClass().getRecordComponents())
      try {
        final Object value = component.getAccessor().invoke(node);
        if (value != skip || skip == null)
          walk(value);
      } catch (final ReflectiveOperationException e) {
        throw new IllegalStateException("cannot read " + component.getName() + " of " + node.getClass().getName(), e);
      }
  }

  private void with(final List<WithStatement.Cte> items, final boolean recursive, final Object body) {
    final Set<String> outer = new HashSet<>(ctes);
    if (recursive)
      items.forEach(item -> ctes.add(item.name().value()));
    for (final WithStatement.Cte item : items) {
      walk(item.query());
      ctes.add(item.name().value());
    }
    walk(body);
    ctes.retainAll(outer);
  }

  private void existing(final List<Name> name) {
    if (name.size() != 1)
      return;
    final String written = name.get(0).value();
    if (!written.startsWith("pg_") || relation.test(written))
      throw new PostgreSQLUndefinedTableException(written);
  }

  /** DROP names the kind in its refusal, and an index and a type are no relation to PostgreSQL's error codes. */
  private static void dropped(final DropStatement.Kind kind, final List<Name> name) {
    if (name.size() == 1)
      throw noObject(kind.name().toLowerCase(Locale.ENGLISH), name);
  }

  private static PostgreSQLEvaluationException noObject(final String kind, final List<Name> name) {
    return new PostgreSQLEvaluationException("index".equals(kind) || "type".equals(kind) ? "42704" : "42P01",
        kind + " \"" + name.get(0).value() + "\" does not exist");
  }

  private void created(final List<Name> name) {
    if (name.size() == 1)
      throw new PostgreSQLEvaluationException("3F000", "no schema has been selected to create in");
  }
}

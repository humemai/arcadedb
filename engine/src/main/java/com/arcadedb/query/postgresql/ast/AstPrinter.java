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

import com.arcadedb.schema.ForeignKey;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Prints a syntax tree as text that the parser reads back into an equal tree (the round trip of issue #3). The text is not
 * meant to be pretty: every operation is in parentheses, so the grouping of the tree is the grouping of the text whatever the
 * precedence, a negative number is in parentheses, and a type name is quoted so that a normalised name such as {@code int4}
 * is read as that name.
 */
public final class AstPrinter {
  /** Set while {@link #bare} prints: a column is its name alone. */
  private static final ThreadLocal<Boolean> BARE_COLUMNS  = ThreadLocal.withInitial(() -> Boolean.FALSE);

  /** True while a fingerprint is printed: every number and text literal is then written as {@code ?}. */
  private static final ThreadLocal<Boolean> MASK_LITERALS = ThreadLocal.withInitial(() -> Boolean.FALSE);

  private AstPrinter() {
  }

  /**
   * The statement as text with every number and text literal replaced by {@code ?}, in the form {@link #print(Statement)} writes
   * it, so two statements that differ in whitespace, comments, the case of keywords or the values of their literals have one
   * fingerprint. It is the key of the once-per-statement warning, and it holds no value of the data. {@code NULL},
   * {@code TRUE}, {@code FALSE} and parameter references ({@code $1}) are kept.
   */
  public static String fingerprint(final Statement statement) {
    MASK_LITERALS.set(Boolean.TRUE);
    try {
      return print(statement);
    } finally {
      MASK_LITERALS.remove();
    }
  }

  public static String print(final Statement statement) {
    return switch (statement) {
      case EmptyStatement ignored -> "";
      case ExplainStatement explain -> "EXPLAIN " + print(explain.select());
      case ExplainWriteStatement explain -> "EXPLAIN " + print(explain.statement());
      case SelectStatement select -> print(select);
      case LockingSelectStatement locking -> print(locking.query()) + " " + locking.text();
      case SetOperationStatement setOperation -> print(setOperation);
      case WithStatement with -> print(with);
      case WithWriteStatement with -> printWith(with.ctes(), with.recursive()).append(' ').append(print(with.write())).toString();
      case InsertStatement insert -> print(insert);
      case UpdateStatement update -> print(update);
      case DeleteStatement delete -> print(delete);
      case MergeStatement merge -> print(merge);
      case TransactionStatement transaction -> transaction.kind().keywords()
          + (transaction.isolation() == null ? "" : " ISOLATION LEVEL " + transaction.isolation().name().replace('_', ' '))
          + (transaction.readOnly() == null ? "" : transaction.readOnly() ? " READ ONLY" : " READ WRITE")
          + (transaction.savepoint() == null ? "" : " " + quote(transaction.savepoint()));
      case CreateTableStatement create -> print(create);
      case CreateIndexStatement create -> print(create);
      case CreateTableAsStatement create -> "CREATE TABLE " + (create.ifNotExists() ? "IF NOT EXISTS " : "") + dotted(create.table())
          + (create.columns().isEmpty() ? "" : create.columns().stream().map(AstPrinter::print).collect(Collectors.joining(", ", " (", ")")))
          + " AS " + print(create.query()) + (create.withData() ? "" : " WITH NO DATA");
      case CreateViewStatement create -> "CREATE " + (create.orReplace() ? "OR REPLACE " : "") + "VIEW " + dotted(create.name())
          + (create.columns().isEmpty() ? "" : create.columns().stream().map(AstPrinter::print).collect(Collectors.joining(", ", " (", ")")))
          + " AS " + print(create.query());
      case CreateTypeStatement create -> "CREATE TYPE " + dotted(create.name()) + " AS ENUM ("
          + create.labels().stream().map(label -> "'" + label.replace("'", "''") + "'").collect(Collectors.joining(", ")) + ")";
      case CreateSequenceStatement create -> "CREATE SEQUENCE " + (create.ifNotExists() ? "IF NOT EXISTS " : "")
          + dotted(create.name()) + options(create.options());
      case AlterSequenceStatement alter -> "ALTER SEQUENCE " + (alter.ifExists() ? "IF EXISTS " : "") + dotted(alter.name())
          + (alter.rename() != null ? " RENAME TO " + print(alter.rename())
          : alter.ownedBy() != null ? " OWNED BY " + dotted(alter.ownedBy()) : options(alter.options()));
      case AlterRenameStatement rename -> "ALTER " + (rename.index() ? "INDEX " : "VIEW ") + (rename.ifExists() ? "IF EXISTS " : "")
          + dotted(rename.name()) + " RENAME TO " + print(rename.to());
      case AlterOwnerStatement alter -> "ALTER " + alter.kind().name() + (alter.ifExists() ? " IF EXISTS " : " ") + dotted(alter.name())
          + " OWNER TO " + print(alter.owner());
      case AlterTypeStatement alter -> "ALTER TYPE " + dotted(alter.name()) + (alter.kind() == AlterTypeStatement.Kind.ADD_VALUE
          ? " ADD VALUE " + (alter.ifNotExists() ? "IF NOT EXISTS " : "") + "'" + alter.label().replace("'", "''") + "'"
              + (alter.neighbor() == null ? "" : (alter.before() ? " BEFORE '" : " AFTER '") + alter.neighbor().replace("'", "''") + "'")
          : " RENAME VALUE '" + alter.label().replace("'", "''") + "' TO '" + alter.renamedTo().replace("'", "''") + "'");
      case CreateExtensionStatement create -> "CREATE EXTENSION IF NOT EXISTS " + print(create.name());
      case AlterTableStatement alter -> print(alter);
      case DropStatement drop -> "DROP " + drop.kind().name() + (drop.ifExists() ? " IF EXISTS " : " ")
          + drop.names().stream().map(AstPrinter::dotted).collect(Collectors.joining(", ")) + (drop.cascade() ? " CASCADE" : "");
      case CommentStatement comment -> "COMMENT ON " + comment.kind() + " " + (comment.kind() == CommentStatement.Kind.CONSTRAINT
          ? print(comment.name().getLast()) + " ON " + dotted(comment.name().subList(0, comment.name().size() - 1))
          : dotted(comment.name())) + " IS "
          + (comment.comment() == null ? "NULL" : "'" + comment.comment().replace("'", "''") + "'");
      case TruncateStatement truncate -> "TRUNCATE " + truncate.tables().stream()
          .map(table -> (table.only() ? "ONLY " : "") + dotted(table.name())).collect(Collectors.joining(", "))
          + (truncate.restartIdentity() ? " RESTART IDENTITY" : "") + (truncate.cascade() ? " CASCADE" : "");
      case MaintenanceStatement maintenance -> maintenance.kind().name() + maintenance.targets().stream()
          .map(target -> " " + (target.table().only() ? "ONLY " : "") + dotted(target.table().name()) + (target.columns().isEmpty() ? ""
              : " (" + target.columns().stream().map(AstPrinter::print).collect(Collectors.joining(", ")) + ")"))
          .collect(Collectors.joining(","));
      case DeclareStatement declare -> "DECLARE " + print(declare.name()) + (declare.binary() ? " BINARY" : "")
          + (declare.scroll() == null ? "" : declare.scroll() ? " SCROLL" : " NO SCROLL") + " CURSOR"
          + (declare.hold() ? " WITH HOLD" : "") + " FOR " + print(declare.query());
      case FetchStatement fetch -> (fetch.move() ? "MOVE " : "FETCH ") + fetch.direction().name()
          + (fetch.count() == FetchStatement.ALL ? " ALL" : switch (fetch.direction()) {
            case ABSOLUTE, RELATIVE, FORWARD, BACKWARD -> " " + fetch.count();
            default -> "";
          }) + " FROM " + print(fetch.name());
      case DiscardSequencesStatement ignored -> "DISCARD SEQUENCES";
      case SetConstraintsStatement set -> "SET CONSTRAINTS "
          + (set.names().isEmpty() ? "ALL" : set.names().stream().map(AstPrinter::dotted).collect(Collectors.joining(", ")))
          + (set.deferred() ? " DEFERRED" : " IMMEDIATE");
      case CloseStatement close -> "CLOSE " + (close.name() == null ? "ALL" : print(close.name()));
    };
  }

  private static String print(final AlterTableStatement alter) {
    return "ALTER TABLE " + (alter.ifExists() ? "IF EXISTS " : "") + dotted(alter.table()) + " "
        + alter.actions().stream().map(AstPrinter::print).collect(Collectors.joining(", "));
  }

  private static String print(final AlterTableStatement.Action action) {
    return switch (action) {
      case AlterTableStatement.AddColumn add -> {
        final StringBuilder text = new StringBuilder("ADD COLUMN ").append(add.ifNotExists() ? "IF NOT EXISTS " : "")
            .append(print(add.column().name())).append(' ').append(print(add.column().type()));
        for (final CreateTableStatement.Constraint constraint : add.column().constraints())
          text.append(' ').append(print(constraint));
        yield text.toString();
      }
      case AlterTableStatement.AddConstraint add -> "ADD " + print(add.constraint()) + (add.notValid() ? " NOT VALID" : "");
      case AlterTableStatement.AlterConstraint alter -> "ALTER CONSTRAINT " + print(alter.name())
          + (alter.deferral() == ForeignKey.Deferral.NOT_DEFERRABLE ? " NOT DEFERRABLE" : print(alter.deferral()));
      case AlterTableStatement.ValidateConstraint validate -> "VALIDATE CONSTRAINT " + print(validate.name());
      case AlterTableStatement.DropExpression drop -> "ALTER COLUMN " + print(drop.column()) + " DROP EXPRESSION"
          + (drop.ifExists() ? " IF EXISTS" : "");
      case AlterTableStatement.DropColumn drop -> "DROP COLUMN " + (drop.ifExists() ? "IF EXISTS " : "") + print(drop.column())
          + (drop.cascade() ? " CASCADE" : "");
      // the tree keeps no option and no target, so the print names one of each
      case AlterTableStatement.NoEffect none -> none.column() == null ? "RESET (fillfactor)"
          : "ALTER COLUMN " + print(none.column()) + " SET STATISTICS DEFAULT";
      case AlterTableStatement.RenameColumn rename -> "RENAME COLUMN " + print(rename.from()) + " TO " + print(rename.to());
      case AlterTableStatement.RenameConstraint rename -> "RENAME CONSTRAINT " + print(rename.from()) + " TO " + print(rename.to());
      case AlterTableStatement.RenameTable rename -> "RENAME TO " + print(rename.to());
      case AlterTableStatement.SetType set -> "ALTER COLUMN " + print(set.column()) + " TYPE " + print(set.type())
          + (set.using() == null ? "" : " USING (" + print(set.using()) + ")");
      case AlterTableStatement.DropConstraint drop -> "DROP CONSTRAINT " + (drop.ifExists() ? "IF EXISTS " : "")
          + print(drop.name()) + (drop.cascade() ? " CASCADE" : "");
      case AlterTableStatement.SetDefault set -> "ALTER COLUMN " + print(set.column())
          + (set.value() == null ? " DROP DEFAULT" : " SET DEFAULT (" + print(set.value()) + ")");
      case AlterTableStatement.AddIdentity add -> "ALTER COLUMN " + print(add.column()) + " ADD GENERATED "
          + (add.always() ? "ALWAYS" : "BY DEFAULT") + " AS IDENTITY"
          + (add.sequence().isEmpty() && add.start() == null ? "" : " (" + (add.sequence().isEmpty() ? "" : "SEQUENCE NAME "
          + dotted(add.sequence()) + " ") + (add.start() == null ? "" : "START WITH " + add.start()) + ")");
      case AlterTableStatement.SetNotNull set -> "ALTER COLUMN " + print(set.column())
          + (set.notNull() ? " SET" : " DROP") + " NOT NULL";
    };
  }

  private static String print(final CreateIndexStatement create) {
    final StringBuilder text = new StringBuilder("CREATE ").append(create.unique() ? "UNIQUE " : "").append("INDEX ")
        .append(create.concurrently() ? "CONCURRENTLY " : "");
    if (create.name() != null)
      text.append(create.ifNotExists() ? "IF NOT EXISTS " : "").append(print(create.name())).append(' ');
    text.append("ON ").append(dotted(create.table()));
    if (create.method() != null)
      text.append(" USING ").append(print(create.method()));
    text.append(create.elements().stream()
        .map(element -> print(element.column()) + (element.collation() == null ? "" : " " + element.collation().symbol())
            + (element.operatorClass() == null ? "" : " " + print(element.operatorClass()))
            + (element.order() == CreateIndexStatement.Order.DEFAULT ? "" : " " + element.order().name()))
        .collect(Collectors.joining(", ", " (", ")")));
    if (!create.included().isEmpty())
      text.append(create.included().stream().map(AstPrinter::print).collect(Collectors.joining(", ", " INCLUDE (", ")")));
    if (!create.parameters().isEmpty())
      text.append(create.parameters().stream().map(parameter -> print(parameter.name()) + " = " + parameter.value())
          .collect(Collectors.joining(", ", " WITH (", ")")));
    if (create.predicate() != null)
      text.append(" WHERE ").append(print(create.predicate()));
    return text.toString();
  }

  private static String print(final CreateTableStatement create) {
    final List<String> elements = new ArrayList<>();
    for (final CreateTableStatement.Column column : create.columns()) {
      final StringBuilder text = new StringBuilder(print(column.name())).append(' ').append(print(column.type()));
      for (final CreateTableStatement.Constraint constraint : column.constraints())
        text.append(' ').append(print(constraint));
      elements.add(text.toString());
    }
    for (final CreateTableStatement.Constraint constraint : create.constraints())
      elements.add(print(constraint));
    return "CREATE TABLE " + (create.ifNotExists() ? "IF NOT EXISTS " : "") + dotted(create.table()) + " ("
        + String.join(", ", elements) + ")";
  }

  private static String print(final CreateTableStatement.Constraint constraint) {
    final String name = constraint.name() == null ? "" : "CONSTRAINT " + print(constraint.name()) + " ";
    final String columns = constraint.columns().isEmpty() ? "" : " " + parenthesised(constraint.columns());
    return name + switch (constraint.kind()) {
      case NOT_NULL -> "NOT NULL";
      case NULL -> "NULL";
      case DEFAULT -> "DEFAULT (" + print(constraint.value()) + ")";
      case IDENTITY_ALWAYS -> "GENERATED ALWAYS AS IDENTITY" + startWith(constraint.value());
      case IDENTITY_BY_DEFAULT -> "GENERATED BY DEFAULT AS IDENTITY" + startWith(constraint.value());
      // the tree keeps the text of a check too, which is part of what has to read back
      case CHECK -> "CHECK (" + (constraint.text() == null ? print(constraint.value()) : constraint.text()) + ")";
      case GENERATED -> "GENERATED ALWAYS AS (" + (constraint.text() == null ? print(constraint.value()) : constraint.text()) + ") STORED";
      case UNIQUE -> "UNIQUE" + columns;
      case PRIMARY_KEY -> "PRIMARY KEY" + columns;
      case FOREIGN_KEY -> {
        final CreateTableStatement.Reference reference = constraint.reference();
        yield (columns.isEmpty() ? "" : "FOREIGN KEY" + columns + " ") + "REFERENCES " + dotted(reference.table())
            + (reference.columns().isEmpty() ? "" : " " + parenthesised(reference.columns())) + " ON DELETE "
            + reference.onDelete().name().replace('_', ' ') + " ON UPDATE " + reference.onUpdate().name().replace('_', ' ')
            + print(reference.deferral());
      }
    };
  }

  private static String startWith(final Expression start) {
    return start == null ? "" : " (START WITH " + print(start) + ")";
  }

  private static String dotted(final List<Name> name) {
    return name.stream().map(AstPrinter::print).collect(Collectors.joining("."));
  }

  private static String parenthesised(final List<Name> names) {
    return names.stream().map(AstPrinter::print).collect(Collectors.joining(", ", "(", ")"));
  }

  private static String print(final InsertStatement insert) {
    final StringBuilder text = new StringBuilder("INSERT INTO ").append(print(insert.table()));
    if (!insert.columns().isEmpty())
      text.append(" (").append(insert.columns().stream().map(AstPrinter::print).collect(Collectors.joining(", "))).append(')');
    if (insert.overriding() != InsertStatement.Overriding.NONE)
      text.append(" OVERRIDING ").append(insert.overriding().name().replace('_', ' '));
    switch (insert.source()) {
    case InsertStatement.DefaultValues ignored -> text.append(" DEFAULT VALUES");
    case InsertStatement.Values values -> text.append(" VALUES ").append(values.rows().stream()
        .map(row -> row.stream().map(AstPrinter::print).collect(Collectors.joining(", ", "(", ")")))
        .collect(Collectors.joining(", ")));
    case InsertStatement.Query query -> text.append(' ').append(print(query.query()));
    }
    if (insert.onConflict() != null) {
      final InsertStatement.OnConflict conflict = insert.onConflict();
      text.append(" ON CONFLICT");
      if (conflict.constraint() != null)
        text.append(" ON CONSTRAINT ").append(print(conflict.constraint()));
      if (!conflict.target().isEmpty())
        text.append(" (").append(conflict.target().stream().map(AstPrinter::print).collect(Collectors.joining(", "))).append(')');
      if (conflict.predicate() != null)
        text.append(" WHERE ").append(print(conflict.predicate()));
      if (conflict.doNothing())
        text.append(" DO NOTHING");
      else {
        text.append(" DO UPDATE SET ").append(conflict.assignments().stream()
            .map(assignment -> print(assignment.column()) + " = " + print(assignment.value())).collect(Collectors.joining(", ")));
        if (conflict.where() != null)
          text.append(" WHERE ").append(print(conflict.where()));
      }
    }
    return text.append(printReturning(insert.returning())).toString();
  }

  /**
   * The canonical text of an expression of one table, to compare two: they agree when they differ only in spaces, the case of key
   * words, parentheses, the quotes around a name, and a table written before a column.
   */
  public static String bare(final Expression expression) {
    BARE_COLUMNS.set(Boolean.TRUE);
    try {
      return print(expression);
    } finally {
      BARE_COLUMNS.remove();
    }
  }

  private static String print(final UpdateStatement update) {
    final StringBuilder text = new StringBuilder("UPDATE ").append(print(update.table())).append(" SET ");
    text.append(update.assignments().stream().map(assignment -> print(assignment.column()) + " = " + print(assignment.value()))
        .collect(Collectors.joining(", ")));
    if (!update.from().isEmpty())
      text.append(" FROM ").append(update.from().stream().map(AstPrinter::print).collect(Collectors.joining(", ")));
    if (update.where() != null)
      text.append(" WHERE ").append(print(update.where()));
    return text.append(printReturning(update.returning())).toString();
  }

  private static String print(final DeleteStatement delete) {
    final StringBuilder text = new StringBuilder("DELETE FROM ").append(print(delete.table()));
    if (!delete.using().isEmpty())
      text.append(" USING ").append(delete.using().stream().map(AstPrinter::print).collect(Collectors.joining(", ")));
    if (delete.where() != null)
      text.append(" WHERE ").append(print(delete.where()));
    return text.append(printReturning(delete.returning())).toString();
  }

  private static String print(final MergeStatement merge) {
    final StringBuilder text = new StringBuilder("MERGE INTO ").append(print(merge.table())).append(" USING ")
        .append(print(merge.source())).append(" ON ").append(print(merge.on()));
    for (final MergeStatement.When when : merge.whens()) {
      text.append(" WHEN ").append(switch (when.match()) {
        case MATCHED -> "MATCHED";
        case NOT_MATCHED_BY_TARGET -> "NOT MATCHED";
        case NOT_MATCHED_BY_SOURCE -> "NOT MATCHED BY SOURCE";
      });
      if (when.condition() != null)
        text.append(" AND ").append(print(when.condition()));
      text.append(" THEN ");
      switch (when.action()) {
        case MergeStatement.Update update -> text.append("UPDATE SET ").append(update.assignments().stream()
            .map(assignment -> print(assignment.column()) + " = " + print(assignment.value())).collect(Collectors.joining(", ")));
        case MergeStatement.Delete ignored -> text.append("DELETE");
        case MergeStatement.Insert insert -> {
          text.append("INSERT");
          if (insert.defaultValues())
            text.append(" DEFAULT VALUES");
          else {
            if (!insert.columns().isEmpty())
              text.append(" (").append(insert.columns().stream().map(AstPrinter::print).collect(Collectors.joining(", "))).append(')');
            text.append(" VALUES (").append(insert.values().stream().map(AstPrinter::print).collect(Collectors.joining(", ")))
                .append(')');
          }
        }
        case MergeStatement.DoNothing ignored -> text.append("DO NOTHING");
      }
    }
    return text.toString();
  }

  private static String printReturning(final List<SelectItem> returning) {
    return returning.isEmpty() ? ""
        : " RETURNING " + returning.stream().map(AstPrinter::print).collect(Collectors.joining(", "));
  }

  private static String print(final WriteValue value) {
    return value.isDefault() ? "DEFAULT" : print(value.expression());
  }

  private static String print(final SelectStatement select) {
    final StringBuilder text = new StringBuilder("SELECT ");
    if (select.distinct())
      text.append("DISTINCT ");
    if (!select.distinctOn().isEmpty())
      text.append("DISTINCT ON (").append(printAll(select.distinctOn())).append(") ");
    text.append(select.items().stream().map(AstPrinter::print).collect(Collectors.joining(", ")));
    if (!select.from().isEmpty())
      text.append(" FROM ").append(select.from().stream().map(AstPrinter::print).collect(Collectors.joining(", ")));
    if (select.where() != null)
      text.append(" WHERE ").append(print(select.where()));
    if (!select.groupBy().isEmpty())
      text.append(" GROUP BY ").append(select.groupBy().stream().map(item -> printGroupItem(item, false))
          .collect(Collectors.joining(", ")));
    if (select.having() != null)
      text.append(" HAVING ").append(print(select.having()));
    // each call has its window written out, so the names are free
    for (int i = 0; i < select.windows().size(); i++)
      text.append(i == 0 ? " WINDOW w" : ", w").append(i + 1).append(" AS (").append(printWindow(select.windows().get(i))).append(')');
    if (!select.orderBy().isEmpty())
      text.append(" ORDER BY ").append(select.orderBy().stream().map(AstPrinter::print).collect(Collectors.joining(", ")));
    if (select.limit() != null)
      text.append(" LIMIT ").append(print(select.limit()));
    if (select.offset() != null)
      text.append(" OFFSET ").append(print(select.offset()));
    return text.toString();
  }

  /** Every operand is in parentheses, so the grouping of the tree is the grouping of the text. */
  private static String print(final SetOperationStatement setOperation) {
    final StringBuilder text = new StringBuilder("(").append(print(setOperation.left())).append(") ")
        .append(setOperation.kind()).append(setOperation.all() ? " ALL" : "").append(" (").append(print(setOperation.right()))
        .append(')');
    if (!setOperation.orderBy().isEmpty())
      text.append(" ORDER BY ").append(setOperation.orderBy().stream().map(AstPrinter::print).collect(Collectors.joining(", ")));
    if (setOperation.limit() != null)
      text.append(" LIMIT ").append(print(setOperation.limit()));
    if (setOperation.offset() != null)
      text.append(" OFFSET ").append(print(setOperation.offset()));
    return text.toString();
  }

  private static StringBuilder printWith(final List<WithStatement.Cte> ctes, final boolean recursive) {
    final StringBuilder text = new StringBuilder(recursive ? "WITH RECURSIVE " : "WITH ");
    for (int i = 0; i < ctes.size(); i++) {
      final WithStatement.Cte cte = ctes.get(i);
      if (i > 0)
        text.append(", ");
      text.append(print(cte.name()));
      if (!cte.columns().isEmpty())
        text.append(" (").append(cte.columns().stream().map(AstPrinter::print).collect(Collectors.joining(", "))).append(')');
      text.append(cte.materialized() == null ? " AS (" : cte.materialized() ? " AS MATERIALIZED (" : " AS NOT MATERIALIZED (").append(print(cte.query())).append(')');
    }
    return text;
  }

  private static String print(final WithStatement with) {
    final StringBuilder text = printWith(with.ctes(), with.recursive());
    // the body is a query of its own: in parentheses it is read back whatever it holds
    return text.append(" (").append(print(with.body())).append(')').toString();
  }

  private static String print(final SelectItem item) {
    return switch (item) {
      case SelectItem.Projection projection ->
          print(projection.expression()) + (projection.alias() == null ? "" : " AS " + print(projection.alias()));
      case SelectItem.Star star -> star.qualifier().stream().map(AstPrinter::print).collect(Collectors.joining(".",
          "", star.qualifier().isEmpty() ? "*" : ".*"));
    };
  }

  private static String print(final TableReference reference) {
    return switch (reference) {
      case TableReference.Table table -> (table.only() ? "ONLY " : "")
          + table.name().stream().map(AstPrinter::print).collect(Collectors.joining("."))
          + (table.alias() == null ? "" : " AS " + print(table.alias()));
      case TableReference.Subquery subquery -> (subquery.lateral() ? "LATERAL " : "") + "(" + print(subquery.query()) + ")"
          + (subquery.alias() == null ? "" : " AS " + print(subquery.alias()))
          + (subquery.columns().isEmpty() ? "" : " (" + subquery.columns().stream().map(AstPrinter::print)
          .collect(Collectors.joining(", ")) + ")");
      case TableReference.Function function -> print((Expression) function.call())
          + (function.ordinality() ? " WITH ORDINALITY" : "")
          + (function.alias() == null ? "" : " AS " + print(function.alias()))
          + (function.columns().isEmpty() ? "" : " (" + function.columns().stream().map(AstPrinter::print)
          .collect(Collectors.joining(", ")) + ")");
      case TableReference.Join join -> print(join.left()) + (join.natural() ? " NATURAL " : " ") + join.type() + " JOIN "
          // a join on the right has to be in parentheses to keep its shape: joins group to the left
          + (join.right() instanceof TableReference.Join ? "(" + print(join.right()) + ")" : print(join.right()))
          + (join.natural() ? "" : join.using().isEmpty() ? " ON " + print(join.condition())
          : " USING (" + join.using().stream().map(AstPrinter::print).collect(Collectors.joining(", ")) + ")");
    };
  }

  private static String print(final SortItem item) {
    return print(item.expression()) + (item.direction() == SortItem.Direction.DEFAULT ? "" : " " + item.direction())
        + (item.nulls() == SortItem.Nulls.DEFAULT ? "" : " NULLS " + item.nulls());
  }

  /** What is between the parentheses of {@code OVER (...)}. */
  public static String printWindow(final Expression.Window window) {
    final List<String> parts = new java.util.ArrayList<>();
    if (!window.partitionBy().isEmpty())
      parts.add("PARTITION BY " + printAll(window.partitionBy()));
    if (!window.orderBy().isEmpty())
      parts.add("ORDER BY " + window.orderBy().stream().map(AstPrinter::print).collect(Collectors.joining(", ")));
    if (window.frame() != null) {
      final Expression.Frame frame = window.frame();
      parts.add(frame.mode() + " BETWEEN " + printBound(frame.start()) + " AND " + printBound(frame.end())
          + (frame.exclusion() == Expression.Exclusion.NO_OTHERS ? ""
          : " EXCLUDE " + (frame.exclusion() == Expression.Exclusion.CURRENT_ROW ? "CURRENT ROW" : frame.exclusion().name())));
    }
    return String.join(" ", parts);
  }

  /**
   * An item of {@code GROUP BY}: the calls of the names {@code $rollup}, {@code $cube}, {@code $sets} and {@code $row} are what the
   * parser makes of {@code ROLLUP}, {@code CUBE}, {@code GROUPING SETS} and a composite element (fork issue #485).
   */
  private static String printGroupItem(final Expression item, final boolean inSets) {
    if (item instanceof Expression.FunctionCall call && call.name().size() == 1 && call.over() == null) {
      final String name = call.name().get(0).value();
      final String inner = call.args().stream().map(argument -> printGroupItem(argument, "$sets".equals(name)))
          .collect(Collectors.joining(", "));
      switch (name) {
      case "$rollup":
        return "ROLLUP (" + inner + ")";
      case "$cube":
        return "CUBE (" + inner + ")";
      case "$sets":
        return "GROUPING SETS (" + inner + ")";
      case "$row":
        return "(" + call.args().stream().map(AstPrinter::print).collect(Collectors.joining(", ")) + ")";
      default:
        break;
      }
    }
    return print(item);
  }

  private static String printBound(final Expression.Bound bound) {
    return switch (bound.kind()) {
      case UNBOUNDED_PRECEDING -> "UNBOUNDED PRECEDING";
      case UNBOUNDED_FOLLOWING -> "UNBOUNDED FOLLOWING";
      case CURRENT_ROW -> "CURRENT ROW";
      case PRECEDING -> print(bound.offset()) + " PRECEDING";
      case FOLLOWING -> print(bound.offset()) + " FOLLOWING";
    };
  }

  private static String printAll(final List<Expression> expressions) {
    return expressions.stream().map(AstPrinter::print).collect(Collectors.joining(", "));
  }

  static String print(final Name name) {
    return name.quoted() ? quote(name.value()) : name.value();
  }

  private static String quote(final String identifier) {
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  private static String print(final TypeName type) {
    final StringBuilder text = new StringBuilder();
    if (type.intervalFields() != null) {
      // the field restriction only follows the keyword, not a quoted name
      text.append("INTERVAL ").append(type.intervalFields());
    } else {
      text.append(type.name().stream().map(AstPrinter::quote).collect(Collectors.joining(".")));
      if (!type.modifiers().isEmpty())
        text.append('(').append(printAll(type.modifiers())).append(')');
    }
    text.append("[]".repeat(type.arrayDimensions()));
    return text.toString();
  }

  public static String print(final Expression expression) {
    return switch (expression) {
      case Expression.IntegerLiteral literal -> MASK_LITERALS.get() ? "?"
          : literal.value().signum() < 0 ? "(" + literal.value() + ")" : literal.value().toString();
      case Expression.DecimalLiteral literal -> MASK_LITERALS.get() ? "?" : decimal(literal.value());
      case Expression.StringLiteral literal ->
          MASK_LITERALS.get() ? "?" : "'" + literal.value().replace("'", "''") + "'";
      case Expression.BooleanLiteral literal -> literal.value() ? "TRUE" : "FALSE";
      case Expression.NullLiteral ignored -> "NULL";
      case Expression.ParameterRef parameter -> "$" + parameter.index();
      case Expression.ColumnRef column when BARE_COLUMNS.get() -> '"' + column.column().value().replace("\"", "\"\"") + '"';
      case Expression.ColumnRef column -> {
        final String qualifier = column.qualifier().stream().map(AstPrinter::print).collect(Collectors.joining("."));
        yield (qualifier.isEmpty() ? "" : qualifier + ".") + print(column.column());
      }
      case Expression.UnaryOp unary -> "(" + (unary.operator().isCollation() ? print(unary.operand()) + " " + unary.operator().symbol()
          : unary.operator().symbol() + " " + print(unary.operand())) + ")";
      case Expression.BinaryOp binary ->
          "(" + print(binary.left()) + " " + binary.operator().symbol() + " " + print(binary.right()) + ")";
      case Expression.Subscript subscript -> print(subscript.base()) + "[" + (subscript.slice() ?
          (subscript.index() == null ? "" : print(subscript.index())) + ":" + (subscript.upper() == null ? "" : print(subscript.upper()))
          : print(subscript.index())) + "]";
      case Expression.BooleanTest test -> "(" + print(test.operand()) + " " + test.test() + ")";
      case Expression.IsNull isNull -> "(" + print(isNull.operand()) + (isNull.negated() ? " IS NOT NULL)" : " IS NULL)");
      case Expression.InList in ->
          "(" + print(in.operand()) + (in.negated() ? " NOT IN (" : " IN (") + printAll(in.values()) + "))";
      case Expression.Quantified quantified -> "(" + print(quantified.operand()) + " " + quantified.operator().symbol()
          + (quantified.all() ? " ALL (" : " ANY (") + print(quantified.array()) + "))";
      case Expression.Exists exists -> "EXISTS (" + print(exists.query()) + ")";
      case Expression.ScalarSubquery subquery -> (subquery.array() ? "ARRAY(" : "(") + print(subquery.query()) + ")";
      case Expression.InSubquery in when in.comparison() != null -> "(" + print(in.operand()) + " " + in.comparison().symbol()
          + (in.all() ? " ALL (" : " ANY (") + print(in.query()) + "))";
      case Expression.InSubquery in ->
          "(" + print(in.operand()) + (in.negated() ? " NOT IN (" : " IN (") + print(in.query()) + "))";
      case Expression.Between between -> "(" + print(between.operand()) + (between.negated() ? " NOT BETWEEN " : " BETWEEN ")
          + print(between.low()) + " AND " + print(between.high()) + ")";
      case Expression.Like like -> "(" + print(like.operand()) + (like.negated() ? " NOT " : " ") + (like.ignoreCase() ? "ILIKE " : "LIKE ") + (like.array() ? (like.all() ? "ALL (" : "ANY (") + print(like.pattern()) + ")" : print(like.pattern()))
          + (like.escape() == null ? "" : " ESCAPE " + print(like.escape())) + ")";
      case Expression.Case caseExpression -> {
        final StringBuilder text = new StringBuilder("CASE");
        if (caseExpression.operand() != null)
          text.append(' ').append(print(caseExpression.operand()));
        for (final Expression.WhenClause when : caseExpression.whens())
          text.append(" WHEN ").append(print(when.condition())).append(" THEN ").append(print(when.result()));
        if (caseExpression.otherwise() != null)
          text.append(" ELSE ").append(print(caseExpression.otherwise()));
        yield text.append(" END").toString();
      }
      case Expression.Cast cast -> "CAST(" + print(cast.operand()) + " AS " + print(cast.type()) + ")";
      case Expression.FunctionCall call -> call.name().stream().map(AstPrinter::print).collect(Collectors.joining("."))
          + (call.star() ? "(*)" : "(" + (call.distinct() ? "DISTINCT " : "") + printAll(call.args())
              + (call.orderBy().isEmpty() ? ""
                  : " ORDER BY " + call.orderBy().stream().map(AstPrinter::print).collect(Collectors.joining(", "))) + ")")
          + (call.filter() == null ? "" : " FILTER (WHERE " + print(call.filter()) + ")")
          + (call.over() == null ? "" : " OVER (" + printWindow(call.over()) + ")");
      case Expression.ArrayConstructor array -> "ARRAY[" + printAll(array.elements()) + "]";
      case Expression.SpecialFunction function -> function.args().isEmpty() ? function.kind().name()
          : function.kind().name() + "(" + printAll(function.args()) + ")";
    };
  }

  /** A number with a decimal point or an exponent, so that it is read back as a decimal and not as an integer. */
  private static String decimal(final BigDecimal value) {
    final String text = value.toString();
    final String signed = text.contains(".") || text.contains("E") ? text : text + ".";
    return value.signum() < 0 ? "(" + signed + ")" : signed;
  }

  private static String options(final SequenceOptions o) {
    final StringBuilder out = new StringBuilder();
    if (o.type() != null)
      out.append(" AS ").append(o.type());
    if (o.increment() != null)
      out.append(" INCREMENT BY ").append(o.increment());
    if (o.minimum() != null)
      out.append(" MINVALUE ").append(o.minimum());
    if (o.noMinimum())
      out.append(" NO MINVALUE");
    if (o.maximum() != null)
      out.append(" MAXVALUE ").append(o.maximum());
    if (o.noMaximum())
      out.append(" NO MAXVALUE");
    if (o.start() != null)
      out.append(" START WITH ").append(o.start());
    if (o.cache() != null)
      out.append(" CACHE ").append(o.cache());
    if (o.cycle() != null)
      out.append(o.cycle() ? " CYCLE" : " NO CYCLE");
    if (o.restart())
      out.append(" RESTART").append(o.restartValue() == null ? "" : " WITH " + o.restartValue());
    return out.toString();
  }

  private static String print(final ForeignKey.Deferral deferral) {
    return switch (deferral) {
      case NOT_DEFERRABLE -> "";
      case INITIALLY_IMMEDIATE -> " DEFERRABLE";
      case INITIALLY_DEFERRED -> " DEFERRABLE INITIALLY DEFERRED";
    };
  }
}

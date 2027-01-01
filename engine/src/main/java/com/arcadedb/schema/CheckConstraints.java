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
package com.arcadedb.schema;

import com.arcadedb.database.Document;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.database.Record;
import com.arcadedb.exception.CheckConstraintException;
import com.arcadedb.exception.RecordVetoedException;
import com.arcadedb.query.postgresql.catalog.NotValidConstraints;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.plan.CheckExpression;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The check constraints of a schema (fork issue #227), each type's compiled when a record of the type is first written after a
 * change of the types. A constraint that cannot be compiled, because a property it reads is gone or has a type that its
 * expression does not take, or because the custom value was changed into something else, cannot be checked: every write of the
 * type is refused until it can, so that no record breaks it unseen.
 */
public final class CheckConstraints {
  /** A constraint of a type, compiled, or the reason why it cannot be. */
  private record Compiled(String name, CheckExpression expression, String broken, boolean notValidated) {
  }

  /** The record that this thread is writing again for a change of its table. */
  private static final ThreadLocal<Record> REWRITTEN = new ThreadLocal<>();

  /** A generated column of a type, compiled, or the reason why it cannot be. */
  private record Generated(String property, CheckExpression expression, String broken) {
  }

  private final Map<String, List<Generated>> generatedByType = new ConcurrentHashMap<>();
  private final boolean                     nothingGenerated;
  private final long                        serial;
  private final Schema                      schema;
  private final boolean                     empty;
  private final Map<String, List<Compiled>> byType = new ConcurrentHashMap<>();

  /** The conditions of the partial indexes, compiled when a record is first asked about one, by type and text. */
  private final Map<String, CheckExpression> conditions = new ConcurrentHashMap<>();

  private CheckConstraints(final long serial, final Schema schema, final boolean empty, final boolean nothingGenerated) {
    this.serial = serial;
    this.schema = schema;
    this.empty = empty;
    this.nothingGenerated = nothingGenerated;
  }

  static CheckConstraints of(final long serial, final Schema schema, final Collection<? extends DocumentType> types) {
    return new CheckConstraints(serial, schema,
        types.stream().noneMatch(type -> type.getCustomValue(CheckConstraint.CUSTOM_KEY) != null),
        types.stream().noneMatch(type -> type.getCustomValue(GeneratedColumn.CUSTOM_KEY) != null));
  }

  /**
   * Saves a row that a change of its table writes again (fork issue #971). This write is not checked against the constraints that
   * were added {@code NOT VALID}: the values are the ones that were there, and PostgreSQL does not check them there either. Every
   * other write, one that a trigger makes meanwhile too, is checked against them.
   *
   * @throws RecordVetoedException when a before-update listener refuses the write, so that the change of the table fails as a
   *                               whole and does not leave the row as it was
   */
  public static void saveRewritten(final MutableDocument record) {
    final Record before = REWRITTEN.get();
    REWRITTEN.set(record);
    try {
      if (!record.saveReportingVeto())
        throw RecordVetoedException.ofUpdate(record.getTypeName(), record.getIdentity());
    } finally {
      REWRITTEN.set(before);
    }
  }

  /** Whether the schema declares no generated column. */
  public boolean hasNoGeneratedColumn() {
    return nothingGenerated;
  }

  /** The names of the generated columns of the type, compiled once for the schema as it is. */
  public List<String> generatedColumns(final String typeName) {
    return nothingGenerated || !schema.existsType(typeName) ? List.of()
        : compiled(typeName).stream().map(Generated::property).toList();
  }

  private List<Generated> compiled(final String typeName) {
    return generatedByType.computeIfAbsent(typeName, name -> compileGenerated(schema.getType(name)));
  }

  /**
   * Gives each generated column of the record its value (fork issue #972), after the modifiers of the columns it may read. A
   * value that another language wrote there is replaced.
   *
   * @throws CheckConstraintException when an expression fails for the record, or cannot be computed
   */
  public void generate(final MutableDocument record) {
    final String typeName = record.getTypeName();
    if (nothingGenerated || typeName == null || !schema.existsType(typeName))
      return;
    final List<Generated> columns = compiled(typeName);
    if (columns.isEmpty())
      return;
    for (final Property property : record.getType().getPolymorphicProperties())
      if (property.getCustomValue(TypeModifier.CUSTOM_KEY) != null)
        TypeModifier.apply(record, property);
    for (final Generated each : columns) {
      if (each.broken() != null)
        throw new CheckConstraintException("55000", each.broken());
      final Object value;
      try {
        value = each.expression().valueFor(record);
      } catch (final PostgreSQLEvaluationException e) {
        throw new CheckConstraintException(e.getSqlState(), e.getMessage());
      }
      if (value == null)
        record.remove(each.property());
      else if (!Objects.deepEquals(value, record.get(each.property())))
        record.set(each.property(), value);
    }
  }

  private static List<Generated> compileGenerated(final DocumentType type) {
    final List<Generated> compiled = new ArrayList<>();
    compileGenerated(type, type, compiled);
    return List.copyOf(compiled);
  }

  private static void compileGenerated(final DocumentType declaring, final DocumentType type, final List<Generated> compiled) {
    final Object value = declaring.getCustomValue(GeneratedColumn.CUSTOM_KEY);
    if (value != null)
      try {
        for (final GeneratedColumn column : GeneratedColumn.fromJson(value.toString())) {
          if (compiled.stream().anyMatch(each -> column.property().equals(each.property())))
            continue;
          try {
            compiled.add(new Generated(column.property(), CheckExpression.ofColumn(declaring, type, column), null));
          } catch (final RuntimeException e) {
            compiled.add(new Generated(column.property(), null, broken(declaring,
                "The generated column '" + column.property() + "' cannot be computed: " + e.getMessage())));
          }
        }
      } catch (final RuntimeException unreadable) {
        // a value changed by hand: no write goes past columns that are no longer known
        compiled.add(new Generated("", null, broken(declaring, "The generated columns cannot be read: " + unreadable.getMessage())));
      }
    for (final DocumentType superType : declaring.getSuperTypes())
      compileGenerated(superType, type, compiled);
  }

  private static String broken(final DocumentType declaring, final String reason) {
    return reason + ". Restore what it reads, or remove the generated columns with ALTER TYPE `" + declaring.getName()
        + "` CUSTOM " + GeneratedColumn.CUSTOM_KEY + " = null";
  }

  long serial() {
    return serial;
  }

  /** Whether the schema declares no check constraint at all, which is all a write of such a database asks. */
  public boolean isEmpty() {
    return empty;
  }

  /**
   * Checks the record against the constraints of its type, in the order of their names.
   *
   * @throws CheckConstraintException when one is false for the record, fails for it, or cannot be checked
   */
  public void check(final Document record) {
    final String typeName = record.getTypeName();
    if (empty || typeName == null || !schema.existsType(typeName))
      return;
    for (final Compiled each : byType.computeIfAbsent(typeName, name -> compile(schema.getType(name)))) {
      if (each.broken() != null)
        throw new CheckConstraintException("55000", each.broken());
      if (each.notValidated() && REWRITTEN.get() == record)
        continue;
      final boolean violated;
      try {
        violated = each.expression().isViolatedBy(record);
      } catch (final PostgreSQLEvaluationException e) {
        throw new CheckConstraintException(e.getSqlState(),
            "check constraint \"" + each.name() + "\" of relation \"" + typeName + "\" failed: " + e.getMessage());
      }
      if (violated)
        throw new CheckConstraintException("23514",
            "new row for relation \"" + typeName + "\" violates check constraint \"" + each.name() + "\"");
    }
  }

  /**
   * The condition of a partial index (fork issue #978) as the records of {@code type} have to be asked about it.
   *
   * @throws CheckConstraintException when it cannot be compiled, because what it reads is gone or has changed
   */
  public CheckExpression indexCondition(final DocumentType type, final String text) {
    final String key = type.getName() + '\n' + text;
    CheckExpression compiled = conditions.get(key);
    if (compiled == null) {
      try {
        compiled = CheckExpression.of(type, type, text);
      } catch (final RuntimeException e) {
        throw new CheckConstraintException("55000", "The condition '" + text + "' of a partial index of type '" + type.getName()
            + "' cannot be evaluated: " + e.getMessage() + ". Restore what it reads, or drop the index");
      }
      conditions.put(key, compiled);
    }
    return compiled;
  }

  private static List<Compiled> compile(final DocumentType type) {
    final Map<String, DocumentType> declaring = new LinkedHashMap<>();
    collect(type, declaring);
    final List<Compiled> compiled = new ArrayList<>();
    for (final DocumentType each : declaring.values()) {
      final Object value = each.getCustomValue(CheckConstraint.CUSTOM_KEY);
      if (value == null)
        continue;
      final List<CheckConstraint> constraints;
      try {
        constraints = CheckConstraint.fromJson(value.toString());
      } catch (final RuntimeException e) {
        compiled.add(new Compiled("", null, "The custom value " + CheckConstraint.CUSTOM_KEY + " of type '" + each.getName()
            + "' is not a list of check constraints: remove it with ALTER TYPE `" + each.getName() + "` CUSTOM "
            + CheckConstraint.CUSTOM_KEY + " = null", false));
        continue;
      }
      for (final CheckConstraint constraint : constraints)
        try {
          compiled.add(new Compiled(constraint.name(), CheckExpression.of(each, type, constraint.expression()), null,
              NotValidConstraints.names(each).contains(constraint.name())));
        } catch (final RuntimeException e) {
          compiled.add(new Compiled(constraint.name(), null, "The check constraint '" + constraint.name() + "' of type '"
              + each.getName() + "' cannot be checked: " + e.getMessage() + ". Restore what it reads, or remove the constraints"
              + " of the type with ALTER TYPE `" + each.getName() + "` CUSTOM " + CheckConstraint.CUSTOM_KEY + " = null", false));
        }
    }
    compiled.sort(Comparator.comparing(Compiled::name));
    return List.copyOf(compiled);
  }

  private static void collect(final DocumentType type, final Map<String, DocumentType> found) {
    if (found.putIfAbsent(type.getName(), type) != null)
      return;
    for (final DocumentType superType : type.getSuperTypes())
      collect(superType, found);
  }
}

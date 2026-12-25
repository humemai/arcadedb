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

import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.serializer.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code NOT NULL} constraints of a table, as PostgreSQL 18 lists them (fork issue #519): one per column that is not
 * nullable, named {@code <table>_<column>_not_null}, in {@code pg_constraint} as {@code contype = 'n'}, and in
 * {@code information_schema} as a {@code CHECK} constraint of the expression {@code <column> IS NOT NULL}. A column of the primary key
 * has one too. A column a table inherits has the constraint of the table that declares the column, with the name of that table, and
 * the constraint is not local to the inheriting table (PostgreSQL: {@code conislocal = f}, {@code coninhcount = 1}).
 */
public final class NotNullConstraints {
  private NotNullConstraints() {
  }

  /**
   * One constraint.
   *
   * @param name           {@code <declaring table>_<column>_not_null}
   * @param column         the column
   * @param declaring      the table that declares the column, the table itself when it declares it
   * @param local          whether the table declares the column itself
   * @param inheritedCount from how many direct parents the column is inherited, 0 when the table declares it
   */
  public record NotNull(String name, String column, String declaring, boolean local, int inheritedCount) {
    /** The expression {@code information_schema.check_constraints} shows. */
    public String clause() {
      return column + " IS NOT NULL";
    }
  }

  /** The constraints of the columns that the catalog views show, in the order of the columns. */
  public static List<NotNull> of(final Table table) {
    final List<NotNull> out = new ArrayList<>();
    final DocumentType type = table.documentType();
    for (final Column column : table.listedColumns()) {
      if (column.nullable())
        continue;
      final String property = column.property();
      final boolean own = property == null || type == null || type.existsProperty(property);
      // an inherited column has the constraint of the table that declares it, under the name that table gave it
      final DocumentType declared = own ? type : TableDefinition.declaringType(type, property);
      final String declaring = own ? table.name() : declared.getName();
      final String given = declared != null ? givenName(declared, column.name()) : null;
      out.add(new NotNull(given != null ? given : declaring + "_" + column.name() + "_not_null", column.name(), declaring, own,
          own ? 0 : inheritedCount(type, property)));
    }
    return out;
  }

  /** The names of the {@code NOT NULL} constraints that the type declares. */
  static List<String> declaredNames(final DocumentType type) {
    final List<String> out = new ArrayList<>();
    for (final String property : type.getPropertyNames())
      if (type.getPropertyIfExists(property).isNotNull()) {
        final String given = givenName(type, property);
        out.add(given != null ? given : type.getName() + "_" + property + "_not_null");
      }
    return out;
  }

  /** The name that a statement gave to the {@code NOT NULL} of the column ({@code CONSTRAINT name NOT NULL}), else {@code null}. */
  private static String givenName(final DocumentType type, final String column) {
    final Object value = type.getCustomValue(AlterTablePlan.NOT_NULL_COLUMNS_KEY);
    if (value == null)
      return null;
    try {
      final JSONObject names = new JSONObject(value.toString());
      for (final String name : names.keySet())
        if (column.equals(names.getString(name)))
          return name;
    } catch (final RuntimeException unreadable) {
      // someone changed the value by hand: the default name is a true answer too
    }
    return null;
  }

  private static int inheritedCount(final DocumentType type, final String property) {
    int count = 0;
    for (final DocumentType parent : type.getSuperTypes())
      if (parent.getPolymorphicPropertyIfExists(property) != null)
        ++count;
    return Math.max(count, 1);
  }
}

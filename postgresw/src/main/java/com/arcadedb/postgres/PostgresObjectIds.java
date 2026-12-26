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
package com.arcadedb.postgres;

import com.arcadedb.query.postgresql.eval.ObjectText;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The OIDs behind the values of {@code regclass} and {@code regtype}, which the language holds as the names that PostgreSQL prints
 * and the binary format sends as numbers (fork issue #722). They are read from {@code pg_class} and {@code pg_type} as the session
 * itself reads them, when first asked for, so they are the numbers that a query of the client gets.
 */
final class PostgresObjectIds {
  private final Function<String, List<Result>> catalog;
  private final BooleanSupplier                searchPathSkips;
  private       Objects                        relations;
  private       Objects                        types;
  private       Objects                        namespaces;

  /** A row of {@code pg_class} or {@code pg_type}; {@code element} is the OID of the element of an array type, else 0. */
  private record Row(String name, boolean builtIn, long element) {
  }

  private record Objects(Map<String, Long> byName, Map<Long, Row> byOid) {
  }

  /**
   * @param catalog         the rows of a query of the emulated catalog
   * @param searchPathSkips whether the {@code search_path} of the session leaves out the schema of the tables
   */
  PostgresObjectIds(final Function<String, List<Result>> catalog, final BooleanSupplier searchPathSkips) {
    this.catalog = catalog;
    this.searchPathSkips = searchPathSkips;
  }

  static boolean is(final PostgresType type) {
    return type == PostgresType.REGCLASS || type == PostgresType.REGTYPE || type == PostgresType.REGNAMESPACE;
  }

  /**
   * The OID of the object that {@code written} names, as PostgreSQL prints it or as a number.
   *
   * @throws PostgreSQLEvaluationException when the catalog shows no such object
   */
  long oid(final PostgresType type, final String written) {
    if (isNumber(written))
      return Long.parseLong(written);
    if ("-".equals(written))
      return 0L;
    String name = written;
    String prefix = "";
    if (type == PostgresType.REGTYPE && name.endsWith("[]")) {
      name = name.substring(0, name.length() - 2);
      prefix = "_";
    }
    final boolean qualified = name.startsWith("public.");
    if (qualified)
      name = name.substring("public.".length());
    final boolean quoted = name.length() > 1 && name.startsWith("\"") && name.endsWith("\"") && !"\"char\"".equals(name);
    if (quoted)
      name = name.substring(1, name.length() - 1).replace("\"\"", "\"");
    if (type == PostgresType.REGTYPE && !quoted && !qualified)
      for (final PostgresType each : PostgresType.values())
        if (!each.isArrayType() && each.sqlName().equals(name)) {
          name = each.typeName;
          break;
        }
    // the array type of a type of the schema has another name when a type has the one with one underscore
    final Long element = prefix.isEmpty() ? null : objects(type).byName().get(name);
    if (element != null && !objects(type).byOid().get(element).builtIn())
      for (final Map.Entry<Long, Row> entry : objects(type).byOid().entrySet())
        if (entry.getValue().element() == element.longValue())
          return entry.getKey();
    // a type of the schema of the tables that a built-in type of its name hides
    if (qualified && type == PostgresType.REGTYPE)
      for (final Map.Entry<Long, Row> entry : objects(type).byOid().entrySet())
        if (!entry.getValue().builtIn() && entry.getValue().name().equals(prefix + name))
          return entry.getKey();
    Long oid = objects(type).byName().get(prefix + name);
    // a built-in type is of pg_catalog, so the schema of the tables does not have it
    if (qualified && type == PostgresType.REGTYPE && oid != null && objects(type).byOid().get(oid).builtIn())
      oid = null;
    if (oid == null)
      throw new PostgreSQLEvaluationException("0A000", "no OID is known for the " + type.typeName + " " + written
          + ": read it in the text format");
    return oid;
  }

  /** The name of the object with {@code oid} as PostgreSQL prints it, {@code -} for 0, or the number when there is none, as PostgreSQL does. */
  String name(final PostgresType type, final long oid) {
    if (oid == 0)
      return "-";
    final Row row = objects(type).byOid().get(oid);
    if (row == null)
      return Long.toString(oid);
    if (row.element() != 0)
      return name(type, row.element()) + "[]";
    final PostgresType builtIn = type == PostgresType.REGTYPE && row.builtIn() ? PostgresType.byName(row.name()) : null;
    if (builtIn != null)
      return builtIn.sqlName();
    // a row type named like an SQL spelling, as boolean, is quoted, or it would read back as the built-in type (fork issue #867)
    final String printed = type == PostgresType.REGTYPE ? PostgresCatalogIndexes.quoteIdentifier(row.name())
        : ObjectText.printed(row.name());
    // as PostgreSQL prints a type that a built-in one of the same name hides (fork issue #844), and one of a schema that the
    // search_path leaves out (fork issue #867)
    final Long found = type == PostgresType.REGTYPE ? objects(type).byName().get(row.name()) : null;
    final boolean qualified = found != null && found != oid && objects(type).byOid().get(found).builtIn()
        || type == PostgresType.REGTYPE && !row.builtIn() && searchPathSkips.getAsBoolean();
    return qualified ? "public." + printed : printed;
  }

  /** Whether a table, an index, a view, or a sequence of the schema of the tables has this OID. */
  boolean isRelation(final long oid) {
    return objects(PostgresType.REGCLASS).byOid().containsKey(oid);
  }

  /** Whether {@code text} is already what PostgreSQL prints for an object. */
  boolean prints(final PostgresType type, final String text) {
    try {
      return name(type, oid(type, text)).equals(text);
    } catch (final PostgreSQLEvaluationException unknown) {
      return false;
    }
  }

  static boolean isNumber(final String text) {
    if (text.isEmpty() || text.length() > 10)
      return false;
    for (int i = 0; i < text.length(); i++)
      if (text.charAt(i) < '0' || text.charAt(i) > '9')
        return false;
    return true;
  }

  private Objects objects(final PostgresType type) {
    if (type == PostgresType.REGCLASS) {
      if (relations == null)
        relations = read("SELECT oid, relname FROM pg_catalog.pg_class", "relname");
      return relations;
    }
    if (type == PostgresType.REGNAMESPACE) {
      if (namespaces == null)
        namespaces = read("SELECT oid, nspname FROM pg_catalog.pg_namespace", "nspname");
      return namespaces;
    }
    if (types == null) {
      types = read("SELECT oid, typname, typnamespace, typcategory, typelem FROM pg_catalog.pg_type", "typname");
      // the two pseudo-types that the language reports and pg_type here does not list
      for (final Map.Entry<String, Long> pseudo : Map.of("unknown", 705L, "record", 2249L).entrySet()) {
        types.byName().put(pseudo.getKey(), pseudo.getValue());
        types.byOid().put(pseudo.getValue(), new Row(pseudo.getKey(), true, 0));
      }
    }
    return types;
  }

  private Objects read(final String query, final String nameColumn) {
    final Objects read = new Objects(new HashMap<>(), new HashMap<>());
    for (final Result row : catalog.apply(query)) {
      final String name = row.getProperty(nameColumn).toString();
      final long oid = ((Number) row.getProperty("oid")).longValue();
      final Object namespace = row.getProperty("typnamespace");
      final boolean builtIn = namespace != null && ((Number) namespace).intValue() == PostgresTypeCatalog.PG_CATALOG_OID;
      final boolean array = "A".equals(row.getProperty("typcategory")) && name.startsWith("_");
      read.byOid().put(oid, new Row(name, builtIn, array ? ((Number) row.getProperty("typelem")).longValue() : 0));
      // a built-in type wins over the row type of a relation of the same name
      if (builtIn)
        read.byName().put(name, oid);
      else
        read.byName().putIfAbsent(name, oid);
    }
    return read;
  }
}

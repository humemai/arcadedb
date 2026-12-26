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
package com.arcadedb.query.postgresql.eval;

import com.arcadedb.query.postgresql.catalog.CatalogOids;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.schema.DocumentType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The numbers behind the values of {@code regclass}, {@code regtype} and {@code regnamespace} (fork issue #1011). Such a value is
 * held as the name that PostgreSQL prints; its OID, which {@link CatalogOids} gives, is read here where a statement needs it.
 * The schema is walked at most once for each kind of object, whatever the number of rows.
 */
final class ObjectNumbers {
  private final RelationalCatalog       catalog;
  private       Map<String, Long>       relations;
  private       Map<Long, String>       relationsByOid;
  private       Map<String, Long>       types;
  private       Map<Long, String>       typesByOid;

  ObjectNumbers(final RelationalCatalog catalog) {
    this.catalog = catalog;
  }

  /** The OID of what a value of the type {@code kind} names. */
  long oid(final String kind, final String printed) {
    if ("-".equals(printed))
      return 0;
    if (isNumber(printed))
      return number(printed);
    final Long oid = switch (kind) {
      case "regclass" -> relations().get(unqualified(printed));
      case "regtype" -> types().get(printed);
      default -> namespace(printed);
    };
    if (oid == null)
      throw PostgreSQLEvaluationException.withHint("0A000", "The OID of the " + kind + " " + printed + " is not known",
          "Read it from the catalog, as in SELECT oid FROM pg_class WHERE relname = 'name'");
    return oid;
  }

  /** What PostgreSQL prints for the OID as a value of the type {@code kind}: the name, {@code -} for 0, or the number. */
  String name(final String kind, final long oid) {
    if (oid == 0)
      return "-";
    final String name = switch (kind) {
      case "regclass" -> {
        relations();
        final String relation = relationsByOid.get(oid);
        yield relation == null ? null : qualified(relation);
      }
      case "regtype" -> {
        types();
        yield typesByOid.get(oid);
      }
      default -> oid == CatalogOids.PUBLIC_NAMESPACE ? "public"
          : oid == CatalogOids.PG_CATALOG_NAMESPACE ? "pg_catalog"
          : oid == CatalogOids.INFORMATION_NAMESPACE ? "information_schema" : null;
    };
    return name != null ? name : Long.toString(oid);
  }

  /** {@code 'name'::regnamespace}. */
  String namespaceName(final String written) {
    final String text = written.strip();
    if ("-".equals(text))
      return text;
    if (isNumber(text))
      return name("regnamespace", number(text));
    final List<Identifier> parts = RegClass.parse(text);
    if (parts == null || parts.size() != 1)
      throw new PostgreSQLEvaluationException("42602", "invalid name syntax");
    final Identifier schema = parts.get(0);
    if ("pg_catalog".equals(schema.folded()) || "information_schema".equals(schema.folded()))
      return schema.folded();
    if (catalog == null || !catalog.isSchema(schema))
      throw new PostgreSQLEvaluationException("3F000", "schema \"" + schema.folded() + "\" does not exist");
    return RelationalCatalog.SCHEMA;
  }

  private static Long namespace(final String printed) {
    return switch (printed) {
      case "public" -> (long) CatalogOids.PUBLIC_NAMESPACE;
      case "pg_catalog" -> (long) CatalogOids.PG_CATALOG_NAMESPACE;
      case "information_schema" -> (long) CatalogOids.INFORMATION_NAMESPACE;
      default -> null;
    };
  }

  static boolean isNumber(final String text) {
    if (text.isEmpty() || text.length() > 10)
      return false;
    for (int i = 0; i < text.length(); i++)
      if (text.charAt(i) < '0' || text.charAt(i) > '9')
        return false;
    return true;
  }

  private static long number(final String digits) {
    final long oid = Long.parseLong(digits);
    if (oid > 0xFFFF_FFFFL)
      throw new PostgreSQLEvaluationException("22003", "value \"" + digits + "\" is out of range for type oid");
    return oid;
  }

  private static String unqualified(final String printed) {
    return printed.startsWith(RelationalCatalog.SCHEMA + ".") ? printed.substring(RelationalCatalog.SCHEMA.length() + 1) : printed;
  }

  private String qualified(final String printed) {
    return RegClass.searchPathSkips(catalog) ? RelationalCatalog.SCHEMA + "." + printed : printed;
  }

  /** The relations by what a {@code regclass} prints for them, without a schema. */
  private Map<String, Long> relations() {
    if (relations != null)
      return relations;
    final Map<String, Long> found = new LinkedHashMap<>();
    if (catalog != null && catalog.database() != null) {
      final Map<String, Table> tables = new HashMap<>();
      for (final Table table : catalog.readableBy(catalog.database()).tables())
        tables.put(table.name(), table);
      final List<DocumentType> readable = new ArrayList<>(tables.size());
      tables.values().forEach(table -> readable.add(table.documentType()));
      readable.sort(Comparator.comparing(DocumentType::getName));
      final Set<Integer> used = new HashSet<>();
      for (final DocumentType type : readable) {
        final int oid = CatalogOids.relation(type.getName());
        used.add(oid);
        found.put(RegClass.printed(type.getName()), (long) oid);
      }
      for (final Views view : Views.all(catalog.database()))
        found.putIfAbsent(RegClass.printed(view.name()), (long) CatalogOids.relation(view.name()));
      for (final CatalogOids.Index index : CatalogOids.indexes(readable, tables, used))
        found.putIfAbsent(RegClass.printed(index.name()), (long) index.oid());
      for (final DocumentType type : readable)
        for (final RegClass.Sequence sequence : RegClass.sequencesOf(tables.get(type.getName())))
          found.putIfAbsent(RegClass.printed(sequence.name()), (long) CatalogOids.sequence(sequence.name()));
      for (final Sequences.Named named : Sequences.named(catalog.database()))
        found.putIfAbsent(RegClass.printed(named.name()), (long) CatalogOids.sequence(named.name()));
      // and every other name that a regclass finds, which the catalog does not list: a table that the user cannot read, and a
      // second name of the same index
      for (final Table table : catalog.tables()) {
        found.putIfAbsent(RegClass.printed(table.name()), (long) CatalogOids.relation(table.name()));
        final List<String> indexes = new ArrayList<>(DeclaredIndexes.of(table.documentType()).keySet());
        RegClass.keys(table).forEach(key -> indexes.add(key.name()));
        for (final String index : indexes)
          if (!found.containsKey(RegClass.printed(index)))
            found.put(RegClass.printed(index), (long) CatalogOids.free("index:" + index, used));
        for (final RegClass.Sequence sequence : RegClass.sequencesOf(table))
          found.putIfAbsent(RegClass.printed(sequence.name()), (long) CatalogOids.sequence(sequence.name()));
      }
    }
    relationsByOid = new HashMap<>();
    found.forEach((name, oid) -> relationsByOid.putIfAbsent(oid, name));
    relations = found;
    return relations;
  }

  /** The types by what a {@code regtype} prints for them. */
  private Map<String, Long> types() {
    if (types != null)
      return types;
    final Map<String, Long> found = new LinkedHashMap<>();
    CatalogOids.BUILT_IN_TYPES.forEach((name, type) -> {
      // the name that regtype prints: the SQL spelling where the language has the type, else the name in pg_type
      final PgType known = PgType.byName(List.of(name));
      final String shown = known == null ? name : known.displayName();
      found.put(shown, (long) type.oid());
      if (type.array() != 0)
        found.put(shown + "[]", (long) type.array());
    });
    // the two pseudo-types that pg_typeof answers
    found.put("unknown", 705L);
    found.put("record", 2249L);
    if (catalog != null && catalog.database() != null) {
      // as the cast of a text prints them: a row type with its schema when the search_path leaves that out, an enum type without
      for (final EnumTypes enumType : EnumTypes.all(catalog.database()))
        schemaType(found, Format.quoteIdent(enumType.name()), CatalogOids.enumType(enumType.name()));
      for (final Table table : catalog.tables())
        schemaType(found, qualified(Format.quoteIdent(table.name())), CatalogOids.rowType(table.name()));
      for (final Views view : Views.all(catalog.database()))
        schemaType(found, qualified(Format.quoteIdent(view.name())), CatalogOids.rowType(view.name()));
    }
    typesByOid = new HashMap<>();
    found.forEach((name, oid) -> typesByOid.putIfAbsent(oid, name));
    types = found;
    return types;
  }

  /** A type of the schema and its array type, under what {@code regtype} prints for each. */
  private static void schemaType(final Map<String, Long> found, final String printed, final int oid) {
    found.putIfAbsent(printed, (long) oid);
    found.putIfAbsent(printed + "[]", (long) CatalogOids.arrayType(oid));
  }
}

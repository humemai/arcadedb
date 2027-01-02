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

import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.database.Database;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedSchemaException;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedTableException;
import com.arcadedb.query.postgresql.SessionSettings;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationSizes;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.Views;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code to_regclass} and the cast {@code ::regclass} of the {@code postgresql} language (fork issue #247): the relation a name
 * names, read as PostgreSQL reads it ({@code public.users}, {@code users}, {@code "Users"}). A relation is a table, an index that
 * {@code CREATE INDEX} named, or the sequence of a {@code serial} column, which the catalog lists too. The language has no OIDs, so
 * the value is the name as PostgreSQL prints a {@code regclass}: bare, and quoted where it has to be.
 */
public final class RegClass {
  /** The default PostgreSQL shows for a {@code serial} column, {@code nextval('users_id_seq'::regclass)}. */
  private static final Pattern SERIAL_DEFAULT = Pattern.compile("nextval\\('((?:[^']|'')+)'::regclass\\)");

  private RegClass() {
  }

  /**
   * The relation {@code written} names, or NULL ({@code to_regclass}) or {@code 42P01} (the cast) when it names none. As PostgreSQL
   * prints it: with its schema when the {@code search_path} of the session leaves that out.
   */
  static String lookup(final RelationalCatalog catalog, final String written, final boolean required) {
    final String name = bareName(catalog, written, required);
    return name != null && SessionSettings.searchPathLeavesOut(RelationalCatalog.SCHEMA, catalog.databaseName())
        ? RelationalCatalog.SCHEMA + "." + name
        : name;
  }

  private static String bareName(final RelationalCatalog catalog, final String written, final boolean required) {
    final List<Identifier> parts = parse(written);
    if (parts == null) {
      if (required)
        throw new PostgreSQLEvaluationException("42602", "invalid name syntax");
      return null;
    }
    if (parts.size() > 2) {
      if (required)
        throw PostgreSQLEvaluationException.unsupported("A regclass of a name with a database is not supported");
      return null;
    }
    final Identifier relation = parts.get(parts.size() - 1);
    if (parts.size() == 2) {
      final Identifier schema = parts.get(0);
      if ("pg_catalog".equals(schema.text()) || "information_schema".equals(schema.text()))
        throw PostgreSQLEvaluationException.unsupported("A regclass of a relation of PostgreSQL's catalog is not supported: read pg_class");
      if (!catalog.isSchema(schema)) {
        if (required)
          throw new PostgreSQLUndefinedSchemaException(schema.text(), catalog.databaseName());
        return null;
      }
    }
    String found = find(catalog, relation);
    if (found == null)
      found = findKey(catalog, relation);
    // a name without a schema finds no relation of a schema that the search_path leaves out (fork issue #720)
    final boolean skipped = found != null && parts.size() == 1 && searchPathSkips(catalog);
    if (skipped)
      found = null;
    if (found != null)
      return printed(found);
    // PostgreSQL finds a name of its own catalog first, which the language does not list
    if (!skipped && parts.size() == 1 && relation.text().startsWith("pg_"))
      throw PostgreSQLEvaluationException.unsupported("A regclass of a relation of PostgreSQL's catalog is not supported: read pg_class");
    if (required) {
      final StringBuilder name = new StringBuilder();
      for (final Identifier part : parts)
        name.append(name.isEmpty() ? "" : ".").append(part.text());
      throw new PostgreSQLUndefinedTableException(name.toString());
    }
    return null;
  }

  /**
   * The comment on the relation that {@code written} names, or on its column with that number (fork issue #852), {@code null} for none.
   *
   * @param column the number of the column from 1, {@code null} for the relation itself
   */
  static String comment(final RelationalCatalog catalog, final String written, final Integer column) {
    // without the schema that lookup adds when the search_path leaves it out, as the names below are (fork issue #938)
    final String printed = bareName(catalog, written, true);
    for (final Table table : catalog.tables()) {
      if (printed(table.name()).equals(printed)) {
        if (column == null)
          return Comments.ofTable(table.documentType());
        final List<Column> columns = table.listedColumns();
        return column < 1 || column > columns.size() ? null : Comments.ofColumn(table, columns.get(column - 1));
      }
      if (column == null)
        for (final String index : DeclaredIndexes.of(table.documentType()).keySet())
          if (printed(index).equals(printed))
            return Comments.ofIndex(table.documentType(), index);
    }
    if (column == null)
      for (final Views view : Views.all(catalog.database()))
        if (printed(view.name()).equals(printed))
          return Comments.ofView(catalog.database(), view.name());
    if (column == null) {
      for (final Sequences.Named named : Sequences.named(catalog.database()))
        if (printed(named.name()).equals(printed))
          return Comments.ofSequence(catalog.database(), named.key());
      for (final Table table : catalog.tables())
        for (final Sequence sequence : sequencesOf(table))
          if (printed(sequence.name()).equals(printed))
            return Comments.ofSequence(catalog.database(), sequence.key());
    }
    return null;
  }

  /** The key of the counter of the sequence of this name, one of its own or that of a column, {@code null} when there is none. */
  public static String sequenceKey(final RelationalCatalog catalog, final String name) {
    final Sequences.Named named = Sequences.named(catalog.database(), name);
    if (named != null)
      return named.key();
    final Sequence column = columnSequence(catalog, name);
    return column == null ? null : column.key();
  }

  /** The comments of the sequences that have one, by the name of the sequence. */
  public static Map<String, String> sequenceComments(final RelationalCatalog catalog) {
    final Database database = catalog.database();
    if (!Comments.hasSequenceComments(database))
      return Map.of();
    final Map<String, String> keys = new HashMap<>();
    Sequences.named(database).forEach(named -> keys.put(named.name(), named.key()));
    catalog.tables().forEach(table -> sequencesOf(table).forEach(sequence -> keys.put(sequence.name(), sequence.key())));
    final Map<String, String> comments = new HashMap<>();
    keys.forEach((name, key) -> {
      final String comment = Comments.ofSequence(database, key);
      if (comment != null)
        comments.put(name, comment);
    });
    return comments;
  }

  /** What a size function answers for the relation that {@code written} names (fork issue #852); a sequence and a view take no file. */
  static long size(final RelationalCatalog catalog, final String function, final String written) {
    // without the schema that lookup adds when the search_path leaves it out, as the names below are (fork issue #938)
    final String printed = bareName(catalog, written, true);
    for (final Table table : catalog.tables()) {
      if (printed(table.name()).equals(printed))
        return RelationSizes.ofTable(catalog.database(), function, table.documentType());
      for (final Map.Entry<String, DeclaredIndexes.Index> index : DeclaredIndexes.of(table.documentType()).entrySet())
        if (printed(index.getKey()).equals(printed))
          return RelationSizes.ofIndex(catalog.database(), function, !index.getValue().engine() ? null : index.getValue().partial()
              ? DeclaredIndexes.partialIndexOf(table.documentType(), index.getValue().columns(), index.getValue().predicate())
              : table.documentType().getPolymorphicIndexByProperties(index.getValue().columns().toArray(new String[0])));
      for (final Table.Key key : keys(table))
        if (printed(key.name()).equals(printed))
          return RelationSizes.ofIndex(catalog.database(), function, indexOf(table, key));
    }
    return 0;
  }

  /**
   * Whether the {@code search_path} of the session leaves out the schema of the tables for a name of the client's statement. A view
   * names what it named when it was made ({@link RelationalCatalog#asMade}).
   */
  static boolean searchPathSkips(final RelationalCatalog catalog) {
    return !catalog.isAsMade() && SessionSettings.searchPathLeavesOut(RelationalCatalog.SCHEMA, catalog.databaseName());
  }

  /** The relation that the text names without a schema, {@code null} when it names a schema or is no name. */
  public static String unqualifiedName(final String written) {
    final List<Identifier> parts = parse(written);
    return parts != null && parts.size() == 1 ? parts.get(0).text() : null;
  }

  /** Whether the schema of the tables has a relation of this name: a table, a view, an index, or a sequence. */
  public static boolean isRelation(final RelationalCatalog catalog, final Identifier relation) {
    return find(catalog, relation) != null || Views.find(catalog.database(), relation.text()) != null;
  }

  /**
   * The sequence of a {@code serial} or identity column (fork issue #477).
   *
   * @param name   the name as PostgreSQL prints it, {@code users_id_seq}
   * @param key    the key of the counter ({@link Sequences})
   * @param table  the table of the column
   * @param column the column
   */
  public record Sequence(String name, String key, String table, String column) {
  }

  /**
   * The sequence that {@code written} names, as {@code nextval('users_id_seq')} writes it.
   *
   * @throws PostgreSQLUndefinedTableException ({@code 42P01}) when no relation has the name, and a {@code 42809} error when the
   *                                           relation is no sequence
   */
  public static Sequence sequence(final RelationalCatalog catalog, final String written) {
    final String printed = bareName(catalog, written, true);
    for (final Table table : catalog.tables())
      for (final Sequence sequence : sequencesOf(table))
        if (printed(sequence.name()).equals(printed))
          return sequence;
    for (final Sequences.Named named : Sequences.named(catalog.database()))
      if (printed(named.name()).equals(printed))
        return new Sequence(named.name(), named.key(), null, null);
    throw new PostgreSQLEvaluationException("42809", "cannot open relation \"" + printed + "\"");
  }

  /** Whether the schema of the tables has a sequence of this name, one of a {@code serial} or identity column or one of its own. */
  public static boolean isSequence(final RelationalCatalog catalog, final Identifier relation) {
    return catalog.tables().stream().flatMap(table -> sequencesOf(table).stream()).anyMatch(each -> matches(each.name(), relation))
        || Sequences.named(catalog.database()).stream().anyMatch(each -> matches(each.name(), relation));
  }

  /** The sequence of this name that belongs to a {@code serial} or identity column, {@code null} when there is none. */
  public static Sequence columnSequence(final RelationalCatalog catalog, final String name) {
    for (final Table table : catalog.tables())
      for (final Sequence sequence : sequencesOf(table))
        if (sequence.name().equals(name))
          return sequence;
    return null;
  }

  /** The sequence of the column of the table, {@code null} for a column that has none. */
  static Sequence sequenceOf(final Table table, final String column) {
    for (final Sequence sequence : sequencesOf(table))
      if (sequence.column().equals(column))
        return sequence;
    return null;
  }

  static List<Sequence> sequencesOf(final Table table) {
    final List<Sequence> out = new ArrayList<>();
    for (final Column column : table.listedColumns()) {
      if (column.property() == null || table.documentType().getPropertyIfExists(column.property()) == null)
        continue;
      final String key = Sequences.keyOf(table.documentType().getProperty(column.property()).getDefaultValueDefinition());
      if (key == null)
        continue;
      final String name = column.isSerial() ? sequenceOf(column.defaultText())
          : Sequences.identityName(table.documentType().getProperty(column.property()), table.name(), column.name());
      if (name != null)
        out.add(new Sequence(name, key, table.name(), column.name()));
    }
    return out;
  }

  /** The name of the table, index, sequence, or view that {@code relation} names, or null. */
  private static String find(final RelationalCatalog catalog, final Identifier relation) {
    final Table table = catalog.findTable(relation);
    if (table != null)
      return table.name();
    for (final Table each : catalog.tables()) {
      for (final String index : DeclaredIndexes.of(each.documentType()).keySet())
        if (matches(index, relation))
          return index;
      for (final Sequence sequence : sequencesOf(each))
        if (matches(sequence.name(), relation))
          return sequence.name();
    }
    for (final Sequences.Named named : Sequences.named(catalog.database()))
      if (matches(named.name(), relation))
        return named.name();
    for (final Views view : Views.all(catalog.database()))
      if (matches(view.name(), relation))
        return view.name();
    return null;
  }

  /** The name of the primary key or of the unique key that {@code relation} names, which its index has, or null. */
  private static String findKey(final RelationalCatalog catalog, final Identifier relation) {
    for (final Table table : catalog.tables())
      for (final Table.Key key : keys(table))
        if (matches(key.name(), relation))
          return key.name();
    return null;
  }

  /** The index behind a key, {@code null} for a key over the record id, which has none. */
  private static TypeIndex indexOf(final Table table, final Table.Key key) {
    // in the order of the key, which is that of the index; the ends of an edge are indexed as what they are stored as
    final String[] properties = key.columns().stream().map(name -> EdgeEndpoints.endPropertyOf(table.documentType(), name) != null
        ? EdgeEndpoints.endPropertyOf(table.documentType(), name)
        : table.listedColumns().stream().filter(column -> column.name().equals(name)).map(Column::property).findFirst().orElse(null))
        .filter(Objects::nonNull).toArray(String[]::new);
    return properties.length == key.columns().size() ? table.documentType().getPolymorphicIndexByProperties(properties) : null;
  }

  static List<Table.Key> keys(final Table table) {
    final List<Table.Key> keys = new ArrayList<>(table.uniqueKeys());
    if (table.primaryKey() != null)
      keys.add(table.primaryKey());
    return keys;
  }

  private static boolean matches(final String name, final Identifier relation) {
    return relation.quoted() ? name.equals(relation.text()) : name.equalsIgnoreCase(relation.text());
  }

  /** The name of the sequence a {@code serial} default reads, without quotes; {@code null} for any other default. */
  public static String sequenceOf(final String defaultText) {
    final Matcher matcher = SERIAL_DEFAULT.matcher(defaultText);
    if (!matcher.matches())
      return null;
    final String name = matcher.group(1).replace("''", "'");
    return name.length() > 1 && name.startsWith("\"") && name.endsWith("\"") ?
        name.substring(1, name.length() - 1).replace("\"\"", "\"") : name;
  }

  /** A name as a {@code regclass} prints it: quoted unless it is lower case letters, digits, and underscores. */
  public static String printed(final String name) {
    return name.matches("[a-z_][a-z0-9_$]*") ? name : "\"" + name.replace("\"", "\"\"") + "\"";
  }

  /**
   * The parts of a qualified name as PostgreSQL's {@code stringToQualifiedNameList} reads them: separated by dots, folded to lower
   * case unless quoted. Null for a text that is no name.
   */
  static List<Identifier> parse(final String text) {
    final List<Identifier> parts = new ArrayList<>();
    final int length = text.length();
    int i = 0;
    while (true) {
      while (i < length && Character.isWhitespace(text.charAt(i)))
        i++;
      if (i >= length)
        return null;
      if (text.charAt(i) == '"') {
        final StringBuilder part = new StringBuilder();
        i++;
        while (true) {
          if (i >= length)
            return null;
          final char c = text.charAt(i++);
          if (c != '"')
            part.append(c);
          else if (i < length && text.charAt(i) == '"') {
            part.append('"');
            i++;
          } else
            break;
        }
        if (part.isEmpty())
          return null;
        parts.add(Identifier.quoted(part.toString()));
      } else {
        final int start = i;
        while (i < length && text.charAt(i) != '.' && text.charAt(i) != '"' && !Character.isWhitespace(text.charAt(i)))
          i++;
        if (i == start)
          return null;
        parts.add(Identifier.unquoted(text.substring(start, i).toLowerCase(Locale.ROOT)));
      }
      while (i < length && Character.isWhitespace(text.charAt(i)))
        i++;
      if (i >= length)
        return parts;
      if (text.charAt(i) != '.')
        return null;
      i++;
    }
  }
}

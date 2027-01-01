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

import com.arcadedb.database.Document;
import com.arcadedb.database.Identifiable;
import com.arcadedb.query.postgresql.eval.ForwardedParameters;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultInternal;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * The answer of a statement that a replica forwards to the leader, rebuilt on the replica as the {@link PostgreSQLResultSet} that
 * the leader had (fork issue #868). Rows in the JSON of the HTTP API lose the types of their columns and of their values.
 * <p>
 * A statement with rows is forwarded under the language {@link #LANGUAGE}, which asks the leader for them with the types of the
 * columns and each value with its class, as {@link ForwardedParameters} writes it. A leader that does not know the name refuses the
 * statement before it runs. The same name goes with the settings of a session ({@link ForwardedSession}), for a statement
 * without rows too.
 */
public final class ForwardedAnswer {
  /** The language of a forwarded statement whose answer is wanted with its types. */
  public static final String LANGUAGE = "postgresql-typed-rows";
  /** The member of the leader's response that holds the typed answer. */
  public static final String FIELD    = "postgresql";

  private ForwardedAnswer() {
  }

  /** The answer as the leader sends it; {@code null} when it has more rows than {@code maxRows}, which bounds it if positive. */
  public static JSONObject toJSON(final PostgreSQLResultSet answer, final int maxRows, final Consumer<Result> held) {
    final List<PostgreSQLResultSet.Column> columns = answer.typed().columns();
    final List<String> keys = PostgreSQLResultSet.uniqueKeys(columns);

    final JSONArray header = new JSONArray();
    for (final PostgreSQLResultSet.Column column : columns) {
      final JSONObject description = new JSONObject().put("name", column.name()).put("type", column.typeName());
      if (column.table() != null)
        description.put("table", column.table()).put("ordinal", column.ordinal());
      header.put(description);
    }

    final JSONArray rows = new JSONArray();
    final Object[] values = new Object[keys.size()];
    while (answer.hasNext()) {
      if (maxRows > 0 && rows.length() == maxRows)
        return null;
      final Result row = answer.next();
      held.accept(row);
      for (int i = 0; i < values.length; i++)
        values[i] = sendable(row.getProperty(keys.get(i)), columns.get(i).typeName());
      // each value with its class, as the parameters of the statement went the other way (fork issue #341)
      rows.put(ForwardedParameters.encode(null, values, () -> true));
    }

    // the statement's own limit, for the row limit of the replica; a replica that does not know the member reads past it
    return new JSONObject().put("columns", header).put("rows", rows).put("affected", answer.affectedRows())
        .put("returnsRows", answer.returnsRows()).put("limit", answer.getStatementLimit())
        .put("notices", new JSONArray(answer.notices()));
  }

  /** The leader's answer of a statement that was forwarded under {@link #LANGUAGE}. */
  public static PostgreSQLResultSet fromJSON(final JSONObject response) {
    final JSONObject answer = response.getJSONObject(FIELD);
    final JSONArray header = answer.getJSONArray("columns");
    final List<PostgreSQLResultSet.Column> columns = new ArrayList<>(header.length());
    for (int i = 0; i < header.length(); i++) {
      final JSONObject column = header.getJSONObject(i);
      columns.add(new PostgreSQLResultSet.Column(column.getString("name"), column.getString("type"),
          column.getString("table", null), column.getInt("ordinal", 0),
          // the modifier is for planning a query that reads another one, and nothing plans over an answer
          null));
    }

    final List<String> keys = PostgreSQLResultSet.uniqueKeys(columns);
    final PostgreSQLResultSet result = forwarded(columns);
    final ZoneId zone = SessionTimeZone.ofInstants();
    final JSONArray rows = answer.getJSONArray("rows");
    for (int r = 0; r < rows.length(); r++) {
      final Map<String, Object> values = ForwardedParameters.decode(rows.getString(r));
      final ResultInternal row = new ResultInternal();
      for (int i = 0; i < keys.size(); i++)
        // an instant in the zone of this session, as a statement that runs here answers it: the leader sends the instant, not its text
        row.setProperty(keys.get(i), SessionTimeZone.shownValue(values.get(Integer.toString(i)), zone));
      result.add(row);
    }
    result.withAffectedRows(answer.getLong("affected")).withStatementLimit(answer.getInt("limit", 0));
    result.forCaller();
    // a leader of an older build does not send them
    final JSONArray told = answer.getJSONArray("notices", null);
    if (told != null) {
      final List<String> notices = new ArrayList<>(told.length());
      for (int i = 0; i < told.length(); i++)
        notices.add(told.getString(i));
      result.withNotices(notices);
    }
    return answer.getBoolean("returnsRows") ? result : result.rowless();
  }

  /** The answer of a forwarded statement without rows, from the one {@code count} of what it changed that the leader sends. */
  public static PostgreSQLResultSet command(final ResultSet rows) {
    final PostgreSQLResultSet result = forwarded(List.of(new PostgreSQLResultSet.Column("count", "int8")));
    long affected = 0;
    while (rows.hasNext()) {
      final Result row = rows.next();
      if (row.getProperty("count") instanceof Number count)
        affected = count.longValue();
      result.add((ResultInternal) row);
    }
    return result.withAffectedRows(affected).rowless();
  }

  private static PostgreSQLResultSet forwarded(final List<PostgreSQLResultSet.Column> columns) {
    return new PostgreSQLResultSet(columns, new PostgreSQLResultSet.Plan(List.of("FORWARDED to the leader"))).forwarded();
  }

  /** As {@link #sendable(Object)}; a {@code jsonb} value goes as its text, which the limit on nesting of a parameter is not for. */
  private static Object sendable(final Object value, final String typeName) {
    return "jsonb".equals(typeName) && (value instanceof Map || value instanceof Collection) ? new Jsonb.Scalar(value)
        : sendable(value);
  }

  /**
   * A value as it can be sent: a link as its text and an embedded record as its map, which is what the wire writes for them, and an
   * array of shorts as a list, also inside a list, a set, or a map.
   */
  private static Object sendable(final Object value) {
    return switch (value) {
      case null -> null;
      case JSONObject json -> json;
      case Document document -> sendable(document.toJSON().toMap());
      case Identifiable link -> link.toString();
      case Map<?, ?> map -> {
        final Map<Object, Object> copy = new LinkedHashMap<>();
        map.forEach((key, member) -> copy.put(key, sendable(member)));
        yield copy;
      }
      case Collection<?> items -> items.stream().map(ForwardedAnswer::sendable).collect(Collectors.toList());
      case short[] numbers -> {
        final List<Short> copy = new ArrayList<>(numbers.length);
        for (final short number : numbers)
          copy.add(number);
        yield copy;
      }
      default -> value;
    };
  }
}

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

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.SessionTimeZone;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rule of {@link NeverFails}: every function and every cast of its list has a value for each edge value of its types, in the zones at both
 * ends of the day. {@code PostgreSQLNeverFailsAgainstPostgresTest} runs the same statements on PostgreSQL 18.
 */
public class NeverFailsTest extends TestHelper {
  private static final List<String> TEXTS = List.of("''", "' '", "'\\'", "'%_'", "'a'", "'\u00c4\u00df\u0130\u0131\u01c5\ufb01'",
      "'e\u0301\ud83d\ude00'", "repeat('xY ', 5000)");
  private static final List<String> TIMES = List.of("0001-01-01 00:00:00", "9999-12-31 23:59:59.999999", "infinity", "-infinity", "2024-02-29 12:00:00",
      "1969-12-31 23:59:59.999999", "2026-03-29 02:30:00", "2026-10-25 02:30:00");
  /** By type, its name and its edge values. A listed type without any fails the test. */
  private static final Map<PgType, Edges> EDGES = new EnumMap<>(Map.ofEntries(
      edges(PgType.BOOL, "boolean", "true", "false"),
      edges(PgType.INT2, "smallint", "'-32768'", "'-1'", "'0'", "'32767'"),
      edges(PgType.INT4, "integer", "'-2147483648'", "'-1'", "'0'", "'2147483647'"),
      edges(PgType.INT8, "bigint", "'-9223372036854775808'", "'-1'", "'0'", "'9223372036854775807'"),
      edges(PgType.NUMERIC, "numeric", "'0'", "'-0.00'", "'1e1000'", "'-1e1000'", "'1e-1000'", "'-9223372036854775809'", "'0.1'"),
      edges(PgType.FLOAT4, "real", "'NaN'", "'Infinity'", "'-Infinity'", "'3.4028235e38'", "'-3.4028235e38'", "'1e-45'", "'-0'"),
      edges(PgType.FLOAT8, "double precision", "'NaN'", "'Infinity'", "'-Infinity'", "'1.7976931348623157e308'", "'-1.7976931348623157e308'", "'5e-324'",
          "'-0'"),
      Map.entry(PgType.TEXT, new Edges("text", TEXTS)),
      Map.entry(PgType.VARCHAR, new Edges("varchar", TEXTS)),
      edges(PgType.BPCHAR, "char(6)", "''", "' a'", "'\\'", "'\u00c4\u00df\u0130'", "'abcdef'"),
      Map.entry(PgType.DATE, new Edges("date", TIMES.stream().map(time -> "'" + time.split(" ")[0] + "'").toList())),
      Map.entry(PgType.TIMESTAMP, new Edges("timestamp", TIMES.stream().map(time -> "'" + time + "'").toList())),
      Map.entry(PgType.TIMESTAMPTZ, new Edges("timestamptz", TIMES.stream().map(time -> "'" + time + (time.endsWith("y") ? "'" : "+00'")).toList())),
      edges(PgType.TIME, "time", "'00:00'", "'23:59:59.999999'"),
      edges(PgType.INTERVAL, "interval", "'0'", "'-1 month 3 days -04:05:06.789'", "'100000 years'", "'-100000 years'"),
      edges(PgType.UUID, "uuid", "'00000000-0000-0000-0000-000000000000'", "'ffffffff-ffff-ffff-ffff-ffffffffffff'"),
      edges(PgType.JSON, "json", "'null'", "'{\"a\": [1, 1e1000, \"\\u00e9\"], \"a\": {}}'", "'\"\"'"),
      edges(PgType.JSONB, "jsonb", "'null'", "'{\"a\": [1, 1e300, \"\\u00e9\"], \"a\": {}}'", "'\"\"'"),
      edges(PgType.ENUM, "mood", "'sad'", "'happy one'")));

  private record Edges(String type, List<String> values) {
  }

  private static Map.Entry<PgType, Edges> edges(final PgType type, final String name, final String... values) {
    return Map.entry(type, new Edges(name, List.of(values)));
  }

  /** The tables of the edge values. */
  public static List<String> tables() {
    final List<String> out = new ArrayList<>(List.of("CREATE TYPE mood AS ENUM ('sad', 'happy one')"));
    EDGES.forEach((type, edges) -> {
      out.add("CREATE TABLE edge_" + type.typeName() + " (id integer PRIMARY KEY, v " + edges.type() + ")");
      out.add("INSERT INTO edge_" + type.typeName() + " VALUES (0, NULL)");
      for (int i = 0; i < edges.values().size(); i++)
        out.add("INSERT INTO edge_" + type.typeName() + " VALUES (" + (i + 1) + ", " + edges.values().get(i) + "::" + edges.type() + ")");
    });
    return out;
  }

  /** One statement for each function and cast of the list with each of its types, over all edge values, or pairs of them. */
  public static List<String> statements() {
    final List<String> out = new ArrayList<>();
    for (final NeverFails.Signature function : NeverFails.FUNCTIONS)
      for (final String unit : function.units() == null ? List.of("") : function.units().stream().sorted().toList())
        for (final PgType first : function.arguments().get(0))
          for (final PgType second : function.arguments().size() < 2 ? Set.of(first) : function.arguments().get(1)) {
            final String arguments = function.arguments().size() < 2 ? "a.v" : function.name().equals("||") ? "a.v || b.v" : "a.v, b.v";
            out.add(statement(switch (function.name()) {
              case "||" -> "(" + arguments + ")";
              case "extract" -> "extract(" + unit + " FROM " + arguments + ")";
              default -> function.name() + "(" + (unit.isEmpty() ? "" : "'" + unit + "', ") + arguments + ")";
            }, first, function.arguments().size() < 2 ? null : second));
          }
    NeverFails.CASTS.forEach((from, types) -> types.forEach(to -> out.add(statement("a.v::" + EDGES.get(to).type(), from, null))));
    return out;
  }

  private static String statement(final String value, final PgType first, final PgType second) {
    return "SELECT count(*) FROM edge_" + first.typeName() + " a" + (second == null ? "" : " CROSS JOIN edge_" + second.typeName() + " b") + " WHERE "
        + value + "::text IS NULL OR " + value + "::text = " + value + "::text";
  }

  @Test
  void everyListedFunctionAndCastHasAValueForEachEdgeValue() {
    for (final String sql : tables())
      database.command("postgresql", sql).close();
    final List<String> failed = new ArrayList<>();
    try {
      for (final String zone : List.of("UTC", "Pacific/Kiritimati", "Etc/GMT+12")) {
        SessionTimeZone.set(zone);
        for (final String sql : statements())
          try (final ResultSet rows = database.query("postgresql", sql)) {
            assertThat(((Number) rows.next().getProperty("count")).longValue()).as(sql).isPositive();
          } catch (final RuntimeException e) {
            failed.add(zone + ": " + sql + " -> " + e.getMessage());
          }
      }
    } finally {
      SessionTimeZone.clear();
    }
    assertThat(failed).isEmpty();
  }
}

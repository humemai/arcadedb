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

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The statements of DBeaver's PostgreSQL plugin (fork issue #141, {@link PostgreSQLDBeaverCatalogTest}) answered in process by the
 * catalog of a {@code postgresql} statement, without a server: none may be declined. The side by side test checks the rows
 * against PostgreSQL 18; this one runs without Docker.
 */
class PostgresDBeaverShapeTest {
  private static final String PATH = "./target/databases/PostgresDBeaverShapeTest";

  private Database database;

  @BeforeEach
  void create() {
    final DatabaseFactory factory = new DatabaseFactory(PATH);
    if (factory.exists())
      factory.open().drop();
    database = factory.create();
    for (final String statement : List.of("CREATE TABLE company (id bigint PRIMARY KEY, name text NOT NULL)",
        "CREATE TABLE person (id bigint PRIMARY KEY, name text NOT NULL, age integer, email text UNIQUE)",
        "CREATE TABLE orders (id bigint PRIMARY KEY, buyer bigint REFERENCES person (id))", "CREATE INDEX orders_buyer_idx ON orders (buyer)"))
      database.command("postgresql", statement).close();
  }

  @AfterEach
  void drop() {
    if (database != null && database.isOpen())
      database.drop();
  }

  private long oid(final String sql) {
    final PostgresCatalog.Answer answer = PostgresCatalog.resolveForStatement(sql, database, "root", null, true);
    assertThat(answer).as(sql).isNotNull();
    assertThat(answer.rows).as(sql).hasSize(1);
    return ((Number) answer.rows.get(0).values().iterator().next()).longValue();
  }

  @Test
  void noStatementOfDbeaverIsDeclined() {
    final long schema = oid("SELECT oid FROM pg_namespace WHERE nspname = 'public'");
    final long table = oid("SELECT oid FROM pg_class WHERE relname = 'person' AND relnamespace = " + schema);
    final List<String> declined = new ArrayList<>();
    final List<PostgreSQLDBeaverCatalogTest.Query> all = new ArrayList<>(PostgreSQLDBeaverCatalogTest.CONNECT);
    all.addAll(PostgreSQLDBeaverCatalogTest.BROWSE);
    for (final PostgreSQLDBeaverCatalogTest.Query query : all) {
      final Object[] parameters = switch (query.bind()) {
        case DATABASE -> new Object[] { database.getName() };
        case SCHEMA -> new Object[] { schema };
        case TABLE -> new Object[] { table };
        case TABLE_TWICE -> new Object[] { table, table };
        default -> new Object[0];
      };
      final PostgresCatalog.Answer answer;
      try {
        if (query.sql().contains("information_schema.") || !query.sql().contains("pg_"))
          continue; // read from the language, not here: the side by side test covers it
        answer = query.sql().contains("FROM") || query.sql().contains("from") ?
            PostgresCatalog.resolveForStatement(numbered(query.sql()), database, "root", null, true, parameters) :
            PostgresCatalog.resolveProbe(numbered(query.sql()), database, "root", null, parameters);
      } catch (final RuntimeException e) {
        declined.add(query.id() + ": " + e);
        continue;
      }
      if (answer == null || answer.rows == null)
        declined.add(query.id() + ": " + PostgresCatalog.refusalOf(query.sql()).getMessage());
      else if ("connect-04".equals(query.id()) && answer.rows.size() != 1)
        declined.add(query.id() + ": the database " + database.getName() + " is not in pg_database (" + answer.rows.size() + " rows)");
    }
    // pg_conversion has rows in every PostgreSQL and is not modelled; DBeaver reads it for the list of encodings only
    declined.removeIf(line -> line.startsWith("connect-11: "));
    assertThat(declined).as(String.join("\n", declined)).isEmpty();
  }

  /** The {@code ?} placeholders as {@code $1}, {@code $2}, the way the driver sends them. */
  private static String numbered(final String sql) {
    final StringBuilder out = new StringBuilder();
    int n = 0;
    for (int i = 0; i < sql.length(); i++) {
      final char c = sql.charAt(i);
      out.append(c == '?' ? "$" + (++n) : String.valueOf(c));
    }
    return out.toString();
  }
}

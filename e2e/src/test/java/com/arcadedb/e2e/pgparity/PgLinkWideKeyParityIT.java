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
package com.arcadedb.e2e.pgparity;

import com.arcadedb.query.postgresql.corpus.Values;
import com.arcadedb.query.postgresql.corpus.WriteOutcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A unique key or primary key of a link table that holds an end and other columns (fork issue #228): the {@code relations} table
 * of the agent audit, {@code UNIQUE (source_id, target_id, relation_type)}, and two more shapes. The same {@code CREATE TABLE}
 * and {@code INSERT} texts make the tables on the {@code postgresql} language and on a real PostgreSQL 18, then each write runs on
 * both sides in a transaction that is rolled back, with checks after it. Nothing is recorded in a file: the two outcomes of one
 * run have to be equal.
 */
class PgLinkWideKeyParityIT {
  private static final List<String> TABLES = List.of(
      // the key of statement M02 of the agent measure
      "CREATE TABLE entities (id BIGSERIAL PRIMARY KEY, name TEXT NOT NULL UNIQUE)",
      // statement M04 of the agent measure, as an agent wrote it
      "CREATE TABLE IF NOT EXISTS relations (     id SERIAL PRIMARY KEY,     source_id BIGINT NOT NULL REFERENCES entities(id),"
          + "     target_id BIGINT NOT NULL REFERENCES entities(id),     relation_type TEXT NOT NULL,"
          + "     weight DOUBLE PRECISION DEFAULT 1,     created_at TIMESTAMPTZ DEFAULT now(),"
          + "     UNIQUE (source_id, target_id, relation_type) )",
      "CREATE TABLE tagged (source_id bigint NOT NULL REFERENCES entities (id), target_id bigint NOT NULL REFERENCES entities (id), "
          + "tag text NOT NULL, PRIMARY KEY (tag, target_id, source_id), UNIQUE (source_id, target_id))",
      "CREATE TABLE ranked (source_id bigint NOT NULL REFERENCES entities (id) ON DELETE CASCADE, "
          + "target_id bigint NOT NULL REFERENCES entities (id) ON DELETE CASCADE, rank int NOT NULL, UNIQUE (source_id, rank), PRIMARY KEY (source_id, target_id))");

  private static final List<String> ROWS = List.of(
      "INSERT INTO entities (name) VALUES ('Alice'), ('Bob'), ('Acme')",
      "INSERT INTO relations (source_id, target_id, relation_type) VALUES (1, 3, 'works_at'), (2, 3, 'works_at'), (1, 2, 'knows'), "
          + "(1, 2, 'likes')",
      "INSERT INTO tagged VALUES (1, 2, 'friend')",
      "INSERT INTO ranked VALUES (1, 2, 1)");

  private static final String LINKS   = "SELECT source_id, target_id, relation_type, weight FROM relations "
      + "ORDER BY source_id, target_id, relation_type";
  private static final String NAMES   = "SELECT t.name, r.relation_type FROM relations r JOIN entities s ON s.id = r.source_id "
      + "JOIN entities t ON t.id = r.target_id WHERE s.name = 'Alice' ORDER BY t.name, r.relation_type";
  private static final String TAGGED  = "SELECT source_id, target_id, tag FROM tagged ORDER BY source_id, target_id, tag";
  private static final String RANKED  = "SELECT source_id, target_id, rank FROM ranked ORDER BY source_id, rank";
  private static final String KEYS    = "SELECT table_name, constraint_name, constraint_type FROM information_schema.table_constraints "
      + "WHERE table_name IN ('relations', 'tagged', 'ranked') AND constraint_type IN ('PRIMARY KEY', 'UNIQUE') "
      + "ORDER BY table_name, constraint_name";
  private static final String COLUMNS = "SELECT table_name, constraint_name, column_name, ordinal_position "
      + "FROM information_schema.key_column_usage WHERE table_name IN ('relations', 'tagged', 'ranked') "
      + "AND constraint_name NOT LIKE '%fkey' ORDER BY table_name, constraint_name, ordinal_position";

  /** One write and the queries that read what it left. */
  private record Write(String statement, List<String> checks) {
    static Write of(final String statement, final String... checks) {
      return new Write(statement, List.of(checks));
    }
  }

  private static final List<Write> WRITES = List.of(
      // the keys are there, with their columns in the declared order
      Write.of("SELECT 1", KEYS, COLUMNS, LINKS, NAMES),
      // M14 and M16 of the agent measure, without the serial id the rolled back transactions use up
      Write.of("INSERT INTO relations (source_id, target_id, relation_type) VALUES (2, 1, 'knows'), (3, 1, 'employs') "
          + "RETURNING source_id, target_id, relation_type", LINKS, NAMES),
      Write.of("INSERT INTO relations (source_id, target_id, relation_type) VALUES (1, 2, 'knows')", LINKS),
      Write.of("INSERT INTO relations (source_id, target_id, relation_type, weight) VALUES (1, 2, 'met', 0.5)", LINKS),
      Write.of("INSERT INTO relations (source_id, target_id, relation_type) VALUES (1, 2, 'met'), (1, 2, 'met')", LINKS),
      Write.of("UPDATE relations SET relation_type = 'knows' WHERE relation_type = 'likes'", LINKS),
      Write.of("UPDATE relations SET relation_type = 'partner' WHERE relation_type = 'works_at' RETURNING source_id, target_id",
          LINKS),
      Write.of("UPDATE relations SET weight = 2 WHERE source_id = 1", LINKS),
      // the last row of the table in issue #228: the entity is still referred to
      Write.of("DELETE FROM entities WHERE id = 2", LINKS),
      // M77, then the entity can go
      Write.of("DELETE FROM relations WHERE source_id = 2 OR target_id = 2", LINKS, NAMES),
      Write.of("INSERT INTO tagged VALUES (1, 2, 'friend')", TAGGED),
      Write.of("INSERT INTO tagged VALUES (2, 1, 'friend'), (1, 2, 'colleague')", TAGGED),
      Write.of("INSERT INTO ranked VALUES (1, 3, 1)", RANKED),
      Write.of("INSERT INTO ranked VALUES (1, 3, 2), (2, 3, 1)", RANKED),
      Write.of("UPDATE ranked SET rank = 1 WHERE source_id = 2", RANKED));

  private static PostgresServer pg;
  private static ArcadeSide     arcade;

  @BeforeAll
  static void start() throws Exception {
    pg = PostgresServer.start();
    pg.load(String.join(";\n", TABLES) + ";\n" + String.join(";\n", ROWS) + ";");
    arcade = new ArcadeSide("linkwidekeys");
    for (final String statement : TABLES)
      arcade.database().command("postgresql", statement);
    for (final String statement : ROWS)
      arcade.database().transaction(() -> arcade.database().command("postgresql", statement));
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      if (arcade != null)
        arcade.close();
    } finally {
      if (pg != null)
        pg.close();
    }
  }

  @Test
  void writesDoWhatTheServerDoes() throws Exception {
    final List<String> failures = new ArrayList<>();
    for (final Write write : WRITES) {
      final WriteOutcome server = pg.runWrite(write.statement(), write.checks());
      final WriteOutcome engine = arcade.runWrite(write.statement(), write.checks());
      final String difference = WriteOutcome.compare(server, engine, Values.DEFAULT_TOLERANCE);
      System.out.println("pgparity linkwidekey " + (difference == null ? "equal " : "different ") + write.statement());
      if (difference != null)
        failures.add(write.statement() + ": " + difference);
    }
    assertTrue(failures.isEmpty(), "the engine and the server disagree on writes:\n" + String.join("\n", failures));
  }
}

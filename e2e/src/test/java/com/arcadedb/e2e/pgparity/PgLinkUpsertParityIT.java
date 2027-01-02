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
 * {@code INSERT ... ON CONFLICT} into a link table (fork issue #429): statements M16 and M17 of the agent measure on the
 * {@code relations} table of the agent audit, a key over the two ends alone (a unique edge type), keys over an end and other columns
 * in another order, and the serial key of the table. The same {@code CREATE TABLE} and {@code INSERT} texts make the tables on the
 * {@code postgresql} language and on a real PostgreSQL 18, then each write runs on both sides in a transaction that is rolled back,
 * with checks after it. Nothing is recorded in a file: the two outcomes of one run have to be equal.
 */
class PgLinkUpsertParityIT {
  private static final List<String> TABLES = List.of(
      // the key of statement M02 of the agent measure
      "CREATE TABLE entities (id BIGSERIAL PRIMARY KEY, name TEXT NOT NULL UNIQUE)",
      // statement M04 of the agent measure, as an agent wrote it
      "CREATE TABLE IF NOT EXISTS relations (     id SERIAL PRIMARY KEY,     source_id BIGINT NOT NULL REFERENCES entities(id),"
          + "     target_id BIGINT NOT NULL REFERENCES entities(id),     relation_type TEXT NOT NULL,"
          + "     weight DOUBLE PRECISION DEFAULT 1,     created_at TIMESTAMPTZ DEFAULT now(),"
          + "     UNIQUE (source_id, target_id, relation_type) )",
      "CREATE TABLE follows (source_id bigint NOT NULL REFERENCES entities (id), target_id bigint NOT NULL REFERENCES entities (id), "
          + "since int, PRIMARY KEY (source_id, target_id))",
      "CREATE TABLE tagged (source_id bigint NOT NULL REFERENCES entities (id), target_id bigint NOT NULL REFERENCES entities (id), "
          + "tag text NOT NULL, PRIMARY KEY (tag, target_id, source_id), UNIQUE (source_id, target_id))",
      "CREATE TABLE ranked (source_id bigint NOT NULL REFERENCES entities (id), target_id bigint NOT NULL REFERENCES entities (id), "
          + "rank int NOT NULL, UNIQUE (source_id, rank), PRIMARY KEY (source_id, target_id))");

  private static final List<String> ROWS = List.of(
      "INSERT INTO entities (name) VALUES ('Alice'), ('Bob'), ('Acme')",
      // statement M14 of the agent measure, and one more link
      "INSERT INTO relations (source_id, target_id, relation_type) VALUES (1, 3, 'works_at'), (2, 3, 'works_at'), (1, 2, 'knows'), "
          + "(1, 2, 'likes')",
      "INSERT INTO follows VALUES (1, 2, 2019)",
      "INSERT INTO tagged VALUES (1, 2, 'friend')",
      "INSERT INTO ranked VALUES (1, 2, 1)");

  // without the serial id of a new row: the rolled back transactions use up numbers of the sequence on the server
  private static final String LINKS   = "SELECT source_id, target_id, relation_type, weight FROM relations "
      + "ORDER BY source_id, target_id, relation_type";
  private static final String NAMES   = "SELECT t.name, r.relation_type, r.weight FROM relations r JOIN entities s ON s.id = r.source_id "
      + "JOIN entities t ON t.id = r.target_id WHERE s.name = 'Alice' ORDER BY t.name, r.relation_type";
  private static final String FOLLOWS = "SELECT source_id, target_id, since FROM follows ORDER BY source_id, target_id";
  private static final String TAGGED  = "SELECT source_id, target_id, tag FROM tagged ORDER BY source_id, target_id, tag";
  private static final String RANKED  = "SELECT source_id, target_id, rank FROM ranked ORDER BY source_id, rank";

  /** One write and the queries that read what it left. */
  private record Write(String statement, List<String> checks) {
    static Write of(final String statement, final String... checks) {
      return new Write(statement, List.of(checks));
    }
  }

  private static final String WEIGHED = "INSERT INTO relations (source_id, target_id, relation_type, weight) VALUES ";

  private static final List<Write> WRITES = List.of(
      // M16 of the agent measure: the link is there, so nothing is inserted
      Write.of("INSERT INTO relations (source_id, target_id, relation_type) VALUES (1, 2, 'knows') ON CONFLICT DO NOTHING", LINKS),
      Write.of("INSERT INTO relations (source_id, target_id, relation_type) VALUES (1, 2, 'knows'), (2, 1, 'knows'), (2, 1, 'knows') "
          + "ON CONFLICT DO NOTHING RETURNING source_id, target_id, relation_type, weight", LINKS, NAMES),
      Write.of("INSERT INTO relations (source_id, target_id, relation_type) VALUES (1, 2, 'likes'), (1, 3, 'likes') "
          + "ON CONFLICT (relation_type, target_id, source_id) DO NOTHING RETURNING source_id, target_id", LINKS),
      Write.of("INSERT INTO relations (source_id, target_id, relation_type) SELECT s.id, t.id, 'knows' FROM entities s "
          + "JOIN entities t ON t.id <> s.id ORDER BY s.id, t.id ON CONFLICT DO NOTHING RETURNING source_id, target_id", LINKS),
      // M17 of the agent measure: the weight of the link that is there grows
      Write.of(WEIGHED + "(1, 2, 'knows', 0.5) ON CONFLICT (source_id, target_id, relation_type) "
          + "DO UPDATE SET weight = relations.weight + EXCLUDED.weight RETURNING weight", LINKS, NAMES),
      // a link that is not there is inserted with the weight it is given, one that is there is changed
      Write.of("INSERT INTO relations AS r (source_id, target_id, relation_type, weight) VALUES (1, 2, 'knows', 0.5), (3, 2, 'knows', 0.25) "
          + "ON CONFLICT (source_id, target_id, relation_type) DO UPDATE SET weight = r.weight + excluded.weight "
          + "RETURNING source_id, target_id, relation_type, weight", LINKS),
      Write.of(WEIGHED + "(1, 2, 'knows', 0.5) ON CONFLICT (source_id, target_id, relation_type) DO UPDATE SET weight = EXCLUDED.weight "
          + "WHERE relations.weight > 5 RETURNING weight", LINKS),
      Write.of(WEIGHED + "(1, 3, 'works_at', 3) ON CONFLICT (source_id, target_id, relation_type) "
          + "DO UPDATE SET relation_type = 'employed_by', weight = EXCLUDED.weight RETURNING relation_type, weight", LINKS),
      // the same link twice in one statement
      Write.of(WEIGHED + "(2, 1, 'knows', 1), (2, 1, 'knows', 2) ON CONFLICT (source_id, target_id, relation_type) "
          + "DO UPDATE SET weight = EXCLUDED.weight", LINKS),
      // a change into another link's key
      Write.of(WEIGHED + "(1, 2, 'knows', 1) ON CONFLICT (source_id, target_id, relation_type) DO UPDATE SET relation_type = 'likes'",
          LINKS),
      // a target that is no key of the table
      Write.of("INSERT INTO relations (source_id, target_id, relation_type) VALUES (1, 2, 'knows') ON CONFLICT (source_id, target_id) "
          + "DO NOTHING", LINKS),
      // a conflict on another key than the target is a duplicate key
      Write.of("INSERT INTO relations (id, source_id, target_id, relation_type) VALUES (1, 2, 1, 'new') "
          + "ON CONFLICT (source_id, target_id, relation_type) DO NOTHING", LINKS),
      // the serial key of the table
      Write.of("INSERT INTO relations (id, source_id, target_id, relation_type) VALUES (1, 2, 1, 'new') "
          + "ON CONFLICT (id) DO UPDATE SET relation_type = EXCLUDED.relation_type RETURNING id, source_id, target_id, relation_type",
          LINKS),
      // a key over the two ends alone
      Write.of("INSERT INTO follows VALUES (1, 2, 2020) ON CONFLICT (source_id, target_id) DO UPDATE SET since = EXCLUDED.since "
          + "RETURNING since", FOLLOWS),
      Write.of("INSERT INTO follows VALUES (2, 1, 2021), (1, 2, 2022) ON CONFLICT (target_id, source_id) DO NOTHING "
          + "RETURNING source_id, target_id, since", FOLLOWS),
      Write.of("INSERT INTO follows VALUES (1, 2, 2020) ON CONFLICT DO NOTHING", FOLLOWS),
      // a primary key over the ends and a column, in another order
      Write.of("INSERT INTO tagged VALUES (1, 2, 'friend') ON CONFLICT DO NOTHING", TAGGED),
      Write.of("INSERT INTO tagged VALUES (1, 2, 'friend'), (2, 1, 'friend') ON CONFLICT (source_id, target_id, tag) DO NOTHING "
          + "RETURNING source_id, target_id, tag", TAGGED),
      // a key over one end and a column
      Write.of("INSERT INTO ranked VALUES (1, 3, 1) ON CONFLICT (source_id, rank) DO UPDATE SET rank = EXCLUDED.rank + 1 "
          + "RETURNING source_id, target_id, rank", RANKED),
      Write.of("INSERT INTO ranked VALUES (1, 3, 1), (2, 3, 1) ON CONFLICT (source_id, rank) DO NOTHING RETURNING source_id, target_id",
          RANKED));

  private static PostgresServer pg;
  private static ArcadeSide     arcade;

  @BeforeAll
  static void start() throws Exception {
    pg = PostgresServer.start();
    pg.load(String.join(";\n", TABLES) + ";\n" + String.join(";\n", ROWS) + ";");
    arcade = new ArcadeSide("linkupsert");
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
  void upsertsDoWhatTheServerDoes() throws Exception {
    final List<String> failures = new ArrayList<>();
    for (final Write write : WRITES) {
      final WriteOutcome server = pg.runWrite(write.statement(), write.checks());
      final WriteOutcome engine = arcade.runWrite(write.statement(), write.checks());
      final String difference = WriteOutcome.compare(server, engine, Values.DEFAULT_TOLERANCE);
      System.out.println("pgparity linkupsert " + (difference == null ? "equal " : "different ") + write.statement());
      if (difference != null)
        failures.add(write.statement() + ": " + difference);
    }
    assertTrue(failures.isEmpty(), "the engine and the server disagree on upserts:\n" + String.join("\n", failures));
  }
}

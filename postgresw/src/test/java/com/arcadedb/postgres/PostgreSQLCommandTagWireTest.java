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

import com.arcadedb.GlobalConfiguration;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static com.arcadedb.postgres.PostgresWireMessages.WireMessage;
import static com.arcadedb.postgres.PostgresWireMessages.readUntilReadyForQuery;
import static com.arcadedb.postgres.PostgresWireMessages.sendBind;
import static com.arcadedb.postgres.PostgresWireMessages.sendDescribe;
import static com.arcadedb.postgres.PostgresWireMessages.sendExecute;
import static com.arcadedb.postgres.PostgresWireMessages.sendParse;
import static com.arcadedb.postgres.PostgresWireMessages.sendSimpleQuery;
import static com.arcadedb.postgres.PostgresWireMessages.sendSync;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The CommandComplete tag of the schema statements of the {@code postgresql} language, over the simple and the extended protocol.
 * The expected tags are those that PostgreSQL 18 answers (fork issue #969).
 */
class PostgreSQLCommandTagWireTest extends PostgresWireProtocolTestBase {

  /** Run in order: each statement needs what the ones before it made, and the last ones drop all of it. */
  private static final String[][] CASES = {
      { "CREATE TABLE t (id int PRIMARY KEY, a int, b text)", "CREATE TABLE" },
      { "CREATE TABLE IF NOT EXISTS t (id int)", "CREATE TABLE" },
      { "CREATE TABLE s AS SELECT 1 AS x", "SELECT 1" },
      { "CREATE TABLE z AS SELECT 1 AS x WHERE false", "SELECT 0" },
      { "CREATE TABLE y AS SELECT 1 AS x WITH NO DATA", "CREATE TABLE AS" },
      { "DROP TABLE y", "DROP TABLE" },
      { "CREATE INDEX i ON t (a)", "CREATE INDEX" },
      { "CREATE UNIQUE INDEX IF NOT EXISTS i ON t (a)", "CREATE INDEX" },
      { "CREATE EXTENSION IF NOT EXISTS vector", "CREATE EXTENSION" },
      { "CREATE OR REPLACE VIEW v AS SELECT id FROM t", "CREATE VIEW" },
      { "CREATE TYPE mood AS ENUM ('a')", "CREATE TYPE" },
      { "CREATE SEQUENCE q", "CREATE SEQUENCE" },
      { "CREATE SEQUENCE IF NOT EXISTS q", "CREATE SEQUENCE" },
      { "ALTER TABLE t ADD c int", "ALTER TABLE" },
      { "ALTER TABLE t DROP COLUMN c", "ALTER TABLE" },
      { "ALTER TABLE t ADD CONSTRAINT k CHECK (a > 0)", "ALTER TABLE" },
      { "ALTER TABLE t DROP CONSTRAINT k", "ALTER TABLE" },
      { "ALTER TABLE t ADD CONSTRAINT k CHECK (a > 0) NOT VALID", "ALTER TABLE" },
      { "ALTER TABLE t VALIDATE CONSTRAINT k", "ALTER TABLE" },
      { "ALTER TABLE t ADD CONSTRAINT r FOREIGN KEY (a) REFERENCES t", "ALTER TABLE" },
      { "ALTER TABLE t ALTER CONSTRAINT r DEFERRABLE", "ALTER TABLE" },
      { "SET CONSTRAINTS ALL DEFERRED", "SET CONSTRAINTS" },
      { "SET /* c */ CONSTRAINTS r IMMEDIATE", "SET CONSTRAINTS" },
      { "ALTER TABLE t DROP CONSTRAINT r", "ALTER TABLE" },
      { "ALTER TABLE t DROP CONSTRAINT k", "ALTER TABLE" },
      { "ALTER TABLE t ALTER a TYPE bigint", "ALTER TABLE" },
      { "ALTER TABLE t ALTER a SET DEFAULT 1", "ALTER TABLE" },
      { "ALTER TABLE t ALTER a SET NOT NULL", "ALTER TABLE" },
      { "ALTER TABLE t ALTER a SET STATISTICS 10", "ALTER TABLE" },
      { "ALTER TABLE t SET (fillfactor = 80)", "ALTER TABLE" },
      { "ALTER TABLE t RENAME COLUMN b TO b2", "ALTER TABLE" },
      { "ALTER TABLE t RENAME CONSTRAINT t_pkey TO t_pk", "ALTER TABLE" },
      { "ALTER TABLE ONLY s RENAME TO s2", "ALTER TABLE" },
      { "ALTER TABLE IF EXISTS nope ADD c int", "ALTER TABLE" },
      { "ALTER TABLE s2 OWNER TO CURRENT_USER", "ALTER TABLE" },
      { "ALTER /* c */ TABLE t ADD d int", "ALTER TABLE" },
      { "ALTER\n-- c\nTABLE t DROP d", "ALTER TABLE" },
      { "ALTER INDEX i RENAME TO i2", "ALTER INDEX" },
      { "ALTER INDEX t_pk RENAME TO t_pkey", "ALTER INDEX" },
      { "ALTER INDEX s2 RENAME TO s", "ALTER INDEX" },
      { "ALTER INDEX IF EXISTS nope RENAME TO x", "ALTER INDEX" },
      { "ALTER VIEW v RENAME TO w", "ALTER VIEW" },
      { "ALTER VIEW IF EXISTS nope RENAME TO x", "ALTER VIEW" },
      { "ALTER VIEW w OWNER TO CURRENT_USER", "ALTER VIEW" },
      { "ALTER SEQUENCE q RESTART", "ALTER SEQUENCE" },
      { "ALTER SEQUENCE q OWNER TO CURRENT_USER", "ALTER SEQUENCE" },
      { "ALTER SEQUENCE q RENAME TO q2", "ALTER SEQUENCE" },
      { "ALTER TYPE mood ADD VALUE 'b'", "ALTER TYPE" },
      { "ALTER TYPE mood OWNER TO CURRENT_USER", "ALTER TYPE" },
      { "COMMENT ON TABLE t IS 'x'", "COMMENT" },
      { "TRUNCATE t", "TRUNCATE TABLE" },
      { "VACUUM t", "VACUUM" },
      { "ANALYZE t", "ANALYZE" },
      { "DISCARD SEQUENCES", "DISCARD SEQUENCES" },
      { "DROP VIEW w", "DROP VIEW" },
      { "DROP INDEX i2", "DROP INDEX" },
      { "DROP INDEX IF EXISTS nope", "DROP INDEX" },
      { "DROP SEQUENCE q2", "DROP SEQUENCE" },
      { "DROP TYPE mood", "DROP TYPE" },
      { "DROP TABLE IF EXISTS nope", "DROP TABLE" },
      { "DROP TABLE t, s, z", "DROP TABLE" },
      { "CREATE DATABASE tagdb", "CREATE DATABASE" },
      { "DROP DATABASE IF EXISTS tagdb", "DROP DATABASE" } };

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  @Test
  void theSimpleProtocolAnswersTheTagsOfPostgreSql() throws Exception {
    assertTags(false);
  }

  @Test
  void theExtendedProtocolAnswersTheTagsOfPostgreSql() throws Exception {
    assertTags(true);
  }

  private void assertTags(final boolean extended) throws Exception {
    try (final Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("localhost", getServerPostgresPort()), 2000);
      socket.setSoTimeout(60_000);
      final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      sendStartupMessage(out, "root", getDatabaseName());
      readMessage(in); // AuthenticationCleartextPassword
      sendPasswordMessage(out, DEFAULT_PASSWORD_FOR_TESTS);
      readMessageOfType(in, 'Z');

      final List<String> different = new ArrayList<>();
      for (final String[] each : CASES) {
        final String statement = "{postgresql}" + each[0];
        if (extended) {
          sendParse(out, "", statement);
          sendBind(out, "", "");
          sendDescribe(out, 'P', "");
          sendExecute(out, "");
          sendSync(out);
        } else
          sendSimpleQuery(out, statement);
        final String answer = tagOrError(readUntilReadyForQuery(in));
        if (!answer.equals(each[1]))
          different.add(each[0] + ": " + answer + ", not " + each[1]);
      }
      assertThat(different).isEmpty();
    }
  }

  private static String tagOrError(final List<WireMessage> messages) {
    for (final WireMessage message : messages)
      if (message.type() == 'E')
        return new String(message.body(), StandardCharsets.UTF_8);
      else if (message.type() == 'C')
        return new String(message.body(), 0, message.body().length - 1, StandardCharsets.UTF_8);
    return "no CommandComplete";
  }
}

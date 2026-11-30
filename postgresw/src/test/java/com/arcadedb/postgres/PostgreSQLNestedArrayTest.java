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

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Arrays of arrays, which {@code array_agg} of an array, {@code ARRAY[ARRAY[...]]}, and {@code ARRAY(SELECT ...)} of an array give,
 * and {@code ARRAY(SELECT ...)}, against PostgreSQL 18 (fork issue #389). The checkpoint load of LangGraph's PostgreSQL saver is
 * the statement that it sends, run through psycopg in the binary format, as LangGraph runs it.
 */
class PostgreSQLNestedArrayTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of(
      "CREATE TABLE IF NOT EXISTS checkpoints (thread_id TEXT NOT NULL, checkpoint_ns TEXT NOT NULL DEFAULT '', checkpoint_id TEXT NOT NULL,"
          + " parent_checkpoint_id TEXT, type TEXT, checkpoint JSONB NOT NULL, metadata JSONB NOT NULL DEFAULT '{}',"
          + " PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id))",
      "CREATE TABLE IF NOT EXISTS checkpoint_blobs (thread_id TEXT NOT NULL, checkpoint_ns TEXT NOT NULL DEFAULT '', channel TEXT NOT NULL,"
          + " version TEXT NOT NULL, type TEXT NOT NULL, blob BYTEA, PRIMARY KEY (thread_id, checkpoint_ns, channel, version))",
      "CREATE TABLE IF NOT EXISTS checkpoint_writes (thread_id TEXT NOT NULL, checkpoint_ns TEXT NOT NULL DEFAULT '', checkpoint_id TEXT NOT NULL,"
          + " task_id TEXT NOT NULL, idx INTEGER NOT NULL, channel TEXT NOT NULL, type TEXT, blob BYTEA NOT NULL, task_path TEXT NOT NULL DEFAULT '',"
          + " PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id, task_id, idx))",
      "INSERT INTO checkpoint_blobs (thread_id, checkpoint_ns, channel, version, type, blob) VALUES ('t1', '', 'messages', '1', 'msgpack', '\\x6869'),"
          + " ('t1', '', 'empty', '2', 'empty', NULL)",
      "INSERT INTO checkpoints (thread_id, checkpoint_ns, checkpoint_id, parent_checkpoint_id, checkpoint, metadata) VALUES"
          + " ('t1', '', 'c1', NULL, '{\"v\": 2, \"id\": \"c1\", \"channel_versions\": {\"messages\": \"1\"}}', '{\"source\": \"input\", \"step\": 1}'),"
          + " ('t1', '', 'c2', 'c1', '{\"v\": 2, \"id\": \"c2\", \"channel_versions\": {}}', '{\"source\": \"loop\", \"step\": 2}'),"
          + " ('t1', '', 'c3', 'c2', '{\"v\": 2, \"id\": \"c3\", \"channel_versions\": {\"empty\": \"2\"}}', '{\"source\": \"loop\", \"step\": 3}')",
      "INSERT INTO checkpoint_writes (thread_id, checkpoint_ns, checkpoint_id, task_id, task_path, idx, channel, type, blob) VALUES"
          + " ('t1', '', 'c1', 'task1', '', 0, 'messages', 'msgpack', '\\x78'), ('t1', '', 'c3', 'task2', '~a, \"b\"', 1, 'route', 'json', '\\x7b7d')",
      "CREATE TABLE memories (id bigint PRIMARY KEY, content text NOT NULL)",
      "CREATE TABLE memory_tags (memory_id bigint NOT NULL, tag text NOT NULL, PRIMARY KEY (memory_id, tag))",
      "INSERT INTO memories VALUES (1, 'a'), (2, 'b b'), (3, 'c')",
      "INSERT INTO memory_tags VALUES (1, 'work'), (1, 'berlin'), (2, 'home')");

  /** What LangGraph's PostgresSaver sends to load checkpoints (its SELECT_SQL), with the WHERE clause of a load by thread. */
  private static final String CHECKPOINT_LOAD = """
      select
          thread_id,
          checkpoint,
          checkpoint_ns,
          checkpoint_id,
          parent_checkpoint_id,
          metadata,
          (
              select array_agg(array[bl.channel::bytea, bl.type::bytea, bl.blob])
              from jsonb_each_text(checkpoint -> 'channel_versions')
              inner join checkpoint_blobs bl
                  on bl.thread_id = checkpoints.thread_id
                  and bl.checkpoint_ns = checkpoints.checkpoint_ns
                  and bl.channel = jsonb_each_text.key
                  and bl.version = jsonb_each_text.value
          ) as channel_values,
          (
              select
              array_agg(array[cw.task_id::text::bytea, cw.channel::bytea, cw.type::bytea, cw.blob, convert_to(cw.task_path, 'UTF8'), cw.idx::text::bytea])
              from checkpoint_writes cw
              where cw.thread_id = checkpoints.thread_id
                  and cw.checkpoint_ns = checkpoints.checkpoint_ns
                  and cw.checkpoint_id = checkpoints.checkpoint_id
          ) as pending_writes
      from checkpoints """;

  private static final List<String> QUERIES = List.of(
      CHECKPOINT_LOAD + "WHERE thread_id = 't1' AND checkpoint_ns = '' ORDER BY checkpoint_id DESC LIMIT 1",
      CHECKPOINT_LOAD + "WHERE thread_id = 't1' AND checkpoint_ns = '' ORDER BY checkpoint_id",
      "SELECT id, json_build_object('id', id, 'tags', ARRAY(SELECT tag FROM memory_tags t WHERE t.memory_id = memories.id ORDER BY tag)) AS doc"
          + " FROM memories WHERE id <= 3 ORDER BY id",
      "SELECT ARRAY(SELECT content FROM memories ORDER BY id) AS a, ARRAY(SELECT id FROM memories WHERE id > 9) AS e,"
          + " ARRAY(SELECT id * 2 FROM memories ORDER BY id DESC), ARRAY(SELECT 'x') AS u",
      "SELECT m.id, ARRAY(SELECT tag FROM memory_tags WHERE memory_id = m.id ORDER BY tag DESC) AS tags FROM memories m ORDER BY m.id",
      "SELECT array_agg(ARRAY[id, id * 10] ORDER BY id) AS a, array_agg(ARRAY[content]) FILTER (WHERE id > 9) AS f FROM memories",
      "SELECT array_agg(ARRAY[content, NULL] ORDER BY id) AS a FROM memories",
      "SELECT ARRAY[ARRAY[1, 2], ARRAY[3, 4]] AS a, ARRAY[ARRAY['x', NULL], ARRAY['\"q\"', '']] AS t,"
          + " ARRAY[ARRAY[]::int[], ARRAY[]::int[]] AS e, ARRAY[ARRAY['\\x01'::bytea, NULL]] AS b",
      "SELECT ARRAY(SELECT ARRAY[id, id] FROM memories ORDER BY id) AS a",
      "SELECT CAST(ARRAY[ARRAY[1, 2], ARRAY[3, 4]] AS text) AS t, to_jsonb(ARRAY[ARRAY[1, 2], ARRAY[3, 4]]) AS j,"
          + " json_build_object('a', ARRAY[ARRAY['x'], ARRAY['y']]) AS o");

  private static final String SCRIPT = """
      import sys
      import psycopg
      from psycopg.rows import dict_row
      from psycopg.types.json import Jsonb

      load = %s
      calls = [
          (load + "WHERE thread_id = %%s AND checkpoint_ns = %%s ORDER BY checkpoint_id DESC LIMIT 1", ("t1", "")),
          (load + "WHERE thread_id = %%s AND checkpoint_ns = %%s AND metadata @> %%s AND checkpoint_id < %%s ORDER BY checkpoint_id DESC LIMIT %%s",
           ("t1", "", Jsonb({"source": "loop"}), "c9", 5)),
          ("SELECT array_agg(ARRAY[id, id * 10] ORDER BY id) AS a, ARRAY(SELECT content FROM memories ORDER BY id) AS b FROM memories", ()),
      ]
      with psycopg.connect(sys.argv[1], autocommit=True) as connection:
          for statement, values in calls:
              for binary in (False, True):
                  with connection.cursor(binary=binary, row_factory=dict_row) as cursor:
                      try:
                          cursor.execute(statement, values)
                          print(cursor.fetchall())
                      except psycopg.Error as error:
                          print(type(error).__name__, error.sqlstate)
      """.formatted("\"\"\"" + CHECKPOINT_LOAD + "\"\"\"");

  @Test
  void nestedArraysAnswerAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
      }
      for (final String parameters : List.of("", "?prepareThreshold=-1"))
        try (final Connection postgres = postgres(server, parameters); final Connection arcade = arcade(parameters)) {
          for (final String query : QUERIES)
            same(postgres, arcade, query);
          sameError(postgres, arcade, "SELECT array_agg(a) FROM (VALUES (ARRAY[1]), (ARRAY[1, 2])) v(a)", "2202E");
          sameError(postgres, arcade, "SELECT array_agg(a) FROM (VALUES (ARRAY[]::int[])) v(a)", "2202E");
          sameError(postgres, arcade, "SELECT array_agg(a) FROM (VALUES (NULL::int[])) v(a)", "22004");
          sameError(postgres, arcade, "SELECT ARRAY[ARRAY[1], ARRAY[1, 2]]", "2202E");
          sameError(postgres, arcade, "SELECT ARRAY(SELECT x FROM (VALUES (ARRAY[1]), (ARRAY[1, 2])) v(x))", "2202E");
          sameError(postgres, arcade, "SELECT ARRAY(SELECT NULL::int[])", "22004");
          sameError(postgres, arcade, "SELECT ARRAY(SELECT id, content FROM memories)", "42601");
        }
      python(server, SCRIPT);
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}

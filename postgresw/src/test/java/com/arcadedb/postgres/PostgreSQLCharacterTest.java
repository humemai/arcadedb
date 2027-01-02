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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Columns and values of the type {@code character(n)} (fork issue #872): shown with spaces up to the length, compared without them,
 * as PostgreSQL does.
 */
class PostgreSQLCharacterTest extends PostgreSQLSessionAgainstPostgresTestBase {
  private static final List<String> STATEMENTS = List.of(
      "CREATE TABLE w (id int PRIMARY KEY, state char(4), v varchar(4), one char, t text)",
      "INSERT INTO w VALUES (1, 'NL', 'NL', 'x', 'NL'), (2, 'NL  ', 'NL  ', 'y', 'NL  '), (3, 'ab', 'ab', NULL, 'ab'), (4, 'NLab', 'NLab', 'z', 'a b '), (5, '', '', '', '')",
      "SELECT * FROM w ORDER BY id",
      // the spaces are shown, and most functions read the text without them
      "SELECT id, '[' || state || ']', length(state), octet_length(state), concat(state, '|'), format('%s|', state), upper(state) || '|', trim(state) || '|' FROM w ORDER BY id",
      "SELECT substr(state, 1, 3) || '|', state || state, replace(state, ' ', '_'), lpad(state, 6, '.'), state::text || '|', state::varchar || '|' FROM w WHERE id = 1",
      "SELECT id, state LIKE 'NL', state LIKE 'NL  ', state LIKE 'NL%', state NOT LIKE '%b', state ILIKE 'nl%', state ~ 'L$' FROM w ORDER BY id",
      "SELECT to_json(state), to_jsonb(w) FROM w WHERE id = 1",
      // compared without the spaces, with a text as a text
      "SELECT id, state = 'NL', state = 'NL     ', state = v, state = t, v = state, t = state, state < 'NLa', state <> 'ab' FROM w ORDER BY id",
      "SELECT id FROM w WHERE state IN ('NL', 'ab ') ORDER BY id",
      "SELECT id FROM w WHERE state BETWEEN 'NL' AND 'NLz' ORDER BY id",
      "SELECT state, count(*) FROM w GROUP BY state ORDER BY state",
      "SELECT DISTINCT state FROM w ORDER BY state DESC",
      "SELECT count(DISTINCT state), min(state), max(state), string_agg(state, ',' ORDER BY id) FROM w",
      "SELECT a.id, b.id FROM w a JOIN w b ON a.state = b.v ORDER BY 1, 2",
      "SELECT a.id, b.id FROM w a JOIN w b ON a.state = b.t ORDER BY 1, 2",
      "SELECT a.id, b.id FROM w a JOIN w b ON a.state = b.state ORDER BY 1, 2",
      "SELECT id FROM w WHERE state IN (SELECT v FROM w WHERE id = 2) ORDER BY id",
      "SELECT CASE WHEN id = 1 THEN state ELSE 'zz' END, coalesce(state, 'q'), nullif(state, 'NL') FROM w WHERE id < 4 ORDER BY id",
      "SELECT pg_typeof(state), pg_typeof(state || 'x'), pg_typeof(upper(state)), pg_typeof(coalesce(state, v)), pg_typeof(coalesce(v, state)), pg_typeof(coalesce(state, t)) FROM w WHERE id = 1",
      "SELECT state FROM w WHERE id = 1 UNION SELECT t FROM w WHERE id = 1",
      "SELECT t FROM w WHERE id = 1 UNION SELECT state FROM w WHERE id = 1",
      "SELECT state FROM w WHERE id = 1 UNION SELECT 'NL'",
      "SELECT 'ab'::char(4) = 'ab', 'ab'::char(4) = 'ab '::text, 'ab '::char(4) < 'ab!', 'abcdef'::char(3), 'ab'::char, 'ab'::bpchar, length('ab  '::bpchar), pg_typeof('ab'::char(4)), 12::char(5)",
      "SELECT 'éa'::char(3), octet_length('éa'::char(3)), reverse('ab'::char(4)) || '|', left('ab'::char(4), 3) || '|', '12 '::char(4)::int + 1",
      // the length
      "INSERT INTO w VALUES (6, 'NLabc')",
      "INSERT INTO w VALUES (6, 'NL        ')",
      "UPDATE w SET state = v || 'zzzz' WHERE id = 3",
      "UPDATE w SET state = 'q' WHERE id = 3",
      "SELECT state, octet_length(state) FROM w WHERE id IN (3, 6) ORDER BY id",
      "UPDATE w SET v = state, t = state WHERE id = 3",
      "SELECT v || '|', t || '|' FROM w WHERE id = 3",
      "CREATE TABLE z0 (a char(0))",
      "CREATE TABLE z1 (a char(10485761))",
      // keys, defaults, checks, and the catalogs
      "CREATE TABLE k (c char(3) PRIMARY KEY, d char(5) DEFAULT 'de' CHECK (d <> 'x'), e char(2) UNIQUE, f character(2), g character, h char(3) NOT NULL DEFAULT 'q')",
      "INSERT INTO k (c) VALUES ('a')",
      "INSERT INTO k (c) VALUES ('a  ')",
      "INSERT INTO k (c, d) VALUES ('b', 'x  ')",
      "SELECT * FROM k",
      "SELECT c FROM k WHERE c = 'a'",
      "SELECT c FROM k WHERE c = 'a  '",
      "SELECT c FROM k WHERE c = 'a'::varchar",
      "SELECT c FROM k WHERE c = 'a'::text",
      "SELECT c FROM k WHERE c = 'a '::text",
      "SELECT w.id, k.c FROM w JOIN k ON k.c = w.v",
      "INSERT INTO k (c) VALUES ('a ') ON CONFLICT (c) DO UPDATE SET f = 'z'",
      "SELECT c, f FROM k",
      "CREATE TABLE r (x char(5) REFERENCES k (c))",
      "INSERT INTO r VALUES ('a')",
      "INSERT INTO r VALUES ('b')",
      "SELECT k.c, r.x FROM k JOIN r ON r.x = k.c",
      "DELETE FROM k WHERE c = 'a'",
      "CREATE INDEX w_state ON w (state, id)",
      "SELECT id FROM w WHERE state = 'NL ' ORDER BY id",
      "SELECT state FROM w ORDER BY state LIMIT 2",
      "SELECT attname, format_type(atttypid, atttypmod), atttypmod FROM pg_attribute WHERE attrelid = 'k'::regclass AND attnum > 0 ORDER BY attnum",
      "SELECT column_name, data_type, character_maximum_length, character_octet_length, udt_name, column_default FROM information_schema.columns WHERE table_name = 'k' ORDER BY ordinal_position",
      // a change of the type
      "ALTER TABLE w ADD COLUMN n char(3) DEFAULT 'a'",
      "SELECT id, n, octet_length(n) FROM w WHERE id = 1",
      "ALTER TABLE w ALTER COLUMN t TYPE char(6)",
      "SELECT id, t, octet_length(t) FROM w ORDER BY id",
      "DROP INDEX w_state",
      "ALTER TABLE w ALTER COLUMN state TYPE varchar(4)",
      "SELECT id, state, octet_length(state) FROM w ORDER BY id");

  /** A {@code character(n)} where an operator, a cast, or a write of another type takes it. */
  private static final List<String> OTHER_TYPES = List.of(
      "DROP VIEW IF EXISTS cv", "DROP TABLE IF EXISTS cw", "DROP TYPE IF EXISTS cmood",
      "CREATE TYPE cmood AS ENUM ('NL', 'ab')",
      "CREATE TABLE cw (id int PRIMARY KEY, state char(4), v varchar(4), j jsonb, a text[])",
      "INSERT INTO cw VALUES (1, 'NL', 'NL', '{\"NL\": 1, \"x\": {\"NL\": 2}}', '{NL,b}'), (2, 'ab', 'cd', NULL, NULL)",
      "SELECT state::name, 'cw'::char(3)::regclass, 'int4'::char(6)::regtype FROM cw WHERE id = 1",
      "SELECT state::cmood FROM cw WHERE id = 1",
      "SELECT 'NL'::char(2)::cmood",
      "SELECT j -> state, j ->> state, j ? state, j[state], j - state FROM cw WHERE id = 1",
      "SELECT a || state, state || a, state = ANY (a), array_append(a, state), array_position(a, state) FROM cw WHERE id = 1",
      "SELECT '{1,2}'::char(8)::int[], a::char(4), 12::char(4), true::char(2) FROM cw WHERE id = 1",
      "SELECT '2024-01-02'::char(12)::date, '1 day'::char(8)::interval, 'x'::char(3)::bytea, '{\"a\":1}'::char(9)::jsonb, '[1,2]'::char(9)::json",
      "SELECT date_trunc('day'::char(5), '2024-01-02 03:04'::timestamp), to_char(5, '99'::char(4)), to_date('2024'::char(5), 'YYYY'::char(6))",
      "SELECT jsonb_build_object(state, state), string_to_array(state, 'L'), concat_ws(state, 'a', 'b') FROM cw WHERE id = 1",
      "SELECT jsonb_extract_path_text(j, 'x', state) FROM cw WHERE id = 1",
      "UPDATE cw SET state = 'zz' FROM (SELECT 1 AS k) s WHERE id = s.k",
      "MERGE INTO cw USING (SELECT 1 AS k) s ON cw.id = s.k WHEN MATCHED THEN UPDATE SET state = 'yy'",
      "MERGE INTO cw USING (SELECT 1 AS k, 'xx'::char(4) AS c) s ON cw.id = s.k WHEN MATCHED THEN UPDATE SET state = c, v = c",
      "SELECT id, state, v FROM cw ORDER BY id",
      "CREATE VIEW cv AS SELECT id, state, state || '|' AS p FROM cw",
      "SELECT * FROM cv WHERE state = 'xx' ORDER BY id",
      "WITH c AS MATERIALIZED (SELECT state FROM cw) SELECT count(*) FROM c JOIN cw ON cw.state = c.state",
      "SELECT lag(state) OVER (ORDER BY id), first_value(state) OVER (PARTITION BY state) FROM cw ORDER BY id",
      "SELECT greatest(state, 'b'), least(state, v), quote_literal(state), md5(state), ascii(state), state <> ALL (ARRAY['xx', 'ab']) FROM cw ORDER BY id",
      "SELECT state IS DISTINCT FROM 'xx  ', (state, id) = ('xx', 1), state LIKE v || '%' FROM cw ORDER BY id",
      "SELECT split_part(state, 'x', 1) || '|', strpos(state, 'x'), position('x' in state), starts_with(state, 'x'), initcap(state), repeat(state, 2), btrim(state) || '|', rtrim(state) || '|' FROM cw ORDER BY id");

  /** A recursive query, whose two terms have to give a column one length (fork issue #826). */
  private static final List<String> RECURSIVE = List.of(
      "DROP TABLE IF EXISTS rc",
      "CREATE TABLE rc (id int PRIMARY KEY, c char(4), d char(2), v varchar(4))",
      "INSERT INTO rc VALUES (1, 'ab', 'x', 'ab'), (2, NULL, 'y', NULL)",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, 'ab'::char(4) UNION ALL SELECT n + 1, c FROM r WHERE n < 3) SELECT n, c, octet_length(c) FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, 'ab'::char(4) UNION ALL SELECT n + 1, NULL FROM r WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, 'ab'::char(4) UNION ALL SELECT n + 1, 'cd'::char(4) FROM r WHERE n < 3) SELECT n, c, octet_length(c) FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, 'ab'::char(4) UNION ALL SELECT n + 1, 'cd'::char(2) FROM r WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, 'ab'::char(4) UNION ALL SELECT n + 1, 'cd' FROM r WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, 'ab'::char(4) UNION ALL SELECT n + 1, 'cd'::text FROM r WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, 'ab'::char(4) UNION ALL SELECT n + 1, 'cd'::varchar(4) FROM r WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, 'ab'::text UNION ALL SELECT n + 1, 'cd'::char(4) FROM r WHERE n < 3) SELECT n, c || '|' FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT id, c FROM rc UNION ALL SELECT n + 1, NULL FROM r WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT id, c FROM rc UNION ALL SELECT n + 1, r.c FROM r WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT id, c FROM rc UNION ALL SELECT n + 1, rc.c FROM r JOIN rc ON rc.id = r.n WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT id, c FROM rc UNION ALL SELECT n + 1, rc.d FROM r JOIN rc ON rc.id = r.n WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, NULL::char(4) UNION ALL SELECT n + 1, c FROM r WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, 'a'::char UNION ALL SELECT n + 1, 'b'::char FROM r WHERE n < 3) SELECT n, c FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, 'a '::bpchar UNION ALL SELECT n + 1, NULL FROM r WHERE n < 3) SELECT n, c || '|' FROM r ORDER BY 1, 2",
      "WITH RECURSIVE r(c) AS (SELECT 'ab'::char(4) UNION SELECT c FROM r) SELECT c, octet_length(c) FROM r",
      "WITH RECURSIVE r(n, c) AS (SELECT 1, coalesce(c, 'zz') FROM rc UNION ALL SELECT n + 1, c FROM r WHERE n < 2) SELECT n, c FROM r ORDER BY 1, 2");

  @Test
  void aCharacterColumnAnswersAsInPostgreSql() throws Exception {
    for (final boolean simple : new boolean[] { false, true })
      compare((postgres, arcade) -> {
        final List<String> failures = new ArrayList<>();
        try (final Connection pg = postgres.connect(simple); final Connection own = arcade.connect(simple)) {
          for (final String table : List.of("r", "k", "w"))
            answer(own, "DROP TABLE IF EXISTS " + table);
          for (final String statement : STATEMENTS) {
            final String expected = answer(pg, statement);
            final String actual = answer(own, statement);
            if (!expected.equals(actual))
              failures.add("simple=" + simple + " " + statement + "\n  PostgreSQL: " + expected + "\n  ArcadeDB:   " + actual + " "
                  + (actual.startsWith("error") ? errorMessage(own, statement) : ""));
          }
        }
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      });
  }

  @Test
  void aCharacterIsReadByOtherTypesAsInPostgreSql() throws Exception {
    for (final boolean simple : new boolean[] { false, true })
      compare((postgres, arcade) -> {
        final List<String> failures = new ArrayList<>();
        try (final Connection pg = postgres.connect(simple); final Connection own = arcade.connect(simple)) {
          for (final String statement : OTHER_TYPES) {
            final String expected = answer(pg, statement);
            final String actual = answer(own, statement);
            if (!expected.equals(actual))
              failures.add("simple=" + simple + " " + statement + "\n  PostgreSQL: " + expected + "\n  ArcadeDB:   " + actual + " "
                  + (actual.startsWith("error") ? errorMessage(own, statement) : ""));
          }
        }
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      });
  }

  @Test
  void aRecursiveQueryKeepsTheLengthAsInPostgreSql() throws Exception {
    for (final boolean simple : new boolean[] { false, true })
      compare((postgres, arcade) -> {
        final List<String> failures = new ArrayList<>();
        try (final Connection pg = postgres.connect(simple); final Connection own = arcade.connect(simple)) {
          for (final String statement : RECURSIVE) {
            final String expected = answer(pg, statement);
            final String actual = answer(own, statement);
            if (!expected.equals(actual))
              failures.add("simple=" + simple + " " + statement + "\n  PostgreSQL: " + expected + "\n  ArcadeDB:   " + actual + " "
                  + (actual.startsWith("error") ? errorMessage(own, statement) : ""));
          }
        }
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      });
    compare((postgres, arcade) -> {
      try (final Connection own = arcade.connect(true)) {
        assertThat(errorMessage(own, "WITH RECURSIVE r(n, c) AS (SELECT 1, 'ab'::char(4) UNION ALL SELECT n + 1, NULL FROM r WHERE n < 3)"
            + " SELECT n FROM r")).contains("column 2 has type character(4) in non-recursive term but type bpchar overall");
      }
    });
  }

  @Test
  void aTableOfAQueryThatHasACharacterIsRefused() throws Exception {
    compare((postgres, arcade) -> {
      try (final Connection own = arcade.connect(true)) {
        assertThat(answer(own, "CREATE TABLE made AS SELECT 'ab'::char(4) AS c")).isEqualTo("error 0A000");
        assertThat(answer(own, "CREATE TABLE made AS SELECT 'ab'::char(4)::text AS c")).doesNotStartWith("error");
      }
    });
  }

  /** What another language writes is kept without the spaces too, so the key finds it, and it reads the text without them. */
  @Test
  void anotherLanguageWritesAndReadsTheTextWithoutTheSpaces() throws Exception {
    compare((postgres, arcade) -> {
      try (final Connection own = arcade.connect(true)) {
        answer(own, "CREATE TABLE o (c char(4) PRIMARY KEY, n int)");
        assertThat(answer(own, "{sql} INSERT INTO o SET c = 'cd  ', n = 2")).doesNotStartWith("error");
        assertThat(answer(own, "SELECT c, n FROM o WHERE c = 'cd'")).isEqualTo("rows [cd  |2]");
        assertThat(answer(own, "INSERT INTO o VALUES ('cd', 3)")).isEqualTo("error 23505");
        assertThat(answer(own, "{sql} SELECT c FROM o WHERE c = 'cd'")).isEqualTo("rows [cd]");
        assertThat(answer(own, "{sql} INSERT INTO o SET c = 'cdefg', n = 2")).startsWith("error");
      }
    });
  }

  /** A record id is a text, and a text is compared with a {@code character(n)} without its spaces, looked up or joined. */
  @Test
  void aRecordIsFoundByItsIdInACharacter() throws Exception {
    compare((postgres, arcade) -> {
      try (final Connection own = arcade.connect(true)) {
        assertThat(answer(own, "CREATE TABLE per (id int PRIMARY KEY)")).isEqualTo("count 0");
        assertThat(answer(own, "CREATE TABLE kno (source_id text NOT NULL REFERENCES per (rid) ON DELETE CASCADE, "
            + "target_id text NOT NULL REFERENCES per (rid) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))")).isEqualTo("count 0");
        answer(own, "INSERT INTO per VALUES (1), (2)");
        assertThat(answer(own, "INSERT INTO kno SELECT a.rid, b.rid FROM per a, per b WHERE a.id = 1 AND b.id = 2")).isEqualTo("count 1");
        assertThat(answer(own, "CREATE TABLE starts (c char(20))")).isEqualTo("count 0");
        assertThat(answer(own, "INSERT INTO starts SELECT rid FROM per WHERE id = 1")).isEqualTo("count 1");

        final String answered = answer(own, "SELECT rid FROM per WHERE id = 1");
        assertThat(answered).startsWith("rows [#");
        final String rid = answered.substring("rows [".length(), answered.length() - 1);
        assertThat(answer(own, "SELECT id FROM per WHERE rid = '" + rid + "'::char(20)")).isEqualTo("rows [1]");
        assertThat(answer(own, "SELECT per.id FROM starts JOIN per ON per.rid = starts.c")).isEqualTo("rows [1]");
        assertThat(answer(own, "SELECT count(*) FROM starts JOIN kno ON kno.source_id = starts.c")).isEqualTo("rows [1]");
      }
    });
  }

  @Test
  void aParameterIsComparedAsInPostgreSql() throws Exception {
    compare((postgres, arcade) -> {
      final List<List<String>> answers = new ArrayList<>();
      for (final Side side : List.of(postgres, arcade))
        try (final Connection connection = side.connect(false)) {
          answer(connection, "CREATE TABLE p (c char(4) PRIMARY KEY, n int)");
          final List<String> found = new ArrayList<>();
          try (final PreparedStatement insert = connection.prepareStatement("INSERT INTO p VALUES (?, ?)")) {
            insert.setString(1, "ab");
            insert.setInt(2, 1);
            found.add("" + insert.executeUpdate());
          }
          for (final String value : List.of("ab", "ab  ", "a"))
            try (final PreparedStatement select = connection.prepareStatement("SELECT c, n FROM p WHERE c = ?")) {
              select.setString(1, value);
              try (final ResultSet rows = select.executeQuery()) {
                found.add(rows.next() ? rows.getString(1) + rows.getInt(2) + rows.getMetaData().getColumnTypeName(1) : "none");
              }
            }
          // a value that the driver itself declares as character(n)
          try (final PreparedStatement select = connection.prepareStatement("SELECT c = ?, ?::text || '|', ?::char(3) || '|' FROM p")) {
            for (int i = 1; i <= 3; i++)
              select.setObject(i, "ab  ", Types.CHAR);
            try (final ResultSet rows = select.executeQuery()) {
              found.add(rows.next() ? rows.getString(1) + rows.getString(2) + rows.getString(3) : "none");
            }
          }
          try (final PreparedStatement update = connection.prepareStatement("UPDATE p SET c = ? FROM (SELECT 1 AS k) s WHERE n = s.k")) {
            update.setObject(1, "cd ", Types.CHAR);
            found.add("" + update.executeUpdate());
          }
          found.add(answer(connection, "SELECT c, octet_length(c) FROM p"));
          answers.add(found);
        }
      assertThat(answers.get(1)).isEqualTo(answers.get(0)).startsWith("1", "ab  1bpchar", "ab  1bpchar", "none");
    });
  }
}

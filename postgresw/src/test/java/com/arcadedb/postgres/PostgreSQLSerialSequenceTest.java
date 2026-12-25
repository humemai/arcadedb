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
 * The sequence of each {@code serial} column is listed in {@code pg_class} ({@code relkind 'S'}) and tied to its column in
 * {@code pg_depend}, against PostgreSQL 18 (fork issue #247, {@code L49} of {@code agentmeasure/corpus.sql}). Alembic
 * autogenerate reads a {@code column_default} of {@code nextval('tags_t_id_seq'::regclass)} and asks the catalog whether that
 * sequence belongs to the column; when the sequence is not listed, the question fails with {@code 42P01}.
 */
class PostgreSQLSerialSequenceTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SCHEMA = List.of(//
      "CREATE TABLE tags_t (id serial PRIMARY KEY, name text NOT NULL, n bigserial)", //
      "CREATE TABLE plain_t (id integer PRIMARY KEY, name text)");

  /** Alembic's question for a sequence ({@code alembic.ddl.postgresql}, {@code autogen_column_reflect}), with the name written in. */
  private static String alembic(final String sequence) {
    return "select c.relname, a.attname from pg_class as c join pg_depend d on d.objid=c.oid and d.classid='pg_class'::regclass"
        + " and d.refclassid='pg_class'::regclass join pg_class t on t.oid=d.refobjid join pg_attribute a on a.attrelid=t.oid and"
        + " a.attnum=d.refobjsubid where c.relkind='S' and c.oid=cast('" + sequence + "' as regclass)";
  }

  private static final List<String> SEQUENCES = List.of(//
      "SELECT c.relname, c.relkind, n.nspname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE c.relkind = 'S'"
          + " ORDER BY 1",
      "SELECT t.relname, a.attname, d.refobjsubid, d.deptype FROM pg_depend d JOIN pg_class s ON s.oid = d.objid"
          + " JOIN pg_class t ON t.oid = d.refobjid JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = d.refobjsubid"
          + " WHERE s.relkind = 'S' AND d.classid = 'pg_class'::regclass AND d.refclassid = 'pg_class'::regclass ORDER BY 1, 2",
      "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' ORDER BY 1");

  @Test
  void theSequenceOfASerialColumnIsListedAndTiedToItsColumn() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : SCHEMA)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        sameValues(postgres, arcade, alembic("tags_t_id_seq"));
        sameValues(postgres, arcade, alembic("tags_t_n_seq"));
        sameValues(postgres, arcade, alembic("public.tags_t_id_seq"));
        for (final String query : SEQUENCES)
          sameValues(postgres, arcade, query);

        // a sequence that OWNED BY ties to a column no default of which reads it (fork issue #828)
        both(postgres, arcade, "CREATE SEQUENCE own");
        both(postgres, arcade, "ALTER SEQUENCE own OWNED BY plain_t.id");
        sameValues(postgres, arcade, alembic("own"));
        for (final String query : SEQUENCES)
          sameValues(postgres, arcade, query);

        // the sequences go with their table
        both(postgres, arcade, "DROP TABLE tags_t");
        sameValues(postgres, arcade, SEQUENCES.get(0));
        sameError(postgres, arcade, alembic("tags_t_id_seq"), "42P01");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}

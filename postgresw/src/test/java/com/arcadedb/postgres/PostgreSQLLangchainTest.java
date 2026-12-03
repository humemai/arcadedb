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

import java.util.List;

/**
 * The PostgreSQL vector store of LangChain ({@code langchain-postgres}) end to end, against PostgreSQL 18 with pgvector (fork issue
 * #435): a setup that runs twice, a store, and the delete of the collection. The searches wait for fork issue #463. The script
 * runs once against each server and has to print the same lines. The embedding is a fixed fake, so no model and no key are needed.
 */
class PostgreSQLLangchainTest extends PostgreSQLSideBySideTestBase {
  private static final String SCRIPT = """
      import sys
      import psycopg
      import sqlalchemy as sa
      from langchain_core.documents import Document
      from langchain_core.embeddings import DeterministicFakeEmbedding
      from langchain_postgres import PGVector

      CONNINFO = sys.argv[1]
      engine = sa.create_engine("postgresql+psycopg://", creator=lambda: psycopg.connect(CONNINFO))
      embeddings = DeterministicFakeEmbedding(size=8)

      def store():
          return PGVector(embeddings=embeddings, collection_name="docs", connection=engine, use_jsonb=True)

      # the setup runs on every start
      first = store()
      second = store()
      print("setup twice")

      documents = [
          Document(page_content="alpha", metadata={"topic": "a", "n": 1}),
          Document(page_content="beta", metadata={"topic": "b", "n": 2}),
          Document(page_content="gamma", metadata={"topic": "a", "n": 3}),
      ]
      ids = second.add_documents(documents, ids=["d1", "d2", "d3"])
      print(ids)
      # the same ids again change the rows, they do not add any
      second.add_documents(documents, ids=["d1", "d2", "d3"])

      with engine.connect() as connection:
          print(connection.execute(sa.text("SELECT count(*) FROM langchain_pg_collection")).scalar())
          print(connection.execute(sa.text("SELECT id, document, cmetadata->>'topic' FROM langchain_pg_embedding ORDER BY id")).all())

      # the searches wait for the type of a vector column (fork issue #463): pgvector's SQLAlchemy type reads the text '[1,2]' that
      # PostgreSQL sends, and this language announces the column as real[], which psycopg reads as a list

      first.delete_collection()
      with engine.connect() as connection:
          print(connection.execute(sa.text("SELECT count(*) FROM langchain_pg_embedding")).scalar())
          print(connection.execute(sa.text("SELECT count(*) FROM langchain_pg_collection")).scalar())
      """;

  @Test
  void theVectorStoreOfLangchainAnswersAsOnPostgreSqlWithPgvector() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      python(container, SCRIPT, List.of("langchain-postgres"));
    }
  }
}

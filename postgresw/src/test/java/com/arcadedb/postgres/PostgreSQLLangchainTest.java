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
 * #435): a setup that runs twice, a store, a search with and without a score, a filter on the metadata, and two deletes. The script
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

      print([d.page_content for d in first.similarity_search("alpha", k=2)])
      print([(d.page_content, round(score, 4)) for d, score in first.similarity_search_with_score("beta", k=3)])
      print([d.page_content for d in first.similarity_search("alpha", k=3, filter={"topic": {"$eq": "a"}})])
      print([d.page_content for d in first.similarity_search("alpha", k=3, filter={"n": {"$gt": 1}})])
      print([d.page_content for d in first.similarity_search("alpha", k=3, filter={"topic": {"$in": ["b", "c"]}})])
      print([d.page_content for d in first.similarity_search_by_vector(embeddings.embed_query("gamma"), k=1)])

      first.delete(ids=["d2"])
      print([d.page_content for d in first.similarity_search("alpha", k=5)])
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

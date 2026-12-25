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
package com.arcadedb.server.grpc;

import com.arcadedb.GlobalConfiguration;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Over gRPC a call outside a transaction starts with nothing of PostgreSQL's session state, and the calls of one transaction
 * share one, which ends with it (fork issue #752).
 */
class GrpcPostgreSQLSessionStateIT extends BaseGrpcServerTest {
  private static final int    CALLS   = 40;
  private static final String CURRVAL = "SELECT currval('s')::text AS t";
  private static final String NOTHING = "not yet defined in this session";

  private ManagedChannel                                  channel;
  private ArcadeDbServiceGrpc.ArcadeDbServiceBlockingStub stub;

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.SERVER_PLUGINS.setValue("GrpcServer:com.arcadedb.server.grpc.GrpcServerPlugin");
  }

  @BeforeEach
  void setup() {
    channel = ManagedChannelBuilder.forAddress("localhost", getServerGrpcPort()).usePlaintext().build();
    final Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("x-arcade-user", Metadata.ASCII_STRING_MARSHALLER), "root");
    headers.put(Metadata.Key.of("x-arcade-password", Metadata.ASCII_STRING_MARSHALLER), DEFAULT_PASSWORD_FOR_TESTS);
    stub = ArcadeDbServiceGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    getServer(0).getDatabaseForOperator(getDatabaseName()).command("postgresql", "CREATE SEQUENCE s").close();
  }

  @AfterEach
  void shutdownChannel() throws InterruptedException {
    channel.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
  }

  @Test
  void aCallOutsideATransactionStartsWithNothing() {
    // many calls: the server has few idle threads, so a later call runs where an earlier one did
    for (int i = 0; i < CALLS; i++) {
      command("", "SELECT nextval('s')::text AS t");
      assertThatThrownBy(() -> query("", CURRVAL)).isInstanceOf(StatusRuntimeException.class).hasMessageContaining(NOTHING);
      assertThatThrownBy(() -> command("", CURRVAL)).isInstanceOf(StatusRuntimeException.class).hasMessageContaining(NOTHING);
      assertThatThrownBy(() -> stream(CURRVAL)).isInstanceOf(StatusRuntimeException.class).hasMessageContaining(NOTHING);
    }
  }

  @Test
  void theCallsOfATransactionShareOneState() {
    final String first = begin();
    final String second = begin();
    command(first, "SELECT nextval('s')::text AS t");
    command(second, "SELECT nextval('s')::text AS t");
    final String mine = query(first, CURRVAL);
    assertThat(query(second, CURRVAL)).isNotEqualTo(mine);
    assertThat(query(first, CURRVAL)).isEqualTo(mine);
    stub.commitTransaction(CommitTransactionRequest.newBuilder().setTransaction(tx(first)).build());
    stub.rollbackTransaction(RollbackTransactionRequest.newBuilder().setTransaction(tx(second)).build());

    final String third = begin();
    assertThatThrownBy(() -> query(third, CURRVAL)).hasMessageContaining(NOTHING);
  }

  private String begin() {
    return stub.beginTransaction(BeginTransactionRequest.newBuilder().setDatabase(getDatabaseName()).build()).getTransactionId();
  }

  private TransactionContext tx(final String id) {
    return TransactionContext.newBuilder().setTransactionId(id).setDatabase(getDatabaseName()).build();
  }

  private void command(final String id, final String sql) {
    final ExecuteCommandRequest.Builder request = ExecuteCommandRequest.newBuilder().setDatabase(getDatabaseName())
        .setLanguage("postgresql").setCommand(sql).setReturnRows(true);
    if (!id.isEmpty())
      request.setTransaction(tx(id));
    stub.executeCommand(request.build());
  }

  private String query(final String id, final String sql) {
    final ExecuteQueryRequest.Builder request = ExecuteQueryRequest.newBuilder().setDatabase(getDatabaseName())
        .setLanguage("postgresql").setQuery(sql);
    if (!id.isEmpty())
      request.setTransaction(tx(id));
    return stub.executeQuery(request.build()).getResults(0).getRecords(0).getPropertiesMap().get("t").getStringValue();
  }

  private void stream(final String sql) {
    stub.streamQuery(StreamQueryRequest.newBuilder().setDatabase(getDatabaseName()).setLanguage("postgresql").setQuery(sql).build())
        .forEachRemaining(batch -> {
        });
  }
}

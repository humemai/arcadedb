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
package com.arcadedb.mcp;

import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.BaseGraphServerTest;
import com.arcadedb.server.security.ServerSecurityUser;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** A tool call over MCP starts with nothing of PostgreSQL's session state (fork issue #752). */
class MCPPostgreSQLSessionStateTest extends BaseGraphServerTest {

  @Test
  void aToolCallDoesNotFindTheValuesOfTheOneBeforeIt() {
    getServerDatabase(0, getDatabaseName()).command("postgresql", "CREATE SEQUENCE s").close();
    final MCPConfiguration config = new MCPConfiguration(Path.of("target", "mcp752"));
    config.setEnabled(true);
    config.setAllowedUsers(List.of("root"));
    config.setAllowInsert(true);
    config.setAllowUpdate(true);
    final ServerSecurityUser user = getServer(0).getSecurity().authenticate("root", DEFAULT_PASSWORD_FOR_TESTS, null);
    // dispatched on this thread, so the calls are served by one thread for certain
    final MCPDispatcher dispatcher = new MCPDispatcher(getServer(0), config, "http");

    // what this thread ran before the call is not of the call
    getServerDatabase(0, getDatabaseName()).command("postgresql", "SELECT nextval('s')").close();
    assertThat(call(dispatcher, user, "query", "query", "SELECT currval('s') AS t")).contains("not yet defined in this session");

    final String next = call(dispatcher, user, "execute_command", "command", "SELECT nextval('s') AS t");
    assertThat(next).contains("\"isError\":false");
    assertThat(call(dispatcher, user, "query", "query", "SELECT currval('s') AS t")).contains("not yet defined in this session");

    call(dispatcher, user, "execute_command", "command", "SELECT nextval('s') AS t");
    assertThat(call(dispatcher, user, "execute_command", "command", "SELECT lastval() AS t")).contains("not yet defined in this session");
  }

  private String call(final MCPDispatcher dispatcher, final ServerSecurityUser user, final String tool, final String argument,
      final String text) {
    return dispatcher.dispatch(new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call").put("params",
        new JSONObject().put("name", tool).put("arguments",
            new JSONObject().put("database", getDatabaseName()).put("language", "postgresql").put(argument, text))), user,
        MCPStdioServer.STDIO_CLIENT).json().getJSONObject("result").toString();
  }
}

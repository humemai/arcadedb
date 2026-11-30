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

import com.arcadedb.exception.ArcadeDBException;

public class PostgresProtocolException extends ArcadeDBException {
  /** The SQLSTATE of a {@link #refusal}, {@code null} for any other failure. */
  final String sqlState;

  public PostgresProtocolException(final String message) {
    super(message);
    this.sqlState = null;
  }

  public PostgresProtocolException(final String message, final Throwable cause) {
    super(message, cause);
    this.sqlState = null;
  }

  private PostgresProtocolException(final String message, final Throwable cause, final String sqlState) {
    super(message, cause);
    this.sqlState = sqlState;
  }

  /**
   * A refusal of what a client sent that has a SQLSTATE of its own. The message is text this server wrote, with at most a number
   * that the client sent, so the client reads it in production mode too.
   */
  static PostgresProtocolException refusal(final String sqlState, final String message) {
    return new PostgresProtocolException(message, null, sqlState);
  }
}

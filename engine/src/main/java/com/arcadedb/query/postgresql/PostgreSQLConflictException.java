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
package com.arcadedb.query.postgresql;

import com.arcadedb.exception.ConcurrentModificationException;

/**
 * Another transaction changed a row first, SQLSTATE {@code 40001} (serialization_failure): what a statement of the language
 * answers when it meets a {@link ConcurrentModificationException} of the engine. It is one itself, so that a loop that runs a
 * transaction again ({@code database.transaction(...)}) does so for a conflict that a statement finds, as it does for one that
 * the commit finds.
 */
public class PostgreSQLConflictException extends ConcurrentModificationException {
  /** serialization_failure */
  public static final String SQLSTATE = "40001";

  private final boolean retryableOnThisNode;

  public PostgreSQLConflictException(final ConcurrentModificationException cause) {
    super("could not serialize access due to concurrent update: " + cause.getMessage(), cause);
    this.retryableOnThisNode = cause.isRetryableOnThisNode();
  }

  public String getSqlState() {
    return SQLSTATE;
  }

  @Override
  public boolean isRetryableOnThisNode() {
    return retryableOnThisNode;
  }
}

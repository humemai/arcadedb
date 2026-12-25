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

/**
 * The name is no database that the session can read: SQLSTATE {@code 3D000} (invalid_catalog_name).
 */
public class PostgreSQLUndefinedDatabaseException extends PostgreSQLCatalogException {
  /** invalid_catalog_name */
  public static final String SQLSTATE = "3D000";

  public PostgreSQLUndefinedDatabaseException(final String name, final String database) {
    super(SQLSTATE, "database " + quote(name) + " does not exist", "a connection reads one database, " + database);
  }
}

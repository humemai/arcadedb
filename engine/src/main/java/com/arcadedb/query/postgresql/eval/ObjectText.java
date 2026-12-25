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
package com.arcadedb.query.postgresql.eval;

/**
 * A parameter of the type {@code regclass} or {@code regtype}: the name that PostgreSQL prints, or the number where no object has
 * it, or {@code -} for the OID 0. It is a {@code text} value for every operator, and the type the language reports for it is the
 * one of the parameter, so that the binary format answers the OID (fork issue #722).
 *
 * @param name     the value as the language reads it
 * @param typeName {@code regclass} or {@code regtype}
 */
public record ObjectText(String name, String typeName) {
  /** A name as the language prints it for a {@code regclass}, so a parameter and a cast of the same object are equal. */
  public static String printed(final String name) {
    return RegClass.printed(name);
  }
}

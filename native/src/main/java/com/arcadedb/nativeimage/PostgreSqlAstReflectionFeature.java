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
package com.arcadedb.nativeimage;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

import java.lang.reflect.RecordComponent;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registers the record components of the {@code postgresql} language's classes for reflection.
 *
 * <p>The language walks its parse tree generically, through {@code Class.getRecordComponents()} and the accessors. A native
 * image refuses that for a record it has no registration for, and the first statement over the wire protocol ended its
 * connection. The registration is driven by reachability, so a node added later is registered without editing a list.
 */
public final class PostgreSqlAstReflectionFeature implements Feature {
  static final String PACKAGE = "com.arcadedb.query.postgresql.";

  private final Set<Class<?>> registered = ConcurrentHashMap.newKeySet();

  @Override
  public String getDescription() {
    return "Registers the records of the postgresql language for reflection";
  }

  @Override
  public void beforeAnalysis(final BeforeAnalysisAccess access) {
    access.registerSubtypeReachabilityHandler((a, type) -> register(type), Record.class);
  }

  private void register(final Class<?> type) {
    if (!type.isRecord() || !type.getName().startsWith(PACKAGE) || !registered.add(type))
      return;

    RuntimeReflection.register(type);
    // the query getRecordComponents() runs, and the accessors it hands out invocable
    RuntimeReflection.registerAllRecordComponents(type);
    for (final RecordComponent component : type.getRecordComponents())
      RuntimeReflection.register(component.getAccessor());
  }
}

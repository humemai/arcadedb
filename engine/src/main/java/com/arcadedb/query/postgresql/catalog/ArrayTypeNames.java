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
package com.arcadedb.query.postgresql.catalog;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The names of the array types of the types that users make, the enum types and the row types of tables and views (fork issue
 * #952), for the system catalogs and for {@code regtype}.
 */
public final class ArrayTypeNames {
  private ArrayTypeNames() {
  }

  /**
   * As PostgreSQL names them: {@code _} and the name of the element, with one more {@code _} while a type has that name. A name
   * with fewer leading underscores takes its array name first.
   *
   * @return the name of the array type of each element, by the name of the element
   */
  public static Map<String, String> of(final Collection<String> elements) {
    final Set<String> taken = new HashSet<>(elements);
    final Map<String, String> names = new HashMap<>(elements.size() * 2);
    elements.stream().sorted(Comparator.comparingInt(ArrayTypeNames::leadingUnderscores).thenComparing(Function.identity()))
        .forEach(element -> {
          String name = "_" + element;
          while (!taken.add(name))
            name = "_" + name;
          names.put(element, name);
        });
    return names;
  }

  private static int leadingUnderscores(final String name) {
    int count = 0;
    while (count < name.length() && name.charAt(count) == '_')
      count++;
    return count;
  }
}

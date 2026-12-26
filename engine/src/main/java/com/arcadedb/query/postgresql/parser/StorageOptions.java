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
package com.arcadedb.query.postgresql.parser;

import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The storage options of PostgreSQL 18 (fork issue #966). They change no answer there and have no effect here, and an option or a
 * value that PostgreSQL does not take is refused with its own error.
 */
final class StorageOptions {
  /** What a value has to be: a boolean, or a number of a range, and for an integer one a whole number. */
  private record Range(BigDecimal least, BigDecimal most, boolean whole) {
  }

  private static final Range BOOLEAN = new Range(null, null, false);
  /** {@code vacuum_index_cleanup}: a boolean or {@code auto}. */
  private static final Range AUTO    = new Range(null, null, true);

  private static final Map<String, Range> TABLE = Map.ofEntries(
      Map.entry("fillfactor", whole(10, 100)),
      Map.entry("toast_tuple_target", whole(128, 8160)),
      Map.entry("parallel_workers", whole(0, 1024)),
      Map.entry("autovacuum_enabled", BOOLEAN),
      Map.entry("autovacuum_vacuum_threshold", whole(0, Integer.MAX_VALUE)),
      Map.entry("autovacuum_vacuum_max_threshold", whole(-1, Integer.MAX_VALUE)),
      Map.entry("autovacuum_vacuum_insert_threshold", whole(-1, Integer.MAX_VALUE)),
      Map.entry("autovacuum_analyze_threshold", whole(0, Integer.MAX_VALUE)),
      Map.entry("autovacuum_vacuum_cost_limit", whole(1, 10_000)),
      Map.entry("autovacuum_vacuum_cost_delay", real(100)),
      Map.entry("autovacuum_freeze_min_age", whole(0, 1_000_000_000)),
      Map.entry("autovacuum_freeze_max_age", whole(100_000, 2_000_000_000)),
      Map.entry("autovacuum_freeze_table_age", whole(0, 2_000_000_000)),
      Map.entry("autovacuum_multixact_freeze_min_age", whole(0, 1_000_000_000)),
      Map.entry("autovacuum_multixact_freeze_max_age", whole(10_000, 2_000_000_000)),
      Map.entry("autovacuum_multixact_freeze_table_age", whole(0, 2_000_000_000)),
      Map.entry("log_autovacuum_min_duration", whole(-1, Integer.MAX_VALUE)),
      Map.entry("autovacuum_vacuum_scale_factor", real(100)),
      Map.entry("autovacuum_vacuum_insert_scale_factor", real(100)),
      Map.entry("autovacuum_analyze_scale_factor", real(100)),
      Map.entry("vacuum_max_eager_freeze_failure_rate", real(1)),
      Map.entry("vacuum_index_cleanup", AUTO),
      Map.entry("vacuum_truncate", BOOLEAN),
      Map.entry("user_catalog_table", BOOLEAN));

  /** The options of a table that its TOAST table does not have. */
  private static final Set<String> NOT_OF_TOAST = Set.of("fillfactor", "toast_tuple_target", "parallel_workers",
      "user_catalog_table", "autovacuum_analyze_threshold", "autovacuum_analyze_scale_factor");

  private static final Map<String, Range> BTREE = Map.of("fillfactor", whole(10, 100), "deduplicate_items", BOOLEAN);
  private static final Map<String, Range> GIN   = Map.of("fastupdate", BOOLEAN,
      "gin_pending_list_limit", whole(64, Integer.MAX_VALUE));

  private final Map<String, Range> options;
  private final boolean            toast;
  private final Set<String>        given = new HashSet<>();

  private StorageOptions(final Map<String, Range> options, final boolean toast) {
    this.options = options;
    this.toast = toast;
  }

  static StorageOptions ofTable() {
    return new StorageOptions(TABLE, true);
  }

  /** @return {@code null} for an access method whose options are not listed here */
  static StorageOptions ofIndex(final String method) {
    return switch (method) {
      case "btree" -> new StorageOptions(BTREE, false);
      case "gin" -> new StorageOptions(GIN, false);
      default -> null;
    };
  }

  /**
   * One option of the list.
   *
   * @param namespace the name before the dot, {@code null} when there is none
   * @param value     what is written after the {@code =}, without quotes, {@code null} when there is none
   * @param reset     whether the list is that of {@code RESET}, which takes a name it does not know
   */
  void check(final String namespace, final String name, final String value, final boolean reset) {
    if (namespace != null && !(toast && "toast".equals(namespace)))
      throw refused("unrecognized parameter namespace \"" + namespace + "\"");
    if (reset) {
      if (value != null)
        throw new PostgreSQLEvaluationException("42601", "RESET must not include values for parameters");
      return;
    }
    if (!given.add(namespace == null ? name : namespace + "." + name))
      throw refused("parameter \"" + name + "\" specified more than once");
    final Range range = options.get(name);
    if (range == null || namespace != null && NOT_OF_TOAST.contains(name))
      throw refused("unrecognized parameter \"" + name + "\"");
    final String written = value == null ? "true" : value;
    if (range == BOOLEAN || range == AUTO) {
      if (!isBoolean(written) && !(range == AUTO && "auto".equalsIgnoreCase(written)))
        throw refused("invalid value for " + (range == AUTO ? "enum" : "boolean") + " option \"" + name + "\": " + written);
      return;
    }
    BigDecimal number;
    try {
      number = new BigDecimal(written.trim().replace("_", ""));
    } catch (final NumberFormatException e) {
      throw refused("invalid value for " + (range.whole() ? "integer" : "floating point") + " option \"" + name + "\": " + written);
    }
    // far below one: rounding it would first compute a power of ten as long as its exponent
    if (range.whole() && number.signum() != 0 && number.scale() - number.precision() > 1)
      number = BigDecimal.ZERO;
    else if (range.whole() && number.abs().compareTo(range.most().max(BigDecimal.ONE).multiply(BigDecimal.TEN)) < 0)
      number = number.setScale(0, RoundingMode.HALF_EVEN);
    if (number.compareTo(range.least()) < 0 || number.compareTo(range.most()) > 0)
      throw refused("value " + written + " out of bounds for option \"" + name + "\"");
  }

  /** As {@code parse_bool} of PostgreSQL: any start of the words that is not ambiguous, and 1 and 0. */
  private static boolean isBoolean(final String value) {
    final String word = value.toLowerCase(Locale.ROOT);
    if (word.isEmpty())
      return false;
    return "true".startsWith(word) || "false".startsWith(word) || "yes".startsWith(word) || "no".startsWith(word)
        || word.length() > 1 && ("on".startsWith(word) || "off".startsWith(word)) || "1".equals(word) || "0".equals(word);
  }

  private static Range whole(final long least, final long most) {
    return new Range(BigDecimal.valueOf(least), BigDecimal.valueOf(most), true);
  }

  private static Range real(final long most) {
    return new Range(BigDecimal.ZERO, BigDecimal.valueOf(most), false);
  }

  private static PostgreSQLEvaluationException refused(final String message) {
    return new PostgreSQLEvaluationException("22023", message);
  }
}

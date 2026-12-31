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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The keys of a {@code GROUP BY}, a join, and an {@code EXISTS} (fork issue #880): which values are equal, as PostgreSQL 18.7 answers it, and
 * that a value with one form is its own key.
 */
class GroupKeysTest extends TestHelper {
  private static final List<String> SETUP = List.of(//
      "CREATE TABLE ka (id int PRIMARY KEY, s smallint, i int, l bigint, n numeric, r real, d double precision, t text, v varchar(10), b boolean, da date, ts timestamp, tz timestamptz, u uuid, c char(2), w char(5))",
      "CREATE TABLE kb (id int PRIMARY KEY, s smallint, i int, l bigint, n numeric, r real, d double precision, t text, v varchar(10), b boolean, da date, ts timestamp, tz timestamptz, u uuid, c char(2), w char(5))",
      "INSERT INTO ka VALUES (1, 1, 1, 1, 1.0, 1, 1, 'a', 'a', true, '2020-01-01', '2020-01-01 00:00:00', '2020-01-01 00:00:00+00', '0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5a', 'a', 'a')",
      "INSERT INTO ka VALUES (2, 1, 1, 1, 1.00, 1.0, 1.0, 'A', 'A', false, '2020-01-02', '2020-01-02 00:00:00', '2020-01-01 02:00:00+02', '0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5b', 'A', 'A')",
      "INSERT INTO ka VALUES (3, 0, 0, 0, 0.00, '-0', '-0', 'a ', 'a ', true, '2020-01-01', '2020-01-01 00:00:00.000001', '2020-01-02 00:00:00+00', '0A1B2C3D-0A1B-0A1B-0A1B-0A1B2C3D4E5A', 'a ', 'a  ')",
      "INSERT INTO ka VALUES (4, 0, 0, 0, 0, 0, 0, 'a', 'a', NULL, NULL, '2020-01-01 00:00:00', NULL, NULL, ' a', ' a')",
      "INSERT INTO ka VALUES (5, NULL, NULL, NULL, NULL, 'NaN', 'NaN', '', '', NULL, NULL, NULL, NULL, NULL, '', '')",
      "INSERT INTO ka VALUES (6, NULL, NULL, NULL, NULL, 'NaN', 'NaN', NULL, NULL, NULL, '2020-01-02', NULL, '2020-01-02 00:00:00+00', NULL, NULL, NULL)",
      "INSERT INTO ka VALUES (7, -5, 100000, 5000000000, 100000.000, 0.1, 0.1, E'e\\u0301', E'e\\u0301', false, '1999-12-31', '1999-12-31 00:00:00', '1999-12-31 00:00:00+00', '0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5c', E'e\\u0301', E'e\\u0301')",
      "INSERT INTO ka VALUES (8, 300, 300, 300, 1E+2, 'Infinity', '-Infinity', E'\\u00e9', E'\\u00e9', true, '2020-01-02', '2020-01-02 00:00:00', '2020-01-02 00:00:00+00', '0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5b', 'b', E'b\\t')",
      "INSERT INTO kb VALUES (1, 0, 0, 0, 0, 0, 0, 'a', 'a', NULL, NULL, '2020-01-01 00:00:00', NULL, NULL, ' a', ' a')",
      "INSERT INTO kb VALUES (2, NULL, NULL, NULL, NULL, 'NaN', 'NaN', '', '', NULL, NULL, NULL, NULL, NULL, '', '')",
      "INSERT INTO kb VALUES (3, NULL, NULL, NULL, NULL, 'NaN', 'NaN', NULL, NULL, NULL, '2020-01-02', NULL, '2020-01-02 00:00:00+00', NULL, NULL, NULL)",
      "INSERT INTO kb VALUES (4, -5, 100000, 5000000000, 100000.000, 0.1, 0.1, E'e\\u0301', E'e\\u0301', false, '1999-12-31', '1999-12-31 00:00:00', '1999-12-31 00:00:00+00', '0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5c', E'e\\u0301', E'e\\u0301')",
      "INSERT INTO kb VALUES (5, 300, 300, 300, 1E+2, 'Infinity', '-Infinity', E'\\u00e9', E'\\u00e9', true, '2020-01-02', '2020-01-02 00:00:00', '2020-01-02 00:00:00+00', '0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5b', 'b', E'b\\t')",
      "INSERT INTO kb VALUES (6, 1, 1, 1, 1.0, 1, 1, 'a', 'a', true, '2020-01-01', '2020-01-01 00:00:00', '2020-01-01 00:00:00+00', '0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5a', 'a', 'a')",
      "INSERT INTO kb VALUES (7, 1, 1, 1, 1.00, 1.0, 1.0, 'A', 'A', false, '2020-01-02', '2020-01-02 00:00:00', '2020-01-01 02:00:00+02', '0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5b', 'A', 'A')",
      "INSERT INTO kb VALUES (8, 0, 0, 0, 0.00, '-0', '-0', 'a ', 'a ', true, '2020-01-01', '2020-01-01 00:00:00.000001', '2020-01-02 00:00:00+00', '0A1B2C3D-0A1B-0A1B-0A1B-0A1B2C3D4E5A', 'a ', 'a  ')");

  /** Each statement with the rows that PostgreSQL gives, {@code -} for {@code NULL}. */
  private static final Map<String, String> ANSWERS = new LinkedHashMap<>();

  static {
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY s ORDER BY 2",
        "2 1 3, 2 3 7, 2 5 11, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY i ORDER BY 2",
        "2 1 3, 2 3 7, 2 5 11, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY l ORDER BY 2",
        "2 1 3, 2 3 7, 2 5 11, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY n ORDER BY 2",
        "2 1 3, 2 3 7, 2 5 11, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY r ORDER BY 2",
        "2 1 3, 2 3 7, 2 5 11, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY d ORDER BY 2",
        "2 1 3, 2 3 7, 2 5 11, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY t ORDER BY 2",
        "2 1 5, 1 2 2, 1 3 3, 1 5 5, 1 6 6, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY v ORDER BY 2",
        "2 1 5, 1 2 2, 1 3 3, 1 5 5, 1 6 6, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY b ORDER BY 2",
        "3 1 12, 2 2 9, 3 4 15");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY da ORDER BY 2",
        "2 1 4, 3 2 16, 2 4 9, 1 7 7");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY ts ORDER BY 2",
        "2 1 5, 2 2 10, 1 3 3, 2 5 11, 1 7 7");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY tz ORDER BY 2",
        "2 1 3, 3 3 17, 2 4 9, 1 7 7");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY u ORDER BY 2",
        "2 1 4, 2 2 10, 3 4 15, 1 7 7");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY c ORDER BY 2",
        "2 1 4, 1 2 2, 1 4 4, 1 5 5, 1 6 6, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY w ORDER BY 2",
        "2 1 4, 1 2 2, 1 4 4, 1 5 5, 1 6 6, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY n, t ORDER BY 2",
        "1 1 1, 1 2 2, 1 3 3, 1 4 4, 1 5 5, 1 6 6, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY i, da ORDER BY 2",
        "1 1 1, 1 2 2, 1 3 3, 1 4 4, 1 5 5, 1 6 6, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY c, w ORDER BY 2",
        "2 1 4, 1 2 2, 1 4 4, 1 5 5, 1 6 6, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY ROLLUP (l) ORDER BY 2, 1",
        "2 1 3, 8 1 36, 2 3 7, 2 5 11, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT count(*), min(id), sum(id) FROM ka GROUP BY l + 1 ORDER BY 2",
        "2 1 3, 2 3 7, 2 5 11, 1 7 7, 1 8 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.s = b.s ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.s = a.s) ORDER BY 1",
        "1, 2, 3, 4, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.i = b.i ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.i = a.i) ORDER BY 1",
        "1, 2, 3, 4, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.l = b.l ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.l = a.l) ORDER BY 1",
        "1, 2, 3, 4, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.n = b.n ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.n = a.n) ORDER BY 1",
        "1, 2, 3, 4, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.r = b.r ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 5 2, 5 3, 6 2, 6 3, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.r = a.r) ORDER BY 1",
        "1, 2, 3, 4, 5, 6, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.d = b.d ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 5 2, 5 3, 6 2, 6 3, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.d = a.d) ORDER BY 1",
        "1, 2, 3, 4, 5, 6, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.t = b.t ORDER BY 1, 2",
        "1 1, 1 6, 2 7, 3 8, 4 1, 4 6, 5 2, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.t = a.t) ORDER BY 1",
        "1, 2, 3, 4, 5, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.v = b.v ORDER BY 1, 2",
        "1 1, 1 6, 2 7, 3 8, 4 1, 4 6, 5 2, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.v = a.v) ORDER BY 1",
        "1, 2, 3, 4, 5, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.b = b.b ORDER BY 1, 2",
        "1 5, 1 6, 1 8, 2 4, 2 7, 3 5, 3 6, 3 8, 7 4, 7 7, 8 5, 8 6, 8 8");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.b = a.b) ORDER BY 1",
        "1, 2, 3, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.da = b.da ORDER BY 1, 2",
        "1 6, 1 8, 2 3, 2 5, 2 7, 3 6, 3 8, 6 3, 6 5, 6 7, 7 4, 8 3, 8 5, 8 7");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.da = a.da) ORDER BY 1",
        "1, 2, 3, 6, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.ts = b.ts ORDER BY 1, 2",
        "1 1, 1 6, 2 5, 2 7, 3 8, 4 1, 4 6, 7 4, 8 5, 8 7");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.ts = a.ts) ORDER BY 1",
        "1, 2, 3, 4, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.tz = b.tz ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 3, 3 5, 3 8, 6 3, 6 5, 6 8, 7 4, 8 3, 8 5, 8 8");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.tz = a.tz) ORDER BY 1",
        "1, 2, 3, 6, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.u = b.u ORDER BY 1, 2",
        "1 6, 1 8, 2 5, 2 7, 3 6, 3 8, 7 4, 8 5, 8 7");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.u = a.u) ORDER BY 1",
        "1, 2, 3, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.c = b.c ORDER BY 1, 2",
        "1 6, 1 8, 2 7, 3 6, 3 8, 4 1, 5 2, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.c = a.c) ORDER BY 1",
        "1, 2, 3, 4, 5, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.w = b.w ORDER BY 1, 2",
        "1 6, 1 8, 2 7, 3 6, 3 8, 4 1, 5 2, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.w = a.w) ORDER BY 1",
        "1, 2, 3, 4, 5, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.s = b.i ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.i = a.s) ORDER BY 1",
        "1, 2, 3, 4, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.s = b.l ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.l = a.s) ORDER BY 1",
        "1, 2, 3, 4, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.i = b.l ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.l = a.i) ORDER BY 1",
        "1, 2, 3, 4, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.l = b.s ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.s = a.l) ORDER BY 1",
        "1, 2, 3, 4, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.i = b.n ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 7 4");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.n = a.i) ORDER BY 1",
        "1, 2, 3, 4, 7");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.n = b.l ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.l = a.n) ORDER BY 1",
        "1, 2, 3, 4");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.i = b.r ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.r = a.i) ORDER BY 1",
        "1, 2, 3, 4");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.l = b.d ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.d = a.l) ORDER BY 1",
        "1, 2, 3, 4");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.n = b.d ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.d = a.n) ORDER BY 1",
        "1, 2, 3, 4");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.r = b.d ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 5 2, 5 3, 6 2, 6 3");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.d = a.r) ORDER BY 1",
        "1, 2, 3, 4, 5, 6");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.t = b.v ORDER BY 1, 2",
        "1 1, 1 6, 2 7, 3 8, 4 1, 4 6, 5 2, 7 4, 8 5");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.v = a.t) ORDER BY 1",
        "1, 2, 3, 4, 5, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.da = b.ts ORDER BY 1, 2",
        "1 1, 1 6, 2 5, 2 7, 3 1, 3 6, 6 5, 6 7, 7 4, 8 5, 8 7");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.ts = a.da) ORDER BY 1",
        "1, 2, 3, 6, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.ts = b.da ORDER BY 1, 2",
        "1 6, 1 8, 2 3, 2 5, 2 7, 4 6, 4 8, 7 4, 8 3, 8 5, 8 7");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.da = a.ts) ORDER BY 1",
        "1, 2, 4, 7, 8");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.c = b.w ORDER BY 1, 2",
        "1 6, 1 8, 2 7, 3 6, 3 8, 4 1, 5 2, 7 4");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.w = a.c) ORDER BY 1",
        "1, 2, 3, 4, 5, 7");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.w = b.c ORDER BY 1, 2",
        "1 6, 1 8, 2 7, 3 6, 3 8, 4 1, 5 2, 7 4");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.c = a.w) ORDER BY 1",
        "1, 2, 3, 4, 5, 7");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.c = b.t ORDER BY 1, 2",
        "1 1, 1 6, 2 7, 3 1, 3 6, 5 2, 7 4");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.t = a.c) ORDER BY 1",
        "1, 2, 3, 5, 7");
    ANSWERS.put("SELECT a.id, b.id FROM ka a JOIN kb b ON a.v = b.c ORDER BY 1, 2",
        "1 6, 1 8, 2 7, 3 6, 3 8, 4 6, 4 8, 5 2, 7 4");
    ANSWERS.put("SELECT a.id FROM ka a WHERE EXISTS (SELECT 1 FROM kb b WHERE b.c = a.v) ORDER BY 1",
        "1, 2, 3, 4, 5, 7");
    ANSWERS.put("SELECT a.id, b.id FROM ka a LEFT JOIN kb b ON a.i = b.l AND a.t = b.v ORDER BY 1, 2",
        "1 6, 2 7, 3 8, 4 1, 5 -, 6 -, 7 -, 8 5");
    ANSWERS.put("SELECT a.id, b.id FROM ka a FULL JOIN kb b ON a.l = b.l ORDER BY 1, 2",
        "1 6, 1 7, 2 6, 2 7, 3 1, 3 8, 4 1, 4 8, 5 -, 6 -, 7 4, 8 5, - 2, - 3");
  }

  @Test
  void theSameValuesAreEqualAsInPostgreSQL() {
    for (final String sql : SETUP)
      database.transaction(() -> database.command("postgresql", sql).close());
    ANSWERS.forEach((sql, expected) -> assertThat(rows(sql)).as(sql).isEqualTo(expected));
  }

  private String rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(row.getProperty(name) == null ? "-" : row.getProperty(name).toString());
        rows.add(String.join(" ", values));
      }
    }
    return String.join(", ", rows);
  }

  @Test
  void theValueOfOneColumnIsItsOwnKey() {
    for (final Map.Entry<PgType, Object> column : Map.of(PgType.INT8, (Object) 5_000_000_000L, PgType.TEXT, "text", PgType.DATE,
        LocalDate.of(2020, 1, 1)).entrySet())
      assertThat(keys(column.getKey()).of(new Object[] { column.getValue(), "an aggregate" })).as("%s", column.getKey())
          .isSameAs(column.getValue());
  }

  @Test
  void aValueWithSeveralFormsGetsOne() {
    assertThat(keys(PgType.NUMERIC).of(new Object[] { new BigDecimal("1.00") })).isEqualTo(keys(PgType.NUMERIC).of(
        new Object[] { new BigDecimal("1.0") }));
    assertThat(keys(PgType.FLOAT8).of(new Object[] { -0.0 })).isEqualTo(keys(PgType.FLOAT8).of(new Object[] { 0.0 }));
    assertThat(keys(PgType.NUMERIC, PgType.INT4).of(new Object[] { new BigDecimal("1.00"), 1 })).isEqualTo(List.of(new BigDecimal("1"), 1));
    // the key of a group is hashed for the file that it goes to, also that of NULL
    assertThat(keys(PgType.INT8).of(new Object[] { null })).isNotNull().isEqualTo(keys(PgType.INT8).of(new Object[] { null }));
  }

  private static GroupKeys keys(final PgType... types) {
    final Evaluable[] keys = new Evaluable[types.length];
    for (int i = 0; i < keys.length; i++)
      keys[i] = new Evaluable.Slot(types[i], i);
    return new GroupKeys(keys);
  }
}

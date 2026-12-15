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

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.JsonPath;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A {@code jsonpath} value reads back as the text PostgreSQL 18 prints (fork issue #612). Every pair is a statement of
 * PostgreSQL's {@code jsonpath} and {@code jsonpath_encoding} regression files (tag REL_18_7) and the text its expected output
 * shows; the pairs of a part that the language refuses ({@code 0A000}) are counted, not compared.
 */
class JsonPathCanonicalTest extends TestHelper {
  private static final String[][] PAIRS = {
      { "$", "$" },
      { "strict $", "strict $" },
      { "lax $", "$" },
      { "$.a", "$.\"a\"" },
      { "$.a.v", "$.\"a\".\"v\"" },
      { "$.a.*", "$.\"a\".*" },
      { "$.*[*]", "$.*[*]" },
      { "$.a[*]", "$.\"a\"[*]" },
      { "$.a[*][*]", "$.\"a\"[*][*]" },
      { "$[*]", "$[*]" },
      { "$[0]", "$[0]" },
      { "$[*][0]", "$[*][0]" },
      { "$[*].a", "$[*].\"a\"" },
      { "$[*][0].a.b", "$[*][0].\"a\".\"b\"" },
      { "$.a.**.b", "$.\"a\".**.\"b\"" },
      { "$.a.**{2}.b", "$.\"a\".**{2}.\"b\"" },
      { "$.a.**{2 to 2}.b", "$.\"a\".**{2}.\"b\"" },
      { "$.a.**{2 to 5}.b", "$.\"a\".**{2 to 5}.\"b\"" },
      { "$.a.**{0 to 5}.b", "$.\"a\".**{0 to 5}.\"b\"" },
      { "$.a.**{5 to last}.b", "$.\"a\".**{5 to last}.\"b\"" },
      { "$.a.**{last}.b", "$.\"a\".**{last}.\"b\"" },
      { "$.a.**{last to 5}.b", "$.\"a\".**{last to 5}.\"b\"" },
      { "$+1", "($ + 1)" },
      { "$-1", "($ - 1)" },
      { "$--+1", "($ - -1)" },
      { "$.a/+-1", "($.\"a\" / -1)" },
      { "1 * 2 + 4 % -3 != false", "(1 * 2 + 4 % -3 != false)" },
      { "\"\\b\\f\\r\\n\\t\\v\\\"\\'\\\\\"", "\"\\b\\f\\r\\n\\t\\u000b\\\"'\\\\\"" },
      { "\"\\x50\\u0067\\u{53}\\u{051}\\u{00004C}\"", "\"PgSQL\"" },
      { "$.foo\\x50\\u0067\\u{53}\\u{051}\\u{00004C}\\t\\\"bar", "$.\"fooPgSQL\\t\\\"bar\"" },
      { "\"\\z\"", "\"z\"" },
      { "$.g ? ($.a == 1)", "$.\"g\"?($.\"a\" == 1)" },
      { "$.g ? (@ == 1)", "$.\"g\"?(@ == 1)" },
      { "$.g ? (@.a == 1)", "$.\"g\"?(@.\"a\" == 1)" },
      { "$.g ? (@.a == 1 || @.a == 4)", "$.\"g\"?(@.\"a\" == 1 || @.\"a\" == 4)" },
      { "$.g ? (@.a == 1 && @.a == 4)", "$.\"g\"?(@.\"a\" == 1 && @.\"a\" == 4)" },
      { "$.g ? (@.a == 1 || @.a == 4 && @.b == 7)", "$.\"g\"?(@.\"a\" == 1 || @.\"a\" == 4 && @.\"b\" == 7)" },
      { "$.g ? (@.a == 1 || !(@.a == 4) && @.b == 7)", "$.\"g\"?(@.\"a\" == 1 || !(@.\"a\" == 4) && @.\"b\" == 7)" },
      { "$.g ? (@.a == 1 || !(@.x >= 123 || @.a == 4) && @.b == 7)", "$.\"g\"?(@.\"a\" == 1 || !(@.\"x\" >= 123 || @.\"a\" == 4) && @.\"b\" == 7)" },
      { "$.g ? (@.x >= @[*]?(@.a > \"abc\"))", "$.\"g\"?(@.\"x\" >= @[*]?(@.\"a\" > \"abc\"))" },
      { "$.g ? ((@.x >= 123 || @.a == 4) is unknown)", "$.\"g\"?((@.\"x\" >= 123 || @.\"a\" == 4) is unknown)" },
      { "$.g ? (exists (@.x))", "$.\"g\"?(exists (@.\"x\"))" },
      { "$.g ? (exists (@.x ? (@ == 14)))", "$.\"g\"?(exists (@.\"x\"?(@ == 14)))" },
      { "$.g ? ((@.x >= 123 || @.a == 4) && exists (@.x ? (@ == 14)))", "$.\"g\"?((@.\"x\" >= 123 || @.\"a\" == 4) && exists (@.\"x\"?(@ == 14)))" },
      { "$.g ? (+@.x >= +-(+@.a + 2))", "$.\"g\"?(+@.\"x\" >= +(-(+@.\"a\" + 2)))" },
      { "$a", "$\"a\"" },
      { "$a.b", "$\"a\".\"b\"" },
      { "$a[*]", "$\"a\"[*]" },
      { "$.g ? (@.zip == $zip)", "$.\"g\"?(@.\"zip\" == $\"zip\")" },
      { "$.a[1,2, 3 to 16]", "$.\"a\"[1,2,3 to 16]" },
      { "$.a[$a + 1, ($b[*]) to -($[0] * 2)]", "$.\"a\"[$\"a\" + 1,$\"b\"[*] to -($[0] * 2)]" },
      { "$.a[$.a.size() - 3]", "$.\"a\"[$.\"a\".size() - 3]" },
      { "\"last\"", "\"last\"" },
      { "$.last", "$.\"last\"" },
      { "$[last]", "$[last]" },
      { "$[$[0] ? (last > 0)]", "$[$[0]?(last > 0)]" },
      { "null.type()", "null.type()" },
      { "(1).type()", "(1).type()" },
      { "1.2.type()", "(1.2).type()" },
      { "\"aaa\".type()", "\"aaa\".type()" },
      { "true.type()", "true.type()" },
      { "$.double().floor().ceiling().abs()", "$.double().floor().ceiling().abs()" },
      { "$.keyvalue().key", "$.keyvalue().\"key\"" },
      { "$.datetime()", "$.datetime()" },
      { "$.datetime(\"datetime template\")", "$.datetime(\"datetime template\")" },
      { "$.bigint().integer().number().decimal()", "$.bigint().integer().number().decimal()" },
      { "$.boolean()", "$.boolean()" },
      { "$.date()", "$.date()" },
      { "$.decimal(4,2)", "$.decimal(4,2)" },
      { "$.string()", "$.string()" },
      { "$.time()", "$.time()" },
      { "$.time(6)", "$.time(6)" },
      { "$.time_tz()", "$.time_tz()" },
      { "$.time_tz(4)", "$.time_tz(4)" },
      { "$.timestamp()", "$.timestamp()" },
      { "$.timestamp(2)", "$.timestamp(2)" },
      { "$.timestamp_tz()", "$.timestamp_tz()" },
      { "$.timestamp_tz(0)", "$.timestamp_tz(0)" },
      { "$ ? (@ starts with \"abc\")", "$?(@ starts with \"abc\")" },
      { "$ ? (@ starts with $var)", "$?(@ starts with $\"var\")" },
      { "$ ? (@ like_regex \"pattern\")", "$?(@ like_regex \"pattern\")" },
      { "$ ? (@ like_regex \"pattern\" flag \"\")", "$?(@ like_regex \"pattern\")" },
      { "$ ? (@ like_regex \"pattern\" flag \"i\")", "$?(@ like_regex \"pattern\" flag \"i\")" },
      { "$ ? (@ like_regex \"pattern\" flag \"is\")", "$?(@ like_regex \"pattern\" flag \"is\")" },
      { "$ ? (@ like_regex \"pattern\" flag \"isim\")", "$?(@ like_regex \"pattern\" flag \"ism\")" },
      { "$ ? (@ like_regex \"pattern\" flag \"q\")", "$?(@ like_regex \"pattern\" flag \"q\")" },
      { "$ ? (@ like_regex \"pattern\" flag \"iq\")", "$?(@ like_regex \"pattern\" flag \"iq\")" },
      { "$ ? (@ like_regex \"pattern\" flag \"smixq\")", "$?(@ like_regex \"pattern\" flag \"ismxq\")" },
      { "$ < 1", "($ < 1)" },
      { "($ < 1) || $.a.b <= $x", "($ < 1 || $.\"a\".\"b\" <= $\"x\")" },
      { "($).a.b", "$.\"a\".\"b\"" },
      { "($.a.b).c.d", "$.\"a\".\"b\".\"c\".\"d\"" },
      { "($.a.b + -$.x.y).c.d", "($.\"a\".\"b\" + -$.\"x\".\"y\").\"c\".\"d\"" },
      { "(-+$.a.b).c.d", "(-(+$.\"a\".\"b\")).\"c\".\"d\"" },
      { "1 + ($.a.b + 2).c.d", "(1 + ($.\"a\".\"b\" + 2).\"c\".\"d\")" },
      { "1 + ($.a.b > 2).c.d", "(1 + ($.\"a\".\"b\" > 2).\"c\".\"d\")" },
      { "($)", "$" },
      { "(($))", "$" },
      { "((($ + 1)).a + ((2)).b ? ((((@ > 1)) || (exists(@.c)))))", "(($ + 1).\"a\" + (2).\"b\"?(@ > 1 || exists (@.\"c\")))" },
      { "$ ? (@.a < 1)", "$?(@.\"a\" < 1)" },
      { "$ ? (@.a < -1)", "$?(@.\"a\" < -1)" },
      { "$ ? (@.a < +1)", "$?(@.\"a\" < 1)" },
      { "$ ? (@.a < .1)", "$?(@.\"a\" < 0.1)" },
      { "$ ? (@.a < -.1)", "$?(@.\"a\" < -0.1)" },
      { "$ ? (@.a < +.1)", "$?(@.\"a\" < 0.1)" },
      { "$ ? (@.a < 0.1)", "$?(@.\"a\" < 0.1)" },
      { "$ ? (@.a < -0.1)", "$?(@.\"a\" < -0.1)" },
      { "$ ? (@.a < +0.1)", "$?(@.\"a\" < 0.1)" },
      { "$ ? (@.a < 10.1)", "$?(@.\"a\" < 10.1)" },
      { "$ ? (@.a < -10.1)", "$?(@.\"a\" < -10.1)" },
      { "$ ? (@.a < +10.1)", "$?(@.\"a\" < 10.1)" },
      { "$ ? (@.a < 1e1)", "$?(@.\"a\" < 10)" },
      { "$ ? (@.a < -1e1)", "$?(@.\"a\" < -10)" },
      { "$ ? (@.a < +1e1)", "$?(@.\"a\" < 10)" },
      { "$ ? (@.a < .1e1)", "$?(@.\"a\" < 1)" },
      { "$ ? (@.a < -.1e1)", "$?(@.\"a\" < -1)" },
      { "$ ? (@.a < +.1e1)", "$?(@.\"a\" < 1)" },
      { "$ ? (@.a < 0.1e1)", "$?(@.\"a\" < 1)" },
      { "$ ? (@.a < -0.1e1)", "$?(@.\"a\" < -1)" },
      { "$ ? (@.a < +0.1e1)", "$?(@.\"a\" < 1)" },
      { "$ ? (@.a < 10.1e1)", "$?(@.\"a\" < 101)" },
      { "$ ? (@.a < -10.1e1)", "$?(@.\"a\" < -101)" },
      { "$ ? (@.a < +10.1e1)", "$?(@.\"a\" < 101)" },
      { "$ ? (@.a < 1e-1)", "$?(@.\"a\" < 0.1)" },
      { "$ ? (@.a < -1e-1)", "$?(@.\"a\" < -0.1)" },
      { "$ ? (@.a < +1e-1)", "$?(@.\"a\" < 0.1)" },
      { "$ ? (@.a < .1e-1)", "$?(@.\"a\" < 0.01)" },
      { "$ ? (@.a < -.1e-1)", "$?(@.\"a\" < -0.01)" },
      { "$ ? (@.a < +.1e-1)", "$?(@.\"a\" < 0.01)" },
      { "$ ? (@.a < 0.1e-1)", "$?(@.\"a\" < 0.01)" },
      { "$ ? (@.a < -0.1e-1)", "$?(@.\"a\" < -0.01)" },
      { "$ ? (@.a < +0.1e-1)", "$?(@.\"a\" < 0.01)" },
      { "$ ? (@.a < 10.1e-1)", "$?(@.\"a\" < 1.01)" },
      { "$ ? (@.a < -10.1e-1)", "$?(@.\"a\" < -1.01)" },
      { "$ ? (@.a < +10.1e-1)", "$?(@.\"a\" < 1.01)" },
      { "$ ? (@.a < 1e+1)", "$?(@.\"a\" < 10)" },
      { "$ ? (@.a < -1e+1)", "$?(@.\"a\" < -10)" },
      { "$ ? (@.a < +1e+1)", "$?(@.\"a\" < 10)" },
      { "$ ? (@.a < .1e+1)", "$?(@.\"a\" < 1)" },
      { "$ ? (@.a < -.1e+1)", "$?(@.\"a\" < -1)" },
      { "$ ? (@.a < +.1e+1)", "$?(@.\"a\" < 1)" },
      { "$ ? (@.a < 0.1e+1)", "$?(@.\"a\" < 1)" },
      { "$ ? (@.a < -0.1e+1)", "$?(@.\"a\" < -1)" },
      { "$ ? (@.a < +0.1e+1)", "$?(@.\"a\" < 1)" },
      { "$ ? (@.a < 10.1e+1)", "$?(@.\"a\" < 101)" },
      { "$ ? (@.a < -10.1e+1)", "$?(@.\"a\" < -101)" },
      { "$ ? (@.a < +10.1e+1)", "$?(@.\"a\" < 101)" },
      { "0", "0" },
      { "0.0", "0.0" },
      { "0.000", "0.000" },
      { "0.000e1", "0.00" },
      { "0.000e2", "0.0" },
      { "0.000e3", "0" },
      { "0.0010", "0.0010" },
      { "0.0010e-1", "0.00010" },
      { "0.0010e+1", "0.010" },
      { "0.0010e+2", "0.10" },
      { ".001", "0.001" },
      { ".001e1", "0.01" },
      { "1.", "1" },
      { "1.e1", "10" },
      { "1.2.e", "(1.2).\"e\"" },
      { "(1.2).e", "(1.2).\"e\"" },
      { "1e3", "1000" },
      { "1.e3", "1000" },
      { "1.e3.e", "(1000).\"e\"" },
      { "1.e3.e4", "(1000).\"e4\"" },
      { "1.2e3", "1200" },
      { "1.2.e3", "(1.2).\"e3\"" },
      { "(1.2).e3", "(1.2).\"e3\"" },
      { "1..e", "(1).\"e\"" },
      { "1..e3", "(1).\"e3\"" },
      { "(1.).e", "(1).\"e\"" },
      { "(1.).e3", "(1).\"e3\"" },
      { "1?(2>3)", "(1)?(2 > 3)" },
      { "0b100101", "37" },
      { "0o273", "187" },
      { "0x42F", "1071" },
      { "1_000_000", "1000000" },
      { "1_2_3", "123" },
      { "0x1EEE_FFFF", "518979583" },
      { "0o2_73", "187" },
      { "0b10_0101", "37" },
      { "1_000.000_005", "1000.000005" },
      { "1_000.", "1000" },
      { ".000_005", "0.000005" },
      { "1_000.5e0_1", "10005" },
      { "\"\\uaBcD\"", "\"ꯍ\"" },
      { "\"\\ud83d\\ude04\\ud83d\\udc36\"", "\"😄🐶\"" },
      { "\"the Copyright \\u00a9 sign\"", "\"the Copyright © sign\"" },
      { "\"dollar \\u0024 character\"", "\"dollar $ character\"" },
      { "\"dollar \\\\u0024 character\"", "\"dollar \\\\u0024 character\"" },
      { "\"null \\\\u0000 escape\"", "\"null \\\\u0000 escape\"" },
      { "$.\"\\uaBcD\"", "$.\"ꯍ\"" },
      { "$.\"\\ud83d\\ude04\\ud83d\\udc36\"", "$.\"😄🐶\"" },
      { "$.\"the Copyright \\u00a9 sign\"", "$.\"the Copyright © sign\"" },
      { "$.\"dollar \\u0024 character\"", "$.\"dollar $ character\"" },
      { "$.\"dollar \\\\u0024 character\"", "$.\"dollar \\\\u0024 character\"" },
      { "$.\"null \\\\u0000 escape\"", "$.\"null \\\\u0000 escape\"" }
  };

  @Test
  void printsTheTextOfPostgreSQL() {
    int accepted = 0;
    for (final String[] pair : PAIRS) {
      final String printed;
      try {
        printed = JsonPath.parse(pair[0]).canonical();
      } catch (final PostgreSQLEvaluationException refused) {
        continue;
      }
      accepted++;
      assertThat(printed).as(pair[0]).isEqualTo(pair[1]);
    }
    assertThat(accepted).isEqualTo(103);
  }

  @Test
  void theCastReturnsTheCanonicalText() {
    try (final ResultSet rows = database.query("postgresql", "select '$ ? (@.a < -1)'::jsonpath as p")) {
      assertThat((String) rows.next().getProperty("p")).isEqualTo("$?(@.\"a\" < -1)");
    }
  }

  @Test
  void theCanonicalTextReadsBackAsItself() {
    for (final String[] pair : PAIRS) {
      final String printed;
      try {
        printed = JsonPath.parse(pair[0]).canonical();
      } catch (final PostgreSQLEvaluationException refused) {
        continue;
      }
      assertThat(JsonPath.parse(printed).canonical()).as(pair[0]).isEqualTo(printed);
    }
  }
}

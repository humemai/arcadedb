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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The SQL/JSON path functions, the operators {@code @?} and {@code @@} of {@code jsonb}, and {@code jsonb_pretty} (fork issue
 * #390). Every expected value, SQLSTATE, and message is the answer of PostgreSQL 18.7 on the same rows, except the parts of the
 * path language that the language refuses ({@code 0A000}).
 */
class JsonPathTest extends TestHelper {
  @BeforeEach
  void rows() {
    database.command("postgresql", "CREATE TABLE memories (id int PRIMARY KEY, metadata jsonb)").close();
    database.command("postgresql", "INSERT INTO memories VALUES"
        + " (1, '{\"score\": 0.3, \"topics\": [\"work\"], \"page\": 1, \"source\": \"a.txt\"}'),"
        + " (2, '{\"score\": 0.9, \"topics\": [\"food\", \"travel\"], \"page\": 5, \"source\": \"b.txt\", \"nested\": {\"k\": \"v\", \"n\": [1, 2]}}'),"
        + " (3, '{\"score\": 0.6, \"topics\": [], \"page\": 10, \"flag\": true}'), (4, '{}')").close();
  }

  /** Every row, its values as text joined by a space. */
  private List<String> rows(final String statement) {
    final List<String> out = new ArrayList<>();
    try (final ResultSet rows = Answers.typed(database.query("postgresql", statement))) {
      while (rows.hasNext()) {
        final Result row = rows.next();
        final List<String> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(String.valueOf((Object) row.getProperty(name)));
        out.add(String.join(" ", values));
      }
    }
    return out;
  }

  private List<String> ids(final String condition) {
    return rows("SELECT id FROM memories WHERE " + condition + " ORDER BY id");
  }

  private String refusal(final String statement) {
    try {
      rows(statement);
      return "no error";
    } catch (final RuntimeException e) {
      for (Throwable cause = e; cause != null; cause = cause.getCause()) {
        if (cause instanceof PostgreSQLEvaluationException error)
          return error.getSqlState() + " " + error.getMessage();
        if (cause instanceof PostgreSQLFeatureNotSupportedException)
          return "0A000 " + cause.getMessage();
      }
      throw e;
    }
  }

  /** Fork issue #565: an operator column is named {@code ?column?}, as PostgreSQL names it, not after the function behind it. */
  @Test
  void pathOperatorColumnIsUnnamed() {
    try (final ResultSet rows = database.query("postgresql", "select jsonb '{\"a\": 12}' @? '$'")) {
      assertThat(rows.next().getPropertyNames()).containsExactly("?column?");
    }
    try (final ResultSet rows = database.query("postgresql", "select jsonb '{\"a\": 12}' @@ '$.a == 12'")) {
      assertThat(rows.next().getPropertyNames()).containsExactly("?column?");
    }
    try (final ResultSet rows = database.query("postgresql", "select jsonb '{\"a\": 12}' @? '$' AS found")) {
      assertThat(rows.next().getPropertyNames()).containsExactly("found");
    }
  }

  @Test
  void theStatementsOfTheIssue() {
    assertThat(rows("SELECT jsonb_path_query(metadata, '$.topics[*]') AS topic FROM memories WHERE id = 2"))
        .containsExactly("\"food\"", "\"travel\"");
    assertThat(ids("metadata @? '$.score ? (@ > 0.5)'")).containsExactly("2", "3");
    assertThat(ids("jsonb_path_exists(metadata, '$.topics[*] ? (@ == \"food\")')")).containsExactly("2");
    assertThat(rows("SELECT jsonb_pretty(metadata) AS text FROM memories WHERE id = 2")).containsExactly("""
        {
            "page": 5,
            "score": 0.9,
            "nested": {
                "k": "v",
                "n": [
                    1,
                    2
                ]
            },
            "source": "b.txt",
            "topics": [
                "food",
                "travel"
            ]
        }""");
    assertThat(rows("SELECT jsonb_pretty(CAST('[]' AS jsonb)) AS a, jsonb_pretty(CAST('{}' AS jsonb)) AS b,"
        + " jsonb_pretty(CAST('1' AS jsonb)) AS c, jsonb_pretty(CAST('[1,{\"a\":[]}]' AS jsonb)) AS d"))
        .containsExactly("[\n] {\n} 1 [\n    1,\n    {\n        \"a\": [\n        ]\n    }\n]");
  }

  @Test
  void matchAndTheOperators() {
    assertThat(ids("metadata @@ '$.score > 0.5'")).containsExactly("2", "3");
    // the filters of LangChain's PGVector
    assertThat(ids("jsonb_path_match(metadata, CAST('$.page == $value' AS JSONPATH), CAST('{\"value\": 5}' AS JSONB))"))
        .containsExactly("2");
    assertThat(ids("jsonb_path_match(metadata, '$.source == $value', '{\"value\": \"b.txt\"}')")).containsExactly("2");
    assertThat(ids("jsonb_path_match(metadata, '$.page != $value', '{\"value\": 5}')")).containsExactly("1", "3");
    assertThat(ids("jsonb_path_match(metadata, '$.flag == $value', '{\"value\": true}')")).containsExactly("3");
    assertThat(ids("metadata @@ '$.topics == \"food\"'")).containsExactly("2");
    assertThat(ids("metadata @? '$.topics[*] ? (@ starts with \"tr\")'")).containsExactly("2");
    assertThat(ids("metadata @? '$ ? (exists(@.nested))'")).containsExactly("2");
    assertThat(ids("metadata @? '$ ? (@.score > 0.5 && @.page < 8 || !(@.page >= 0))'")).containsExactly("2", "4");
    assertThat(ids("metadata @@ '$.page == \"5\"'")).isEmpty();
    assertThat(rows("SELECT id, metadata @@ '$.page == 5' AS m, metadata @? '$.page' AS e, jsonb_path_match(metadata, '$.page < 6')"
        + " AS lt FROM memories ORDER BY id")).containsExactly("1 false true true", "2 true true true", "3 false true false",
        "4 false false false");
  }

  @Test
  void queries() {
    assertThat(rows("SELECT id, CAST(jsonb_path_query_array(metadata, '$.topics[*]') AS text) AS a,"
        + " CAST(jsonb_path_query_first(metadata, '$.topics[0]') AS text) AS f,"
        + " CAST(jsonb_path_query_first(metadata, '$.topics[last]') AS text) AS l FROM memories ORDER BY id"))
        .containsExactly("1 [\"work\"] \"work\" \"work\"", "2 [\"food\", \"travel\"] \"food\" \"travel\"", "3 [] null null",
            "4 [] null null");
    assertThat(rows("SELECT jsonb_path_query(metadata, '$.nested.*') AS v FROM memories WHERE id = 2")).containsExactly("\"v\"",
        "[1, 2]");
    assertThat(rows("SELECT jsonb_path_query(metadata, '$.nested.n[*] ? (@ >= $min)', '{\"min\": 2}') AS v FROM memories WHERE id = 2"))
        .containsExactly("2");
    assertThat(rows("SELECT jsonb_path_query(metadata, '$.\"source\"') AS v FROM memories WHERE id = 2")).containsExactly("\"b.txt\"");
    assertThat(rows("SELECT m.id, t FROM memories AS m, jsonb_path_query(m.metadata, '$.topics[*]') AS t"))
        .containsExactlyInAnyOrder("1 \"work\"", "2 \"food\"", "2 \"travel\"");
    assertThat(rows("SELECT CAST(jsonb_path_query_array('[1,2]', '$[*] ? (@ > 1)') AS text) AS a,"
        + " CAST(jsonb_path_query_array('{\"a\":[[1],[2]]}', '$.a[*][*]') AS text) AS b,"
        + " CAST(jsonb_path_query_array('[{\"a\":1},{\"a\":2}]', '$.a') AS text) AS c,"
        + " CAST(jsonb_path_query_array('{\"a\":1}', '$[0]') AS text) AS d,"
        + " CAST(jsonb_path_query_array('{\"a\":1}', '$.a[0]') AS text) AS e"))
        .containsExactly("[2] [1, 2] [1, 2] [{\"a\": 1}] [1]");
    assertThat(rows("SELECT CAST(jsonb_path_query_array('[1, \"1\", null, true, 1.0]', '$[*] ? (@ == 1)') AS text) AS a,"
        + " CAST(jsonb_path_query_array('[null, 1]', '$[*] ? (@ == null)') AS text) AS b,"
        + " CAST(jsonb_path_query_array('[\"b\",\"a\",\"B\"]', '$[*] ? (@ < \"b\")') AS text) AS c,"
        + " CAST(jsonb_path_query_array('{\"a\":{\"b\":1}}', '$.a ? (@.b == 1).b') AS text) AS d,"
        + " CAST(jsonb_path_query_array('[1,2,3]', '$[*] ? (@ != 2)') AS text) AS e,"
        + " CAST(jsonb_path_query_array('[1,2,3]', '$[*] ? (@ <> 2)') AS text) AS f"))
        .containsExactly("[1, 1.0] [null] [\"a\", \"B\"] [1] [1, 3] [1, 3]");
  }

  @Test
  void errorsAndSilence() {
    final String id2 = " FROM memories WHERE id = 2";
    assertThat(refusal("SELECT jsonb_path_exists(metadata, 'strict $.missing') AS v" + id2))
        .isEqualTo("2203A JSON object does not contain key \"missing\"");
    assertThat(rows("SELECT jsonb_path_exists(metadata, 'strict $.topics[*]') AS v" + id2)).containsExactly("true");
    assertThat(rows("SELECT metadata @? 'strict $.missing' AS v" + id2)).containsExactly("null");
    assertThat(refusal("SELECT jsonb_path_match(metadata, '$.page') AS v" + id2)).isEqualTo("22038 single boolean result is expected");
    assertThat(rows("SELECT metadata @@ '$.page' AS v" + id2)).containsExactly("null");
    assertThat(refusal("SELECT jsonb_path_exists(metadata, '$.[') AS v" + id2))
        .isEqualTo("42601 syntax error at or near \"[\" of jsonpath input");
    assertThat(refusal("SELECT jsonb_path_exists(metadata, '$.page == $nope') AS v" + id2))
        .isEqualTo("42704 could not find jsonpath variable \"nope\"");
    // PostgreSQL runs these; the language refuses them and says what to write
    for (final String path : List.of("lax $.topics.size()", "$.score.type()", "$.topics[0 to 1]", "$.page + 1"))
      assertThat(refusal("SELECT jsonb_path_query_first(metadata, '" + path + "') AS v" + id2)).as(path).startsWith("0A000 ");
  }

  /** Fork issue #563: a bad escape in a quoted jsonpath string crashed with NumberFormatException; answers are PostgreSQL 18.7's. */
  @Test
  void escapesInQuotedStrings() {
    // the 7 statements of regression files jsonpath and jsonpath_encoding
    assertThat(rows("select jsonb_path_query('null', '\"\\x50\\u0067\\u{53}\\u{051}\\u{00004C}\"') AS v")).containsExactly("\"PgSQL\"");
    assertThat(rows("select jsonb_path_query('null', '\"\\u0041\\x42\\u{43}\\ud83d\\ude00\\u{1F600}\"') AS v")).containsExactly("\"ABC\uD83D\uDE00\uD83D\uDE00\"");
    assertThat(refusal("SELECT '\"\\u000g\"'::jsonpath")).isEqualTo("42601 invalid Unicode escape sequence at or near \"\\u000\" of jsonpath input");
    assertThat(refusal("SELECT '$.\"\\u000g\"'::jsonpath")).isEqualTo("42601 invalid Unicode escape sequence at or near \"\\u000\" of jsonpath input");
    assertThat(refusal("SELECT '\"\\u00\"'::jsonpath")).startsWith("42601 invalid Unicode escape sequence at or near \"\\u00\" ");
    assertThat(refusal("SELECT '\"\\u{}\"'::jsonpath")).startsWith("42601 invalid Unicode escape sequence at or near \"\\u{\" ");
    assertThat(refusal("SELECT '\"\\u{1F600\"'::jsonpath")).startsWith("42601 invalid Unicode escape sequence at or near \"\\u{1F600\" ");
    assertThat(refusal("SELECT '\"\\u{0000000000}\"'::jsonpath")).startsWith("42601 invalid Unicode escape sequence at or near \"\\u{000000\" ");
    assertThat(refusal("SELECT '\"\\u+123\"'::jsonpath")).startsWith("42601 invalid Unicode escape sequence at or near \"\\u\" ");
    assertThat(refusal("SELECT '\"\\x5\"'::jsonpath")).startsWith("42601 invalid hexadecimal character sequence at or near \"\\x5\" ");
    assertThat(refusal("SELECT '\"\\x\"'::jsonpath")).startsWith("42601 invalid hexadecimal character sequence at or near \"\\x\" ");
    assertThat(refusal("SELECT '\"\\u{110000}\"'::jsonpath")).isEqualTo("42601 invalid Unicode code point");
    assertThat(refusal("SELECT '\"\\ud83d\"'::jsonpath")).startsWith("22P02 ");
    assertThat(refusal("SELECT '\"\\ude00\"'::jsonpath")).startsWith("22P02 ");
    assertThat(refusal("SELECT '\"\\ud83d\\u0041\"'::jsonpath")).startsWith("22P02 ");
    assertThat(refusal("SELECT '\"\\u0000\"'::jsonpath")).startsWith("22P05 ");
    assertThat(refusal("SELECT '\"\\x00\"'::jsonpath")).startsWith("22P05 ");
  }

  /** The subscripts that PostgreSQL 18.7 refuses when the path runs, and the parts of its expressions that stay refused (fork issue #566). */
  @Test
  void aSubscriptThatIsNoIntegerFailsWhenThePathRuns() {
    assertThat(refusal("SELECT jsonb_path_query('[1]', 'lax $[10000000000000000]')"))
        .isEqualTo("22033 jsonpath array subscript is out of integer range");
    assertThat(refusal("SELECT jsonb_path_query('[1]', 'lax $[99999999999999999999999]')"))
        .isEqualTo("22033 jsonpath array subscript is out of integer range");
    assertThat(rows("SELECT jsonb '[1]' @? 'lax $[10000000000000000]'")).containsExactly("null");
    assertThat(refusal("SELECT jsonb_path_query('[]', 'strict $[\"a\"]')"))
        .isEqualTo("22033 jsonpath array subscript is not a single numeric value");
    assertThat(rows("SELECT jsonb_path_query('[5,6]', 'lax $[1]')")).containsExactly("6");
  }

  @Test
  void arithmeticAndExpressionSubscriptsAreRefusedWithAHint() {
    for (final String path : new String[] { "1 - $", "-(3 + 1 % $)", "$.a + 1", "-$.a * 2", "$[0 + 1]", "$[last - $]", "$[last - 1 - 1]",
        "$[last ? (@.type() == \"string\")]" }) {
      final String answer = refusal("SELECT jsonb_path_query('[1,2,3]', '" + path + "')");
      assertThat(answer).as(path).startsWith("0A000 ").contains("is not supported by the postgresql language").contains("Hint: ");
    }
  }

  /** The texts that PostgreSQL 18.7 refuses at input and that the language read before (fork issue #564). */
  @Test
  void anEmptyPathAndANumberWithALeadingZeroAreRefusedAtInput() {
    assertThat(refusal("SELECT ''::jsonpath")).isEqualTo("22P02 invalid input syntax for type jsonpath: \"\"");
    assertThat(refusal("SELECT '00'::jsonpath")).startsWith("42601 trailing junk after numeric literal at or near ");
    assertThat(refusal("SELECT '0755'::jsonpath")).startsWith("42601 trailing junk after numeric literal at or near ");
    assertThat(rows("SELECT jsonb_path_query('0.5', '$ ? (@ == 0.5)')")).containsExactly("0.5");
    assertThat(rows("SELECT jsonb_path_exists('[0, 10]', '$[*] ? (@ == 10)')")).containsExactly("true");
  }

  /** The forms of fork issue #823, alone and together: PostgreSQL 18.7's text and items, or its error, in lax and in strict mode. */
  @Test
  void bracketsSubscriptsAndSignsAnswerAsPostgreSQL() {
    final String object = "{\"a\": 1, \"b\": \"a\"}";
    final String array = "[1,2,3]";
    final String mixed = "[0,\"a\",{\"a\":0},[1,2]]";
    final String[][] cases = {
        { "($).a", "$.\"a\"", object, "[1]", "[1]" },
        { "($.a).b", "$.\"a\".\"b\"", object, "[]", "2203A jsonpath member accessor can only be applied to an object" },
        { "(1).a", "(1).\"a\"", object, "[]", "2203A jsonpath member accessor can only be applied to an object" },
        { "\"a\".b", "\"a\".\"b\"", object, "[]", "2203A jsonpath member accessor can only be applied to an object" },
        { "\"a\"[*]", "\"a\"[*]", object, "[\"a\"]", "22039 jsonpath wildcard array accessor can only be applied to an array" },
        { "$[1.5]", "$[1.5]", array, "[2]", "[2]" },
        { "$[-1]", "$[-1]", array, "[]", "22033 jsonpath array subscript is out of bounds" },
        { "$[-0.5]", "$[-0.5]", array, "[1]", "[1]" },
        { "$[+1]", "$[1]", array, "[2]", "[2]" },
        { "$[last - 1.5]", "$[last - 1.5]", array, "[1]", "[1]" },
        { "$[last - -1]", "$[last - -1]", array, "[]", "22033 jsonpath array subscript is out of bounds" },
        { "$[-last]", "$[-last]", array, "[]", "22033 jsonpath array subscript is out of bounds" },
        { "$[-2147483649]", "$[-2147483649]", array, "22033 jsonpath array subscript is out of integer range",
            "22033 jsonpath array subscript is out of integer range" },
        { "$[$[0]]", "$[$[0]]", array, "[2]", "[2]" },
        { "$[$[*]]", "$[$[*]]", array, "22033 jsonpath array subscript is not a single numeric value",
            "22033 jsonpath array subscript is not a single numeric value" },
        { "$[$[$[0]]]", "$[$[$[0]]]", array, "[3]", "[3]" },
        { "$[\"a\".b]", "$[\"a\".\"b\"]", array, "22033 jsonpath array subscript is not a single numeric value",
            "2203A jsonpath member accessor can only be applied to an object" },
        { "$[last ? (last > 0)]", "$[last?(last > 0)]", array, "[3]", "[3]" },
        { "$[*] ? ($[@] == 1)", "$[*]?($[@] == 1)", array, "[]", "[]" },
        { "$[*] ? (@[last] == 1)", "$[*]?(@[last] == 1)", mixed, "[1]", "[]" },
        { "+1", "1", object, "[1]", "[1]" },
        { "- 1", "-1", object, "[-1]", "[-1]" },
        { "-(-1)", "1", object, "[1]", "[1]" },
        { "(-1).a", "(-1).\"a\"", object, "[]", "2203A jsonpath member accessor can only be applied to an object" },
        { "-$.a", "(-$.\"a\")", object, "[-1]", "[-1]" },
        { "-+$.a", "(-(+$.\"a\"))", object, "[-1]", "[-1]" },
        { "(-$.a).b", "(-$.\"a\").\"b\"", object, "[]", "2203A jsonpath member accessor can only be applied to an object" },
        { "-$.b", "(-$.\"b\")", object, "2203B operand of unary jsonpath operator - is not a numeric value",
            "2203B operand of unary jsonpath operator - is not a numeric value" },
        { "-$", "(-$)", array, "[-1, -2, -3]", "2203B operand of unary jsonpath operator - is not a numeric value" },
        { "-$", "(-$)", mixed, "2203B operand of unary jsonpath operator - is not a numeric value",
            "2203B operand of unary jsonpath operator - is not a numeric value" },
        { "+$[*]", "(+$[*])", mixed, "2203B operand of unary jsonpath operator + is not a numeric value",
            "2203B operand of unary jsonpath operator + is not a numeric value" },
        { "(-$[*]) ? (@ < 0)", "(-$[*])?(@ < 0)", array, "[-1, -2, -3]", "[-1, -2, -3]" },
        { "$[-$[0]]", "$[-$[0]]", mixed, "[0]", "[0]" },
        { "$[*] ? (-@ == -1)", "$[*]?(-@ == -1)", array, "[1]", "[1]" },
        { "$ ? (-@.a == -1 || @.b == 2)", "$?(-@.\"a\" == -1 || @.\"b\" == 2)", object, "[{\"a\": 1, \"b\": \"a\"}]",
            "[{\"a\": 1, \"b\": \"a\"}]" },
        { "-$.a.b[0,1] ? (@ > -1).c", "(-$.\"a\".\"b\"[0,1]?(@ > -1).\"c\")", object, "[]",
            "2203A jsonpath member accessor can only be applied to an object" },
        { "($.a > 0) ? (@ == true)", "($.\"a\" > 0)?(@ == true)", object, "[true]", "[true]" },
        { "(-$.a == -1).b", "(-$.\"a\" == -1).\"b\"", object, "[]", "2203A jsonpath member accessor can only be applied to an object" },
        { "($) ? (@.a == 1)", "$?(@.\"a\" == 1)", object, "[{\"a\": 1, \"b\": \"a\"}]", "[{\"a\": 1, \"b\": \"a\"}]" },
    };
    for (final String[] c : cases) {
      assertThat(rows("SELECT '" + c[0] + "'::jsonpath::text")).as(c[0]).containsExactly(c[1]);
      for (int strict = 0; strict < 2; strict++)
        // the text of a value reads back as the same path
        for (final String path : new String[] { c[0], c[1] }) {
          final String text = (strict == 1 ? "strict " : "") + path;
          final String call = "SELECT jsonb_path_query_array('" + c[2] + "', '" + text + "')::text AS v";
          if (c[3 + strict].startsWith("2"))
            assertThat(refusal(call)).as(text).isEqualTo(c[3 + strict]);
          else
            assertThat(rows(call)).as(text).containsExactly(c[3 + strict]);
        }
    }
  }

  /** PostgreSQL's text of these is another path or none ({@code $?(-@."a" < 1)}), so the brackets stay. */
  @Test
  void anOperatorBeforeAnAccessorKeepsItsBrackets() {
    for (final String[] c : new String[][] { { "$ ? ((-@).a < 1)", "$?((-@).\"a\" < 1)" }, { "$[(-$).a]", "$[(-$).\"a\"]" },
        { "(!($ == 1)).a", "(!($ == 1)).\"a\"" }, { "(exists($)).a", "(exists ($)).\"a\"" } }) {
      assertThat(rows("SELECT '" + c[0] + "'::jsonpath::text")).containsExactly(c[1]);
      assertThat(rows("SELECT '" + c[1] + "'::jsonpath::text")).containsExactly(c[1]);
    }
    assertThat(rows("SELECT jsonb_path_query_array('{\"a\": 1}', '$ ? ((-@).a < 1)'::jsonpath)::text")).containsExactly("[]");
  }

  /** What was found before an error counts: a silent call gives it, and {@code exists} in lax mode has its answer. */
  @Test
  void theItemsBeforeAnError() {
    assertThat(rows("SELECT jsonb_path_query_array('[1]', 'strict $[0, -1]', '{}', true)::text")).containsExactly("[1]");
    assertThat(rows("SELECT jsonb_path_query_array('[1]', '$[0, 1e100]', '{}', true)::text")).containsExactly("[1]");
    assertThat(rows("SELECT jsonb_path_query_array('[1,\"a\"]', '(-$[*]) ? (@ < 0)', '{}', true)::text")).containsExactly("[-1]");
    assertThat(rows("SELECT jsonb_path_exists('[1]', '$[0, 1e100]')")).containsExactly("true");
    assertThat(refusal("SELECT jsonb_path_exists('[1]', 'strict $[0, 1e100]')"))
        .isEqualTo("22033 jsonpath array subscript is out of integer range");
    assertThat(rows("SELECT jsonb_path_exists('[\"a\"]', '-$[*]')")).containsExactly("false");
    assertThat(rows("SELECT jsonb_path_exists('[\"a\",1]', '-$[*]')")).containsExactly("true");
  }

  @Test
  void whatPostgreSQLRefusesInTheseFormsIsASyntaxError() {
    for (final String path : new String[] { "1.a", "1a", "1e1a", "($)a", "()", "+", "-", "$[]", "$[-]", "$[1,]", "last", "$ ? (last > 0)",
        "$ ? (@ starts with \"a\".b)", "$ ? (@ starts with -1)", "$ ? (@ starts with 1)",
        "$ ? (@ starts with (\"a\"))", "$ ? (@ starts with (\"a\").b)", "$ ? (@ starts with $x.a)", "!$", "!!($ == 1)", "!-exists($)", "($ == 1) == true", "-($ == 1)", "-exists($)", "$[@]" })
      assertThat(refusal("SELECT '" + path + "'::jsonpath")).as(path).startsWith("42601 ");
  }

  /** Reading and running a path take some of the stack for each level, so too many are refused; the length of a chain is no level. */
  @Test
  void aDeepPathIsRefusedAndALongOneRuns() {
    for (final String[] nested : new String[][] { { "-", "$", "" }, { "- ", "$", "" }, { "-(", "$", ")" },
        { "$[", "0", "]" }, { "$[(0)[", "0", "]]" }, { "(0)[", "0", "]" }, { "$ ? ((0)[", "0", "] == 0)" },
        { "$ ? (@ == ", "1", ")" }, { "!(", "1 == 1", ")" }, { "$ ? (exists(", "@", "))" } }) {
      assertThat(refusal("SELECT '" + nested[0].repeat(100_000) + nested[1] + nested[2].repeat(100_000) + "'::jsonpath")).as(nested[0])
          .startsWith("54001 stack depth limit exceeded: the jsonpath is nested too deeply");
      final String fine = nested[0].repeat(80) + nested[1] + nested[2].repeat(80);
      assertThat(rows("SELECT jsonb_path_query_array('0', '" + fine + "') IS NULL")).as(nested[0]).containsExactly("false");
    }
    for (final String operator : new String[] { " && ", " || " })
      assertThat(rows("SELECT jsonb_path_match('1', '1 == 1" + (operator + "1 == 1").repeat(50_000) + "')")).containsExactly("true");
    assertThat(rows("SELECT '" + "(".repeat(100_000) + "$" + ")".repeat(100_000) + "'::jsonpath::text")).containsExactly("$");
    // signs, brackets, and accessors of different levels add up
    final StringBuilder signs = new StringBuilder();
    for (int level = 1; level < 250; level++)
      signs.append("-".repeat(250 - level)).append('(');
    assertThat(refusal("SELECT jsonb_path_query('1', '" + signs + "$" + ")".repeat(249) + "')")).startsWith("54001 ");
    assertThat(refusal("SELECT jsonb_path_query('1', '" + "(".repeat(5_000) + "-$ == 1" + ").a == 1".repeat(5_000) + "')"))
        .startsWith("54001 ");
    assertThat(rows("SELECT jsonb_path_query_array('1', '" + "-".repeat(100_001) + "1')::text")).containsExactly("[-1]");
  }

  /** The text of a value has a bracket for each condition of a chain and for each sign, and is read again whatever its length. */
  @Test
  void theTextOfALongPathIsReadAgain() {
    database.command("postgresql", "CREATE TABLE paths (id int, path jsonpath)").close();
    int id = 0;
    for (final String path : new String[] { "1 == 1" + " && 1 == 1".repeat(3_000), "1 == 2" + " || 1 == 2".repeat(3_000) + " || 1 == 1",
        "$ ? (@ == 1" + " && @ == 1".repeat(3_000) + ") == 1", "-".repeat(240) + "$ == 1", "$[" + "-".repeat(240) + "0] == 1" }) {
      final String label = path.substring(0, 12);
      final int row = id++;
      assertThat(rows("SELECT jsonb_path_match('1', '" + path + "'::jsonpath)")).as(label).containsExactly("true");
      database.transaction(() -> database.command("postgresql", "INSERT INTO paths VALUES (" + row + ", '" + path + "')").close());
      assertThat(rows("SELECT jsonb_path_match('1', path) FROM paths WHERE id = " + row)).as(label).containsExactly("true");
      final String text = rows("SELECT path FROM paths WHERE id = " + row).get(0);
      assertThat(rows("SELECT '" + text + "'::jsonpath::text")).as(label).containsExactly(text);
    }
  }

  /** An error in an inner subscript that a condition catches leaves {@code last} of the outer one as it was. */
  @Test
  void lastIsThatOfItsOwnArrayAfterAnError() {
    assertThat(rows("SELECT jsonb_path_query('{\"a\": [10,20,30], \"b\": [1]}',"
        + " 'strict $.a[last ? ($.b[$.x] == 0 || last == 2)]')")).containsExactly("30");
  }

  @Test
  void notTakesExistsWithoutBrackets() {
    assertThat(rows("SELECT '$[*] ? (!exists(@.a) && ! exists (@.b))'::jsonpath::text"))
        .containsExactly("$[*]?(!(exists (@.\"a\")) && !(exists (@.\"b\")))");
    assertThat(rows("SELECT jsonb_path_query('[{\"a\": 1}, {}]', '$[*] ? (!exists(@.a))')")).containsExactly("{}");
  }

  /** Fork issue #861: in lax mode an existence test stops at the first item, before a variable that only a later one is compared with. */
  @Test
  void existsStopsAtTheFirstItem() {
    final String filter = " ? (@ == 1 || @ == $x)";
    for (final String path : new String[] { "$[*]" + filter, "$" + filter })
      assertThat(rows("SELECT jsonb_path_exists('[1,2]', '" + path + "')")).as(path).containsExactly("true");
    assertThat(rows("SELECT jsonb_path_exists('{\"a\": [1,2]}', '$.a" + filter + "')")).containsExactly("true");
    assertThat(rows("SELECT '[1,2]'::jsonb @? '$[*]" + filter + "'")).containsExactly("true");
    // also with steps behind the one that unwraps an array, and between subscripts
    assertThat(rows("SELECT jsonb_path_exists('[{\"a\":1},{\"a\":2}]', '$ ? (@.a == 1 || @.a == $x).a')"))
        .containsExactly("true");
    assertThat(rows("SELECT jsonb_path_exists('[1,2]', '$[0, $x]')")).containsExactly("true");
    assertThat(rows("SELECT jsonb_path_query_array('[{\"a\":[1,2]},{\"a\":3}]', '$.a ? (@ > 1)')::text")).containsExactly("[2, 3]");
    // the steps behind a subscript run before the next subscript is read (fork issue #905)
    assertThat(rows("SELECT jsonb_path_exists('[[1],2]', '$[0, $x][*]')")).containsExactly("true");
    assertThat(rows("SELECT jsonb_path_exists('[{\"a\":1}]', 'lax $[0, $x].a')")).containsExactly("true");
    assertThat(refusal("SELECT jsonb_path_exists('[[],2]', '$[0, $x][*]')")).startsWith("42704 ");
    assertThat(refusal("SELECT jsonb_path_query_array('[[1],2]', '$[0, $x][*]')")).startsWith("42704 ");
    assertThat(refusal("SELECT jsonb_path_exists('[[1],2]', 'strict $[0, $x][*]')")).startsWith("42704 ");
    // the first item needs the variable, strict mode looks at every item, and a query gives every item
    assertThat(refusal("SELECT jsonb_path_exists('[2,1]', '$[*]" + filter + "')")).startsWith("42704 ");
    assertThat(refusal("SELECT jsonb_path_exists('[2,1]', '$" + filter + "')")).startsWith("42704 ");
    assertThat(refusal("SELECT jsonb_path_exists('[1,2]', 'strict $[*]" + filter + "')")).startsWith("42704 ");
    assertThat(refusal("SELECT jsonb_path_query_first('[1,2]', '$[*]" + filter + "')")).startsWith("42704 ");
  }

  /** Fork issue #861: the integers of other bases and the underscores between digits, as PostgreSQL 18 reads them. */
  @Test
  void numbersOfOtherBasesAndWithUnderscores() {
    final String[][] read = { { "0x10", "16" }, { "0X1F", "31" }, { "0x1_F", "31" }, { "0o17", "15" }, { "0b1", "1" }, { "-0x10", "-16" },
        { "1_000", "1000" }, { "1_000.5", "1000.5" }, { "1.0_1", "1.01" }, { ".1_0", "0.10" }, { "1e1_0", "10000000000" },
        { "$[0x1]", "$[1]" }, { "$ ? (@ > 0x1A)", "$?(@ > 26)" } };
    for (final String[] number : read)
      assertThat(rows("SELECT '" + number[0] + "'::jsonpath::text")).as(number[0]).containsExactly(number[1]);
    for (final String junk : new String[] { "1__000", "_1", "1_", "0_1", "0x_1", "01", "00", "0x", "0b2", "0x1g", "0x1.8", "1a",
        "1._0", "1_.0" })
      assertThat(refusal("SELECT '" + junk + "'::jsonpath")).as(junk).startsWith("42601 ");
    // a long number is read without a stack as deep as it is long
    assertThat(rows("SELECT length('1" + "_1".repeat(100_000) + "'::jsonpath::text)")).containsExactly("100001");
    for (final String tooLong : new String[] { "0x" + "F".repeat(600_000), "0x" + "F".repeat(120_000), "0b" + "1".repeat(500_000) })
      assertThat(refusal("SELECT '" + tooLong + "'::jsonpath")).startsWith("22003 ");
  }
}

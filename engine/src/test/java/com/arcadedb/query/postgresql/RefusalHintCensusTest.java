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

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The refusals of the planner and the evaluator that name no way out (fork issue #264). Every {@code 0A000} has a hint (#241): what
 * to write instead, or that there is no way yet ({@link PostgreSQLHints#NO_WAY}). Refusals of the parser are covered by
 * {@code StatementParserTest}. Here every site of the other packages that raises a refusal with a message and no hint of its own is
 * looked at: a {@link PostgreSQLFeatureNotSupportedException} of the planner, a call of a plan's {@code unsupported(what, position)}
 * helper (the words of its first argument, then the helper's), and {@code PostgreSQLEvaluationException.unsupported} of the
 * evaluator. The hint that {@link PostgreSQLHints#of} gives its fixed words is the fallback "no way" or not. {@code
 * RefusalStatementsTest} runs a statement for the refusals whose words are only partly fixed. The list of those that fall back is {@code refusals-without-a-way.tsv}, and it can only shrink: a new refusal
 * that falls back fails the test until it gets a rule in {@link PostgreSQLHints} or a hint of its own, and so does a listed one that
 * has a way now, until it is taken off the list. The fixed words of a message are the string literals of the call, joined by a space.
 */
class RefusalHintCensusTest {
  private static final String LIST = "/postgresql/refusals-without-a-way.tsv";
  /**
   * The calls that raise a refusal with one message: the constructor of the planner's and the parser's refusal, and the factory of
   * the evaluator's ({@code PostgreSQLEvaluationException.unsupported}, SQLSTATE {@code 0A000}, which {@link PostgreSQLHints#of}
   * gives the hint of the message as it does for the constructor).
   */
  private static final String[] CALLS  = { "new PostgreSQLFeatureNotSupportedException(", "PostgreSQLEvaluationException.unsupported(" };
  /** The helper of a plan that words a refusal as {@code what + " is not supported by the postgresql language (" + position + ")"}. */
  private static final String   HELPER = "unsupported(final String what, final SourcePosition position)";

  private record Site(String file, String words, int arguments) {
    String key() {
      final String shown = words.replaceAll("\\s+", " ").strip();
      return file + "\t" + (shown.length() > 90 ? shown.substring(0, 90) : shown);
    }
  }

  @Test
  void aRefusalThatNamesNoWayOutIsOnTheListAndTheListOnlyShrinks() throws IOException {
    final TreeSet<String> fallingBack = new TreeSet<>();
    for (final Site site : sites())
      if (site.arguments() == 1 && PostgreSQLError.Text.of(site.words()).hint() == null
          && PostgreSQLHints.NO_WAY.equals(PostgreSQLHints.of(site.words())))
        fallingBack.add(site.key());

    // a line is the file, the fixed words and the reason that there is no way, separated by tabs
    final Map<String, String> reasons = listedWithReasons();
    final TreeSet<String> listed = new TreeSet<>(reasons.keySet());
    if (System.getenv("REFUSALS_WRITE") != null) {
      final List<String> lines = new ArrayList<>(List.of("# Refusals of the planner and the evaluator whose hint falls back to \"no way yet\" (fork issue #264), by file and the fixed",
          "# words of the message, and the reason that there is no way (third column, kept by a rewrite). The list can only shrink:",
          "# RefusalHintCensusTest fails on a refusal that is not here and falls back, and on one that is here and has a way now;",
          "# RefusalStatementsTest runs a statement for each line. Written with REFUSALS_WRITE=1 in the environment.", "#",
          "# Copyright © 2021-present Arcade Data Ltd (info@arcadedata.com)",
          "# SPDX-FileCopyrightText: 2021-present Arcade Data Ltd (info@arcadedata.com)", "# SPDX-License-Identifier: Apache-2.0"));
      for (final String key : fallingBack)
        lines.add(key + "\t" + reasons.getOrDefault(key, ""));
      Files.writeString(Path.of("src/test/resources" + LIST), String.join("\n", lines) + "\n");
      return;
    }
    final TreeSet<String> added = new TreeSet<>(fallingBack);
    added.removeAll(listed);
    final TreeSet<String> gone = new TreeSet<>(listed);
    gone.removeAll(fallingBack);
    assertThat(added).as("refusals that name no way out and are not on the list: give them a rule in PostgreSQLHints or a hint").isEmpty();
    assertThat(gone).as("listed refusals that have a way now (or are gone): take them off the list").isEmpty();
    assertThat(reasons.entrySet().stream().filter(entry -> entry.getValue().isBlank()).map(Map.Entry::getKey))
        .as("listed refusals with no reason in the third column: say in one line why there is no way").isEmpty();
  }

  /** The list {@code refusals-without-a-way.tsv}: the file and fixed words of each refusal, and the reason that it has no way out. */
  static Map<String, String> listedWithReasons() throws IOException {
    final Map<String, String> listed = new TreeMap<>();
    try (final var in = RefusalHintCensusTest.class.getResourceAsStream(LIST)) {
      assertThat(in).as(LIST).isNotNull();
      for (final String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n"))
        if (!line.isBlank() && !line.startsWith("#")) {
          final String[] columns = line.split("\t", 3);
          listed.put(columns[0] + "\t" + columns[1], columns.length > 2 ? columns[2] : "");
        }
    }
    return listed;
  }

  private static List<Site> sites() throws IOException {
    Path root = Path.of("src/main/java/com/arcadedb/query/postgresql");
    if (!Files.isDirectory(root))
      root = Path.of("engine").resolve(root);
    final Path base = root;
    final List<Site> result = new ArrayList<>();
    try (final Stream<Path> files = Files.walk(base)) {
      for (final Path file : files.filter(path -> path.toString().endsWith(".java")).sorted().toList()) {
        final String relative = base.relativize(file).toString();
        if (relative.startsWith("parser" + file.getFileSystem().getSeparator()))
          continue;
        final String source = Files.readString(file);
        final boolean hasHelper = source.contains(HELPER);
        for (final String call : CALLS)
          for (int at = source.indexOf(call); at >= 0; at = source.indexOf(call, at + 1)) {
            final Site site = read(relative, source, at + call.length(), false);
            // the helper words every refusal of its file; its callers are the sites, with the words they give it
            if (!(hasHelper && site.words().strip().startsWith(HELPER_TAIL)))
              result.add(site);
          }
        if (hasHelper)
          for (int at = source.indexOf("unsupported("); at >= 0; at = source.indexOf("unsupported(", at + 1)) {
            final String before = source.substring(Math.max(0, at - 6), at);
            if (before.equals("throw ") || before.endsWith("return "))
              result.add(read(relative, source, at + "unsupported(".length(), true));
          }
      }
    } catch (final UncheckedIOException e) {
      throw e.getCause();
    }
    return result;
  }

  /** What the helper of a plan says after the words of its caller. */
  private static final String HELPER_TAIL = "is not supported by the postgresql language";

  /**
   * The string literals of the call that starts at {@code from} and the number of its arguments. The call of a helper has the
   * words of its first argument, then the helper's own.
   */
  private static Site read(final String file, final String source, final int from, final boolean helperCall) {
    final StringBuilder words = new StringBuilder();
    int depth = 0;
    int arguments = 1;
    for (int i = from; i < source.length(); i++) {
      final char c = source.charAt(i);
      if (c == '"') {
        final StringBuilder literal = new StringBuilder();
        for (i++; source.charAt(i) != '"'; i++) {
          if (source.charAt(i) == '\\')
            i++;
          literal.append(source.charAt(i));
        }
        if (words.length() > 0)
          words.append(' ');
        words.append(literal);
      } else if (c == '\'') {
        i += source.charAt(i + 1) == '\\' ? 3 : 2;
      } else if (c == '/' && source.charAt(i + 1) == '/') {
        i = source.indexOf('\n', i);
      } else if (c == '(' || c == '{' || c == '[') {
        depth++;
      } else if (c == ')' || c == '}' || c == ']') {
        if (depth == 0)
          break;
        depth--;
      } else if (c == ',' && depth == 0) {
        if (helperCall)
          break;
        arguments++;
      }
    }
    if (helperCall)
      words.append(' ').append(HELPER_TAIL).append(" ( )");
    return new Site(file, words.toString(), arguments);
  }
}

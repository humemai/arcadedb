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
package com.arcadedb.e2e.pgparity;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Runs one regression file and gives each of its statements one verdict (fork issue #119). The file runs twice on PostgreSQL,
 * on two servers and on a new database each time: the first run records what PostgreSQL answers, the second is the reference
 * that the side under test is compared with, statement by statement. A statement that PostgreSQL answers differently in the two
 * runs is out of scope.
 */
final class RegressRun {
  private static final Set<String> TRANSACTION = Set.of("begin", "start", "commit", "end", "rollback", "abort", "savepoint",
      "release");

  /**
   * The verdict of one statement.
   *
   * @param serverState  the SQLSTATE of PostgreSQL, {@code 00000} when it succeeded
   * @param subjectState the SQLSTATE of the side under test, {@code -} when the statement was not run there or ended without one
   * @param entry        the entry of the out-of-scope list, else empty
   * @param onCopy       judged, and it uses a table that the harness copied
   */
  record Line(String file, int line, RegressJudge.Verdict verdict, String serverState, String subjectState, String reason,
      String entry, boolean onCopy, String statement) {
  }

  /** A relation by its schema and its name. */
  private record RelationName(String schema, String name) {
  }

  /** What a run of one file gave. */
  static final class FileResult {
    final String     file;
    final List<Line> lines = new ArrayList<>();
    /** The statements that reached the server in the judged run, counted apart from the verdicts. */
    int    statements;
    int    commands;
    int    skipped;
    long   serverErrors;
    long   expectedErrors = -1;
    /** Why the run of the file did not finish, {@code null} when it did. */
    String failure;
    /** Whether the open transaction block of the file holds a write that was not judged. */
    private boolean blockedWrite;
    /**
     * The tables that blocked writes of the open transaction block changed on PostgreSQL only, and that have a deferrable unique or
     * primary key. By schema and name, as an error of PostgreSQL gives them: the key of a table changes when a temporary table
     * hides it.
     */
    private final Set<RelationName> missingKeys = new HashSet<>();

    /** The transaction block that held blocked writes is over. */
    private void forgetBlockedWrites() {
      blockedWrite = false;
      missingKeys.clear();
    }

    /** The functions, procedures, aggregates, types and domains that a statement the side under test refused would have made (fork issue #260). */
    final Set<String> refusedDefinitions = new HashSet<>();
    /** The schemas that a {@code CREATE SCHEMA} the side under test refused made on PostgreSQL (fork issue #1055). */
    final Set<String> refusedSchemas = new HashSet<>();
    /** The settings that change answers, which the server took and the side under test refused (fork issue #261). */
    final Set<String> refusedSettings = new LinkedHashSet<>();
    /** The tables that a statement the server ran and the side under test refused with {@code 0A000} names, with that statement (fork issue #572). */
    final Map<String, String> refusedSetups = new LinkedHashMap<>();
    /**
     * The functions, procedures, aggregates, types and domains that a setup file made on PostgreSQL and that the language refused
     * (fork issue #617). Unlike {@link #refusedDefinitions}, a statement that calls one is blocked only when it would be answered
     * wrong: a call that PostgreSQL answers and the language refuses stays a refusal.
     */
    final Set<String> refusedSetupDefinitions = new HashSet<>();
    /**
     * The tables and functions that a {@code CREATE} statement makes on PostgreSQL and that the language did not carry out, with that
     * statement: PostgreSQL refuses to alter a table whose row type one of them uses (fork issue #704), and the copy of such a table
     * lacks what the statement was refused for (fork issue #559).
     */
    final Map<String, String> unmade = new LinkedHashMap<>();
    /**
     * What differs between the sides because a statement that PostgreSQL ran was not carried out by the language (blocked, out of
     * scope, or refused): the relations that are no tables and that it made, dropped or changed, by name. A later statement that
     * PostgreSQL answers otherwise than the language, because of what the earlier one left, is blocked with that statement as the
     * cause (fork issue #637).
     */
    final Map<String, String> lost = new LinkedHashMap<>();
    /** The sequences that a statement the language did not carry out advanced on PostgreSQL: an answer that differs in a value only. */
    final Map<String, String> lostValues = new LinkedHashMap<>();
    /** The cursors that PostgreSQL holds open in the block of the file. */
    int openCursors;
    /** The tables that a {@code CREATE RULE} the server ran and the side under test refused names, with that statement (fork issue #619). */
    final Map<String, String> refusedRules = new LinkedHashMap<>();

    FileResult(final String file) {
      this.file = file;
    }

    long count(final RegressJudge.Verdict verdict) {
      return lines.stream().filter(line -> line.verdict() == verdict).count();
    }

    /** @throws IllegalStateException unless the verdicts add up to the statements of the file */
    void check() {
      long sum = 0;
      for (final RegressJudge.Verdict verdict : RegressJudge.Verdict.values())
        sum += count(verdict);
      if (sum != statements || lines.size() != statements)
        throw new IllegalStateException(file + ": " + sum + " verdicts for " + statements + " statements");
    }
  }

  /** The statement of the first run of PostgreSQL, what it answered, and what its tables held afterwards where they changed. */
  private record Recorded(String sql, RegressSubject.Answer answer, Map<String, String> changed) {
  }

  /** What to do with the steps of a script. */
  private interface Handler {
    RegressDatabase.Executed statement(RegressPsql.Send send, Supplier<String> copyData);

    void connect(String user);

    void load(String sql, String data);
  }

  private final Path                    regress;
  private final RegressServer           first;
  private final RegressServer           second;
  private final Supplier<RegressSubject> subjects;
  private final RegressOutOfScope       outOfScope = RegressOutOfScope.load();
  private final Map<String, List<String>> setups   = new HashMap<>();

  /**
   * @param regress  a directory with the layout of {@code src/test/regress}: {@code sql/}, and where there are,
   *                 {@code expected/} and {@code data/}
   * @param first    the server of the first run
   * @param second   the server of the judged run
   * @param subjects makes the side under test, one for each file
   */
  RegressRun(final Path regress, final RegressServer first, final RegressServer second,
      final Supplier<RegressSubject> subjects) {
    this.regress = regress;
    this.first = first;
    this.second = second;
    this.subjects = subjects;
    for (final String line : RegressOutOfScope.resource("/pgregress/setup.tsv").split("\n")) {
      if (line.isBlank() || line.startsWith("#"))
        continue;
      final String[] cells = line.split("\t");
      setups.put(cells[0], cells[1].equals("-") ? List.of() : List.of(cells[1].split(",")));
    }
  }

  /** The files that run before a file, to give it the tables and objects it expects; they are not judged. */
  List<String> setup(final String file) {
    return setups.getOrDefault(file, setups.get("*"));
  }

  FileResult run(final String file) {
    final FileResult result = new FileResult(file);
    try {
      final Map<String, Recorded> recorded = firstRun(file);
      judge(file, recorded, result);
      result.expectedErrors = expectedErrors(file);
    } catch (final RuntimeException e) {
      e.printStackTrace();
      result.failure = e.getClass().getSimpleName() + ": " + e.getMessage();
    }
    return result;
  }

  private Map<String, Recorded> firstRun(final String file) {
    final Map<String, Recorded> recorded = new HashMap<>();
    try (final RegressDatabase database = first.freshDatabase()) {
      for (final String before : setup(file))
        drive(psql(before), database, plain(database, null));
      database.changes();
      drive(psql(file), database, new Handler() {
        @Override
        public RegressDatabase.Executed statement(final RegressPsql.Send send, final Supplier<String> copyData) {
          final RegressDatabase.Executed executed = database.execute(send.sql(), send.parameters(), copyData);
          recorded.put(send.key(),
              new Recorded(send.sql(), executed.answer(), contents(database, database.changesAfter(send.sql()))));
          return executed;
        }

        @Override
        public void connect(final String user) {
          database.connect(user);
        }

        @Override
        public void load(final String sql, final String data) {
          database.execute(sql, null, () -> data);
        }
      });
    }
    return recorded;
  }

  /** Runs a script on a database without judging it, and on the side under test too when there is one. */
  private static Handler plain(final RegressDatabase database, final RegressSubject subject) {
    return new Handler() {
      @Override
      public RegressDatabase.Executed statement(final RegressPsql.Send send, final Supplier<String> copyData) {
        final String[] data = new String[1];
        final RegressDatabase.Executed executed = database.execute(send.sql(), send.parameters(), () -> {
          data[0] = copyData.get();
          return data[0];
        });
        if (subject != null)
          subject.setup(send, () -> data[0] == null ? "" : data[0]);
        return executed;
      }

      @Override
      public void connect(final String user) {
        database.connect(user);
        if (subject != null)
          subject.connect(user);
      }

      @Override
      public void load(final String sql, final String data) {
        database.execute(sql, null, () -> data);
        if (subject != null)
          subject.load(sql, data);
      }
    };
  }

  private void judge(final String file, final Map<String, Recorded> recorded, final FileResult result) {
    final Set<String> catalogRelations = second.catalogRelations();
    final Set<String> serverFunctions = new HashSet<>();
    try (final RegressDatabase database = second.freshDatabase(); final RegressSubject subject = subjects.get()) {
      // the definitions of the setup files that the server took: the side under test is asked for them once its tables are there
      final List<RegressPsql.Send> defined = new ArrayList<>();
      for (final String before : setup(file)) {
        final Handler handler = plain(database, subject);
        drive(psql(before), database, new Handler() {
          @Override
          public RegressDatabase.Executed statement(final RegressPsql.Send send, final Supplier<String> copyData) {
            final String function = RegressOutOfScope.serverFunction(send.sql());
            if (function != null)
              serverFunctions.add(function);
            final RegressDatabase.Executed executed = handler.statement(send, copyData);
            final String normalized = RegressSql.normalized(RegressSql.tokens(send.sql()));
            if (!executed.answer().failed() && DEFINES.matcher(normalized).find())
              defined.add(send);
            // a definition that a later DROP of the setup removed is not asked of the language
            final Matcher drops = DROPS.matcher(normalized);
            if (!executed.answer().failed() && drops.find())
              defined.removeIf(each -> {
                final Matcher made = DEFINES.matcher(RegressSql.normalized(RegressSql.tokens(each.sql())));
                return made.find() && made.group(1).equals(drops.group(1));
              });
            return executed;
          }

          @Override
          public void connect(final String user) {
            handler.connect(user);
          }

          @Override
          public void load(final String sql, final String data) {
            handler.load(sql, data);
          }
        });
      }
      database.changes();
      subject.sync(database, new LinkedHashSet<>(database.tables().keySet()));
      // A function, procedure, aggregate, type or domain that a setup file makes and the language refuses is not there: a statement
      // that calls it is blocked, as for one that the file itself makes (fork issue #617). What the language takes is there, as in
      // the file. The statements run in the order of the setup, after the tables.
      if (!subject.carriesOutSetup())
        for (final RegressPsql.Send send : defined)
          if (subject.execute(send, () -> "").failed()) {
            final Matcher defines = DEFINES.matcher(RegressSql.normalized(RegressSql.tokens(send.sql())));
            if (defines.find())
              result.refusedSetupDefinitions.add(defines.group(1));
            final String multirange = RegressSql.createdMultirange(RegressSql.tokens(send.sql()));
            if (multirange != null)
              result.refusedSetupDefinitions.add(multirange);
          }

      final RegressPsql psql = psql(file);
      drive(psql, database, new Handler() {
        @Override
        public RegressDatabase.Executed statement(final RegressPsql.Send send, final Supplier<String> copyData) {
          return judgeStatement(file, send, copyData, database, subject, recorded, catalogRelations, serverFunctions, result);
        }

        @Override
        public void connect(final String user) {
          database.connect(user);
          subject.connect(user);
          result.forgetBlockedWrites();
          subject.sync(database, database.changes());
        }

        @Override
        public void load(final String sql, final String data) {
          database.execute(sql, null, () -> data);
          subject.load(sql, data);
          subject.sync(database, database.changes());
        }
      });
      result.statements = psql.sent;
      result.commands = psql.commands;
      result.skipped = psql.skipped;
    }
  }

  private RegressDatabase.Executed judgeStatement(final String file, final RegressPsql.Send send,
      final Supplier<String> copyData, final RegressDatabase database, final RegressSubject subject,
      final Map<String, Recorded> recorded, final Set<String> catalogRelations, final Set<String> serverFunctions,
      final FileResult result) {
    final String sql = send.sql();
    final List<RegressSql.Token> tokens = RegressSql.tokens(sql);
    // a successful DROP takes the table off refusedSetups below, before the judgement: the judgement looks at what was there
    final Map<String, String> setupsBefore = new LinkedHashMap<>(result.refusedSetups);
    final Map<String, RegressDatabase.Table> before = database.tables();
    final Map<String, RegressDatabase.OtherRelation> others = database.others();
    final Map<String, RegressDatabase.OtherRelation> indexes = database.indexes();
    final RegressOutOfScope.Entry matched = outOfScope.match(sql, catalogRelations, serverFunctions);
    final boolean asksForSize = matched != null && matched.id().equals(RegressOutOfScope.STORAGE_SIZE);
    RegressOutOfScope.Entry entry = asksForSize ? null : matched;
    final String word = RegressSql.firstWord(tokens);

    // the relations the statement reads and writes: as the plan of PostgreSQL names them, and as its words do
    final Set<String> uses = new LinkedHashSet<>();
    final Set<String> writes = new LinkedHashSet<>();
    // the relations that the statement names as a string and that the other side cannot hold, with the reason
    final Map<String, String> quoted = new LinkedHashMap<>();
    if (entry == null) {
      final RegressDatabase.Relations relations = database.relations(sql);
      // a query of the harness between BEGIN and SET TRANSACTION would make the server refuse the latter
      final boolean mayRead = !RegressDatabase.changesNothing(word);
      if (relations != null) {
        relations.all().stream().filter(before::containsKey).forEach(uses::add);
        relations.written().stream().filter(before::containsKey).forEach(writes::add);
        // the planner leaves out a table that it does not have to read, and names the tables of a view, not the view
        uses.addAll(database.resolve(RegressSql.tablePositions(tokens), mayRead));
      } else {
        uses.addAll(database.resolve(
            RegressSql.createsTable(tokens) ? RegressSql.sourcesOfCreateTable(tokens) : RegressSql.names(tokens), mayRead));
      }
      for (final String key : mayRead ? database.resolveRegclass(RegressSql.regclassLiterals(tokens)) : Set.<String>of()) {
        final String why = why(subject, before, others, key, false);
        if (why != null)
          quoted.put(key, why);
      }
      // from the words too: a rule can rewrite a write, so that the plan no longer names its target
      writes.addAll(database.resolve(RegressSql.writeTargets(tokens), mayRead));
    }
    // what a table does with a write (a default, a rule, a trigger) is no reason to leave a DROP TABLE of it out (fork issue #643)
    final boolean drops = word.equals("drop");
    String blocked = null;
    for (final String key : uses)
      if (blocked == null && why(subject, before, others, key, false) != null)
        blocked = "uses " + key + ": " + why(subject, before, others, key, false);
    for (final String key : writes)
      if (blocked == null && why(subject, before, others, key, !drops) != null)
        blocked = "writes " + key + ": " + why(subject, before, others, key, !drops);
    // what a blocked write would have changed is checked at the end of its transaction (fork issue #179)
    if (entry == null && blocked == null && result.blockedWrite && (word.equals("commit") || word.equals("end"))
        && database.transactionState() == 'T')
      blocked = "ends a transaction that holds a blocked write";
    if (entry == null && blocked == null)
      blocked = refusedDefinitionUsed(tokens, result.refusedDefinitions);
    if (entry == null && blocked == null)
      blocked = refusedSettingDiffers(tokens, result.refusedSettings);
    if (entry == null && blocked == null)
      blocked = refusedRuleWritten(tokens, Stream.concat(uses.stream(), writes.stream()).toList(), result.refusedRules);
    final boolean onCopy = uses.stream().anyMatch(subject::copied) || writes.stream().anyMatch(subject::copied);

    final String[] data = new String[1];
    final RegressDatabase.Executed executed = database.execute(sql, send.parameters(), () -> {
      data[0] = copyData.get();
      return data[0];
    });
    final Supplier<String> sameData = () -> data[0] == null ? "" : data[0];
    final Set<String> changed = database.changesAfter(sql);
    if (mayChangeTimeZone(word, tokens))
      followTimeZone(database, subject);
    final RegressSubject.Answer expected = executed.answer();
    if (expected.failed())
      result.serverErrors++;
    // whether the server could define it or not: the library of the suite's C code is not in the image
    final String function = RegressOutOfScope.serverFunction(sql);
    if (function != null)
      serverFunctions.add(function);
    final RegressOrder order = expected.columns() == null ? null : RegressOrder.of(sql);
    final List<List<Object>> keys = order == null ? null : order.keys(expected.columns(), expected.rows(), database::peek);

    if (asksForSize && !expected.failed() && expected.rows().stream().allMatch(row -> row.getFirst() != null))
      entry = matched;
    if (entry == null && differs(recorded.get(send.key()), sql, expected, keys, contents(database, changed)))
      entry = outOfScope.entry(RegressOutOfScope.TWO_RUNS);
    // not after a write: the query would run on other contents the second time
    if (entry == null && changed.isEmpty() && numbersTiedRows(database, sql, tokens, expected))
      entry = outOfScope.entry(RegressOutOfScope.TIED_ROWS);
    // the object that PostgreSQL's refusal rests on was never made here, because the language refused its set-up (fork issue #572)
    if (entry == null && blocked == null && expected.failed() && DEPENDENT_OBJECTS.equals(expected.sqlState()))
      blocked = refusedSetupDepended(Stream.concat(uses.stream(), writes.stream()).toList(), result.refusedSetups);
    if (!expected.failed() && word.equals("drop")) {
      result.refusedSetups.keySet().removeAll(uses);
      result.refusedRules.keySet().removeAll(uses);
    }
    if (entry == null && blocked == null)
      blocked = misplaced(database, subject, tokens, before, changed);
    if (entry == null && blocked == null && RegressSql.queriesInformationSchema(tokens)) {
      final String name = about(tokens, expected, subject.differing(database));
      if (name != null)
        blocked = "a query of information_schema about an object that differs between the sides: " + name;
    }

    // A check can run before COMMIT. Use the relation in PostgreSQL's error, not the name of a constraint in the SQL
    // (ALL names none). Keep judging foreign keys and checks of other tables in the same transaction (fork issue #1051).
    if (entry == null && blocked == null && word.equals("set") && tokens.size() > 1 && tokens.get(1).is("constraints")
        && "23505".equals(expected.sqlState())
        && result.missingKeys.contains(new RelationName(executed.errorSchema(), executed.errorTable())))
      blocked = "checks a deferrable key after a blocked write to " + executed.errorSchema() + "." + executed.errorTable();

    final String serverState = expected.failed() ? expected.sqlState() : "00000";
    if (entry != null) {
      subject.setup(send, sameData);
      result.lines.add(new Line(file, send.line(), RegressJudge.Verdict.OUT_OF_SCOPE, serverState, "-", entry.why(), entry.id(),
          false, sql));
    } else if (blocked != null) {
      subject.setup(send, sameData);
      result.lines.add(
          new Line(file, send.line(), RegressJudge.Verdict.BLOCKED, serverState, "-", blocked, "", false, sql));
    } else {
      final RegressSubject.Answer actual = subject.execute(send, sameData);
      if (!expected.failed() && actual.failed())
        noteRefusal(tokens, result);
      if (!expected.failed() && RegressJudge.FEATURE_NOT_SUPPORTED.equals(actual.sqlState()))
        noteRefusedSetup(tokens, uses, writes, result);
      if (!expected.failed() && RegressJudge.FEATURE_NOT_SUPPORTED.equals(actual.sqlState()))
        noteRefusedRule(tokens, uses, writes, result);
      final boolean transaction = TRANSACTION.contains(word);
      // a statement that turns out to write a table which cannot be held is not judged either
      String late = null;
      if (!transaction && !drops)
        for (final String table : changed)
          if (late == null && before.containsKey(table) && subject.blocked(table, true) != null)
            late = "writes " + table + ": " + subject.blocked(table, true);
      if (late != null)
        result.lines.add(new Line(file, send.line(), RegressJudge.Verdict.BLOCKED, serverState, "-", late, "", false, sql));
      else {
        String difference = null;
        if (!expected.failed() && !actual.failed()) {
          final Set<String> touched = new LinkedHashSet<>(changed);
          touched.addAll(subject.touched());
          for (final String table : touched) {
            // a rollback cannot take back what the harness itself made
            if (difference != null || subject.blocked(table, false) != null
                || transaction && subject.rebuiltByHarness().contains(table))
              continue;
            difference = difference(table, database.tables().get(table), before.get(table), database, subject);
          }
        }
        final RegressJudge.Judgement judgement = RegressJudge.judge(expected, actual, difference, keys);
        // a wrong answer that rests on what an earlier statement left differing between the sides is not judged (fork issue #637)
        final String schemaReason = judgement.verdict() == RegressJudge.Verdict.WRONG && difference == null
            ? onlyRefusedSchemasDiffer(tokens, expected, actual, keys, result.refusedSchemas) : null;
        final String lostReason = schemaReason != null ? schemaReason
            : judgement.verdict() == RegressJudge.Verdict.WRONG && !actual.crashed()
            ? dependsOnWhatIsLost(word, tokens, quoted, uses, writes, expected, serverState, actual.sqlState(), setupsBefore, database, subject, result)
            : null;
        final String state = actual.sqlState() != null ? actual.sqlState() : actual.crashed() ? "-" : "00000";
        if (lostReason != null) {
          result.lines.add(new Line(file, send.line(), RegressJudge.Verdict.BLOCKED, serverState, "-", lostReason, "", false, sql));
          // what the language did to its tables is not compared, so it must not stay: the next sync makes them as PostgreSQL has them
          final Set<String> left = new LinkedHashSet<>(subject.touched());
          left.addAll(uses);
          left.addAll(writes);
          subject.forget(left);
        } else if (judgement.verdict() == RegressJudge.Verdict.WRONG && !expected.failed() && !actual.failed() && difference == null
            && changed.isEmpty() && send.parameters() == null && onlyTiesDiffer(database, sql, tokens, expected, actual))
          result.lines.add(new Line(file, send.line(), RegressJudge.Verdict.TIED_ORDER, serverState, state,
              "PostgreSQL gives this answer too when rows that tie keep the order of the input", "", onCopy, sql));
        else
          result.lines.add(
              new Line(file, send.line(), judgement.verdict(), serverState, state, judgement.reason(), "", onCopy, sql));
      }
    }
    noteNotCarriedOut(send, tokens, word, expected, result, both(others, indexes), both(database.others(), database.indexes()),
        database, subject);
    // the transaction block has ended: its cursors are closed
    if (database.transactionState() == 'I') {
      result.lost.remove(OPEN_CURSOR);
      result.openCursors = 0;
    }
    if (result.lines.get(result.lines.size() - 1).verdict() == RegressJudge.Verdict.BLOCKED
        && (!writes.isEmpty() || !changed.isEmpty())) {
      result.blockedWrite = true;
      // what changed too: neither the words nor the plan of an EXECUTE name its table, and a write to a partitioned table names the
      // parent, while the error names the partition
      final Set<String> written = new LinkedHashSet<>(writes);
      written.addAll(changed);
      // the state before and the state after: the statement can make the table or its key itself, and can hide or drop the table
      for (final Map<String, RegressDatabase.Table> state : List.of(before, database.tables()))
        for (final String key : written) {
          final RegressDatabase.Table table = state.get(key);
          if (table != null && table.writeLimits().contains("a deferrable key"))
            result.missingKeys.add(new RelationName(table.schema(), table.name()));
        }
    }
    subject.sync(database, changed);
    // the transaction block has ended, or the statement was in none; AND CHAIN ends it and starts the next one at once
    if (database.transactionState() == 'I' || !expected.failed() && chains(word, tokens))
      result.forgetBlockedWrites();
    return executed;
  }

  /** Whether the statement ends a transaction block and starts another one: {@code COMMIT AND CHAIN}, not {@code AND NO CHAIN}. */
  private static boolean chains(final String word, final List<RegressSql.Token> tokens) {
    if (!Set.of("commit", "end", "rollback", "abort").contains(word))
      return false;
    for (int i = 1; i < tokens.size(); i++)
      if (tokens.get(i).is("chain") && tokens.get(i - 1).is("and"))
        return true;
    return false;
  }

  private static final Pattern DEFINES = Pattern.compile(
      "^create (?:or replace )?(?:function|procedure|aggregate|type|domain) (?:[^ (]+ \\. )?\"?([^ \"(]+)\"?");
  private static final Pattern DROPS = Pattern.compile(
      "^drop (?:function|procedure|aggregate|type|domain) (?:if exists )?(?:[^ (]+ \\. )?\"?([^ \",(;]+)\"?");
  private static final Pattern SETS_AN_ANSWER = Pattern.compile(
      "^set (?:session |local )?(extra_float_digits|datestyle|intervalstyle|standard_conforming_strings|bytea_output"
          + "|escape_string_warning|lc_numeric|lc_time|lc_monetary|default_transaction_read_only|transaction_read_only"
          + ")\\b");
  private static final Pattern RESETS = Pattern.compile("^reset (?:session )?(\\S+)");
  private static final Pattern SESSION_READ_ONLY = Pattern
      .compile("^set session characteristics as transaction(?: .*)? read only\\b.*");
  private static final Pattern SESSION_READ_WRITE = Pattern
      .compile("^set session characteristics as transaction(?: .*)? read write\\b.*");
  private static final Pattern DEFINES_RULE = Pattern
      .compile("^create (?:or replace )?rule \\S+ as on (?:insert|update|delete) to\\b.*");
  private static final String                   DEFAULT_READ_ONLY = "default_transaction_read_only";
  private static final String                   DEPENDENT_OBJECTS = "2BP01";
  private static final String                   READ_ONLY_TRANSACTION = "transaction read only";

  /**
   * Remembers what a statement that the server ran and the side under test refused would have changed: the name of a function,
   * procedure, aggregate, type or domain it would have made, a setting that changes answers, a read only transaction (fork issues
   * #260 and #261).
   */
  private static void noteRefusal(final List<RegressSql.Token> tokens, final FileResult result) {
    final String normalized = RegressSql.normalized(tokens);
    final Matcher defines = DEFINES.matcher(normalized);
    if (defines.find())
      result.refusedDefinitions.add(defines.group(1));
    final String multirange = RegressSql.createdMultirange(tokens);
    if (multirange != null)
      result.refusedDefinitions.add(multirange);
    final String schema = RegressSql.createdSchema(tokens);
    if (schema != null)
      result.refusedSchemas.add(schema);
    final Matcher sets = SETS_AN_ANSWER.matcher(normalized);
    if (sets.find())
      result.refusedSettings.add(sets.group(1));
    else if (SESSION_READ_ONLY.matcher(normalized).matches())
      result.refusedSettings.add(DEFAULT_READ_ONLY);
    else if (normalized.matches("^(?:begin|start transaction|set transaction)(?: transaction)?(?: .*)? read only\\b.*"))
      result.refusedSettings.add(READ_ONLY_TRANSACTION);
  }

  /**
   * Whether a statement can change the {@code TimeZone} of the server's session: a {@code SET}, {@code RESET}, or {@code DISCARD},
   * the end of a transaction (which takes back a {@code SET LOCAL} or a rolled back {@code SET}), or a text that names the
   * setting, as {@code set_config('timezone', ...)} does (fork issue #614).
   */
  private static boolean mayChangeTimeZone(final String word, final List<RegressSql.Token> tokens) {
    if (Set.of("set", "reset", "discard", "commit", "end", "rollback", "abort").contains(word))
      return true;
    final String normalized = RegressSql.normalized(tokens);
    return normalized.contains("timezone") || normalized.contains("time zone");
  }

  /**
   * Gives the side under test the time zone of the server's session, as the Postgres wire gives it to the language before each
   * statement ({@code SessionTimeZone.set}), read from the server so that {@code SET TimeZone}, {@code SET TIME ZONE},
   * {@code RESET}, and {@code SET LOCAL} need no reading here (fork issue #614). {@code SHOW TimeZone} spells a value in a form
   * that {@code TimeZoneSetting} reads.
   */
  private static void followTimeZone(final RegressDatabase database, final RegressSubject subject) {
    final RegressSubject.Answer shown = database.peek("SHOW TimeZone");
    if (shown != null && shown.rows() != null && !shown.rows().isEmpty())
      subject.timeZone(String.valueOf(shown.rows().get(0).get(0)));
  }

  /**
   * Remembers the tables of a {@code CREATE RULE} that the server ran and the language refused with {@code 0A000}: a write to
   * them does what the rule says only on the server (fork issue #619).
   */
  private static void noteRefusedRule(final List<RegressSql.Token> tokens, final Set<String> uses, final Set<String> writes,
      final FileResult result) {
    final String normalized = RegressSql.normalized(tokens);
    if (!DEFINES_RULE.matcher(normalized).matches())
      return;
    final String statement = normalized.length() > 60 ? normalized.substring(0, 60) + "..." : normalized;
    for (final String key : Stream.concat(uses.stream(), writes.stream()).toList())
      result.refusedRules.putIfAbsent(key, statement);
  }

  /**
   * @return why a statement that writes a table that has a rule the language refused is not judged, else {@code null}. A
   *         {@code WITH} statement writes in its parts, so its {@code INSERT INTO}, {@code UPDATE}, {@code DELETE FROM} and
   *         {@code MERGE INTO} are read from its words (fork issue #619)
   */
  private static String refusedRuleWritten(final List<RegressSql.Token> tokens, final List<String> tables,
      final Map<String, String> refused) {
    if (refused.isEmpty() || !modifies(tokens))
      return null;
    for (final String table : tables)
      if (refused.containsKey(table))
        return "writes " + table + ": the language refused the rule " + refused.get(table);
    return null;
  }

  private static boolean modifies(final List<RegressSql.Token> tokens) {
    if (Set.of("insert", "update", "delete", "merge", "truncate", "copy").contains(RegressSql.firstWord(tokens)))
      return true;
    for (int i = 0; i + 1 < tokens.size(); i++) {
      final RegressSql.Token token = tokens.get(i);
      final RegressSql.Token next = tokens.get(i + 1);
      final String before = i == 0 ? "" : tokens.get(i - 1).is("for") ? "for" : tokens.get(i - 1).is("do") ? "do"
          : tokens.get(i - 1).is("key") ? "key" : "";
      if (token.is("insert") && next.is("into") || token.is("delete") && next.is("from") || token.is("merge") && next.is("into")
          || token.is("update") && next.name() != null && before.isEmpty())
        return true;
    }
    return false;
  }

  /** The types of which the engine API keeps no precision: the copy of a column of one of them holds values as written. */
  private static final Set<String> TYPE_MODIFIER = Set.of("timestamp", "timestamptz", "time", "timetz", "interval");
  private static final String EVENT_TRIGGER = "event trigger ";
  private static final String OPEN_CURSOR   = "open cursor";

  private static int openCursors(final RegressDatabase database) {
    final RegressSubject.Answer answer = database.peek("SELECT count(*) FROM pg_cursors");
    return answer == null || answer.failed() || answer.rows().isEmpty() ? 0 : Integer.parseInt(String.valueOf(answer.rows().get(0).get(0)));
  }

  /** Takes the event triggers off the list that PostgreSQL does not hold any more: a ROLLBACK took back their CREATE. */
  private static void forgetRolledBackEventTriggers(final RegressDatabase database, final FileResult result) {
    final RegressSubject.Answer held = database.peek("SELECT evtname::text FROM pg_event_trigger");
    if (held == null || held.failed())
      return;
    final Set<String> names = new HashSet<>();
    for (final List<Object> row : held.rows())
      names.add(String.valueOf(row.get(0)));
    result.lost.keySet().removeIf(name -> name.startsWith(EVENT_TRIGGER) && !names.contains(name.substring(EVENT_TRIGGER.length())));
  }

  private static final Pattern TYPE_MODIFIER_WRITTEN = Pattern
      .compile("\\b(?:timestamp|timestamptz|time|timetz|interval) \\( ?\\d+ ?\\)");
  /** The table or function that a {@code CREATE} statement makes, without its schema. */
  private static final Pattern MAKES = Pattern.compile(
      "^create (?:or replace )?(?:(?:global |local )?(?:temp |temporary |unlogged )?table (?:if not exists )?|function )"
          + "(?:[^ (]+ \\. )?\"?([^ \"(]+)\"?");
  /** PostgreSQL's refusal to alter a table or a type whose row type something else uses; the group is what uses it. */
  private static final Pattern ROW_TYPE_USED = Pattern.compile(
      "^cannot alter (?:table|type) \"[^\"]+\" because (.+) uses its row type$");
  /** The table or function in what uses a row type: of a column, of a table, of a constraint or a default, or a function. */
  private static final Pattern USER_OF_ROW_TYPE = Pattern.compile(
      "(?:^column \"(?:[^\".]+\\.(?=[^\".]+\\.))?([^\".]+)\\.[^\".]+\"$)|(?:(?:^| on | of )table \"?([^ \"]+?)\"?$)"
          + "|(?:^function (?:[^ (.]+\\.)?([^ (.]+)\\()");

  private static final Set<String> DDL = Set.of("alter", "drop", "create", "comment", "reindex", "cluster", "refresh", "vacuum",
      "analyze");

  /** The relations that are no tables and the indexes, in one map: both have names that are unique in their schema. */
  private static Map<String, RegressDatabase.OtherRelation> both(final Map<String, RegressDatabase.OtherRelation> others,
      final Map<String, RegressDatabase.OtherRelation> indexes) {
    final Map<String, RegressDatabase.OtherRelation> all = new LinkedHashMap<>(others);
    all.putAll(indexes);
    return all;
  }

  /**
   * Remembers the relations that a statement changed on PostgreSQL and the language did not carry out: it was blocked, out of
   * scope, or refused (fork issue #637). A statement that both carried out and dropped a relation takes it off again.
   */
  private static void noteNotCarriedOut(final RegressPsql.Send send, final List<RegressSql.Token> tokens, final String word,
      final RegressSubject.Answer expected, final FileResult result, final Map<String, RegressDatabase.OtherRelation> before,
      final Map<String, RegressDatabase.OtherRelation> after, final RegressDatabase database, final RegressSubject subject) {
    if (expected.failed())
      return;
    final String normalized = RegressSql.normalized(tokens);
    // a trigger that PostgreSQL dropped is no longer there
    // a trigger that PostgreSQL rolled back is no longer there either: what the server holds now decides (fork issue #673)
    if ((word.equals("rollback") || word.equals("abort")) && result.lost.keySet().stream().anyMatch(name -> name.startsWith(EVENT_TRIGGER)))
      forgetRolledBackEventTriggers(database, result);
    if (normalized.startsWith("drop event trigger")) {
      for (int i = 0; i < tokens.size(); i++)
        if (tokens.get(i).is("trigger"))
          for (int j = i + 1; j < tokens.size(); j++)
            if (tokens.get(j).name() != null && !tokens.get(j).is("if") && !tokens.get(j).is("exists")) {
              result.lost.remove(EVENT_TRIGGER + tokens.get(j).name());
              break;
            }
    }
    final Set<String> keys = new LinkedHashSet<>(before.keySet());
    keys.addAll(after.keySet());
    final List<RegressDatabase.OtherRelation> changed = new ArrayList<>();
    for (final String key : keys)
      if (!Objects.equals(before.get(key), after.get(key)))
        changed.add(after.get(key) != null ? after.get(key) : before.get(key));
    final RegressJudge.Verdict verdict = result.lines.get(result.lines.size() - 1).verdict();
    final boolean carried = verdict != RegressJudge.Verdict.BLOCKED && verdict != RegressJudge.Verdict.OUT_OF_SCOPE
        && verdict != RegressJudge.Verdict.REFUSED;
    final Matcher makes = MAKES.matcher(normalized);
    if (makes.find()) {
      if (carried)
        result.unmade.remove(makes.group(1));
      else {
        final String statement = RegressSql.normalized(RegressSql.tokens(send.sql()));
        result.unmade.put(makes.group(1), "line " + send.line() + ", "
            + (statement.length() > 60 ? statement.substring(0, 60) + "..." : statement));
      }
    }
    if (carried) {
      if (word.equals("drop"))
        for (final RegressDatabase.OtherRelation relation : changed)
          // a sequence that the side under test still holds stays noted: its owner column went with the table on PostgreSQL only
          if (!after.containsKey(relation.key()) && !subject.holds(relation)) {
            result.lost.remove(relation.key());
            result.lost.remove(relation.name());
          }
      return;
    }
    final String statement = RegressSql.normalized(RegressSql.tokens(send.sql()));
    final String cause = "the statement of line " + send.line() + ", which the language did not carry out ("
        + verdict.text + "), changed it: " + (statement.length() > 60 ? statement.substring(0, 60) + "..." : statement);
    for (final RegressDatabase.OtherRelation relation : changed) {
      final boolean advanced = before.containsKey(relation.key()) && after.containsKey(relation.key())
          && relation.kind().equals("a sequence");
      final Map<String, String> into = advanced ? result.lostValues : result.lost;
      into.put(relation.key(), cause);
      into.put(relation.name(), cause);
    }
    // a sequence that the language was told to give to a column of a table: it refused, and PostgreSQL drops the sequence with
    // the table, the language does not (fork issue #673)
    if (normalized.startsWith("alter sequence") && normalized.contains(" owned by "))
      for (int i = 0; i + 1 < tokens.size(); i++)
        if (tokens.get(i).is("sequence")) {
          // the last name before OWNED: a schema qualifier comes before the name of the sequence
          String name = null;
          for (int j = i + 1; j < tokens.size() && !tokens.get(j).is("owned"); j++)
            if (tokens.get(j).name() != null && !tokens.get(j).is("if") && !tokens.get(j).is("exists"))
              name = tokens.get(j).name();
          if (name != null)
            result.lost.put(name, cause);
          break;
        }
    // an event trigger that PostgreSQL has and the language has not: DDL statements may answer otherwise
    if (normalized.startsWith("create event trigger"))
      for (int i = 0; i + 1 < tokens.size(); i++)
        if (tokens.get(i).is("trigger") && tokens.get(i + 1).name() != null) {
          result.lost.put(EVENT_TRIGGER + tokens.get(i + 1).name(), cause);
          break;
        }
    // a cursor that the statement opened on PostgreSQL only, which pins its tables until the block ends
    if (database.transactionState() == 'T' && Set.of("select", "declare", "do", "call").contains(word)) {
      final int open = openCursors(database);
      if (open > result.openCursors)
        result.lost.put(OPEN_CURSOR, cause);
      result.openCursors = open;
    }
    // the constraints that a CREATE TABLE or ALTER TABLE the language did not carry out names: the copy of the table lacks them
    if (word.equals("create") || word.equals("alter"))
      for (int i = 0; i + 1 < tokens.size(); i++)
        if (tokens.get(i).is("constraint") && tokens.get(i + 1).name() != null)
          result.lost.putIfAbsent(tokens.get(i + 1).name(), cause);
  }

  /**
   * @return why a wrong answer rests on what an earlier statement left differing between the sides, else {@code null}: the
   *         statement names a function or type that a setup file made and the language refused (fork issue #617), a relation that a statement the language did not carry out changed (fork issue #637), or it is a
   *         DDL statement or a query of {@code information_schema} about a table whose set-up the language refused (fork issue
   *         #637)
   */
  private static String dependsOnWhatIsLost(final String word, final List<RegressSql.Token> tokens, final Map<String, String> quoted,
      final Set<String> uses,
      final Set<String> writes, final RegressSubject.Answer expected, final String serverState, final String subjectState,
      final Map<String, String> setupsBefore, final RegressDatabase database, final RegressSubject subject,
      final FileResult result) {
    final boolean serverFailed = expected.failed();
    // PostgreSQL refuses to alter a row type because of what a refused statement would have made use it (fork issue #704)
    if (serverFailed && expected.message() != null) {
      final String user = userOfRowType(expected.message());
      if (user != null && result.unmade.containsKey(user))
        return "depends on " + user + ": the language did not carry out the statement that makes it, " + result.unmade.get(user);
    }
    // a relation that the other side cannot hold, named as a string: no word and no plan shows it (fork issue #1055)
    for (final String key : quoted.keySet())
      return "names " + key + ": " + quoted.get(key);
    final Set<String> words = new LinkedHashSet<>();
    final List<String> strings = new ArrayList<>();
    for (final RegressSql.Token token : tokens) {
      // PostgreSQL raises an error and the language answers that the function or type does not exist (42883, 42704)
      if (token.name() != null && serverFailed && ("42883".equals(subjectState) || "42704".equals(subjectState))
          && result.refusedSetupDefinitions.contains(token.name()))
        return "uses " + token.name() + ": the language refused the statement of a setup file that makes it";
      if (token.name() != null)
        words.add(token.name());
      else if (token.type() == RegressSql.Type.STRING && token.text().startsWith("'") && token.text().length() > 1)
        strings.add(token.text().substring(1, token.text().length() - 1).toLowerCase(Locale.ROOT));
    }
    for (final String key : Stream.concat(uses.stream(), writes.stream()).toList()) {
      words.add(key);
      words.add(key.substring(key.lastIndexOf('.') + 1));
    }
    for (final Map.Entry<String, String> entry : result.lost.entrySet())
      if (named(entry.getKey(), words, strings))
        return "uses " + entry.getKey() + ": " + entry.getValue();
    // a sequence that was advanced on one side only gives another value where PostgreSQL answers; not another error
    if (!serverFailed)
      for (final Map.Entry<String, String> entry : result.lostValues.entrySet())
        if (named(entry.getKey(), words, strings))
          return "uses " + entry.getKey() + ": " + entry.getValue();
    final boolean property = DDL.contains(word) || RegressSql.queriesInformationSchema(tokens);
    if (property)
      for (final Map.Entry<String, String> entry : setupsBefore.entrySet())
        if (named(entry.getKey(), words, strings))
          return "depends on " + entry.getKey() + ": the language refused the set-up " + entry.getValue();
    // PostgreSQL refuses to change a table that a cursor of its block pins, and the language did not open the cursor
    if ("55006".equals(serverState) && result.lost.containsKey(OPEN_CURSOR))
      return "uses " + OPEN_CURSOR + ": " + result.lost.get(OPEN_CURSOR);
    // an event trigger of PostgreSQL's may answer a DDL statement, and the language has none
    if (DDL.contains(word))
      for (final Map.Entry<String, String> entry : result.lost.entrySet())
        if (entry.getKey().startsWith(EVENT_TRIGGER))
          return "uses " + entry.getKey() + ": " + entry.getValue();
    // a table that the harness copied: the copy lacks what PostgreSQL's table has and the engine API cannot give it (fork issue
    // #630). A type modifier changes the values that a statement writes as that type, so a statement that names the modifier
    // (timestamp(2)) can differ; a default, an identity column, or a constraint decides what a DDL statement or a query of
    // information_schema answers
    final boolean writesATypeModifier = TYPE_MODIFIER_WRITTEN.matcher(RegressSql.normalized(tokens)).find();
    for (final Map.Entry<String, RegressDatabase.Table> entry : database.tables().entrySet()) {
      final RegressDatabase.Table table = entry.getValue();
      if (!named(entry.getKey(), words, strings) || !subject.copied(entry.getKey()))
        continue;
      final List<String> modified = table.columns().stream()
          .filter(column -> TYPE_MODIFIER.contains(column.type()) && column.formatted().matches(".*\\(\\d+\\).*"))
          .map(column -> column.name() + " (" + column.formatted() + ")").toList();
      if (!modified.isEmpty() && writesATypeModifier)
        return "uses " + entry.getKey() + ": the copy does not carry the type modifier of " + String.join(", ", modified);
      // the language refused the CREATE TABLE for something in it that the copy lacks too, such as NOT NULL ... NO INHERIT
      if (property && result.unmade.containsKey(table.name()))
        return "depends on " + entry.getKey() + ": the language refused the set-up " + result.unmade.get(table.name());
      if (property && !table.writeLimits().isEmpty())
        return "uses " + entry.getKey() + ": the copy does not carry " + String.join(", ", new LinkedHashSet<>(table.writeLimits()));
    }
    return null;
  }

  /**
   * @return why the answer is not judged when it differs only by schemas that PostgreSQL has and that a refused
   *         {@code CREATE SCHEMA} would have made here: {@code current_schemas} leaves out a schema that does not exist (fork issue
   *         #1055), else {@code null}
   */
  private static String onlyRefusedSchemasDiffer(final List<RegressSql.Token> tokens, final RegressSubject.Answer expected,
      final RegressSubject.Answer actual, final List<List<Object>> keys, final Set<String> refused) {
    if (refused.isEmpty() || expected.failed() || actual.failed() || tokens.stream().noneMatch(token -> token.is("current_schemas")))
      return null;
    final Set<String> left = new LinkedHashSet<>();
    final List<List<Object>> without = new ArrayList<>();
    for (final List<Object> row : expected.rows()) {
      final List<Object> cells = new ArrayList<>();
      for (int i = 0; i < row.size(); i++)
        // only name[], the type of current_schemas: a list of another type may hold the same text for another reason
        cells.add(row.get(i) instanceof List<?> list && "_name".equals(expected.types().get(i)) ? list.stream().filter(each -> {
          final boolean only = each instanceof String name && refused.contains(name);
          if (only)
            left.add((String) each);
          return !only;
        }).toList() : row.get(i));
      without.add(cells);
    }
    final RegressSubject.Answer present = new RegressSubject.Answer(expected.columns(), expected.types(), without, expected.affected(),
        null, null, false);
    return !left.isEmpty() && RegressJudge.answers(present, actual, keys) == null
        ? "answers with the schema " + String.join(", ", left) + ": the language refused the statement that makes it"
        : null;
  }

  /** @return the table or function that PostgreSQL's message names as the user of a row type, {@code null} for another message */
  private static String userOfRowType(final String message) {
    final Matcher refusal = ROW_TYPE_USED.matcher(message);
    if (!refusal.find())
      return null;
    final Matcher user = USER_OF_ROW_TYPE.matcher(refusal.group(1));
    if (!user.find())
      return null;
    for (int group = 1; group <= user.groupCount(); group++)
      if (user.group(group) != null)
        return user.group(group).substring(user.group(group).lastIndexOf('.') + 1);
    return null;
  }

  /** Whether a name is written in the statement, as a word or as a string, or matched by a string that is a {@code LIKE} pattern. */
  private static boolean named(final String name, final Set<String> words, final List<String> strings) {
    if (words.contains(name))
      return true;
    for (final String text : strings) {
      if (text.equals(name))
        return true;
      if ((text.contains("%") || text.contains("_")) && name.matches(likeRegex(text)))
        return true;
    }
    return false;
  }

  private static String likeRegex(final String pattern) {
    final StringBuilder regex = new StringBuilder();
    for (final char c : pattern.toCharArray())
      regex.append(c == '%' ? ".*" : c == '_' ? "." : Pattern.quote(String.valueOf(c)));
    return regex.toString();
  }

  /** Remembers the tables that a {@code CREATE} or {@code ALTER} names and the language refused with {@code 0A000} (fork issue #572). */
  private static void noteRefusedSetup(final List<RegressSql.Token> tokens, final Set<String> uses, final Set<String> writes,
      final FileResult result) {
    final String word = RegressSql.firstWord(tokens);
    if (!word.equals("create") && !word.equals("alter"))
      return;
    final String normalized = RegressSql.normalized(tokens);
    final String statement = normalized.length() > 60 ? normalized.substring(0, 60) + "..." : normalized;
    for (final String key : Stream.concat(uses.stream(), writes.stream()).toList())
      result.refusedSetups.putIfAbsent(key, statement);
  }

  /**
   * @return why a statement that PostgreSQL refuses because other objects depend on its table is not judged, when the statement
   *         that makes the dependent object was refused here, else {@code null}
   */
  private static String refusedSetupDepended(final List<String> tables, final Map<String, String> refused) {
    for (final String table : tables)
      if (refused.containsKey(table))
        return "depends on " + table + ": the language refused the set-up " + refused.get(table);
    return null;
  }

  /** @return why a statement that calls or names something a refused statement would have made is not judged, else {@code null} */
  private static String refusedDefinitionUsed(final List<RegressSql.Token> tokens, final Set<String> refused) {
    if (refused.isEmpty() || DEFINES.matcher(RegressSql.normalized(tokens)).find())
      return null;
    for (final RegressSql.Token token : tokens)
      if (token.name() != null && refused.contains(token.name()))
        return "uses " + token.name() + ": the language refused the statement that makes it";
    return null;
  }

  /**
   * @return why a statement runs while a setting differs between the sides, else {@code null}. A {@code RESET} or {@code DISCARD
   *         ALL} ends it for the setting, the end of a transaction for a read only transaction
   */
  private static String refusedSettingDiffers(final List<RegressSql.Token> tokens, final Set<String> refused) {
    if (refused.isEmpty())
      return null;
    final String normalized = RegressSql.normalized(tokens);
    final String word = RegressSql.firstWord(tokens);
    if (normalized.startsWith("discard all") || normalized.equals("reset all")) {
      refused.clear();
      return null;
    }
    final Matcher resets = RESETS.matcher(normalized);
    if (resets.find() && refused.remove(resets.group(1)))
      return null;
    // READ WRITE as the default of the session ends a read only one (fork issue #618)
    if (SESSION_READ_WRITE.matcher(normalized).matches()) {
      refused.remove(DEFAULT_READ_ONLY);
      return null;
    }
    if (SESSION_READ_ONLY.matcher(normalized).matches())
      return null;
    if (Set.of("commit", "end", "rollback", "abort").contains(word)) {
      refused.remove(READ_ONLY_TRANSACTION);
      return null;
    }
    // a statement that sets the same setting again is judged as the refusal it is
    if (SETS_AN_ANSWER.matcher(normalized).find())
      return null;
    return "runs while " + refused.iterator().next() + " differs: the language refused the statement that sets it";
  }

  /** @return why a statement cannot read (or write) the relation of the reference that {@code key} names, else {@code null} */
  private static String why(final RegressSubject subject, final Map<String, RegressDatabase.Table> tables,
      final Map<String, RegressDatabase.OtherRelation> others, final String key, final boolean write) {
    if (tables.containsKey(key))
      return subject.blocked(key, write);
    final RegressDatabase.OtherRelation relation = others.get(key);
    return relation == null ? null : subject.blocked(relation);
  }

  /** Whether the query numbers rows that tie in the order of a window: PostgreSQL answers other rows with {@code rank()}. */
  private static boolean numbersTiedRows(final RegressDatabase database, final String sql, final List<RegressSql.Token> tokens,
      final RegressSubject.Answer expected) {
    if (expected.failed() || expected.columns() == null)
      return false;
    final String ranked = RegressSql.rankForRowNumber(sql, tokens);
    if (ranked == null)
      return false;
    final RegressSubject.Answer other = database.peek(ranked);
    return other != null && RegressJudge.rows(expected.rows(), other.rows()) != null;
  }

  /** Whether the other answer is the one of PostgreSQL when rows that tie in a sort keep the order of the input (fork issue #635). */
  private static boolean onlyTiesDiffer(final RegressDatabase database, final String sql, final List<RegressSql.Token> tokens,
      final RegressSubject.Answer expected, final RegressSubject.Answer actual) {
    if (expected.columns() == null)
      return false;
    final String inputOrder = RegressTies.inputOrder(sql, tokens, expected.columns(), database::peek);
    final RegressSubject.Answer stable = inputOrder == null ? null : database.peek(inputOrder);
    if (stable == null || stable.columns() == null)
      return false;
    // the ORDER BY of the statement itself, not the one that the harness added
    final RegressOrder order = RegressOrder.of(sql);
    final List<List<Object>> keys = order == null ? null : RegressOrder.of(inputOrder).keys(stable.columns(), stable.rows(), database::peek);
    return RegressJudge.answers(stable, actual, keys) == null;
  }

  /**
   * @return why the statement is not judged when it made a table outside of {@code public} without naming the schema, as after a
   *         {@code SET search_path} that the other side refused (fork issue #181), else {@code null}
   */
  private static String misplaced(final RegressDatabase database, final RegressSubject subject,
      final List<RegressSql.Token> tokens, final Map<String, RegressDatabase.Table> before, final Set<String> changed) {
    for (final String key : changed) {
      final RegressDatabase.Table table = database.tables().get(key);
      if (table == null || before.containsKey(key) || table.schema().equals("public") || table.schema().startsWith("pg_temp")
          || RegressSql.writesWithSchema(tokens, table.schema(), table.name())
          || !table.schema().equals(database.currentSchema()))
        continue;
      final String why = subject.misplaced(table);
      if (why != null)
        return "writes " + key + ": " + why;
    }
    return null;
  }

  private static final Set<String> NAMES_AN_OBJECT = Set.of("table_name", "table_schema", "view_name", "view_schema",
      "schema_name", "sequence_name", "sequence_schema", "foreign_table_name", "foreign_table_schema");

  /**
   * @return the object of {@code differing} that a query of {@code information_schema} is about: one that it writes as a string,
   *         or one that the answer of PostgreSQL names; {@code null} when there is none (fork issues #183 and #184)
   */
  private static String about(final List<RegressSql.Token> tokens, final RegressSubject.Answer expected,
      final Set<String> differing) {
    for (final RegressSql.Token token : tokens) {
      if (token.type() != RegressSql.Type.STRING || !token.text().startsWith("'") || token.text().length() < 2)
        continue;
      final String text = token.text().substring(1, token.text().length() - 1);
      if (differing.contains(text))
        return text;
    }
    if (expected.columns() != null)
      for (int i = 0; i < expected.columns().size(); i++)
        if (NAMES_AN_OBJECT.contains(expected.columns().get(i)))
          for (final List<Object> row : expected.rows())
            if (row.get(i) != null && differing.contains(String.valueOf(row.get(i))))
              return String.valueOf(row.get(i));
    return null;
  }

  /** How a table of the side under test differs from the reference after a statement, {@code null} when it does not. */
  private static String difference(final String key, final RegressDatabase.Table now, final RegressDatabase.Table before,
      final RegressDatabase database, final RegressSubject subject) {
    if (now == null) {
      if (before == null)
        return "it has a table " + key + " that PostgreSQL has not";
      return subject.shape(before) == null ? null : "it still has the table " + key;
    }
    final RegressSubject.Shape shape = subject.shape(now);
    if (shape == null)
      return "it has no table " + key;
    final RegressSubject.Shape expected = database.shape(now);
    if (!expected.equals(shape))
      return "table " + key + " differs in information_schema: PostgreSQL " + expected + ", got " + shape;
    final List<List<Object>> held = database.readableRows(now);
    if (held == null)
      return null; // PostgreSQL itself cannot read the table: there are no contents to compare with
    final String rows = RegressJudge.rows(held, subject.rows(now));
    return rows == null ? null : "table " + key + " differs: " + rows;
  }

  private static boolean differs(final Recorded recorded, final String sql, final RegressSubject.Answer second,
      final List<List<Object>> keys, final Map<String, String> changed) {
    // psql can put an answer of the server into a statement, an object id for one: then the text differs too
    if (recorded == null || !recorded.sql().equals(sql) || recorded.answer().failed() != second.failed())
      return true;
    if (second.failed())
      return !second.sqlState().equals(recorded.answer().sqlState());
    return RegressJudge.answers(second, recorded.answer(), keys) != null || !recorded.changed().equals(changed);
  }

  /** For each changed table what it holds now. */
  private static Map<String, String> contents(final RegressDatabase database, final Set<String> changed) {
    final Map<String, String> contents = new LinkedHashMap<>();
    for (final String key : changed) {
      final RegressDatabase.Table table = database.tables().get(key);
      contents.put(key, table == null ? "dropped" : table.fingerprint());
    }
    return contents;
  }

  private void drive(final RegressPsql psql, final RegressDatabase database, final Handler handler) {
    psql.standardStrings = database.standardStrings();
    for (RegressPsql.Step step = psql.next(); step != null; step = psql.next()) {
      if (step instanceof RegressPsql.Send send) {
        final String[] data = new String[1];
        final RegressDatabase.Executed executed = handler.statement(send, () -> {
          if (data[0] == null)
            data[0] = psql.copyData();
          return data[0];
        });
        final RegressSubject.Answer answer = executed.answer();
        psql.answered(send, answer.columns(), executed.text(), answer.sqlState());
        if (send.gexec() && executed.text() != null) {
          int number = 0;
          for (final String[] row : executed.text())
            for (final String cell : row)
              if (cell != null)
                handler.statement(psql.generated(send, cell, ++number), () -> "");
        }
      } else if (step instanceof RegressPsql.Connect connect)
        handler.connect(connect.user());
      else if (step instanceof RegressPsql.ClientCopy copy) {
        final String data = copy.data() != null ? copy.data() : clientFile(copy.file());
        if (data != null)
          handler.load(copy.sql(), data);
      }
      psql.standardStrings = database.standardStrings();
    }
  }

  /** A data file that {@code \copy} names, as the client reads it; {@code null} when the harness has none. */
  private String clientFile(final String file) {
    final String prefix = RegressServer.SOURCE_DIRECTORY + "/";
    if (!file.startsWith(prefix))
      return null;
    final Path path = regress.resolve(file.substring(prefix.length())).normalize();
    return path.startsWith(regress) && Files.isRegularFile(path) ? read(path) : null;
  }

  private RegressPsql psql(final String file) {
    return new RegressPsql(read(regress.resolve("sql").resolve(file + ".sql")),
        Map.of("PG_ABS_SRCDIR", RegressServer.SOURCE_DIRECTORY, "PG_ABS_BUILDDIR", RegressServer.BUILD_DIRECTORY, "PG_LIBDIR",
            "/usr/lib/postgresql/18/lib", "PG_DLSUFFIX", ".so"));
  }

  /** The lines of the expected output of the suite that report an error: a check of the setup, not of a verdict. */
  private long expectedErrors(final String file) {
    final Path expected = regress.resolve("expected").resolve(file + ".out");
    if (!Files.isRegularFile(expected))
      return -1;
    return read(expected).lines().filter(line -> line.startsWith("ERROR:  ")).count();
  }

  private static String read(final Path path) {
    try {
      // some files test other encodings: a byte that is no UTF-8 is replaced, not refused
      return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}

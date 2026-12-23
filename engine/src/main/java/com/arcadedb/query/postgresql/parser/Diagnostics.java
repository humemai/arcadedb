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

import com.arcadedb.exception.CommandParsingException;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLHints;
import com.arcadedb.query.postgresql.PostgreSQLSyntaxException;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.grammar.PostgreSQLParser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The positions and the messages of the two refusals of the parser: a syntax error ({@code 42601}) and a construct of
 * PostgreSQL that the subset does not cover ({@code 0A000}). Both name the line and the column, counted from 1.
 */
final class Diagnostics {
  /** What the construct matched by a rule of the parser grammar whose name starts with {@code unsupported} is called. */
  private static final Map<String, String> DESCRIPTIONS = Map.ofEntries(
      Map.entry("unsupportedExplainOption", "EXPLAIN with an option"),
      Map.entry("unsupportedIntoKind", "A temporary or unlogged table"),
      Map.entry("unsupportedLockingClause", "A locking clause (FOR UPDATE and the others)"),
      Map.entry("unsupportedGroupByQuantifier", "GROUP BY ALL and GROUP BY DISTINCT"),
      Map.entry("unsupportedSortUsing", "ORDER BY with USING"),
      Map.entry("unsupportedLimitComma", "LIMIT with two values"),
      Map.entry("unsupportedWithTies", "FETCH FIRST ... WITH TIES"),
      Map.entry("unsupportedJoinUsingAlias", "A join alias (USING ... AS name)"),
      Map.entry("unsupportedJoinAlias", "An alias on a parenthesised join"),
      Map.entry("unsupportedTablesample", "TABLESAMPLE"),
      Map.entry("unsupportedColumnAliases", "A column alias list"),
      Map.entry("unsupportedTableRef", "This form of FROM (ROWS FROM, XMLTABLE, JSON_TABLE and the like)"),
      Map.entry("unsupportedColumnDefinitions", "A column definition list of a function in FROM"),
      Map.entry("unsupportedWithWrite", "A WITH clause on INSERT, UPDATE, DELETE or MERGE"),
      Map.entry("unsupportedCteBody", "MERGE in WITH"),
      Map.entry("unsupportedCteClause", "SEARCH and CYCLE in WITH"),
      Map.entry("unsupportedInSubquery", "A subquery"),
      Map.entry("unsupportedSymmetric", "BETWEEN SYMMETRIC"),
      Map.entry("unsupportedQuantifiedComparison", "ANY, SOME or ALL with an operator that is not a comparison"),
      Map.entry("unsupportedIndirection", "A field selection or a subscript"),
      Map.entry("unsupportedRowComma", "A row constructor"),
      Map.entry("unsupportedSubscript", "A subscript"),
      Map.entry("unsupportedNamedArg", "A named argument"),
      Map.entry("unsupportedWithinGroup", "WITHIN GROUP"),
      Map.entry("unsupportedVariadic", "VARIADIC"),
      Map.entry("unsupportedSimilarEscape", "SUBSTRING with SIMILAR"),
      Map.entry("unsupportedBitString", "A bit string constant"),
      Map.entry("unsupportedSetof", "SETOF"),
      Map.entry("unsupportedCollate", "COLLATE"),
      Map.entry("unsupportedAtTimeZone", "AT LOCAL"),
      Map.entry("unsupportedStarArg", "A whole-row reference such as t.*"),
      Map.entry("unsupportedUnicodeIdent", "A Unicode escape identifier"),
      Map.entry("unsupportedTableAlias", "An alias after a subquery or a function in FROM"),
      Map.entry("unsupportedMultiAssign", "A multiple-column assignment"),
      Map.entry("unsupportedUpdateFrom", "UPDATE with FROM"),
      Map.entry("unsupportedCurrentOf", "WHERE CURRENT OF"),
      Map.entry("unsupportedTransactionMode", "A transaction mode (ISOLATION LEVEL, READ ONLY, DEFERRABLE)"),
      Map.entry("unsupportedTransactionChain", "AND CHAIN"),
      Map.entry("unsupportedTableKind", "A temporary or unlogged table"),
      Map.entry("unsupportedExplainedCreate", "CREATE"),
      Map.entry("unsupportedTableForm", "This form of CREATE TABLE (OF, PARTITION OF, or a table option)"),
      Map.entry("unsupportedTableOption",
          "A table option (INHERITS, PARTITION BY, USING, WITH, ON COMMIT or TABLESPACE)"),
      Map.entry("unsupportedExecute", "CREATE TABLE ... AS EXECUTE"),
      Map.entry("unsupportedTableElement", "LIKE in CREATE TABLE"),
      Map.entry("unsupportedColumnConstraint",
          "This column option (CHECK, a generated column, COLLATE, storage, a deferrable or unenforced constraint and the like)"),
      Map.entry("unsupportedReferenceOption", "MATCH in a foreign key"),
      Map.entry("unsupportedIdentityOption", "An identity option other than the defaults"),
      Map.entry("unsupportedTableConstraint", "This table constraint (CHECK, EXCLUDE, NOT NULL, NULLS NOT DISTINCT or USING INDEX)"),
      Map.entry("unsupportedConstraintOption", "An option of a table constraint (INCLUDE, WITH, DEFERRABLE and the like)"),
      Map.entry("unsupportedDropConcurrently", "DROP INDEX CONCURRENTLY"),
      Map.entry("unsupportedAlterAction",
          "This action of ALTER TABLE (SET, RESET, OWNER, VALIDATE, ENABLE and the like)"),
      Map.entry("unsupportedAlterTarget", "ALTER TABLE ALL IN TABLESPACE"),
      Map.entry("unsupportedIndexExpression", "An index on an expression"),
      Map.entry("unsupportedIndexElementOption",
          "This option of an index column (COLLATE, NULLS FIRST or LAST, a qualified operator class or its parameters)"),
      Map.entry("unsupportedIndexParameter", "An index parameter that is not a whole number"),
      Map.entry("unsupportedParameterNamespace", "An index parameter name with a namespace"),
      Map.entry("unsupportedIndexOption", "This clause of CREATE INDEX (INCLUDE, NULLS NOT DISTINCT or TABLESPACE)"),
      Map.entry("unsupportedSequenceKind", "A temporary or unlogged sequence"),
      Map.entry("unsupportedSequenceOption", "This option of a sequence (OWNED BY, OWNER TO, SET, LOGGED or UNLOGGED)"),
      Map.entry("unsupportedViewKind", "A temporary view"),
      Map.entry("unsupportedViewOption", "A view option (WITH (security_barrier ...) and the like)"),
      Map.entry("unsupportedViewCheckOption", "WITH CHECK OPTION"),
      Map.entry("unsupportedExtensionOption", "This option of CREATE EXTENSION (VERSION, FROM or CASCADE)"));

  private static final Set<Integer> NOT_WRITES = Set.of(PostgreSQLParser.WITH, PostgreSQLParser.VALUES, PostgreSQLParser.TABLE,
      PostgreSQLParser.LPAREN);

  private Diagnostics() {
  }

  static SourcePosition position(final Token token) {
    return new SourcePosition(token.getLine(), token.getCharPositionInLine() + 1, token.getStartIndex());
  }

  /** The error PostgreSQL reports for a token that cannot continue the statement. */
  static PostgreSQLSyntaxException syntaxError(final Token token) {
    final String what = token.getType() == Token.EOF ? "syntax error at end of input"
        : "syntax error at or near \"" + token.getText() + "\"";
    return new PostgreSQLSyntaxException(what + " (" + position(token) + ")");
  }

  /** A syntax error with a message of its own, such as PostgreSQL's zero-length delimited identifier. */
  static PostgreSQLSyntaxException syntaxError(final String message, final Token token) {
    return new PostgreSQLSyntaxException(message + " (" + position(token) + ")");
  }

  static PostgreSQLFeatureNotSupportedException notSupported(final String what, final Token token) {
    return new PostgreSQLFeatureNotSupportedException(what + " is not supported by the postgresql language (" + position(token) + ")");
  }

  /**
   * The refusal for the construct that a rule named {@code unsupported...} matched, with the hint of what to write instead (fork
   * issue #241). A form that PostgreSQL refuses too, {@code LIMIT 1, 2} and a name in backticks, is {@code 42601} as there.
   */
  static CommandParsingException refusal(final String ruleName, final ParserRuleContext marker) {
    final Token start = marker.getStart();
    if ("unsupportedLimitComma".equals(ruleName))
      return new PostgreSQLSyntaxException("LIMIT #,# syntax is not supported (" + position(start) + ")",
          "Use separate LIMIT and OFFSET clauses: LIMIT 1, 2 is LIMIT 2 OFFSET 1");
    if ("unsupportedPrefixOperator".equals(ruleName) && start.getText().contains("`"))
      return new PostgreSQLSyntaxException("syntax error at or near \"`\" (" + position(start) + ")",
          "PostgreSQL has no backticks: write a name in double quotes, as in \"name\"");
    final String what = DESCRIPTIONS.containsKey(ruleName) ? DESCRIPTIONS.get(ruleName) : words(ruleName, marker);
    final String message = what + " is not supported by the postgresql language (" + position(start) + ")";
    // an action of ALTER TABLE has the hint of the whole statement, which names what to write in sql (fork issue #230)
    if ("unsupportedStatement".equals(ruleName) || "unsupportedAlterAction".equals(ruleName)) {
      final List<String> statement = new ArrayList<>();
      ParserRuleContext whole = marker;
      while (!(whole instanceof PostgreSQLParser.StmtContext) && whole.getParent() instanceof ParserRuleContext parent)
        whole = parent;
      tokens(whole, statement);
      return new PostgreSQLFeatureNotSupportedException(message, StatementHints.of(statement, StatementHints.AS_WRITTEN),
          statement);
    }
    return new PostgreSQLFeatureNotSupportedException(message, hint(ruleName, what, start.getText().toUpperCase(Locale.ROOT)));
  }

  private static void tokens(final ParseTree tree, final List<String> tokens) {
    if (tree instanceof TerminalNode terminal) {
      if (terminal.getSymbol().getType() != Token.EOF && !";".equals(terminal.getText()))
        tokens.add(terminal.getText());
      return;
    }
    for (int i = 0; i < tree.getChildCount(); i++)
      tokens(tree.getChild(i), tokens);
  }

  /**
   * @param what  the construct as the message names it
   * @param first the first word of the construct, in upper case
   */
  private static String hint(final String ruleName, final String what, final String first) {
    // fork issue #228: foreign keys are checked at the end of each statement, so none can be deferred
    if (("unsupportedColumnConstraint".equals(ruleName) || "unsupportedConstraintOption".equals(ruleName))
        && ("DEFERRABLE".equals(first) || "INITIALLY".equals(first)))
      return "Leave " + first + " and what belongs to it out: a constraint is checked when each statement writes, so insert the"
          + " referenced row first";
    // fork issue #552: there are no typed tables
    if ("unsupportedTableForm".equals(ruleName) && "OF".equals(first))
      return "There are no typed tables: declare the columns, as in CREATE TABLE name (column type, ...), or copy them from a query"
          + " with CREATE TABLE name AS SELECT ...";
    return switch (ruleName) {
      case "unsupportedExecute" -> "Write the query itself: CREATE TABLE name AS SELECT ...";
      case "unsupportedColumnConstraint" -> "GENERATED".equals(first) ?
          "Leave GENERATED ALWAYS AS (...) out and compute the value in the queries that read it. For generated keys write"
              + " bigserial or GENERATED ALWAYS AS IDENTITY" :
          "Leave " + first + " and what belongs to it out, and check in your program what it would have checked";
      case "unsupportedTableConstraint", "unsupportedConstraintOption" ->
          "Leave " + first + " and what belongs to it out; UNIQUE (columns) and PRIMARY KEY (columns) keep values unique";
      case "unsupportedExplainOption" -> "Write EXPLAIN SELECT ... with no option: it plans the statement and runs nothing";
      case "unsupportedIntoKind" -> "Create an ordinary table, or name the query in a WITH clause";
      case "unsupportedLockingClause" -> "Leave the clause out: no row is locked. Of two transactions that change one row the later"
          + " commit fails with SQLSTATE 40001, run it again. To make writers wait for each other, take an advisory lock first,"
          + " as in SELECT pg_advisory_xact_lock(key)";
      case "unsupportedGroupByQuantifier" -> "List the columns after GROUP BY";
      case "unsupportedSortUsing" -> "Write ASC or DESC";
      case "unsupportedWithTies" -> "Write ONLY, or keep the tied rows with rank() OVER (ORDER BY ...) in a WITH query";
      case "unsupportedJoinUsingAlias", "unsupportedJoinAlias" -> "Leave the alias out and name the columns by their tables";
      case "unsupportedColumnAliases", "unsupportedTableAlias" -> "Name a query in a WITH clause, with its columns named by AS";
      case "unsupportedTableRef" -> "Write a subquery, as in FROM (SELECT ...) AS s, or a function that returns rows, as in"
          + " FROM generate_series(1, 3) AS g";
      case "unsupportedColumnDefinitions" -> "Name the columns only, as in AS t(a, b), and cast them where they are read";
      case "unsupportedWithWrite" -> "Put the write in the WITH and select from its RETURNING, as in WITH a AS (...), b AS"
          + " (INSERT INTO t SELECT ... FROM a RETURNING id) SELECT count(*) FROM b";
      case "unsupportedCteBody" -> "Write INSERT ... ON CONFLICT DO UPDATE in the WITH, or UPDATE and INSERT as two parts of it";
      case "unsupportedInSubquery" -> "Name the query in a WITH clause, or run it first and send its values as parameters";
      case "unsupportedSymmetric" -> "Write x BETWEEN low AND high with the smaller bound first";
      case "unsupportedQuantifiedComparison" -> "Write ANY or ALL after a comparison: =, <>, <, <=, > or >=";
      case "unsupportedIndirection", "unsupportedSubscript" -> "Select the whole value and read the field or element in your program";
      case "unsupportedRowComma" -> "Compare the columns one by one, as in a < $1 OR (a = $1 AND b < $2)";
      case "unsupportedWithinGroup" -> "Only percentile_cont, percentile_disc and mode take WITHIN GROUP (ORDER BY ...)";
      case "unsupportedNamedArg" -> "Pass the arguments by position; an interval is written interval '3 days'";
      case "unsupportedVariadic" -> "Pass the values one by one";
      case "unsupportedSimilarEscape" -> "Use substring(value FROM start FOR length), or match with LIKE";
      case "unsupportedUnicodeIdent" -> "Write the characters themselves";
      case "unsupportedCollate" -> "Leave COLLATE out: text compares as in the C collation";
      case "unsupportedAtTimeZone" -> "Write AT TIME ZONE with the name of the zone, as in AT TIME ZONE 'UTC'";
      case "unsupportedStarArg" -> "Name the columns one by one";
      case "unsupportedMultiAssign" -> "Assign one column at a time";
      case "unsupportedUpdateFrom" -> "Put the condition in WHERE with a subquery, as in"
          + " WHERE id IN (SELECT ...)";
      case "unsupportedCurrentOf" -> "Name the row in WHERE by its key";
      case "unsupportedTransactionMode" -> "Send BEGIN with no mode";
      case "unsupportedTransactionChain" -> "Send COMMIT, then BEGIN";
      case "unsupportedTableKind" -> "Create an ordinary table, or name the query in a WITH clause";
      case "unsupportedExplainedCreate" -> "Run the CREATE statement without EXPLAIN";
      case "unsupportedTableForm" -> "Write CREATE TABLE name (column type, ...), or CREATE TABLE name AS SELECT ... to take the columns from"
          + " a query";
      case "unsupportedTableOption", "unsupportedIndexOption", "unsupportedDropConcurrently",
          "unsupportedReferenceOption", "unsupportedParameterNamespace" -> "Leave the clause out";
      case "unsupportedSequenceKind" -> "Create an ordinary sequence: CREATE SEQUENCE name, and drop it when you are done";
      case "unsupportedSequenceOption" -> "Leave the option out: a sequence is not owned by a column here, and has no owner, schema or"
          + " logging to set; RENAME TO and the value options (INCREMENT, MINVALUE, MAXVALUE, START, RESTART, CACHE, CYCLE) run";
      case "unsupportedViewKind" -> "Create an ordinary view: CREATE VIEW name AS SELECT ..., and drop it when you are done";
      case "unsupportedViewOption", "unsupportedViewCheckOption" -> "Leave the option out: a view has no options, and it is read only";
      case "unsupportedExtensionOption" -> "Leave the option out: write CREATE EXTENSION IF NOT EXISTS name";
      case "unsupportedTableElement" -> "Write the columns out";
      case "unsupportedIdentityOption" -> "Leave the options out: the values start at 1 and increase by 1";
      case "unsupportedIndexExpression" -> "Store the computed value in a column of its own and index that column, or leave the"
          + " index out: a query over the expression then reads every row";
      case "unsupportedIndexElementOption" -> "Name the column with ASC or DESC only, and its operator class for a vector index;"
          + " ORDER BY in the query still sorts as it says";
      case "unsupportedIndexParameter" -> "Give a whole number";
      case "unsupportedInsertSource" -> "Write INSERT INTO name (columns) VALUES (...) or INSERT INTO name (columns) SELECT ...";
      default -> hintOfWords(what);
    };
  }

  /** The hint of a construct that the message names by its own words. */
  private static String hintOfWords(final String what) {
    if (what.startsWith("NATURAL"))
      return "Write JOIN ... ON, or JOIN ... USING (columns)";
    if (what.endsWith("SIMILAR TO"))
      return "Use LIKE or ILIKE";
    if ("A subquery".equals(what) || "A parenthesised query".equals(what))
      return "Name the query in a WITH clause and read it by that name";
    return switch (what.split(" ")[0]) {
      case "IS" -> "Write a comparison, as in x = true, or coalesce(x, false)";
      case "TABLE" -> "Write SELECT * FROM name";
      case "SYSTEM_USER" -> PostgreSQLHints.NO_WAY + ": write current_user for the user of the connection";
      default -> PostgreSQLHints.NO_WAY;
    };
  }

  /** The words of the construct as written, in upper case: {@code RIGHT OUTER JOIN}, {@code IS NOT DISTINCT FROM}. */
  private static String words(final String ruleName, final ParserRuleContext marker) {
    final List<String> words = new ArrayList<>();
    if ("unsupportedPrimary".equals(ruleName) && marker.getStart().getType() == PostgreSQLParser.LPAREN)
      return "A subquery";
    if (("unsupportedStatement".equals(ruleName) || "unsupportedInsertSource".equals(ruleName))
        && marker.getStart().getType() == PostgreSQLParser.LPAREN)
      return "A parenthesised query";
    collect(marker, words);
    if (words.isEmpty())
      return "A construct of PostgreSQL";
    final String joined = String.join(" ", words);
    return "unsupportedJoinKind".equals(ruleName) ? joined + " JOIN" : joined;
  }

  /** Adds the words from the start of the construct up to the first token that is not a word; @return false once it stopped. */
  private static boolean collect(final ParseTree tree, final List<String> words) {
    if (tree instanceof TerminalNode terminal) {
      final String text = terminal.getText();
      if (text.isEmpty() || !Character.isLetter(text.charAt(0)))
        return false;
      words.add(text.toUpperCase(Locale.ROOT));
      return true;
    }
    for (int i = 0; i < tree.getChildCount(); i++)
      if (!collect(tree.getChild(i), words))
        return false;
    return true;
  }
}

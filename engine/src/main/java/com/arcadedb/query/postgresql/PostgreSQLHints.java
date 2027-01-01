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

import java.util.ArrayList;
import java.util.List;

/**
 * The hint of a refusal ({@code 0A000}) that the planner or the evaluator raises (fork issue #241): what to write instead, or,
 * starting with {@link #NO_WAY}, that there is no way yet. The parser knows the construct it refuses and gives the hint itself.
 * <p>
 * A hint is found by a part of the message, the first rule that matches wins. A hint that names a statement of another language
 * ends with it, from its {@code {sql}} or {@code {opencypher}} marker on.
 */
public final class PostgreSQLHints {
  /** How the hint of a refusal with no way out starts. */
  public static final String NO_WAY = "There is no way to write this in the postgresql language yet";

  private static final String IN_THE_PROGRAM = NO_WAY + ": select the values and compute the result in your program";
  private static final String SQL_WRITES     = "Write this value with an INSERT or UPDATE in the sql language";

  private record Rule(String part, String hint) {
  }

  /** The way out of {@code CURRENT_TIME}, which returns a {@code time with time zone}, a type that the language does not have. */
  private static final String TIME_OF_DAY = "CURRENT_TIME has a time zone, which the language has no type for: write LOCALTIME for the"
      + " time of day, or CURRENT_TIMESTAMP for the instant";

  private static final List<Rule> RULES = new ArrayList<>();

  private static void rule(final String part, final String hint) {
    RULES.add(new Rule(part, hint));
  }

  static {
    // statements and clauses
    rule("inside a transaction block", "Send ROLLBACK if a block is open, then send the statement on its own, in autocommit:"
        + " psycopg autocommit=True, SQLAlchemy isolation_level=\"AUTOCOMMIT\"");
    rule("An empty statement", "Leave it out");
    rule("A ? parameter", "Write $1, $2 and so on");
    rule("A set operation or a WITH in the source", "Run the query first and insert its rows with INSERT ... VALUES");
    rule("ON CONFLICT ON CONSTRAINT", "Name the columns of the key instead, as in ON CONFLICT (column)");
    rule("An index predicate in the target", "Leave the WHERE of the ON CONFLICT target out");
    rule("An expression in the target", "Name the columns of a unique index");
    rule("A locking clause", "Lock the rows of tables with a SELECT of its own, as in SELECT ... FROM t WHERE ... FOR UPDATE, in a query of"
        + " the WITH of the statement, or in UPDATE t SET ... WHERE id IN (SELECT id FROM t ... FOR UPDATE), and read the rest in another"
        + " statement of the transaction");
    rule("A multiple-column assignment", "Assign one column at a time");
    rule("RETURNING of MERGE", "Read the rows with a SELECT before or after the MERGE, or use INSERT ... ON CONFLICT ... RETURNING");
    rule("A cross-database", "Leave the database name out: a connection reads one database");
    rule("A VALUES list of more than", "Send the rows in several statements");
    rule("A select list with no item", "Name a column, or write SELECT 1");
    rule("beside another function that returns rows in a select list", "Write one of them in FROM, as in SELECT t.id, v FROM t, unnest(t.tags) AS v");
    rule("A row constructor", "Compare two rows with =, <>, <, <=, >, >= or IN with a list of rows, or write the columns one by one");
    rule("A row comparison with", "Run the subquery or the function first and send its value as a parameter");
    rule("rows after IN", "Send the rows in several statements");
    rule("A Unicode escape", "Write the characters themselves");
    rule("A subquery is not supported in this clause", "Run the subquery first and send its values as parameters, or join its table");
    rule("A correlated subquery", "Join the table instead, or run the inner query first and send its values as parameters");
    rule("A correlated EXISTS with an aggregate",
        "Compute the aggregate in a WITH query that groups by the compared column, and join it");
    rule("A correlated EXISTS with GROUP BY", "Leave GROUP BY, HAVING, LIMIT and OFFSET out of the EXISTS");
    rule("of the query around an EXISTS", "Join the table instead of reading its column from inside the EXISTS");
    rule("An aggregate over columns of the outer query", "Compute the aggregate in the outer query and compare with its result");
    rule("ORDER BY clause: only result column names", "Order by a result column name, or select the expression as a column");
    rule("ORDER BY a value of type jsonb", "Order by a value taken from it, as in ORDER BY (value->>'a')::numeric");
    rule("ORDER BY a value of type", NO_WAY + ": sort the rows in your program");
    rule("has no type for the value of parameter", "Send the value as text");
    rule("GROUP BY a position at or after a * item", "Name the columns after GROUP BY");
    rule("A window function in a query with GROUP BY", "Aggregate in a WITH query and apply the window function to its rows");
    rule("DISTINCT is not implemented for window functions", "Count the distinct values in a WITH query with GROUP BY and join it");
    rule("The window function", IN_THE_PROGRAM);
    rule("FULL JOIN", "Join on an equality of two columns of one type");
    // writes
    rule("ON CONFLICT on the lightweight edge table", "Select the row first, then UPDATE it or INSERT a new one");
    rule("of the edge table", "Use a plain UPDATE of the ends, which moves the edge, or delete the row and insert it again");
    rule("UPDATE ... FROM on the edge table", "Delete the rows and insert them again");
    rule("RETURNING with UPDATE ... FROM", "Leave RETURNING out and SELECT the rows after the UPDATE");
    // fork issue #924
    rule("COLLATE", "Leave COLLATE out: text compares as in the C collation");
    rule("UPDATE ... FROM needs the record id column", "Run one UPDATE for each row, with the values as parameters");
    rule("DELETE ... USING needs the record id column", "Delete with WHERE id IN (SELECT ...) on the key of the table");
    rule("is lightweight: its edges have no record", "Write it in the sql or openCypher language");
    rule("This value cannot be written to the column", SQL_WRITES);
    // CREATE TABLE
    rule("A table with no column", "Declare at least one column");
    rule("A key over a column of type", "Declare the key over a column of a type such as text, bigint or date");
    rule("A table in the schema", "Leave the schema out, or write public");
    rule("An index on a table of the schema", "Leave the schema out, or write public");
    rule("A column name that starts with @", "Choose a name that does not start with @");
    rule("A foreign key other than the two ends",
        "Refer to a primary key or a unique column of the table, which is checked, or declare a link table with the columns"
            + " source_id and target_id, each NOT NULL with the type of the key it refers to, such as bigint NOT NULL REFERENCES"
            + " table (id), or text NOT NULL REFERENCES table (rid) ON DELETE CASCADE");
    rule("A foreign key between columns of the types", "Give the referring column the type of the column it refers to");
    rule("A foreign key over several columns", "Declare one foreign key for source_id and one for target_id");
    rule("A foreign key to a column of type", "Refer to a unique column of a type such as bigint, text or date");
    rule("The referential action SET DEFAULT", "Write ON DELETE SET NULL or CASCADE");
    rule("A column list after SET NULL", "Leave the column list out: SET NULL sets every referring column");
    rule("A precision under 6 on a column of type timestamptz", "Write timestamptz(3), which keeps milliseconds, timestamptz(0),"
        + " which keeps seconds, or timestamptz, which keeps microseconds, and round the value where you write it,"
        + " as in now()::timestamptz(2)");
    rule("A precision under 6 on a column of type timestamp[]", "Write timestamp[] or timestamp(6)[], which keep microseconds,"
        + " and round each value where you write it");
    rule("A precision under 6 on a column", "Write timestamp(3), which keeps milliseconds, timestamp(0), which keeps seconds, or"
        + " timestamp, which keeps microseconds, and round the value where you write it, as in now()::timestamp(2)");
    rule("A type modifier on a column", "Leave the modifier out: declare text or numeric, whose length and precision are not checked");
    rule("A column of type timestamptz[]", "Declare timestamp[] and keep its times in UTC");
    rule("A column of type uuid", "Declare the column text and send the UUID as text");
    rule("A table named", "Choose another name");
    rule("A CHECK that reads an end of a link table", "Check a column of the table, not source_id or target_id");
    rule("A CHECK with the name", "Give the CHECK a name that no key of the table has");
    rule("A column of type", "Declare one of boolean, smallint, integer, bigint, serial, bigserial, real, double precision,"
        + " numeric, text, bytea, date, time, interval, timestamp, timestamptz, json, jsonb or vector(n)");
    rule("DEFAULT", "Write a constant as the DEFAULT, or leave it out and give the value in each INSERT");
    // CREATE INDEX
    rule("The index method", "Leave USING out for an ordinary index, or write USING hnsw for a vector column");
    rule("An index that names a column twice", "Name each column once");
    rule("A parameter of a tree index", "Leave the WITH clause out");
    rule("An operator class of a tree index", "Leave the operator class out");
    rule("A unique index over an end of an edge", "Declare UNIQUE (source_id, target_id) in CREATE TABLE, or leave UNIQUE out");
    rule("An index over a column of type", NO_WAY + ": index a column of another type");
    rule("A unique index over columns that have an index",
        "On a table of CREATE TABLE, ALTER TABLE name ADD CONSTRAINT name_key UNIQUE (column) takes the place of that index; else drop that index first");
    rule("A unique hnsw index", "Leave UNIQUE out");
    rule("A time series type is read only", "Write samples with the sql language (INSERT INTO name SET ...) or the line protocol; the postgresql language reads them");
    rule("A WHERE clause of an hnsw index", "Leave the WHERE clause out and filter in the query that searches the index");
    rule("A parameter of a gin index", "Leave the WITH clause out");
    rule("A gin index over a column of type", "Index a jsonb column with gin, or store the values as jsonb");
    rule("An hnsw index over several columns", "Create one index for each vector column");
    rule("An hnsw index over a column that is not a vector", "Index a column of type vector(n), or leave USING hnsw out");
    rule("An hnsw index over a column without", "Declare the column vector(n) in CREATE TABLE");
    rule("A second index over the column", "Keep the index that the column has: one column has one index here");
    rule("The operator class", "Write vector_l2_ops, vector_cosine_ops or vector_ip_ops");
    rule("The index parameter", "Leave the parameter out");
    // time
    rule("before the year 1", "Use a year from 1 to 9999");
    rule("unit \"", "A date has no time of day: read that field from a timestamp");
    rule("An infinite interval", NO_WAY + ": use a finite interval");
    rule("A fractional number of", "Write whole numbers, with a smaller unit for the fraction");
    rule("form of an interval", "Write the interval as text such as '1 year 2 months 3 days 04:05:06'");
    rule("The type interval", "Name one field, as in interval '1 day'");
    rule("This form of a time", "Write the time as 10:11:12, with a fraction after the seconds if needed");
    rule("The time 24:00:00", "Write a time before 24:00:00, or 23:59:59.999999");
    rule("A time that rounds to 24:00:00", "Write a time before 24:00:00, or a precision that keeps it before");
    rule("This form of a", "Write the value in ISO 8601 form, such as 2026-11-27 or 2026-11-27 12:00:00");
    // operators, functions and types
    // the session functions outside a connection, and the refusals of the evaluator (fork issue #264)
    rule("has no value here: the statement runs without a user",
        "Run the statement over a connection of the PostgreSQL protocol (psql or a driver), which has a user");
    rule("current_setting has no value here",
        "Run the statement over a connection of the PostgreSQL protocol (psql or a driver), which holds the settings");
    rule("A cast of an integer to bytea", "Write the bytes in hex and decode them: decode(lpad(to_hex(x), 8, '0'), 'hex') for an integer,"
        + " with 4 digits for a smallint and 16 for a bigint");
    rule("A regclass of a name with a database", "Leave the database out: write 'schema.table' or 'table'");
    rule("A regclass of a relation of PostgreSQL's catalog", "Read the relation from pg_class, as in SELECT relname FROM pg_class");
    rule("the language has no OIDs", "Write the name of the relation as text, as in 'person'::regclass");
    rule("A whole row of", "Name the columns instead, as in jsonb_build_object('a', t.a, 'b', t.b)");
    rule("ANY and ALL over an array of", "Use an array of booleans, numbers, text, uuids, dates or timestamps");
    rule("ARRAY(SELECT ...) of a value of type",
        "Cast the value to text, as in ARRAY(SELECT j::text FROM js), or aggregate it with jsonb_agg(j)");
    rule("An element of a bound array",
        "Bind the elements as booleans, numbers, text, dates or timestamps, or send the array as text, such as '{1,2}'");
    rule("The element type of this array is not known", "Cast the array, as in x::text[]");
    rule("GREATEST and LEAST of jsonb", "Take a value out of it, as in GREATEST((j->>'a')::numeric, 5)");
    rule("GREATEST and LEAST of vector", "Compare distances, as in GREATEST(e <-> '[1,2,3]', e <-> '[3,2,1]')");
    rule("GREATEST and LEAST of bytea", "Compare the hex text, which orders as the bytes do: GREATEST(encode(a, 'hex'), encode(b, 'hex'))");
    rule("nests more than", "Send the value as text");
    rule("A json value of a value of type", "Cast the value to text, as in json_build_object('id', id, 'e', e::text)");
    rule("A jsonb value of a value of type", "Cast the value to text, as in jsonb_build_object('id', id, 'e', e::text)");
    rule("A step of generate_series with both", "Write a step of one sign, as in interval '1 day'");
    rule("belong to an aggregate, and", "Leave DISTINCT, *, ORDER BY and FILTER out of the call, and order the rows with ORDER BY after FROM");
    rule("The regular expression flag", "Use the flags g, i and c only, and write the pattern without the flag: no white space or comments"
        + " for x, [^\\n] in place of a dot for n, and a backslash before each special character for q");
    rule("The regular expression form", "Write the pattern without it, as ~* in place of (?i) and [[:alpha:]] in place of \\p{L},"
        + " or match with LIKE or ILIKE");
    rule("of to_char has no value for", "Write OF for the offset from UTC");
    rule("of to_char of a number is not supported", "Write the number with 9, 0, D, G, S or MI, and other text in double quotes,"
        + " as in to_char(12, '99')");
    rule("SELECT * beside unnest", "Name the table, as in SELECT ar.*, unnest(tags) FROM ar");
    rule("unnest in the select list of a query with",
        "Write unnest in FROM, as in SELECT tag, count(*) FROM ar, unnest(ar.tags) AS tag GROUP BY tag");
    rule("A correlated EXISTS with DISTINCT ON", "Leave DISTINCT ON out: it does not change whether the EXISTS finds a row");
    rule("string_agg over bytea", "Aggregate the hex text, as in string_agg(encode(b, 'hex'), ',')");
    rule("CURRENT_TIME is not supported", TIME_OF_DAY);
    rule("not supported for type jsonb", "Compare a value taken from it, as in (value->>'a')::numeric > 5");
    for (final String match : new String[] { "~", "~*", "!~", "!~*" })
      rule("The operator " + match + " is not supported", "Match with LIKE or ILIKE");
    rule("The operator", IN_THE_PROGRAM);
    rule("The aggregate function", NO_WAY + ": select the rows and aggregate them in your program");
    rule("The function", IN_THE_PROGRAM);
    rule("Comparing values of type", NO_WAY + ": compare the values in your program");
    rule("The text form of a value of type", IN_THE_PROGRAM);
    rule("A value of type enum cannot be written as a literal", "Write the constant with its type, as in 'ok'::mood");
    rule("cannot be written as a literal", "Send the value as a parameter");
    rule("NaN and Infinity", "Use double precision for NaN and Infinity");
    rule("of an infinite timestamp is an infinite interval", "Test isfinite() first, or subtract finite values");
    rule("is an infinite number, which is not supported as numeric", "Use date_part, which answers double precision, or test"
        + " isfinite() first");
    rule("numeric ^ numeric", "Cast to double precision, as in x::double precision ^ y");
    rule("A type modifier has to be", "Write the modifier as a number");
    rule("An array of more than one dimension", "Use one dimension, or store the value as jsonb");
    rule("An array literal with explicit bounds", "Write the elements only, as in '{1,2}'");
    rule("An array of", "Use an array of booleans, numbers, text, bytea, dates or timestamps, or store the value as jsonb");
    rule("The type uuid", "Use text for a UUID");
    rule("The type", "Use one of boolean, smallint, integer, bigint, real, double precision, numeric, text, bytea, date,"
        + " timestamp, timestamptz, jsonb or vector");
    rule("vector", "Give the vector as text of numbers, such as '[1,2,3]'");
  }

  private PostgreSQLHints() {
  }

  /** @return the hint of the refusal worded {@code message}, never {@code null} */
  public static String of(final String message) {
    if (message != null)
      for (final Rule rule : RULES)
        if (message.contains(rule.part()))
          return rule.hint();
    return NO_WAY;
  }
}

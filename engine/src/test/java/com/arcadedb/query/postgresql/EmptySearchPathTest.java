package com.arcadedb.query.postgresql;

import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A {@code search_path} that leaves out {@code public} finds no name without a schema, and the names with one stay (fork issue
 * #720). Each expected SQLSTATE is what PostgreSQL 18 answers.
 */
class EmptySearchPathTest extends TestHelper {
  private String path = "public";

  @AfterEach
  void forgetSession() {
    SessionSettings.clear();
  }

  @Test
  void onlyNamesWithASchemaAreFound() {
    run("CREATE TABLE t (a int)");
    run("CREATE VIEW v AS SELECT a FROM t");
    run("CREATE SEQUENCE s");
    run("INSERT INTO t VALUES (1)");
    SessionSettings.set(name -> "search_path".equals(name) ? path : null);
    assertThat(rows("SELECT a FROM t")).isEqualTo(1);

    path = "\"\"";
    assertThat(rows("SELECT 1")).isEqualTo(1);
    assertThat(rows("SELECT a FROM public.t")).isEqualTo(1);
    assertThat(rows("SELECT a FROM public.v")).isEqualTo(1);
    assertThat(rows("WITH t AS (SELECT 2 AS a) SELECT a FROM t")).isEqualTo(1);
    assertThat(rows("WITH RECURSIVE r AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM r WHERE n < 2) SELECT n FROM r")).isEqualTo(2);

    final List<String> wrong = new ArrayList<>();
    for (final String statement : List.of("SELECT a FROM t", "SELECT a FROM public.t WHERE a IN (SELECT a FROM t)",
        "INSERT INTO t VALUES (2)", "WITH t AS (SELECT 2) INSERT INTO t VALUES (2)", "UPDATE t SET a = 2", "DELETE FROM t",
        "DROP TABLE t", "ALTER TABLE t ADD b int", "CREATE INDEX ON t (a)", "TRUNCATE t",
        "CREATE TABLE public.u (a int REFERENCES t)"))
      check(wrong, statement, "42P01");
    for (final String statement : List.of("CREATE TABLE u (a int)", "CREATE TABLE IF NOT EXISTS t (a int)",
        "CREATE VIEW w AS SELECT 1", "CREATE SEQUENCE q", "CREATE TYPE e AS ENUM ('a')", "CREATE TABLE u AS SELECT 1"))
      check(wrong, statement, "3F000");
    for (final String statement : List.of("DROP INDEX i", "DROP TYPE e", "ALTER TYPE e ADD VALUE 'x'"))
      check(wrong, statement, "42704");
    for (final String statement : List.of("DROP VIEW v", "DROP SEQUENCE s", "ALTER SEQUENCE s RESTART", "EXPLAIN SELECT a FROM t",
        "DECLARE c CURSOR FOR SELECT a FROM t", "VACUUM t", "ANALYZE t", "DROP TABLE t, public.t", "COMMENT ON TABLE t IS 'x'",
        "COMMENT ON COLUMN t.a IS 'x'", "COMMENT ON VIEW v IS 'x'", "COMMENT ON INDEX i IS 'x'"))
      check(wrong, statement, "42P01");
    check(wrong, "PREPARE p AS SELECT a FROM public.t", "0A000");
    for (final String statement : List.of("COMMENT ON TABLE public.t IS 'x'", "COMMENT ON COLUMN public.t.a IS 'x'", "COMMENT ON VIEW public.v IS 'x'"))
      check(wrong, statement, "00000");
    // what IF EXISTS does not find is skipped
    for (final String statement : List.of("DROP TABLE IF EXISTS t", "DROP VIEW IF EXISTS v", "DROP SEQUENCE IF EXISTS s",
        "DROP TYPE IF EXISTS e", "DROP INDEX IF EXISTS i", "ALTER TABLE IF EXISTS t ADD COLUMN c int",
        "ALTER SEQUENCE IF EXISTS s RESTART"))
      check(wrong, statement, "00000");
    assertThat(wrong).isEmpty();
    assertThat(rows("SELECT * FROM public.v")).isEqualTo(1);
    assertThat(rows("SELECT nextval('public.s')")).isEqualTo(1);

    run("CREATE TABLE public.u (a int)");
    run("INSERT INTO public.u VALUES (1)");
    path = "other";
    check(wrong, "SELECT a FROM u", "42P01");
    assertThat(wrong).isEmpty();
    assertThat(rows("SELECT a FROM public.u")).isEqualTo(1);
    path = "\"$user\", public";
    assertThat(rows("SELECT a FROM t")).isEqualTo(1);
  }

  @Test
  void whatWasMadeStillWorks() {
    run("CREATE TABLE author (id serial PRIMARY KEY, name text)");
    run("CREATE TABLE book (id serial PRIMARY KEY, author_id int REFERENCES author, pages int CHECK (pages > 0))");
    run("CREATE VIEW titles AS SELECT a.name, b.pages FROM author a JOIN book b ON b.author_id = a.id");
    SessionSettings.set(name -> "search_path".equals(name) ? path : null);
    path = "\"\"";
    run("INSERT INTO public.author (name) VALUES ('Ann'), ('Bo')");
    run("INSERT INTO public.book (author_id, pages) VALUES (1, 10)");
    assertThat(rows("SELECT * FROM public.titles")).isEqualTo(1);
    final List<String> wrong = new ArrayList<>();
    check(wrong, "INSERT INTO public.book (author_id, pages) VALUES (1, -1)", "23514");
    check(wrong, "INSERT INTO public.book (author_id, pages) VALUES (9, 1)", "23503");
    check(wrong, "DELETE FROM public.author WHERE id = 1", "23503");
    assertThat(wrong).isEmpty();
    run("DELETE FROM public.book WHERE id = 1");
    run("DELETE FROM public.author WHERE id = 1");
    assertThat(rows("SELECT * FROM public.author")).isEqualTo(1);
  }

  /** A name inside a string is looked up under the path too, as the cast to regclass of PostgreSQL does. */
  @Test
  void namesInStrings() {
    run("CREATE TABLE t (id serial, a int)");
    run("CREATE SEQUENCE s");
    run("CREATE VIEW reg AS SELECT 't'::regclass AS c, nextval('s') AS n");
    SessionSettings.set(name -> "search_path".equals(name) ? path : null);
    path = "\"\"";
    final List<String> wrong = new ArrayList<>();
    for (final String statement : List.of("SELECT nextval('s')", "SELECT setval('s', 5)", "SELECT currval('s')",
        "SELECT pg_get_serial_sequence('t', 'id')", "SELECT 't'::regclass", "SELECT 't_id_seq'::regclass",
        // a view looks its strings up as it is made, so it is not made (fork issue #840)
        "CREATE VIEW public.late AS SELECT nextval('s') AS n", "CREATE VIEW public.late AS SELECT 't'::regclass AS c"))
      check(wrong, statement, "42P01");
    assertThat(wrong).isEmpty();
    assertThat(value("SELECT to_regclass('t') AS v")).isNull();
    assertThat(value("SELECT to_regclass('public.t') AS v")).isNotNull();
    assertThat(value("SELECT nextval('public.s') AS v")).isEqualTo(1L);
    assertThat(value("SELECT pg_get_serial_sequence('public.t', 'id') AS v")).isEqualTo("public.t_id_seq");
    // what a view named when it was made stays
    assertThat(value("SELECT n AS v FROM public.reg")).isEqualTo(2L);
    // PostgreSQL prints a relation that the path does not find with its schema
    assertThat(value("SELECT c AS v FROM public.reg")).isEqualTo("public.t");
    run("INSERT INTO public.t (a) VALUES (1)");
    run("CREATE VIEW public.late AS SELECT nextval('public.s') AS n, 'public.t'::regclass AS c");
    // pg_get_serial_sequence takes texts, which it looks up as it runs
    run("CREATE VIEW public.serials AS SELECT pg_get_serial_sequence('t', 'id') AS s");
    // digits are an OID, not a name
    run("CREATE VIEW public.numbered AS SELECT '12345'::regclass AS c");
    // a replica still leaves the leader no name to look up under a path of its own
    assertThatThrownBy(() -> ((DatabaseInternal) database).getQueryEngine("postgresql")
        .forwardsToLeader("CREATE VIEW public.other AS SELECT 'public.t'::regclass AS c"))
        .isInstanceOf(PostgreSQLFeatureNotSupportedException.class);
  }

  /** An enum type is of the schema of the tables, a built-in type is not. */
  @Test
  void enumTypesWithoutSchema() {
    run("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    SessionSettings.set(name -> "search_path".equals(name) ? path : null);
    path = "\"\"";
    final List<String> wrong = new ArrayList<>();
    for (final String statement : List.of("SELECT 'sad'::mood", "SELECT CAST('sad' AS mood)", "SELECT mood 'sad'",
        "CREATE TABLE public.m (m mood)", "CREATE TABLE public.m (m mood[])"))
      check(wrong, statement, "42704");
    assertThat(wrong).isEmpty();
    assertThat(rows("SELECT 'sad'::public.mood, '1'::int, 'a'::text")).isEqualTo(1);
    run("CREATE TABLE public.m (m public.mood)");
  }

  /** A relation of the client that starts with pg_ is no relation of pg_catalog. */
  @Test
  void ownRelationsThatStartWithPg() {
    run("CREATE VIEW pg_v AS SELECT 1 AS a");
    run("CREATE SEQUENCE pg_s");
    SessionSettings.set(name -> "search_path".equals(name) ? path : null);
    path = "\"\"";
    final List<String> wrong = new ArrayList<>();
    for (final String statement : List.of("SELECT a FROM pg_v", "SELECT nextval('pg_s')", "ALTER SEQUENCE pg_s RESTART",
        "SELECT 'pg_s'::regclass"))
      check(wrong, statement, "42P01");
    assertThat(wrong).isEmpty();
    assertThat(value("SELECT to_regclass('pg_s') AS v")).isNull();
  }

  /** What IF EXISTS skips is skipped with its actions; a replica does not send it to the leader, which would find it. */
  @Test
  void skippedByIfExists() {
    run("CREATE TABLE t (a int)");
    run("CREATE TABLE u (a int)");
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) database.getQueryEngine("postgresql");
    assertThat(engine.forwardsToLeader("DROP TABLE IF EXISTS t")).isTrue();
    assertThat(engine.forwardsToLeader("INSERT INTO t VALUES (current_schema(), 'public.t'::regclass, nextval($1))")).isTrue();
    SessionSettings.set(name -> "search_path".equals(name) ? path : null);
    path = "\"\"";
    run("ALTER TABLE IF EXISTS t ADD FOREIGN KEY (a) REFERENCES u");
    for (final String statement : List.of("DROP TABLE IF EXISTS t", "DROP TABLE IF EXISTS t, u",
        "ALTER TABLE IF EXISTS t ADD COLUMN c int", "ALTER SEQUENCE IF EXISTS s RESTART"))
      assertThat(engine.forwardsToLeader(statement)).as(statement).isFalse();
    for (final String statement : List.of("DROP TABLE IF EXISTS public.t", "ALTER TABLE IF EXISTS public.t ADD COLUMN c int",
        "INSERT INTO public.t VALUES (1)", "INSERT INTO public.t VALUES (nextval('public.s'))",
        "SELECT setval(pg_get_serial_sequence('public.t', 'a'), 2)", "INSERT INTO public.t VALUES (nextval('public.s'::regclass))"))
      assertThat(engine.forwardsToLeader(statement)).as(statement).isTrue();
    final List<String> wrong = new ArrayList<>();
    check(wrong, () -> engine.forwardsToLeader("DROP TABLE IF EXISTS t, public.u"), "DROP TABLE IF EXISTS t, public.u", "0A000");
    for (final String statement : List.of("INSERT INTO public.t VALUES (nextval('s'))",
        "DELETE FROM public.t WHERE to_regclass('t') IS NULL", "INSERT INTO public.t SELECT 1 WHERE 't'::regclass IS NULL",
        "INSERT INTO public.log VALUES (current_schema(), 'x')", "INSERT INTO public.log VALUES (current_schema, 'x')",
        "INSERT INTO public.log VALUES (current_schemas(true), 'x')",
        "INSERT INTO public.log VALUES ('x', 'public.t'::regclass::text)",
        "INSERT INTO public.log VALUES ('x', to_regclass('public.t'))", "INSERT INTO public.t VALUES (nextval($1))",
        "INSERT INTO public.t VALUES (to_regclass($1))", "SELECT setval($1, 5)"))
      check(wrong, () -> engine.forwardsToLeader(statement), statement, "0A000");
    assertThat(wrong).isEmpty();
    assertThatThrownBy(() -> engine.forwardsToLeader("SELECT setval($1, 5)")).hasMessageContaining(
        "not written in it with its schema");
  }

  @Test
  void aSkippedAlterNamesWhatItSkipped() {
    SessionSettings.set(name -> "search_path".equals(name) ? path : null);
    path = "\"\"";
    assertThat(answered("ALTER TABLE IF EXISTS gone ADD COLUMN c int")).contains("ALTER TABLE gone: no such table");
    assertThat(answered("ALTER SEQUENCE IF EXISTS s RESTART")).contains("ALTER SEQUENCE s: no such sequence");
  }

  private String answered(final String statement) {
    try (final ResultSet result = database.command("postgresql", statement)) {
      return result.getExecutionPlan().orElseThrow().prettyPrint(0, 2);
    }
  }

  private Object value(final String query) {
    try (final ResultSet result = database.command("postgresql", query)) {
      return result.next().getProperty("v");
    }
  }

  private void check(final List<String> wrong, final String statement, final String state) {
    check(wrong, () -> run(statement), statement, state);
  }

  private void check(final List<String> wrong, final Runnable action, final String statement, final String state) {
    String actual = "00000";
    try {
      action.run();
    } catch (final RuntimeException e) {
      if (e instanceof PostgreSQLCatalogException catalog)
        actual = catalog.getSqlState();
      else if (e instanceof PostgreSQLEvaluationException evaluation)
        actual = evaluation.getSqlState();
      else if (e instanceof PostgreSQLFeatureNotSupportedException)
        actual = "0A000";
      else
        actual = e.getClass().getSimpleName() + " " + e.getMessage();
    }
    if (!actual.startsWith(state))
      wrong.add(statement + ": " + actual);
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private int rows(final String query) {
    int count = 0;
    try (final ResultSet result = database.command("postgresql", query)) {
      for (; result.hasNext(); result.next())
        count++;
    }
    return count;
  }
}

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
package com.arcadedb.postgres;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.log.LogManager;
import com.arcadedb.postgres.PostgresCatalogExpression.ArgumentKind;
import com.arcadedb.postgres.PostgresCatalogSyntax.FromEntry;
import com.arcadedb.postgres.PostgresCatalogSyntax.Join;
import com.arcadedb.postgres.PostgresCatalogSyntax.SetOperation;
import com.arcadedb.postgres.PostgresCatalogSyntax.Statement;
import com.arcadedb.query.postgresql.catalog.CatalogOids;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.eval.ObjectText;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.sql.executor.BasicCommandContext;
import com.arcadedb.query.sql.executor.WorkGuard;
import com.arcadedb.query.postgresql.plan.CheckClause;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedDatabaseException;
import com.arcadedb.query.postgresql.catalog.ArrayTypeNames;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.catalog.RelationSizes;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.eval.RegClass;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.query.sql.parser.FromItem;
import com.arcadedb.query.sql.parser.SelectStatement;
import com.arcadedb.schema.ContinuousAggregate;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.MaterializedView;
import com.arcadedb.schema.MaterializedViewStatus;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.TypeHierarchy;
import com.arcadedb.schema.TypeModifier;
import com.arcadedb.security.SecurityHelper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.arcadedb.postgres.PostgresCatalogRowSets.aggregateOf;
import static com.arcadedb.postgres.PostgresCatalogRowSets.combine;
import static com.arcadedb.postgres.PostgresCatalogRowSets.compareValues;
import static com.arcadedb.postgres.PostgresCatalogSyntax.MAX_NESTING;
import static com.arcadedb.postgres.PostgresCatalogSyntax.containsSetOperation;
import static com.arcadedb.postgres.PostgresCatalogSyntax.isName;
import static com.arcadedb.postgres.PostgresCatalogSyntax.parseFrom;
import static com.arcadedb.postgres.PostgresCatalogSyntax.plainSpellings;
import static com.arcadedb.postgres.PostgresCatalogSyntax.splitConjuncts;
import static com.arcadedb.postgres.PostgresCatalogSyntax.splitTopLevel;
import static com.arcadedb.postgres.PostgresCatalogSyntax.unwrapParentheses;
import static com.arcadedb.query.postgresql.catalog.Column.MICROSECONDS;
import static com.arcadedb.query.postgresql.catalog.Column.fractionDigits;

/**
 * Answers the {@code pg_catalog} and {@code information_schema} queries a PostgreSQL client sends to find out
 * what is in the database it just connected to (issue #6412).
 * <p>
 * These used to be answered by string equality against the exact spelling one tool sends, several of them
 * gated on {@code application_name} being literally {@code "dbvis"} - so the same question from DBeaver,
 * pgAdmin, DataGrip or psql fell through and got nothing, and the tool showed an empty database. The gating
 * was never about the tool: the queries are written by the JDBC driver those tools share, and what differs
 * between them is spelling, not meaning.
 * <p>
 * So recognition here is by <b>shape</b>, and the answer is computed rather than canned:
 * <ol>
 * <li>the FROM clause says which emulated relations the query is about, and therefore which family of rows
 * it is asking for - the schema list, the table list, the columns of a table;</li>
 * <li>the rows of that family are built from ArcadeDB's own schema;</li>
 * <li>the client's own projection is evaluated against each row, so the columns come back under the names
 * the client asked for, in the order it asked for them, with its own {@code CASE} expressions applied - which
 * is how one implementation answers {@code TABLE_TYPE} correctly for every driver that spells that CASE
 * differently.</li>
 * </ol>
 * A shape outside this - an unmodelled catalog relation, a projection with a construct the expression
 * evaluator does not implement - is <b>declined</b>, and the caller refuses it with {@code 0A000}
 * ({@link UnsupportedCatalogQuery}). Declining is deliberate: a made-up row in a system catalog is worse than no
 * row, because the client believes it.
 * <p>
 * <b>Refusal is the default for an unmodelled relation, by decision (issue #10842).</b> The alternative, answering every
 * relation not on an explicit refusal list with no rows, was weighed and rejected: most of the relations a client could
 * read next ({@code pg_stat_activity}, {@code pg_locks}, {@code pg_extension}, {@code pg_language}, {@code pg_opclass},
 * most of {@code information_schema}) hold rows in every PostgreSQL, so an empty default would silently answer "none"
 * for them, which is the empty-catalog failure of issue #10371. A relation joins the catalog one at a time: modelled
 * with its rows, or listed in {@link #NEVER_HAVE_ROWS} when ArcadeDB can never hold one. The relations read by the
 * client libraries this catalog is tested against (the bundled pgjdbc's {@code PgDatabaseMetaData}, psql 17's
 * {@code describe.c}, psqlodbc's {@code info.c}) are each either modelled or listed as refused on purpose, with a reason,
 * by the tests of issues #10591 and #10842.
 * <p>
 * <b>The WHERE clause is the one place that is permissive</b>: a predicate the evaluator cannot read does not
 * get to remove rows. Everything in this catalog is the user's own types in the one database this connection
 * is bound to, and the built-in types and the {@code pg_catalog} schema they live in; there are no toast tables,
 * no temporary schemas and no other databases' rows in it for an unreadable predicate to be excluding. So the
 * predicates that survive unread ({@code nspname !~ '^pg_temp_'} and its kin) are ones whose whole purpose is
 * to remove rows this catalog never produced, and reading them as "keeps everything" is not a guess - it is
 * what they mean here. The predicates that do the work a client depends on, the name filters of
 * {@code getTables} and {@code getColumns}, are read and applied.
 * <p>
 * <b>Joins.</b> An emulated row carries the columns of every relation it can be joined to, so the join conditions
 * do not pair rows up - but they are not skipped either (issue #10228): an inner join's condition filters like
 * the WHERE clause, which is where psqlodbc puts its table-name filter, and a LEFT JOIN whose condition does not
 * hold reads NULL from the joined relation. Set operations, aggregates and correlated sub-selects are evaluated
 * over the same rows, which is what psql's {@code \dt} and {@code \d} need.
 * <p>
 * <b>The schema model.</b> A PostgreSQL connection is bound to one database and sees the schemas inside it;
 * an ArcadeDB connection is bound to one database whose types are its tables. So every type is a table in
 * exactly one schema, named after the connected database - which is what {@code current_schema()} already
 * answered. The schema list holds one more, {@code pg_catalog}, which every built-in type names as its
 * {@code typnamespace} and a client resolves that OID against (issue #10745). The previous answers disagreed
 * with each other and with that function: one arm reported every <i>type</i> as a schema, another reported
 * every <i>database on the server</i> as one, which also told any authenticated user the names of databases
 * they have no access to.
 *
 * @author Luca Garulli (l.garulli@arcadedata.com)
 */
public class PostgresCatalog {
  /** The OID PostgreSQL gives the {@code public} schema, reused for the one schema this catalog emulates. */
  private static final int SCHEMA_OID = CatalogOids.PUBLIC_NAMESPACE;
  /** The OID of {@code information_schema} in PostgreSQL 18.7, the schema the language lists beside the two others (fork issue #247). */
  private static final int INFORMATION_SCHEMA_OID = CatalogOids.INFORMATION_NAMESPACE;
  /** PostgreSQL's own first user OID: everything below it is a system object. */
  private static final int FIRST_USER_OID = CatalogOids.FIRST_USER_OID;
  private static final int OID_SPACE      = CatalogOids.SPACE;
  /** Told of each build of the array type names of a statement, for the tests. */
  static volatile Runnable TEST_ARRAY_NAMES_BUILD;
  /** Told of each walk of the schema by {@link #schemaArrayOids}, for the tests. */
  static volatile Runnable TEST_SCHEMA_ARRAY_OIDS_BUILD;
  /** The OID PostgreSQL gives the {@code heap} table access method, which every table here is. */
  private static final int      HEAP_ACCESS_METHOD_OID    = 2;
  /** The {@code pg_am} row of that access method, the same on a relation's row and among the rows of pg_am (issue #10745). */
  private static final Object[] HEAP_ACCESS_METHOD_VALUES = { "oid", HEAP_ACCESS_METHOD_OID, "amname", "heap", "amhandler",
      "heap_tableam_handler", "amtype", "t" };
  /** {@code pg_class.relkind} of an ordinary table, which every type is unless it holds the rows of a materialized relation. */
  private static final String RELKIND_TABLE             = "r";
  /** {@code pg_class.relkind} of a materialized view: the backing type of one, or of a continuous aggregate (issue #10691). */
  private static final String RELKIND_MATERIALIZED_VIEW = "m";
  /** {@code pg_class.relkind} of a view of the language (fork issue #491): not a type, so {@link Context#relkindOf} never answers it. */
  private static final String RELKIND_VIEW              = "v";

  /**
   * What the catalog says of a type that holds the rows of a materialized view or a continuous aggregate (issue #10691), and the
   * types its query reads, as the view recorded them when it was created (issue #10976).
   */
  private record MaterializedRelation(String definition, boolean populated, List<String> sources) {
  }

  /** The name PostgreSQL gives the one rewrite rule of a view or a materialized view, the rule that IS its query (issue #10976). */
  private static final String VIEW_RULE_NAME = "_RETURN";

  /**
   * A column of a relation: a {@code pg_attribute} row, numbered by its position in the list {@link Context#columnsOf} answers - a
   * declared property of a table, or what the query of a materialized view projects (issue #10799).
   */
  private record Column(String name, PostgresType type, boolean notNull, Object defaultValue, Identity identity,
      TypeModifier modifier, String enumName, String generation, int fractionDigits) {
    Column(final String name, final PostgresType type, final boolean notNull, final Object defaultValue) {
      this(name, type, notNull, defaultValue, Identity.NONE, null, null, null,
          MICROSECONDS);
    }
  }

  /** What PostgreSQL adds to a length, or to a precision and a scale, to make a type modifier. */
  private static final int TYPMOD_HEADER = 4;

  /** {@code pg_attribute.atttypmod}: -1 for none, else as PostgreSQL encodes a length or a precision and a scale (fork #226). */
  private static int typeModifierOf(final TypeModifier modifier, final PostgresType pgType, final int fractionDigits) {
    // the type modifier of a timestamp is its precision, with nothing added to it
    if ((pgType == PostgresType.TIMESTAMP || pgType == PostgresType.TIMESTAMPTZ)
        && fractionDigits != MICROSECONDS)
      return fractionDigits;
    if (modifier == null)
      return -1;
    return TYPMOD_HEADER + (modifier.isNumeric() ? modifier.size() << 16 | modifier.scale() & 0x7ff : modifier.size());
  }

  /** {@code information_schema.columns.character_maximum_length}: the length of a {@code varchar(n)}, else NULL. */
  private static Integer maximumLength(final TypeModifier modifier) {
    return modifier == null || modifier.isNumeric() ? null : modifier.size();
  }

  /**
   * Whether a column is an identity column, and which: {@code attidentity} of {@code pg_attribute}. The record id of the
   * {@code postgresql} language is one of its own kind, since {@code pg_attrdef} has a row for it (fork issue #137); an identity
   * column that {@code CREATE TABLE} declared has none, as in PostgreSQL (fork issue #221).
   */
  private enum Identity {
    NONE(""), RECORD_ID("a"), ALWAYS("a"), BY_DEFAULT("d");

    private final String code;

    Identity(final String code) {
      this.code = code;
    }

    private static Identity of(final com.arcadedb.query.postgresql.catalog.Column column) {
      if (column.kind() == com.arcadedb.query.postgresql.catalog.Column.Kind.IDENTITY)
        return RECORD_ID;
      if (column.identityGeneration() == null)
        return NONE;
      return column.isGeneratedAlways() ? ALWAYS : BY_DEFAULT;
    }

    /** {@code information_schema.columns.identity_generation}. */
    private String generation() {
      return this == NONE ? null : this == BY_DEFAULT ? "BY DEFAULT" : "ALWAYS";
    }
  }

  /**
   * The text {@code pg_attrdef} holds for the record id of the {@code postgresql} language (fork issue #137). It names where the
   * value comes from and is no function a statement can call. An ORM reads a new key back with {@code RETURNING} when the column
   * has a default or an identity it can use, and SQLAlchemy cannot use an identity on a text column. PostgreSQL has no
   * {@code pg_attrdef} row for an identity column, so this is the only place that differs: {@code attidentity} and
   * {@code information_schema.columns} say of the column what PostgreSQL says of an identity.
   */
  private static final String RECORD_ID_DEFAULT = "arcadedb_record_id()";

  /**
   * How much work one statement may do, in rows read, values projected, sub-select tokens re-read and the nodes of the
   * expressions evaluated (see {@link PostgresCatalogExpression#NODES_PER_UNIT}). Nesting depth alone does not
   * bound it: a correlated sub-select runs once per row of the query around it, so {@code EXISTS} nested 32 deep
   * over three rows is 3^32 evaluations. Nor do the rows alone: an expression is evaluated for each of them, however wide it is.
   * psql's {@code \d} on a table of a hundred columns spends a few thousand
   * units; past the budget the statement is refused with {@link WorkLimitExceeded}.
   */
  private static final long WORK_BUDGET = 5_000_000L;
  /**
   * How many characters of text the expressions of one statement may build in all: the texts a function or an operator makes of other
   * texts, and the texts an aggregate joins. Every one of them is kept in the answer until it is sent, and a statement of a few nodes
   * can make a text of any length, so the rows or the nodes of a statement do not bound what its values take. The names a catalog
   * holds are some tens of characters, and a definition some hundreds.
   */
  private static final long TEXT_BUDGET = 32_000_000L;
  /**
   * How many FROM entries a node of an expression looks through at the price of one: a statement a client writes has a handful,
   * and one with more is charged for each further {@code FROM_ENTRIES_PER_NODE} as for another evaluation of its expressions.
   */
  private static final int  FROM_ENTRIES_PER_NODE = 16;
  /**
   * What building the row an expression of a join is evaluated against costs, in nodes: a row, its map and its resolver are made
   * for every evaluation, and the entries bound so far are put in it.
   */
  private static final int  JOIN_ROW_NODES        = 16;
  /**
   * The most columns the projection of a statement may have, once every {@code *} is listed: the most PostgreSQL's own select list
   * may have. No client reads more, and every column is an item, a key and a value for each row.
   */
  private static final int  MAX_PROJECTION_COLUMNS = 1664;
  /**
   * The OID of the bootstrap superuser in a stock PostgreSQL, used for every "owner" column - here and in
   * {@link PostgresTypeCatalog}'s {@code typowner}, so the two surfaces cannot drift apart on who owns what.
   */
  static final int OWNER_OID = 10;
  /** The {@code pg_collation} row of the default collation, which the text types name: on every row, as the one of a text type. */
  private static final Object[] DEFAULT_COLLATION_VALUES = { "oid", PostgresTypeCatalog.DEFAULT_COLLATION_OID, "collname", "default",
      "collnamespace", PostgresTypeCatalog.PG_CATALOG_OID, "collowner", OWNER_OID, "collprovider", "d", "collencoding", -1 };
  /** The {@code pg_collation} row of the {@code C} collation, which {@code name} names in typcollation (issue #12449). */
  private static final Object[] C_COLLATION_VALUES       = { "oid", PostgresTypeCatalog.C_COLLATION_OID, "collname", "C",
      "collnamespace", PostgresTypeCatalog.PG_CATALOG_OID, "collowner", OWNER_OID, "collprovider", "c", "collcollate", "C", "collctype",
      "C", "collencoding", -1 };
  /**
   * The schema PostgreSQL's own built-in objects live in, which is what {@code pg_type.typnamespace} answers here
   * (issue #7224). It is deliberately NOT the one schema this catalog emulates for the user's own types: a
   * type row joined to pg_namespace must report the namespace its own typnamespace column names.
   * <p>
   * Every place this catalog names that schema uses this constant - the type rows, a column's {@code udt_schema},
   * and the collation rows - so the answer cannot come out one way on one surface and another way on the next,
   * which is the failure mode #7224 itself was.
   */
  private static final String PG_CATALOG_SCHEMA = "pg_catalog";

  /**
   * The relations a statement reads by joining their rows (issue #10473), because it reads one of them twice or because their
   * rows are not the ones of a table or a column. A statement naming any of them is answered by {@link #resolveJoined}; a type
   * the user called one of these names is theirs, as it is for every relation this catalog does not model.
   */
  private static final Set<String> JOINED_RELATIONS = Set.of("pg_index", "pg_indexes", "pg_constraint", "pg_inherits", "pg_policy",
      "pg_policies", "pg_statistic_ext", "pg_publication", "pg_publication_rel", "pg_publication_namespace", "pg_range", "pg_enum",
      "information_schema.table_constraints", "information_schema.key_column_usage", "pg_proc", "pg_trigger", "pg_auth_members",
      "pg_depend", "pg_rewrite", "pg_sequence", "pg_shdescription", "pg_default_acl", "pg_foreign_table", "pg_tablespace",
      "pg_settings", "pg_event_trigger", "pg_foreign_data_wrapper", "pg_foreign_server", "pg_user_mappings", "pg_subscription",
      "pg_db_role_setting", "pg_largeobject_metadata", "pg_parameter_acl", "pg_transform", "pg_partitioned_table",
      "pg_seclabels", "pg_init_privs");

  /**
   * The relations that only a statement of the {@code postgresql} language (fork issue #64) reads, with their columns:
   * {@code pg_opclass}, which SQLAlchemy reads to name the operator class of an index column. Its rows are the operator classes of
   * PostgreSQL 18.7 (fork issue #247), as pg_type's are the built-in types, while every {@code pg_index.indclass} is 0. And
   * {@code pg_extension}, which tools read to learn whether {@code vector} is there: it lists {@code vector} alone, which the
   * language has built in, and not PostgreSQL's {@code plpgsql}, a language that it does not have (fork issue #247, decided). A
   * statement of another language keeps the refusal.
   */
  private static final Map<String, List<String>> LANGUAGE_RELATIONS = withStatistics(Map.of("pg_opclass",
      List.of("oid", "opcmethod", "opcname", "opcnamespace", "opcowner", "opcfamily", "opcintype", "opcdefault", "opckeytype"),
      "pg_extension",
      List.of("oid", "extname", "extowner", "extnamespace", "extrelocatable", "extversion", "extconfig", "extcondition"),
      // what DBeaver lists under a database: the languages (the three PostgreSQL has without an extension, not plpgsql, as for
      // pg_extension) and the extensions that can be installed (vector alone), fork issue #141
      "pg_language", List.of("oid", "lanname", "lanowner", "lanispl", "lanpltrusted", "lanplcallfoid", "laninline", "lanvalidator",
          "lanacl"),
      "pg_available_extensions", List.of("name", "default_version", "installed_version", "comment")));

  /**
   * The statistics views of PostgreSQL 18 that benchmark and monitoring programs read (fork issue #946), with their columns, which a
   * statement of the {@code postgresql} language reads. A counter that the server does not keep is NULL: see {@link #statisticsRows}.
   */
  private static Map<String, List<String>> statisticsViews() {
    final List<String> tableKeys = List.of("relid", "schemaname", "relname");
    final List<String> indexKeys = List.of("relid", "indexrelid", "schemaname", "relname", "indexrelname");
    return Map.of(
        "pg_stat_archiver", List.of("archived_count", "last_archived_wal", "last_archived_time", "failed_count", "last_failed_wal",
            "last_failed_time", "stats_reset"),
        "pg_stat_bgwriter", List.of("buffers_clean", "maxwritten_clean", "buffers_alloc", "stats_reset"),
        "pg_stat_database", List.of("datid", "datname", "numbackends", "xact_commit", "xact_rollback", "blks_read", "blks_hit",
            "tup_returned", "tup_fetched", "tup_inserted", "tup_updated", "tup_deleted", "conflicts", "temp_files", "temp_bytes",
            "deadlocks", "checksum_failures", "checksum_last_failure", "blk_read_time", "blk_write_time", "session_time",
            "active_time", "idle_in_transaction_time", "sessions", "sessions_abandoned", "sessions_fatal", "sessions_killed",
            "parallel_workers_to_launch", "parallel_workers_launched", "stats_reset"),
        "pg_stat_database_conflicts", List.of("datid", "datname", "confl_tablespace", "confl_lock", "confl_snapshot",
            "confl_bufferpin", "confl_deadlock", "confl_active_logicalslot"),
        "pg_stat_user_tables", joined(tableKeys, "seq_scan", "last_seq_scan", "seq_tup_read", "idx_scan", "last_idx_scan",
            "idx_tup_fetch", "n_tup_ins", "n_tup_upd", "n_tup_del", "n_tup_hot_upd", "n_tup_newpage_upd", "n_live_tup",
            "n_dead_tup", "n_mod_since_analyze", "n_ins_since_vacuum", "last_vacuum", "last_autovacuum", "last_analyze",
            "last_autoanalyze", "vacuum_count", "autovacuum_count", "analyze_count", "autoanalyze_count", "total_vacuum_time",
            "total_autovacuum_time", "total_analyze_time", "total_autoanalyze_time"),
        "pg_statio_user_tables", joined(tableKeys, "heap_blks_read", "heap_blks_hit", "idx_blks_read", "idx_blks_hit",
            "toast_blks_read", "toast_blks_hit", "tidx_blks_read", "tidx_blks_hit"),
        "pg_stat_user_indexes", joined(indexKeys, "idx_scan", "last_idx_scan", "idx_tup_read", "idx_tup_fetch"),
        "pg_statio_user_indexes", joined(indexKeys, "idx_blks_read", "idx_blks_hit"));
  }

  private static List<String> joined(final List<String> first, final String... rest) {
    final List<String> columns = new ArrayList<>(first);
    Collections.addAll(columns, rest);
    return Collections.unmodifiableList(columns);
  }

  private static Map<String, List<String>> withStatistics(final Map<String, List<String>> relations) {
    final Map<String, List<String>> all = new HashMap<>(relations);
    all.putAll(statisticsViews());
    return Collections.unmodifiableMap(all);
  }

  /** The rows of pg_opclass, generated on PostgreSQL 18.7: see {@link #operatorClassRows}. */
  private static final String OPERATOR_CLASSES_RESOURCE = "postgresql-operator-classes.txt";

  private static final List<Map<String, Object>> OPERATOR_CLASS_ROWS = operatorClassRows();

  /**
   * The version of pgvector that {@code pg_extension} names for {@code vector}: the one of the image that the side by side tests run
   * against ({@code pgvector/pgvector:pg18}), whose answers the language's vectors are compared with.
   */
  static final String VECTOR_EXTENSION_VERSION = "0.8.7";

  /**
   * The one row of pg_extension: {@code vector} in the schema {@code public}, relocatable, as {@code CREATE EXTENSION vector} makes it
   * on PostgreSQL 18. Its oid is below the first of a user object, as the language has it built in, so that no table shares it.
   */
  private static final List<Map<String, Object>> EXTENSION_ROWS = List.of(extensionRow());

  private static Map<String, Object> extensionRow() {
    final Map<String, Object> row = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    row.put("oid", FIRST_USER_OID - 1);
    row.put("extname", "vector");
    row.put("extowner", OWNER_OID);
    row.put("extnamespace", SCHEMA_OID);
    row.put("extrelocatable", true);
    row.put("extversion", VECTOR_EXTENSION_VERSION);
    row.put("extconfig", null);
    row.put("extcondition", null);
    return Collections.unmodifiableMap(row);
  }

  /** The rows of each relation of {@link #LANGUAGE_RELATIONS}. */
  private static final Map<String, List<Map<String, Object>>> LANGUAGE_ROWS = Map.of("pg_opclass", OPERATOR_CLASS_ROWS,
      "pg_extension", EXTENSION_ROWS, "pg_language", languageRows(), "pg_available_extensions", availableExtensionRows());

  /** {@code pg_language} of PostgreSQL 18 without {@code plpgsql}: {@code internal}, {@code c} and {@code sql}, with their oids. */
  private static List<Map<String, Object>> languageRows() {
    final List<Map<String, Object>> rows = new ArrayList<>(3);
    for (final Object[] language : new Object[][] { { 12, "internal", false, false }, { 13, "c", false, false },
        { 14, "sql", false, true } }) {
      final Map<String, Object> row = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      row.put("oid", language[0]);
      row.put("lanname", language[1]);
      row.put("lanowner", OWNER_OID);
      row.put("lanispl", language[2]);
      row.put("lanpltrusted", language[3]);
      row.put("lanplcallfoid", 0);
      row.put("laninline", 0);
      row.put("lanvalidator", (Integer) language[0] == 12 ? 0 : (Integer) language[0] == 13 ? 2247 : 2248);
      row.put("lanacl", null);
      rows.add(Collections.unmodifiableMap(row));
    }
    return Collections.unmodifiableList(rows);
  }

  /** {@code pg_available_extensions}: {@code vector}, installed, as its row of {@code pg_extension} says. */
  private static List<Map<String, Object>> availableExtensionRows() {
    final Map<String, Object> row = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    row.put("name", "vector");
    row.put("default_version", VECTOR_EXTENSION_VERSION);
    row.put("installed_version", VECTOR_EXTENSION_VERSION);
    row.put("comment", "vector data type and ivfflat and hnsw access methods");
    return List.of(Collections.unmodifiableMap(row));
  }

  /** Reads {@link #OPERATOR_CLASSES_RESOURCE}: a line of nine cells for each class, in the column order of pg_opclass. */
  private static List<Map<String, Object>> operatorClassRows() {
    final List<String> columns = LANGUAGE_RELATIONS.get("pg_opclass");
    final List<Map<String, Object>> rows = new ArrayList<>(200);
    try (final InputStream in = PostgresCatalog.class.getResourceAsStream(OPERATOR_CLASSES_RESOURCE)) {
      if (in == null)
        throw new IllegalStateException("Missing resource " + OPERATOR_CLASSES_RESOURCE);
      final BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
      for (String line; (line = reader.readLine()) != null; ) {
        if (line.isBlank() || line.charAt(0) == '#')
          continue;
        final String[] cells = line.trim().split(" ");
        if (cells.length != columns.size())
          throw new IllegalStateException("A line of " + OPERATOR_CLASSES_RESOURCE + " has no " + columns.size() + " cells: " + line);
        final Map<String, Object> row = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < cells.length; i++) {
          final String column = columns.get(i);
          row.put(column, switch (column) {
            case "opcname" -> cells[i];
            case "opcdefault" -> "t".equals(cells[i]);
            default -> Integer.valueOf(cells[i]);
          });
        }
        rows.add(Collections.unmodifiableMap(row));
      }
    } catch (final IOException e) {
      throw new IllegalStateException("Cannot read " + OPERATOR_CLASSES_RESOURCE, e);
    }
    return Collections.unmodifiableList(rows);
  }

  /**
   * The relations of {@link #JOINED_RELATIONS} that hold no row in this catalog, whatever the schema: the honest answer to a
   * question about them is "there are none", and a refusal would turn it into a driver exception (issue #10591). A relation
   * PostgreSQL has that is NOT in this set and not modelled is still refused (issue #10371), because its absence would be a lie.
   * <p>
   * Each one carries WHY no row is the truth: what PostgreSQL's rows there describe, and why none of it exists in ArcadeDB (issue
   * #11023). "Does a PostgreSQL hold rows here" is the judgement the policy turns on and it cannot be derived from this
   * repository, so it is written down where the relation enters the set, and a relation cannot enter it without one. The test of
   * the policy holds the set to what a stock PostgreSQL holds: one of these that every PostgreSQL holds rows in is a decision it
   * names, not a default.
   */
  private static final Map<String, String> NEVER_HAVE_ROWS = Map.ofEntries(//
      Map.entry("pg_transform", "transforms (CREATE TRANSFORM): ArcadeDB has none, nor a stock PostgreSQL"),
      Map.entry("pg_partitioned_table", "partitioned tables: ArcadeDB partitions no table, nor does a stock PostgreSQL"),
      Map.entry("pg_seclabels", "security labels (SECURITY LABEL): ArcadeDB has none, nor a stock PostgreSQL"),
      Map.entry("pg_init_privs", "the privileges that system objects had when the server was initialized: PostgreSQL's rows are "
          + "about its own catalogs and functions, and no object here has an ACL (fork issue #991)"),
      Map.entry("pg_policy", "row-level security policies (CREATE POLICY): ArcadeDB has none, and a stock PostgreSQL holds none"),
      Map.entry("pg_policies", "the view of pg_policy: no policy, and a stock PostgreSQL holds none"),
      Map.entry("pg_statistic_ext", "extended planner statistics (CREATE STATISTICS): ArcadeDB has none, nor a stock PostgreSQL"),
      Map.entry("pg_publication", "logical-replication publications: ArcadeDB replicates through its own HA protocol, with no "
          + "publication object, and a stock PostgreSQL holds none"),
      Map.entry("pg_publication_rel", "the tables of a publication: there is no publication"),
      Map.entry("pg_publication_namespace", "the schemas of a publication: there is no publication"),
      Map.entry("pg_range", "the range types: PostgreSQL's built-in ones (int4range, tsrange, ...) are rows of its pg_type, and the "
          + "pg_type of this catalog models no range type, so no row here could name one"),
      Map.entry("pg_proc", "the functions: PostgreSQL's rows are its built-in functions, all in pg_catalog, which psql's \\df "
          + "leaves out, and the pg_type of this catalog names its I/O functions by name only (typinput 'int4in'), never by an oid a "
          + "join could miss; the functions a user defines in ArcadeDB are not PostgreSQL routines (issue #10591)"),
      Map.entry("pg_trigger", "the triggers of tables: a stock PostgreSQL holds none, and an ArcadeDB trigger runs SQL or a script, "
          + "with no trigger function in pg_proc for tgfoid to name (issue #10591)"),
      Map.entry("pg_auth_members", "role memberships: PostgreSQL's built-in rows join its predefined roles (pg_monitor and the "
          + "pg_read_all_* it includes), which the pg_roles of this catalog does not list, and ArcadeDB has no role in a role"),
      Map.entry("pg_sequence", "sequences: a stock PostgreSQL holds none, and a sequence of this language is a row only after CREATE SEQUENCE"),
      Map.entry("pg_shdescription", "comments on shared objects: PostgreSQL's built-in rows describe its template databases, which "
          + "the pg_database of this catalog does not list, and nothing in ArcadeDB carries a comment"),
      Map.entry("pg_default_acl", "default privileges (ALTER DEFAULT PRIVILEGES): ArcadeDB has none, nor a stock PostgreSQL"),
      Map.entry("pg_foreign_table", "foreign tables: ArcadeDB has none, nor a stock PostgreSQL"),
      Map.entry("pg_event_trigger", "event triggers (CREATE EVENT TRIGGER): ArcadeDB has none, nor a stock PostgreSQL"),
      Map.entry("pg_foreign_data_wrapper", "foreign-data wrappers: ArcadeDB has none, and a stock PostgreSQL installs none"),
      Map.entry("pg_foreign_server", "foreign servers: ArcadeDB has none, nor a stock PostgreSQL"),
      Map.entry("pg_user_mappings", "the user mappings of foreign servers: there is no foreign server"),
      Map.entry("pg_subscription", "logical-replication subscriptions: ArcadeDB has none, nor a stock PostgreSQL"),
      Map.entry("pg_db_role_setting", "per-role and per-database settings (ALTER ROLE ... SET): ArcadeDB has none, nor a stock "
          + "PostgreSQL"),
      Map.entry("pg_largeobject_metadata", "large objects (lo_create): ArcadeDB has none, nor a stock PostgreSQL"),
      Map.entry("pg_parameter_acl", "privileges granted on configuration parameters (GRANT SET ON PARAMETER): ArcadeDB has none, nor "
          + "a stock PostgreSQL"));

  /** The default privileges of each object type of {@code acldefault}: those of the public, then those of the owner. */
  private static final Map<String, String[]> ACL_DEFAULTS = Map.ofEntries(//
      Map.entry("c", new String[] { null, null }), Map.entry("r", new String[] { null, "arwdDxtm" }),
      Map.entry("s", new String[] { null, "rwU" }), Map.entry("d", new String[] { "Tc", "CTc" }),
      Map.entry("f", new String[] { "X", "X" }), Map.entry("l", new String[] { "U", "U" }),
      Map.entry("L", new String[] { null, "rw" }), Map.entry("n", new String[] { null, "UC" }),
      Map.entry("p", new String[] { null, "sA" }), Map.entry("t", new String[] { null, "C" }),
      Map.entry("F", new String[] { null, "U" }), Map.entry("S", new String[] { null, "U" }),
      Map.entry("T", new String[] { "U", "U" }));

  /** The OIDs PostgreSQL 18 gives its catalogs, which {@code tableoid} of a row of each answers. */
  private static final Map<String, Integer> CATALOG_RELATION_OIDS = Map.ofEntries(Map.entry("pg_type", 1247),
      Map.entry("pg_auth_members", 1261), Map.entry("pg_database", 1262), Map.entry("pg_db_role_setting", 2964),
      Map.entry("pg_depend", 2608), Map.entry("pg_description", 2609), Map.entry("pg_foreign_table", 3118),
      Map.entry("pg_inherits", 2611), Map.entry("pg_init_privs", 3394), Map.entry("pg_largeobject_metadata", 2995),
      Map.entry("pg_parameter_acl", 6243), Map.entry("pg_partitioned_table", 3350), Map.entry("pg_range", 3541),
      Map.entry("pg_sequence", 2224), Map.entry("pg_shdescription", 2396), Map.entry("pg_tablespace", 1213),
      Map.entry("pg_attribute", 1249), Map.entry("pg_proc", 1255), Map.entry("pg_class", 1259), Map.entry("pg_attrdef", 2604),
      Map.entry("pg_constraint", 2606), Map.entry("pg_namespace", 2615), Map.entry("pg_extension", 3079),
      Map.entry("pg_language", 2612), Map.entry("pg_am", 2601), Map.entry("pg_opclass", 2616), Map.entry("pg_index", 2610),
      Map.entry("pg_collation", 3456), Map.entry("pg_rewrite", 2618), Map.entry("pg_trigger", 2620), Map.entry("pg_enum", 3501),
      Map.entry("pg_policy", 3256), Map.entry("pg_publication", 6104), Map.entry("pg_publication_rel", 6106),
      Map.entry("pg_publication_namespace", 6237), Map.entry("pg_subscription", 6100), Map.entry("pg_default_acl", 826),
      Map.entry("pg_foreign_data_wrapper", 2328), Map.entry("pg_foreign_server", 1417), Map.entry("pg_event_trigger", 3466),
      Map.entry("pg_statistic_ext", 3381), Map.entry("pg_opfamily", 2753), Map.entry("pg_operator", 2617),
      Map.entry("pg_transform", 3576));

  /** The OID of {@code pg_class} itself, which {@code pg_depend.classid} names for a dependency of an index (issue #10842). */
  private static final int PG_CLASS_RELATION_OID      = 1259;
  /** The OID of {@code pg_constraint} itself, which {@code pg_depend} names for a dependency of or on a constraint (issue #10842). */
  private static final int PG_CONSTRAINT_RELATION_OID = 2606;
  /** The OID of {@code pg_namespace} itself, which {@code pg_depend.refclassid} names for a table's dependency on its schema (issue #10961). */
  private static final int PG_NAMESPACE_RELATION_OID  = 2615;
  /** The OID of {@code pg_type} itself, which {@code pg_depend.classid} names for the dependency of a row type on its table (issue #10961). */
  private static final int PG_TYPE_RELATION_OID       = 1247;
  /** The OID of {@code pg_rewrite} itself, which {@code pg_depend.classid} names for a dependency of a view's rule (issue #10976). */
  private static final int PG_REWRITE_RELATION_OID    = 2618;
  /**
   * The system catalogs a {@code regclass} cast names by OID, the ones {@code pg_depend} points into: {@code
   * d.classid = 'pg_catalog.pg_class'::regclass} is how psql and pgjdbc filter it. PostgreSQL searches {@code pg_catalog} first,
   * so the name means the catalog even where a type of the same name exists.
   */
  private static final Map<String, Integer> SYSTEM_CATALOG_OIDS = CATALOG_RELATION_OIDS;

  /** The OID and name of the two tablespaces every PostgreSQL has, the only ones this catalog's relations can be in (issue #10591). */
  private static final Object[][] TABLESPACES = { { 1663, "pg_default" }, { 1664, "pg_global" } };

  /**
   * A catalog query that would spend more work than this server gives one statement - a client regular expression
   * that backtracks, sub-selects correlated deep enough to multiply. The client is told so, with PostgreSQL's
   * {@code program_limit_exceeded}, rather than handed an empty answer that would look like an empty catalog.
   */
  public static final class WorkLimitExceeded extends Refusal {
    public static final String SQLSTATE = "54000";

    WorkLimitExceeded() {
      super("The catalog query needs more work than one statement may spend: simplify it", SQLSTATE);
    }
  }

  /**
   * A catalog query this server refuses, with the SQLSTATE the client acts on. The text is written by this class and holds no
   * stored value (at most the name of a relation the client typed), and the cause is the client's query, never a fault of the
   * server: so production mode keeps the message, as it does for a refused SET, and logs no SEVERE stack trace for it.
   */
  public abstract static class Refusal extends RuntimeException {
    public final String sqlState;

    Refusal(final String message, final String sqlState) {
      super(message);
      this.sqlState = sqlState;
    }
  }

  /**
   * A catalog query that cannot be answered honestly: it names a relation this class does not model, or has a shape it cannot
   * evaluate. The caller refuses it with {@link UnsupportedCatalogQuery} (issue #10371) - an empty result set would read as an
   * empty catalog, and an ungrouped {@code count(*)} over it would lose its one row.
   */
  public static final Answer DECLINED = new Answer(new LinkedHashMap<>(), null, false);

  /**
   * A catalog query this server will not answer, told to the client with PostgreSQL's {@code feature_not_supported} instead of
   * an empty answer that would read as an empty catalog (issue #10371): the reasoning that refuses a statement for its cost
   * with {@link WorkLimitExceeded} does not depend on why the statement was refused. PostgreSQL's own {@code undefined_table}
   * would claim the relation does not exist, which a real PostgreSQL has.
   */
  public static final class UnsupportedCatalogQuery extends Refusal {
    public static final String SQLSTATE = "0A000";

    UnsupportedCatalogQuery(final String message) {
      super(message, SQLSTATE);
    }
  }

  /**
   * The refusal of a query {@link #resolve} answered {@link #DECLINED}, naming the catalog relation it could not model when
   * there is one, so the client reads WHY rather than only that.
   */
  public static UnsupportedCatalogQuery refusalOf(final String query) {
    final List<PostgresCatalogToken> tokens = PostgresCatalogToken.tokenize(query);
    final String relation = tokens == null ? null : unmodelledRelation(tokens);
    return new UnsupportedCatalogQuery(relation != null
        ? "The catalog relation \"" + relation + "\" is not supported by this server"
        : "This catalog query has a shape this server does not support");
  }

  /**
   * The emulated relations and the columns each one has. A column outside its relation's set makes the query
   * unanswerable; a column inside it that this catalog does not model answers NULL, which is what PostgreSQL
   * answers for most of them anyway.
   */
  private static final Map<String, Set<String>> RELATIONS = new HashMap<>();
  /** Which family a relation puts the query in. Relations that only decorate a row are absent. */
  private static final Map<String, Family>      FAMILIES  = new HashMap<>();
  /**
   * The type each column of a relation is announced with, by relation, for the columns that are not a varchar (issue #10869). A
   * column is typed from its relation and not from the rows that came back, so the same projection announces the same columns
   * whether its filter matched a row or none: sampling the rows left every column of an empty answer a varchar, and a client that
   * builds a typed schema from the announced OIDs saw {@code pg_class.oid} change type with the schema. A column absent here is a
   * varchar, which is also what a column every row answers NULL in is.
   */
  private static final Map<String, Map<String, PostgresType>> COLUMN_TYPES = new HashMap<>();
  /** The functions that answer text, not varchar (fork issue #502). */
  private static final Set<String> TEXT_FUNCTIONS = Set.of("format_type", "pg_get_constraintdef", "pg_get_indexdef", "pg_get_expr",
      "pg_get_viewdef", "version", "current_setting", PostgresCatalogExpression.KEYS_AS_TEXT);

  /**
   * The answer to a catalog query: the columns to announce, in the order the client projected them, and the
   * rows to send. {@link #DECLINED} is the third possible outcome, distinct from both "not a catalog query"
   * (null) and "a catalog query with no matching rows" (an answer with an empty row list).
   */
  public static class Answer {
    public final LinkedHashMap<String, PostgresType> columns;
    public final List<Map<String, Object>>           rows;
    /**
     * Whether these rows are a closed set a filter selects a real subset of, rather than everything the
     * connection can see anyway. It travels with the answer so that a query reading it through a derived
     * table applies the same strictness to its outer WHERE as the inner one did - without it, wrapping
     * pg_type in a sub-select would reach the permissive default and reopen the "answers every type" hole
     * the strictness exists to close.
     */
    final boolean filtersExactly;
    // Index vectors travel as text and all-NULL expressions can have no sample. Preserve their SQL shape separately.
    final Set<String> arrayColumns = new HashSet<>();
    final Map<String, String> arrayOrigins = new HashMap<>();
    final Set<String> untypedNulls = new HashSet<>();

    private Answer(final LinkedHashMap<String, PostgresType> columns, final List<Map<String, Object>> rows,
        final boolean filtersExactly) {
      this.columns = columns;
      this.rows = rows;
      this.filtersExactly = filtersExactly;
    }
  }

  /** The families of rows a catalog query can be about. */
  private enum Family {
    SCHEMAS, TABLES, COLUMNS, DATABASES, ROLES, PRIVILEGES, CHARACTER_SETS, COLLATIONS, VIEWS, TYPES, ATTRDEFS,
    /** pg_matviews: the materialized views and the continuous aggregates, which are relations of kind 'm' (issue #10691). */
    MATVIEWS,
    /** pg_class: the types, and the indexes (issue #10473), which PostgreSQL keeps in the same relation. pg_tables is TABLES. */
    CLASSES,
    /** pg_attribute: the columns of the types, and the key columns of their indexes (issue #10473). */
    ATTRIBUTES,
    /** pg_am: the heap every type is stored in and the families of index (issue #10745). */
    ACCESS_METHODS
  }

  private static void relation(final String name, final Family family, final String... columns) {
    RELATIONS.put(name, new LinkedHashSet<>(List.of(columns)));
    if (family != null)
      FAMILIES.put(name, family);
  }

  static {
    relation("pg_namespace", Family.SCHEMAS, "oid", "nspname", "nspowner", "nspacl");
    relation("information_schema.schemata", Family.SCHEMAS, "catalog_name", "schema_name", "schema_owner",
        "default_character_set_catalog", "default_character_set_schema", "default_character_set_name", "sql_path");

    relation("pg_class", Family.CLASSES, "oid", "relname", "relnamespace", "reltype", "reloftype", "relowner", "relam",
        "relfilenode", "reltablespace", "relpages", "reltuples", "relallvisible", "relallfrozen", "reltoastrelid", "relhasindex",
        "relisshared", "relpersistence", "relkind", "relnatts", "relchecks", "relhasrules", "relhastriggers",
        "relhassubclass", "relrowsecurity", "relforcerowsecurity", "relispopulated", "relreplident", "relispartition",
        "relacl", "reloptions", "relhasoids", "relrewrite", "relfrozenxid", "relminmxid", "relpartbound");
    relation("pg_tables", Family.TABLES, "schemaname", "tablename", "tableowner", "tablespace", "hasindexes",
        "hasrules", "hastriggers", "rowsecurity");
    relation("information_schema.tables", Family.TABLES, "table_catalog", "table_schema", "table_name", "table_type",
        "self_referencing_column_name", "reference_generation", "user_defined_type_catalog", "user_defined_type_schema",
        "user_defined_type_name", "is_insertable_into", "is_typed", "commit_action");

    relation("pg_attribute", Family.ATTRIBUTES, "attrelid", "attname", "atttypid", "attstattarget", "attlen", "attnum",
        "attndims", "attcacheoff", "atttypmod", "attbyval", "attstorage", "attalign", "attnotnull", "atthasdef",
        "atthasmissing", "attidentity", "attgenerated", "attisdropped", "attislocal", "attinhcount", "attcollation",
        "attacl", "attoptions", "attfdwoptions", "attcompression");
    relation("information_schema.columns", Family.COLUMNS, "table_catalog", "table_schema", "table_name", "column_name",
        "ordinal_position", "column_default", "is_nullable", "data_type", "character_maximum_length",
        "character_octet_length", "numeric_precision", "numeric_precision_radix", "numeric_scale", "datetime_precision",
        "udt_catalog", "udt_schema", "udt_name", "is_identity", "identity_generation", "is_generated",
        "generation_expression", "is_updatable");

    relation("pg_database", Family.DATABASES, "oid", "datname", "datdba", "encoding", "datcollate", "datctype",
        "datistemplate", "datallowconn", "datconnlimit", "dattablespace", "datacl", "datlocprovider", "datlocale", "daticurules");

    relation("pg_roles", Family.ROLES, "oid", "rolname", "rolsuper", "rolinherit", "rolcreaterole", "rolcreatedb",
        "rolcanlogin", "rolreplication", "rolconnlimit", "rolpassword", "rolvaliduntil", "rolbypassrls", "rolconfig");
    relation("pg_user", Family.ROLES, "usename", "usesysid", "usecreatedb", "usesuper", "userepl", "usebypassrls",
        "passwd", "valuntil", "useconfig");

    relation("information_schema.usage_privileges", Family.PRIVILEGES, "grantor", "grantee", "object_catalog",
        "object_schema", "object_name", "object_type", "privilege_type", "is_grantable");
    relation("information_schema.character_sets", Family.CHARACTER_SETS, "character_set_catalog",
        "character_set_schema", "character_set_name", "character_repertoire", "form_of_use",
        "default_collate_catalog", "default_collate_schema", "default_collate_name");
    relation("information_schema.collations", Family.COLLATIONS, "collation_catalog", "collation_schema",
        "collation_name", "pad_attribute");
    relation("pg_views", Family.VIEWS, "schemaname", "viewname", "viewowner", "definition");
    relation("information_schema.views", Family.VIEWS, "table_catalog", "table_schema", "table_name", "view_definition",
        "check_option", "is_updatable", "is_insertable_into");
    relation("pg_matviews", Family.MATVIEWS, "schemaname", "matviewname", "matviewowner", "tablespace", "hasindexes",
        "ispopulated", "definition");

    // pg_type is both: on its own it is a query about the types this protocol can produce (issue #7178), and
    // joined to pg_attribute it decorates a column row with that column's type. Which of the two a query is
    // about is decided by rank(), and by whether the other relation CONSTRAINS the row set or only QUALIFIES it
    // (issue #7224): TYPES loses to pg_class and pg_attribute, which select the rows, and wins over pg_namespace,
    // which only names a schema for each type.
    relation("pg_type", Family.TYPES, "oid", "typname", "typnamespace", "typowner", "typlen", "typbyval", "typtype",
        "typcategory", "typispreferred", "typisdefined", "typdelim", "typrelid", "typelem", "typarray", "typinput",
        "typoutput", "typreceive", "typsend", "typmodin", "typmodout", "typanalyze", "typsubscript", "typalign",
        "typstorage", "typbasetype", "typtypmod", "typnotnull", "typndims", "typcollation", "typdefaultbin",
        "typdefault", "typacl");

    // Decorating relations: they never decide the family, they only contribute columns to a row. Every one of
    // them is something ArcadeDB has no equivalent of, so their columns are all NULL - which is exactly what a
    // LEFT JOIN against them yields in PostgreSQL when there is no comment, no default and no inheritance.
    relation("pg_description", null, "objoid", "classoid", "objsubid", "description");
    // A column default, which ArcadeDB does have: one row per column that declares one (issue #10228, psql's \d
    // reads it through a correlated sub-select). adbin holds the default's text and pg_get_expr() prints it.
    relation("pg_attrdef", Family.ATTRDEFS, "oid", "adrelid", "adnum", "adbin", "adsrc");
    // The access methods. Every type is a heap table here, which is what psql's \dt and \d join it for, and every index is of one
    // of the families of index: a statement reading pg_am alone reads all of them, as a join does (issue #10745).
    relation("pg_am", Family.ACCESS_METHODS, "oid", "amname", "amhandler", "amtype");
    // The collations pg_type names in typcollation: the default every text type names (issue #10711), and C, the collation of name
    // (issue #12449). A family of its own, as pg_am is: each type row carries the one its typcollation names
    relation("pg_collation", Family.COLLATIONS, "oid", "collname", "collnamespace", "collowner", "collprovider", "collcollate",
        "collctype", "collencoding");

    // The relations a statement joins instead of reading one row per entity (issue #10473): the indexes and constraints of the
    // types, and what psql's \d asks about a table besides its columns. None has a family, so none of them decides what a statement
    // is about; see JOINED_RELATIONS.
    relation("pg_index", null, "indexrelid", "indrelid", "indnatts", "indnkeyatts", "indisunique", "indnullsnotdistinct",
        "indisprimary", "indisexclusion", "indimmediate", "indisclustered", "indisvalid", "indcheckxmin", "indisready",
        "indislive", "indisreplident", "indkey", "indcollation", "indclass", "indoption", "indexprs", "indpred");
    relation("pg_constraint", null, "oid", "conname", "connamespace", "contype", "condeferrable", "condeferred", "conenforced",
        "convalidated", "conrelid", "contypid", "conindid", "conparentid", "confrelid", "confupdtype", "confdeltype", "confmatchtype",
        "conislocal", "coninhcount", "connoinherit", "conperiod", "conkey", "confkey", "conpfeqop", "conppeqop", "conffeqop", "confdelsetcols",
        "conexclop", "conbin");
    relation("pg_indexes", null, "schemaname", "tablename", "indexname", "tablespace", "indexdef");
    relation("information_schema.table_constraints", null, "constraint_catalog", "constraint_schema", "constraint_name",
        "table_catalog", "table_schema", "table_name", "constraint_type", "is_deferrable", "initially_deferred", "enforced",
        "nulls_distinct");
    relation("information_schema.key_column_usage", null, "constraint_catalog", "constraint_schema", "constraint_name",
        "table_catalog", "table_schema", "table_name", "column_name", "ordinal_position", "position_in_unique_constraint");
    // The inheritance of the types: the super-types of each one, in the order they are declared
    relation("pg_inherits", null, "inhrelid", "inhparent", "inhseqno", "inhdetachpending");
    // ArcadeDB has no row-level security policy, extended statistics object or publication: these have no rows, which is the
    // answer to "which does this table have". psql's \d asks all three of every table it describes.
    relation("pg_policy", null, "oid", "polname", "polrelid", "polcmd", "polpermissive", "polroles", "polqual", "polwithcheck");
    relation("pg_policies", null, "schemaname", "tablename", "policyname", "permissive", "roles", "cmd", "qual", "with_check");
    relation("pg_statistic_ext", null, "oid", "stxrelid", "stxname", "stxnamespace", "stxowner", "stxkeys", "stxstattarget",
        "stxkind", "stxexprs");
    relation("pg_publication", null, "oid", "pubname", "pubowner", "puballtables", "pubinsert", "pubupdate", "pubdelete",
        "pubtruncate", "pubviaroot");
    relation("pg_publication_rel", null, "oid", "prpubid", "prrelid", "prqual", "prattrs");
    relation("pg_publication_namespace", null, "oid", "pnpubid", "pnnspid");
    // The types a driver asks about besides the built-in ones: a range of another type, and an enumeration with its labels. The types
    // this protocol produces are none of them, so these have no rows, which is what a driver loading every type up front joins them for.
    relation("pg_range", null, "rngtypid", "rngsubtype", "rngmultitypid", "rngcollation", "rngsubopc", "rngcanonical",
        "rngsubdiff");
    relation("pg_enum", null, "oid", "enumtypid", "enumsortorder", "enumlabel");

    // What ArcadeDB has no equivalent of, so these have no rows (issue #10591): a question about them - which functions are defined,
    // whom a role is a member of - has "none" as its honest answer. A user-defined
    // function, a sequence, a role membership, a foreign table and a default privilege do not exist here; pg_class already
    // answers relhastriggers false for every relation, so pg_trigger agrees with it. An ArcadeDB
    // schema trigger is not a PostgreSQL trigger: it calls no function of pg_proc and no client can read it as one.
    // The trade-off, accepted on purpose: a real PostgreSQL also has system rows in pg_proc (its built-in functions). Those are
    // PostgreSQL's implementation, not objects of this database: this server has no function with a pg_proc identity (an OID, a
    // signature a client could bind), so "is gen_random_uuid defined" answering none is the true answer for it, and the listings that
    // read it (psql's \df, pgjdbc's getFunctions) exclude the system rows anyway. A relation whose rows describe this server's own state (pg_stat_activity, pg_locks) is still refused.
    relation("pg_proc", null, "oid", "proname", "pronamespace", "proowner", "prolang", "procost", "prorows", "provariadic",
        "prosupport", "prokind", "prosecdef", "proleakproof", "proisstrict", "proretset", "provolatile", "proparallel", "pronargs",
        "pronargdefaults", "prorettype", "proargtypes", "proallargtypes", "proargmodes", "proargnames", "proargdefaults",
        "protrftypes", "prosrc", "probin", "prosqlbody", "proconfig", "proacl", "proisagg", "proiswindow");
    relation("pg_trigger", null, "oid", "tgrelid", "tgparentid", "tgname", "tgfoid", "tgtype", "tgenabled", "tgisinternal",
        "tgconstrrelid", "tgconstrindid", "tgconstraint", "tgdeferrable", "tginitdeferred", "tgnargs", "tgattr", "tgargs", "tgqual",
        "tgoldtable", "tgnewtable");
    relation("pg_auth_members", null, "oid", "roleid", "member", "grantor", "admin_option", "inherit_option", "set_option");
    // The dependencies of the indexes and of the unique constraints they back, the ones a tool walking from a table to what is built
    // on it reads (issue #10842); see dependRows for what is and is not listed
    relation("pg_depend", null, "classid", "objid", "objsubid", "refclassid", "refobjid", "refobjsubid", "deptype");
    // The one rule of each materialized view, the rule that is its query, as PostgreSQL keeps it (issue #10976): pg_class answers
    // relhasrules true for a materialized view and false for a table, which has no rule here, so the two agree
    relation("pg_rewrite", null, "oid", "rulename", "ev_class", "ev_type", "ev_enabled", "is_instead", "ev_qual", "ev_action");
    relation("pg_sequence", null, "seqrelid", "seqtypid", "seqstart", "seqincrement", "seqmax", "seqmin", "seqcache", "seqcycle");
    relation("pg_shdescription", null, "objoid", "classoid", "description");
    relation("pg_default_acl", null, "oid", "defaclrole", "defaclnamespace", "defaclobjtype", "defaclacl");
    relation("pg_foreign_table", null, "ftrelid", "ftserver", "ftoptions");
    // Objects a stock PostgreSQL holds no row of either, and ArcadeDB has no equivalent of (issue #10960): an event trigger, a
    // foreign-data wrapper, a foreign server and its user mappings, a logical-replication subscription, a per-role or per-database
    // setting, a large object, a parameter privilege. They are what psql's \dy, \dew, \des, \deu, \dRs, \drds, \lo_list and
    // \dconfig+ read, and "none" is their true answer. Columns as of PostgreSQL 17.
    relation("pg_transform", null, "oid", "trftype", "trflang", "trffromsql", "trftosql");
    relation("pg_partitioned_table", null, "partrelid", "partstrat", "partnatts", "partdefid", "partattrs", "partclass",
        "partcollation", "partexprs");
    relation("pg_seclabels", null, "objoid", "classoid", "objsubid", "objtype", "objnamespace", "objname", "provider", "label");
    relation("pg_init_privs", null, "objoid", "classoid", "objsubid", "privtype", "initprivs");
    relation("pg_event_trigger", null, "oid", "evtname", "evtevent", "evtowner", "evtfoid", "evtenabled", "evttags");
    relation("pg_foreign_data_wrapper", null, "oid", "fdwname", "fdwowner", "fdwhandler", "fdwvalidator", "fdwacl", "fdwoptions");
    relation("pg_foreign_server", null, "oid", "srvname", "srvowner", "srvfdw", "srvtype", "srvversion", "srvacl", "srvoptions");
    relation("pg_user_mappings", null, "umid", "srvid", "srvname", "umuser", "usename", "umoptions");
    relation("pg_subscription", null, "oid", "subdbid", "subskiplsn", "subname", "subowner", "subenabled", "subbinary", "substream",
        "subtwophasestate", "subdisableonerr", "subpasswordrequired", "subrunasowner", "subfailover", "subconninfo", "subslotname",
        "subsynccommit", "subpublications", "suborigin");
    relation("pg_db_role_setting", null, "setdatabase", "setrole", "setconfig");
    relation("pg_largeobject_metadata", null, "oid", "lomowner", "lomacl");
    relation("pg_parameter_acl", null, "oid", "parname", "paracl");
    // The two tablespaces every PostgreSQL has: a relation's reltablespace of 0 is pg_default (issue #10591)
    relation("pg_tablespace", null, "oid", "spcname", "spcowner", "spcacl", "spcoptions");
    // A row per run-time parameter this connection answers SHOW for, with the value SHOW answers (issue #10591): pgjdbc reads
    // max_index_keys from here before it asks for the keys of a table
    relation("pg_settings", null, "name", "setting", "unit", "category", "short_desc", "extra_desc", "context", "vartype", "source",
        "min_val", "max_val", "enumvals", "boot_val", "reset_val", "sourcefile", "sourceline", "pending_restart");

    // The declared type of every column that is not a varchar: what the rows of each relation carry, held to it by
    // PostgresCatalogColumnsTest.ColumnTypes over every modelled relation
    columnTypes("pg_namespace", PostgresType.INTEGER, "oid", "nspowner");
    columnTypes("pg_class", PostgresType.INTEGER, "oid", "relnamespace", "reltype", "reloftype", "relowner", "relam", "relfilenode",
        "reltablespace", "relpages", "reltuples", "relallfrozen", "reltoastrelid", "relnatts", "relchecks", "relrewrite");
    columnTypes("pg_class", PostgresType.BOOLEAN, "relhasindex", "relisshared", "relhasrules", "relhastriggers", "relhassubclass",
        "relrowsecurity", "relforcerowsecurity", "relispopulated", "relispartition");
    columnTypes("pg_tables", PostgresType.BOOLEAN, "hasindexes", "hasrules", "hastriggers", "rowsecurity");
    columnTypes("pg_attribute", PostgresType.INTEGER, "attrelid", "atttypid", "attstattarget", "attlen", "attnum", "attndims",
        "atttypmod", "attinhcount", "attcollation");
    columnTypes("pg_attribute", PostgresType.BOOLEAN, "attbyval", "attnotnull", "atthasdef", "atthasmissing", "attisdropped",
        "attislocal");
    columnTypes("information_schema.columns", PostgresType.INTEGER, "ordinal_position", "character_octet_length", "numeric_precision",
        "numeric_precision_radix", "numeric_scale", "datetime_precision");
    columnTypes("pg_database", PostgresType.INTEGER, "oid", "datdba", "encoding", "datconnlimit", "dattablespace");
    columnTypes("pg_database", PostgresType.BOOLEAN, "datistemplate", "datallowconn");
    columnTypes("pg_roles", PostgresType.INTEGER, "oid", "rolconnlimit");
    columnTypes("pg_roles", PostgresType.BOOLEAN, "rolsuper", "rolinherit", "rolcreaterole", "rolcreatedb", "rolcanlogin",
        "rolreplication", "rolbypassrls");
    columnTypes("pg_user", PostgresType.INTEGER, "usesysid");
    columnTypes("pg_user", PostgresType.BOOLEAN, "usecreatedb", "usesuper", "userepl", "usebypassrls");
    columnTypes("pg_matviews", PostgresType.BOOLEAN, "hasindexes", "ispopulated");
    columnTypes("pg_type", PostgresType.INTEGER, "oid", "typnamespace", "typowner", "typlen", "typrelid", "typelem", "typarray",
        "typbasetype", "typtypmod", "typndims", "typcollation");
    columnTypes("pg_type", PostgresType.BOOLEAN, "typbyval", "typispreferred", "typisdefined", "typnotnull");
    columnTypes("pg_attrdef", PostgresType.INTEGER, "oid", "adrelid", "adnum");
    columnTypes("pg_sequence", PostgresType.INTEGER, "seqrelid", "seqtypid");
    columnTypes("pg_sequence", PostgresType.LONG, "seqstart", "seqincrement", "seqmax", "seqmin", "seqcache");
    columnTypes("pg_sequence", PostgresType.BOOLEAN, "seqcycle");
    columnTypes("pg_collation", PostgresType.INTEGER, "collencoding");
    columnTypes("pg_am", PostgresType.INTEGER, "oid");
    // pg_extension and pg_opclass are read by the language only, and are no modelled relations (fork issue #247)
    final Map<String, PostgresType> extensionTypes = COLUMN_TYPES.computeIfAbsent("pg_extension", r -> new HashMap<>());
    for (final String column : List.of("oid", "extowner", "extnamespace"))
      extensionTypes.put(column, PostgresType.INTEGER);
    extensionTypes.put("extrelocatable", PostgresType.BOOLEAN);
    final Map<String, PostgresType> operatorClassTypes = COLUMN_TYPES.computeIfAbsent("pg_opclass", r -> new HashMap<>());
    for (final String column : List.of("oid", "opcmethod", "opcnamespace", "opcowner", "opcfamily", "opcintype", "opckeytype"))
      operatorClassTypes.put(column, PostgresType.INTEGER);
    operatorClassTypes.put("opcdefault", PostgresType.BOOLEAN);
    for (final Map.Entry<String, List<String>> view : statisticsViews().entrySet()) {
      final Map<String, PostgresType> types = COLUMN_TYPES.computeIfAbsent(view.getKey(), r -> new HashMap<>());
      for (final String column : view.getValue())
        types.put(column, statisticType(column));
    }
    final Map<String, PostgresType> languageTypes = COLUMN_TYPES.computeIfAbsent("pg_language", r -> new HashMap<>());
    for (final String column : List.of("oid", "lanowner", "lanplcallfoid", "laninline", "lanvalidator"))
      languageTypes.put(column, PostgresType.INTEGER);
    languageTypes.put("lanispl", PostgresType.BOOLEAN);
    languageTypes.put("lanpltrusted", PostgresType.BOOLEAN);
    columnTypes("pg_collation", PostgresType.INTEGER, "oid", "collnamespace", "collowner");
    columnTypes("pg_index", PostgresType.INTEGER, "indexrelid", "indrelid", "indnatts", "indnkeyatts");
    columnTypes("pg_index", PostgresType.BOOLEAN, "indisunique", "indnullsnotdistinct", "indisprimary", "indisexclusion",
        "indimmediate", "indisclustered", "indisvalid", "indcheckxmin", "indisready", "indislive", "indisreplident");
    columnTypes("pg_constraint", PostgresType.INTEGER, "oid", "connamespace", "conrelid", "contypid", "conindid", "conparentid",
        "confrelid", "coninhcount");
    columnTypes("pg_constraint", PostgresType.BOOLEAN, "condeferrable", "condeferred", "conenforced", "convalidated", "conislocal",
        "connoinherit", "conperiod");
    columnTypes("pg_constraint", PostgresType.ARRAY_SMALLINT, "conkey", "confkey");
    // The identifier columns are name and the one-letter codes "char" (fork issue #502); the printed definitions are text
    columnTypes("pg_namespace", PostgresType.NAME, "nspname");
    columnTypes("pg_class", PostgresType.NAME, "relname");
    columnTypes("pg_class", PostgresType.CHAR, "relpersistence", "relkind", "relreplident");
    columnTypes("pg_tables", PostgresType.NAME, "schemaname", "tablename", "tableowner");
    columnTypes("pg_indexes", PostgresType.NAME, "schemaname", "tablename", "indexname");
    columnTypes("pg_indexes", PostgresType.TEXT, "indexdef");
    columnTypes("pg_views", PostgresType.NAME, "schemaname", "viewname", "viewowner");
    columnTypes("pg_views", PostgresType.TEXT, "definition");
    columnTypes("pg_attribute", PostgresType.NAME, "attname");
    columnTypes("pg_database", PostgresType.NAME, "datname");
    columnTypes("pg_roles", PostgresType.NAME, "rolname");
    columnTypes("pg_constraint", PostgresType.NAME, "conname");
    columnTypes("pg_constraint", PostgresType.CHAR, "contype", "confupdtype", "confdeltype", "confmatchtype");
    columnTypes("information_schema.key_column_usage", PostgresType.INTEGER, "ordinal_position");
    columnTypes("pg_inherits", PostgresType.INTEGER, "inhrelid", "inhparent", "inhseqno");
    columnTypes("pg_inherits", PostgresType.BOOLEAN, "inhdetachpending");
    columnTypes("pg_depend", PostgresType.INTEGER, "classid", "objid", "objsubid", "refclassid", "refobjid", "refobjsubid");
    columnTypes("pg_rewrite", PostgresType.INTEGER, "oid", "ev_class");
    columnTypes("pg_rewrite", PostgresType.BOOLEAN, "is_instead");
    columnTypes("pg_tablespace", PostgresType.INTEGER, "oid", "spcowner");
    // The no-row relations of issue #10960 announce the types PostgreSQL gives their OID and flag columns, so a typed client gets the
    // right schema from an empty answer
    columnTypes("pg_event_trigger", PostgresType.INTEGER, "oid", "evtowner", "evtfoid");
    columnTypes("pg_foreign_data_wrapper", PostgresType.INTEGER, "oid", "fdwowner", "fdwhandler", "fdwvalidator");
    columnTypes("pg_foreign_server", PostgresType.INTEGER, "oid", "srvowner", "srvfdw");
    columnTypes("pg_user_mappings", PostgresType.INTEGER, "umid", "srvid", "umuser");
    columnTypes("pg_subscription", PostgresType.INTEGER, "oid", "subdbid", "subowner");
    columnTypes("pg_subscription", PostgresType.BOOLEAN, "subenabled", "subbinary", "subdisableonerr", "subpasswordrequired",
        "subrunasowner", "subfailover");
    columnTypes("pg_db_role_setting", PostgresType.INTEGER, "setdatabase", "setrole");
    columnTypes("pg_largeobject_metadata", PostgresType.INTEGER, "oid", "lomowner");
    columnTypes("pg_parameter_acl", PostgresType.INTEGER, "oid");
    columnTypes("pg_settings", PostgresType.BOOLEAN, "pending_restart");
    columnTypes("pg_transform", PostgresType.INTEGER, "oid", "trftype", "trflang");
    columnTypes("pg_partitioned_table", PostgresType.INTEGER, "partrelid", "partnatts", "partdefid");
    columnTypes("pg_partitioned_table", PostgresType.CHAR, "partstrat");
    columnTypes("pg_seclabels", PostgresType.INTEGER, "objoid", "classoid", "objsubid", "objnamespace");
    columnTypes("pg_init_privs", PostgresType.INTEGER, "objoid", "classoid", "objsubid");
    columnTypes("pg_init_privs", PostgresType.CHAR, "privtype");

    // The three lists name the same relations in three places: a relation answered with no rows must be read by the join path,
    // and the join path must know its columns. A drift fails the class here rather than as a refusal in a client.
    for (final String relation : JOINED_RELATIONS)
      if (!RELATIONS.containsKey(relation))
        throw new IllegalStateException("Joined catalog relation '" + relation + "' has no columns");
    for (final String relation : NEVER_HAVE_ROWS.keySet())
      if (!JOINED_RELATIONS.contains(relation))
        throw new IllegalStateException("Catalog relation '" + relation + "' with no rows is not read by the join path");
  }

  private static void columnTypes(final String relation, final PostgresType type, final String... columns) {
    final Set<String> declared = RELATIONS.get(relation);
    final Map<String, PostgresType> types = COLUMN_TYPES.computeIfAbsent(relation, r -> new HashMap<>());
    for (final String column : columns) {
      if (declared == null || !declared.contains(column))
        throw new IllegalStateException("Catalog relation '" + relation + "' has no column '" + column + "' to type");
      types.put(column, type);
    }
  }

  /** The type that PostgreSQL 18 gives a column of a statistics view, {@code name} aside, which is announced as a varchar here. */
  private static PostgresType statisticType(final String column) {
    if (column.endsWith("name") || column.endsWith("_wal"))
      return PostgresType.VARCHAR;
    if (column.endsWith("relid") || "datid".equals(column) || "numbackends".equals(column))
      return PostgresType.INTEGER;
    if (column.startsWith("last_") || "stats_reset".equals(column) || "checksum_last_failure".equals(column))
      return PostgresType.TIMESTAMPTZ;
    return column.endsWith("_time") ? PostgresType.DOUBLE : PostgresType.LONG;
  }

  private PostgresCatalog() {
  }

  /** An answer over a closed set of rows, for {@link PostgresTypeCatalog}: pg_type's rows are its built-in types. */
  static Answer answer(final LinkedHashMap<String, PostgresType> columns, final List<Map<String, Object>> rows) {
    return new Answer(columns, rows, true);
  }

  /** The type a column of a modelled relation is announced with: see {@link #COLUMN_TYPES}. */
  static PostgresType declaredType(final String relation, final String column) {
    final Map<String, PostgresType> types = COLUMN_TYPES.get(relation);
    final PostgresType type = types == null ? null : types.get(column);
    return type != null ? type : PostgresType.VARCHAR;
  }

  /** The names of the relations this catalog models, for a test that holds every one of them to the same contract. */
  static Set<String> modelledRelations() {
    return Collections.unmodifiableSet(RELATIONS.keySet());
  }

  /** The modelled relations that hold no row whatever the schema, each with why no row is the truth (issue #11023). */
  static Map<String, String> noRowRelations() {
    return NEVER_HAVE_ROWS;
  }

  /**
   * A cheap pre-filter, so that an ordinary query pays a substring scan rather than a tokenizer pass. Every
   * emulated relation is either under {@code information_schema} or named {@code pg_something}.
   */
  public static boolean mightBeCatalogQuery(final String query) {
    return containsIgnoreCase(query, "pg_") || containsIgnoreCase(query, "information_schema");
  }

  /**
   * Whether {@link #resolve} may answer the query: a catalog query, or a set operation, which ArcadeDB's SQL has
   * no syntax for (issue #10228) - psqlodbc's {@code SQLTables(SQL_ALL_TABLE_TYPES)} is a UNION over literals and
   * names no catalog relation at all. A set operation whose arms this catalog cannot evaluate is still handed on.
   */
  public static boolean mightBeAnswered(final String query) {
    return mightBeCatalogQuery(query) || mightBeSetOperation(query);
  }

  /**
   * Whether answering the query takes any work here: {@link #mightBeAnswered}, less a statement that is no SELECT and merely
   * holds a set-operation word ({@code INSERT ... 'every row except one'}), which nothing in this catalog reads.
   */
  static boolean mightBeEvaluated(final String query) {
    // startsAsQuery first: it reads a few characters, where the search for the words reads the whole statement
    return mightBeCatalogQuery(query) || startsAsQuery(query) && mightBeSetOperation(query);
  }

  /**
   * A single pass for the three set-operation keywords as whole words, so an ordinary query pays one scan rather
   * than three, and a name that merely contains one - {@code exceptions}, {@code reunion} - is not tokenized for it.
   */
  private static boolean mightBeSetOperation(final String query) {
    final int length = query.length();
    for (int i = 0; i < length; i++) {
      final int word = switch (query.charAt(i)) {
        case 'u', 'U' -> query.regionMatches(true, i, "union", 0, 5) ? 5 : 0;
        case 'i', 'I' -> query.regionMatches(true, i, "intersect", 0, 9) ? 9 : 0;
        case 'e', 'E' -> query.regionMatches(true, i, "except", 0, 6) ? 6 : 0;
        default -> 0;
      };
      if (word > 0 && (i == 0 || !isIdentifierPart(query.charAt(i - 1))) && (i + word == length
          || !isIdentifierPart(query.charAt(i + word))))
        return true;
    }
    return false;
  }

  private static boolean startsAsQuery(final String query) {
    int i = 0;
    while (i < query.length() && Character.isWhitespace(query.charAt(i)))
      ++i;
    return i < query.length() && (query.charAt(i) == '(' || query.regionMatches(true, i, "select", 0, 6));
  }

  private static boolean isIdentifierPart(final char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '$';
  }

  /**
   * The name a column is announced under. The rows of an answer are maps keyed by column, and a projection may
   * name two columns alike - {@code SELECT NULL, NULL, relkind} is two {@code ?column?}s, and psqlodbc reads the
   * third column of exactly that query (issue #10228). So the second one is keyed {@code "?column?\0" + n}: NUL
   * can be neither in an identifier nor in a RowDescription field name, which is a C string, so what precedes it
   * is always the name, and no client-written name can ever collide with such a key.
   */
  public static String announcedName(final String column) {
    final int marker = column.indexOf('\0');
    return marker < 0 ? column : column.substring(0, marker);
  }

  /**
   * The keys a projection carries its columns under, see {@link #announcedName}. A name that is used again is keyed after the
   * number of its copies so far, so finding the key of a copy costs the same whether it is the second or the thousandth.
   */
  private static final class ColumnKeys {
    private final Set<String>          used   = new HashSet<>();
    private final Map<String, Integer> copies = new HashMap<>();

    String unique(final String name) {
      if (used.add(name))
        return name;
      for (int n = copies.getOrDefault(name, 2); ; n++) {
        final String key = name + '\0' + n;
        if (used.add(key)) {
          copies.put(name, n + 1);
          return key;
        }
      }
    }
  }

  static boolean containsIgnoreCase(final String text, final String search) {
    final int limit = text.length() - search.length();
    for (int i = 0; i <= limit; i++)
      if (text.regionMatches(true, i, search, 0, search.length()))
        return true;
    return false;
  }

  /**
   * Answers a catalog query.
   *
   * @param parameters the values bound to the query's {@code $n} placeholders, which the JDBC driver uses for
   *                   every name pattern it filters by, so the filter cannot be applied without them
   *
   * @return null when the query is not about an emulated catalog relation and the caller must go on with its
   * normal dispatch; {@link #DECLINED} when it is one but its shape cannot be answered honestly; otherwise
   * the columns and rows to send.
   */
  public static Answer resolve(final String query, final Database database, final String userName,
      final Object... parameters) {
    return resolveForSession(query, database, userName, null, parameters);
  }

  /**
   * {@link #resolve} for a connection whose run-time parameters {@code pg_settings} lists (issue #10591).
   *
   * @param settings the parameters of the connection, null for a server's defaults as a fresh connection sees them
   */
  static Answer resolveForSession(final String query, final Database database, final String userName,
      final PostgresSessionSettings settings, final Object... parameters) {
    return resolveForStatement(query, database, userName, settings, false, parameters);
  }

  /**
   * {@link #resolveForSession} for a statement that runs in a given language (fork issue #10, decision of 2026-11-24): the
   * relational names are seen per statement, by the language it runs in. A statement of the {@code postgresql} language
   * ({@code relational}) sees the tables, columns, keys and indexes of the relational view of the engine (the columns of
   * {@code SELECT *}, {@code id} or {@code rid}, {@code source_id} and {@code target_id}, a primary key, foreign keys), and reads
   * {@code information_schema} from the language: such a statement is not answered here, it goes on to the language, whose seven
   * views come from the same view. Every other statement is answered as it always was, from the types and their properties.
   */
  static Answer resolveForStatement(final String query, final Database database, final String userName,
      final PostgresSessionSettings settings, final boolean relational, final Object... parameters) {
    if (query == null || database == null)
      return null;

    final boolean catalogNamed = mightBeCatalogQuery(query);
    if (!catalogNamed && !mightBeSetOperation(query))
      return null;
    // A set operation naming no catalog relation is a SELECT, possibly parenthesised: an INSERT or a batch whose
    // data merely contains the word is not tokenized for it.
    if (!catalogNamed && !startsAsQuery(query))
      return null;

    List<PostgresCatalogToken> tokens = PostgresCatalogToken.tokenize(query);
    if (tokens == null || tokens.isEmpty())
      return null;

    // A trailing statement terminator is not part of the statement.
    while (!tokens.isEmpty() && tokens.get(tokens.size() - 1).isSymbol(";"))
      tokens.remove(tokens.size() - 1);

    substituteParameters(tokens, parameters);
    tokens = withoutPartitionAncestors(plainSpellings(tokens));

    // the information_schema of a statement of the language is the language's own, one source for the columns and the keys. A
    // statement that also reads the catalog, which the language does not have (the join of information_schema.columns with
    // pg_attribute and pg_attrdef that an ORM sends, C26 of the agent measure, fork issue #247), is answered here, with the rows of
    // the language's views (see languageView); one that this catalog cannot answer goes on to the language as before
    if (relational && namesInformationSchema(tokens)) {
      if (!namesCatalog(tokens))
        return null;
      requireRelations(tokens, database, userName, settings);
      final Answer answer = resolveBounded(tokens, context(database, userName, settings, true), false);
      return answer == null || answer == DECLINED ? null : textOfVectors(answer);
    }
    if (relational)
      requireRelations(tokens, database, userName, settings);
    // a statement of the language that names nothing of the catalog is the language's, a set operation of constants among them
    // (fork issue #278): this catalog reads a literal by its text and passes over its casts
    if (relational && !namesCatalog(tokens))
      return null;

    if (!catalogNamed) {
      // Reached only for being a set operation: anything this catalog cannot evaluate is the SQL engine's to
      // answer - with its own error, rather than with the empty result set a declined catalog query gets.
      if (!containsSetOperation(tokens))
        return null;
      final Answer answer = resolveBounded(tokens, context(database, userName, settings, relational), true);
      return answer == DECLINED ? null : textOfVectors(answer);
    }

    return textOfVectors(resolveBounded(tokens, context(database, userName, settings, relational), false));
  }

  /**
   * psql lists the constraints that refer to a table (the "Referenced by" of {@code \d}) with
   * {@code confrelid IN (SELECT pg_partition_ancestors('oid') UNION ALL VALUES ('oid'::regclass))}. No relation of this catalog is a
   * partition, so the first arm has no row: it is dropped, and the {@code VALUES} of one column is read as the {@code SELECT} of
   * its expression, which this catalog evaluates. Without it the filter was unreadable, which keeps every row, and the list had every
   * foreign key of the database (a foreign key is the first constraint of kind {@code f} to be listed).
   */
  private static List<PostgresCatalogToken> withoutPartitionAncestors(final List<PostgresCatalogToken> tokens) {
    final List<PostgresCatalogToken> result = new ArrayList<>(tokens.size());
    int i = 0;
    while (i < tokens.size()) {
      // the function name follows SELECT, with or without its schema
      final int name = i + 3 < tokens.size() && tokens.get(i + 1).isKeyword("pg_catalog") && tokens.get(i + 2).isSymbol(".") ? i + 3 : i + 1;
      if (tokens.get(i).isKeyword("SELECT") && name + 1 < tokens.size() && tokens.get(name).isKeyword("pg_partition_ancestors")
          && tokens.get(name + 1).isSymbol("(")) {
        final int close = closingParenthesis(tokens, name + 1);
        if (close > 0 && close + 3 < tokens.size() && tokens.get(close + 1).isKeyword("UNION") && tokens.get(close + 2).isKeyword("ALL")
            && tokens.get(close + 3).isKeyword("VALUES") && close + 4 < tokens.size() && tokens.get(close + 4).isSymbol("(")) {
          final int valuesClose = closingParenthesis(tokens, close + 4);
          if (valuesClose > 0) {
            result.add(tokens.get(i));
            result.addAll(tokens.subList(close + 5, valuesClose));
            i = valuesClose + 1;
            continue;
          }
        }
      }
      result.add(tokens.get(i));
      ++i;
    }
    return result;
  }

  /** The position of the parenthesis that closes the one at {@code open}, or -1. */
  private static int closingParenthesis(final List<PostgresCatalogToken> tokens, final int open) {
    int depth = 0;
    for (int i = open; i < tokens.size(); i++) {
      if (tokens.get(i).isSymbol("("))
        ++depth;
      else if (tokens.get(i).isSymbol(")") && --depth == 0)
        return i;
    }
    return -1;
  }

  private static Context context(final Database database, final String userName, final PostgresSessionSettings settings,
      final boolean relational) {
    return new Context(database, userName, settings != null ? settings : new PostgresSessionSettings(), relational);
  }

  /**
   * PostgreSQL reads {@code 'name'::regclass} when it reads the statement and fails for a name that no relation has
   * ({@code 42P01}), whether or not a row is ever compared with it. A statement of the {@code postgresql} language answers the
   * same, and not with the empty result that reads as "the table has no such rows".
   */
  private static void requireRelations(final List<PostgresCatalogToken> tokens, final Database database, final String userName,
      final PostgresSessionSettings settings) {
    Context context = null;
    for (int i = 0; i < tokens.size(); i++) {
      if (tokens.get(i).type != PostgresCatalogToken.Type.STRING)
        continue;
      final boolean cast = i + 1 < tokens.size() && tokens.get(i + 1).isSymbol("::") && isRegclass(tokens, i + 2);
      final boolean function = i >= 2 && tokens.get(i - 2).isKeyword("CAST") && tokens.get(i - 1).isSymbol("(")
          && i + 1 < tokens.size() && tokens.get(i + 1).isKeyword("AS") && isRegclass(tokens, i + 2);
      if (cast || function) {
        if (context == null)
          context = context(database, userName, settings, true);
        RowResolver.regClass(List.of(tokens.get(i).text), context, true);
      }
    }
  }

  /** Whether the tokens from {@code start} name the type {@code regclass}, bare or in {@code pg_catalog}, and no array of it. */
  private static boolean isRegclass(final List<PostgresCatalogToken> tokens, final int start) {
    int i = start;
    if (i + 2 < tokens.size() && tokens.get(i).isKeyword("pg_catalog") && tokens.get(i + 1).isSymbol("."))
      i += 2;
    return i < tokens.size() && tokens.get(i).isKeyword("regclass")
        && (i + 1 >= tokens.size() || !tokens.get(i + 1).isSymbol("["));
  }

  /**
   * Whether the statement names the catalog outside its string literals: a name, quoted or not, that starts with {@code pg_}.
   * The {@code pg_catalog} in front of the type of a cast is the exception, see {@link #qualifiesCastType}.
   */
  private static boolean namesCatalog(final List<PostgresCatalogToken> tokens) {
    for (int i = 0; i < tokens.size(); i++) {
      final PostgresCatalogToken token = tokens.get(i);
      if ((token.type == PostgresCatalogToken.Type.IDENTIFIER || token.type == PostgresCatalogToken.Type.QUOTED_IDENTIFIER)
          && token.text.regionMatches(true, 0, "pg_", 0, 3) && !qualifiesCastType(tokens, i))
        return true;
    }
    return false;
  }

  /**
   * Whether the token at {@code i} is the {@code pg_catalog} of {@code ::pg_catalog.t} or {@code CAST(x AS pg_catalog.t)}, which
   * names a type and reads nothing of the catalog. Not for a {@code reg} type, such as {@code regclass}, which looks a name up.
   */
  private static boolean qualifiesCastType(final List<PostgresCatalogToken> tokens, final int i) {
    return i > 0 && i + 2 < tokens.size() && tokens.get(i).isKeyword(PG_CATALOG_SCHEMA) && tokens.get(i + 1).isSymbol(".")
        && (tokens.get(i - 1).isSymbol("::") || tokens.get(i - 1).isKeyword("AS"))
        && !tokens.get(i + 2).text.regionMatches(true, 0, "reg", 0, 3);
  }

  /**
   * Whether the statement reads a relation of {@code information_schema}: the word as a schema name (not a string literal, not part
   * of a longer name) in front of a name that is no function call. The function {@code information_schema._pg_expandarray(...)} is
   * not a view of the language: the JDBC driver calls it in {@code getPrimaryKeys} and {@code getIndexInfo}, over {@code pg_index}.
   */
  private static boolean namesInformationSchema(final List<PostgresCatalogToken> tokens) {
    for (int i = 0; i < tokens.size(); i++) {
      if (!tokens.get(i).isKeyword("information_schema"))
        continue;
      final boolean qualified = i + 2 < tokens.size() && tokens.get(i + 1).isSymbol(".");
      final boolean call = qualified && i + 3 < tokens.size() && tokens.get(i + 3).isSymbol("(");
      if (!call)
        return true;
    }
    return false;
  }

  /**
   * Answers a session probe: a top-level SELECT with no FROM that names {@code pg_catalog} or {@code pg_type} as an identifier -
   * {@code SELECT pg_catalog.set_config('search_path', '', false)}, {@code SELECT pg_catalog.pg_backend_pid()} - which
   * {@link #resolve} leaves alone and ArcadeDB's SQL engine cannot read, since it takes {@code pg_catalog.f()} for a method call.
   * The projection is evaluated as the one row PostgreSQL answers. One this catalog cannot evaluate - a function it does not model,
   * an argument it cannot read - is {@link #DECLINED}, and the caller refuses it with {@link #refusalOfProbe()} (issue #10883): the
   * empty result set it was given before read as a success that answered nothing, where PostgreSQL answers exactly one row or an
   * error. A probe that spends more work than a statement may is refused with {@link WorkLimitExceeded}, as a catalog query is.
   * <p>
   * Decided on the tokens, never on the text (issue #10695): a statement that is not a SELECT, a SELECT with a FROM, and one that
   * merely holds the words in a string literal are not probes, and go on to the SQL engine. A substring test here once dropped
   * every INSERT whose literal said "pg_catalog" and acknowledged it as {@code INSERT 0 0}.
   *
   * @return null when the statement is not such a probe; {@link #DECLINED} when it is one this catalog cannot evaluate
   */
  public static Answer resolveProbe(final String query, final Database database, final String userName,
      final PostgresSessionSettings settings, final Object... parameters) {
    return resolveProbeForStatement(query, database, userName, settings, false, parameters);
  }

  /** {@link #resolveProbe} for a statement of a language: a {@code relational} one is answered as the {@code postgresql} language. */
  static Answer resolveProbeForStatement(final String query, final Database database, final String userName,
      final PostgresSessionSettings settings, final boolean relational, final Object[] parameters) {
    // The substrings are only a cheap pre-filter; the tokens decide. Not startsAsQuery: a probe may open with a comment
    if (query == null || database == null || !(containsIgnoreCase(query, PG_CATALOG_SCHEMA) || containsIgnoreCase(query,
        "pg_type")))
      return null;

    List<PostgresCatalogToken> tokens = PostgresCatalogToken.tokenize(query);
    if (tokens == null || !namesCatalogSchema(tokens))
      return null;

    while (!tokens.isEmpty() && tokens.get(tokens.size() - 1).isSymbol(";"))
      tokens.remove(tokens.size() - 1);

    substituteParameters(tokens, parameters);
    tokens = unwrapParentheses(plainSpellings(tokens));
    if (tokens.isEmpty() || !tokens.get(0).isKeyword("SELECT") || SetOperation.split(tokens) != null)
      return null;

    final Statement statement = Statement.split(tokens);
    if (statement == null || statement.from != null)
      return null;

    final Answer answer;
    try {
      answer = project(statement, List.of(), List.of(new Row()), context(database, userName, settings, relational), Map.of(), true, null);
    } catch (final HiddenRelation e) {
      return DECLINED;
    } catch (final PostgresCatalogExpression.BudgetExceeded e) {
      throw new WorkLimitExceeded();
    }
    return answer != null && answer.rows != null ? textOfVectors(answer) : DECLINED;
  }

  /**
   * The refusal of a session probe {@link #resolveProbe} answered {@link #DECLINED} (issue #10883). It names no relation, as a
   * FROM-less probe reads none: what it could not evaluate is its projection.
   */
  public static UnsupportedCatalogQuery refusalOfProbe() {
    return new UnsupportedCatalogQuery(
        "This session probe calls a catalog function, or passes it an argument, that this server does not evaluate");
  }

  /**
   * Whether the statement calls a function of a sequence by its full name, as {@code pg_dump} writes
   * {@code SELECT pg_catalog.setval('public.t_id_seq', 3, true)}: the {@code postgresql} language runs it (fork issue #828).
   */
  static boolean callsSequenceFunction(final String query) {
    final List<PostgresCatalogToken> tokens = PostgresCatalogToken.tokenize(query);
    for (int i = 0; tokens != null && i + 3 < tokens.size(); i++)
      if (tokens.get(i).isKeyword(PG_CATALOG_SCHEMA) && tokens.get(i + 1).isSymbol(".") && tokens.get(i + 3).isSymbol("("))
        for (final String function : SEQUENCE_FUNCTIONS)
          if (tokens.get(i + 2).isKeyword(function))
            return true;
    return false;
  }

  private static final List<String> SEQUENCE_FUNCTIONS = List.of("nextval", "setval", "currval", "lastval",
      "pg_get_serial_sequence");

  /** Whether {@code pg_catalog} or {@code pg_type} is a word of the statement, rather than part of a string literal or a longer name. */
  private static boolean namesCatalogSchema(final List<PostgresCatalogToken> tokens) {
    for (final PostgresCatalogToken token : tokens)
      if (token.isKeyword(PG_CATALOG_SCHEMA) || token.isKeyword("pg_type"))
        return true;
    return false;
  }

  /**
   * The answer with its {@code int2vector} and {@code oidvector} values (an index's {@code indkey}) as the text a client reads
   * them as, the values separated by a space. Done on the answer of the statement, not of a derived table or a sub-select: those
   * go on reading them as the arrays they are, so that {@code indkey[0]} is the first key.
   */
  private static Answer textOfVectors(final Answer answer) {
    if (answer == null || answer.rows == null)
      return answer;
    for (final Map<String, Object> row : answer.rows)
      for (final Map.Entry<String, Object> column : row.entrySet())
        if (column.getValue() instanceof PostgresCatalogIndexes.Vector
            || column.getValue() instanceof PostgresCatalogIndexes.CheckBin
            || column.getValue() instanceof PostgresCatalogIndexes.PredicateBin)
          column.setValue(column.getValue().toString());
    return answer;
  }

  /**
   * Resolves a whole statement. One that spends more work than it may (see {@link #WORK_BUDGET}) is refused with
   * {@link WorkLimitExceeded} rather than declined: an empty answer would read as "no such relation", which is not
   * what happened. A set operation naming no catalog relation is handed back to the SQL engine instead.
   */
  private static Answer resolveBounded(final List<PostgresCatalogToken> tokens, final Context context,
      final boolean nested) {
    try {
      return resolveStatement(tokens, context, null, nested);
    } catch (final HiddenRelation e) {
      return DECLINED;
    } catch (final PostgresCatalogExpression.BudgetExceeded e) {
      if (nested)
        return null;
      throw new WorkLimitExceeded();
    }
  }

  /**
   * The highest {@code $n} placeholder the query names, which is how many values must be bound to it.
   */
  static int countPlaceholders(final String query) {
    final List<PostgresCatalogToken> tokens = PostgresCatalogToken.tokenize(query);
    if (tokens == null)
      return 0;

    int highest = 0;
    for (final PostgresCatalogToken token : tokens) {
      if (token.type != PostgresCatalogToken.Type.SYMBOL || token.text.length() < 2 || token.text.charAt(0) != '$')
        continue;
      try {
        highest = Math.max(highest, Integer.parseInt(token.text.substring(1)));
      } catch (final NumberFormatException e) {
        // not a placeholder
      }
    }
    return highest;
  }

  /**
   * Replaces every {@code $n} placeholder with the literal the client bound to it. The catalog is answered
   * with the parameter values in hand rather than at Parse time, because the driver's table and column lists
   * put their name filters in parameters: without this, {@code getColumns("Article")} would be answered with
   * every column of every type.
   * <p>
   * A parameter that is not bound yet is not in {@code parameters} at all: the array is shorter than the statement's placeholders
   * while a Parse or a Describe has no values, so a null element is always a NULL the client bound.
   */
  private static void substituteParameters(final List<PostgresCatalogToken> tokens, final Object[] parameters) {
    if (parameters == null || parameters.length == 0)
      return;

    for (int i = 0; i < tokens.size(); i++) {
      final PostgresCatalogToken token = tokens.get(i);
      if (token.type != PostgresCatalogToken.Type.SYMBOL || token.text.length() < 2 || token.text.charAt(0) != '$')
        continue;

      final int index;
      try {
        index = Integer.parseInt(token.text.substring(1));
      } catch (final NumberFormatException e) {
        continue;
      }

      if (index < 1 || index > parameters.length)
        continue;

      // A NULL the client bound is the value NULL, not a parameter with no value yet: pgjdbc binds one for the schema of a type
      // name written without any, and left in place it made the lookup unreadable and so refused (issue #13730)
      final Object value = parameters[index - 1];
      final PostgresCatalogToken literal = value == null ? PostgresCatalogToken.keyword("NULL") : PostgresCatalogToken.literal(value);
      if (literal != null)
        tokens.set(i, literal);
    }
  }

  /**
   * @param outer  the resolver of the row a sub-select is correlated to, null for a statement that is not one
   * @param nested whether the statement is part of another one - a set-operation arm, a derived table, a
   *               sub-select - where a SELECT with no FROM is a row of literals this catalog evaluates. At the
   *               top level such a SELECT is not a catalog query, and is left to the SQL engine as it always was.
   */
  private static Answer resolveStatement(final List<PostgresCatalogToken> tokens, final Context context,
      final RowResolver outer, final boolean nested) {
    if (!context.enter())
      return DECLINED;
    try {
      return resolveNested(unwrapParentheses(tokens), context, outer, nested);
    } finally {
      context.exit();
    }
  }

  private static Answer resolveNested(final List<PostgresCatalogToken> tokens, final Context context,
      final RowResolver outer, final boolean nested) {
    final SetOperation setOperation = SetOperation.split(tokens);
    if (setOperation != null)
      return resolveSetOperation(setOperation, context, outer);

    if (tokens.isEmpty() || !tokens.get(0).isKeyword("SELECT"))
      // Not a SELECT at all: a WITH, an INSERT, something else entirely. If it reads or writes an emulated relation it is
      // still a catalog query, and answering it is not this class's job either way. Only as a relation, though: a column the
      // user called pg_type, in an INSERT or a CREATE PROPERTY, is not a catalog relation (issue #10695).
      return namesAnEmulatedRelation(tokens, true) ? DECLINED : null;

    final Statement statement = Statement.split(tokens);
    if (statement == null)
      return namesAnEmulatedRelation(tokens) ? DECLINED : null;

    if (statement.from == null) {
      // a relation that only the language lists is read through a sub-select too (fork issue #946): the engine has no such relation
      if (!nested && !(context.relational && namesALanguageRelation(tokens)))
        // A FROM-less SELECT reads a catalog relation only through a sub-select's FROM; a column alias such as
        // SELECT 1 AS pg_type reads none (issue #10695)
        return namesAnEmulatedRelation(tokens, true) ? DECLINED : null;
      // A row of literals - an arm of psqlodbc's UNION of relkinds, a sub-select's SELECT 1: one row, no relation.
      return project(statement, List.of(), List.of(new Row()), context, Map.of(), true, outer);
    }

    final List<FromEntry> from = parseFrom(statement.from);
    if (from == null || from.isEmpty())
      return namesAnEmulatedRelation(tokens) ? DECLINED : null;

    if (shadowedByUserType(from, context))
      return null;
    if (readsJoinedRelation(from, nested, context.relational) || readsNoEntry(statement, from))
      return resolveJoined(statement, from, context, outer);

    final Map<String, Collection<String>> columnsByRelation = new LinkedHashMap<>();
    final List<Row> rows;
    boolean toleratesUnreadableFilter = true;

    if (from.size() == 1 && from.get(0).derived != null) {
      // A derived table: the inner SELECT is the catalog query and this one is a filter over its output. The
      // JDBC driver's column list is written this way, so answering it means answering both levels.
      final Answer inner = resolveStatement(from.get(0).derived, context, outer, true);
      if (inner == null || inner.rows == null)
        return inner == null ? null : DECLINED;

      // The inner query decides how its own rows may be filtered, and the outer WHERE reads those same
      // rows: a sub-select over pg_type must not become the way to get the permissive filter back.
      toleratesUnreadableFilter = !inner.filtersExactly;

      final String name = from.get(0).alias == null ? "" : from.get(0).alias;
      rows = new ArrayList<>(inner.rows.size());
      for (final Map<String, Object> innerRow : inner.rows)
        rows.add(new Row().withAll(name, innerRow));
      columnsByRelation.put(name, inner.columns.keySet());
      final FromEntry derived = new FromEntry(name, null, from.get(0).alias, null, Join.FIRST);
      derived.derivedArrays = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
      derived.derivedArrays.addAll(inner.arrayColumns);
      from.set(0, derived);
    } else {
      Family family = null;
      for (final FromEntry entry : from) {
        if (entry.function != null)
          // A table function is read only by the join path (readsJoinedRelation), which did not take this statement: it reads a
          // relation this catalog does not model, so it is a catalog query that cannot be answered only when it names one
          return namesAnEmulatedRelation(tokens) ? DECLINED : null;

        if (entry.derived != null)
          // A derived table joined to something else is read by the join path (readsJoinedRelation); what is left here is one
          // that path did not take, which is past what a catalog emulation should be pretending to do.
          return DECLINED;

        if (!RELATIONS.containsKey(entry.relation)) {
          // A relation this catalog does not model. A type the user created is not one - even when its name
          // starts with pg_ - so the query belongs to the SQL engine; a genuine PostgreSQL catalog relation
          // is a catalog query that cannot be answered.
          if (context.database().getSchema().existsType(entry.relation)
              || (entry.writtenAs != null && context.database().getSchema().existsType(entry.writtenAs)))
            return null;
          return isCatalogRelationName(entry.relation) ? DECLINED : null;
        }

        // COLUMNS wins over TABLES wins over SCHEMAS: a query joining pg_class to pg_attribute is asking about
        // the columns, and the rows it wants are one per column rather than one per table.
        final Family entryFamily = FAMILIES.get(entry.relation);
        if (entryFamily != null)
          family = mostSpecific(family, entryFamily);

        columnsByRelation.put(entry.relation, RELATIONS.get(entry.relation));
      }

      if (family == null)
        return DECLINED;

      // The permissive-WHERE rule rests on every row being one of the user's own types in the one database
      // this connection is bound to, so a predicate that cannot be read can only be excluding rows this
      // catalog never produced. pg_type breaks that premise: its rows are a fixed set of built-in types, and
      // a filter over them selects a real subset. Answering "every type" to "the type named hstore" is the
      // fabricated system-catalog row this class exists to avoid - psycopg asks exactly that and fails with
      // "found 23 different types named hstore" - so here an unreadable predicate declines instead.
      toleratesUnreadableFilter = family != Family.TYPES;

      rows = context.rows(family);
    }

    context.charge(rows.size());
    chargeUnjoinedEntries(statement, from, rows.size(), context);

    return project(statement, from, rows, context, columnsByRelation, toleratesUnreadableFilter, outer);
  }

  /**
   * Whether a statement over two or more relations this catalog models reads no column of any of them: {@code select count(*) from
   * pg_class, pg_namespace}, {@code select 1 from ...}. All it can answer is how many rows the FROM clause has, and that is the
   * product of its entries (issue #10839), which only {@link #resolveJoined} computes: the one-row-per-entity path answers one row
   * per entity of the most specific family, and every other entry reads the map of that same row.
   * <p>
   * A statement that reads a column of an entry stays on the one-row-per-entity path, whose family ranking decides what such a
   * statement is about; {@link #chargeUnjoinedEntries} then makes the work budget see the product of the entries it does not join.
   * Which entry a name reads is decided by {@link #markReads}, which errs towards "read": a misjudged entry keeps the statement on
   * the path it was answered by before.
   */
  private static boolean readsNoEntry(final Statement statement, final List<FromEntry> from) {
    if (from.size() < 2)
      return false;
    for (final FromEntry entry : from)
      if (entry.derived != null || entry.function != null || !RELATIONS.containsKey(entry.relation))
        return false;

    final boolean[] read = new boolean[from.size()];
    markReads(statement.projection, from, read, true);
    markReads(statement.where, from, read, false);
    markReads(statement.groupBy, from, read, false);
    markReads(statement.orderBy, from, read, false);
    for (final FromEntry entry : from) {
      markReads(entry.on, from, read, false);
      markUsing(entry, from, read);
    }
    for (final boolean entryRead : read)
      if (entryRead)
        return false;
    return true;
  }

  /**
   * Charges the work budget with the rows PostgreSQL would produce for the entries of a statement that no condition joins to any
   * other entry (issue #10839), on top of the {@code entityRows} already charged. The one-row-per-entity path answers such a
   * statement with one row per entity, the unjoined entries reading the map of that row rather than multiplying it: until a
   * statement of that shape is answered with PostgreSQL's rows, one whose product is more than a statement may spend is refused
   * with {@link WorkLimitExceeded} instead of being answered with far fewer rows than it asked for.
   * <p>
   * A condition joins the entries it reads, a conjunct of the WHERE clause, of an ON condition or a column of a USING list, when it
   * reads at least two of them. Which entry a name reads is decided by {@link #markReads}, which errs towards "read": a condition
   * misjudged as joining two entries charges less, never more.
   */
  private static void chargeUnjoinedEntries(final Statement statement, final List<FromEntry> from, final int entityRows,
      final Context context) {
    if (from.size() < 2)
      return;

    final boolean[] joined = new boolean[from.size()];
    final boolean[] read = new boolean[from.size()];
    if (statement.where != null)
      for (final List<PostgresCatalogToken> conjunct : splitConjuncts(statement.where))
        markJoined(conjunct, from, read, joined);
    for (final FromEntry entry : from) {
      if (entry.on != null)
        for (final List<PostgresCatalogToken> conjunct : splitConjuncts(entry.on))
          markJoined(conjunct, from, read, joined);
      if (entry.using != null) {
        Arrays.fill(read, false);
        markUsing(entry, from, read);
        joinIfSeveral(read, joined);
      }
    }

    boolean anyJoined = false;
    for (final boolean entryJoined : joined)
      anyJoined |= entryJoined;

    // What the joined entries produce is taken to be the entity rows: the product of the others multiplies it
    long product = anyJoined ? entityRows : 1;
    for (int i = 0; i < from.size() && product <= WORK_BUDGET; i++)
      if (!joined[i])
        product *= context.joinRows(from.get(i).relation).size();

    if (product > entityRows)
      context.charge((int) Math.min(product - entityRows, WORK_BUDGET + 1));
  }

  private static void markJoined(final List<PostgresCatalogToken> conjunct, final List<FromEntry> from, final boolean[] read,
      final boolean[] joined) {
    Arrays.fill(read, false);
    markReads(conjunct, from, read, false);
    joinIfSeveral(read, joined);
  }

  private static void joinIfSeveral(final boolean[] read, final boolean[] joined) {
    int count = 0;
    for (final boolean entryRead : read)
      if (entryRead)
        ++count;
    if (count > 1)
      for (int i = 0; i < read.length; i++)
        joined[i] |= read[i];
  }

  /**
   * Marks the FROM entries the tokens of a clause read a column of. A qualified name reads the entry its qualifier names; an
   * unqualified one reads every entry whose relation has such a column, as it cannot tell which of them PostgreSQL would bind it
   * to; a {@code *} of the projection, but for the one of {@code count(*)}, reads them all. A sub-select's names are read as if
   * they were the statement's own, which can only mark more entries, never fewer.
   */
  private static void markReads(final List<PostgresCatalogToken> tokens, final List<FromEntry> from, final boolean[] read,
      final boolean projection) {
    if (tokens == null)
      return;
    final int size = tokens.size();
    for (int i = 0; i < size; i++) {
      final PostgresCatalogToken token = tokens.get(i);
      if (projection && token.isSymbol("*") && (i == 0 || !tokens.get(i - 1).isSymbol("("))) {
        Arrays.fill(read, true);
        return;
      }
      if (!isName(token) || (i > 0 && tokens.get(i - 1).isSymbol(".")))
        continue;

      final String name = token.text.toLowerCase(Locale.ENGLISH);
      if (i + 1 < size && tokens.get(i + 1).isSymbol(".")) {
        final int index = entryIndex(from, name);
        if (index >= 0)
          read[index] = true;
      } else
        markColumn(name, from, read);
    }
  }

  /** A USING list reads its columns in the entry it joins and in the earlier ones that have them. */
  private static void markUsing(final FromEntry entry, final List<FromEntry> from, final boolean[] read) {
    if (entry.using != null)
      for (final String column : entry.using)
        markColumn(column, from, read);
  }

  private static void markColumn(final String name, final List<FromEntry> from, final boolean[] read) {
    for (int j = 0; j < from.size(); j++) {
      final Set<String> columns = RELATIONS.get(from.get(j).relation);
      if (columns != null && columns.contains(name))
        read[j] = true;
    }
  }

  /**
   * Whether the FROM clause names one relation more than once (the relation names {@code parseFrom} reads are lowercased and
   * stripped of {@code pg_catalog.}). The one-row-per-entity model cannot represent that shape: a {@link Row} carries one map per
   * relation, so two aliases of it would read the same map, and
   * <ul>
   * <li>a second alias would answer with the first one's values;</li>
   * <li>one on the right of a LEFT JOIN would read NULL whenever its condition does not hold within that one shared row
   * ({@code arr.oid = t.typarray} never does), although the relation has the row it asks for (issue #10593);</li>
   * <li>one nothing reads would not multiply the rows, so {@code count(*)} over a self cross join would count one relation and the
   * work budget would never see the product.</li>
   * </ul>
   * Such a statement is answered by {@link #resolveJoined}, which binds every entry to its own rows, whether the query reads the
   * alias or not.
   * <p>
   * The self-join that matters most in practice - {@code FROM pg_type t, pg_type e WHERE t.oid = N AND t.typelem = e.oid}, the
   * JDBC driver's array-element lookup - is answered by {@link PostgresTypeCatalog}, which runs first and recognises it as its own
   * shape.
   */
  private static boolean readsOneRelationTwice(final List<FromEntry> from) {
    if (from.size() < 2)
      return false;
    final Set<String> relations = new HashSet<>();
    for (final FromEntry entry : from)
      if (entry.derived == null && entry.function == null && !relations.add(entry.relation))
        return true;
    return false;
  }

  /**
   * Whether the statement reads a relation of {@link #JOINED_RELATIONS} that a type of the user's has the name of: the type is
   * theirs, and the statement is the SQL engine's, as it is for every relation this catalog does not model.
   */
  private static boolean shadowedByUserType(final List<FromEntry> from, final Context context) {
    for (final FromEntry entry : from)
      if (entry.derived == null && entry.function == null && JOINED_RELATIONS.contains(entry.relation) && (context.database().getSchema()
          .existsType(entry.relation) || entry.writtenAs != null && context.database().getSchema().existsType(entry.writtenAs)))
        return true;
    return false;
  }

  /**
   * Whether the statement is answered by joining the rows of its FROM entries ({@link #resolveJoined}), and every relation it reads
   * is one this catalog models. It is, when it reads:
   * <ul>
   * <li>a relation of {@link #JOINED_RELATIONS};</li>
   * <li>a table function ({@code generate_series}, {@code unnest}, {@code generate_subscripts}), or a derived table that is joined to something else or has an
   * alias list for its columns - the shapes a driver's type lookup is written with (issue #10495);</li>
   * <li>one relation through two aliases, read or not, which the one-row-per-entity model cannot represent:
   * {@code pg_type t LEFT JOIN pg_type arr ON arr.oid = t.typarray} (see {@link #readsOneRelationTwice}).</li>
   * </ul>
   * The other path declines the second shape, and answers the third wrongly (issue #10593), so what it answers correctly is answered
   * as it was. A statement that reads no emulated relation at all is the join path's only when {@code nested}: a derived table or a
   * sub-select of a catalog query, whose rows come from a table function.
   */
  private static boolean readsJoinedRelation(final List<FromEntry> from, final boolean nested, final boolean relational) {
    boolean joined = false;
    boolean modelled = false;
    for (final FromEntry entry : from) {
      if (entry.function != null)
        joined = true;
      else if (entry.derived != null)
        joined |= from.size() > 1 || entry.columnAliases != null;
      else if (relational && (LANGUAGE_RELATIONS.containsKey(entry.relation) || isInformationSchemaView(entry.relation))) {
        modelled = true;
        joined = true;
      } else if (!RELATIONS.containsKey(entry.relation))
        return false;
      else {
        modelled = true;
        // the comments are rows of their own, which the ON condition of a join tells apart (fork issue #852)
        joined |= JOINED_RELATIONS.contains(entry.relation) || relational && "pg_description".equals(entry.relation);
      }
    }
    if (!joined)
      joined = readsOneRelationTwice(from);
    if (!joined)
      joined = typesLeftJoinedToClasses(from);
    // A subscript generator may read the only catalog relation through a derived table.
    // Leave ordinary queries over a single derived table on their original resolution path.
    return joined && (modelled || nested || from.stream().anyMatch(e -> "generate_subscripts".equals(e.function))
        && from.stream().anyMatch(e -> e.derived != null && namesAnEmulatedRelation(e.derived, true)));
  }

  /**
   * Whether the statement lists the types and reads the class of each from a {@code LEFT JOIN} to {@code pg_class}: {@code FROM
   * pg_type t LEFT OUTER JOIN pg_class c ON c.oid = t.typrelid}, which DBeaver writes for every type it reads (fork issue #141). The
   * one-row-per-entity path answers it with a row per class, because a class outranks a type there, so a type that has no class
   * (all but the row types of tables) is lost; the join path keeps every type and gives it the class it names, or none.
   */
  private static boolean typesLeftJoinedToClasses(final List<FromEntry> from) {
    if (from.isEmpty() || from.get(0).derived != null || !"pg_type".equals(from.get(0).relation))
      return false;
    for (final FromEntry entry : from)
      if (entry.derived == null && "pg_class".equals(entry.relation) && entry.join == Join.LEFT)
        return true;
    return false;
  }

  /**
   * Answers a statement that reads one relation more than once or reads a relation whose rows are not those of a table or a
   * column (issue #10473) - the indexes and constraints of the types - by joining the rows of its FROM entries
   * ({@link PostgresCatalogJoin}), each entry with its own, and then projecting what the join produced like any other statement.
   * <p>
   * The conditions of the WHERE clause and of the inner joins are split into conjuncts and each is evaluated as soon as the last
   * entry it reads is bound; the ON condition of a LEFT JOIN only decides whether a row of its entry matches. A RIGHT or FULL join
   * is declined, as it is for every other statement. The rows of the answer are the ones PostgreSQL's would be, minus the system
   * relations this catalog does not have.
   */
  private static Answer resolveJoined(final Statement statement, final List<FromEntry> from, final Context context,
      final RowResolver outer) {
    final int size = from.size();
    // before any row of any entry is read: see PostgresCatalogJoin.MAX_ENTRIES
    if (size > PostgresCatalogJoin.MAX_ENTRIES)
      throw new PostgresCatalogExpression.BudgetExceeded();

    // Build static inputs once. A table function may also depend on earlier inputs.
    final JoinedEntry[] entries = new JoinedEntry[size];
    for (int i = 0; i < size; i++) {
      final FromEntry entry = from.get(i);
      entries[i] = entry.function == null ? joinedEntry(entry, context, outer)
          : tableFunction(entry, from.subList(0, i), entries, context, outer);
      if (entries[i] == null)
        return DECLINED;
    }

    final Map<String, Collection<String>> columnsByRelation = new LinkedHashMap<>();
    // the rows of a type the catalog only has a fixed set of are a real subset a filter selects, see resolveNested
    boolean tolerant = true;
    boolean neverHasRows = false;
    for (int i = 0; i < size; i++) {
      final FromEntry entry = from.get(i);
      columnsByRelation.put(entry.relation, entries[i].columns());
      tolerant &= !entry.derivedFiltersExactly;
      if (entry.derived == null && entry.function == null) {
        tolerant &= FAMILIES.get(entry.relation) != Family.TYPES;
        neverHasRows |= NEVER_HAVE_ROWS.containsKey(entry.relation) && entry.join != Join.LEFT;
      }
    }

    final Projection projection = parseProjection(statement.projection, from, columnsByRelation, context);
    if (projection == null || readsMergedColumns(statement, from))
      return DECLINED;

    // The key each entry's columns are kept under in a row, so that two entries naming one relation read two rows
    final String[] keys = new String[size];
    final Set<String> keyed = new HashSet<>();
    for (int i = 0; i < size; i++)
      keys[i] = keyed.add(from.get(i).relation) ? from.get(i).relation : from.get(i).relation + '#' + i;

    // The entry an unqualified name belongs to: the first with such a column, as the resolver reads it
    final Map<String, Integer> owners = new HashMap<>();
    for (int i = 0; i < size; i++)
      for (final String column : entries[i].columns())
        owners.putIfAbsent(column.toLowerCase(Locale.ENGLISH), i);
    // a system column is in no entry's columns, and is read at the level of its relation as any other
    final int tableOidSource = soleRelation(from);
    if (tableOidSource >= 0)
      owners.putIfAbsent("tableoid", tableOidSource);

    final List<PostgresCatalogExpression> where = new ArrayList<>();
    if (!readConjuncts(statement.where, where, tolerant))
      return DECLINED;
    final List<List<PostgresCatalogExpression>> matching = new ArrayList<>(size);
    for (int i = 0; i < size; i++) {
      final FromEntry entry = from.get(i);
      final List<PostgresCatalogExpression> own = new ArrayList<>();
      matching.add(own);
      if (entry.join == Join.RIGHT || entry.join == Join.FULL)
        return DECLINED;
      // USING (c) is the equality of the column with the first earlier entry that has it, written as an ON condition
      final List<PostgresCatalogToken> condition = entry.using != null ? usingCondition(i, from, entries) : entry.on;
      if (entry.using != null && condition == null)
        return DECLINED;
      if (condition == null)
        continue;
      // an inner join's condition filters like the WHERE clause; an outer join's decides what its entry matches
      if (!readConjuncts(condition, entry.join == Join.LEFT ? own : where, tolerant))
        return DECLINED;
    }

    final List<List<PostgresCatalogExpression>> atLevel = new ArrayList<>(size);
    for (int i = 0; i < size; i++)
      atLevel.add(new ArrayList<>());
    for (final PostgresCatalogExpression condition : where)
      atLevel.get(lastEntryRead(condition, from, owners)).add(condition);

    final PostgresCatalogJoin.Source[] sources = new PostgresCatalogJoin.Source[size];
    for (int i = 0; i < size; i++) {
      final FromEntry entry = from.get(i);
      final boolean outerJoin = entry.join == Join.LEFT;
      // Only a condition that decides which rows an entry matches finds them: a WHERE condition on an outer join's entry is
      // applied to the row the join produced, which may be the NULL one
      final List<PostgresCatalogExpression> candidates = outerJoin ? matching.get(i) : atLevel.get(i);
      final List<PostgresCatalogJoin.Access> accesses = new ArrayList<>();
      for (final PostgresCatalogExpression condition : candidates)
        accessesOf(condition, i, from, owners, accesses);
      sources[i] = new PostgresCatalogJoin.Source(entries[i].rows(), entries[i].nullRow(), outerJoin, matching.get(i), accesses,
          entries[i].perBinding());
    }

    final PostgresCatalogJoin.Evaluator evaluator = (expression, bound, nulled) -> {
      // every evaluation of a condition builds its row, and is charged for it as well as for the condition
      context.evaluated(JOIN_ROW_NODES + bound.length);
      final Row row = new Row();
      row.keys = keys;
      for (int i = 0; i < bound.length; i++)
        if (bound[i] != null)
          row.relations.put(keys[i], bound[i]);
      return expression.evaluateCharged(new RowResolver(row, nulled, from, context, outer));
    };

    final List<PostgresCatalogJoin.Binding> bindings;
    try {
      bindings = PostgresCatalogJoin.join(sources, atLevel, tolerant, evaluator, context::charge);
    } catch (final PostgresCatalogJoin.Declined e) {
      return DECLINED;
    }

    final List<Joined> surviving = new ArrayList<>(bindings.size());
    for (final PostgresCatalogJoin.Binding binding : bindings) {
      final Row row = new Row();
      row.keys = keys;
      for (int i = 0; i < size; i++)
        row.relations.put(keys[i], binding.rows()[i]);
      surviving.add(new Joined(row, binding.nulled()));
    }

    return finish(statement, projection, surviving, from, context, columnsByRelation, tolerant, outer, neverHasRows);
  }

  /**
   * What a join reads from one FROM entry.
   *
   * @param columns the names of its columns, in the order a {@code *} lists them
   * @param rows    the rows it can be bound to, one map of its columns each
   * @param nullRow what it reads when an outer join matched nothing: the same columns, all NULL
   */
  private record JoinedEntry(Collection<String> columns, List<Map<String, Object>> rows, Map<String, Object> nullRow,
                             PostgresCatalogJoin.PerBinding perBinding) {
    JoinedEntry(final Collection<String> columns, final List<Map<String, Object>> rows, final Map<String, Object> nullRow) {
      this(columns, rows, nullRow, null);
    }
  }

  /** Rows of a relation or the answer of a derived table. */
  private static JoinedEntry joinedEntry(final FromEntry entry, final Context context, final RowResolver outer) {
    if (entry.derived != null)
      return derivedTable(entry, context, outer);
    if (context.relational && LANGUAGE_RELATIONS.containsKey(entry.relation)) {
      final List<String> columns = LANGUAGE_RELATIONS.get(entry.relation);
      final List<Map<String, Object>> fixed = LANGUAGE_ROWS.get(entry.relation);
      return new JoinedEntry(columns, fixed != null ? fixed : context.statisticsViewRows(entry.relation), nullColumns(columns));
    }
    if (context.relational && isInformationSchemaView(entry.relation))
      return languageView(entry.relation, context);
    return new JoinedEntry(RELATIONS.get(entry.relation), context.joinRows(entry.relation), nullRow(entry.relation));
  }

  /** Whether a relation of a FROM clause is a view of {@code information_schema}, which a statement of the language reads from the language. */
  private static boolean isInformationSchemaView(final String relation) {
    return relation != null && relation.regionMatches(true, 0, "information_schema.", 0, "information_schema.".length());
  }

  /**
   * A view of {@code information_schema} in a statement of the language that also reads the catalog (fork issue #247): its rows are
   * the ones the language's own view answers, so that {@code information_schema.columns} says the same whether or not the statement
   * joins it with {@code pg_attribute}.
   *
   * @return null when the language cannot read the view, which declines the statement
   */
  private static JoinedEntry languageView(final String relation, final Context context) {
    final List<String> columns = new ArrayList<>();
    final List<Map<String, Object>> rows = new ArrayList<>();
    try (final ResultSet result = context.database.query(PostgreSQLQueryEngine.ENGINE_NAME, "SELECT * FROM " + relation)) {
      while (result.hasNext()) {
        final Result record = result.next();
        final Map<String, Object> row = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (final String name : record.getPropertyNames()) {
          if (rows.isEmpty())
            columns.add(name);
          row.put(name, record.getProperty(name));
        }
        rows.add(row);
      }
    } catch (final RuntimeException e) {
      return null;
    }
    if (columns.isEmpty() && RELATIONS.containsKey(relation))
      columns.addAll(RELATIONS.get(relation));
    return new JoinedEntry(columns, rows, nullColumns(columns));
  }

  /**
   * A derived table joined to other entries: the inner SELECT is the catalog query and its answer is the relation, its columns named
   * as the alias list says, else as the SELECT announces them. It is read whole, once, and sees no earlier entry of the FROM clause
   * (that would be a LATERAL join); the statement around it is the one it may be correlated to.
   *
   * @return null when the statement cannot be answered: the inner SELECT could not be, the derived table has no alias (PostgreSQL
   * demands one), or the alias list names more columns than it has
   */
  private static JoinedEntry derivedTable(final FromEntry entry, final Context context, final RowResolver outer) {
    if (entry.alias == null)
      return null;
    final Answer inner = resolveStatement(entry.derived, context, outer, true);
    if (inner == null || inner.rows == null)
      return null;

    final List<String> announced = new ArrayList<>(inner.columns.keySet());
    final List<String> names = new ArrayList<>(announced);
    if (entry.columnAliases != null) {
      if (entry.columnAliases.size() > names.size())
        return null;
      for (int i = 0; i < entry.columnAliases.size(); i++)
        names.set(i, entry.columnAliases.get(i));
    }

    entry.derivedFiltersExactly = inner.filtersExactly;
    entry.derivedArrays = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    // Duplicate output names are legal. Never bind an array through an ambiguous name, but leave
    // unrelated columns and the existing row keys alone, including after a partial alias list.
    final Set<String> seen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    for (int i = 0; i < names.size(); i++) {
      final String name = announcedName(names.get(i));
      if (!seen.add(name))
        entry.derivedArrays.remove(name);
      else if (inner.arrayColumns.contains(announced.get(i)))
        entry.derivedArrays.add(name);
    }
    final List<Map<String, Object>> rows = new ArrayList<>(inner.rows.size());
    for (final Map<String, Object> innerRow : inner.rows) {
      final Map<String, Object> row = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      for (int i = 0; i < names.size(); i++)
        row.put(names.get(i), innerRow.get(announced.get(i)));
      rows.add(row);
    }
    return new JoinedEntry(names, rows, nullColumns(names));
  }

  // The wire type alone does not distinguish an always-NULL array from a varchar. Index vectors are
  // also rendered as text on the wire, while expressions see their elements.
  private static boolean acceptsColumn(final FromEntry source, final String name, final ArgumentKind kind) {
    if (source.derivedArrays != null)
      return kind.isArray() && source.derivedArrays.contains(name);
    if (source.function != null) {
      if (kind == ArgumentKind.DIMENSION) {
        final String valueColumn = source.columnAliases == null ? source.alias : source.columnAliases.getFirst();
        return "generate_subscripts".equals(source.function) && valueColumn.equalsIgnoreCase(name);
      }
      return kind == ArgumentKind.INTEGER && ("generate_series".equals(source.function)
          || "generate_subscripts".equals(source.function));
    }
    final PostgresType type = declaredType(source.relation, name);
    // The catalog's INTEGER wire type also carries OIDs. A dimension accepts only SQL int2 and int4.
    if (kind == ArgumentKind.DIMENSION)
      return switch (source.relation) {
        case "pg_type" -> Set.of("typlen", "typtypmod", "typndims").contains(name);
        case "pg_class" -> Set.of("relpages", "relallfrozen", "relnatts", "relchecks").contains(name);
        case "pg_attribute" -> Set.of("attstattarget", "attlen", "attnum", "attndims", "atttypmod", "attinhcount").contains(name);
        case "pg_index" -> Set.of("indnatts", "indnkeyatts").contains(name);
        case "pg_constraint" -> "coninhcount".equals(name);
        case "pg_database" -> Set.of("encoding", "datconnlimit").contains(name);
        case "pg_roles" -> "rolconnlimit".equals(name);
        case "pg_attrdef" -> "adnum".equals(name);
        default -> false;
      };
    if (kind == ArgumentKind.INTEGER)
      return type == PostgresType.INTEGER || type == PostgresType.SMALLINT || type == PostgresType.LONG;
    return type.isArrayType() || switch (source.relation) {
      case "pg_index" -> Set.of("indkey", "indoption", "indclass", "indcollation").contains(name);
      case "pg_class" -> Set.of("reloptions", "relacl").contains(name);
      case "pg_attribute" -> Set.of("attacl", "attoptions", "attfdwoptions").contains(name);
      case "pg_proc" -> Set.of("proargtypes", "proallargtypes", "proargmodes", "proargnames", "protrftypes", "proconfig",
          "proacl").contains(name);
      case "pg_constraint" -> Set.of("confdelsetcols", "conexclop").contains(name)
          || kind == ArgumentKind.ARRAY && Set.of("conpfeqop", "conppeqop", "conffeqop").contains(name);
      case "pg_trigger" -> "tgattr".equals(name);
      case "pg_policy" -> "polroles".equals(name);
      default -> false;
    };
  }

  /** Table functions in FROM see the rows bound on their left, including the outer query in a correlated subquery. */
  private static JoinedEntry tableFunction(final FromEntry entry, final List<FromEntry> left, final JoinedEntry[] entries,
      final Context context, final RowResolver outer) {
    final List<List<PostgresCatalogToken>> tokens = splitTopLevel(entry.functionArguments);
    if (tokens == null || tokens.isEmpty())
      return null;
    final boolean unnest = "unnest".equals(entry.function);
    final boolean subscripts = "generate_subscripts".equals(entry.function);
    if (!entry.writtenAs.equals(entry.function) && !entry.writtenAs.equalsIgnoreCase(context.catalog() + ".pg_catalog." + entry.function))
      return null;
    if (subscripts && tokens.size() != 2)
      return null;
    if (!subscripts && !unnest && (!"generate_series".equals(entry.function) || tokens.size() < 2 || tokens.size() > 3))
      return null;

    final List<PostgresCatalogExpression> arguments = new ArrayList<>(tokens.size());
    for (final List<PostgresCatalogToken> argument : tokens) {
      final PostgresCatalogExpression expression = argument.isEmpty() ? null : PostgresCatalogExpression.parse(argument);
      if (expression == null)
        return null;
      arguments.add(expression);
    }

    final int width = unnest ? arguments.size() : 1;
    final List<String> columns = new ArrayList<>(width + 1);
    for (int i = 0; i < width; i++)
      columns.add(width == 1 ? entry.alias : entry.function);
    if (entry.withOrdinality)
      columns.add("ordinality");
    if (entry.columnAliases != null) {
      if (entry.columnAliases.size() > columns.size())
        return null;
      for (int i = 0; i < entry.columnAliases.size(); i++)
        columns.set(i, entry.columnAliases.get(i));
    }
    final Map<String, Object> nullRow = nullColumns(columns);
    if (nullRow.size() != columns.size())
      return null;

    // Evaluate constants and uncorrelated subqueries once, so the join can index them. A subquery
    // referring back to this same FROM clause is outside the supported slice. Never infer a series
    // bound from a synthetic row of NULLs.
    final class NeedsBinding extends RuntimeException {
      NeedsBinding() {
        super(null, null, false, false);
      }
    }
    final NeedsBinding needsBinding = new NeedsBinding();
    final class Inputs extends RowResolver {

      Inputs() {
        super(new Row(), null, left, context, outer);
      }

      int owner(final String qualifier, final String name) {
        if (qualifier != null)
          return entryIndex(left, qualifier);
        for (int i = 0; i < left.size(); i++)
          if (entries[i].nullRow().containsKey(name))
            return i;
        return -1;
      }

      boolean accepts(final PostgresCatalogExpression.ColumnReference ref, final ArgumentKind kind) {
        final int index = owner(ref.qualifier, ref.name);
        if (index < 0)
          return outer != null && (subscripts ? outer.acceptsColumnArgument(ref, kind)
              : kind.accepts(outer.column(ref.qualifier, ref.name)));
        final Map<String, Object> columns = entries[index].nullRow();
        return columns.containsKey(ref.name) && !columns.containsKey(ref.name + "\0" + 2)
            && acceptsColumn(left.get(index), ref.name, kind);
      }

      @Override
      public Object column(final String qualifier, final String name) {
        if (owner(qualifier, name) >= 0)
          throw needsBinding;
        return outerColumn(left, outer, qualifier, name);
      }
    }
    final Inputs inputs = new Inputs();
    final ArgumentKind[] kinds = new ArgumentKind[arguments.size()];
    final Object[] constants = new Object[arguments.size()];
    final List<Integer> dependent = new ArrayList<>();
    for (int i = 0; i < arguments.size(); i++) {
      if (unnest)
        arguments.set(i, arguments.get(i).asArray());
      final PostgresCatalogExpression argument = arguments.get(i);
      final ArgumentKind kind = unnest ? ArgumentKind.ARRAY : !subscripts ? ArgumentKind.INTEGER
          : i == 0 ? ArgumentKind.SUBSCRIPT_ARRAY : ArgumentKind.DIMENSION;
      if (subscripts && !(kind == ArgumentKind.DIMENSION ? argument.canBind(kind, inputs::accepts)
          : argument.projectsArray(inputs::accepts)))
        return null;
      kinds[i] = kind;
      try {
        constants[i] = argument.evaluateCharged(inputs);
        if (!kind.accepts(constants[i]))
          return null;
      } catch (final NeedsBinding lookup) {
        // A nested query can bind its own table functions as well.
        if (lookup != needsBinding)
          throw lookup;
        if (kind != ArgumentKind.DIMENSION && !argument.canBind(kind, inputs::accepts))
          return null;
        dependent.add(i);
      }
    }

    final String[] keys = new String[left.size()];
    for (int i = 0; i < keys.length; i++)
      keys[i] = Integer.toString(i);
    final PostgresCatalogJoin.PerBinding expand = (bound, nulled) -> {
      final Row rowIn = new Row();
      rowIn.keys = keys;
      if (bound != null) {
        context.evaluated(JOIN_ROW_NODES + left.size());
        for (int i = 0; i < left.size(); i++)
          rowIn.relations.put(keys[i], bound[i]);
      }
      // A later alias in this FROM clause cannot shadow a column from the outer query here.
      final RowResolver resolver = new RowResolver(rowIn, nulled, left, context, outer);
      final List<Object> values = Arrays.asList(constants.clone());
      for (final int i : dependent) {
        final Object value = arguments.get(i).evaluateCharged(resolver);
        if (!kinds[i].accepts(value))
          throw new PostgresCatalogJoin.Declined();
        values.set(i, value);
      }
      final List<List<?>> arrays = new ArrayList<>(width);
      if (unnest) {
        for (final Object value : values) {
          arrays.add(value == null ? List.of() : (List<?>) value);
        }
      } else if (subscripts) {
        final List<?> array = (List<?>) values.getFirst();
        final Number dimension = (Number) values.get(1);
        // All catalog arrays have one dimension. A missing dimension or a NULL argument yields no rows.
        if (array == null || dimension == null || dimension.longValue() != 1)
          arrays.add(List.of());
        else {
          final int first = PostgresCatalogExpression.GenerateSubscripts.firstSubscript(array);
          context.charge(array.size());
          final List<Integer> positions = new ArrayList<>(array.size());
          for (int i = 0; i < array.size(); ++i)
            positions.add(first + i);
          arrays.add(positions);
        }
      } else {
        final List<Object> series = generateSeries(values, context);
        if (series == null)
          throw new PostgresCatalogJoin.Declined();
        arrays.add(series);
      }
      // Multi-argument unnest pads shorter inputs with NULL. Ordinality starts at one for every binding.
      int count = 0;
      for (final List<?> array : arrays)
        count = Math.max(count, array.size());
      // generateSeries has already charged for the series or subscripts before allocating them.
      context.charge(unitsOf((long) count * (columns.size() - (unnest ? 0 : 1))));
      final List<Map<String, Object>> rows = new ArrayList<>(count);
      for (int i = 0; i < count; i++) {
        final Map<String, Object> row = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int j = 0; j < width; j++) {
          final List<?> array = arrays.get(j);
          row.put(columns.get(j), i < array.size() ? array.get(i) : null);
        }
        if (entry.withOrdinality)
          row.put(columns.get(width), i + 1L);
        rows.add(row);
      }
      return rows;
    };
    if (!dependent.isEmpty())
      return new JoinedEntry(columns, List.of(), nullRow, expand);
    try {
      return new JoinedEntry(columns, expand.rows(null, null), nullRow);
    } catch (final PostgresCatalogJoin.Declined e) {
      return null;
    }
  }

  /**
   * {@code generate_series} over integers: the values from {@code start} to {@code stop} by {@code step} (1 by default), none when
   * the step does not lead from one to the other, and none for a NULL argument, as the function is strict.
   *
   * @return null for what PostgreSQL refuses (a step of zero) or this catalog does not read (a value that is no integer)
   */
  private static List<Object> generateSeries(final List<Object> arguments, final Context context) {
    if (arguments.size() < 2 || arguments.size() > 3)
      return null;
    for (final Object argument : arguments)
      if (argument != null && !(argument instanceof Long || argument instanceof Integer || argument instanceof Short
          || argument instanceof Byte))
        return null;
    if (arguments.contains(null))
      return new ArrayList<>();

    final long start = ((Number) arguments.get(0)).longValue();
    final long stop = ((Number) arguments.get(1)).longValue();
    final long step = arguments.size() == 3 ? ((Number) arguments.get(2)).longValue() : 1L;
    // a step of zero is an error in PostgreSQL; the one of the smallest long has no absolute value to divide the distance by
    if (step == 0L || step == Long.MIN_VALUE)
      return null;
    if (step > 0L ? start > stop : start < stop)
      return new ArrayList<>();

    // how many values: charged before they are built, and an overflow of the distance is more than any budget
    long count;
    try {
      count = Math.addExact(Math.subtractExact(step > 0L ? stop : start, step > 0L ? start : stop) / Math.abs(step), 1L);
    } catch (final ArithmeticException e) {
      count = Long.MAX_VALUE;
    }
    context.charge((int) Math.min(count, Integer.MAX_VALUE));

    final List<Object> values = new ArrayList<>((int) count);
    long value = start;
    for (long i = 0; i < count; i++) {
      values.add(value);
      value += step;
    }
    return values;
  }

  private static Map<String, Object> nullColumns(final Collection<String> names) {
    final Map<String, Object> columns = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    for (final String name : names)
      columns.put(name, null);
    return columns;
  }

  /**
   * The condition {@code USING (a, b)} stands for, as the tokens of an ON clause: each column of the entry equals the same column of
   * the first earlier entry that has it.
   *
   * @return null when the entry or every earlier one lacks a column it names, which PostgreSQL refuses
   */
  private static List<PostgresCatalogToken> usingCondition(final int index, final List<FromEntry> from,
      final JoinedEntry[] entries) {
    final List<PostgresCatalogToken> condition = new ArrayList<>();
    for (final String column : from.get(index).using) {
      if (!hasColumn(entries[index].columns(), column))
        return null;
      int left = -1;
      for (int i = 0; i < index && left < 0; i++)
        if (hasColumn(entries[i].columns(), column))
          left = i;
      if (left < 0)
        return null;

      if (!condition.isEmpty())
        condition.add(PostgresCatalogToken.keyword("AND"));
      addQualifiedColumn(condition, from.get(left), column);
      condition.add(PostgresCatalogToken.symbol("="));
      addQualifiedColumn(condition, from.get(index), column);
    }
    return condition;
  }

  private static void addQualifiedColumn(final List<PostgresCatalogToken> into, final FromEntry entry, final String column) {
    // the name a column reference resolves the entry by: its alias, else its relation without the schema
    final String qualifier = entry.alias != null ? entry.alias : entry.relation.substring(entry.relation.lastIndexOf('.') + 1);
    into.add(PostgresCatalogToken.keyword(qualifier));
    into.add(PostgresCatalogToken.symbol("."));
    into.add(PostgresCatalogToken.keyword(column));
  }

  private static boolean hasColumn(final Collection<String> columns, final String name) {
    for (final String column : columns)
      if (column.equalsIgnoreCase(name))
        return true;
    return false;
  }

  /**
   * Whether the statement lists the columns of an entry joined with USING by a {@code *}: PostgreSQL merges the columns USING names
   * into one, and this catalog lists the entries' own, so what such a list would answer is not what the client asked.
   */
  private static boolean readsMergedColumns(final Statement statement, final List<FromEntry> from) {
    boolean merged = false;
    for (final FromEntry entry : from)
      merged |= entry.using != null;
    if (!merged)
      return false;

    final List<List<PostgresCatalogToken>> items = splitTopLevel(statement.projection);
    if (items == null)
      return true;
    for (final List<PostgresCatalogToken> item : items)
      if (!item.isEmpty() && item.get(item.size() - 1).isSymbol("*") && (item.size() == 1 || item.size() == 3))
        return true;
    return false;
  }

  /**
   * The one entry of the FROM clause that is a relation, -1 for none or several. A derived table and a table function have no
   * {@code tableoid}, so an unqualified one is that of this entry.
   */
  private static int soleRelation(final List<FromEntry> from) {
    int sole = -1;
    for (int i = 0; i < from.size(); i++)
      if (from.get(i).derived == null && from.get(i).function == null) {
        if (sole >= 0)
          return -1;
        sole = i;
      }
    return sole;
  }

  /** The index of the last FROM entry a condition reads, which is the level it can be evaluated at; the last entry when unknown. */
  private static int lastEntryRead(final PostgresCatalogExpression condition, final List<FromEntry> from,
      final Map<String, Integer> owners) {
    final int[] last = { 0 };
    condition.collectColumns(new PostgresCatalogExpression.Columns() {
      @Override
      public void column(final String qualifier, final String name) {
        last[0] = Math.max(last[0], entryOf(qualifier, name, from, owners));
      }

      @Override
      public void anyColumn() {
        last[0] = from.size() - 1;
      }
    });
    return last[0];
  }

  /** The FROM entry a column reference reads, -1 for a name of the statement around a sub-select. */
  private static int entryOf(final String qualifier, final String name, final List<FromEntry> from,
      final Map<String, Integer> owners) {
    if (qualifier != null)
      return entryIndex(from, qualifier.toLowerCase(Locale.ENGLISH));
    final Integer owner = owners.get(name.toLowerCase(Locale.ENGLISH));
    return owner == null ? -1 : owner;
  }

  /** Whether an expression reads no entry from {@code entry} on: what is decided once the entries before it are bound. */
  private static boolean readsOnlyBefore(final PostgresCatalogExpression expression, final int entry, final List<FromEntry> from,
      final Map<String, Integer> owners) {
    final boolean[] before = { true };
    expression.collectColumns(new PostgresCatalogExpression.Columns() {
      @Override
      public void column(final String qualifier, final String name) {
        before[0] &= entryOf(qualifier, name, from, owners) < entry;
      }

      @Override
      public void anyColumn() {
        before[0] = false;
      }
    });
    return before[0];
  }

  /** Adds how the rows of FROM entry {@code entry} can be found by {@code condition}, when it equates one of its columns. */
  private static void accessesOf(final PostgresCatalogExpression condition, final int entry, final List<FromEntry> from,
      final Map<String, Integer> owners, final List<PostgresCatalogJoin.Access> into) {
    final PostgresCatalogExpression.Equality equality = PostgresCatalogExpression.equalityOf(condition);
    if (equality == null)
      return;
    for (int side = 0; side < 2; side++) {
      final PostgresCatalogExpression.ColumnReference column = PostgresCatalogExpression.columnOf(
          side == 0 ? equality.left() : equality.right());
      final PostgresCatalogExpression key = side == 0 ? equality.right() : equality.left();
      // the system column tableoid of a relation is in none of its rows, which the lookup reads: the resolver supplies it
      if (column != null && entryOf(column.qualifier, column.name, from, owners) == entry && readsOnlyBefore(key, entry, from,
          owners) && !("tableoid".equalsIgnoreCase(column.name) && from.get(entry).derived == null && from.get(entry).function == null))
        into.add(new PostgresCatalogJoin.Access(column.name, key));
    }
  }

  private static Answer resolveSetOperation(final SetOperation operation, final Context context,
      final RowResolver outer) {
    final List<Answer> answers = new ArrayList<>(operation.arms.size());
    boolean declined = false;
    for (final List<PostgresCatalogToken> arm : operation.arms) {
      final Answer answer = resolveStatement(arm, context, outer, true);
      if (answer == null)
        // An arm reading the user's own types: the whole statement is the SQL engine's, not this catalog's.
        return null;
      declined |= answer.rows == null;
      answers.add(answer);
    }
    if (declined)
      return DECLINED;

    // The first arm names the columns, as in PostgreSQL; every arm must have as many.
    final List<String> keys = new ArrayList<>(answers.get(0).columns.keySet());
    final List<List<List<Object>>> arms = new ArrayList<>(answers.size());
    boolean filtersExactly = false;
    for (final Answer answer : answers) {
      if (answer.columns.size() != keys.size())
        return DECLINED;
      filtersExactly |= answer.filtersExactly;
      // a row of an arm is copied, combined, and built again as a row of the answer: each pass is work of the statement
      context.charge(answer.rows.size());
      final List<List<Object>> values = new ArrayList<>(answer.rows.size());
      for (final Map<String, Object> row : answer.rows)
        values.add(new ArrayList<>(row.values()));
      arms.add(values);
    }

    final List<List<Object>> combined = combine(operation.operators, operation.all, arms, context::charge);
    context.charge(combined.size());

    List<Map<String, Object>> rows = new ArrayList<>(combined.size());
    for (final List<Object> values : combined) {
      final Map<String, Object> row = new LinkedHashMap<>(keys.size());
      for (int k = 0; k < keys.size(); k++)
        row.put(keys.get(k), values.get(k));
      rows.add(row);
    }

    if (operation.orderBy != null)
      rows = sort(context, operation.orderBy, rows, null);
    if (rows == null)
      return DECLINED;
    if (operation.limit != null && rows.size() > operation.limit)
      rows = new ArrayList<>(rows.subList(0, operation.limit));

    final Answer result = new Answer(unionColumns(keys, answers, rows), rows, filtersExactly);
    // A longer chain needs PostgreSQL type resolution in set-operation precedence order. Do not
    // infer a subscriptable array from it. For one pair, match by position, using the exact output keys.
    if (answers.size() == 2) {
      final Answer left = answers.getFirst();
      final Answer right = answers.getLast();
      int i = 0;
      for (final String other : right.columns.keySet()) {
        final String key = keys.get(i++);
        final String origin = left.arrayOrigins.get(key);
        if (left.arrayColumns.contains(key) && right.untypedNulls.contains(other)
            || left.untypedNulls.contains(key) && right.arrayColumns.contains(other)
            || origin != null && origin.equals(right.arrayOrigins.get(other)))
          result.arrayColumns.add(key);
      }
    }
    return result;
  }

  /**
   * The comparisons of sorting {@code rows} rows by {@code keys} keys: about {@code rows * log2(rows)} of them, each reading as many
   * keys as tie, so every key in the worst case. What the work budget is charged for a sort, before it is done.
   */
  private static int sortCost(final int rows, final int keys) {
    if (rows < 2 || keys < 1)
      return 0;
    final long perKey = (long) rows * (Integer.SIZE - Integer.numberOfLeadingZeros(rows));
    return perKey > Integer.MAX_VALUE / keys ? Integer.MAX_VALUE : (int) (perKey * keys);
  }

  /** {@code units} of work as the {@code int} the work budget is charged in: more than any budget when it does not fit. */
  private static int unitsOf(final long units) {
    return (int) Math.min(units, Integer.MAX_VALUE);
  }

  private static Family mostSpecific(final Family current, final Family candidate) {
    if (current == null)
      return candidate;
    if (current == candidate)
      return current;
    // The families that can legitimately appear together in one query are the three that describe the same
    // hierarchy; the most detailed one is what the query is about.
    if (rank(candidate) > rank(current))
      return candidate;
    return current;
  }

  /**
   * How specific a family is, when a query names relations belonging to more than one. The ladder ranks by what
   * the other relation DOES to the row set, which is the only thing that decides what the query is about:
   * <ul>
   * <li>a relation that CONSTRAINS it outranks the one it is joined to - pg_class or pg_attribute joined to
   * pg_type is a question about tables or columns that happens to name the type of each, and answering it with
   * one row per type instead of one row per column would change what every such query means;</li>
   * <li>a relation that only QUALIFIES it does not - pg_namespace joined to pg_type attaches a schema to each
   * type and selects nothing, so the query is still about types.</li>
   * </ul>
   * Issue #7224: SCHEMAS used to outrank TYPES, so {@code DatabaseMetaData.getTypeInfo()} - pg_type joined to
   * pg_namespace, which is pure qualification - was answered with the one schema row, whose pg_type columns
   * {@link Row#complete()} then filled with NULL. The client got one nameless type instead of the type list,
   * and no error. SCHEMAS therefore sits BELOW TYPES: pg_namespace is the one relation here that can never be
   * the subject of a query naming anything else, because this catalog models exactly one schema.
   * <p>
   * Issue #7868 finished that reading rather than stopping at TYPES. "pg_namespace can never be the subject of
   * a query naming anything else" is not a statement about TYPES, it is a statement about pg_namespace, so
   * SCHEMAS is now the BOTTOM of the ladder and every family that can be the subject of a query - ROLES,
   * DATABASES, PRIVILEGES, CHARACTER_SETS, COLLATIONS - sits above it instead of in an unranked bucket below.
   * {@code SELECT r.rolname FROM pg_roles r JOIN pg_namespace n ON n.nspowner = r.oid} was answered as a schema
   * query, one nameless role, which is the #7224 outcome with pg_roles where pg_type was.
   * <p>
   * The single-row families tie with each other, and the tie is immaterial rather than merely tolerated:
   * {@link #buildRows} answers all five with the SAME row, {@link #singletonRow}'s, which carries every one of
   * their relations. A tie broken by FROM order used to change the answer - a ROLES row had no pg_database
   * columns - and now cannot.
   * <p>
   * Issue #10745 moved SCHEMAS back above them, for the reason #7868 put it below: the bottom of the ladder is the
   * relation with one row, which a cross product with anything is that thing's rows. pg_namespace has two rows
   * now - the database's schema and pg_catalog, which every type names in typnamespace - so a statement naming it
   * next to a single-row relation is one row per schema, each carrying the one role, database and collation;
   * {@code SELECT r.rolname FROM pg_roles r JOIN pg_namespace n ON n.nspowner = r.oid} is the owner of each schema,
   * as in PostgreSQL. pg_namespace still only QUALIFIES the rows of every family above it, and ACCESS_METHODS,
   * the rows of pg_am, does the same for a relation's row: each carries its own schema and its own access method.
   * <p>
   * TYPES still loses to TABLES, VIEWS, MATVIEWS and COLUMNS, which is the half of the old ranking that was right, and
   * beats the single-row families: pg_type joined to pg_roles reads an owner for each type, so it qualifies.
   * <p>
   * ATTRDEFS (issue #10228) is one row per column default, so it constrains a table query - one row per default
   * rather than one per table - and is constrained by a column query, whose LEFT JOIN to pg_attrdef reads NULL for
   * a column without a default.
   */
  private static int rank(final Family family) {
    return switch (family) {
      case ROLES, DATABASES, PRIVILEGES, CHARACTER_SETS -> 0;
      // above the single-row families, whose one row each collation carries, and below pg_namespace: a statement naming a schema and
      // a collation is one row per schema, as before the C collation of name was modelled (issue #12449)
      case COLLATIONS -> 1;
      case SCHEMAS -> 2;
      case ACCESS_METHODS -> 3;
      case TYPES -> 4;
      case TABLES, VIEWS, MATVIEWS, CLASSES -> 5;
      case ATTRDEFS -> 6;
      case COLUMNS, ATTRIBUTES -> 7;
    };
  }

  private static boolean isCatalogRelationName(final String relation) {
    return relation.startsWith("pg_") || relation.startsWith("information_schema.");
  }

  /**
   * The catalog relations a statement reads, as written in the catalog ({@code pg_index}, {@code information_schema.tables}), in
   * the order they appear. A function call is not a relation, and neither is {@code pg_type.oid}: a name qualified by anything
   * but {@code pg_catalog} or {@code information_schema} is a column reference, whose relation is named where it is read from.
   */
  private static Set<String> catalogRelationsRead(final List<PostgresCatalogToken> tokens) {
    final Set<String> relations = new LinkedHashSet<>();
    for (int i = 0; i < tokens.size(); i++) {
      final PostgresCatalogToken token = tokens.get(i);
      if (token.type != PostgresCatalogToken.Type.IDENTIFIER)
        continue;

      String name = token.text.toLowerCase(Locale.ENGLISH);
      int last = i;
      if (i + 2 < tokens.size() && tokens.get(i + 1).isSymbol(".")
          && tokens.get(i + 2).type == PostgresCatalogToken.Type.IDENTIFIER) {
        last = i + 2;
        final String member = tokens.get(i + 2).text.toLowerCase(Locale.ENGLISH);
        if (name.equals("pg_catalog"))
          name = member;
        else if (name.equals("information_schema"))
          name = name + "." + member;
        else {
          i = last;
          continue;
        }
      }

      final boolean called = last + 1 < tokens.size() && tokens.get(last + 1).isSymbol("(");
      if (!called && isCatalogRelationName(name))
        relations.add(name);
      i = last;
    }
    return relations;
  }

  /** The first catalog relation the statement reads that this class does not model, or null when there is none. */
  private static String unmodelledRelation(final List<PostgresCatalogToken> tokens) {
    for (final String relation : catalogRelationsRead(tokens))
      if (!RELATIONS.containsKey(relation))
        return relation;
    return null;
  }

  /**
   * Whether the statement names one of the relations this catalog models, which is what makes a statement it
   * cannot otherwise read a catalog query rather than an ordinary one. The test is against the modelled names
   * exactly: a type the user called {@code pg_notes} is their table, and swallowing statements about it -
   * which a "starts with pg_" test would do, to the DDL that creates it as much as to the queries that read
   * it - would make part of the user's own schema unusable.
   */
  private static boolean namesAnEmulatedRelation(final List<PostgresCatalogToken> tokens) {
    return namesAnEmulatedRelation(tokens, false);
  }

  /**
   * @param asRelation whether only a name in a relation's place counts - right after {@code FROM}, {@code JOIN}, {@code INTO},
   *                   {@code UPDATE}, {@code TABLE} or {@code ONLY} - rather than any word of the statement, for a statement whose
   *                   other names are columns this class does not parse
   */
  private static boolean namesAnEmulatedRelation(final List<PostgresCatalogToken> tokens, final boolean asRelation) {
    for (int i = 0; i < tokens.size(); i++) {
      final PostgresCatalogToken token = tokens.get(i);
      if (token.type != PostgresCatalogToken.Type.IDENTIFIER)
        continue;
      if (asRelation && !(i > 0 && isRelationKeyword(tokens.get(i - 1))))
        continue;

      String name = token.text.toLowerCase(Locale.ENGLISH);
      if (i + 2 < tokens.size() && tokens.get(i + 1).isSymbol(".")
          && tokens.get(i + 2).type == PostgresCatalogToken.Type.IDENTIFIER) {
        final String qualified = name + "." + tokens.get(i + 2).text.toLowerCase(Locale.ENGLISH);
        if (qualified.startsWith("pg_catalog."))
          name = qualified.substring("pg_catalog.".length());
        else
          name = qualified;
      }

      if (RELATIONS.containsKey(name))
        return true;
    }
    return false;
  }

  /** Whether a relation of {@link #LANGUAGE_RELATIONS} stands in a relation's place. */
  private static boolean namesALanguageRelation(final List<PostgresCatalogToken> tokens) {
    for (int i = 1; i < tokens.size(); i++) {
      if (!isRelationKeyword(tokens.get(i - 1)))
        continue;
      final int name = i + 2 < tokens.size() && tokens.get(i).isKeyword(PG_CATALOG_SCHEMA) && tokens.get(i + 1).isSymbol(".") ? i + 2 : i;
      if (tokens.get(name).type == PostgresCatalogToken.Type.IDENTIFIER
          && LANGUAGE_RELATIONS.containsKey(tokens.get(name).text.toLowerCase(Locale.ENGLISH)))
        return true;
    }
    return false;
  }

  private static boolean isRelationKeyword(final PostgresCatalogToken token) {
    return token.isKeyword("FROM") || token.isKeyword("JOIN") || token.isKeyword("INTO") || token.isKeyword("UPDATE")
        || token.isKeyword("TABLE") || token.isKeyword("ONLY");
  }

  // ---------------------------------------------------------------- rows

  /**
   * What the emulated catalog is a view of: one database, seen by one authenticated user.
   * <p>
   * Also where the name/OID lookups a {@code regclass} cast needs are memoised. Both directions are
   * evaluated once per row - the WHERE clause runs against every row of the family - so a linear scan of
   * the schema inside them would make a table-schema query quadratic in the number of types. The maps are
   * built at most once per statement, and only when a query actually casts to an OID-alias type.
   */
  private static final class Context {
    private final Database database;
    private final String   userName;
    private final PostgresSessionSettings settings;
    /** Whether the statement runs in the {@code postgresql} language, which sees the relational view (see {@link #resolveForStatement}). */
    private final boolean  relational;
    /** The tables of the relational view by the name of their type, built at most once per statement, for a relational one only. */
    private Map<String, Table> tablesByName;
    private List<PostgresCatalogIndexes.Reference>                  references = List.of();
    private List<PostgresCatalogIndexes.Check>                      checks     = List.of();
    private List<PostgresCatalogIndexes.NotNull>                    notNulls   = List.of();

    /** The types the session's principal may read, in name order: every relation of this catalog is built off it, once per statement. */
    private List<DocumentType>        readableTypes;
    private Map<Integer, String>      namesByOid;
    private Map<Integer, String>      constraintComments;
    private Map<String, String>       sequenceComments;
    private List<Sequence>            sequences;
    private Map<Integer, String>      namesByRowTypeOid;
    private Map<Integer, String>      namesByArrayTypeOid;
    /** The element of each array type of the schema by the name of that type, see {@link #elementOfArrayName}. */
    private Map<String, String>       elementsByArrayName;
    private List<Views>               views;
    private List<EnumTypes>           enums;
    private Map<String, DocumentType> typesByFoldedName;
    /** The types that hold the rows of a materialized view or a continuous aggregate, by name (issue #10691). */
    private Map<String, MaterializedRelation> materializedRelations;
    // the type names of the statement as the parser read them, for regtype
    private final Map<String, Optional<TypeName>> typeNames = new HashMap<>();
    /** Whether the principal may be given the defining query of each materialized view asked for, see {@link #definitionOf}. */
    private final Map<String, Boolean>        readableDefinitions = new HashMap<>();
    /** The columns of each relation, by type name: built at most once per statement, see {@link #columnsOf}. */
    private final Map<String, List<Column>>   columnsByType = new HashMap<>();
    /**
     * The rows of each family, built at most once per statement. A correlated sub-select is resolved once per
     * row of the query around it, and building its rows means walking the schema: psql's {@code \d} asks for each
     * column's default this way, which would otherwise rebuild every column row once per column.
     */
    private final Map<Family, List<Row>> rowsByFamily = new EnumMap<>(Family.class);
    private int                          nesting;
    private long                         work;
    /** The nodes of expressions evaluated that no whole unit of {@link #work} has been charged for yet. */
    private int                          unchargedNodes;
    /** The characters of text the expressions of the statement have built so far, see {@link #TEXT_BUDGET}. */
    private long                         text;
    /**
     * The character reads the text patterns of the statement may make in all: one for every expression of it, and for every
     * sub-select parsed again for a row of the query around it (see {@link PostgresCatalogExpression.StatementPatterns}).
     */
    private final PostgresCatalogExpression.StatementPatterns patterns = new PostgresCatalogExpression.StatementPatterns();
    /**
     * What stops the statement besides its {@link #WORK_BUDGET}, which bounds how much it does and not how long it takes: the
     * command timeout it runs under - the {@code statement_timeout} of the session or {@code arcadedb.command.timeout} - and a
     * cancel or a termination of its running-statement entry, as for a statement of the query engine. Both are read off the
     * thread that resolves the statement.
     */
    private final WorkGuard                                   guard;

    private List<PostgresCatalogIndexes.Info>         indexes;
    private Set<String>                               indexedTypes;
    private Map<Integer, PostgresCatalogIndexes.Info> indexesByOid;
    private Map<Integer, PostgresCatalogIndexes.Info> constraintsByOid;
    /** The rows of each relation a join reads, built at most once per statement for the same reason {@link #rowsByFamily} is. */
    private final Map<String, List<Map<String, Object>>> joinRows = new HashMap<>();

    Context(final Database database, final String userName, final PostgresSessionSettings settings, final boolean relational) {
      this.database = database;
      this.userName = userName;
      this.settings = settings;
      this.guard = WorkGuard.forCommandDeadline(new BasicCommandContext().setDatabase(database));
      this.relational = relational;
    }

    /** The table of the relational view that a type is, or null: a statement that is not relational has none, and a time series type is no table. */
    Table tableOf(final String typeName) {
      return tables().get(typeName);
    }

    /** The tables of the relational view by the name of their type: none for a statement that is not relational. */
    Map<String, Table> tables() {
      if (tablesByName == null) {
        final Map<String, Table> tables = new HashMap<>();
        if (relational)
          for (final Table table : RelationalCatalog.of(database).readableBy(database).tables())
            tables.put(table.name(), table);
        tablesByName = tables;
      }
      return tablesByName;
    }

    /** The foreign keys of the relational view, which have no index: none for a statement that is not relational. */
    List<PostgresCatalogIndexes.Reference> references() {
      indexes();
      return references;
    }

    /** The {@code NOT NULL} constraints of the relational view (fork issue #519): none for a statement that is not relational. */
    List<PostgresCatalogIndexes.NotNull> notNulls() {
      indexes();
      return notNulls;
    }

    /** The check constraints of the relational view (fork issue #297): none for a statement that is not relational. */
    List<PostgresCatalogIndexes.Check> checks() {
      indexes();
      return checks;
    }

    /** The run-time parameters of the connection that asked, which {@code pg_settings} lists (issue #10591). */
    PostgresSessionSettings settings() {
      return settings;
    }

    List<Row> rows(final Family family) {
      List<Row> rows = rowsByFamily.get(family);
      if (rows == null) {
        rows = buildRows(family, this);
        rowsByFamily.put(family, rows);
      }
      return rows;
    }

    /** The indexes of the database (issue #10473), built once per statement: the rows of {@code pg_index} and what refers to them. */
    List<PostgresCatalogIndexes.Info> indexes() {
      if (indexes == null) {
        final List<DocumentType> types = sortedTypes(this);
        final Set<Integer> typeOids = new HashSet<>();
        for (final DocumentType type : types)
          typeOids.add(oidOf(type.getName()));
        if (relational) {
          // the keys of the relational view: the primary key and the unique keys as indexes, the foreign keys beside them
          final PostgresCatalogIndexes.Keys keys = PostgresCatalogIndexes.ofRelational(types, tables(),
              type -> oidOf(type.getName()), typeOids);
          indexes = keys.indexes();
          references = keys.references();
          checks = keys.checks();
          notNulls = keys.notNulls();
        } else
          indexes = PostgresCatalogIndexes.of(types, type -> oidOf(type.getName()), this::columnNames, typeOids);

        indexedTypes = new HashSet<>();
        indexesByOid = new HashMap<>();
        constraintsByOid = new HashMap<>();
        for (final PostgresCatalogIndexes.Info info : indexes) {
          indexedTypes.add(info.type().getName());
          indexesByOid.put(info.oid(), info);
          if (info.hasConstraint())
            constraintsByOid.put(info.constraintOid(), info);
        }
      }
      return indexes;
    }

    /**
     * The one function that classifies a relation of this catalog (issue #10691): a type holding the rows of a materialized view or
     * of a continuous aggregate is a materialized view, kind 'm', and every other type is a table, kind 'r'. Every relation that
     * names a type - pg_class, pg_tables, pg_matviews, information_schema.tables and .columns - follows from this answer.
     */
    String relkindOf(final String typeName) {
      return materializedRelation(typeName) == null ? RELKIND_TABLE : RELKIND_MATERIALIZED_VIEW;
    }

    /** The materialized relation a type holds the rows of, or null for a table. Read off the schema at most once per statement. */
    MaterializedRelation materializedRelation(final String typeName) {
      if (materializedRelations == null) {
        final Schema schema = database.getSchema();
        final Map<String, MaterializedRelation> relations = new HashMap<>();
        // the backing type of a view and of an aggregate carries the view's own name: both builders create it that way
        for (final MaterializedView view : schema.getMaterializedViews())
          relations.put(view.getName(), new MaterializedRelation(view.getQuery(), isPopulated(view.getStatus()),
              view.getSourceTypeNames()));
        for (final ContinuousAggregate aggregate : schema.getContinuousAggregates())
          relations.put(aggregate.getName(), new MaterializedRelation(aggregate.getQuery(), isPopulated(aggregate.getStatus()),
              List.of(aggregate.getSourceTypeName())));
        materializedRelations = relations;
      }
      return materializedRelations.get(typeName);
    }

    /**
     * The defining query of the materialized view {@code typeName} holds the rows of, as the principal may be given it: null for a
     * name that is no materialized view, for a view the principal may not read and for a query that reads what the principal may
     * not, the rule {@code SELECT FROM schema:materializedViews} applies. Every relation that gives the query reads it from here.
     */
    String definitionOf(final String typeName) {
      final MaterializedRelation view = materializedRelation(typeName);
      if (view == null)
        return null;
      final boolean readable = readableDefinitions.computeIfAbsent(typeName, name -> typeNamed(name) != null
          && SecurityHelper.canReadQuery(database, SecurityHelper.currentUser(database), view.definition()));
      return readable ? view.definition() : null;
    }

    /**
     * The columns of a relation, the one list every surface numbering or counting them reads - {@code pg_attribute},
     * {@code relnatts}, {@code information_schema.columns} and the {@code indkey} of an index - so no two of them can disagree:
     * the declared properties of a table, and the columns the query of a materialized view projects (issue #10799).
     */
    List<Column> columnsOf(final DocumentType type) {
      List<Column> columns = columnsByType.get(type.getName());
      if (columns == null) {
        final MaterializedRelation view = materializedRelation(type.getName());
        final Table table = view == null ? tableOf(type.getName()) : null;
        columns = view != null ? viewColumns(this, type, view) : table != null ? relationalColumns(table) : tableColumns(type);
        columnsByType.put(type.getName(), columns);
      }
      return columns;
    }

    List<String> columnNames(final DocumentType type) {
      final List<Column> columns = columnsOf(type);
      final List<String> names = new ArrayList<>(columns.size());
      for (final Column column : columns)
        names.add(column.name());
      return names;
    }

    /** A view still BUILDING its first refresh holds no rows yet; one STALE or in ERROR still holds the rows of its last one. */
    private static boolean isPopulated(final String status) {
      return !MaterializedViewStatus.BUILDING.name().equals(status);
    }

    boolean hasIndexes(final String typeName) {
      indexes();
      return indexedTypes.contains(typeName);
    }

    /** {@code obj_description(oid [, 'pg_class'])} and {@code col_description(oid, number)} (fork issue #852). */
    Object comment(final String function, final List<Object> arguments) {
      if (arguments.isEmpty() || arguments.contains(PostgresCatalogExpression.UNKNOWN))
        return PostgresCatalogExpression.UNKNOWN;
      if (!(arguments.get(0) instanceof Number oid) || arguments.size() == 2 && arguments.get(1) == null)
        return null;
      if ("obj_description".equals(function) && arguments.size() == 2 && "pg_constraint".equals(arguments.get(1)))
        return constraintComments().get(oid.intValue());
      final PostgresCatalogIndexes.Info index = indexWithOid(oid.intValue());
      final String name = index == null ? relationNamed(oid.intValue()) : null;
      final Table table = name == null ? null : tableOf(name);
      if ("col_description".equals(function)) {
        if (arguments.size() != 2 || table == null || !(arguments.get(1) instanceof Number number) || number.intValue() < 1
            || number.intValue() > table.listedColumns().size())
          return null;
        return Comments.ofColumn(table, table.listedColumns().get(number.intValue() - 1));
      }
      if (arguments.size() == 2 && !"pg_class".equals(arguments.get(1)))
        return null;
      if (index != null)
        return index.hasConstraint() ? null : Comments.ofIndex(index.type(), index.name());
      if (table != null)
        return Comments.ofTable(table.documentType());
      for (final Views view : Views.all(database))
        if (oidOf(view.name()) == oid.intValue())
          return Comments.ofView(database, view.name());
      for (final Sequence sequence : sequences())
        if (sequence.oid() == oid.intValue())
          return sequenceComment(sequence.name());
      // without a catalog, the one argument finds an object of any
      return arguments.size() == 1 ? constraintComments().get(oid.intValue()) : null;
    }

    String sequenceComment(final String name) {
      if (sequenceComments == null)
        sequenceComments = relational && Comments.hasSequenceComments(database)
            ? RegClass.sequenceComments(RelationalCatalog.of(database).readableBy(database)) : Map.of();
      return sequenceComments.get(name);
    }

    /** The comments on constraints, by the OID of the constraint. */
    Map<Integer, String> constraintComments() {
      if (constraintComments == null) {
        final Map<Integer, String> found = new LinkedHashMap<>();
        for (final PostgresCatalogIndexes.Info index : indexes())
          if (index.hasConstraint())
            comment(found, index.constraintOid(), index.type(), index.name());
        for (final PostgresCatalogIndexes.Reference key : references())
          comment(found, key.oid(), key.type(), key.name());
        for (final PostgresCatalogIndexes.Check check : checks())
          comment(found, check.oid(), check.type(), check.constraint().name());
        for (final PostgresCatalogIndexes.NotNull notNull : notNulls())
          comment(found, notNull.oid(), notNull.type(), notNull.constraint().name());
        constraintComments = found;
      }
      return constraintComments;
    }

    private static void comment(final Map<Integer, String> found, final int oid, final DocumentType type, final String name) {
      final String comment = Comments.ofConstraint(type, name);
      if (comment != null)
        found.put(oid, comment);
    }

    PostgresCatalogIndexes.Info indexWithOid(final int oid) {
      indexes();
      return indexesByOid.get(oid);
    }

    PostgresCatalogIndexes.Info constraintWithOid(final int oid) {
      indexes();
      return constraintsByOid.get(oid);
    }

    List<Map<String, Object>> joinRows(final String relation) {
      List<Map<String, Object>> rows = joinRows.get(relation);
      if (rows == null) {
        rows = buildJoinRows(relation, this);
        joinRows.put(relation, rows);
      }
      return rows;
    }

    /** The rows of a statistics view, made once for a statement, as {@link #joinRows} are. */
    List<Map<String, Object>> statisticsViewRows(final String view) {
      List<Map<String, Object>> rows = joinRows.get(view);
      if (rows == null) {
        rows = statisticsRows(view, this);
        joinRows.put(view, rows);
      }
      return rows;
    }

    /** @return false when one more level of nesting would pass {@link #MAX_NESTING} */
    boolean enter() {
      if (nesting >= MAX_NESTING)
        return false;
      ++nesting;
      return true;
    }

    void exit() {
      --nesting;
    }

    /**
     * Charges the work budget. First fails a statement that was cancelled or has run longer than it may (see {@link #guard}):
     * a charge of nothing is how a loop that spends no budget asks only that.
     *
     * @throws PostgresCatalogExpression.BudgetExceeded once this statement has spent its {@link #WORK_BUDGET}
     */
    void charge(final int units) {
      guard.check();
      work += units;
      if (work > WORK_BUDGET)
        throw new PostgresCatalogExpression.BudgetExceeded();
    }

    /**
     * Charges the evaluation of expressions of {@code nodes} nodes in all, {@link PostgresCatalogExpression#NODES_PER_UNIT} of them
     * to the unit: what a row costs is what is evaluated against it, so a wide expression read for every row of a statement is
     * paid for as often as the rows are.
     *
     * @throws PostgresCatalogExpression.BudgetExceeded once this statement has spent its {@link #WORK_BUDGET}
     */
    void evaluated(final long nodes) {
      final long total = unchargedNodes + nodes;
      unchargedNodes = (int) (total % PostgresCatalogExpression.NODES_PER_UNIT);
      charge(unitsOf(total / PostgresCatalogExpression.NODES_PER_UNIT));
    }

    /**
     * Charges the statement for a text of {@code characters} characters an expression is about to build, or is adding to the one
     * it is building: against the text a statement may build in all, and as the work of reading as much text as a literal of that
     * length is, see {@link PostgresCatalogExpression#CHARACTERS_PER_NODE}.
     *
     * @throws PostgresCatalogExpression.BudgetExceeded once this statement has built the text it may, {@link #TEXT_BUDGET}
     */
    void built(final long characters) {
      // compared before it is added: a text as long as a call can announce does not wrap the sum around
      if (characters > TEXT_BUDGET - text)
        throw new PostgresCatalogExpression.BudgetExceeded();
      text += characters;
      evaluated(characters / PostgresCatalogExpression.CHARACTERS_PER_NODE);
    }

    PostgresCatalogExpression.StatementPatterns patterns() {
      return patterns;
    }

    Database database() {
      return database;
    }

    String userName() {
      return userName;
    }

    /** The one schema: the name of the database, and {@code public} for a statement of the language, which names its tables so. */
    String schema() {
      return relational ? RelationalCatalog.SCHEMA : database.getName();
    }

    /**
     * The name of the database, which the {@code *_catalog} columns of {@code information_schema} and {@code pg_database.datname}
     * hold and {@code current_database()} answers, so that a filter on one of them with it finds its rows.
     */
    String catalog() {
      return database.getName();
    }

    /** What {@code current_schema()} answers: null when the {@code search_path} of a session of the language names no schema. */
    String currentSchema() {
      return relational ? settings.currentSchema(RelationalCatalog.SCHEMA) : schema();
    }

    /** What {@code current_schemas(false)} answers. */
    List<String> currentSchemas() {
      return relational ? settings.currentSchemas(RelationalCatalog.SCHEMA) : List.of(schema());
    }

    /**
     * Whether the {@code search_path} of a session of the {@code postgresql} language leaves out the schema of the tables: a name
     * without it finds no table then, and a table is printed with it (fork issue #840).
     */
    boolean searchPathSkips() {
      return relational && settings.forLanguage.searchPathLeavesOut(RelationalCatalog.SCHEMA, database.getName());
    }

    /** The materialized view whose {@code _RETURN} rule has {@code oid} (issue #10976), or null for an OID that names no rule. */
    String ruleViewNamed(final int oid) {
      for (final DocumentType type : sortedTypes(this))
        if (ruleOidOf(type.getName()) == oid && materializedRelation(type.getName()) != null)
          return type.getName();
      return null;
    }

    /** The relation whose row type has {@code oid} (issue #10873), or null: name order decides a collision, as in {@link #relationNamed}. */
    String rowTypeNamed(final int oid) {
      if (namesByRowTypeOid == null) {
        namesByRowTypeOid = new HashMap<>();
        for (final DocumentType type : sortedTypes(this))
          namesByRowTypeOid.putIfAbsent(rowTypeOidOf(type.getName()), type.getName());
        // an enum type is named as format_type prints it too (fork issue #492)
        for (final EnumTypes enumType : relationalEnums(this))
          namesByRowTypeOid.putIfAbsent(enumTypeOidOf(enumType.name()), enumType.name());
        for (final Views view : relationalViews(this))
          namesByRowTypeOid.putIfAbsent(rowTypeOidOf(view.name()), view.name());
      }
      return namesByRowTypeOid.get(oid);
    }

    /** The relation or enum type whose array type has {@code oid} (fork issue #952), or null. */
    String elementOfArrayTypeNamed(final int oid) {
      if (namesByArrayTypeOid == null) {
        namesByArrayTypeOid = new HashMap<>();
        for (final DocumentType type : sortedTypes(this))
          namesByArrayTypeOid.putIfAbsent(arrayTypeOidOf(rowTypeOidOf(type.getName())), type.getName());
        for (final Views view : relationalViews(this))
          namesByArrayTypeOid.putIfAbsent(arrayTypeOidOf(rowTypeOidOf(view.name())), view.name());
        for (final EnumTypes enumType : relationalEnums(this))
          namesByArrayTypeOid.putIfAbsent(arrayTypeOidOf(enumTypeOidOf(enumType.name())), enumType.name());
      }
      return namesByArrayTypeOid.get(oid);
    }

    /**
     * The relation an OID names, for the {@code attrelid::regclass} direction of the cast. Built over the
     * types in name order rather than in schema iteration order: {@link #oidOf} derives an OID from a hash,
     * so two names can in principle land on the same one, and this is the first place such a collision
     * would be externally visible - one type's name printed for another type's row. Which of the two wins
     * has to at least not depend on the order a hash set happened to iterate in.
     */
    String relationNamed(final int oid) {
      if (namesByOid == null) {
        namesByOid = new HashMap<>();
        for (final DocumentType type : sortedTypes(this))
          namesByOid.putIfAbsent(oidOf(type.getName()), type.getName());
        for (final Sequence sequence : sequences())
          namesByOid.putIfAbsent(sequence.oid(), sequence.name());
        for (final Views view : relationalViews(this))
          namesByOid.putIfAbsent(oidOf(view.name()), view.name());
      }
      return namesByOid.get(oid);
    }

    /**
     * The sequence of each {@code serial} column of the language's tables (fork issue #247), numbered as {@code pg_attribute}
     * numbers the column. A type that {@code sql} or openCypher made has no {@code serial} column, so none of its own.
     */
    List<Sequence> sequences() {
      if (sequences == null) {
        final List<Sequence> list = new ArrayList<>();
        // the table and the number of the column that OWNED BY named, by the key of the sequence (fork issue #828)
        final Map<Object, int[]> owners = new HashMap<>();
        if (relational)
          for (final DocumentType type : sortedTypes(this)) {
            int attnum = 0;
            for (final Column column : columnsOf(type)) {
              ++attnum;
              final Property property = type.getPropertyIfExists(column.name());
              String name = sequenceOf(column.defaultValue());
              final boolean identity = name == null && property != null
                  && Sequences.keyOf(property.getDefaultValueDefinition()) != null;
              if (identity)
                name = Sequences.identityName(property, type.getName(), column.name());
              if (name != null)
                list.add(new Sequence(name, sequenceOidOf(name), oidOf(type.getName()), attnum, identity));
              if (property != null)
                owners.put(property.getCustomValue(Sequences.OWNED_KEY),
                    new int[] { oidOf(type.getName()), attnum });
            }
          }
        // the sequences that CREATE SEQUENCE made (fork issue #477): in the schema, owned by no column unless
        // OWNED BY names one
        if (relational)
          for (final Sequences.Named named
              : Sequences.named(database())) {
            final int[] owner = owners.getOrDefault(named.key(), new int[2]);
            list.add(new Sequence(named.name(), sequenceOidOf(named.name()), owner[0], owner[1], false));
          }
        sequences = list;
      }
      return sequences;
    }

    /**
     * The type a relation name names, given the name with its quoting already taken off by
     * {@link RowResolver#unqualify} - so whether the client quoted it is not something this method can
     * still tell, and the order the two lookups run in is what stands in for it.
     * <p>
     * The exact match runs first. For a quoted name that is what PostgreSQL means, since a quoted
     * identifier is itself; for an unquoted one PostgreSQL would have folded it to lower case and found
     * nothing, and taking the exact match anyway is the deliberate divergence that keeps a case-sensitive
     * schema addressable - {@code SELECT * FROM Article} has to reach the type spelled that way.
     * <p>
     * Then the case-insensitive one, because a client that wrote an unquoted {@code article} still means
     * the type spelled {@code Article}. Two or more types differing only in case answer nothing: none of
     * them is the one meant, and picking one would be a guess.
     */
    DocumentType typeNamed(final String name) {
      if (name.isEmpty())
        return null;
      // a type the principal may not read is not a relation of this catalog, the answer for a name that does not exist
      if (database.getSchema().existsType(name)) {
        final DocumentType type = database.getSchema().getType(name);
        return SecurityHelper.isReadable((DatabaseInternal) database, type) ? type : null;
      }

      if (typesByFoldedName == null) {
        typesByFoldedName = new HashMap<>();
        for (final DocumentType type : sortedTypes(this)) {
          final String folded = type.getName().toLowerCase(Locale.ENGLISH);
          // A folded name stays in the map once it is struck out, mapped to null. containsKey is what tells
          // "not seen yet" from "seen and struck out", and removing the entry instead would not: a third
          // name folding the same way would find the key absent and install itself as the answer.
          if (typesByFoldedName.containsKey(folded))
            typesByFoldedName.put(folded, null);
          else
            typesByFoldedName.put(folded, type);
        }
      }

      // Absent and struck out both answer null here, and both mean the same thing: no type this name names.
      return typesByFoldedName.get(name.toLowerCase(Locale.ENGLISH));
    }
  }

  /** One emulated catalog row, holding the columns of every relation the query could have joined. */
  private static class Row {
    final Map<String, Map<String, Object>> relations = new HashMap<>();
    /**
     * For a row of a join (issue #10473), the key {@link #relations} holds each FROM entry's columns under, so that two entries
     * naming one relation read two rows; null for the rows of the other statements, whose entries are told apart by relation.
     */
    String[]                               keys;
    /** Whether a derived table's row carries two columns announced alike, see {@link #announcedName}. */
    boolean duplicateNames;

    /** The columns FROM entry {@code index} reads in this row, null when it is not bound. */
    Map<String, Object> columnsOf(final List<FromEntry> from, final int index) {
      return relations.get(keys != null ? keys[index] : from.get(index).relation);
    }

    Map<String, Object> of(final String relation) {
      return relations.computeIfAbsent(relation, name -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER));
    }

    Row with(final String relation, final Object... namesAndValues) {
      final Map<String, Object> columns = of(relation);
      for (int i = 0; i < namesAndValues.length; i += 2)
        columns.put((String) namesAndValues[i], namesAndValues[i + 1]);
      return this;
    }

    /** Adopts an already-projected row of a derived table as this row's only relation. */
    Row withAll(final String relation, final Map<String, Object> values) {
      of(relation).putAll(values);
      for (final String column : values.keySet())
        if (column.indexOf('\0') >= 0) {
          duplicateNames = true;
          break;
        }
      return this;
    }

    /**
     * Whether a name read from these columns is ambiguous: a derived table announced two columns under it, and
     * PostgreSQL refuses to guess which one a reference means.
     */
    boolean isAmbiguous(final Map<String, Object> columns, final String name) {
      return duplicateNames && columns.containsKey(name + "\0" + 2);
    }

    /**
     * Every column of every emulated relation that this row does not explicitly set answers NULL rather than
     * "no such column", so a query joining a relation whose content ArcadeDB has no equivalent of - comments,
     * defaults, collations - gets the empty answer PostgreSQL's own LEFT JOIN would give it.
     */
    Row complete() {
      for (final Map.Entry<String, Set<String>> relation : RELATIONS.entrySet()) {
        // a statement that reads one of these joins the rows of its own (issue #10473), so no row of another carries them
        if (JOINED_RELATIONS.contains(relation.getKey()))
          continue;
        final Map<String, Object> columns = of(relation.getKey());
        for (final String column : relation.getValue())
          columns.putIfAbsent(column, null);
      }
      return this;
    }
  }

  private static List<Row> buildRows(final Family family, final Context context) {
    return switch (family) {
      // Five families, one row, the SAME row: this catalog models exactly one of each of these things, and
      // singletonRow() carries all five on it (issue #7868), so which of them a query naming two is decided to be
      // about cannot change the answer. Splitting them into five builders is what left them FROM-order dependent:
      // a ROLES row carried no pg_database, so `SELECT r.rolname, d.datname FROM pg_roles r, pg_database d` read
      // datname out of the null fill while the same query with the FROM order swapped answered it.
      case DATABASES, ROLES, PRIVILEGES, CHARACTER_SETS -> List.of(singletonRow(context).complete());
      case COLLATIONS -> collationRows(context);
      case SCHEMAS -> schemaRows(context);
      case ACCESS_METHODS -> accessMethodRows(context);
      case TABLES -> relationRows(context, RELKIND_TABLE);
      case MATVIEWS -> relationRows(context, RELKIND_MATERIALIZED_VIEW);
      case COLUMNS -> columnRows(context, true);
      case CLASSES -> classRows(context);
      case ATTRIBUTES -> attributeRows(context);
      case TYPES -> typeRows(context);
      case ATTRDEFS -> defaultRows(context);
      // pg_views and information_schema.views list the relations of kind 'v', a view that stores nothing, and ArcadeDB has none:
      // a materialized view is kind 'm', which PostgreSQL lists in pg_matviews and in neither of these (issue #10691)
      // the views of the postgresql language are the only ones there are (fork issue #491)
      case VIEWS -> viewRows(context);
    };
  }

  /**
   * One row per type this protocol can produce, which is the only set of types it can honestly describe. The
   * values come from {@link PostgresTypeCatalog}, so a client reading pg_type through the generic catalog is
   * told exactly what {@code SELECT ... FROM pg_type} tells it through the recogniser that runs first.
   * <p>
   * This is what makes the Apache Arrow ADBC driver able to connect (issue #7178). Its type-resolver
   * bootstrap - {@code SELECT oid, typname, typreceive, typbasetype, typrelid, typarray FROM pg_catalog.pg_type
   * WHERE (typreceive != 0 OR typsend != 0) AND typtype != 'r' AND typreceive::TEXT != 'array_recv'} - is a
   * shape no regular expression should be asked to read, and the driver rejects the connection outright when
   * the answer has no columns rather than falling back to anything.
   * <p>
   * Issue #7224: each row carries the {@code pg_namespace} row of the schema the type lives in, because a type
   * query that names pg_namespace does so to qualify each type - {@code DatabaseMetaData.getTypeInfo()} joins
   * it and then filters on {@code n.nspname != 'pg_toast'}. Left to {@link Row#complete()}'s null fill that
   * predicate would read as UNKNOWN and, TYPES being the family that does not tolerate an unreadable filter,
   * the whole query would be declined. The schema is pg_catalog rather than the database's own, which is what
   * {@code pg_type.typnamespace} already says these types are in, so the join column and the joined row agree.
   */
  private static List<Row> typeRows(final Context context) {
    final List<PostgresType> types = PostgresTypeCatalog.types();
    final List<Row> rows = new ArrayList<>(types.size());

    for (final PostgresType type : types) {
      // Built on singletonRow() like every other row, so the owner a type query joins on typowner is on the row
      // (issue #7868), re-pointed at pg_catalog afterwards: that is the schema typnamespace says these types are
      // in, so the join column and the joined row agree.
      final Row row = describeType(singletonRow(context), type);
      // and carrying the collation its typcollation names, as a relation's row carries its access method: a join on typcollation
      // finds name's C (issue #12449)
      if (PostgresTypeCatalog.collation(type) == PostgresTypeCatalog.C_COLLATION_OID)
        row.with("pg_collation", C_COLLATION_VALUES);
      rows.add(inSchema(row, row.of("pg_type").get("typnamespace"), PG_CATALOG_SCHEMA).complete());
    }

    // the names of the types of the schema, for those of their array types
    final Set<String> taken = new HashSet<>();
    for (final DocumentType type : sortedTypes(context))
      taken.add(type.getName());
    for (final Views view : relationalViews(context))
      taken.add(view.name());
    for (final EnumTypes type : relationalEnums(context))
      taken.add(type.name());

    final Map<String, String> arrayNames = ArrayTypeNames.of(taken);

    // The row type of every relation (issue #10873), in the relation's own schema, carrying the relation typrelid names
    for (final DocumentType type : sortedTypes(context)) {
      rows.add(relationRow(context, type).complete());
      rows.add(typeRow(context, arrayTypeColumns(rowTypeColumns(type.getName()), arrayNames)));
    }
    for (final Views view : relationalViews(context)) {
      rows.add(typeRow(context, rowTypeColumns(view.name())));
      rows.add(typeRow(context, arrayTypeColumns(rowTypeColumns(view.name()), arrayNames)));
    }

    // the enum types of the postgresql language (fork issue #492), in the schema of the database
    for (final EnumTypes type : relationalEnums(context)) {
      rows.add(typeRow(context, enumTypeColumns(type.name())));
      rows.add(typeRow(context, arrayTypeColumns(enumTypeColumns(type.name()), arrayNames)));
    }

    return rows;
  }

  /** A row of {@code pg_type} for a type of the schema of the database that no relation's row describes. */
  private static Row typeRow(final Context context, final Map<String, Object> columns) {
    final Row row = singletonRow(context);
    row.of("pg_type").putAll(columns);
    return row.complete();
  }

  /**
   * Re-points the columns that say WHICH SCHEMA a row is about, on every relation that has any - not only
   * {@code pg_namespace}. {@link #singletonRow} sets them all to the database's own schema, which is right for
   * every row except a type row: the types this protocol produces live in {@code pg_catalog}, which is what
   * {@code pg_type.typnamespace} already says, so a type row has to move them all together or the relations it
   * carries contradict each other - pg_namespace answering {@code pg_catalog} while
   * {@code information_schema.schemata} and {@code usage_privileges} still named the user's schema (found in
   * review of issue #7868).
   * <p>
   * The CATALOG columns are deliberately not moved: in PostgreSQL a catalog is a database, not a schema, and
   * these rows are all in the one database this connection is on whichever schema they describe.
   */
  private static Row inSchema(final Row row, final Object oid, final String name) {
    return row//
        .with("pg_namespace", "oid", oid, "nspname", name, "nspowner", OWNER_OID)//
        .with("information_schema.schemata", "schema_name", name)//
        .with("information_schema.usage_privileges", "object_schema", name, "object_name", name);
  }

  /**
   * Fills a row's {@code pg_type} columns with the given type's, which is the one place that decides what
   * this catalog says a type is. Both callers need it to be the same answer: a client that enumerates
   * pg_type and one that reads a column's type off a {@code pg_attribute} join must not be told two
   * different things about the same OID.
   */
  private static Row describeType(final Row row, final PostgresType type) {
    final Map<String, Object> columns = row.of("pg_type");
    for (final String column : PostgresTypeCatalog.COLUMNS)
      columns.put(column, PostgresTypeCatalog.columnValue(type, column));
    return row;
  }

  /**
   * The row every other row in this catalog is built on: everything this catalog models exactly ONE of - the
   * schema, the role that owns it, the database, the one USAGE privilege on that schema, the one character set
   * and the one collation. They are carried TOGETHER, on every row, rather than one per family.
   * <p>
   * Issue #7868. A relation a query names purely to QUALIFY its rows has to be carried on each emitted row, or
   * the join reads {@link Row#complete()}'s null fill: {@code JOIN pg_roles r ON r.oid = c.relowner} - the shape
   * a GUI browser uses to list tables with their owner - answered NULL for every table, even though the catalog
   * returns the name from {@code pg_get_userbyid(c.relowner)} and stamps {@link #OWNER_OID} on the very column
   * being joined. The same held for {@code nspowner}, {@code typowner} and {@code datdba}.
   * <p>
   * Carrying ALL of them here rather than each family building its own row is what makes {@link #rank()}'s tie
   * among these six immaterial instead of merely undocumented. A row per family left them FROM-order dependent
   * pairwise - a ROLES row had no {@code pg_database} columns, so {@code SELECT r.rolname, d.datname FROM
   * pg_roles r, pg_database d} answered a NULL {@code datname} while the same query with the FROM order swapped
   * answered it - which is the #7224 defect one level up, inside the tied bucket (found in review).
   * <p>
   * It costs nothing: {@link Row#complete()} already materialises EVERY column of EVERY modelled relation on
   * every row it emits. The only thing this decides is whether those columns hold the catalog's answer or a NULL.
   * <p>
   * Only the connected user is described as a role: enumerating the server's accounts is not something an
   * emulated catalog should hand out, and no client needs it to browse the database it is connected to.
   */
  private static Row singletonRow(final Context context) {
    final String schema = context.schema();
    return new Row()//
        .with("pg_namespace", "oid", SCHEMA_OID, "nspname", schema, "nspowner", OWNER_OID)//
        .with("information_schema.schemata", "catalog_name", context.catalog(), "schema_name", schema, "schema_owner",
            context.userName())//
        .with("pg_roles", "oid", OWNER_OID, "rolname", context.userName(), "rolsuper", Boolean.FALSE, "rolinherit",
            Boolean.TRUE, "rolcreaterole", Boolean.FALSE, "rolcreatedb", Boolean.FALSE, "rolcanlogin", Boolean.TRUE,//
            "rolreplication", Boolean.FALSE, "rolconnlimit", -1, "rolbypassrls", Boolean.FALSE)//
        .with("pg_user", "usename", context.userName(), "usesysid", OWNER_OID, "usecreatedb", Boolean.FALSE,//
            "usesuper", Boolean.FALSE, "userepl", Boolean.FALSE, "usebypassrls", Boolean.FALSE)//
        // the database is named by the database, and not by its schema, which is public for a statement of the postgresql
        // language: DBeaver finds its own row by datname (fork issue #141)
        .with("pg_database", "oid", FIRST_USER_OID, "datname", context.catalog(), "datdba", OWNER_OID,//
            // 6 is UTF8 in PostgreSQL's pg_encoding table, which is the only encoding this protocol speaks.
            "encoding", 6, "datcollate", "C", "datctype", "C", "datistemplate", Boolean.FALSE, "datallowconn",
            Boolean.TRUE, "datconnlimit", -1, "dattablespace", 0, "datlocprovider", "c")//
        .with("information_schema.usage_privileges", "grantor", context.userName(), "grantee", context.userName(),//
            "object_catalog", context.catalog(), "object_schema", schema, "object_name", schema, "object_type", "SCHEMA",//
            "privilege_type", "USAGE", "is_grantable", "NO")//
        .with("information_schema.character_sets", "character_set_catalog", null, "character_set_schema", null,//
            "character_set_name", "UTF8", "character_repertoire", "UCS", "form_of_use", "UTF8",//
            "default_collate_catalog", context.catalog(), "default_collate_schema", PG_CATALOG_SCHEMA, "default_collate_name",
            "default")//
        .with("information_schema.collations", "collation_catalog", context.catalog(), "collation_schema", PG_CATALOG_SCHEMA,//
            "collation_name", "default", "pad_attribute", "NO PAD")//
        // the collation every text type names in pg_type.typcollation, with PostgreSQL's own OID and provider (issue #10711)
        .with("pg_collation", DEFAULT_COLLATION_VALUES);
  }

  /**
   * {@code pg_collation} and {@code information_schema.collations}: the default collation every text type names in typcollation
   * (issue #10711), then {@code C}, the one {@code name} names (issue #12449). The same two rows whichever statement reads them,
   * alone or through a join.
   */
  private static List<Row> collationRows(final Context context) {
    return List.of(singletonRow(context).complete(), singletonRow(context).with("pg_collation", C_COLLATION_VALUES)
        .with("information_schema.collations", "collation_name", "C").complete());
  }

  /**
   * {@code pg_namespace} and {@code information_schema.schemata}: {@code pg_catalog}, which every type this protocol produces names
   * in {@code typnamespace}, then the database's own schema, the one every type of the user is in. The same two rows whichever
   * statement reads them, alone or through a join (issue #10745): read alone, the relation had only the second one, so a client that
   * loads the schemas up front and resolves {@code typnamespace} against them resolved nothing.
   */
  /** {@code pg_views} and {@code information_schema.views}: the views of the language, none for any other (fork issue #491). */
  private static List<Row> viewRows(final Context context) {
    final List<Row> rows = new ArrayList<>();
    if (!context.relational)
      return rows;
    final String schema = context.schema();
    for (final Views view : Views.all(context.database()))
      rows.add(singletonRow(context)//
          .with("pg_views", "schemaname", schema, "viewname", view.name(), "viewowner", context.userName(), "definition",
              view.query() + ";")//
          .with("information_schema.views", "table_catalog", context.catalog(), "table_schema", schema, "table_name", view.name(),
              "view_definition", view.query() + ";", "check_option", "NONE", "is_updatable", "NO", "is_insertable_into", "NO")
          .complete());
    return rows;
  }

  private static List<Row> schemaRows(final Context context) {
    final Row catalog = inSchema(singletonRow(context), PostgresTypeCatalog.PG_CATALOG_OID, PG_CATALOG_SCHEMA).complete();
    // the language lists information_schema too, as PostgreSQL does: SQLAlchemy's get_schema_names reads it (fork issue #247)
    if (context.relational)
      return List.of(catalog, singletonRow(context).complete(),
          inSchema(singletonRow(context), INFORMATION_SCHEMA_OID, "information_schema").complete());
    return List.of(catalog, singletonRow(context).complete());
  }

  /**
   * {@code pg_am}: the heap every type is stored in, and the families of index, whichever statement reads them (issue #10745). A
   * relation's own row carries the one access method it is stored with, which is what a join on {@code relam} reads.
   */
  private static List<Row> accessMethodRows(final Context context) {
    final List<Row> rows = new ArrayList<>();
    rows.add(singletonRow(context).with("pg_am", HEAP_ACCESS_METHOD_VALUES).complete());
    for (final PostgresCatalogIndexes.AccessMethod method : PostgresCatalogIndexes.ACCESS_METHODS) {
      // the language lists spgist too, which operator classes of its pg_opclass name (fork issue #247)
      if (context.relational && method == PostgresCatalogIndexes.HNSW)
        rows.add(singletonRow(context).with("pg_am", PostgresCatalogIndexes.accessMethodValues(PostgresCatalogIndexes.SPGIST))
            .complete());
      rows.add(singletonRow(context).with("pg_am", PostgresCatalogIndexes.accessMethodValues(method)).complete());
    }
    return rows;
  }

  /**
   * The relations of the schema of one kind, or of every kind for a null {@code relkind}, in name order: each type is one, of
   * the kind {@link Context#relkindOf} says it is (issue #10691).
   */
  private static List<Row> relationRows(final Context context, final String relkind) {
    final List<DocumentType> types = sortedTypes(context);
    final List<Row> rows = new ArrayList<>(types.size());

    for (final DocumentType type : types)
      if (relkind == null || relkind.equals(context.relkindOf(type.getName())))
        rows.add(relationRow(context, type).complete());

    return rows;
  }

  /**
   * The row of a type as a relation. Which relations name it follows from its kind alone, so that no two of them can describe it in
   * two ways (issue #10691): a table is in {@code pg_tables} and {@code information_schema.tables}, a materialized view - or the
   * backing type of a continuous aggregate - is in {@code pg_matviews} and in neither of those, as PostgreSQL lists one.
   */
  private static Row relationRow(final Context context, final DocumentType type) {
    final String schema = context.schema();
    final String name = type.getName();
    final int oid = oidOf(name);
    final MaterializedRelation view = context.materializedRelation(name);

    // relhasindex and hasindexes follow pg_index (issue #10473): psql's \d reads the flag before it lists the indexes of a table
    final boolean hasIndexes = context.hasIndexes(name);
    final Row row = singletonRow(context)//
        .with("pg_class", "oid", oid, "relname", name, "relnamespace", SCHEMA_OID, "relowner", OWNER_OID,//
            // the number of its pg_attribute rows, as in PostgreSQL: the one list of columns they are built from (issue #10799),
            // inherited properties in, hidden ones out and a name clash merged into one column (issue #10594)
            "relkind", view == null ? RELKIND_TABLE : RELKIND_MATERIALIZED_VIEW, "relpersistence", "p", "relnatts",
            context.columnsOf(type).size(),//
            // a materialized view has its _RETURN rule in pg_rewrite (issue #10976), a table has none
            "relhasindex", hasIndexes, "relhasrules", view != null,//
            "relhastriggers", Boolean.FALSE, "relhassubclass", !type.getSubTypes().isEmpty(),//
            "relispartition", Boolean.FALSE, "relisshared", Boolean.FALSE, "relispopulated", view == null || view.populated(),//
            "relrowsecurity", Boolean.FALSE, "relforcerowsecurity", Boolean.FALSE,//
            // psql asks for the check constraints of a table only when this is not zero (fork issue #297)
            "relchecks", (int) context.checks().stream().filter(check -> check.type().getName().equals(type.getName())).count(),//
            // -1 is PostgreSQL's own "never analysed, count unknown", which is honest here: counting the
            // records of every type to answer a table list would turn a metadata query into a full scan.
            // reltype names the relation's row type, which pg_type has (issue #10873): 0 is PostgreSQL's answer for an index alone
            "reltuples", -1, "relpages", 0, "relallfrozen", 0, "relam", HEAP_ACCESS_METHOD_OID, "reltype", rowTypeOidOf(name), "relfilenode", oid,
            "reltablespace", 0, "reloftype", 0, "reltoastrelid", 0, "relreplident", "d", "relrewrite", 0)//
        .with("pg_am", HEAP_ACCESS_METHOD_VALUES);
    // the type row a join on reltype reads, and the one pg_type itself lists for the relation
    row.of("pg_type").putAll(rowTypeColumns(name));

    if (view != null)
      return row.with("pg_matviews", "schemaname", schema, "matviewname", name, "matviewowner", context.userName(),//
          "hasindexes", hasIndexes, "ispopulated", view.populated(), "definition", context.definitionOf(name));

    return row//
        .with("pg_tables", "schemaname", schema, "tablename", name, "tableowner", context.userName(),//
            "hasindexes", hasIndexes, "hasrules", Boolean.FALSE, "hastriggers", Boolean.FALSE,//
            "rowsecurity", Boolean.FALSE)//
        .with("information_schema.tables", "table_catalog", context.catalog(), "table_schema", schema, "table_name",
            name, "table_type", "BASE TABLE", "is_insertable_into", "YES", "is_typed", "NO");
  }

  /**
   * The columns of the relations, each carrying its relation's row. {@code information_schema.columns} lists the columns of the
   * relations {@code information_schema.tables} does, so with {@code onlyTables} a materialized view's are left out, as PostgreSQL
   * leaves them out; {@code pg_attribute} has the columns of every relation (issue #10691).
   */
  private static List<Row> columnRows(final Context context, final boolean onlyTables) {
    final String schema = context.schema();
    final List<Row> rows = new ArrayList<>();

    for (final DocumentType type : sortedTypes(context)) {
      final boolean table = RELKIND_TABLE.equals(context.relkindOf(type.getName()));
      if (onlyTables && !table)
        continue;
      int ordinal = 0;
      for (final Column column : context.columnsOf(type)) {
        ++ordinal;
        final PostgresType pgType = column.type();
        final Object defaultValue = column.defaultValue();
        // what atthasdef and pg_attrdef say: the declared default, or the one of the record id, which information_schema lacks
        final Identity identity = column.identity();
        // a generated column keeps its expression in pg_attrdef, and has no column_default (fork issue #972)
        final Object attributeDefault = identity == Identity.RECORD_ID ? RECORD_ID_DEFAULT
            : column.generation() != null ? column.generation() : defaultValue;
        final boolean notNull = column.notNull();

        // a column no parent has is the relation's own: a property it declares, or a column the query of a view projects
        final int inheritedCount = inheritedCount(type, column.name());
        final boolean local = inheritedCount == 0 || type.existsProperty(column.name());

        final Object printedDefault = printedDefault(context, column, attributeDefault);

        final Row row = relationRow(context, type)//
            .with("pg_attribute", attributeValues(oidOf(type.getName()), column.name(), ordinal, pgType, notNull,
                attributeDefault != null, local, inheritedCount, identity, typeModifierOf(column.modifier(), pgType, column.fractionDigits())));
        if (column.generation() != null)
          row.with("pg_attribute", "attgenerated", "s");
        if (column.enumName() != null)
          // a column of an enum type is of that type: its OID, its size of four bytes (fork issue #492)
          row.with("pg_attribute", "atttypid", enumTypeOidOf(column.enumName()), "attlen", 4, "attbyval", Boolean.TRUE);
        if (table)
          row.with("information_schema.columns", "table_catalog", context.catalog(), "table_schema", schema, "table_name",
                type.getName(), "column_name", column.name(), "ordinal_position", ordinal,//
                "column_default", defaultValue == null ? null : defaultValue.toString(),//
                // data_type is the SQL standard name and udt_name the pg_type one: PostgreSQL keeps the two apart, and an
                // array is the literal ARRAY in the first (its element type is another relation's business) - issue #10370
                "is_nullable", notNull ? "NO" : "YES", "data_type",
                column.enumName() != null ? "USER-DEFINED" : pgType.isArrayType() ? "ARRAY" : pgType.sqlName(),
                "udt_catalog", context.catalog(), "udt_schema", column.enumName() != null ? schema : PG_CATALOG_SCHEMA, "udt_name",
                column.enumName() != null ? column.enumName() : pgType.typeName,
                // the record id of the language is GENERATED ALWAYS AS IDENTITY: the engine gives it and a statement cannot
                "is_identity", identity == Identity.NONE ? "NO" : "YES", "identity_generation",
                identity.generation(), "is_generated", column.generation() == null ? "NEVER" : "ALWAYS", "generation_expression",
                column.generation(), "is_updatable", "YES",//
                // a column without a length, a precision or a scale has PostgreSQL's typmod -1, and the figures below are the
                // ones it answers for a built-in type declared bare; a varchar(n) and a numeric(p,s) have their own (fork issue #226)
                "character_maximum_length", maximumLength(column.modifier()), "character_octet_length",
                column.modifier() != null && !column.modifier().isNumeric() ? Integer.valueOf(column.modifier().size() * 4)
                    : characterOctetLength(pgType),
                "numeric_precision", column.modifier() != null && column.modifier().isNumeric()
                    ? Integer.valueOf(column.modifier().size()) : numericPrecision(pgType),
                "numeric_precision_radix", numericPrecisionRadix(pgType), "numeric_scale",
                column.modifier() != null && column.modifier().isNumeric()
                    ? Integer.valueOf(column.modifier().scale() & 0x7ff) : numericScale(pgType),
                "datetime_precision", datetimePrecision(pgType, column.fractionDigits()));

        if (attributeDefault != null)
          // pg_attrdef's adbin is a parsed expression that pg_get_expr() prints; here it holds the text
          // pg_get_expr() is to print, which for a declared default is the one information_schema.columns reports.
          row.with("pg_attrdef", "oid", CatalogOids.attributeDefault(type.getName(), column.name()), "adrelid",
              oidOf(type.getName()), "adnum", ordinal, "adbin", printedDefault,
              "adsrc", printedDefault);

        // The type row a client joins pg_attribute to in order to name the column's type. It describes the
        // column's own type, which is the only reading of that join that makes sense.
        describeType(row, pgType);
        if (column.enumName() != null)
          row.of("pg_type").putAll(enumTypeColumns(column.enumName()));
          // and its attribute is stored and aligned as the enum is, with no collation
          row.of("pg_attribute").put("attstorage", row.of("pg_type").get("typstorage"));
          row.of("pg_attribute").put("attalign", row.of("pg_type").get("typalign"));
          row.of("pg_attribute").put("attcollation", row.of("pg_type").get("typcollation"));
        rows.add(row.complete());
      }
    }

    return rows;
  }

  /**
   * The {@code pg_attribute} columns of the {@code ordinal}th column of a relation, name and value in turn: the one answer for a
   * table's columns and for the key columns of its indexes (issue #10473), so a client reading one is told what it reads in the other.
   * {@code local} and {@code inheritedCount} are {@code attislocal} and {@code attinhcount}: whether the relation declares the
   * column itself, and from how many of its direct parents it inherits it (issue #10594).
   */
  private static Object[] attributeValues(final int relationOid, final String name, final int ordinal, final PostgresType pgType,
      final boolean notNull, final boolean hasDefault, final boolean local, final int inheritedCount, final Identity identity,
      final int typmod) {
    return new Object[] { "attrelid", relationOid, "attname", name, "attnum", ordinal, "atttypid", pgType.code, "attlen",
        pgType.size, "atttypmod", typmod, "attnotnull", notNull, "atthasdef", hasDefault, "attisdropped", Boolean.FALSE, "attislocal",
        local, "attinhcount", inheritedCount, "attndims", pgType.isArrayType() ? 1 : 0,
        // the collation of the column's type, as PostgreSQL stores it, so a join to pg_type reads one answer (issue #10873)
        "attcollation", PostgresTypeCatalog.collation(pgType), "attstattarget", -1,
        "attidentity", identity.code, "attgenerated", "", "atthasmissing", Boolean.FALSE, "attbyval", pgType.size > 0 && pgType.size <= 8,
        // as the column's type has them: pg_dump writes an ALTER TABLE for a storage that differs from typstorage
        "attalign", PostgresTypeCatalog.align(pgType), "attcompression", "",
        "attstorage", PostgresTypeCatalog.storage(pgType) };
  }

  /** One row per column that declares a default: pg_attrdef's rows, each carrying its column's (issue #10228). */
  private static List<Row> defaultRows(final Context context) {
    final List<Row> rows = new ArrayList<>();
    for (final Row row : context.rows(Family.COLUMNS))
      if (row.relations.get("pg_attrdef").get("adrelid") != null)
        rows.add(row);
    return rows;
  }

  // ---------------------------------------------------------------- the rows of a join (issue #10473)

  /** A relation's row: every column it has, NULL unless {@code namesAndValues} gives it, so that a column no one set still reads. */
  private static Map<String, Object> completeMap(final String relation, final Object... namesAndValues) {
    final Map<String, Object> columns = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    for (final String column : RELATIONS.get(relation))
      columns.put(column, null);
    for (int i = 0; i < namesAndValues.length; i += 2)
      columns.put((String) namesAndValues[i], namesAndValues[i + 1]);
    return columns;
  }

  /** What an entry reads when an outer join matched nothing: the columns of its relation, all NULL. */
  private static Map<String, Object> nullRow(final String relation) {
    return completeMap(relation);
  }

  /**
   * The rows a join reads from {@code relation}, one map of its columns each. Those of a relation that belongs to a family are the
   * rows the other statements are answered from, so the two cannot disagree: a join may filter them, never add one (issue #10745).
   * The indexes, the constraints and the inheritance are built here, and a relation with no equivalent in ArcadeDB has no row.
   */
  private static List<Map<String, Object>> buildJoinRows(final String relation, final Context context) {
    return switch (relation) {
      case "pg_range" -> List.of();
      case "pg_description" -> descriptionRows(context);
      case "pg_enum" -> enumRows(context);
      case "pg_index" -> indexRows(context);
      case "pg_indexes" -> indexListRows(context);
      case "pg_constraint" -> constraintRows(context);
      case "information_schema.table_constraints" -> tableConstraintRows(context);
      case "information_schema.key_column_usage" -> keyColumnRows(context);
      case "pg_inherits" -> inheritanceRows(context);
      case "pg_depend" -> dependRows(context);
      case "pg_rewrite" -> rewriteRows(context);
      case "pg_sequence" -> sequenceRows(context);
      case "pg_tablespace" -> tablespaceRows();
      case "pg_settings" -> settingRows(context);
      default -> familyRows(relation, context);
    };
  }

  /**
   * The rows of a statistics view (fork issue #946): the one of the server or of this database, or one for each table or index. The
   * server keeps none of the counters, so they are NULL, except for {@code n_live_tup}, which is the number of records of the table.
   */
  private static List<Map<String, Object>> statisticsRows(final String view, final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    switch (view) {
      case "pg_stat_archiver", "pg_stat_bgwriter" -> rows.add(statisticsRow(view));
      case "pg_stat_database", "pg_stat_database_conflicts" ->
          rows.add(statisticsRow(view, "datid", FIRST_USER_OID, "datname", context.catalog()));
      case "pg_stat_user_tables", "pg_statio_user_tables" -> {
        for (final DocumentType type : sortedTypes(context)) {
          final Map<String, Object> row = statisticsRow(view, "relid", oidOf(type.getName()), "schemaname", context.schema(),
              "relname", type.getName());
          if (row.containsKey("n_live_tup"))
            row.put("n_live_tup", context.database().countType(type.getName(), false));
          rows.add(row);
        }
      }
      default -> {
        for (final PostgresCatalogIndexes.Info index : context.indexes())
          rows.add(statisticsRow(view, "relid", index.tableOid(), "indexrelid", index.oid(), "schemaname", context.schema(),
              "relname", index.type().getName(), "indexrelname", index.name()));
      }
    }
    return rows;
  }

  private static Map<String, Object> statisticsRow(final String view, final Object... namesAndValues) {
    final Map<String, Object> row = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    for (final String column : LANGUAGE_RELATIONS.get(view))
      row.put(column, null);
    for (int i = 0; i < namesAndValues.length; i += 2)
      row.put((String) namesAndValues[i], namesAndValues[i + 1]);
    return row;
  }

  /**
   * {@code pg_description}: the comments on the tables, their columns, indexes, and constraints, on the views, and on the
   * sequences (fork issue #852).
   */
  private static List<Map<String, Object>> descriptionRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    for (final Table table : context.tables().values()) {
      final int oid = oidOf(table.name());
      describe(rows, oid, 0, Comments.ofTable(table.documentType()));
      int number = 0;
      for (final com.arcadedb.query.postgresql.catalog.Column column : table.listedColumns())
        describe(rows, oid, ++number, Comments.ofColumn(table, column));
    }
    if (context.relational)
      for (final PostgresCatalogIndexes.Info index : context.indexes())
        if (!index.hasConstraint())
          describe(rows, index.oid(), 0, Comments.ofIndex(index.type(), index.name()));
    for (final Views view : relationalViews(context))
      describe(rows, oidOf(view.name()), 0, Comments.ofView(context.database(), view.name()));
    context.constraintComments().forEach((oid, comment) -> rows.add(completeMap("pg_description", "objoid", oid, "classoid",
        PG_CONSTRAINT_RELATION_OID, "objsubid", 0, "description", comment)));
    for (final Sequence sequence : context.sequences())
      describe(rows, sequence.oid(), 0, context.sequenceComment(sequence.name()));
    return rows;
  }

  private static void describe(final List<Map<String, Object>> rows, final int oid, final int number, final String comment) {
    if (comment != null)
      rows.add(completeMap("pg_description", "objoid", oid, "classoid", PG_CLASS_RELATION_OID, "objsubid", number, "description", comment));
  }

  /** {@code pg_tablespace}: the two tablespaces of every PostgreSQL, owned by the bootstrap superuser. */
  private static List<Map<String, Object>> tablespaceRows() {
    final List<Map<String, Object>> rows = new ArrayList<>(TABLESPACES.length);
    for (final Object[] tablespace : TABLESPACES)
      rows.add(completeMap("pg_tablespace", "oid", tablespace[0], "spcname", tablespace[1], "spcowner", OWNER_OID));
    return rows;
  }

  /**
   * {@code pg_settings}: a row per parameter {@code SHOW ALL} lists for this connection, with the value {@code SHOW} answers, so that
   * the two cannot disagree (issue #10591). A parameter this server has no value for is absent, as it is from {@code SHOW ALL}.
   * Only name, setting, context and pending_restart are filled: the type, unit, bounds and descriptions of a parameter are not
   * modelled, and a client that reads one of them reads NULL.
   */
  private static List<Map<String, Object>> settingRows(final Context context) {
    final List<String[]> settings = context.settings().showAll();
    final List<Map<String, Object>> rows = new ArrayList<>(settings.size());
    for (final String[] setting : settings)
      rows.add(completeMap("pg_settings", "name", setting[0], "setting", setting[1], "context",
          PostgresSessionSettings.contextOf(setting[0]), "pending_restart", Boolean.FALSE));
    return rows;
  }

  /** The rows of a relation that belongs to a family, read off the rows of that family; none for one that belongs to none. */
  private static List<Map<String, Object>> familyRows(final String relation, final Context context) {
    final Family family = FAMILIES.get(relation);
    if (family == null)
      return List.of();
    final List<Row> rows = context.rows(family);
    final List<Map<String, Object>> maps = new ArrayList<>(rows.size());
    for (final Row row : rows)
      maps.add(row.relations.get(relation));
    return maps;
  }

  /**
   * {@code pg_class}: a row per type and then one per index, which PostgreSQL keeps in the same relation under their own kind
   * (issue #10473). An index row carries the access method of the index as its {@code pg_am}.
   */
  private static List<Row> classRows(final Context context) {
    final List<Row> rows = new ArrayList<>(relationRows(context, null));
    for (final Views view : relationalViews(context))
      rows.add(viewClassRow(context, view).complete());
    for (final PostgresCatalogIndexes.Info index : context.indexes())
      rows.add(indexRow(context, index).complete());
    for (final Sequence sequence : context.sequences())
      rows.add(singletonRow(context).with("pg_class", sequenceClassValues(sequence)).complete());
    return rows;
  }

  /** The views of the language, none for any other (fork issue #491): what {@code pg_class} and {@code pg_attribute} add to the types. */
  // read once for a statement: ::regtype asks for them row by row
  private static List<Views> relationalViews(final Context context) {
    if (context.views == null)
      context.views = context.relational ? Views.all(context.database()) : List.of();
    return context.views;
  }

  /** The type of a column of a view, from the type name its plan recorded; text for one this protocol has no name for. */
  private static PostgresType viewColumnType(final String typeName) {
    final PostgresType type = PostgresType.byName(typeName);
    return type == null ? PostgresType.TEXT : type;
  }

  /**
   * The row of a view as a relation, as PostgreSQL 18 lists one: {@code relkind v}, a {@code _RETURN} rule, no storage and no access
   * method, and the {@code pg_type} row of its row type. It is in {@code pg_class} and {@code pg_attribute} only: {@code pg_tables}
   * and the table half of {@code information_schema} leave a view out, as PostgreSQL does.
   */
  private static Row viewClassRow(final Context context, final Views view) {
    final String name = view.name();
    final Row row = singletonRow(context)//
        .with("pg_class", "oid", oidOf(name), "relname", name, "relnamespace", SCHEMA_OID, "relowner", OWNER_OID, "relkind",
            RELKIND_VIEW, "relpersistence", "p", "relnatts", view.columns().size(), "relhasindex", Boolean.FALSE, "relhasrules",
            Boolean.TRUE, "relhastriggers", Boolean.FALSE, "relhassubclass", Boolean.FALSE, "relispartition", Boolean.FALSE,
            "relisshared", Boolean.FALSE, "relispopulated", Boolean.TRUE, "relrowsecurity", Boolean.FALSE, "relforcerowsecurity",
            Boolean.FALSE, "relchecks", 0, "reltuples", 0, "relpages", 0, "relallfrozen", 0, "relam", 0, "reltype", rowTypeOidOf(name), "relfilenode", 0,
            "reltablespace", 0, "reloftype", 0, "reltoastrelid", 0, "relreplident", "n", "relrewrite", 0);
    row.of("pg_type").putAll(rowTypeColumns(name));
    return row;
  }

  /** The row of an index as a relation: the schema it lives in and its owner, its {@code pg_class} and its access method. */
  private static Row indexRow(final Context context, final PostgresCatalogIndexes.Info index) {
    return singletonRow(context)//
        .with("pg_class", PostgresCatalogIndexes.classValues(index, SCHEMA_OID, OWNER_OID))//
        .with("pg_am", PostgresCatalogIndexes.accessMethodValues(index.method()));
  }

  /**
   * {@code pg_attribute}: a row per column of a type and then one per key column of an index, numbered from 1 in each index
   * (issue #10473). An index column carries the {@code pg_type} of the column it indexes, and no {@code information_schema} row:
   * that view lists the columns of tables.
   */
  private static List<Row> attributeRows(final Context context) {
    final List<Row> rows = new ArrayList<>(columnRows(context, false));
    for (final Views view : relationalViews(context))
      for (int i = 0; i < view.columns().size(); i++) {
        final PostgresType pgType = viewColumnType(view.types().get(i));
        rows.add(describeType(viewClassRow(context, view)//
            .with("pg_attribute", attributeValues(oidOf(view.name()), view.columns().get(i), i + 1, pgType, false, false, true, 0,
                Identity.NONE, -1)),
            pgType).complete());
      }
    for (final PostgresCatalogIndexes.Info index : context.indexes()) {
      final PostgresType[] keyTypes = keyTypes(context, index);
      for (int k = 0; k < index.columns().length; k++) {
        final PostgresType pgType = keyTypes[k];
        rows.add(describeType(indexRow(context, index)//
            // an index's key columns are its own, as in PostgreSQL: an index inherits nothing
            .with("pg_attribute", attributeValues(index.oid(), index.attributeNames()[k], k + 1, pgType, false, false, true, 0,
                Identity.NONE, -1)),
                pgType)
            .complete());
      }
    }
    return rows;
  }

  /**
   * The type of each key column of an index: its column's, or for a key that is no column of the type, an expression column of the
   * index, which PostgreSQL still gives an attribute (issue #10829) - relnatts counts it, and its name is the expression's, never the
   * property it reads. The one answer for the index's {@code pg_attribute} rows and its {@code pg_index.indcollation}.
   */
  private static PostgresType[] keyTypes(final Context context, final PostgresCatalogIndexes.Info index) {
    final List<Column> columns = context.columnsOf(index.type());
    final PostgresType[] types = new PostgresType[index.columns().length];
    for (int k = 0; k < types.length; k++) {
      final int attnum = index.attnums()[k];
      types[k] = attnum > 0 ? columns.get(attnum - 1).type() : expressionType(index.type(), index.columns()[k]);
    }
    return types;
  }

  /**
   * The type of an expression column of an index over {@code property}: the property's, which is what the expression reads. An index
   * is created over declared properties, so text is only the answer for one whose property a concurrent statement is dropping.
   */
  private static PostgresType expressionType(final DocumentType type, final String property) {
    final Property declared = type.getPolymorphicPropertyIfExists(property);
    return declared == null ? PostgresType.TEXT : PostgresType.getTypeFromArcade(declared.getType(), declared.getOfType());
  }

  private static List<Map<String, Object>> indexRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    for (final PostgresCatalogIndexes.Info index : context.indexes()) {
      // the collation of each key, its column's (issue #10873): what the key column's pg_attribute.attcollation says too
      final PostgresType[] keyTypes = keyTypes(context, index);
      final int[] collations = new int[keyTypes.length];
      for (int k = 0; k < keyTypes.length; k++)
        collations[k] = PostgresTypeCatalog.collation(keyTypes[k]);
      rows.add(completeMap("pg_index", PostgresCatalogIndexes.indexValues(index, collations)));
    }
    return rows;
  }

  /** {@code pg_indexes}: the view of the indexes that names each with the statement that creates it. */
  private static List<Map<String, Object>> indexListRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    for (final PostgresCatalogIndexes.Info index : context.indexes())
      rows.add(completeMap("pg_indexes", "schemaname", context.schema(), "tablename", index.type().getName(), "indexname",
          index.name(), "indexdef", PostgresCatalogIndexes.indexDefinition(index, context.schema(), 0, false)));
    return rows;
  }

  private static List<Map<String, Object>> constraintRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    for (final PostgresCatalogIndexes.Info index : context.indexes())
      if (index.hasConstraint())
        rows.add(completeMap("pg_constraint", PostgresCatalogIndexes.constraintValues(index, SCHEMA_OID)));
    // the foreign keys of the relational view have no index to be read from: a second source of constraints (fork issue #10)
    for (final PostgresCatalogIndexes.Reference key : context.references())
      rows.add(completeMap("pg_constraint", PostgresCatalogIndexes.referenceValues(key, SCHEMA_OID)));
    for (final PostgresCatalogIndexes.Check check : context.checks())
      rows.add(completeMap("pg_constraint", PostgresCatalogIndexes.checkValues(check, SCHEMA_OID)));
    for (final PostgresCatalogIndexes.NotNull notNull : context.notNulls())
      rows.add(completeMap("pg_constraint", PostgresCatalogIndexes.notNullValues(notNull, SCHEMA_OID)));
    return rows;
  }

  private static List<Map<String, Object>> tableConstraintRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    for (final PostgresCatalogIndexes.Info index : context.indexes())
      if (index.hasConstraint())
        rows.add(completeMap("information_schema.table_constraints",
            PostgresCatalogIndexes.tableConstraintValues(index, context.catalog(), context.schema())));
    return rows;
  }

  private static List<Map<String, Object>> keyColumnRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    for (final PostgresCatalogIndexes.Info index : context.indexes())
      if (index.hasConstraint())
        for (int position = 1; position <= index.columns().length; position++)
          rows.add(completeMap("information_schema.key_column_usage",
              PostgresCatalogIndexes.keyColumnValues(index, context.catalog(), context.schema(), position)));
    return rows;
  }

  /**
   * {@code pg_depend}: what PostgreSQL's {@code index_create} records for each index (issue #10842). An index that backs a unique
   * constraint depends on that constraint ({@code deptype 'i'}), and the constraint on each column of its key ({@code 'a'}); any
   * other index depends on each column of its key ({@code 'a'}), and on the whole table ({@code refobjsubid} 0) when a key is an
   * expression, which reads no column of the table.
   * <p>
   * Each relation also depends on its schema ({@code classid pg_class}, {@code refclassid pg_namespace}, {@code 'n'}), and its row
   * type on it ({@code classid pg_type}, {@code refclassid pg_class}, {@code 'i'}), as {@code heap_create_with_catalog} records
   * (issue #10961). The rule of a materialized view is part of the view and depends on what its query reads ({@link
   * #addRuleDependRows}, issue #10976). PostgreSQL's own system rows are not listed.
   */
  private static List<Map<String, Object>> dependRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    for (final DocumentType type : sortedTypes(context)) {
      final String name = type.getName();
      rows.add(dependRow(PG_CLASS_RELATION_OID, oidOf(name), PG_NAMESPACE_RELATION_OID, SCHEMA_OID, 0, "n"));
      rows.add(dependRow(PG_TYPE_RELATION_OID, rowTypeOidOf(name), PG_CLASS_RELATION_OID, oidOf(name), 0, "i"));
    }
    // the sequence of a serial column is in the schema, and belongs to its column (fork issue #247): Alembic reads this row
    for (final Sequence sequence : context.sequences()) {
      rows.add(dependRow(PG_CLASS_RELATION_OID, sequence.oid(), PG_NAMESPACE_RELATION_OID, SCHEMA_OID, 0, "n"));
      if (sequence.tableOid() != 0)
        rows.add(dependRow(PG_CLASS_RELATION_OID, sequence.oid(), PG_CLASS_RELATION_OID, sequence.tableOid(), sequence.attnum(),
            sequence.identity() ? "i" : "a"));
    }
    for (final PostgresCatalogIndexes.Info index : context.indexes()) {
      final int dependentClass = index.hasConstraint() ? PG_CONSTRAINT_RELATION_OID : PG_CLASS_RELATION_OID;
      final int dependent = index.hasConstraint() ? index.constraintOid() : index.oid();
      if (index.hasConstraint())
        rows.add(dependRow(PG_CLASS_RELATION_OID, index.oid(), PG_CONSTRAINT_RELATION_OID, index.constraintOid(), 0, "i"));

      boolean expression = false;
      for (final int attnum : index.attnums())
        if (attnum > 0)
          rows.add(dependRow(dependentClass, dependent, PG_CLASS_RELATION_OID, index.tableOid(), attnum, "a"));
        else
          expression = true;
      if (expression)
        rows.add(dependRow(dependentClass, dependent, PG_CLASS_RELATION_OID, index.tableOid(), 0, "a"));
    }
    addRuleDependRows(context, rows);
    return rows;
  }

  /**
   * The {@code pg_depend} rows of the rule of each materialized view (issue #10976), as PostgreSQL's {@code InsertRule} records them:
   * the rule is part of its view ({@code classid pg_rewrite}, {@code refclassid pg_class}, {@code 'i'}), and depends on each
   * relation its query reads ({@code 'n'}), named by the types the view recorded as its sources. A source that no longer exists has
   * no relation to depend on and is left out. Only the whole relation is listed ({@code refobjsubid} 0): PostgreSQL also lists one
   * row per column the query reads, which needs the query's expressions resolved against the source, and no client reads them.
   */
  private static void addRuleDependRows(final Context context, final List<Map<String, Object>> rows) {
    final Schema schema = context.database().getSchema();
    for (final DocumentType type : sortedTypes(context)) {
      final String name = type.getName();
      final MaterializedRelation view = context.materializedRelation(name);
      if (view == null)
        continue;
      final int rule = ruleOidOf(name);
      rows.add(dependRow(PG_REWRITE_RELATION_OID, rule, PG_CLASS_RELATION_OID, oidOf(name), 0, "i"));
      final Set<Integer> read = new HashSet<>();
      for (final String source : view.sources()) {
        final DocumentType sourceType = source != null && schema.existsType(source) ? schema.getType(source) : null;
        // a source the principal may not read is no relation of this catalog, so there is nothing to depend on
        if (sourceType != null && !SecurityHelper.isReadable((DatabaseInternal) context.database(), sourceType))
          continue;
        // a source read twice, or the view's own type, is one dependency or none, as PostgreSQL de-duplicates them
        if (sourceType != null && !sourceType.getName().equals(name) && read.add(oidOf(sourceType.getName())))
          rows.add(dependRow(PG_REWRITE_RELATION_OID, rule, PG_CLASS_RELATION_OID, oidOf(sourceType.getName()), 0, "n"));
      }
    }
  }

  /**
   * {@code pg_rewrite}: the {@code _RETURN} rule of each materialized view and continuous aggregate (issue #10976), an
   * {@code ON SELECT DO INSTEAD} rule ({@code ev_type '1'}), enabled in origin mode ({@code 'O'}) as every rule is by default, with
   * no qualification. {@code ev_action} is PostgreSQL's parse tree of the query, which this server does not have: it is NULL, and
   * the query is what {@code pg_get_ruledef} and {@code pg_get_viewdef} answer.
   */
  private static List<Map<String, Object>> rewriteRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    for (final DocumentType type : sortedTypes(context)) {
      final String name = type.getName();
      if (context.materializedRelation(name) != null)
        rows.add(completeMap("pg_rewrite", "oid", ruleOidOf(name), "rulename", VIEW_RULE_NAME, "ev_class", oidOf(name), "ev_type",
            "1", "ev_enabled", "O", "is_instead", Boolean.TRUE, "ev_qual", "<>"));
    }
    return rows;
  }

  private static Map<String, Object> dependRow(final int classId, final int objectId, final int refClassId, final int refObjectId,
      final int refObjectSubId, final String type) {
    return completeMap("pg_depend", "classid", classId, "objid", objectId, "objsubid", 0, "refclassid", refClassId, "refobjid",
        refObjectId, "refobjsubid", refObjectSubId, "deptype", type);
  }

  /** {@code pg_inherits}: one row per super-type of a type, numbered in the order they are declared. */
  private static List<Map<String, Object>> inheritanceRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    for (final DocumentType type : sortedTypes(context)) {
      int sequence = 0;
      for (final DocumentType parent : type.getSuperTypes())
        // a readable type may extend one the principal may not read, which is no relation of this catalog
        if (SecurityHelper.isReadable((DatabaseInternal) context.database(), parent))
          rows.add(completeMap("pg_inherits", "inhrelid", oidOf(type.getName()), "inhparent", oidOf(parent.getName()), "inhseqno",
            ++sequence, "inhdetachpending", Boolean.FALSE));
    }
    return rows;
  }

  /**
   * information_schema.columns.numeric_precision_radix: 2 for the binary/approximate numeric types PostgreSQL
   * itself reports it for, but 10 for NUMERIC specifically - it is the one numeric type PostgreSQL stores and
   * reports precision in base 10 rather than base 2 (issue #6447). NULL for a type that is not a number, where
   * every native scalar type used to answer 2 (issue #10370).
   */
  private static Integer numericPrecisionRadix(final PostgresType pgType) {
    return switch (pgType) {
      case SMALLINT, INTEGER, LONG, REAL, DOUBLE -> 2;
      case NUMERIC -> 10;
      // PostgreSQL's _pg_numeric_precision_radix is NULL for every type that is not a number (issue #10370)
      default -> null;
    };
  }

  /** information_schema.columns.numeric_precision of a column declared bare: the bits of the number, NULL for a NUMERIC. */
  private static Integer numericPrecision(final PostgresType pgType) {
    return switch (pgType) {
      case SMALLINT -> 16;
      case INTEGER -> 32;
      case LONG -> 64;
      case REAL -> 24;
      case DOUBLE -> 53;
      default -> null;
    };
  }

  /** information_schema.columns.numeric_scale: 0 for the integers, NULL for the approximate types and a bare NUMERIC. */
  private static Integer numericScale(final PostgresType pgType) {
    return switch (pgType) {
      case SMALLINT, INTEGER, LONG -> 0;
      default -> null;
    };
  }

  /** information_schema.columns.datetime_precision: a DATE has no fraction, a TIMESTAMP the digits its property keeps. */
  private static Integer datetimePrecision(final PostgresType pgType, final int fractionDigits) {
    return switch (pgType) {
      case DATE -> 0;
      case TIMESTAMP, TIMESTAMPTZ -> fractionDigits;
      default -> null;
    };
  }

  /** information_schema.columns.character_octet_length of a text column with no declared length: 2^30, PostgreSQL's own. */
  private static Integer characterOctetLength(final PostgresType pgType) {
    return switch (pgType) {
      case TEXT, VARCHAR, BPCHAR -> 1 << 30;
      default -> null;
    };
  }

  /**
   * The relations of the catalog: the types the principal bound to the session may read, in name order. A type it may not read is
   * left out of every relation - pg_class, pg_attribute, pg_index, pg_inherits, pg_depend, information_schema, pg_matviews - as
   * {@code SELECT FROM schema:types} leaves it out, so none of them hands its columns, indexes or a view's defining query to a user
   * denied its records. Built once per statement: the relations of one statement describe one schema.
   */
  private static List<DocumentType> sortedTypes(final Context context) {
    if (context.readableTypes == null) {
      final List<DocumentType> types = new ArrayList<>(readableTypes(context.database()));
      // a statement of the language sees the tables of the relational view, and a type that is none (time series) is not one
      if (context.relational)
        types.removeIf(type -> context.tableOf(type.getName()) == null);
      types.sort(Comparator.comparing(DocumentType::getName));
      context.readableTypes = Collections.unmodifiableList(types);
    }
    return context.readableTypes;
  }

  private static Collection<? extends DocumentType> readableTypes(final Database database) {
    return SecurityHelper.readableTypes((DatabaseInternal) database);
  }

  /**
   * The columns of a table of the relational view, which is what {@code SELECT *} of the language answers: the record id, the ends
   * of an edge, then the declared properties, typed as the language types them and NOT NULL as it says (fork issue #10).
   */
  private static List<Column> relationalColumns(final Table table) {
    final List<Column> columns = new ArrayList<>(table.columns().size());
    for (final com.arcadedb.query.postgresql.catalog.Column column : table.listedColumns())
      // pg_attrdef holds the default that information_schema.columns of the language shows, whatever the type (fork issues
      // #221 and #378): a client that reads none concludes that the column has none
      columns.add(new Column(column.name(), PostgresLanguageAnswer.wireType(column.type().typeName()), !column.nullable(),
          column.defaultText(), Identity.of(column), column.modifier(),
          column.type() == com.arcadedb.query.postgresql.catalog.ColumnType.ENUM ? column.typeName() : null, column.generation(),
          column.fractionDigits()));
    return columns;
  }

  /**
   * A default as PostgreSQL prints it: the sequence it reads and the enum type it is cast to are named with their schema when the
   * {@code search_path} leaves that out, as under {@code pg_dump}, else the restored statement does not find them.
   */
  private static String printedDefault(final Context context, final Column column, final Object defaultValue) {
    if (defaultValue == null)
      return null;
    final String text = defaultValue.toString();
    final String schema = context.searchPathSkips() ? context.schema() + "." : "";
    final String enumName = column.enumName();
    if (enumName != null && text.endsWith("::" + enumName))
      return text.substring(0, text.length() - enumName.length()) + schema + PostgresCatalogIndexes.quoteIdentifier(enumName);
    final Matcher serial = SERIAL_DEFAULT.matcher(text);
    return serial.matches() ? "nextval('" + schema + serial.group(1) + "'::regclass)" : text;
  }

  /** The columns of a table: its {@link #sortedProperties}, each typed and constrained as it is declared. */
  private static List<Column> tableColumns(final DocumentType type) {
    final List<Property> properties = sortedProperties(type);
    final List<Column> columns = new ArrayList<>(properties.size());
    for (final Property property : properties) {
      final TypeModifier modifier = TypeModifier.of(property);
      columns.add(new Column(property.getName(), modifier != null && modifier.blank() ? PostgresType.BPCHAR
          : PostgresType.getTypeFromArcade(property.getType(), property.getOfType()),
          property.isNotNull() || property.isMandatory(), property.getDefaultValueDefinition(), Identity.NONE, modifier, null, null,
          fractionDigits(property.getType())));
    }
    return columns;
  }

  /**
   * The columns of a materialized view or a continuous aggregate (issue #10799). Its backing type declares no property for what the
   * query projects - the refresh stores each row of the query as it comes - so they are read off the query, the one place they are
   * determined: one column per item of its projection, in that order and under its alias, typed as a statement Describe of that
   * query types it ({@link PostgresNetworkExecutor#columnsProjectedBy}). A property the backing type does declare - the bucket of a
   * continuous aggregate - is typed by its declaration instead, and one the query does not project follows the projected ones.
   * <p>
   * Read from the schema alone, never from a row: the catalog reads no record, and what a view holds is what its query projects
   * whether or not the last refresh produced a row.
   */
  private static List<Column> viewColumns(final Context context, final DocumentType type, final MaterializedRelation view) {
    final Map<String, Column> columns = new LinkedHashMap<>();
    final Map<String, PostgresType> projected = projectedColumns(context, view.definition());
    if (projected != null)
      for (final Map.Entry<String, PostgresType> entry : projected.entrySet())
        // the refresh copies every column of a row but the record attributes, @rid and @type among them
        if (!entry.getKey().startsWith("@"))
          columns.put(entry.getKey(), new Column(entry.getKey(), entry.getValue(), false, null));
    for (final Column declared : tableColumns(type))
      columns.put(declared.name(), declared);
    return List.copyOf(columns.values());
  }

  /**
   * The columns the SELECT {@code query} projects, typed from the declared columns of the type it reads, or null for a query that
   * is not a SELECT or no longer parses: the view is then described by what its backing type declares.
   */
  private static Map<String, PostgresType> projectedColumns(final Context context, final String query) {
    if (!(context.database() instanceof DatabaseInternal database))
      return null;
    final SelectStatement select;
    try {
      if (!(database.getStatementCache().get(query) instanceof SelectStatement parsed))
        return null;
      select = parsed;
    } catch (final RuntimeException e) {
      // a view whose query no longer parses - a function or a syntax this version dropped - is described by its backing type
      LogManager.instance().log(PostgresCatalog.class, Level.FINE, "Columns of the materialized view query '%s' not derived: %s",
          null, query, e.getMessage());
      return null;
    }

    final Map<String, PostgresType> source = new LinkedHashMap<>();
    final FromItem item = select.getTarget() != null ? select.getTarget().getItem() : null;
    final DocumentType sourceType = item != null && item.getIdentifier() != null ?
        database.getSchema().getTypeOrNull(item.getIdentifier().getStringValue()) : null;
    if (sourceType != null)
      // the columns this catalog gives the source table, so that the view of a table is told the table's own
      for (final Column column : context.columnsOf(sourceType))
        source.put(column.name(), column.type());
    return PostgresNetworkExecutor.columnsProjectedBy(select, source);
  }

  /**
   * The number of direct super types of {@code type} that have a column {@code name}, theirs or inherited: PostgreSQL's
   * {@code attinhcount}, which counts a column merged from two parents once per parent (issue #10594). A parent whose nearest
   * declaration of the name is hidden has no such column, so it is not counted.
   */
  private static int inheritedCount(final DocumentType type, final String name) {
    int count = 0;
    for (final DocumentType superType : type.getSuperTypes()) {
      final Property property = nearestProperty(superType, name);
      if (property != null && !property.isHidden())
        ++count;
    }
    return count;
  }

  /** The declaration of {@code name} that {@link #collectProperties} keeps for {@code type}, or null if it has none. */
  private static Property nearestProperty(final DocumentType type, final String name) {
    // the type's own declaration, then its super types in order, depth first, each type once
    return type.getPolymorphicPropertyIfExists(name);
  }

  /**
   * The properties of a type, super-type properties included and in a stable order, so that a column's
   * ordinal position does not depend on the order a hash set happens to iterate in.
   */
  private static List<Property> sortedProperties(final DocumentType type) {
    final Map<String, Property> byName = new HashMap<>();
    collectProperties(type, byName);
    final List<Property> properties = new ArrayList<>(byName.size());
    for (final Property property : byName.values())
      if (!property.isHidden())
        properties.add(property);
    properties.sort(Comparator.comparing(Property::getName));
    return properties;
  }

  /**
   * The properties of {@code type} and of its super types by name, the nearest declaration of a name winning: a type that holds
   * a name one of its super types holds too (which {@code addSuperType} only logs) has one column of that name, as PostgreSQL
   * merges an inherited column with a local one, not two (issue #10594).
   */
  private static void collectProperties(final DocumentType type, final Map<String, Property> byName) {
    for (final Property property : type.getProperties())
      byName.putIfAbsent(property.getName(), property);
    // each super type once, whatever the number of paths that lead up to it
    for (final DocumentType superType : TypeHierarchy.allSuperTypes(type))
      for (final Property property : superType.getProperties())
        byName.putIfAbsent(property.getName(), property);
  }

  /**
   * A stable OID for a type. PostgreSQL hands a client an OID and expects to be asked about it again - the
   * table list gives {@code pg_class.oid}, the column list asks for {@code attrelid = <that oid>} - so what
   * matters is that the same name yields the same number for the life of the schema, not which number.
   * Deriving it from the name rather than from a position keeps it stable when another type is created.
   */
  static int oidOf(final String typeName) {
    return CatalogOids.relation(typeName);
  }

  /**
   * The OID of a relation's row type, its {@code pg_class.reltype} (issue #10873): stable for the same reason {@link #oidOf} is,
   * and drawn apart from it, as PostgreSQL gives a table and its row type two OIDs, so a join on the wrong column does not happen
   * to match.
   */
  private static int rowTypeOidOf(final String typeName) {
    return CatalogOids.rowType(typeName);
  }

  /**
   * The name of the row type or array type {@code oid} is, as {@code format_type} prints it, among the types that the user bound to
   * {@code database}'s context may read (issue #13978), or null for an OID that is none: what a refused Bind parameter is named by.
   * Name order decides a collision, as in {@link Context#rowTypeNamed}. Walks the schema, so it is for an error path only.
   */
  static String rowTypeNameOf(final Database database, final long oid) {
    if (database == null || oid < FIRST_USER_OID || oid >= FIRST_USER_OID + OID_SPACE)
      return null;
    final List<Map<String, Object>> types = rowTypes(database);
    for (final Map<String, Object> type : types)
      if ((Integer) type.get("oid") == oid) {
        final int element = (Integer) type.get("typelem");
        if (element == 0)
          return PostgresCatalogIndexes.quoteIdentifier((String) type.get("typname"));
        for (final Map<String, Object> of : types)
          if ((Integer) of.get("oid") == element)
            return PostgresCatalogIndexes.quoteIdentifier((String) of.get("typname")) + "[]";
      }
    return null;
  }

  /**
   * The OID of the {@code _RETURN} rule of a materialized view, its {@code pg_rewrite.oid} (issue #10976): stable for the same reason
   * {@link #oidOf} is, and drawn apart from the view's own OID and its row type's.
   */
  private static int ruleOidOf(final String typeName) {
    return CatalogOids.rule(typeName);
  }

  /**
   * The sequence of a {@code serial} column of the {@code postgresql} language (fork issue #247): the relation of {@code relkind 'S'}
   * that PostgreSQL makes for the column, under the name its {@code column_default} shows, and the column it belongs to. The engine
   * has no sequence (a counter record holds the value), so this is only what the catalog lists.
   */
  private record Sequence(String name, int oid, int tableOid, int attnum, boolean identity) {
  }

  /** The default PostgreSQL shows for a {@code serial} column, {@code nextval('tags_t_id_seq'::regclass)}. */
  private static final Pattern SERIAL_DEFAULT = Pattern.compile("nextval\\('((?:[^']|'')+)'::regclass\\)");

  /** The name of the sequence a column default reads, without quotes, or null for any other default. */
  private static String sequenceOf(final Object defaultValue) {
    if (!(defaultValue instanceof String text))
      return null;
    final Matcher matcher = SERIAL_DEFAULT.matcher(text);
    if (!matcher.matches())
      return null;
    final String written = matcher.group(1).replace("''", "'");
    return written.length() > 1 && written.startsWith("\"") && written.endsWith("\"") ?
        written.substring(1, written.length() - 1).replace("\"\"", "\"") : written;
  }

  /** The OID of a sequence: stable for the same reason {@link #oidOf} is, and drawn apart from the OIDs of the relations. */
  private static int sequenceOidOf(final String name) {
    return CatalogOids.sequence(name);
  }

  /** The catalog names ({@code pg_type.typname}) of the built-in types of PostgreSQL 18. */
  private static final Set<String> POSTGRESQL_TYPE_NAMES = Set.of(
      ("aclitem,any,anyarray,anycompatible,anycompatiblearray,anycompatiblemultirange,anycompatiblenonarray,"
      + "anycompatiblerange,anyelement,anyenum,anymultirange,anynonarray,anyrange,bit,bool,box,bpchar,bytea,char,cid,"
      + "cidr,circle,cstring,date,datemultirange,daterange,event_trigger,fdw_handler,float4,float8,gtsvector,"
      + "index_am_handler,inet,int2,int2vector,int4,int4multirange,int4range,int8,int8multirange,int8range,internal,"
      + "interval,json,jsonb,jsonpath,language_handler,line,lseg,macaddr,macaddr8,money,name,numeric,nummultirange,"
      + "numrange,oid,oidvector,path,pg_brin_bloom_summary,pg_brin_minmax_multi_summary,pg_ddl_command,pg_dependencies,"
      + "pg_lsn,pg_mcv_list,pg_ndistinct,pg_node_tree,pg_snapshot,point,polygon,record,refcursor,regclass,regcollation,"
      + "regconfig,regdictionary,regnamespace,regoper,regoperator,regproc,regprocedure,regrole,regtype,table_am_handler,"
      + "text,tid,time,timestamp,timestamptz,timetz,trigger,tsm_handler,tsmultirange,tsquery,tsrange,tstzmultirange,"
      + "tstzrange,tsvector,txid_snapshot,unknown,uuid,varbit,varchar,void,xid,xid8,xml")
      .split(","));

  /** The enum types of the language (fork issue #492), none for any other. */
  private static List<EnumTypes> relationalEnums(final Context context) {
    if (context.enums == null)
      context.enums = context.relational ? EnumTypes.all(context.database()) : List.of();
    return context.enums;
  }

  /** The OID of an enum type: stable for the same reason {@link #oidOf} is, and drawn apart from the OIDs of the relations. */
  private static int enumTypeOidOf(final String name) {
    return CatalogOids.enumType(name);
  }

  /** The OID of the label of an enum type, its {@code pg_enum.oid}. */
  private static int enumLabelOidOf(final String type, final String label) {
    return CatalogOids.enumLabel(type, label);
  }

  /** The {@code pg_type} columns of an enum type (fork issue #492), the one answer of every path that reads it. */
  private static Map<String, Object> enumTypeColumns(final String name) {
    return withArray(PostgresTypeCatalog.enumTypeColumns(enumTypeOidOf(name), name, SCHEMA_OID));
  }

  /** {@code pg_sequence}: one row per sequence that {@code CREATE SEQUENCE} made (fork issue #477). */
  private static List<Map<String, Object>> sequenceRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    if (context.relational) {
      for (final Sequences.Named named : Sequences.named(context.database()))
        rows.add(sequenceRow(named));
      // the sequences of serial and identity columns, which count from their start in steps of 1
      for (final DocumentType type : sortedTypes(context))
        for (final Column column : context.columnsOf(type)) {
          final Property property = type.getPropertyIfExists(column.name());
          if (property == null || Sequences.keyOf(property.getDefaultValueDefinition()) == null)
            continue;
          final String name = sequenceOf(column.defaultValue());
          rows.add(sequenceRow(Sequences.ofColumn(context.database(), property,
              name != null ? name : Sequences.identityName(property, type.getName(), column.name()))));
        }
    }
    return rows;
  }

  private static Map<String, Object> sequenceRow(final Sequences.Named named) {
    return completeMap("pg_sequence", "seqrelid", sequenceOidOf(named.name()), "seqtypid",
        "smallint".equals(named.type()) ? 21 : "integer".equals(named.type()) ? 23 : 20, "seqstart", named.start(), "seqincrement",
        named.increment(), "seqmax", named.maximum(), "seqmin", named.minimum(), "seqcache", 1L, "seqcycle", named.cycle());
  }

  /** {@code pg_enum}: one row per label, numbered in the order of the type (fork issue #492). */
  private static List<Map<String, Object>> enumRows(final Context context) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    for (final EnumTypes type : relationalEnums(context))
      for (int i = 0; i < type.labels().size(); i++)
        rows.add(completeMap("pg_enum", "oid", enumLabelOidOf(type.name(), type.labels().get(i)), "enumtypid",
            enumTypeOidOf(type.name()), "enumsortorder", (float) (i + 1), "enumlabel", type.labels().get(i)));
    return rows;
  }

  /** The {@code pg_class} columns of a sequence, as PostgreSQL 18 lists one that was never analysed. */
  private static Object[] sequenceClassValues(final Sequence sequence) {
    return new Object[] { "oid", sequence.oid(), "relname", sequence.name(), "relnamespace", SCHEMA_OID, "relowner", OWNER_OID,
        "relkind", "S", "relpersistence", "p", "relnatts", 3, "relhasindex", Boolean.FALSE, "relhasrules", Boolean.FALSE,
        "relhastriggers", Boolean.FALSE, "relhassubclass", Boolean.FALSE, "relispartition", Boolean.FALSE, "relisshared",
        Boolean.FALSE, "relispopulated", Boolean.TRUE, "relrowsecurity", Boolean.FALSE, "relforcerowsecurity", Boolean.FALSE,
        "relchecks", 0, "reltuples", -1, "relpages", 0, "relallfrozen", 0, "relam", 0, "reltype", 0, "relfilenode", sequence.oid(), "reltablespace", 0,
        "reloftype", 0, "reltoastrelid", 0, "relreplident", "n", "relrewrite", 0 };
  }

  /** The {@code pg_type} columns of the row type of a relation (issue #10873), the one answer of every path that reads it. */
  private static Map<String, Object> rowTypeColumns(final String typeName) {
    return withArray(PostgresTypeCatalog.rowTypeColumns(rowTypeOidOf(typeName), typeName, SCHEMA_OID, oidOf(typeName)));
  }

  /** {@code typarray} of a row type or an enum type (fork issue #952). */
  private static Map<String, Object> withArray(final Map<String, Object> columns) {
    columns.put("typarray", arrayTypeOidOf((Integer) columns.get("oid")));
    return columns;
  }

  /** The OID of the array type of the row type or enum type with {@code elementOid}. */
  private static int arrayTypeOidOf(final int elementOid) {
    return CatalogOids.arrayType(elementOid);
  }

  private static Map<String, Object> arrayTypeColumns(final Map<String, Object> element, final Map<String, String> names) {
    return PostgresTypeCatalog.arrayTypeColumns((Integer) element.get("typarray"), element, names.get((String) element.get("typname")));
  }

  /** Whether {@code oid} can be that of a type of the schema, which spares the walk of the schema for any other. */
  static boolean mayBeSchemaTypeOid(final long oid) {
    return oid >= FIRST_USER_OID && oid < FIRST_USER_OID + OID_SPACE && PostgresType.byCode((int) oid) == null;
  }

  /**
   * The array types of the enum types, tables, and views of {@code database} by their OID, each with the name of its enum type, or
   * an empty text for that of a table or view. It walks the whole schema, so a statement asks once (fork issue #993).
   */
  static Map<Long, String> schemaArrayOids(final Database database) {
    final Runnable hook = TEST_SCHEMA_ARRAY_OIDS_BUILD;
    if (hook != null)
      hook.run();
    final Map<Integer, String> enums = new HashMap<>();
    for (final EnumTypes type : EnumTypes.all(database))
      enums.put(enumTypeOidOf(type.name()), type.name());
    final Map<Long, String> oids = new HashMap<>();
    for (final Map<String, Object> type : rowTypes(database)) {
      final int element = (Integer) type.get("typelem");
      if (element != 0)
        oids.put(((Integer) type.get("oid")).longValue(), enums.getOrDefault(element, ""));
    }
    return oids;
  }

  /**
   * The row types of the relations of {@code database}, in name order, for the {@code pg_type} queries
   * {@link PostgresTypeCatalog} answers before this catalog is asked (issue #10873): one enumeration of pg_type, whichever of
   * the two answers it.
   */
  static List<Map<String, Object>> rowTypes(final Database database) {
    if (database == null)
      return List.of();
    final List<String> names = new ArrayList<>();
    for (final DocumentType type : readableTypes(database))
      if (!Views.TYPE_NAME.equals(type.getName()))
        names.add(type.getName());
    // a view has a row type too: pg_class.reltype of a view names it, so a read of pg_type has to list it (fork issue #491)
    for (final Views view : Views.all(database))
      names.add(view.name());
    names.sort(null);
    final List<Map<String, Object>> rowTypes = new ArrayList<>(2 * names.size());
    for (final String name : names)
      rowTypes.add(rowTypeColumns(name));
    for (final EnumTypes type : EnumTypes.all(database))
      rowTypes.add(enumTypeColumns(type.name()));
    final Set<String> taken = new HashSet<>();
    for (final Map<String, Object> rowType : rowTypes)
      taken.add((String) rowType.get("typname"));
    final Map<String, String> arrayNames = ArrayTypeNames.of(taken);
    for (int i = 0, elements = rowTypes.size(); i < elements; i++)
      rowTypes.add(arrayTypeColumns(rowTypes.get(i), arrayNames));
    return rowTypes;
  }

  // ---------------------------------------------------------------- projection

  /** An emulated row together with which of the query's FROM entries an outer join left unmatched on it. */
  private record Joined(Row row, boolean[] nulled) {
  }

  private static Answer project(final Statement statement, final List<FromEntry> from, final List<Row> rows,
      final Context context, final Map<String, Collection<String>> columnsByRelation,
      final boolean toleratesUnreadableFilter, final RowResolver outer) {
    final Projection projection = parseProjection(statement.projection, from, columnsByRelation, context);
    if (projection == null)
      return DECLINED;

    // What a row has to satisfy: the WHERE clause and the ON condition of every inner join, which for an inner
    // join mean the same thing - psqlodbc puts its table-name filter in the ON clause, and skipping join
    // conditions answered SQLColumns("Person") with every column of every type (issue #10228). Each conjunct is
    // read on its own, so that one this evaluator cannot read does not take the readable ones down with it; see
    // the class comment on why an unreadable one does not get to remove rows.
    final List<PostgresCatalogExpression> filters = new ArrayList<>();
    if (!readConjuncts(statement.where, filters, toleratesUnreadableFilter))
      return DECLINED;

    // An outer join's condition does not remove the row: where it does not hold, the joined relation reads NULL,
    // as it does in PostgreSQL. RIGHT and FULL joins keep the rows of the side this row model does not enumerate,
    // so their conditions stay unread, as every join condition used to be.
    PostgresCatalogExpression[] outerJoins = null;
    for (int i = 0; i < from.size(); i++) {
      final FromEntry entry = from.get(i);
      if (entry.on == null)
        continue;

      if (entry.join == Join.LEFT) {
        final PostgresCatalogExpression condition = PostgresCatalogExpression.parse(entry.on);
        if (condition == null)
          continue;
        if (outerJoins == null)
          outerJoins = new PostgresCatalogExpression[from.size()];
        outerJoins[i] = condition;
      } else if (entry.join != Join.RIGHT && entry.join != Join.FULL && !readConjuncts(entry.on, filters,
          toleratesUnreadableFilter))
        return DECLINED;
    }

    final List<Joined> surviving = new ArrayList<>(rows.size());
    for (final Row row : rows) {
      final boolean[] nulled = outerJoins == null ? null : new boolean[from.size()];
      final RowResolver resolver = new RowResolver(row, nulled, from, context, outer);

      if (outerJoins != null)
        // In FROM order, so that a condition reading an earlier outer-joined relation sees it already nulled.
        for (int i = 0; i < outerJoins.length; i++)
          if (outerJoins[i] != null) {
            final Object matched = outerJoins[i].evaluateCharged(resolver);
            if (matched != PostgresCatalogExpression.UNKNOWN && !PostgresCatalogExpression.isTrue(matched))
              nulled[i] = true;
          }

      final Object passes = passes(filters, resolver);
      if (passes == PostgresCatalogExpression.UNKNOWN && !toleratesUnreadableFilter)
        return DECLINED;
      if (!Boolean.FALSE.equals(passes))
        surviving.add(new Joined(row, nulled));
    }

    return finish(statement, projection, surviving, from, context, columnsByRelation, toleratesUnreadableFilter, outer, false);
  }

  /**
   * The rest of a statement once its rows are chosen: window functions, grouping, the projection, DISTINCT, ORDER BY and LIMIT.
   * Shared by the statements that read one row per entity and the ones that join (issue #10473).
   *
   * @param neverHasRows whether the statement reads a relation that has no rows in this catalog, so that no row is projected
   *                     whatever the projection holds, and a column this catalog cannot compute is of no consequence
   */
  private static Answer finish(final Statement statement, final Projection projection, final List<Joined> surviving,
      final List<FromEntry> from, final Context context, final Map<String, Collection<String>> columnsByRelation,
      final boolean toleratesUnreadableFilter, final RowResolver outer, final boolean neverHasRows) {
    // Every value of the answer is computed, kept and read again by the passes that follow (DISTINCT, ORDER BY, the announced
    // types): the rows times the columns of the projection, charged before any of it is done. An aggregate reads every row of its
    // group for each column that holds one, which comes to the same product. A statement with no row still projects one, to see
    // that its projection can be computed.
    context.charge(unitsOf((long) Math.max(1, surviving.size()) * projection.items.size()));

    // Window functions are the one thing that cannot be computed a row at a time: row_number() is defined by
    // the other rows of its partition. They are computed here, over the rows that survived the filter.
    final Map<PostgresCatalogExpression.WindowCall, Object[]> windows = computeWindows(projection.items, surviving,
        from, context, outer);
    if (windows == null)
      return DECLINED;

    final List<Map<String, Object>> answered;
    if (projection.aggregated || statement.groupBy != null) {
      // a set-returning call under a grouping would have to be expanded before the rows are grouped
      if (!windows.isEmpty() || !projection.expansions.isEmpty())
        return DECLINED;
      answered = aggregate(statement, projection, surviving, from, context, columnsByRelation, outer);
      if (answered == null)
        return DECLINED;
    } else {
      answered = new ArrayList<>(surviving.size());
      for (int i = 0; i < surviving.size(); i++) {
        final Joined joined = surviving.get(i);
        final RowResolver resolver = new RowResolver(joined.row(), joined.nulled(), from, context, outer).withWindows(windows, i);

        // A set-returning call turns the row into one for each element of its array, the calls of the row in step: the row
        // is projected as many times as the longest of them says, none for an array that has no element
        int projections = 1;
        if (!projection.expansions.isEmpty()) {
          projections = 0;
          for (final PostgresCatalogExpression.SetReturning expansion : projection.expansions) {
            final int rows = expansion.rows(resolver);
            if (rows < 0)
              return DECLINED;
            projections = Math.max(projections, rows);
          }
          // the row is projected again for every element after the first
          if (projections > 1)
            context.charge(unitsOf((long) (projections - 1) * projection.items.size()));
        }

        for (int position = 0; position < projections; position++) {
          final Map<String, Object> projected = projectRow(projection, resolver.withExpansion(position));
          if (projected == null)
            // A projected column this catalog cannot compute: answering the rest of the row would be answering
            // a different question from the one asked.
            return DECLINED;
          answered.add(projected);
        }
      }

      // With no rows to project - an empty database, or a filter that matched nothing - the projection was
      // never evaluated, so a column this catalog cannot produce would go unnoticed and the client would be
      // told the query succeeded. Evaluate it once against an all-null row of the same shape to find out.
      if (answered.isEmpty() && !neverHasRows && projectRow(projection,
          new RowResolver(probeRow(from, columnsByRelation), null, from, context, outer).withWindows(windows, 0)
              .withExpansion(0)) == null)
        return DECLINED;
    }

    List<Map<String, Object>> result = answered;

    if (statement.distinct) {
      // every value of every row is read to tell the rows apart
      context.charge(unitsOf((long) result.size() * projection.items.size()));
      final List<Map<String, Object>> distinct = new ArrayList<>(result.size());
      final Set<PostgresCatalogRowKey> seen = new HashSet<>();
      for (final Map<String, Object> row : result) {
        // keying a row reads every value of it, however large
        context.charge(0);
        if (seen.add(PostgresCatalogRowKey.of(row.values())))
          distinct.add(row);
      }
      result = distinct;
    }

    if (statement.orderBy != null) {
      // an ORDER BY of a column the projection does not carry sorts the rows it was projected from (fork issue: ORDER BY conname)
      final List<Joined> inputOrder = projection.aggregated || statement.groupBy != null || statement.distinct
          || !projection.expansions.isEmpty() || !windows.isEmpty() ? null :
          sortedInput(context, statement.orderBy, projection, surviving, from, outer);
      if (inputOrder != null) {
        result = new ArrayList<>(inputOrder.size());
        for (int i = 0; i < inputOrder.size(); i++) {
          final Joined joined = inputOrder.get(i);
          final Map<String, Object> projected = projectRow(projection,
              new RowResolver(joined.row(), joined.nulled(), from, context, outer).withWindows(windows, i).withExpansion(0));
          if (projected == null)
            return DECLINED;
          result.add(projected);
        }
      } else
        result = sort(context, statement.orderBy, result, projection);
    }
    if (result == null)
      return DECLINED;

    if (statement.limit != null && result.size() > statement.limit)
      result = new ArrayList<>(result.subList(0, statement.limit));

    final Answer answer = new Answer(columnsOf(projection, from, columnsByRelation, result), result, !toleratesUnreadableFilter);
    for (final ProjectionItem item : projection.items)
      if (item.expression.isUntypedNull())
        answer.untypedNulls.add(item.alias);
      else if (item.expression.projectsArray((ref, kind) -> {
        final FromEntry source = sourceOf(ref, from, columnsByRelation);
        return source != null ? acceptsColumn(source, ref.name, kind)
            : outer != null && outer.acceptsColumnArgument(ref, kind);
      })) {
        answer.arrayColumns.add(item.alias);
        final var reference = PostgresCatalogExpression.columnOf(item.expression);
        if (reference != null && item.expression.isUncast()) {
          final FromEntry source = sourceOf(reference, from, columnsByRelation);
          if (source != null && source.derivedArrays == null && source.derived == null && source.function == null)
            answer.arrayOrigins.put(item.alias, source.relation + "." + reference.name);
        }
      }
    return answer;
  }

  /**
   * The rows in the order of an ORDER BY that names a column the projection does not carry ({@code SELECT pg_get_constraintdef(oid)
   * FROM pg_constraint ORDER BY conname}), or null when every item names an output column, which {@link #sort} sorts, or when an
   * item cannot be read as an expression.
   */
  private static List<Joined> sortedInput(final Context context, final List<PostgresCatalogToken> orderBy, final Projection projection,
      final List<Joined> surviving, final List<FromEntry> from, final RowResolver outer) {
    final List<List<PostgresCatalogToken>> items = splitTopLevel(orderBy);
    if (items == null || items.isEmpty())
      return null;
    final List<PostgresCatalogExpression> keys = new ArrayList<>();
    final List<Boolean> descending = new ArrayList<>();
    boolean outside = false;
    for (final List<PostgresCatalogToken> item : items) {
      final List<PostgresCatalogToken> key = new ArrayList<>(item);
      boolean desc = false;
      while (!key.isEmpty()) {
        final PostgresCatalogToken last = key.get(key.size() - 1);
        if (last.isKeyword("ASC") || last.isKeyword("DESC") || last.isKeyword("NULLS") || last.isKeyword("FIRST")
            || last.isKeyword("LAST")) {
          desc |= last.isKeyword("DESC");
          key.remove(key.size() - 1);
        } else
          break;
      }
      if (key.isEmpty())
        return null;
      PostgresCatalogExpression expression = null;
      if (key.size() == 1 && key.get(0).type == PostgresCatalogToken.Type.NUMBER) {
        try {
          final int position = Integer.parseInt(key.get(0).text) - 1;
          if (position < 0 || position >= projection.items.size())
            return null;
          expression = projection.items.get(position).expression;
        } catch (final NumberFormatException e) {
          return null;
        }
      } else {
        if (key.size() == 1)
          for (final ProjectionItem projected : projection.items)
            if (announcedName(projected.alias).equalsIgnoreCase(key.get(0).text)) {
              expression = projected.expression;
              break;
            }
        if (expression == null) {
          final boolean carried = key.size() == 1 ? projectedColumn(projection, null, key.get(0).text) >= 0
              : key.size() == 3 && key.get(1).isSymbol(".")
                  && projectedColumn(projection, key.get(0).text.toLowerCase(Locale.ENGLISH), key.get(2).text.toLowerCase(Locale.ENGLISH)) >= 0;
          if (!carried)
            outside = true;
          expression = PostgresCatalogExpression.parse(key);
        }
      }
      if (expression == null)
        return null;
      keys.add(expression);
      descending.add(desc);
    }
    if (!outside)
      return null;
    context.charge(sortCost(surviving.size(), keys.size()));
    final Map<Joined, List<Object>> values = new java.util.IdentityHashMap<>();
    for (final Joined joined : surviving) {
      final RowResolver resolver = new RowResolver(joined.row(), joined.nulled(), from, context, outer);
      final List<Object> row = new ArrayList<>(keys.size());
      for (final PostgresCatalogExpression expression : keys) {
        final Object value = expression.evaluateCharged(resolver);
        if (value == PostgresCatalogExpression.UNKNOWN)
          return null;
        row.add(value);
      }
      values.put(joined, row);
    }
    final List<Joined> sorted = new ArrayList<>(surviving);
    sorted.sort((left, right) -> {
      context.charge(0);
      for (int i = 0; i < keys.size(); i++) {
        final Object a = values.get(left).get(i);
        final Object b = values.get(right).get(i);
        final int order = a == null ? b == null ? 0 : 1 : b == null ? -1 : compareValues(a, b);
        if (order != 0)
          return descending.get(i) ? -order : order;
      }
      return 0;
    });
    return sorted;
  }

  /** The projected row, or null when one of its columns cannot be computed. */
  private static Map<String, Object> projectRow(final Projection projection, final RowResolver resolver) {
    final Map<String, Object> projected = new LinkedHashMap<>(projection.items.size());
    for (final ProjectionItem item : projection.items) {
      final Object value = item.expression.evaluateCharged(resolver);
      if (value == PostgresCatalogExpression.UNKNOWN)
        return null;
      projected.put(item.alias, value);
    }
    return projected;
  }

  /**
   * Whether a row passes every filter: FALSE as soon as one is false or NULL - NULL AND anything is never TRUE -
   * otherwise UNKNOWN when one could not be evaluated, otherwise TRUE.
   */
  private static Object passes(final List<PostgresCatalogExpression> filters, final RowResolver resolver) {
    boolean unknown = false;
    for (final PostgresCatalogExpression filter : filters) {
      final Object value = filter.evaluateCharged(resolver);
      if (value == PostgresCatalogExpression.UNKNOWN)
        unknown = true;
      else if (!PostgresCatalogExpression.isTrue(value))
        return Boolean.FALSE;
    }
    return unknown ? PostgresCatalogExpression.UNKNOWN : Boolean.TRUE;
  }

  /**
   * Parses a condition into its top-level conjuncts and adds the readable ones to {@code into}.
   *
   * @return false when a conjunct cannot be read and the rows do not tolerate an unreadable filter
   */
  private static boolean readConjuncts(final List<PostgresCatalogToken> tokens,
      final List<PostgresCatalogExpression> into, final boolean toleratesUnreadableFilter) {
    if (tokens == null)
      return true;
    for (final List<PostgresCatalogToken> conjunct : splitConjuncts(tokens)) {
      final PostgresCatalogExpression expression = PostgresCatalogExpression.parse(conjunct);
      if (expression != null)
        into.add(expression);
      else if (!toleratesUnreadableFilter)
        return false;
    }
    return true;
  }

  /**
   * Projects an aggregated query: one row per group of GROUP BY, or one row over every row without one - which
   * is a row even when there is nothing to aggregate, {@code count(*)} being 0 then (issue #10228).
   *
   * @return the rows, or null when a group key or a projected column cannot be computed
   */
  private static List<Map<String, Object>> aggregate(final Statement statement, final Projection projection,
      final List<Joined> surviving, final List<FromEntry> from, final Context context,
      final Map<String, Collection<String>> columnsByRelation, final RowResolver outer) {
    final Map<PostgresCatalogRowKey, List<Joined>> groups = new LinkedHashMap<>();

    if (statement.groupBy == null)
      groups.put(PostgresCatalogRowKey.of(List.of()), surviving);
    else {
      final List<PostgresCatalogExpression> keys = groupKeys(statement.groupBy, projection);
      if (keys == null)
        return null;
      // every row has the keys of its group evaluated
      context.charge(unitsOf((long) surviving.size() * keys.size()));
      for (final Joined joined : surviving) {
        final RowResolver resolver = new RowResolver(joined.row(), joined.nulled(), from, context, outer);
        final List<Object> key = new ArrayList<>(keys.size());
        for (final PostgresCatalogExpression expression : keys) {
          final Object value = expression.evaluateCharged(resolver);
          if (value == PostgresCatalogExpression.UNKNOWN)
            return null;
          key.add(value);
        }
        groups.computeIfAbsent(PostgresCatalogRowKey.of(key), k -> new ArrayList<>()).add(joined);
      }
    }

    final List<Map<String, Object>> answered = new ArrayList<>(groups.size());
    for (final List<Joined> group : groups.values()) {
      // A column outside the aggregates is read off the group's first row, which is the value every row of the
      // group shares when the column is grouped by.
      final Joined first = group.isEmpty() ? new Joined(probeRow(from, columnsByRelation), null) : group.get(0);
      final Map<String, Object> projected = projectRow(projection,
          new RowResolver(first.row(), first.nulled(), from, context, outer).withGroup(group));
      if (projected == null)
        return null;
      answered.add(projected);
    }
    return answered;
  }

  /** GROUP BY's keys: expressions, or ordinals naming a projected column. */
  private static List<PostgresCatalogExpression> groupKeys(final List<PostgresCatalogToken> groupBy,
      final Projection projection) {
    final List<List<PostgresCatalogToken>> items = splitTopLevel(groupBy);
    if (items == null)
      return null;

    final List<PostgresCatalogExpression> keys = new ArrayList<>(items.size());
    for (final List<PostgresCatalogToken> item : items) {
      if (item.size() == 1 && item.get(0).type == PostgresCatalogToken.Type.NUMBER) {
        final int ordinal;
        try {
          ordinal = Integer.parseInt(item.get(0).text);
        } catch (final NumberFormatException e) {
          return null;
        }
        if (ordinal < 1 || ordinal > projection.items.size())
          return null;
        keys.add(projection.items.get(ordinal - 1).expression);
        continue;
      }

      final PostgresCatalogExpression.Parser parser = PostgresCatalogExpression.parser(item);
      final PostgresCatalogExpression key = parser.parseExpression();
      if (key == null || !parser.atEnd() || parser.isAggregated())
        return null;
      keys.add(key);
    }
    return keys;
  }

  /** An all-null row carrying every column the query's relations have, used to validate a projection. */
  private static Row probeRow(final List<FromEntry> from, final Map<String, Collection<String>> columnsByRelation) {
    final Row row = new Row();
    for (final FromEntry entry : from) {
      final Map<String, Object> columns = row.of(entry.relation);
      final Collection<String> known = columnsByRelation.get(entry.relation);
      if (known != null)
        for (final String column : known)
          columns.put(column, null);
    }
    return row.complete();
  }

  /**
   * Computes each window function's value for every row, before any row is projected.
   *
   * @return the values per window call, or null when one of them is a function whose meaning this catalog
   * does not know - in which case the query is declined rather than answered with a number that looks right
   */
  private static Map<PostgresCatalogExpression.WindowCall, Object[]> computeWindows(
      final List<ProjectionItem> projection, final List<Joined> rows, final List<FromEntry> from,
      final Context context, final RowResolver outer) {
    Map<PostgresCatalogExpression.WindowCall, Object[]> windows = null;

    for (final ProjectionItem item : projection) {
      if (!(item.expression instanceof PostgresCatalogExpression.WindowCall call))
        continue;

      if (!"row_number".equals(call.name))
        return null;
      // every row is numbered, and has the keys of its partition and of its order evaluated
      context.charge(unitsOf((long) rows.size() * (1 + call.partitionBy.size() + call.orderBy.size())));

      final Object[] values = new Object[rows.size()];
      final Map<PostgresCatalogRowKey, List<Integer>> partitions = new LinkedHashMap<>();

      for (int i = 0; i < rows.size(); i++) {
        final RowResolver resolver = new RowResolver(rows.get(i).row(), rows.get(i).nulled(), from, context, outer);
        final List<Object> key = new ArrayList<>(call.partitionBy.size());
        for (final PostgresCatalogExpression expression : call.partitionBy) {
          final Object value = expression.evaluateCharged(resolver);
          if (value == PostgresCatalogExpression.UNKNOWN)
            return null;
          key.add(value);
        }
        partitions.computeIfAbsent(PostgresCatalogRowKey.of(key), k -> new ArrayList<>()).add(i);
      }

      for (final List<Integer> partition : partitions.values()) {
        if (!call.orderBy.isEmpty()) {
          context.charge(sortCost(partition.size(), call.orderBy.size()));
          final Map<Integer, List<Object>> keys = new LinkedHashMap<>();
          for (final Integer index : partition) {
            final RowResolver resolver = new RowResolver(rows.get(index).row(), rows.get(index).nulled(), from, context,
                outer);
            final List<Object> key = new ArrayList<>(call.orderBy.size());
            for (final PostgresCatalogExpression expression : call.orderBy)
              key.add(expression.evaluateCharged(resolver));
            keys.put(index, key);
          }
          partition.sort((left, right) -> {
            context.charge(0);
            final List<Object> l = keys.get(left);
            final List<Object> r = keys.get(right);
            for (int i = 0; i < l.size(); i++) {
              final int comparison = compareValues(l.get(i), r.get(i));
              if (comparison != 0)
                // DESC numbers the partition the other way round, which is the whole point of writing it.
                return call.orderByDescending.get(i) ? -comparison : comparison;
            }
            return 0;
          });
        }

        long number = 0;
        for (final Integer index : partition)
          values[index] = ++number;
      }

      if (windows == null)
        windows = new LinkedHashMap<>();
      windows.put(call, values);
    }

    return windows == null ? Map.of() : windows;
  }

  /**
   * The columns to announce. A projected column of a modelled relation is announced with the type its relation declares for it
   * (issue #10869), so the answer is described the same way whether the filter matched a row or none. Any other projected
   * expression is typed from its values. Integer expressions must accommodate the widest value across all bindings.
   */
  private static LinkedHashMap<String, PostgresType> columnsOf(final Projection projection, final List<FromEntry> from,
      final Map<String, Collection<String>> columnsByRelation, final List<Map<String, Object>> rows) {
    final LinkedHashMap<String, PostgresType> columns = new LinkedHashMap<>(projection.items.size());
    for (final ProjectionItem item : projection.items) {
      final String relation = item.expression instanceof PostgresCatalogExpression.ColumnReference reference ?
          relationOf(reference, from, columnsByRelation) : null;
      columns.put(item.alias, item.expression instanceof PostgresCatalogExpression.ColumnReference column
          && isSystemTableOid(column, from, columnsByRelation) ? PostgresType.OID : relation != null ?
          declaredType(relation, ((PostgresCatalogExpression.ColumnReference) item.expression).name) :
          declaredResultType(item.expression, from, columnsByRelation) != null ?
              declaredResultType(item.expression, from, columnsByRelation) :
          item.expression instanceof PostgresCatalogExpression.FunctionCall call && TEXT_FUNCTIONS.contains(call.name.toLowerCase(Locale.ENGLISH)) ?
              PostgresType.TEXT : sampledType(item.alias, rows));
    }
    return columns;
  }

  /**
   * The type of an expression whose values do not tell it: {@code unnest} of a typed array literal, {@code sum} of a
   * {@code bigint}, and a constant cast to {@code oid}. A cast written on it wins. Null for any other expression.
   */
  private static PostgresType declaredResultType(final PostgresCatalogExpression expression, final List<FromEntry> from,
      final Map<String, Collection<String>> columnsByRelation) {
    final String elementType = expression.unnestedElementType();
    final boolean sum = isSumOfBigint(expression, from, columnsByRelation);
    if (elementType == null && !sum && !expression.isOidConstant())
      return null;
    if (expression.castType() != null)
      return typeOfCast(expression.castType());
    return sum ? PostgresType.NUMERIC : typeOfCast(elementType);
  }

  /** The type a cast to an integer type, {@code oid}, {@code numeric} or {@code text} announces, else null. */
  private static PostgresType typeOfCast(final String name) {
    return switch (name) {
      case "int2", "smallint" -> PostgresType.SMALLINT;
      case "int", "int4", "integer" -> PostgresType.INTEGER;
      case "int8", "bigint" -> PostgresType.LONG;
      case "oid" -> PostgresType.OID;
      case "numeric", "decimal" -> PostgresType.NUMERIC;
      case "text" -> PostgresType.TEXT;
      default -> null;
    };
  }

  /** PostgreSQL answers {@code numeric} for the sum of a {@code bigint}, however small the sum is. */
  private static boolean isSumOfBigint(final PostgresCatalogExpression expression, final List<FromEntry> from,
      final Map<String, Collection<String>> columnsByRelation) {
    if (!(expression instanceof PostgresCatalogExpression.AggregateCall call) || !"sum".equals(call.name) || call.argument == null)
      return false;
    if (call.argument.isCastToBigint())
      return true;
    if (!call.argument.isUncast() || !(call.argument instanceof PostgresCatalogExpression.ColumnReference reference))
      return false;
    final String relation = relationOf(reference, from, columnsByRelation);
    return relation != null && declaredType(relation, reference.name) == PostgresType.LONG;
  }

  /** Whether the reference reads the system column {@code tableoid}, and not a column of its source that has that name. */
  private static boolean isSystemTableOid(final PostgresCatalogExpression.ColumnReference reference, final List<FromEntry> from,
      final Map<String, Collection<String>> columnsByRelation) {
    if (!"tableoid".equalsIgnoreCase(reference.name))
      return false;
    final FromEntry owner = sourceOf(reference, from, columnsByRelation);
    final Collection<String> columns = owner == null ? null : columnsByRelation.get(owner.relation);
    return columns == null || !columns.contains(reference.name);
  }

  /**
   * The modelled relation a projected column reads, or null when it reads something else: a derived table, a table function, a
   * column of the query around a sub-select. Resolved the way {@link RowResolver#column} resolves it - by its qualifier, else by the
   * first entry of the FROM clause that has such a column - and only an entry whose columns are the relation's own is one: a derived
   * table aliased with the name of a relation is still a derived table.
   */
  private static String relationOf(final PostgresCatalogExpression.ColumnReference reference, final List<FromEntry> from,
      final Map<String, Collection<String>> columnsByRelation) {
    final FromEntry owner = sourceOf(reference, from, columnsByRelation);
    if (owner == null || owner.derived != null || owner.function != null)
      return null;
    final Collection<String> declared = columnsByRelation.get(owner.relation);
    // a relation of this catalog, or one that only a statement of the language reads
    return declared != null && (declared == RELATIONS.get(owner.relation) || declared == LANGUAGE_RELATIONS.get(owner.relation))
        && declared.contains(reference.name) ? owner.relation : null;
  }

  private static FromEntry sourceOf(final PostgresCatalogExpression.ColumnReference reference, final List<FromEntry> from,
      final Map<String, Collection<String>> columnsByRelation) {
    if (reference.qualifier != null)
      return entryFor(from, reference.qualifier);
    for (final FromEntry entry : from) {
      final Collection<String> columns = columnsByRelation.get(entry.relation);
      if (columns != null && (columns.contains(reference.name)
          || entry.derivedArrays != null && entry.derivedArrays.contains(reference.name)))
        return entry;
    }
    return null;
  }

  /** Sample the first non-null value, widening integral columns before the binary writer commits to a width. */
  private static PostgresType sampledType(final String key, final List<Map<String, Object>> rows) {
    PostgresType type = null;
    PostgresType fallback = PostgresType.VARCHAR;
    for (final Map<String, Object> row : rows) {
      final Object value = row.get(key);
      if (value == null)
        continue;
      // An int2vector or oidvector travels as text, see textOfVectors.
      final PostgresType sampled = value instanceof PostgresCatalogIndexes.Vector ? PostgresType.VARCHAR :
          PostgresType.getTypeForValue(value);
      // An empty array or one containing only NULLs gives no evidence about the element type.
      if (sampled == PostgresType.ARRAY_TEXT && value instanceof Collection<?> elements
          && elements.stream().allMatch(java.util.Objects::isNull)) {
        fallback = PostgresType.ARRAY_TEXT;
        continue;
      }
      final PostgresType next = sampled.isArrayType() || sampled.isNativeScalarType() ? sampled : PostgresType.VARCHAR;
      type = type == null ? next : PostgresType.mergeTypes(type, next, false);
      // A later binding can widen an integer or an array of integers. getTypeForValue
      // samples arrays of short and byte elements as ARRAY_INT too.
      if (type != PostgresType.SMALLINT && type != PostgresType.INTEGER && type != PostgresType.LONG && type != PostgresType.ARRAY_INT)
        return type;
    }
    return type == null ? fallback : type;
  }

  /**
   * The columns of a UNION, INTERSECT or EXCEPT: named by the first arm, as in PostgreSQL, and typed by the arms when they all
   * announce the same type for a column, so an arm that matched no row does not turn the column into a varchar. Arms that disagree
   * leave the column typed by its values.
   */
  private static LinkedHashMap<String, PostgresType> unionColumns(final List<String> keys, final List<Answer> arms,
      final List<Map<String, Object>> rows) {
    final PostgresType[] types = arms.get(0).columns.values().toArray(new PostgresType[0]);
    final boolean[] disagree = new boolean[types.length];
    for (int a = 1; a < arms.size(); a++) {
      int k = 0;
      for (final PostgresType armType : arms.get(a).columns.values())
        disagree[k] |= armType != types[k++];
    }

    final LinkedHashMap<String, PostgresType> columns = new LinkedHashMap<>(keys.size());
    for (int k = 0; k < keys.size(); k++)
      columns.put(keys.get(k), disagree[k] ? sampledType(keys.get(k), rows) : types[k]);
    return columns;
  }


  /**
   * Sorts the projected rows. ORDER BY items may name a projected alias, an ordinal position or a source
   * column; an item that resolves to none of those leaves the rows in the order the catalog built them,
   * which is by name, rather than declining a query whose data is perfectly answerable. An item may also be written as a
   * qualified column ({@code i.indisprimary DESC}) when {@code projection} carries that column, which is how psql orders the indexes
   * of {@code \d} (issue #10473), and may name a column the projection carries under another name: {@code SELECT nspname AS
   * schema_name ... ORDER BY nspname}, DbVisualizer's schema list, was answered unsorted (found with issue #10745).
   * <p>
   * The work is charged to the statement before it is done: finding the column of each item, then the comparisons of the sort for
   * each key. An item that names a column an earlier item named is no key, as it never breaks a tie the earlier one left.
   *
   * @param projection the projection of the statement, null for the rows of a set operation
   *
   * @return the sorted rows, or null when an item names two output columns alike - ambiguous, so declined
   */
  private static List<Map<String, Object>> sort(final Context context, final List<PostgresCatalogToken> orderBy,
      final List<Map<String, Object>> projected, final Projection projection) {
    final List<List<PostgresCatalogToken>> items = splitTopLevel(orderBy);
    if (items == null || items.isEmpty())
      return projected;

    final List<String> aliases = new ArrayList<>(projected.isEmpty() ? List.of() : projected.get(0).keySet());
    // each item is looked up among the output columns
    context.charge(unitsOf((long) items.size() * Math.max(1, aliases.size())));

    final int[] keys = new int[items.size()];
    final boolean[] descending = new boolean[items.size()];
    final boolean[] named = new boolean[aliases.size()];
    int keyCount = 0;

    for (final List<PostgresCatalogToken> item : items) {
      if (item.isEmpty())
        return projected;

      final List<PostgresCatalogToken> key = new ArrayList<>(item);
      boolean desc = false;
      while (!key.isEmpty()) {
        final PostgresCatalogToken last = key.get(key.size() - 1);
        if (last.isKeyword("ASC") || last.isKeyword("DESC") || last.isKeyword("NULLS") || last.isKeyword("FIRST")
            || last.isKeyword("LAST")) {
          desc |= last.isKeyword("DESC");
          key.remove(key.size() - 1);
        } else
          break;
      }

      int index = -1;
      if (key.size() == 5 && key.get(0).text.equalsIgnoreCase("pg_catalog") && key.get(1).isSymbol("."))
        key.subList(0, 2).clear();
      if (key.size() == 3 && key.get(1).isSymbol(".") && projection != null)
        index = projectedColumn(projection, key.get(0).text.toLowerCase(Locale.ENGLISH), key.get(2).text.toLowerCase(Locale.ENGLISH));
      else if (key.size() != 1)
        return projected;
      else {
        final PostgresCatalogToken token = key.get(0);
        if (token.type == PostgresCatalogToken.Type.NUMBER) {
          try {
            index = Integer.parseInt(token.text) - 1;
          } catch (final NumberFormatException e) {
            return projected;
          }
        } else {
          for (int i = 0; i < aliases.size(); i++)
            if (announcedName(aliases.get(i)).equalsIgnoreCase(token.text)) {
              if (index >= 0)
                // Two output columns go by this name: PostgreSQL refuses an ambiguous ORDER BY rather than pick one.
                return null;
              index = i;
            }
          // no output column has the name: PostgreSQL then reads it as a column of the input, which the projection may carry aliased
          if (index < 0 && projection != null)
            index = projectedColumn(projection, null, token.text);
        }
      }

      if (index < 0 || index >= aliases.size())
        return projected;

      // a column named again ties exactly where the first time it was named did: it is no key
      if (!named[index]) {
        named[index] = true;
        keys[keyCount] = index;
        descending[keyCount++] = desc;
      }
    }

    context.charge(sortCost(projected.size(), keyCount));

    final String[] columns = new String[keyCount];
    for (int i = 0; i < keyCount; i++)
      columns[i] = aliases.get(keys[i]);

    final List<Map<String, Object>> sorted = new ArrayList<>(projected);
    sorted.sort((left, right) -> {
      // a comparison reads the values of both rows, however large
      context.charge(0);
      for (int i = 0; i < columns.length; i++) {
        final int comparison = compareValues(left.get(columns[i]), right.get(columns[i]));
        if (comparison != 0)
          return descending[i] ? -comparison : comparison;
      }
      return 0;
    });
    return sorted;
  }

  /**
   * The position of the projected column that is the plain column {@code qualifier.name}, or {@code name} under any qualifier for a
   * null one; -1 when the projection has none.
   */
  private static int projectedColumn(final Projection projection, final String qualifier, final String name) {
    for (int i = 0; i < projection.items.size(); i++)
      if (projection.items.get(i).expression instanceof PostgresCatalogExpression.ColumnReference reference
          && name.equalsIgnoreCase(reference.name) && (qualifier == null || qualifier.equalsIgnoreCase(reference.qualifier)))
        return i;
    return -1;
  }

  /** One projected expression and the key its column is carried under, see {@link #announcedName}. */
  private static class ProjectionItem {
    final PostgresCatalogExpression expression;
    final String                    alias;

    ProjectionItem(final PostgresCatalogExpression expression, final String alias) {
      this.expression = expression;
      this.alias = alias;
    }
  }

  /**
   * A parsed projection, and whether it aggregates - which turns the rows it is evaluated over into groups.
   *
   * @param expansions the set-returning calls it holds, each of which turns a row into one for every element of its array
   */
  private record Projection(List<ProjectionItem> items, boolean aggregated,
                            List<PostgresCatalogExpression.SetReturning> expansions) {
    List<String> keys() {
      final List<String> keys = new ArrayList<>(items.size());
      for (final ProjectionItem item : items)
        keys.add(item.alias);
      return keys;
    }
  }

  /**
   * Reads the select list of a statement. A {@code *} lists the columns of every FROM entry and an {@code alias.*} those of one, as
   * often as it is written: the columns it is about to list are charged to the work budget, and a list that would pass
   * {@link #MAX_PROJECTION_COLUMNS} is refused with {@link PostgresCatalogExpression.BudgetExceeded}, before any of it is built.
   */
  private static Projection parseProjection(final List<PostgresCatalogToken> tokens, final List<FromEntry> from,
      final Map<String, Collection<String>> columnsByRelation, final Context context) {
    final List<List<PostgresCatalogToken>> items = splitTopLevel(tokens);
    if (items == null || items.isEmpty())
      return null;
    // every item is a column at least
    if (items.size() > MAX_PROJECTION_COLUMNS)
      throw new PostgresCatalogExpression.BudgetExceeded();

    final List<ProjectionItem> projection = new ArrayList<>(items.size());
    final List<PostgresCatalogExpression.SetReturning> expansions = new ArrayList<>();
    final ColumnKeys keys = new ColumnKeys();
    boolean aggregated = false;

    for (final List<PostgresCatalogToken> item : items) {
      if (item.isEmpty())
        return null;

      // "*" and "alias.*" expand to the columns of the relations they name.
      if (item.size() == 1 && item.get(0).isSymbol("*")) {
        int columns = 0;
        for (final FromEntry entry : from)
          columns += columnsByRelation.getOrDefault(entry.relation, List.of()).size();
        admitColumns(columns, projection.size(), context);

        for (final FromEntry entry : from)
          for (final String column : columnsByRelation.getOrDefault(entry.relation, List.of()))
            projection.add(new ProjectionItem(new PostgresCatalogExpression.ColumnReference(entry.alias, column),
                keys.unique(announcedName(column))));
        continue;
      }
      if (item.size() == 3 && item.get(1).isSymbol(".") && item.get(2).isSymbol("*")) {
        final String qualifier = item.get(0).text.toLowerCase(Locale.ENGLISH);
        final FromEntry entry = entryFor(from, qualifier);
        if (entry == null)
          return null;
        admitColumns(columnsByRelation.getOrDefault(entry.relation, List.of()).size(), projection.size(), context);

        for (final String column : columnsByRelation.getOrDefault(entry.relation, List.of()))
          projection.add(new ProjectionItem(new PostgresCatalogExpression.ColumnReference(qualifier, column),
              keys.unique(announcedName(column))));
        continue;
      }

      final PostgresCatalogExpression.Parser parser = PostgresCatalogExpression.parser(item);
      final PostgresCatalogExpression expression = parser.parseExpression();
      if (expression == null)
        return null;
      aggregated |= parser.isAggregated();
      expansions.addAll(parser.expansions());

      String alias = null;
      if (!parser.atEnd()) {
        parser.skipKeyword("AS");
        final PostgresCatalogToken token = parser.peek();
        if (token == null)
          return null;
        if (token.type == PostgresCatalogToken.Type.QUOTED_IDENTIFIER)
          alias = token.text;
        else if (token.type == PostgresCatalogToken.Type.IDENTIFIER)
          // PostgreSQL folds every unquoted identifier to lower case.
          alias = token.text.toLowerCase(Locale.ENGLISH);
        else
          return null;

        // Nothing may follow the alias: if something does, this was not an aliased expression but a shape
        // that has not been read correctly.
        final List<PostgresCatalogToken> rest = item.subList(parser.getPosition(), item.size());
        if (rest.size() != 1)
          return null;
      }

      if (alias == null)
        alias = defaultAlias(expression);

      projection.add(new ProjectionItem(expression, keys.unique(alias)));
    }

    // the items after a star are columns too
    if (projection.size() > MAX_PROJECTION_COLUMNS)
      throw new PostgresCatalogExpression.BudgetExceeded();
    return new Projection(projection, aggregated, expansions);
  }

  /**
   * Charges the work budget with the {@code columns} a {@code *} is about to list, after the {@code listed} ones before it.
   *
   * @throws PostgresCatalogExpression.BudgetExceeded when they would take the projection past {@link #MAX_PROJECTION_COLUMNS}, or
   *                                                  the statement past its budget
   */
  private static void admitColumns(final int columns, final int listed, final Context context) {
    if (columns > MAX_PROJECTION_COLUMNS - listed)
      throw new PostgresCatalogExpression.BudgetExceeded();
    context.charge(columns);
  }

  private static String defaultAlias(final PostgresCatalogExpression expression) {
    if (expression instanceof PostgresCatalogExpression.ColumnReference reference)
      return reference.name;
    if (expression instanceof PostgresCatalogExpression.FunctionCall call) {
      // conkey::text is named conkey, as a cast of a column is in PostgreSQL
      if (PostgresCatalogExpression.KEYS_AS_TEXT.equals(call.name) && call.arguments.get(0) instanceof PostgresCatalogExpression.ColumnReference key)
        return key.name;
      return call.name;
    }
    if (expression instanceof PostgresCatalogExpression.WindowCall call)
      // PostgreSQL names an un-aliased window column after its function, exactly as it does a plain call.
      return call.name;
    if (expression instanceof PostgresCatalogExpression.AggregateCall call)
      return call.name;
    if (expression instanceof PostgresCatalogExpression.Subquery subquery)
      return switch (subquery.kind) {
        case EXISTS -> "exists";
        case ARRAY -> "array";
        case SCALAR -> "?column?";
      };
    // PostgreSQL's own name for a column it cannot name from the expression.
    return "?column?";
  }

  private static FromEntry entryFor(final List<FromEntry> from, final String qualifier) {
    final int index = entryIndex(from, qualifier);
    return index < 0 ? null : from.get(index);
  }

  private static final class HiddenRelation extends RuntimeException {
  }

  /** An alias hides the original relation name in this scope. An outer query may still own it.
   * If no scope does, decline the entire statement: a tolerant filter would otherwise keep every row. */
  private static Object outerColumn(final List<FromEntry> from, final RowResolver outer, final String qualifier, final String name) {
    if (qualifier != null)
      for (final FromEntry entry : from)
        if (entry.alias != null && (qualifier.equals(entry.relation) || endsWithQualified(entry.relation, qualifier))) {
          // A visible outer relation can own an unmodelled column, such as pg_class.tableoid.
          // UNKNOWN describes the value, so determine ownership from the FROM clauses instead.
          for (RowResolver scope = outer; scope != null; scope = scope.outer)
            if (entryIndex(scope.from, qualifier) >= 0)
              return scope.column(qualifier, name);
          throw new HiddenRelation();
        }
    return outer == null ? PostgresCatalogExpression.UNKNOWN : outer.column(qualifier, name);
  }

  private static int entryIndex(final List<FromEntry> from, final String qualifier) {
    // An entry goes by its alias, and one without an alias by the name of its relation: in "pg_namespace AS n_ref ... JOIN
    // pg_namespace ON pg_namespace.oid = ..." the qualified name is the second entry, whose alias does not hide it
    for (int i = 0; i < from.size(); i++)
      if (qualifier.equals(from.get(i).alias))
        return i;
    for (int i = 0; i < from.size(); i++)
      if (from.get(i).alias == null && qualifier.equals(from.get(i).relation))
        return i;
    for (int i = 0; i < from.size(); i++) {
      final FromEntry entry = from.get(i);
      // An alias hides the original relation name, including its unqualified spelling.
      if (entry.alias == null && endsWithQualified(entry.relation, qualifier))
        return i;
    }
    return -1;
  }

  /** Whether {@code relation} is a name in a schema, {@code <schema>.<name>}, of {@code name}: read for every column of every row, so it builds nothing. */
  private static boolean endsWithQualified(final String relation, final String name) {
    final int dot = relation.length() - name.length() - 1;
    return dot >= 0 && relation.charAt(dot) == '.' && relation.endsWith(name);
  }


  // ---------------------------------------------------------------- evaluation context

  /**
   * Resolves a query's column references, session functions, aggregates and sub-selects against one emulated
   * row. A sub-select's resolver has the resolver of the row it is correlated to as its {@code outer}, which is
   * where a name the sub-select's own relations do not have is looked up (issue #10228).
   */
  private static class RowResolver implements PostgresCatalogExpression.Resolver {
    private final Row             row;
    /** Per FROM entry, whether an outer join left it unmatched on this row, so that it reads NULL. */
    private final boolean[]       nulled;
    private final List<FromEntry> from;
    private final Context         context;
    private final RowResolver     outer;

    private Map<PostgresCatalogExpression.WindowCall, Object[]> windows;
    private int                                                 rowIndex;
    /** Which row of its set-returning calls the projection is on, -1 when it is on none, see {@link #withExpansion}. */
    private int                                                 expansion = -1;
    /** The rows an aggregate is computed over, null when this resolver is not evaluating a group. */
    private List<Joined>                                        group;

    RowResolver(final Row row, final boolean[] nulled, final List<FromEntry> from, final Context context,
        final RowResolver outer) {
      this.row = row;
      this.nulled = nulled;
      this.from = from;
      this.context = context;
      this.outer = outer;
    }

    RowResolver withWindows(final Map<PostgresCatalogExpression.WindowCall, Object[]> windows, final int rowIndex) {
      this.windows = windows;
      this.rowIndex = rowIndex;
      return this;
    }

    RowResolver withGroup(final List<Joined> group) {
      this.group = group;
      return this;
    }

    /** The row being projected is the {@code position}th (from 0) a set-returning call of the projection produces. */
    RowResolver withExpansion(final int position) {
      this.expansion = position;
      return this;
    }

    @Override
    public int expansion() {
      return expansion;
    }

    @Override
    public PostgresCatalogExpression.StatementPatterns statementPatterns() {
      return context.patterns();
    }

    /** A column reference finds its FROM entry by looking through them, so the more there are the more a node costs. */
    @Override
    public void evaluating(final int nodes) {
      context.evaluated((long) nodes * (1 + from.size() / FROM_ENTRIES_PER_NODE));
    }

    @Override
    public void checkStopped(final int iteration) {
      context.guard.checkPeriodically(iteration);
    }

    @Override
    public void building(final long characters) {
      context.built(characters);
    }

    @Override
    public Object window(final PostgresCatalogExpression.WindowCall call) {
      if (windows == null)
        return PostgresCatalogExpression.UNKNOWN;
      final Object[] values = windows.get(call);
      if (values == null || rowIndex >= values.length)
        return PostgresCatalogExpression.UNKNOWN;
      return values[rowIndex];
    }

    @Override
    public boolean acceptsColumnArgument(final PostgresCatalogExpression.ColumnReference reference, final ArgumentKind kind) {
      final int qualified = reference.qualifier == null ? -1 : entryIndex(from, reference.qualifier);
      for (int i = 0; i < from.size(); ++i) {
        if (reference.qualifier != null && qualified != i)
          continue;
        final Map<String, Object> columns = row.columnsOf(from, i);
        if (columns != null && columns.containsKey(reference.name))
          return !columns.containsKey(reference.name + "\0" + 2) && acceptsColumn(from.get(i), reference.name, kind);
      }
      return outer != null && outer.acceptsColumnArgument(reference, kind);
    }

    @Override
    public Object column(final String qualifier, final String name) {
      final boolean systemColumn = "tableoid".equalsIgnoreCase(name);
      if (qualifier != null) {
        final int index = entryIndex(from, qualifier);
        if (index < 0)
          return outerColumn(from, outer, qualifier, name);
        final Map<String, Object> columns = row.columnsOf(from, index);
        if (systemColumn && (columns == null || !columns.containsKey(name)))
          return tableOid(index);
        if (columns == null || !columns.containsKey(name) || row.isAmbiguous(columns, name))
          return PostgresCatalogExpression.UNKNOWN;
        return nulled != null && nulled[index] ? null : columns.get(name);
      }

      // Unqualified: the first relation in the FROM clause that has such a column, which is how PostgreSQL
      // resolves it too when only one of them does - and then the query around a sub-select.
      for (int i = 0; i < from.size(); i++) {
        final Map<String, Object> columns = row.columnsOf(from, i);
        if (columns != null && columns.containsKey(name)) {
          if (row.isAmbiguous(columns, name))
            return PostgresCatalogExpression.UNKNOWN;
          return nulled != null && nulled[i] ? null : columns.get(name);
        }
      }
      if (systemColumn) {
        final int relation = soleRelation(from);
        if (relation >= 0) {
          final Object oid = tableOid(relation);
          if (oid != PostgresCatalogExpression.UNKNOWN)
            return oid;
        }
      }
      return outer != null ? outer.column(null, name) : PostgresCatalogExpression.UNKNOWN;
    }

    /**
     * {@code tableoid} of a catalog relation: the OID of the relation itself, which {@code pg_dump} reads beside every
     * {@code oid}. A system column, so no {@code *} lists it. UNKNOWN for an entry that is no catalog relation.
     */
    private Object tableOid(final int index) {
      final FromEntry entry = from.get(index);
      final Integer oid = entry.derived != null || entry.function != null ? null : CATALOG_RELATION_OIDS.get(entry.relation);
      if (oid == null)
        return PostgresCatalogExpression.UNKNOWN;
      return nulled != null && nulled[index] ? null : oid;
    }

    @Override
    public Object subquery(final List<PostgresCatalogToken> tokens, final PostgresCatalogExpression.SubqueryKind kind) {
      context.charge(tokens.size());
      final Answer answer = resolveStatement(tokens, context, this, true);
      if (answer == null || answer.rows == null)
        return PostgresCatalogExpression.UNKNOWN;

      if (kind == PostgresCatalogExpression.SubqueryKind.EXISTS)
        return !answer.rows.isEmpty();
      if (answer.columns.size() != 1)
        return PostgresCatalogExpression.UNKNOWN;

      if (kind == PostgresCatalogExpression.SubqueryKind.SCALAR) {
        if (answer.rows.size() > 1)
          // PostgreSQL's "more than one row returned by a subquery used as an expression": an error, not a value.
          return PostgresCatalogExpression.UNKNOWN;
        return answer.rows.isEmpty() ? null : answer.rows.get(0).values().iterator().next();
      }

      final List<Object> values = new ArrayList<>(answer.rows.size());
      for (final Map<String, Object> innerRow : answer.rows)
        values.add(innerRow.values().iterator().next());
      return values;
    }

    @Override
    public Object aggregate(final PostgresCatalogExpression.AggregateCall call) {
      if (group == null)
        return PostgresCatalogExpression.UNKNOWN;

      final List<Object> values = new ArrayList<>(group.size());
      final Set<PostgresCatalogRowKey> seen = call.distinct ? new HashSet<>() : null;
      final List<Object> separators = "string_agg".equals(call.name) ? new ArrayList<>(group.size()) : null;
      final List<Joined> collected = call.orderBy.isEmpty() ? group : ordered(group, call);
      if (collected == null)
        return PostgresCatalogExpression.UNKNOWN;
      for (final Joined joined : collected) {
        if (call.argument == null) {
          // count(*): every row counts, whatever it holds.
          values.add(Boolean.TRUE);
          continue;
        }
        final RowResolver resolver = new RowResolver(joined.row(), joined.nulled(), from, context, outer);
        final Object value = call.argument.evaluateCharged(resolver);
        if (value == PostgresCatalogExpression.UNKNOWN)
          return PostgresCatalogExpression.UNKNOWN;
        // Aggregates skip NULLs; array_agg is the one that collects them.
        if (value == null && !"array_agg".equals(call.name))
          continue;
        if (seen != null && !seen.add(PostgresCatalogRowKey.ofValue(value)))
          continue;
        values.add(value);
        if (separators != null) {
          // string_agg's delimiter is read off each row, as PostgreSQL does: the one before a value is its row's.
          final Object separator = call.extraArguments.get(0).evaluateCharged(resolver);
          if (separator == PostgresCatalogExpression.UNKNOWN)
            return PostgresCatalogExpression.UNKNOWN;
          separators.add(separator);
        }
      }

      return aggregateOf(call.name, values, separators, context::charge, this);
    }

    /**
     * The rows of a group in the order of the {@code ORDER BY} of an aggregate call, a NULL key after every value, and before
     * every value for a key written {@code DESC}, as PostgreSQL orders them. Null when a key cannot be computed.
     */
    private List<Joined> ordered(final List<Joined> rows, final PostgresCatalogExpression.AggregateCall call) {
      context.charge(rows.size());
      final List<Map.Entry<List<Object>, Joined>> keyed = new ArrayList<>(rows.size());
      for (final Joined joined : rows) {
        final RowResolver resolver = new RowResolver(joined.row(), joined.nulled(), from, context, outer);
        final List<Object> key = new ArrayList<>(call.orderBy.size());
        for (final PostgresCatalogExpression expression : call.orderBy) {
          final Object value = expression.evaluate(resolver);
          if (value == PostgresCatalogExpression.UNKNOWN)
            return null;
          key.add(value);
        }
        keyed.add(new AbstractMap.SimpleImmutableEntry<>(key, joined));
      }
      keyed.sort((left, right) -> {
        for (int i = 0; i < call.orderBy.size(); i++) {
          final Object a = left.getKey().get(i);
          final Object b = right.getKey().get(i);
          final int order = a == null ? b == null ? 0 : 1 : b == null ? -1 : compareValues(a, b);
          if (order != 0)
            return call.descending.get(i) ? -order : order;
        }
        return 0;
      });
      return keyed.stream().map(Map.Entry::getValue).toList();
    }

    @Override
    public Object function(final String name, final List<Object> arguments) {
      return switch (name) {
        case "current_schema" -> context.currentSchema();
        case "current_database", "current_catalog" -> context.catalog();
        case "current_user", "session_user", "user", "current_role" -> context.userName();
        case "current_schemas" -> currentSchemas(arguments, context);
        case "version" -> "PostgreSQL " + PostgresNetworkExecutor.PG_SERVER_VERSION;
        case "pg_get_userbyid" -> context.userName();
        // Everything this catalog produces is visible to the connection that asked: there is one schema and
        // it is on the search path by definition.
        case "pg_table_is_visible", "pg_type_is_visible", "pg_function_is_visible" -> Boolean.TRUE;
        // ArcadeDB has no temporary schemas, so none is ever another session's: pgjdbc 42.7.15 filters every type-name lookup
        // on it (issue #13730). NULL for a NULL argument, as the function is strict.
        case "pg_is_other_temp_schema" -> arguments.size() != 1 || arguments.get(0) == PostgresCatalogExpression.UNKNOWN ?
            PostgresCatalogExpression.UNKNOWN : arguments.get(0) == null ? null : Boolean.FALSE;
        case "pg_encoding_to_char" -> "UTF8";
        // the one setting a catalog query reads: every table is a heap table, see pg_am (SQLAlchemy's table options)
        case "current_setting" -> arguments.size() == 1 && "default_table_access_method".equals(arguments.get(0)) ? "heap" :
            PostgresCatalogExpression.UNKNOWN;
        // Both tablespaces there are live in the data directory, which PostgreSQL answers with an empty location (issue #10591)
        case "pg_tablespace_location" -> arguments.size() != 1 || arguments.get(0) == PostgresCatalogExpression.UNKNOWN ?
            PostgresCatalogExpression.UNKNOWN : arguments.get(0) == null ? null : "";
        case "format_type" -> formatType(arguments, context);
        // PostgreSQL's OID-alias types, reached either as a cast ('Article'::regclass) or as the function
        // spelling of the same lookup (to_regclass('Article')). See regClass for which direction each
        // argument type means.
        case "regclass" -> regClass(arguments, context, true);
        case "to_regclass" -> regClass(arguments, context, false);
        case "regtype" -> regType(arguments, context, true);
        case "to_regtype" -> regType(arguments, context, false);
        case "regproc" -> regProc(arguments);
        case "regnamespace" -> regNamespace(arguments, context);
        // The expressions this catalog stores are a column default, whose text pg_attrdef.adbin holds (issue #10228), and a
        // check constraint of the postgresql language (pg_constraint.conbin, fork issue #297), and the condition of a partial
        // index (pg_index.indpred, fork issue #413). Anything else - a partition bound, a policy - has no ArcadeDB equivalent,
        // and NULL is what PostgreSQL answers for an object that has none.
        case "pg_get_expr" -> arguments.isEmpty() || arguments.get(0) == null
            || arguments.get(0) == PostgresCatalogExpression.UNKNOWN ? null :
            arguments.get(0) instanceof PostgresCatalogIndexes.CheckBin bin ?
                bin.check().written(arguments.size() == 3 && Boolean.TRUE.equals(arguments.get(2))) :
            arguments.get(0) instanceof PostgresCatalogIndexes.PredicateBin predicate ?
                predicate.written(arguments.size() == 3 && Boolean.TRUE.equals(arguments.get(2))) :
                PostgresCatalogExpression.asString(arguments.get(0));
        // quote_ident(text): the name as a statement must write it, which an ORM joins with its schema's and casts to regclass
        // (fork issue #247, C26 of the agent measure)
        case "quote_ident" -> arguments.size() != 1 || arguments.get(0) == PostgresCatalogExpression.UNKNOWN ?
            PostgresCatalogExpression.UNKNOWN : arguments.get(0) == null ? null :
            PostgresCatalogIndexes.quoteIdentifier(PostgresCatalogExpression.asString(arguments.get(0)));
        case "array_to_string" -> arrayToString(arguments);
        // array_remove(array, element): NULL for a NULL array, as pg_class.reloptions is here, which is all pg_dump asks for
        case "array_remove" -> arguments.size() == 2 && arguments.get(0) == null && arguments.get(1) != PostgresCatalogExpression.UNKNOWN ?
            null : PostgresCatalogExpression.UNKNOWN;
        // NULL is what PostgreSQL answers for an object with no comment. Only the language keeps comments (fork issue #852).
        case "shobj_description" -> null;
        case "obj_description", "col_description" -> context.relational ? context.comment(name, arguments) : null;
        // Nothing is partitioned here, so no relation has a partition key. The size of a relation and the scan count of an index are
        // statistics that this server does not keep per relation: NULL, which says "not known", and not a made-up number (a client
        // that reads a size reads NULL as none: DBeaver asks for both of every table and index, fork issue #141).
        case "pg_get_partkeydef" -> arguments.size() != 1 || arguments.get(0) == PostgresCatalogExpression.UNKNOWN ?
            PostgresCatalogExpression.UNKNOWN : null;
        // The language answers the bytes of the files (fork issue #852); any other statement still reads NULL
        case "pg_relation_size", "pg_total_relation_size", "pg_table_size", "pg_indexes_size" ->
            arguments.isEmpty() || arguments.size() > 2 || arguments.get(0) == PostgresCatalogExpression.UNKNOWN ?
                PostgresCatalogExpression.UNKNOWN : context.relational ? relationSize(name, arguments) : null;
        case "pg_database_size" -> {
          if (!context.relational || arguments.size() != 1 || arguments.get(0) == PostgresCatalogExpression.UNKNOWN)
            yield PostgresCatalogExpression.UNKNOWN;
          // a number is the OID of the one row of pg_database
          if (arguments.get(0) instanceof String asked && !asked.equals(context.catalog()))
            throw new PostgreSQLUndefinedDatabaseException(asked, context.catalog());
          yield arguments.get(0) == null ? null : RelationSizes.ofDatabase(context.database());
        }
        case "pg_size_pretty" -> !context.relational || arguments.size() != 1
            || arguments.get(0) != null && !(arguments.get(0) instanceof Number) ? PostgresCatalogExpression.UNKNOWN
            : arguments.get(0) == null ? null : RelationSizes.pretty(new BigDecimal(arguments.get(0).toString()));
        case "pg_stat_get_numscans" ->
            arguments.isEmpty() || arguments.size() > 2 || arguments.get(0) == PostgresCatalogExpression.UNKNOWN ?
                PostgresCatalogExpression.UNKNOWN : null;
        // The query of a materialized view (issue #10691), which psql's \d+ prints under the view's columns
        case "pg_get_viewdef" -> definition(viewDefinition(arguments));
        // the privileges an object has while its ACL is NULL, which pg_dump compares the ACL with
        case "acldefault" -> aclDefault(arguments, context);
        // The _RETURN rule of a materialized view, the one rule pg_rewrite lists (issue #10976)
        case "pg_get_ruledef" -> definition(ruleDefinition(arguments));
        // The statement that creates an index, and the constraint a unique index is (issue #10473)
        case "pg_get_indexdef" -> definition(indexDefinition(arguments));
        case "pg_get_constraintdef" -> definition(constraintDefinition(arguments));
        // The session probes a client sends schema-qualified, which ArcadeDB's SQL engine cannot read (issue #10695)
        case "pg_backend_pid" -> {
          final Integer pid = arguments.isEmpty() ? PostgresBackendFunctions.currentProcessId(null) : null;
          yield pid != null ? pid : PostgresCatalogExpression.UNKNOWN;
        }
        // No server here is ever replaying a WAL for a client to wait on: a replica takes and forwards writes
        case "pg_is_in_recovery" -> arguments.isEmpty() ? Boolean.FALSE : PostgresCatalogExpression.UNKNOWN;
        // set_config(name, value, is_local) is a SET of the session (or, with is_local, of the open transaction) that answers the
        // value it set, so current_setting and SHOW read it back (fork issue #547)
        case "set_config" -> setConfig(arguments, context);
        default -> PostgresCatalogExpression.UNKNOWN;
      };
    }

    /**
     * {@code set_config(name, value, is_local)}: applies the setting as {@code SET} or {@code SET LOCAL} does and answers the value
     * it now has. A NULL value or flag answers NULL and changes nothing; a name or value the setting refuses is declined, so that
     * the statement is refused and never answered as if it had worked.
     */
    private static Object setConfig(final List<Object> arguments, final Context context) {
      if (arguments.size() != 3 || arguments.contains(PostgresCatalogExpression.UNKNOWN) || arguments.get(0) == null)
        return PostgresCatalogExpression.UNKNOWN;
      if (arguments.get(1) == null || arguments.get(2) == null)
        return null;
      final String name = PostgresCatalogExpression.asString(arguments.get(0));
      try {
        if (!context.settings().preparing)
          context.settings().set(name, PostgresCatalogExpression.asString(arguments.get(1)),
              PostgresCatalogExpression.truth(arguments.get(2)));
      } catch (final PostgresSessionSettings.SettingException e) {
        return PostgresCatalogExpression.UNKNOWN;
      }
      // the value as it was given: SHOW spells some settings in the language's own way (search_path is the name of the database)
      return PostgresCatalogExpression.asString(arguments.get(1));
    }

    /**
     * {@code acldefault(type, owner)} as PostgreSQL 18 answers it: what the public and the owner may do with an object of the
     * type. Only for the one owner this catalog names, the connected user.
     */
    private static Object aclDefault(final List<Object> arguments, final Context context) {
      if (arguments.size() != 2 || arguments.contains(PostgresCatalogExpression.UNKNOWN))
        return PostgresCatalogExpression.UNKNOWN;
      if (arguments.get(0) == null || arguments.get(1) == null)
        return null;
      if (!(arguments.get(1) instanceof Number owner) || owner.longValue() != OWNER_OID)
        return PostgresCatalogExpression.UNKNOWN;
      final String[] privileges = ACL_DEFAULTS.get(PostgresCatalogExpression.asString(arguments.get(0)));
      if (privileges == null)
        return PostgresCatalogExpression.UNKNOWN;
      // a role name that is not all letters, digits and underscores is quoted, as PostgreSQL's putid() writes it
      final String user = context.userName();
      final String role = user.chars().allMatch(c -> Character.isLetterOrDigit(c) || c == '_') ? user
          : '"' + user.replace("\"", "\"\"") + '"';
      // the item of an array is quoted again when it holds a quote
      final StringBuilder acl = new StringBuilder("{");
      if (privileges[0] != null)
        acl.append(arrayItem("=" + privileges[0] + "/" + role)).append(',');
      if (privileges[1] != null)
        acl.append(arrayItem(role + "=" + privileges[1] + "/" + role)).append(',');
      if (acl.length() > 1)
        acl.setLength(acl.length() - 1);
      return acl.append('}').toString();
    }

    private static String arrayItem(final String item) {
      return item.indexOf('"') < 0 ? item : '"' + item.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    /**
     * {@code current_schemas(include_implicit)}: the schemas on the search path, which is the database's own and, when the argument
     * is true, the catalog every connection searches first: the types this protocol produces live there, and a driver asks whether
     * their schema is on the path to decide if it must qualify their names (pgjdbc's {@code n.nspname = ANY(current_schemas(true))}).
     * NULL for a NULL argument, as the function is strict.
     */
    private static Object currentSchemas(final List<Object> arguments, final Context context) {
      if (arguments.size() != 1 || arguments.get(0) == PostgresCatalogExpression.UNKNOWN)
        return PostgresCatalogExpression.UNKNOWN;
      if (arguments.get(0) == null)
        return null;
      final List<String> schemas = new ArrayList<>(2);
      schemas.addAll(context.currentSchemas());
      if (PostgresCatalogExpression.truth(arguments.get(0)) && !schemas.contains(PG_CATALOG_SCHEMA))
        schemas.addFirst(PG_CATALOG_SCHEMA);
      return schemas;
    }

    /** What a size function answers for the relation with an OID or a name (fork issue #852). */
    private Object relationSize(final String function, final List<Object> arguments) {
      if (!((arguments.get(0) instanceof Number ? arguments.get(0) : regClass(arguments.subList(0, 1), context, true)) instanceof Number oid))
        return null;
      if (arguments.size() == 2 && arguments.get(1) == null)
        return null;
      final PostgresCatalogIndexes.Info index = context.indexWithOid(oid.intValue());
      final String name = context.relationNamed(oid.intValue());
      // no relation has the OID: NULL, as in PostgreSQL, before it reads the name of the fork
      if (index == null && name == null)
        return null;
      if (arguments.size() == 2 && !RelationSizes.isMainFork(PostgresCatalogExpression.asString(arguments.get(1))))
        return 0L;
      if (index != null)
        return RelationSizes.ofIndex(context.database(), function,
            index.virtual() ? null : index.type().getPolymorphicIndexByProperties(index.columns()));
      final DocumentType type = context.typeNamed(name);
      // a view and a sequence take no file here
      return type == null ? 0L : RelationSizes.ofTable(context.database(), function, type);
    }

    /**
     * {@code pg_get_viewdef(view [, pretty])}: the query of a materialized view, named by its OID or by its name (issue #10691).
     * NULL for any other relation, for one whose query the principal may not be given ({@link Context#definitionOf}), and for an
     * argument this catalog cannot read, which is what it answered before it had views.
     */
    private Object viewDefinition(final List<Object> arguments) {
      if (arguments.isEmpty())
        return null;
      final Object relation = arguments.get(0);
      final String name;
      if (relation instanceof Number oid)
        name = oid.longValue() == oid.intValue() ? viewNamed(oid.intValue(), context) : null;
      else if (relation instanceof String text)
        // a name, or what a cast to regclass printed, which has its schema under a search_path that leaves it out
        name = regClass(List.of(text), context, false) instanceof Integer oid ? viewNamed(oid, context) : null;
      else
        return null;
      if (name == null)
        return null;
      for (final Views view : relationalViews(context))
        if (view.name().equals(name))
          // as pg_views answers it, which holds the query as it was written. PostgreSQL qualifies the names under a search_path
          // that leaves their schema out (pg_dump's), so there the written text would name other tables than the view reads
          return context.searchPathSkips() ? PostgresCatalogExpression.UNKNOWN : view.query() + ";";
      return context.definitionOf(name);
    }

    /**
     * {@code pg_get_ruledef(rule [, pretty])}: the {@code _RETURN} rule of a materialized view, named by its {@code pg_rewrite.oid}
     * (issue #10976), in the form PostgreSQL prints it: {@code CREATE RULE "_RETURN" AS ON SELECT TO view DO INSTEAD query;}. NULL
     * for an OID that names no rule, as PostgreSQL answers.
     */
    private Object ruleDefinition(final List<Object> arguments) {
      if (arguments.isEmpty() || arguments.size() > 2 || arguments.contains(PostgresCatalogExpression.UNKNOWN))
        return PostgresCatalogExpression.UNKNOWN;
      if (!(arguments.get(0) instanceof Number oid))
        return null;
      final String name = context.ruleViewNamed(oid.intValue());
      final String definition = name == null ? null : context.definitionOf(name);
      if (definition == null)
        return null;
      final boolean pretty = arguments.size() > 1 && PostgresCatalogExpression.truth(arguments.get(1));
      final String query = definition.strip();
      // the view's name quoted as quote_ident does: PostgreSQL would read a bare Owners as owners
      return "CREATE RULE \"" + VIEW_RULE_NAME + "\" AS" + (pretty ? "\n    " : " ") + "ON SELECT TO "
          + PostgresCatalogIndexes.quoteIdentifier(name) + " DO INSTEAD  " + query + (query.endsWith(";") ? "" : ";");
    }

    /**
     * {@code pg_get_indexdef(index [, column, pretty])}: NULL for an index that does not exist, as PostgreSQL answers.
     */
    private Object indexDefinition(final List<Object> arguments) {
      if (arguments.isEmpty() || arguments.size() > 3 || arguments.contains(PostgresCatalogExpression.UNKNOWN))
        return PostgresCatalogExpression.UNKNOWN;
      if (!(arguments.get(0) instanceof Number oid))
        return null;
      final PostgresCatalogIndexes.Info index = context.indexWithOid(oid.intValue());
      if (index == null)
        return null;
      final int column = arguments.size() > 1 && arguments.get(1) instanceof Number number ? number.intValue() : 0;
      final boolean pretty = arguments.size() > 2 && PostgresCatalogExpression.truth(arguments.get(2));
      return PostgresCatalogIndexes.indexDefinition(index, context.schema(), column, pretty);
    }

    /** {@code pg_get_constraintdef(constraint [, pretty])}: NULL for a constraint that does not exist. */
    private Object constraintDefinition(final List<Object> arguments) {
      if (arguments.isEmpty() || arguments.size() > 2 || arguments.contains(PostgresCatalogExpression.UNKNOWN))
        return PostgresCatalogExpression.UNKNOWN;
      if (!(arguments.get(0) instanceof Number oid))
        return null;
      final PostgresCatalogIndexes.Info index = context.constraintWithOid(oid.intValue());
      if (index != null)
        return PostgresCatalogIndexes.constraintDefinition(index);
      for (final PostgresCatalogIndexes.Reference key : context.references())
        if (key.oid() == oid.intValue())
          return PostgresCatalogIndexes.referenceDefinition(key, context.searchPathSkips() ? context.schema() : null);
      for (final PostgresCatalogIndexes.Check check : context.checks())
        if (check.oid() == oid.intValue())
          return "CHECK (" + check.written(arguments.size() == 2 && Boolean.TRUE.equals(arguments.get(1))) + ")"
              + (PostgresCatalogIndexes.validated(check.type(), check.constraint().name()) ? "" : " NOT VALID");
      for (final PostgresCatalogIndexes.NotNull notNull : context.notNulls())
        if (notNull.oid() == oid.intValue())
          return "NOT NULL " + CheckClause.written(notNull.constraint().column());
      return null;
    }

    /**
     * {@code array_to_string(array, separator)}. An array this catalog cannot compute answers NULL rather than
     * declining the query, which is what it always answered: psql's {@code \d+} builds the reloptions list with
     * one out of a sub-select over {@code unnest()}, and a table here has no options to list.
     */
    private Object arrayToString(final List<Object> arguments) {
      if (arguments.size() < 2 || !(arguments.get(0) instanceof List<?> list) || arguments.get(1) == null
          || arguments.get(1) == PostgresCatalogExpression.UNKNOWN)
        return null;
      final String separator = PostgresCatalogExpression.asString(arguments.get(1));
      final StringBuilder buffer = new StringBuilder();
      int read = 0;
      for (final Object element : list) {
        checkStopped(read++);
        if (element == null)
          continue;
        final String text = PostgresCatalogExpression.asString(element);
        final boolean separated = !buffer.isEmpty();
        // each element is charged before it is joined, so the one that takes the result past what is allowed is never copied
        building((separated ? separator.length() : 0L) + (long) text.length());
        if (separated)
          buffer.append(separator);
        buffer.append(text);
      }
      return buffer.toString();
    }

    private static String viewNamed(final int oid, final Context context) {
      for (final Views view : relationalViews(context))
        if (oidOf(view.name()) == oid)
          return view.name();
      return context.relationNamed(oid);
    }

    /**
     * The text of a definition ({@code pg_get_viewdef}, {@code pg_get_indexdef}, ...), which a statement is given as often as it asks
     * for it, however it is found: it counts for its length in the text the statement builds, as one it had joined would.
     *
     * @return {@code definition}
     */
    private Object definition(final Object definition) {
      if (definition instanceof String text)
        building(text.length());
      return definition;
    }


    /**
     * {@code format_type(oid, typmod)}: the SQL name PostgreSQL prints a type under - {@code integer}, not
     * {@code int4} - which is what psql's {@code \d} shows in its Type column (issue #10228).
     */
    private static Object formatType(final List<Object> arguments, final Context context) {
      if (arguments.isEmpty() || !(arguments.get(0) instanceof Number oid))
        return PostgresCatalogExpression.UNKNOWN;
      final PostgresType type = PostgresType.byCode(oid.intValue());
      if (type == null)
        // a relation's row type is named after the relation, quoted as an identifier, as PostgreSQL prints it (issue #10873)
        return rowTypeName(oid.intValue(), context);
      // The one name format_type() and regtype disagree on: blank-padded char without a length is "bpchar".
      if (type == PostgresType.BPCHAR && (arguments.size() < 2 || !(arguments.get(1) instanceof Number typmod)
          || typmod.intValue() < 0))
        return type.typeName;
      // the length of a varchar(n) or a char(n), and the precision and scale of a numeric(p,s), are in the type modifier (fork issues
      // #226 and #872)
      if ((type == PostgresType.TIMESTAMP || type == PostgresType.TIMESTAMPTZ) && arguments.size() > 1
          && arguments.get(1) instanceof Number precision && precision.intValue() >= 0
          && precision.intValue() <= MICROSECONDS)
        return type.sqlName().replace("timestamp", "timestamp(" + precision.intValue() + ")");
      if (arguments.size() > 1 && arguments.get(1) instanceof Number modifier && modifier.intValue() >= TYPMOD_HEADER) {
        final int value = modifier.intValue() - TYPMOD_HEADER;
        if (type == PostgresType.VARCHAR || type == PostgresType.BPCHAR)
          return type.sqlName() + "(" + value + ")";
        if (type == PostgresType.NUMERIC)
          return type.sqlName() + "(" + (value >> 16) + "," + (((value & 0x7ff) ^ 1024) - 1024) + ")";
      }
      return type.sqlName();
    }

    /**
     * {@code regclass}: a relation's OID, and a relation's name, depending on which one it was given.
     * <p>
     * A real {@code regclass} is one value that holds an OID and prints as the name; there is no such value
     * here, so the direction the client wrote decides which half it gets - and in both directions it gets
     * the half it is about to use. A name is what a client casts in order to compare against an OID column
     * ({@code cls.oid = 'Article'::regclass}, which is how the Apache Arrow ADBC driver asks for a table's
     * columns, issue #7180), so text answers the OID. An OID is what a client casts in order to print a
     * relation's name ({@code attrelid::regclass}), so a number answers the name. Digits given as text are
     * an OID spelled out, which is how PostgreSQL reads them too.
     * <p>
     * A name no type carries answers NULL - {@code to_regclass}'s answer, rather than the error the cast
     * raises in PostgreSQL. That matters for the WHERE clause: NULL makes the equality false and the query
     * selects nothing, which is the honest answer to "describe the table that is not there", whereas
     * declining to read the cast would leave the permissive-filter rule describing <b>every</b> table.
     * <p>
     * A statement of the {@code postgresql} language resolves the name of an index too, and its cast ({@code required})
     * fails as PostgreSQL's does, with {@code 42P01}, for a name that neither PostgreSQL's catalog nor the database has.
     */
    private static Object regClass(final List<Object> arguments, final Context context, final boolean required) {
      if (arguments.size() != 1)
        return PostgresCatalogExpression.UNKNOWN;

      final Object value = arguments.get(0);
      if (value == null || value == PostgresCatalogExpression.UNKNOWN)
        return value;

      if (value instanceof Number oid) {
        final long number = oid.longValue();
        if (number == (int) number)
          return relationNamed((int) number, context);
        // an OID is unsigned 32-bit: one above the int range names nothing here, and one above 32 bits is no OID
        return number > 0 && number <= 0xFFFF_FFFFL ? Long.toString(number) : PostgresCatalogExpression.UNKNOWN;
      }

      final String written = PostgresCatalogExpression.asString(value).trim();
      if (isDigits(written))
        try {
          return Integer.valueOf(written);
        } catch (final NumberFormatException e) {
          // PostgreSQL's OID space is unsigned 32-bit, and this one is int. A number too big to be an OID
          // this catalog ever handed out is deliberately read as "no such relation" rather than as an
          // error: oidOf never produces one, so nothing it could name exists.
          return null;
        }

      final String name = unqualify(written);
      // bare or qualified by pg_catalog: a name in another schema is not the catalog's
      final Integer systemCatalog = SYSTEM_CATALOG_OIDS.get(name);
      if (systemCatalog != null && (written.equals(name) || written.toLowerCase(Locale.ENGLISH).equals("pg_catalog." + name)))
        return systemCatalog;
      if (!context.relational) {
        final DocumentType type = context.typeNamed(name);
        return type == null ? null : oidOf(type.getName());
      }
      final String qualified = written.replace("\"", "").toLowerCase(Locale.ENGLISH);
      final String folded = name.toLowerCase(Locale.ENGLISH);
      if (qualified.equals(folded) && !context.searchPathSkips() || qualified.equals(context.schema() + "." + folded)) {
        // a quoted name is itself; one that is not quoted finds a relation in another case too, as the language does
        final boolean quoted = written.indexOf('"') >= 0;
        final DocumentType type = context.typeNamed(name);
        if (type != null && (!quoted || type.getName().equals(name)))
          return oidOf(type.getName());
        for (final PostgresCatalogIndexes.Info index : context.indexes())
          if (quoted ? index.name().equals(name) : index.name().equalsIgnoreCase(name))
            return index.oid();
        for (final Sequence sequence : context.sequences())
          if (quoted ? sequence.name().equals(name) : sequence.name().equalsIgnoreCase(name))
            return sequence.oid();
        for (final Views view : relationalViews(context))
          if (quoted ? view.name().equals(name) : view.name().equalsIgnoreCase(name))
            return oidOf(view.name());
      }
      // a relation of PostgreSQL's own catalog that this one gives no OID
      final boolean ofPostgreSQL = qualified.startsWith("information_schema.") ? RELATIONS.containsKey(qualified)
          : (qualified.equals(folded) || qualified.equals("pg_catalog." + folded)) && RELATIONS.containsKey(folded);
      if (required && !ofPostgreSQL) {
        // the name as PostgreSQL reads it: lower case where it is not quoted
        final String read = written.indexOf('"') >= 0 ? written.replace("\"", "") : written.toLowerCase(Locale.ENGLISH);
        throw PostgreSQLEvaluationException.withHint("42P01", "relation \"" + read + "\" does not exist",
            "List the tables with SELECT table_name FROM information_schema.tables, or write to_regclass('" + read.replace("'", "''")
                + "'), which answers NULL for a relation that does not exist");
      }
      return null;
    }

    /**
     * The name of the relation an OID names: a system catalog of {@link #SYSTEM_CATALOG_OIDS}, or a type or an index. The two cannot
     * collide: every OID this catalog gives a type or an index is at least {@link #FIRST_USER_OID}, as in PostgreSQL.
     */
    private static String relationNamed(final int oid, final Context context) {
      for (final Map.Entry<String, Integer> catalog : SYSTEM_CATALOG_OIDS.entrySet())
        if (catalog.getValue() == oid)
          return catalog.getKey();
      // the OID 0 stands for no object
      if (oid == 0)
        return "-";
      final String table = context.relationNamed(oid);
      final PostgresCatalogIndexes.Info index = table == null ? context.indexWithOid(oid) : null;
      // any other OID that names no relation prints as the number, as in PostgreSQL: NULL would read as "no object"
      if (table == null && index == null)
        return Integer.toUnsignedString(oid);
      final String schema = context.searchPathSkips() ? context.schema() + "." : "";
      // the name of an index is quoted as an identifier needs it, a keyword too
      if (index != null)
        return schema + PostgresCatalogIndexes.quoteIdentifier(index.name());
      return schema.isEmpty() ? table : schema + ObjectText.printed(table);
    }

    /** {@code regnamespace}: the OID of the schema of a name, and the name of an OID, as {@link #regClass} reads either. */
    private static Object regNamespace(final List<Object> arguments, final Context context) {
      if (arguments.size() != 1)
        return PostgresCatalogExpression.UNKNOWN;
      final Object value = arguments.get(0);
      if (value == null || value == PostgresCatalogExpression.UNKNOWN)
        return value;
      if (value instanceof Number oid)
        return switch (oid.intValue()) {
          case SCHEMA_OID -> context.schema();
          case INFORMATION_SCHEMA_OID -> "information_schema";
          case PostgresTypeCatalog.PG_CATALOG_OID -> "pg_catalog";
          default -> Integer.toUnsignedString(oid.intValue());
        };
      final String written = PostgresCatalogExpression.asString(value).trim();
      // the OID 0 and a number, as regclass reads them
      if ("-".equals(written))
        return 0;
      if (isDigits(written))
        try {
          return Integer.valueOf(written);
        } catch (final NumberFormatException e) {
          return null;
        }
      final String name = written.length() > 1 && written.startsWith("\"") && written.endsWith("\"") ?
          written.substring(1, written.length() - 1) : written.toLowerCase(Locale.ENGLISH);
      if ("pg_catalog".equals(name))
        return PostgresTypeCatalog.PG_CATALOG_OID;
      if ("information_schema".equals(name))
        return INFORMATION_SCHEMA_OID;
      if (name.equals(context.schema()))
        return SCHEMA_OID;
      throw new PostgreSQLEvaluationException("3F000", "schema \"" + name + "\" does not exist");
    }

    /**
     * {@code regtype}: the same two directions as {@link #regClass}, over the types this protocol can
     * produce. {@code atttypid::regtype} is how a client prints a column's type; {@code 'int4'::regtype} is
     * how it names one to filter by.
     * <p>
     * A statement of the {@code postgresql} language reads the name of a row type as PostgreSQL does (fork issue #867): the schema
     * of the tables and quotes leave out the SQL spellings of the built-in types, and a name without the schema finds no row type
     * that the {@code search_path} leaves out, which the cast ({@code required}) refuses with {@code 42704}. A connection of another
     * language is refused nothing.
     */
    private static Object regType(final List<Object> arguments, final Context context, final boolean required) {
      if (arguments.size() != 1)
        return PostgresCatalogExpression.UNKNOWN;

      final Object value = arguments.get(0);
      if (value == null || value == PostgresCatalogExpression.UNKNOWN)
        return value;

      if (value instanceof Number oid)
        // a negative one is an OID above the int range, which names no type and prints as the unsigned number
        return oid.intValue() < 0 ? Integer.toUnsignedString(oid.intValue()) : typeNamed(oid.intValue(), context);

      final String written = PostgresCatalogExpression.asString(value).trim();
      if (isDigits(written))
        try {
          return typeNamed(Integer.parseInt(written), context);
        } catch (final NumberFormatException e) {
          return null;
        }

      // the OID 0, as PostgreSQL reads it
      if ("-".equals(written))
        return 0;
      // a connection of another language: a type of the protocol or a type of the schema, and no error
      if (!context.relational) {
        final String name = unqualify(written);
        final PostgresType type = PostgresType.byName(name);
        if (type != null)
          return type.code;
        // the row type of a relation is a type of the same name (issue #10873)
        final DocumentType relation = context.typeNamed(name);
        return relation == null ? null : rowTypeOidOf(relation.getName());
      }

      // a text that is no type name to the parser of the language answers no row: PostgreSQL may still read it
      // read once for a statement, not once for each row it looks at
      final TypeName read = context.typeNames.computeIfAbsent(written, w -> Optional.ofNullable(StatementParser.parseTypeName(w)))
          .orElse(null);
      if (read == null || read.name().size() > 2)
        return null;
      final String schema = read.name().size() == 2 ? read.name().getFirst() : null;
      final String name = read.name().getLast();
      final boolean array = read.arrayDimensions() > 0;
      final boolean ofTables = context.schema().equals(schema);

      // pg_catalog is searched first, and PostgreSQL has pgvector's type in public. The parser gives the catalog's own name for
      // an SQL spelling that is not quoted, so a name is compared as it stands
      final PostgresType type = PostgresType.byName(name);
      if (type != null && type.typeName.equals(name) && (type == PostgresType.VECTOR ?
          ofTables || schema == null && !context.searchPathSkips() :
          schema == null || "pg_catalog".equals(schema)) && !(array && type.isArrayType()))
        return !array ? type.code : type.arrayCode == 0 ? null : (Object) type.arrayCode;

      final boolean quoted = written.indexOf('"') >= 0;
      Integer own = schema == null || ofTables ? ownTypeOid(name, quoted, context) : null;
      // the array type of a type of the tables under its own name (fork issue #952)
      boolean ownIsArray = false;
      if (own == null && name.startsWith("_") && (schema == null || ofTables)) {
        final Integer element = elementOfArrayName(name, quoted, context);
        if (element != null) {
          own = arrayTypeOidOf(element);
          ownIsArray = true;
        }
      }
      // PostgreSQL has no array of an array type
      if (own != null && !(array && ownIsArray) && (ofTables || !context.searchPathSkips()))
        return array ? arrayTypeOidOf(own) : own;
      // as the cast of PostgreSQL, and unlike to_regtype (fork issue #927), also for a type that the search_path leaves out
      if (required && schema != null && !ofTables && !"pg_catalog".equals(schema) && !"information_schema".equals(schema))
        throw new PostgreSQLEvaluationException("3F000", "schema \"" + schema + "\" does not exist");
      // PostgreSQL has no array of an array type
      if (required && (own != null || array && name.startsWith("_") || !mayBeTypeOfPostgreSQL(schema, name)))
        throw new PostgreSQLEvaluationException("42704",
            "type \"" + (schema == null ? name : schema + "." + name) + (array ? "[]" : "") + "\" does not exist");
      return null;
    }

    /**
     * The OID of the row type of the table or view of this name, or of the enum type, {@code null} without one. The row type of a
     * relation is a type of the same name (issue #10873). The exact name comes first; a name that is not quoted then finds the
     * only one that differs in case.
     */
    private static Integer ownTypeOid(final String name, final boolean quoted, final Context context) {
      final DocumentType table = context.typeNamed(name);
      if (table != null && table.getName().equals(name))
        return rowTypeOidOf(name);
      final List<Integer> inAnotherCase = new ArrayList<>(1);
      if (table != null)
        inAnotherCase.add(rowTypeOidOf(table.getName()));
      for (final Views view : relationalViews(context)) {
        if (view.name().equals(name))
          return rowTypeOidOf(name);
        if (view.name().equalsIgnoreCase(name))
          inAnotherCase.add(rowTypeOidOf(view.name()));
      }
      for (final EnumTypes enumType : relationalEnums(context)) {
        if (enumType.name().equals(name))
          return enumTypeOidOf(name);
        if (enumType.name().equalsIgnoreCase(name))
          inAnotherCase.add(enumTypeOidOf(enumType.name()));
      }
      // two tables that differ only in case answer nothing, and so no third type beside them
      if (table == null && context.typesByFoldedName != null && context.typesByFoldedName.containsKey(name.toLowerCase(Locale.ENGLISH)))
        return null;
      return !quoted && inAnotherCase.size() == 1 ? inAnotherCase.getFirst() : null;
    }

    /**
     * The OID of the type of the schema whose array type has {@code name} (fork issue #952), {@code null} without one: the name that
     * {@code pg_type} lists, or for one in another case the name with one underscore ahead of that of the type.
     */
    private static Integer elementOfArrayName(final String name, final boolean quoted, final Context context) {
      final String element = elementsByArrayName(context).get(name);
      return element != null ? ownTypeOid(element, true, context) : ownTypeOid(name.substring(1), quoted, context);
    }

    // built once for a statement (fork issue #993): a cast asks for each row, and to build it reads every type of the schema
    private static Map<String, String> elementsByArrayName(final Context context) {
      if (context.elementsByArrayName == null) {
        final Runnable hook = TEST_ARRAY_NAMES_BUILD;
        if (hook != null)
          hook.run();
        final Set<String> elements = new HashSet<>();
        for (final DocumentType type : sortedTypes(context))
          elements.add(type.getName());
        for (final Views view : relationalViews(context))
          elements.add(view.name());
        for (final EnumTypes type : relationalEnums(context))
          elements.add(type.name());
        final Map<String, String> byArrayName = new HashMap<>();
        ArrayTypeNames.of(elements).forEach((element, arrayName) -> byArrayName.put(arrayName, element));
        context.elementsByArrayName = byArrayName;
      }
      return context.elementsByArrayName;
    }

    /**
     * Whether PostgreSQL may have a type of this name that this catalog has no row for, which is no error. The relations of its
     * catalog have row types, and which names of {@code information_schema} are types is not listed here.
     */
    private static boolean mayBeTypeOfPostgreSQL(final String schema, final String name) {
      if ("information_schema".equals(schema))
        return true;
      // the name of an array type
      final String element = name.startsWith("_") ? name.substring(1) : name;
      // pgvector's, in public: its name without the schema is found above unless the search_path leaves public out
      if ("vector".equals(element) && !name.equals(element))
        return schema == null || "public".equals(schema);
      if (schema != null && !"pg_catalog".equals(schema))
        return false;
      final PostgresType type = PostgresType.byName(element);
      return POSTGRESQL_TYPE_NAMES.contains(element) || element.startsWith("pg_")
          || type != null && type != PostgresType.VECTOR && type.typeName.equals(element);
    }

    /**
     * {@code regproc}: a function, which this catalog holds by its name wherever PostgreSQL holds a {@code regproc} - the four I/O
     * columns of {@code pg_type} (see {@link PostgresTypeCatalog}). So a name written as a literal is that same name, without the
     * {@code pg_catalog} every one of those functions lives in: pgjdbc asks whether a type is an array with
     * {@code typinput = 'pg_catalog.array_in'::regproc}, and read as plain text the qualified literal equalled no input function, so
     * no type was an array (issue #13730). Anything else - an OID, a column that is a name already - is left as it is, which is what
     * the cast did before it was read.
     */
    private static Object regProc(final List<Object> arguments) {
      if (arguments.size() != 1)
        return PostgresCatalogExpression.UNKNOWN;

      final Object value = arguments.get(0);
      if (!(value instanceof String written))
        return value;

      final String name = written.trim();
      final String qualifier = PG_CATALOG_SCHEMA + ".";
      return name.regionMatches(true, 0, qualifier, 0, qualifier.length()) ? name.substring(qualifier.length()) : name;
    }

    /** The name of a relation's row type as {@code format_type} and {@code regtype} print it, or null for an OID that is none. */
    private static String rowTypeName(final int oid, final Context context) {
      String relation = context.rowTypeNamed(oid);
      final boolean array = relation == null;
      if (array)
        relation = context.elementOfArrayTypeNamed(oid);
      if (relation == null)
        return null;
      final String printed = PostgresCatalogIndexes.quoteIdentifier(relation) + (array ? "[]" : "");
      return context.searchPathSkips() ? context.schema() + "." + printed : printed;
    }

    /**
     * The relation name out of what a client wrote inside a {@code regclass} literal: the last component of
     * a qualified name, with the double quotes {@code PQescapeIdentifier} wraps it in taken off. An unquoted
     * name is left as written rather than folded to lower case, because the fold is undone by
     * {@link Context#typeNamed} anyway and the verbatim spelling is the one that can match exactly.
     */
    private static String typeNamed(final int oid, final Context context) {
      final PostgresType type = PostgresType.byCode(oid);
      return type == null ? rowTypeName(oid, context) : type.sqlName();
    }

    private static String unqualify(final String written) {
      final StringBuilder current = new StringBuilder(written.length());
      boolean quoted = false;

      for (int i = 0; i < written.length(); i++) {
        final char c = written.charAt(i);
        if (c == '"') {
          // "" inside a quoted identifier is one literal quote.
          if (quoted && i + 1 < written.length() && written.charAt(i + 1) == '"') {
            current.append('"');
            ++i;
          } else
            quoted = !quoted;
        } else if (c == '.' && !quoted)
          // A new component starts here, so everything read so far was the schema qualification.
          current.setLength(0);
        else
          current.append(c);
      }

      return current.toString();
    }

    private static boolean isDigits(final String text) {
      if (text.isEmpty())
        return false;
      for (int i = 0; i < text.length(); i++)
        if (text.charAt(i) < '0' || text.charAt(i) > '9')
          return false;
      return true;
    }
  }
}

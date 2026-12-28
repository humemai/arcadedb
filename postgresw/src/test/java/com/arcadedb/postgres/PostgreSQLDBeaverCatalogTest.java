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

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The statements that DBeaver sends when it connects to a PostgreSQL server and when it opens the schema browser and the entity
 * diagram (fork issue #141), replayed on PostgreSQL 18 and on the {@code postgresql} language. The texts are those of the
 * PostgreSQL plugin of DBeaver (commit {@code 9bbe6c4cce}, {@code PostgreDataSource}, {@code PostgreDatabase},
 * {@code PostgreSchema}, {@code PostgreTable*}, {@code PostgreDataTypeCache}, {@code PostgreExecutionContext}), with the
 * parameters that the plugin binds: the name of the database, and the oids of the schema and of a table, each read from the
 * server it is bound to, as DBeaver reads them.
 * <p>
 * What has to hold: a statement that PostgreSQL runs runs on the language, and the columns that DBeaver reads by name are in its
 * answer when they are in the answer of PostgreSQL. For the statements of the schema browser the number of rows has to be equal
 * too. The oids themselves differ between the servers and are not compared.
 */
class PostgreSQLDBeaverCatalogTest extends PostgreSQLSideBySideTestBase {

  enum Bind {
    NONE, DATABASE, SCHEMA, SCHEMA_NAME, TABLE, TABLE_TWICE
  }

  /**
   * @param rows   the number of rows has to be equal (the statement is about the tables of the test)
   * @param read   the columns that DBeaver reads by name from the answer
   */
  record Query(String id, String sql, Bind bind, boolean rows, List<String> read) {
  }

  private static Query q(final String id, final String sql, final Bind bind, final boolean rows, final String... read) {
    return new Query(id, sql, bind, rows, List.of(read));
  }

  private static final String TYPE_BASE = "SELECT t.oid,t.*,c.relkind,format_type(nullif(t.typbasetype, 0), t.typtypmod) as base_type_name, d.description\n"
      + "FROM pg_catalog.pg_type t\n";

  private static final List<String> TYPE_COLUMNS = List.of("oid", "typname", "typnamespace", "typowner", "typlen", "typbyval",
      "typtype", "typcategory", "typispreferred", "typdelim", "typrelid", "typelem", "typarray", "typinput", "typoutput",
      "typreceive", "typsend", "typmodin", "typmodout", "typanalyze", "typalign", "typstorage", "typnotnull", "typbasetype",
      "typtypmod", "typndims", "typcollation", "typdefault", "relkind", "base_type_name", "description");

  /** At connect: what the plugin runs to open the connection, read the database, the data types, and the server objects. */
  static final List<Query> CONNECT = List.of(//
      q("connect-01", "SELECT version()", Bind.NONE, true),//
      q("connect-02", "SELECT current_schema(),session_user", Bind.NONE, true),//
      q("connect-03", "SELECT current_database()", Bind.NONE, true),//
      q("connect-04", "SELECT db.oid,db.* FROM pg_catalog.pg_database db WHERE datname=?", Bind.DATABASE, true, "oid", "datname",
          "datdba", "encoding", "datcollate", "datctype", "datistemplate", "datallowconn", "datconnlimit", "dattablespace"),//
      q("connect-05", "SELECT db.oid,db.* FROM pg_catalog.pg_database db WHERE 1 = 1 AND datallowconn AND NOT datistemplate OR db.datname =?\n"
          + "ORDER BY db.datname", Bind.DATABASE, false, "oid", "datname", "datdba", "encoding", "datallowconn", "datistemplate"),//
      q("connect-06", "select description from pg_shdescription join pg_database on objoid = pg_database.oid where datname = ?",
          Bind.DATABASE, true),//
      q("connect-07", TYPE_BASE + "LEFT OUTER JOIN pg_catalog.pg_type et ON et.oid=t.typelem\n"
          + "LEFT OUTER JOIN pg_catalog.pg_class c ON c.oid=t.typrelid\nLEFT OUTER JOIN pg_catalog.pg_description d ON t.oid=d.objoid\n"
          + "WHERE t.typname IS NOT NULL\nAND (c.relkind IS NULL OR c.relkind = 'c') AND (et.typcategory IS NULL OR et.typcategory <> 'C')",
          Bind.NONE, false, TYPE_COLUMNS.toArray(new String[0])),//
      q("connect-08", "SELECT n.oid,n.*,d.description FROM pg_catalog.pg_namespace n\n"
          + "LEFT OUTER JOIN pg_catalog.pg_description d ON d.objoid=n.oid AND d.objsubid=0 AND d.classoid='pg_namespace'::regclass\n"
          + " ORDER BY nspname", Bind.NONE, false, "oid", "nspname", "nspowner", "nspacl", "description"),//
      q("connect-09", "SELECT a.oid,a.*,pd.description FROM pg_catalog.pg_roles a \n"
          + "left join pg_catalog.pg_shdescription pd on a.oid = pd.objoid\nORDER BY a.rolname", Bind.NONE, false, "oid", "rolname",
          "rolsuper", "rolinherit", "rolcreaterole", "rolcreatedb", "rolcanlogin", "rolreplication", "rolconnlimit", "rolvaliduntil",
          "rolbypassrls", "description"),//
      q("connect-10", "SELECT am.oid,am.* FROM pg_catalog.pg_am am \nORDER BY am.oid", Bind.NONE, false, "oid", "amname", "amhandler"),//
      q("connect-11", "SELECT c.contoencoding as encid,pg_catalog.pg_encoding_to_char(c.contoencoding) as encname\n"
          + "FROM pg_catalog.pg_conversion c\nGROUP BY c.contoencoding\nORDER BY 2", Bind.NONE, false, "encid", "encname"),//
      q("connect-12", "SELECT c.oid,c.* FROM pg_catalog.pg_collation c \nORDER BY c.oid", Bind.NONE, false, "oid", "collname"),//
      q("connect-13", "SELECT l.oid,l.* FROM pg_catalog.pg_language l \nORDER BY l.oid", Bind.NONE, false, "oid", "lanname"),//
      q("connect-14", "SELECT t.oid,t.*,pg_tablespace_location(t.oid) loc\nFROM pg_catalog.pg_tablespace t \nORDER BY t.oid", Bind.NONE,
          false, "oid", "spcname", "spcowner", "spcacl", "loc"),//
      q("connect-15", "SELECT name,default_version,installed_version,comment FROM pg_catalog.pg_available_extensions ORDER BY name",
          Bind.NONE, false, "name", "default_version", "installed_version", "comment"),//
      q("connect-16", "SELECT e.oid, n.nspname as schema_name, e.* FROM pg_catalog.pg_extension e join pg_namespace n on n.oid =e.extnamespace"
          + " ORDER BY e.oid", Bind.NONE, false, "oid", "extname", "extversion", "schema_name"),//
      q("connect-17", "SELECT pet.*, d.description FROM pg_catalog.pg_event_trigger pet\n"
          + "LEFT OUTER JOIN pg_catalog.pg_description d ON pet.\"oid\" = d.objoid", Bind.NONE, true),//
      q("connect-18", "SELECT p.*, pg_catalog.obj_description(p.oid, 'pg_publication') AS description FROM pg_catalog.pg_publication p"
          + " ORDER BY p.pubname", Bind.NONE, true),//
      q("connect-19", "select * from pg_catalog.pg_settings", Bind.NONE, false, "name", "setting"));

  /** The schema browser: the tables, their columns, the keys, the indexes and the sizes, of the schema {@code public}. */
  static final List<Query> BROWSE = List.of(//
      q("browse-01", "SELECT c.oid,c.*,d.description,pg_catalog.pg_get_expr(c.relpartbound, c.oid) as partition_expr,"
          + "  pg_catalog.pg_get_partkeydef(c.oid) as partition_key \nFROM pg_catalog.pg_class c\n"
          + "LEFT OUTER JOIN pg_catalog.pg_description d ON d.objoid=c.oid AND d.objsubid=0 AND d.classoid='pg_class'::regclass\n"
          + "WHERE c.relnamespace=? AND c.relkind not in ('i','I','c')", Bind.SCHEMA, true, "oid", "relname", "relnamespace",
          "relkind", "relowner", "relacl", "reloptions", "relpersistence", "relispartition", "reltuples", "relhasoids",
          "relhassubclass", "relrowsecurity", "reltablespace", "reltype", "description", "partition_expr", "partition_key"),//
      q("browse-02", "SELECT c.relname,a.*,pg_catalog.pg_get_expr(ad.adbin, ad.adrelid, true) as def_value,dsc.description,dep.objid\n"
          + "FROM pg_catalog.pg_attribute a\nINNER JOIN pg_catalog.pg_class c ON (a.attrelid=c.oid)\n"
          + "LEFT OUTER JOIN pg_catalog.pg_attrdef ad ON (a.attrelid=ad.adrelid AND a.attnum = ad.adnum)\n"
          + "LEFT OUTER JOIN pg_catalog.pg_description dsc ON (c.oid=dsc.objoid AND a.attnum = dsc.objsubid)\n"
          + "LEFT OUTER JOIN pg_depend dep on dep.refobjid = a.attrelid AND dep.deptype = 'i' and dep.refobjsubid = a.attnum"
          + " and dep.classid = dep.refclassid\nWHERE NOT a.attisdropped AND c.relkind not in ('i','I','c') AND c.relnamespace=?\n"
          + "ORDER BY a.attnum", Bind.SCHEMA, false, "relname", "attname", "attnum", "atttypid", "atttypmod", "attnotnull",
          "attndims", "attstorage", "attcollation", "attgenerated", "attidentity", "attislocal", "attinhcount", "attacl",
          "attfdwoptions", "def_value", "description", "objid"),//
      q("browse-03", "SELECT c.oid,c.*,t.relname as tabrelname,rt.relnamespace as refnamespace,d.description,"
          + " case when c.contype='c' then \"substring\"(pg_get_constraintdef(c.oid), 7) else null end consrc_copy\n"
          + "FROM pg_catalog.pg_constraint c\nINNER JOIN pg_catalog.pg_class t ON t.oid=c.conrelid\n"
          + "LEFT OUTER JOIN pg_catalog.pg_class rt ON rt.oid=c.confrelid\n"
          + "LEFT OUTER JOIN pg_catalog.pg_description d ON d.objoid=c.oid AND d.objsubid=0 AND d.classoid='pg_constraint'::regclass\n"
          + "WHERE t.relnamespace=?\nORDER BY c.oid", Bind.SCHEMA, true, "oid", "conname", "contype", "conrelid", "conkey",
          "confkey", "confrelid", "confupdtype", "confdeltype", "confmatchtype", "condeferrable", "condeferred", "conindid",
          "conislocal", "tabrelname", "refnamespace", "description", "consrc_copy"),//
      q("browse-04", "SELECT i.*,i.indkey as keys,c.relname,c.relnamespace,c.relam,c.reltablespace,tc.relname as tabrelname,dsc.description,"
          + "pg_catalog.pg_get_expr(i.indpred, i.indrelid) as pred_expr,pg_catalog.pg_get_expr(i.indexprs, i.indrelid, true) as expr,"
          + "pg_catalog.pg_relation_size(i.indexrelid) as index_rel_size,pg_catalog.pg_stat_get_numscans(i.indexrelid) as index_num_scans\n"
          + "FROM pg_catalog.pg_index i\nINNER JOIN pg_catalog.pg_class c ON c.oid=i.indexrelid\n"
          + "INNER JOIN pg_catalog.pg_class tc ON tc.oid=i.indrelid\nLEFT OUTER JOIN pg_catalog.pg_description dsc ON i.indexrelid=dsc.objoid\n"
          + "WHERE  c.relnamespace=? ORDER BY tabrelname, c.relname", Bind.SCHEMA, true, "indexrelid", "indrelid", "indisunique",
          "indisprimary", "indisexclusion", "indimmediate", "indisclustered", "indisvalid", "indcheckxmin", "indisready", "indkey",
          "keys", "indclass", "indoption", "relname", "relnamespace", "relam", "reltablespace", "tabrelname", "pred_expr", "expr",
          "index_rel_size", "index_num_scans", "description"),//
      q("browse-05", "select pg_catalog.pg_total_relation_size(?) as total_rel_size,pg_catalog.pg_relation_size(?) as rel_size",
          Bind.TABLE_TWICE, true, "total_rel_size", "rel_size"),//
      q("browse-06", "SELECT i.*,c.relnamespace,c.relname FROM pg_catalog.pg_inherits i,pg_catalog.pg_class c"
          + " WHERE i.inhparent=? AND c.oid=i.inhrelid ORDER BY i.inhrelid", Bind.TABLE, true),//
      q("browse-07", "SELECT i.*,c.relnamespace FROM pg_catalog.pg_inherits i,pg_catalog.pg_class c WHERE i.inhrelid=?"
          + " AND c.oid=i.inhparent ORDER BY i.inhseqno", Bind.TABLE, true),//
      q("browse-08", "SELECT DISTINCT connamespace FROM pg_catalog.pg_constraint WHERE confrelid=?", Bind.TABLE, true),//
      q("browse-09", "select * from pg_catalog.pg_policies where schemaname='public' and tablename='person'", Bind.NONE, true),//
      q("browse-10", "SELECT x.oid,x.*,p.pronamespace as func_schema_id,d.description\nFROM pg_catalog.pg_trigger x\n"
          + "LEFT OUTER JOIN pg_catalog.pg_proc p ON p.oid=x.tgfoid \nLEFT OUTER JOIN pg_catalog.pg_description d ON d.objoid=x.oid"
          + " AND d.objsubid=0 \nWHERE x.tgrelid = ?", Bind.TABLE, false),//
      q("browse-11", "SELECT r.oid,r.*, pg_get_ruledef(r.oid) AS definition\nFROM pg_rewrite r\nWHERE r.ev_class=?", Bind.TABLE, true),//
      q("browse-12", "SELECT * FROM pg_catalog.pg_default_acl WHERE defaclnamespace = ?", Bind.SCHEMA, true),//
      q("browse-13", "SELECT t.oid,t.*,c.relkind,format_type(nullif(t.typbasetype, 0), t.typtypmod) as base_type_name FROM pg_catalog.pg_type t\n"
          + "LEFT OUTER JOIN pg_class c ON c.oid=t.typrelid\nLEFT OUTER JOIN pg_catalog.pg_description d ON t.oid=d.objoid\n"
          + "WHERE t.oid=20 ", Bind.NONE, true, TYPE_COLUMNS.subList(0, 27).toArray(new String[0])),//
      q("browse-14", "SELECT definition FROM PG_CATALOG.PG_VIEWS WHERE SchemaName='public' and ViewName='person_names'", Bind.NONE, true,
          "definition"),//
      // PostgreMetaModel.prepareSequencesLoadStatement, bound to the name of the schema
      q("browse-15", "SELECT sequence_name FROM information_schema.sequences WHERE sequence_schema=?", Bind.SCHEMA_NAME, true,
          "sequence_name"),//
      q("browse-16", "SELECT trigger_name,event_manipulation,action_order,action_condition,action_statement,action_orientation"
          + " FROM information_schema.triggers WHERE event_object_schema='public'", Bind.NONE, true));

  /**
   * Statements that the language refuses with 0A000 on purpose until their relation is modelled: {@code pg_conversion} holds
   * PostgreSQL's 41 conversions, which this server has not; DBeaver reads it for the encodings list only. The list may only shrink.
   */
  private static final Set<String> KNOWN_REFUSED = Set.of("connect-11");

  private record Outcome(String error, List<String> columns, int rows) {
  }

  private static Outcome run(final Connection connection, final Query query, final long database, final long schema, final long table,
      final String name) {
    try (final PreparedStatement statement = connection.prepareStatement(query.sql())) {
      switch (query.bind()) {
      case DATABASE -> statement.setString(1, name);
      case SCHEMA -> statement.setLong(1, schema);
      case SCHEMA_NAME -> statement.setString(1, "public");
      case TABLE -> statement.setLong(1, table);
      case TABLE_TWICE -> {
        statement.setLong(1, table);
        statement.setLong(2, table);
      }
      default -> {
      }
      }
      try (final ResultSet rows = statement.executeQuery()) {
        final ResultSetMetaData meta = rows.getMetaData();
        final List<String> columns = new ArrayList<>();
        for (int i = 1; i <= meta.getColumnCount(); i++)
          columns.add(meta.getColumnLabel(i).toLowerCase(Locale.ROOT));
        int count = 0;
        while (rows.next())
          count++;
        return new Outcome(null, columns, count);
      }
    } catch (final SQLException e) {
      return new Outcome(e.getSQLState() + " " + e.getMessage(), List.of(), 0);
    }
  }

  private static long oid(final Connection connection, final String sql) throws SQLException {
    try (final java.sql.Statement run = connection.createStatement(); final ResultSet rows = run.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : -1;
    }
  }

  @Test
  void dbeaverConnectsAndBrowsesTheSchema() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : List.of(//
            "CREATE TABLE company (id bigint PRIMARY KEY, name text NOT NULL, city varchar(40))",//
            "CREATE TABLE person (id bigint PRIMARY KEY, name text NOT NULL, age integer, email text UNIQUE)",//
            "CREATE TABLE works_at (person_id bigint NOT NULL REFERENCES person (id), company_id bigint NOT NULL REFERENCES company (id),"
                + " since integer, PRIMARY KEY (person_id, company_id))",//
            "CREATE TABLE orders (id bigint PRIMARY KEY, buyer bigint REFERENCES person (id), total numeric(10,2) DEFAULT 0)",//
            "CREATE INDEX orders_buyer_idx ON orders (buyer)",//
            "CREATE VIEW person_names AS SELECT id, name FROM person"))
          both(postgres, arcade, statement);
        assertThat(failures).as("setup: " + String.join("\n", failures)).isEmpty();

        final List<String> problems = new ArrayList<>();
        final List<String> report = new ArrayList<>();
        {
          for (final Query query : concat(CONNECT, BROWSE)) {
            final String database = "x";
            final long pgSchema = oid(postgres, "SELECT oid FROM pg_namespace WHERE nspname = 'public'");
            final long adSchema = oid(arcade, "SELECT oid FROM pg_namespace WHERE nspname = 'public'");
            final long pgTable = oid(postgres, "SELECT oid FROM pg_class WHERE relname = 'person' AND relnamespace = " + pgSchema);
            final long adTable = oid(arcade, "SELECT oid FROM pg_class WHERE relname = 'person' AND relnamespace = " + adSchema);
            final String pgName = postgres.getCatalog();
            final String adName = arcade.getCatalog();
            final Outcome expected = run(postgres, query, 0, pgSchema, pgTable, pgName);
            final Outcome actual = run(arcade, query, 0, adSchema, adTable, adName);
            report.add(query.id() + " postgres: " + (expected.error() != null ? expected.error() : expected.columns().size() + " columns, "
                + expected.rows() + " rows") + " | arcade: " + (actual.error() != null ? actual.error()
                : actual.columns().size() + " columns, " + actual.rows() + " rows"));
            if (expected.error() != null) {
              if (actual.error() == null)
                problems.add(query.id() + ": PostgreSQL fails (" + expected.error() + ") and the language answers");
              continue;
            }
            if (actual.error() != null && KNOWN_REFUSED.contains(query.id())) {
              if (!actual.error().startsWith("0A000"))
                problems.add(query.id() + ": a known refusal answers " + actual.error());
              continue;
            }
            if (KNOWN_REFUSED.contains(query.id()))
              problems.add(query.id() + " no longer fails: take it off KNOWN_REFUSED");
            if (actual.error() != null) {
              problems.add(query.id() + ": the language fails: " + actual.error() + "\n    " + query.sql().replace("\n", " "));
              continue;
            }
            final Set<String> missing = new LinkedHashSet<>();
            for (final String column : query.read())
              if (expected.columns().contains(column) && !actual.columns().contains(column))
                missing.add(column);
            if (!missing.isEmpty())
              problems.add(query.id() + ": columns that DBeaver reads are missing: " + missing + " (the language has "
                  + actual.columns() + ")");
            if (query.rows() && expected.rows() != actual.rows())
              problems.add(query.id() + ": " + expected.rows() + " rows on PostgreSQL, " + actual.rows() + " on the language");
          }
        }
        System.out.println("DBeaver replay:\n" + String.join("\n", report));
        assertThat(problems).as(String.join("\n", problems)).isEmpty();
      }
    }
  }

  private static List<Query> concat(final List<Query> a, final List<Query> b) {
    final List<Query> out = new ArrayList<>(a);
    out.addAll(b);
    return out;
  }
}

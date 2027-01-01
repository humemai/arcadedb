package com.arcadedb.integration.exporter;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.utility.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;

import static org.assertj.core.api.Assertions.assertThat;

/** The relationships of foreign keys are made again from the rows of an import, not copied (fork issue #1137). */
class ForeignKeyRelationshipRoundTripTest {
  private static final String SOURCE_PATH = "target/databases/fk-relationship-source";
  private static final String TARGET_PATH = "target/databases/fk-relationship-target";
  private static final String FILE        = "fk-relationship.jsonl.tgz";

  @BeforeEach
  @AfterEach
  void clean() {
    FileUtils.deleteRecursively(new File(SOURCE_PATH));
    FileUtils.deleteRecursively(new File(TARGET_PATH));
    new File("exports/" + FILE).delete();
  }

  @Test
  void anImportHasEveryRelationshipOnce() {
    try (final Database source = new DatabaseFactory(SOURCE_PATH).create()) {
      source.transaction(() -> {
        source.command("postgresql", "CREATE TABLE person (id int PRIMARY KEY)");
        source.command("postgresql", "CREATE TABLE orders (id int PRIMARY KEY, person_id int REFERENCES person)");
        source.command("postgresql", "INSERT INTO person VALUES (1), (2)");
        source.command("postgresql", "INSERT INTO orders VALUES (10, 1), (11, 2), (12, NULL)");
      });
      source.command("sql", "EXPORT DATABASE file://" + FILE + " WITH overwrite = true");
    }

    try (final Database target = new DatabaseFactory(TARGET_PATH).create()) {
      target.command("sql", "IMPORT DATABASE file://" + new File("exports/" + FILE).getAbsolutePath());
      assertThat(links(target)).isEqualTo(2);
      target.transaction(() -> target.command("postgresql", "UPDATE orders SET person_id = 2 WHERE id = 10"));
      assertThat(links(target)).isEqualTo(2);
    }
  }

  private static long links(final Database database) {
    try (final ResultSet result = database.query("opencypher",
        "MATCH (o:orders)-[:person_id]->(p:person) WHERE o.person_id = p.id RETURN count(*) AS c")) {
      return result.next().<Number>getProperty("c").longValue();
    }
  }
}

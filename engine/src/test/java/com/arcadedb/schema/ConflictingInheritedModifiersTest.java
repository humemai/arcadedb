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
package com.arcadedb.schema;

import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.LocalDatabase;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.exception.CommandSQLParsingException;
import com.arcadedb.exception.SchemaException;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The declarations of one property in the lineage of a type carry one type modifier (fork issue #642). */
class ConflictingInheritedModifiersTest extends TestHelper {

  @Test
  void createTypeExtendsRefusesTwoPrecisions() {
    declare("A", "price", "DECIMAL", "3,2");
    declare("B", "price", "DECIMAL", "3,0");

    assertThatThrownBy(() -> sql("CREATE DOCUMENT TYPE C EXTENDS A, B")).isInstanceOf(SchemaException.class)
        .hasMessageContaining("'B'").hasMessageContaining("'A'").hasMessageContaining("'price'");
    assertThat(database.getSchema().existsType("C")).isFalse();
    assertThatThrownBy(() -> database.getSchema().buildDocumentType().withName("C")
        .withSuperType("A").withSuperType("B").create()).isInstanceOf(SchemaException.class);
    assertThat(database.getSchema().existsType("C")).isFalse();
  }

  @Test
  void addSuperTypeRefusesTwoLengths() {
    declare("A", "name", "STRING", "5");
    declare("B", "name", "STRING", "3");
    sql("CREATE DOCUMENT TYPE C EXTENDS A");

    assertThatThrownBy(() -> sql("ALTER TYPE C SUPERTYPE +B")).isInstanceOf(SchemaException.class)
        .hasMessageContaining("'B'").hasMessageContaining("'A'").hasMessageContaining("'name'");
    assertThat(database.getSchema().getType("C").getSuperTypes()).hasSize(1);
  }

  @Test
  void aDeclarationWithoutAModifierAgreesWithAnyOther() {
    declare("A", "price", "DECIMAL", "3,2");
    declare("B", "price", "DECIMAL", null);
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");

    saveTwice("C", "9.99");
  }

  @Test
  void aPropertyMadeOnASuperTypeTakesOnlyTheSameModifier() {
    declare("A", "price", "DECIMAL", "3,2");
    sql("CREATE DOCUMENT TYPE B");
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");

    sql("CREATE PROPERTY B.price DECIMAL");
    assertThatThrownBy(() -> sql("ALTER PROPERTY B.price CUSTOM arcadedb_typeModifier = '3,0'")).isInstanceOf(SchemaException.class)
        .hasMessageContaining("'A'").hasMessageContaining("B.price");
    sql("ALTER PROPERTY B.price CUSTOM arcadedb_typeModifier = '3,2'");
    saveTwice("C", "9.99");
  }

  @Test
  void aChangeToAnotherModifierIsRefused() {
    declare("A", "name", "STRING", null);
    declare("B", "name", "STRING", null);
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");

    sql("ALTER PROPERTY A.name CUSTOM arcadedb_typeModifier = '3'");
    assertThatThrownBy(() -> sql("ALTER PROPERTY B.name CUSTOM arcadedb_typeModifier = '5'")).isInstanceOf(SchemaException.class)
        .hasMessageContaining("'A'").hasMessageContaining("B.name");
    assertThat(modifier("B", "name")).isNull();
  }

  @Test
  void renameOntoAnotherModifierIsRefused() {
    declare("A", "price", "DECIMAL", "3,2");
    declare("B", "cost", "DECIMAL", "3,0");
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");

    assertThatThrownBy(() -> database.getSchema().getType("B").renameProperty("cost", "price")).isInstanceOf(SchemaException.class);
    assertThat(database.getSchema().getType("B").existsProperty("cost")).isTrue();
  }

  @Test
  void equalModifiersAndADiamondAreAllowed() {
    declare("Top", "price", "DECIMAL", "3,2");
    sql("CREATE DOCUMENT TYPE L EXTENDS Top");
    sql("CREATE DOCUMENT TYPE R EXTENDS Top");
    sql("CREATE DOCUMENT TYPE Bottom EXTENDS L, R");
    declare("Other", "price", "DECIMAL", "3, 2");
    sql("ALTER TYPE Bottom SUPERTYPE +Other");

    saveTwice("Bottom", "9.99");
  }

  @Test
  void aDatabaseThatHoldsTwoModifiersOpensAndCanBeRepaired() throws IOException {
    declare("A", "price", "DECIMAL", "3,2");
    declare("B", "price", "DECIMAL", "3,2");
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");

    reopenWithTwoModifiers();

    assertThat(database.getSchema().getType("C").getSuperTypes()).hasSize(2);
    assertThat(List.of(modifier("A"), modifier("B"))).containsExactlyInAnyOrder("3,2", "3,0");
    final String narrow = modifier("A").equals("3,0") ? "A" : "B";
    sql("ALTER PROPERTY " + narrow + ".price CUSTOM arcadedb_typeModifier = null");
    sql("ALTER PROPERTY " + narrow + ".price CUSTOM arcadedb_typeModifier = '3,2'");
    database.transaction(() -> database.newDocument("C").set("price", new BigDecimal("9.99")).save());
  }

  @Test
  void aRefusedChangeOfAPropertyTypePutsThePropertyBack() throws IOException {
    sql("CREATE VERTEX TYPE A");
    sql("CREATE VERTEX TYPE B");
    for (final String type : List.of("A", "B")) {
      sql("CREATE PROPERTY " + type + ".price DECIMAL");
      sql("ALTER PROPERTY " + type + ".price CUSTOM arcadedb_typeModifier = '3,2'");
    }
    sql("CREATE VERTEX TYPE C EXTENDS A, B");
    reopenWithTwoModifiers();
    final String type = modifier("A").equals("3,0") ? "A" : "B";

    assertThatThrownBy(() -> database.command("opencypher", "CREATE CONSTRAINT FOR (n:" + type + ") REQUIRE n.price IS :: INTEGER"))
        .isInstanceOf(Exception.class);

    assertThat(database.getSchema().getType(type).getProperty("price").getType()).isEqualTo(Type.DECIMAL);
    assertThat(modifier(type)).isEqualTo("3,0");
  }

  @Test
  void aRefusedAlterTypeGivesBackTheSuperTypeItRemoved() throws IOException {
    declare("A", "price", "DECIMAL", "3,2");
    declare("B", "price", "DECIMAL", "3,2");
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");
    reopenWithTwoModifiers();

    assertThatThrownBy(() -> sql("ALTER TYPE C SUPERTYPE -B, BUCKETSELECTIONSTRATEGY `partitioned('nosuchproperty')`"))
        .isInstanceOf(CommandSQLParsingException.class);

    assertThat(database.getSchema().getType("C").getSuperTypes()).extracting(DocumentType::getName).containsExactly("A", "B");
  }

  @Test
  void aRefusedModifierLeavesTheOtherCustomValuesOfTheCall() {
    declare("A", "name", "STRING", "3");
    declare("B", "name", "STRING", "3");
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");
    final LocalProperty property = (LocalProperty) database.getSchema().getType("A").getProperty("name");

    final Map<String, Object> values = new LinkedHashMap<>();
    values.put(TypeModifier.CUSTOM_KEY, "5");
    values.put("description", "x");
    final List<String> refused = new ArrayList<>();
    property.setCustomValues(values, (key, e) -> refused.add(key));

    assertThat(refused).containsExactly(TypeModifier.CUSTOM_KEY);
    assertThat(property.getCustomValue("description")).isEqualTo("x");
    assertThat(property.getCustomValue(TypeModifier.CUSTOM_KEY)).isEqualTo("3");
  }

  /** A database that limits the schema document admits what is set, not the modifier that is refused. */
  @Test
  void aRefusedModifierTakesNoRoomInTheSchemaDocument() {
    declare("A", "name", "STRING", "3");
    declare("B", "name", "STRING", "3");
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");
    final LocalProperty first = (LocalProperty) database.getSchema().getType("B").getProperty("name");
    final LocalProperty property = (LocalProperty) database.getSchema().getType("A").getProperty("name");

    final LocalDatabase local = (LocalDatabase) database;
    final DatabaseInternal previous = local.getWrappedDatabaseInstance();
    final long[] room = { Long.MAX_VALUE };
    final long[] asked = new long[1];
    local.setWrappedDatabaseInstance((DatabaseInternal) Proxy.newProxyInstance(DatabaseInternal.class.getClassLoader(),
        new Class<?>[] { DatabaseInternal.class }, (proxy, method, args) -> {
          if ("limitsSchemaDocumentSize".equals(method.getName()))
            return true;
          if ("refuseSchemaDocumentSize".equals(method.getName())) {
            asked[0] = Math.max(asked[0], (long) args[1]);
            return (long) args[1] > room[0] ? "no room" : null;
          }
          try {
            return method.invoke(local, args);
          } catch (final InvocationTargetException e) {
            throw e.getCause();
          }
        }));
    try {
      first.setCustomValues(Map.of("description", "x"), null);
      room[0] = asked[0];

      final Map<String, Object> values = new LinkedHashMap<>();
      values.put(TypeModifier.CUSTOM_KEY, "500000");
      values.put("description", "x");
      final List<String> refused = new ArrayList<>();
      property.setCustomValues(values, (key, e) -> refused.add(key));

      assertThat(refused).containsExactly(TypeModifier.CUSTOM_KEY);
      assertThat(property.getCustomValue("description")).isEqualTo("x");
    } finally {
      local.setWrappedDatabaseInstance(previous);
    }
  }

  /** The conflict is what is told, also when there is no room for the modifier that is refused. */
  @Test
  void aSingleRefusedModifierIsToldAsAConflictWithoutRoomInTheSchemaDocument() {
    declare("A", "name", "STRING", "3");
    declare("B", "name", "STRING", "3");
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");

    final LocalDatabase local = (LocalDatabase) database;
    final DatabaseInternal previous = local.getWrappedDatabaseInstance();
    local.setWrappedDatabaseInstance((DatabaseInternal) Proxy.newProxyInstance(DatabaseInternal.class.getClassLoader(),
        new Class<?>[] { DatabaseInternal.class }, (proxy, method, args) -> {
          if ("limitsSchemaDocumentSize".equals(method.getName()))
            return true;
          if ("refuseSchemaDocumentSize".equals(method.getName()))
            return (long) args[1] > 0 ? "no room" : null;
          try {
            return method.invoke(local, args);
          } catch (final InvocationTargetException e) {
            throw e.getCause();
          }
        }));
    try {
      assertThatThrownBy(() -> sql("ALTER PROPERTY A.name CUSTOM " + TypeModifier.CUSTOM_KEY + " = '500000'"))
          .hasStackTraceContaining("Cannot give the property 'A.name'").hasStackTraceContaining("type 'B' declares it");
    } finally {
      local.setWrappedDatabaseInstance(previous);
    }
  }

  @Test
  void anUnchangedModifierIsNotAskedAbout() throws IOException {
    declare("A", "price", "DECIMAL", "3,2");
    declare("B", "price", "DECIMAL", "3,2");
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");
    reopenWithTwoModifiers();
    final LocalProperty property = (LocalProperty) database.getSchema().getType("A").getProperty("price");

    final Map<String, Object> values = new LinkedHashMap<>();
    values.put(TypeModifier.CUSTOM_KEY, modifier("A"));
    values.put("description", "x");
    property.setCustomValues(values, null);

    assertThat(property.getCustomValue("description")).isEqualTo("x");
  }

  private void saveTwice(final String type, final String price) {
    database.transaction(() -> database.newDocument(type).set("price", new BigDecimal(price)).save());
    database.transaction(() -> {
      final MutableDocument saved = database.iterateType(type, false).next().asDocument().modify();
      assertThat(saved.getDecimal("price")).isEqualByComparingTo(price);
      saved.set("other", 1).save();
    });
  }

  /** Two modifiers {@code 3,2} become {@code 3,2} and {@code 3,0}, as a database written before the check can hold them. */
  private void reopenWithTwoModifiers() throws IOException {
    final String path = database.getDatabasePath();
    database.close();
    final File file = new File(path, LocalSchema.SCHEMA_FILE_NAME);
    final String json = Files.readString(file.toPath(), StandardCharsets.UTF_8);
    final int at = json.lastIndexOf("\"3,2\"");
    Files.writeString(file.toPath(), json.substring(0, at) + "\"3,0\"" + json.substring(at + 5), StandardCharsets.UTF_8);
    database = factory.open();
  }

  @Test
  void aHandlerThatThrowsForARefusedModifierIsAskedOnce() {
    declare("A", "name", "STRING", "3");
    declare("B", "name", "STRING", "3");
    sql("CREATE DOCUMENT TYPE C EXTENDS A, B");
    final LocalProperty property = (LocalProperty) database.getSchema().getType("A").getProperty("name");

    final Map<String, Object> values = new LinkedHashMap<>();
    values.put("description", "x");
    values.put(TypeModifier.CUSTOM_KEY, "5");
    final List<String> refused = new ArrayList<>();
    assertThatThrownBy(() -> property.setCustomValues(values, (key, e) -> {
      refused.add(key);
      throw e;
    })).isInstanceOf(SchemaException.class);

    assertThat(refused).containsExactly(TypeModifier.CUSTOM_KEY);
    assertThat(property.getCustomValue("description")).isNull();
  }

  private Object modifier(final String type, final String property) {
    return database.getSchema().getType(type).getProperty(property).getCustomValue(TypeModifier.CUSTOM_KEY);
  }

  private String modifier(final String type) {
    return (String) database.getSchema().getType(type).getProperty("price").getCustomValue(TypeModifier.CUSTOM_KEY);
  }

  private void declare(final String type, final String property, final String propertyType, final String modifier) {
    sql("CREATE DOCUMENT TYPE " + type);
    sql("CREATE PROPERTY " + type + "." + property + " " + propertyType);
    if (modifier != null)
      sql("ALTER PROPERTY " + type + "." + property + " CUSTOM arcadedb_typeModifier = '" + modifier + "'");
  }

  private void sql(final String command) {
    database.command("sql", command);
  }
}

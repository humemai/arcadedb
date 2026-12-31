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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.LocalDocumentType;
import com.arcadedb.schema.LocalProperty;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Type;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * What a property declares, so that it can be made again, under its name or another one: {@code DROP COLUMN} that is taken back
 * and {@code RENAME COLUMN} (fork issue #230).
 */
record PropertySnapshot(Type type, String ofType, boolean mandatory, boolean notNull, boolean readOnly, boolean hidden,
    boolean external, String compression, Object defaultDefinition, Consumer<Property> restoreDefault,
    String min, String max, String regexp, Map<String, Object> custom) {

  static Consumer<Property> captureDefault(final Property property) {
    if (property instanceof LocalProperty local)
      return local.snapshotDefault();
    final Object value = property.getDefaultValueDefinition();
    return target -> target.setDefaultValue(value);
  }

  static PropertySnapshot of(final Property property) {
    final Map<String, Object> custom = new LinkedHashMap<>();
    for (final String key : property.getCustomKeys())
      custom.put(key, property.getCustomValue(key));
    return new PropertySnapshot(property.getType(), property.getOfType(), property.isMandatory(), property.isNotNull(),
        property.isReadonly(), property.isHidden(), property.isExternal(), property.getCompression(),
        property.getDefaultValueDefinition(), captureDefault(property), property.getMin(), property.getMax(), property.getRegexp(), custom);
  }

  /** The same property that a record may lack, which is how it is while the records get their values. */
  PropertySnapshot withoutNotNull() {
    return new PropertySnapshot(type, ofType, false, false, readOnly, hidden, external, compression, defaultDefinition,
        restoreDefault, min, max, regexp, custom);
  }

  /**
   * What makes again the property that was taken from the type, and may be run again after a failure. A database that holds two type
   * modifiers for one name, from before the engine refused that (fork issue #642), gets it back as it was, with every attribute.
   */
  Runnable restore(final Supplier<DocumentType> from, final String name) {
    // whether a try that failed on the way has made the property: one that somebody else made is refused as any second one
    final AtomicBoolean made = new AtomicBoolean();
    return () -> {
      final DocumentType declaring = from.get();
      final Runnable restore = () -> {
        final Property there = made.get() ? declaring.getPropertyIfExists(name) : null;
        final Property property = there != null ? there : make(declaring, name);
        made.set(true);
        declare(property);
      };
      if (declaring instanceof LocalDocumentType local)
        local.putBack(restore);
      else
        restore.run();
    };
  }

  /** Gives {@code property} the settings of {@code sql} that this language has no word for (fork issue #865). */
  void storeAlike(final Property property) {
    if (hidden)
      property.setHidden(true);
    if (external)
      property.setExternal(true);
    property.setCompression(compression);
  }

  /** Makes the property on the type. */
  void create(final DocumentType declaring, final String name) {
    declare(make(declaring, name));
  }

  private Property make(final DocumentType declaring, final String name) {
    return ofType == null ? declaring.createProperty(name, type) : declaring.createProperty(name, type, ofType);
  }

  private void declare(final Property property) {
    custom.forEach(property::setCustomValue);
    storeAlike(property);
    if (min != null)
      property.setMin(min);
    if (max != null)
      property.setMax(max);
    if (regexp != null)
      property.setRegexp(regexp);
    if (defaultDefinition != null)
      restoreDefault.accept(property);
    if (mandatory)
      property.setMandatory(true);
    if (notNull)
      property.setNotNull(true);
    if (readOnly)
      property.setReadonly(true);
  }
}

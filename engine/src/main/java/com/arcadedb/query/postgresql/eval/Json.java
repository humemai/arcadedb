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
package com.arcadedb.query.postgresql.eval;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code json} values (fork issue #234). Unlike {@code jsonb}, a {@code json} value of PostgreSQL is its text: the keys keep
 * their order, and the spaces are the ones that whatever built it wrote. The texts written here are those of PostgreSQL's
 * {@code to_json}, {@code json_build_object}, {@code json_agg} and their relatives, which put their spaces in different places.
 * A {@code json} value has no equality and no order.
 */
public final class Json {
  private Json() {
  }

  /** A value of the type {@code json}: valid JSON text, which is also what a client gets. */
  public record Value(String text) {
    @Override
    public String toString() {
      return text;
    }
  }

  /** The value of a text that has to be JSON, {@code 22P02} otherwise. */
  static Value parse(final String text) {
    ValueInput.parseJson(text);
    return new Value(text);
  }

  /**
   * {@code json_extract_path}: the text of the member that the steps lead to, as it is written in the value, {@code null} for no
   * member (fork issue #852). Of two members with one name the last that has the rest of the path decides, as in PostgreSQL.
   */
  static String path(final String text, final List<?> steps) {
    final int[] found = member(text, space(text, 0), steps, 0);
    return found == null ? null : text.substring(found[0], found[1]);
  }

  /** The start and the end of the member of the value at {@code at}, {@code null} for none. */
  private static int[] member(final String text, final int at, final List<?> steps, final int level) {
    if (level == steps.size())
      return new int[] { at, end(text, at) };
    final char kind = text.charAt(at);
    if (kind != '{' && kind != '[')
      return null;
    final String step = (String) steps.get(level);
    final Integer index = kind == '[' ? Jsonb.index(step) : null;
    if (kind == '[' && index == null)
      return null;
    final List<Integer> elements = new ArrayList<>();
    int[] found = null;
    int i = space(text, at + 1);
    while (text.charAt(i) != '}' && text.charAt(i) != ']') {
      if (text.charAt(i) == ',')
        i = space(text, i + 1);
      if (kind == '{') {
        final int name = i;
        i = end(text, i);
        final boolean named = step.equals(Jsonb.asText(ValueInput.parseJson(text.substring(name, i))));
        // past the colon
        i = space(text, space(text, i) + 1);
        final int[] inside = named ? member(text, i, steps, level + 1) : null;
        if (inside != null)
          found = inside;
      } else
        elements.add(i);
      i = space(text, end(text, i));
    }
    if (kind == '{')
      return found;
    final long element = index < 0 ? elements.size() + (long) index : index;
    return element < 0 || element >= elements.size() ? null : member(text, elements.get((int) element), steps, level + 1);
  }

  private static int space(final String text, final int from) {
    int i = from;
    while (i < text.length() && " \t\n\r".indexOf(text.charAt(i)) >= 0)
      i++;
    return i;
  }

  /** The index after the value that starts at {@code from}; the text is known to be JSON. */
  private static int end(final String text, final int from) {
    int depth = 0;
    int i = from;
    do {
      final char c = text.charAt(i++);
      if (c == '"') {
        while (text.charAt(i) != '"')
          i += text.charAt(i) == '\\' ? 2 : 1;
        i++;
      } else if (c == '{' || c == '[')
        depth++;
      else if (c == '}' || c == ']')
        depth--;
      else if (depth == 0)
        while (i < text.length() && ",]} \t\n\r".indexOf(text.charAt(i)) < 0)
          i++;
    } while (depth > 0);
    return i;
  }

  /**
   * Appends what {@code to_json} makes of a value of {@code type}: SQL {@code NULL} is the JSON {@code null}, a number keeps its
   * digits, a date or a time is its text in ISO 8601 form, and an array has no spaces.
   *
   * @param typeName the name of the type, which for an array says the element type
   */
  public static void append(final StringBuilder out, final Object value, final PgType type, final String typeName) {
    if (value == null) {
      out.append("null");
      return;
    }
    switch (type) {
    case JSON -> out.append(((Value) value).text());
    case JSONB -> out.append(Jsonb.write(value));
    case BOOL, INT2, INT4, INT8, NUMERIC -> out.append(type == PgType.BOOL ? String.valueOf(value) : Casts.toText(value, type));
    case FLOAT4, FLOAT8 -> {
      final String text = Casts.toText(value, type);
      // NaN and Infinity are no JSON numbers: PostgreSQL writes them as strings
      if (text.indexOf('N') >= 0 || text.indexOf('I') >= 0)
        Jsonb.quote(text, out);
      else
        out.append(text);
    }
    case TEXT, VARCHAR, BPCHAR, ENUM, UUID, TIME, INTERVAL, DATE, TIMESTAMP, TIMESTAMPTZ, BYTEA -> Jsonb.quote((String) Jsonb.of(value, type, typeName), out);
    case ARRAY -> {
      final PgType declared = ValueInput.elementType(typeName);
      final List<?> items = ValueInput.asList(value);
      out.append('[');
      for (int i = 0; i < items.size(); i++) {
        if (i > 0)
          out.append(',');
        final Object item = items.get(i);
        if (item != null && !(item instanceof byte[]) && ValueInput.asList(item) != null) {
          // an array of an array of two dimensions (fork issue #389)
          append(out, item, type, typeName);
          continue;
        }
        final PgType element = declared != null ? declared : PgType.ofJavaValue(item);
        if (element == null)
          throw PostgreSQLEvaluationException.unsupported(
              "A json value of a value of class " + item.getClass().getName() + " is not supported");
        append(out, item == null ? null : Casts.fromEngine(item, element), element, element.typeName());
      }
      out.append(']');
    }
    default -> throw PostgreSQLEvaluationException.unsupported(
        "A json value of a value of type " + type.displayName() + " is not supported");
    }
  }

  /**
   * Appends a value as the name of a member of an object: the text that {@code to_json} writes for it, always a string. A name
   * that is an array or a JSON value is refused when the statement is planned.
   */
  public static void appendKey(final StringBuilder out, final Object key, final PgType type, final String typeName) {
    if (type.isNumber() || type == PgType.BOOL)
      Jsonb.quote(type == PgType.BOOL ? String.valueOf(key) : Casts.toText(key, type), out);
    else
      append(out, key, type, typeName);
  }

  /** Whether a value of {@code type} cannot name a member of an object, which PostgreSQL refuses with {@code 22023}. */
  public static boolean isNoKey(final PgType type) {
    return type == PgType.ARRAY || type == PgType.JSON || type == PgType.JSONB || type == PgType.VECTOR;
  }
}

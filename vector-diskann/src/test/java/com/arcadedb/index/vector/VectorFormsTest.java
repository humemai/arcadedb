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
 */
package com.arcadedb.index.vector;

import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link VectorForms} against HumemDB's golden vectors. */
class VectorFormsTest {
  private static final HexFormat HEX = HexFormat.of();

  @Test
  void writesAndReadsEveryGoldenCase() throws IOException {
    final JSONArray cases = golden().getJSONArray("cases");
    final List<String> failures = new ArrayList<>();
    for (int i = 0; i < cases.length(); i++) {
      final JSONObject entry = cases.getJSONObject(i);
      final VectorForms.Type type = type(entry);
      final String blob = entry.getString("blob");
      final double[] read = doubles(entry.getJSONArray("read"));
      final String name = type + " " + entry.getString("name");

      final String written = HEX.formatHex(VectorForms.encode(type, doubles(entry.getJSONArray("numbers"))));
      if (!written.equals(blob))
        failures.add(name + ": wrote " + written + " instead of " + blob);

      final byte[] bytes = HEX.parseHex(blob);
      if (VectorForms.typeOf(bytes) != type) {
        failures.add(name + ": read as " + VectorForms.typeOf(bytes));
        continue;
      }
      final float[] decoded = VectorForms.decode(bytes);
      if (!sameBits(decoded, read))
        failures.add(name + ": decoded other numbers");

      if (!HEX.formatHex(VectorForms.encode(type, read)).equals(blob))
        failures.add(name + ": the numbers read back are written as other bytes");
    }
    assertThat(cases.length()).isGreaterThan(0);
    assertThat(failures).isEmpty();
  }

  @Test
  void refusesEveryRefusedCase() throws IOException {
    final JSONArray refused = golden().getJSONArray("refused");
    assertThat(refused.length()).isGreaterThan(0);
    for (int i = 0; i < refused.length(); i++) {
      final JSONObject entry = refused.getJSONObject(i);
      final double[] numbers = doubles(entry.getJSONArray("numbers"));
      assertThatThrownBy(() -> VectorForms.encode(type(entry), numbers)).as(entry.toString())
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void seesNoVectorInAnyOfTheOtherBlobs() throws IOException {
    final JSONArray blobs = golden().getJSONArray("no_vectors");
    assertThat(blobs.length()).isGreaterThan(0);
    for (int i = 0; i < blobs.length(); i++) {
      final String hex = blobs.getJSONObject(i).getString("blob");
      assertThat(VectorForms.typeOf(HEX.parseHex(hex))).as(hex).isNull();
      assertThatThrownBy(() -> VectorForms.decode(HEX.parseHex(hex))).as(hex).isInstanceOf(IllegalArgumentException.class);
    }
  }

  /** pgvector's binary_quantize, which the golden file does not cover. */
  @Test
  void quantizesToBits() {
    assertThat(HEX.formatHex(VectorForms.binaryQuantize(new double[] { 1, 2, 3, 4, -1, -2, -3, -4 }))).isEqualTo("f0000b");
    assertThat(HEX.formatHex(VectorForms.binaryQuantize(new double[] { 0, -0.0, 1e-45, 1e-46, -1e-45, 0.5, -0.5, 2 }))).isEqualTo(
        "25000b");
    assertThatThrownBy(() -> VectorForms.binaryQuantize(new double[] { 1, 1, 1, 1, 1, 1, 1, Double.NaN })).isInstanceOf(
        IllegalArgumentException.class);
    assertThatThrownBy(() -> VectorForms.binaryQuantize(new double[] { 1, 1, 1, 1, 1, 1, 1, 1e39 })).isInstanceOf(
        IllegalArgumentException.class);
    assertThatThrownBy(() -> VectorForms.binaryQuantize(new double[] { 1 })).isInstanceOf(IllegalArgumentException.class);
  }

  private static JSONObject golden() throws IOException {
    try (final InputStream in = VectorFormsTest.class.getResourceAsStream("/vector-forms/vectors.json")) {
      return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static VectorForms.Type type(final JSONObject entry) {
    return VectorForms.Type.valueOf(entry.getString("type").toUpperCase(Locale.ROOT));
  }

  private static double[] doubles(final JSONArray array) {
    final double[] result = new double[array.length()];
    for (int i = 0; i < result.length; i++)
      result[i] = ((Number) array.get(i)).doubleValue();
    return result;
  }

  private static boolean sameBits(final float[] actual, final double[] expected) {
    if (actual.length != expected.length)
      return false;
    for (int i = 0; i < actual.length; i++)
      if (Double.doubleToLongBits(actual[i]) != Double.doubleToLongBits(expected[i]))
        return false;
    return true;
  }
}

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
package com.arcadedb.index.vector.diskann;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Exercise the library chosen by the JAR on the host JVM, without requiring the engine or JUnit. */
public final class PlatformSmoke {
  public static void main(final String[] args) throws Exception {
    final String platform = BundledLibrary.platform(System.getProperty("os.name"), System.getProperty("os.arch"));
    if (!platform.equals(args[0]))
      throw new AssertionError("Expected " + args[0] + ", detected " + platform);
    final String resource = "/META-INF/native/arcadedb-diskann/" + platform + "/" + System.mapLibraryName("arcadedb_diskann");
    if (PlatformSmoke.class.getResource(resource) == null)
      throw new AssertionError("Missing library " + resource);
    final DiskAnnGraph.Library library = BundledLibrary.with(DiskAnnGraph.Library::new);
    final float[][] data = new float[16][64];
    for (int i = 0; i < data.length; i++)
      data[i][i] = 1;
    final Path dir = Files.createTempDirectory("graph test ");
    final Path file = dir.resolve("graph");
    try {
      final byte[] payload = { 1, 2, 3 };
      try (var graph = DiskAnnGraph.create(library, DiskAnnGraph.Metric.COSINE, DiskAnnGraph.Settings.DEFAULT, data)) {
        for (int i = 0; i < data.length; i++)
          graph.insert(i, data[i]);
        graph.delete(0);
        graph.save(file, "test", payload);
      }
      try (var graph = DiskAnnGraph.load(library, file, data[0].length, DiskAnnGraph.Metric.COSINE, "test")) {
        if (graph.size() != data.length - 1 || !Arrays.equals(graph.payload(), payload))
          throw new AssertionError("Saved graph did not round-trip on " + platform);
        final long[] result = graph.search(data[1], 1, 64);
        if (!Arrays.equals(result, new long[] { 1 }))
          throw new AssertionError("Expected row 1 on " + platform + ", got " + Arrays.toString(result));
      }
    } finally {
      Files.deleteIfExists(file);
      Files.delete(dir);
    }
    System.out.println("Passed on " + platform);
  }
}

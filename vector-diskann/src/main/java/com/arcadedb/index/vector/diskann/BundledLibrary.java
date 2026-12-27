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

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.function.Function;

/** The native library of this machine, taken out of the jar ({@code native/build-platforms.sh} makes them). */
final class BundledLibrary {
  private static final String FOLDER = "/META-INF/native/arcadedb-diskann/";
  private static final String PREFIX = "arcadedb-diskann-";
  private static final String SIMD   = "-simd";

  // Linux on ARM: the bits of getauxval(AT_HWCAP) for the dot products of bytes and of half floats
  private static final long AT_HWCAP       = 16;
  private static final long HWCAP_ASIMDDP  = 1L << 20;
  private static final long HWCAP_ASIMDFHM = 1L << 23;

  private BundledLibrary() {
  }

  /**
   * {@code use} gets the unpacked library, which is gone afterwards: what is loaded stays. Its folder is new and belongs to this
   * user alone, so nobody can put another library in its place.
   */
  static <T> T with(final Function<Path, T> use) throws IOException {
    final String os = System.getProperty("os.name");
    final boolean windows = os.startsWith("Windows");
    final String name = System.mapLibraryName("arcadedb_diskann");
    if (windows)
      removeLeftovers(name);
    final String platform = platform(os, System.getProperty("os.arch"));
    try (final InputStream in = open(platform, name)) {
      if (in == null)
        throw new UnsupportedOperationException("The jar has no " + name + " for " + platform);
      final Path folder = Files.createTempDirectory(PREFIX);
      final Path file = folder.resolve(name);
      try {
        Files.copy(in, file);
        return use.apply(file);
      } finally {
        // Windows keeps the file of a loaded library until the process ends: the next start removes it
        if (!windows) {
          Files.deleteIfExists(file);
          Files.deleteIfExists(folder);
        }
      }
    }
  }

  /** A jar can have been made without the faster one of the two libraries for ARM: the other one runs there too. */
  private static InputStream open(final String platform, final String name) {
    final InputStream in = BundledLibrary.class.getResourceAsStream(FOLDER + platform + "/" + name);
    return in != null || !platform.endsWith(SIMD) ? in :
        BundledLibrary.class.getResourceAsStream(FOLDER + platform.substring(0, platform.length() - SIMD.length()) + "/" + name);
  }

  /** The folder of the jar for this machine. */
  static String platform(final String os, final String arch) throws IOException {
    final String cpu = switch (arch) {
      case "amd64", "x86_64" -> "x86_64";
      case "aarch64", "arm64" -> "aarch64";
      default -> arch;
    };
    if (os.startsWith("Mac"))
      return "macos-" + cpu;
    if (os.startsWith("Windows"))
      return "windows-" + cpu;
    if (!"Linux".equals(os))
      return os + "-" + cpu;
    return "linux-" + cpu + (isMusl() ? "-musl" : "") + ("aarch64".equals(cpu) && hasDotProducts() ? SIMD : "");
  }

  /** Whether this process runs on musl, the C library of Alpine: a library made for the other one does not load. */
  private static boolean isMusl() throws IOException {
    try (final var maps = Files.lines(Path.of("/proc/self/maps"))) {
      return maps.anyMatch(line -> line.contains("/ld-musl-"));
    }
  }

  private static boolean hasDotProducts() {
    final Linker linker = Linker.nativeLinker();
    final long both = HWCAP_ASIMDDP | HWCAP_ASIMDFHM;
    try {
      final var getauxval = linker.downcallHandle(linker.defaultLookup().find("getauxval").orElseThrow(),
          FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
      return ((long) getauxval.invokeExact(AT_HWCAP) & both) == both;
    } catch (final Throwable t) {
      // the library for every processor works too, only slower
      return false;
    }
  }

  /** Only what this class made, and only an hour later: another process may be about to load its own. */
  private static void removeLeftovers(final String name) throws IOException {
    final FileTime before = FileTime.from(Instant.now().minus(1, ChronoUnit.HOURS));
    try (final DirectoryStream<Path> folders = Files.newDirectoryStream(Path.of(System.getProperty("java.io.tmpdir")), PREFIX + "*")) {
      for (final Path folder : folders)
        try {
          final Path file = folder.resolve(name);
          if (Files.exists(file) && Files.getLastModifiedTime(file).compareTo(before) < 0) {
            Files.delete(file);
            Files.delete(folder);
          }
        } catch (final IOException e) {
          // in use by another process, or there is more in it
        }
    }
  }
}

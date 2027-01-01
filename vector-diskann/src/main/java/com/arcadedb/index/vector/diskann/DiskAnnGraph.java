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

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * The FFM binding of the native DiskANN3 graph (native/src/lib.rs): rows are caller ids, the graph holds codes and links in native memory.
 * <p>
 * Calls may come from any thread. Inserts and deletes run beside each other and beside searches; the library itself runs remap, walk, relink, and
 * save alone among writes, and {@link #saveBeside} beside inserts and deletes, a part at a time. {@link #close()} waits for the calls that run and refuses later ones. Run with {@code --enable-native-access=ALL-UNNAMED}.
 */
public final class DiskAnnGraph implements AutoCloseable {
  /** In the order of the library's numbers for them. */
  public enum Metric {L2, COSINE, DOT}

  /**
   * {@code degree}: links after pruning; {@code maxDegree}: links a node may collect before it; {@code buildBeam}: L of an insert;
   * {@code codeBits}: bits per dimension of the codes in memory: 32 or 16 (the vector itself, as float32 or float16), 8, 4, 2, or 1.
   */
  public record Settings(int degree, int maxDegree, int buildBeam, float alpha, int codeBits) {
    public static final Settings DEFAULT = new Settings(28, 32, 100, 1.2f, 8);

    public Settings(final int degree, final int maxDegree, final int buildBeam, final float alpha) {
      this(degree, maxDegree, buildBeam, alpha, DEFAULT.codeBits);
    }
  }

  public record Walk(long live, long unreached) {
  }

  public static final class DiskAnnException extends RuntimeException {
    private final int code;

    DiskAnnException(final int code, final String message) {
      super("DiskANN " + code + ": " + message);
      this.code = code;
    }

    public int code() {
      return code;
    }
  }

  private static final int ABI = 9;
  /** Codes of native/src/lib.rs. */
  static final int NOT_FOUND = -2;
  static final int EXISTS    = -3;
  static final int FULL      = -7;

  /** The library's exports, bound once. */
  public static final class Library {
    private final MethodHandle lastError, create, insert, delete, search, nearestAmong, remap, walk, relink, stats, save, saveBeside, load, payload, close, limit, room;

    public Library(final Path file) {
      final Linker linker = Linker.nativeLinker();
      final SymbolLookup symbols = SymbolLookup.libraryLookup(file, Arena.global());
      final var abi = bind(linker, symbols, "dg_abi_version", FunctionDescriptor.of(JAVA_INT));
      try {
        final int version = (int) abi.invokeExact();
        if (version != ABI)
          throw new IllegalStateException("The DiskANN library has ABI " + version + ", this binding has " + ABI);
      } catch (final Throwable t) {
        throw rethrow(t);
      }
      lastError = bind(linker, symbols, "dg_last_error", FunctionDescriptor.of(ADDRESS));
      create = bind(linker, symbols, "dg_create",
          FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_FLOAT, JAVA_INT, ADDRESS, JAVA_LONG,
              ADDRESS));
      insert = bind(linker, symbols, "dg_insert", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS));
      delete = bind(linker, symbols, "dg_delete", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG));
      search = bind(linker, symbols, "dg_search",
          FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
      nearestAmong = bind(linker, symbols, "dg_nearest_among",
          FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
      remap = bind(linker, symbols, "dg_remap", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS));
      walk = bind(linker, symbols, "dg_walk", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
      relink = bind(linker, symbols, "dg_relink", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
      stats = bind(linker, symbols, "dg_stats", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
      save = bind(linker, symbols, "dg_save",
          FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_LONG));
      saveBeside = bind(linker, symbols, "dg_save_beside",
          FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG, ADDRESS));
      payload = bind(linker, symbols, "dg_payload", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS));
      load = bind(linker, symbols, "dg_load", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));
      close = bind(linker, symbols, "dg_close", FunctionDescriptor.of(JAVA_INT, ADDRESS));
      limit = bind(linker, symbols, "dg_limit", FunctionDescriptor.ofVoid(JAVA_LONG));
      room = bind(linker, symbols, "dg_room", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG));
    }

    /** The native bytes that all graphs of the process may take, their maps of ids included. What is there stays. */
    public void limit(final long bytes) {
      try {
        limit.invokeExact(bytes);
      } catch (final Throwable t) {
        throw rethrow(t);
      }
    }

    private static MethodHandle bind(final Linker linker, final SymbolLookup symbols, final String name, final FunctionDescriptor type) {
      return linker.downcallHandle(symbols.find(name).orElseThrow(() -> new IllegalStateException("No symbol " + name)), type);
    }

    private void check(final int code) throws Throwable {
      if (code != 0) {
        final MemorySegment text = (MemorySegment) lastError.invokeExact();
        throw new DiskAnnException(code, text.reinterpret(4096).getString(0, StandardCharsets.UTF_8));
      }
    }
  }

  private final Library library;
  private final int dimensions;
  private final ReentrantReadWriteLock open = new ReentrantReadWriteLock();
  private MemorySegment handle;

  private DiskAnnGraph(final Library library, final int dimensions, final MemorySegment handle) {
    this.library = library;
    this.dimensions = dimensions;
    this.handle = handle;
  }

  /** An empty graph; {@code sample} gives the codes their center and scale and places the start point near its mean. */
  public static DiskAnnGraph create(final Library library, final Metric metric, final Settings settings, final float[][] sample) {
    if (sample.length == 0)
      throw new IllegalArgumentException("The sample is empty");
    final int dimensions = sample[0].length;
    try (final Arena arena = Arena.ofConfined()) {
      final MemorySegment rows = arena.allocate(JAVA_FLOAT, (long) sample.length * dimensions);
      for (int i = 0; i < sample.length; i++)
        MemorySegment.copy(checked(sample[i], dimensions), 0, rows, JAVA_FLOAT, (long) i * dimensions * Float.BYTES, dimensions);
      final MemorySegment out = arena.allocate(ADDRESS);
      library.check((int) library.create.invokeExact(dimensions, metric.ordinal(), settings.degree, settings.maxDegree, settings.buildBeam,
          settings.alpha, settings.codeBits, rows, (long) sample.length, out));
      return new DiskAnnGraph(library, dimensions, out.get(ADDRESS, 0));
    } catch (final Throwable t) {
      throw rethrow(t);
    }
  }

  /** The graph that {@link #save} wrote, refused if it was written with another tag. */
  public static DiskAnnGraph load(final Library library, final Path file, final int dimensions, final Metric metric, final String tag) {
    try (final Arena arena = Arena.ofConfined()) {
      final byte[] bytes = tag.getBytes(StandardCharsets.UTF_8);
      final MemorySegment out = arena.allocate(ADDRESS);
      library.check((int) library.load.invokeExact(arena.allocateFrom(file.toString()), dimensions, metric.ordinal(),
          arena.allocateFrom(JAVA_BYTE, bytes), bytes.length, out));
      return new DiskAnnGraph(library, dimensions, out.get(ADDRESS, 0));
    } catch (final Throwable t) {
      throw rethrow(t);
    }
  }

  private static float[] checked(final float[] vector, final int dimensions) {
    if (vector.length != dimensions)
      throw new IllegalArgumentException("A vector of " + vector.length + " dimensions, the graph has " + dimensions);
    return vector;
  }

  public void insert(final long id, final float[] vector) {
    run((arena, graph) -> library.check((int) library.insert.invokeExact(graph, id, floats(arena, vector))));
  }

  public void delete(final long id) {
    run((arena, graph) -> library.check((int) library.delete.invokeExact(graph, id)));
  }

  /** The nearest rows by their codes: at most {@code k} ids, nearest first. */
  public long[] search(final float[] query, final int k, final int effort) {
    return search(query, k, effort, null);
  }

  /** The ids of at most {@code k} rows that are nearest by their codes, nearest first; {@code effort} is the search beam L. */
  public long[] search(final float[] query, final int k, final int effort, final float[] distancesOut) {
    final long[][] found = new long[1][];
    run((arena, graph) -> {
      final MemorySegment ids = arena.allocate(JAVA_LONG, k);
      final MemorySegment distances = arena.allocate(JAVA_FLOAT, k);
      final MemorySegment n = arena.allocate(JAVA_INT);
      library.check((int) library.search.invokeExact(graph, floats(arena, query), k, effort, ids, distances, n));
      found[0] = ids.asSlice(0, (long) n.get(JAVA_INT, 0) * Long.BYTES).toArray(JAVA_LONG);
      if (distancesOut != null)
        MemorySegment.copy(distances, JAVA_FLOAT, 0, distancesOut, 0, found[0].length);
    });
    return found[0];
  }

  public long[] nearestAmong(final float[] query, final long[] among, final int k) {
    return nearestAmong(query, among, k, null);
  }

  /** The nearest of the rows {@code among} by their codes, every one compared: at most {@code k} ids, nearest first. */
  public long[] nearestAmong(final float[] query, final long[] among, final int k, final float[] distancesOut) {
    final long[][] found = new long[1][];
    run((arena, graph) -> {
      final MemorySegment ids = arena.allocate(JAVA_LONG, k);
      final MemorySegment distances = arena.allocate(JAVA_FLOAT, k);
      final MemorySegment n = arena.allocate(JAVA_INT);
      library.check((int) library.nearestAmong.invokeExact(graph, floats(arena, query), (long) among.length,
          arena.allocateFrom(JAVA_LONG, among), k, ids, distances, n));
      found[0] = ids.asSlice(0, (long) n.get(JAVA_INT, 0) * Long.BYTES).toArray(JAVA_LONG);
      if (distancesOut != null)
        MemorySegment.copy(distances, JAVA_FLOAT, 0, distancesOut, 0, found[0].length);
    });
    return found[0];
  }

  /** Gives rows new ids, all at once; an old id that is not there is left out. */
  public void remap(final long[] oldIds, final long[] newIds) {
    if (oldIds.length != newIds.length)
      throw new IllegalArgumentException("remap: " + oldIds.length + " old ids, " + newIds.length + " new ids");
    run((arena, graph) -> library.check((int) library.remap.invokeExact(graph, (long) oldIds.length,
        arena.allocateFrom(JAVA_LONG, oldIds), arena.allocateFrom(JAVA_LONG, newIds))));
  }

  /** Follows all links from the start point: the live rows, and those of them that no search can reach. */
  public Walk walk() {
    final long[] result = new long[2];
    run((arena, graph) -> {
      final MemorySegment out = arena.allocate(JAVA_LONG, 2);
      library.check((int) library.walk.invokeExact(graph, out, out.asSlice(Long.BYTES)));
      MemorySegment.copy(out, JAVA_LONG, 0, result, 0, 2);
    });
    return new Walk(result[0], result[1]);
  }

  /** Gives the rows that no search can reach a link; returns how many links that took. */
  public long relink() {
    final long[] result = new long[1];
    run((arena, graph) -> {
      final MemorySegment out = arena.allocate(JAVA_LONG);
      library.check((int) library.relink.invokeExact(graph, out));
      result[0] = out.get(JAVA_LONG, 0);
    });
    return result[0];
  }

  /** Fails with {@link #FULL} when so many rows more would not fit into the limit now. It keeps no place for them. */
  public void room(final long rows) {
    run((arena, graph) -> library.check((int) library.room.invokeExact(graph, rows)));
  }

  /** The native bytes of the slots in use (codes, links, states, ids; not the id map). */
  public long nativeBytes() {
    final long[] result = new long[1];
    run((arena, graph) -> {
      final MemorySegment out = arena.allocate(JAVA_LONG, 2);
      library.check((int) library.stats.invokeExact(graph, out, out.asSlice(Long.BYTES)));
      result[0] = out.getAtIndex(JAVA_LONG, 1);
    });
    return result[0];
  }

  /** Writes the graph, {@code tag}, and {@code payload} to {@code file}: under a temporary name first, then renamed. */
  public void save(final Path file, final String tag, final byte[] payload) {
    final byte[] bytes = tag.getBytes(StandardCharsets.UTF_8);
    run((arena, graph) -> library.check((int) library.save.invokeExact(graph, arena.allocateFrom(file.toString()),
        arena.allocateFrom(JAVA_BYTE, bytes), bytes.length, arena.allocateFrom(JAVA_BYTE, payload), (long) payload.length)));
  }

  /**
   * As {@link #save} while writes go on: rows of an id above {@code highestId} are left out, and {@code file} is written in place, for the
   * caller to rename. Gives up when {@code stop}, an {@code int} from a shared arena, is not zero.
   */
  public void saveBeside(final Path file, final String tag, final byte[] payload, final long highestId, final MemorySegment stop) {
    final byte[] bytes = tag.getBytes(StandardCharsets.UTF_8);
    run((arena, graph) -> library.check((int) library.saveBeside.invokeExact(graph, arena.allocateFrom(file.toString()),
        arena.allocateFrom(JAVA_BYTE, bytes), bytes.length, arena.allocateFrom(JAVA_BYTE, payload), (long) payload.length, highestId,
        stop)));
  }

  /** Makes a {@link #saveBeside} that was given {@code stop} give up. */
  static void stop(final MemorySegment stop) {
    STOP.setVolatile(stop, 0L, 1);
  }

  private static final VarHandle STOP = JAVA_INT.varHandle();

  /** The payload of a loaded graph; the graph lets go of it, so a second call answers nothing. */
  public byte[] payload() {
    final byte[][] result = new byte[1][];
    run((arena, graph) -> {
      final MemorySegment length = arena.allocate(JAVA_LONG);
      library.check((int) library.payload.invokeExact(graph, MemorySegment.NULL, 0L, length));
      final long size = length.get(JAVA_LONG, 0);
      final MemorySegment bytes = arena.allocate(Math.max(1, size));
      library.check((int) library.payload.invokeExact(graph, bytes, size, length));
      result[0] = bytes.asSlice(0, size).toArray(JAVA_BYTE);
    });
    return result[0];
  }

  /** The live rows. */
  public long size() {
    final long[] result = new long[1];
    run((arena, graph) -> {
      final MemorySegment out = arena.allocate(JAVA_LONG, 2);
      library.check((int) library.stats.invokeExact(graph, out, out.asSlice(Long.BYTES)));
      result[0] = out.get(JAVA_LONG, 0);
    });
    return result[0];
  }

  private MemorySegment floats(final Arena arena, final float[] vector) {
    return arena.allocateFrom(JAVA_FLOAT, checked(vector, dimensions));
  }

  private interface Call {
    void apply(Arena arena, MemorySegment graph) throws Throwable;
  }

  private void run(final Call call) {
    open.readLock().lock();
    try (final Arena arena = Arena.ofConfined()) {
      if (handle == null)
        throw new IllegalStateException("The graph is closed");
      call.apply(arena, handle);
    } catch (final Throwable t) {
      throw rethrow(t);
    } finally {
      open.readLock().unlock();
    }
  }

  @Override
  public void close() {
    open.writeLock().lock();
    try {
      if (handle != null) {
        library.check((int) library.close.invokeExact(handle));
        handle = null;
      }
    } catch (final Throwable t) {
      throw rethrow(t);
    } finally {
      open.writeLock().unlock();
    }
  }

  private static RuntimeException rethrow(final Throwable t) {
    if (t instanceof RuntimeException r)
      return r;
    if (t instanceof Error e)
      throw e;
    return new IllegalStateException(t);
  }
}

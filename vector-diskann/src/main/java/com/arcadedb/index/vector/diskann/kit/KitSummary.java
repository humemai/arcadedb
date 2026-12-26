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
package com.arcadedb.index.vector.diskann.kit;

import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Chooses the recalls at which the arms are compared, and writes summary.md with the verdict on its last line. */
final class KitSummary {
  /** The most two recalls may differ and still be called equal. */
  private static final double   EQUAL  = 0.005;
  private static final String[] WIDTHS = { "float", "8 bit", "4 bit", "2 bit", "1 bit" };

  private final Map<String, String>       args;
  private final List<JSONObject>          lines;
  private final List<String>              arms;
  /** The arms of the groups that write: the documentation advises against vectors in the graph file there. */
  private final List<String>              writers;
  private final Map<String, String>       skipped  = new LinkedHashMap<>();
  private final List<String>              problems = new ArrayList<>();
  private final StringBuilder             text     = new StringBuilder();

  private KitSummary(final Map<String, String> args) throws IOException {
    this.args = args;
    lines = lines(Path.of(args.get("out")));
    for (final JSONObject line : lines)
      if ("skipped".equals(line.getString("phase")))
        skipped.put(line.getString("arm"), line.getString("reason"));
    arms = new ArrayList<>();
    // by width, so that a row has its counterpart beside it
    for (final String width : WIDTHS)
      for (final String arm : args.get("arms").split(","))
        if (width(arm).equals(width) && !skipped.containsKey(arm))
          arms.add(arm);
    writers = arms.stream().filter(a -> !a.endsWith("-inline")).toList();
  }

  static List<JSONObject> lines(final Path file) throws IOException {
    final List<JSONObject> lines = new ArrayList<>();
    if (Files.exists(file))
      for (final String line : Files.readAllLines(file))
        if (!line.isBlank())
          lines.add(new JSONObject(line));
    return lines;
  }

  /**
   * What the graph walk is scored on. An INT8 index with its vectors in the graph file is scored on those: floats by type, but written from
   * the 8-bit values, so its answers are those of the INT8 index.
   */
  static String width(final String arm) {
    if (arm.startsWith("diskann-"))
      return arm.substring(8) + " bit";
    return arm.startsWith("jvector-float") ? "float" : arm.startsWith("jvector-int8") ? "8 bit" : "1 bit";
  }

  // ---------------------------------------------------------------- the recalls to compare at

  /**
   * One recall for all arms, near .95 and near .975. An index has a lowest recall, that of its narrowest beam: where that is above the wanted
   * one, all arms meet there. An arm that does not reach the recall with the widest beam is left out of that point.
   */
  static void match(final Path out) throws IOException {
    final Map<String, TreeMap<Integer, Double>> curves = new LinkedHashMap<>();
    for (final JSONObject line : lines(out))
      if ("curve".equals(line.getString("phase")))
        curves.computeIfAbsent(line.getString("arm"), a -> new TreeMap<>()).put(line.getInt("effort"), line.getDouble("recall"));
    if (curves.isEmpty())
      throw new IllegalStateException("no curve to choose a recall from");
    final String[] points = { "low", "high" };
    final double[] wanted = { 0.95, 0.975 };
    final JSONObject[] targets = new JSONObject[2];
    for (int p = 0; p < 2; p++) {
      double recall = wanted[p];
      String raisedBy = null;
      final JSONArray takePart = new JSONArray();
      final JSONObject leftOut = new JSONObject();
      for (final var curve : curves.entrySet()) {
        final double least = curve.getValue().firstEntry().getValue();
        if (least > recall) {
          recall = least;
          raisedBy = curve.getKey();
        }
      }
      for (final var curve : curves.entrySet()) {
        final double most = curve.getValue().values().stream().mapToDouble(d -> d).max().orElse(0);
        if (most >= recall)
          takePart.put(curve.getKey());
        else
          leftOut.put(curve.getKey(), most);
      }
      targets[p] = new JSONObject().put("arm", "all").put("phase", "target").put("point", points[p]).put("wanted", wanted[p])
          .put("recall", recall).put("arms", takePart).put("left_out", leftOut);
      if (raisedBy != null)
        targets[p].put("raised_by", raisedBy);
    }
    // two points at nearly one recall say the same twice
    if (targets[0].getDouble("recall") > targets[1].getDouble("recall") - 0.01)
      targets[0].put("phase", "no_target");
    final List<JSONObject> chosen = new ArrayList<>(List.of(targets));
    // an arm that is in none is measured all the same, at the best it can do, and marked
    for (final var curve : curves.entrySet())
      if (Arrays.stream(targets).noneMatch(t -> phase(t, "target") && t.getJSONArray("arms").toListOfStrings().contains(curve.getKey())))
        chosen.add(new JSONObject().put("arm", "all").put("phase", "target").put("point", "own")
            .put("recall", curve.getValue().values().stream().mapToDouble(d -> d).max().orElse(0) - 0.001).put("arms", new JSONArray().put(curve.getKey())));
    // writes, changes, openings, and filters use one point: the higher, unless only the lower has every arm
    final boolean low = phase(targets[0], "target") && targets[0].getJSONArray("arms").length() == curves.size()
        && targets[1].getJSONArray("arms").length() < curves.size();
    chosen.add(new JSONObject().put("arm", "all").put("phase", "working").put("point", low ? "low" : "high"));
    for (final JSONObject line : chosen) {
      Files.writeString(out, line + "\n", StandardOpenOption.APPEND);
      System.out.println(line);
    }
  }

  static String workingPoint(final List<JSONObject> lines) {
    for (final JSONObject line : lines)
      if (phase(line, "working"))
        return line.getString("point");
    return "high";
  }

  /** The arm, marked where its writes, openings, and filters ran at another recall than those of the others. */
  private String marked(final String arm) {
    return effortAt(arm, workingPoint(lines)) == null ? arm + " (*)" : arm;
  }

  private JSONObject effortAt(final String arm, final String point) {
    for (final JSONObject line : lines)
      if (phase(line, "effort") && arm.equals(line.getString("arm")) && point.equals(line.getString("point")))
        return line;
    return null;
  }

  // ---------------------------------------------------------------- the summary

  static void write(final Map<String, String> args) throws IOException {
    final KitSummary summary = new KitSummary(args);
    final String verdict = summary.compose();
    Files.writeString(Path.of(args.get("summary")), summary.text.append('\n').append(verdict).append('\n').toString());
    System.out.println(verdict);
  }

  private String compose() throws IOException {
    final List<String> groups = Arrays.asList(args.get("groups").split(","));
    say("# DiskANN3 beside JVector inside ArcadeDB (kit f): " + args.get("label") + "\n");
    say("A prototype. " + args.get("n") + " rows of 768 dimensions (wiki-cohere, cosine), one bucket. Groups: " + args.get("groups") + ".\n");
    say(Files.readString(Path.of(args.get("host"))));
    statuses();
    settings();
    if (groups.contains("build"))
      build();
    if (lines.stream().anyMatch(l -> phase(l, "target")))
      points();
    if (groups.contains("search"))
      search();
    for (final String op : new String[] { "insert", "update", "delete" })
      if (groups.contains(op))
        writes(op);
    if (groups.contains("churn"))
      churn();
    if (groups.contains("open"))
      open();
    if (groups.contains("filter"))
      filter();
    if (lines.stream().anyMatch(l -> phase(l, "curve")))
      curves();
    differences();
    final double throttled = Double.parseDouble(args.get("throttled"));
    if (arms.isEmpty())
      problems.add("no arm was measured");
    if (!problems.isEmpty()) {
      say("\n## Why it is not valid\n");
      problems.forEach(p -> say("- " + p));
      return "INVALID " + args.get("label") + " (" + problems.getFirst() + (problems.size() > 1 ? ", and " + (problems.size() - 1) + " more" : "") + ")";
    }
    // an outside cause: it spoils times, not memory or recall
    final String verdict = throttled > 5 ? "VALID " + args.get("label") + " for memory, sizes, and recall; times NOT VALID (thermal throttling " + throttled + "%)" :
        "VALID " + args.get("label");
    // a limit of the index and no fault of the run, but nobody may take these arms for compared at equal recall
    final List<String> unequal = arms.stream().filter(a -> lines.stream().anyMatch(l -> phase(l, "effort") && a.equals(l.getString("arm"))))
        .filter(a -> effortAt(a, workingPoint(lines)) == null).toList();
    return unequal.isEmpty() ? verdict : verdict + "; NOT AT EQUAL RECALL: " + String.join(", ", unequal);
  }

  private void statuses() throws IOException {
    say("\nthermal throttling: " + args.get("throttled") + "% of " + args.get("elapsed") + " s\n");
    for (final String line : Files.readAllLines(Path.of(args.get("statuses")))) {
      final String[] parts = line.split("\t");
      say("- " + parts[0] + ": " + parts[1] + ", " + parts[2] + " s");
      if (parts[1].startsWith("FAILED"))
        problems.add(parts[0] + " " + parts[1]);
    }
    skipped.forEach((arm, reason) -> say("- **" + arm + ": skipped**, " + reason));
  }

  private void settings() {
    say("\n## The arms\n");
    say("Every arm runs in its own process with a heap of " + args.get("heap") + " (fixed, touched at start), " + args.get("memory")
        + " of memory in all, `-XX:ActiveProcessorCount=4`, and " + args.get("build_threads") + " build threads. Repetition " + args.get("rep")
        + ", order: " + args.get("arms").replace(",", ", ") + ".\n");
    table("walk scored on", "arm", "final ranking", "degree", "build beam", "other settings");
    for (final String arm : arms) {
      final boolean diskann = arm.startsWith("diskann");
      final int degree = Integer.parseInt(args.get("degree"));
      row(width(arm), arm, diskann ? "30 nearest by code (or more), on the stored floats" :
              arm.equals("jvector-binary") ? "100 nearest by code (or the whole beam), on the stored floats" : "none, the walk's own scores",
          diskann ? Math.max(1, degree * 7 / 8) + " after pruning, " + degree + " at most" : degree + ", overflow 1.2", args.get("beam"),
          diskann ? "alpha 1.2, one layer" : "alpha 1.2, addHierarchy true" + (arm.endsWith("-inline") ? ", storeVectorsInGraph true" : ""));
    }
  }

  private void build() {
    say("\n## 1, 3, 4. Build, memory, and disk\n");
    say("*complete* is the time from `CREATE INDEX` on a type that holds its rows to a graph that holds every row and is written to its file; `CREATE INDEX` is the part of it in the statement. For both it contains reading the vectors, writing the index pages, building the graph, and saving it, so the `CREATE INDEX` times can be compared directly: neither index leaves its first graph to a search. *on disk* adds a sync of all pages and files, which DiskANN3 does for its graph file while saving and JVector leaves to later. The rows were read once before, so both find them in the file cache. *written* counts the bytes given to write calls until everything is on disk.\n");
    table("walk scored on", "arm", "CREATE INDEX s", "complete s", "on disk s", "CPU s", "mean cores", "threads that build", "that read the vectors", "builds", "of these inside CREATE INDEX", "peak heap MB", "peak outside heap MB", "threads in the process, peak");
    for (final String arm : arms) {
      final JSONObject b = last(arm, "build");
      if (b == null || b.getLong("n") <= 0) {
        problems.add("build: no row for " + arm);
        continue;
      }
      if (!b.getBoolean("graph_saved"))
        problems.add("build: the graph of " + arm + " was not saved");
      if (b.getLong("builds") != 1 || b.getLong("builds_in_create_index") != 1)
        problems.add("build: " + arm + " built its graph " + b.getLong("builds") + " times, " + b.getLong("builds_in_create_index") + " of them inside CREATE INDEX: its times are not those of one build");
      row(width(arm), arm, num(b, "create_index_seconds"), num(b, "complete_seconds"), num(b, "on_disk_seconds"), num(b, "cpu_seconds"),
          num(b, "mean_cores"), b.getLong("build_threads"), b.has("reader_threads") ? b.getLong("reader_threads") : "1, then the builders", b.getLong("builds"), b.getLong("builds_in_create_index"), mb(b, "peak_heap_used_bytes"), mb(b, "peak_outside_heap_bytes"), b.getLong("peak_process_threads"));
    }
    say("\nAfter the build. The graph and the vectors kept for scoring are inside the heap for JVector and outside it for DiskANN3. The vectors of a JVector search cache are filled by searches: see the memory table of the search group.\n");
    table("walk scored on", "arm", "live heap MB", "outside heap MB", "graph in memory MB", "index page files MB", "graph files MB", "written MB", "rows no path reaches");
    for (final String arm : arms) {
      final JSONObject b = last(arm, "build");
      if (b != null)
        row(width(arm), arm, mb(b, "live_heap_after_gc_bytes"), mb(b, "outside_heap_bytes"),
            arm.startsWith("diskann") ? mb(b, "native_graph_bytes") + " (codes included)" : mb(b, "jvector_graph_bytes") + " (" + b.getString("jvector_graph_kind") + ")",
            mb(b, "index_page_file_bytes"), mb(b, "graph_file_bytes"), mb(b, "written_bytes"), b.getLong("unreachable"));
    }
  }

  private void points() {
    say("\n## The recalls compared at\n");
    say("recall@10 over " + args.get("q") + " queries. Each arm got the search effort whose recall is closest to the common one. An effort below the narrowest beam of an index (DiskANN3 31, JVector BINARY 100) acts as that beam.\n");
    for (final JSONObject t : lines)
      if (phase(t, "no_target"))
        say("- **no point near " + t.getDouble("wanted") + "**: the lowest recall of " + t.getString("raised_by", "an arm") + " is " + r4(t.getDouble("recall")) + ", too close to the higher point");
      else if (phase(t, "target") && t.getString("point").equals("own"))
        say("- *own*: " + t.getJSONArray("arms").getString(0) + " reaches none of the points. It is measured near its best recall, **which is not equal to the others'**");
      else if (phase(t, "target")) {
        say("- *" + t.getString("point") + "*: " + r4(t.getDouble("recall")) + " (wanted " + t.getDouble("wanted")
            + (t.has("raised_by") ? "; raised, " + t.getString("raised_by") + " gives no less" : "") + ")");
        final JSONObject out = t.getJSONObject("left_out");
        for (final String arm : out.keySet())
          say("  - **" + arm + " does not reach it**: at most " + r4(out.getDouble(arm)));
      }
    for (final String width : WIDTHS) {
      final List<String> same = arms.stream().filter(a -> width(a).equals(width)).toList();
      if (same.stream().anyMatch(a -> a.startsWith("diskann")) && same.stream().anyMatch(a -> a.startsWith("jvector")) && Arrays.stream(new String[] { "low", "high" })
          .noneMatch(p -> same.stream().anyMatch(a -> a.startsWith("diskann") && effortAt(a, p) != null) && same.stream().anyMatch(a -> a.startsWith("jvector") && effortAt(a, p) != null)))
        say("- **" + width + ": the two indexes meet at no recall.** The highest of one is below the lowest of the other, so their " + width + " rows are not a comparison at equal recall");
    }
    say("\nThe writes, changes, openings, and filters below use the *" + workingPoint(lines) + "* point; (*) marks an arm that is not in it and runs at another recall.\n");
    table("point", "walk scored on", "arm", "effort", "recall");
    for (final String point : new String[] { "low", "high", "own" }) {
      double least = 2;
      double most = -1;
      for (final String arm : arms)
        for (final JSONObject e : lines)
          if (phase(e, "effort") && arm.equals(e.getString("arm")) && point.equals(e.getString("point"))) {
            row(point, width(arm), arm, e.getInt("effort"), r4(e.getDouble("recall")));
            least = Math.min(least, e.getDouble("recall"));
            most = Math.max(most, e.getDouble("recall"));
          }
      if (!point.equals("own") && most - least > EQUAL + 1e-9)
        problems.add("the recalls of the " + point + " point differ by " + r4(most - least));
    }
    for (final JSONObject t : lines)
      if (phase(t, "target"))
        for (final String arm : arms)
          if (t.getJSONArray("arms").toListOfStrings().contains(arm) && lines.stream().noneMatch(
              e -> phase(e, "effort") && arm.equals(e.getString("arm")) && e.getString("point").equals(t.getString("point"))))
            problems.add("no effort for " + arm + " at the " + t.getString("point") + " point");
  }

  private void search() {
    say("\n## 2. Search\n");
    say("Warm: caches were filled with the other queries of the file first. *CPU per search* is that of the whole process, garbage collection included.\n");
    table("point", "threads", "walk scored on", "arm", "recall", "p50 us", "p99 us", "mean us", "CPU us per search", "searches/s", "searches");
    for (final String point : new String[] { "low", "high", "own" }) {
      double least = 2;
      double most = -1;
      for (final int threads : new int[] { 1, 2, 4 })
        for (final String arm : arms) {
          if (lines.stream().noneMatch(e -> phase(e, "effort") && arm.equals(e.getString("arm")) && point.equals(e.getString("point"))))
            continue;
          final JSONObject s = find(arm, "search", "point", point, "threads", threads);
          final JSONObject r = find(arm, "recall", "point", point, null, 0);
          if (s == null || r == null || s.getJSONObject("search").getInt("count") == 0) {
            problems.add("search: no row for " + arm + ", " + point + ", " + threads + " threads");
            continue;
          }
          least = Math.min(least, r.getDouble("recall"));
          most = Math.max(most, r.getDouble("recall"));
          final JSONObject l = s.getJSONObject("search");
          row(point.equals("own") ? "own (not equal)" : point, threads, width(arm), arm, r4(r.getDouble("recall")), num(l, "p50_us"), num(l, "p99_us"), num(l, "mean_us"), num(s, "cpu_us_per_search"), num(s, "searches_per_second"), l.getInt("count"));
        }
      if (!point.equals("own") && most - least > EQUAL + 1e-9)
        problems.add("search: the recalls of the " + point + " point differ by " + r4(most - least));
    }
    say("\n## 3. Memory after the searches\n");
    say("*vectors kept for scoring*: JVector keeps the vectors its searches read as floats in the heap, those of an INT8 index too; a BINARY index keeps its one-bit codes. A JVector graph that is an OnDiskGraphIndex is read from its file through the page cache and takes next to nothing itself. DiskANN3 has its codes in the native graph and ranks on records, which come through ArcadeDB's page cache (in the heap, for all arms).\n");
    table("walk scored on", "arm", "live heap MB", "outside heap MB", "both MB", "graph MB", "vectors kept for scoring MB", "row places MB");
    for (final String arm : arms) {
      final JSONObject m = last(arm, "memory");
      if (m == null) {
        problems.add("search: no memory row for " + arm);
        continue;
      }
      final boolean diskann = arm.startsWith("diskann");
      row(width(arm), arm, mb(m, "live_heap_after_gc_bytes"), mb(m, "outside_heap_bytes"),
          mb(m.getLong("live_heap_after_gc_bytes") + m.getLong("outside_heap_bytes")), diskann ? mb(m, "native_graph_bytes") : mb(m, "jvector_graph_bytes") + " (" + m.getString("jvector_graph_kind") + ")",
          diskann ? "in the graph" : mb(m.getLong("jvector_vector_cache_bytes") + m.getLong("jvector_binary_code_bytes")), mb(m, "location_index_bytes"));
    }
  }

  private void writes(final String op) {
    say("\n## 5. Writes: " + op + "\n");
    say("Each line is its own copy of the database. *After catching up* adds what JVector does later: it waits until no row is outside the graph and no rebuild runs (its idle timer of 15 s included); for DiskANN3, until its background thread has taken the deleted rows out of the graph; \"-\" where the wait was left out. *Rebuilds, s*: those that ended, and the seconds one was running. With fewer than 100 commits p99 is the slowest.\n");
    table("rows per commit", "walk scored on", "arm", "commits", "commit p50 ms", "p99 ms", "rows/s", "CPU us/row", "written bytes/row", "rebuilds, s", "after catching up: s", "CPU us/row", "written bytes/row", "rebuilds, s");
    final List<Object[]> beside = new ArrayList<>();
    for (final int batch : new int[] { 1, 100, 10_000 })
      for (final String arm : writers) {
        final JSONObject w = find(arm, "write", "op", op, "rows_per_commit_wanted", batch);
        if (w == null || w.getLong("rows") == 0 || w.getJSONObject("commit").getInt("count") == 0) {
          problems.add(op + ": no row for " + arm + ", " + batch + " rows per commit");
          continue;
        }
        if (w.getLong("rows_expected") != w.getLong("rows_counted"))
          problems.add(op + ": " + arm + " holds " + w.getLong("rows_counted") + " rows, not " + w.getLong("rows_expected"));
        final JSONObject c = w.getJSONObject("commit");
        final boolean settled = w.getBoolean("settled");
        final String size = w.getInt("rows_per_commit") == batch ? String.valueOf(batch) : w.getInt("rows_per_commit") + " (for " + batch + ")";
        row(size, width(arm), marked(arm), c.getInt("count"), ms(c, "p50_us"), ms(c, "p99_us"), num(w, "rows_per_second"), num(w, "cpu_us_per_row"),
            w.getLong("written_bytes_per_row"), rebuilds(w, ""), settled ? num(w, "settle_seconds") : "-", settled ? num(w, "cpu_us_per_row_settled") : "-",
            settled ? w.getLong("written_bytes_per_row_settled") : "-", settled ? rebuilds(w, "_settled") : "-");
        final JSONObject b = w.getJSONObject("beside");
        final JSONObject other = b.getJSONObject("other_writer");
        final JSONObject searches = b.getJSONObject("search");
        if (other.getInt("count") == 0 || searches.getInt("count") == 0)
          problems.add(op + ": nothing ran beside the writes of " + arm + ", " + batch + " rows per commit");
        beside.add(new Object[] { size, width(arm), marked(arm), num(b, "rows_per_second"), rebuilds(b, ""), ms(w.getJSONObject("other_writer_alone"), "p50_us"),
            ms(other, "p50_us"), ms(other, "p99_us"), ms(other, "max_us"), other.getInt("count"), ms(w.getJSONObject("search_alone"), "p50_us"),
            ms(searches, "p50_us"), ms(searches, "p99_us"), searches.getInt("count") });
      }
    say("\nThe same writes beside a second writer (20 updates of one row a second, of rows nobody else writes) and a searcher (100 a second). Their times count from when they were due, so a wait is in them.\n");
    table("rows per commit", "walk scored on", "arm", "rows/s", "rebuilds, s", "second writer alone p50 ms", "beside: p50 ms", "p99 ms", "slowest ms", "its commits", "search alone p50 ms", "beside: p50 ms", "p99 ms", "searches");
    beside.forEach(this::row);
  }

  private void churn() {
    say("\n## 6. After many changes\n");
    say("Inserts, updates, and deletes in equal shares, 100 to a commit, as fast as they go. *not returned*: live rows (of those searched for) that a search for their own vector does not return at the effort in use; *never*: nor with a beam of 1,000. Rows whose place ten others share are not counted. *outside the graph*: rows JVector still scans one by one.\n");
    table("walk scored on", "arm", "changes", "effort", "recall", "outside the graph", "searched for", "not returned", "never", "deleted returned", "rebuilds, s so far", "rows/s", "commit p50 ms", "p99 ms", "live heap MB", "outside heap MB", "peak heap MB", "peak outside heap MB");
    for (final String arm : writers) {
      int points = 0;
      for (final JSONObject c : lines) {
        if (!phase(c, "churn") || !arm.equals(c.getString("arm")))
          continue;
        points++;
        if (c.getInt("rows_searched_for") == 0)
          problems.add("churn: " + arm + " searched for no rows");
        if (c.getLong("rows_expected") != c.getLong("rows_counted"))
          problems.add("churn: " + arm + " holds " + c.getLong("rows_counted") + " rows, not " + c.getLong("rows_expected"));
        final boolean changes = c.getString("at").equals("changes");
        row(width(arm), marked(arm), c.getInt("changes") + (c.getString("at").equals("settled") ? c.getBoolean("settled") ? ", caught up after " + num(c, "settle_seconds") + " s" : ", not caught up" : ""),
            c.getInt("effort"), r4(c.getDouble("recall")), c.getLong("not_in_graph"), c.getInt("rows_searched_for"), c.getInt("not_returned"),
            c.getInt("never_returned"), c.getInt("deleted_returned"), c.has("rebuilds") ? rebuilds(c, "") : "0", changes ? num(c, "rows_per_second") : "",
            changes ? ms(c.getJSONObject("commit"), "p50_us") : "", changes ? ms(c.getJSONObject("commit"), "p99_us") : "",
            mb(c, "live_heap_after_gc_bytes"), mb(c, "outside_heap_bytes"), mb(c, "peak_heap_used_bytes"), mb(c, "peak_outside_heap_bytes"));
      }
      if (points < Integer.parseInt(args.get("points")) + 2)
        problems.add("churn: " + points + " of the measurements of " + arm + " are there");
    }
  }

  private void open() {
    say("\n## 7. Opening\n");
    say("*right answer*: from the call that opens the database to the first search that returns the row written last. The files were out of the file cache. *written since*: rows inserted after the graph was last built and saved with the database; JVector may have rebuilt and saved its graph meanwhile (*rebuilds before*). A kill is `kill -9`: the operating system goes on, so nothing given to it is lost.\n");
    table("ended by", "written since", "walk scored on", "arm", "rebuilds before", "outside the graph at the end", "close s", "open s", "first answer s", "right answer s", "CPU s", "next 200 searches p50 us", "p99 us", "recall", "graph complete after s", "of it loading the graph file and catching up with the pages s", "live heap MB", "outside heap MB", "peak heap MB", "peak outside heap MB");
    for (final String one : args.get("opens").split(",")) {
      final String end = one.split("-")[0];
      final int rows = Integer.parseInt(one.split("-")[1]);
      for (final String arm : writers) {
        final JSONObject p = find(arm, "prepared", "end", end, "rows", rows);
        final JSONObject o = find(arm, "open", "end", end, "rows", rows);
        if (p == null || o == null) {
          problems.add("open: no row for " + arm + ", " + one);
          continue;
        }
        if (!o.getBoolean("right"))
          problems.add("open: " + arm + ", " + one + " never gave the right answer");
        if (o.getLong("rows_expected") != o.getLong("rows_counted"))
          problems.add("open: " + arm + ", " + one + " holds " + o.getLong("rows_counted") + " rows, not " + o.getLong("rows_expected"));
        final JSONObject l = o.getJSONObject("next_200_searches");
        row(end.equals("kill") ? "kill" : "close", rows, width(arm), marked(arm), p.getLong("rebuilds") + (p.getBoolean("rebuild_running") ? " and one running" : ""),
            p.getLong("not_in_graph"), p.has("close_seconds") ? num(p, "close_seconds") : "-", num(o, "open_seconds"), num(o, "first_answer_seconds"),
            num(o, "first_right_answer_seconds"), num(o, "cpu_seconds"), num(l, "p50_us"), num(l, "p99_us"), r4(o.getDouble("recall")),
            o.getBoolean("caught_up") ? num(o, "caught_up_seconds") : "not within the limit",
            o.has("graph_load_ms") ? String.format(Locale.ROOT, "%.3f", o.getLong("graph_load_ms") / 1000.0) : "-", mb(o, "live_heap_after_gc_bytes"),
            mb(o, "outside_heap_bytes"), mb(o, "peak_heap_used_bytes"), mb(o, "peak_outside_heap_bytes"));
      }
    }
    say("\nThe memory is that after the 200 searches, and the peak since before the open. The peak heap holds garbage not collected yet.\n");
    say("The same database opened and never searched: first without a write, then with single-row commits.\n");
    table("commits", "walk scored on", "arm", "open s", "first commit ms", "next commits p50 ms", "p99 ms", "close s", "graph loaded", "live heap MB", "outside heap MB", "peak heap MB", "peak outside heap MB");
    for (final int rows : new int[] { 0, 100 })
      for (final String arm : writers) {
        JSONObject s = null;
        for (final JSONObject line : lines)
          if (phase(line, "still") && arm.equals(line.getString("arm")) && line.getInt("rows") == rows)
            s = line;
        if (s == null) {
          problems.add("open: no row for " + arm + " without a search, " + rows + " commits");
          continue;
        }
        row(rows, width(arm), arm, num(s, "open_seconds"), rows == 0 ? "-" : ms(s.getJSONObject("first_commit"), "p50_us"), rows == 0 ? "-" : ms(s.getJSONObject("next_commits"), "p50_us"),
            rows == 0 ? "-" : ms(s.getJSONObject("next_commits"), "p99_us"), num(s, "close_seconds"), s.getLong("graph_loaded") < 0 ? "-" : s.getLong("graph_loaded") > 0 ? "yes" : "no",
            mb(s, "live_heap_after_gc_bytes"), mb(s, "outside_heap_bytes"), mb(s, "peak_heap_used_bytes"), mb(s, "peak_outside_heap_bytes"));
      }
  }

  private void filter() {
    say("\n## 9. Search with a filter\n");
    say("DiskANN3 compares the codes of the allowed rows in memory up to 40,000 of them and reads only the best of them, and above that walks the graph with a wider beam; a list no longer than what it ranks it scores whole. JVector scores every allowed row up to 20% of the rows (`vectorIndex.prefilterMaxSelectivity`) and walks the graph above that, skipping the others. The recall is not equal where one scans and the other walks: the walk is measured from the effort of the plain searches upwards until its recall is within .005 of an exact answer. The passing rows are spread at random over the vectors.\n");
    table("rows that pass", "walk scored on", "arm", "how", "effort", "recall", "p50 us", "p99 us", "mean us", "CPU us per search", "searches");
    for (final int percent : new int[] { 1, 10, 50 })
      for (final String arm : arms) {
        int found = 0;
        for (final JSONObject f : lines)
          if (phase(f, "filter") && arm.equals(f.getString("arm")) && f.getInt("percent") == percent && f.getJSONObject("search").getInt("count") > 0) {
            found++;
            final JSONObject l = f.getJSONObject("search");
            row(percent + "%", width(arm), marked(arm), f.getString("way"), f.getInt("effort"), r4(f.getDouble("recall")), num(l, "p50_us"), num(l, "p99_us"),
                num(l, "mean_us"), num(f, "cpu_us_per_search"), l.getInt("count"));
          }
        if (found == 0)
          problems.add("filter: no row for " + arm + ", " + percent + "%");
      }
  }

  private void curves() {
    say("\n## The full curve\n");
    say("One search at a time.\n");
    table("walk scored on", "arm", "effort", "recall", "p50 us", "p99 us", "mean us");
    for (final String arm : arms)
      for (final JSONObject c : lines)
        if (phase(c, "curve") && arm.equals(c.getString("arm"))) {
          final JSONObject l = c.getJSONObject("search");
          row(width(arm), arm, c.getInt("effort"), r4(c.getDouble("recall")), num(l, "p50_us"), num(l, "p99_us"), num(l, "mean_us"));
        }
  }

  private void differences() {
    say("\n## Not like for like\n");
    say("""
        - DiskANN3 ranks its candidates on the stored floats; JVector INT8 returns the scores of its 8-bit values, so its recall has a ceiling, with its vectors in the graph file too (they are written there from the 8-bit values). JVector float has no DiskANN3 counterpart: read it at the same recall, not as the same width.
        - DiskANN3 links are 28 per row after pruning (7/8 of `maxConnections`, 32 at most); JVector's are 32.
        - The heap is the same. DiskANN3 has its graph and codes outside it, JVector inside, so DiskANN3 leaves more of the heap to the page cache.
        - JVector keeps the vectors its searches read in a cache of up to a quarter of the free heap. DiskANN3 has no such cache in the prototype and reads each candidate's record.
        - During CREATE INDEX one thread reads the vectors for DiskANN3 while four insert them. JVector first reads them all on one thread into a build cache of up to a quarter of the heap; its four builders read again what did not fit.
        - DiskANN3 syncs its graph file when it saves; JVector's graph is written without a sync. *on disk* in the build table removes this, the other times contain it.
        - DiskANN3 does not count its native memory in ArcadeDB's budgets, and has no grouped search and no replication.""");
  }

  // ---------------------------------------------------------------- helpers

  private static boolean phase(final JSONObject line, final String phase) {
    return phase.equals(line.getString("phase"));
  }

  private JSONObject last(final String arm, final String phase) {
    JSONObject found = null;
    for (final JSONObject line : lines)
      if (phase(line, phase) && arm.equals(line.getString("arm")))
        found = line;
    return found;
  }

  private JSONObject find(final String arm, final String phase, final String textKey, final String textValue, final String numberKey, final int number) {
    for (final JSONObject line : lines)
      if (phase(line, phase) && arm.equals(line.getString("arm")) && textValue.equals(line.getString(textKey))
          && (numberKey == null || line.getInt(numberKey) == number))
        return line;
    return null;
  }

  private void say(final String line) {
    text.append(line).append('\n');
  }

  private void table(final String... heads) {
    row((Object[]) heads);
    text.append('|').append("---|".repeat(heads.length)).append('\n');
  }

  private void row(final Object... cells) {
    text.append('|');
    for (final Object cell : cells)
      text.append(' ').append(cell).append(" |");
    text.append('\n');
  }

  private static String rebuilds(final JSONObject line, final String suffix) {
    final long count = line.getLong("rebuilds" + suffix);
    final double seconds = line.getDouble("rebuild_seconds" + suffix);
    return count == 0 && seconds == 0 ? "0" : count + ", " + String.format(Locale.ROOT, "%.1f", seconds);
  }

  private static String num(final JSONObject line, final String key) {
    final double value = line.getDouble(key);
    return String.format(Locale.ROOT, value >= 100 ? "%.0f" : value >= 10 ? "%.1f" : "%.3f", value);
  }

  private static String ms(final JSONObject line, final String key) {
    return line.has(key) ? String.format(Locale.ROOT, "%.3f", line.getDouble(key) / 1000) : "-";
  }

  private static String mb(final JSONObject line, final String key) {
    return line.has(key) ? mb(line.getLong(key)) : "-";
  }

  private static String mb(final long bytes) {
    return bytes < 0 ? "-" : String.format(Locale.ROOT, "%.1f", bytes / 1e6);
  }

  private static String r4(final double value) {
    return String.format(Locale.ROOT, "%.4f", value);
  }
}

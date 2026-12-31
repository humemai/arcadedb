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
package com.arcadedb.database;

import com.arcadedb.TestHelper;
import com.arcadedb.engine.BasePage;
import com.arcadedb.engine.LocalBucket;
import com.arcadedb.engine.PageId;
import com.arcadedb.engine.PageManager;
import com.arcadedb.exception.NeedRetryException;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.Vertex;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.arcadedb.database.Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED;
import static com.arcadedb.database.Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Transactions that grow, shrink, delete, and insert random records of a few pages, against a model of what was committed (fork issue
 * #944). A record holds its own number, a version that each change raises by one, the transaction that wrote it, and a text that follows
 * from these three: a lost change gives one version twice, and a torn or a foreign record does not hold its text.
 * <p>
 * A run in turns hands each step to a transaction picked by the seed, on one thread at a time, so a seed gives the same run again. The
 * other runs let the threads go. {@code -Darcadedb.test.growingRecordsSeconds=N} goes on with new seeds for N seconds per test.
 */
@Tag("slow")
class GrowingRecordsStressTest extends TestHelper {
  private static final int      WORKERS          = 4;
  private static final int      LIVE_RECORDS     = 120;
  private static final int      RECORDS_PER_PAGE = 2_048;
  private static final String[] TYPES            = { "d", "v" };

  private enum Kind {INSERT, CHANGE, DELETE}

  private record Change(String type, long uid, int version, Kind kind, RID rid, int length, long from, long to) {
  }

  private record Tx(long id, List<Change> changes) {
  }

  private record Key(String type, long uid) {
  }

  private record Live(long uid, RID rid) {
  }

  private final Map<String, List<Live>>    live      = new HashMap<>();
  private final List<Tx>                   committed = Collections.synchronizedList(new ArrayList<>());
  private final Map<Long, Tx>              unknown   = new ConcurrentHashMap<>();
  private final Map<String, AtomicInteger> seen      = new ConcurrentHashMap<>();
  private final AtomicInteger              ids       = new AtomicInteger();
  private final ThreadLocal<Worker>        worker    = new ThreadLocal<>();
  private volatile boolean                 killed;
  private long                             seed;

  @BeforeEach
  void watchTheRecordsThatFoundNoRoom() {
    TransactionContext.SPILL_TEST_HOOK = new TransactionContext.SpillTestHook() {
      @Override
      public void spilled(final TransactionContext tx, final List<RID> records, final Map<PageId, String> pagesBefore) {
        GrowingRecordsStressTest.this.spilled(tx, records, pagesBefore);
      }

      @Override
      public void chunkReplayed() {
        count("rest written again on a newer page");
      }
    };
  }

  @AfterEach
  void stopWatching() {
    TransactionContext.SPILL_TEST_HOOK = null;
  }

  @Test
  void inTurns() throws Exception {
    forSeeds(1, 30, () -> {
      runInTurns(60);
      verifyNowAndAfterReopen();
    });
    assertThat(seen.keySet()).as("cases that the runs met: " + new TreeMap<>(seen))
        .contains("rest on a rebased page", "rest on a created page", "rest on a page not touched", "two of one page", "beside an insert",
            "rest written again on a newer page");
  }

  @Test
  void atTheSameTime() throws Exception {
    forSeeds(1000, 12, () -> {
      runTogether(30, Integer.MAX_VALUE);
      verifyNowAndAfterReopen();
    });
  }

  @Test
  void killedWhileItRuns() throws Exception {
    final AtomicInteger recoveries = new AtomicInteger();
    factory.registerCallback(DatabaseInternal.CALLBACK_EVENT.DB_NOT_CLOSED, () -> {
      recoveries.incrementAndGet();
      return null;
    });
    forSeeds(2000, 12, () -> {
      // two of three runs keep the pages from the disk, so that the log alone has to give all of them back
      if (seed % 3 != 0)
        keepPagesFromTheDisk();
      runTogether(100_000, 20 + new Random(seed).nextInt(100));
      final int before = recoveries.get();
      reopenDatabase();
      assertThat(recoveries.get()).as("the database was opened from its log").isEqualTo(before + 1);
      verifyNowAndAfterReopen();
    });
  }

  private void keepPagesFromTheDisk() throws ReflectiveOperationException {
    final Method getter = PageManager.class.getDeclaredMethod("getFlushThread");
    getter.setAccessible(true);
    final Object flushThread = getter.invoke(PageManager.INSTANCE);
    final Method suspend = flushThread.getClass().getDeclaredMethod("setSuspended", Database.class, boolean.class);
    suspend.setAccessible(true);
    assertThat(suspend.invoke(flushThread, database, true)).isEqualTo(true);
  }

  private interface Run {
    void run() throws Exception;
  }

  private void forSeeds(final long first, final int count, final Run run) throws Exception {
    final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(Integer.getInteger("arcadedb.test.growingRecordsSeconds", 0));
    seed = first;
    try {
      for (; seed < first + count || System.nanoTime() < until; seed++) {
        freshDatabase();
        run.run();
      }
    } catch (final Throwable e) {
      throw new AssertionError("seed " + seed + ": " + e, e);
    }
  }

  private void freshDatabase() {
    database.drop();
    database = factory.create();
    live.clear();
    committed.clear();
    unknown.clear();
    killed = false;
    database.getSchema().buildDocumentType().withName("d").withTotalBuckets(1).create();
    database.getSchema().buildVertexType().withName("v").withTotalBuckets(1).create();
    database.getSchema().buildEdgeType().withName("e").withTotalBuckets(1).create();
    for (final String type : TYPES)
      live.put(type, new ArrayList<>());
    // pages with half their room free: every third record is deleted again
    final Tx fill = new Tx(ids.incrementAndGet(), new ArrayList<>());
    database.transaction(() -> {
      for (final String type : TYPES)
        for (int i = 0; i < LIVE_RECORDS * 3 / 2; i++)
          insert(fill, type, i % 3 == 0 ? 2_000 : 100 + i * 5);
    });
    published(fill);
    final Tx free = new Tx(ids.incrementAndGet(), new ArrayList<>());
    database.transaction(() -> {
      for (final Change change : fill.changes)
        if (change.length == 2_000) {
          database.lookupByRID(change.rid, true).delete();
          free.changes.add(new Change(change.type, change.uid, 2, Kind.DELETE, change.rid, 0, 0, 0));
        }
    });
    published(free);
  }

  private void runInTurns(final int transactions) throws Exception {
    final ExecutorService[] threads = new ExecutorService[WORKERS];
    final Worker[] workers = new Worker[WORKERS];
    final Random turns = new Random(seed);
    try {
      for (int i = 0; i < WORKERS; i++) {
        threads[i] = Executors.newSingleThreadExecutor();
        workers[i] = new Worker(seed * 100 + i);
      }
      final int before = committed.size();
      while (committed.size() < before + transactions) {
        final int i = turns.nextInt(WORKERS);
        threads[i].submit(workers[i]::step).get(60, TimeUnit.SECONDS);
      }
      for (int i = 0; i < WORKERS; i++)
        threads[i].submit(workers[i]::giveUp).get(60, TimeUnit.SECONDS);
    } finally {
      for (final ExecutorService thread : threads)
        if (thread != null)
          thread.shutdownNow();
    }
  }

  private void runTogether(final int transactionsEach, final int killAfter) throws Exception {
    final List<Thread> threads = new ArrayList<>();
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final int before = committed.size();
    for (int i = 0; i < WORKERS; i++) {
      final Worker one = new Worker(seed * 100 + i);
      final Thread thread = new Thread(() -> {
        try {
          while (!killed && failure.get() == null && one.done < transactionsEach)
            one.step();
          if (!killed)
            one.giveUp();
        } catch (final Throwable e) {
          // whatever a thread meets in a database that is gone under it says nothing
          if (!killed)
            failure.compareAndSet(null, e);
        }
      }, "growing-" + i);
      threads.add(thread);
      thread.start();
    }
    if (killAfter != Integer.MAX_VALUE) {
      while (committed.size() < before + killAfter && failure.get() == null)
        Thread.sleep(1);
      killed = true;
      ((DatabaseInternal) database).kill();
    }
    for (final Thread thread : threads) {
      thread.join(120_000);
      assertThat(thread.isAlive()).as(thread.getName() + " still runs").isFalse();
    }
    if (failure.get() != null)
      throw new AssertionError("a thread failed: " + failure.get(), failure.get());
  }

  /** One stream of transactions: a step begins one, makes one of its changes, or commits it. A conflict runs the same changes again. */
  private final class Worker {
    private final Random seeds;
    private       long   plan;
    private       int    attempts;
    private       Random random;
    private       int    left;
    private       int    theme;
    private       Tx     tx;
    private       int    done;

    private Worker(final long workerSeed) {
      seeds = new Random(workerSeed);
      plan = seeds.nextLong();
    }

    private Void step() {
      worker.set(this);
      try {
        if (tx == null) {
          random = new Random(plan);
          theme = random.nextInt(4);
          left = 1 + random.nextInt(theme <= 1 ? 4 : 10);
          tx = new Tx(ids.incrementAndGet(), new ArrayList<>());
          database.begin(random.nextInt(3) == 0 ? REPEATABLE_READ : READ_COMMITTED);
        } else if (left-- > 0)
          change(tx, theme, random);
        else {
          unknown.put(tx.id, tx);
          database.commit();
          if (killed)
            return null;
          published(tx);
          unknown.remove(tx.id);
          count(attempts > 0 ? "committed after a conflict" : "committed at once");
          next();
        }
      } catch (final NeedRetryException | RecordNotFoundException e) {
        if (killed)
          return null;
        unknown.remove(tx.id);
        count("conflict");
        count("why: " + String.valueOf(e.getMessage()).replaceAll("[0-9]+", "N").replaceAll("\\(v.*|\\. .*", ""));
        if (database.isTransactionActive())
          database.rollback();
        tx = null;
        if (++attempts > 20)
          next();
      }
      return null;
    }

    private void next() {
      tx = null;
      attempts = 0;
      done++;
      plan = seeds.nextLong();
    }

    private Void giveUp() {
      if (database.isTransactionActive())
        database.rollback();
      return null;
    }
  }

  /**
   * One change. Theme 0 grows records of the one page that all transactions of this theme are at, theme 1 begins with records that need
   * pages of their own and goes on like theme 0, and the others mix all changes over all pages.
   */
  private void change(final Tx tx, final int theme, final Random random) {
    final String type = TYPES[random.nextInt(2)];
    if (theme == 1 && tx.changes.isEmpty()) {
      insert(tx, type, 15_000 + random.nextInt(15_000));
      return;
    }
    if (theme <= 1 && random.nextInt(4) > 0) {
      grow(tx, type, pickOfThePage(type, random), 5_000 + random.nextInt(20_000));
      return;
    }
    final int size;
    synchronized (live) {
      size = live.get(type).size();
    }
    final int what = random.nextInt(100);
    if (what < (size < LIVE_RECORDS ? 20 : 6)) {
      insert(tx, type, 50 + random.nextInt(1_000));
      return;
    }
    final Live one = pick(type, random);
    if (what < 32 && type.equals("v")) {
      link(tx, one, pick(type, random));
      return;
    }
    final Document record = load(type, one);
    if (record == null)
      return;
    final int version = record.getInteger("n") + 1;
    if (what < (size > LIVE_RECORDS ? 48 : 38)) {
      if (record instanceof Vertex vertex) {
        final Set<Long> gone = new HashSet<>();
        for (final Edge edge : vertex.getEdges(Vertex.DIRECTION.BOTH))
          if (gone.add(edge.getLong("u")))
            tx.changes.add(new Change("e", edge.getLong("u"), 2, Kind.DELETE, edge.getIdentity(), 0, 0, 0));
      }
      record.delete();
      tx.changes.add(new Change(type, one.uid, version, Kind.DELETE, one.rid, 0, 0, 0));
      return;
    }
    final int now = record.getString("t").length();
    final int length;
    // a record that is long keeps its page from being merged
    if (now > 15_000)
      length = 50 + random.nextInt(1_000);
    else
    if (what < 58)
      length = now + 10 + random.nextInt(1_500);
    else if (what < 72)
      length = now + 2_000 + random.nextInt(12_000);
    else if (what < 75)
      length = 12_000 + random.nextInt(60_000);
    else
      length = 20 + random.nextInt(Math.clamp(now, 100, 2_000));
    write(tx, type, one, record, length);
  }

  private void grow(final Tx tx, final String type, final Live one, final int by) {
    final Document record = load(type, one);
    if (record != null) {
      final int now = record.getString("t").length();
      // what grew gives its room back the next time
      write(tx, type, one, record, now > 4_000 ? 100 + by % 400 : now + by);
    }
  }

  private void write(final Tx tx, final String type, final Live one, final Document record, final int length) {
    final int version = record.getInteger("n") + 1;
    record.modify().set("n", version).set("x", tx.id).set("t", text(one.uid, version, tx.id, length)).save();
    tx.changes.add(new Change(type, one.uid, version, Kind.CHANGE, one.rid, length, 0, 0));
  }

  private void insert(final Tx tx, final String type, final int length) {
    final long uid = ids.incrementAndGet();
    final MutableDocument record = type.equals("v") ? database.newVertex("v") : database.newDocument("d");
    record.set("u", uid).set("n", 1).set("x", tx.id).set("t", text(uid, 1, tx.id, length)).save();
    tx.changes.add(new Change(type, uid, 1, Kind.INSERT, record.getIdentity(), length, 0, 0));
  }

  private void link(final Tx tx, final Live from, final Live to) {
    if (from.uid == to.uid || !(load("v", from) instanceof Vertex out) || !(load("v", to) instanceof Vertex in))
      return;
    final long uid = ids.incrementAndGet();
    final Edge edge = out.newEdge("e", in, "u", uid);
    tx.changes.add(new Change("e", uid, 1, Kind.INSERT, edge.getIdentity(), 0, from.uid, to.uid));
  }

  private Live pick(final String type, final Random random) {
    synchronized (live) {
      final List<Live> all = live.get(type);
      return all.get(random.nextInt(all.size()));
    }
  }

  /** One of the records of the page that has its turn. */
  private Live pickOfThePage(final String type, final Random random) {
    synchronized (live) {
      final List<Live> all = live.get(type);
      final long page = all.get(committed.size() / 12 * 37 % all.size()).rid.getPosition() / RECORDS_PER_PAGE;
      final List<Live> there = all.stream().filter(one -> one.rid.getPosition() / RECORDS_PER_PAGE == page).toList();
      return there.get(random.nextInt(there.size()));
    }
  }

  /** The record, or null when it is gone, also when another one has its place by now. */
  private Document load(final String type, final Live one) {
    final Document record;
    try {
      record = database.lookupByRID(one.rid, true).asDocument();
    } catch (final RecordNotFoundException e) {
      return null;
    }
    return record.getTypeName().equals(type) && assertWhole(record).getLong("u") == one.uid ? record : null;
  }

  private void published(final Tx tx) {
    committed.add(tx);
    synchronized (live) {
      for (final Change change : tx.changes) {
        final List<Live> all = live.get(change.type);
        if (all == null)
          continue;
        if (change.kind == Kind.INSERT)
          all.add(new Live(change.uid, change.rid));
        else if (change.kind == Kind.DELETE)
          all.removeIf(one -> one.uid == change.uid);
      }
    }
  }

  private void count(final String what) {
    seen.computeIfAbsent(what, k -> new AtomicInteger()).incrementAndGet();
  }

  private static String text(final long uid, final int version, final long tx, final int length) {
    final Random random = new Random(uid * 1_000_003 + version * 31L + tx * 7_919);
    final StringBuilder text = new StringBuilder(length);
    while (text.length() < length)
      text.append((char) ('a' + random.nextInt(26)));
    return text.toString();
  }

  private static Document assertWhole(final Document record) {
    final String text = record.getString("t");
    if (!text.equals(text(record.getLong("u"), record.getInteger("n"), record.getLong("x"), text.length())))
      throw new AssertionError("record " + record.getIdentity() + " is torn: u=" + record.getLong("u") + " n=" + record.getInteger("n") + " x="
          + record.getLong("x") + " length=" + text.length());
    return record;
  }

  // WHERE THE REST OF A RECORD WENT

  private void spilled(final TransactionContext tx, final List<RID> records, final Map<PageId, String> pagesBefore) {
    final Worker one = worker.get();
    if (one == null || one.tx == null)
      return;
    final Set<PageId> homes = new HashSet<>();
    for (final RID rid : records) {
      final LocalBucket bucket = (LocalBucket) database.getSchema().getBucketById(rid.getBucketId());
      final PageId home = new PageId(database, rid.getBucketId(), (int) (rid.getPosition() / bucket.getMaxRecordsInPage()));
      if (!homes.add(home))
        count("two of one page");
      for (final Change change : one.tx.changes)
        if (change.kind == Kind.INSERT && change.rid.getBucketId() == rid.getBucketId()
            && change.rid.getPosition() / bucket.getMaxRecordsInPage() == home.getPageNumber()) {
          count("beside an insert");
          break;
        }
      for (final PageId page : pagesOfTheRest(tx, bucket, rid)) {
        final String before = pagesBefore.get(page);
        count(before != null ? "rest on " + (before.equals("own") ? "an own" : "a " + before) + " page" :
            page.getPageNumber() < committedPages(bucket) ? "rest on a page not touched" : "rest on a new page");
      }
    }
  }

  private int committedPages(final LocalBucket bucket) {
    try {
      return (int) (((DatabaseInternal) database).getFileManager().getFile(bucket.getFileId()).getSize() / bucket.getPageSize());
    } catch (final IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private List<PageId> pagesOfTheRest(final TransactionContext tx, final LocalBucket bucket, final RID rid) {
    try {
      final Method decode = LocalBucket.class.getDeclaredMethod("decodeNextChunkLink", long.class);
      decode.setAccessible(true);
      final List<PageId> pages = new ArrayList<>();
      long position = rid.getPosition();
      while (true) {
        final PageId id = new PageId(database, bucket.getFileId(), (int) (position / bucket.getMaxRecordsInPage()));
        if (position != rid.getPosition())
          pages.add(id);
        final BasePage page = tx.getPage(id, bucket.getPageSize());
        final int offset = (int) page.readUnsignedInt(2 + (int) (position % bucket.getMaxRecordsInPage()) * 4);
        final long[] marker = page.readNumberAndSize(offset);
        if (marker[0] != LocalBucket.FIRST_CHUNK && marker[0] != LocalBucket.NEXT_CHUNK)
          return pages;
        final long next = page.readLong((int) (offset + marker[1] + 4));
        if (next == 0)
          return pages;
        position = (long) decode.invoke(null, next);
      }
    } catch (final ReflectiveOperationException | IOException e) {
      throw new IllegalStateException(e);
    }
  }

  // THE MODEL

  private void verifyNowAndAfterReopen() {
    verify("after the run");
    reopenDatabase();
    verify("after close and open");
  }

  /** The database holds what the committed transactions wrote, and each transaction that was in its commit at the kill either whole or not. */
  private void verify(final String when) {
    final Map<Key, String> actual = read();
    final List<Tx> maybe = new ArrayList<>(unknown.values());
    AssertionError first = null;
    for (int subset = 0; subset < 1 << maybe.size(); subset++) {
      final List<Tx> all = new ArrayList<>(committed);
      for (int i = 0; i < maybe.size(); i++)
        if ((subset & 1 << i) != 0)
          all.add(maybe.get(i));
      try {
        assertThat(actual).as(when).isEqualTo(expected(all));
        first = null;
        if (!maybe.isEmpty())
          count("in their commit at the kill, " + (subset == 0 ? "none" : "some") + " kept");
        break;
      } catch (final AssertionError e) {
        if (first == null)
          first = e;
      }
    }
    if (first != null)
      throw first;

    try (final ResultSet check = database.command("sql", "check database")) {
      final Result result = check.next();
      assertThat(result.<Number>getProperty("totalErrors").longValue()).as(when + ": " + result.toJSON()).isZero();
      assertThat(result.<Number>getProperty("autoFix").longValue()).as(when).isZero();
      assertThat(result.<Collection<?>>getProperty("warnings")).as(when).isEmpty();
    }
  }

  private static Map<Key, String> expected(final List<Tx> transactions) {
    final Map<Key, List<Change>> history = new HashMap<>();
    final Map<Key, Map<Integer, Long>> writers = new HashMap<>();
    for (final Tx tx : transactions)
      for (final Change change : tx.changes) {
        final Key key = new Key(change.type, change.uid);
        if (change.kind == Kind.DELETE && change.type.equals("e") && writers.getOrDefault(key, Map.of()).containsKey(change.version))
          // the model lists the edges of a vertex before it deletes the vertex. Under READ_COMMITTED another transaction can delete the other
          // vertex in between, and its edge with it: both commit, and the delete finds one edge less. That the edge is gone once is checked below
          continue;
        history.computeIfAbsent(key, k -> new ArrayList<>()).add(change);
        final Long other = writers.computeIfAbsent(key, k -> new HashMap<>()).put(change.version, tx.id);
        assertThat(other).as("lost change: version " + change.version + " of " + key + " was committed by " + other + " and by " + tx.id).isNull();
      }
    final Map<Key, String> expected = new HashMap<>();
    history.forEach((key, changes) -> {
      changes.sort(Comparator.comparingInt(Change::version));
      final Change last = changes.getLast();
      assertThat(changes.size()).as("versions of " + key).isEqualTo(last.version);
      if (last.kind != Kind.DELETE)
        expected.put(key, last.type.equals("e") ? last.rid + " " + last.from + ">" + last.to :
            changes.getFirst().rid + " version " + last.version + " by " + writers.get(key).get(last.version) + " length " + last.length);
    });
    // the delete of a vertex takes the edges that it has then, also one that was committed after the model listed them (READ_COMMITTED)
    history.forEach((key, changes) -> {
      if (key.type.equals("e") && !(expected.containsKey(new Key("v", changes.getFirst().from)) && expected.containsKey(new Key("v", changes.getFirst().to))))
        expected.remove(key);
    });
    return expected;
  }

  /** All records, by scan, each compared with what its RID gives. */
  private Map<Key, String> read() {
    final Map<Key, String> all = new HashMap<>();
    final Map<Long, Set<Long>> out = new HashMap<>();
    final Map<Long, Set<Long>> in = new HashMap<>();
    database.transaction(() -> {
      for (final String type : TYPES) {
        int scanned = 0;
        for (final var it = database.iterateType(type, false); it.hasNext(); scanned++) {
          final Document record = assertWhole(it.next().asDocument());
          final String found = describe(record);
          assertThat(describe(assertWhole(database.lookupByRID(record.getIdentity(), true).asDocument()))).isEqualTo(found);
          assertThat(all.put(new Key(type, record.getLong("u")), found)).as("record " + found + " is there twice").isNull();
          if (record instanceof Vertex vertex) {
            vertex.getEdges(Vertex.DIRECTION.OUT).forEach(e -> add(out, vertex, e));
            vertex.getEdges(Vertex.DIRECTION.IN).forEach(e -> add(in, vertex, e));
          }
        }
        assertThat(database.countType(type, false)).as("count of " + type).isEqualTo(scanned);
      }
      int edges = 0;
      for (final var it = database.iterateType("e", false); it.hasNext(); edges++) {
        final Edge edge = it.next().asEdge();
        final long uid = edge.getLong("u");
        final long from = edge.getOutVertex().getLong("u");
        final long to = edge.getInVertex().getLong("u");
        assertThat(out.getOrDefault(from, Set.of())).as("edges out of " + from).contains(uid);
        assertThat(in.getOrDefault(to, Set.of())).as("edges into " + to).contains(uid);
        all.put(new Key("e", uid), edge.getIdentity() + " " + from + ">" + to);
      }
      assertThat(out.values().stream().mapToInt(Set::size).sum()).as("edges in the lists of their first vertex").isEqualTo(edges);
      assertThat(in.values().stream().mapToInt(Set::size).sum()).as("edges in the lists of their second vertex").isEqualTo(edges);
      assertThat(database.countType("e", false)).isEqualTo(edges);
    });
    return all;
  }

  private static void add(final Map<Long, Set<Long>> lists, final Vertex vertex, final Edge edge) {
    assertThat(lists.computeIfAbsent(vertex.getLong("u"), k -> new HashSet<>()).add(edge.getLong("u"))).as("edge twice in one list").isTrue();
  }

  private static String describe(final Document record) {
    return record.getIdentity() + " version " + record.getInteger("n") + " by " + record.getLong("x") + " length " + record.getString("t").length();
  }
}

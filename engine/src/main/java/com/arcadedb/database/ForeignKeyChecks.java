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

import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.graph.Vertex;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.ForeignKeyException;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.index.IndexCursor;
import com.arcadedb.index.IndexInternal;
import com.arcadedb.index.StaleIndexException;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.schema.ForeignKeys;
import com.arcadedb.security.SecurityHelper;
import com.arcadedb.utility.IntHashSet;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * What the foreign keys of a transaction still have to check (fork issue #228). Every change of an index that holds a key leaves a
 * note: a referring record took a key, or a referenced record lost one. A note names a key value, and the check reads the state of
 * that value, so a write that was taken back leaves a note that finds nothing to refuse.
 * <ol>
 * <li>{@link #checkStatement}, at the end of a statement of the {@code postgresql} language and at the start of every commit,
 * runs the referential actions and checks the view of the transaction: {@link ForeignKeyException}. A statement does not run
 * a check that another language left and that only reads: see {@link #holdEarlierChecks()}.</li>
 * <li>{@link #checkCommitted()}, inside the commit and under its file locks, reads the committed state again, because the page
 * versions do not see that one transaction removed a key while another added a record that refers to it. The commit of a
 * transaction that adds a referring record locks the bucket file of the referenced record ({@link #referencedFiles()}), which
 * a transaction that deletes or changes that record writes: the two commits run one after the other, and the second one is
 * refused with a {@link ConcurrentModificationException}.</li>
 * </ol>
 */
final class ForeignKeyChecks {
  /** The most rounds of referential actions one check runs: only a cycle of {@code ON UPDATE CASCADE} gets there. */
  private static final int MAX_ROUNDS = 1_000_000;

  private record Id(String type, String name, boolean referencedSide, TransactionIndexContext.ComparableKey value) {
  }

  /**
   * @param value the key, in the types of the index that changed
   */
  private record Note(boolean referencedSide, Object[] value, Left left) {
    /** The key as it was when it was noted last, or as the commit found it, see {@link #resolveAgain()}. */
    ForeignKeys.Resolved key() {
      return left.key;
    }

    /** For the referenced side, the records that lost the key, else the last record that took it. */
    Set<RID> records() {
      return left.records;
    }

    /** Whether nothing of it is left: its table can be gone then, with the indexes that the key names. */
    boolean isTakenBack() {
      return left.times == 0;
    }
  }

  /** What is left to look at. */
  private static final class Left {
    private       ForeignKeys.Resolved key;
    private final Set<RID> records = new LinkedHashSet<>(1);
    /** how often the key was noted, but for what was taken back */
    private       int      times;
    /** where in {@link #steps} its last step is, -1 for none */
    private       int      lastStep = -1;
    /** for the referring side, whether a row was left without its relationship because no record held the key yet */
    private       boolean  missed;
  }

  /** What was left before a change, to go back to. */
  private record Step(Left left, ForeignKeys.Resolved key, List<RID> records, int times) {
  }

  /** The records that the changes of this transaction add to a key of an index, and take from it. */
  private record Changes(Set<RID> added, Set<RID> removed) {
  }

  private final DatabaseInternal        database;
  private final TransactionIndexContext changes;
  private final Map<Id, Note>           all     = new LinkedHashMap<>();
  // In this map and the next, entries are only added: what takes some out makes a new map, which leaves the one a mark holds as
  // it was (fork issue #958)
  private       Map<Id, Note>           pending = new LinkedHashMap<>();
  // what is checked later than the statement that wrote it, its actions run
  private       Map<Id, Note>           postponed = new LinkedHashMap<>();
  // what a statement of the postgresql language found waiting and left for the commit; entries are only added, as above
  private       Map<Id, Note>           held      = new LinkedHashMap<>();
  private final IntHashSet              files   = new IntHashSet();
  // the changes of what is left, the first one of each note since the last mark: a mark is all that is gone back to
  private final List<Step>              steps  = new ArrayList<>();
  private       int                     marked;
  // whether there can be a mark to go back to; a first note can be made after the mark, which holds nothing then
  private       boolean                 keepsSteps = true;

  // whether the indexes that another session made while this transaction is open find its records, which they do from the commit on
  private       boolean                 findsOwnRows;

  ForeignKeyChecks(final DatabaseInternal database, final TransactionIndexContext changes) {
    this.database = database;
    this.changes = changes;
  }

  void note(final ForeignKeys.Resolved key, final boolean referencedSide, final Object[] value, final RID rid) {
    for (final Object part : value)
      if (part == null)
        // MATCH SIMPLE: a key with a null is not checked
        return;
    final Id id = new Id(key.type(), key.key().name(), referencedSide, new TransactionIndexContext.ComparableKey(value));
    Note note = all.get(id);
    if (note == null) {
      note = new Note(referencedSide, value.clone(), new Left());
      all.put(id, note);
    }
    step(note.left());
    // another one after a change of the schema: ALTER CONSTRAINT, or an index of the key that was made again
    note.left().key = key;
    note.left().times++;
    if (!referencedSide)
      note.records().clear();
    if (rid != null)
      note.records().add(rid);
    pending.put(id, note);
  }

  /** No record held the value when a relationship of the key was to be made: the check makes it when it finds one. */
  void missed(final ForeignKeys.Resolved key, final Object[] value) {
    final Note note = all.get(new Id(key.type(), key.key().name(), false, new TransactionIndexContext.ComparableKey(value)));
    if (note != null)
      note.left().missed = true;
  }

  /** Whether {@code rid} is a record of the referenced table of the key that holds the value. */
  static boolean holdsReferenced(final DatabaseInternal database, final ForeignKeys.Resolved key, final RID rid,
      final Object[] value) {
    try {
      final Document row = (Document) database.lookupByRID(rid, true);
      return row.getType().instanceOf(key.key().referencedType())
          && holds(key.referencedIndex(), valueOf(row, key.referencedIndex().getPropertyNames()), value);
    } catch (final RecordNotFoundException e) {
      return false;
    }
  }

  /** How much waited to be checked, and how much was acted on, when {@link #mark()} was called. */
  record Mark(Map<Id, Note> postponed, int postponedSize, Map<Id, Note> pending, int pendingSize, Map<Id, Note> held,
      int heldSize, int steps) {
  }

  /** The checks that wait now, or null for none: a statement that is taken back leaves no other (fork issue #958). */
  Mark mark() {
    keepsSteps = true;
    marked = steps.size();
    return postponed.isEmpty() && pending.isEmpty() && held.isEmpty() && steps.isEmpty() ? null
        : new Mark(postponed, postponed.size(), pending, pending.size(), held, held.size(), steps.size());
  }

  /** To be called before what is left changes. */
  private void step(final Left left) {
    if (!keepsSteps || left.lastStep >= marked)
      return;
    left.lastStep = steps.size();
    steps.add(new Step(left, left.key, List.copyOf(left.records), left.times));
  }

  /** No mark is gone back to any more: a transaction of many statements does not keep the steps of each. */
  void endMarks() {
    keepsSteps = false;
    for (final Step step : steps)
      step.left().lastStep = -1;
    steps.clear();
    marked = 0;
  }

  void restore(final Mark mark) {
    // records that lost a key in what is taken back did not lose it, and their ids can be given to other records
    while (steps.size() > (mark == null ? 0 : mark.steps())) {
      final Step last = steps.removeLast();
      last.left().key = last.key();
      last.left().records.clear();
      last.left().records.addAll(last.records());
      last.left().times = last.times();
      last.left().lastStep = -1;
    }
    marked = steps.size();
    postponed = mark == null ? new LinkedHashMap<>() : truncate(mark.postponed(), mark.postponedSize());
    pending = mark == null ? new LinkedHashMap<>() : truncate(mark.pending(), mark.pendingSize());
    held = mark == null ? new LinkedHashMap<>() : truncate(mark.held(), mark.heldSize());
  }

  private static Map<Id, Note> truncate(final Map<Id, Note> notes, final int size) {
    int position = 0;
    for (final var entries = notes.keySet().iterator(); entries.hasNext(); position++) {
      entries.next();
      if (position >= size)
        entries.remove();
    }
    return notes;
  }

  /**
   * Gives every note the indexes that its key has now. Another session can drop an index of a key and create it again while this
   * transaction is open, which {@code REBUILD INDEX} does on a replicated database. Only for the commit, which has queued what this
   * transaction wrote for the new index by then: before it, the new index does not find the records of this transaction.
   */
  void resolveAgain() {
    findsOwnRows = true;
    final ForeignKeys keys = database.getSchema().getEmbedded().getForeignKeys();
    for (final Note note : all.values())
      if (!note.isTakenBack() && (note.key().referringIndex().isDropped() || note.key().referencedIndex().isDropped())) {
        final ForeignKeys.Resolved now = keys.find(note.key().type(), note.key().key().name());
        if (now == null)
          throw conflict(note);
        note.left().key = now;
      }
  }

  /**
   * Whether an index of the key was made by another session after this transaction wrote to its table. A lookup then does not say what
   * this transaction wrote: the record that is missing can be its own (fork issue #1017).
   */
  private boolean missesOwnRows(final Note note) {
    final TransactionContext tx = database.getTransaction();
    return !findsOwnRows && (tx.owesEntriesOf(note.key().referencedIndex()) || tx.owesEntriesOf(note.key().referringIndex()));
  }

  /** Whether a check of the key, or of the table of the name, is still to come. */
  boolean isPostponed(final String typeName) {
    for (final Note note : postponed.values())
      // either table of the key: a change of the schema of the other one would leave the check nothing to read
      if (typeName.equals(note.key().key().referencedType()) || typeName.equals(note.key().type()))
        return true;
    return false;
  }

  /**
   * Checks what {@code later} no longer puts off, with what changed since the last call: at the commit, and when
   * {@code SET CONSTRAINTS} makes a key immediate.
   */
  void checkPostponed(final Predicate<ForeignKey> later) {
    final Map<Id, Note> due = new LinkedHashMap<>();
    final Map<Id, Note> waiting = new LinkedHashMap<>();
    postponed.forEach((id, note) -> (later.test(note.key().key()) ? waiting : due).put(id, note));
    postponed = waiting;
    // in the order in which it was written, which says whose violation is told
    final boolean putOff = !due.isEmpty();
    due.putAll(pending);
    pending = due;
    try {
      checkStatement(later);
    } catch (final ForeignKeyException e) {
      if (putOff)
        e.markPutOff();
      throw e;
    }
  }

  /**
   * Called before a statement of the {@code postgresql} language writes. What waits from before and only reads is checked now,
   * and what does not hold is left for the commit, so that the statement does not report what another language broke (fork issue
   * #1105). What has a referential action, and what {@code later} puts off, stays for the end of the statement.
   */
  void holdEarlierChecks(final Predicate<ForeignKey> later) {
    if (pending.isEmpty())
      return;
    final Map<Id, Note> waiting = new LinkedHashMap<>();
    for (final Map.Entry<Id, Note> entry : pending.entrySet()) {
      final Note note = entry.getValue();
      if (!onlyReads(note) || later.test(note.key().key())) {
        waiting.put(entry.getKey(), note);
        continue;
      }
      // as act() leaves a note: an action that the key gets later does not find the rows that lost the value before
      if (note.referencedSide() && !note.records().isEmpty()) {
        step(note.left());
        note.records().clear();
      }
      try {
        verify(note);
      } catch (final ForeignKeyException e) {
        held.put(entry.getKey(), note);
      } catch (final StaleIndexException e) {
        throw e.asWriteConflict();
      }
    }
    pending = waiting;
  }

  /** For the commit, which checks what every statement left to it. */
  void releaseHeldChecks() {
    if (held.isEmpty())
      return;
    final Map<Id, Note> due = new LinkedHashMap<>(held);
    due.putAll(pending);
    pending = due;
    held = new LinkedHashMap<>();
  }

  private static boolean onlyReads(final Note note) {
    final ForeignKey key = note.key().key();
    return !note.referencedSide()
        || key.onDelete() == ForeignKey.Action.NO_ACTION && key.onUpdate() == ForeignKey.Action.NO_ACTION;
  }

  /**
   * Runs the referential actions of what changed since the last call, then checks it, in the view of the transaction, but for the
   * keys that {@code later} puts off: their actions run all the same, and {@code RESTRICT} is never put off.
   */
  void checkStatement(final Predicate<ForeignKey> later) {
    final Map<Id, Note> checking = new LinkedHashMap<>();
    try {
      for (int round = 0; !pending.isEmpty(); round++) {
        if (round == MAX_ROUNDS)
          throw new ForeignKeyException("54001", "The referential actions of the foreign keys do not come to an end");
        final Map<Id, Note> batch = pending;
        pending = new LinkedHashMap<>();
        checking.putAll(batch);
        act(batch.values());
      }
      for (final Map.Entry<Id, Note> entry : checking.entrySet())
        if (later.test(entry.getValue().key().key()))
          postponed.put(entry.getKey(), entry.getValue());
        else
          verify(entry.getValue());
    } catch (final RuntimeException e) {
      // a caller that goes on is refused again at its commit, unless what it wrote was taken back
      pending.putAll(checking);
      // another session dropped an index of the key: the transaction can run again
      throw e instanceof StaleIndexException stale ? stale.asWriteConflict() : e;
    }
  }

  /** Every action of a round is read from the state before any of them is applied: two rows may swap their keys. */
  private void act(final Collection<Note> batch) {
    final List<Runnable> actions = new ArrayList<>();
    for (final Note note : batch) {
      if (!note.referencedSide())
        continue;
      final ForeignKey key = note.key().key();
      final TypeIndex referenced = note.key().referencedIndex();
      // each loss of a key is acted on once: a later one finds other records under the key
      final List<RID> removed = List.copyOf(note.records());
      if (!removed.isEmpty())
        step(note.left());
      note.records().clear();
      for (final RID rid : removed) {
        final Document row = load(rid);
        final Object[] now = row == null ? null : valueOf(row, referenced.getPropertyNames());
        if (now != null && holds(referenced, now, note.value()))
          continue;
        final ForeignKey.Action action = row == null ? key.onDelete() : key.onUpdate();
        if (action == ForeignKey.Action.NO_ACTION)
          continue;
        if (missesOwnRows(note))
          throw conflict(note);
        final List<RID> referring = find(note.key().referringIndex(), note.value(), Integer.MAX_VALUE);
        if (referring.isEmpty())
          continue;
        if (action == ForeignKey.Action.RESTRICT)
          throw new ForeignKeyException("23001", "update or delete on table \"" + key.referencedType()
              + "\" violates RESTRICT setting of foreign key constraint \"" + key.name() + "\" on table \"" + note.key().type()
              + "\": Key " + text(referenced.getPropertyNames(), note.value()) + " is referenced from table \"" + note.key().type()
              + "\".");
        // another row has taken the key of the deleted one: the referring rows refer to it
        if (row == null && !find(referenced, note.value(), 1).isEmpty())
          continue;
        final List<String> columns = note.key().referringIndex().getPropertyNames();
        for (final RID child : referring)
          if (action == ForeignKey.Action.CASCADE && row == null)
            actions.add(() -> delete(child));
          else
            actions.add(() -> assign(child, columns, action == ForeignKey.Action.SET_NULL ? null : now));
      }
    }
    for (final Runnable action : actions)
      action.run();
  }

  private void delete(final RID rid) {
    final Document row = load(rid);
    if (row == null)
      return;
    if (row instanceof Vertex vertex)
      requireNoLinkKeeps(vertex);
    database.deleteRecord(row);
  }

  /**
   * The engine deletes the edges of a vertex with it. An end of a link table of the {@code postgresql} language that says
   * {@code NO ACTION} or {@code RESTRICT} keeps its row, also from a delete that cascades to it (fork issue #1138). Refused too
   * when another action of the same statement would have deleted the link, which PostgreSQL accepts.
   */
  private void requireNoLinkKeeps(final Vertex vertex) {
    for (final Vertex.DIRECTION direction : List.of(Vertex.DIRECTION.OUT, Vertex.DIRECTION.IN)) {
      final String rule = direction == Vertex.DIRECTION.OUT ? EdgeEndpoints.SOURCE_ON_DELETE_KEY
          : EdgeEndpoints.TARGET_ON_DELETE_KEY;
      // only the edge types that have such a rule are walked
      final String[] kept = database.getSchema().getTypes().stream()
          .filter(type -> type instanceof EdgeType && type.getCustomValue(rule) != null
              && !"CASCADE".equalsIgnoreCase(type.getCustomValue(rule).toString()))
          .map(DocumentType::getName)
          .toArray(String[]::new);
      // one type at a time: its edges may be of a subtype, which declares no rule of its own
      for (final String link : kept)
        if (vertex.getEdges(direction, link).iterator().hasNext()) {
          final boolean restrict = "RESTRICT".equalsIgnoreCase(
              database.getSchema().getType(link).getCustomValue(rule).toString());
          throw new ForeignKeyException(restrict ? "23001" : "23503", "delete on table \"" + vertex.getTypeName()
              + "\" violates a foreign key constraint on table \"" + link + "\". Detail: Key is still referenced from table \""
              + link + "\".");
        }
    }
  }

  private void assign(final RID rid, final List<String> columns, final Object[] values) {
    final Document row = load(rid);
    if (row == null)
      return;
    final MutableDocument changed = row.modify();
    for (int i = 0; i < columns.size(); i++)
      changed.set(columns.get(i), values == null ? null : values[i]);
    changed.save();
  }

  private void verify(final Note note) {
    final ForeignKey key = note.key().key();
    if (!isTaken(note) && find(note.key().referringIndex(), note.value(), 1).isEmpty())
      return;
    if (!note.referencedSide())
      // asked before the lookup, whose answer says whether the referenced table holds the value (fork issue #359)
      SecurityHelper.requireReadOfTable(database, database.getSchema().getType(key.referencedType()), true, key.referencedType());
    if (note.left().missed && !find(note.key().referencedIndex(), note.value(), 1).isEmpty()) {
      // under READ COMMITTED, another session committed the referenced record after the row was written (fork issue #1137)
      note.left().missed = false;
      ForeignKeyRelationships.targetFound(database, note.key(), note.value());
      return;
    }
    if (!find(note.key().referencedIndex(), note.value(), 1).isEmpty())
      return;
    if (missesOwnRows(note))
      throw conflict(note);
    if (note.referencedSide())
      throw new ForeignKeyException("23503", "update or delete on table \"" + key.referencedType()
          + "\" violates foreign key constraint \"" + key.name() + "\" on table \"" + note.key().type() + "\": Key " + text(
          note.key().referencedIndex().getPropertyNames(), note.value()) + " is still referenced from table \"" + note.key().type()
          + "\".");
    throw new ForeignKeyException("23503", "insert or update on table \"" + note.key().type()
        + "\" violates foreign key constraint \"" + key.name() + "\": Key " + text(note.key().referringIndex().getPropertyNames(),
        note.value()) + " is not present in table \"" + key.referencedType() + "\".");
  }

  /**
   * Whether the record that took the key last still has it. Asked before the index of the referring columns, which reads all entries of
   * the key to answer, one for each row that refers to the same record (fork issue #975).
   */
  private boolean isTaken(final Note note) {
    if (note.referencedSide())
      return false;
    final TypeIndex referring = note.key().referringIndex();
    for (final RID rid : note.records()) {
      final Document row = load(rid);
      if (row != null && holds(referring, valueOf(row, referring.getPropertyNames()), note.value()))
        return true;
    }
    return false;
  }

  /**
   * The bucket files of the referenced records that the commit has to lock beside the ones it writes. Read in the view of the
   * transaction, so before the commit leaves the state in which it can write.
   */
  IntHashSet referencedFiles() {
    // a record that lost a key was written, so its file is locked already
    for (final Note note : all.values())
      if (!note.isTakenBack() && !note.referencedSide() && !changesOf(note.key().referringIndex(), note.value()).added().isEmpty()
          && changesOf(note.key().referencedIndex(), note.value()).added().isEmpty())
        for (final RID rid : find(note.key().referencedIndex(), note.value(), Integer.MAX_VALUE))
          files.add(rid.getBucketId());
    return files;
  }

  /** The second check, under the file locks of the commit, against what is committed now. */
  void checkCommitted() {
    // a transaction of its own reads the pages as they are committed, whatever this one holds
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
    try {
      for (final Note note : all.values())
        if (note.isTakenBack())
          continue;
        else if (note.referencedSide())
          checkRemovedKey(note);
        else
          checkTakenKey(note);
    } finally {
      database.rollback();
    }
  }

  private void checkTakenKey(final Note note) {
    if (changesOf(note.key().referringIndex(), note.value()).added().isEmpty())
      return;
    final Changes referenced = changesOf(note.key().referencedIndex(), note.value());
    if (!referenced.added().isEmpty())
      // the referenced record is this transaction's own
      return;
    for (final RID rid : find(note.key().referencedIndex(), note.value(), Integer.MAX_VALUE))
      // a record in a file that is not locked can go away before this commit is over
      if (!referenced.removed().contains(rid) && files.contains(rid.getBucketId()))
        return;
    throw conflict(note);
  }

  private void checkRemovedKey(final Note note) {
    final ForeignKey key = note.key().key();
    final Changes referenced = changesOf(note.key().referencedIndex(), note.value());
    if (referenced.added().containsAll(referenced.removed()))
      return;
    final boolean restrict = key.onDelete() == ForeignKey.Action.RESTRICT || key.onUpdate() == ForeignKey.Action.RESTRICT;
    if (!restrict) {
      if (!referenced.added().isEmpty())
        return;
      for (final RID rid : find(note.key().referencedIndex(), note.value(), Integer.MAX_VALUE))
        if (!referenced.removed().contains(rid))
          return;
    }
    final Set<RID> removed = changesOf(note.key().referringIndex(), note.value()).removed();
    for (final RID rid : find(note.key().referringIndex(), note.value(), Integer.MAX_VALUE))
      if (!removed.contains(rid))
        throw conflict(note);
  }

  private static ConcurrentModificationException conflict(final Note note) {
    return new ConcurrentModificationException("A concurrent transaction changed a record or an index that the foreign key '"
        + note.key().key().name() + "' of type '" + note.key().type() + "' depends on. Please retry the operation");
  }

  /** What this transaction has queued for a key of an index, over all the buckets of its type. */
  private Changes changesOf(final TypeIndex index, final Object[] value) {
    final Set<RID> added = new HashSet<>(2);
    final Set<RID> removed = new HashSet<>(2);
    for (final IndexInternal bucketIndex : index.getIndexesOnBuckets()) {
      final var keys = changes.getIndexKeys(bucketIndex.getName());
      if (keys == null)
        continue;
      final var entries = keys.get(new TransactionIndexContext.ComparableKey(bucketIndex.convertLookupKeys(value)));
      if (entries == null)
        continue;
      for (final TransactionIndexContext.IndexKey entry : entries.values()) {
        if (entry.operation == TransactionIndexContext.IndexKey.IndexKeyOperation.REMOVE) {
          if (entry.rid != null)
            removed.add(entry.rid);
        } else if (entry.rid != null)
          added.add(entry.rid);
        if (entry.oldRid != null)
          removed.add(entry.oldRid);
      }
    }
    return new Changes(added, removed);
  }

  /** The records that the current transaction reads under a key of an index, up to {@code limit}. */
  private List<RID> find(final TypeIndex index, final Object[] value, final int limit) {
    final List<RID> found = new ArrayList<>(1);
    try (final IndexCursor cursor = index.get(value)) {
      while (found.size() < limit && cursor.hasNext()) {
        final RID rid = cursor.next().getIdentity();
        if (load(rid) != null)
          found.add(rid);
      }
    } catch (final IllegalArgumentException e) {
      // a value that the types of the index cannot hold is the key of no record
      return List.of();
    }
    return found;
  }

  private Document load(final RID rid) {
    try {
      return (Document) database.lookupByRID(rid, true);
    } catch (final RecordNotFoundException e) {
      return null;
    }
  }

  private static Object[] valueOf(final Document row, final List<String> properties) {
    final Object[] value = new Object[properties.size()];
    for (int i = 0; i < value.length; i++) {
      value[i] = row.get(properties.get(i));
      if (value[i] == null)
        return value;
    }
    return value;
  }

  /** Whether the values a record has now are the key that a note names. */
  private static boolean holds(final TypeIndex index, final Object[] now, final Object[] key) {
    for (final Object part : now)
      if (part == null)
        return false;
    return new TransactionIndexContext.ComparableKey(index.convertLookupKeys(now)).equals(
        new TransactionIndexContext.ComparableKey(index.convertLookupKeys(key)));
  }

  private static String text(final List<String> columns, final Object[] value) {
    final String values = Arrays.toString(value);
    return "(" + String.join(", ", columns) + ")=(" + values.substring(1, values.length() - 1) + ")";
  }
}

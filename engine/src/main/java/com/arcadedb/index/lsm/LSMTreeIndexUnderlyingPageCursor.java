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
package com.arcadedb.index.lsm;

import com.arcadedb.database.Binary;
import com.arcadedb.database.RID;
import com.arcadedb.engine.BasePage;
import com.arcadedb.engine.PageId;

import java.util.Arrays;

import static com.arcadedb.database.Binary.INT_SERIALIZED_SIZE;

public class LSMTreeIndexUnderlyingPageCursor extends LSMTreeIndexUnderlyingAbstractCursor {
  protected final PageId   pageId;
  protected final Binary   buffer;
  protected final int      keyStartPosition;
  protected       int      currentEntryIndex;
  /** Where the values of the first entry of {@link #nextKeys} are: they are read when they are asked for. */
  private         int      valuePosition;
  /** The same for the other entries of that key, oldest first: the first {@link #moreValues} ones. Null until a key has a second entry. */
  private         int[]    moreValuePositions;
  private         int      moreValues;
  protected       Object[] nextKeys;
  protected       RID[]    nextValue;

  public LSMTreeIndexUnderlyingPageCursor(final LSMTreeIndexAbstract index, final BasePage page, final int currentEntryInPage,
      final int keyStartPosition, final byte[] keyTypes, final int totalKeys, final boolean ascendingOrder) {
    super(index, keyTypes, totalKeys, ascendingOrder);
    this.keyStartPosition = keyStartPosition;
    this.pageId = page.getPageId();
    this.buffer = new Binary(page.slice());
    this.currentEntryIndex = currentEntryInPage;
  }

  public boolean hasNext() {
    if (ascendingOrder)
      return currentEntryIndex < totalKeys - 1;
    return currentEntryIndex > 0;
  }

  public void next() {
    currentEntryIndex += ascendingOrder ? 1 : -1;
    nextKeys = null;
    nextValue = null;
  }

  public Object[] getKeys() {
    if (nextKeys != null)
      return nextKeys;

    if (currentEntryIndex < 0)
      throw new IllegalStateException("Invalid page cursor index " + currentEntryIndex);

    int readPos = currentEntryIndex;

    // For DESC iteration, scan backward to find the leftmost occurrence of the key at
    // currentEntryIndex. We then read from the leftmost and merge forward, so that:
    //  1. value insertion order is preserved (oldest first), keeping the deletion
    //     semantics in LSMTreeIndexCursor.next() correct;
    //  2. after the merge, currentEntryIndex is reset to the leftmost position so that
    //     the next call to next() skips past the entire duplicate group. Without this
    //     reset, next() would decrement by 1 and re-enter the same merge group,
    //     causing an infinite loop and returning duplicate entries.
    if (!ascendingOrder) {
      int currentContentPos = buffer.getInt(keyStartPosition + (currentEntryIndex * INT_SERIALIZED_SIZE));
      buffer.position(currentContentPos);
      final Object[] currentKey = new Object[keyTypes.length];
      for (int k = 0; k < keyTypes.length; ++k) {
        final boolean notNull = index.getVersion() < 1 || buffer.getByte() == 1;
        if (notNull)
          currentKey[k] = index.getDatabase().getSerializer().deserializeValue(index.getDatabase(), buffer, keyTypes[k], null, false);
        else
          currentKey[k] = null;
      }

      for (int pos = currentEntryIndex - 1; pos >= 0; --pos) {
        final int prevContentPos = buffer.getInt(keyStartPosition + (pos * INT_SERIALIZED_SIZE));
        buffer.position(prevContentPos);

        final Object[] adjacentKeys = new Object[keyTypes.length];
        for (int k = 0; k < keyTypes.length; ++k) {
          final boolean notNull = index.getVersion() < 1 || buffer.getByte() == 1;
          if (notNull)
            adjacentKeys[k] = index.getDatabase().getSerializer().deserializeValue(index.getDatabase(), buffer, keyTypes[k], null, false);
          else
            adjacentKeys[k] = null;
        }

        if (LSMTreeIndexMutable.compareKeys(index.comparator, keyTypes, currentKey, adjacentKeys) != 0)
          break;

        readPos = pos;
      }
    }

    int contentPos = buffer.getInt(keyStartPosition + (readPos * INT_SERIALIZED_SIZE));
    buffer.position(contentPos);

    nextKeys = new Object[keyTypes.length];
    for (int k = 0; k < keyTypes.length; ++k) {
      final boolean notNull = index.getVersion() < 1 || buffer.getByte() == 1;
      if (notNull)
        nextKeys[k] = index.getDatabase().getSerializer().deserializeValue(index.getDatabase(), buffer, keyTypes[k], null, false);
      else
        nextKeys[k] = null;
    }

    // A scan compares the key after its range to see that it is over: the values of that key, which can be thousands, are not read
    valuePosition = buffer.position();
    moreValues = 0;

    final int leftmost = readPos;

    for (int pos = readPos + 1; pos < totalKeys; ++pos) {
      contentPos = buffer.getInt(keyStartPosition + (pos * INT_SERIALIZED_SIZE));
      buffer.position(contentPos);

      final Object[] adjacentKeys = new Object[keyTypes.length];
      for (int k = 0; k < keyTypes.length; ++k) {
        final boolean notNull = index.getVersion() < 1 || buffer.getByte() == 1;
        if (notNull)
          adjacentKeys[k] = index.getDatabase().getSerializer().deserializeValue(index.getDatabase(), buffer, keyTypes[k], null, false);
        else
          adjacentKeys[k] = null;
      }

      final int compare = LSMTreeIndexMutable.compareKeys(index.comparator, keyTypes, nextKeys, adjacentKeys);
      if (compare != 0)
        break;

      currentEntryIndex = pos;

      // SAME KEY, MERGE VALUES
      if (moreValuePositions == null)
        moreValuePositions = new int[8];
      else if (moreValues == moreValuePositions.length)
        moreValuePositions = Arrays.copyOf(moreValuePositions, moreValues * 2);
      moreValuePositions[moreValues++] = buffer.position();
    }

    if (!ascendingOrder)
      currentEntryIndex = leftmost;

    return nextKeys;
  }

  public RID[] getValue() {
    if (nextValue == null) {
      getKeys();
      buffer.position(valuePosition);
      final RID[] first = index.readEntryValues(buffer);
      if (moreValues == 0)
        nextValue = first;
      else {
        final RID[][] parts = new RID[moreValues + 1][];
        parts[0] = first;
        for (int i = 0; i < moreValues; ++i) {
          buffer.position(moreValuePositions[i]);
          parts[i + 1] = index.readEntryValues(buffer);
        }
        nextValue = concatenate(parts);
      }
    }
    return nextValue;
  }

  static RID[] concatenate(final RID[][] parts) {
    int total = 0;
    for (final RID[] part : parts)
      total += part.length;
    final RID[] all = new RID[total];
    int position = 0;
    for (final RID[] part : parts) {
      System.arraycopy(part, 0, all, position, part.length);
      position += part.length;
    }
    return all;
  }

  @Override
  public PageId getCurrentPageId() {
    return pageId;
  }

  @Override
  public int getCurrentPositionInPage() {
    return currentEntryIndex;
  }
}

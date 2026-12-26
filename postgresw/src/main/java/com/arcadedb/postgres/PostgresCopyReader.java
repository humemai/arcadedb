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
package com.arcadedb.postgres;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Splits the data of a {@code COPY ... FROM STDIN} into rows of fields, as PostgreSQL's {@code copyfromparse.c} reads its text and
 * CSV formats (fork issue #959). The data arrives in pieces that end anywhere, so only the line being read is held.
 * <p>
 * The delimiter, the quote, the escape, and the line ends are single bytes below 128, which no multi-byte UTF-8 character holds, so
 * the line is split as bytes and a field is decoded once it is whole.
 */
final class PostgresCopyReader {
  private enum LineEnd {
    NL, CR, CRLF
  }

  /** Receives one data row; a null field is SQL NULL. The header line is not passed on. */
  interface Rows {
    void row(List<String> fields) throws IOException;
  }

  private static final String BAD_FORMAT = "22P04";

  private final PostgresCopyStatement copy;
  private final List<String>          names;
  private final PostgresRowHeap       heap;
  private final Rows                  rows;
  private final byte[]                nullBytes;
  private final boolean               csv;
  private final byte                  delimiter;
  private final byte                  quote;
  private final byte                  escape;

  private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();

  // where a field is put together from its line
  private byte[]  field = new byte[256];
  private byte[]  line = new byte[256];
  private int     length;
  private long    lineNumber;
  private long    physicalLines;
  private boolean inQuote;
  private boolean escaped;
  private boolean carriageReturn;
  // null until the first line end says which of the three the data uses
  private LineEnd lineEnd;
  private boolean header;
  private boolean done;

  /** @param names the columns the data is for, in its order */
  PostgresCopyReader(final PostgresCopyStatement copy, final List<String> names, final PostgresRowHeap heap, final Rows rows) {
    this.copy = copy;
    this.names = names;
    this.heap = heap;
    this.rows = rows;
    this.csv = copy.getFormat() == PostgresCopyStatement.Format.CSV;
    this.delimiter = singleByte("delimiter", copy.getDelimiter());
    this.quote = singleByte("quote", copy.getQuote());
    this.escape = singleByte("escape", copy.getEscape());
    this.nullBytes = copy.getNullString().getBytes(StandardCharsets.UTF_8);
    this.header = copy.isHeader();
  }

  /** The line of the data the row being read starts on, counted from 1; the header counts. */
  long lineNumber() {
    return lineNumber;
  }

  /** The start of the text of the line being read, for the message of an error: a line can be very long. */
  String lineText() {
    return new String(line, 0, Math.min(length, 512), StandardCharsets.UTF_8);
  }

  void feed(final byte[] data, final int count) throws IOException {
    // what follows the end-of-data marker is read and dropped
    if (done)
      return;
    heap.written(count);
    for (int i = 0; i < count && !done; i++)
      read(data[i]);
  }

  /** The end of the data: the last line needs no line end. */
  void finish() throws IOException {
    if (done)
      return;
    if (inQuote) {
      throw badLine("unterminated CSV quoted field");
    }
    if (carriageReturn) {
      if (lineEnd == LineEnd.NL || lineEnd == LineEnd.CRLF)
        throw badLine("literal carriage return found in data");
      endLine();
    } else if (length > 0)
      endLine();
    done = true;
  }

  private void read(final byte b) throws IOException {
    if (carriageReturn) {
      carriageReturn = false;
      if (b == '\n' && lineEnd != LineEnd.NL) {
        lineEnd = LineEnd.CRLF;
        endLine();
        return;
      }
      if (lineEnd != null)
        throw badLine("literal carriage return found in data");
      // the first line ended with a carriage return alone, so all of them do
      lineEnd = LineEnd.CR;
      endLine();
      if (done)
        return;
    }
    if (csv) {
      if (inQuote && b == escape)
        escaped = !escaped;
      if (b == quote && !(escaped && escape != quote))
        inQuote = !inQuote;
      if (b != escape)
        escaped = false;
      if (inQuote) {
        if (b == '\n')
          physicalLines++;
        append(b);
        return;
      }
    } else if (escaped) {
      // the byte after a backslash, a line end too, is data
      escaped = false;
      if (b == '\n')
        physicalLines++;
      append(b);
      return;
    } else if (b == '\\')
      escaped = true;

    if (b == '\n') {
      if (lineEnd == LineEnd.CR || lineEnd == LineEnd.CRLF)
        throw badLine("literal newline found in data");
      lineEnd = LineEnd.NL;
      endLine();
    } else if (b == '\r') {
      if (lineEnd == LineEnd.CR)
        endLine();
      else
        carriageReturn = true;
    } else
      append(b);
  }

  /** An error found before the line it is on has ended. */
  private PostgresCopyStatement.CopyException badLine(final String message) {
    lineNumber = physicalLines + 1;
    return new PostgresCopyStatement.CopyException(message, BAD_FORMAT);
  }

  private void append(final byte b) {
    if (length == line.length)
      line = Arrays.copyOf(line, Math.multiplyExact(line.length, 2));
    line[length++] = b;
  }

  private void endLine() throws IOException {
    lineNumber = ++physicalLines;
    if (!csv && length == 2 && line[0] == '\\' && line[1] == '.') {
      // the end-of-data marker: what follows is read and dropped
      done = true;
      return;
    }
    final List<String> fields = csv ? csvFields() : textFields();
    if (header) {
      header = false;
      if (copy.isHeaderMatch())
        matchHeader(fields);
    } else
      rows.row(fields);
    length = 0;
    // a line that made the buffer grow is not kept for the ones after it
    if (line.length > 64 * 1024) {
      line = new byte[256];
      field = new byte[256];
    }
    heap.endRow();
  }

  private void matchHeader(final List<String> fields) {
    if (fields.size() != names.size())
      throw new PostgresCopyStatement.CopyException(
          "wrong number of fields in header line: got " + fields.size() + ", expected " + names.size(), BAD_FORMAT);
    for (int i = 0; i < names.size(); i++)
      if (!names.get(i).equals(fields.get(i)))
        throw new PostgresCopyStatement.CopyException(
            "column name mismatch in header line field " + (i + 1) + ": got " + (fields.get(i) == null ? "null value" : '"' + fields.get(i) + '"')
                + ", expected \"" + names.get(i) + '"', BAD_FORMAT);
  }

  private List<String> textFields() {
    final List<String> fields = new ArrayList<>();
    if (field.length < length)
      field = new byte[line.length];
    final byte[] value = field;
    int i = 0;
    while (true) {
      final int start = i;
      int size = 0;
      while (i < length && line[i] != delimiter) {
        byte b = line[i++];
        if (b == '\\' && i < length) {
          b = line[i++];
          if (b >= '0' && b <= '7') {
            int code = b - '0';
            for (int d = 0; d < 2 && i < length && line[i] >= '0' && line[i] <= '7'; d++)
              code = code * 8 + line[i++] - '0';
            b = (byte) code;
          } else if (b == 'x' && i < length && Character.digit(line[i], 16) >= 0) {
            int code = Character.digit(line[i++], 16);
            if (i < length && Character.digit(line[i], 16) >= 0)
              code = code * 16 + Character.digit(line[i++], 16);
            b = (byte) code;
          } else if (b == '.')
            throw new PostgresCopyStatement.CopyException("end-of-copy marker is not alone on its line", BAD_FORMAT);
          else
            b = switch (b) {
              case 'b' -> '\b';
              case 'f' -> '\f';
              case 'n' -> '\n';
              case 'r' -> '\r';
              case 't' -> '\t';
              case 'v' -> 0x0B;
              default -> b;
            };
        }
        value[size++] = b;
      }
      // NULL is told by the bytes as they came, before the escapes
      fields.add(isNull(start, i) ? null : decode(value, size));
      if (i >= length)
        return fields;
      i++;
    }
  }

  private List<String> csvFields() {
    final List<String> fields = new ArrayList<>();
    if (field.length < length)
      field = new byte[line.length];
    final byte[] value = field;
    int i = 0;
    while (true) {
      final int start = i;
      int size = 0;
      boolean quoted = false;
      boolean open = false;
      while (i < length && (open || line[i] != delimiter)) {
        final byte b = line[i++];
        if (!open) {
          if (b == quote)
            quoted = open = true;
          else
            value[size++] = b;
        } else if (b == escape && i < length && (line[i] == quote || line[i] == escape))
          value[size++] = line[i++];
        else if (b == quote)
          open = false;
        else
          value[size++] = b;
      }
      final String column = fields.size() < names.size() ? names.get(fields.size()) : "";
      String field = decode(value, size);
      if (!quoted && isNull(start, i) && !copy.isForceNotNull(column))
        field = null;
      else if (quoted && field.equals(copy.getNullString()) && copy.isForceNull(column))
        field = null;
      fields.add(field);
      if (i >= length)
        return fields;
      i++;
    }
  }

  private boolean isNull(final int start, final int end) {
    return Arrays.equals(line, start, end, nullBytes, 0, nullBytes.length);
  }

  private String decode(final byte[] value, final int size) {
    boolean ascii = true;
    for (int i = 0; i < size; i++) {
      if (value[i] == 0)
        throw new PostgresCopyStatement.CopyException("invalid byte sequence for encoding \"UTF8\": 0x00", "22021");
      ascii &= value[i] > 0;
    }
    if (ascii)
      return new String(value, 0, size, StandardCharsets.ISO_8859_1);
    try {
      return decoder.decode(ByteBuffer.wrap(value, 0, size)).toString();
    } catch (final CharacterCodingException e) {
      throw new PostgresCopyStatement.CopyException("invalid byte sequence for encoding \"UTF8\"", "22021");
    }
  }

  private static byte singleByte(final String option, final char c) {
    if (c >= 128 || c == 0)
      throw new PostgresCopyStatement.CopyException("COPY " + option + " must be a single one-byte character", "0A000");
    return (byte) c;
  }
}

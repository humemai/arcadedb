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
package com.arcadedb.query.postgresql.plan.join;

import com.arcadedb.database.BasicDatabase;
import com.arcadedb.database.DatabaseRID;
import com.arcadedb.database.RID;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.eval.EnumValue;
import com.arcadedb.query.postgresql.eval.Json;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.JsonbText;
import com.arcadedb.query.postgresql.eval.PaddedText;
import com.arcadedb.query.postgresql.eval.PgInterval;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.serializer.json.JSONObject;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Rows in a temporary file (fork issue #699), read back in the order they were written. A tag byte before each value keeps its
 * exact class, which the serializer of the records does not for all of them. A row with a value of a class that would read back
 * differently (a record such as a vertex, an unknown object) is not written: {@link #write} answers {@code false}. Write all
 * rows, then read them: {@link #read()} once, which closes, and so deletes, the file when the last row is read, or
 * {@link #read(boolean) read(false)} as often as needed.
 */
public final class RowFile implements AutoCloseable {
  private static final byte NULL            = 0;
  private static final byte TRUE            = 1;
  private static final byte FALSE           = 2;
  private static final byte SHORT           = 3;
  private static final byte INTEGER         = 4;
  private static final byte LONG            = 5;
  private static final byte FLOAT           = 6;
  private static final byte DOUBLE          = 7;
  private static final byte DECIMAL         = 8;
  private static final byte LATIN_STRING    = 9;
  private static final byte STRING          = 10;
  private static final byte DATE            = 11;
  private static final byte TIME            = 12;
  private static final byte TIMESTAMP       = 13;
  private static final byte TIMESTAMPTZ     = 14;
  private static final byte INTERVAL        = 15;
  private static final byte ENUM            = 16;
  private static final byte BYTES           = 17;
  private static final byte FLOATS          = 18;
  private static final byte DOUBLES         = 19;
  private static final byte SHORTS          = 20;
  private static final byte INTS            = 21;
  private static final byte LONGS           = 22;
  private static final byte ARRAY_LIST      = 23;
  private static final byte FIXED_LIST      = 24;
  private static final byte UNMODIFIABLE    = 25;
  private static final byte ARRAY_AS_LIST   = 26;
  private static final byte OBJECT_ARRAY    = 27;
  private static final byte STRING_ARRAY    = 28;
  private static final byte MAP             = 29;
  private static final byte RECORD_ID       = 30;
  private static final byte DATABASE_RID    = 31;
  private static final byte JSON            = 32;
  private static final byte JSONB_SCALAR    = 33;
  private static final byte JSONB_TEXT      = 34;
  private static final byte JSON_NULL       = 35;
  private static final byte SHORT_LIST      = 36;
  private static final byte SMALL_DECIMAL   = 37;
  private static final byte PADDED_TEXT     = 38;

  /** The most digits of a number that always fit in a {@code long}. */
  private static final int LONG_DIGITS = 18;

  /** The classes of the lists of {@code List.of} and {@code Stream.toList}. */
  private static final Class<?> SHORT_FIXED_LIST  = List.of(0).getClass();
  private static final Class<?> LONG_FIXED_LIST   = List.of(0, 0, 0).getClass();
  private static final Class<?> UNMODIFIABLE_LIST = Collections.unmodifiableList(new ArrayList<>()).getClass();
  private static final Class<?> ARRAY_LIST_VIEW   = Arrays.asList(0).getClass();

  /** The deepest nesting that is written. */
  private static final int MAX_DEPTH = 1000;

  private final TemporaryFiles files;
  private final int            bufferSize;
  private final boolean        kept;
  /** The databases that record ids are bound to, by the number a row holds. */
  private final List<BasicDatabase>    databases = new ArrayList<>(1);
  private TemporaryFiles.TemporaryFile file;
  private Output                       out;
  private long                         rows;

  /** @param bufferSize the bytes the file keeps in memory while it is written, and again while it is read */
  RowFile(final TemporaryFiles files, final int bufferSize) {
    this(files, bufferSize, false);
  }

  /** @param kept as for {@link TemporaryFiles#create(boolean)} */
  public RowFile(final TemporaryFiles files, final int bufferSize, final boolean kept) {
    this.kept = kept;
    this.files = files;
    this.bufferSize = bufferSize;
  }

  /** The buffer of a file of a step that keeps its rows under this cap. */
  public static int bufferSize(final long cap) {
    return JoinSource.bufferSize(cap);
  }

  long rows() {
    return rows;
  }

  /** Writes a row, or nothing and {@code false} when one of its values would not read back as it is. */
  public boolean write(final Object[] row) {
    for (final Object value : row)
      if (!writable(value, 0))
        return false;
    if (file == null) {
      file = files.create(kept);
      out = new Output(file, bufferSize);
    }
    out.writeInt(row.length);
    for (final Object value : row)
      writeValue(value);
    rows++;
    return true;
  }

  /** Writes what is buffered and gives the buffer back: no row is written after this. */
  public void finish() {
    if (out != null) {
      out.flush();
      out = null;
    }
  }

  /** The offset at which the next row starts, for {@link #readBetween}, with nothing written for it. */
  long position() {
    return file == null ? 0 : file.size() + (out == null ? 0 : out.used);
  }

  /** Writes what is buffered and answers the offset at which the next row starts, for {@link #readBetween}. */
  public long offset() {
    if (out != null)
      out.flush();
    return file == null ? 0 : file.size();
  }

  /**
   * The rows from one {@link #offset()} to another, read at their position (fork issue #731): it does not disturb other reads of
   * the file, and buffers only the bytes of these rows.
   */
  public List<Object[]> readBetween(final long from, final long to) {
    final Input in = new Input(file, from, to, Math.toIntExact(to - from));
    final List<Object[]> result = new ArrayList<>();
    while (in.hasMore())
      result.add(readRow(in));
    return result;
  }

  private Object[] readRow(final Input in) {
    final Object[] row = new Object[in.readInt()];
    for (int i = 0; i < row.length; i++)
      row[i] = readValue(in);
    return row;
  }

  /** The rows, once, in the order they were written. The file is closed when the last one is read. */
  public Iterator<Object[]> read() {
    return StatementGuard.over(read(true));
  }

  /**
   * The rows from the first one, in the order they were written. Each call reads on its own, also while another is read, when
   * none closes the file. The time of the statement does not end it: the rows of an answer are read after their statement.
   *
   * @param closing whether the file is closed when the last row is read
   */
  Iterator<Object[]> read(final boolean closing) {
    finish();
    final Input in = file == null ? null : new Input(file, 0, file.size(), bufferSize);
    return new Iterator<>() {
      private long left = rows;

      @Override
      public boolean hasNext() {
        return left > 0;
      }

      @Override
      public Object[] next() {
        if (left == 0)
          throw new NoSuchElementException();
        final Object[] row = readRow(in);
        if (--left == 0 && closing)
          close();
        return row;
      }
    };
  }

  /** As {@link TemporaryFiles.TemporaryFile#outliveStatement()}. */
  void outliveStatement() {
    if (file != null)
      file.outliveStatement();
  }

  /** As {@link TemporaryFiles.TemporaryFile#unkeep()}. */
  void unkeep() {
    if (file != null)
      file.unkeep();
  }

  @Override
  public void close() {
    out = null;
    if (file != null)
      file.close();
  }

  private static boolean writable(final Object value, final int depth) {
    if (value == null || value instanceof String || value == JSONObject.NULL)
      return true;
    if (depth > MAX_DEPTH)
      return false;
    final Class<?> type = value.getClass();
    if (type == Boolean.class || type == Short.class || type == Integer.class || type == Long.class || type == Float.class
        || type == Double.class || type == BigDecimal.class || type == LocalDate.class || type == LocalTime.class
        || type == LocalDateTime.class || type == OffsetDateTime.class || type == PgInterval.class || type == EnumValue.class || type == PaddedText.class
        || type == byte[].class || type == float[].class || type == double[].class || type == short[].class || type == int[].class
        || type == long[].class || type == RID.class || type == DatabaseRID.class || type == Json.Value.class
        || type == JsonbText.class || type == String[].class)
      return true;
    if (value instanceof Jsonb.Scalar scalar)
      return writable(scalar.value(), depth + 1);
    if (type == Object[].class)
      return allWritable(Arrays.asList((Object[]) value), depth);
    if (type == ArrayList.class || type == SHORT_FIXED_LIST || type == LONG_FIXED_LIST || type == UNMODIFIABLE_LIST
        || type == ARRAY_LIST_VIEW)
      return allWritable((List<?>) value, depth);
    if (type == LinkedHashMap.class) {
      for (final Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet())
        if (!writable(entry.getKey(), depth + 1) || !writable(entry.getValue(), depth + 1))
          return false;
      return true;
    }
    return false;
  }

  private static boolean allWritable(final List<?> items, final int depth) {
    for (final Object item : items)
      if (!writable(item, depth + 1))
        return false;
    return true;
  }

  private void writeValue(final Object value) {
    switch (value) {
    case null -> out.writeByte(NULL);
    case Boolean flag -> out.writeByte(flag ? TRUE : FALSE);
    case Short number -> {
      out.writeByte(SHORT);
      out.writeShort(number);
    }
    case Integer number -> {
      out.writeByte(INTEGER);
      out.writeInt(number);
    }
    case Long number -> {
      out.writeByte(LONG);
      out.writeLong(number);
    }
    case Float number -> {
      out.writeByte(FLOAT);
      out.writeInt(Float.floatToRawIntBits(number));
    }
    case Double number -> {
      out.writeByte(DOUBLE);
      out.writeLong(Double.doubleToRawLongBits(number));
    }
    case BigDecimal number -> {
      final boolean small = number.precision() <= LONG_DIGITS;
      out.writeByte(small ? SMALL_DECIMAL : DECIMAL);
      out.writeInt(number.scale());
      if (small)
        out.writeLong(number.unscaledValue().longValue());
      else
        writeBytes(number.unscaledValue().toByteArray());
    }
    case String text -> writeString(text);
    case LocalDate date -> {
      out.writeByte(DATE);
      out.writeLong(date.toEpochDay());
    }
    case LocalTime time -> {
      out.writeByte(TIME);
      out.writeLong(time.toNanoOfDay());
    }
    case LocalDateTime timestamp -> {
      out.writeByte(TIMESTAMP);
      writeTimestamp(timestamp);
    }
    case OffsetDateTime timestamp -> {
      out.writeByte(TIMESTAMPTZ);
      writeTimestamp(timestamp.toLocalDateTime());
      out.writeInt(timestamp.getOffset().getTotalSeconds());
    }
    case PgInterval interval -> {
      out.writeByte(INTERVAL);
      out.writeInt(interval.months());
      out.writeInt(interval.days());
      out.writeLong(interval.micros());
    }
    case EnumValue label -> {
      out.writeByte(ENUM);
      writeString(label.type());
      writeString(label.label());
      out.writeInt(label.position());
    }
    case PaddedText padded -> {
      out.writeByte(PADDED_TEXT);
      writeString(padded.text());
      out.writeInt(padded.size());
    }
    case byte[] bytes -> {
      out.writeByte(BYTES);
      writeBytes(bytes);
    }
    case float[] numbers -> {
      out.writeByte(FLOATS);
      out.writeInt(numbers.length);
      for (final float number : numbers)
        out.writeInt(Float.floatToRawIntBits(number));
    }
    case double[] numbers -> {
      out.writeByte(DOUBLES);
      out.writeInt(numbers.length);
      for (final double number : numbers)
        out.writeLong(Double.doubleToRawLongBits(number));
    }
    case short[] numbers -> {
      out.writeByte(SHORTS);
      out.writeInt(numbers.length);
      for (final short number : numbers)
        out.writeShort(number);
    }
    case int[] numbers -> {
      out.writeByte(INTS);
      out.writeInt(numbers.length);
      for (final int number : numbers)
        out.writeInt(number);
    }
    case long[] numbers -> {
      out.writeByte(LONGS);
      out.writeInt(numbers.length);
      for (final long number : numbers)
        out.writeLong(number);
    }
    case String[] items -> writeItems(STRING_ARRAY, Arrays.asList(items));
    case Object[] items -> writeItems(OBJECT_ARRAY, Arrays.asList(items));
    case List<?> items -> {
      final Class<?> type = items.getClass();
      writeItems(type == ArrayList.class ? ARRAY_LIST : type == UNMODIFIABLE_LIST ? UNMODIFIABLE
          : type == ARRAY_LIST_VIEW ? ARRAY_AS_LIST
          : type == SHORT_FIXED_LIST ? SHORT_LIST : FIXED_LIST, items);
    }
    case Map<?, ?> map -> {
      out.writeByte(MAP);
      out.writeInt(map.size());
      for (final Map.Entry<?, ?> entry : map.entrySet()) {
        writeValue(entry.getKey());
        writeValue(entry.getValue());
      }
    }
    case DatabaseRID id -> {
      int number = 0;
      while (number < databases.size() && databases.get(number) != id.getBoundDatabase())
        number++;
      if (number == databases.size())
        databases.add(id.getBoundDatabase());
      out.writeByte(DATABASE_RID);
      out.writeInt(number);
      out.writeInt(id.getBucketId());
      out.writeLong(id.getPosition());
    }
    case RID id -> {
      out.writeByte(RECORD_ID);
      out.writeInt(id.getBucketId());
      out.writeLong(id.getPosition());
    }
    case Json.Value json -> {
      out.writeByte(JSON);
      writeString(json.text());
    }
    case Jsonb.Scalar scalar -> {
      out.writeByte(JSONB_SCALAR);
      writeValue(scalar.value());
    }
    case JsonbText json -> {
      out.writeByte(JSONB_TEXT);
      writeString(json.text());
    }
    default -> {
      // writable() let nothing else through
      if (value != JSONObject.NULL)
        throw new IllegalStateException("A value of " + value.getClass().getName() + " cannot be written to a temporary file");
      out.writeByte(JSON_NULL);
    }
    }
  }

  private void writeItems(final byte tag, final List<?> items) {
    out.writeByte(tag);
    out.writeInt(items.size());
    for (final Object item : items)
      writeValue(item);
  }

  private void writeTimestamp(final LocalDateTime timestamp) {
    out.writeLong(timestamp.toLocalDate().toEpochDay());
    out.writeLong(timestamp.toLocalTime().toNanoOfDay());
  }

  private void writeBytes(final byte[] bytes) {
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  /** Every code unit as it is, also a surrogate without its pair, which no character set encodes. */
  private void writeString(final String text) {
    boolean latin = true;
    for (int i = 0; latin && i < text.length(); i++)
      latin = text.charAt(i) < 256;
    if (latin) {
      out.writeByte(LATIN_STRING);
      writeBytes(text.getBytes(StandardCharsets.ISO_8859_1));
    } else {
      out.writeByte(STRING);
      final ByteBuffer bytes = ByteBuffer.allocate(2 * text.length());
      bytes.asCharBuffer().put(text);
      writeBytes(bytes.array());
    }
  }

  private Object readValue(final Input in) {
    final byte tag = in.readByte();
    switch (tag) {
    case NULL:
      return null;
    case TRUE:
      return Boolean.TRUE;
    case FALSE:
      return Boolean.FALSE;
    case SHORT:
      return in.readShort();
    case INTEGER:
      return in.readInt();
    case LONG:
      return in.readLong();
    case FLOAT:
      return Float.intBitsToFloat(in.readInt());
    case DOUBLE:
      return Double.longBitsToDouble(in.readLong());
    case DECIMAL: {
      final int scale = in.readInt();
      return new BigDecimal(new BigInteger(readBytes(in)), scale);
    }
    case SMALL_DECIMAL: {
      final int scale = in.readInt();
      return BigDecimal.valueOf(in.readLong(), scale);
    }
    case LATIN_STRING:
      return new String(readBytes(in), StandardCharsets.ISO_8859_1);
    case STRING:
      return ByteBuffer.wrap(readBytes(in)).asCharBuffer().toString();
    case DATE:
      return LocalDate.ofEpochDay(in.readLong());
    case TIME:
      return LocalTime.ofNanoOfDay(in.readLong());
    case TIMESTAMP:
      return readTimestamp(in);
    case TIMESTAMPTZ: {
      final LocalDateTime local = readTimestamp(in);
      return OffsetDateTime.of(local, ZoneOffset.ofTotalSeconds(in.readInt()));
    }
    case INTERVAL:
      return new PgInterval(in.readInt(), in.readInt(), in.readLong());
    case ENUM:
      return new EnumValue((String) readValue(in), (String) readValue(in), in.readInt());
    case PADDED_TEXT:
      return new PaddedText((String) readValue(in), in.readInt());
    case BYTES:
      return readBytes(in);
    case FLOATS: {
      final float[] numbers = new float[in.readInt()];
      for (int i = 0; i < numbers.length; i++)
        numbers[i] = Float.intBitsToFloat(in.readInt());
      return numbers;
    }
    case DOUBLES: {
      final double[] numbers = new double[in.readInt()];
      for (int i = 0; i < numbers.length; i++)
        numbers[i] = Double.longBitsToDouble(in.readLong());
      return numbers;
    }
    case SHORTS: {
      final short[] numbers = new short[in.readInt()];
      for (int i = 0; i < numbers.length; i++)
        numbers[i] = in.readShort();
      return numbers;
    }
    case INTS: {
      final int[] numbers = new int[in.readInt()];
      for (int i = 0; i < numbers.length; i++)
        numbers[i] = in.readInt();
      return numbers;
    }
    case LONGS: {
      final long[] numbers = new long[in.readInt()];
      for (int i = 0; i < numbers.length; i++)
        numbers[i] = in.readLong();
      return numbers;
    }
    case STRING_ARRAY:
      return readItems(in).toArray(new String[0]);
    case OBJECT_ARRAY:
      return readItems(in).toArray();
    case ARRAY_LIST:
      return readItems(in);
    case SHORT_LIST:
      return List.copyOf(readItems(in));
    case FIXED_LIST:
      return readItems(in).stream().toList();
    case UNMODIFIABLE:
      return Collections.unmodifiableList(readItems(in));
    case ARRAY_AS_LIST:
      return Arrays.asList(readItems(in).toArray());
    case MAP: {
      final int size = in.readInt();
      final Map<Object, Object> map = LinkedHashMap.newLinkedHashMap(size);
      for (int i = 0; i < size; i++)
        map.put(readValue(in), readValue(in));
      return map;
    }
    case RECORD_ID:
      return new RID(in.readInt(), in.readLong());
    case DATABASE_RID:
      return new DatabaseRID(databases.get(in.readInt()), in.readInt(), in.readLong());
    case JSON:
      return new Json.Value((String) readValue(in));
    case JSONB_SCALAR:
      return new Jsonb.Scalar(readValue(in));
    case JSONB_TEXT:
      return new JsonbText((String) readValue(in));
    case JSON_NULL:
      return JSONObject.NULL;
    default:
      throw new IllegalStateException("Unknown tag " + tag + " in a temporary file");
    }
  }

  private List<Object> readItems(final Input in) {
    final int size = in.readInt();
    final List<Object> items = new ArrayList<>(size);
    for (int i = 0; i < size; i++)
      items.add(readValue(in));
    return items;
  }

  private static LocalDateTime readTimestamp(final Input in) {
    final long day = in.readLong();
    return LocalDateTime.of(LocalDate.ofEpochDay(day), LocalTime.ofNanoOfDay(in.readLong()));
  }

  private static byte[] readBytes(final Input in) {
    final byte[] bytes = new byte[in.readInt()];
    in.readFully(bytes);
    return bytes;
  }

  /** What is written, in a buffer of its own: the streams of the JDK take a lock for each value. */
  private static final class Output {
    private final TemporaryFiles.TemporaryFile target;
    private final byte[]                       buffer;
    private int                                used;

    Output(final TemporaryFiles.TemporaryFile target, final int size) {
      this.target = target;
      this.buffer = new byte[Math.max(Long.BYTES, size)];
    }

    void writeByte(final byte value) {
      buffer[room(1)] = value;
    }

    void writeShort(final short value) {
      Bytes.SHORT.set(buffer, room(Short.BYTES), value);
    }

    void writeInt(final int value) {
      Bytes.INT.set(buffer, room(Integer.BYTES), value);
    }

    void writeLong(final long value) {
      Bytes.LONG.set(buffer, room(Long.BYTES), value);
    }

    void write(final byte[] bytes) {
      if (bytes.length > buffer.length - used)
        flush();
      if (bytes.length > buffer.length)
        target.append(bytes, 0, bytes.length);
      else
        System.arraycopy(bytes, 0, buffer, room(bytes.length), bytes.length);
    }

    /** Where the next bytes go: the buffer is written first when they do not fit. */
    private int room(final int bytes) {
      if (bytes > buffer.length - used)
        flush();
      final int at = used;
      used += bytes;
      return at;
    }

    void flush() {
      if (used > 0)
        target.append(buffer, 0, used);
      used = 0;
    }
  }

  /** The bytes of a file from one position to another, read through a buffer of its own. */
  private static final class Input {
    private final TemporaryFiles.TemporaryFile source;
    private final byte[]                       buffer;
    private final long                         end;
    /** The position in the file after the bytes of the buffer. */
    private long                               position;
    private int                                next;
    private int                                limit;

    Input(final TemporaryFiles.TemporaryFile source, final long from, final long end, final int size) {
      this.source = source;
      this.position = from;
      this.end = end;
      this.buffer = new byte[(int) Math.max(Long.BYTES, Math.min(size, end - from))];
    }

    boolean hasMore() {
      return next < limit || position < end;
    }

    byte readByte() {
      return buffer[take(1)];
    }

    short readShort() {
      return (short) Bytes.SHORT.get(buffer, take(Short.BYTES));
    }

    int readInt() {
      return (int) Bytes.INT.get(buffer, take(Integer.BYTES));
    }

    long readLong() {
      return (long) Bytes.LONG.get(buffer, take(Long.BYTES));
    }

    void readFully(final byte[] bytes) {
      final int buffered = Math.min(bytes.length, limit - next);
      System.arraycopy(buffer, next, bytes, 0, buffered);
      next += buffered;
      final int missing = bytes.length - buffered;
      if (missing > buffer.length)
        readFile(bytes, buffered, missing);
      else if (missing > 0)
        System.arraycopy(buffer, take(missing), bytes, buffered, missing);
    }

    /** Where the next bytes are in the buffer, which is filled first when it does not hold all of them. */
    private int take(final int bytes) {
      if (bytes > limit - next)
        fill(bytes);
      final int at = next;
      next += bytes;
      return at;
    }

    private void fill(final int bytes) {
      final int kept = limit - next;
      System.arraycopy(buffer, next, buffer, 0, kept);
      next = 0;
      limit = kept;
      final int count = (int) Math.min(buffer.length - kept, end - position);
      if (kept + count < bytes)
        throw endsEarly();
      readFile(buffer, kept, count);
      limit += count;
    }

    private void readFile(final byte[] bytes, final int offset, final int length) {
      for (int read = 0; read < length; ) {
        final int count = source.read(position, bytes, offset + read, length - read);
        if (count <= 0)
          throw endsEarly();
        read += count;
        position += count;
      }
    }

    private static IllegalStateException endsEarly() {
      return new IllegalStateException("A temporary file ends before its rows do");
    }
  }

  /** Numbers in an array of bytes. */
  private static final class Bytes {
    static final VarHandle SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.BIG_ENDIAN);
    static final VarHandle INT   = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    static final VarHandle LONG  = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);
  }
}

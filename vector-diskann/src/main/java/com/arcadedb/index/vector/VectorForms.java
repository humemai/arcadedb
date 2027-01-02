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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * The stored vector formats of HumemDB (Apache License 2.0), byte for byte, as its
 * <a href="https://github.com/humemai/humemdb/blob/main/docs/vector-formats.md">specification</a> has them at commit 25dd2c50.
 * A pure codec: nothing in the engine calls it.
 * <p>
 * The arithmetic is part of the format. Where a value is a {@code float} or a {@code double} here, it has to stay one, and no operation
 * may be fused or reordered.
 */
public final class VectorForms {
  public enum Type {
    FLOAT32(-1), FLOAT16(5), INT8(6), UINT8(8), BIT(10), SQ8(12), SQ4(14), SQ2(16);

    private final int tag;

    Type(final int tag) {
      this.tag = tag;
    }
  }

  private static final int RANGE_BYTES   = 8;
  private static final int LANE_LIMIT    = 64;
  private static final int LANES         = 8;
  private static final int SEARCH_ROUNDS = 6;

  private VectorForms() {
  }

  /**
   * The blob of the numbers in this type.
   *
   * @throws IllegalArgumentException when the type does not take these numbers
   */
  public static byte[] encode(final Type type, final double[] numbers) {
    if (numbers.length == 0)
      throw new IllegalArgumentException("A vector has at least one number");
    // the widest blobs take 4 bytes for each number: refused here, before a length wraps around in int
    count(numbers.length, type == Type.FLOAT32 ? 4 : type == Type.FLOAT16 ? 2 : 1);

    return switch (type) {
      case FLOAT32 -> encodeFloat32(numbers);
      case FLOAT16 -> encodeFloat16(numbers);
      case INT8 -> encodeBytes(type, numbers, -128, 127);
      case UINT8 -> encodeBytes(type, numbers, 0, 255);
      case BIT -> encodeBit(numbers);
      case SQ8 -> wholeRange(toFloats(numbers), 8);
      case SQ4 -> encodeSearched(toFloats(numbers), 4);
      case SQ2 -> encodeSearched(toFloats(numbers), 2);
    };
  }

  /**
   * The {@code bit} blob of pgvector's {@code binary_quantize}: a bit is 1 where the number, as a float32, is above 0.
   *
   * @throws IllegalArgumentException for a NaN, an infinity, or a count of numbers that is not a multiple of 8
   */
  public static byte[] binaryQuantize(final double[] numbers) {
    if (numbers.length == 0)
      throw new IllegalArgumentException("A vector has at least one number");

    final float[] x = toFloats(numbers);
    final double[] bits = new double[x.length];
    for (int i = 0; i < x.length; i++)
      bits[i] = x[i] > 0 ? 1 : 0;
    return encodeBit(bits);
  }

  /** The type of a blob, or null when the blob is not a vector. */
  public static Type typeOf(final byte[] blob) {
    final int length = blob.length;
    if (length > 0 && length % 4 == 0)
      return Type.FLOAT32;
    if (length % 2 == 0 || length == 1)
      return null;

    int tag = blob[length - 1] & 0xFF;
    if (tag == Type.FLOAT16.tag)
      return Type.FLOAT16;

    int payload = length - 1;
    if ((tag & 1) != 0) {
      if (blob[length - 2] != 0)
        return null;
      tag--;
      payload--;
    }

    for (final Type type : Type.values())
      if (type.tag == tag && type != Type.FLOAT16)
        return switch (type) {
          case SQ8 -> isRangeCoded(blob, payload, 8) ? type : null;
          case SQ4 -> isRangeCoded(blob, payload, 4) ? type : null;
          case SQ2 -> isRangeCoded(blob, payload, 2) ? type : null;
          default -> type;
        };
    return null;
  }

  /**
   * The numbers of a blob, as the type that {@link #typeOf(byte[])} gives reads them.
   *
   * @throws IllegalArgumentException when the blob is not a vector, or has more numbers than a Java array holds
   */
  public static float[] decode(final byte[] blob) {
    final Type type = typeOf(blob);
    if (type == null)
      throw new IllegalArgumentException("Not a vector blob of " + blob.length + " bytes");

    final int length = blob.length;
    final int payload = type == Type.FLOAT32 ? length : length - ((blob[length - 1] & 1) != 0 && type != Type.FLOAT16 ? 2 : 1);
    final ByteBuffer buffer = littleEndian(blob);

    switch (type) {
    case FLOAT32: {
      final float[] result = new float[payload / 4];
      for (int i = 0; i < result.length; i++)
        result[i] = buffer.getFloat(i * 4);
      return result;
    }
    case FLOAT16: {
      final float[] result = new float[payload / 2];
      for (int i = 0; i < result.length; i++)
        result[i] = Float.float16ToFloat(buffer.getShort(i * 2));
      return result;
    }
    case INT8:
    case UINT8: {
      final float[] result = new float[payload];
      for (int i = 0; i < result.length; i++)
        result[i] = type == Type.INT8 ? blob[i] : blob[i] & 0xFF;
      return result;
    }
    case BIT: {
      final float[] result = new float[count(payload, 8)];
      for (int i = 0; i < result.length; i++)
        result[i] = code(blob, i, 1);
      return result;
    }
    default:
      return decodeRangeCoded(blob, payload, type == Type.SQ8 ? 8 : type == Type.SQ4 ? 4 : 2);
    }
  }

  /** {@code size} times {@code each}, as numbers or bytes of an array, refused where no array holds that many. */
  private static int count(final int size, final int each) {
    final long count = (long) size * each;
    // room for a tail and a range after it
    if (count > Integer.MAX_VALUE - 16)
      throw new IllegalArgumentException("Too large for a Java array: " + count);
    return (int) count;
  }

  private static ByteBuffer littleEndian(final byte[] bytes) {
    return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
  }

  /** A blob of {@code payload} bytes before the tail, with the tail that makes its length odd already written. */
  private static byte[] withTail(final Type type, final int payload) {
    if ((payload & 1) == 0) {
      final byte[] blob = new byte[payload + 1];
      blob[payload] = (byte) type.tag;
      return blob;
    }
    final byte[] blob = new byte[payload + 2];
    blob[payload + 1] = (byte) (type.tag + 1);
    return blob;
  }

  private static byte[] encodeFloat32(final double[] numbers) {
    final byte[] blob = new byte[numbers.length * 4];
    final ByteBuffer buffer = littleEndian(blob);
    for (final double number : numbers)
      buffer.putFloat((float) number);
    return blob;
  }

  private static byte[] encodeFloat16(final double[] numbers) {
    final byte[] blob = withTail(Type.FLOAT16, numbers.length * 2);
    final ByteBuffer buffer = littleEndian(blob);
    for (final double number : numbers) {
      final short half = Float.floatToFloat16((float) number);
      // all bits of the exponent set: infinite or NaN
      if ((half & 0x7C00) == 0x7C00)
        throw new IllegalArgumentException("Not a finite float16: " + number);
      buffer.putShort(half);
    }
    return blob;
  }

  private static byte[] encodeBytes(final Type type, final double[] numbers, final int min, final int max) {
    final byte[] blob = withTail(type, numbers.length);
    for (int i = 0; i < numbers.length; i++) {
      final double number = numbers[i];
      // a NaN fails the first test
      if (!(number >= min && number <= max) || number != Math.rint(number))
        throw new IllegalArgumentException("Not a whole number from " + min + " to " + max + ": " + number);
      blob[i] = (byte) (int) number;
    }
    return blob;
  }

  private static byte[] encodeBit(final double[] numbers) {
    if (numbers.length % 8 != 0)
      throw new IllegalArgumentException("A bit vector has a multiple of 8 numbers, not " + numbers.length);

    final byte[] blob = withTail(Type.BIT, numbers.length / 8);
    for (int i = 0; i < numbers.length; i++) {
      if (numbers[i] != 0 && numbers[i] != 1)
        throw new IllegalArgumentException("Not 0 or 1: " + numbers[i]);
      putCode(blob, i, 1, (int) numbers[i]);
    }
    return blob;
  }

  /** Code {@code i} of {@code width} bits, the first one in the highest bits of the first byte. */
  private static int code(final byte[] bytes, final int i, final int width) {
    final int perByte = 8 / width;
    return (bytes[i / perByte] >>> (8 - width - (i % perByte) * width)) & ((1 << width) - 1);
  }

  private static void putCode(final byte[] bytes, final int i, final int width, final int code) {
    final int perByte = 8 / width;
    bytes[i / perByte] |= (byte) (code << (8 - width - (i % perByte) * width));
  }

  private static float[] toFloats(final double[] numbers) {
    final float[] x = new float[numbers.length];
    for (int i = 0; i < x.length; i++) {
      x[i] = (float) numbers[i];
      if (!Float.isFinite(x[i]))
        throw new IllegalArgumentException("Not a finite float32: " + numbers[i]);
    }
    return x;
  }

  private static float positiveZero(final float value) {
    return value == 0f ? 0f : value;
  }

  private static float min(final float[] x) {
    float min = x[0];
    for (final float value : x)
      min = Math.min(min, value);
    return positiveZero(min);
  }

  private static float max(final float[] x) {
    float max = x[0];
    for (final float value : x)
      max = Math.max(max, value);
    return positiveZero(max);
  }

  private static float numberOf(final int code, final float low, final float high, final int top) {
    return code == top ? high : (float) ((double) low + code * (((double) high - (double) low) / top));
  }

  private static int codeOf(final float number, final float low, final float high, final int top) {
    final double width = (double) high - (double) low;
    if (!(width > 0))
      return 0;
    return (int) Math.clamp(Math.round(((double) number - (double) low) / width * top), 0L, top);
  }

  private static boolean isClose(final float low, final float high, final int top) {
    final float far = Math.max(Math.abs(low), Math.abs(high));
    final float gap = Math.nextUp(far) - far;
    return ((double) high - (double) low) / top < 2 * (double) gap;
  }

  private static int[] codesOf(final float[] x, final float low, final float high, final int top) {
    final int[] codes = new int[x.length];
    for (int i = 0; i < x.length; i++)
      codes[i] = codeOf(x[i], low, high, top);
    return codes;
  }

  private static float[] numbersOf(final int[] codes, final float low, final float high, final int top) {
    final float[] numbers = new float[codes.length];
    for (int i = 0; i < codes.length; i++)
      numbers[i] = numberOf(codes[i], low, high, top);
    return numbers;
  }

  private static byte[] rangeBlob(final int[] codes, final float low, final float high, final int width) {
    if (codes.length % (8 / width) != 0)
      throw new IllegalArgumentException("sq" + width + " takes a multiple of " + 8 / width + " numbers, not " + codes.length);

    final int codeBytes = codes.length / (8 / width);
    final byte[] blob = withTail(width == 8 ? Type.SQ8 : width == 4 ? Type.SQ4 : Type.SQ2, codeBytes + RANGE_BYTES);
    for (int i = 0; i < codes.length; i++)
      putCode(blob, i, width, codes[i]);
    littleEndian(blob).putFloat(codeBytes, low).putFloat(codeBytes + 4, high);
    return blob;
  }

  private static byte[] wholeRange(final float[] x, final int width) {
    final float low = min(x);
    final float high = max(x);
    return rangeBlob(codesOf(x, low, high, (1 << width) - 1), low, high, width);
  }

  private static boolean isRangeCoded(final byte[] blob, final int payload, final int width) {
    final int codeBytes = payload - RANGE_BYTES;
    if (codeBytes < 1)
      return false;

    final ByteBuffer buffer = littleEndian(blob);
    final float low = buffer.getFloat(codeBytes);
    final float high = buffer.getFloat(codeBytes + 4);
    final int negativeZero = Float.floatToRawIntBits(-0.0f);
    if (!Float.isFinite(low) || !Float.isFinite(high) || Float.floatToRawIntBits(low) == negativeZero
        || Float.floatToRawIntBits(high) == negativeZero)
      return false;

    if (low == high) {
      for (int i = 0; i < codeBytes; i++)
        if (blob[i] != 0)
          return false;
      return true;
    }
    if (!(low < high))
      return false;

    final int top = (1 << width) - 1;
    final boolean close = isClose(low, high, top);
    boolean hasBottom = false;
    boolean hasTop = false;
    // byte by byte: the count of codes of a very large blob does not fit in an int
    for (int i = 0; i < codeBytes; i++)
      for (int shift = 0; shift < 8; shift += width) {
        final int code = (blob[i] >>> shift) & top;
        hasBottom |= code == 0;
        hasTop |= code == top;
        if (close && codeOf(numberOf(code, low, high, top), low, high, top) != code)
          return false;
      }
    return hasBottom && hasTop;
  }

  private static float[] decodeRangeCoded(final byte[] blob, final int payload, final int width) {
    final int codeBytes = payload - RANGE_BYTES;
    final ByteBuffer buffer = littleEndian(blob);
    final float low = buffer.getFloat(codeBytes);
    final float high = buffer.getFloat(codeBytes + 4);
    final int top = (1 << width) - 1;
    final float[] numbers = new float[count(codeBytes, 8 / width)];
    for (int i = 0; i < numbers.length; i++)
      numbers[i] = numberOf(code(blob, i, width), low, high, top);
    return numbers;
  }

  private static double squaredError(final float[] a, final float[] b) {
    double error = 0;
    for (int i = 0; i < a.length; i++) {
      final double difference = (double) a[i] - (double) b[i];
      error += difference * difference;
    }
    return error;
  }

  /** sq4 and sq2: a range that may have less squared error than the whole one. */
  private static byte[] encodeSearched(final float[] x, final int width) {
    if (x.length % (8 / width) != 0)
      throw new IllegalArgumentException("sq" + width + " takes a multiple of " + 8 / width + " numbers, not " + x.length);

    final int top = (1 << width) - 1;
    final float min = min(x);
    final float max = max(x);

    boolean exact = true;
    for (int i = 0; i < x.length && exact; i++)
      exact = x[i] == numberOf(codeOf(x[i], min, max, top), min, max, top);
    if (exact)
      return wholeRange(x, width);

    final Range range = search(x, min, max, width);
    if (range == null)
      return wholeRange(x, width);

    final int[] codes = codesOf(x, range.low, range.high, top);
    final float[] y = numbersOf(codes, range.low, range.high, top);

    boolean hasBottom = false;
    boolean hasTop = false;
    for (final int code : codes) {
      hasBottom |= code == 0;
      hasTop |= code == top;
    }

    if (!isClose(range.low, range.high, top) && hasBottom && hasTop) {
      if (range.clear || squaredError(x, y) < squaredError(x, numbersOf(codesOf(x, min, max, top), min, max, top)))
        return rangeBlob(codes, range.low, range.high, width);
      return wholeRange(x, width);
    }

    final byte[] ofY = wholeRange(y, width);
    final byte[] ofX = wholeRange(x, width);
    return squaredError(x, decode(ofY)) < squaredError(x, decode(ofX)) ? ofY : ofX;
  }

  private record Range(float low, float high, boolean clear) {
  }

  /** What the codes of one range give: the squared error, and the sums that the next fit needs. */
  private static final class Sums {
    double e;
    double c;
    double q;
    double p;
    double over;
  }

  /** The numbers moved to 0..1, as far as the search needs them. */
  private interface Samples {
    double sum();

    /** The number that has {@code j} numbers before it in order. */
    double quantile(int j);

    void sums(double a, double b, int top, Sums into);
  }

  private static final class Lanes implements Samples {
    private final float[] v;
    private final float[] sorted;
    private final float   sum;

    Lanes(final double[] u) {
      v = new float[u.length];
      float total = 0;
      for (int i = 0; i < u.length; i++) {
        v[i] = (float) u[i];
        total += v[i];
      }
      sum = total;
      sorted = v.clone();
      Arrays.sort(sorted);
    }

    @Override
    public double sum() {
      return sum;
    }

    @Override
    public double quantile(final int j) {
      return sorted[j];
    }

    @Override
    public void sums(final double a, final double b, final int top, final Sums into) {
      final float low = (float) a;
      final float high = (float) b;
      final float last = top;
      final float size = (high - low) / last;
      final float per = size > 0 ? 1 / size : 0;
      final float[] e = new float[LANES];
      final float[] c = new float[LANES];
      final float[] q = new float[LANES];
      final float[] p = new float[LANES];
      for (int i = 0; i < v.length; i++) {
        float t = (v[i] - low) * per;
        t = Math.min(t > 0 ? t : 0, last);
        final float code = (t + 8388608f) - 8388608f;
        final float off = (v[i] - low) - code * size;
        final int lane = i % LANES;
        e[lane] += off * off;
        c[lane] += code;
        q[lane] += code * code;
        p[lane] += code * v[i];
      }
      into.e = total(e);
      into.c = total(c);
      into.q = total(q);
      into.p = total(p);
      into.over = 0.001 * into.e + 1e-10 * v.length;
    }

    private static float total(final float[] lanes) {
      float total = lanes[0];
      for (int i = 1; i < LANES; i++)
        total += lanes[i];
      return total;
    }
  }

  private static final class Histogram implements Samples {
    private final int      bins;
    private final int[]    counts;
    private final double[] totals;
    private final double   squares;

    Histogram(final double[] u) {
      final int power = Integer.highestOneBit(u.length - 1) << 1;
      bins = Math.clamp(power, 256, 1024);
      final int[] count = new int[bins];
      final double[] sum = new double[bins];
      double total = 0;
      for (final double value : u) {
        final int bin = Math.min((int) (value * bins), bins - 1);
        count[bin]++;
        sum[bin] += value;
        total += value * value;
      }
      squares = total;
      counts = new int[bins + 1];
      totals = new double[bins + 1];
      for (int j = 0; j < bins; j++) {
        counts[j + 1] = counts[j] + count[j];
        totals[j + 1] = totals[j] + sum[j];
      }
    }

    @Override
    public double sum() {
      return totals[bins];
    }

    @Override
    public double quantile(final int j) {
      int i = 0;
      while (counts[i] <= j)
        i++;
      return ((i - 1) + ((j - counts[i - 1]) + 0.5) / (counts[i] - counts[i - 1])) / bins;
    }

    @Override
    public void sums(final double a, final double b, final int top, final Sums into) {
      final double size = (b - a) / top;
      double e = squares;
      double c = 0;
      double q = 0;
      double p = 0;
      int count = 0;
      double total = 0;
      long doubtful = 0;
      for (int code = 0; code <= top; code++) {
        int end = bins;
        if (code != top) {
          final double halfway = a + (code + 0.5) * size;
          final int bin = Math.clamp((int) (halfway * bins), 0, bins - 1);
          doubtful += counts[bin + 1] - counts[bin];
          end = Math.clamp((int) (halfway * bins + 0.5), 0, bins);
        }
        final double here = counts[end] - count;
        final double s = totals[end] - total;
        count = counts[end];
        total = totals[end];
        final double value = a + code * size;
        e += value * (value * here - 2 * s);
        c += code * here;
        q += code * code * here;
        p += code * s;
      }
      into.e = e;
      into.c = c;
      into.q = q;
      into.p = p;
      into.over = doubtful * size / bins;
    }
  }

  /** Least squares in turns: round each number to a code, fit the range to the codes, and again. Null when nothing beats the whole range. */
  private static Range search(final float[] x, final float min, final float max, final int width) {
    final int n = x.length;
    final int top = (1 << width) - 1;
    final double span = (double) max - (double) min;
    final double[] u = new double[n];
    for (int i = 0; i < n; i++)
      u[i] = ((double) x[i] - (double) min) / span;

    final Samples samples = n <= LANE_LIMIT ? new Lanes(u) : new Histogram(u);
    final double sum = samples.sum();
    final double share = width == 2 ? 0.02 : 0.01;
    final int k = (int) Math.round((n - 1) * share);
    final double[] narrow = k > 0 ? new double[] { samples.quantile(k), samples.quantile(n - 1 - k) } : null;

    final Sums sums = new Sums();
    final double[] wholeStart = { 0, 1 };
    double least = Double.POSITIVE_INFINITY;
    double bestA = 0;
    double bestB = 1;
    double whole = 0;
    boolean wholeSet = false;
    final double[][] starts;
    if (width == 2 && narrow != null) {
      samples.sums(0, 1, top, sums);
      least = sums.e;
      whole = sums.e - sums.over;
      wholeSet = true;
      starts = new double[][] { narrow };
    } else
      starts = narrow != null ? new double[][] { wholeStart, narrow } : new double[][] { wholeStart };

    for (final double[] start : starts) {
      double a = start[0];
      double b = start[1];
      double previous = Double.POSITIVE_INFINITY;
      for (int round = 0; round < SEARCH_ROUNDS; round++) {
        samples.sums(a, b, top, sums);
        if (!wholeSet) {
          whole = sums.e - sums.over;
          wholeSet = true;
        }
        if (sums.e < least) {
          least = sums.e;
          bestA = a;
          bestB = b;
        }
        final double spread = sums.q - sums.c * sums.c / n;
        if (sums.e >= previous * 0.999 || spread <= 0)
          break;
        previous = sums.e;
        double size = (sums.p - sums.c * sum / n) / spread;
        if (!(size > 0))
          size = 0;
        a = (sum - size * sums.c) / n;
        b = a + size * top;
      }
    }

    if (bestA == 0 && bestB == 1)
      return null;

    final float far = (float) Math.max(Math.abs((double) min), Math.abs(min + span));
    final float gap = Math.nextUp(far) - far;
    final double rounding = 4 * (double) gap / span * Math.sqrt(n);
    final double noise = 1e-12 * n;
    final boolean clear = Math.sqrt(Math.max(least + noise, 0)) + rounding < Math.sqrt(Math.max(whole - noise, 0));
    return new Range(back(bestA, min, span), back(bestB, min, span), clear);
  }

  private static float back(final double z, final float min, final double span) {
    return positiveZero((float) Math.clamp(min + z * span, -(double) Float.MAX_VALUE, Float.MAX_VALUE));
  }
}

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
package com.arcadedb.query.postgresql.eval;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * The mathematical functions of PostgreSQL 18 that the evaluator did not have (fork issues #478 and #500): {@code exp}, {@code ln},
 * {@code log}, {@code cbrt}, the trigonometric and hyperbolic functions, {@code sign}, {@code div}, {@code gcd}, {@code lcm},
 * {@code factorial}, {@code width_bucket}, the scale functions, and {@code numeric ^ numeric} for any exponent. The {@code numeric}
 * forms give the scale that {@code numeric.c} gives (at least 16 significant digits, at least the scale of an argument), rounded
 * half away from zero; the {@code float8} forms follow {@code float.c}.
 */
final class MathFunctions {
  /** {@code NUMERIC_MIN_SIG_DIGITS}. */
  private static final int        MIN_SIGNIFICANT_DIGITS = 16;
  /** {@code NUMERIC_MAX_DISPLAY_SCALE}. */
  private static final int        MAX_DISPLAY_SCALE      = 1000;
  /** The largest natural logarithm that {@code exp_var} computes: a larger one overflows, or a smaller one gives zero. */
  private static final int        MAX_EXP_ARGUMENT       = 6_000;
  /** {@code NUMERIC_WEIGHT_MAX}-based limit of {@code factorial}, as in {@code numeric_fac}. */
  private static final int        MAX_FACTORIAL          = 32_177;
  private static final double     LN_10                  = Math.log(10.0);
  private static final BigDecimal NINE_TENTHS            = new BigDecimal("0.9");
  private static final BigDecimal ONE_POINT_ONE          = new BigDecimal("1.1");
  private static final BigDecimal TEN                    = BigDecimal.TEN;

  private MathFunctions() {
  }

  // ---- float8 ----

  static double sign(final double x) {
    return x > 0 ? 1.0 : x < 0 ? -1.0 : x;
  }

  static double exp(final double x) {
    final double result = Math.exp(x);
    if (Double.isNaN(x) || Double.isInfinite(x))
      return result;
    if (Double.isInfinite(result))
      throw floatRange("overflow");
    if (result == 0.0)
      throw floatRange("underflow");
    return result;
  }

  static double ln(final double x) {
    if (x == 0.0)
      throw new PostgreSQLEvaluationException("2201E", "cannot take logarithm of zero");
    if (x < 0.0)
      throw new PostgreSQLEvaluationException("2201E", "cannot take logarithm of a negative number");
    return Math.log(x);
  }

  static double log10(final double x) {
    if (x == 0.0)
      throw new PostgreSQLEvaluationException("2201E", "cannot take logarithm of zero");
    if (x < 0.0)
      throw new PostgreSQLEvaluationException("2201E", "cannot take logarithm of a negative number");
    return Math.log10(x);
  }

  static double cbrt(final double x) {
    return Math.cbrt(x);
  }

  /** The trigonometric and hyperbolic functions of one {@code float8}, by name, with the range errors of {@code float.c}. */
  static double trigonometric(final String name, final double x) {
    if (Double.isNaN(x))
      return x;
    switch (name) {
    case "sin", "cos", "tan", "cot": {
      if (Double.isInfinite(x))
        throw outOfInputRange();
      return switch (name) {
        case "sin" -> Math.sin(x);
        case "cos" -> Math.cos(x);
        case "tan" -> Math.tan(x);
        default -> 1.0 / Math.tan(x);
      };
    }
    case "asin":
      if (x < -1.0 || x > 1.0)
        throw outOfInputRange();
      return Math.asin(x);
    case "acos":
      if (x < -1.0 || x > 1.0)
        throw outOfInputRange();
      return Math.acos(x);
    case "atan":
      return Math.atan(x);
    case "sinh":
      return checked(Math.sinh(x), x);
    case "cosh":
      return checked(Math.cosh(x), x);
    case "tanh":
      return Math.tanh(x);
    case "asinh":
      return x == 0.0 || Double.isInfinite(x) ? x : Math.log(Math.abs(x) + Math.sqrt(x * x + 1.0)) * Math.signum(x);
    case "acosh":
      if (x < 1.0)
        throw outOfInputRange();
      return Double.isInfinite(x) ? x : Math.log(x + Math.sqrt(x * x - 1.0));
    case "atanh":
      if (x < -1.0 || x > 1.0)
        throw outOfInputRange();
      return 0.5 * Math.log((1.0 + x) / (1.0 - x));
    default:
      throw new IllegalArgumentException(name);
    }
  }

  static double atan2(final double y, final double x) {
    return Math.atan2(y, x);
  }

  private static double checked(final double result, final double x) {
    if (Double.isInfinite(result) && !Double.isInfinite(x))
      throw floatRange("overflow");
    return result;
  }

  private static PostgreSQLEvaluationException outOfInputRange() {
    return new PostgreSQLEvaluationException("22003", "input is out of range");
  }

  private static PostgreSQLEvaluationException floatRange(final String what) {
    return new PostgreSQLEvaluationException("22003", "value out of range: " + what);
  }

  // ---- numeric ----

  static BigDecimal sign(final BigDecimal x) {
    return BigDecimal.valueOf(x.signum());
  }

  static BigDecimal div(final BigDecimal a, final BigDecimal b) {
    if (b.signum() == 0)
      throw PostgreSQLEvaluationException.divisionByZero();
    return a.divideToIntegralValue(b).setScale(0, RoundingMode.DOWN);
  }

  static int scale(final BigDecimal x) {
    return Math.max(x.scale(), 0);
  }

  static int minScale(final BigDecimal x) {
    return x.signum() == 0 ? 0 : Math.max(x.stripTrailingZeros().scale(), 0);
  }

  static BigDecimal trimScale(final BigDecimal x) {
    return x.signum() == 0 ? BigDecimal.ZERO : x.setScale(Math.max(x.stripTrailingZeros().scale(), 0), RoundingMode.UNNECESSARY);
  }

  static BigDecimal factorial(final long n) {
    if (n < 0)
      throw new PostgreSQLEvaluationException("22003", "factorial of a negative number is undefined");
    if (n > MAX_FACTORIAL)
      throw new PostgreSQLEvaluationException("22003", "value overflows numeric format");
    BigInteger result = BigInteger.ONE;
    for (long i = 2; i <= n; i++)
      result = result.multiply(BigInteger.valueOf(i));
    return new BigDecimal(result);
  }

  /** {@code gcd} of two integers of {@code int4} ({@code bits} 32) or {@code int8} (64), never negative. */
  static long gcd(final long a, final long b, final int bits) {
    final BigInteger g = BigInteger.valueOf(a).gcd(BigInteger.valueOf(b));
    return fits(g, bits);
  }

  static long lcm(final long a, final long b, final int bits) {
    if (a == 0 || b == 0)
      return 0;
    final BigInteger x = BigInteger.valueOf(a).abs();
    final BigInteger y = BigInteger.valueOf(b).abs();
    return fits(x.divide(x.gcd(y)).multiply(y), bits);
  }

  private static long fits(final BigInteger value, final int bits) {
    if (value.bitLength() > bits - 1)
      throw new PostgreSQLEvaluationException("22003", (bits == 32 ? "integer" : "bigint") + " out of range");
    return value.longValue();
  }

  static BigDecimal gcd(final BigDecimal a, final BigDecimal b) {
    final int scale = Math.max(scale(a), scale(b));
    final BigInteger x = a.setScale(scale).unscaledValue();
    final BigInteger y = b.setScale(scale).unscaledValue();
    return new BigDecimal(x.gcd(y), scale);
  }

  static BigDecimal lcm(final BigDecimal a, final BigDecimal b) {
    final int scale = Math.max(scale(a), scale(b));
    final BigInteger x = a.setScale(scale).unscaledValue().abs();
    final BigInteger y = b.setScale(scale).unscaledValue().abs();
    if (x.signum() == 0 || y.signum() == 0)
      return BigDecimal.ZERO.setScale(scale);
    final BigDecimal result = new BigDecimal(x.divide(x.gcd(y)).multiply(y), scale);
    Numbers.checkIntegerDigits(result);
    return result;
  }

  /** {@code width_bucket(operand, low, high, count)} of {@code numeric} values. */
  static int widthBucket(final BigDecimal operand, final BigDecimal low, final BigDecimal high, final int count) {
    if (count <= 0)
      throw new PostgreSQLEvaluationException("2201G", "count must be greater than zero");
    final int direction = low.compareTo(high);
    if (direction == 0)
      throw new PostgreSQLEvaluationException("2201G", "lower bound cannot equal upper bound");
    final boolean ascending = direction < 0;
    if (ascending ? operand.compareTo(low) < 0 : operand.compareTo(low) > 0)
      return 0;
    if (ascending ? operand.compareTo(high) >= 0 : operand.compareTo(high) <= 0)
      return plusOne(count);
    final BigDecimal numerator = operand.subtract(low).multiply(BigDecimal.valueOf(count));
    final BigDecimal width = high.subtract(low);
    return plusOne(numerator.divide(width, 0, RoundingMode.FLOOR).intValueExact()) ;
  }

  /** {@code width_bucket} of {@code float8} values. */
  static int widthBucket(final double operand, final double low, final double high, final int count) {
    if (count <= 0)
      throw new PostgreSQLEvaluationException("2201G", "count must be greater than zero");
    if (Double.isNaN(operand) || Double.isNaN(low) || Double.isNaN(high))
      throw new PostgreSQLEvaluationException("2201G", "operand, lower bound, and upper bound cannot be NaN");
    if (Double.isInfinite(low) || Double.isInfinite(high))
      throw new PostgreSQLEvaluationException("2201G", "lower and upper bounds must be finite");
    if (low == high)
      throw new PostgreSQLEvaluationException("2201G", "lower bound cannot equal upper bound");
    if (low < high) {
      if (operand < low)
        return 0;
      if (operand >= high)
        return plusOne(count);
      return plusOne(bucket(operand - low, high - low, operand / 2 - low / 2, high / 2 - low / 2, count));
    }
    if (operand > low)
      return 0;
    if (operand <= high)
      return plusOne(count);
    return plusOne(bucket(low - operand, low - high, low / 2 - operand / 2, low / 2 - high / 2, count));
  }

  /**
   * The zero based bucket of a float8 operand as {@code width_bucket_float8} counts it: a distance that overflows to infinity is
   * measured on halved bounds, and a quotient that rounds up to one stays in the last bucket.
   */
  private static int bucket(final double offset, final double width, final double halfOffset, final double halfWidth,
      final int count) {
    final double result = Double.isInfinite(width) ? count * (halfOffset / halfWidth) : count * (offset / width);
    return result >= count ? count - 1 : (int) result;
  }

  private static int plusOne(final int value) {
    if (value == Integer.MAX_VALUE)
      throw PostgreSQLEvaluationException.outOfRange(PgType.INT4);
    return value + 1;
  }

  // ---- exp, ln, log and power of numeric ----

  /** {@code exp(numeric)}, as {@code numeric_exp} gives it. */
  static BigDecimal exp(final BigDecimal x) {
    final double value = x.doubleValue() / LN_10;
    final int dweight = (int) value;
    final int scale = clamp(MIN_SIGNIFICANT_DIGITS - dweight, scale(x));
    return expToScale(x, scale);
  }

  private static BigDecimal expToScale(final BigDecimal x, final int scale) {
    if (x.compareTo(BigDecimal.valueOf(MAX_EXP_ARGUMENT)) > 0)
      throw new PostgreSQLEvaluationException("22003", "value overflows numeric format");
    if (x.compareTo(BigDecimal.valueOf(-MAX_EXP_ARGUMENT)) < 0)
      return BigDecimal.ZERO.setScale(scale);
    final int digits = Math.max((int) (x.doubleValue() / LN_10), 0) + scale + 12;
    final BigDecimal result = bigExp(x, new MathContext(digits, RoundingMode.HALF_EVEN));
    final BigDecimal rounded = result.setScale(scale, RoundingMode.HALF_UP);
    Numbers.checkIntegerDigits(rounded);
    return rounded;
  }

  /** {@code ln(numeric)}, as {@code numeric_ln} gives it. */
  static BigDecimal ln(final BigDecimal x) {
    checkLogArgument(x);
    final int scale = clamp(MIN_SIGNIFICANT_DIGITS - estimateLnDweight(x), scale(x));
    return lnToScale(x, scale);
  }

  private static BigDecimal lnToScale(final BigDecimal x, final int scale) {
    final int digits = Math.max(estimateLnDweight(x), 0) + scale + 12;
    return bigLn(x, new MathContext(digits, RoundingMode.HALF_EVEN)).setScale(scale, RoundingMode.HALF_UP);
  }

  /** {@code log(base, x)} of {@code numeric} values; {@code log(x)} and {@code log10(x)} are the base 10. */
  static BigDecimal log(final BigDecimal base, final BigDecimal x) {
    checkLogArgument(base);
    checkLogArgument(x);
    final int resultDweight = estimateLnDweight(x) - estimateLnDweight(base);
    final int scale = clamp(MIN_SIGNIFICANT_DIGITS - resultDweight, Math.max(scale(base), scale(x)));
    final int digits = Math.max(resultDweight, 0) + scale + 16;
    final MathContext context = new MathContext(digits + 8, RoundingMode.HALF_EVEN);
    final BigDecimal lnBase = bigLn(base, context);
    if (lnBase.signum() == 0)
      throw PostgreSQLEvaluationException.divisionByZero();
    final BigDecimal quotient = bigLn(x, context).divide(lnBase, new MathContext(digits, RoundingMode.HALF_EVEN));
    return quotient.setScale(scale, RoundingMode.HALF_UP);
  }

  static BigDecimal log10(final BigDecimal x) {
    return log(TEN, x);
  }

  private static void checkLogArgument(final BigDecimal x) {
    if (x.signum() == 0)
      throw new PostgreSQLEvaluationException("2201E", "cannot take logarithm of zero");
    if (x.signum() < 0)
      throw new PostgreSQLEvaluationException("2201E", "cannot take logarithm of a negative number");
  }

  /**
   * {@code numeric ^ numeric} for an exponent that is not a positive integer or a base that {@link Numbers} does not take: the
   * result is {@code exp(exponent * ln(base))} at the scale that {@code power_var} gives it.
   */
  static BigDecimal power(final BigDecimal base, final BigDecimal exponent) {
    if (base.signum() == 0) {
      if (exponent.signum() < 0)
        throw new PostgreSQLEvaluationException("2201F", "zero raised to a negative power is undefined");
      return exponent.signum() == 0 ? BigDecimal.ONE.setScale(MIN_SIGNIFICANT_DIGITS) : BigDecimal.ZERO.setScale(MIN_SIGNIFICANT_DIGITS);
    }
    final boolean integral = exponent.stripTrailingZeros().scale() <= 0;
    if (base.signum() < 0 && !integral)
      throw new PostgreSQLEvaluationException("2201F", "a negative number raised to a non-integer power yields a complex result");
    final boolean negate = base.signum() < 0 && exponent.remainder(BigDecimal.valueOf(2)).signum() != 0;
    final BigDecimal magnitude = base.abs();
    // the decimal logarithm of the result decides the scale and the limits
    final double lnValue = lnDouble(magnitude) * exponent.doubleValue();
    if (lnValue > MAX_EXP_ARGUMENT)
      throw new PostgreSQLEvaluationException("22003", "value overflows numeric format");
    final int operandScale = Math.max(scale(base), scale(exponent));
    if (lnValue < -MAX_EXP_ARGUMENT)
      return BigDecimal.ZERO.setScale(clamp(MIN_SIGNIFICANT_DIGITS, operandScale));
    final int dweight = (int) (lnValue / LN_10);
    final int scale = clamp(MIN_SIGNIFICANT_DIGITS - dweight, operandScale);
    final int digits = Math.max(dweight, 0) + scale + 20 + (int) Math.abs(lnValue) / 10;
    final MathContext context = new MathContext(digits + 12, RoundingMode.HALF_EVEN);
    final BigDecimal product = bigLn(magnitude, context).multiply(exponent, context);
    final BigDecimal result = bigExp(product, new MathContext(digits, RoundingMode.HALF_EVEN)).setScale(scale, RoundingMode.HALF_UP);
    Numbers.checkIntegerDigits(result);
    return negate ? result.negate() : result;
  }

  private static double lnDouble(final BigDecimal x) {
    if (x.compareTo(NINE_TENTHS) > 0 && x.compareTo(ONE_POINT_ONE) < 0)
      return Math.log1p(x.subtract(BigDecimal.ONE).doubleValue());
    final int exponent = x.precision() - x.scale() - 1;
    return Math.log(x.movePointLeft(exponent).doubleValue()) + exponent * LN_10;
  }

  /** {@code estimate_ln_dweight} of {@code numeric.c}: the decimal weight of the logarithm of a positive number. */
  static int estimateLnDweight(final BigDecimal x) {
    if (x.compareTo(NINE_TENTHS) >= 0 && x.compareTo(ONE_POINT_ONE) <= 0) {
      final BigDecimal distance = x.subtract(BigDecimal.ONE);
      if (distance.signum() == 0)
        return 0;
      final int[] first = Numbers.weightAndFirstDigit(distance);
      return first[0] * 4 + (int) Math.log10(first[1]);
    }
    final BigDecimal magnitude = x.abs();
    // the first two base-10000 digits of the number
    final int exponent = magnitude.precision() - magnitude.scale() - 1;
    final int weight = Math.floorDiv(exponent, 4);
    final BigDecimal shifted = magnitude.movePointLeft(4 * weight);
    long digits = shifted.setScale(0, RoundingMode.FLOOR).longValue();
    int dweight = weight * 4;
    final BigDecimal rest = shifted.subtract(BigDecimal.valueOf(digits));
    if (rest.signum() != 0) {
      digits = digits * 10_000 + rest.movePointRight(4).setScale(0, RoundingMode.FLOOR).longValue();
      dweight -= 4;
    }
    final double lnVar = Math.log((double) digits) + dweight * LN_10;
    return (int) Math.log10(Math.abs(lnVar));
  }

  private static int clamp(final int scale, final int minimum) {
    return Math.min(Math.max(scale, Math.max(minimum, 0)), MAX_DISPLAY_SCALE);
  }

  // ---- arbitrary precision exp and ln ----

  /** {@code 2 * atanh(z)} by its series, for a small {@code z}. */
  private static BigDecimal twoAtanh(final BigDecimal z, final MathContext context) {
    final BigDecimal square = z.multiply(z, context);
    BigDecimal power = z;
    BigDecimal sum = z;
    final BigDecimal epsilon = BigDecimal.ONE.movePointLeft(context.getPrecision() + 2);
    for (int k = 3; ; k += 2) {
      power = power.multiply(square, context);
      final BigDecimal term = power.divide(BigDecimal.valueOf(k), context);
      sum = sum.add(term, context);
      if (term.abs().compareTo(epsilon.multiply(sum.abs().max(epsilon))) < 0)
        break;
    }
    return sum.multiply(BigDecimal.valueOf(2), context);
  }

  private static BigDecimal ln2(final MathContext context) {
    return twoAtanh(BigDecimal.ONE.divide(BigDecimal.valueOf(3), context), context);
  }

  private static BigDecimal ln10(final MathContext context) {
    final BigDecimal ln125 = twoAtanh(BigDecimal.ONE.divide(BigDecimal.valueOf(9), context), context);
    return ln2(context).multiply(BigDecimal.valueOf(3), context).add(ln125, context);
  }

  /** The natural logarithm of a positive number to the context, which the caller gives guard digits. */
  static BigDecimal bigLn(final BigDecimal x, final MathContext context) {
    final MathContext work = new MathContext(context.getPrecision() + 12, RoundingMode.HALF_EVEN);
    final int exponent = x.precision() - x.scale() - 1;
    BigDecimal m = x.movePointLeft(exponent);
    // m is in [1, 10): take square roots until it is close to 1
    int roots = 0;
    while (m.compareTo(new BigDecimal("1.05")) > 0 && roots < 40) {
      m = m.sqrt(work);
      roots++;
    }
    BigDecimal result = BigDecimal.ZERO;
    if (m.compareTo(BigDecimal.ONE) != 0) {
      final BigDecimal z = m.subtract(BigDecimal.ONE).divide(m.add(BigDecimal.ONE), work);
      result = twoAtanh(z, work).multiply(new BigDecimal(BigInteger.ONE.shiftLeft(roots)), work);
    }
    if (exponent != 0)
      result = result.add(ln10(work).multiply(BigDecimal.valueOf(exponent), work), work);
    return result.round(context);
  }

  /** {@code exp(x)} to the context, for {@code |x|} up to 6000. */
  static BigDecimal bigExp(final BigDecimal x, final MathContext context) {
    final MathContext work = new MathContext(context.getPrecision() + 20, RoundingMode.HALF_EVEN);
    if (x.signum() == 0)
      return BigDecimal.ONE;
    final BigDecimal ln2 = ln2(work);
    final BigInteger n = x.divide(ln2, work).setScale(0, RoundingMode.HALF_EVEN).toBigInteger();
    BigDecimal r = x.subtract(ln2.multiply(new BigDecimal(n), work), work);
    // r is within 0.35: halve it a few times, sum the series, and square back
    final int halvings = 10;
    r = r.divide(new BigDecimal(BigInteger.ONE.shiftLeft(halvings)), work);
    BigDecimal term = BigDecimal.ONE;
    BigDecimal sum = BigDecimal.ONE;
    final BigDecimal epsilon = BigDecimal.ONE.movePointLeft(work.getPrecision() + 2);
    for (int k = 1; k < 10_000; k++) {
      term = term.multiply(r, work).divide(BigDecimal.valueOf(k), work);
      sum = sum.add(term, work);
      if (term.abs().compareTo(epsilon) < 0)
        break;
    }
    for (int i = 0; i < halvings; i++)
      sum = sum.multiply(sum, work);
    final int shift = n.intValueExact();
    final BigDecimal scaled = shift >= 0 ? sum.multiply(new BigDecimal(BigInteger.ONE.shiftLeft(shift)), work)
        : sum.divide(new BigDecimal(BigInteger.ONE.shiftLeft(-shift)), work);
    return scaled.round(context);
  }
}

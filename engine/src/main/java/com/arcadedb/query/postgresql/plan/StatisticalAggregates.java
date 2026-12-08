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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.query.postgresql.eval.Casts;
import com.arcadedb.query.postgresql.eval.Comparison;
import com.arcadedb.query.postgresql.eval.Numbers;
import com.arcadedb.query.postgresql.eval.PgInterval;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * The aggregates of PostgreSQL 18 beyond {@code count}, {@code sum}, {@code avg}, {@code min} and {@code max} (fork issue #484):
 * {@code bool_and}, {@code bool_or}, {@code every}, {@code bit_and}, {@code bit_or}, {@code bit_xor}, the variances and the
 * standard deviations, the two-argument statistics ({@code corr}, {@code covar_*}, {@code regr_*}), {@code any_value}, and the
 * ordered-set aggregates {@code percentile_cont}, {@code percentile_disc} and {@code mode}. Floating point statistics use the
 * recurrences of {@code float8_accum} and {@code float8_regr_accum}, so that the digits are those of PostgreSQL; the statistics
 * of integers and numbers are {@code numeric}, computed by the formulas of {@code numeric_stddev_internal}.
 */
final class StatisticalAggregates {
  private StatisticalAggregates() {
  }

  static boolean handles(final String name) {
    return switch (name) {
      case "bool_and", "bool_or", "every", "bit_and", "bit_or", "bit_xor", "variance", "var_samp", "var_pop", "stddev",
          "stddev_samp", "stddev_pop", "corr", "covar_pop", "covar_samp", "regr_slope", "regr_intercept", "regr_r2", "regr_count",
          "regr_avgx", "regr_avgy", "regr_sxx", "regr_syy", "regr_sxy", "any_value", "percentile_cont", "percentile_disc",
          "mode" -> true;
      default -> false;
    };
  }

  static SelectPlan.Accumulator create(final SelectPlan.AggregateSpec spec) {
    final String name = spec.name();
    switch (name) {
    case "bool_and", "every", "bool_or": {
      final boolean and = !name.equals("bool_or");
      return new SelectPlan.Accumulator() {
        private Boolean result;

        @Override
        public void add(final Object value) {
          if (value == null)
            return;
          final boolean v = (Boolean) value;
          result = result == null ? v : and ? result && v : result || v;
        }

        @Override
        public Object result() {
          return result;
        }
      };
    }
    case "bit_and", "bit_or", "bit_xor":
      return new SelectPlan.Accumulator() {
        private Long result;

        @Override
        public void add(final Object value) {
          if (value == null)
            return;
          final long v = ((Number) value).longValue();
          result = result == null ? v : name.equals("bit_and") ? result & v : name.equals("bit_or") ? result | v : result ^ v;
        }

        @Override
        public Object result() {
          if (result == null)
            return null;
          return switch (spec.resultType()) {
            case INT2 -> (Object) (short) (long) result;
            case INT4 -> (Object) (int) (long) result;
            default -> result;
          };
        }
      };
    case "any_value":
      return new SelectPlan.Accumulator() {
        private Object first;

        @Override
        public void add(final Object value) {
          if (first == null)
            first = value;
        }

        @Override
        public Object result() {
          return first;
        }
      };
    case "variance", "var_samp", "var_pop", "stddev", "stddev_samp", "stddev_pop":
      return spec.resultType() == PgType.NUMERIC ? numericVariance(name) : floatVariance(name);
    case "percentile_cont", "percentile_disc", "mode":
      return orderedSet(spec);
    default:
      return regression(name);
    }
  }

  private static boolean sample(final String name) {
    return name.endsWith("samp") || name.equals("variance") || name.equals("stddev");
  }

  private static SelectPlan.Accumulator numericVariance(final String name) {
    final boolean sample = sample(name);
    final boolean root = name.startsWith("stddev");
    return new SelectPlan.Accumulator() {
      private long       n;
      private BigDecimal sum   = BigDecimal.ZERO;
      private BigDecimal sumSq = BigDecimal.ZERO;

      @Override
      public void add(final Object value) {
        if (value == null)
          return;
        final BigDecimal x = (BigDecimal) Numbers.widen(value, PgType.NUMERIC);
        n++;
        sum = sum.add(x);
        sumSq = sumSq.add(x.multiply(x));
      }

      @Override
      public Object result() {
        if (n == 0 || sample && n == 1)
          return null;
        final BigDecimal count = BigDecimal.valueOf(n);
        final BigDecimal numerator = count.multiply(sumSq).subtract(sum.multiply(sum));
        final BigDecimal denominator = sample ? count.multiply(BigDecimal.valueOf(n - 1)) : count.multiply(count);
        // no spread at all is a plain 0, whatever the scale of the values
        if (numerator.signum() == 0)
          return BigDecimal.ZERO;
        final BigDecimal variance = Numbers.divideNumeric(numerator, denominator);
        if (!root)
          return variance;
        final int scale = variance.scale();
        final BigDecimal sqrt = variance.sqrt(new MathContext(variance.precision() + scale + 10, RoundingMode.HALF_EVEN));
        return sqrt.setScale(scale, RoundingMode.HALF_UP);
      }
    };
  }

  private static SelectPlan.Accumulator floatVariance(final String name) {
    final boolean sample = sample(name);
    final boolean root = name.startsWith("stddev");
    return new SelectPlan.Accumulator() {
      private double n;
      private double sx;
      private double sxx;

      @Override
      public void add(final Object value) {
        if (value == null)
          return;
        final double x = ((Number) value).doubleValue();
        final double newN = n + 1.0;
        final double newSx = sx + x;
        if (n > 0.0) {
          final double tmp = x * newN - newSx;
          sxx = sxx + tmp * tmp / (newN * n);
        } else
          sxx = 0.0;
        n = newN;
        sx = newSx;
      }

      @Override
      public Object result() {
        if (n == 0.0 || sample && n == 1.0)
          return null;
        final double variance = sxx / (sample ? n - 1.0 : n);
        return root ? Math.sqrt(variance) : variance;
      }
    };
  }

  /** The statistics of two arguments: {@code f(Y, X)}, whose value is the first argument and whose second is the delimiter. */
  private static SelectPlan.Accumulator regression(final String name) {
    return new SelectPlan.Accumulator() {
      private double n;
      private double sx;
      private double sxx;
      private double sy;
      private double syy;
      private double sxy;

      @Override
      public void add(final Object value) {
        throw new IllegalStateException("A statistic of two arguments reads two values");
      }

      @Override
      public void add(final Object yValue, final Object xValue) {
        if (yValue == null || xValue == null)
          return;
        final double y = ((Number) yValue).doubleValue();
        final double x = ((Number) xValue).doubleValue();
        final double newN = n + 1.0;
        final double newSx = sx + x;
        final double newSy = sy + y;
        if (n > 0.0) {
          final double tmpX = x * newN - newSx;
          final double tmpY = y * newN - newSy;
          final double divisor = newN * n;
          sxx = sxx + tmpX * tmpX / divisor;
          syy = syy + tmpY * tmpY / divisor;
          sxy = sxy + tmpX * tmpY / divisor;
        } else {
          sxx = 0.0;
          syy = 0.0;
          sxy = 0.0;
        }
        n = newN;
        sx = newSx;
        sy = newSy;
      }

      @Override
      public Object result() {
        if (name.equals("regr_count"))
          return (long) n;
        if (n == 0.0)
          return null;
        switch (name) {
        case "covar_pop":
          return sxy / n;
        case "covar_samp":
          return n < 2.0 ? null : sxy / (n - 1.0);
        case "regr_avgx":
          return sx / n;
        case "regr_avgy":
          return sy / n;
        case "regr_sxx":
          return sxx;
        case "regr_syy":
          return syy;
        case "regr_sxy":
          return sxy;
        case "regr_slope":
          return sxx == 0.0 ? null : sxy / sxx;
        case "regr_intercept":
          return sxx == 0.0 ? null : (sy - sx * (sxy / sxx)) / n;
        case "regr_r2":
          if (sxx == 0.0)
            return null;
          return syy == 0.0 ? (Object) 1.0 : (Object) Math.min(1.0, sxy * sxy / (sxx * syy));
        default: {
          // corr
          if (sxx == 0.0 || syy == 0.0)
            return null;
          final double r = sxy / Math.sqrt(sxx * syy);
          return Math.max(-1.0, Math.min(1.0, r));
        }
        }
      }
    };
  }

  /** {@code percentile_cont}, {@code percentile_disc} and {@code mode}: the rows come in the order of the {@code WITHIN GROUP} sort. */
  private static SelectPlan.Accumulator orderedSet(final SelectPlan.AggregateSpec spec) {
    final String name = spec.name();
    return new SelectPlan.Accumulator() {
      private final List<Object> values = new ArrayList<>();
      private Object fraction;

      @Override
      public void add(final Object value) {
        add(value, null);
      }

      @Override
      public void add(final Object value, final Object percentile) {
        if (fraction == null)
          fraction = percentile;
        if (value != null)
          values.add(value);
      }

      @Override
      public Object result() {
        if (name.equals("mode"))
          return mode();
        if (fraction == null)
          return null;
        final double p = ((Number) fraction).doubleValue();
        if (Double.isNaN(p) || p < 0.0 || p > 1.0)
          throw new PostgreSQLEvaluationException("22003", "percentile value " + Casts.toText(p, PgType.FLOAT8) + " is not between 0 and 1");
        if (values.isEmpty())
          return null;
        if (name.equals("percentile_disc")) {
          final long row = Math.max(1L, (long) Math.ceil(p * values.size()));
          return values.get((int) row - 1);
        }
        final double position = p * (values.size() - 1);
        final int first = (int) Math.floor(position);
        final int second = (int) Math.ceil(position);
        final Object low = values.get(first);
        final Object high = values.get(second);
        if (first == second)
          return spec.argumentType() == PgType.INTERVAL ? low : (Object) ((Number) low).doubleValue();
        final double proportion = position - first;
        if (spec.argumentType() == PgType.INTERVAL) {
          final PgInterval lo = (PgInterval) low;
          final PgInterval hi = (PgInterval) high;
          return lo.plus(hi.plus(lo, true).times(proportion), false);
        }
        final double lo = ((Number) low).doubleValue();
        final double hi = ((Number) high).doubleValue();
        return lo + (hi - lo) * proportion;
      }

      private Object mode() {
        Object best = null;
        long bestCount = 0;
        Object current = null;
        long count = 0;
        for (final Object value : values) {
          if (current != null && Comparison.compare(spec.argumentType(), current, value) == 0)
            count++;
          else {
            current = value;
            count = 1;
          }
          if (count > bestCount) {
            bestCount = count;
            best = current;
          }
        }
        return best;
      }
    };
  }
}

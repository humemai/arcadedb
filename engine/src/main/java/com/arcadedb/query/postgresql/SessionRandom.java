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
package com.arcadedb.query.postgresql;

import java.util.concurrent.ThreadLocalRandom;

/**
 * The generator behind {@code random()} and {@code setseed()} (fork issue #633), the one of PostgreSQL 18: xoroshiro128** seeded
 * through splitmix64, a double of its high 52 bits as {@code pg_prng_double} makes it. {@code setseed(x)} seeds it with
 * {@code (long) (x * (2^52 - 1))}, as {@code pg_prng_fseed} does, so the values after it are PostgreSQL's. Without a
 * {@code setseed} it starts from a random seed. A session is the thread that runs the statements of one connection, as for
 * {@link SessionSequences}; a database that is used without a connection has one generator for each thread.
 */
public final class SessionRandom {
  private static final class State {
    private long s0;
    private long s1;
  }

  private static final ThreadLocal<State> SESSION = new ThreadLocal<>();

  private SessionRandom() {
  }

  /** Seeds the generator of this session as {@code setseed(seed)} does; the caller has checked the range of {@code seed}. */
  public static void setSeed(final double seed) {
    // pg_prng_fseed: about 52 mantissa bits, the sign counts too
    seed((long) ((double) ((1L << 52) - 1) * seed));
  }

  /** The next value of {@code random()}: {@code 0 <= x < 1}. */
  public static double next() {
    State state = SESSION.get();
    if (state == null) {
      seed(ThreadLocalRandom.current().nextLong());
      state = SESSION.get();
    }
    final long s0 = state.s0;
    final long sx = state.s1 ^ s0;
    final long value = Long.rotateLeft(s0 * 5, 7) * 9;
    state.s0 = Long.rotateLeft(s0, 24) ^ sx ^ (sx << 16);
    state.s1 = Long.rotateLeft(sx, 37);
    return (value >>> 12) * 0x1.0p-52;
  }

  /** Forgets the seed: the session ended. */
  public static void clear() {
    SESSION.remove();
  }

  private static void seed(final long seed) {
    final State state = new State();
    final long[] splitmix = { seed };
    state.s0 = splitmix64(splitmix);
    state.s1 = splitmix64(splitmix);
    // PostgreSQL avoids the all-zero state, which would give zeros for ever
    if (state.s0 == 0 && state.s1 == 0)
      state.s0 = 1;
    SESSION.set(state);
  }

  private static long splitmix64(final long[] state) {
    state[0] += 0x9E3779B97F4A7C15L;
    long z = state[0];
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }
}

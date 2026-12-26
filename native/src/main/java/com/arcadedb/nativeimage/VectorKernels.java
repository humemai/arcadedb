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
package com.arcadedb.nativeimage;

import com.oracle.svm.core.Uninterruptible;
import jdk.graal.compiler.word.Word;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CFunction.Transition;
import org.graalvm.nativeimage.c.type.CFloatPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import sun.misc.Unsafe;

import java.util.Objects;

/**
 * The vector distances of {@code vector-kernels.c}, on Java arrays that are not copied. The methods that hand an array to C are
 * uninterruptible and their calls make no transition, so the garbage collector cannot move the array in the meantime. A call takes well
 * under a microsecond, which is all it can delay a collection.
 */
final class VectorKernels {
  private VectorKernels() {
  }

  static float dot(final float[] a, final int aOffset, final float[] b, final int bOffset, final int length) {
    return dot(a, address(a, aOffset, length), b, address(b, bOffset, length), length);
  }

  static float squareDistance(final float[] a, final int aOffset, final float[] b, final int bOffset, final int length) {
    return squareDistance(a, address(a, aOffset, length), b, address(b, bOffset, length), length);
  }

  static float cosine(final float[] a, final int aOffset, final float[] b, final int bOffset, final int length) {
    final CFloatPointer sums = StackValue.get(3, CFloatPointer.class);
    cosine(a, address(a, aOffset, length), b, address(b, bOffset, length), length, sums);
    return (float) (sums.read(0) / Math.sqrt((double) sums.read(1) * (double) sums.read(2)));
  }

  /** Where the element is, in bytes from the start of the array object. */
  private static long address(final float[] array, final int offset, final int length) {
    Objects.checkFromIndexSize(offset, length, array.length);
    return Unsafe.ARRAY_FLOAT_BASE_OFFSET + (long) offset * Float.BYTES;
  }

  @Uninterruptible(reason = "C reads the arrays: they must not move")
  private static float dot(final float[] a, final long aAddress, final float[] b, final long bAddress, final int length) {
    return dot(pointer(a, aAddress), pointer(b, bAddress), length);
  }

  @Uninterruptible(reason = "C reads the arrays: they must not move")
  private static float squareDistance(final float[] a, final long aAddress, final float[] b, final long bAddress, final int length) {
    return squareDistance(pointer(a, aAddress), pointer(b, bAddress), length);
  }

  @Uninterruptible(reason = "C reads the arrays: they must not move")
  private static void cosine(final float[] a, final long aAddress, final float[] b, final long bAddress, final int length,
      final CFloatPointer sums) {
    cosine(pointer(a, aAddress), pointer(b, bAddress), length, sums);
  }

  @Uninterruptible(reason = "the pointer is good only as long as the array cannot move", callerMustBe = true)
  private static Pointer pointer(final float[] array, final long address) {
    return Word.objectToUntrackedPointer(array).add(WordFactory.unsigned(address));
  }

  @CFunction(value = "arcadedb_vector_dot", transition = Transition.NO_TRANSITION)
  private static native float dot(Pointer a, Pointer b, int length);

  @CFunction(value = "arcadedb_vector_l2", transition = Transition.NO_TRANSITION)
  private static native float squareDistance(Pointer a, Pointer b, int length);

  @CFunction(value = "arcadedb_vector_cosine", transition = Transition.NO_TRANSITION)
  private static native void cosine(Pointer a, Pointer b, int length, CFloatPointer sums);
}

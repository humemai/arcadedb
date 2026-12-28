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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** The order of a run of {@code INNER} joins (fork issue #682) on estimates given by hand. */
class JoinOrderTest {

  private static JoinOrder.Input input(final String name, final long rows) {
    return new JoinOrder.Input(Set.of(name), rows, rows);
  }

  private static List<String> names(final List<JoinOrder.Input> inputs, final int[] order) {
    final List<String> out = new ArrayList<>();
    for (final int position : order)
      out.add(inputs.get(position).relations().iterator().next());
    return out;
  }

  private static final JoinOrder.Keys NO_KEYS = (input, joined) -> false;

  @Test
  void noInputIsTakenThatNothingLinksWhileALinkedOneIsLeft() {
    // Q9 shape: part and supplier have no condition between them, lineitem links both
    final List<JoinOrder.Input> inputs = List.of(input("part", 200), input("supplier", 100), input("lineitem", 6000));
    final List<Set<String>> links = List.of(Set.of("part", "lineitem"), Set.of("supplier", "lineitem"));
    final List<String> order = names(inputs, JoinOrder.order(inputs, links, NO_KEYS));
    assertThat(order.get(1)).isEqualTo("lineitem");
    assertThat(order).containsExactlyInAnyOrder("part", "supplier", "lineitem");
  }

  @Test
  void theSmallestLinkedInputStarts() {
    final List<JoinOrder.Input> inputs = List.of(input("a", 500), input("b", 50), input("c", 20), input("lonely", 1));
    final List<Set<String>> links = List.of(Set.of("a", "b"), Set.of("b", "c"));
    final int[] order = JoinOrder.order(inputs, links, NO_KEYS);
    assertThat(names(inputs, order).get(0)).isEqualTo("c");
    assertThat(names(inputs, order).get(3)).as("the unlinked input comes last").isEqualTo("lonely");
  }

  @Test
  void anInputKeyedByTheJoinLeavesNoMoreRowsThanTheLeftSide() {
    // after f (100 rows): d is joined on its key, g by a column that is no key and holds more rows
    final List<JoinOrder.Input> inputs = List.of(input("f", 100), input("g", 5000), input("d", 3000));
    final List<Set<String>> links = List.of(Set.of("f", "g"), Set.of("f", "d"));
    final int[] order = JoinOrder.order(inputs, links, (input, joined) -> input == 2);
    assertThat(names(inputs, order)).containsExactly("f", "d", "g");
  }

  @Test
  void anInputThatRefersToAKeyLeavesTheShareOfItThatIsLeft() {
    // p keeps 5 of 100 rows, so 300 rows of f are left. Then half of them have a partner in d, and 100 rows of g one in f
    final List<JoinOrder.Input> inputs = List.of(new JoinOrder.Input(Set.of("p"), 5, 100), new JoinOrder.Input(Set.of("d"), 500, 1000),
        input("g", 2000), input("f", 6000));
    final List<Set<String>> links = List.of(Set.of("f", "d"), Set.of("f", "g"), Set.of("p", "f"));
    final JoinOrder.Keys keys = new JoinOrder.Keys() {
      @Override
      public boolean unique(final int input, final Set<String> joined) {
        return input == 1;
      }

      @Override
      public int referred(final int input, final Set<String> joined) {
        return input == 3 && joined.contains("p") ? 0 : input == 2 && joined.contains("f") ? 3 : -1;
      }
    };
    assertThat(names(inputs, JoinOrder.order(inputs, links, keys))).containsExactly("p", "f", "g", "d");
  }

  @Test
  void ofTwoStartsOfAWalkTheOneThatReadsLessIsTaken() {
    // v and c are named. From c both edge tables e and f are walked, from v only e, as c is then looked up and f is read whole
    final List<Set<String>> links = List.of(Set.of("v", "e"), Set.of("e", "c"), Set.of("c", "f"));
    final JoinOrder.Keys keys = new JoinOrder.Keys() {
      @Override
      public boolean unique(final int input, final Set<String> joined) {
        return input == 0 || input == 2;
      }

      @Override
      public int referred(final int input, final Set<String> joined) {
        return input == 1 && joined.contains("v") ? 0 : joined.contains("c") ? 2 : -1;
      }

      @Override
      public boolean startsWalk(final int input) {
        return input == 0 || input == 2;
      }

      @Override
      public boolean walks(final int input, final Set<String> joined) {
        return input == 1 && (joined.contains("v") || joined.contains("c")) || input == 3 && joined.contains("c");
      }
    };
    for (final long edges : new long[] { 2_000, 200_000 }) {
      final List<JoinOrder.Input> inputs = List.of(new JoinOrder.Input(Set.of("v"), 1, 2_000, true), input("e", edges),
          new JoinOrder.Input(Set.of("c"), 1, 500, true), input("f", 5_000));
      assertThat(names(inputs, JoinOrder.order(inputs, links, keys)).get(0)).isEqualTo(edges == 2_000 ? "c" : "v");
    }
  }

  @Test
  void anInputWithALookupIsReadByItAlsoAfterAWalk() {
    // the walk from v comes to 5 rows, but the lookup of c finds 90, as it does when c starts, and then the 5 edges need no walk
    final List<JoinOrder.Input> inputs = List.of(new JoinOrder.Input(Set.of("v"), 1, 1, true), input("e", 5),
        new JoinOrder.Input(Set.of("c"), 90, 1_000, true));
    final JoinOrder.Keys keys = new JoinOrder.Keys() {
      @Override
      public boolean unique(final int input, final Set<String> joined) {
        return input != 1;
      }

      @Override
      public int referred(final int input, final Set<String> joined) {
        return input == 1 && joined.contains("v") ? 0 : -1;
      }

      @Override
      public boolean startsWalk(final int input) {
        return input == 0;
      }

      @Override
      public boolean walks(final int input, final Set<String> joined) {
        return input == 1 && joined.contains("v");
      }
    };
    assertThat(names(inputs, JoinOrder.order(inputs, List.of(Set.of("v", "e"), Set.of("e", "c")), keys))).containsExactly("c", "e", "v");
  }

  @Test
  void twoTablesThatReferToTheSameRowsMultiply() {
    // 5 of 100 rows of d leave 300 rows of f and 100 of g, but each of these has 60 partners in f
    assertThat(JoinOrder.matches(5, 6000, 100)).isEqualTo(300);
    assertThat(JoinOrder.matches(300, 2000, 100)).isEqualTo(6000);
    assertThat(JoinOrder.matches(1, 1, 100)).isEqualTo(1);
    assertThat(JoinOrder.matches(Long.MAX_VALUE, 1000, 10)).isEqualTo(Long.MAX_VALUE);
  }

  @Test
  void rowsBeyondEveryNumberStillMakeNoCrossJoin() {
    final long huge = Long.MAX_VALUE / 2;
    final List<JoinOrder.Input> inputs = List.of(input("a", 10), input("lonely", 1), input("b", huge), input("c", huge));
    final List<Set<String>> links = List.of(Set.of("a", "b"), Set.of("b", "c"));
    final JoinOrder.Keys keys = new JoinOrder.Keys() {
      @Override
      public boolean unique(final int input, final Set<String> joined) {
        return false;
      }

      @Override
      public int referred(final int input, final Set<String> joined) {
        return input >= 2 ? 0 : -1;
      }
    };
    assertThat(names(inputs, JoinOrder.order(inputs, links, keys))).containsExactly("a", "b", "c", "lonely");
  }

  @Test
  void aTieKeepsTheWrittenOrder() {
    final List<JoinOrder.Input> inputs = List.of(input("a", 10), input("b", 10), input("c", 10));
    final List<Set<String>> links = List.of(Set.of("a", "b"), Set.of("b", "c"), Set.of("a", "c"));
    assertThat(JoinOrder.identity(JoinOrder.order(inputs, links, NO_KEYS))).isTrue();
  }

  @Test
  void noLinkAtAllIsTheWrittenOrder() {
    final List<JoinOrder.Input> inputs = List.of(input("a", 10), input("b", 5), input("c", 1));
    assertThat(JoinOrder.identity(JoinOrder.order(inputs, List.of(), NO_KEYS))).isTrue();
  }

  @Test
  void aConditionOverThreeRelationsLinksOnlyOnceTheOthersAreJoined() {
    final List<JoinOrder.Input> inputs = List.of(input("a", 10), input("b", 20), input("c", 30));
    final List<Set<String>> links = List.of(Set.of("a", "b"), Set.of("a", "b", "c"));
    assertThat(names(inputs, JoinOrder.order(inputs, links, NO_KEYS))).containsExactly("a", "b", "c");
  }

  @Test
  void anInputLinkedThroughAKeyComesBeforeASmallerOneThatOnlySharesAValue() {
    // Q5 shape: the customers of the nation of a supplier are no key of either, the lines of the supplier are
    final List<JoinOrder.Input> inputs = List.of(input("customer", 150), input("lineitem", 6000), input("supplier", 10));
    final List<Set<String>> links = List.of(Set.of("customer", "supplier"), Set.of("lineitem", "supplier"),
        Set.of("customer", "lineitem"));
    final int[] order = JoinOrder.order(inputs, links, new JoinOrder.Keys() {
      @Override
      public boolean unique(final int input, final Set<String> joined) {
        return input == 2 && joined.contains("lineitem") || input == 0 && joined.contains("lineitem");
      }

      @Override
      public int referred(final int input, final Set<String> joined) {
        return input != 1 ? -1 : joined.contains("supplier") ? 2 : joined.contains("customer") ? 0 : -1;
      }
    });
    assertThat(names(inputs, order)).containsExactly("supplier", "lineitem", "customer");
  }

  /** The subquery of Q2: region and nation have the fewest rows, but the outer row ties partsupp to four. */
  @Test
  void anInputWithFewCountedRowsStartsWhenItsOrderPassesFewerRows() {
    final JoinOrder.Keys keys = new JoinOrder.Keys() {
      @Override
      public boolean unique(final int input, final Set<String> joined) {
        return input == 1 && joined.contains("partsupp") || input == 2 && joined.contains("supplier")
            || input == 3 && joined.contains("nation");
      }

      @Override
      public int referred(final int input, final Set<String> joined) {
        return input == 0 && joined.contains("supplier") || input == 1 && joined.contains("nation")
            || input == 2 && joined.contains("region") ? input + 1 : -1;
      }
    };
    final List<Set<String>> links = List.of(Set.of("partsupp", "supplier"), Set.of("supplier", "nation"), Set.of("nation", "region"));
    final JoinOrder.Input region = new JoinOrder.Input(Set.of("region"), 1, 5);
    final List<JoinOrder.Input> counted = List.of(new JoinOrder.Input(Set.of("partsupp"), 4, 800000, true), input("supplier", 10000),
        input("nation", 25), region);
    assertThat(names(counted, JoinOrder.order(counted, links, keys))).containsExactly("partsupp", "supplier", "nation", "region");
    // the same number as an estimate does not move the start
    final List<JoinOrder.Input> estimated = List.of(new JoinOrder.Input(Set.of("partsupp"), 4, 800000), input("supplier", 10000),
        input("nation", 25), region);
    assertThat(names(estimated, JoinOrder.order(estimated, links, keys)).get(0)).isEqualTo("region");
  }
}

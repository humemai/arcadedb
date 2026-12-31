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

import com.arcadedb.GlobalConfiguration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The five TPC-C transactions over the PostgreSQL protocol, several sessions at once on one small warehouse, followed by the twelve
 * consistency conditions of TPC-C clause 3.3.2 (fork issue #854). A transaction that ends in {@code 40001} or {@code 40P01} is run
 * again with the same inputs; any other error fails the test.
 * <p>
 * The tables and the statement texts are those of BenchBase (github.com/cmu-db/benchbase, Apache License 2.0:
 * {@code benchmarks/tpcc/ddl-postgres.sql} and the classes in {@code benchmarks/tpcc/procedures}), with its {@code char(n)}
 * columns. BenchBase runs at SERIALIZABLE, so under READ COMMITTED its Payment and Delivery lose updates on any server. There the
 * two reads that sysbench-tpcc (github.com/Percona-Lab/sysbench-tpcc, {@code tpcc_run.lua}) locks in addition take
 * {@code FOR UPDATE}: the customer of a Payment and the oldest new order of a Delivery.
 */
class PostgreSQLTpccTest extends PostgresWireProtocolTestBase {
  private static final int DISTRICTS    = 10;
  private static final int CUSTOMERS    = 30;
  private static final int ITEMS        = 100;
  private static final int ORDERS       = 30;
  /** The orders of a district that are delivered when the load ends. */
  private static final int DELIVERED    = 21;
  private static final int LINES_LOADED = 5;
  private static final int SESSIONS     = 6;
  /** The decks of 23 transactions that each session runs. */
  private static final int DECKS        = 2;

  private enum Kind {
    NEW_ORDER, PAYMENT, ORDER_STATUS, DELIVERY, STOCK_LEVEL
  }

  private static final List<String> SCHEMA = List.of(
      """
      CREATE TABLE warehouse (w_id int NOT NULL, w_ytd decimal(12,2) NOT NULL, w_tax decimal(4,4) NOT NULL, w_name varchar(10) NOT NULL,
        w_street_1 varchar(20) NOT NULL, w_street_2 varchar(20) NOT NULL, w_city varchar(20) NOT NULL, w_state char(2) NOT NULL,
        w_zip char(9) NOT NULL, PRIMARY KEY (w_id))""",
      """
      CREATE TABLE item (i_id int NOT NULL, i_name varchar(24) NOT NULL, i_price decimal(5,2) NOT NULL, i_data varchar(50) NOT NULL,
        i_im_id int NOT NULL, PRIMARY KEY (i_id))""",
      """
      CREATE TABLE stock (s_w_id int NOT NULL, s_i_id int NOT NULL, s_quantity int NOT NULL, s_ytd decimal(8,2) NOT NULL,
        s_order_cnt int NOT NULL, s_remote_cnt int NOT NULL, s_data varchar(50) NOT NULL, s_dist_01 char(24) NOT NULL,
        s_dist_02 char(24) NOT NULL, s_dist_03 char(24) NOT NULL, s_dist_04 char(24) NOT NULL, s_dist_05 char(24) NOT NULL,
        s_dist_06 char(24) NOT NULL, s_dist_07 char(24) NOT NULL, s_dist_08 char(24) NOT NULL, s_dist_09 char(24) NOT NULL,
        s_dist_10 char(24) NOT NULL, FOREIGN KEY (s_w_id) REFERENCES warehouse (w_id) ON DELETE CASCADE,
        FOREIGN KEY (s_i_id) REFERENCES item (i_id) ON DELETE CASCADE, PRIMARY KEY (s_w_id, s_i_id))""",
      """
      CREATE TABLE district (d_w_id int NOT NULL, d_id int NOT NULL, d_ytd decimal(12,2) NOT NULL, d_tax decimal(4,4) NOT NULL,
        d_next_o_id int NOT NULL, d_name varchar(10) NOT NULL, d_street_1 varchar(20) NOT NULL, d_street_2 varchar(20) NOT NULL,
        d_city varchar(20) NOT NULL, d_state char(2) NOT NULL, d_zip char(9) NOT NULL,
        FOREIGN KEY (d_w_id) REFERENCES warehouse (w_id) ON DELETE CASCADE, PRIMARY KEY (d_w_id, d_id))""",
      """
      CREATE TABLE customer (c_w_id int NOT NULL, c_d_id int NOT NULL, c_id int NOT NULL, c_discount decimal(4,4) NOT NULL,
        c_credit char(2) NOT NULL, c_last varchar(16) NOT NULL, c_first varchar(16) NOT NULL, c_credit_lim decimal(12,2) NOT NULL,
        c_balance decimal(12,2) NOT NULL, c_ytd_payment float NOT NULL, c_payment_cnt int NOT NULL, c_delivery_cnt int NOT NULL,
        c_street_1 varchar(20) NOT NULL, c_street_2 varchar(20) NOT NULL, c_city varchar(20) NOT NULL, c_state char(2) NOT NULL,
        c_zip char(9) NOT NULL, c_phone char(16) NOT NULL, c_since timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
        c_middle char(2) NOT NULL, c_data varchar(500) NOT NULL,
        FOREIGN KEY (c_w_id, c_d_id) REFERENCES district (d_w_id, d_id) ON DELETE CASCADE, PRIMARY KEY (c_w_id, c_d_id, c_id))""",
      """
      CREATE TABLE history (h_c_id int NOT NULL, h_c_d_id int NOT NULL, h_c_w_id int NOT NULL, h_d_id int NOT NULL,
        h_w_id int NOT NULL, h_date timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP, h_amount decimal(6,2) NOT NULL,
        h_data varchar(24) NOT NULL,
        FOREIGN KEY (h_c_w_id, h_c_d_id, h_c_id) REFERENCES customer (c_w_id, c_d_id, c_id) ON DELETE CASCADE,
        FOREIGN KEY (h_w_id, h_d_id) REFERENCES district (d_w_id, d_id) ON DELETE CASCADE)""",
      """
      CREATE TABLE oorder (o_w_id int NOT NULL, o_d_id int NOT NULL, o_id int NOT NULL, o_c_id int NOT NULL,
        o_carrier_id int DEFAULT NULL, o_ol_cnt int NOT NULL, o_all_local int NOT NULL,
        o_entry_d timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY (o_w_id, o_d_id, o_id),
        FOREIGN KEY (o_w_id, o_d_id, o_c_id) REFERENCES customer (c_w_id, c_d_id, c_id) ON DELETE CASCADE,
        UNIQUE (o_w_id, o_d_id, o_c_id, o_id))""",
      """
      CREATE TABLE new_order (no_w_id int NOT NULL, no_d_id int NOT NULL, no_o_id int NOT NULL,
        FOREIGN KEY (no_w_id, no_d_id, no_o_id) REFERENCES oorder (o_w_id, o_d_id, o_id) ON DELETE CASCADE,
        PRIMARY KEY (no_w_id, no_d_id, no_o_id))""",
      """
      CREATE TABLE order_line (ol_w_id int NOT NULL, ol_d_id int NOT NULL, ol_o_id int NOT NULL, ol_number int NOT NULL,
        ol_i_id int NOT NULL, ol_delivery_d timestamp NULL DEFAULT NULL, ol_amount decimal(6,2) NOT NULL,
        ol_supply_w_id int NOT NULL, ol_quantity decimal(6,2) NOT NULL, ol_dist_info char(24) NOT NULL,
        FOREIGN KEY (ol_w_id, ol_d_id, ol_o_id) REFERENCES oorder (o_w_id, o_d_id, o_id) ON DELETE CASCADE,
        FOREIGN KEY (ol_supply_w_id, ol_i_id) REFERENCES stock (s_w_id, s_i_id) ON DELETE CASCADE,
        PRIMARY KEY (ol_w_id, ol_d_id, ol_o_id, ol_number))""",
      "CREATE INDEX idx_customer_name ON customer (c_w_id, c_d_id, c_last, c_first)");

  private static final String CUSTOMER_COLUMNS = "C_STREET_1, C_STREET_2, C_CITY, C_STATE, C_ZIP, C_PHONE, C_CREDIT, C_CREDIT_LIM, "
      + "C_DISCOUNT, C_BALANCE, C_YTD_PAYMENT, C_PAYMENT_CNT, C_SINCE";
  private static final String CUSTOMER_BY_ID   = "SELECT C_FIRST, C_MIDDLE, C_LAST, " + CUSTOMER_COLUMNS
      + " FROM customer WHERE C_W_ID = ? AND C_D_ID = ? AND C_ID = ?";
  private static final String CUSTOMER_BY_NAME = "SELECT C_FIRST, C_MIDDLE, C_ID, " + CUSTOMER_COLUMNS
      + " FROM customer WHERE C_W_ID = ? AND C_D_ID = ? AND C_LAST = ? ORDER BY C_FIRST";

  /** What must be 0: the rows that break a condition of clause 3.3.2. Condition 11 depends on what ran and is counted apart. */
  private static final Map<Integer, String> CONDITIONS;

  static {
    final String delivered = "(SELECT coalesce(sum(ol_amount), 0) FROM oorder, order_line WHERE o_w_id = c_w_id AND o_d_id = c_d_id "
        + "AND o_c_id = c_id AND ol_w_id = o_w_id AND ol_d_id = o_d_id AND ol_o_id = o_id AND ol_delivery_d IS NOT NULL)";
    final String paid = "(SELECT coalesce(sum(h_amount), 0) FROM history WHERE h_c_w_id = c_w_id AND h_c_d_id = c_d_id AND h_c_id = c_id)";
    CONDITIONS = Map.ofEntries(
        Map.entry(1, "SELECT count(*) FROM warehouse WHERE w_ytd <> (SELECT sum(d_ytd) FROM district WHERE d_w_id = w_id)"),
        Map.entry(2, "SELECT count(*) FROM district WHERE d_next_o_id - 1 <> (SELECT max(o_id) FROM oorder WHERE o_w_id = d_w_id "
            + "AND o_d_id = d_id) OR d_next_o_id - 1 <> (SELECT max(no_o_id) FROM new_order WHERE no_w_id = d_w_id AND no_d_id = d_id)"),
        Map.entry(3, "SELECT count(*) FROM (SELECT no_d_id FROM new_order GROUP BY no_w_id, no_d_id "
            + "HAVING max(no_o_id) - min(no_o_id) + 1 <> count(*)) AS gaps"),
        Map.entry(4, "SELECT count(*) FROM district WHERE (SELECT sum(o_ol_cnt) FROM oorder WHERE o_w_id = d_w_id AND o_d_id = d_id) "
            + "<> (SELECT count(*) FROM order_line WHERE ol_w_id = d_w_id AND ol_d_id = d_id)"),
        Map.entry(5, "SELECT count(*) FROM oorder LEFT JOIN new_order ON no_w_id = o_w_id AND no_d_id = o_d_id AND no_o_id = o_id "
            + "WHERE (o_carrier_id IS NULL) <> (no_o_id IS NOT NULL)"),
        Map.entry(6, "SELECT count(*) FROM oorder WHERE o_ol_cnt <> (SELECT count(*) FROM order_line WHERE ol_w_id = o_w_id "
            + "AND ol_d_id = o_d_id AND ol_o_id = o_id)"),
        Map.entry(7, "SELECT count(*) FROM order_line, oorder WHERE o_w_id = ol_w_id AND o_d_id = ol_d_id AND o_id = ol_o_id "
            + "AND (ol_delivery_d IS NULL) <> (o_carrier_id IS NULL)"),
        Map.entry(8, "SELECT count(*) FROM warehouse WHERE w_ytd <> (SELECT sum(h_amount) FROM history WHERE h_w_id = w_id)"),
        Map.entry(9, "SELECT count(*) FROM district WHERE d_ytd <> (SELECT sum(h_amount) FROM history WHERE h_w_id = d_w_id "
            + "AND h_d_id = d_id)"),
        Map.entry(10, "SELECT count(*) FROM customer WHERE c_balance <> " + delivered + " - " + paid),
        Map.entry(12, "SELECT count(*) FROM customer WHERE abs(c_balance + c_ytd_payment - " + delivered + ") > 0.005"));
  }

  /** What the committed transactions did, for condition 11 and to see that all five ran. */
  private static final class Committed {
    final Map<Integer, Integer> orders     = new ConcurrentHashMap<>();
    final Map<Integer, Integer> deliveries = new ConcurrentHashMap<>();
    final Set<Kind>             kinds      = ConcurrentHashMap.newKeySet();
  }

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  @Override
  protected void populateDatabase() {
  }

  @Test
  @Tag("slow")
  void theConditionsHoldAfterRepeatableReadTransactions() throws Exception {
    mix("REPEATABLE READ", "");
  }

  @Test
  @Tag("slow")
  void theConditionsHoldAfterReadCommittedTransactionsWithRowLocks() throws Exception {
    mix("READ COMMITTED", " FOR UPDATE");
  }

  /** A condition that cannot fail checks nothing: each of the twelve must see the data broken by hand. */
  @Test
  void everyConditionSeesAFault() throws Exception {
    try (final Connection c = open()) {
      load(c);
      assertThat(broken(c, new Committed())).isEmpty();
      for (final String fault : List.of("UPDATE warehouse SET w_ytd = w_ytd + 1",
          "UPDATE district SET d_next_o_id = d_next_o_id + 1, d_ytd = d_ytd + 2", "DELETE FROM new_order WHERE no_o_id = 25",
          "DELETE FROM order_line WHERE ol_o_id = 3 AND ol_number = 1", "UPDATE order_line SET ol_delivery_d = NULL WHERE ol_o_id = 4",
          "UPDATE customer SET c_balance = c_balance + 1"))
        execute(c, fault);
      assertThat(broken(c, new Committed())).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
    }
  }

  /** @param lock what the two reads take that BenchBase leaves unlocked */
  private void mix(final String isolation, final String lock) throws Exception {
    final Committed committed = new Committed();
    final ExecutorService threads = Executors.newFixedThreadPool(SESSIONS);
    try (final Connection setup = open()) {
      load(setup);
      final List<Future<?>> sessions = new ArrayList<>();
      for (int s = 0; s < SESSIONS; s++) {
        final Random random = new Random(854 + s);
        sessions.add(threads.submit(() -> {
          session(random, isolation, lock, committed);
          return null;
        }));
      }
      for (final Future<?> session : sessions)
        session.get(10, TimeUnit.MINUTES);

      assertThat(committed.kinds).containsExactlyInAnyOrder(Kind.values());
      assertThat(broken(setup, committed)).as("consistency conditions that do not hold").isEmpty();
    } finally {
      threads.shutdownNow();
      // the server is stopped next: no session may still be talking to it
      assertThat(threads.awaitTermination(1, TimeUnit.MINUTES)).isTrue();
    }
  }

  private void session(final Random random, final String isolation, final String lock, final Committed committed) throws Exception {
    // the mix of clause 5.2.3, about 45 % New-Order, 43 % Payment, and 4 % each of the others, as a deck of cards
    final List<Kind> deck = new ArrayList<>(Collections.nCopies(10, Kind.NEW_ORDER));
    deck.addAll(Collections.nCopies(10, Kind.PAYMENT));
    Collections.addAll(deck, Kind.ORDER_STATUS, Kind.DELIVERY, Kind.STOCK_LEVEL);
    try (final Connection c = open()) {
      for (int d = 0; d < DECKS; d++) {
        Collections.shuffle(deck, random);
        for (final Kind kind : deck)
          transaction(c, kind, random.nextLong(), isolation, lock, committed);
      }
    }
  }

  private static void transaction(final Connection c, final Kind kind, final long seed, final String isolation, final String lock,
      final Committed committed) throws Exception {
    final Random backoff = new Random(seed);
    for (int attempt = 1; ; attempt++) {
      try {
        execute(c, "BEGIN ISOLATION LEVEL " + isolation);
        // the same seed for every attempt: the same inputs
        final Random inputs = new Random(seed);
        final Map<Integer, Integer> orders = new HashMap<>();
        final Map<Integer, Integer> deliveries = new HashMap<>();
        final boolean commit = switch (kind) {
          case NEW_ORDER -> newOrder(c, inputs, orders);
          case PAYMENT -> payment(c, inputs, lock);
          case ORDER_STATUS -> orderStatus(c, inputs);
          case DELIVERY -> delivery(c, inputs, lock, deliveries);
          case STOCK_LEVEL -> stockLevel(c, inputs);
        };
        execute(c, commit ? "COMMIT" : "ROLLBACK");
        if (commit) {
          orders.forEach((district, n) -> committed.orders.merge(district, n, Integer::sum));
          deliveries.forEach((district, n) -> committed.deliveries.merge(district, n, Integer::sum));
          committed.kinds.add(kind);
        }
        return;
      } catch (final SQLException e) {
        try {
          execute(c, "ROLLBACK");
        } catch (final SQLException rollback) {
          e.addSuppressed(rollback);
          throw new AssertionError(kind + " at " + isolation + " ended in " + e.getSQLState() + " at attempt " + attempt, e);
        }
        if (!("40001".equals(e.getSQLState()) || "40P01".equals(e.getSQLState())) || attempt == 1_000)
          throw new AssertionError(kind + " at " + isolation + " ended in " + e.getSQLState() + " at attempt " + attempt, e);
        Thread.sleep(backoff.nextInt(5));
      }
    }
  }

  /** @return false for the order with an unused item number, which is rolled back (clause 2.4.1.4) */
  private static boolean newOrder(final Connection c, final Random r, final Map<Integer, Integer> orders) throws SQLException {
    final int d = 1 + r.nextInt(DISTRICTS);
    final int customer = 1 + r.nextInt(CUSTOMERS);
    final int count = 5 + r.nextInt(11);
    // more often than the 1 % of the specification, so that a run this short has some
    final boolean unused = r.nextInt(20) == 0;

    one(c, "SELECT C_DISCOUNT, C_LAST, C_CREDIT FROM customer WHERE C_W_ID = ? AND C_D_ID = ? AND C_ID = ?", 1, d, customer);
    one(c, "SELECT W_TAX FROM warehouse WHERE W_ID = ?", 1);
    final int order = (Integer) one(c, "SELECT D_NEXT_O_ID, D_TAX FROM district WHERE D_W_ID = ? AND D_ID = ? FOR UPDATE", 1, d)[0];
    assertThat(update(c, "UPDATE district SET D_NEXT_O_ID = D_NEXT_O_ID + 1 WHERE D_W_ID = ? AND D_ID = ?", 1, d)).isEqualTo(1);
    update(c, "INSERT INTO oorder (O_ID, O_D_ID, O_W_ID, O_C_ID, O_ENTRY_D, O_OL_CNT, O_ALL_LOCAL) VALUES (?, ?, ?, ?, ?, ?, ?)",
        order, d, 1, customer, now(), count, 1);
    update(c, "INSERT INTO new_order (NO_O_ID, NO_D_ID, NO_W_ID) VALUES ( ?, ?, ?)", order, d, 1);

    try (final PreparedStatement lines = c.prepareStatement("INSERT INTO order_line (OL_O_ID, OL_D_ID, OL_W_ID, OL_NUMBER, OL_I_ID, "
        + "OL_SUPPLY_W_ID, OL_QUANTITY, OL_AMOUNT, OL_DIST_INFO) VALUES (?,?,?,?,?,?,?,?,?)");
        final PreparedStatement stock = c.prepareStatement("UPDATE stock SET S_QUANTITY = ? , S_YTD = S_YTD + ?, "
            + "S_ORDER_CNT = S_ORDER_CNT + 1, S_REMOTE_CNT = S_REMOTE_CNT + ? WHERE S_I_ID = ? AND S_W_ID = ?")) {
      for (int number = 1; number <= count; number++) {
        final int item = unused && number == count ? ITEMS + 1 : 1 + r.nextInt(ITEMS);
        final int quantity = 1 + r.nextInt(10);
        final List<Object[]> price = rows(c, "SELECT I_PRICE, I_NAME , I_DATA FROM item WHERE I_ID = ?", item);
        if (price.isEmpty())
          return false;
        final Object[] held = one(c, "SELECT S_QUANTITY, S_DATA, S_DIST_01, S_DIST_02, S_DIST_03, S_DIST_04, S_DIST_05, S_DIST_06, "
            + "S_DIST_07, S_DIST_08, S_DIST_09, S_DIST_10 FROM stock WHERE S_I_ID = ? AND S_W_ID = ? FOR UPDATE", item, 1);
        final int left = (Integer) held[0] - quantity;
        bind(lines, order, d, 1, number, item, 1, quantity, ((BigDecimal) price.getFirst()[0]).multiply(BigDecimal.valueOf(quantity)),
            held[1 + d]);
        lines.addBatch();
        bind(stock, left >= 10 ? left : left + 91, quantity, 0, item, 1);
        stock.addBatch();
      }
      lines.executeBatch();
      stock.executeBatch();
    }
    orders.put(d, 1);
    return true;
  }

  private static boolean payment(final Connection c, final Random r, final String lock) throws SQLException {
    final int d = 1 + r.nextInt(DISTRICTS);
    final BigDecimal amount = BigDecimal.valueOf(100 + r.nextInt(499_901), 2);

    update(c, "UPDATE warehouse SET W_YTD = W_YTD + ? WHERE W_ID = ?", amount, 1);
    final Object[] warehouse = one(c, "SELECT W_STREET_1, W_STREET_2, W_CITY, W_STATE, W_ZIP, W_NAME FROM warehouse WHERE W_ID = ?", 1);
    update(c, "UPDATE district SET D_YTD = D_YTD + ? WHERE D_W_ID = ? AND D_ID = ?", amount, 1, d);
    final Object[] district = one(c,
        "SELECT D_STREET_1, D_STREET_2, D_CITY, D_STATE, D_ZIP, D_NAME FROM district WHERE D_W_ID = ? AND D_ID = ?", 1, d);

    final int customer = customer(c, r, d);
    // BenchBase writes back what it computes from this row
    final Object[] row = one(c, CUSTOMER_BY_ID + lock, 1, d, customer);
    final String credit = (String) row[9];
    final BigDecimal balance = ((BigDecimal) row[12]).subtract(amount);
    final double paid = ((Number) row[13]).doubleValue() + amount.doubleValue();
    final int payments = (Integer) row[14] + 1;
    if ("BC".equals(credit)) {
      final String data = (String) one(c, "SELECT C_DATA FROM customer WHERE C_W_ID = ? AND C_D_ID = ? AND C_ID = ?", 1, d, customer)[0];
      final String more = customer + " " + d + " " + amount + " | " + data;
      update(c, "UPDATE customer SET C_BALANCE = ?, C_YTD_PAYMENT = ?, C_PAYMENT_CNT = ?, C_DATA = ? "
          + "WHERE C_W_ID = ? AND C_D_ID = ? AND C_ID = ?", balance, paid, payments, more.substring(0, Math.min(500, more.length())), 1, d,
          customer);
    } else
      update(c, "UPDATE customer SET C_BALANCE = ?, C_YTD_PAYMENT = ?, C_PAYMENT_CNT = ? WHERE C_W_ID = ? AND C_D_ID = ? AND C_ID = ?",
          balance, paid, payments, 1, d, customer);

    update(c, "INSERT INTO history (H_C_D_ID, H_C_W_ID, H_C_ID, H_D_ID, H_W_ID, H_DATE, H_AMOUNT, H_DATA) VALUES (?,?,?,?,?,?,?,?)",
        d, 1, customer, d, 1, now(), amount, warehouse[5] + "    " + district[5]);
    return true;
  }

  /** The customer by number, or in 60 % of the cases the middle one of those with a last name (clause 2.5.2.2). */
  private static int customer(final Connection c, final Random r, final int d) throws SQLException {
    final int customer = 1 + r.nextInt(CUSTOMERS);
    if (r.nextInt(100) >= 60)
      return customer;
    final List<Object[]> named = rows(c, CUSTOMER_BY_NAME, 1, d, lastName(customer));
    return (Integer) named.get((named.size() + 1) / 2 - 1)[2];
  }

  private static boolean orderStatus(final Connection c, final Random r) throws SQLException {
    final int d = 1 + r.nextInt(DISTRICTS);
    final int customer = customer(c, r, d);
    one(c, CUSTOMER_BY_ID, 1, d, customer);
    final Object[] last = one(c,
        "SELECT O_ID, O_CARRIER_ID, O_ENTRY_D FROM oorder WHERE O_W_ID = ? AND O_D_ID = ? AND O_C_ID = ? ORDER BY O_ID DESC LIMIT 1",
        1, d, customer);
    assertThat(rows(c, "SELECT OL_I_ID, OL_SUPPLY_W_ID, OL_QUANTITY, OL_AMOUNT, OL_DELIVERY_D FROM order_line "
        + "WHERE OL_O_ID = ? AND OL_D_ID = ? AND OL_W_ID = ?", last[0], d, 1)).isNotEmpty();
    return true;
  }

  private static boolean delivery(final Connection c, final Random r, final String lock, final Map<Integer, Integer> deliveries)
      throws SQLException {
    final int carrier = 1 + r.nextInt(10);
    for (int d = 1; d <= DISTRICTS; d++) {
      final List<Object[]> oldest = rows(c,
          "SELECT NO_O_ID FROM new_order WHERE NO_D_ID = ? AND NO_W_ID = ? ORDER BY NO_O_ID ASC LIMIT 1" + lock, d, 1);
      if (oldest.isEmpty())
        continue;
      final Object order = oldest.getFirst()[0];
      // BenchBase gives up here: two Deliveries must never both take one order
      assertThat(update(c, "DELETE FROM new_order WHERE NO_O_ID = ? AND NO_D_ID = ? AND NO_W_ID = ?", order, d, 1)).isEqualTo(1);
      final Object customer = one(c, "SELECT O_C_ID FROM oorder WHERE O_ID = ? AND O_D_ID = ? AND O_W_ID = ?", order, d, 1)[0];
      update(c, "UPDATE oorder SET O_CARRIER_ID = ? WHERE O_ID = ? AND O_D_ID = ? AND O_W_ID = ?", carrier, order, d, 1);
      update(c, "UPDATE order_line SET OL_DELIVERY_D = ? WHERE OL_O_ID = ? AND OL_D_ID = ? AND OL_W_ID = ?", now(), order, d, 1);
      final Object total = one(c,
          "SELECT SUM(OL_AMOUNT) AS OL_TOTAL FROM order_line WHERE OL_O_ID = ? AND OL_D_ID = ? AND OL_W_ID = ?", order, d, 1)[0];
      assertThat(update(c, "UPDATE customer SET C_BALANCE = C_BALANCE + ?, C_DELIVERY_CNT = C_DELIVERY_CNT + 1 "
          + "WHERE C_W_ID = ? AND C_D_ID = ? AND C_ID = ?", total, 1, d, customer)).isEqualTo(1);
      deliveries.put(d, 1);
    }
    return true;
  }

  private static boolean stockLevel(final Connection c, final Random r) throws SQLException {
    final int d = 1 + r.nextInt(DISTRICTS);
    final int next = (Integer) one(c, "SELECT D_NEXT_O_ID FROM district WHERE D_W_ID = ? AND D_ID = ?", 1, d)[0];
    one(c, "SELECT COUNT(DISTINCT (S_I_ID)) AS STOCK_COUNT FROM order_line, stock WHERE OL_W_ID = ? AND OL_D_ID = ? AND OL_O_ID < ? "
        + "AND OL_O_ID >= ? AND S_W_ID = ? AND S_I_ID = OL_I_ID AND S_QUANTITY < ?", 1, d, next, next - 20, 1, 10 + r.nextInt(11));
    return true;
  }

  private static List<Integer> broken(final Connection c, final Committed committed) throws SQLException {
    final List<Integer> broken = new ArrayList<>();
    for (int condition = 1; condition <= 12; condition++)
      if (condition != 11 && ((Number) one(c, CONDITIONS.get(condition))[0]).longValue() != 0)
        broken.add(condition);
    // the clause gives the difference of orders and new orders after the load; from there on each delivery of a district adds one
    final Map<Object, Long> orders = perDistrict(c, "SELECT o_d_id, count(*) FROM oorder GROUP BY o_d_id");
    final Map<Object, Long> open = perDistrict(c, "SELECT no_d_id, count(*) FROM new_order GROUP BY no_d_id");
    for (int d = 1; d <= DISTRICTS; d++) {
      final long added = committed.orders.getOrDefault(d, 0);
      final long delivered = committed.deliveries.getOrDefault(d, 0);
      if (orders.getOrDefault(d, 0L) != ORDERS + added || open.getOrDefault(d, 0L) != ORDERS - DELIVERED + added - delivered) {
        broken.add(11);
        break;
      }
    }
    Collections.sort(broken);
    return broken;
  }

  private static Map<Object, Long> perDistrict(final Connection c, final String sql) throws SQLException {
    final Map<Object, Long> counts = new HashMap<>();
    for (final Object[] row : rows(c, sql))
      counts.put(row[0], ((Number) row[1]).longValue());
    return counts;
  }

  /** One warehouse whose data fulfills the twelve conditions, smaller than that of clause 4.3 in all but the districts. */
  private static void load(final Connection c) throws SQLException {
    for (final String statement : SCHEMA)
      execute(c, statement);
    final Timestamp at = now();
    final String text = "x".repeat(24);
    final BigDecimal payment = new BigDecimal("10.00");
    final BigDecimal nothing = new BigDecimal("0.00");
    final BigDecimal tax = new BigDecimal("0.1000");

    final List<Object[]> items = new ArrayList<>();
    final List<Object[]> stock = new ArrayList<>();
    for (int i = 1; i <= ITEMS; i++) {
      items.add(new Object[] { i, "item" + i, new BigDecimal(i + ".50"), "data", i });
      stock.add(new Object[] { 1, i, 50, nothing, 0, 0, "data", text, text, text, text, text, text, text, text, text, text });
    }
    final List<Object[]> districts = new ArrayList<>();
    final List<Object[]> customers = new ArrayList<>();
    final List<Object[]> history = new ArrayList<>();
    final List<Object[]> orders = new ArrayList<>();
    final List<Object[]> newOrders = new ArrayList<>();
    final List<Object[]> lines = new ArrayList<>();
    for (int d = 1; d <= DISTRICTS; d++) {
      districts.add(new Object[] { 1, d, payment.multiply(BigDecimal.valueOf(CUSTOMERS)), tax, ORDERS + 1, "D" + d, "s1", "s2",
          "city", "NL", "123456789" });
      for (int k = 1; k <= CUSTOMERS; k++) {
        customers.add(new Object[] { 1, d, k, tax, k % 10 == 0 ? "BC" : "GC", lastName(k), "F" + k, new BigDecimal("50000.00"),
            payment.negate(), 10.0, 1, 0, "s1", "s2", "city", "NL", "123456789", "0123456789012345", at, "OE", "data" });
        history.add(new Object[] { k, d, 1, d, 1, at, payment, "h" });
      }
      for (int o = 1; o <= ORDERS; o++) {
        final boolean old = o <= DELIVERED;
        orders.add(new Object[] { 1, d, o, o, old ? 5 : null, LINES_LOADED, 1, at });
        if (!old)
          newOrders.add(new Object[] { 1, d, o });
        for (int l = 1; l <= LINES_LOADED; l++)
          lines.add(new Object[] { 1, d, o, l, (o * LINES_LOADED + l) % ITEMS + 1, old ? at : null,
              old ? nothing : new BigDecimal("12.34"), 1, new BigDecimal("5.00"), text });
      }
    }

    c.setAutoCommit(false);
    insert(c, "warehouse", List.<Object[]>of(new Object[] { 1, payment.multiply(BigDecimal.valueOf(DISTRICTS * CUSTOMERS)), tax, "W",
        "s1", "s2", "city", "NL", "123456789" }));
    insert(c, "item", items);
    insert(c, "stock", stock);
    insert(c, "district", districts);
    insert(c, "customer", customers);
    insert(c, "history", history);
    insert(c, "oorder", orders);
    insert(c, "new_order", newOrders);
    insert(c, "order_line", lines);
    c.commit();
    c.setAutoCommit(true);
  }

  private static String lastName(final int customer) {
    return "L" + customer % 7;
  }

  private static Timestamp now() {
    return new Timestamp(System.currentTimeMillis());
  }

  private static void insert(final Connection c, final String table, final List<Object[]> rows) throws SQLException {
    try (final PreparedStatement insert = c.prepareStatement(
        "INSERT INTO " + table + " VALUES (" + "?,".repeat(rows.getFirst().length - 1) + "?)")) {
      for (final Object[] row : rows) {
        bind(insert, row);
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  private static void bind(final PreparedStatement statement, final Object... values) throws SQLException {
    for (int i = 0; i < values.length; i++)
      if (values[i] == null)
        statement.setNull(i + 1, Types.NULL);
      else
        statement.setObject(i + 1, values[i]);
  }

  private static void execute(final Connection c, final String sql) throws SQLException {
    try (final Statement statement = c.createStatement()) {
      statement.execute(sql);
    }
  }

  private static int update(final Connection c, final String sql, final Object... values) throws SQLException {
    try (final PreparedStatement statement = c.prepareStatement(sql)) {
      bind(statement, values);
      return statement.executeUpdate();
    }
  }

  private static List<Object[]> rows(final Connection c, final String sql, final Object... values) throws SQLException {
    try (final PreparedStatement statement = c.prepareStatement(sql)) {
      bind(statement, values);
      final List<Object[]> rows = new ArrayList<>();
      try (final ResultSet result = statement.executeQuery()) {
        final int columns = result.getMetaData().getColumnCount();
        while (result.next()) {
          final Object[] row = new Object[columns];
          for (int i = 0; i < columns; i++)
            row[i] = result.getObject(i + 1);
          rows.add(row);
        }
      }
      return rows;
    }
  }

  private static Object[] one(final Connection c, final String sql, final Object... values) throws SQLException {
    final List<Object[]> rows = rows(c, sql, values);
    assertThat(rows).as(sql).hasSize(1);
    return rows.getFirst();
  }

  private Connection open() throws SQLException {
    return DriverManager.getConnection(getServerPostgresJdbcUrl() + "?options=-c%20arcadedb.language%3Dpostgresql", "root",
        DEFAULT_PASSWORD_FOR_TESTS);
  }
}

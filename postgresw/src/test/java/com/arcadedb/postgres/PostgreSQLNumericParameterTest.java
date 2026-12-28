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
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Large {@code numeric} parameters that a client sends in the binary format, compared with PostgreSQL 18 (fork issue #174). Each
 * payload is written here byte by byte and sent to both servers with the messages of the extended protocol, so that no driver
 * changes it, and the answer is read in the text and in the binary format: the bytes of the row, or the SQLSTATE of the error,
 * have to be equal.
 * <p>
 * Needs a Docker daemon: without one the test is skipped, except on GitHub Actions, where it fails.
 */
class PostgreSQLNumericParameterTest extends PostgresWireProtocolTestBase {
  private static final String IMAGE         = System.getProperty("pgexamples.image", "pgvector/pgvector:pg18");
  private static final int    NUMERIC       = 1700;
  private static final int    NUMERIC_ARRAY = 1231;
  private static final int    POSITIVE      = 0x0000;
  private static final int    NEGATIVE      = 0x4000;

  private record Case(String name, String statement, int type, byte[] value) {
  }

  private static List<Case> cases() {
    final List<Case> cases = new ArrayList<>();
    // more than 4000 groups of four digits before the decimal point: as one group with a large weight, and as many groups
    cases.add(scalar("10^20000, one group", numeric(5000, POSITIVE, 0, 1)));
    cases.add(scalar("40000 nines", numeric(9999, POSITIVE, 0, filled(9999, 10_000))));
    cases.add(new Case("10^20000 - 1", "SELECT $1::numeric - 1", NUMERIC, numeric(5000, POSITIVE, 0, 1)));
    // more than 16000 decimals, up to the most that numeric holds: the last group holds three of them
    final int[] decimals = filled(1111, 4096);
    decimals[4095] = 1110;
    cases.add(scalar("16383 decimals", numeric(-1, NEGATIVE, 16_383, decimals)));
    cases.add(scalar("10^-16383", numeric(-4096, POSITIVE, 16_383, 10)));
    cases.add(scalar("zero with 16383 decimals", numeric(0, POSITIVE, 16_383)));
    cases.add(scalar("negative zero", numeric(0, NEGATIVE, 2)));
    // the largest weight of the format, and the longest value: 131072 digits before the point and 16383 after it
    cases.add(scalar("10^131068", numeric(32_767, POSITIVE, 0, 1)));
    final int[] longest = filled(9999, 36_864);
    longest[36_863] = 9990;
    cases.add(scalar("the longest value", numeric(32_767, NEGATIVE, 16_383, longest)));
    // zero groups around the value, as many groups as the count of the format holds
    final int[] padded = new int[65_535];
    padded[34_000] = 7;
    cases.add(scalar("65535 groups, one not zero", numeric(32_767, POSITIVE, 16_383, padded)));
    cases.add(new Case("a numeric[] of large values", "SELECT $1::numeric[]", NUMERIC_ARRAY,
        array(numeric(5000, POSITIVE, 0, 1), numeric(-4096, NEGATIVE, 16_383, 10))));
    // what numeric does not take
    cases.add(scalar("16384 decimals", numeric(0, POSITIVE, 16_384, 1)));
    cases.add(scalar("a digit of 10000", numeric(0, POSITIVE, 0, 10_000)));
    cases.add(scalar("an unknown sign", numeric(0, 0x1234, 0, 1)));
    final byte[] short1 = numeric(0, POSITIVE, 0, 1);
    short1[1] = 2;
    cases.add(scalar("two digits announced, one sent", short1));
    return cases;
  }

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  /** The database starts with no type. */
  @Override
  protected void populateDatabase() {
  }

  @Test
  void aLargeNumericParameterInBinaryIsReadAsByPostgreSql() throws Exception {
    requireDocker();
    final List<String> failures = new ArrayList<>();
    try (final GenericContainer<?> container = new GenericContainer<>(IMAGE).withExposedPorts(5432)
        .withEnv(Map.of("POSTGRES_HOST_AUTH_METHOD", "trust", "POSTGRES_INITDB_ARGS", "--locale=C --encoding=UTF8"))
        .withCommand("postgres", "-c", "fsync=off")
        .withStartupTimeout(Duration.ofSeconds(180))
        .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2))) {
      container.start();
      for (final int format : new int[] { 0, 1 }) {
        for (final Case run : cases()) {
          final String expected = postgres(container, run, format);
          final String actual = arcade(run, format);
          if (!expected.equals(actual))
            failures.add(run.name() + " [" + (format == 0 ? "text" : "binary") + " result]\n  PostgreSQL: " + shortened(expected)
                + "\n  ArcadeDB:   " + shortened(actual));
        }
        // The differences that stay. Digits beyond the scale of the value: PostgreSQL drops them, the server refuses them
        final Case hidden = scalar("0.9999 with no decimals", numeric(-1, POSITIVE, 0, 9999));
        assertThat(postgres(container, hidden, format)).startsWith("row ");
        assertThat(arcade(hidden, format)).isEqualTo("error 22P03");
        // NaN and the infinities, which the engine's decimal does not hold
        for (final int sign : new int[] { 0xC000, 0xD000, 0xF000 }) {
          final Case special = scalar("the sign " + sign, numeric(0, sign, 0));
          assertThat(postgres(container, special, format)).startsWith("row ");
          assertThat(arcade(special, format)).isEqualTo("error 0A000");
        }
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  private static Case scalar(final String name, final byte[] value) {
    return new Case(name, "SELECT $1::numeric", NUMERIC, value);
  }

  /** The binary format of {@code numeric}: the count of the digits, the weight, the sign, the scale, and the digits. */
  private static byte[] numeric(final int weight, final int sign, final int scale, final int... digits) {
    final ByteBuffer buffer = ByteBuffer.allocate(8 + 2 * digits.length);
    buffer.putShort((short) digits.length).putShort((short) weight).putShort((short) sign).putShort((short) scale);
    for (final int digit : digits)
      buffer.putShort((short) digit);
    return buffer.array();
  }

  /** The binary format of a {@code numeric[]} of one dimension without a NULL. */
  private static byte[] array(final byte[]... elements) {
    int length = 20;
    for (final byte[] element : elements)
      length += 4 + element.length;
    final ByteBuffer buffer = ByteBuffer.allocate(length);
    buffer.putInt(1).putInt(0).putInt(NUMERIC).putInt(elements.length).putInt(1);
    for (final byte[] element : elements)
      buffer.putInt(element.length).put(element);
    return buffer.array();
  }

  private static int[] filled(final int digit, final int count) {
    final int[] digits = new int[count];
    Arrays.fill(digits, digit);
    return digits;
  }

  private static String postgres(final GenericContainer<?> container, final Case run, final int format) throws Exception {
    try (final Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress(container.getHost(), container.getMappedPort(5432)), 10_000);
      socket.setSoTimeout(60_000);
      final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      sendStartupMessage(out, "postgres", "postgres");
      // trust: no password is asked for
      PostgresWireMessages.readUntilReadyForQuery(in);
      return answer(out, in, run, format);
    }
  }

  private String arcade(final Case run, final int format) throws Exception {
    try (final Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("localhost", getServerPostgresPort()), 10_000);
      socket.setSoTimeout(60_000);
      final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      final ByteArrayOutputStream body = new ByteArrayOutputStream();
      writeCString(body, "user");
      writeCString(body, "root");
      writeCString(body, "database");
      writeCString(body, getDatabaseName());
      writeCString(body, "options");
      writeCString(body, "-c arcadedb.language=postgresql");
      body.write(0);
      out.writeInt(4 + 4 + body.size());
      out.writeInt(196608); // protocol version 3.0
      out.write(body.toByteArray());
      out.flush();
      readMessage(in); // AuthenticationCleartextPassword
      sendPasswordMessage(out, DEFAULT_PASSWORD_FOR_TESTS);
      PostgresWireMessages.readUntilReadyForQuery(in);
      return answer(out, in, run, format);
    }
  }

  /** The row of the one execution, as the bytes of its DataRow, or the SQLSTATE of the error. */
  private static String answer(final DataOutputStream out, final DataInputStream in, final Case run, final int format)
      throws Exception {
    PostgresWireMessages.sendParseWithTypes(out, "", run.statement(), run.type());
    sendBinaryBind(out, run.value(), format);
    PostgresWireMessages.sendDescribe(out, 'P', "");
    PostgresWireMessages.sendExecute(out, "");
    PostgresWireMessages.sendSync(out);
    String row = "no row";
    for (final PostgresWireMessages.WireMessage message : PostgresWireMessages.readUntilReadyForQuery(in)) {
      if (message.type() == 'E')
        return "error " + PostgresWireMessages.errorFields(message).get('C');
      if (message.type() == 'D')
        row = "row " + message.body().length + " " + HexFormat.of().formatHex(message.body());
    }
    return row;
  }

  /** Bind of the unnamed statement with one parameter in the binary format, asking for the result in {@code format}. */
  private static void sendBinaryBind(final DataOutputStream out, final byte[] value, final int format) throws IOException {
    out.writeByte('B');
    // the length, two empty names, one parameter format, one parameter, one result format
    out.writeInt(4 + 2 + 4 + 2 + 4 + value.length + 4);
    out.writeByte(0);
    out.writeByte(0);
    out.writeShort(1);
    out.writeShort(1);
    out.writeShort(1);
    out.writeInt(value.length);
    out.write(value);
    out.writeShort(1);
    out.writeShort(format);
    out.flush();
  }

  private static String shortened(final String text) {
    return text.length() <= 120 ? text : text.substring(0, 60) + "..." + text.substring(text.length() - 30) + " (" + text.length()
        + " characters, hash " + text.hashCode() + ")";
  }

  private static void requireDocker() {
    boolean available;
    try {
      available = DockerClientFactory.instance().isDockerAvailable();
    } catch (final RuntimeException e) {
      available = false;
    }
    if ("true".equals(System.getenv("GITHUB_ACTIONS")))
      assertThat(available).as("a Docker daemon is needed to start PostgreSQL 18").isTrue();
    assumeTrue(available, "a Docker daemon is needed to start PostgreSQL 18");
  }
}

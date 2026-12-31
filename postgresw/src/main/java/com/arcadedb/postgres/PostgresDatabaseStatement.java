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

import com.arcadedb.query.postgresql.catalog.Identifier;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@code CREATE DATABASE} and {@code DROP DATABASE} of the {@code postgresql} language, which the protocol layer answers itself
 * because they act on the server and not on the database of the connection (fork issue #1010):
 * <pre>
 * CREATE DATABASE name [ [ WITH ] option [ = ] value ... ]
 * DROP DATABASE [ IF EXISTS ] name [ [ WITH ] ( FORCE [, ...] ) ]
 * </pre>
 * Of the options of {@code CREATE DATABASE}, only those that ask for what every ArcadeDB database already is are accepted:
 * {@code ENCODING} UTF8, {@code TEMPLATE} {@code template0} or {@code template1} (an empty database), {@code OWNER} the user of
 * the connection, and {@code CONNECTION LIMIT -1}. Any of them may be {@code DEFAULT}, which is read as null, as if the option
 * were not there.
 */
record PostgresDatabaseStatement(boolean create, String name, boolean ifExists, boolean force, String template, String encoding,
                                 String owner, String connectionLimit) {

  private static final Set<String> UNSUPPORTED_OPTIONS = Set.of("strategy", "locale", "lc_collate", "lc_ctype", "builtin_locale",
      "icu_locale", "icu_rules", "locale_provider", "collation_version", "tablespace", "allow_connections", "is_template", "oid");

  String tag() {
    return create ? "CREATE DATABASE" : "DROP DATABASE";
  }

  /** The characters of the names and values the statement keeps, which the session heap is charged for. */
  long retainedChars() {
    return length(name) + length(template) + length(encoding) + length(owner) + length(connectionLimit);
  }

  private static int length(final String text) {
    return text != null ? text.length() : 0;
  }

  /** Whether {@code query} starts with {@code CREATE DATABASE} or {@code DROP DATABASE}, however the rest of it reads. */
  static boolean isDatabaseStatement(final String query) {
    final Reader reader = new Reader(query);
    return (reader.takeWord("create") || reader.takeWord("drop")) && reader.takeWord("database");
  }

  /**
   * The statement {@code query} spells, or null when it does not start with {@code CREATE DATABASE} or {@code DROP DATABASE}.
   *
   * @throws PostgresSessionSettings.SettingException {@code 42601} for one that is not of the forms above, {@code 0A000} for an
   *                                                  option that this server cannot honour
   */
  static PostgresDatabaseStatement parse(final String query) {
    final Reader reader = new Reader(query);
    final boolean create = reader.takeWord("create");
    if (!create && !reader.takeWord("drop") || !reader.takeWord("database"))
      return null;
    return create ? parseCreate(reader) : parseDrop(reader);
  }

  private static PostgresDatabaseStatement parseDrop(final Reader reader) {
    boolean ifExists = false;
    // "if" alone is a name
    if (reader.peekWord("if") && reader.peekWord(1, "exists")) {
      reader.next();
      reader.next();
      ifExists = true;
    }
    final String name = reader.name();
    final boolean with = reader.takeWord("with");
    boolean force = false;
    if (reader.take("(")) {
      do {
        if (!reader.takeWord("force"))
          throw reader.syntaxError();
        force = true;
      } while (reader.take(","));
      if (!reader.take(")"))
        throw reader.syntaxError();
    } else if (with)
      throw reader.syntaxError();
    reader.end();
    return new PostgresDatabaseStatement(false, name, ifExists, force, null, null, null, null);
  }

  private static PostgresDatabaseStatement parseCreate(final Reader reader) {
    final String name = reader.name();
    reader.takeWord("with");
    final Set<String> seen = new HashSet<>();
    String template = null;
    String encoding = null;
    String owner = null;
    String connectionLimit = null;
    while (reader.hasNext() && !reader.peekSymbol(";")) {
      String option = reader.word();
      if ("connection".equals(option)) {
        if (!reader.takeWord("limit"))
          throw reader.syntaxError();
        option = "connection limit";
      }
      reader.take("=");
      if (!seen.add(option))
        throw new PostgresSessionSettings.SettingException("conflicting or redundant options",
            PostgresCopyStatement.SQLSTATE_SYNTAX_ERROR);
      switch (option) {
      case "template" -> template = reader.value();
      case "encoding" -> encoding = reader.value();
      case "owner" -> owner = reader.value();
      case "connection limit" -> connectionLimit = reader.signedValue();
      default -> {
        if (UNSUPPORTED_OPTIONS.contains(option))
          throw new PostgresSessionSettings.SettingException(
              "the option " + option.toUpperCase(Locale.ENGLISH) + " of CREATE DATABASE is not supported by the postgresql language",
              "0A000");
        throw new PostgresSessionSettings.SettingException("option \"" + option + "\" not recognized",
            PostgresCopyStatement.SQLSTATE_SYNTAX_ERROR);
      }
      }
    }
    reader.end();
    return new PostgresDatabaseStatement(true, name, false, false, template, encoding, owner, connectionLimit);
  }

  private enum Kind {
    WORD, NAME, STRING, SYMBOL
  }

  private record Token(Kind kind, String text) {
  }

  /**
   * The tokens of the statement, and the position in them. Read as they are asked for, so any other statement costs its first two
   * words and no more.
   */
  private static final class Reader {
    private final String      query;
    private final List<Token> tokens = new ArrayList<>(8);
    private       int         position;
    private       int         offset;

    private Reader(final String query) {
      this.query = query;
    }

    /** The token {@code ahead} of the position, or null past the last one. */
    private Token peek(final int ahead) {
      while (tokens.size() <= position + ahead) {
        final Token token = read();
        if (token == null)
          return null;
        tokens.add(token);
      }
      return tokens.get(position + ahead);
    }

    /** The token at the offset, past blanks and comments, or null at the end of the text. */
    private Token read() {
      final int length = query.length();
      if (!skipBlanksAndComments())
        // an unterminated comment: a symbol, which no form accepts
        return new Token(Kind.SYMBOL, "/*");
      if (offset >= length)
        return null;
      final char c = query.charAt(offset);
      if (c == '"' || c == '\'') {
        final StringBuilder value = new StringBuilder();
        for (int end = offset + 1; end < length; end++) {
          if (query.charAt(end) == c) {
            if (end + 1 < length && query.charAt(end + 1) == c)
              end++;
            else {
              offset = end + 1;
              return new Token(c == '"' ? Kind.NAME : Kind.STRING, value.toString());
            }
          }
          value.append(query.charAt(end));
        }
        // unterminated: a symbol, which no form accepts
        offset = length;
        return new Token(Kind.SYMBOL, String.valueOf(c));
      }
      if (isWordPart(c) || c == '-') {
        int end = offset + 1;
        while (end < length && isWordPart(query.charAt(end)))
          end++;
        final String word = foldToLowerCase(query.substring(offset, end));
        offset = end;
        return new Token(Kind.WORD, word);
      }
      offset++;
      return new Token(Kind.SYMBOL, String.valueOf(c));
    }

    /**
     * PostgreSQL folds the ASCII letters of an unquoted identifier to lower case and leaves every other character as it is:
     * {@code Ädb} and {@code ädb} are two databases.
     */
    private static String foldToLowerCase(final String text) {
      final StringBuilder folded = new StringBuilder(text.length());
      for (int i = 0; i < text.length(); i++) {
        final char c = text.charAt(i);
        folded.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
      }
      return folded.toString();
    }

    /** @return false when the text ends inside a comment */
    private boolean skipBlanksAndComments() {
      final int length = query.length();
      int depth = 0;
      while (offset < length) {
        final char c = query.charAt(offset);
        final char next = offset + 1 < length ? query.charAt(offset + 1) : 0;
        if (c == '/' && next == '*') {
          // PostgreSQL nests block comments
          depth++;
          offset += 2;
        } else if (depth > 0) {
          if (c == '*' && next == '/') {
            depth--;
            offset += 2;
          } else
            offset++;
        } else if (c == '-' && next == '-') {
          while (offset < length && query.charAt(offset) != '\n' && query.charAt(offset) != '\r')
            offset++;
        } else if (PostgresStatementText.isBlank(c))
          offset++;
        else
          return true;
      }
      return depth == 0;
    }

    private static boolean isWordPart(final char c) {
      return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c >= 128;
    }

    boolean hasNext() {
      return peek(0) != null;
    }

    Token next() {
      final Token token = peek(0);
      if (token == null)
        throw syntaxError();
      position++;
      return token;
    }

    boolean peekWord(final String word) {
      return peekWord(0, word);
    }

    boolean peekWord(final int ahead, final String word) {
      final Token token = peek(ahead);
      return token != null && token.kind == Kind.WORD && token.text.equals(word);
    }

    boolean takeWord(final String word) {
      if (!peekWord(word))
        return false;
      position++;
      return true;
    }

    boolean peekSymbol(final String symbol) {
      final Token token = peek(0);
      return token != null && token.kind == Kind.SYMBOL && token.text.equals(symbol);
    }

    boolean take(final String symbol) {
      if (!peekSymbol(symbol))
        return false;
      position++;
      return true;
    }

    String word() {
      final Token token = next();
      if (token.kind != Kind.WORD)
        throw syntaxError();
      return token.text;
    }

    /** An identifier as PostgreSQL reads it: a double-quoted one keeps its case, an unquoted one folds to lower case. */
    String name() {
      final Token token = next();
      if (token.kind == Kind.NAME && !token.text.isEmpty())
        return token.text;
      if (token.kind == Kind.WORD && !isAsciiDigit(token.text.charAt(0)) && token.text.charAt(0) != '-'
          && token.text.charAt(0) != '$' && !Identifier.isReserved(token.text))
        return token.text;
      throw syntaxError();
    }

    /** As PostgreSQL, which takes every character outside ASCII, a digit of another script too, as a letter of a name. */
    private static boolean isAsciiDigit(final char c) {
      return c >= '0' && c <= '9';
    }

    /** The value of an option: a name, a string, or a number; null for the keyword {@code DEFAULT}. */
    String value() {
      final Token token = next();
      if (token.kind == Kind.SYMBOL)
        throw syntaxError();
      if (token.kind == Kind.WORD) {
        if ("default".equals(token.text))
          return null;
        // the reserved words PostgreSQL takes as a value
        if (Identifier.isReserved(token.text) && !"true".equals(token.text) && !"false".equals(token.text)
            && !"on".equals(token.text))
          throw syntaxError();
      }
      return token.text;
    }

    /** A value that may have its sign apart from its digits, as PostgreSQL reads a number: {@code - 1} is {@code -1}. */
    String signedValue() {
      final boolean negative = takeWord("-");
      final boolean positive = !negative && take("+");
      final String value = value();
      // a sign takes a number: neither "- DEFAULT" nor "+ DEFAULT" is one
      if ((negative || positive) && value == null)
        throw syntaxError();
      return negative ? "-" + value : value;
    }

    /** The end of the statement, past its terminators: the extended protocol strips only one that ends the text. */
    void end() {
      while (take(";")) {
        // an empty statement
      }
      if (hasNext())
        throw syntaxError();
    }

    PostgresSessionSettings.SettingException syntaxError() {
      final String shown = query.length() > 80 ? query.substring(0, 80) + "..." : query;
      return new PostgresSessionSettings.SettingException("syntax error in \"" + shown + "\"",
          PostgresCopyStatement.SQLSTATE_SYNTAX_ERROR);
    }
  }
}

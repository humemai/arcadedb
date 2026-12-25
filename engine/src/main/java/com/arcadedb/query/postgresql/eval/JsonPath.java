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

import com.arcadedb.serializer.json.JSONObject;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Consumer;

/**
 * The SQL/JSON path language of PostgreSQL ({@code jsonpath}), the part that agents and their libraries write (fork issue #390):
 * {@code lax} and {@code strict}, {@code $}, {@code @}, variables, literals, {@code .key}, {@code ."key"}, {@code .*},
 * {@code [*]}, subscripts with {@code last}, filters {@code ? (...)}, the comparisons, {@code &&}, {@code ||}, {@code !},
 * {@code exists (...)}, {@code starts with}, and a sign ({@code -$.a}). LangChain's PGVector filters are {@code jsonb_path_match} of
 * {@code $.key <op> $value}. Item methods, arithmetic with two operands, ranges ({@code to}), {@code **}, {@code like_regex} and
 * {@code is unknown} are refused with {@code 0A000}.
 * <p>
 * The answers follow {@code jsonpath_exec.c} of PostgreSQL 18: in lax mode an array is unwrapped where an object or a comparison is
 * expected and a missing key gives no item; in strict mode those are errors, which a predicate reads as unknown and the silent
 * calls (the operators {@code @?} and {@code @@}, and the argument {@code silent}) as no answer.
 */
public final class JsonPath {
  /** The binary digits of the largest {@code numeric}, 131072 decimal digits, and some to spare. */
  private static final int     MAX_BASED_BITS = 440_000;
  /** The height of the tree of a path, a chain of {@code &&} and {@code ||} counted as one: running it takes some of the stack for each. */
  private static final int     MAX_DEPTH = 250;

  private sealed interface Node permits Root, Current, Variable, Literal, Last, Signed, Path, Compare, StartsWith, Exists, And, Or, Not {
  }

  private record Root() implements Node {
  }

  private record Current() implements Node {
  }

  private record Variable(String name) implements Node {
  }

  /** @param value a {@link String}, a {@link BigDecimal}, a {@link Boolean} or {@link JSONObject#NULL} */
  private record Literal(Object value) implements Node {
  }

  /** The last subscript of the array, less {@code minus} when it is not {@code null}. */
  private record Last(BigDecimal minus) implements Node {
  }

  private record Signed(char sign, Node operand) implements Node {
  }

  private record Path(Node start, List<Step> steps) implements Node {
  }

  private record Compare(String operator, Node left, Node right) implements Node {
  }

  private record StartsWith(Node left, Node prefix) implements Node {
  }

  private record Exists(Node path) implements Node {
  }

  private record And(Node left, Node right) implements Node {
  }

  private record Or(Node left, Node right) implements Node {
  }

  private record Not(Node operand) implements Node {
  }

  private sealed interface Step permits Member, AnyMember, AnyElement, Elements, Filter {
  }

  private record Member(String key) implements Step {
  }

  private record AnyMember() implements Step {
  }

  private record AnyElement() implements Step {
  }

  private record Elements(List<Node> indexes) implements Step {
  }

  private record Filter(Node predicate) implements Step {
  }

  /** A structural error of strict mode, which a predicate reads as unknown and a silent call as no answer. */
  private static final class Failure extends RuntimeException {
    private final String sqlState;

    private Failure(final String sqlState, final String message) {
      super(message, null, false, false);
      this.sqlState = sqlState;
    }
  }

  private final boolean strict;
  private final Node    root;

  private JsonPath(final boolean strict, final Node root) {
    this.strict = strict;
    this.root = root;
  }

  // ------------------------------------------------------------------------------------------------ parsing

  /**
   * The path the text writes.
   *
   * @throws PostgreSQLEvaluationException {@code 42601} for a text that is no path, {@code 0A000} for a part the language lacks
   */
  public static JsonPath parse(final String text) {
    return new Parser(text, false).path();
  }

  /**
   * The path of a text that a property holds, or of a value that is of the type already: what only the input refuses is read, since a
   * value that was stored before, or by another language, must stay readable.
   */
  public static JsonPath parseStored(final String text) {
    return new Parser(text, true).path();
  }

  private static final class Parser {
    private final String text;
    private int          at;
    /** The filters that are open: {@code @} stands for the item of one of them. */
    private int          filters;
    /** The subscripts that are open: {@code last} stands for the end of the array of the innermost one. */
    private int          subscripts;
    private int          depth;

    private final boolean stored;

    private Parser(final String text, final boolean stored) {
      this.text = text;
      this.stored = stored;
    }

    private JsonPath path() {
      // an empty text is no input at all, as PostgreSQL's jsonpath_in reads it (fork issue #564)
      if (text.isEmpty())
        throw new PostgreSQLEvaluationException("22P02", "invalid input syntax for type jsonpath: \"\"");
      boolean strict = false;
      if (word("strict"))
        strict = true;
      else
        word("lax");
      final Node root = or();
      space();
      if (at < text.length())
        throw syntax();
      checkHeight(root);
      return new JsonPath(strict, root);
    }

    /** Refuses a tree that is too high, whatever brackets its text has: the text of a path that was read is always read again. */
    private static void checkHeight(final Node root) {
      List<Node> level = List.of(root);
      for (int height = 1; !level.isEmpty(); height++) {
        if (height > MAX_DEPTH)
          throw tooDeep();
        final List<Node> next = new ArrayList<>();
        for (final Node node : level)
          addOperands(node, next);
        level = next;
      }
    }

    private static void addOperands(final Node node, final List<Node> out) {
      switch (node) {
      case Signed signed -> out.add(signed.operand());
      case Path path -> {
        out.add(path.start());
        for (final Step step : path.steps())
          if (step instanceof Filter filter)
            out.add(filter.predicate());
          else if (step instanceof Elements elements)
            out.addAll(elements.indexes());
      }
      case Compare compare -> {
        out.add(compare.left());
        out.add(compare.right());
      }
      case StartsWith startsWith -> {
        out.add(startsWith.left());
        out.add(startsWith.prefix());
      }
      case Exists exists -> out.add(exists.path());
      case Not not -> out.add(not.operand());
      case And ignored -> addChain(node, out);
      case Or ignored -> addChain(node, out);
      default -> {
      }
      }
    }

    /** The conditions of a chain, which {@link Run#chain} runs in a loop. */
    private static void addChain(final Node chain, final List<Node> out) {
      Node first = chain;
      while (first instanceof And || first instanceof Or) {
        out.add(first instanceof And and ? and.right() : ((Or) first).right());
        first = first instanceof And and ? and.left() : ((Or) first).left();
      }
      out.add(first);
    }

    private static PostgreSQLEvaluationException tooDeep() {
      return new PostgreSQLEvaluationException("54001", "stack depth limit exceeded: the jsonpath is nested too deeply (maximum "
          + MAX_DEPTH + " levels)");
    }

    /**
     * Called where the parser calls itself. For the text that {@link #canonical} writes it does so at most once for each level of the
     * tree and once for the whole, so a path that passed {@link #checkHeight} is read again.
     */
    private void enter() {
      if (++depth > MAX_DEPTH + 1)
        throw tooDeep();
    }

    private Node or() {
      enter();
      // the brackets in front are read in a loop: the text of a chain of thousands of conditions has one for each
      int brackets = 0;
      for (space(); peek('('); space()) {
        at++;
        brackets++;
      }
      Node left = or(not());
      for (; brackets > 0; brackets--) {
        expect(')');
        left = or(comparison(accessors(left)));
      }
      depth--;
      return left;
    }

    /** What follows a first condition. */
    private Node or(final Node first) {
      Node left = and(first);
      while (symbol("||"))
        left = new Or(predicate(left), predicate(and(not())));
      return left;
    }

    private Node and(final Node first) {
      Node left = first;
      while (symbol("&&"))
        left = new And(predicate(left), predicate(not()));
      return left;
    }

    private Node not() {
      space();
      if (peek('!') && !text.startsWith("!=", at)) {
        at++;
        space();
        final Node operand;
        if (peek('(')) {
          at++;
          operand = predicate(or());
          expect(')');
        } else if (!((operand = primary()) instanceof Exists))
          throw syntax();
        return new Not(operand);
      }
      return comparison(signed());
    }

    /** What follows the left side of a comparison, or a whole expression. */
    private Node comparison(final Node left) {
      noArithmetic();
      for (final String operator : new String[] { "==", "!=", "<>", "<=", ">=", "<", ">" })
        if (symbol(operator))
          return new Compare(operator, value(left), value(operand()));
      if (word("starts")) {
        if (!word("with"))
          throw syntax();
        space();
        // a string or a variable, without brackets and accessors
        final int start = at;
        final Node prefix = peek('"') ? new Literal(string()) : value(primary());
        if (!stored && (text.charAt(start) == '(' || !(prefix instanceof Literal(String ignored)) && !(prefix instanceof Variable))) {
          at = start;
          throw syntax();
        }
        return new StartsWith(value(left), prefix);
      }
      if (word("like_regex"))
        throw unsupported("like_regex", "compare with == or use starts with");
      if (word("is"))
        throw unsupported("is unknown", null);
      return left;
    }

    /** The right side of a comparison. */
    private Node operand() {
      final Node node = signed();
      noArithmetic();
      return node;
    }

    /** Refuses an operator of arithmetic, which PostgreSQL reads behind an expression. */
    private void noArithmetic() {
      space();
      if (at < text.length() && "+-*/%".indexOf(text.charAt(at)) >= 0)
        throw unsupported("Arithmetic", "compute with the SQL operators on the value that the path reads");
    }

    /** The signs bind less than an accessor, so {@code -$.a} is the negative of {@code $.a}; a number takes them into itself. */
    private Node signed() {
      space();
      if (!peek('-') && !peek('+'))
        return primary();
      final StringBuilder signs = new StringBuilder();
      while (peek('-') || peek('+')) {
        signs.append(text.charAt(at++));
        space();
      }
      Node node = value(primary());
      if (node instanceof Literal(BigDecimal number))
        return new Literal(signs.chars().filter(sign -> sign == '-').count() % 2 == 0 ? number : number.negate());
      for (int i = signs.length() - 1; i >= 0; i--)
        node = new Signed(signs.charAt(i), node);
      return node;
    }

    private Node subscript() {
      enter();
      subscripts++;
      Node index = value(signed());
      space();
      if (index instanceof Last && peek('-')) {
        at++;
        if (!(signed() instanceof Literal(BigDecimal minus)))
          throw unsupported("An expression after last -", "write the subscript as last - n with a number n");
        index = new Last(minus);
      }
      noArithmetic();
      if (word("to"))
        throw unsupported("A range of subscripts", "write the subscripts one by one, as in $[0, 1, 2]");
      subscripts--;
      depth--;
      return index;
    }

    /** A value and the accessors behind it, or a condition in brackets. */
    private Node primary() {
      space();
      final int start = at;
      if (word("exists")) {
        space();
        if (peek('(')) {
          at++;
          final Node path = or();
          expect(')');
          return new Exists(value(path));
        }
        at = start;
      }
      final Node first;
      if (peek('(')) {
        at++;
        first = or();
        expect(')');
      } else if (peek('$')) {
        at++;
        if (peek('"'))
          first = new Variable(string());
        else if (at < text.length() && isKeyChar(text.charAt(at)))
          first = new Variable(key());
        else
          first = new Root();
      } else if (peek('@')) {
        if (filters == 0 && !stored)
          throw new PostgreSQLEvaluationException("42601", "@ is not allowed in root expressions");
        at++;
        first = new Current();
      } else if (peek('"'))
        first = new Literal(string());
      else if (at < text.length() && (Character.isDigit(text.charAt(at)) || text.charAt(at) == '.'))
        first = new Literal(number());
      // unlike the other keywords, these three are written in lower case only
      else if ((stored || text.startsWith("true", at)) && word("true"))
        first = new Literal(Boolean.TRUE);
      else if ((stored || text.startsWith("false", at)) && word("false"))
        first = new Literal(Boolean.FALSE);
      else if ((stored || text.startsWith("null", at)) && word("null"))
        first = new Literal(JSONObject.NULL);
      else if (word("last")) {
        if (subscripts == 0)
          throw new PostgreSQLEvaluationException("42601", "LAST is allowed only in array subscripts");
        first = new Last(null);
      } else
        throw syntax();
      return accessors(first);
    }

    /** The node with the accessors behind it: {@code ($.a).b} is {@code $.a.b}. */
    private Node accessors(final Node first) {
      final List<Step> steps = first instanceof Path path ? path.steps() : new ArrayList<>();
      while (true) {
        space();
        if (peek('.')) {
          at++;
          space();
          if (peek('*')) {
            at++;
            if (peek('*'))
              throw unsupported("The accessor **", "name each level, as in $.a.b");
            steps.add(new AnyMember());
          } else if (peek('"'))
            steps.add(new Member(string()));
          else if (at < text.length() && isKeyChar(text.charAt(at))) {
            final String key = key();
            // a key without quotes does not start with a digit: PostgreSQL reads a number there
            if (!stored && Character.isDigit(key.charAt(0)))
              throw new PostgreSQLEvaluationException("42601", (key.chars().allMatch(Character::isDigit) ? "syntax error"
                  : "trailing junk after numeric literal") + " at or near \"." + key + "\" of jsonpath input");
            space();
            if (peek('('))
              throw unsupported("The jsonpath method ." + key + "()",
                  "read the value with jsonb_path_query_first and use the SQL functions on it, as in jsonb_typeof or jsonb_array_length");
            steps.add(new Member(key));
          } else
            throw syntax();
        } else if (peek('[')) {
          at++;
          space();
          if (peek('*')) {
            at++;
            expect(']');
            steps.add(new AnyElement());
            continue;
          }
          final List<Node> indexes = new ArrayList<>();
          do
            indexes.add(subscript());
          while (symbol(","));
          expect(']');
          steps.add(new Elements(indexes));
        } else if (peek('?')) {
          at++;
          expect('(');
          filters++;
          final Node predicate = or();
          filters--;
          expect(')');
          steps.add(new Filter(predicate(predicate)));
        } else
          break;
      }
      return steps.isEmpty() || first instanceof Path ? first : new Path(first, steps);
    }

    private Node predicate(final Node node) {
      if (node instanceof Compare || node instanceof StartsWith || node instanceof Exists || node instanceof And || node instanceof Or
          || node instanceof Not)
        return node;
      throw syntax();
    }

    private Node value(final Node node) {
      if (node instanceof Compare || node instanceof StartsWith || node instanceof Exists || node instanceof And || node instanceof Or
          || node instanceof Not)
        throw syntax();
      return node;
    }

    /**
     * The longest number that the text has here, as PostgreSQL scans it: {@code 1.2.e3} is the key {@code e3} of {@code 1.2}. An
     * integer may be written in base 16, 8 or 2 ({@code 0x1F}), and an underscore may stand between two digits ({@code 1_000}).
     */
    private BigDecimal number() {
      final int start = at;
      final int radix = !peek('0') || at + 1 >= text.length() ? 10 : switch (text.charAt(at + 1)) {
        case 'x', 'X' -> 16;
        case 'o', 'O' -> 8;
        case 'b', 'B' -> 2;
        default -> 10;
      };
      final boolean based = radix != 10 && digit(at + 2, radix);
      if (based) {
        at += 2;
        digits(radix);
      } else {
        // a number has no leading zero: 00 and 0755 are a number with junk after it (fork issue #564)
        final boolean whole = peek('0') || digit(at, 10);
        if (peek('0'))
          at++;
        else
          digits(10);
        if (peek('.') && (whole || digit(at + 1, 10))) {
          at++;
          digits(10);
        }
        if (at == start)
          throw syntax();
        if (peek('e') || peek('E')) {
          final int sign = at + 1 < text.length() && (text.charAt(at + 1) == '+' || text.charAt(at + 1) == '-') ? 1 : 0;
          if (digit(at + 1 + sign, 10)) {
            at += 1 + sign;
            digits(10);
          }
        }
      }
      if (at < text.length() && isKeyChar(text.charAt(at)))
        throw new PostgreSQLEvaluationException("42601", "trailing junk after numeric literal at or near \""
            + text.substring(start, at + 1) + "\" of jsonpath input");
      final String number = text.substring(start, at).replace("_", "");
      if (!based)
        return Numbers.numeric(number);
      // reading a base takes time that grows with the square of the length, and a longer one is beyond the range of numeric
      if ((number.length() - 2L) * Integer.numberOfTrailingZeros(radix) > MAX_BASED_BITS)
        throw new PostgreSQLEvaluationException("22003", "value overflows numeric format");
      final BigDecimal value = new BigDecimal(new BigInteger(number.substring(2), radix));
      Numbers.checkIntegerDigits(value);
      return value;
    }

    private boolean digit(final int position, final int radix) {
      // Character.digit takes the digits of every script, a number of a path only those of ASCII
      return position < text.length() && text.charAt(position) < 128 && Character.digit(text.charAt(position), radix) >= 0;
    }

    /** The digits from here on, with the underscores between them; a loop, as a number may be longer than a stack is deep. */
    private void digits(final int radix) {
      if (!digit(at, radix))
        return;
      at++;
      while (digit(at, radix) || peek('_') && digit(at + 1, radix))
        at++;
    }

    private String string() {
      final StringBuilder out = new StringBuilder();
      at++;
      while (at < text.length() && text.charAt(at) != '"') {
        char c = text.charAt(at++);
        if (c == '\\' && at < text.length()) {
          c = text.charAt(at++);
          switch (c) {
          case 'b' -> out.append('\b');
          case 'f' -> out.append('\f');
          case 'n' -> out.append('\n');
          case 'r' -> out.append('\r');
          case 't' -> out.append('\t');
          case 'v' -> out.append('\u000B');
          case 'u' -> at = unicodeEscape(out, at - 2);
          case 'x' -> at = hexEscape(out, at - 2);
          default -> out.append(c);
          }
        } else
          out.append(c);
      }
      if (at >= text.length())
        throw new PostgreSQLEvaluationException("42601", "unterminated quoted string at end of jsonpath input");
      at++;
      return out.toString();
    }

    private static boolean hex(final String text, final int index) {
      return index < text.length() && Character.digit(text.charAt(index), 16) >= 0 && text.charAt(index) < 128;
    }

    /** A hex escape: exactly two hexadecimal digits, as PostgreSQL scans it. Returns the position after the escape. */
    private int hexEscape(final StringBuilder out, final int start) {
      int end = start + 2;
      while (end < start + 4 && hex(text, end))
        end++;
      if (end - start < 4)
        throw new PostgreSQLEvaluationException("42601", "invalid hexadecimal character sequence at or near \""
            + text.substring(start, end) + "\" of jsonpath input");
      appendCodePoint(out, Integer.parseInt(text.substring(start + 2, end), 16));
      return end;
    }

    /** A Unicode escape: four digits, or one to six digits in braces; a high surrogate must be followed by a low one. */
    private int unicodeEscape(final StringBuilder out, final int start) {
      final int[] end = new int[1];
      int code = unicodeValue(start, end);
      if (Character.isLowSurrogate((char) code) && code <= 0xFFFF && code >= 0xDC00)
        throw surrogate();
      if (code >= 0xD800 && code <= 0xDBFF) {
        if (!text.startsWith("\\u", end[0]))
          throw surrogate();
        final int low = unicodeValue(end[0], end);
        if (low < 0xDC00 || low > 0xDFFF)
          throw surrogate();
        code = 0x10000 + ((code - 0xD800) << 10) + (low - 0xDC00);
      }
      appendCodePoint(out, code);
      return end[0];
    }

    private int unicodeValue(final int start, final int[] end) {
      int i = start + 2;
      final int digits;
      if (i < text.length() && text.charAt(i) == '{') {
        i++;
        int n = 0;
        while (n < 6 && hex(text, i + n))
          n++;
        i += n;
        if (n == 0 || i >= text.length() || text.charAt(i) != '}')
          throw new PostgreSQLEvaluationException("42601", "invalid Unicode escape sequence at or near \""
              + text.substring(start, i) + "\" of jsonpath input");
        end[0] = i + 1;
        final long value = Long.parseLong(text.substring(i - n, i), 16);
        if (value > 0x10FFFF)
          throw new PostgreSQLEvaluationException("42601", "invalid Unicode code point");
        return (int) value;
      }
      int n = 0;
      while (n < 4 && hex(text, i + n))
        n++;
      if (n < 4)
        throw new PostgreSQLEvaluationException("42601", "invalid Unicode escape sequence at or near \""
            + text.substring(start, i + n) + "\" of jsonpath input");
      end[0] = i + 4;
      return Integer.parseInt(text.substring(i, i + 4), 16);
    }

    private static void appendCodePoint(final StringBuilder out, final int code) {
      if (code == 0)
        throw new PostgreSQLEvaluationException("22P05", "unsupported Unicode escape sequence: \\u0000 cannot be converted to text.");
      out.appendCodePoint(code);
    }

    private static PostgreSQLEvaluationException surrogate() {
      return new PostgreSQLEvaluationException("22P02",
          "invalid input syntax for type jsonpath: Unicode low surrogate must follow a high surrogate.");
    }

    private String key() {
      final int start = at;
      while (at < text.length() && isKeyChar(text.charAt(at)))
        at++;
      return text.substring(start, at);
    }

    private static boolean isKeyChar(final char c) {
      return Character.isLetterOrDigit(c) || c == '_' || c > 127;
    }

    private void space() {
      while (at < text.length() && Character.isWhitespace(text.charAt(at)))
        at++;
    }

    private boolean peek(final char c) {
      return at < text.length() && text.charAt(at) == c;
    }

    private boolean symbol(final String symbol) {
      space();
      if (!text.startsWith(symbol, at))
        return false;
      at += symbol.length();
      return true;
    }

    /** The keyword, as a whole word in any case. */
    private boolean word(final String word) {
      space();
      final int end = at + word.length();
      if (end > text.length() || !text.substring(at, end).equalsIgnoreCase(word) || end < text.length() && isKeyChar(text.charAt(end)))
        return false;
      at = end;
      return true;
    }

    private void expect(final char c) {
      space();
      if (!peek(c))
        throw syntax();
      at++;
    }

    private PostgreSQLEvaluationException syntax() {
      space();
      if (at >= text.length())
        return new PostgreSQLEvaluationException("42601", "syntax error at end of jsonpath input");
      int end = at + 1;
      while (end < text.length() && isKeyChar(text.charAt(at)) && isKeyChar(text.charAt(end)))
        end++;
      return new PostgreSQLEvaluationException("42601", "syntax error at or near \"" + text.substring(at, end)
          + "\" of jsonpath input");
    }

    private static RuntimeException unsupported(final String what, final String hint) {
      return PostgreSQLEvaluationException.unsupported(what + " in a jsonpath is not supported by the postgresql language"
          + (hint == null ? "" : ". Hint: " + hint));
    }
  }

  // ------------------------------------------------------------------------------------------------ printing

  /**
   * The text that PostgreSQL 18 prints for this path ({@code printJsonPathItem} of {@code jsonpath.c}): {@code strict} as a prefix
   * and nothing for {@code lax}, every key and variable name quoted, no space before {@code ?}, one space around an operator, a
   * numeric as {@code numeric_out} writes it, and a bracket around an operator that has an operator of the same or a higher
   * priority as an operand and around the whole path when it is an operator. It differs only where PostgreSQL's text would not read
   * back as the same path.
   */
  public String canonical() {
    final StringBuilder out = new StringBuilder();
    if (strict)
      out.append("strict ");
    // no recursion: a chain of thousands of && is a tree as deep, which the stack of the thread may not hold
    final Deque<Object> todo = new ArrayDeque<>();
    todo.push(new Printed(root, true));
    while (!todo.isEmpty())
      switch (todo.pop()) {
      case Printed printed -> print(out, todo, printed.node(), printed.brackets());
      case Step step -> print(out, todo, step);
      case Object text -> out.append(text);
      }
    return out.toString();
  }

  private static int priority(final Node node) {
    return switch (node) {
      case Or ignored -> 0;
      case And ignored -> 1;
      case Compare ignored -> 2;
      case StartsWith ignored -> 2;
      case Signed ignored -> 5;
      default -> 6;
    };
  }

  /** A node that is still to print. */
  private record Printed(Node node, boolean brackets) {
  }

  /** Puts the parts on the stack, so that the first of them is printed first. */
  private static void next(final Deque<Object> todo, final Object... parts) {
    for (int i = parts.length - 1; i >= 0; i--)
      todo.push(parts[i]);
  }

  private static void print(final StringBuilder out, final Deque<Object> todo, final Node node, final boolean brackets) {
    switch (node) {
    case Root ignored -> out.append('$');
    case Current ignored -> out.append('@');
    case Variable variable -> {
      out.append('$');
      quote(out, variable.name());
    }
    case Literal literal -> {
      final Object value = literal.value();
      if (value instanceof String text)
        quote(out, text);
      else if (value instanceof BigDecimal number)
        out.append(number.toPlainString());
      else
        out.append(value == JSONObject.NULL ? "null" : value.toString());
    }
    case Last last -> {
      out.append("last");
      if (last.minus() != null)
        out.append(" - ").append(last.minus().toPlainString());
    }
    case Signed signed -> next(todo, brackets ? "(" : "", String.valueOf(signed.sign()),
        new Printed(signed.operand(), priority(signed.operand()) <= priority(node)), brackets ? ")" : "");
    case Path path -> {
      for (int i = path.steps().size() - 1; i >= 0; i--)
        todo.push(path.steps().get(i));
      final Node start = path.start();
      // an operator before an accessor always gets its brackets. PostgreSQL leaves them out in a filter and a subscript, and those of
      // ! and exists everywhere: its text of (-@).a is that of -@.a there. A value is kept as this text, so it has to read back
      final boolean bare = start instanceof Literal(BigDecimal ignored) || start instanceof Not || start instanceof Exists;
      next(todo, bare ? "(" : "", new Printed(start, true), bare ? ")" : "");
    }
    case Compare compare -> binary(todo, node, compare.left(), " " + (compare.operator().equals("<>") ? "!=" : compare.operator()) + " ",
        compare.right(), brackets);
    case StartsWith startsWith -> binary(todo, node, startsWith.left(), " starts with ", startsWith.prefix(), brackets);
    case And and -> binary(todo, node, and.left(), " && ", and.right(), brackets);
    case Or or -> binary(todo, node, or.left(), " || ", or.right(), brackets);
    case Not not -> next(todo, "!(", new Printed(not.operand(), false), ")");
    case Exists exists -> next(todo, "exists (", new Printed(exists.path(), false), ")");
    }
  }

  private static void binary(final Deque<Object> todo, final Node node, final Node left, final String operator, final Node right,
      final boolean brackets) {
    next(todo, brackets ? "(" : "", new Printed(left, priority(left) <= priority(node)), operator,
        new Printed(right, priority(right) <= priority(node)), brackets ? ")" : "");
  }

  private static void print(final StringBuilder out, final Deque<Object> todo, final Step step) {
    switch (step) {
    case Member member -> {
      out.append('.');
      quote(out, member.key());
    }
    case AnyMember ignored -> out.append(".*");
    case AnyElement ignored -> out.append("[*]");
    case Elements elements -> {
      todo.push("]");
      for (int i = elements.indexes().size() - 1; i >= 0; i--)
        next(todo, i == 0 ? "[" : ",", new Printed(elements.indexes().get(i), false));
    }
    case Filter filter -> next(todo, "?(", new Printed(filter.predicate(), false), ")");
    }
  }

  /** {@code escape_json}: the text in double quotes, with the escapes of JSON. */
  private static void quote(final StringBuilder out, final String text) {
    out.append('"');
    for (int i = 0; i < text.length(); i++) {
      final char c = text.charAt(i);
      switch (c) {
      case '"' -> out.append("\\\"");
      case '\\' -> out.append("\\\\");
      case '\b' -> out.append("\\b");
      case '\f' -> out.append("\\f");
      case '\n' -> out.append("\\n");
      case '\r' -> out.append("\\r");
      case '\t' -> out.append("\\t");
      default -> {
        if (c < 0x20)
          out.append(String.format("\\u%04x", (int) c));
        else
          out.append(c);
      }
      }
    }
    out.append('"');
  }

  // ------------------------------------------------------------------------------------------------ evaluation

  /** {@code jsonb_path_exists}: whether the path gives an item; {@code null} for an error of a silent call. */
  public Boolean exists(final Object document, final Object vars, final boolean silent) {
    try {
      return new Run(document, vars).any(root, null);
    } catch (final Failure failure) {
      if (silent)
        return null;
      throw new PostgreSQLEvaluationException(failure.sqlState, failure.getMessage());
    }
  }

  /** {@code jsonb_path_match}: the one boolean the path gives; {@code null} for the JSON null and for an error of a silent call. */
  public Boolean match(final Object document, final Object vars, final boolean silent) {
    final List<Object> items = new ArrayList<>();
    try {
      new Run(document, vars).collect(root, null, items);
    } catch (final Failure failure) {
      if (!silent)
        throw new PostgreSQLEvaluationException(failure.sqlState, failure.getMessage());
    }
    if (items.size() == 1) {
      final Object item = Jsonb.view(items.getFirst());
      if (item instanceof Boolean result)
        return result;
      if (item == JSONObject.NULL)
        return null;
    }
    if (silent)
      return null;
    throw new PostgreSQLEvaluationException("22038", "single boolean result is expected");
  }

  /** {@code jsonb_path_query}: the items as {@code jsonb} values; none for an error of a silent call. */
  public List<Object> query(final Object document, final Object vars, final boolean silent) {
    final List<Object> items = new ArrayList<>();
    try {
      new Run(document, vars).collect(root, null, items);
    } catch (final Failure failure) {
      // a silent call keeps the items found before the error, as PostgreSQL does
      if (!silent)
        throw new PostgreSQLEvaluationException(failure.sqlState, failure.getMessage());
    }
    final List<Object> out = new ArrayList<>(items.size());
    for (final Object item : items)
      out.add(Jsonb.wrap(item));
    return out;
  }

  /** {@code jsonb_path_query_array}: the items in one array. */
  public Object queryArray(final Object document, final Object vars, final boolean silent) {
    final List<Object> array = new ArrayList<>();
    for (final Object item : query(document, vars, silent))
      array.add(Jsonb.view(item));
    return array;
  }

  /** {@code jsonb_path_query_first}: the first item, SQL {@code NULL} for none. */
  public Object queryFirst(final Object document, final Object vars, final boolean silent) {
    final List<Object> items = query(document, vars, silent);
    return items.isEmpty() ? null : items.getFirst();
  }

  /** One evaluation over a document and its variables. */
  private final class Run {
    private final Object document;
    private final Map<?, ?> vars;
    /** The size of the array whose subscript is read, for {@code last}. */
    private int             size;

    private Run(final Object document, final Object vars) {
      this.document = document;
      if (vars == null)
        this.vars = Map.of();
      else if (Jsonb.view(vars) instanceof Map<?, ?> object)
        this.vars = object;
      else
        throw new PostgreSQLEvaluationException("22023", "\"vars\" argument is not an object");
    }

    private List<Object> items(final Node node, final Object current) {
      final List<Object> out = new ArrayList<>();
      collect(node, current, out);
      return out;
    }

    /**
     * Whether the node gives an item. In lax mode PostgreSQL stops at the first one, so it does not meet an error behind it, also not
     * that of a variable that no later item is compared with.
     */
    private boolean any(final Node node, final Object current) {
      if (strict)
        return !items(node, current).isEmpty();
      // nor does it refuse a value that takes no sign, which it only does to give the items
      if (node instanceof Signed signed)
        return operand(signed.operand(), current).stream().anyMatch(BigDecimal.class::isInstance);
      final List<Object> found = new ArrayList<>();
      try {
        if (node instanceof Path path)
          walk(path, current, found, true);
        else
          collect(node, current, found);
      } catch (final Failure failure) {
        if (found.isEmpty())
          throw failure;
      }
      return !found.isEmpty();
    }

    /** Adds the items of the node to {@code out}, which holds those found so far when an error ends the walk. */
    private void collect(final Node node, final Object current, final List<Object> out) {
      switch (node) {
      case Root ignored -> out.add(document);
      case Current ignored -> out.add(current);
      case Variable variable -> {
        if (!vars.containsKey(variable.name()))
          throw new PostgreSQLEvaluationException("42704", "could not find jsonpath variable \"" + variable.name() + "\"");
        out.add(vars.get(variable.name()));
      }
      case Literal literal -> out.add(literal.value());
      case Last last -> {
        final BigDecimal index = BigDecimal.valueOf(size - 1L);
        out.add(last.minus() == null ? index : index.subtract(last.minus()));
      }
      case Signed signed -> {
        for (final Object item : operand(signed.operand(), current)) {
          if (!(item instanceof BigDecimal number))
            throw new Failure("2203B", "operand of unary jsonpath operator " + signed.sign() + " is not a numeric value");
          out.add(signed.sign() == '-' ? number.negate() : number);
        }
      }
      case Path path -> walk(path, current, out, false);
      default -> {
        final Boolean result = predicate(node, current);
        out.add(result == null ? JSONObject.NULL : result);
      }
      }
    }

    /**
     * The items that are still to walk, the error that comes after them or {@code null}, the step they go through next, and whether
     * lax mode still takes the elements of an array among them.
     */
    private record Level(Iterator<Object> items, Failure failure, int step, boolean unwrap) {
    }

    /**
     * Each item through all the steps left before the next item, as {@code executeNextItem} of PostgreSQL; with {@code one}, only up
     * to the first item of the path.
     */
    private void walk(final Path path, final Object current, final List<Object> out, final boolean one) {
      final List<Step> steps = path.steps();
      // the items still to walk, a level for each step taken and each array unwrapped: a path may have more steps than the stack of
      // the thread holds
      final Deque<Level> levels = new ArrayDeque<>();
      levels.push(level(0, items -> collect(path.start(), current, items)));
      while (!levels.isEmpty()) {
        final Level level = levels.peek();
        if (!level.items().hasNext()) {
          if (level.failure() != null)
            throw level.failure();
          levels.pop();
          continue;
        }
        final Object each = level.items().next();
        final int step = level.step();
        if (step == steps.size()) {
          out.add(each);
          if (one)
            return;
          continue;
        }
        final Object item = Jsonb.view(each);
        // lax mode takes the elements of an array one by one, each through all the steps left, so that the first answer of an
        // existence test is found before a later element is looked at
        if (!strict && level.unwrap() && item instanceof List<?> array && !(steps.get(step) instanceof AnyElement)
            && !(steps.get(step) instanceof Elements))
          levels.push(new Level(Collections.<Object>unmodifiableList(array).iterator(), null, step, false));
        else if (steps.get(step) instanceof Elements elements)
          // one by one: each goes through the steps left before the next subscript is read, as in PostgreSQL
          levels.push(new Level(elements(elements, item, current), null, step + 1, true));
        else
          levels.push(level(step + 1, items -> apply(steps.get(step), item, current, items)));
      }
    }

    private static Level level(final int next, final Consumer<List<Object>> step) {
      final List<Object> items = new ArrayList<>();
      Failure failure = null;
      try {
        step.accept(items);
      } catch (final Failure e) {
        failure = e;
      }
      return new Level(items.iterator(), failure, next, true);
    }

    private void apply(final Step step, final Object item, final Object current, final List<Object> out) {
      switch (step) {
      case Member member -> {
        if (item instanceof Map<?, ?> object) {
          if (object.containsKey(member.key()))
            out.add(object.get(member.key()));
          else if (strict)
            throw new Failure("2203A", "JSON object does not contain key \"" + member.key() + "\"");
        } else if (strict)
          throw new Failure("2203A", "jsonpath member accessor can only be applied to an object");
      }
      case AnyMember ignored -> {
        if (item instanceof Map<?, ?> object) {
          // the members in the order of jsonb, as PostgreSQL gives them
          final List<String> keys = new ArrayList<>();
          for (final Object key : object.keySet())
            keys.add(String.valueOf(key));
          keys.sort(Jsonb::compareKeys);
          for (final String key : keys)
            out.add(object.get(key));
        } else if (strict)
          throw new Failure("2203C", "jsonpath wildcard member accessor can only be applied to an object");
      }
      case AnyElement ignored -> {
        if (item instanceof List<?> array)
          out.addAll(array);
        else if (!strict)
          out.add(item);
        else
          throw new Failure("22039", "jsonpath wildcard array accessor can only be applied to an array");
      }
      case Elements ignored -> throw new IllegalStateException("The subscripts are walked by elements()");
      case Filter filter -> {
        if (Boolean.TRUE.equals(predicate(filter.predicate(), item)))
          out.add(item);
      }
      }
    }

    /** The elements that the subscripts give, each subscript read when its element is asked for. */
    private Iterator<Object> elements(final Elements elements, final Object item, final Object current) {
      final List<?> array;
      if (item instanceof List<?> list)
        array = list;
      else if (!strict)
        array = Collections.singletonList(item);
      else
        throw new Failure("22039", "jsonpath array accessor can only be applied to an array");
      final Iterator<Node> indexes = elements.indexes().iterator();
      return new Iterator<>() {
        private int position = -1;

        @Override
        public boolean hasNext() {
          while (position < 0 && indexes.hasNext()) {
            final int asked = position(indexes.next(), current, array.size());
            if (asked >= 0 && asked < array.size())
              position = asked;
            else if (strict)
              throw new Failure("22033", "jsonpath array subscript is out of bounds");
          }
          return position >= 0;
        }

        @Override
        public Object next() {
          if (!hasNext())
            throw new NoSuchElementException();
          final Object element = array.get(position);
          position = -1;
          return element;
        }
      };
    }

    /** The subscript that the node gives for an array of this size, its fraction cut off. */
    private int position(final Node index, final Object current, final int arraySize) {
      // the usual ones make no garbage for a row
      if (index instanceof Literal(BigDecimal constant) && isSmall(constant))
        return constant.intValue();
      if (index instanceof Last(BigDecimal minus) && (minus == null || isSmall(minus)))
        return arraySize - 1 - (minus == null ? 0 : minus.intValue());
      final int outer = size;
      final List<Object> values;
      size = arraySize;
      try {
        values = items(index, current);
      } finally {
        size = outer;
      }
      if (values.size() != 1 || !(Jsonb.view(values.getFirst()) instanceof BigDecimal number))
        throw new Failure("22033", "jsonpath array subscript is not a single numeric value");
      final BigDecimal whole = number.setScale(0, RoundingMode.DOWN);
      if (whole.compareTo(BigDecimal.valueOf(Integer.MIN_VALUE)) < 0 || whole.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0)
        throw new Failure("22033", "jsonpath array subscript is out of integer range");
      return whole.intValue();
    }

    /** An integer that is far from the ends of the range. */
    private static boolean isSmall(final BigDecimal number) {
      return number.scale() == 0 && number.precision() < 10;
    }

    /** {@code TRUE}, {@code FALSE}, or {@code null} for unknown. */
    private Boolean predicate(final Node node, final Object current) {
      switch (node) {
      case And and -> {
        return chain(and, current);
      }
      case Or or -> {
        return chain(or, current);
      }
      case Not not -> {
        final Boolean operand = predicate(not.operand(), current);
        return operand == null ? null : !operand;
      }
      case Exists exists -> {
        try {
          return any(exists.path(), current);
        } catch (final Failure failure) {
          return null;
        }
      }
      case Compare compare -> {
        return pairs(compare.left(), compare.right(), current, true, (left, right) -> compare(compare.operator(), left, right));
      }
      case StartsWith startsWith -> {
        return pairs(startsWith.left(), startsWith.prefix(), current, false,
            (left, right) -> left instanceof String text && right instanceof String prefix ? text.startsWith(prefix) : null);
      }
      default -> throw new IllegalStateException("Not a predicate: " + node);
      }
    }

    /** A chain of {@code &&} and {@code ||}, from its first condition on: the tree is as deep as the chain is long. */
    private Boolean chain(final Node node, final Object current) {
      final Deque<Node> later = new ArrayDeque<>();
      Node first = node;
      while (first instanceof And || first instanceof Or) {
        later.push(first);
        first = first instanceof And and ? and.left() : ((Or) first).left();
      }
      Boolean result = predicate(first, current);
      while (!later.isEmpty()) {
        final Node next = later.pop();
        // the value that decides the whole, whatever the other side is
        final Boolean decides = next instanceof Or;
        if (decides.equals(result))
          continue;
        final Boolean right = predicate(next instanceof And and ? and.right() : ((Or) next).right(), current);
        result = decides.equals(right) ? decides : result == null || right == null ? null : right;
      }
      return result;
    }

    /** Any pair of the two sides for which the test holds, as {@code executePredicate} of PostgreSQL. */
    private Boolean pairs(final Node leftNode, final Node rightNode, final Object current, final boolean unwrapRight,
        final java.util.function.BiFunction<Object, Object, Boolean> test) {
      final List<Object> lefts;
      final List<Object> rights;
      try {
        lefts = operand(leftNode, current);
        rights = unwrapRight ? operand(rightNode, current) : items(rightNode, current).stream().map(Jsonb::view).toList();
      } catch (final Failure failure) {
        return null;
      }
      boolean found = false;
      boolean error = false;
      for (final Object left : lefts)
        for (final Object right : rights) {
          final Boolean result = test.apply(left, right);
          if (result == null) {
            if (strict)
              return null;
            error = true;
          } else if (result) {
            if (!strict)
              return true;
            found = true;
          }
        }
      return found ? Boolean.TRUE : error ? null : Boolean.FALSE;
    }

    /** The items of a side of a comparison, an array unwrapped in lax mode. */
    private List<Object> operand(final Node node, final Object current) {
      final List<Object> out = new ArrayList<>();
      for (final Object item : items(node, current)) {
        final Object view = Jsonb.view(item);
        if (!strict && view instanceof List<?> array)
          for (final Object element : array)
            out.add(Jsonb.view(element));
        else
          out.add(view);
      }
      return out;
    }
  }

  /** {@code compareItems} of PostgreSQL: {@code null} for items that cannot be compared. */
  private static Boolean compare(final String operator, final Object left, final Object right) {
    final boolean leftNull = left == JSONObject.NULL;
    final boolean rightNull = right == JSONObject.NULL;
    final int order;
    if (leftNull || rightNull) {
      if (leftNull != rightNull)
        return "!=".equals(operator) || "<>".equals(operator);
      order = 0;
    } else if (left instanceof Boolean a && right instanceof Boolean b)
      order = Boolean.compare(a, b);
    else if (left instanceof BigDecimal a && right instanceof BigDecimal b)
      order = a.compareTo(b);
    else if (left instanceof String a && right instanceof String b)
      order = codePoints(a, b);
    else
      return null;
    return switch (operator) {
      case "==" -> order == 0;
      case "!=", "<>" -> order != 0;
      case "<" -> order < 0;
      case "<=" -> order <= 0;
      case ">" -> order > 0;
      default -> order >= 0;
    };
  }

  /** The order of the code points, which is the order of the bytes of UTF-8 that PostgreSQL compares. */
  private static int codePoints(final String left, final String right) {
    int i = 0;
    int j = 0;
    while (i < left.length() && j < right.length()) {
      final int a = left.codePointAt(i);
      final int b = right.codePointAt(j);
      if (a != b)
        return Integer.compare(a, b);
      i += Character.charCount(a);
      j += Character.charCount(b);
    }
    return Integer.compare(left.length() - i, right.length() - j);
  }
}

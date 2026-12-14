/*
 *  Copyright 2026 Collate
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *  http://www.apache.org/licenses/LICENSE-2.0
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.openmetadata.fuseki.auth;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict, RFC-8259-compliant, bounded parser for the canonical JSON Policy AST sent in {@code
 * X-OpenMetadata-Policy-Ast}. Rejects non-standard JSON (single quotes, unquoted keys, comments,
 * trailing commas, trailing tokens), duplicate object keys, and unknown fields so malformed policy
 * headers always fail closed with HTTP 400.
 */
public final class PolicyAstParser {
  public static final int MAX_HEADER_BYTES = 128 * 1024;
  static final int MAX_DEPTH = 64;
  static final int MAX_NODES = 4096;
  /** OpenMetadata's {@code TeamPolicySnapshot.MAX_SUBTREE_TEAMS}: the most teams one leaf names. */
  static final int MAX_OWNER_TEAMS = 2_000;

  private static final String OP_FIELD = "op";
  private static final String CHILDREN_FIELD = "children";
  private static final String CHILD_FIELD = "child";
  private static final String FAMILY_FIELD = "family";
  private static final String VALUE_FIELD = "value";
  private static final String TEAMS_FIELD = "teams";
  private static final String MEMBERS_FIELD = "members";
  private static final Pattern MEMBER_DIGEST = Pattern.compile("[0-9a-f]{64}");

  private static final Set<String> BOOLEAN_FIELDS = Set.of(OP_FIELD);
  private static final Set<String> COMPOSITE_FIELDS = Set.of(OP_FIELD, CHILDREN_FIELD);
  private static final Set<String> NOT_FIELDS = Set.of(OP_FIELD, CHILD_FIELD);
  private static final Set<String> ATTR_FIELDS = Set.of(OP_FIELD, FAMILY_FIELD, VALUE_FIELD);
  private static final Set<String> OWNER_IN_TEAM_FIELDS =
      Set.of(OP_FIELD, TEAMS_FIELD, MEMBERS_FIELD);

  private static final Set<String> ATTRIBUTE_FAMILIES =
      Set.of(
          "type",
          "owner",
          "ownerType",
          "noOwner",
          "domain",
          "domainTree",
          "noDomain",
          "tag",
          "reviewer",
          "cert",
          "svcTag",
          "svcType",
          "svcName",
          "svcEnv",
          "isAdmin",
          "isBot");

  private PolicyAstParser() {}

  public static PolicyAst parse(final String json) {
    if (json == null || json.isBlank()) {
      throw new PolicyAstParseException("Policy AST header must not be blank");
    }
    if (json.getBytes(StandardCharsets.UTF_8).length > MAX_HEADER_BYTES) {
      throw new PolicyAstParseException(
          "Policy AST header exceeds maximum size of " + MAX_HEADER_BYTES + " bytes");
    }
    final StrictJsonReader reader = new StrictJsonReader(json, MAX_NODES);
    final PolicyAst ast = reader.readAstRoot();
    reader.expectEnd();
    return ast;
  }

  private static final class StrictJsonReader {
    private final String input;
    private final int length;
    private int pos;
    private int remainingNodes;

    private StrictJsonReader(final String input, final int maxNodes) {
      this.input = input;
      this.length = input.length();
      this.remainingNodes = maxNodes;
    }

    private PolicyAst readAstRoot() {
      skipWhitespace();
      return readNode(0);
    }

    private void expectEnd() {
      skipWhitespace();
      if (pos < length) {
        throw new PolicyAstParseException("Unexpected trailing content at position " + pos);
      }
    }

    private PolicyAst readNode(final int depth) {
      if (depth > MAX_DEPTH) {
        throw new PolicyAstParseException("Policy AST exceeds maximum depth of " + MAX_DEPTH);
      }
      if (remainingNodes <= 0) {
        throw new PolicyAstParseException("Policy AST exceeds maximum node count of " + MAX_NODES);
      }
      remainingNodes--;
      skipWhitespace();
      expectChar('{');
      final Map<String, Object> fields = new HashMap<>();
      skipWhitespace();
      if (peek() != '}') {
        boolean more = true;
        while (more) {
          skipWhitespace();
          final String key = readString();
          if (fields.containsKey(key)) {
            throw new PolicyAstParseException("Duplicate JSON field '" + key + "'");
          }
          skipWhitespace();
          expectChar(':');
          skipWhitespace();
          final Object value = readFieldValue(key, depth);
          fields.put(key, value);
          skipWhitespace();
          if (peek() == ',') {
            pos++;
          } else {
            more = false;
          }
        }
      }
      expectChar('}');
      return toPolicyAst(fields);
    }

    private Object readFieldValue(final String key, final int depth) {
      return switch (key) {
        case OP_FIELD, FAMILY_FIELD, VALUE_FIELD, MEMBERS_FIELD -> readString();
        case TEAMS_FIELD -> readStringArray();
        case CHILD_FIELD -> readNode(depth + 1);
        case CHILDREN_FIELD -> readNodeArray(depth + 1);
        default -> throw new PolicyAstParseException("Unknown Policy AST field '" + key + "'");
      };
    }

    private List<PolicyAst> readNodeArray(final int childDepth) {
      expectChar('[');
      final List<PolicyAst> children = new ArrayList<>();
      skipWhitespace();
      if (peek() != ']') {
        boolean more = true;
        while (more) {
          children.add(readNode(childDepth));
          skipWhitespace();
          if (peek() == ',') {
            pos++;
          } else {
            more = false;
          }
        }
      }
      expectChar(']');
      return children;
    }

    private List<String> readStringArray() {
      expectChar('[');
      final List<String> values = new ArrayList<>();
      skipWhitespace();
      if (peek() != ']') {
        boolean more = true;
        while (more) {
          skipWhitespace();
          values.add(readString());
          skipWhitespace();
          if (peek() == ',') {
            pos++;
          } else {
            more = false;
          }
        }
      }
      expectChar(']');
      return values;
    }

    @SuppressWarnings("unchecked")
    private static PolicyAst toPolicyAst(final Map<String, Object> fields) {
      final String op = requireString(fields, OP_FIELD);
      return switch (op) {
        case "TRUE" -> {
          requireExactFields(fields, BOOLEAN_FIELDS, op);
          yield PolicyAst.TRUE;
        }
        case "FALSE" -> {
          requireExactFields(fields, BOOLEAN_FIELDS, op);
          yield PolicyAst.FALSE;
        }
        case "AND" -> {
          requireExactFields(fields, COMPOSITE_FIELDS, op);
          yield new PolicyAst.And(requireChildren((List<PolicyAst>) fields.get(CHILDREN_FIELD)));
        }
        case "OR" -> {
          requireExactFields(fields, COMPOSITE_FIELDS, op);
          yield new PolicyAst.Or(requireChildren((List<PolicyAst>) fields.get(CHILDREN_FIELD)));
        }
        case "NOT" -> {
          requireExactFields(fields, NOT_FIELDS, op);
          yield new PolicyAst.Not((PolicyAst) fields.get(CHILD_FIELD));
        }
        case "ATTR" -> {
          requireExactFields(fields, ATTR_FIELDS, op);
          final String family = requireNonBlankString(fields, FAMILY_FIELD);
          if (!ATTRIBUTE_FAMILIES.contains(family)) {
            throw new PolicyAstParseException("Unsupported Policy AST attribute family: " + family);
          }
          final String value = requireString(fields, VALUE_FIELD);
          yield new PolicyAst.Attr(family, value);
        }
        case "OWNER_IN_TEAM" -> {
          requireExactFields(fields, OWNER_IN_TEAM_FIELDS, op);
          yield new PolicyAst.OwnerInTeam(
              requireTeams(fields.get(TEAMS_FIELD)), requireMemberDigest(fields));
        }
        default -> throw new PolicyAstParseException("Unsupported Policy AST operator: " + op);
      };
    }

    private static void requireExactFields(
        final Map<String, Object> fields, final Set<String> allowed, final String op) {
      if (!fields.keySet().equals(allowed)) {
        throw new PolicyAstParseException(
            "Policy AST operator '" + op + "' requires exact fields " + allowed);
      }
    }

    @SuppressWarnings("unchecked")
    private static List<String> requireTeams(final Object value) {
      if (!(value instanceof List<?> teams) || teams.isEmpty() || teams.size() > MAX_OWNER_TEAMS) {
        throw new PolicyAstParseException(
            "OWNER_IN_TEAM requires between 1 and " + MAX_OWNER_TEAMS + " teams");
      }
      final List<String> names = (List<String>) teams;
      if (names.stream().anyMatch(String::isBlank) || new HashSet<>(names).size() != names.size()) {
        throw new PolicyAstParseException("OWNER_IN_TEAM teams must be distinct and non-blank");
      }
      return names;
    }

    private static String requireMemberDigest(final Map<String, Object> fields) {
      final String digest = requireString(fields, MEMBERS_FIELD);
      if (!MEMBER_DIGEST.matcher(digest).matches()) {
        throw new PolicyAstParseException(
            "OWNER_IN_TEAM members must be a lowercase hex SHA-256 digest");
      }
      return digest;
    }

    private static List<PolicyAst> requireChildren(final List<PolicyAst> children) {
      if (children == null || children.isEmpty()) {
        throw new PolicyAstParseException(
            "Policy AST composite operator requires at least one child");
      }
      return children;
    }

    private static String requireString(final Map<String, Object> fields, final String key) {
      final Object value = fields.get(key);
      if (!(value instanceof String text)) {
        throw new PolicyAstParseException(
            "Policy AST node is missing required string field '" + key + "'");
      }
      return text;
    }

    private static String requireNonBlankString(
        final Map<String, Object> fields, final String key) {
      final String text = requireString(fields, key);
      if (text.isBlank()) {
        throw new PolicyAstParseException("Policy AST field '" + key + "' must not be blank");
      }
      return text;
    }

    private String readString() {
      expectChar('"');
      final StringBuilder out = new StringBuilder();
      boolean terminated = false;
      while (pos < length && !terminated) {
        final char ch = input.charAt(pos++);
        if (ch == '"') {
          terminated = true;
        } else if (ch == '\\') {
          out.append(readEscape());
        } else if (ch < 0x20) {
          throw new PolicyAstParseException("Unescaped control character in JSON string");
        } else {
          out.append(ch);
        }
      }
      if (!terminated) {
        throw new PolicyAstParseException("Unterminated JSON string");
      }
      return out.toString();
    }

    private char readEscape() {
      if (pos >= length) {
        throw new PolicyAstParseException("Truncated escape sequence in JSON string");
      }
      final char esc = input.charAt(pos++);
      return switch (esc) {
        case '"', '\\', '/' -> esc;
        case 'b' -> '\b';
        case 'f' -> '\f';
        case 'n' -> '\n';
        case 'r' -> '\r';
        case 't' -> '\t';
        case 'u' -> readUnicodeEscape();
        default -> throw new PolicyAstParseException("Invalid JSON escape '\\" + esc + "'");
      };
    }

    private char readUnicodeEscape() {
      if (pos + 4 > length) {
        throw new PolicyAstParseException("Truncated \\uXXXX escape in JSON string");
      }
      int code = 0;
      for (int i = 0; i < 4; i++) {
        final char hex = input.charAt(pos++);
        // JSON allows only ASCII hex digits; Character.digit also accepts fullwidth and other
        // Unicode digits.
        final int digit = hex < 0x80 ? Character.digit(hex, 16) : -1;
        if (digit < 0) {
          throw new PolicyAstParseException("Invalid hex digit in \\uXXXX escape");
        }
        code = (code << 4) | digit;
      }
      return (char) code;
    }

    private void expectChar(final char expected) {
      if (pos >= length || input.charAt(pos) != expected) {
        throw new PolicyAstParseException(
            "Expected '" + expected + "' at position " + pos);
      }
      pos++;
    }

    private char peek() {
      return pos < length ? input.charAt(pos) : '\0';
    }

    private void skipWhitespace() {
      while (pos < length) {
        final char ch = input.charAt(pos);
        if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') {
          pos++;
        } else {
          break;
        }
      }
    }
  }

  public static final class PolicyAstParseException extends RuntimeException {
    public PolicyAstParseException(final String message) {
      super(message);
    }

    public PolicyAstParseException(final String message, final Throwable cause) {
      super(message, cause);
    }
  }
}

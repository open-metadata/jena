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
import java.util.List;
import org.apache.jena.atlas.json.JSON;
import org.apache.jena.atlas.json.JsonArray;
import org.apache.jena.atlas.json.JsonObject;
import org.apache.jena.atlas.json.JsonValue;

/**
 * Strict, bounded parser for the canonical JSON Policy AST sent in {@code X-OpenMetadata-Policy-Ast}.
 * Uses Jena's built-in JSON parser so the extension carries zero external runtime dependencies.
 */
public final class PolicyAstParser {
  public static final int MAX_HEADER_BYTES = 128 * 1024;
  static final int MAX_DEPTH = 64;
  static final int MAX_NODES = 4096;

  private static final String OP_FIELD = "op";
  private static final String CHILDREN_FIELD = "children";
  private static final String CHILD_FIELD = "child";
  private static final String FAMILY_FIELD = "family";
  private static final String VALUE_FIELD = "value";

  private PolicyAstParser() {}

  public static PolicyAst parse(final String json) {
    if (json == null || json.isBlank()) {
      throw new PolicyAstParseException("Policy AST header must not be blank");
    }
    if (json.getBytes(StandardCharsets.UTF_8).length > MAX_HEADER_BYTES) {
      throw new PolicyAstParseException(
          "Policy AST header exceeds maximum size of " + MAX_HEADER_BYTES + " bytes");
    }
    final JsonValue root;
    try {
      root = JSON.parseAny(json);
    } catch (RuntimeException exception) {
      throw new PolicyAstParseException("Malformed Policy AST JSON", exception);
    }
    final NodeBudget budget = new NodeBudget(MAX_NODES);
    return parseNode(root, 0, budget);
  }

  private static PolicyAst parseNode(
      final JsonValue value, final int depth, final NodeBudget budget) {
    if (depth > MAX_DEPTH) {
      throw new PolicyAstParseException("Policy AST exceeds maximum depth of " + MAX_DEPTH);
    }
    budget.consume();
    if (value == null || !value.isObject()) {
      throw new PolicyAstParseException("Policy AST node must be a JSON object");
    }
    final JsonObject object = value.getAsObject();
    final String op = requireString(object, OP_FIELD);
    return switch (op) {
      case "TRUE" -> PolicyAst.TRUE;
      case "FALSE" -> PolicyAst.FALSE;
      case "AND" -> new PolicyAst.And(parseChildren(object, depth, budget));
      case "OR" -> new PolicyAst.Or(parseChildren(object, depth, budget));
      case "NOT" -> new PolicyAst.Not(parseNode(requireField(object, CHILD_FIELD), depth + 1, budget));
      case "ATTR" -> new PolicyAst.Attr(
          requireNonBlankString(object, FAMILY_FIELD), requireString(object, VALUE_FIELD));
      default -> throw new PolicyAstParseException("Unsupported Policy AST operator: " + op);
    };
  }

  private static List<PolicyAst> parseChildren(
      final JsonObject object, final int depth, final NodeBudget budget) {
    final JsonValue field = requireField(object, CHILDREN_FIELD);
    if (!field.isArray()) {
      throw new PolicyAstParseException("Policy AST '" + CHILDREN_FIELD + "' must be a JSON array");
    }
    final JsonArray array = field.getAsArray();
    if (array.isEmpty()) {
      throw new PolicyAstParseException("Policy AST composite operator requires at least one child");
    }
    final List<PolicyAst> children = new ArrayList<>(array.size());
    for (int index = 0; index < array.size(); index++) {
      children.add(parseNode(array.get(index), depth + 1, budget));
    }
    return children;
  }

  private static JsonValue requireField(final JsonObject object, final String fieldName) {
    final JsonValue field = object.get(fieldName);
    if (field == null) {
      throw new PolicyAstParseException("Policy AST node is missing required field '" + fieldName + "'");
    }
    return field;
  }

  private static String requireString(final JsonObject object, final String fieldName) {
    final JsonValue field = requireField(object, fieldName);
    if (!field.isString()) {
      throw new PolicyAstParseException("Policy AST field '" + fieldName + "' must be a string");
    }
    return field.getAsString().value();
  }

  private static String requireNonBlankString(final JsonObject object, final String fieldName) {
    final String text = requireString(object, fieldName);
    if (text.isBlank()) {
      throw new PolicyAstParseException("Policy AST field '" + fieldName + "' must not be blank");
    }
    return text;
  }

  private static final class NodeBudget {
    private int remaining;

    private NodeBudget(final int maxNodes) {
      this.remaining = maxNodes;
    }

    private void consume() {
      if (remaining <= 0) {
        throw new PolicyAstParseException("Policy AST exceeds maximum node count of " + MAX_NODES);
      }
      remaining--;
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

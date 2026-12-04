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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.openmetadata.fuseki.auth.PolicyAstParser.PolicyAstParseException;

class PolicyAstParserTest {
  @Test
  void parsesAllCanonicalOperatorsAndNestedTree() {
    final String json =
        """
        {
          "op": "AND",
          "children": [
            {
              "op": "OR",
              "children": [
                {"op": "ATTR", "family": "domainTree", "value": "Engineering"},
                {"op": "TRUE"}
              ]
            },
            {
              "op": "NOT",
              "child": {"op": "ATTR", "family": "tag", "value": "PII.Sensitive"}
            }
          ]
        }
        """;

    final PolicyAst parsed = PolicyAstParser.parse(json);
    final PolicyAst expected =
        new PolicyAst.And(
            List.of(
                new PolicyAst.Or(
                    List.of(new PolicyAst.Attr("domainTree", "Engineering"), PolicyAst.TRUE)),
                new PolicyAst.Not(new PolicyAst.Attr("tag", "PII.Sensitive"))));
    assertEquals(expected, parsed);
    assertEquals(PolicyAst.FALSE, PolicyAstParser.parse("{\"op\":\"FALSE\"}"));
  }

  @Test
  void rejectsMalformedAndUnknownOperatorsFailClosed() {
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse(null));
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse("   "));
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse("not-json"));
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse("[]"));
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse("{}"));
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse("{\"op\":123}"));
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse("{\"op\":\"XOR\"}"));
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("{\"op\":\"AND\",\"children\":[]}"));
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("{\"op\":\"OR\",\"children\":[]}"));
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse("{\"op\":\"NOT\"}"));
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("{\"op\":\"ATTR\",\"family\":\"\",\"value\":\"x\"}"));
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("{\"op\":\"ATTR\",\"family\":\"tag\"}"));
    // Strict RFC-8259 JSON: reject single quotes, unquoted keys, trailing commas, comments,
    // duplicate keys, unknown fields, and trailing tokens
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse("{op:'TRUE'}"));
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse("{'op':'TRUE'}"));
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("{\"op\":\"FALSE\",\"op\":\"TRUE\"}"));
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("{\"op\":\"TRUE\",\"extra\":\"x\"}"));
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("{\"op\":\"TRUE\",}"));
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("{\"op\":\"TRUE\"} {\"op\":\"FALSE\"}"));
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("/* comment */ {\"op\":\"TRUE\"}"));

    // Valid JSON unicode escapes decode cleanly
    assertEquals(
        new PolicyAst.Attr("domainTree", "工程"),
        PolicyAstParser.parse("{\"op\":\"ATTR\",\"family\":\"domainTree\",\"value\":\"\\u5de5\\u7a0b\"}"));
  }

  @Test
  void acceptsOnlyAsciiHexDigitsInUnicodeEscapes() {
    assertEquals(PolicyAst.TRUE, PolicyAstParser.parse("{\"op\":\"\\u0054RUE\"}"));
    // Fullwidth digits (U+FF10..) are digits to Character.digit but not JSON hex digits.
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("{\"op\":\"\\u\uFF10\uFF10\uFF15\uFF14RUE\"}"));
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse("{\"op\":\"\\u\u0660\u0660\u0665\u0664RUE\"}"));
  }

  @Test
  void rejectsExcessiveDepthNodeCountAndHeaderSize() {
    final StringBuilder deep = new StringBuilder();
    for (int i = 0; i < PolicyAstParser.MAX_DEPTH + 2; i++) {
      deep.append("{\"op\":\"NOT\",\"child\":");
    }
    deep.append("{\"op\":\"TRUE\"}");
    for (int i = 0; i < PolicyAstParser.MAX_DEPTH + 2; i++) {
      deep.append('}');
    }
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse(deep.toString()));

    final StringBuilder wide = new StringBuilder("{\"op\":\"OR\",\"children\":[");
    for (int i = 0; i < PolicyAstParser.MAX_NODES + 2; i++) {
      if (i > 0) {
        wide.append(',');
      }
      wide.append("{\"op\":\"TRUE\"}");
    }
    wide.append("]}");
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse(wide.toString()));

    final String oversized =
        "{\"op\":\"ATTR\",\"family\":\"tag\",\"value\":\""
            + "a".repeat(PolicyAstParser.MAX_HEADER_BYTES + 1)
            + "\"}";
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse(oversized));
  }
}

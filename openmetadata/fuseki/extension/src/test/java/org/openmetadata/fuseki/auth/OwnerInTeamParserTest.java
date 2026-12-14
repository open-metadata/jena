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
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openmetadata.fuseki.auth.PolicyAstParser.PolicyAstParseException;

class OwnerInTeamParserTest {
  private static final String TEAM_A = "11111111-1111-1111-1111-111111111111";
  private static final String TEAM_B = "22222222-2222-2222-2222-222222222222";
  private static final String DIGEST =
      "7a70c782c5d30f61a8f57b905eaa11c41ec8ffeafaa3a0e99c4fca60044a28d4";

  @Test
  void parsesTheLeafWithItsTeamsAndMemberDigest() {
    final String json =
        "{\"op\":\"NOT\",\"child\":{\"op\":\"OWNER_IN_TEAM\",\"teams\":[\""
            + TEAM_A
            + "\",\""
            + TEAM_B
            + "\"],\"members\":\""
            + DIGEST
            + "\"}}";

    assertEquals(
        new PolicyAst.Not(new PolicyAst.OwnerInTeam(List.of(TEAM_A, TEAM_B), DIGEST)),
        PolicyAstParser.parse(json));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"op\":\"OWNER_IN_TEAM\",\"members\":\"" + DIGEST + "\"}",
        "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[\"" + TEAM_A + "\"]}",
        "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[],\"members\":\"" + DIGEST + "\"}",
        "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[\"\"],\"members\":\"" + DIGEST + "\"}",
        "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[\" \"],\"members\":\"" + DIGEST + "\"}",
        "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[{\"op\":\"TRUE\"}],\"members\":\"" + DIGEST + "\"}",
        "{\"op\":\"OWNER_IN_TEAM\",\"teams\":\"" + TEAM_A + "\",\"members\":\"" + DIGEST + "\"}",
        "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[\""
            + TEAM_A
            + "\",\""
            + TEAM_A
            + "\"],\"members\":\""
            + DIGEST
            + "\"}",
        "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[\"" + TEAM_A + "\"],\"members\":\"abc\"}",
        "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[\""
            + TEAM_A
            + "\"],\"members\":\""
            + "7A70C782C5D30F61A8F57B905EAA11C41EC8FFEAFAA3A0E99C4FCA60044A28D4"
            + "\"}",
        "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[\""
            + TEAM_A
            + "\"],\"members\":\""
            + DIGEST
            + "\",\"family\":\"owner\"}",
        "{\"op\":\"ATTR\",\"family\":\"owner\",\"value\":\"x\",\"teams\":[\"" + TEAM_A + "\"]}",
        "{\"op\":\"TRUE\",\"members\":\"" + DIGEST + "\"}"
      })
  void rejectsMalformedLeavesFailClosed(final String json) {
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse(json));
  }

  @Test
  void boundsTheTeamsOfOneLeaf() {
    assertEquals(
        PolicyAstParser.MAX_OWNER_TEAMS,
        ((PolicyAst.OwnerInTeam)
                PolicyAstParser.parse(leafWithTeams(PolicyAstParser.MAX_OWNER_TEAMS)))
            .teams()
            .size());
    assertThrows(
        PolicyAstParseException.class,
        () -> PolicyAstParser.parse(leafWithTeams(PolicyAstParser.MAX_OWNER_TEAMS + 1)));
  }

  /** A leaf is one node however many teams it names, so member counts never reach the cap. */
  @Test
  void countsAsOneNodeTowardTheNodeCap() {
    final String trues =
        IntStream.range(0, PolicyAstParser.MAX_NODES - 2)
            .mapToObj(ignored -> "{\"op\":\"TRUE\"}")
            .collect(Collectors.joining(","));
    final String atTheCap =
        "{\"op\":\"OR\",\"children\":[" + trues + "," + leafWithTeams(500) + "]}";
    assertEquals(
        PolicyAstParser.MAX_NODES - 1,
        ((PolicyAst.Or) PolicyAstParser.parse(atTheCap)).children().size());
    final String overTheCap =
        "{\"op\":\"OR\",\"children\":[" + trues + ",{\"op\":\"TRUE\"}," + leafWithTeams(1) + "]}";
    assertThrows(PolicyAstParseException.class, () -> PolicyAstParser.parse(overTheCap));
  }

  private static String leafWithTeams(final int count) {
    final String teams =
        IntStream.range(0, count)
            .mapToObj(index -> "\"%08x-0000-0000-0000-000000000000\"".formatted(index))
            .collect(Collectors.joining(","));
    return "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[" + teams + "],\"members\":\"" + DIGEST + "\"}";
  }
}

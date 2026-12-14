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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code OWNER_IN_TEAM} selects what OpenMetadata's listed form ({@code OR} of {@code owner} over
 * the teams and their live members) selects, using the graph's members only when they digest to
 * the members OpenMetadata read from its database.
 */
class OwnerInTeamIndexTest {
  private static final String BASE = "https://open-metadata.org/";
  private static final String OM = "https://open-metadata.org/ontology/";
  private static final Node GRAPH = NodeFactory.createURI(BASE + "graph/knowledge");

  private static final String TEAM = id(0xA, 1);
  private static final String SUB_TEAM = id(0xA, 2);
  private static final String OTHER_TEAM = id(0xA, 3);
  private static final String VIA_MEMBER_OF = id(0xB, 1);
  private static final String VIA_HAS_MEMBER = id(0xB, 2);
  private static final String VIA_HAS = id(0xB, 3);
  private static final String OUTSIDER = id(0xB, 4);
  private static final List<String> MEMBERS = List.of(VIA_MEMBER_OF, VIA_HAS_MEMBER, VIA_HAS);
  private static final List<String> TEAMS = List.of(TEAM, SUB_TEAM);

  private DatasetGraph dataset;

  @BeforeEach
  void loadTeamsMembersAndAssets() {
    dataset = DatasetGraphFactory.createTxnMem();
    add(user(VIA_MEMBER_OF), "memberOf", team(TEAM));
    add(team(TEAM), "hasMember", user(VIA_HAS_MEMBER));
    add(team(SUB_TEAM), "has", user(VIA_HAS));
    add(user(OUTSIDER), "memberOf", team(OTHER_TEAM));
    // Roles and policies carry om:memberOf for the teams they serve; they are not members.
    add(BASE + "entity/role/" + id(0xC, 1), "memberOf", team(TEAM));
    add(BASE + "entity/policy/" + id(0xC, 2), "memberOf", team(TEAM));
    ownedTable(1, team(TEAM));
    ownedTable(2, team(SUB_TEAM));
    ownedTable(3, user(VIA_MEMBER_OF));
    ownedTable(4, user(VIA_HAS));
    ownedTable(5, user(OUTSIDER));
    ownedTable(6, team(OTHER_TEAM));
    dataset.add(GRAPH, uri(table(7)), uri(OM + "name"), NodeFactory.createLiteralString("free"));
  }

  @Test
  void matchingDigestSelectsTeamMemberAndSubTeamOwnedRowsAndTheMembers() {
    final AuthIndex.AuthDecision decision = index().evaluate(leaf(MEMBERS));

    for (final int owned : List.of(1, 2, 3, 4)) {
      assertTrue(decision.allowsUri(table(owned)), "table " + owned);
    }
    for (final String member : MEMBERS) {
      assertTrue(decision.allowsUri(user(member)), member);
    }
    for (final int other : List.of(5, 6, 7)) {
      assertFalse(decision.allowsUri(table(other)), "table " + other);
    }
    assertFalse(decision.allowsUri(user(OUTSIDER)));
    assertFalse(decision.isInexact());
  }

  @Test
  void matchingDigestUnderNotHidesExactlyTheTeamsRows() {
    final AuthIndex.AuthDecision decision = index().evaluate(new PolicyAst.Not(leaf(MEMBERS)));

    for (final int owned : List.of(1, 2, 3, 4)) {
      assertFalse(decision.allowsUri(table(owned)), "table " + owned);
    }
    for (final int other : List.of(5, 6, 7)) {
      assertTrue(decision.allowsUri(table(other)), "table " + other);
    }
    assertFalse(decision.isInexact());
  }

  @Test
  void staleDigestSelectsOnlyTeamOwnedRows() {
    final AuthIndex.AuthDecision decision =
        index().evaluate(leaf(List.of(VIA_MEMBER_OF, VIA_HAS_MEMBER)));

    assertTrue(decision.allowsUri(table(1)));
    assertTrue(decision.allowsUri(table(2)));
    assertFalse(decision.allowsUri(table(3)));
    assertFalse(decision.allowsUri(table(4)));
    assertFalse(decision.allowsUri(user(VIA_MEMBER_OF)));
    assertTrue(decision.isInexact());
  }

  /** Under a NOT the leaf counts as "has any owner", so only unowned rows survive. */
  @Test
  void staleDigestUnderNotKeepsOnlyUnownedRows() {
    final AuthIndex.AuthDecision decision =
        index().evaluate(new PolicyAst.Not(leaf(List.of(VIA_MEMBER_OF))));

    assertTrue(decision.allowsUri(table(7)));
    for (final int owned : List.of(1, 2, 3, 4, 5, 6)) {
      assertFalse(decision.allowsUri(table(owned)), "table " + owned);
    }
    assertFalse(decision.allowsUri(user(OUTSIDER)));
    assertTrue(decision.isInexact());
  }

  /**
   * A user removed from the team in the database whose {@code om:memberOf} is still in the graph:
   * the digests differ, and neither an allow ({@code matchTeam()}) nor a deny of {@code
   * !matchTeam()} lets the former member's rows through.
   */
  @Test
  void aMemberRemovedInTheDatabaseButStillInTheGraphFailsClosed() {
    final String formerMember = id(0xB, 9);
    add(user(formerMember), "memberOf", team(TEAM));
    ownedTable(8, user(formerMember));
    final AuthIndex index = index();

    final AuthIndex.AuthDecision allow = index.evaluate(leaf(MEMBERS));
    final AuthIndex.AuthDecision teamOnly =
        index.evaluate(new PolicyAst.Not(new PolicyAst.Not(leaf(MEMBERS))));

    for (final AuthIndex.AuthDecision decision : List.of(allow, teamOnly)) {
      assertFalse(decision.allowsUri(table(8)));
      assertFalse(decision.allowsUri(table(3)));
      assertTrue(decision.allowsUri(table(1)));
      assertTrue(decision.isInexact());
    }
  }

  @Test
  void inexactnessReachesTheDecisionThroughCompositeNodes() {
    final PolicyAst stale = leaf(List.of(VIA_HAS));
    final AuthIndex index = index();

    assertTrue(
        index
            .evaluate(new PolicyAst.Or(List.of(new PolicyAst.Attr("type", "table"), stale)))
            .isInexact());
    assertFalse(index.evaluate(new PolicyAst.Attr("type", "table")).isInexact());
  }

  /** Teams below, at and above the listed form's 1,680 (128 KiB) and 2,000 (cap) members. */
  @ParameterizedTest
  @ValueSource(ints = {1_679, 1_680, 2_000, 2_001, 5_000})
  void equalsTheListedFormAtEverySize(final int size) {
    dataset = DatasetGraphFactory.createTxnMem();
    final String bigTeam = id(0xD, size);
    final List<String> members = new ArrayList<>();
    IntStream.range(0, size)
        .forEach(
            index -> {
              final String member = "%08x-1111-1111-1111-%012x".formatted(size, index);
              members.add(member);
              add(user(member), "memberOf", team(bigTeam));
              ownedTable(index, user(member));
            });
    ownedTable(size, team(bigTeam));
    ownedTable(size + 1, user(OUTSIDER));
    final AuthIndex index = index();

    final List<PolicyAst> listed = new ArrayList<>();
    listed.add(new PolicyAst.Attr("owner", bigTeam));
    members.forEach(member -> listed.add(new PolicyAst.Attr("owner", member)));
    final PolicyAst byTeam =
        new PolicyAst.OwnerInTeam(List.of(bigTeam), MembershipDigest.of(members));

    assertEquals(index.evaluateBitSet(new PolicyAst.Or(listed)), index.evaluateBitSet(byTeam));
    assertEquals(size * 2 + 1, index.evaluate(byTeam).allowedEntityCount());
  }

  @Test
  void boundsTheExpansionCache() {
    final AuthIndex index = index();
    IntStream.range(0, AuthIndex.MAX_TEAM_EXPANSIONS + 50)
        .forEach(
            team ->
                index.evaluate(
                    new PolicyAst.OwnerInTeam(
                        List.of(id(0xE, team)), MembershipDigest.of(List.of()))));

    assertEquals(AuthIndex.MAX_TEAM_EXPANSIONS, index.teamExpansionCount());
    assertEquals(0, index().teamExpansionCount());
  }

  @Test
  void teamOrderDoesNotChangeTheResultOrTheCacheEntry() {
    final AuthIndex index = index();
    final String digest = MembershipDigest.of(MEMBERS);

    assertEquals(
        index.evaluateBitSet(new PolicyAst.OwnerInTeam(List.of(TEAM, SUB_TEAM), digest)),
        index.evaluateBitSet(new PolicyAst.OwnerInTeam(List.of(SUB_TEAM, TEAM), digest)));
    assertEquals(1, index.teamExpansionCount());
  }

  private AuthIndex index() {
    return AuthIndex.build(dataset, null);
  }

  private static PolicyAst leaf(final List<String> databaseMembers) {
    return new PolicyAst.OwnerInTeam(TEAMS, MembershipDigest.of(databaseMembers));
  }

  private void ownedTable(final int number, final String owner) {
    add(table(number), "hasOwner", owner);
  }

  private void add(final String subject, final String predicate, final String object) {
    dataset.add(GRAPH, uri(subject), uri(OM + predicate), uri(object));
  }

  private static Node uri(final String value) {
    return NodeFactory.createURI(value);
  }

  private static String table(final int number) {
    return BASE + "entity/table/" + "%08x-7777-7777-7777-777777777777".formatted(number);
  }

  private static String user(final String id) {
    return BASE + "entity/user/" + id;
  }

  private static String team(final String id) {
    return BASE + "entity/team/" + id;
  }

  private static String id(final int prefix, final int number) {
    return "%08x-0000-0000-0000-%012x".formatted(prefix, number);
  }
}

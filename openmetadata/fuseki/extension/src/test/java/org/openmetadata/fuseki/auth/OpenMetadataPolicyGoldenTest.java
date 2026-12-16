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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.jena.atlas.json.JSON;
import org.apache.jena.atlas.json.JsonObject;
import org.apache.jena.atlas.json.JsonValue;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.Test;

/**
 * Policy AST headers that OpenMetadata rendered from compiled policies ({@code
 * FusekiPolicyAstGoldenTest} in open-metadata/OpenMetadata writes the same file). Each is parsed
 * and evaluated over a graph whose members match OpenMetadata's digest, and over one that still
 * holds a member the database removed; the stale graph may only narrow the result.
 */
class OpenMetadataPolicyGoldenTest {
  private static final String BASE = "https://open-metadata.org/";
  private static final String OM = BASE + "ontology/";
  private static final Node GRAPH = NodeFactory.createURI(BASE + "graph/knowledge");
  private static final String GOLDEN = "/openmetadata-policy-ast/owner-in-team-v2.json";
  private static final String FORMER_MEMBER = "00000000-0000-0000-0000-0000000000f1";
  private static final String OUTSIDER = "00000000-0000-0000-0000-0000000000e1";
  private static final String PII = BASE + "entity/tag/00000000-0000-0000-0000-00000000d001";

  /** Tables by name: owned by the team, a member, a sub-team member, and so on. */
  private static final Map<String, String> TABLE_OWNERS = tableOwners();

  @Test
  void everyRenderedPolicyParsesAndSelectsWhatOpenMetadataExpects() throws IOException {
    final JsonObject golden = golden();
    final Map<String, Set<String>> expected =
        Map.of(
            "allowMatchTeam", Set.of("team", "member", "subMember", "taggedMember"),
            "denyMatchTeam", Set.of("outsider", "unowned", "risk", "riskMember", "former"),
            "denyNotMatchTeam", Set.of("team", "member", "subMember", "taggedMember"),
            "denyMatchTeamAndTag", allBut("taggedMember"),
            "allowMatchTeamWithOwningTeamDeny",
                Set.of("team", "member", "subMember", "taggedMember"));

    final Map<String, Set<String>> selected = evaluate(golden, false);

    assertEquals(expected, selected);
  }

  @Test
  void aStaleGraphOnlyNarrowsEveryRenderedPolicy() throws IOException {
    final JsonObject golden = golden();
    final Map<String, Set<String>> expected =
        Map.of(
            "allowMatchTeam", Set.of("team"),
            "denyMatchTeam", Set.of("unowned"),
            "denyNotMatchTeam", Set.of("team"),
            "denyMatchTeamAndTag", allBut("taggedMember"),
            "allowMatchTeamWithOwningTeamDeny", Set.of("team"));

    final Map<String, Set<String>> selected = evaluate(golden, true);

    assertEquals(expected, selected);
  }

  private static Map<String, Set<String>> evaluate(final JsonObject golden, final boolean stale) {
    final AuthIndex index = AuthIndex.build(dataset(golden, stale), null);
    final Map<String, Set<String>> selected = new LinkedHashMap<>();
    for (final JsonValue entry : golden.get("cases").getAsArray()) {
      final JsonObject policy = entry.getAsObject();
      final AuthIndex.AuthDecision decision =
          index.evaluate(PolicyAstParser.parse(JSON.toStringFlat(policy.get("ast"))));
      final Set<String> tables = new TreeSet<>();
      TABLE_OWNERS.keySet().stream()
          .filter(table -> decision.allowsUri(table(table)))
          .forEach(tables::add);
      selected.put(policy.get("name").getAsString().value(), tables);
    }
    return selected;
  }

  private static DatasetGraph dataset(final JsonObject golden, final boolean stale) {
    final DatasetGraph dataset = DatasetGraphFactory.createTxnMem();
    final JsonObject teams = golden.get("teams").getAsObject();
    final List<String> department = strings(teams.get("team").getAsObject().get("teams"));
    final List<String> members = strings(teams.get("team").getAsObject().get("members"));
    final List<String> risk = strings(teams.get("risk").getAsObject().get("teams"));
    final List<String> riskMembers = strings(teams.get("risk").getAsObject().get("members"));
    add(dataset, team(department.getFirst()), "has", user(members.get(0)));
    add(dataset, team(department.getFirst()), "has", user(members.get(1)));
    add(dataset, team(department.getLast()), "has", user(members.get(2)));
    add(dataset, team(risk.getFirst()), "has", user(riskMembers.getFirst()));
    if (stale) {
      add(dataset, team(department.getFirst()), "has", user(FORMER_MEMBER));
    }
    final Map<String, String> owners =
        Map.of(
            "team", team(department.getFirst()),
            "member", user(members.get(0)),
            "subMember", user(members.get(2)),
            "taggedMember", user(members.get(1)),
            "outsider", user(OUTSIDER),
            "risk", team(risk.getFirst()),
            "riskMember", user(riskMembers.getFirst()),
            "former", user(FORMER_MEMBER));
    owners.forEach((table, owner) -> add(dataset, table(table), "hasOwner", owner));
    dataset.add(
        GRAPH,
        NodeFactory.createURI(table("unowned")),
        NodeFactory.createURI(OM + "name"),
        NodeFactory.createLiteralString("unowned"));
    add(dataset, table("taggedMember"), "hasTag", PII);
    dataset.add(
        GRAPH,
        NodeFactory.createURI(PII),
        NodeFactory.createURI(OM + "tagFQN"),
        NodeFactory.createLiteralString("PII.Sensitive"));
    return dataset;
  }

  private static Map<String, String> tableOwners() {
    final Map<String, String> tables = new LinkedHashMap<>();
    List.of(
            "team",
            "member",
            "subMember",
            "taggedMember",
            "outsider",
            "unowned",
            "risk",
            "riskMember",
            "former")
        .forEach(name -> tables.put(name, name));
    return tables;
  }

  private static Set<String> allBut(final String excluded) {
    final Set<String> tables = new TreeSet<>(TABLE_OWNERS.keySet());
    tables.remove(excluded);
    return tables;
  }

  private static JsonObject golden() throws IOException {
    try (InputStream in = OpenMetadataPolicyGoldenTest.class.getResourceAsStream(GOLDEN)) {
      return JSON.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static List<String> strings(final JsonValue array) {
    return array.getAsArray().stream().map(value -> value.getAsString().value()).toList();
  }

  private static void add(
      final DatasetGraph dataset, final String subject, final String predicate, final String object) {
    dataset.add(
        GRAPH,
        NodeFactory.createURI(subject),
        NodeFactory.createURI(OM + predicate),
        NodeFactory.createURI(object));
  }

  private static String table(final String name) {
    return BASE
        + "entity/table/00000000-0000-0000-0000-"
        + "%012x".formatted(Math.abs(name.hashCode()) % 0xFFFFFFFFFFFFL);
  }

  private static String user(final String id) {
    return BASE + "entity/user/" + id;
  }

  private static String team(final String id) {
    return BASE + "entity/team/" + id;
  }
}

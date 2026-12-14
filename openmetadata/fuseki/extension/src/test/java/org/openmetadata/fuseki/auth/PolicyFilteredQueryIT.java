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

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.jena.atlas.json.JSON;
import org.apache.jena.atlas.json.JsonArray;
import org.apache.jena.atlas.json.JsonObject;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.main.sys.FusekiModules;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.DatasetFactory;
import org.apache.jena.riot.WebContent;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.tdb2.DatabaseMgr;
import org.apache.jena.tdb2.TDB2;
import org.apache.jena.tdb2.TDB2Factory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openmetadata.fuseki.BoundedGraphStore;
import org.openmetadata.fuseki.OpenMetadataFusekiModule;

class PolicyFilteredQueryIT {
  private static final String BASE = "https://open-metadata.org/";
  private static final String OM = "https://open-metadata.org/ontology/";
  private static final String PROV = "http://www.w3.org/ns/prov#";
  private static final String GRAPH = BASE + "graph/knowledge";

  private static final String TABLE_PUBLIC =
      BASE + "entity/table/00000000-0000-0000-0000-000000000001";
  private static final String TABLE_PII =
      BASE + "entity/table/00000000-0000-0000-0000-000000000002";
  private static final String TABLE_DOWNSTREAM =
      BASE + "entity/table/00000000-0000-0000-0000-000000000003";
  private static final String TABLE_SALES =
      BASE + "entity/table/00000000-0000-0000-0000-000000000004";
  private static final String DOMAIN_ENG =
      BASE + "entity/domain/00000000-0000-0000-0000-000000000010";
  private static final String DOMAIN_SALES =
      BASE + "entity/domain/00000000-0000-0000-0000-000000000011";
  private static final String TAG_PII = BASE + "entity/tag/00000000-0000-0000-0000-000000000020";
  private static final String COL_PII = BASE + "entity/column/svc.db.schema.pii.ssn";
  private static final String COL_PUBLIC = BASE + "entity/column/svc.db.schema.public.id";

  private static final String AST_ENG_NO_PII =
      "{\"op\":\"AND\",\"children\":["
          + "{\"op\":\"ATTR\",\"family\":\"domainTree\",\"value\":\"Engineering\"},"
          + "{\"op\":\"NOT\",\"child\":{\"op\":\"ATTR\",\"family\":\"tag\",\"value\":\"PII.Sensitive\"}}"
          + "]}";

  private static final String AST_SALES_ONLY =
      "{\"op\":\"ATTR\",\"family\":\"domainTree\",\"value\":\"Sales\"}";

  @TempDir private Path directory;
  private Dataset tdbDataset;
  private Dataset memDataset;
  private FusekiServer server;
  private HttpClient client;

  @BeforeEach
  void start() throws Exception {
    tdbDataset = TDB2Factory.connectDataset(directory.resolve("tdb").toString());
    tdbDataset.getContext().set(TDB2.symUnionDefaultGraph, true);
    memDataset = DatasetFactory.wrap(DatasetGraphFactory.createTxnMem());
    memDataset.getContext().set(TDB2.symUnionDefaultGraph, true);

    server =
        FusekiServer.create()
            .port(0)
            .fusekiModules(FusekiModules.create(new OpenMetadataFusekiModule()))
            .add("/om", tdbDataset)
            .add("/mem", memDataset)
            .build()
            .start();
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    seedDataset("/om");
    seedDataset("/mem");
  }

  @AfterEach
  void stop() {
    client.close();
    server.stop();
    tdbDataset.close();
    memDataset.close();
  }

  @Test
  void advertisesPolicyAstCapabilityHeaderOnOptions() throws Exception {
    final HttpResponse<String> response =
        client.send(
            HttpRequest.newBuilder(uri("/om/data"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode());
    assertEquals(
        PolicyFilteredQuery.POLICY_AST_PROTOCOL_VERSION,
        response.headers().firstValue(BoundedGraphStore.POLICY_AST_HEADER).orElseThrow());
  }

  /**
   * A team over the listed form's 2,000-member cap: with the digest of its database members the
   * header stays small and returns the member-owned rows; with a stale digest only the team's own
   * rows come back and the response says the result is inexact.
   */
  @Test
  void ownerInTeamExpandsMembersOverHttpAndFlagsAStaleDigest() throws Exception {
    final String team = BASE + "entity/team/00000000-0000-0000-0000-00000000aaaa";
    final String teamId = "00000000-0000-0000-0000-00000000aaaa";
    final int size = 5_000;
    final List<String> members = new ArrayList<>();
    final StringBuilder turtle = new StringBuilder("@prefix om: <" + OM + "> .\n");
    for (int index = 0; index < size; index++) {
      final String member = "00000000-1111-1111-1111-%012x".formatted(index);
      members.add(member);
      turtle.append("<%sentity/user/%s> om:memberOf <%s> .\n".formatted(BASE, member, team));
      turtle.append(
          "<%sentity/table/00000000-2222-2222-2222-%012x> om:hasOwner <%sentity/user/%s> ; %s .\n"
              .formatted(BASE, index, BASE, member, NAMED_OWNED));
    }
    turtle.append(
        "<%sentity/table/00000000-3333-3333-3333-000000000000> om:hasOwner <%s> ; %s .\n"
            .formatted(BASE, team, NAMED_OWNED));
    uploadTurtle("/om", turtle.toString());
    final String owned = "SELECT ?t WHERE { ?t <" + OM + "name> \"owned\" }";

    final String exact = ownerInTeam(teamId, MembershipDigest.of(members));
    final HttpResponse<String> current = rawQuery("/om", owned, exact);
    assertTrue(exact.length() < 300, exact);
    assertEquals(200, current.statusCode(), current.body());
    assertEquals(size + 1, extractColumn(current.body(), "t").size());
    assertTrue(current.headers().firstValue(PolicyFilteredQuery.POLICY_INEXACT_HEADER).isEmpty());

    final HttpResponse<String> stale =
        rawQuery("/om", owned, ownerInTeam(teamId, MembershipDigest.of(members.subList(1, size))));
    assertEquals(200, stale.statusCode(), stale.body());
    assertEquals(
        Set.of(BASE + "entity/table/00000000-3333-3333-3333-000000000000"),
        extractColumn(stale.body(), "t"));
    assertEquals(
        "1", stale.headers().firstValue(PolicyFilteredQuery.POLICY_INEXACT_HEADER).orElseThrow());
  }

  private static final String NAMED_OWNED = "om:name \"owned\"";

  private static String ownerInTeam(final String teamId, final String digest) {
    return "{\"op\":\"OWNER_IN_TEAM\",\"teams\":[\"%s\"],\"members\":\"%s\"}"
        .formatted(teamId, digest);
  }

  @Test
  void graphStoreRequiresScopedReadersToUseSparql() throws Exception {
    for (final String method : List.of("GET", "HEAD")) {
      for (final String endpoint : List.of("/om/get", "/om/data")) {
        final var request =
            HttpRequest.newBuilder(uri(endpoint + "?graph=" + encode(GRAPH)))
                .method(method, HttpRequest.BodyPublishers.noBody());
        assertEquals(
            200, client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        request.header(PolicyFilteredQuery.POLICY_AST_HEADER, AST_SALES_ONLY);
        assertEquals(
            400, client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode());
      }
    }
  }

  @Test
  void enumeratesOnlyGraphsWithVisibleDataAndDisablesScopedPropertyFunctions() throws Exception {
    final String salesGraph = BASE + "graph/sales";
    final String graphs = "SELECT ?g WHERE { GRAPH ?g {} }";
    final String cell = TABLE_PUBLIC + "/list/labels/0";
    final String length =
        "SELECT ?n WHERE { <" + cell + "> <http://jena.apache.org/ARQ/list#length> ?n }";
    for (final String store : List.of("/om", "/mem")) {
      sparqlUpdate(
          store,
          """
          PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
          INSERT DATA {
            GRAPH <%s> { <%s> a <%sTable> }
            <%s> rdf:first "public" ; rdf:rest rdf:nil .
            GRAPH <%s> { <%s> rdf:first "public" ; rdf:rest rdf:nil }
          }
          """
              .formatted(salesGraph, TABLE_SALES, OM, cell, GRAPH, cell));
      assertEquals(Set.of(GRAPH, salesGraph), selectColumn(store, graphs, null, "g"));
      assertEquals(Set.of(GRAPH), selectColumn(store, graphs, AST_ENG_NO_PII, "g"));
      assertEquals(Set.of("1"), selectColumn(store, length, null, "n"), store);
      assertTrue(selectColumn(store, length, AST_ENG_NO_PII, "n").isEmpty());
    }
  }

  @Test
  void orderingAndGroupingPreserveTheVisibleTablesWhenEachHasOneTypeTriple() throws Exception {
    for (final String store : List.of("/om", "/mem")) {
      for (final String modifier : List.of("", " ORDER BY ?t", " GROUP BY ?t ORDER BY ?t")) {
        final var response =
            rawQuery(
                store, "SELECT ?t WHERE { ?t a <" + OM + "Table> }" + modifier, AST_ENG_NO_PII);
        assertEquals(200, response.statusCode());
        assertEquals(
            2, JSON.parse(response.body()).getObj("results").get("bindings").getAsArray().size());
        assertEquals(Set.of(TABLE_PUBLIC, TABLE_DOWNSTREAM), extractColumn(response.body(), "t"));
      }
    }
  }

  @Test
  void unfilteredWithoutHeaderAndRejectsMalformedPolicyAstFailClosed() throws Exception {
    final Set<String> unfiltered =
        selectColumn(
            "/om", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", null, "t");
    assertEquals(Set.of(TABLE_PUBLIC, TABLE_PII, TABLE_DOWNSTREAM, TABLE_SALES), unfiltered);

    final HttpResponse<String> badJson =
        rawQuery("/om", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", "{not-json");
    assertEquals(400, badJson.statusCode());

    final String unknownFamily =
        """
        {"op":"NOT","child":{"op":"ATTR","family":"Tag","value":"public"}}
        """;
    assertEquals(400, rawQuery("/om", "ASK {}", unknownFamily).statusCode());

    final HttpResponse<String> unknownOp =
        rawQuery("/om", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", "{\"op\":\"BOGUS\"}");
    assertEquals(400, unknownOp.statusCode());

    final HttpResponse<String> lenientSingleQuotes =
        rawQuery("/om", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", "{op:'TRUE'}");
    assertEquals(400, lenientSingleQuotes.statusCode());

    final HttpResponse<String> duplicateKey =
        rawQuery(
            "/om",
            "SELECT ?t WHERE { ?t a <" + OM + "Table> }",
            "{\"op\":\"FALSE\",\"op\":\"TRUE\"}");
    assertEquals(400, duplicateKey.statusCode());

    // Local SERVICE loopback must be blocked when a Policy AST is enforced
    final String serviceBypass =
        "SELECT ?t WHERE { SERVICE <"
            + uri("/om/sparql")
            + "> { ?t a <"
            + OM
            + "Table> } }";
    final HttpResponse<String> serviceResp = rawQuery("/om", serviceBypass, AST_ENG_NO_PII);
    assertTrue(
        serviceResp.statusCode() >= 400 || extractColumn(serviceResp.body(), "t").isEmpty(),
        "SERVICE clause under Policy AST must fail closed: status="
            + serviceResp.statusCode()
            + " body="
            + serviceResp.body());

    // GROUP BY with EXISTS property path must route through the filtered graph wrapper
    final String groupByExistsPath =
        "SELECT ?seen WHERE { BIND(1 AS ?x) } "
            + "GROUP BY (EXISTS { <"
            + TABLE_PII
            + "> <"
            + PROV
            + "wasDerivedFrom>+ ?o } AS ?seen)";
    final Set<String> seen = selectColumn("/om", groupByExistsPath, AST_ENG_NO_PII, "seen");
    assertEquals(Set.of("false"), seen);

    final HttpResponse<String> duplicateHeader =
        client.send(
            HttpRequest.newBuilder(
                    uri("/om/sparql?query=" + encode("SELECT ?t WHERE { ?t a <" + OM + "Table> }")))
                .header("Accept", "application/sparql-results+json")
                .header(PolicyFilteredQuery.POLICY_AST_HEADER, "{\"op\":\"TRUE\"}")
                .header(PolicyFilteredQuery.POLICY_AST_HEADER, "{\"op\":\"FALSE\"}")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(400, duplicateHeader.statusCode());
  }

  @Test
  void enforcesPolicyAstOnTdb2FastPathAcrossSelectAskCountConstructColumnsAndEdges()
      throws Exception {
    // Table PII is tagged only on a nested column; policy denies PII.Sensitive
    final Set<String> visibleTables =
        selectColumn("/om", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", AST_ENG_NO_PII, "t");
    assertEquals(Set.of(TABLE_PUBLIC, TABLE_DOWNSTREAM), visibleTables);

    // COUNT(*) must not count denied tables
    final Set<String> counts =
        selectColumn(
            "/om",
            "SELECT (COUNT(?t) AS ?c) WHERE { ?t a <" + OM + "Table> }",
            AST_ENG_NO_PII,
            "c");
    assertEquals(Set.of("2"), counts);

    // ASK on denied table returns false; ASK on allowed table returns true
    assertFalse(ask("/om", "ASK { <" + TABLE_PII + "> ?p ?o }", AST_ENG_NO_PII));
    assertTrue(ask("/om", "ASK { <" + TABLE_PUBLIC + "> ?p ?o }", AST_ENG_NO_PII));

    // Direct column query must not expose denied table's column
    final Set<String> visibleCols =
        selectColumn("/om", "SELECT ?c WHERE { ?c a <" + OM + "Column> }", AST_ENG_NO_PII, "c");
    assertEquals(Set.of(COL_PUBLIC), visibleCols);

    // Edge from allowed TABLE_DOWNSTREAM -> denied TABLE_PII must not leak TABLE_PII as object
    final Set<String> directUpstream =
        selectColumn(
            "/om",
            "SELECT ?u WHERE { <" + TABLE_DOWNSTREAM + "> <" + PROV + "wasDerivedFrom> ?u }",
            AST_ENG_NO_PII,
            "u");
    assertTrue(directUpstream.isEmpty(), "Denied upstream table leaked: " + directUpstream);

    // Non-entity ontology metadata remains readable
    assertTrue(
        ask(
            "/om",
            "ASK { <"
                + OM
                + "Table> <http://www.w3.org/2000/01/rdf-schema#subClassOf> <"
                + OM
                + "DataAsset> }",
            AST_ENG_NO_PII));

    // CONSTRUCT omits denied entity triples
    final HttpResponse<String> construct =
        client.send(
            HttpRequest.newBuilder(
                    uri(
                        "/om/sparql?query="
                            + encode("CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }")))
                .header("Accept", "application/n-triples")
                .header(PolicyFilteredQuery.POLICY_AST_HEADER, AST_ENG_NO_PII)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, construct.statusCode());
    assertTrue(construct.body().contains(TABLE_PUBLIC));
    assertFalse(construct.body().contains(TABLE_PII));
    assertFalse(construct.body().contains(COL_PII));

    // POST application/sparql-query directly to dataset URL and /sparql enforces the same AST
    for (final String path : List.of("/om/sparql", "/om")) {
      final HttpResponse<String> postQuery =
          client.send(
              HttpRequest.newBuilder(uri(path))
                  .header("Content-Type", WebContent.contentTypeSPARQLQuery)
                  .header("Accept", "application/sparql-results+json")
                  .header(PolicyFilteredQuery.POLICY_AST_HEADER, AST_ENG_NO_PII)
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          "SELECT ?t WHERE { ?t a <" + OM + "Table> }"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, postQuery.statusCode(), postQuery.body());
      assertEquals(
          Set.of(TABLE_PUBLIC, TABLE_DOWNSTREAM), extractColumn(postQuery.body(), "t"));
    }
  }

  @Test
  void enforcesPolicyAstOnPropertyPathsDescribeAndFromNamedGraphWrapperPath() throws Exception {
    // Lineage chain: TABLE_DOWNSTREAM -> TABLE_PII -> TABLE_PUBLIC.
    // Unfiltered property path reaches both TABLE_PII and TABLE_PUBLIC.
    final String pathQuery =
        "SELECT ?u WHERE { <" + TABLE_DOWNSTREAM + "> <" + PROV + "wasDerivedFrom>+ ?u }";
    assertEquals(
        Set.of(TABLE_PII, TABLE_PUBLIC), selectColumn("/om", pathQuery, null, "u"));
    // Under AST_ENG_NO_PII, TABLE_PII is blocked so the multi-hop path cannot traverse through it!
    assertEquals(Set.of(), selectColumn("/om", pathQuery, AST_ENG_NO_PII, "u"));

    // Property path inside FILTER EXISTS also uses the wrapper path and cannot probe TABLE_PII
    final String existsPathQuery =
        "SELECT ?t WHERE { ?t a <"
            + OM
            + "Table> . FILTER EXISTS { ?t <"
            + PROV
            + "wasDerivedFrom>+ <"
            + TABLE_PUBLIC
            + "> } }";
    assertEquals(Set.of(), selectColumn("/om", existsPathQuery, AST_ENG_NO_PII, "t"));

    // DESCRIBE on denied table returns empty graph; DESCRIBE on allowed table omits denied edges
    final HttpResponse<String> describeDenied =
        client.send(
            HttpRequest.newBuilder(
                    uri("/om/sparql?query=" + encode("DESCRIBE <" + TABLE_PII + ">")))
                .header("Accept", "application/n-triples")
                .header(PolicyFilteredQuery.POLICY_AST_HEADER, AST_ENG_NO_PII)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, describeDenied.statusCode());
    assertTrue(describeDenied.body().isBlank(), describeDenied.body());

    final HttpResponse<String> describeAllowed =
        client.send(
            HttpRequest.newBuilder(
                    uri("/om/sparql?query=" + encode("DESCRIBE <" + TABLE_DOWNSTREAM + ">")))
                .header("Accept", "application/n-triples")
                .header(PolicyFilteredQuery.POLICY_AST_HEADER, AST_ENG_NO_PII)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, describeAllowed.statusCode());
    assertTrue(describeAllowed.body().contains(TABLE_DOWNSTREAM));
    assertFalse(describeAllowed.body().contains(TABLE_PII));

    // FROM <graph> dynamic dataset cannot bypass Policy AST
    final String fromQuery =
        "SELECT ?t FROM <" + GRAPH + "> WHERE { ?t a <" + OM + "Table> }";
    assertEquals(
        Set.of(TABLE_PUBLIC, TABLE_DOWNSTREAM),
        selectColumn("/om", fromQuery, AST_ENG_NO_PII, "t"));
  }

  @Test
  void aTruePolicySeesEveryTable() throws Exception {
    final String tables = "SELECT ?t WHERE { ?t a <" + OM + "Table> }";
    assertEquals(
        selectColumn("/om", tables, null, "t"),
        selectColumn("/om", tables, "{\"op\":\"TRUE\"}", "t"));
  }

  @Test
  void reflectsLiveSparqlUpdateAndGraphStoreWritesAndSurvivesTdb2Compaction() throws Exception {
    // 1. Prime cache
    assertEquals(
        Set.of(TABLE_PUBLIC, TABLE_DOWNSTREAM),
        selectColumn("/om", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", AST_ENG_NO_PII, "t"));

    // 2. Tag TABLE_PUBLIC with PII.Sensitive via SPARQL Update -> immediately hidden
    sparqlUpdate(
        "/om",
        "INSERT DATA { GRAPH <"
            + GRAPH
            + "> { <"
            + TABLE_PUBLIC
            + "> <"
            + OM
            + "hasTag> <"
            + TAG_PII
            + "> } }");
    assertEquals(
        Set.of(TABLE_DOWNSTREAM),
        selectColumn("/om", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", AST_ENG_NO_PII, "t"));

    // 3. Upload a brand-new Engineering table via Graph Store POST -> immediately visible
    final String tableNew = BASE + "entity/table/00000000-0000-0000-0000-000000000099";
    uploadTurtle(
        "/om",
        """
        <%s> a <%sTable> ; <%sbelongsToDomain> <%s> .
        """
            .formatted(tableNew, OM, OM, DOMAIN_ENG));
    assertEquals(
        Set.of(TABLE_DOWNSTREAM, tableNew),
        selectColumn("/om", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", AST_ENG_NO_PII, "t"));

    // 4. Compact TDB2 (allocating fresh NodeIds) -> AuthIndex rebuilds cleanly with new NodeIds
    DatabaseMgr.compact(tdbDataset.asDatasetGraph(), true);
    assertEquals(
        Set.of(TABLE_DOWNSTREAM, tableNew),
        selectColumn("/om", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", AST_ENG_NO_PII, "t"));
    assertFalse(ask("/om", "ASK { <" + TABLE_PUBLIC + "> ?p ?o }", AST_ENG_NO_PII));
  }

  @Test
  void enforcesPolicyAstAndInvalidatesWritesOnNonTdb2MemoryDataset() throws Exception {
    assertEquals(
        Set.of(TABLE_PUBLIC, TABLE_DOWNSTREAM),
        selectColumn("/mem", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", AST_ENG_NO_PII, "t"));
    sparqlUpdate(
        "/mem",
        "INSERT DATA { GRAPH <"
            + GRAPH
            + "> { <"
            + TABLE_PUBLIC
            + "> <"
            + OM
            + "hasTag> <"
            + TAG_PII
            + "> } }");
    assertEquals(
        Set.of(TABLE_DOWNSTREAM),
        selectColumn("/mem", "SELECT ?t WHERE { ?t a <" + OM + "Table> }", AST_ENG_NO_PII, "t"));
  }

  @Test
  void isolatesConcurrentCallersWithDifferentPolicyAsts() throws Exception {
    final ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      final List<Callable<Void>> tasks =
          List.of(
              () -> {
                for (int i = 0; i < 15; i++) {
                  assertEquals(
                      Set.of(TABLE_PUBLIC, TABLE_DOWNSTREAM),
                      selectColumn(
                          "/om",
                          "SELECT ?t WHERE { ?t a <" + OM + "Table> }",
                          AST_ENG_NO_PII,
                          "t"));
                }
                return null;
              },
              () -> {
                for (int i = 0; i < 15; i++) {
                  assertEquals(
                      Set.of(TABLE_SALES),
                      selectColumn(
                          "/om",
                          "SELECT ?t WHERE { ?t a <" + OM + "Table> }",
                          AST_SALES_ONLY,
                          "t"));
                }
                return null;
              });
      for (final Future<Void> future : pool.invokeAll(tasks)) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private void seedDataset(final String datasetPath) throws Exception {
    final String turtle =
        """
        @prefix om: <%s> .
        @prefix prov: <%s> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

        om:Table rdfs:subClassOf om:DataAsset .

        <%s> om:fullyQualifiedName "Engineering.Data" .
        <%s> om:fullyQualifiedName "Sales.Core" .
        <%s> om:tagFQN "PII.Sensitive" .

        <%s> a om:Table ;
            om:belongsToDomain <%s> ;
            om:hasColumn <%s> .
        <%s> a om:Column ;
            rdfs:label "id" .

        <%s> a om:Table ;
            om:belongsToDomain <%s> ;
            prov:wasDerivedFrom <%s> ;
            om:hasColumn <%s> .
        <%s> a om:Column ;
            rdfs:label "ssn" ;
            om:hasTag <%s> .

        <%s> a om:Table ;
            om:belongsToDomain <%s> ;
            prov:wasDerivedFrom <%s> .

        <%s> a om:Table ;
            om:belongsToDomain <%s> .
        """
            .formatted(
                OM,
                PROV,
                DOMAIN_ENG,
                DOMAIN_SALES,
                TAG_PII,
                TABLE_PUBLIC,
                DOMAIN_ENG,
                COL_PUBLIC,
                COL_PUBLIC,
                TABLE_PII,
                DOMAIN_ENG,
                TABLE_PUBLIC,
                COL_PII,
                COL_PII,
                TAG_PII,
                TABLE_DOWNSTREAM,
                DOMAIN_ENG,
                TABLE_PII,
                TABLE_SALES,
                DOMAIN_SALES);
    uploadTurtle(datasetPath, turtle);
  }

  private void uploadTurtle(final String datasetPath, final String turtle) throws Exception {
    final HttpResponse<String> response =
        client.send(
            HttpRequest.newBuilder(uri(datasetPath + "/data?graph=" + encode(GRAPH)))
                .header("Content-Type", "text/turtle")
                .POST(HttpRequest.BodyPublishers.ofString(turtle))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertTrue(response.statusCode() / 100 == 2, "Upload failed: " + response.body());
  }

  private void sparqlUpdate(final String datasetPath, final String update) throws Exception {
    final HttpResponse<String> response =
        client.send(
            HttpRequest.newBuilder(uri(datasetPath + "/update"))
                .header("Content-Type", WebContent.contentTypeSPARQLUpdate)
                .POST(HttpRequest.BodyPublishers.ofString(update))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertTrue(response.statusCode() / 100 == 2, "Update failed: " + response.body());
  }

  private HttpResponse<String> rawQuery(
      final String datasetPath, final String sparql, final String policyAst) throws Exception {
    final HttpRequest.Builder builder =
        HttpRequest.newBuilder(uri(datasetPath + "/sparql?query=" + encode(sparql)))
            .header("Accept", "application/sparql-results+json")
            .GET();
    if (policyAst != null) {
      builder.header(PolicyFilteredQuery.POLICY_AST_HEADER, policyAst.replace('\n', ' '));
    }
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private Set<String> selectColumn(
      final String datasetPath,
      final String sparql,
      final String policyAst,
      final String variable)
      throws Exception {
    final HttpResponse<String> response = rawQuery(datasetPath, sparql, policyAst);
    assertEquals(200, response.statusCode(), response.body());
    return extractColumn(response.body(), variable);
  }

  private static Set<String> extractColumn(final String jsonBody, final String variable) {
    final JsonObject body = JSON.parse(jsonBody);
    final JsonArray bindings = body.getObj("results").get("bindings").getAsArray();
    final Set<String> values = new HashSet<>();
    for (int i = 0; i < bindings.size(); i++) {
      final JsonObject row = bindings.get(i).getAsObject();
      if (row.hasKey(variable)) {
        values.add(row.getObj(variable).getString("value"));
      }
    }
    return values;
  }

  private boolean ask(final String datasetPath, final String sparql, final String policyAst)
      throws Exception {
    final HttpResponse<String> response = rawQuery(datasetPath, sparql, policyAst);
    assertEquals(200, response.statusCode(), response.body());
    return JSON.parse(response.body()).get("boolean").getAsBoolean().value();
  }

  private URI uri(final String path) {
    return URI.create("http://localhost:" + server.getPort() + path);
  }

  private static String encode(final String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }
}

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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.atlas.lib.tuple.Tuple;
import org.apache.jena.atlas.lib.tuple.TupleFactory;
import org.apache.jena.datatypes.xsd.XSDDatatype;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.QueryCancelledException;
import org.apache.jena.query.ReadWrite;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.DatasetGraphWrapper;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.tdb2.TDB2Factory;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.apache.jena.tdb2.store.NodeId;
import org.apache.jena.tdb2.store.nodetable.NodeTable;
import org.apache.jena.tdb2.sys.TDBInternal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuthIndexTest {
  private static final String BASE = "https://open-metadata.org/";
  private static final String OM = "https://open-metadata.org/ontology/";
  private static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
  private static final Node GRAPH = NodeFactory.createURI(BASE + "graph/knowledge");

  @TempDir private Path tempDir;

  @Test
  void indexesAllPolicyAstAttributeFamiliesAndSubResources() {
    final Dataset dataset = TDB2Factory.connectDataset(tempDir.resolve("tdb").toString());
    try {
      final String tableA = BASE + "entity/table/11111111-1111-1111-1111-111111111111";
      final String tableB = BASE + "entity/table/22222222-2222-2222-2222-222222222222";
      final String termG = BASE + "entity/glossaryTerm/33333333-3333-3333-3333-333333333333";
      final String userAdmin = BASE + "entity/user/44444444-4444-4444-4444-444444444444";
      final String userBot = BASE + "entity/user/55555555-5555-5555-5555-555555555555";
      final String teamEng = BASE + "entity/team/66666666-6666-6666-6666-666666666666";
      final String domainSub = BASE + "entity/domain/77777777-7777-7777-7777-777777777777";
      final String svcSnowflake =
          BASE + "entity/databaseService/88888888-8888-8888-8888-888888888888";
      final String tagPii = BASE + "entity/tag/99999999-9999-9999-9999-999999999999";
      final String tagGold = BASE + "entity/tag/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
      final String tagSvc = BASE + "entity/tag/bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
      final String colA = BASE + "column/svc.db.schema.tableA.ssn";
      final String childColA = BASE + "column/svc.db.schema.tableA.ssn.raw";
      final String lifecycleA = BASE + "lifecycle/11111111-1111-1111-1111-111111111111";
      final String ontologyTable = OM + "Table";

      final String constraint = BASE + "constraint/key";
      final String member = constraint + "/member";
      final String measurement = member + "/quality";
      final String result = BASE + "result/test";
      final String firstCell = tableA + "/list/labels/0";
      final String lastCell = tableA + "/list/labels/1";
      final String orphan = BASE + "entity/column/missing";
      final String detail =
          BASE
              + "lineageDetails/"
              + tableA.substring(tableA.lastIndexOf('/') + 1)
              + "/"
              + tableB.substring(tableB.lastIndexOf('/') + 1);
      final String columnDetail = detail + "/columnLineage/0";
      final String opaque = "[{\"id\":\"child\"}]";
      dataset.begin(ReadWrite.WRITE);
      try {
        final DatasetGraph dsg = dataset.asDatasetGraph();
        // Table A: team owner, nested domain "Eng.Core".Data.Payments, column-only PII tag,
        // certification Gold, service Snowflake (prod, svcTag), lifecycle sub-resource
        add(dsg, tableA, OM + "hasOwner", teamEng);
        add(dsg, tableA, OM + "belongsToDomain", domainSub);
        addLiteral(dsg, domainSub, OM + "fullyQualifiedName", "\"Eng.Core\".Data.Payments");
        add(dsg, tableA, OM + "hasColumn", colA);
        add(dsg, colA, OM + "hasChildColumn", childColA);
        add(dsg, childColA, OM + "hasTag", tagPii);
        addLiteral(dsg, tagPii, OM + "tagFQN", "PII.Sensitive");
        add(dsg, tableA, OM + "hasCertification", tagGold);
        addLiteral(dsg, tagGold, OM + "tagFQN", "Certification.Gold");
        add(dsg, tableA, OM + "belongsToService", svcSnowflake);
        addLiteral(dsg, svcSnowflake, OM + "serviceType", "Snowflake");
        addLiteral(dsg, svcSnowflake, RDFS_LABEL, "prod_snowflake");
        addLiteral(dsg, svcSnowflake, OM + "environment", "prod");
        add(dsg, svcSnowflake, OM + "hasTag", tagSvc);
        addLiteral(dsg, tagSvc, OM + "tagFQN", "Service.Critical");
        add(dsg, tableA, OM + "hasLifeCycle", lifecycleA);

        // Table B: no owner, no domain, plain table
        addLiteral(dsg, tableB, RDFS_LABEL, "unowned_table");

        // GlossaryTerm G: reviewed by userAdmin
        add(dsg, termG, OM + "hasReviewer", userAdmin);

        final String glossary = BASE + "entity/glossary/company";
        add(dsg, termG, org.apache.jena.vocabulary.SKOS.inScheme.getURI(), glossary);
        add(dsg, termG, OM + "hasOwner", userAdmin);
        add(dsg, glossary, OM + "hasOwner", teamEng);

        // Users: admin and bot flags
        addBool(dsg, userAdmin, OM + "isAdmin", true);
        addBool(dsg, userBot, OM + "isBot", true);

        add(dsg, tableA, OM + "hasConstraint", constraint);
        add(dsg, constraint, OM + "hasConstraintMember", member);
        add(dsg, constraint, OM + "hasConstrainedColumn", colA);
        add(dsg, member, "http://www.w3.org/ns/dqv#hasQualityMeasurement", measurement);
        add(dsg, tableA, OM + "hasTestResult", result);
        add(dsg, result, OM + "hasResultValue", result + "/value");
        add(dsg, tableA, OM + "hasOpenIncident", result + "/incident");
        add(dsg, tableA, OM + "labels", firstCell);
        add(dsg, firstCell, org.apache.jena.vocabulary.RDF.rest.getURI(), lastCell);
        add(dsg, lastCell, org.apache.jena.vocabulary.RDF.first.getURI(), tableB);
        addLiteral(dsg, orphan, RDFS_LABEL, "unresolved");
        add(dsg, tableB, OM + "hasLineageDetails", detail);
        add(dsg, detail, OM + "hasColumnLineage", columnDetail);
        addLiteral(dsg, tableB, OM + "children", opaque);

        // Non-entity ontology triple
        add(dsg, ontologyTable, RDFS_LABEL, OM + "DataAsset");
        dataset.commit();
      } finally {
        dataset.end();
      }

      dataset.begin(ReadWrite.READ);
      try {
        final DatasetGraph dsg = dataset.asDatasetGraph();
        final DatasetGraphTDB tdb = TDBInternal.getDatasetGraphTDB(dsg);
        final AuthIndex index = AuthIndex.build(dsg, tdb);

        assertTrue(index.supportsNodeIdFiltering());
        assertTrue(index.evaluate(new PolicyAst.Attr("type", "table")).allowsUri(tableA));
        assertFalse(index.evaluate(new PolicyAst.Attr("type", "table")).allowsUri(termG));

        assertTrue(
            index
                .evaluate(new PolicyAst.Attr("owner", "66666666-6666-6666-6666-666666666666"))
                .allowsUri(tableA));
        assertTrue(index.evaluate(new PolicyAst.Attr("ownerType", "team")).allowsUri(tableA));
        assertTrue(
            index
                .evaluate(new PolicyAst.Attr("owner", "66666666-6666-6666-6666-666666666666"))
                .allowsUri(termG));
        assertTrue(
            index
                .evaluate(new PolicyAst.Attr("owner", "44444444-4444-4444-4444-444444444444"))
                .allowsUri(termG));
        assertFalse(index.evaluate(new PolicyAst.Attr("noOwner", "true")).allowsUri(termG));
        assertFalse(index.evaluate(new PolicyAst.Attr("noOwner", "true")).allowsUri(tableA));
        assertTrue(index.evaluate(new PolicyAst.Attr("noOwner", "true")).allowsUri(tableB));

        // Domain exact & quote-aware domainTree ancestor prefixes
        assertTrue(
            index
                .evaluate(new PolicyAst.Attr("domain", "\"Eng.Core\".Data.Payments"))
                .allowsUri(tableA));
        assertFalse(index.evaluate(new PolicyAst.Attr("domain", "\"Eng.Core\"")).allowsUri(tableA));
        assertTrue(
            index.evaluate(new PolicyAst.Attr("domainTree", "\"Eng.Core\"")).allowsUri(tableA));
        assertTrue(
            index
                .evaluate(new PolicyAst.Attr("domainTree", "\"Eng.Core\".Data"))
                .allowsUri(tableA));
        assertTrue(
            index
                .evaluate(new PolicyAst.Attr("domainTree", "\"Eng.Core\".Data.Payments"))
                .allowsUri(tableA));
        assertTrue(index.evaluate(new PolicyAst.Attr("noDomain", "true")).allowsUri(tableB));
        assertFalse(index.evaluate(new PolicyAst.Attr("noDomain", "true")).allowsUri(tableA));

        // Column-only nested tag propagated to Table A
        assertTrue(index.evaluate(new PolicyAst.Attr("tag", "PII.Sensitive")).allowsUri(tableA));
        assertFalse(index.evaluate(new PolicyAst.Attr("tag", "PII.Sensitive")).allowsUri(tableB));

        // Reviewer, certification, service attributes, admin/bot flags
        assertTrue(
            index
                .evaluate(new PolicyAst.Attr("reviewer", "44444444-4444-4444-4444-444444444444"))
                .allowsUri(termG));
        assertTrue(
            index.evaluate(new PolicyAst.Attr("cert", "Certification.Gold")).allowsUri(tableA));
        assertTrue(index.evaluate(new PolicyAst.Attr("svcType", "Snowflake")).allowsUri(tableA));
        assertTrue(index.evaluate(new PolicyAst.Attr("svcType", "snowflake")).allowsUri(tableA));
        assertTrue(index.evaluate(new PolicyAst.Attr("svcType", "SNOWFLAKE")).allowsUri(tableA));
        assertTrue(
            index.evaluate(new PolicyAst.Attr("svcName", "prod_snowflake")).allowsUri(tableA));
        assertTrue(
            index.evaluate(new PolicyAst.Attr("svcTag", "Service.Critical")).allowsUri(tableA));
        assertTrue(index.evaluate(new PolicyAst.Attr("svcEnv", "prod")).allowsUri(tableA));
        assertTrue(index.evaluate(new PolicyAst.Attr("svcEnv", "PROD")).allowsUri(tableA));
        assertTrue(index.evaluate(new PolicyAst.Attr("svcEnv", "Prod")).allowsUri(tableA));
        assertTrue(index.evaluate(new PolicyAst.Attr("isAdmin", "true")).allowsUri(userAdmin));
        assertFalse(index.evaluate(new PolicyAst.Attr("isAdmin", "true")).allowsUri(userBot));
        assertTrue(index.evaluate(new PolicyAst.Attr("isBot", "true")).allowsUri(userBot));

        // Unknown family fails closed
        assertFalse(index.evaluate(new PolicyAst.Attr("unknownFamily", "x")).allowsUri(tableA));

        // Owned sub-resources inherit owning entity visibility; ontology URIs stay visible
        final PolicyAst denyPii =
            new PolicyAst.Not(new PolicyAst.Attr("tag", "PII.Sensitive"));
        final AuthIndex.AuthDecision decision = index.evaluate(denyPii);
        assertFalse(decision.allowsUri(tableA));
        assertFalse(decision.allowsUri(colA));
        assertFalse(decision.allowsUri(childColA));
        assertFalse(decision.allowsUri(lifecycleA));
        assertTrue(decision.allowsUri(tableB));
        assertTrue(decision.allowsUri(ontologyTable));

        final AuthIndex.AuthDecision tables = index.evaluate(new PolicyAst.Attr("type", "table"));
        for (final String owned :
            List.of(
                constraint,
                member,
                measurement,
                result,
                result + "/value",
                result + "/incident",
                firstCell,
                lastCell,
                detail,
                columnDetail)) {
          assertFalse(decision.allowsUri(owned), owned);
          assertTrue(tables.allowsUri(owned), owned);
        }
        assertFalse(tables.allowsUri(orphan));
        assertFalse(
            index.isNodeAllowed(
                NodeFactory.createLiteralString(opaque), index.evaluateBitSet(denyPii)));

        // Differential parity: Quad filter and TDB2 NodeId tuple filter agree on every quad
        final Predicate<Tuple<NodeId>> nodeIdFilter = decision.nodeIdTupleFilter();
        final NodeTable nodeTable = tdb.getQuadTable().getNodeTupleTable().getNodeTable();
        final Iterator<Quad> quads = dsg.find();
        try {
          while (quads.hasNext()) {
            final Quad quad = quads.next();
            final Tuple<NodeId> tuple =
                TupleFactory.tuple(
                    nodeTable.getNodeIdForNode(quad.getGraph()),
                    nodeTable.getNodeIdForNode(quad.getSubject()),
                    nodeTable.getNodeIdForNode(quad.getPredicate()),
                    nodeTable.getNodeIdForNode(quad.getObject()));
            assertEquals(
                decision.allowsQuad(quad),
                nodeIdFilter.test(tuple),
                "Mismatch between Quad filter and NodeId filter for " + quad);
          }
        } finally {
          Iter.close(quads);
        }
      } finally {
        dataset.end();
      }
    } finally {
      dataset.close();
    }
  }

  /**
   * ResourceContext treats a user as its own owner, a domain as its own domain and a service as
   * its own service; a Deny on those attributes must hide the user, domain or service itself.
   */
  @Test
  void usersDomainsAndServicesCarryTheirOwnAttributes() {
    final Dataset dataset = TDB2Factory.connectDataset(tempDir.resolve("self").toString());
    final String alice = BASE + "entity/user/a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1";
    final String bob = BASE + "entity/user/b2b2b2b2-b2b2-b2b2-b2b2-b2b2b2b2b2b2";
    final String finance = BASE + "entity/domain/c3c3c3c3-c3c3-c3c3-c3c3-c3c3c3c3c3c3";
    final String marketing = BASE + "entity/domain/d4d4d4d4-d4d4-d4d4-d4d4-d4d4d4d4d4d4";
    final String warehouse = BASE + "entity/databaseService/e5e5e5e5-e5e5-e5e5-e5e5-e5e5e5e5e5e5";
    final String lake = BASE + "entity/storageService/f6f6f6f6-f6f6-f6f6-f6f6-f6f6f6f6f6f6";
    final String pii = BASE + "entity/tag/07070707-0707-0707-0707-070707070707";
    try {
      dataset.begin(ReadWrite.WRITE);
      try {
        final DatasetGraph dsg = dataset.asDatasetGraph();
        addLiteral(dsg, alice, RDFS_LABEL, "alice");
        addLiteral(dsg, bob, RDFS_LABEL, "bob");
        addLiteral(dsg, finance, OM + "fullyQualifiedName", "Finance");
        addLiteral(dsg, marketing, OM + "fullyQualifiedName", "Marketing");
        addLiteral(dsg, warehouse, OM + "fullyQualifiedName", "warehouse");
        addLiteral(dsg, warehouse, RDFS_LABEL, "warehouse");
        addLiteral(dsg, warehouse, OM + "serviceType", "Snowflake");
        addLiteral(dsg, warehouse, OM + "serviceEnvironment", "Production");
        add(dsg, warehouse, OM + "hasTag", pii);
        addLiteral(dsg, pii, OM + "tagFQN", "PII.Sensitive");
        addLiteral(dsg, lake, OM + "fullyQualifiedName", "lake");
        addLiteral(dsg, lake, RDFS_LABEL, "lake");
        addLiteral(dsg, lake, OM + "policyTagFQN", "Tier.Tier1");
        dataset.commit();
      } finally {
        dataset.end();
      }

      dataset.begin(ReadWrite.READ);
      try {
        final DatasetGraph dsg = dataset.asDatasetGraph();
        final AuthIndex index = AuthIndex.build(dsg, TDBInternal.getDatasetGraphTDB(dsg));

        // Alice's `noOwner() || isOwner()` must not expose Bob, who owns himself.
        final PolicyAst aliceOwnsOrUnowned =
            new PolicyAst.Or(
                List.of(
                    new PolicyAst.Attr("noOwner", "true"),
                    new PolicyAst.Attr("owner", "a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1")));
        assertTrue(index.evaluate(aliceOwnsOrUnowned).allowsUri(alice));
        assertFalse(index.evaluate(aliceOwnsOrUnowned).allowsUri(bob));

        final AuthIndex.AuthDecision notFinance =
            index.evaluate(new PolicyAst.Not(new PolicyAst.Attr("domain", "Finance")));
        assertFalse(notFinance.allowsUri(finance));
        assertTrue(notFinance.allowsUri(marketing));
        assertFalse(
            index
                .evaluate(new PolicyAst.Not(new PolicyAst.Attr("domainTree", "Finance")))
                .allowsUri(finance));
        assertFalse(index.evaluate(new PolicyAst.Attr("noDomain", "true")).allowsUri(finance));

        for (final PolicyAst serviceAttribute :
            List.of(
                new PolicyAst.Attr("svcName", "warehouse"),
                new PolicyAst.Attr("svcType", "snowflake"),
                new PolicyAst.Attr("svcEnv", "production"),
                new PolicyAst.Attr("svcTag", "PII.Sensitive"))) {
          final AuthIndex.AuthDecision denied = index.evaluate(new PolicyAst.Not(serviceAttribute));
          assertFalse(denied.allowsUri(warehouse), serviceAttribute::toString);
          assertTrue(denied.allowsUri(lake), serviceAttribute::toString);
        }
        assertFalse(
            index
                .evaluate(new PolicyAst.Not(new PolicyAst.Attr("svcTag", "Tier.Tier1")))
                .allowsUri(lake));
      } finally {
        dataset.end();
      }
    } finally {
      dataset.close();
    }
  }

  /** Ownership reaches blank nodes nested under other blank nodes, at any depth. */
  @Test
  void nestedBlankNodesInheritTheirOwningEntitysVisibility() {
    final DatasetGraph dsg = DatasetGraphFactory.createTxnMem();
    final String table = BASE + "entity/table/a8a8a8a8-a8a8-a8a8-a8a8-a8a8a8a8a8a8";
    final Node profile = NodeFactory.createBlankNode();
    final Node columnProfile = NodeFactory.createBlankNode();
    final Node secret = NodeFactory.createLiteralString("secret");
    final Quad metric =
        new Quad(GRAPH, columnProfile, NodeFactory.createURI(OM + "metric"), secret);
    dsg.add(
        GRAPH, NodeFactory.createURI(table), NodeFactory.createURI(OM + "hasProfile"), profile);
    dsg.add(GRAPH, profile, NodeFactory.createURI(OM + "hasColumnProfile"), columnProfile);
    dsg.add(metric);

    final AuthIndex index = AuthIndex.build(dsg, null);

    assertFalse(index.evaluate(PolicyAst.FALSE).allowsQuad(metric));
    assertTrue(index.evaluate(new PolicyAst.Attr("type", "table")).allowsQuad(metric));
  }

  @Test
  void anExpiredDeadlineAbandonsTheIndexBuild() {
    final DatasetGraph dsg = DatasetGraphFactory.createTxnMem();
    for (int row = 0; row < 5000; row++) {
      add(dsg, BASE + "entity/table/" + row, OM + "hasOwner", BASE + "entity/user/" + row);
    }
    final QueryDeadline expired = QueryDeadline.after(0, () -> 0L);
    final AtomicInteger read = new AtomicInteger();
    final DatasetGraph counting =
        new DatasetGraphWrapper(dsg) {
          @Override
          public Iterator<Quad> find() {
            return Iter.map(super.find(), quad -> {
              read.incrementAndGet();
              return quad;
            });
          }
        };

    assertThrows(QueryCancelledException.class, () -> AuthIndex.build(counting, null, expired));
    assertTrue(read.get() < 5000, "the scan ran to the end: " + read.get());
    assertEquals(10_000, AuthIndex.build(dsg, null, QueryDeadline.NONE).entityCount());
  }

  @Test
  void domainTreePrefixesRespectQuotedSegments() {
    assertEquals(
        List.of("Engineering", "Engineering.Data", "Engineering.Data.Payments"),
        EntityUriClassifier.domainTreePrefixes("Engineering.Data.Payments"));
    assertEquals(
        List.of("\"Eng.Core\"", "\"Eng.Core\".Data", "\"Eng.Core\".Data.Sales"),
        EntityUriClassifier.domainTreePrefixes("\"Eng.Core\".Data.Sales"));
    assertEquals(List.of(), EntityUriClassifier.domainTreePrefixes(""));
  }

  @Test
  void retiredPreCompactionTdbInstanceNeverOverwritesActiveInstanceCache() {
    final Dataset oldDs = TDB2Factory.connectDataset(tempDir.resolve("tdb-old").toString());
    final Dataset newDs = TDB2Factory.connectDataset(tempDir.resolve("tdb-new").toString());
    try {
      final DatasetGraphTDB oldTdb = TDBInternal.getDatasetGraphTDB(oldDs.asDatasetGraph());
      final DatasetGraphTDB newTdb = TDBInternal.getDatasetGraphTDB(newDs.asDatasetGraph());
      final AuthIndexRegistry.Snapshot cachedNewV1 =
          new AuthIndexRegistry.Snapshot(newTdb, 1L, 0L, null);

      // Reader 1 on retired pre-compaction (old, 0) while active TDB is now new: MUST NOT replace
      // (new, 1)
      assertFalse(AuthIndexRegistry.shouldCache(cachedNewV1, oldTdb, newTdb, 0L, 0L, 0L));
      // Reader 3 on (new, 0) while cache still holds (new, 1): MUST NOT regress to (new, 0)
      assertFalse(AuthIndexRegistry.shouldCache(cachedNewV1, newTdb, newTdb, 0L, 0L, 0L));
      // Newer snapshot (new, 2) on active TDB: allowed to advance the cache
      assertTrue(AuthIndexRegistry.shouldCache(cachedNewV1, newTdb, newTdb, 2L, 0L, 0L));
      // First reader on active compacted instance replacing an older instance's cache entry:
      // allowed
      final AuthIndexRegistry.Snapshot cachedOldV5 =
          new AuthIndexRegistry.Snapshot(oldTdb, 5L, 0L, null);
      assertTrue(AuthIndexRegistry.shouldCache(cachedOldV5, newTdb, newTdb, 0L, 0L, 0L));
    } finally {
      oldDs.close();
      newDs.close();
    }
  }

  @Test
  void registersBlankNodeEntityObjectsAndArbitraryDepthNestedColumnTagsAndOwnership() {
    final Dataset dataset = TDB2Factory.connectDataset(tempDir.resolve("tdb-deep").toString());
    try {
      final String tableDeep = BASE + "entity/table/deadbeef-0000-0000-0000-000000000001";
      final String tableBnodeOnly = BASE + "entity/table/deadbeef-0000-0000-0000-000000000002";
      final String tagPii = BASE + "entity/tag/deadbeef-0000-0000-0000-000000000099";
      final Node bnode = NodeFactory.createBlankNode("b0");

      dataset.begin(ReadWrite.WRITE);
      try {
        final DatasetGraph dsg = dataset.asDatasetGraph();
        // Entity appearing ONLY as object of a blank-node subject triple
        dsg.add(
            GRAPH,
            bnode,
            NodeFactory.createURI(OM + "references"),
            NodeFactory.createURI(tableBnodeOnly));

        // 10-level deep nested column hierarchy (past old depth 8 cap)
        String parent = tableDeep;
        String deepestCol = null;
        for (int depth = 1; depth <= 10; depth++) {
          final String col = BASE + "column/svc.db.schema.deep.c" + depth;
          add(dsg, parent, depth == 1 ? OM + "hasColumn" : OM + "hasChildColumn", col);
          parent = col;
          deepestCol = col;
        }
        add(dsg, deepestCol, OM + "hasTag", tagPii);
        addLiteral(dsg, tagPii, OM + "tagFQN", "PII.Sensitive");
        dataset.commit();
      } finally {
        dataset.end();
      }

      dataset.begin(ReadWrite.READ);
      try {
        final DatasetGraph dsg = dataset.asDatasetGraph();
        final DatasetGraphTDB tdb = TDBInternal.getDatasetGraphTDB(dsg);
        final AuthIndex index = AuthIndex.build(dsg, tdb);
        final NodeTable nodeTable = tdb.getQuadTable().getNodeTupleTable().getNodeTable();

        // Blank-node entity object must be registered in controlled NodeIds so FALSE hides it
        final AuthIndex.AuthDecision denyAll = index.evaluate(PolicyAst.FALSE);
        assertFalse(denyAll.allowsUri(tableBnodeOnly));
        final Tuple<NodeId> bnodeTuple =
            TupleFactory.tuple(
                nodeTable.getNodeIdForNode(GRAPH),
                nodeTable.getNodeIdForNode(bnode),
                nodeTable.getNodeIdForNode(NodeFactory.createURI(OM + "references")),
                nodeTable.getNodeIdForNode(NodeFactory.createURI(tableBnodeOnly)));
        assertFalse(denyAll.nodeIdTupleFilter().test(bnodeTuple));

        // 10th-level nested column tag must propagate to tableDeep AND inherit deny ownership
        final AuthIndex.AuthDecision denyPii =
            index.evaluate(new PolicyAst.Not(new PolicyAst.Attr("tag", "PII.Sensitive")));
        assertFalse(denyPii.allowsUri(tableDeep));
        assertFalse(denyPii.allowsUri(BASE + "column/svc.db.schema.deep.c10"));
      } finally {
        dataset.end();
      }
    } finally {
      dataset.close();
    }
  }

  private static void add(
      final DatasetGraph dsg, final String s, final String p, final String o) {
    dsg.add(
        GRAPH, NodeFactory.createURI(s), NodeFactory.createURI(p), NodeFactory.createURI(o));
  }

  private static void addLiteral(
      final DatasetGraph dsg, final String s, final String p, final String literal) {
    dsg.add(
        GRAPH,
        NodeFactory.createURI(s),
        NodeFactory.createURI(p),
        NodeFactory.createLiteralString(literal));
  }

  private static void addBool(
      final DatasetGraph dsg, final String s, final String p, final boolean value) {
    dsg.add(
        GRAPH,
        NodeFactory.createURI(s),
        NodeFactory.createURI(p),
        NodeFactory.createLiteralDT(Boolean.toString(value), XSDDatatype.XSDboolean));
  }
}

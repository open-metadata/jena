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

import org.apache.jena.query.QueryFactory;
import org.apache.jena.query.Syntax;
import org.junit.jupiter.api.Test;

/** Which ARQ patterns may run on the native TDB2 tuple filter and which need the graph wrapper. */
class PolicyFilteredQueryTest {
  private static final String PATH = "?t <urn:p>+ <urn:denied>";
  private static final String TRIPLE = "?t <urn:p> <urn:denied>";

  @Test
  void aPathInsideSemiJoinAntiJoinOrUnfoldNeedsTheWrapper() {
    assertTrue(needsWrapper("SELECT ?t WHERE { ?t a <urn:T> SEMIJOIN { " + PATH + " } }"));
    assertTrue(needsWrapper("SELECT ?t WHERE { ?t a <urn:T> ANTIJOIN { " + PATH + " } }"));
    assertTrue(
        needsWrapper(
            "SELECT ?t WHERE { ?t a <urn:T> UNFOLD(IF(EXISTS { "
                + PATH
                + " }, \"a\", \"b\") AS ?v) }"));
  }

  @Test
  void plainTriplesInsideSemiJoinAntiJoinAndUnfoldStayOnTheTupleFilter() {
    assertFalse(needsWrapper("SELECT ?t WHERE { ?t a <urn:T> SEMIJOIN { " + TRIPLE + " } }"));
    assertFalse(needsWrapper("SELECT ?t WHERE { ?t a <urn:T> ANTIJOIN { " + TRIPLE + " } }"));
    assertFalse(needsWrapper("SELECT ?t ?v WHERE { ?t a <urn:T> UNFOLD(\"a\" AS ?v) }"));
  }

  /** Version 2 understands OWNER_IN_TEAM; OpenMetadata sends that leaf only to such a server. */
  @Test
  void advertisesTheOwnerInTeamProtocolVersion() {
    assertEquals("2", PolicyFilteredQuery.POLICY_AST_PROTOCOL_VERSION);
    assertEquals("X-OpenMetadata-Policy-Inexact", PolicyFilteredQuery.POLICY_INEXACT_HEADER);
  }

  private static boolean needsWrapper(final String sparql) {
    return PolicyFilteredQuery.requiresGraphWrapper(QueryFactory.create(sparql, Syntax.syntaxARQ));
  }
}

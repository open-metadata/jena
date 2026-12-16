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

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.atlas.lib.tuple.Tuple;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.query.QueryCancelledException;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.apache.jena.tdb2.store.NodeId;
import org.apache.jena.tdb2.store.nodetable.NodeTable;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.SKOS;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Immutable in-memory inverted attribute bitset index built over a dataset snapshot. Evaluates
 * canonical {@link PolicyAst} expressions in microseconds and produces both a {@link Quad}
 * predicate (universal path) and a TDB2 {@link NodeId} tuple predicate (scan-level fast path).
 */
public final class AuthIndex {
  private static final Logger LOG = LoggerFactory.getLogger(AuthIndex.class);
  /** Distinct team sets whose member expansion one snapshot keeps. */
  static final int MAX_TEAM_EXPANSIONS = 256;
  static final Duration MISMATCH_WARNING_INTERVAL = Duration.ofMinutes(5);
  private static final Map<List<String>, Long> LAST_MISMATCH_WARNING =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<List<String>, Long> eldest) {
          return size() > MAX_TEAM_EXPANSIONS;
        }
      };
  static final String OM_NS = "https://open-metadata.org/ontology/";
  private static final String PROV_WAS_ATTRIBUTED_TO = "http://www.w3.org/ns/prov#wasAttributedTo";
  private static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";

  private static final String OM_HAS_OWNER = OM_NS + "hasOwner";
  private static final String OM_BELONGS_TO_DOMAIN = OM_NS + "belongsToDomain";
  private static final String OM_DOMAIN_FQN = OM_NS + "domainFqn";
  private static final String OM_FQN = OM_NS + "fullyQualifiedName";
  private static final String OM_HAS_TAG = OM_NS + "hasTag";
  private static final String OM_HAS_GLOSSARY_TERM = OM_NS + "hasGlossaryTerm";
  private static final String OM_HAS_TIER = OM_NS + "hasTier";
  private static final String OM_POLICY_TAG_FQN = OM_NS + "policyTagFQN";
  private static final String OM_TAG_FQN = OM_NS + "tagFQN";
  private static final String OM_HAS_REVIEWER = OM_NS + "hasReviewer";
  private static final String OM_REVIEWERS = OM_NS + "reviewers";
  private static final String OM_HAS_CERTIFICATION = OM_NS + "hasCertification";
  private static final String OM_BELONGS_TO_SERVICE = OM_NS + "belongsToService";
  private static final String OM_HAS_SERVICE_TYPE = OM_NS + "hasServiceType";
  private static final String OM_SERVICE_TYPE = OM_NS + "serviceType";
  private static final String OM_SERVICE_NAME = OM_NS + "serviceName";
  private static final String OM_SERVICE_ENV = OM_NS + "serviceEnvironment";
  private static final String OM_ENVIRONMENT = OM_NS + "environment";
  private static final String OM_IS_ADMIN = OM_NS + "isAdmin";
  private static final String OM_IS_BOT = OM_NS + "isBot";
  /**
   * {@code <team> om:has <user>} mirrors OpenMetadata's membership rows edge by edge. A user's
   * {@code om:memberOf} and a team's {@code om:hasMember} come from entity snapshots that lag a
   * change made through the other entity, so they are not read as membership.
   */
  private static final String OM_HAS = OM_NS + "has";
  private static final Node KNOWLEDGE_GRAPH =
      NodeFactory.createURI("https://open-metadata.org/graph/knowledge");
  private static final String USER_TYPE = "user";
  private static final String TEAM_TYPE = "team";

  private static final Set<String> TAG_LINK_PREDICATES =
      Set.of(OM_HAS_TAG, OM_HAS_GLOSSARY_TERM, OM_HAS_TIER);

  private static final Set<String> CHILD_TAG_PROPAGATION_PREDICATES =
      Set.of(
          OM_NS + "hasColumn",
          OM_NS + "hasChildColumn",
          OM_NS + "hasTask",
          OM_NS + "hasField");

  private static final Set<String> OWNED_SUBRESOURCE_PREDICATES =
      Set.of(
          OM_NS + "hasColumn",
          OM_NS + "hasChildColumn",
          OM_NS + "hasTask",
          OM_NS + "hasField",
          OM_NS + "hasLifeCycle",
          OM_NS + "lifecycleCreated",
          OM_NS + "lifecycleUpdated",
          OM_NS + "lifecycleAccessed",
          OM_NS + "hasCustomProperty",
          OM_NS + "hasExtension",
          OM_NS + "hasExtensionProperty",
          OM_NS + "hasProfile",
          OM_NS + "hasColumnProfile",
          OM_NS + "hasTableConstraint",
          OM_NS + "hasConstraint",
          OM_NS + "hasConstraintMember",
          OM_NS + "hasConstrainedColumn",
          "http://www.w3.org/ns/dqv#hasQualityMeasurement",
          OM_NS + "hasTestResult",
          OM_NS + "hasResultValue",
          OM_NS + "hasOpenIncident",
          OM_NS + "hasLineageDetails",
          OM_NS + "hasColumnLineage");

  /** Checks the deadline once every 4096 quads, which costs nothing measurable per quad. */
  private static final long DEADLINE_CHECK_INTERVAL = 4095;

  /**
   * Checks the deadline once every 64 members during an expansion: one OR reads up to {@code
   * entityCount / 64} words, about 1.5 ms per 64 members at a million entities.
   */
  private static final long EXPANSION_DEADLINE_CHECK_INTERVAL = 63;

  private final int entityCount;
  private final Map<Node, Set<Integer>> controlledNodes;
  private final Map<NodeId, Set<Integer>> controlledNodeIds;
  private final Map<String, Map<String, BitSet>> invertedIndex;
  private final Map<String, Set<String>> teamMembers;
  /**
   * One future per team set: the lock guards only this map, so expanding one team set does not
   * hold up reads of another, and a second read of the same set waits for the expansion in flight.
   */
  private final Map<List<String>, CompletableFuture<TeamExpansion>> teamExpansions =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(
            final Map.Entry<List<String>, CompletableFuture<TeamExpansion>> eldest) {
          return size() > MAX_TEAM_EXPANSIONS;
        }
      };

  private AuthIndex(
      final int entityCount,
      final Map<Node, Set<Integer>> controlledNodes,
      final Map<NodeId, Set<Integer>> controlledNodeIds,
      final Map<String, Map<String, BitSet>> invertedIndex,
      final Map<String, Set<String>> teamMembers) {
    this.entityCount = entityCount;
    this.controlledNodes = controlledNodes;
    this.controlledNodeIds = controlledNodeIds;
    this.invertedIndex = invertedIndex;
    this.teamMembers = teamMembers;
  }

  /**
   * The member user ids the graph holds for a sorted team set, their digest, and the rows those
   * teams and members own. Computed once per team set and snapshot.
   */
  private record TeamExpansion(String memberDigest, int memberCount, BitSet owned) {}

  /** Mutable state of one evaluation: whether any leaf fell back to its fail-closed bound. */
  private static final class Evaluation {
    private final QueryDeadline deadline;
    private boolean inexact;

    private Evaluation(final QueryDeadline deadline) {
      this.deadline = deadline;
    }
  }

  /** Builds a fresh snapshot from the dataset inside the caller's active read transaction. */
  public static AuthIndex build(final DatasetGraph dataset, final DatasetGraphTDB tdb) {
    return build(dataset, tdb, QueryDeadline.NONE);
  }

  /** As {@link #build(DatasetGraph, DatasetGraphTDB)}, abandoning the scan at {@code deadline}. */
  static AuthIndex build(
      final DatasetGraph dataset, final DatasetGraphTDB tdb, final QueryDeadline deadline) {
    final Collector collector = new Collector(tdb);
    final Iterator<Quad> quads = dataset.find();
    try {
      long scanned = 0;
      while (quads.hasNext()) {
        if ((++scanned & DEADLINE_CHECK_INTERVAL) == 0) {
          deadline.check();
        }
        collector.accept(quads.next());
      }
      deadline.check();
    } finally {
      Iter.close(quads);
    }
    return collector.finish();
  }

  public int entityCount() {
    return entityCount;
  }

  public boolean supportsNodeIdFiltering() {
    return controlledNodeIds != null;
  }

  public BitSet evaluateBitSet(final PolicyAst ast) {
    return evaluateBitSet(ast, false, new Evaluation(QueryDeadline.NONE));
  }

  public AuthDecision evaluate(final PolicyAst ast) {
    return evaluate(ast, QueryDeadline.NONE);
  }

  /** As {@link #evaluate(PolicyAst)}, giving up a team set's expansion at {@code deadline}. */
  AuthDecision evaluate(final PolicyAst ast, final QueryDeadline deadline) {
    final AuthDecision decision;
    if (ast instanceof PolicyAst.True) {
      decision = AuthDecision.allowAll(this);
    } else {
      final Evaluation evaluation = new Evaluation(deadline);
      final BitSet allowed = evaluateBitSet(ast, false, evaluation);
      decision = new AuthDecision(this, allowed, false, evaluation.inexact);
    }
    return decision;
  }

  /** {@code negated} is true under an odd number of enclosing NOTs. */
  private BitSet evaluateBitSet(
      final PolicyAst ast, final boolean negated, final Evaluation evaluation) {
    final BitSet result =
        switch (ast) {
          case PolicyAst.True ignored -> allEntities();
          case PolicyAst.False ignored -> new BitSet();
          case PolicyAst.Attr attr -> lookup(attr.family(), attr.value());
          case PolicyAst.Not not -> {
            final BitSet complement = allEntities();
            complement.andNot(evaluateBitSet(not.child(), !negated, evaluation));
            yield complement;
          }
          case PolicyAst.And and -> evaluateAnd(and.children(), negated, evaluation);
          case PolicyAst.Or or -> evaluateOr(or.children(), negated, evaluation);
          case PolicyAst.OwnerInTeam leaf -> evaluateOwnerInTeam(leaf, negated, evaluation);
        };
    return result;
  }

  /**
   * The rows the teams or their members own, when the graph's members digest to the members
   * OpenMetadata read from its database. Otherwise the graph is behind, and the leaf takes the
   * bound that can only narrow the result: the teams' own rows, or under a NOT every owned row.
   */
  private BitSet evaluateOwnerInTeam(
      final PolicyAst.OwnerInTeam leaf, final boolean negated, final Evaluation evaluation) {
    final List<String> teams = canonicalTeams(leaf.teams());
    final TeamExpansion expansion = expansionOf(teams, evaluation.deadline);
    final BitSet result;
    if (expansion.memberDigest().equals(leaf.members())) {
      result = (BitSet) expansion.owned().clone();
    } else {
      evaluation.inexact = true;
      warnAboutMismatch(teams, expansion);
      result = negated ? entitiesWithAnOwner() : ownedByAny(teams);
    }
    return result;
  }

  private static List<String> canonicalTeams(final List<String> teams) {
    return teams.stream().map(team -> team.toLowerCase(Locale.ROOT)).distinct().sorted().toList();
  }

  /**
   * The cached expansion, or this read's own. A read that finds another read's expansion in flight
   * waits for it until its own deadline; if that one was cancelled, it expands the set itself.
   */
  private TeamExpansion expansionOf(final List<String> teams, final QueryDeadline deadline) {
    TeamExpansion expansion = null;
    while (expansion == null) {
      final ExpansionClaim claim = claim(teams);
      expansion =
          claim.owned()
              ? expandAndPublish(teams, claim.future(), deadline)
              : awaitExpansion(claim.future(), deadline);
    }
    return expansion;
  }

  private record ExpansionClaim(CompletableFuture<TeamExpansion> future, boolean owned) {}

  private ExpansionClaim claim(final List<String> teams) {
    synchronized (teamExpansions) {
      final CompletableFuture<TeamExpansion> existing = teamExpansions.get(teams);
      final ExpansionClaim claim;
      if (existing == null) {
        final CompletableFuture<TeamExpansion> created = new CompletableFuture<>();
        teamExpansions.put(teams, created);
        claim = new ExpansionClaim(created, true);
      } else {
        claim = new ExpansionClaim(existing, false);
      }
      return claim;
    }
  }

  /** A failed expansion, a cancelled one among them, is not cached: the next read starts over. */
  private TeamExpansion expandAndPublish(
      final List<String> teams,
      final CompletableFuture<TeamExpansion> future,
      final QueryDeadline deadline) {
    try {
      final TeamExpansion expansion = expand(teams, deadline);
      future.complete(expansion);
      return expansion;
    } catch (RuntimeException | Error failure) {
      synchronized (teamExpansions) {
        teamExpansions.remove(teams, future);
      }
      future.completeExceptionally(failure);
      throw failure;
    }
  }

  /** Null when the expansion this read waited for failed, so the caller claims the set again. */
  private static TeamExpansion awaitExpansion(
      final CompletableFuture<TeamExpansion> future, final QueryDeadline deadline) {
    TeamExpansion expansion;
    try {
      expansion = future.get(Math.max(0, deadline.remainingNanos()), TimeUnit.NANOSECONDS);
    } catch (ExecutionException failed) {
      expansion = null;
    } catch (TimeoutException timedOut) {
      throw new QueryCancelledException();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new QueryCancelledException();
    }
    return expansion;
  }

  /**
   * ORs each member's stored owner bitset into one accumulator, without copying it, and checks the
   * deadline every {@code EXPANSION_DEADLINE_CHECK_INTERVAL + 1} members.
   */
  private TeamExpansion expand(final List<String> teams, final QueryDeadline deadline) {
    deadline.check();
    final Set<String> members = new HashSet<>();
    teams.forEach(team -> members.addAll(teamMembers.getOrDefault(team, Set.of())));
    final BitSet owned = ownedByAny(teams);
    long ored = 0;
    for (final String member : members) {
      if ((++ored & EXPANSION_DEADLINE_CHECK_INTERVAL) == 0) {
        deadline.check();
      }
      orOwnedBy(owned, member);
    }
    return new TeamExpansion(MembershipDigest.of(members), members.size(), owned);
  }

  private BitSet ownedByAny(final Collection<String> owners) {
    final BitSet owned = new BitSet(entityCount);
    owners.forEach(owner -> orOwnedBy(owned, owner));
    return owned;
  }

  /** The stored bitset is shared by every evaluation of this snapshot, so it is only read. */
  private void orOwnedBy(final BitSet target, final String owner) {
    final Map<String, BitSet> owners = invertedIndex.get("owner");
    final BitSet stored = owners == null ? null : owners.get(owner);
    if (stored != null) {
      target.or(stored);
    }
  }

  private BitSet entitiesWithAnOwner() {
    final BitSet owned = allEntities();
    owned.andNot(lookup("noOwner", "true"));
    return owned;
  }

  private static void warnAboutMismatch(final List<String> teams, final TeamExpansion expansion) {
    if (shouldWarnAboutMismatch(teams, System.nanoTime())) {
      LOG.warn(
          "The graph's {} members of {} team(s) starting with {} differ from OpenMetadata's;"
              + " only the teams' own rows match until the graph catches up",
          expansion.memberCount(),
          teams.size(),
          teams.getFirst());
    }
  }

  /**
   * Every write builds a new snapshot, so a per-snapshot warning would repeat on every write while
   * one team set stays stale: warn once per team set and interval instead.
   */
  static boolean shouldWarnAboutMismatch(final List<String> teams, final long nowNanos) {
    synchronized (LAST_MISMATCH_WARNING) {
      final Long last = LAST_MISMATCH_WARNING.get(teams);
      final boolean warn =
          last == null || nowNanos - last >= MISMATCH_WARNING_INTERVAL.toNanos();
      if (warn) {
        LAST_MISMATCH_WARNING.put(teams, nowNanos);
      }
      return warn;
    }
  }

  int teamExpansionCount() {
    synchronized (teamExpansions) {
      return teamExpansions.size();
    }
  }

  boolean isUriAllowed(final String uri, final BitSet allowed) {
    return isNodeAllowed(NodeFactory.createURI(uri), allowed);
  }

  boolean isNodeAllowed(final Node node, final BitSet allowed) {
    if (node == null) {
      return true;
    }
    if (isOpaqueJson(node)) {
      return false;
    }
    final Set<Integer> owners = controlledNodes.get(node);
    if (owners == null && node.isURI() && EntityUriClassifier.parse(node.getURI()) != null) {
      return false;
    }
    return ownersAllowed(owners, allowed);
  }

  boolean isNodeIdAllowed(final NodeId nodeId, final BitSet allowed) {
    return ownersAllowed(controlledNodeIds.get(nodeId), allowed);
  }

  private static boolean isOpaqueJson(final Node node) {
    if (!node.isLiteral()) {
      return false;
    }
    // The writer also serializes nested references as plain xsd:string values.
    final String text = node.getLiteralLexicalForm().stripLeading();
    return text.startsWith("{")
        || text.startsWith("[")
        || RDF.dtRDFJSON.getURI().equals(node.getLiteralDatatypeURI());
  }

  private static boolean ownersAllowed(final Set<Integer> owners, final BitSet allowed) {
    if (owners == null) {
      return true;
    }
    for (final int owner : owners) {
      if (owner < 0 || !allowed.get(owner)) {
        return false;
      }
    }
    return !owners.isEmpty();
  }

  private BitSet evaluateAnd(
      final List<PolicyAst> children, final boolean negated, final Evaluation evaluation) {
    BitSet acc = null;
    for (final PolicyAst child : children) {
      final BitSet next = evaluateBitSet(child, negated, evaluation);
      if (acc == null) {
        acc = next;
      } else {
        acc.and(next);
      }
      if (acc.isEmpty()) {
        break;
      }
    }
    return acc == null ? new BitSet() : acc;
  }

  private BitSet evaluateOr(
      final List<PolicyAst> children, final boolean negated, final Evaluation evaluation) {
    final BitSet acc = new BitSet(entityCount);
    for (final PolicyAst child : children) {
      acc.or(evaluateBitSet(child, negated, evaluation));
      if (acc.cardinality() == entityCount) {
        break;
      }
    }
    return acc;
  }

  private BitSet lookup(final String family, final String value) {
    final Map<String, BitSet> values = invertedIndex.get(family);
    final String normalized = normalizeAttributeValue(family, value);
    final BitSet stored = values == null ? null : values.get(normalized);
    return stored == null ? new BitSet() : (BitSet) stored.clone();
  }

  private static String normalizeAttributeValue(final String family, final String value) {
    return ("svcType".equals(family) || "svcEnv".equals(family)) && value != null
        ? value.toLowerCase(Locale.ROOT)
        : value;
  }

  private BitSet allEntities() {
    final BitSet all = new BitSet(entityCount);
    all.set(0, entityCount);
    return all;
  }

  /** Evaluated authorization decision for a single request. */
  public static final class AuthDecision {
    private final AuthIndex index;
    private final BitSet allowed;
    private final boolean allowAll;
    private final boolean inexact;

    private AuthDecision(
        final AuthIndex index,
        final BitSet allowed,
        final boolean allowAll,
        final boolean inexact) {
      this.index = index;
      this.allowed = allowed;
      this.allowAll = allowAll;
      this.inexact = inexact;
    }

    private static AuthDecision allowAll(final AuthIndex index) {
      return new AuthDecision(index, null, true, false);
    }

    /**
     * True when an {@code OWNER_IN_TEAM} leaf found the graph's members out of date and fell back
     * to a narrower bound, so rows OpenMetadata would allow may be missing.
     */
    public boolean isInexact() {
      return inexact;
    }

    public boolean isAllowAll() {
      return allowAll;
    }

    public int allowedEntityCount() {
      return allowAll ? index.entityCount : allowed.cardinality();
    }

    public boolean allowsUri(final String uri) {
      return allowAll || index.isUriAllowed(uri, allowed);
    }

    public boolean allowsQuad(final Quad quad) {
      final boolean permitted;
      if (allowAll) {
        permitted = true;
      } else {
        permitted =
            index.isNodeAllowed(quad.getSubject(), allowed)
                && index.isNodeAllowed(quad.getObject(), allowed);
      }
      return permitted;
    }

    public Predicate<Quad> quadFilter() {
      return this::allowsQuad;
    }

    public Predicate<Tuple<NodeId>> nodeIdTupleFilter() {
      if (!index.supportsNodeIdFiltering()) {
        throw new IllegalStateException("AuthIndex was not built against a TDB2 dataset");
      }
      final Predicate<Tuple<NodeId>> filter;
      if (allowAll) {
        filter = tuple -> true;
      } else {
        filter =
            tuple -> {
              final int subjectIndex = tuple.len() == 4 ? 1 : 0;
              final int objectIndex = subjectIndex + 2;
              return index.isNodeIdAllowed(tuple.get(subjectIndex), allowed)
                  && index.isNodeIdAllowed(tuple.get(objectIndex), allowed);
            };
      }
      return filter;
    }
  }

  private static final class Collector {
    private final Map<String, Integer> entityIds = new HashMap<>();
    private final Map<String, Map<String, BitSet>> inverted = new HashMap<>();
    private final BitSet entitiesWithOwner = new BitSet();
    private final BitSet entitiesWithDomain = new BitSet();

    private final Map<String, Set<String>> resourceFqns = new HashMap<>();
    private final Map<String, Set<String>> resourceLabels = new HashMap<>();
    private final Map<String, Set<String>> resourceTagFqns = new HashMap<>();
    private final Map<String, Set<String>> resourceTagLinks = new HashMap<>();
    private final Map<String, Set<String>> resourceServiceTypes = new HashMap<>();
    private final Map<String, Set<String>> resourceEnvironments = new HashMap<>();

    private final Map<String, Set<Integer>> termsByGlossary = new HashMap<>();
    private final Map<String, Set<EntityUriClassifier.EntityIdentity>> glossaryOwners =
        new HashMap<>();
    private final Map<Integer, Set<String>> entityDomainUris = new HashMap<>();
    private final Map<Integer, Set<String>> entityDomainLiterals = new HashMap<>();
    private final Map<Integer, Set<String>> entityTagUris = new HashMap<>();
    private final Map<Integer, Set<String>> entityTagLiterals = new HashMap<>();
    private final Map<Integer, Set<String>> entityCertUris = new HashMap<>();
    private final Map<Integer, Set<String>> entityCertLiterals = new HashMap<>();
    private final Map<Integer, Set<String>> entityServiceUris = new HashMap<>();

    private final Map<String, Set<String>> childTagChildren = new HashMap<>();
    private final Map<String, Set<String>> teamMembers = new HashMap<>();
    private static final int UNRESOLVED_OWNER = -1;
    private final Map<Node, Set<Node>> ownedChildren = new HashMap<>();
    private final Set<Node> restrictedNodes = new HashSet<>();
    private final Set<Node> lineageNodes = new HashSet<>();

    private final NodeTable nodeTable;
    private final Map<NodeId, Set<Integer>> nodeIds = new HashMap<>();

    Collector(final DatasetGraphTDB tdb) {
      nodeTable = tdb == null ? null : tdb.getQuadTable().getNodeTupleTable().getNodeTable();
    }

    void accept(final Quad quad) {
      final Node subject = quad.getSubject();
      final Node predicate = quad.getPredicate();
      final Node object = quad.getObject();
      registerResource(subject);
      registerResource(object);
      final Integer objectEntity = object.isURI() ? registerIfEntity(object.getURI()) : null;
      if (RDF.rest.asNode().equals(predicate)
          && (object.isBlank() || object.isURI() && object.getURI().contains("/list/"))) {
        ownedChildren.computeIfAbsent(subject, ignored -> new HashSet<>()).add(object);
      }
      if (subject.isBlank()
          && (RDF.first.asNode().equals(predicate) || RDF.rest.asNode().equals(predicate))) {
        restrictedNodes.add(subject);
      }
      collectOwnershipEdge(subject, predicate, object, objectEntity);
      if (subject.isURI() && predicate.isURI()) {
        final String sUri = subject.getURI();
        final String pUri = predicate.getURI();
        final Integer sEntityId = registerIfEntity(sUri);

        collectResourceMetadata(sUri, pUri, object);
        if (object.isURI() && KNOWLEDGE_GRAPH.equals(quad.getGraph())) {
          collectMembership(sUri, pUri, object.getURI());
        }
        if (object.isURI() && CHILD_TAG_PROPAGATION_PREDICATES.contains(pUri)) {
          addToSetMap(childTagChildren, sUri, object.getURI());
        }
        if (sEntityId != null) {
          collectEntityAttribute(sUri, sEntityId, pUri, object);
        }
      }
    }

    /**
     * Records that {@code object} belongs to {@code subject}, for URI and blank subjects alike, so
     * ownership reaches resources nested at any depth (for example a column profile's blank node
     * under a table profile's blank node). A blank node is private to whoever links to it; a
     * non-entity URI belongs to its subject through a recognized sub-resource predicate.
     */
    private void collectOwnershipEdge(
        final Node subject, final Node predicate, final Node object, final Integer objectEntity) {
      if ((subject.isURI() || subject.isBlank()) && predicate.isURI()) {
        if (object.isBlank()) {
          ownedChildren.computeIfAbsent(subject, ignored -> new HashSet<>()).add(object);
        } else if (object.isURI()
            && objectEntity == null
            && OWNED_SUBRESOURCE_PREDICATES.contains(predicate.getURI())) {
          restrictedNodes.add(object);
          ownedChildren.computeIfAbsent(subject, ignored -> new HashSet<>()).add(object);
        }
      }
    }

    /**
     * A team's {@code om:has} user in the knowledge graph. Teams also have roles, policies and
     * personas; only user objects count. An ontology release cannot change who is a member.
     */
    private void collectMembership(final String sUri, final String pUri, final String oUri) {
      if (OM_HAS.equals(pUri)) {
        final EntityUriClassifier.EntityIdentity user = EntityUriClassifier.parse(oUri);
        final EntityUriClassifier.EntityIdentity team = EntityUriClassifier.parse(sUri);
        if (isOfType(user, USER_TYPE) && isOfType(team, TEAM_TYPE)) {
          addToSetMap(
              teamMembers,
              team.entityId().toLowerCase(Locale.ROOT),
              user.entityId().toLowerCase(Locale.ROOT));
        }
      }
    }

    private static boolean isOfType(
        final EntityUriClassifier.EntityIdentity identity, final String type) {
      return identity != null && type.equals(identity.entityType());
    }

    private void registerResource(final Node node) {
      if (node.isURI()) {
        final String uri = node.getURI();
        if (uri.contains("/column/")) {
          restrictedNodes.add(node);
        }
        if (uri.contains("/lineageDetails/")) {
          lineageNodes.add(node);
        }
        final int list = uri.lastIndexOf("/list/");
        if (list >= 0 && EntityUriClassifier.parse(uri.substring(0, list)) != null) {
          final Node owner = NodeFactory.createURI(uri.substring(0, list));
          ownedChildren.computeIfAbsent(owner, ignored -> new HashSet<>()).add(node);
          restrictedNodes.add(node);
        }
      } else if (nodeTable != null && isOpaqueJson(node)) {
        registerNodeId(node, Set.of());
      }
    }

    private void collectResourceMetadata(
        final String sUri, final String pUri, final Node object) {
      if (object.isLiteral()) {
        final String text = object.getLiteralLexicalForm();
        switch (pUri) {
          case OM_FQN -> addToSetMap(resourceFqns, sUri, text);
          case RDFS_LABEL -> addToSetMap(resourceLabels, sUri, text);
          case OM_TAG_FQN -> addToSetMap(resourceTagFqns, sUri, text);
          case OM_HAS_SERVICE_TYPE, OM_SERVICE_TYPE -> addToSetMap(resourceServiceTypes, sUri, text);
          case OM_SERVICE_ENV, OM_ENVIRONMENT -> addToSetMap(resourceEnvironments, sUri, text);
          default -> {}
        }
      } else if (object.isURI() && TAG_LINK_PREDICATES.contains(pUri)) {
        addToSetMap(resourceTagLinks, sUri, object.getURI());
      }
    }

    private void collectEntityAttribute(
        final String uri, final int entityId, final String pUri, final Node object) {
      if (OM_HAS_OWNER.equals(pUri) || PROV_WAS_ATTRIBUTED_TO.equals(pUri)) {
        if (object.isURI()) {
          final EntityUriClassifier.EntityIdentity owner =
              EntityUriClassifier.parse(object.getURI());
          if (owner != null) {
            indexOwner(owner, entityId);
            if ("glossary".equals(EntityUriClassifier.parse(uri).entityType())) {
              glossaryOwners.computeIfAbsent(uri, ignored -> new HashSet<>()).add(owner);
            }
          }
        }
      } else if ((SKOS.inScheme.getURI().equals(pUri) || (OM_NS + "glossary").equals(pUri))
          && object.isURI()
          && "glossaryTerm".equals(EntityUriClassifier.parse(uri).entityType())) {
        termsByGlossary.computeIfAbsent(object.getURI(), ignored -> new HashSet<>()).add(entityId);
      } else if (OM_BELONGS_TO_DOMAIN.equals(pUri)) {
        if (object.isURI()) {
          addToSetMap(entityDomainUris, entityId, object.getURI());
          entitiesWithDomain.set(entityId);
        } else if (object.isLiteral()) {
          addToSetMap(entityDomainLiterals, entityId, object.getLiteralLexicalForm());
          entitiesWithDomain.set(entityId);
        }
      } else if (OM_DOMAIN_FQN.equals(pUri) && object.isLiteral()) {
        addToSetMap(entityDomainLiterals, entityId, object.getLiteralLexicalForm());
        entitiesWithDomain.set(entityId);
      } else if (TAG_LINK_PREDICATES.contains(pUri)) {
        if (object.isURI()) {
          addToSetMap(entityTagUris, entityId, object.getURI());
        } else if (object.isLiteral()) {
          addToSetMap(entityTagLiterals, entityId, object.getLiteralLexicalForm());
        }
      } else if (OM_POLICY_TAG_FQN.equals(pUri) && object.isLiteral()) {
        addToSetMap(entityTagLiterals, entityId, object.getLiteralLexicalForm());
      } else if (OM_HAS_REVIEWER.equals(pUri) || OM_REVIEWERS.equals(pUri)) {
        if (object.isURI()) {
          final EntityUriClassifier.EntityIdentity reviewer =
              EntityUriClassifier.parse(object.getURI());
          if (reviewer != null) {
            index("reviewer", reviewer.entityId(), entityId);
          }
        }
      } else if (OM_HAS_CERTIFICATION.equals(pUri)) {
        if (object.isURI()) {
          addToSetMap(entityCertUris, entityId, object.getURI());
        } else if (object.isLiteral()) {
          addToSetMap(entityCertLiterals, entityId, object.getLiteralLexicalForm());
        }
      } else if (OM_BELONGS_TO_SERVICE.equals(pUri) && object.isURI()) {
        addToSetMap(entityServiceUris, entityId, object.getURI());
      } else if ((OM_HAS_SERVICE_TYPE.equals(pUri) || OM_SERVICE_TYPE.equals(pUri))
          && object.isLiteral()) {
        index("svcType", object.getLiteralLexicalForm(), entityId);
      } else if (OM_SERVICE_NAME.equals(pUri) && object.isLiteral()) {
        index("svcName", object.getLiteralLexicalForm(), entityId);
      } else if ((OM_SERVICE_ENV.equals(pUri) || OM_ENVIRONMENT.equals(pUri))
          && object.isLiteral()) {
        index("svcEnv", object.getLiteralLexicalForm(), entityId);
      } else if (OM_IS_ADMIN.equals(pUri) && isTrueLiteral(object)) {
        index("isAdmin", "true", entityId);
      } else if (OM_IS_BOT.equals(pUri) && isTrueLiteral(object)) {
        index("isBot", "true", entityId);
      }
    }

    private void indexOwner(final EntityUriClassifier.EntityIdentity owner, final int entityId) {
      index("owner", owner.entityId(), entityId);
      index("ownerType", owner.entityType(), entityId);
      entitiesWithOwner.set(entityId);
    }

    private Integer registerIfEntity(final String uri) {
      final EntityUriClassifier.EntityIdentity identity = EntityUriClassifier.parse(uri);
      final Integer id;
      if (identity == null || "column".equals(identity.entityType())) {
        id = null;
      } else {
        id =
            entityIds.computeIfAbsent(
                uri,
                ignored -> {
                  final int assigned = entityIds.size();
                  index("type", identity.entityType(), assigned);
                  return assigned;
                });
      }
      return id;
    }

    AuthIndex finish() {
      final int totalEntities = entityIds.size();
      // ResourceContext.getOwners includes both the term's own owners and its glossary's owners.
      termsByGlossary.forEach(
          (glossary, terms) -> {
            for (final var owner : glossaryOwners.getOrDefault(glossary, Set.of())) {
              terms.forEach(term -> indexOwner(owner, term));
            }
          });
      indexSelfAttributes();
      indexComplement("noOwner", entitiesWithOwner, totalEntities);
      indexComplement("noDomain", entitiesWithDomain, totalEntities);
      resolveDomains();
      resolveTags();
      resolveChildTags();
      resolveCertifications();
      resolveServices();

      final Map<Node, Set<Integer>> controlledNodes = buildControlledNodes();
      if (nodeTable != null) {
        controlledNodes.forEach(this::registerNodeId);
      }
      return new AuthIndex(
          totalEntities,
          controlledNodes,
          nodeTable == null ? null : Map.copyOf(nodeIds),
          inverted,
          Map.copyOf(teamMembers));
    }

    /**
     * Mirrors {@code ResourceContext}: a user is its own owner, a domain is its own domain and a
     * service is its own service, so ownership, domain and service conditions decide the same way
     * for these entities as they do on a direct read.
     */
    private void indexSelfAttributes() {
      entityIds.forEach(
          (uri, entityId) -> {
            final EntityUriClassifier.EntityIdentity identity = EntityUriClassifier.parse(uri);
            final String type = identity.entityType();
            if ("user".equals(type)) {
              indexOwner(identity, entityId);
            } else if ("domain".equals(type)) {
              addToSetMap(entityDomainUris, entityId, uri);
              entitiesWithDomain.set(entityId);
            } else if (type.endsWith("Service")) {
              addToSetMap(entityServiceUris, entityId, uri);
            }
          });
    }

    private void indexComplement(
        final String family, final BitSet present, final int totalEntities) {
      final BitSet missing = new BitSet(totalEntities);
      missing.set(0, totalEntities);
      missing.andNot(present);
      if (!missing.isEmpty()) {
        inverted.computeIfAbsent(family, ignored -> new HashMap<>()).put("true", missing);
      }
    }

    private void resolveDomains() {
      entityDomainUris.forEach(
          (entityId, domainUris) -> {
            for (final String domainUri : domainUris) {
              for (final String fqn : resourceFqns.getOrDefault(domainUri, Set.of())) {
                indexDomainFqn(entityId, fqn);
              }
            }
          });
      entityDomainLiterals.forEach(
          (entityId, fqns) -> {
            for (final String fqn : fqns) {
              indexDomainFqn(entityId, fqn);
            }
          });
    }

    private void indexDomainFqn(final int entityId, final String fqn) {
      index("domain", fqn, entityId);
      for (final String prefix : EntityUriClassifier.domainTreePrefixes(fqn)) {
        index("domainTree", prefix, entityId);
      }
    }

    private void resolveTags() {
      entityTagUris.forEach(
          (entityId, tagUris) -> {
            for (final String tagUri : tagUris) {
              for (final String tagFqn : resolveTagFqns(tagUri)) {
                index("tag", tagFqn, entityId);
              }
            }
          });
      entityTagLiterals.forEach(
          (entityId, tagFqns) -> {
            for (final String tagFqn : tagFqns) {
              index("tag", tagFqn, entityId);
            }
          });
    }

    private void resolveChildTags() {
      entityIds.forEach(
          (entityUri, entityId) -> {
            final Set<String> directChildren = childTagChildren.get(entityUri);
            if (directChildren != null && !directChildren.isEmpty()) {
              final Set<String> visited = new HashSet<>();
              final Deque<String> queue = new ArrayDeque<>();
              for (final String child : directChildren) {
                if (visited.add(child)) {
                  queue.addLast(child);
                }
              }
              while (!queue.isEmpty()) {
                final String current = queue.removeFirst();
                for (final String tagUri : resourceTagLinks.getOrDefault(current, Set.of())) {
                  for (final String tagFqn : resolveTagFqns(tagUri)) {
                    index("tag", tagFqn, entityId);
                  }
                }
                for (final String next : childTagChildren.getOrDefault(current, Set.of())) {
                  if (visited.add(next)) {
                    queue.addLast(next);
                  }
                }
              }
            }
          });
    }

    private void resolveCertifications() {
      entityCertUris.forEach(
          (entityId, certUris) -> {
            for (final String certUri : certUris) {
              for (final String tagFqn : resolveTagFqns(certUri)) {
                index("cert", tagFqn, entityId);
              }
            }
          });
      entityCertLiterals.forEach(
          (entityId, certFqns) -> {
            for (final String certFqn : certFqns) {
              index("cert", certFqn, entityId);
            }
          });
    }

    private void resolveServices() {
      entityServiceUris.forEach(
          (entityId, serviceUris) -> {
            for (final String serviceUri : serviceUris) {
              for (final String svcType :
                  resourceServiceTypes.getOrDefault(serviceUri, Set.of())) {
                index("svcType", svcType, entityId);
              }
              for (final String svcName : resourceLabels.getOrDefault(serviceUri, Set.of())) {
                index("svcName", svcName, entityId);
              }
              for (final String svcFqn : resourceFqns.getOrDefault(serviceUri, Set.of())) {
                index("svcName", svcFqn, entityId);
              }
              for (final String svcEnv :
                  resourceEnvironments.getOrDefault(serviceUri, Set.of())) {
                index("svcEnv", svcEnv, entityId);
              }
              for (final String tagUri : resourceTagLinks.getOrDefault(serviceUri, Set.of())) {
                for (final String tagFqn : resolveTagFqns(tagUri)) {
                  index("svcTag", tagFqn, entityId);
                }
              }
              // A service's own om:policyTagFQN literals are its tags too.
              final Integer serviceId = entityIds.get(serviceUri);
              if (serviceId != null) {
                for (final String tagFqn : entityTagLiterals.getOrDefault(serviceId, Set.of())) {
                  index("svcTag", tagFqn, entityId);
                }
              }
            }
          });
    }

    private Set<String> resolveTagFqns(final String tagUri) {
      final Set<String> direct = resourceTagFqns.get(tagUri);
      final Set<String> resolved;
      if (direct != null && !direct.isEmpty()) {
        resolved = direct;
      } else {
        resolved = resourceFqns.getOrDefault(tagUri, Set.of());
      }
      return resolved;
    }

    private Map<Node, Set<Integer>> buildControlledNodes() {
      final Map<Node, Set<Integer>> controlled = new HashMap<>();
      if (!lineageNodes.isEmpty()) {
        linkLineageEndpoints(controlled);
      }
      entityIds.forEach((uri, id) -> propagateOwner(controlled, NodeFactory.createURI(uri), id));
      restrictedNodes.forEach(node -> controlled.putIfAbsent(node, Set.of()));
      return Map.copyOf(controlled);
    }

    private void linkLineageEndpoints(final Map<Node, Set<Integer>> controlled) {
      final Map<String, Set<Node>> endpoints = new HashMap<>();
      entityIds
          .keySet()
          .forEach(
              uri -> {
                final String key =
                    uri.substring(0, uri.lastIndexOf("/entity/") + 1)
                        + EntityUriClassifier.parse(uri).entityId();
                endpoints
                    .computeIfAbsent(key, ignored -> new HashSet<>())
                    .add(NodeFactory.createURI(uri));
              });
      for (final Node detail : lineageNodes) {
        final String uri = detail.getURI();
        final int marker = uri.lastIndexOf("/lineageDetails/");
        final String base = uri.substring(0, marker + 1);
        final String[] ids = uri.substring(marker + "/lineageDetails/".length()).split("/", 3);
        if (ids.length < 2
            || !endpoints.containsKey(base + ids[0])
            || !endpoints.containsKey(base + ids[1])) {
          propagateOwner(controlled, detail, UNRESOLVED_OWNER);
        } else {
          for (int i = 0; i < 2; i++) {
            for (final Node endpoint : endpoints.get(base + ids[i])) {
              ownedChildren.computeIfAbsent(endpoint, ignored -> new HashSet<>()).add(detail);
              }
          }
        }
      }
    }

    private void propagateOwner(
        final Map<Node, Set<Integer>> controlled, final Node root, final int id) {
      final Deque<Node> pending = new ArrayDeque<>();
      final Set<Integer> single = Set.of(id);
      pending.add(root);
      while (!pending.isEmpty()) {
        final Node node = pending.removeFirst();
        final Set<Integer> owners = controlled.putIfAbsent(node, single);
        if (owners != null) {
          if (owners.contains(id)) {
            continue;
          }
          final Set<Integer> shared = new HashSet<>(owners);
          shared.add(id);
          controlled.put(node, shared);
        }
        pending.addAll(ownedChildren.getOrDefault(node, Set.of()));
      }
    }

    private void registerNodeId(final Node node, final Set<Integer> owners) {
      final NodeId id = nodeTable.getNodeIdForNode(node);
      if (id != null && !NodeId.isDoesNotExist(id)) {
        nodeIds.put(id, owners);
      }
    }

    private void index(final String family, final String value, final int entityId) {
      final String normalized = normalizeAttributeValue(family, value);
      inverted
          .computeIfAbsent(family, ignored -> new HashMap<>())
          .computeIfAbsent(normalized, ignored -> new BitSet())
          .set(entityId);
    }

    private static <K> void addToSetMap(
        final Map<K, Set<String>> map, final K key, final String value) {
      map.computeIfAbsent(key, ignored -> new HashSet<>()).add(value);
    }

    private static boolean isTrueLiteral(final Node object) {
      final boolean truthy;
      if (object.isLiteral()) {
        final String lexical = object.getLiteralLexicalForm();
        truthy = "true".equalsIgnoreCase(lexical) || "1".equals(lexical);
      } else {
        truthy = false;
      }
      return truthy;
    }
  }
}

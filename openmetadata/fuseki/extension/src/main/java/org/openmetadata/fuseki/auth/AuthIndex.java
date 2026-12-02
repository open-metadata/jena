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

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.atlas.lib.tuple.Tuple;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.apache.jena.tdb2.store.NodeId;
import org.apache.jena.tdb2.store.nodetable.NodeTable;

/**
 * Immutable in-memory inverted attribute bitset index built over a dataset snapshot. Evaluates
 * canonical {@link PolicyAst} expressions in microseconds and produces both a {@link Quad}
 * predicate (universal path) and a TDB2 {@link NodeId} tuple predicate (scan-level fast path).
 */
public final class AuthIndex {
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
          OM_NS + "hasLineageDetails",
          OM_NS + "hasColumnLineage");

  private final int entityCount;
  private final Map<String, Integer> controlledUris;
  private final Map<NodeId, Integer> controlledNodeIds;
  private final Map<String, Map<String, BitSet>> invertedIndex;

  private AuthIndex(
      final int entityCount,
      final Map<String, Integer> controlledUris,
      final Map<NodeId, Integer> controlledNodeIds,
      final Map<String, Map<String, BitSet>> invertedIndex) {
    this.entityCount = entityCount;
    this.controlledUris = controlledUris;
    this.controlledNodeIds = controlledNodeIds;
    this.invertedIndex = invertedIndex;
  }

  /** Builds a fresh snapshot from the dataset inside the caller's active read transaction. */
  public static AuthIndex build(final DatasetGraph dataset, final DatasetGraphTDB tdb) {
    final Collector collector = new Collector();
    final Iterator<Quad> quads = dataset.find();
    try {
      while (quads.hasNext()) {
        collector.accept(quads.next());
      }
    } finally {
      Iter.close(quads);
    }
    return collector.finish(tdb);
  }

  public int entityCount() {
    return entityCount;
  }

  public boolean supportsNodeIdFiltering() {
    return controlledNodeIds != null;
  }

  public BitSet evaluateBitSet(final PolicyAst ast) {
    final BitSet result =
        switch (ast) {
          case PolicyAst.True ignored -> allEntities();
          case PolicyAst.False ignored -> new BitSet();
          case PolicyAst.Attr attr -> lookup(attr.family(), attr.value());
          case PolicyAst.Not not -> {
            final BitSet complement = allEntities();
            complement.andNot(evaluateBitSet(not.child()));
            yield complement;
          }
          case PolicyAst.And and -> evaluateAnd(and.children());
          case PolicyAst.Or or -> evaluateOr(or.children());
        };
    return result;
  }

  public AuthDecision evaluate(final PolicyAst ast) {
    final AuthDecision decision;
    if (ast instanceof PolicyAst.True) {
      decision = AuthDecision.allowAll(this);
    } else {
      decision = new AuthDecision(this, evaluateBitSet(ast), false);
    }
    return decision;
  }

  boolean isUriAllowed(final String uri, final BitSet allowed) {
    final Integer entityId = controlledUris.get(uri);
    final boolean permitted;
    if (entityId != null) {
      permitted = allowed.get(entityId);
    } else {
      permitted = EntityUriClassifier.parse(uri) == null;
    }
    return permitted;
  }

  boolean isNodeAllowed(final Node node, final BitSet allowed) {
    final boolean permitted;
    if (node == null || !node.isURI()) {
      permitted = true;
    } else {
      permitted = isUriAllowed(node.getURI(), allowed);
    }
    return permitted;
  }

  boolean isNodeIdAllowed(final NodeId nodeId, final BitSet allowed) {
    final Integer entityId = controlledNodeIds.get(nodeId);
    return entityId == null || allowed.get(entityId);
  }

  private BitSet evaluateAnd(final List<PolicyAst> children) {
    BitSet acc = null;
    for (final PolicyAst child : children) {
      final BitSet next = evaluateBitSet(child);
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

  private BitSet evaluateOr(final List<PolicyAst> children) {
    final BitSet acc = new BitSet(entityCount);
    for (final PolicyAst child : children) {
      acc.or(evaluateBitSet(child));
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

    private AuthDecision(final AuthIndex index, final BitSet allowed, final boolean allowAll) {
      this.index = index;
      this.allowed = allowed;
      this.allowAll = allowAll;
    }

    private static AuthDecision allowAll(final AuthIndex index) {
      return new AuthDecision(index, null, true);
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

    private final Map<Integer, Set<String>> entityDomainUris = new HashMap<>();
    private final Map<Integer, Set<String>> entityDomainLiterals = new HashMap<>();
    private final Map<Integer, Set<String>> entityTagUris = new HashMap<>();
    private final Map<Integer, Set<String>> entityTagLiterals = new HashMap<>();
    private final Map<Integer, Set<String>> entityCertUris = new HashMap<>();
    private final Map<Integer, Set<String>> entityCertLiterals = new HashMap<>();
    private final Map<Integer, Set<String>> entityServiceUris = new HashMap<>();

    private final Map<String, Set<String>> childTagChildren = new HashMap<>();
    private final Map<String, Set<String>> ownedChildren = new HashMap<>();

    void accept(final Quad quad) {
      final Node subject = quad.getSubject();
      final Node predicate = quad.getPredicate();
      final Node object = quad.getObject();
      final Integer oEntityId = object.isURI() ? registerIfEntity(object.getURI()) : null;
      if (subject.isURI() && predicate.isURI()) {
        final String sUri = subject.getURI();
        final String pUri = predicate.getURI();
        final Integer sEntityId = registerIfEntity(sUri);

        collectResourceMetadata(sUri, pUri, object);
        if (object.isURI()) {
          final String oUri = object.getURI();
          if (CHILD_TAG_PROPAGATION_PREDICATES.contains(pUri)) {
            addToSetMap(childTagChildren, sUri, oUri);
          }
          if (OWNED_SUBRESOURCE_PREDICATES.contains(pUri) && oEntityId == null) {
            addToSetMap(ownedChildren, sUri, oUri);
          }
        }
        if (sEntityId != null) {
          collectEntityAttribute(sEntityId, pUri, object);
        }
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
        final int entityId, final String pUri, final Node object) {
      if (OM_HAS_OWNER.equals(pUri) || PROV_WAS_ATTRIBUTED_TO.equals(pUri)) {
        if (object.isURI()) {
          final EntityUriClassifier.EntityIdentity owner =
              EntityUriClassifier.parse(object.getURI());
          if (owner != null) {
            index("owner", owner.entityId(), entityId);
            index("ownerType", owner.entityType(), entityId);
            entitiesWithOwner.set(entityId);
          }
        }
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

    private Integer registerIfEntity(final String uri) {
      final EntityUriClassifier.EntityIdentity identity = EntityUriClassifier.parse(uri);
      final Integer id;
      if (identity == null) {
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

    AuthIndex finish(final DatasetGraphTDB tdb) {
      final int totalEntities = entityIds.size();
      indexComplement("noOwner", entitiesWithOwner, totalEntities);
      indexComplement("noDomain", entitiesWithDomain, totalEntities);
      resolveDomains();
      resolveTags();
      resolveChildTags();
      resolveCertifications();
      resolveServices();

      final Map<String, Integer> controlledUris = buildControlledUriMap();
      final Map<NodeId, Integer> controlledNodeIds = buildControlledNodeIdMap(tdb, controlledUris);
      return new AuthIndex(totalEntities, controlledUris, controlledNodeIds, inverted);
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

    private Map<String, Integer> buildControlledUriMap() {
      final Map<String, Integer> controlled = new HashMap<>(entityIds);
      entityIds.forEach(
          (entityUri, entityId) -> {
            final Set<String> directChildren = ownedChildren.get(entityUri);
            if (directChildren != null && !directChildren.isEmpty()) {
              final Deque<String> queue = new ArrayDeque<>();
              for (final String child : directChildren) {
                if (!controlled.containsKey(child)) {
                  controlled.put(child, entityId);
                  queue.addLast(child);
                }
              }
              while (!queue.isEmpty()) {
                final String current = queue.removeFirst();
                for (final String next : ownedChildren.getOrDefault(current, Set.of())) {
                  if (!controlled.containsKey(next)) {
                    controlled.put(next, entityId);
                    queue.addLast(next);
                  }
                }
              }
            }
          });
      return Map.copyOf(controlled);
    }

    private static Map<NodeId, Integer> buildControlledNodeIdMap(
        final DatasetGraphTDB tdb, final Map<String, Integer> controlledUris) {
      final Map<NodeId, Integer> nodeIds;
      if (tdb == null) {
        nodeIds = null;
      } else {
        final NodeTable nodeTable = tdb.getQuadTable().getNodeTupleTable().getNodeTable();
        final Map<NodeId, Integer> resolved = new HashMap<>(controlledUris.size() * 2);
        controlledUris.forEach(
            (uri, entityId) -> {
              final NodeId nodeId = nodeTable.getNodeIdForNode(NodeFactory.createURI(uri));
              if (nodeId != null && !NodeId.isDoesNotExist(nodeId)) {
                resolved.put(nodeId, entityId);
              }
            });
        nodeIds = Map.copyOf(resolved);
      }
      return nodeIds;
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

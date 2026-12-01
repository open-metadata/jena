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

import java.util.Iterator;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphReadOnly;
import org.apache.jena.sparql.core.DatasetGraphWrapperView;
import org.apache.jena.sparql.core.GraphView;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.sparql.graph.GraphReadOnly;

/**
 * Read-only {@link DatasetGraphWrapperView} enforcing an {@link AuthIndex.AuthDecision} across
 * every triple/quad lookup, including property paths, {@code DESCRIBE}, {@code FROM}/{@code FROM
 * NAMED}, and non-TDB2 datasets. Implements {@link DatasetGraphWrapperView} so ARQ never unwraps
 * it back to the unfiltered backing store.
 */
public final class PolicyFilteredDatasetGraph extends DatasetGraphReadOnly
    implements DatasetGraphWrapperView {
  private final Predicate<Quad> quadFilter;
  private final boolean unionDefaultGraph;

  public PolicyFilteredDatasetGraph(
      final DatasetGraph wrapped,
      final Predicate<Quad> quadFilter,
      final boolean unionDefaultGraph) {
    super(Objects.requireNonNull(wrapped, "wrapped"));
    this.quadFilter = Objects.requireNonNull(quadFilter, "quadFilter");
    this.unionDefaultGraph = unionDefaultGraph;
  }

  @Override
  public Graph getDefaultGraph() {
    return unionDefaultGraph
        ? getUnionGraph()
        : new GraphReadOnly(GraphView.createDefaultGraph(this));
  }

  @Override
  public Graph getUnionGraph() {
    return new GraphReadOnly(GraphView.createUnionGraph(this));
  }

  @Override
  public Graph getGraph(final Node graphNode) {
    final Graph graph;
    if (Quad.isUnionGraph(graphNode)) {
      graph = getUnionGraph();
    } else if (Quad.isDefaultGraph(graphNode)) {
      graph = getDefaultGraph();
    } else {
      graph = new GraphReadOnly(GraphView.createNamedGraph(this, graphNode));
    }
    return graph;
  }

  @Override
  public Iterator<Node> listGraphNodes() {
    return Iter.filter(
        super.listGraphNodes(), graphNode -> contains(graphNode, Node.ANY, Node.ANY, Node.ANY));
  }

  @Override
  public boolean containsGraph(final Node graphNode) {
    return contains(graphNode, Node.ANY, Node.ANY, Node.ANY);
  }

  @Override
  public Iterator<Quad> find() {
    return filter(super.find());
  }

  @Override
  public Iterator<Quad> find(final Quad quad) {
    return find(quad.getGraph(), quad.getSubject(), quad.getPredicate(), quad.getObject());
  }

  @Override
  public Iterator<Quad> find(final Node g, final Node s, final Node p, final Node o) {
    final Iterator<Quad> raw;
    if (Quad.isUnionGraph(g) || (unionDefaultGraph && isExplicitDefaultGraph(g))) {
      raw = super.findNG(Node.ANY, s, p, o);
    } else {
      raw = super.find(g, s, p, o);
    }
    return filter(raw);
  }

  @Override
  public Iterator<Quad> findNG(final Node g, final Node s, final Node p, final Node o) {
    return filter(super.findNG(g, s, p, o));
  }

  @Override
  public boolean contains(final Quad quad) {
    return contains(quad.getGraph(), quad.getSubject(), quad.getPredicate(), quad.getObject());
  }

  @Override
  public boolean contains(final Node g, final Node s, final Node p, final Node o) {
    final Iterator<Quad> matches = find(g, s, p, o);
    try {
      return matches.hasNext();
    } finally {
      Iter.close(matches);
    }
  }

  @Override
  public Stream<Quad> stream() {
    return Iter.asStream(find());
  }

  @Override
  public Stream<Quad> stream(final Node g, final Node s, final Node p, final Node o) {
    return Iter.asStream(find(g, s, p, o));
  }

  @Override
  public boolean isEmpty() {
    return !contains(Node.ANY, Node.ANY, Node.ANY, Node.ANY);
  }

  private Iterator<Quad> filter(final Iterator<Quad> source) {
    return Iter.filter(source, quadFilter);
  }

  private static boolean isExplicitDefaultGraph(final Node graphNode) {
    return graphNode != null && Quad.isDefaultGraph(graphNode);
  }
}

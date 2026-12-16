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

import java.util.Enumeration;
import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.jena.atlas.lib.Pair;
import org.apache.jena.fuseki.servlets.HttpAction;
import org.apache.jena.fuseki.servlets.SPARQL_QueryDataset;
import org.apache.jena.fuseki.servlets.ServletOps;
import org.apache.jena.query.ARQ;
import org.apache.jena.query.Query;
import org.apache.jena.query.SortCondition;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DynamicDatasets;
import org.apache.jena.sparql.core.TriplePath;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.expr.Expr;
import org.apache.jena.sparql.expr.ExprAggregator;
import org.apache.jena.sparql.expr.ExprFunction;
import org.apache.jena.sparql.expr.ExprFunctionOp;
import org.apache.jena.sparql.expr.ExprList;
import org.apache.jena.sparql.syntax.Element;
import org.apache.jena.sparql.syntax.ElementAntiJoin;
import org.apache.jena.sparql.syntax.ElementAssign;
import org.apache.jena.sparql.syntax.ElementBind;
import org.apache.jena.sparql.syntax.ElementData;
import org.apache.jena.sparql.syntax.ElementDataset;
import org.apache.jena.sparql.syntax.ElementExists;
import org.apache.jena.sparql.syntax.ElementFilter;
import org.apache.jena.sparql.syntax.ElementGroup;
import org.apache.jena.sparql.syntax.ElementLateral;
import org.apache.jena.sparql.syntax.ElementMinus;
import org.apache.jena.sparql.syntax.ElementNamedGraph;
import org.apache.jena.sparql.syntax.ElementNotExists;
import org.apache.jena.sparql.syntax.ElementOptional;
import org.apache.jena.sparql.syntax.ElementPathBlock;
import org.apache.jena.sparql.syntax.ElementSemiJoin;
import org.apache.jena.sparql.syntax.ElementService;
import org.apache.jena.sparql.syntax.ElementSubQuery;
import org.apache.jena.sparql.syntax.ElementTriplesBlock;
import org.apache.jena.sparql.syntax.ElementUnfold;
import org.apache.jena.sparql.syntax.ElementUnion;
import org.apache.jena.sparql.syntax.ElementVisitor;
import org.apache.jena.sparql.util.Context;
import org.apache.jena.tdb2.TDB2;
import org.apache.jena.tdb2.solver.QC2;
import org.apache.jena.tdb2.sys.TDBInternal;

/**
 * SPARQL query processor that evaluates an optional {@code X-OpenMetadata-Policy-Ast} header
 * against {@link AuthIndex}. Uses TDB2's scan-level {@code NodeId} tuple filter when safe and falls
 * back to {@link PolicyFilteredDatasetGraph} for property paths, {@code DESCRIBE}, dynamic
 * datasets, and non-TDB2 stores. Queries without the header run unchanged.
 */
public final class PolicyFilteredQuery extends SPARQL_QueryDataset {
  public static final String POLICY_AST_HEADER = "X-OpenMetadata-Policy-Ast";
  public static final String POLICY_AST_CAPABILITY_HEADER = "X-OpenMetadata-Policy-Ast";
  /** Version 2 adds the {@code OWNER_IN_TEAM} leaf. */
  public static final String POLICY_AST_PROTOCOL_VERSION = "2";
  /**
   * Sent with value {@code 1} when the graph's team members differed from OpenMetadata's, so the
   * result may miss rows the caller may read.
   */
  public static final String POLICY_INEXACT_HEADER = "X-OpenMetadata-Policy-Inexact";

  private static final String ATTR_POLICY_AST = PolicyFilteredQuery.class.getName() + ".policyAst";
  private static final String ATTR_TDB_DECISION =
      PolicyFilteredQuery.class.getName() + ".tdbDecision";

  private final AuthIndexRegistry registry;

  public PolicyFilteredQuery(final AuthIndexRegistry registry) {
    this.registry = Objects.requireNonNull(registry, "registry");
  }

  @Override
  protected void validateRequest(final HttpAction action) {
    super.validateRequest(action);
    final String rawAst = singlePolicyAstHeader(action);
    if (rawAst != null) {
      try {
        final PolicyAst parsed = PolicyAstParser.parse(rawAst);
        action.getRequest().setAttribute(ATTR_POLICY_AST, parsed);
      } catch (PolicyAstParser.PolicyAstParseException exception) {
        ServletOps.errorBadRequest("Invalid " + POLICY_AST_HEADER + ": " + exception.getMessage());
      }
    }
  }

  private static String singlePolicyAstHeader(final HttpAction action) {
    final Enumeration<String> headers = action.getRequest().getHeaders(POLICY_AST_HEADER);
    String value = null;
    if (headers != null && headers.hasMoreElements()) {
      value = headers.nextElement();
      if (headers.hasMoreElements()) {
        ServletOps.errorBadRequest("Duplicate " + POLICY_AST_HEADER + " headers are not allowed");
      }
    }
    return value;
  }

  @Override
  protected Pair<DatasetGraph, Query> decideDataset(
      final HttpAction action, final Query query, final String queryStringLog) {
    final Pair<DatasetGraph, Query> base = super.decideDataset(action, query, queryStringLog);
    final PolicyAst policyAst = (PolicyAst) action.getRequest().getAttribute(ATTR_POLICY_AST);
    final Pair<DatasetGraph, Query> result;
    if (policyAst == null || policyAst instanceof PolicyAst.True) {
      // TRUE allows everything, so it needs no index; createQueryExec still applies the header's
      // SERVICE and property-function restrictions.
      result = base;
    } else {
      final DatasetGraph baseDataset = action.getActiveDSG();
      final DatasetGraph targetDataset = base.getLeft();
      final Query resolvedQuery = base.getRight() != null ? base.getRight() : query;
      final QueryDeadline deadline =
          QueryDeadline.forRequest(action.getRequestParameter("timeout"), action.getContext());
      final AuthIndex authIndex =
          registry.getOrBuild(action.getDatasetName(), baseDataset, deadline);
      final AuthIndex.AuthDecision decision = authIndex.evaluate(policyAst, deadline);
      if (decision.isInexact()) {
        action.setResponseHeader(POLICY_INEXACT_HEADER, "1");
      }
      if (decision.isAllowAll()) {
        result = base;
      } else if (canUseTdbNodeIdFilter(authIndex, targetDataset, resolvedQuery)) {
        action.getRequest().setAttribute(ATTR_TDB_DECISION, decision);
        result = base;
      } else {
        final boolean unionDefaultGraph =
            !(targetDataset instanceof DynamicDatasets.DynamicDatasetGraph)
                && isUnionDefaultGraph(action.getContext(), targetDataset);
        final DatasetGraph filtered =
            new PolicyFilteredDatasetGraph(targetDataset, decision.quadFilter(), unionDefaultGraph);
        result = Pair.create(filtered, resolvedQuery);
      }
    }
    return result;
  }

  @Override
  protected QueryExec createQueryExec(
      final HttpAction action, final Query query, final DatasetGraph dataset) {
    final QueryExec qExec = super.createQueryExec(action, query, dataset);
    if (action.getRequest().getAttribute(ATTR_POLICY_AST) != null) {
      // Disable federated HTTP SERVICE clauses when a Policy AST is enforced so a restricted
      // caller cannot call back into the local Fuseki endpoint without the Policy AST header.
      qExec.getContext().set(ARQ.httpServiceAllowed, false);
      // Property functions can read their active graph outside the tuple filter.
      qExec.getContext().set(ARQ.propertyFunctions, false);
      qExec.getContext().set(ARQ.enablePropertyFunctions, false);
    }
    final AuthIndex.AuthDecision tdbDecision =
        (AuthIndex.AuthDecision) action.getRequest().getAttribute(ATTR_TDB_DECISION);
    if (tdbDecision != null) {
      QC2.setFilter(qExec.getContext(), tdbDecision.nodeIdTupleFilter());
    }
    return qExec;
  }

  static boolean canUseTdbNodeIdFilter(
      final AuthIndex authIndex, final DatasetGraph targetDataset, final Query query) {
    return authIndex.supportsNodeIdFiltering()
        && TDBInternal.isBackedByTDB(targetDataset)
        && !query.isDescribeType()
        && !requiresGraphWrapper(query);
  }

  static boolean requiresGraphWrapper(final Query query) {
    final AtomicBoolean requiresWrapper = new AtomicBoolean(false);
    inspectQuery(query, requiresWrapper);
    return requiresWrapper.get();
  }

  private static void inspectQuery(final Query query, final AtomicBoolean requiresWrapper) {
    if (query == null || requiresWrapper.get()) {
      return;
    }
    if (query.getQueryPattern() != null) {
      inspectElement(query.getQueryPattern(), requiresWrapper);
    }
    if (!requiresWrapper.get() && query.hasGroupBy() && query.getGroupBy() != null) {
      query
          .getGroupBy()
          .getExprs()
          .values()
          .forEach(expr -> inspectExpr(expr, requiresWrapper));
    }
    if (!requiresWrapper.get() && query.hasOrderBy() && query.getOrderBy() != null) {
      for (final SortCondition condition : query.getOrderBy()) {
        if (condition != null) {
          inspectExpr(condition.getExpression(), requiresWrapper);
        }
      }
    }
    if (!requiresWrapper.get() && query.hasHaving()) {
      for (final Expr expr : query.getHavingExprs()) {
        inspectExpr(expr, requiresWrapper);
      }
    }
    if (!requiresWrapper.get() && query.getProject() != null) {
      query
          .getProject()
          .getExprs()
          .values()
          .forEach(expr -> inspectExpr(expr, requiresWrapper));
    }
  }

  private static void inspectElement(final Element element, final AtomicBoolean requiresWrapper) {
    if (element != null && !requiresWrapper.get()) {
      element.visit(new SafetyVisitor(requiresWrapper));
    }
  }

  /**
   * Decides whether a pattern may run on the native TDB2 tuple filter. It implements {@link
   * ElementVisitor} rather than extending its no-op base, so an element type a later Jena adds
   * fails compilation here instead of silently reaching the unfiltered native graph.
   */
  static final class SafetyVisitor implements ElementVisitor {
    private final AtomicBoolean requiresWrapper;

    SafetyVisitor(final AtomicBoolean requiresWrapper) {
      this.requiresWrapper = requiresWrapper;
    }

    @Override
    public void visit(final ElementTriplesBlock el) {
      // Plain triples are matched through the tuple filter.
    }

    @Override
    public void visit(final ElementPathBlock el) {
      final Iterator<TriplePath> iterator = el.patternElts();
      while (iterator.hasNext() && !requiresWrapper.get()) {
        if (!iterator.next().isTriple()) {
          requiresWrapper.set(true);
        }
      }
    }

    @Override
    public void visit(final ElementFilter el) {
      inspectExpr(el.getExpr(), requiresWrapper);
    }

    @Override
    public void visit(final ElementAssign el) {
      inspectExpr(el.getExpr(), requiresWrapper);
    }

    @Override
    public void visit(final ElementBind el) {
      inspectExpr(el.getExpr(), requiresWrapper);
    }

    @Override
    public void visit(final ElementUnfold el) {
      inspectExpr(el.getExpr(), requiresWrapper);
    }

    @Override
    public void visit(final ElementData el) {
      // Inline VALUES read no data.
    }

    @Override
    public void visit(final ElementUnion el) {
      for (final Element child : el.getElements()) {
        inspectElement(child, requiresWrapper);
      }
    }

    @Override
    public void visit(final ElementOptional el) {
      inspectElement(el.getOptionalElement(), requiresWrapper);
    }

    @Override
    public void visit(final ElementLateral el) {
      inspectElement(el.getLateralElement(), requiresWrapper);
    }

    @Override
    public void visit(final ElementSemiJoin el) {
      inspectElement(el.getSubElement(), requiresWrapper);
    }

    @Override
    public void visit(final ElementAntiJoin el) {
      inspectElement(el.getSubElement(), requiresWrapper);
    }

    @Override
    public void visit(final ElementGroup el) {
      for (final Element child : el.getElements()) {
        inspectElement(child, requiresWrapper);
      }
    }

    @Override
    public void visit(final ElementDataset el) {
      // A dataset description inside the pattern changes which graphs are read.
      requiresWrapper.set(true);
    }

    @Override
    public void visit(final ElementNamedGraph el) {
      // Graph existence and enumeration require at least one visible quad.
      requiresWrapper.set(true);
    }

    @Override
    public void visit(final ElementExists el) {
      inspectElement(el.getElement(), requiresWrapper);
    }

    @Override
    public void visit(final ElementNotExists el) {
      inspectElement(el.getElement(), requiresWrapper);
    }

    @Override
    public void visit(final ElementMinus el) {
      inspectElement(el.getMinusElement(), requiresWrapper);
    }

    @Override
    public void visit(final ElementService el) {
      requiresWrapper.set(true);
    }

    @Override
    public void visit(final ElementSubQuery el) {
      inspectQuery(el.getQuery(), requiresWrapper);
    }
  }

  private static void inspectExpr(final Expr expr, final AtomicBoolean requiresWrapper) {
    if (expr == null || requiresWrapper.get()) {
      return;
    }
    if (expr instanceof ExprFunctionOp funcOp) {
      inspectElement(funcOp.getElement(), requiresWrapper);
    } else if (expr instanceof ExprFunction func) {
      for (final Expr arg : func.getArgs()) {
        inspectExpr(arg, requiresWrapper);
      }
    } else if (expr instanceof ExprAggregator agg) {
      final ExprList args = agg.getAggregator().getExprList();
      if (args != null) {
        for (final Expr arg : args.getList()) {
          inspectExpr(arg, requiresWrapper);
        }
      }
    }
  }

  private static boolean isUnionDefaultGraph(
      final Context actionContext, final DatasetGraph dataset) {
    final boolean unionInAction =
        actionContext != null
            && (actionContext.isTrue(TDB2.symUnionDefaultGraph1)
                || actionContext.isTrue(TDB2.symUnionDefaultGraph2));
    final Context datasetContext = dataset.getContext();
    final boolean unionInDataset =
        datasetContext != null
            && (datasetContext.isTrue(TDB2.symUnionDefaultGraph1)
                || datasetContext.isTrue(TDB2.symUnionDefaultGraph2));
    return unionInAction || unionInDataset;
  }
}

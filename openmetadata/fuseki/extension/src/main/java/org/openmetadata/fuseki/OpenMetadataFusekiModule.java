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
package org.openmetadata.fuseki;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.main.sys.FusekiAutoModule;
import org.apache.jena.fuseki.server.Operation;
import org.apache.jena.fuseki.server.OperationRegistry;
import org.apache.jena.fuseki.servlets.ActionService;
import org.apache.jena.fuseki.servlets.HttpAction;
import org.apache.jena.fuseki.servlets.ServletOps;
import org.apache.jena.http.HttpMethod;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.riot.WebContent;
import org.openmetadata.fuseki.auth.AuthIndexRegistry;
import org.openmetadata.fuseki.auth.PolicyFilteredQuery;
import org.openmetadata.fuseki.storage.GuardedUpdate;
import org.openmetadata.fuseki.storage.StorageGuard;
import org.openmetadata.fuseki.storage.StorageServlet;

/**
 * Bounded Graph Store writes, a free-space guard in front of every write, the storage report
 * OpenMetadata reads to decide when to compact, and per-request Policy AST query filtering backed
 * by an in-memory {@code AuthIndex}.
 */
public final class OpenMetadataFusekiModule implements FusekiAutoModule {
  static final String STORAGE_ROOT = "OPENMETADATA_STORAGE_ROOT";

  @Override
  public String name() {
    return "OpenMetadata bounded Graph Store writes, storage guard, and Policy AST query filter";
  }

  @Override
  public void prepare(
      final FusekiServer.Builder builder, final Set<String> datasetNames, final Model config) {
    final Map<String, String> environment = System.getenv();
    final StorageGuard guard = StorageGuard.forVolume(storageRoot(environment), environment);
    final AuthIndexRegistry authIndexes = new AuthIndexRegistry();
    for (final Operation operation :
        Set.of(Operation.GSP_R, Operation.GSP_Direct_R, Operation.GSP_Direct_RW)) {
      final ActionService handler = OperationRegistry.get().findHandler(operation);
      if (handler != null) {
        builder.registerOperation(operation, guardGraphStore(handler));
      }
    }
    builder.registerOperation(
        Operation.GSP_RW,
        guardGraphStore(
            new BoundedGraphStore(
                guard::requireWritable,
                action -> authIndexes.invalidate(action.getDatasetName()))));
    // Fuseki routes a POST to the dataset URL by content type; registering the operation without
    // one would drop that route and answer SPARQL updates sent there with 415.
    builder.registerOperation(
        Operation.Update,
        WebContent.contentTypeSPARQLUpdate,
        new GuardedUpdate(guard, action -> authIndexes.invalidate(action.getDatasetName())));
    builder.registerOperation(
        Operation.Query,
        WebContent.contentTypeSPARQLQuery,
        new PolicyFilteredQuery(authIndexes));
    builder.addServlet(StorageServlet.PATH_SPEC, new StorageServlet(guard));
  }

  private static ActionService guardGraphStore(final ActionService handler) {
    return new ActionService() {
      @Override
      public void execAny(final HttpMethod method, final HttpAction action) {
        executeLifecycle(action);
      }

      @Override
      public void validate(final HttpAction action) {
        if (action.getRequestHeader(PolicyFilteredQuery.POLICY_AST_HEADER) != null
            && !"OPTIONS".equals(action.getRequestMethod())) {
          ServletOps.errorBadRequest("Policy-bearing reads require the SPARQL query operation");
        }
        handler.validate(action);
      }

      @Override
      public void execute(final HttpAction action) {
        handler.execute(action);
      }
    };
  }

  /** The directory holding one TDB2 directory per dataset: $FUSEKI_BASE/databases by default. */
  static Path storageRoot(final Map<String, String> environment) {
    final String root = environment.get(STORAGE_ROOT);
    return root == null || root.isBlank()
        ? Path.of(environment.getOrDefault("FUSEKI_BASE", "/fuseki")).resolve("databases")
        : Path.of(root);
  }
}

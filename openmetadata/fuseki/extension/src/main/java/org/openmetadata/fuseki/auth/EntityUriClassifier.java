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

import java.util.ArrayList;
import java.util.List;

/**
 * Classifies OpenMetadata entity URIs ({@code <baseUri>entity/<entityType>/<entityId>}) and expands
 * quote-aware dotted FQNs for domain-hierarchy matching.
 */
final class EntityUriClassifier {
  private static final String ENTITY_MARKER = "/entity/";

  private EntityUriClassifier() {}

  record EntityIdentity(String entityType, String entityId) {}

  /**
   * Parses {@code <baseUri>entity/<entityType>/<entityId>} into its type and identifier segments.
   * Returns {@code null} for non-entity URIs (ontology terms, columns, lifecycles, named graphs).
   */
  static EntityIdentity parse(final String uri) {
    EntityIdentity identity = null;
    if (uri != null) {
      final int markerIndex = uri.lastIndexOf(ENTITY_MARKER);
      if (markerIndex >= 0) {
        final String tail = uri.substring(markerIndex + ENTITY_MARKER.length());
        final int slash = tail.indexOf('/');
        if (slash > 0
            && slash < tail.length() - 1
            && tail.indexOf('/', slash + 1) < 0
            && tail.indexOf('#') < 0
            && tail.indexOf('?') < 0) {
          identity = new EntityIdentity(tail.substring(0, slash), tail.substring(slash + 1));
        }
      }
    }
    return identity;
  }

  /**
   * Expands a dotted OpenMetadata FQN into every ancestor prefix including itself, preserving
   * dots inside double-quoted segments (for example, {@code "Eng.Core".Data.Sales} yields
   * {@code "Eng.Core"}, {@code "Eng.Core".Data}, and {@code "Eng.Core".Data.Sales}).
   */
  static List<String> domainTreePrefixes(final String fqn) {
    final List<String> prefixes = new ArrayList<>();
    if (fqn != null && !fqn.isBlank()) {
      boolean inQuotes = false;
      for (int index = 0; index < fqn.length(); index++) {
        final char current = fqn.charAt(index);
        if (current == '"') {
          inQuotes = !inQuotes;
        } else if (current == '.' && !inQuotes && index > 0) {
          prefixes.add(fqn.substring(0, index));
        }
      }
      prefixes.add(fqn);
    }
    return prefixes;
  }
}

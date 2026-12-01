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

import java.util.List;
import java.util.Objects;

/**
 * Canonical Policy AST emitted by OpenMetadata's {@code FusekiPolicyAstRenderer} and evaluated
 * against {@link AuthIndex}.
 */
public sealed interface PolicyAst {
  True TRUE = new True();
  False FALSE = new False();

  record True() implements PolicyAst {}

  record False() implements PolicyAst {}

  record And(List<PolicyAst> children) implements PolicyAst {
    public And {
      Objects.requireNonNull(children, "children");
      if (children.isEmpty()) {
        throw new IllegalArgumentException("AND requires at least one child");
      }
      children = List.copyOf(children);
    }
  }

  record Or(List<PolicyAst> children) implements PolicyAst {
    public Or {
      Objects.requireNonNull(children, "children");
      if (children.isEmpty()) {
        throw new IllegalArgumentException("OR requires at least one child");
      }
      children = List.copyOf(children);
    }
  }

  record Not(PolicyAst child) implements PolicyAst {
    public Not {
      Objects.requireNonNull(child, "child");
    }
  }

  record Attr(String family, String value) implements PolicyAst {
    public Attr {
      Objects.requireNonNull(family, "family");
      Objects.requireNonNull(value, "value");
      if (family.isBlank()) {
        throw new IllegalArgumentException("ATTR family must be non-blank");
      }
    }
  }
}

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

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.apache.jena.atlas.lib.Pair;
import org.apache.jena.query.ARQ;
import org.apache.jena.query.QueryCancelledException;
import org.apache.jena.sparql.engine.Timeouts;
import org.apache.jena.sparql.util.Context;

/**
 * The time a scoped query may spend acquiring its {@link AuthIndex} before ARQ's own timeout starts.
 * Index acquisition runs before the {@code QueryExec} exists, so without this a rebuild-lock wait or
 * a full dataset scan would hold the request thread and its read transaction past the query
 * timeout. Throws {@link QueryCancelledException}, which Fuseki reports as a query timeout.
 */
final class QueryDeadline {
  static final QueryDeadline NONE = new QueryDeadline(Long.MAX_VALUE, System::nanoTime);

  private final long expiresAt;
  private final LongSupplier clock;

  private QueryDeadline(final long expiresAt, final LongSupplier clock) {
    this.expiresAt = expiresAt;
    this.clock = clock;
  }

  static QueryDeadline after(final long budgetNanos, final LongSupplier clock) {
    final long now = clock.getAsLong();
    return new QueryDeadline(
        budgetNanos > Long.MAX_VALUE - now ? Long.MAX_VALUE : now + budgetNanos, clock);
  }

  /**
   * The deadline Fuseki would give this query: the smaller of the request's {@code timeout}
   * parameter (seconds) and the configured {@code ARQ.queryTimeout} (milliseconds), taking the
   * tighter of the initial and overall budgets, since the index is built before the first result.
   */
  static QueryDeadline forRequest(final String timeoutParameter, final Context context) {
    final Pair<Long, Long> requested = parse(timeoutParameter, TimeUnit.SECONDS);
    final Pair<Long, Long> configured =
        parse(context == null ? null : context.getAsString(ARQ.queryTimeout), TimeUnit.MILLISECONDS);
    final long initial = choose(requested.getLeft(), configured.getLeft());
    final long overall = choose(requested.getRight(), configured.getRight());
    final long budgetMillis = tighter(initial, overall);
    return budgetMillis > 0
        ? after(TimeUnit.MILLISECONDS.toNanos(budgetMillis), System::nanoTime)
        : NONE;
  }

  long remainingNanos() {
    return expiresAt == Long.MAX_VALUE ? Long.MAX_VALUE : expiresAt - clock.getAsLong();
  }

  void check() {
    if (remainingNanos() <= 0) {
      throw new QueryCancelledException();
    }
  }

  /** An unparseable value is left to Fuseki, which rejects it when it applies its own timeouts. */
  private static Pair<Long, Long> parse(final String value, final TimeUnit unit) {
    Pair<Long, Long> parsed = Pair.create(-1L, -1L);
    if (value != null) {
      try {
        final Pair<Long, Long> timeouts = Timeouts.parseTimeoutStr(value, unit);
        if (timeouts != null) {
          parsed = timeouts;
        }
      } catch (RuntimeException ignored) {
        // Fuseki answers the malformed parameter itself.
      }
    }
    return parsed;
  }

  /** Mirrors Fuseki: a request may tighten the configured timeout but never extend it. */
  private static long choose(final long requested, final long configured) {
    final long chosen;
    if (requested < 0) {
      chosen = configured;
    } else if (configured > 0) {
      chosen = Math.min(requested, configured);
    } else {
      chosen = requested;
    }
    return chosen;
  }

  private static long tighter(final long first, final long second) {
    final long result;
    if (first <= 0) {
      result = second;
    } else if (second <= 0) {
      result = first;
    } else {
      result = Math.min(first, second);
    }
    return result;
  }
}

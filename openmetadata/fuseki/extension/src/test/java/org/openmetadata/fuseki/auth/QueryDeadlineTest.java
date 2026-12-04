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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.apache.jena.query.ARQ;
import org.apache.jena.query.QueryCancelledException;
import org.apache.jena.sparql.util.Context;
import org.junit.jupiter.api.Test;

class QueryDeadlineTest {

  @Test
  void usesTheTighterOfTheRequestAndConfiguredTimeouts() {
    final Context configured = new Context();
    configured.set(ARQ.queryTimeout, "500");

    assertBudgetAtMost(500, QueryDeadline.forRequest(null, configured));
    assertBudgetAtMost(500, QueryDeadline.forRequest("30", configured));
    assertBudgetAtMost(2000, QueryDeadline.forRequest("2", new Context()));
    // An initial,overall pair: the index is built before the first result, so initial counts.
    assertBudgetAtMost(300, QueryDeadline.forRequest(null, contextWith("300,10000")));
  }

  @Test
  void noTimeoutMeansNoDeadline() {
    assertEquals(Long.MAX_VALUE, QueryDeadline.forRequest(null, new Context()).remainingNanos());
    assertEquals(Long.MAX_VALUE, QueryDeadline.forRequest("not-a-number", null).remainingNanos());
  }

  @Test
  void aRebuildLockHeldPastTheDeadlineCancelsTheQuery() throws Exception {
    final ReentrantLock lock = new ReentrantLock();
    final CountDownLatch held = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final Thread rebuilder =
        Thread.ofVirtual()
            .start(
                () -> {
                  lock.lock();
                  try {
                    held.countDown();
                    release.await();
                  } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                  } finally {
                    lock.unlock();
                  }
                });
    held.await();
    try {
      final long startedAt = System.nanoTime();
      assertThrows(
          QueryCancelledException.class,
          () ->
              AuthIndexRegistry.lockBefore(
                  lock,
                  QueryDeadline.after(TimeUnit.MILLISECONDS.toNanos(50), System::nanoTime)));
      assertTrue(Duration.ofNanos(System.nanoTime() - startedAt).toMillis() < 5_000);
    } finally {
      release.countDown();
      rebuilder.join();
    }
  }

  private static Context contextWith(final String timeout) {
    final Context context = new Context();
    context.set(ARQ.queryTimeout, timeout);
    return context;
  }

  private static void assertBudgetAtMost(final long millis, final QueryDeadline deadline) {
    final long remaining = deadline.remainingNanos();
    assertTrue(remaining > 0 && remaining <= TimeUnit.MILLISECONDS.toNanos(millis), "" + remaining);
  }
}

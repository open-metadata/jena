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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.query.QueryCancelledException;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Expanding a team set: the result equals the listed form ({@code OR} of {@code owner} over the
 * teams and their members) on random catalogs, an expansion gives up at the read's deadline
 * without caching the failure, and one team set's expansion does not hold up another's.
 */
class TeamExpansionTest {
  private static final String BASE = "https://open-metadata.org/";
  private static final String OM = "https://open-metadata.org/ontology/";
  private static final Node GRAPH = NodeFactory.createURI(BASE + "graph/knowledge");
  private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

  private final ExecutorService readers = Executors.newCachedThreadPool();

  @AfterEach
  void stopReaders() {
    readers.shutdownNow();
  }

  /**
   * Random catalogs: owners are users, teams or nobody, users belong to zero or more teams, and a
   * leaf names one to three teams with the graph's digest or a stale one, alone and under a NOT.
   */
  @ParameterizedTest
  @ValueSource(longs = {1L, 2L, 3L, 5L, 8L, 13L, 21L, 34L, 55L, 89L})
  void equalsTheListedFormOnRandomCatalogs(final long seed) {
    final Random random = new Random(seed);
    final RandomCatalog catalog = RandomCatalog.of(random);
    final AuthIndex index = AuthIndex.build(catalog.dataset(), null);

    for (int leafNumber = 0; leafNumber < 20; leafNumber++) {
      final List<String> teams = catalog.someTeams(random);
      final Set<String> members = catalog.membersOf(teams);
      final boolean current = random.nextInt(4) > 0;
      final String digest =
          current ? MembershipDigest.of(members) : MembershipDigest.of(List.of("stale"));
      final PolicyAst leaf = new PolicyAst.OwnerInTeam(teams, digest);
      final PolicyAst expected = current ? ownedBy(teams, members) : ownedBy(teams, Set.of());

      assertEquals(index.evaluateBitSet(expected), index.evaluateBitSet(leaf), "seed " + seed);
      assertEquals(
          index.evaluateBitSet(new PolicyAst.Not(current ? expected : anyOwner())),
          index.evaluateBitSet(new PolicyAst.Not(leaf)),
          "seed " + seed + " under NOT");
      assertEquals(!current, index.evaluate(leaf).isInexact(), "seed " + seed);
    }
  }

  @Test
  void anExpiredDeadlineCancelsTheExpansionAndCachesNothing() {
    final Catalog catalog = Catalog.withTeamOf(200);
    final AuthIndex index = catalog.index();
    final AtomicLong now = new AtomicLong();
    final QueryDeadline deadline = QueryDeadline.after(SECOND, now::get);
    now.set(2 * SECOND);

    assertThrows(QueryCancelledException.class, () -> index.evaluate(catalog.leaf(), deadline));
    assertEquals(0, index.teamExpansionCount());
    assertEquals(401, index.evaluate(catalog.leaf()).allowedEntityCount());
    assertEquals(1, index.teamExpansionCount());
  }

  /** The deadline is checked while members are OR-ed in, not only before the expansion starts. */
  @Test
  void aDeadlineReachedDuringTheExpansionCancelsIt() {
    final Catalog catalog = Catalog.withTeamOf(5_000);
    final AuthIndex index = catalog.index();
    final AtomicLong calls = new AtomicLong();
    final LongSupplier clock = () -> calls.incrementAndGet() < 3 ? 0L : 2 * SECOND;
    final QueryDeadline deadline = QueryDeadline.after(SECOND, clock);

    assertThrows(QueryCancelledException.class, () -> index.evaluate(catalog.leaf(), deadline));
    assertTrue(calls.get() >= 3, "the clock was read during the expansion");
    assertEquals(0, index.teamExpansionCount());
  }

  @Test
  void anotherTeamSetIsNotHeldUpByASlowExpansion() throws Exception {
    final Catalog catalog = Catalog.withTeamOf(200);
    final AuthIndex index = catalog.index();
    final PausingClock clock = new PausingClock();
    final Future<AuthIndex.AuthDecision> slow =
        readers.submit(() -> index.evaluate(catalog.leaf(), clock.deadline()));
    try {
      clock.awaitPaused();

      final Future<AuthIndex.AuthDecision> other =
          readers.submit(() -> index.evaluate(catalog.otherLeaf()));

      assertEquals(2, other.get(30, TimeUnit.SECONDS).allowedEntityCount());
      assertFalse(slow.isDone());
    } finally {
      clock.resume();
    }
    assertEquals(401, slow.get(30, TimeUnit.SECONDS).allowedEntityCount());
  }

  /** A second read of the same team set waits for the expansion in flight instead of redoing it. */
  @Test
  void aReadOfTheSameTeamSetWaitsForTheExpansionInFlight() throws Exception {
    final Catalog catalog = Catalog.withTeamOf(200);
    final AuthIndex index = catalog.index();
    final PausingClock clock = new PausingClock();
    final Future<AuthIndex.AuthDecision> first =
        readers.submit(() -> index.evaluate(catalog.leaf(), clock.deadline()));
    final Future<AuthIndex.AuthDecision> second;
    try {
      clock.awaitPaused();
      second = readers.submit(() -> index.evaluate(catalog.leaf()));
      Thread.sleep(200);
      assertFalse(second.isDone(), "the second read expanded the team set again");
    } finally {
      clock.resume();
    }
    assertEquals(401, first.get(30, TimeUnit.SECONDS).allowedEntityCount());
    assertEquals(401, second.get(30, TimeUnit.SECONDS).allowedEntityCount());
    assertEquals(1, index.teamExpansionCount());
  }

  /** Waiting for another read's expansion ends at this read's own deadline. */
  @Test
  void waitingForAnExpansionInFlightEndsAtTheDeadline() throws Exception {
    final Catalog catalog = Catalog.withTeamOf(200);
    final AuthIndex index = catalog.index();
    final PausingClock clock = new PausingClock();
    final Future<AuthIndex.AuthDecision> first =
        readers.submit(() -> index.evaluate(catalog.leaf(), clock.deadline()));
    try {
      clock.awaitPaused();
      final Future<AuthIndex.AuthDecision> waiting =
          readers.submit(
              () ->
                  index.evaluate(
                      catalog.leaf(),
                      QueryDeadline.after(TimeUnit.MILLISECONDS.toNanos(100), System::nanoTime)));

      final ExecutionException failure =
          assertThrows(ExecutionException.class, () -> waiting.get(30, TimeUnit.SECONDS));
      assertTrue(failure.getCause() instanceof QueryCancelledException, failure.toString());
    } finally {
      clock.resume();
    }
    assertEquals(401, first.get(30, TimeUnit.SECONDS).allowedEntityCount());
  }

  /** A read that waited on an expansion cancelled by its reader's deadline expands it itself. */
  @Test
  void aReadWaitingOnACancelledExpansionExpandsItself() throws Exception {
    final Catalog catalog = Catalog.withTeamOf(200);
    final AuthIndex index = catalog.index();
    final PausingClock clock = new PausingClock();
    final Future<AuthIndex.AuthDecision> cancelled =
        readers.submit(() -> index.evaluate(catalog.leaf(), clock.deadline()));
    final Future<AuthIndex.AuthDecision> waiting;
    try {
      clock.awaitPaused();
      waiting = readers.submit(() -> index.evaluate(catalog.leaf()));
      Thread.sleep(200);
      clock.expire();
    } finally {
      clock.resume();
    }
    final ExecutionException failure =
        assertThrows(ExecutionException.class, () -> cancelled.get(30, TimeUnit.SECONDS));
    assertTrue(failure.getCause() instanceof QueryCancelledException, failure.toString());
    assertEquals(401, waiting.get(30, TimeUnit.SECONDS).allowedEntityCount());
    assertEquals(1, index.teamExpansionCount());
  }

  private static PolicyAst ownedBy(final List<String> teams, final Set<String> members) {
    final List<PolicyAst> owners = new ArrayList<>();
    teams.forEach(team -> owners.add(new PolicyAst.Attr("owner", team)));
    members.forEach(member -> owners.add(new PolicyAst.Attr("owner", member)));
    return new PolicyAst.Or(owners);
  }

  private static PolicyAst anyOwner() {
    return new PolicyAst.Not(new PolicyAst.Attr("noOwner", "true"));
  }

  /**
   * A clock for one deadline: once armed (after the deadline is made), the first read stops until
   * {@link #resume()}, and returns a time past the deadline if {@link #expire()} was called.
   */
  private static final class PausingClock implements LongSupplier {
    private final AtomicBoolean armed = new AtomicBoolean();
    private final AtomicBoolean expired = new AtomicBoolean();
    private final CountDownLatch paused = new CountDownLatch(1);
    private final CountDownLatch resumed = new CountDownLatch(1);

    QueryDeadline deadline() {
      final QueryDeadline deadline = QueryDeadline.after(SECOND, this);
      armed.set(true);
      return deadline;
    }

    @Override
    public long getAsLong() {
      if (armed.compareAndSet(true, false)) {
        paused.countDown();
        awaitQuietly(resumed);
      }
      return expired.get() ? 2 * SECOND : 0L;
    }

    void awaitPaused() throws InterruptedException {
      assertTrue(paused.await(30, TimeUnit.SECONDS), "the expansion never read the clock");
    }

    void expire() {
      expired.set(true);
    }

    void resume() {
      resumed.countDown();
    }

    private static void awaitQuietly(final CountDownLatch latch) {
      try {
        latch.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * One team of {@code size} members, each owning one table, the team owning one, and another team
   * with one member owning one table.
   */
  private record Catalog(
      DatasetGraph dataset, String bigTeam, List<String> members, String otherTeam) {
    static Catalog withTeamOf(final int size) {
      final DatasetGraph dataset = DatasetGraphFactory.createTxnMem();
      final String bigTeam = id(0xA, size);
      final String otherTeam = id(0xA, size + 1);
      final List<String> members =
          IntStream.range(0, size).mapToObj(number -> id(0xB, number)).toList();
      for (int number = 0; number < size; number++) {
        add(dataset, team(bigTeam), "has", user(members.get(number)));
        add(dataset, table(number), "hasOwner", user(members.get(number)));
      }
      add(dataset, table(size), "hasOwner", team(bigTeam));
      add(dataset, team(otherTeam), "has", user(id(0xC, 1)));
      add(dataset, table(size + 1), "hasOwner", user(id(0xC, 1)));
      return new Catalog(dataset, bigTeam, members, otherTeam);
    }

    AuthIndex index() {
      return AuthIndex.build(dataset, null);
    }

    PolicyAst leaf() {
      return new PolicyAst.OwnerInTeam(List.of(bigTeam), MembershipDigest.of(members));
    }

    PolicyAst otherLeaf() {
      return new PolicyAst.OwnerInTeam(
          List.of(otherTeam), MembershipDigest.of(List.of(id(0xC, 1))));
    }
  }

  /** Up to 60 users, 6 teams and 300 tables with random owners and memberships. */
  private record RandomCatalog(
      DatasetGraph dataset, List<String> teams, Map<String, Set<String>> members) {
    static RandomCatalog of(final Random random) {
      final DatasetGraph dataset = DatasetGraphFactory.createTxnMem();
      final List<String> users =
          IntStream.range(0, 1 + random.nextInt(60)).mapToObj(n -> id(0xB, n)).toList();
      final List<String> teams = IntStream.range(0, 6).mapToObj(n -> id(0xA, n)).toList();
      final Map<String, Set<String>> members = new HashMap<>();
      teams.forEach(team -> members.put(team, new HashSet<>()));
      for (final String user : users) {
        for (final String team : teams) {
          if (random.nextInt(5) == 0) {
            members.get(team).add(user);
            add(dataset, team(team), "has", user(user));
          }
        }
      }
      for (int table = 0; table < 1 + random.nextInt(300); table++) {
        final int pick = random.nextInt(users.size() + teams.size() + 3);
        if (pick < users.size()) {
          add(dataset, table(table), "hasOwner", user(users.get(pick)));
        } else if (pick < users.size() + teams.size()) {
          add(dataset, table(table), "hasOwner", team(teams.get(pick - users.size())));
        } else {
          add(dataset, table(table), "name", BASE + "unowned");
        }
      }
      return new RandomCatalog(dataset, teams, members);
    }

    List<String> someTeams(final Random random) {
      final List<String> picked = new ArrayList<>(teams);
      Collections.shuffle(picked, random);
      return List.copyOf(picked.subList(0, 1 + random.nextInt(3)));
    }

    Set<String> membersOf(final List<String> picked) {
      final Set<String> union = new HashSet<>();
      picked.forEach(team -> union.addAll(members.get(team)));
      return union;
    }
  }

  private static void add(
      final DatasetGraph dataset,
      final String subject,
      final String predicate,
      final String object) {
    dataset.add(GRAPH, uri(subject), uri(OM + predicate), uri(object));
  }

  private static Node uri(final String value) {
    return NodeFactory.createURI(value);
  }

  private static String table(final int number) {
    return BASE + "entity/table/" + "%08x-7777-7777-7777-777777777777".formatted(number);
  }

  private static String user(final String id) {
    return BASE + "entity/user/" + id;
  }

  private static String team(final String id) {
    return BASE + "entity/team/" + id;
  }

  private static String id(final int prefix, final int number) {
    return "%08x-0000-0000-0000-%012x".formatted(prefix, number);
  }
}

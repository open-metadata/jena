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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.apache.jena.dboe.transaction.txn.Transaction;
import org.apache.jena.query.QueryCancelledException;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.apache.jena.tdb2.sys.TDBInternal;

/**
 * Bounded per-dataset cache of immutable {@link AuthIndex} snapshots synchronized with TDB2 MVCC
 * transaction versions, TDB2 compaction switches, and explicit plugin write notifications.
 */
public final class AuthIndexRegistry {
  static final int MAX_DATASETS = 128;

  private final Map<String, DatasetEntry> entries =
      Collections.synchronizedMap(
          new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<String, DatasetEntry> eldest) {
              return size() > MAX_DATASETS;
            }
          });

  /** Marks {@code datasetName} dirty after a write commits (for non-TDB2 and defense-in-depth). */
  public void invalidate(final String datasetName) {
    final String key = normalizeName(datasetName);
    final DatasetEntry entry = entries.get(key);
    if (entry != null) {
      entry.writeGeneration.incrementAndGet();
    }
  }

  /**
   * Returns an {@link AuthIndex} matching the caller's active read transaction on {@code dataset}.
   * For TDB2, caches by {@code (tdbInstance, tdbDataVersion)} so concurrent readers share snapshots
   * safely across writes and compactions. For non-TDB2 stores without an exact read-snapshot
   * version, builds a fresh index inside the caller's read transaction so concurrent writes can
   * never leave a stale cached index.
   */
  public AuthIndex getOrBuild(final String datasetName, final DatasetGraph dataset) {
    return getOrBuild(datasetName, dataset, QueryDeadline.NONE);
  }

  /** As {@link #getOrBuild(String, DatasetGraph)}, giving up at {@code deadline}. */
  AuthIndex getOrBuild(
      final String datasetName, final DatasetGraph dataset, final QueryDeadline deadline) {
    final DatasetGraphTDB tdb = TDBInternal.getDatasetGraphTDB(dataset);
    final AuthIndex resolved;
    if (tdb == null) {
      resolved = AuthIndex.build(dataset, null, deadline);
    } else {
      final DatasetEntry entry = entryFor(normalizeName(datasetName));
      final long tdbDataVersion = readTdbDataVersion(tdb);
      final long writeGen = entry.writeGeneration.get();
      final Snapshot existing = entry.snapshot;
      if (matches(existing, tdb, tdbDataVersion, writeGen)) {
        resolved = existing.index();
      } else {
        resolved = rebuildOrLoad(entry, dataset, tdb, tdbDataVersion, writeGen, deadline);
      }
    }
    return resolved;
  }

  private AuthIndex rebuildOrLoad(
      final DatasetEntry entry,
      final DatasetGraph dataset,
      final DatasetGraphTDB tdb,
      final long tdbDataVersion,
      final long writeGenBeforeBuild,
      final QueryDeadline deadline) {
    lockBefore(entry.rebuildLock, deadline);
    try {
      final Snapshot existing = entry.snapshot;
      final long currentWriteGen = entry.writeGeneration.get();
      final AuthIndex result;
      if (matches(existing, tdb, tdbDataVersion, currentWriteGen)) {
        result = existing.index();
      } else {
        result = AuthIndex.build(dataset, tdb, deadline);
        final long writeGenAfterBuild = entry.writeGeneration.get();
        final DatasetGraphTDB currentTdb = TDBInternal.getDatasetGraphTDB(dataset);
        if (shouldCache(
            existing, tdb, currentTdb, tdbDataVersion, writeGenBeforeBuild, writeGenAfterBuild)) {
          entry.snapshot = new Snapshot(tdb, tdbDataVersion, writeGenAfterBuild, result);
        }
      }
      return result;
    } finally {
      entry.rebuildLock.unlock();
    }
  }

  /** Another reader may be rebuilding; waiting for it must not outlast the query's deadline. */
  static void lockBefore(final ReentrantLock lock, final QueryDeadline deadline) {
    try {
      if (!lock.tryLock(Math.max(0, deadline.remainingNanos()), TimeUnit.NANOSECONDS)) {
        throw new QueryCancelledException();
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new QueryCancelledException();
    }
  }

  private static boolean matches(
      final Snapshot snapshot,
      final DatasetGraphTDB tdb,
      final long tdbDataVersion,
      final long writeGen) {
    final boolean matched;
    if (snapshot == null || snapshot.tdbInstance() != tdb) {
      matched = false;
    } else if (tdb != null) {
      matched = tdbDataVersion >= 0 && snapshot.tdbDataVersion() == tdbDataVersion;
    } else {
      matched = snapshot.writeGeneration() == writeGen;
    }
    return matched;
  }

  static boolean shouldCache(
      final Snapshot existing,
      final DatasetGraphTDB tdb,
      final DatasetGraphTDB currentTdb,
      final long tdbDataVersion,
      final long writeGenBeforeBuild,
      final long writeGenAfterBuild) {
    final boolean cacheable;
    if (tdb != null) {
      if (tdbDataVersion < 0 || (currentTdb != null && currentTdb != tdb)) {
        // Never let a retired pre-compaction TDB2 instance overwrite the cache of the active one.
        cacheable = false;
      } else if (existing != null && existing.tdbInstance() == tdb) {
        // Never overwrite a newer MVCC snapshot with an older long-running read transaction.
        cacheable = tdbDataVersion >= existing.tdbDataVersion();
      } else {
        cacheable = true;
      }
    } else {
      cacheable = writeGenBeforeBuild == writeGenAfterBuild;
    }
    return cacheable;
  }

  private static long readTdbDataVersion(final DatasetGraphTDB tdb) {
    long version = -1L;
    if (tdb != null) {
      final Transaction transaction = tdb.getTxnSystem().getThreadTransaction();
      if (transaction != null) {
        version = transaction.getDataVersion();
      }
    }
    return version;
  }

  private DatasetEntry entryFor(final String key) {
    synchronized (entries) {
      return entries.computeIfAbsent(key, ignored -> new DatasetEntry());
    }
  }

  private static String normalizeName(final String datasetName) {
    return datasetName == null ? "" : datasetName;
  }

  private static final class DatasetEntry {
    private final AtomicLong writeGeneration = new AtomicLong();
    private final ReentrantLock rebuildLock = new ReentrantLock();
    private volatile Snapshot snapshot;
  }

  record Snapshot(
      DatasetGraphTDB tdbInstance, long tdbDataVersion, long writeGeneration, AuthIndex index) {}
}

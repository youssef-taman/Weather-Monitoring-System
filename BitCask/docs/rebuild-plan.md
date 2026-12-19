# BitCask Rebuild Plan

Status: accepted 2026-12-10
Scope: rebuild the embedded BitCask engine from scratch, test-first, in phases.
Related: `CONTEXT.md`, `docs/adr/0001-rebuild-format-no-migration.md`,
`docs/adr/0002-engine-is-a-plain-library.md`,
`docs/adr/0003-recovery-without-manifest.md`.

## Decisions

- **Public API** follows the BitCask paper: `open`, `get`, `put`, `delete`,
  `keys`, `fold`, `compact`, `sync`, `close`. The paper's `merge` is called
  **compaction** and exposed as `compact()`.
- **Plain library**: no Spring or Lombok inside BitCask. CentralStation owns
  bean creation and property binding.
- **No legacy format**: existing `.data`/`.hint` files are not readable. The
  new format is versioned per segment.
- **Strings at the boundary**: `String` keys and values encoded as UTF-8;
  `get` returns `Optional<String>`.
- **Logical sequence** orders records, never wall-clock timestamps.
- **Thread-safe internally**: many readers, one writer, plus an engine-owned
  compaction scheduler.
- **Durability is explicit**: `syncOnPut` defaults to false; CentralStation
  enables it.
- **One writer process**: the writer takes an exclusive `.lock`; read-only
  handles take shared locks.
- **No manifest**: segments and hints only; the active segment is the highest
  data file without a valid hint. See ADR 0003.

## On-disk format

```
<id>.data    segment header + records
<id>.hint    latest records of a sealed segment
.lock        process lock (writer exclusive, readers shared)
<id>.data.tmp / <id>.hint.tmp    compaction temporaries, ignored on recovery
```

- Segment ids are non-negative and strictly increasing.
- A **segment header** carries a magic value and format version. Files without
  a valid header are rejected as BitCask segments.
- A **record** is:
  `[crc32c:4][sequence:8][keySize:4][valueSize:4][flags:1][key:N][value:M]`.
  The CRC covers everything after the CRC field. Flag bit 0 means tombstone;
  tombstone values have size 0.
- A **hint entry** is:
  `[crc32c:4][sequence:8][valueOffset:8][valueSize:4][keySize:4][flags:1][key:N]`.
  The hint file starts with the same magic/version header as a segment.
- Keys and values are UTF-8 bytes. Null keys and values are rejected; empty
  keys and values are allowed.
- **Logical sequence**: persisted in every record. The next sequence is
  recovered as `max(sequence) + 1`, so it is monotonic across restarts.
- **Tie-break**: if two records carry the same sequence for a key, the record
  in the higher segment id wins. Compaction relies on this.

## Runtime model

- **Key directory**: in memory, `key -> (segmentId, valueOffset, valueSize,
  sequence, tombstone)`.
- **Active segment**: the highest-numbered `.data` file without a valid hint.
  A clean `close()` does not hint the active segment, so the next open reuses
  and appends to it. If no active segment exists, a new one is created.
- **Rotation**: when appending a record would exceed `maxSegmentBytes`, write a
  hint for the active segment, fsync it, then open the next id as active. A
  single record larger than the limit is written alone in its own segment.
- **Recovery**: load valid hints for sealed segments; scan every hint-less
  file; stop at the first incomplete or invalid record; truncate only the
  chosen active segment's incomplete tail. Orphan hints and `.tmp` files are
  ignored and cleaned by read-write opens.
- **Compaction**: covers all sealed segments at once. Copy live records,
  preserving their sequences, into a new segment; drop tombstones whose latest
  record is included; write the merged hint and data as temporaries, fsync
  both, rename the hint first and the data second, then swap key-directory
  entries under the write lock and delete obsolete files. Crash leftovers are
  reclaimed by the next compaction.
- **Compaction trigger**: `compact()` runs manually and compacts sealed
  segments that contain stale or tombstone bytes. The engine's scheduler wakes
  every `compactionInterval` and runs compaction only when the stale-byte ratio
  of sealed segments meets `minGarbageRatio`. `Duration.ZERO` disables the
  scheduler; read-only stores never start it.
- **Locking**: one writer process per directory; read-only handles share the
  directory lock. Inside a process, a read-write lock allows concurrent
  `get`/`keys`/`fold`, serializes `put`/`delete`, and takes the write lock only
  for the key-directory swap during compaction.
- **Durability**: `syncOnPut=true` fsyncs after every `put`/`delete`.
  `sync()` forces pending writes. `close()` flushes. With `syncOnPut=false` a
  crash may lose recent writes but never leaves a partially valid record: the
  incomplete tail is truncated.

## TDD protocol

- Every phase starts with failing tests and ends with `mvn -pl BitCask test`
  green. No skipped or ignored tests.
- Tests use `@TempDir`, small segment limits, and no `Thread.sleep`.
  Scheduler tests use a package-private tick method; one integration test may
  use a short interval.
- Crash tests spawn a child JVM that writes and calls `Runtime.halt`, then
  reopen the same directory in the test JVM.
- No new dependencies are planned. Add property-based testing or benchmarks
  only if a phase proves the need.

## Phase 0 — Contract and baseline

Deliverables:

- `BitCask.java` and `BitCaskOptions.java`.
- This plan, three ADRs, and the `CONTEXT.md` segment-header term.
- Removal of the old implementation, old tests, stale `target/`, and the stale
  CentralStation config.

Acceptance:

- `mvn -o -q -pl BitCask compile` passes.
- No old engine classes or tests remain.
- No engine behavior is implemented.

## Phase 1 — Core base implementation

Deliverables:

- Segment header encoding/validation; record codec with CRC32C, sequence,
  sizes, and flags; segment append, positional read, and scan.
- Key directory; logical sequence counter.
- `open` (read-write), `put`, `get`, `keys`, `fold`, `sync` (basic), `close`.
- Recovery by scanning all data files; active-segment selection and reuse;
  incomplete-tail truncation.
- Rotation at `maxSegmentBytes`.
- `delete`, `compact`, read-only mode, hints, and the scheduler still throw
  `UnsupportedOperationException`.

Tests:

- `recordRoundTripPreservesKeyValueSequenceAndFlags`
- `emptyDirectoryCreatesInitialSegment`
- `putThenGetReturnsValue`
- `overwriteReturnsLatestValueWithoutTimestampSleeps`
- `missingKeyReturnsEmpty`
- `keysReturnsStoredKeys`
- `foldAccumulatesAllPairs`
- `reopenRestoresKeysAndValues`
- `reopenReusesActiveSegmentInsteadOfCreatingEmptyFile`
- `incompleteActiveTailIsTruncatedOnOpen`
- `rotationCreatesNewSegmentAtSizeLimit`
- `reopenAfterRotationRestoresAllKeys`
- `logicalSequenceContinuesIncreasingAfterReopen`
- `recordLargerThanSegmentLimitGetsItsOwnSegment`
- `closeIsIdempotent`

Acceptance: all tests green; reopening after every scenario preserves live
data; no timestamps anywhere.

## Phase 2 — Durability, checksums, and crash recovery

Deliverables:

- `syncOnPut`, `sync()`, fsync on rotation and close.
- CRC validation on read and recovery; `CorruptRecordException` for invalid
  records reached by `get`/`fold`.
- Recovery policy: incomplete or corrupt active tail is truncated; a sealed
  hint-less file keeps its valid prefix; hinted files are trusted after hint
  validation.
- Child-JVM crash harness.

Tests:

- `syncOnPutTrueSurvivesCrash`
- `syncOnPutFalseKeepsRecoverablePrefix`
- `crashDuringRotationRecovers`
- `corruptRecordRaisesCorruptRecordExceptionOnRead`
- `corruptActiveTailIsTruncatedOnOpen`
- `syncForcesPendingWrites`
- `closeFlushesToDisk`

Acceptance: acknowledged writes survive with `syncOnPut=true`; with `false`
the store reopens without corruption and loses only a suffix.

## Phase 3 — Deletion and tombstones

Deliverables:

- `delete` appends a tombstone.
- `get` returns empty, `keys` and `fold` exclude deleted keys.
- Tombstone ordering across restarts, rotation, and recovery.

Tests:

- `deleteHidesKeyFromGetKeysAndFold`
- `deleteMissingKeyIsNoOp`
- `deletePersistsAcrossReopen`
- `putAfterDeleteWins`
- `tombstoneSequenceWinsOverOlderValue`
- `tombstoneSurvivesRotationAndReopen`

Acceptance: all tests green; deleting then reopening never resurrects a value.

## Phase 4 — Read-only mode and process locks

Deliverables:

- `readOnly` option; read-only open requires an existing store and rejects
  `put`, `delete`, and `compact` with `IllegalStateException`.
- `.lock` file: writer exclusive, readers shared; lock released on close and
  process death.
- Same-JVM duplicate opens fail with `IOException`.

Tests:

- `readOnlyHandleReadsExistingStore`
- `readOnlyHandleRejectsWrites`
- `readOnlyOpenOnMissingStoreFails`
- `secondWriterFailsWhileWriterOpen`
- `multipleReadersCanOpenTogether`
- `writerFailsWhileReaderOpen`
- `lockIsReleasedOnClose`
- `lockIsReleasedOnProcessCrash`

Acceptance: cross-process cases pass with child JVMs; lock files never block a
later clean open.

## Phase 5 — Hint files

Deliverables:

- Hint writing on rotation and compaction.
- Hint validation (header and per-entry CRC); recovery uses a valid hint;
  missing or corrupt hints fall back to a data scan.
- Active segment never has a hint; orphan hints are ignored and cleaned by
  read-write opens.

Tests:

- `rotationWritesHintForSealedSegment`
- `activeSegmentHasNoHint`
- `hintRecoveryMatchesFullScan`
- `corruptHintFallsBackToDataScan`
- `missingHintFallsBackToDataScan`
- `orphanHintIsIgnoredAndCleaned`
- `hintChecksumRejectsCorruption`

Acceptance: hint-based recovery produces exactly the same key directory as
full scan; corrupted hints never prevent opening.

## Phase 6 — Manual compaction

Deliverables:

- `compact()` compacts all sealed segments containing stale or tombstone bytes;
  no-op when none.
- Replacement segment and hint with higher ids; sequence-preserving copies;
  tombstone dropping when the latest record is in the compacted set; keydir
  swap and obsolete-file deletion; crash-safe commit order.
- Manual compaction on a read-only store throws.

Tests:

- `compactPreservesLatestValues`
- `compactRemovesStaleRecords`
- `compactDropsTombstones`
- `compactSkipsWhenNoGarbage`
- `compactIsIdempotent`
- `compactThenReopen`
- `crashDuringCompactionLeavesRecoverableStore`
- `compactDeletesObsoleteDataAndHintFiles`
- `compactionTieBreakPrefersHigherSegmentId`

Acceptance: live data and sequences are preserved; repeated compaction does
not grow the store; every crash point reopens to a consistent store.

## Phase 7 — Thread safety and automatic compaction

Deliverables:

- Internal read-write lock; concurrent readers, serialized writers.
- Engine-owned scheduler: daemon thread, `compactionInterval`, garbage-ratio
  threshold, package-private tick for tests, stopped by `close()`.
- Read-only and zero-interval stores run no scheduler.
- Compaction concurrent with writes: snapshot under read lock, copy live
  records, swap only entries whose sequence still matches, keep newer writes.

Tests:

- `concurrentPutsAndGetsStayConsistent`
- `concurrentDeleteAndFoldStayConsistent`
- `writesDuringCompactionAreNotLost`
- `schedulerCompactsWhenGarbageRatioExceeded`
- `schedulerSkipsBelowGarbageRatio`
- `zeroIntervalDisablesScheduler`
- `closeStopsScheduler`
- `readOnlyDoesNotStartScheduler`
- `syncAndCompactDoNotDeadlock`

Acceptance: stress tests pass with timeouts; no lost acknowledged writes; no
scheduler threads survive `close()`.

## Phase 8 — CentralStation wiring

Deliverables:

- `BitCaskProperties` (`bitcask.*`) and `BitCaskConfiguration` with a
  `@Bean(destroyMethod = "close")`.
- Controller and service depend on the `BitCask` interface, `Optional`-aware.
- Options mapped from properties: path, max segment bytes, compaction interval,
  minimum garbage ratio, sync-on-put.
- Restore a green root build.

Tests:

- `springContextLoadsBitCaskBean`
- `optionsBindFromProperties`
- `serviceStoresAndReadsThroughBean`
- `controllerListsAndReadsKeys`
- `shutdownClosesStore`

Acceptance: `mvn test` at the repository root passes.

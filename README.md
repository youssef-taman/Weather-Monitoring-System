# Weather Monitoring System

## Description

Each `weather station` emits the current weather status readings to the `central base station` for persistence and analysis.<br>
Kafka is used for reliable and asynchronous message passing between services, ensuring efficient communication and data flow.<br>
Elasticsearch powers analytics and visualization, enabling real-time data exploration and insights.<br>
We also implemented our own version of the Riak Bitcask key-value store, focusing on high performance and persistence.

## System Architecture

The system is composed of three stages:
* Data Acquisition: multiple weather stations that feed a queueing service (Kafka) with
their readings.
* Data Processing & Archiving: The base central station consumes the streamed
data and archives all data in the form of Parquet files.
* Indexing: Two variants of the index are maintained
  * Key-value store (Bitcask) for the latest reading from each station
  * ElasticSearch / Kibana that are running over the Parquet files

![image](https://github.com/user-attachments/assets/7d27490e-03b9-4349-96f7-e2338ae54285)

## BitCask Storage Engine

`BitCask` is an embedded, append-only key/value storage engine implemented as a plain Java library. It follows the BitCask design popularized by Riak: every write is appended to a log-structured segment file, and an in-memory key directory maps each key to the location of its latest value. Reads therefore need at most one disk seek, while writes are sequential appends.

The engine is the project's key-value index for the latest weather reading from each station. It has no Spring or Lombok dependencies; CentralStation owns bean creation and property binding, so the module can also be embedded in any other JVM application.

### Design

#### Segments and records

- Data lives in numbered `<id>.data` files. Segment ids are non-negative and strictly increasing.
- Every segment starts with a segment header containing the `BITCASK\0` magic value and a format version. Files without a valid header are rejected, and the format version is stored per segment.
- A record is encoded as `[crc32c:4][sequence:8][keySize:4][valueSize:4][flags:1][key:N][value:M]`. The CRC32C covers everything after the checksum field. Flag bit 0 marks a tombstone.
- Keys and values are UTF-8 strings. Null keys and values are rejected; empty keys and values are allowed.

#### Key directory and ordering

- The key directory is an in-memory map from each key to `(segmentId, valueOffset, valueSize, sequence, tombstone)`.
- `get` reads only the value bytes from the segment. `keys` and `fold` walk the key directory.
- Every record carries a persisted, monotonically increasing logical sequence. The newest record for a key is the one with the highest sequence; if two records share a sequence, the record in the higher segment id wins.
- Sequences continue increasing across reopens: the next sequence is `max(sequence) + 1`. Wall-clock timestamps are never used.
- A tombstone records a deletion with a sequence, so deletions survive recovery and compaction.

#### Recovery

- Opening a store rebuilds the key directory from hint files and data segments.
- Valid hints are trusted; hint-less segments are scanned. Scanning stops at the first incomplete or invalid record, and an incomplete active tail is truncated.
- Orphan hints and compaction `.tmp` files are ignored and cleaned by read-write opens.
- There is no manifest. The active segment is the highest-numbered `.data` file without a valid hint. A clean `close()` does not hint the active segment, so the next open reuses and appends to it.

#### Rotation and hints

- When an append would exceed `maxSegmentBytes`, the active segment is sealed: a hint is written and fsynced, then the next segment id becomes active.
- A single record larger than the limit gets its own segment.
- A `<id>.hint` file is a checksummed index of a sealed segment's latest records. It starts with the same magic/version header as a segment.
- A hint entry is `[crc32c:4][sequence:8][valueOffset:8][valueSize:4][keySize:4][flags:1][key:N]`.
- Recovery uses a valid hint instead of scanning the segment; a missing or corrupt hint falls back to a data scan.

#### Compaction

- `compact()` reclaims stale records and tombstones from sealed segments by copying live records, with their sequences, into a new segment and hint.
- The merged data and hint are written as temporaries and fsynced. The hint is renamed first and the data second, then the key directory is swapped and obsolete files are deleted. A crash at any point leaves a recoverable store.
- Automatic compaction runs on an engine-owned scheduler every `compactionInterval` when the stale-byte ratio of sealed segments reaches `minGarbageRatio`. `Duration.ZERO` disables the scheduler.

#### Durability

- `syncOnPut=true` fsyncs after every `put` and `delete`; `sync()` forces pending writes; `close()` flushes before releasing the store.
- With `syncOnPut=false`, a crash may lose recent writes, but recovery never keeps a partial record: the incomplete tail is truncated.

#### Concurrency and locking

- A store directory has one writer process at a time. The writer takes an exclusive `.lock`; read-only handles take shared locks.
- Inside a process, a read-write lock allows concurrent `get`/`keys`/`fold`, serializes `put`/`delete`, and takes the write lock only for the key-directory swap during compaction.
- Compaction runs concurrently with writes: it snapshots under a read lock, copies live records, and swaps only entries whose sequence still matches, preserving newer writes.

### API

```java
Path dir = Path.of("data/bitcask");
try (BitCask store = BitCask.open(dir, BitCaskOptions.defaults())) {
    store.put("station-1", "{\"tempC\":21.5}");
    Optional<String> latest = store.get("station-1");
    store.delete("station-1");
    store.compact();
    store.sync();
}
```

| Method | Description |
| --- | --- |
| `BitCask.open(Path, BitCaskOptions)` | Opens an existing store or creates a new one. |
| `get(String)` | Returns the live value for a key, or empty when the key is absent or deleted. |
| `put(String, String)` | Stores or replaces the value for a key. |
| `delete(String)` | Appends a tombstone; deleting an absent key is a no-op. |
| `keys()` | Returns a snapshot of the live keys. |
| `fold(FoldFunction, A)` | Folds over all live key/value pairs in an unspecified order. |
| `compact()` | Reclaims stale records and tombstones from sealed segments. |
| `sync()` | Forces buffered writes to durable storage. |
| `close()` | Flushes pending writes and releases segments, the scheduler, and the directory lock. |

`BitCaskOptions` configures:

- `readOnly` — reject writes and take a shared lock.
- `syncOnPut` — fsync after every write (default `false`).
- `maxSegmentBytes` — rotate the active segment at this size (default 10 MiB).
- `compactionInterval` — delay between automatic compaction checks (default 10 minutes; `Duration.ZERO` disables the scheduler).
- `minGarbageRatio` — stale-byte ratio that triggers automatic compaction (default `0.5`).

### File layout

```text
<id>.data       segment header + records
<id>.hint       latest records of a sealed segment
.lock           writer-exclusive / reader-shared process lock
<id>.data.tmp   compaction temporaries, ignored on recovery
<id>.hint.tmp
```

### Build & Test

```bash
mvn -o -q -pl BitCask test
```

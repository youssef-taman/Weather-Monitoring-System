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

`BitCask` is an embedded, append-only key/value store implemented as a plain Java library. Writes are appended to log-structured segment files, while an in-memory key directory maps each key to its latest value on disk, keeping reads to at most one disk seek.

### Design

- **Segments and records**: data lives in numbered `<id>.data` files with a versioned header. Records carry a CRC32C checksum, a persisted logical sequence, flags (including tombstones), and UTF-8 keys and values.
- **Ordering and key directory**: each key maps to its latest value location, sequence, and tombstone state. Logical sequences, not timestamps, determine which record is newest.
- **Recovery**: opening a store rebuilds the key directory from hint files or data segments, reuses the active segment, and truncates an incomplete tail.
- **Rotation and hints**: the active segment is sealed when it would exceed `maxSegmentBytes`, and a `.hint` index is written to speed recovery. Missing or corrupt hints fall back to scanning the data segment.
- **Compaction**: `compact()` copies live records into a new segment, swaps the key directory, and reclaims stale records and tombstones. It can also run automatically based on `compactionInterval` and `minGarbageRatio`.
- **Durability and concurrency**: `syncOnPut` fsyncs every write and `sync()` flushes on demand. A `.lock` permits one writer process per directory; within a process, reads are concurrent and writes are serialized.

### API

```java
try (BitCask store = BitCask.open(Path.of("data/bitcask"), BitCaskOptions.defaults())) {
    store.put("station-1", "{\"tempC\":21.5}");
    Optional<String> latest = store.get("station-1");
    store.delete("station-1");
    store.compact();
    store.sync();
}
```

Operations: `open`, `get`, `put`, `delete`, `keys`, `fold`, `compact`, `sync`, `close`. Options: `readOnly`, `syncOnPut`, `maxSegmentBytes`, `compactionInterval`, `minGarbageRatio`.

### Build & Test

```bash
mvn -o -q -pl BitCask test
```

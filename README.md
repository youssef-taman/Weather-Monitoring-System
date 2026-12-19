# Mana5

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

## BitCask Storage Engine — Current Implementation

The `BitCask` module is an embedded, append-only key/value storage engine implemented as a plain Java library. Phase 1 of the rebuild is complete.

### Implemented (Phase 1)

- **Segments**: numbered `<id>.data` files beginning with a 12-byte segment header (`BITCASK\0` magic and format version 1). Records store a CRC32C checksum, logical sequence, key/value UTF-8 sizes, flags, and data.
- **Core API**: `BitCask.open`, `get`, `put`, `keys`, `fold`, `sync`, and idempotent `close`.
- **Key directory**: in-memory mapping from each key to its latest segment, value offset, value size, logical sequence, and tombstone state.
- **Recovery**: scans existing segments, rebuilds the key directory, reuses the active segment, and truncates an incomplete active tail.
- **Rotation**: opens a new segment when an append would exceed `maxSegmentBytes`; a single oversized record gets its own segment.
- **Ordering**: logical sequences are persisted and continue increasing across reopens.

### Not Yet Implemented

Deletion and tombstones, read-only mode and `.lock` files, hint files, manual and automatic compaction, the compaction scheduler, and CentralStation Spring wiring (Phases 2–8 of `BitCask/docs/rebuild-plan.md`).

### Build & Test

```bash
mvn -o -q -pl BitCask test
```

Phase 1 currently passes 15 tests.

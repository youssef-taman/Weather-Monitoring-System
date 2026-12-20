# BitCask

This context defines the storage engine's data and recovery vocabulary. It keeps the on-disk format and the in-memory key directory consistent across implementation and documentation.

## Storage

**Segment**: A numbered append-only file containing a segment header followed by encoded records.

**Segment header**: A magic value and format version at the start of a segment that identify the file as a BitCask segment and its on-disk format.

**Active segment**: The one segment that accepts new records.
_Avoid_: Current file

**Sealed segment**: A segment that no longer accepts writes and may be compacted.
_Avoid_: Closed file

**Record**: A checksummed encoding of a key, value, logical sequence, and flags.

**Tombstone**: A record marking a key as deleted while preserving deletion ordering during recovery and compaction.
_Avoid_: Delete marker, null value

**Logical sequence**: A persisted, monotonically increasing number that determines which record for a key is newest.
_Avoid_: Timestamp, write time

**Live record**: The latest record for a key when it is not a tombstone.

**Stale record**: A record superseded by a record with a greater logical sequence for the same key.

**Corrupt record**: A record whose bytes do not match its stored checksum or declared sizes.

**Incomplete tail**: The end of a segment containing fewer bytes than a complete record requires.

**Valid prefix**: The complete, valid records before the first incomplete or corrupt record in a segment.

**Garbage**: Segment bytes that no current key directory entry references and compaction can reclaim.

## Index and maintenance

**Key directory**: The in-memory map from each key to its latest segment, value offset, value size, sequence, and tombstone state.
_Avoid_: Key index, cache

**Hint file**: A checksummed index of a sealed segment's latest records, used to accelerate recovery.

**Rotation**: Sealing the active segment and opening a new active segment when the configured size limit would be exceeded.

**Compaction**: Copying latest records from sealed segments to a replacement segment, swapping key directory entries, and reclaiming obsolete segments.

**Durable write**: A write that has been forced to persistent storage so it survives a crash.

**Recovery**: Rebuilding the key directory from segment records or valid hint files and truncating an incomplete active tail.

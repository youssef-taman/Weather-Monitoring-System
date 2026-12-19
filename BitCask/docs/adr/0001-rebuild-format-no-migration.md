# Rebuild the storage format without migration

Status: accepted

The old engine writes wall-clock timestamps in unchecksummed records, and the
previous attempt at a checksummed, logical-sequence format was lost. The
project has no production data, so the rebuild defines a new on-disk format
(segment headers, CRC32C records, logical sequences, tombstones) and
deliberately cannot read existing `.data` or `.hint` files. Keeping the old
format would force timestamp ordering and checksum-free records into the new
engine.

## Consequences

- Existing store directories must be deleted rather than opened; `open` rejects
  files without a valid segment header.
- The format can evolve during the phased rebuild without migration code.
- Any future format change needs the same explicit reset or a real migration
  plan.

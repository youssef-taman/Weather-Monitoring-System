# Recovery uses no manifest

Status: accepted

The earlier design added a manifest to track the active segment and format
version. The rebuild instead follows the paper: data segments plus hint files,
with the active segment defined as the highest-numbered data file without a
valid hint. Persisted logical sequences decide which duplicate survives
recovery, so crash leftovers from a compaction are harmless and reclaimed
later. A manifest would add a second atomic-write protocol for information
that can be inferred.

## Consequences

- The active-segment rule must be implemented identically in recovery, hint
  writing, and tooling.
- The format version lives in every segment header rather than in one file.
- Orphan hints and `.tmp` files are ignored and cleaned by read-write opens.

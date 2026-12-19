# Context Map

## Contexts

- [BitCask](./BitCask/CONTEXT.md): embedded, append-only key/value storage used by CentralStation.

## Relationships

- **CentralStation → BitCask**: CentralStation creates and closes the store through a Spring bean; application code depends on the `BitCask` interface.

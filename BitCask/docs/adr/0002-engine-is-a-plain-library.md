# BitCask is a plain Java library

Status: accepted

BitCask is an embedded storage engine, not an application component. The
module therefore carries no Spring or Lombok dependency: callers construct a
store through `BitCask.open`, and CentralStation's configuration class owns
bean creation and property binding. Keeping Spring inside the module would
force every engine test to boot an application context and would tie the
storage lifecycle to a framework.

## Consequences

- CentralStation needs a small `@Configuration`/`@ConfigurationProperties`
  pair (Phase 8).
- Engine tests are plain JUnit and construct stores directly.
- The module can be reused outside Spring without change.

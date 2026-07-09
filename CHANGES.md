# Changes

## 0.1.0 (unreleased)

### Features

- Transactional kernel: one event, one database transaction, one checkpoint. Hierarchical constraint
  validation against the tree's pinned artifact; no external I/O inside the transaction.
- Compiler emitting immutable, content-addressed execution artifacts, with actionable errors for
  hierarchical mistakes (terminal parent permitting non-terminal children, missing aggregation rules,
  effects emitted where not permitted, awaits no effect can satisfy).
- Closed declarative constraint vocabulary: parent state, ancestor state, aggregate counters,
  outstanding effects.
- Kernel-maintained parent aggregate counters tracking current membership.
- Effect lifecycle with acknowledgement as a distinct state, per-effect uncertainty policies
  (retry-safe / query / manual), dispatch retry with backoff, timeout scheduling, and callback
  correlation on external request id.
- Store effects sharing the effect lifecycle, with an idempotent write log.
- Standard `FileBatchTransaction` process profile, and a reference batch application covering four
  integration shapes: synchronous REST, store write, acknowledge-then-callback, and a queue send whose
  consumer answers later on another channel.
- Downward event routing (`plan/emit-to`), so a transition can command a child it just created.
- Callback correlation by `correlation_key` for integrations that return no request id.
- Java SDK: `@Transition` annotations and a fluent plan builder over the same core.
- Replay: audit, deterministic verification, and investigation ("why was this valid?").
- Inspection, chain views, Graphviz export, determinism linting, health metrics, and the `txsm` CLI.
- Test harness with scripted fake effect and store adapters.

- Kernel persistence layer: generic execution-tree schema (`execution_tree`, `state_node`,
  `node_transition_log`, `event_log`, `effect_instance`, `effect_attempt`, `outbox`,
  `timeout_schedule`, `runtime_record`, `effect_write_log`, `execution_artifact`) with no
  process-profile assumptions.
- Optimistic locking on state nodes, allowing sibling nodes to advance in parallel within one
  logical execution tree.
- Append-only transition-log checkpoints carrying hierarchical context hash and constraint read-set.
- S-expression state patch format (`assoc-in`, `dissoc-in`, `inc-in`, `conj-in`) with a closed,
  serialisable operation vocabulary.
- Canonical EDN encoding and content-addressed hashing.

# Changes

## 0.1.0 (unreleased)

### Features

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

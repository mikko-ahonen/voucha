# voucha


Verifiable execution for hierarchical state machines — Clojure/JVM framework for data-integrity-critical systems (financial, etc.); draws on TP monitors, workflow engines, state machines, and database systems


## Type
Clojure

## Key Commands

```bash
clojure -T:build javac    # compile the Java SDK sources
clojure -M:test           # run the suite (starts PostgreSQL in-process)
clojure -M -m voucha.cli  # the txsm CLI
```

## Structure

```
voucha/
├── src/voucha/         # kernel, compiler, dispatchers, SDK, CLI
├── java-src/           # Java SDK sources and example handlers
├── resources/migrations/
├── docs/               # Documentation
└── tests/              # Test suites
```

## Documentation

- [docs/architecture.md](docs/architecture.md) — how the system fits together
- [docs/sdk-guide.md](docs/sdk-guide.md) — writing processes in Clojure or Java
- [docs/operator-guide.md](docs/operator-guide.md) — inspection, intervention, restart
- [docs/design/voucha-design.md](docs/design/voucha-design.md) — the specification
- [docs/design/decisions.md](docs/design/decisions.md) — resolved open questions (D1–D12)
- [docs/implementation/plan.md](docs/implementation/plan.md) — implementation plan


## File Locations

- All documentation: `docs/` directory    # For all concise, clear, to the point documentation
- Temporary files: `tmp/` directory       # For example test reports, plans, bug fix reports


## Development Phases

In general, we work on a specific phase. Phase describes the primary focus, it is informational not normative; anything can be changed at any time.
Phase may be related to the whole project or later iteratively for a new feature we are working on for existing projects.

The phases are:

concept → design → prototype → implement → testing → userguide → e2e → landing → training

There are specific instructions for each phase. Look the corresponding instructions when doing such changes.

- `docs/concept/` -- Concept
- `docs/design/` -- Design
- `docs/prototype/` -- Prototyping
- `docs/implementation/` -- Implementation and unit testing
- `docs/testing/` -- Comprehensive integration tests
- `docs/userguide/` -- User guide
- `docs/e2e/` -- E2E test suite
- `docs/landing/` -- Landing page
- `docs/training/` -- Training material

## Tickets

Keep all features, todos, bugs etc. in GitHub tickets. Use skill 'ticket' to access tickets. They may be supplied by users, developers,
or created by you.
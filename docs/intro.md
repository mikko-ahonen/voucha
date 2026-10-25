# Building modern reliable systems

## Introduction

Modern business systems are complex and fragile. For most transactions within organization, several systems 
need to interoperate. Sometimes systems the interoperation requires calls to services in another organization, possibly 
over unreliable networks.

Historically, reliable systems were build on Transaction Processing (TP) monitors on mainframes. The largest benefit
was that it enabled calling other services within a single transaction. Modern systems still lack this capability. 

In modern systems, we have **eventual consistency**. Eventual consistency is actually a misnomer:
eventually consistent system-of-systems is actually never guaranteed to be in consistent state, unless by accident.

The proposed solution for this is **SAGA**s, where compensating transactions are used to revert the earlier
changes. Out of the traditional ACID properties (Atomicity, Consistency, Isolation, Durability), only durability 
can be easily guaranteed.

As a consequence, at the minimum, the complexity of maintaining consistency is pushed to the downstream user of 
the data. As there are typically many users, ultimately you are building consistency across several downstream
systems, including frontends.

Using queues that have end-to-end transactions can solve some of the problems. Most popular queue solutions, such as
Apache Kafka, are optimizing performance, and do not have end-to-end transactions. In Kafka, transactions
only guarantee all-or-nothing receiving of group of messages, not their all-or-nothing delivery to the recipient.

We have reintroduced many complex distributed error scenarios that were impossible with TP monitors. If we are not
seeing issues, it is primarily because of luck. You cannot build reliable systems based on luck.

Even TP Monitors have limitations for comtemporary requirements. Systems are more interconnected than before,
and external systems may be on the critical path. For instance, European banks have new requirements for 
making online payments, and some new compliance needs might need to use third-party services. Calling external 
services creates new types of error scenarios.

Another complication is that modern systems often need to interoperate with legacy systems based on batch 
processing. There is a clear impedance mismatch between batch and online processing.

## A Modern Approach

A modern approach to TP Monitors would allow creating functions with exactly-once execution semantics, while 
communicating reliably with external systems.

* Masking temporary network failure modes
* Automatic handling of failure modes according to predefined policies (e.g. retry-safe) when communicating with external systems
* Support communications with external systems over queues, synchronous or asynchronous RPC calls (e.g. REST)
* Processing should maintain ordering
* Full ACID properties must be maintained when processing messages.
* Specifically, transactions containing multiple messages should be committed only if it 
  has been processed succesfully or failed permanently, otherwise it should be rolled back
* Formal verification of communications with external systems should be built-in
* It should expose sufficient observability for operations and testing, with a replay mechanism
* It should be possible to deploy new versions of functions independently, and run multiple versions of the same
  function

For typical business use cases, we can also ignore some requirements:

* Most systems do not need the performance requirements of hyperscalers

## How To Build It

TP Monitors probably had millions of lines of code, and they have been battle-tested over decades of serious 
business use. Is it realistic to even consider what a modern version would look like, if we have even more
requirements?

However, in the modern times, we have several advantages that makes the effort plausible. The algorithms
used to implement TP Monitors are well known. There is enough research and books available that tell you
how to implement one.

There is also a reliable open source database, PostgreSQL, that can be built upon. PostgreSQL has SKIP LOCKED
mechanism that have been used to implement queues.

Many message formats with open source bindings to almost any programming language are also available.

Most of the implementation of TP monitors was related to implementing a high-performance queue, a database
with transactional handling, protocols, client libraries and so on. An implementation nased on PostgreSQL
can bypass all that complexity, and the algorithms can be borrowed from TP Monitors.

How about the modern requirements? In modern times, performance is often optimized, instead of reliability.
It is apparently done partly because optimizing performance is a problem where the solutions are well-known.
However, most systems and processes running in modern corporations do not need the performance of hyperscalers.

The major benefit of microservices is that teams can deploy their work independently. Once microservice architecture
is established in an organization, unless very strict versioning and upgrade rules are maintained, this stops 
being a benefit. But the envisioned system should maintain versioned upgrades to the deployed functions.

For communications with external systems, durable transactional state machines allow building the 
envisioned platform so that communication failure modes can be automatically supported based on 
the defined policy (e.g. retry-safe).

The impedance mismatch between batch and online processing can be resolved by making the state machines 
hierarchical.

As the hierarchical state machines may become complex, formally verifying them becomes very useful.
Many open source tools exist to formally define and verify state machines.

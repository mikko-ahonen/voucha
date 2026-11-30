---------------------------- MODULE WCTransaction ----------------------------
(* WooCommerce 11.4's transaction manager (DatabaseTransaction::run, start, close_latest), the MySQL
   connection under it, and participants (extension plugins) that may issue any statement inside a
   span. Read from the class on trunk, November 2026. With Broker = TRUE the broker rules of
   docs/design/wordpress.md section 6 sit between the participants and the connection.

   The manager: a depth counter, START TRANSACTION at depth 0, SAVEPOINT wc_<depth> above it,
   release or rollback-to on close_latest, COMMIT or ROLLBACK at depth 1. It does not check who
   calls close_latest, and it does not see raw statements.

   MySQL: START TRANSACTION inside a transaction commits it implicitly; COMMIT and ROLLBACK end
   the whole transaction, savepoints included; DDL commits implicitly. *)
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS Participants,   \* the plugins that may run inside the span
          Owner,          \* the one that opens the span at depth 0 (WooCommerce itself)
          MaxDepth,       \* nesting levels the manager may open
          MaxSteps,       \* statements per request, to keep the model finite
          Broker          \* TRUE: the broker rules are in force

ASSUME Owner \in Participants

VARIABLES
  dbOpen,     \* a transaction is open on the connection
  dbLevels,   \* writes pending per level: dbLevels[1] since START TRANSACTION, each further element a savepoint
  durable,    \* writes committed to the database
  depth,      \* the manager's counter
  levelOwner, \* the participant that opened each manager level, 1..depth
  nextId,     \* ids for writes
  steps,
  ended,      \* the request has ended
  badCommit,  \* P1 witness: a span's write became durable other than by the owner's managed commit
  endedByOther \* a participant other than the owner ended the span

vars == <<dbOpen, dbLevels, durable, depth, levelOwner, nextId, steps, ended, badCommit, endedByOther>>

\* a write: who made it, and whether it was made inside a span (a span is open iff the manager's depth > 0 or a raw transaction is open)
Write(p, inSpan) == [id |-> nextId, by |-> p, span |-> inSpan]

Pending == UNION { dbLevels[i] : i \in DOMAIN dbLevels }
SpanWrites(S) == { w \in S : w.span }

Init ==
  /\ dbOpen = FALSE /\ dbLevels = <<>> /\ durable = {} /\ depth = 0 /\ levelOwner = <<>>
  /\ nextId = 0 /\ steps = 0 /\ ended = FALSE /\ badCommit = FALSE /\ endedByOther = FALSE

Step == /\ ~ended /\ steps < MaxSteps /\ steps' = steps + 1

\* --- the connection's primitives ---------------------------------------------------------------
DbStart == /\ dbOpen' = TRUE /\ dbLevels' = <<{}>>
DbImplicitCommit(S) == /\ durable' = durable \cup S
DbCommitAll == /\ durable' = durable \cup Pending /\ dbOpen' = FALSE /\ dbLevels' = <<>>
DbRollbackAll == /\ dbOpen' = FALSE /\ dbLevels' = <<>> /\ UNCHANGED durable
DbSavepoint == dbLevels' = Append(dbLevels, {})
DbRelease == \* merge the top level into the one below
  dbLevels' = [ i \in 1..(Len(dbLevels)-1) |-> IF i = Len(dbLevels)-1 THEN dbLevels[i] \cup dbLevels[Len(dbLevels)] ELSE dbLevels[i] ]
DbRollbackTo == dbLevels' = SubSeq(dbLevels, 1, Len(dbLevels)-1)

\* --- a participant writes ---------------------------------------------------------------------
DoWrite(p) ==
  /\ Step
  /\ nextId' = nextId + 1
  /\ IF dbOpen
       THEN /\ dbLevels' = [dbLevels EXCEPT ![Len(dbLevels)] = @ \cup {Write(p, TRUE)}]
            /\ UNCHANGED <<durable, dbOpen>>
       ELSE /\ durable' = durable \cup {Write(p, FALSE)}      \* autocommit
            /\ UNCHANGED <<dbLevels, dbOpen>>
  /\ UNCHANGED <<depth, levelOwner, ended, badCommit, endedByOther>>

\* --- the manager: run() / start() ---------------------------------------------------------------
ManagedStart(p) ==
  /\ Step /\ depth < MaxDepth
  /\ (depth = 0 => p = Owner)                     \* the span is opened by WooCommerce; nested starts by anyone
  /\ IF depth = 0 THEN DbStart ELSE (IF dbOpen THEN DbSavepoint /\ UNCHANGED dbOpen ELSE UNCHANGED <<dbOpen, dbLevels>>)
  /\ depth' = depth + 1 /\ levelOwner' = Append(levelOwner, p)
  /\ UNCHANGED <<durable, nextId, ended, badCommit, endedByOther>>

\* close_latest(commit): the manager closes its top level; it does not check that p opened it.
\* Under the broker, a COMMIT or RELEASE from a participant that does not own the level is refused.
ManagedCommit(p) ==
  /\ Step /\ depth > 0
  /\ IF Broker /\ p /= levelOwner[depth]
       THEN UNCHANGED <<dbOpen, dbLevels, durable, depth, levelOwner, badCommit, endedByOther>>
       ELSE /\ depth' = depth - 1 /\ levelOwner' = SubSeq(levelOwner, 1, depth - 1)
            /\ IF depth = 1
                 THEN /\ IF dbOpen THEN DbCommitAll ELSE UNCHANGED <<dbOpen, dbLevels, durable>>
                      /\ badCommit' = (badCommit \/ (p /= Owner /\ SpanWrites(Pending) /= {}))
                      /\ endedByOther' = (endedByOther \/ p /= Owner)
                 ELSE /\ IF dbOpen /\ Len(dbLevels) > 1 THEN DbRelease ELSE UNCHANGED dbLevels
                      /\ UNCHANGED <<dbOpen, durable, badCommit, endedByOther>>
  /\ UNCHANGED <<nextId, ended>>

ManagedRollback(p) ==
  /\ Step /\ depth > 0
  /\ IF Broker /\ p /= levelOwner[depth]
       THEN UNCHANGED <<dbOpen, dbLevels, durable, depth, levelOwner, endedByOther>>
       ELSE /\ depth' = depth - 1 /\ levelOwner' = SubSeq(levelOwner, 1, depth - 1)
            /\ IF depth = 1
                 THEN /\ IF dbOpen THEN DbRollbackAll ELSE UNCHANGED <<dbOpen, dbLevels, durable>>
                      /\ endedByOther' = (endedByOther \/ p /= Owner)
                 ELSE /\ IF dbOpen /\ Len(dbLevels) > 1 THEN DbRollbackTo ELSE UNCHANGED dbLevels
                      /\ UNCHANGED <<dbOpen, durable, endedByOther>>
  /\ UNCHANGED <<nextId, ended, badCommit>>

\* --- raw statements from a participant, which the manager never sees ----------------------------
\* START TRANSACTION: MySQL commits the open transaction implicitly. Broker: a savepoint instead.
RawStart(p) ==
  /\ Step
  /\ IF dbOpen
       THEN IF Broker
              THEN DbSavepoint /\ UNCHANGED <<dbOpen, durable, badCommit>>
              ELSE /\ DbImplicitCommit(Pending) /\ dbOpen' = TRUE /\ dbLevels' = <<{}>>
                   /\ badCommit' = (badCommit \/ SpanWrites(Pending) /= {})
       ELSE DbStart /\ UNCHANGED <<durable, badCommit>>
  /\ UNCHANGED <<depth, levelOwner, nextId, ended, endedByOther>>

\* Broker rules 3 and 4: a COMMIT from the owner of the current level releases that level's savepoint (at
\* depth one it would commit the span, but the owner issues none raw); from anyone else it is refused.
RawCommit(p) ==
  /\ Step
  /\ IF dbOpen
       THEN IF Broker /\ (depth = 0 \/ p /= levelOwner[depth])
              THEN UNCHANGED <<dbOpen, dbLevels, durable, badCommit, endedByOther>>
              ELSE IF Broker /\ depth > 1
              THEN /\ IF Len(dbLevels) > 1 THEN DbRelease ELSE UNCHANGED dbLevels
                   /\ UNCHANGED <<dbOpen, durable, badCommit, endedByOther>>
              ELSE /\ DbCommitAll
                   /\ badCommit' = (badCommit \/ SpanWrites(Pending) /= {})   \* not the owner's managed commit
                   /\ endedByOther' = (endedByOther \/ (depth > 0 /\ p /= Owner))
       ELSE UNCHANGED <<dbOpen, dbLevels, durable, badCommit, endedByOther>>
  /\ UNCHANGED <<depth, levelOwner, nextId, ended>>

RawRollback(p) ==
  /\ Step
  /\ IF dbOpen
       THEN IF Broker /\ (depth = 0 \/ p /= levelOwner[depth])
              THEN UNCHANGED <<dbOpen, dbLevels, endedByOther>>
              ELSE IF Broker /\ depth > 1
              THEN /\ IF Len(dbLevels) > 1 THEN DbRollbackTo ELSE UNCHANGED dbLevels
                   /\ UNCHANGED <<dbOpen, endedByOther>>
              ELSE DbRollbackAll /\ endedByOther' = (endedByOther \/ (depth > 0 /\ p /= Owner))
       ELSE UNCHANGED <<dbOpen, dbLevels, endedByOther>>
  /\ UNCHANGED <<durable, depth, levelOwner, nextId, ended, badCommit>>

\* DDL: implicit commit. Broker: refused inside a span.
Ddl(p) ==
  /\ Step
  /\ IF dbOpen
       THEN IF Broker
              THEN UNCHANGED <<dbOpen, dbLevels, durable, badCommit>>
              ELSE /\ DbImplicitCommit(Pending) /\ dbOpen' = FALSE /\ dbLevels' = <<>>
                   /\ badCommit' = (badCommit \/ SpanWrites(Pending) /= {})
       ELSE UNCHANGED <<dbOpen, dbLevels, durable, badCommit>>
  /\ UNCHANGED <<depth, levelOwner, nextId, ended, endedByOther>>

\* --- the request ends: run()'s finally has brought depth to 0 by then; a raw transaction may still be open.
\* Broker: everything still open is rolled back.
RequestEnd ==
  /\ ~ended /\ depth = 0
  /\ ended' = TRUE
  /\ IF Broker /\ dbOpen THEN DbRollbackAll ELSE UNCHANGED <<dbOpen, dbLevels, durable>>
  /\ UNCHANGED <<depth, levelOwner, nextId, steps, badCommit, endedByOther>>

\* The owner is the manager's user and issues no raw transaction statement; the extensions may issue any.
Next ==
  \/ \E p \in Participants : DoWrite(p) \/ ManagedStart(p) \/ ManagedCommit(p) \/ ManagedRollback(p) \/ Ddl(p)
  \/ \E p \in Participants \ {Owner} : RawStart(p) \/ RawCommit(p) \/ RawRollback(p)
  \/ RequestEnd

Spec == Init /\ [][Next]_vars

\* --- the properties of the design ----------------------------------------------------------------
\* P1: a write made inside a span is durable only if the span's owner committed it through the manager.
P1 == ~badCommit
\* P1b: nobody but the owner ends the span.
P1b == ~endedByOther
\* P3: no transaction is open after the request ends.
P3 == ended => ~dbOpen
\* Agreement: what the manager believes about nesting is what the connection has (depth 0 iff no transaction open).
Agree == ((depth = 0) <=> ~dbOpen) \/ ended

TypeOK == dbOpen \in BOOLEAN /\ depth \in 0..MaxDepth /\ Len(levelOwner) = depth /\ steps \in 0..MaxSteps
=============================================================================

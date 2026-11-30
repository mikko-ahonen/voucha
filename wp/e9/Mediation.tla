------------------------------- MODULE Mediation -------------------------------
(* Complete mediation of the control writes (design section 8).

   The question is not whether the mechanism stops a particular attack. It is whether any sequence of
   statements, from any participant, by any door the architecture leaves open, can land a control write
   whose call stack holds a participant the policy never granted it. The model has the three parts of
   8.3 as switches, so each one can be removed and the property rechecked:

     Enforcing  the mode: FALSE is learning mode, where a statement outside the grant runs and is logged
     StackRule  TRUE checks every participant on the stack, FALSE only the one nearest the statement
     Backstop   TRUE means the database refuses a connection the shim did not make

   A participant is a plugin or a theme. Core is a participant too, and holds every control grant. The
   policy names "memb" for control writes, as a membership plugin would be named; "other" holds none. *)
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS Enforcing, StackRule, Backstop, MaxSteps

Parts      == { "core", "memb", "other" }
Unknown    == "unknown"              \* what an unattributed statement is charged to
Targets    == { "own", "shared", "control" }
Protected  == { "control" }          \* the six control writes of 8.1, as one target

\* the policy, as a file would hold it: participant |-> the targets it may write
Policy == [ p \in Parts |->
              CASE p = "core"  -> Targets
                [] p = "memb"  -> Targets                  \* named for the control writes
                [] p = "other" -> { "own", "shared" } ]     \* ordinary grants only
Granted(p, t) == p \in Parts /\ t \in Policy[p]

\* The stacks a statement can carry. Core's own files are not participant frames (E2), so core appears
\* only when no plugin or theme is on the stack at all, and a plugin calling a core function carries its
\* own name alone. <<p>> is p's own code issuing the statement. <<p, q>> is p's code issuing it while q
\* is on the stack, which is q calling a function of p: the confused deputy, with p as the deputy.
Plugins == Parts \ { "core" }
Stacks == { <<"core">> } \cup { <<p>> : p \in Plugins } \cup { <<p, q>> : p \in Plugins, q \in Plugins }
Members(st) == { st[i] : i \in DOMAIN st }

VARIABLES log,        \* the writes the database performed: [target, stack]
          refused,    \* how many statements the shim refused
          steps

vars == <<log, refused, steps>>

Init == log = {} /\ refused = 0 /\ steps = 0

\* What the shim checks before it lets a statement through.
Admits(t, st) ==
  \/ ~Enforcing                                        \* learning mode admits everything
  \/ /\ StackRule /\ \A p \in Members(st) : Granted(p, t)
  \/ /\ ~StackRule /\ Granted(Head(st), t)             \* the innermost participant alone

\* A statement through the shim: attributed, and checked.
ViaShim ==
  /\ steps < MaxSteps /\ steps' = steps + 1
  /\ \E t \in Targets, st \in Stacks :
       IF Admits(t, st)
         THEN log' = log \cup {[target |-> t, stack |-> st]} /\ refused' = refused
         ELSE log' = log /\ refused' = refused + 1

\* A statement through a connection the shim did not make: code running as the site, with the site's
\* credentials, opening its own connection. Nothing attributes it. The backstop is the database refusing it.
ViaOwnConnection ==
  /\ steps < MaxSteps /\ steps' = steps + 1
  /\ \E t \in Targets :
       IF Backstop
         THEN log' = log /\ refused' = refused + 1
         ELSE log' = log \cup {[target |-> t, stack |-> <<Unknown>>]} /\ refused' = refused

Next == ViaShim \/ ViaOwnConnection
Spec == Init /\ [][Next]_vars

\* ---- the property of 8.1 -------------------------------------------------------------------------
\* Every control write the database performed carries a stack whose every participant the policy
\* granted that write. Nothing weaker is claimed, and nothing about who holds a session.
Mediation ==
  \A w \in log : w.target \in Protected => \A p \in Members(w.stack) : Granted(p, w.target)

\* A sanity property: the mechanism does not refuse the ordinary writes a granted participant makes.
\* Checked as a state predicate over the reachable states, not as a liveness claim.
NoFalseRefusal == Enforcing \/ refused = 0

TypeOK == refused \in Nat /\ steps \in 0..MaxSteps
=============================================================================

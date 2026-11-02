# Candidates for a third example

Scanned 2026-11-02 for the paper's RQ7: a definition written by someone else, of a different
shape from the two we have, with children to aggregate over and external calls whose outcome
can be unknown. The travel booking was chosen and is `docs/examples/travel.md`; the rest are
recorded here for a later corpus study or a fourth example.

## Chosen: travel booking (OMG, BPMN 2.0 by Example, section 9)

A trip books a flight and a hotel, charges the card, and on any failure compensates the bookings
made, with a retry limit per phase and 24-hour timers on the client's replies. Authored by the
standard's own authors as the illustration of event sub-processes and compensation. Two levels,
two children of different kinds, the client in the loop. Bernd Rücker's trip-booking saga
(Apache-2.0, `docs/trip.bpmn`) is its executable twin: reserve car, book hotel, book flight in
sequence, each with a compensation handler, an event sub-process on any error throwing
compensation; no timeouts. What the transcription changed is listed in the example's page.

## Other candidates, ranked

1. **First reply wins** (Camunda, "Modeling with situation patterns"). A tour is offered to all
   nearby drivers as a multi-instance task; the first acceptance wins and the rest are withdrawn.
   Tiny, a genuine race among children, and the late acceptance after a withdrawal is the class
   of defect the induction found in the order example. A documented pattern, not a published
   model: the definition would be ours from their description.
2. **Order-to-cash on Camunda 8** (AhadPorkar/bpmn-order-workflow, MIT). Inventory check, a DMN
   decision, a sales approval, reservation with an out-of-stock error, invoice, a wait for
   payment with a non-interrupting reminder timer and an interrupting deadline, compensation
   releasing stock and cancelling the invoice, shipping. The most complete executable model
   found, but flat, order lines not iterated, and in the domain of our order example. Better as
   a fidelity test of translating a real Camunda 8 model.
3. **E-mail voting** (OMG, section 12). Members vote with deadlines, tallies, ties and a re-vote
   limit. Hierarchical with counters, but the properties are sums and majorities, our checkable
   class, not the provable one.
4. **flowing-retail** (Bernd Rücker, Apache-2.0). The payment process is the good part: deduct
   credit, charge the card, an error boundary on the charge, ask the customer to update the card,
   a seven-day timer to failure. The order process is the success path only: retrieve payment,
   fetch goods, ship goods, each a command and a wait for the event.
5. **Order fulfillment and procurement** (OMG, section 5.3). Availability check, a procurement
   call activity with an interrupting error (undeliverable) and a non-interrupting escalation
   (late delivery after two days), financial settlement as a sub-process. Small; the escalation
   is a timer in a child reported to the parent without interrupting it, which is a shape we have
   not exercised.
6. **Nobel Prize** (OMG, section 8). Three thousand nomination forms, a screening, experts,
   two assembly meetings; multi-instance over nominators and candidates, calendar timers,
   human-only.
7. **Shipment process of a hardware retailer** (OMG, section 5.1). One pool, parallel packaging
   and carrier selection with quotes from several carriers; no external uncertainty.

Not suitable: Camunda's invoice example (approve, prepare bank transfer, archive: user tasks
and one service task, no external uncertainty), the jBPM mortgage and hiring samples and the
Flowable holiday request (human-task approvals), Temporal's samples (code, not models; the saga
sample is the trip booking again).

## Model collections, for a corpus study

- Camunda BPMN for Research: about 3,700 training models of four scenarios (dispatch of goods,
  recourse, credit scoring, self-service restaurant) with reference solutions; academic use
  only.
- BPM Academic Initiative (BPMAI): about 29,800 models, collection discontinued; succeeded by
  SAP Signavio Academic Models, over a million.
- BPMN in the Wild: 79,713 models mined from 18,534 open-source repositories (CEUR 3113).
- These are sketches, mostly not executable; the question they can answer is how often a
  model's shape is one the generator's rules cover, not whether a proof closes.

## Sources

- BPMN 2.0 by Example, OMG, June 2010 (dtc/10-06-02), `tmp/bpmn-by-example.pdf` locally.
- https://github.com/berndruecker/trip-booking-saga-java
- https://github.com/berndruecker/flowing-retail
- https://github.com/AhadPorkar/bpmn-order-workflow
- https://docs.camunda.io/docs/components/best-practices/modeling/modeling-with-situation-patterns/
- https://github.com/camunda/bpmn-for-research
- https://github.com/camunda/camunda-bpm-examples
- https://ceur-ws.org/Vol-3113/paper11.pdf

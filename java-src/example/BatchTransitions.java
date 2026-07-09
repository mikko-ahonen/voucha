package example;

import clojure.lang.IPersistentMap;
import voucha.sdk.Event;
import voucha.sdk.NodeContext;
import voucha.sdk.Transition;

import java.time.Duration;

/**
 * The design's Java examples (sections 38-41), running against the real kernel.
 *
 * <p>None of these methods performs I/O. {@code Mainframe.submitBatch(...)}
 * creates an effect intent; {@code EnrichmentStore.write(...)} creates a store
 * effect intent. Both become durable rows inside the kernel transaction, and are
 * executed only after it commits.
 */
public final class BatchTransitions {

    /** Design 41: a store effect. The transition does not write a database. */
    @Transition(nodeType = "Batch", from = "ENRICHED", on = "BatchEnrichmentStoreRequested",
                to = "ENRICHMENT_STORING",
                effects = {"enrichment.store"}, await = {"EnrichmentStored"})
    public IPersistentMap storeEnrichment(NodeContext ctx, Event event) {
        return ctx.plan()
            .state("ENRICHMENT_STORING")
            .store(EnrichmentStore.write(ctx.nodeId(), ctx.counter("tx-enriched")))
            .await(EnrichmentStored.class)
            .build();
    }

    @Transition(nodeType = "Batch", from = "ENRICHMENT_STORING", on = "EnrichmentStored",
                to = "ENRICHMENT_STORED")
    public IPersistentMap enrichmentStored(NodeContext ctx, Event event) {
        return ctx.plan()
            .state("ENRICHMENT_STORED")
            .set("enrichment-ref", event.string("record-key"))
            .build();
    }

    /** Design 38: submit to the mainframe, await acknowledgement, arm a timeout. */
    @Transition(nodeType = "Batch", from = "ENRICHMENT_STORED", on = "BatchReadyForSubmission",
                to = "SUBMISSION_PENDING",
                effects = {"mainframe.submitBatch"}, await = {"MainframeBatchAcknowledged"})
    public IPersistentMap submit(NodeContext ctx, Event event) {
        return ctx.plan()
            .state("SUBMISSION_PENDING")
            .call(Mainframe.submitBatch(ctx.nodeId(), (String) ctx.data("enrichment-ref")))
            .await(MainframeBatchAcknowledged.class)
            .timeoutAfter(Duration.ofMinutes(15), "MainframeBatchTimedOut")
            .build();
    }

    /** Design 39: the acknowledgement carries a durable external request id. */
    @Transition(nodeType = "Batch", from = "SUBMISSION_PENDING", on = "MainframeBatchAcknowledged",
                to = "SUBMITTED")
    public IPersistentMap acknowledged(NodeContext ctx, Event event) {
        return ctx.plan()
            .state("SUBMITTED")
            .set("mainframe-request-id", event.string("request-id"))
            .build();
    }

    /** Design 40: completion carries the external batch id, and bubbles upward. */
    @Transition(nodeType = "Batch", from = "SUBMITTED", on = "MainframeBatchCompleted",
                to = "COMPLETED", emit = {"BatchCompleted"})
    public IPersistentMap completed(NodeContext ctx, Event event) {
        return ctx.plan()
            .state("COMPLETED")
            .set("external-batch-id", event.string("external-batch-id"))
            .emit("BatchCompleted")
            .build();
    }

    /** A transition that creates child nodes, and reads an aggregate counter. */
    @Transition(nodeType = "Batch", from = "VALIDATING", on = "BatchValidated", to = "VALIDATED")
    public IPersistentMap validated(NodeContext ctx, Event event) {
        @SuppressWarnings("unchecked")
        Iterable<String> ids = (Iterable<String>) event.payload("transaction-ids");
        var plan = ctx.plan().state("VALIDATED");
        long n = 0;
        for (String id : ids) {
            plan = plan.child(id, "Transaction");
            n++;
        }
        return plan.set("validated-count", n).build();
    }
}

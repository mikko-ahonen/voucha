package example;

import clojure.lang.ILookup;
import clojure.lang.IPersistentMap;
import clojure.lang.Keyword;
import clojure.lang.PersistentVector;
import voucha.sdk.EffectIntent;
import voucha.sdk.Event;
import voucha.sdk.NodeContext;
import voucha.sdk.Transition;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The design's Java examples (sections 38-41), re-expressed on the payment-engine
 * profile and running against the real kernel.
 *
 * <p>None of these methods performs I/O. A {@code .call(...)} or {@code .store(...)}
 * creates an effect intent; both become durable rows inside the kernel transaction,
 * and are executed only after it commits. Java is an authoring surface: each of
 * these compiles into the same transition spec and produces the same plan data a
 * Clojure handler would, so the kernel cannot tell which language wrote it.
 */
public final class BatchTransitions {

    private static Keyword kw(String s) { return Keyword.intern(s); }

    /** Design 41: a store effect. The transition writes no file; it creates an intent. */
    @Transition(nodeType = "File", from = "FILE_NEW", on = "FileReceived",
                to = "WRITING_RECEIVE_FILE",
                effects = {"file.writeReceive"}, await = {"ReceiveFileWritten"})
    public IPersistentMap received(NodeContext ctx, Event event) {
        Object batches = event.payload("batches");
        int count = (batches instanceof java.util.Collection) ? ((java.util.Collection<?>) batches).size() : 0;
        String name = event.string("name");
        if (name == null) name = "file";
        return ctx.plan()
            .state("WRITING_RECEIVE_FILE")
            .setIn(new String[]{"batches"}, batches)
            .store(EffectIntent.of("file.writeReceive", Map.of("name", name, "batch-count", count)))
            .await("ReceiveFileWritten")
            .build();
    }

    /** Design 38: reserve funds for the batch, await the decision, arm a timeout. */
    @Transition(nodeType = "Batch", from = "BATCH_NEW", on = "BatchStartCommanded",
                to = "BATCH_PROVISIONING",
                effects = {"provision.reserve"}, await = {"BatchProvisioned"})
    public IPersistentMap provision(NodeContext ctx, Event event) {
        Object txns = event.payload("transactions");
        long total = 0;
        int count = 0;
        for (Object t : (Iterable<?>) txns) {
            Object amt = ((ILookup) t).valAt(kw("amount"));
            if (amt instanceof Number) total += ((Number) amt).longValue();
            count++;
        }
        return ctx.plan()
            .state("BATCH_PROVISIONING")
            .setIn(new String[]{"transactions"}, txns)
            .call(EffectIntent.of("provision.reserve", Map.of("amount", total, "count", count)))
            .await("BatchProvisioned")
            .timeoutAfter(Duration.ofMinutes(15), "BatchProvisionTimedOut")
            .build();
    }

    /**
     * Design 39: the funding decision carries a durable external reference, which
     * enters node state. A transition that creates child nodes, reading its own
     * data back. Commanding the children on is a separate step (the Java plan
     * surface deliberately has no downward-command primitive).
     */
    @Transition(nodeType = "Batch", from = "BATCH_PROVISIONING", on = "BatchProvisioned",
                to = "BATCH_PREPARING")
    public IPersistentMap prepare(NodeContext ctx, Event event) {
        Object txns = ctx.data("transactions");
        var plan = ctx.plan().state("BATCH_PREPARING");
        List<Object> childIds = new ArrayList<>();
        for (Object t : (Iterable<?>) txns) {
            String id = (String) ((ILookup) t).valAt(kw("tx-id"));
            plan = plan.child(id, "Transaction");
            childIds.add(id);
        }
        return plan
            .setIn(new String[]{"children"}, PersistentVector.create(childIds))
            .set("validated-count", (long) childIds.size())
            .set("provision-ref", event.string("request-id"))
            .build();
    }

    /**
     * Design 40: completion carries the external credit reference, reads the
     * kernel's aggregate counter, and bubbles upward to the file.
     */
    @Transition(nodeType = "Batch", from = "BATCH_RELEASE_AND_CREDIT", on = "BatchReleaseCredited",
                to = "BATCH_COMPLETED", emit = {"BatchSettled"})
    public IPersistentMap completed(NodeContext ctx, Event event) {
        return ctx.plan()
            .state("BATCH_COMPLETED")
            .set("paid", ctx.counter("tx-paid"))
            .set("failed", ctx.counter("tx-failed"))
            .set("credit-ref", event.string("request-id"))
            .emit("BatchSettled")
            .build();
    }
}

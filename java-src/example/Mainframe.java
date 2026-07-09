package example;

import voucha.sdk.EffectIntent;

import java.util.Map;

/**
 * Effect factories. These look like calls and are not: each returns an intent
 * that the kernel persists and a dispatcher executes after commit (design 38).
 */
public final class Mainframe {

    private Mainframe() {}

    public static EffectIntent submitBatch(String batchId, String enrichmentRef) {
        return EffectIntent.of("mainframe.submitBatch",
                               Map.of("batch-id", batchId, "enrichment-ref", enrichmentRef));
    }
}

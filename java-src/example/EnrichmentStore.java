package example;

import voucha.sdk.EffectIntent;

import java.util.Map;

public final class EnrichmentStore {

    private EnrichmentStore() {}

    public static EffectIntent write(String batchId, long enrichedCount) {
        return EffectIntent.of("enrichment.store",
                               Map.of("batch-id", batchId, "enriched", enrichedCount));
    }
}

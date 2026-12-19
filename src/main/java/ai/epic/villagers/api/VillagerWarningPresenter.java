package ai.epic.villagers.api;

/** Optional immediate display-only presenter of an existing literal owner warning (since5.2). */
@FunctionalInterface
public interface VillagerWarningPresenter {
    /**
     * Formats/sends once to the exact listener, preserving literal words, then acknowledges.
     * Do not search/widen recipients, gate on talk permission, ask a model, queue delivery or set
     * labels. Without a timely delivery acknowledgement Villagers uses its standalone private
     * fallback, including on refusal or exception. An exception after acknowledgement does not
     * resend. Calls run synchronously on the server thread; retain no acknowledgement for later.
     * @param warning exact current speaker/recipient/literal
     * @param delivery one-shot acknowledgement after actual send
     */
    void present(VillagerLiteralWarning warning, VillagerWarningDelivery delivery);
}

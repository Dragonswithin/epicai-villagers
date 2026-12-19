package ai.epic.villagers.api;

/**
 * One synchronous private-delivery acknowledgement, valid only inside the presenter callback.
 * Call ONLY immediately after an actual successful send to the warning's exact listener. Queuing,
 * formatting, publishing an overhead label or starting a model request is not delivery. It does
 * not certify that the client rendered the message. An unknown send outcome is not acknowledged.
 *
 * @since 5.2
 */
@FunctionalInterface
public interface VillagerWarningDelivery {
    /** @return true for the first timely acknowledgement; false when duplicate, late or off-thread */
    boolean delivered();
}

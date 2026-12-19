package ai.epic.villagers.runtime;

import java.util.Optional;
import org.bukkit.Location;

/** A store buyer may wait where it last met the seller while the seller fetches and returns. */
final class VillagerStoreCustomerWait {
    private Location meeting;

    /**
     * Keeps the ordinary leash when accompanying the seller, or the same distance from their last
     * shared meeting when waiting. The seller's own movement never moves that waiting anchor.
     * Player departure/world changes still fail; this class chooses no price, consent or exchange.
     */
    boolean present(final Location seller, final Optional<Location> player, final double leashBlocks) {
        if (seller==null || seller.getWorld()==null || player.isEmpty()) { return false; }
        final Location at=player.orElseThrow();
        if (!seller.getWorld().equals(at.getWorld())) { return false; }
        final double squared=leashBlocks*leashBlocks;
        if (seller.distanceSquared(at)<=squared) {
            this.meeting=at.clone();
            return true;
        }
        return this.meeting!=null && this.meeting.getWorld().equals(at.getWorld()) && this.meeting.distanceSquared(at)<=squared;
    }
}

package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerEncounter;
import ai.epic.villagers.api.VillagerEncounterId;
import ai.epic.villagers.api.VillagerEncounterJoin;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Keeps player-scoped leases for original resident conversations on the server thread. The
 * encounter owner checks both physical residents and retimes the same native holds. Each
 * lease expires independently, and the last departure restores the original social deadline.
 * Normal shutdown and resident interruptions remove these process-local leases.
 */
public final class VillagerEncounterGuests {
    private final VillagerResidentEncounters owner;
    private final Map<UUID, Seat> byPlayer = new HashMap<>();

    /** One admitted player, its currently leased interval and the normal absolute talk limit. */
    private record Seat(VillagerEncounterJoin lease, long limit) { }

    VillagerEncounterGuests(final VillagerResidentEncounters owner) {
        this.owner = owner;
    }

    /** Admits only a current, physically eligible resident pair from an explicit original click. */
    public ApiResult<VillagerEncounterJoin> join(final VillagerEncounterId id, final ActorId clicked,
                                                 final UUID player, final int ticks, final long now) {
        final VillagerEncounter encounter = this.owner.forGuest(id, player, now);
        if (encounter == null || !encounter.involves(clicked)) {
            return unavailable();
        }
        final Seat existing = this.byPlayer.get(player);
        if (existing != null) {
            if (this.current(existing, now)) {
                if (!existing.lease().encounter().encounterId().equals(id)) {
                    return ApiResult.failure(ApiOutcome.CONFLICT, "already_joined", "This player has joined another encounter.");
                }
                return ApiResult.success(existing.lease());
            }
            this.remove(existing, now);
            if (this.owner.forGuest(id, player, now) == null) {
                return unavailable();
            }
        }
        final long limit = encounter.startedTick() + this.owner.guestLimit();
        if (now >= limit) {
            return unavailable();
        }
        return this.save(UUID.randomUUID(), player, encounter, Math.min(limit, now + ticks), limit, now);
    }

    /** Reads or renews one specific live seat, never an earlier seat of the same player. */
    public ApiResult<VillagerEncounterJoin> status(final UUID token, final UUID player, final int ticks, final long now) {
        final Seat seat = this.byPlayer.get(player);
        if (seat == null || !seat.lease().joinId().equals(token)) {
            return unavailable();
        }
        if (!this.current(seat, now)) {
            this.remove(seat, now);
            return unavailable();
        }
        if (ticks == 0) {
            return ApiResult.success(seat.lease());
        }
        return this.save(token, player, seat.lease().encounter(), Math.min(seat.limit(), now + ticks), seat.limit(), now);
    }

    /** Drops only the supplied token; release can proceed after the player disconnects. */
    public ApiResult<VillagerEncounterJoin> leave(final UUID token, final UUID player, final long now) {
        final Seat seat = this.byPlayer.get(player);
        if (seat == null || !seat.lease().joinId().equals(token)) {
            return unavailable();
        }
        this.remove(seat, now);
        return ApiResult.success(seat.lease());
    }

    void tick(final long now) {
        for (final Seat seat : List.copyOf(this.byPlayer.values())) {
            if (!this.current(seat, now)) {
                this.remove(seat, now);
            }
        }
    }

    private boolean current(final Seat seat, final long now) {
        final VillagerEncounterJoin lease = seat.lease();
        return now < lease.expiresTick() && this.owner.forGuest(lease.encounter().encounterId(), lease.playerId(), now) != null;
    }

    private ApiResult<VillagerEncounterJoin> save(final UUID token, final UUID player, final VillagerEncounter encounter,
                                                   final long expires, final long limit, final long now) {
        final VillagerEncounterId id = encounter.encounterId();
        final long other = this.deadline(encounter, player);
        final VillagerEncounter updated = this.owner.guestDeadline(id, Math.max(other, expires), now);
        if (updated == null) {
            this.ended(id);
            return unavailable();
        }
        final VillagerEncounterJoin result = new VillagerEncounterJoin(token, player, updated, expires);
        this.byPlayer.put(player, new Seat(result, limit));
        return ApiResult.success(result);
    }

    private long deadline(final VillagerEncounter encounter, final UUID except) {
        final VillagerEncounterId id = encounter.encounterId();
        long deadline = encounter.endsTick();
        for (final Seat seat : this.byPlayer.values()) {
            final VillagerEncounterJoin lease = seat.lease();
            if (!lease.playerId().equals(except) && lease.encounter().encounterId().equals(id)) {
                deadline = Math.max(deadline, lease.expiresTick());
            }
        }
        return deadline;
    }

    private void remove(final Seat seat, final long now) {
        final VillagerEncounterJoin lease = seat.lease();
        if (!this.byPlayer.remove(lease.playerId(), seat)) {
            return;
        }
        final VillagerEncounterId id = lease.encounter().encounterId();
        this.owner.get(id).ifPresent(encounter -> this.owner.guestDeadline(id, this.heldUntil(encounter), now));
    }

    /** Effective physical expiry; the published resident-only interval remains independently bounded. */
    long heldUntil(final VillagerEncounter encounter) {
        return this.deadline(encounter, null);
    }

    long count(final VillagerEncounterId id, final long now) {
        return this.byPlayer.values().stream().filter(seat -> seat.lease().encounter().encounterId().equals(id)
            && this.current(seat, now)).count();
    }

    void ended(final VillagerEncounterId id) {
        this.byPlayer.values().removeIf(seat -> seat.lease().encounter().encounterId().equals(id));
    }

    Set<ActorId> actors() {
        final Set<ActorId> actors = new HashSet<>();
        for (final Seat seat : this.byPlayer.values()) {
            actors.add(seat.lease().encounter().first().actorId());
            actors.add(seat.lease().encounter().second().actorId());
        }
        return actors;
    }

    private static ApiResult<VillagerEncounterJoin> unavailable() {
        return ApiResult.failure(ApiOutcome.NOT_FOUND, "encounter_join_unavailable", "The original encounter or player lease is unavailable.");
    }
}

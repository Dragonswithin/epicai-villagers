package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.NaturalSpawnArea;
import ai.epic.core.api.world.NaturalSpawnEpoch;
import ai.epic.core.api.world.NaturalSpawnService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Owns only the awake-village intent stream; Core owns every native spawning decision. Server-thread only. */
final class VillagerNaturalSpawning {
    static final long HEARTBEAT_TICKS=10;
    private static final long UNAVAILABLE_RETRY_TICKS=100;
    private final NaturalSpawnService service;
    private final Logger logger;
    private NaturalSpawnEpoch epoch;
    private long sequence;
    private long nextHeartbeat;
    private long nextOpen;
    private boolean closing;
    private String said="";
    private List<NaturalSpawnArea> accepted=List.of();

    VillagerNaturalSpawning(final NaturalSpawnService service, final Logger logger) {
        this.service=Objects.requireNonNull(service,"service");
        this.logger=Objects.requireNonNull(logger,"logger");
    }

    void tick(final long tick, final boolean parked, final boolean resting, final boolean complete,
        final Supplier<Map<String,WorldPosition>> means) {
        if (parked || resting || !complete) {
            this.stop(); // Withdraw before reading any capture/world position.
            return;
        }
        if (this.closing && !this.withdraw()) { return; }
        if (this.epoch==null) {
            if (tick<this.nextOpen) { return; }
            this.nextOpen=tick+UNAVAILABLE_RETRY_TICKS;
            try {
                final var opened=this.service.open(VillagerOwnership.PLUGIN_KEY);
                if (!opened.succeeded() || opened.value().isEmpty()) { this.say("unavailable "+opened.code()); return; }
                this.epoch=opened.value().orElseThrow();
                this.nextOpen=tick;
                this.sequence=0;
                this.nextHeartbeat=tick;
            } catch (RuntimeException failure) { this.say("open_failed "+failure.getClass().getSimpleName()); return; }
        }
        if (tick<this.nextHeartbeat) { return; }
        this.nextHeartbeat=tick+HEARTBEAT_TICKS;
        try {
            final var intent=VillagerNaturalSpawnAreaIntent.project(true,false,false,true,means);
            if (intent.withdraw()) { this.stop(); return; }
            final var areas=intent.areas().stream().map(area->new NaturalSpawnArea(area.reference(),area.anchor())).toList();
            final var result=this.service.update(this.epoch,this.sequence++,areas);
            if (!result.succeeded() || result.value().isEmpty()) {
                this.say("update_refused "+result.code());
                this.stop(); // Core refusals preserve the prior accepted membership until close/expiry.
                this.nextOpen=tick+HEARTBEAT_TICKS;
                return;
            }
            final var status=result.value().orElseThrow();
            if (!status.epoch().equals(this.epoch)) { this.say("update_epoch_mismatch"); this.stop(); return; }
            if (!this.accepted.equals(areas) || !this.said.equals("accepted")) {
                this.logger.info("Natural spawn intent accepted: areas="+areas.size()+" epoch="+this.epoch.id()
                    +" sequence="+status.sequence()+"; native opportunities are not proof of a spawned mob.");
            }
            this.accepted=areas;
            this.said="accepted";
        } catch (RuntimeException failure) {
            this.say("update_failed "+failure.getClass().getSimpleName());
            this.stop();
            this.nextOpen=tick+HEARTBEAT_TICKS;
        }
    }

    /** Idempotent immediate withdrawal; an unconfirmed close blocks all later updates/open attempts. */
    void stop() {
        this.closing=this.epoch!=null;
        this.withdraw();
    }

    private boolean withdraw() {
        if (this.epoch==null) { this.closing=false; return true; }
        try {
            final var closed=this.service.close(this.epoch);
            if (closed.succeeded() || closed.outcome()==ApiOutcome.NOT_FOUND && closed.code().equals("natural_spawn_epoch_missing")) {
                this.epoch=null;
                this.closing=false;
                this.accepted=List.of();
                return true;
            }
            this.closing=true;
            this.say("withdrawal_unconfirmed "+closed.code()+"; Core expiry remains the backstop");
        } catch (RuntimeException failure) {
            this.closing=true;
            this.say("withdrawal_failed "+failure.getClass().getSimpleName()+"; Core expiry remains the backstop");
        }
        return false;
    }

    /** Bounded operator read of this caller's epoch; status never renews, opens, updates or closes it. */
    List<String> report(final int page) {
        final int pages=Math.max(1,(this.accepted.size()+1)/2);
        if (page<1 || page>pages) { return List.of("Natural spawning page must be 1.."+pages+"."); }
        final String caller="Natural spawning owner="+VillagerOwnership.PLUGIN_KEY.value()+" epoch="+(this.epoch==null ? "none" : this.epoch.id())
            +" closing="+this.closing+" last="+this.said+" page="+page+"/"+pages;
        if (this.epoch==null) { return List.of(caller,"No current caller epoch; no Core status read."); }
        final java.util.ArrayList<String> lines=new java.util.ArrayList<>();
        lines.add(caller);
        try {
            final var read=this.service.status(this.epoch);
            if (!read.succeeded() || read.value().isEmpty()) { lines.add("Core status unavailable: "+read.code()); }
            else {
                final var status=read.value().orElseThrow();
                lines.add("Core sequence="+status.sequence()+" tick="+status.tick()+" expires_tick="+status.expiresTick()
                    +" active_areas="+status.activeAreas()+" last_pass_tick="+status.lastPassTick()+" category_chunk_calls="+status.categoryChunkCalls()
                    +" unavailable_chunks="+status.unavailableChunks()+" detail="+status.detail()+"; opportunities are not spawned-mob receipts");
            }
        } catch (RuntimeException failure) { lines.add("Core status read failed: "+failure.getClass().getSimpleName()); }
        this.accepted.stream().skip((long)(page-1)*2).limit(2).forEach(area->lines.add("last_accepted_area="+area.reference()
            +" world="+area.centre().worldId()+" key="+area.centre().worldKey()+" centre="+area.centre().x()+"/"+area.centre().y()+"/"+area.centre().z()));
        return List.copyOf(lines);
    }

    private void say(final String detail) {
        if (!detail.equals(this.said)) { this.logger.info("Natural spawn intent: "+detail); this.said=detail; }
    }
}

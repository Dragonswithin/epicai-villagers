package ai.epic.villagers.runtime;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Durable physical pen footprints. Their actual blocks, items and animals remain Core/world truth. */
final class VillagerAnimalPenStore {
    static final Set<String> MOUNTS=Set.of("minecraft:horse","minecraft:camel");
    static final Set<String> ANIMALS=Set.of("minecraft:sheep","minecraft:cow","minecraft:pig","minecraft:chicken","minecraft:horse","minecraft:camel");
    record Work(UUID request, UUID actor, UUID identity, long submittedAtMillis) {
        Work { Objects.requireNonNull(request,"request"); Objects.requireNonNull(actor,"actor"); Objects.requireNonNull(identity,"identity"); }
    }

    record Plan(UUID id, String village, UUID world, String animal, VillagerAnimalPenLayout.Site site,
        String fence, String gate, boolean built, Optional<Work> work) {
        Plan {
            Objects.requireNonNull(id,"id"); Objects.requireNonNull(village,"village"); Objects.requireNonNull(world,"world");
            Objects.requireNonNull(animal,"animal"); Objects.requireNonNull(site,"site"); Objects.requireNonNull(fence,"fence"); Objects.requireNonNull(gate,"gate");
            work=Objects.requireNonNull(work,"work");
            if (village.isBlank() || !ANIMALS.contains(animal) || !fence.startsWith("minecraft:") || !fence.endsWith("_fence")
                || !gate.equals(fence+"_gate") || built && work.isPresent()) { throw new IllegalArgumentException("invalid native animal-pen plan"); }
        }
        Plan finished() { return new Plan(this.id,this.village,this.world,this.animal,this.site,this.fence,this.gate,true,Optional.empty()); }
        Plan work(final Optional<Work> work) { return new Plan(this.id,this.village,this.world,this.animal,this.site,this.fence,this.gate,false,work); }
        boolean wide() { return MOUNTS.contains(this.animal); }
        List<VillagerAnimalPenLayout.Block> perimeter() { return this.site.perimeter(this.wide()); }
        List<VillagerAnimalPenLayout.Block> gates() { return this.perimeter().stream().filter(block->block.part()==VillagerAnimalPenLayout.Part.GATE).toList(); }
    }

    private final VillagerDatabase database;
    VillagerAnimalPenStore(final VillagerDatabase database) { this.database=Objects.requireNonNull(database,"database"); }

    List<Plan> load() throws IOException {
        try {
            return this.database.read(connection -> {
                final List<Plan> plans=new ArrayList<>();
                try (var query=connection.prepareStatement("SELECT id,village_key,world_id,animal_key,min_x,feet_y,min_z,fence_key,gate_key,built,pending_id,pending_actor,pending_identity,submitted_at FROM animal_pens ORDER BY id");
                    var rows=query.executeQuery()) {
                    while (rows.next()) {
                        plans.add(new Plan(UUID.fromString(rows.getString(1)),rows.getString(2),UUID.fromString(rows.getString(3)),rows.getString(4),
                            new VillagerAnimalPenLayout.Site(rows.getInt(5),rows.getInt(6),rows.getInt(7)),rows.getString(8),rows.getString(9),rows.getInt(10)!=0,
                            rows.getString(11).isEmpty() ? Optional.empty() : Optional.of(new Work(UUID.fromString(rows.getString(11)),
                                UUID.fromString(rows.getString(12)),UUID.fromString(rows.getString(13)),rows.getLong(14)))));
                    }
                }
                return List.copyOf(plans);
            });
        } catch (IllegalArgumentException | NullPointerException failure) { throw new IOException("invalid persisted animal-pen plan",failure); }
    }

    void save(final Plan plan) throws IOException {
        this.database.write(connection -> {
            try (var insert=connection.prepareStatement("INSERT INTO animal_pens(id,village_key,world_id,animal_key,min_x,feet_y,min_z,fence_key,gate_key,built,pending_id,pending_actor,pending_identity,submitted_at)"
                +" VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET village_key=excluded.village_key,built=excluded.built,"
                +"pending_id=excluded.pending_id,pending_actor=excluded.pending_actor,pending_identity=excluded.pending_identity,submitted_at=excluded.submitted_at"
                +" WHERE animal_pens.world_id=excluded.world_id AND animal_pens.animal_key=excluded.animal_key"
                +" AND animal_pens.min_x=excluded.min_x AND animal_pens.feet_y=excluded.feet_y AND animal_pens.min_z=excluded.min_z"
                +" AND animal_pens.fence_key=excluded.fence_key AND animal_pens.gate_key=excluded.gate_key")) {
                insert.setString(1,plan.id().toString()); insert.setString(2,plan.village()); insert.setString(3,plan.world().toString());
                insert.setString(4,plan.animal()); insert.setInt(5,plan.site().minX()); insert.setInt(6,plan.site().feetY()); insert.setInt(7,plan.site().minZ());
                insert.setString(8,plan.fence()); insert.setString(9,plan.gate()); insert.setInt(10,plan.built() ? 1 : 0);
                insert.setString(11,plan.work().map(work->work.request().toString()).orElse(""));
                insert.setString(12,plan.work().map(work->work.actor().toString()).orElse(""));
                insert.setString(13,plan.work().map(work->work.identity().toString()).orElse(""));
                insert.setLong(14,plan.work().map(Work::submittedAtMillis).orElse(0L));
                if (insert.executeUpdate()!=1) { throw new java.sql.SQLException("animal-pen footprint changed under the same id"); }
            }
        });
    }
}

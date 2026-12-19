package ai.epic.villagers.runtime;

import java.util.ArrayList;
import java.util.List;

/** Bounded recorded pen metadata; no terrain, eligibility, Core service or control reads. */
final class VillagerAnimalPenReport {
    private VillagerAnimalPenReport() { }

    static List<String> lines(final boolean enabled, final VillagerAnimalPenPlans plans,
        final VillagerAnimalPenBuilding building, final String village) {
        final List<String> lines=new ArrayList<>();
        lines.add("Animal pens village="+village+" livestock_enabled="+enabled+" plans_readable="+(plans!=null && plans.readable())
            +" last_planning_check="+(plans==null ? "not_composed" : plans.lastCheck(village)));
        if (plans==null) { return List.copyOf(lines); }
        for (var plan:plans.plans(village).stream().limit(VillagerAnimalPenStore.ANIMALS.size()).toList()) {
            String wait=building.lastWait(plan.id());
            if (wait.length()>96) { wait=wait.substring(0,96); }
            lines.add(plan.animal()+" id="+plan.id()+" site="+plan.site()+" enclosed_last_observed="+plan.built()
                +" pending="+plan.work().map(work->work.request().toString()).orElse("none")+" last_wait="+wait);
        }
        return List.copyOf(lines);
    }
}

package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerFoundItem;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;

/**
 * Observes only actual noncancelled player throws. Samples the original entity briefly as it
 * lands, looking within normal interaction reach for visible bound residents. A unique live
 * agreement with any eligible recipient takes precedence over closer bystanders. Other finds
 * use the nearest eligible finder and retain the original
 * stack for its owner. Paper owns these short synchronous tasks and cancels them on disable.
 */
public final class VillagerGroundFinds implements Listener {
    static final double REACH = 3.0D;
    private static final double NATIVE_PICKUP_REACH = 1.5D;
    private static final int WATCH_TICKS = 100;
    private final Plugin plugin;
    private final InventoryService inventory;
    private final VillagerResidentService residents;
    private final Supplier<VillagerResidentRequests> requests;
    private final VillagerFoundProperty property;

    /** Supplies the actual current resident directory, approval desk, custody store and native inventory service. */
    public VillagerGroundFinds(Plugin plugin, InventoryService inventory, VillagerResidentService residents,
            Supplier<VillagerResidentRequests> requests, VillagerFoundProperty property) {
        this.plugin=plugin; this.inventory=inventory; this.residents=residents; this.requests=requests; this.property=property;
    }

    /** Gives the original thrown item a brief chance to reach a finder or be picked up normally. */
    @EventHandler(priority=EventPriority.MONITOR, ignoreCancelled=true)
    public void onDrop(PlayerDropItemEvent event) {
        var item = event.getItemDrop();
        var dropper = event.getPlayer().getUniqueId();
        var world = item.getWorld().getUID();
        var id = item.getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> observe(dropper,world,id,10), 10L);
    }

    /** On normal login restores only the original player's outstanding offers or requested returns. */
    @EventHandler(priority=EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        var id = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> property.visit(id), 2L);
    }

    private void observe(UUID player, UUID world, UUID original, int elapsed) {
        var current = Bukkit.getEntity(original);
        if (!(current instanceof Item item) || !current.isValid() || !world.equals(current.getWorld().getUID())
            || !player.equals(item.getThrower())) return;
        int wait = waitForNativePickup(item.getPickupDelay(), elapsed);
        if (wait != 0) {
            if (wait > 0) later(player,world,original,elapsed,wait);
            return;
        }
        var desk = requests.get();
        if (desk == null) return;
        var start = item.getLocation();
        var nearby = item.getNearbyEntities(REACH,REACH,REACH).stream()
            .filter(e -> e instanceof LivingEntity living && !(e instanceof Player) && living.hasLineOfSight(item)
                && e.getLocation().distanceSquared(start) <= REACH*REACH)
            .sorted(Comparator.comparingDouble(e -> e.getLocation().distanceSquared(start)))
            .flatMap(e -> residents.byEntity(e.getUniqueId()).stream().flatMap(profile ->
                desk.groundFinder(profile.actorId(),profile.identityId(),player)
                    .filter(bound -> bound.body().equals(e.getUniqueId()))
                    .map(bound -> new Finder(profile.identityName(),bound,e.getLocation().distanceSquared(start))).stream()))
            .toList();
        if (nearby.isEmpty()) {
            later(player,world,original,elapsed,12);
            return;
        }
        var itemKey = new ItemKey(item.getItemStack().getType().getKey().toString());
        int amount = item.getItemStack().getAmount();
        var approvals = desk.groundApprovals();
        var decision = chooseFinder(nearby,approvals,player,original,itemKey,amount,Bukkit.getCurrentTick());
        var finder = decision.finder();
        var actor = finder.resident();
        if (decision.claim().isPresent()) {
            approvals.submitGround(decision.claim().orElseThrow(),inventory,Bukkit::getCurrentTick);
            return;
        }
        if (finder.distanceSquared() > NATIVE_PICKUP_REACH*NATIVE_PICKUP_REACH) {
            later(player,world,original,elapsed,12);
            return;
        }
        property.find(new VillagerFoundInbox.Row(original,player,actor.actor(),actor.character(),actor.body(),world,
            start.getBlockX() >> 4,start.getBlockZ() >> 4,finder.name(),itemKey,amount,VillagerFoundInbox.Phase.PREPARED));
    }

    /** Resolves the receiver and any one-use gift before deciding which physical action may run. */
    static GroundDecision chooseFinder(List<Finder> nearby,VillagerPlayerApprovals approvals,
            UUID player,UUID original,ItemKey item,int amount,long tick) {
        var claim = approvals == null ? Optional.<VillagerPlayerApprovals.GroundClaim>empty()
            : approvals.ground(nearby.stream().map(Finder::resident).toList(),player,original,item,amount,tick);
        var finder = claim.map(gift -> nearby.stream()
            .filter(candidate -> candidate.resident().actor().equals(gift.actor())).findFirst().orElseThrow())
            .orElseGet(nearby::getFirst);
        return new GroundDecision(finder,claim);
    }

    /** Remaining delay before looking for a finder; a negative result ends the original observation. */
    static int waitForNativePickup(int delay,int elapsed) {
        if (delay <= 0) return 0;
        if (elapsed >= WATCH_TICKS) return -1;
        return Math.min(Math.min(delay,20), WATCH_TICKS-elapsed);
    }

    private void later(UUID player,UUID world,UUID item,int elapsed,int after) {
        int wait=Math.min(after,WATCH_TICKS-elapsed);
        if (wait>0) Bukkit.getScheduler().runTaskLater(plugin,()->observe(player,world,item,elapsed+wait),wait);
    }

    /** Private literal fallback. The command checks the actual authenticated sender against the original dropper. */
    public static void offer(VillagerFoundItem item) {
        var owner = Bukkit.getPlayer(item.player());
        if (owner != null) owner.sendMessage(standaloneMessage(item));
    }

    static Component standaloneMessage(VillagerFoundItem item) {
        if (item.state() == VillagerFoundItem.State.RETURNED) {
            return Component.text(item.residentName() + ": I put it down for you.");
        }
        String material = item.item().value().replace("minecraft:","").replace('_',' ');
        return Component.text(item.residentName()+": I found your "+material+" ("+item.amount()+"). Would you like it back? ")
            .append(Component.text("[Return]").clickEvent(ClickEvent.runCommand("/epicaivillagers return "+item.claim())));
    }

    /** Handles only the private return command, before normal operator command permissions. */
    public boolean command(org.bukkit.command.CommandSender sender,String[] args) {
        if (args.length == 0 || !args[0].equalsIgnoreCase("return")) return false;
        if (!(sender instanceof Player player) || args.length != 2) return true;
        final UUID original;
        try { original = UUID.fromString(args[1]); }
        catch (IllegalArgumentException badId) { player.sendMessage("Invalid found item."); return true; }
        var returned=property.release(VillagerDispositionService.HOLDER,player.getUniqueId(),original);
        if (returned.value().isEmpty()) player.sendMessage("I couldn't confirm a found item for you.");
        else if (returned.value().get().state() == VillagerFoundItem.State.PENDING_RETURN)
            player.sendMessage("Your return is still pending. Make room and use [Return] again.");
        return true;
    }

    /** Exactly one native owner and its optional, exclusively claimed agreement. */
    record GroundDecision(Finder finder, Optional<VillagerPlayerApprovals.GroundClaim> claim) { }

    /** Native resident binding used for the single event's adjudication. */
    record Finder(String name,VillagerNativeWindowAuthority.Resident resident,double distanceSquared) { }
}

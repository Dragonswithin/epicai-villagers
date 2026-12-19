package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.CraftReceipt;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.RecipeKey;
import java.io.*;
import java.time.Instant;
import java.util.*;

/** Exact observed receipt association plus its actual aggregate accounting amounts, never a fabricated Core receipt. */
record VillagerCraftEvidence(UUID craft,ActorId actor,RecipeKey recipe,int crafted,long checkpoint,Instant completedAt,
    Map<ItemKey,Integer> consumed,Map<ItemKey,Integer> made,String raw) {
    VillagerCraftEvidence {
        Objects.requireNonNull(craft);Objects.requireNonNull(actor);Objects.requireNonNull(recipe);Objects.requireNonNull(completedAt);Objects.requireNonNull(raw);
        consumed=Map.copyOf(consumed);made=Map.copyOf(made);
        if(crafted<1 || checkpoint<0 || raw.isBlank() || consumed.isEmpty() || made.isEmpty()
            || consumed.values().stream().anyMatch(n->n<1) || made.values().stream().anyMatch(n->n<1)) { throw new IllegalArgumentException("Incomplete craft evidence."); }
    }
    static VillagerCraftEvidence observed(final CraftReceipt receipt) {
        final Map<ItemKey,Integer> consumed=new HashMap<>(),made=new HashMap<>();
        receipt.consumed().forEach(stack->consumed.merge(stack.key(),stack.amount(),Math::addExact));
        receipt.made().forEach(stack->made.merge(stack.key(),stack.amount(),Math::addExact));
        return new VillagerCraftEvidence(receipt.requestId().value(),receipt.actorId(),receipt.recipe(),receipt.crafted(),receipt.inventoryCheckpoint(),
            receipt.completedAt(),consumed,made,receipt.toString());
    }
    String encode() throws IOException {
        final var p=new Properties();p.setProperty("craft",craft.toString());p.setProperty("actor",actor.value().toString());p.setProperty("recipe",recipe.value());
        p.setProperty("crafted",Integer.toString(crafted));p.setProperty("checkpoint",Long.toString(checkpoint));p.setProperty("at",completedAt.toString());p.setProperty("raw",raw);
        consumed.forEach((key,count)->p.setProperty("consumed/"+key.value(),count.toString()));made.forEach((key,count)->p.setProperty("made/"+key.value(),count.toString()));
        final var bytes=new ByteArrayOutputStream();p.store(bytes,"Observed exact Core craft evidence");return "receipt:"+Base64.getEncoder().encodeToString(bytes.toByteArray());
    }
    static Optional<VillagerCraftEvidence> decode(final String encoded) {
        if(!encoded.startsWith("receipt:")) { return Optional.empty(); }
        try {
            final var p=new Properties();p.load(new ByteArrayInputStream(Base64.getDecoder().decode(encoded.substring(8))));
            final Map<ItemKey,Integer> consumed=new HashMap<>(),made=new HashMap<>();
            for(String key:p.stringPropertyNames()) {
                if(key.startsWith("consumed/")) { consumed.put(new ItemKey(key.substring(9)),Integer.parseInt(p.getProperty(key))); }
                if(key.startsWith("made/")) { made.put(new ItemKey(key.substring(5)),Integer.parseInt(p.getProperty(key))); }
            }
            return Optional.of(new VillagerCraftEvidence(UUID.fromString(p.getProperty("craft")),new ActorId(UUID.fromString(p.getProperty("actor"))),
                new RecipeKey(p.getProperty("recipe")),Integer.parseInt(p.getProperty("crafted")),Long.parseLong(p.getProperty("checkpoint")),Instant.parse(p.getProperty("at")),
                consumed,made,p.getProperty("raw")));
        } catch(IOException|RuntimeException unreadable) { return Optional.empty(); }
    }
}

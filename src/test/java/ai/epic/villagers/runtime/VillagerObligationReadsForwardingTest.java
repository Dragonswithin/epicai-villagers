package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.core.api.inventory.InventoryService;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Guards {@link VillagerObligationReads#inventory}: the filtered view of Core's inventory must answer
 * every call of {@link InventoryService} itself. A call it leaves to the interface's default is answered
 * "unsupported" whatever Core can do; that is how a completed ground gift's read back went unsettled on
 * the test server on 2026-11-22. The check is by reflection over the API jar the build compiles against, so a
 * method Core adds later fails here until the view forwards it.
 */
final class VillagerObligationReadsForwardingTest {
    @Test
    void theFilteredInventoryLeavesNoCallToAnInterfaceDefault() {
        // The view is only inspected, never called, so Core's side is a proxy that answers nothing.
        InventoryService core = (InventoryService) Proxy.newProxyInstance(InventoryService.class.getClassLoader(),
            new Class<?>[] {InventoryService.class}, (proxy, method, arguments) -> null);
        VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(null), () -> 0L, Logger.getLogger("test"));
        InventoryService view = new VillagerObligationReads(ledger).inventory(core, actor -> Optional.empty());
        List<String> defaulted = Arrays.stream(InventoryService.class.getMethods())
            .filter(method -> !Modifier.isStatic(method.getModifiers()))
            .filter(method -> declaredBy(view, method) == InventoryService.class)
            .map(Method::getName).sorted().distinct().toList();
        assertEquals(List.of(), defaulted);
    }

    private static Class<?> declaredBy(InventoryService view, Method method) {
        try {
            return view.getClass().getMethod(method.getName(), method.getParameterTypes()).getDeclaringClass();
        } catch (NoSuchMethodException impossible) {
            throw new AssertionError(impossible);
        }
    }
}

package cn.easynaive.vpn;

import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AppScopeTest {
    private static final String SELF = "cn.easynaive.vpn.preview";
    private static final AppScope.PackageRule UNEXPECTED = name -> {
        throw new AssertionError("Unexpected VPN rule for " + name);
    };

    @Test public void globalModeExcludesOnlySelfAndIgnoresSavedSelection() throws Exception {
        Set<String> excluded = new HashSet<>();
        AppScope global = new AppScope(false, Set.of("example.a"));
        assertTrue(global.configure(SELF, UNEXPECTED, excluded::add));
        assertEquals(Set.of(SELF), excluded);
    }

    @Test public void restrictedModeAddsEveryChoiceAndNeverAddsSelf() throws Exception {
        Set<String> allowed = new HashSet<>();
        Set<String> choices = new HashSet<>(Set.of(SELF, "example.a", "example.b"));
        AppScope scope = new AppScope(true, choices);
        choices.clear();
        assertTrue(scope.configure(SELF, allowed::add, UNEXPECTED));
        assertEquals(Set.of("example.a", "example.b"), allowed);
    }

    @Test public void emptyOrUnavailableSelectionsCannotEstablishGlobalVpn() throws Exception {
        assertFalse(new AppScope(true, Set.of()).configure(SELF, UNEXPECTED, UNEXPECTED));
        assertFalse(new AppScope(true, Set.of(SELF)).configure(SELF, UNEXPECTED, UNEXPECTED));
        assertFalse(new AppScope(true, Set.of("example.gone")).configure(SELF, name -> false, UNEXPECTED));
    }

    @Test public void missingChoiceDoesNotPreventRoutingOtherChoices() throws Exception {
        Set<String> allowed = new HashSet<>();
        AppScope scope = new AppScope(true, Set.of("example.gone", "example.a"));
        assertTrue(scope.configure(SELF, name -> name.equals("example.a") && allowed.add(name), UNEXPECTED));
        assertEquals(Set.of("example.a"), allowed);
    }
}

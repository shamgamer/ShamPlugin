package dev.shoam.streaks;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LuckPermsGraceOverrideResolverTest {
    private static int resolve(Map<String, Boolean> perms) {
        return LuckPermsGraceOverrideResolver.resolveGraceOverride(perms);
    }

    private static Map<String, Boolean> mapOf(Object... kv) {
        Map<String, Boolean> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], (Boolean) kv[i + 1]);
        }
        return m;
    }

    @Test
    void highestValueWins() {
        assertEquals(4, resolve(mapOf(
                "shamplugin.graces.2", true,
                "shamplugin.graces.3", true,
                "shamplugin.graces.4", true)));
    }

    @Test
    void singleValueIsReturned() {
        assertEquals(5, resolve(mapOf("shamplugin.graces.5", true)));
    }

    @Test
    void noMatchingPermissionReturnsMinusOne() {
        assertEquals(-1, resolve(new HashMap<>()));
    }

    @Test
    void onlyNonGracePermissionsReturnMinusOne() {
        assertEquals(-1, resolve(mapOf("shamplugin.streak", true, "some.other.perm", true)));
    }

    @Test
    void explicitZeroIsDistinctFromNoOverride() {
        assertEquals(0, resolve(mapOf("shamplugin.graces.0", true)));
    }

    @Test
    void falseValuesAreIgnored() {
        assertEquals(2, resolve(mapOf("shamplugin.graces.9", false, "shamplugin.graces.2", true)));
    }

    @Test
    void nonNumericSuffixIsIgnored() {
        assertEquals(3, resolve(mapOf("shamplugin.graces.foo", true, "shamplugin.graces.3", true)));
    }

    @Test
    void highestWinsOverJunkAndFalseValues() {
        assertEquals(7, resolve(mapOf(
                "shamplugin.graces.7", true,
                "shamplugin.graces.bad", true,
                "other.perm", false,
                "shamplugin.graces.1", true)));
    }

    @Test
    void caseInsensitiveMatching() {
        assertEquals(6, resolve(mapOf("ShamPlugin.Graces.6", true)));
    }
}
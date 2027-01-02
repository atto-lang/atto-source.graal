package dev.oreslang.runtime;

import java.util.Map;

/**
 * Names such as {@code host_fs} that give a file of the shared library what only the
 * runtime can do. Each belongs to one file, and no other source can use it.
 */
public final class HostOperations {
    private static final Map<String, String> OWNERS = Map.of("host_fs", "std/fs");

    private HostOperations() { }

    public static boolean isName(String name) {
        return OWNERS.containsKey(name);
    }

    /** Whether the source with this unit id is the library file that the name belongs to. */
    public static boolean mayUse(String name, String unitId) {
        String owner = OWNERS.get(name);
        return owner != null && ("@atto." + owner + ".atto").equals(unitId);
    }

    public static IllegalArgumentException refused(String name, String operation) {
        return new IllegalArgumentException("E_HOST_OPERATION: only atto." + OWNERS.get(name) + " can call "
                + name + "." + operation + ", so import that file");
    }
}

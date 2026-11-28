import java.util.*;

/** Shared opt-in allocation policy. Bank zero remains the current register file. */
final class BankRegisterConfig {
    private BankRegisterConfig() {}
    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty("ngpc.useBank3", "false"));
    }
    static List<String> extend(List<String> original) {
        if (!enabled()) return original;
        var result = new ArrayList<>(original);
        result.addAll(List.of("xbc3", "xde3", "xhl3", "xwa3"));
        return List.copyOf(result);
    }
    static String[] extendKeys(String... original) {
        if (!enabled()) return original;
        var result = new ArrayList<>(Arrays.asList(original));
        result.addAll(List.of("bc3", "de3", "hl3", "wa3"));
        return result.toArray(String[]::new);
    }
    static final List<String> BANK3 = List.of("xbc3", "xde3", "xhl3", "xwa3");
}
import java.nio.file.*;
import java.util.*;

/** Validated layout admission and assembler metadata, matching struct_padding.h. */
public final class StructPaddingConfig {
    private StructPaddingConfig() {}

    static int paddedSize(int size, boolean enabled, int maxSize, int maxBytes) {
        if (maxSize < 1 || maxSize > 16 || maxBytes < 0 || maxBytes > 15)
            throw new IllegalArgumentException("max-size must be 1..16; max-bytes must be 0..15");
        int target = size;
        for (int n : new int[]{2, 4, 8, 16}) if (n >= size) { target = n; break; }
        return enabled && target <= maxSize && target - size <= maxBytes ? target : size;
    }

    static String metadata(String text, boolean enabled, int maxSize, int maxBytes) {
        int shoot = paddedSize(6, enabled, maxSize, maxBytes);
        int enemy = paddedSize(10, enabled, maxSize, maxBytes);
        var lines = new ArrayList<String>();
        text.lines().filter(line -> !line.startsWith("_TEST_SHOOT_STRIDE equ ")
            && !line.startsWith("_TEST_ENEMY_STRIDE equ ")).forEach(lines::add);
        int end = 0;
        while (end < lines.size() && !lines.get(end).strip().equalsIgnoreCase("end")) end++;
        lines.addAll(end, List.of("_TEST_SHOOT_STRIDE equ " + shoot, "_TEST_ENEMY_STRIDE equ " + enemy));
        return String.join("\n", lines) + "\n";
    }

    public static void main(String[] args) throws Exception {
        boolean enabled = false; int maxSize = 16, maxBytes = 7; Path assembly = null;
        for (int i = 0; i < args.length; i++) {
            String option = args[i], value;
            int equal = option.indexOf('=');
            if (equal >= 0) { value = option.substring(equal + 1); option = option.substring(0, equal); }
            else {
                if (++i == args.length) throw new IllegalArgumentException("Missing value for " + option);
                value = args[i];
            }
            switch (option) {
                case "--enabled" -> {
                    if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException("enabled must be true or false");
                    enabled = Boolean.parseBoolean(value);
                }
                case "--max-size" -> maxSize = Integer.parseInt(value);
                case "--max-bytes" -> maxBytes = Integer.parseInt(value);
                case "--assembly" -> assembly = Path.of(value);
                default -> throw new IllegalArgumentException("Unknown option: " + option);
            }
        }
        int shoot = paddedSize(6, enabled, maxSize, maxBytes), enemy = paddedSize(10, enabled, maxSize, maxBytes);
        if (assembly == null) System.out.println(shoot + " " + enemy);
        else Files.writeString(assembly, metadata(Files.readString(assembly), enabled, maxSize, maxBytes));
    }
}
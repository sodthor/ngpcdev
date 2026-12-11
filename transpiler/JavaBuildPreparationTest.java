import java.nio.file.*;
import java.util.*;

/** Java-only admission, fail-closed and makefile build-path regression tests. */
public final class JavaBuildPreparationTest {
    private static int checks;
    private static void require(boolean condition, String reason) {
        checks++; if (!condition) throw new AssertionError(reason);
    }
    public static void main(String[] args) throws Exception {
        Path backend = args.length == 0 ? Path.of(".").toAbsolutePath().normalize() : Path.of(args[0]).toAbsolutePath().normalize();
        for (boolean enabled : new boolean[]{false, true}) for (int maxSize : new int[]{1, 2, 4, 7, 8, 10, 15, 16})
            for (int maxBytes : new int[]{0, 1, 2, 5, 6, 7, 15}) for (int size = 1; size <= 32; size++) {
                int target = size;
                for (int n : new int[]{2, 4, 8, 16}) if (n >= size) { target = n; break; }
                int expected = enabled && target <= maxSize && target - size <= maxBytes ? target : size;
                require(StructPaddingConfig.paddedSize(size, enabled, maxSize, maxBytes) == expected, "padding admission");
            }
        for (int[] limits : new int[][]{{0, 7}, {17, 7}, {16, -1}, {16, 16}}) {
            boolean rejected = false;
            try { StructPaddingConfig.paddedSize(6, true, limits[0], limits[1]); }
            catch (IllegalArgumentException expected) { rejected = true; }
            require(rejected, "invalid padding limits");
        }
        String metadata = StructPaddingConfig.metadata("_probe:\n\tret\n\tend\n", true, 16, 7);
        require(metadata.contains("_TEST_SHOOT_STRIDE equ 8\n_TEST_ENEMY_STRIDE equ 16\n\tend"), "metadata before END");
        require(StructPaddingConfig.metadata(metadata, true, 16, 7).equals(metadata), "metadata idempotence");
        Random rng = new Random(9007); int accepted = 0;
        for (int i = 0; i < 100000; i++) {
            long x = i % 2 == 0 ? Integer.toUnsignedLong(rng.nextInt()) : rng.nextInt(131072);
            long y = i % 2 == 0 ? Integer.toUnsignedLong(rng.nextInt()) : rng.nextInt(131072);
            long dx = i % 3 == 0 ? rng.nextInt() : rng.nextInt(37449) - 18724;
            long dy = i % 3 == 0 ? rng.nextInt() : rng.nextInt(37449) - 18724;
            if (Math.abs(dx) <= 18724 && Math.abs(dy) <= 18724
                    && ((x | y | ((x + 7 * dx) & 0xffffffffL) | ((y + 7 * dy) & 0xffffffffL)) & 0xfffe0000L) == 0) {
                accepted++;
                for (int pixel = 0; pixel < 8; pixel++) require(x + pixel * dx >= 0 && x + pixel * dx <= 131071
                    && y + pixel * dy >= 0 && y + pixel * dy <= 131071, "endpoint proof");
            }
        }
        require(accepted > 1000, "nontrivial endpoint coverage");
        for (String project : List.of("mode7", "pdroms3", "pdroms4", "bomberman", "mix", "SAMPLE_2")) {
            Process process = new ProcessBuilder("make", "--no-print-directory", "-n", "-B", "-C",
                backend.getParent().resolve(project).toString(), "-f", "makefile.llvm", "all").redirectErrorStream(true).start();
            String commands = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            require(process.waitFor() == 0, commands);
            require(!commands.toLowerCase(Locale.ROOT).contains("python"), "Python-free normal build: " + project);
            String makefile = Files.readString(backend.getParent().resolve(project).resolve("makefile.llvm"));
            require(!makefile.toLowerCase(Locale.ROOT).contains("python"), "Python-free Make validation targets: " + project);
        }
        System.out.println("JavaBuildPreparationTest: PASS (" + checks + " checks)");
    }
}

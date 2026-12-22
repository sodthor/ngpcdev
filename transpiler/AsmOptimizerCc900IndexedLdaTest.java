import java.util.*;
import java.nio.file.*;
import java.lang.reflect.*;

public final class AsmOptimizerCc900IndexedLdaTest {
    static void check(boolean b) { if (!b) throw new AssertionError(); }
    static List<String> fixture(int offset) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, AsmPatterns.PARTIAL_MODULE_MARKER,
            "_probe:", "\tld xde, " + offset, "\texts xde", "\tlda xix, xhl+de",
            "\tld a, (xix)", "\tld xix, 0", "\tcp bc, 0", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        Method assemble = AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("assemble", Path.class, String.class, List.class);
        Method execute = AsmOptimizerAutoUpdateTest.class.getDeclaredMethod("execute", byte[].class, int.class, int.class, int.class);
        assemble.setAccessible(true); execute.setAccessible(true);
        Path dir = Files.createTempDirectory("cc900-indexed-lda-"); int runs = 0;
        for (int offset : new int[]{0, 1, 32767, 32768, 65535}) {
            var input = fixture(offset); var output = AsmPatterns.expandCc900IndexedLda(input);
            check(output.stream().anyMatch(s -> s.contains("add xix, xde")));
            byte[] old = (byte[])assemble.invoke(null, dir, "old", input);
            byte[] newer = (byte[])assemble.invoke(null, dir, "new", output);
            check(newer.length == old.length-1);
            for (int seed = 0; seed < 128; seed++) {
                Object a = execute.invoke(null, old, seed, 6, 0x4008), b = execute.invoke(null, newer, seed, 6, 0x4008);
                Method state = a.getClass().getDeclaredMethod("state"); state.setAccessible(true);
                Method cycles = a.getClass().getDeclaredMethod("cycles"); cycles.setAccessible(true);
                check(state.invoke(a).equals(state.invoke(b)));
                check((long)cycles.invoke(a) - (long)cycles.invoke(b) == 6); runs += 2;
            }
        }
        var unknown = fixture(65535); unknown.remove(4);
        check(AsmPatterns.expandCc900IndexedLda(unknown).equals(unknown));
        var overlap = fixture(1); overlap.set(5, "\tlda xde, xhl+de");
        check(AsmPatterns.expandCc900IndexedLda(overlap).equals(overlap));
        var numeric = fixture(1); numeric.set(6, "\tld xwa, xix");
        check(AsmPatterns.expandCc900IndexedLda(numeric).equals(numeric));
        var live = fixture(1); live.set(6, "\tjr z, .Ldone"); live.add(7, ".Ldone:");
        check(AsmPatterns.expandCc900IndexedLda(live).equals(live));
        for (String prefix : List.of(
                "ld xde, 0\nld e, a\nextz de\nsla 2, de",
                "ld xde, xwa\nand xde, 32767",
                "ld xde, 2868903937",
                "ld xde, xwa\nsrl 16, xde\nsrl 1, xde",
                "ld xbc, 0\nld c, a\nextz bc\nld xde, xbc",
                "cp a, 0\njr z, .Lother\nld xde, 12\njr .Ljoin\n.Lother:\nld xde, 32000\n.Ljoin:",
                "ld xde, 0\n.Lloop:\nld e, a\nextz de\ncp bc, 0\njr nz, .Lloop")) {
            var body = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, AsmPatterns.PARTIAL_MODULE_MARKER, "_probe:"));
            for (String line : prefix.split("\n")) body.add("\t"+line);
            body.addAll(List.of("\tlda xix, xhl+de", "\tld a, (xix)", "\tld xix, 0", "\tcp bc, 0", "\tret"));
            check(AsmPatterns.expandCc900IndexedLda(body).stream().anyMatch(s -> s.contains("add xix, xde")));
            // The loop fixture is a CFG-only regression; avoid executing an unbounded loop.
            if (prefix.contains(".Lloop")) continue;
            byte[] old = (byte[])assemble.invoke(null, dir, "old", body);
            byte[] newer = (byte[])assemble.invoke(null, dir, "new", AsmPatterns.expandCc900IndexedLda(body));
            check(newer.length == old.length-1);
            for (int seed=0;seed<128;seed++) {
                Object a=execute.invoke(null,old,seed,6,0x4008),b=execute.invoke(null,newer,seed,6,0x4008);
                Method state=a.getClass().getDeclaredMethod("state");state.setAccessible(true);
                check(state.invoke(a).equals(state.invoke(b)));runs+=2;
            }
        }
        for (String prefix : List.of(
                "ld xde, 0\nld de, wa", "ld xde, 0\nld qdeh, 1",
                "ld xde, 0\ncall _unknown", "ld xde, 0\nld a, (xde+)",
                "cp a, 0\njr z, .Lother\nld xde, 12\njr .Ljoin\n.Lother:\nld xde, 65535\n.Ljoin:",
                "ld xde, 0\n.Lloop:\ninc 1, xde\ncp bc, 0\njr nz, .Lloop")) {
            var body = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, AsmPatterns.PARTIAL_MODULE_MARKER, "_probe:"));
            for(String line:prefix.split("\n"))body.add("\t"+line);
            body.addAll(List.of("\tlda xix, xhl+de", "\tld a, (xix)", "\tld xix, 0", "\tcp bc, 0", "\tret"));
            check(AsmPatterns.expandCc900IndexedLda(body).equals(body));
        }
        System.out.println("AsmOptimizerCc900IndexedLdaTest: PASS ("+runs+" executions; -1 byte, -6 clocks)");
        for (String path : args) {
            var input = Files.readAllLines(Path.of(path), java.nio.charset.StandardCharsets.ISO_8859_1);
            var result = AsmOptimizerCc900.transform(input, Set.of("expandCc900IndexedLda"), false);
            long before = input.stream().filter(s -> s.stripLeading().toLowerCase().startsWith("lda\t")).count();
            long after = result.lines().stream().filter(s -> s.stripLeading().toLowerCase().startsWith("lda\t")).count();
            System.out.println(path + ": expanded " + (before-after) + " LDA instructions");
        }
    }
}

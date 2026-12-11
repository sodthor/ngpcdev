import java.util.*;
import java.nio.file.*;

public final class AsmOptimizerDeadByteHomeTest {
    public static void main(String[] args) throws Exception {
        var dead = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tld rl2, a",
            "\tcp a, 0", "\tjr Z, .Lother", "\tld rl2, c", "\tret",
            ".Lother:", "\tld xhl2, xde", "\tret");
        if (AsmPatterns.eliminateDeadRegisterCopies(dead).contains("\tld rl2, a"))
            throw new AssertionError("dead on both successors");
        for (String read : List.of("\tld a, rl2", "\tld hl, rhl2", "\tld xhl, xhl2", "\tcall _unknown", "\tret")) {
            var live = new ArrayList<>(dead); live.set(8, read);
            if (!AsmPatterns.eliminateDeadRegisterCopies(live).contains("\tld rl2, a"))
                throw new AssertionError("unsafe removal: " + read);
        }
        var block = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld xde, 04000h", "\tld xhl, 04100h", "\tld bc, 1",
            "\tld rl2, a", "\tldirw (xde+), (xhl+)", "\tld rl2, 0", "\tret");
        if (AsmPatterns.eliminateDeadRegisterCopies(block).contains("\tld rl2, a"))
            throw new AssertionError("unrelated block transfer");
        for (String reg : List.of("bc", "xde", "xhl")) {
            var used = new ArrayList<>(block); used.set(5, "\tld " + reg + ", 1");
            if (!AsmPatterns.eliminateDeadRegisterCopies(used).contains(used.get(5)))
                throw new AssertionError("implicit transfer input " + reg);
        }
        if (Arrays.asList(args).contains("--assemble")) {
            var dir = Files.createTempDirectory("dead-byte-home-");
            byte[] before = AsmOptimizerOldIndexTest.assemble(dir, "before", block);
            byte[] after = AsmOptimizerOldIndexTest.assemble(dir, "after", AsmPatterns.eliminateDeadRegisterCopies(block));
            for (int value : new int[]{0, 1, 127, 255}) for (int flags = 0; flags < 32; flags++) {
                var a = AsmOptimizerAddressSchedulingTest.execute(before, value, flags);
                var b = AsmOptimizerAddressSchedulingTest.execute(after, value, flags);
                if (!a.state().equals(b.state()) || b.cycles() >= a.cycles())
                    throw new AssertionError("state/cycles");
            }
        }
        System.out.println("AsmOptimizerDeadByteHomeTest: PASS");
    }
}

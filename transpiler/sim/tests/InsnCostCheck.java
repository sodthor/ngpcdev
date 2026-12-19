package sim;

import java.nio.file.*;
import java.util.*;

/** Checks InsnCost against every encoding swept through the C++ core (cases file: "hex taken states"). */
public final class InsnCostCheck {
    private InsnCostCheck() {}

    public static void main(String[] args) throws Exception {
        int bad = 0, n = 0;
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            String[] f = line.split(" ");
            byte[] code = new byte[f[0].length() / 2];
            for (int i = 0; i < code.length; i++) code[i] = (byte) Integer.parseInt(f[0].substring(2 * i, 2 * i + 2), 16);
            byte[] rom = new byte[64];
            System.arraycopy(code, 0, rom, 0, code.length);
            Memory mem = new Memory(rom);
            int got = InsnCost.states(mem, 0x200000, code.length, f[1].equals("1"), 0);
            int want = Integer.parseInt(f[2]);
            n++;
            if (got != want) {
                if (bad++ < 40) System.out.println("MISMATCH " + f[0] + " taken=" + f[1] + " want " + want + " got " + got);
            }
        }
        System.out.println("InsnCostCheck: " + n + " cases, " + bad + " mismatches");
    }
}

package sim.tests;

import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Function-address lookup from either an LLVM-flow map or a tulink map. */
final class MapSymbols {
    final TreeMap<Integer, String> byAddr = new TreeMap<>();
    MapSymbols(String path) throws Exception {
        List<String> lines = Files.readAllLines(Path.of(path), java.nio.charset.StandardCharsets.ISO_8859_1);
        Pattern one = Pattern.compile("\\s*(_\\S+)\\s+(?:Int\\s+)?([0-9A-Fa-f]{6})\\b.*");
        Pattern name = Pattern.compile("\\s*(_\\S+)\\s*");
        Pattern addr = Pattern.compile("\\s*([0-9A-Fa-f]{6})\\s+f_code.*");
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = one.matcher(lines.get(i));
            if (m.matches() && !m.group(1).contains(".")) {
                int a = Integer.parseInt(m.group(2), 16);
                if (a >= 0x200000 && a < 0x400000 && (m.group(0).contains("f_code") || !m.group(0).contains("f_const")))
                    byAddr.put(a, m.group(1));
                continue;
            }
            Matcher n = name.matcher(lines.get(i));
            if (n.matches() && i + 1 < lines.size()) {
                Matcher a = addr.matcher(lines.get(i + 1));
                if (a.matches()) byAddr.put(Integer.parseInt(a.group(1), 16), n.group(1));
            }
        }
    }
    String at(int pc) {
        var e = byAddr.floorEntry(pc);
        return e == null ? "?" : e.getValue();
    }
}

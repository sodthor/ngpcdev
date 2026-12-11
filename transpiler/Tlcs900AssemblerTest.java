import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * Regression test for {@link Tlcs900Assembler}.  The expected bytes, ROM image and map text were produced by the
 * reference toolchain (asl 1.42 Bld 315 + p2bin -r $-$), so the test needs neither asl nor wine.
 */
public final class Tlcs900AssemblerTest {
    private static int checks;
    private static Path dir;

    private static void require(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private static Tlcs900Assembler assemble(String name, String source, String include, boolean shorten) throws Exception {
        if (include != null) Files.writeString(dir.resolve("t1.inc"), include);
        Path asm = dir.resolve(name);
        Files.writeString(asm, source);
        return Tlcs900Assembler.assemble(asm, name, false, List.of(dir), shorten);
    }

    private static String bytes(String... lines) throws Exception {
        StringBuilder sb = new StringBuilder("\tcpu\t93C141\n\tmaxmode\ton\n\torg\t0200000h\n");
        for (String l : lines) sb.append('\t').append(l).append('\n');
        sb.append("\tend\n");
        return HexFormat.ofDelimiter(" ").withUpperCase().formatHex(assemble("case.asm", sb.toString(), null, false).rom());
    }

    private static void encodes(String source, String hex) throws Exception {
        String got = bytes(source);
        require(got.equals(hex), source + ": expected " + hex + " but got " + got);
    }

    private static void encodings() throws Exception {
        String[][] table = {
            {"ld a, 5", "C9 AD"}, {"ld a, 8", "21 08"}, {"ld wa, 7", "D8 AF"}, {"ld wa, 1000", "30 E8 03"},
            {"ld xwa, 8", "40 08 00 00 00"}, {"ld xbc1, 3", "E7 14 AB"}, {"ld xbc1, 300", "E7 14 03 2C 01 00 00"},
            {"ld rde2, 300", "D7 28 03 2C 01"}, {"cp a, 5", "C9 DD"}, {"cp a, 8", "C9 CF 08"}, {"cp wa, 7", "D8 DF"},
            {"cp xwa, 0", "E8 CF 00 00 00 00"}, {"add xsp, -10", "EF C8 F6 FF FF FF"}, {"inc 8, xwa", "E8 60"},
            {"dec 1, wa", "D8 69"}, {"sla 16, xwa", "E8 EC 00"}, {"srl 8, xde", "EA EF 08"},
            {"call 0100h", "1C 00 01"}, {"call 0ffffh", "1D FF FF 00"}, {"call 0ffh", "F0 FF E8"}, {"jp 0100h", "1A 00 01"},
            {"call xix", "B4 E8"}, {"ret z", "B0 F6"}, {"ret t", "0E"}, {"ei", "06 00"}, {"di", "06 07"}, {"swi 1", "F9"},
            {"swi", "FF"}, {"ldf 3", "17 03"},
            {"ld (27h), 62h", "08 27 62"}, {"ldw (27h), 5", "0A 27 05 00"}, {"ld (0100h), 62h", "F1 00 01 00 62"},
            {"ldw (xhl+4), 5", "BB 04 02 05 00"}, {"ld (xde+), a", "F5 E8 41"}, {"ld (xde+), wa", "F5 E9 50"},
            {"ld a, (xde+)", "C5 E8 21"}, {"lda wa, (xde+)", "F5 E9 20"}, {"ld a, (xhl+300)", "C3 ED 2C 01 21"},
            {"ld a, (xhl+wa)", "C3 07 EC E0 21"}, {"ld xwa, (xwa+iy)", "E3 07 E0 F4 20"}, {"ld a, (xhl1)", "C3 1C 21"},
            {"ld a, (xhl2+400)", "C3 2D 90 01 21"}, {"lda xhl, xsp+4", "BF 04 33"}, {"lda xhl, 0200000h", "F2 00 00 20 33"},
            {"add wa, (xsp+4)", "9F 04 80"}, {"add (xsp+4), wa", "9F 04 88"}, {"cpb (xsp+16), 0", "8F 10 3F 00"},
            {"and (20h), 0f7h", "C0 20 3C F7"}, {"inc 1, (xix+14)", "8C 0E 61"}, {"decw 1, (xix+14)", "9C 0E 69"},
            {"bit 7, (xsp+15)", "BF 0F CF"}, {"bit 0, a", "C9 33 00"}, {"bit 3, rde1", "D7 18 33 03"}, {"set 3, a", "C9 31 03"},
            {"push wa", "28"}, {"push a", "14"}, {"push rbc1", "D7 14 04"}, {"push sr", "02"}, {"pushw 300", "0B 2C 01"},
            {"pushw (xsp+104)", "9F 68 04"}, {"push (xwa)", "80 04"}, {"pop (xwa)", "B0 04"}, {"popw (xwa)", "B0 06"},
            {"pop iz", "4E"}, {"ldir (xix+), (xiy+)", "85 11"}, {"ldirw (xde+), (xhl+)", "93 11"},
            {"ldib (xix+), (xiy+)", "85 10"}, {"scc UGT, a", "C9 7B"}, {"mul xwa, hl", "DB 40"}, {"mul bc, e", "CD 43"},
            {"div xbc, hl", "DB 51"}, {"neg wa", "D8 07"}, {"exts xwa", "E8 13"}, {"ldc DMAC0, wa", "D8 2E 20"},
            {"ldc DMAM0, w", "C8 2E 22"}, {"ld a, izh", "C7 F9 89"}, {"ld qiy, wa", "D7 F6 98"}, {"ld re2, a", "C7 28 99"},
            {"ld a, re2", "C7 28 89"},
        };
        for (String[] t : table) encodes(t[0], t[1]);
        encodes("_a: jr nz, _a", "6E FE");
        encodes("_a: jrl nz, _a", "7E FD FF");
        encodes("_a: djnz bc, _a", "D9 1C FD");
        encodes("call _a\n_a:", "1D 04 00 20");
    }

    private static void shortening() throws Exception {
        for (int n = 125; n <= 128; n++) {
            String fwd = "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n\tjrl nz, _L\n\tds " + n + "\n_L:\n\tnop\n\tend\n";
            byte[] rom = assemble("fwd.asm", fwd, null, true).rom();
            boolean shortened = rom[0] == 0x6E;
            require(shortened == (n <= 126), "forward distance " + n + " shortened=" + shortened);
            String back = "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n_L:\n\tds " + n + "\n\tjrl nz, _L\n\tnop\n\tend\n";
            rom = assemble("back.asm", back, null, true).rom();
            shortened = rom[0] == 0x6E;
            require(shortened == (n <= 126), "backward distance " + n + " shortened=" + shortened);
        }
        String chain = "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n\tjrl _end\n\tjrl _end\n\tjrl _end\n\tds 122\n_end:\n\tnop\n\tend\n";
        Tlcs900Assembler a = assemble("chain.asm", chain, null, true);
        require(a.shortenedJumps() == 3 && a.rom()[0] == 0x68, "shortening later jumps brings the first into range: " + a.shortenedJumps());
    }

    private static void longJumps() throws Exception {
        String head = "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n";
        for (String cc : new String[] {"", "nz, ", "ult, "}) {
            String fwd = head + "\tjrl " + cc + "_L\n\tds 40000\n_L:\n\tnop\n\tend\n";
            String fwdRef = head + "\tjp " + cc + "_L\n\tds 40000\n_L:\n\tnop\n\tend\n";
            Tlcs900Assembler a = assemble("lfwd.asm", fwd, null, true);
            require(a.longJpTotal == 1, "forward jrl beyond 32 KB widened to jp: " + a.longJpTotal);
            require(Arrays.equals(a.rom(), assemble("lfwdref.asm", fwdRef, null, false).rom()), "forward widened jp matches an explicit jp (" + cc + ")");
            String back = head + "_L:\n\tds 40000\n\tjrl " + cc + "_L\n\tnop\n\tend\n";
            String backRef = head + "_L:\n\tds 40000\n\tjp " + cc + "_L\n\tnop\n\tend\n";
            a = assemble("lback.asm", back, null, true);
            require(a.longJpTotal == 1, "backward jrl beyond 32 KB widened to jp: " + a.longJpTotal);
            require(Arrays.equals(a.rom(), assemble("lbackref.asm", backRef, null, false).rom()), "backward widened jp matches an explicit jp (" + cc + ")");
        }
        // Widening the backward jump grows the span of the forward jump over it.
        String cascade = head + "_back:\n\tjrl _end\n\tds 32762\n\tjrl _back\n\tds 5\n_end:\n\tnop\n\tend\n";
        String cascadeRef = head + "_back:\n\tjp _end\n\tds 32762\n\tjp _back\n\tds 5\n_end:\n\tnop\n\tend\n";
        Tlcs900Assembler c = assemble("lcascade.asm", cascade, null, true);
        require(c.longJpTotal == 2, "widening one jump pushes the next one out of range: " + c.longJpTotal);
        require(Arrays.equals(c.rom(), assemble("lcascaderef.asm", cascadeRef, null, false).rom()), "cascade matches explicit jumps");
        // Verify rewriteShortened handles both jrl->jr and uppercase JRL->jp, and re-assembles identically.
        Path rw = dir.resolve("lrewrite.asm");
        Files.writeString(rw, head + "\tjrl _near\n_near:\n\tJRL nz, _far\n\tds 40000\n_far:\n\tnop\n\tend\n");
        Tlcs900Assembler r = Tlcs900Assembler.assemble(rw, "lrewrite.asm", false, List.of(dir), true);
        r.rewriteShortened();
        String rewritten = Files.readString(rw);
        require(rewritten.contains("\tjr _near\n") && rewritten.contains("\tjp nz, _far\n"), "rewritten asm: " + rewritten);
        require(Arrays.equals(r.rom(), Tlcs900Assembler.assemble(rw, "lrewrite.asm", false, List.of(dir), true).rom()),
            "re-assembled rewritten asm matches original bytes");
        boolean failed = false;
        try {
            assemble("lplain.asm", head + "\tjrl _L\n\tds 40000\n_L:\n\tnop\n\tend\n", null, false);
        } catch (IllegalStateException e) {
            failed = e.getMessage().contains("jump distance too big");
        }
        require(failed, "without --shorten-jumps an out-of-range jrl is still an error");
    }

    private static final String INC = """
        \tifndef\tt1inc
        t1inc\tequ\t1
        \tif\tMOMPASS=1
        \tmessage\t"t1"
        \tendif
        RAMDB:\tMACRO\tpara
        para\tequ\tSTART_OF_RAM
        START_OF_RAM eval START_OF_RAM+1
        \tENDM
        RAMDW:\tMACRO\tpara
        para\tequ\tSTART_OF_RAM
        START_OF_RAM eval START_OF_RAM+2
        \tENDM
        \tendif
        """;

    private static final String SOURCE = """
        \tcpu\t93C141
        \tmaxmode\ton
        \tinclude\t"t1.inc"
        START_OF_RAM EVAL 04000h
        \tRAMDB\t_v1
        \tRAMDW\t_v2
        \torg\t0200000h
        _data:
        \tdb\t1, 2, 255, "AB", 0
        \tdw\t0, -1, _start & 0ffffh
        \tdd\t_data+4
        \tds\t3
        \talign\t16
        _start:
        \tld xsp, 006C00h
        \tlda xhl, _data
        \tld wa, (_v2)
        \tldb (_v1), 7
        .Lloop:
        \tld a, (xhl+)
        \tcp a, 0
        \tjrl Z, .Ldone
        \tjrl NZ, .Lloop
        .Ldone:
        \tcall _fn
        \tjr _start
        _fn:
        \tscc ULT, a
        \tret
        \tend
        """;

    private static final String ROM = "01 02 ff 41 42 00 00 00 ff ff 20 00 04 00 20 00 ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff"
        + " 47 00 6c 00 00 f2 00 00 20 33 d1 01 40 20 f1 00 40 00 07 c5 ec 21 c9 d8 76 03 00 7e f5 ff 1d 44 00 20 68 dc c9 77 0e";

    private static final String[] MAP = {
        "Segment CODE",
        "File t1.asm",
        "    9:00200000    10:00200006    11:0020000C    12:00200010    13:00200013 ",
        "   15:00200020    16:00200025    17:0020002A    18:0020002E    20:00200033 ",
        "   21:00200036    22:00200038    23:0020003B    25:0020003E    26:00200042 ",
        "   28:00200044    29:00200046 ",
        "",
        "Symbols in Segment NOTHING",
        "ARCHITECTURE                          String i386-unknown-win32        -1  0 1",
        "ASL_VERSION                           Int    12A013B                   -1  0 1",
        "CASESENSITIVE                         Int    0                         -1  0 1",
        "CONSTPI                               Float  3.141592653589793239      -1  0 1",
        "FALSE                                 Int    0                         -1  0 1",
        "FLOATMAX                              Float  1.18973149535725E4932     -1  0 1",
        "HAS64                                 Int    1                         -1  0 1",
        "INMAXMODE                             Int    1                         -1  0 1",
        "INSUPMODE                             Int    0                         -1  0 1",
        "INTWIDTH                              Int    40                        -1  0 1",
        "LISTON                                Int    1                         -1  0 1",
        "MACEXP                                Int    7                         -1  0 1",
        "MOMCPU                                Int    93C141                    -1  0 1",
        "MOMCPUNAME                            String 93C141                    -1  0 1",
        "NESTMAX                               Int    100                       -1  0 1",
        "RELAXED                               Int    0                         -1  0 1",
        "START_OF_RAM                          Int    4003                      -1  1 1",
        "T1INC                                 Int    1                         -1  0 0",
        "TRUE                                  Int    1                         -1  0 1",
        "VERSION                               Int    142F                      -1  0 1",
        "_V1                                   Int    4000                      -1  1 0",
        "_V2                                   Int    4001                      -1  1 0",
        "",
        "Symbols in Segment CODE",
        "_DATA                                 Int    200000                    -1  1 0",
        "_FN                                   Int    200044                    -1  1 0",
        "_START                                Int    200020                    -1  1 0",
        "_START.LDONE                          Int    20003E                    -1  1 0",
        "_START.LLOOP                          Int    200033                    -1  1 0",
    };

    private static void program() throws Exception {
        Tlcs900Assembler a = assemble("t1.asm", SOURCE, INC, false);
        String got = HexFormat.ofDelimiter(" ").formatHex(a.rom());
        require(got.equals(ROM), "program image: " + got);
        List<String> lines = new ArrayList<>();
        for (String l : a.mapText().split("\r\n", -1)) {
            if (l.startsWith("DATE ") || l.startsWith("TIME ")) continue;
            lines.add(l);
        }
        if (lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        require(lines.equals(List.of(MAP)), "map text differs:\n" + String.join("\n", lines));
        require(a.mapText().contains("\r\n") && !a.mapText().contains("\n\n"), "map uses CRLF line endings");
        Tlcs900Assembler shortened = assemble("t1.asm", SOURCE, INC, true);
        require(shortened.shortenedJumps() == 2, "two jrl instructions become jr");
        require(shortened.rom().length == a.rom().length - 2, "shortened image is two bytes smaller");

        Tlcs900Assembler cs = Tlcs900Assembler.assemble(writeCase("Abc: nop\n\tld a, 1\n\tjr Abc\n\tend\n"), "cs.asm", true, List.of(dir), false);
        require(cs.mapText().contains("\nAbc ") && cs.mapText().contains("CASESENSITIVE                         Int    1"), "-U keeps symbol case");
        try {
            assemble("bad.asm", "\tcpu\t93C141\n\torg 0200000h\n\tfoo wa\n\tend\n", null, false);
            require(false, "unknown instruction must fail");
        } catch (IllegalStateException e) {
            require(e.getMessage().contains("unknown instruction"), "error text: " + e.getMessage());
        }
        try {
            assemble("range.asm", "\tcpu\t93C141\n\torg 0200000h\n\tld a, 256\n\tend\n", null, false);
            require(false, "range overflow must fail");
        } catch (IllegalStateException e) {
            require(e.getMessage().contains("range overflow"), "error text: " + e.getMessage());
        }
    }

    private static Path writeCase(String body) throws Exception {
        Path p = dir.resolve("cs.asm");
        Files.writeString(p, "\tcpu\t93C141\n\torg 0200000h\n" + body);
        return p;
    }

    public static void main(String[] args) throws Exception {
        dir = Files.createTempDirectory("tlcs900-asm-");
        try {
            encodings();
            shortening();
            longJumps();
            program();
        } finally {
            try (var s = Files.walk(dir)) { s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
        System.out.println("Tlcs900AssemblerTest: PASS (" + checks + " checks)");
    }
}

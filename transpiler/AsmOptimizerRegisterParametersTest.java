import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerRegisterParametersTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }

    private static List<String> fixture(int... sizes) {
        var code = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, AsmPatterns.STACK_POINTER_ABI,
            "_caller:", AsmPatterns.VOID_SCRATCH_ABI));
        for (int p = sizes.length - 1; p >= 0; p--) {
            if (sizes[p] == 4) code.addAll(List.of("\tld xwa, " + (1234567 + p), "\tpush xwa"));
            else code.add("\tpushw " + (sizes[p] == 1 ? 128 + p : 12345 + p));
        }
        int total = Arrays.stream(sizes).map(s -> Math.max(s, 2)).sum();
        code.addAll(List.of("\tcall _probe", "\tadd xsp, " + total,
            "\tld xwa, 0", "\tld xhl, 0", "\tcp wa, 0", "\tret",
            "_probe:", AsmPatterns.VOID_SCRATCH_ABI,
            AsmOptimizerRegisterParameters.STACK_ARGS
                + String.join(",", Arrays.stream(sizes).mapToObj(Integer::toString).toList()), "\tpush xbc"));
        int offset = 8;
        for (int p = 0; p < sizes.length; p++) {
            String reg = sizes[p] == 4 ? "xbc" : sizes[p] == 2 ? "bc" : "c";
            code.add("\tld " + reg + ", (xsp+" + offset + ")");
            code.add("\tld (" + (0x4000 + p * 4) + "), " + reg);
            offset += Math.max(2, sizes[p]);
        }
        code.addAll(List.of("\tpop xbc", "\tret"));
        return code;
    }

    public static void main(String[] args) throws Exception {
        String old = System.getProperty("ngpc.registerParameters");
        Set<String> external = AsmPatterns.EXTERNAL_SYMBOLS.get();
        try {
            AsmPatterns.EXTERNAL_SYMBOLS.set(Set.of());
            System.clearProperty("ngpc.registerParameters");
            var defaultInput = fixture(2);
            var defaultOutput = AsmOptimizerRegisterParameters.run(defaultInput);
            require(defaultOutput.stream().anyMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)),
                "register parameters enabled without a property");
            System.setProperty("ngpc.registerParameters", "true");
            require(AsmOptimizerRegisterParameters.run(defaultInput).equals(defaultOutput), "default matches explicit enablement");
            for (int[] sizes : List.of(new int[]{4, 4}, new int[]{2, 2, 2, 2},
                    new int[]{1, 1, 1, 1, 1, 1, 1, 1}, new int[]{1, 2, 1, 4}, new int[]{1})) {
                var input = fixture(sizes);
                var output = AsmOptimizerRegisterParameters.run(input);
                require(output.stream().anyMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)), "converted " + Arrays.toString(sizes));
                require(!output.contains("\tadd xsp, " + Arrays.stream(sizes).map(s -> Math.max(s, 2)).sum()), "cleanup removed");
                require(AsmOptimizer.runPasses(output, false).equals(output), "finalized module stays safe on reoptimization");
                require(AsmOptimizer.stripExplanatoryComments(output).stream()
                    .anyMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)), "ABI survives stripping");
                assembled(input, output, Arrays.stream(sizes).map(s -> Math.max(s, 2)).sum());
            }
            for (String hazard : List.of("\tld xwa, 0", "\tcall _opaque", "\tlda xhl, xsp+8",
                    "\tld wa, 0", "\tld (xsp+8), bc", "\tunknown", "\tld (04000h), a")) {
                var input = fixture(2, 2); input.add(input.indexOf("\tld bc, (xsp+8)"), hazard);
                if (hazard.matches("\\tld (?:xwa|wa), 0"))
                    input.addAll(input.indexOf("\tld bc, (xsp+8)"),
                        List.of("\tld de, 0", "\tld xwa, 0", "\tld xhl, 0"));
                require(AsmOptimizerRegisterParameters.run(input).equals(input), "callee barrier " + hazard);
            }
            for (String lane : List.of("l", "h", "ql", "qh", "hl", "qhl", "xhl")) {
                int size = lane.equals("xhl") ? 4 : lane.endsWith("hl") ? 2 : 1;
                var alternate = fixture(size);
                String load = "\tld " + (size == 4 ? "xbc" : size == 2 ? "bc" : "c") + ", (xsp+8)";
                var clobbers = new ArrayList<>(List.of("\tld xwa, 0"));
                if (lane.equals("h")) clobbers.add("\tld l, 0");
                if (lane.equals("ql") || lane.equals("qh") || lane.equals("qhl")) clobbers.add("\tld hl, 0");
                if (lane.equals("qh")) clobbers.add("\tld ql, 0");
                alternate.addAll(alternate.indexOf(load), clobbers);
                var alternateOutput = AsmOptimizerRegisterParameters.run(alternate);
                require(alternateOutput.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + lane),
                    "use surviving XHL lane " + lane + " instead of a saved home");
                assembled(alternate, alternateOutput, Math.max(size, 2));
            }
            var mixed = fixture(2, 1);
            String byteLoad = "\tld c, (xsp+10)", byteStore = "\tld (16388), c";
            mixed.remove(byteLoad); mixed.remove(byteStore);
            int wordLoad = mixed.indexOf("\tld bc, (xsp+8)");
            mixed.addAll(wordLoad, List.of(byteLoad, byteStore, "\tld xwa, 0", "\tld hl, 0"));
            mixed.add(mixed.indexOf("\tld (16384), bc"), "\txor c, (xsp+9)");
            var mixedOutput = AsmOptimizerRegisterParameters.run(mixed);
            require(mixedOutput.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + "qhl,h"),
                "consume H before its clobber and keep the word in QHL without a saved home");
            require(mixedOutput.contains("\txor c, qh"), "partial reads follow the selected upper-word layout");
            assembled(mixed, mixedOutput, 4);
            var destination = fixture(1, 1);
            destination.set(destination.indexOf("\tld c, (xsp+8)"), "\tld h, (xsp+8)");
            destination.set(destination.indexOf("\tld (16384), c"), "\tld (16384), h");
            destination.set(destination.indexOf("\tld c, (xsp+10)"), "\tld a, (xsp+10)");
            destination.set(destination.indexOf("\tld (16388), c"), "\tld (16388), a");
            var destinationOutput = AsmOptimizerRegisterParameters.run(destination);
            require(destinationOutput.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + "h,a"),
                "destination-guided combination outside the rotated layouts");
            require(!destinationOutput.contains("\tld h, h") && !destinationOutput.contains("\tld a, a"),
                "direct destination arguments remove their intake loads");
            assembled(destination, destinationOutput, 4, true);
            for (String[] homes : List.of(new String[]{"c", "e"}, new String[]{"bc", "de"},
                    new String[]{"xbc", "xde"})) {
                int size = AsmPatterns.registerBytes(homes[0]).size();
                var direct = fixture(size, size);
                int normalize = direct.indexOf("\tld xwa, 0");
                direct.addAll(normalize, List.of("\tld xbc, 0", "\tld xde, 0"));
                direct.add(direct.indexOf("\tpush xbc") + 1, "\tpush xde");
                direct.add(direct.indexOf("\tpop xbc"), "\tpop xde");
                String originalHome = size == 4 ? "xbc" : size == 2 ? "bc" : "c";
                int firstLoad = direct.indexOf("\tld " + originalHome + ", (xsp+8)");
                int secondLoad = direct.indexOf("\tld " + originalHome + ", (xsp+" + (8 + Math.max(2, size)) + ")");
                direct.set(firstLoad,
                    "\tld " + homes[0] + ", (xsp+12)");
                direct.set(direct.indexOf("\tld (16384), " + originalHome), "\tld (16384), " + homes[0]);
                direct.set(secondLoad,
                    "\tld " + homes[1] + ", (xsp+" + (12 + Math.max(2, size)) + ")");
                direct.set(direct.indexOf("\tld (16388), " + originalHome), "\tld (16388), " + homes[1]);
                var directOutput = AsmOptimizerRegisterParameters.run(direct);
                require(directOutput.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + String.join(",", homes)),
                    "pass directly into dead-at-call destination lanes " + Arrays.toString(homes));
                assembled(direct, directOutput, 2 * Math.max(size, 2), true);
                var live = new ArrayList<>(direct);
                live.remove("\tld xbc, 0"); live.remove("\tld xde, 0");
                var liveOutput = AsmOptimizerRegisterParameters.run(live);
                require(!liveOutput.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + String.join(",", homes)),
                    "callee saves cannot preserve pre-call incoming-register values");
                assembled(live, liveOutput, liveOutput.equals(live) ? 0 : 2 * Math.max(size, 2));
                var earlyRead = new ArrayList<>(direct);
                earlyRead.add(earlyRead.indexOf("\tpush xbc"), "\tld (16400), " + homes[0]);
                var earlyOutput = AsmOptimizerRegisterParameters.run(earlyRead);
                require(!earlyOutput.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + String.join(",", homes)),
                    "original register reads before argument intake forbid that destination");
                assembled(earlyRead, earlyOutput, earlyOutput.equals(earlyRead) ? 0 : 2 * Math.max(size, 2));
                if (size == 1) {
                    var upperLive = new ArrayList<>(direct);
                    upperLive.set(upperLive.indexOf("\tld xbc, 0"), "\tld c, 0");
                    upperLive.set(upperLive.indexOf("\tld xde, 0"), "\tld e, 0");
                    upperLive.addAll(upperLive.indexOf("\tld c, 0"),
                        List.of("\tld wa, qbc", "\tld (16400), wa", "\tld wa, qde", "\tld (16402), wa"));
                    var upperLiveOutput = AsmOptimizerRegisterParameters.run(upperLive);
                    require(upperLiveOutput.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + "c,e"),
                        "live upper words do not forbid disjoint low-byte arguments");
                    assembled(upperLive, upperLiveOutput, 4);
                }
                if (size == 2) {
                    var conditionalLive = new ArrayList<>(direct);
                    conditionalLive.addAll(conditionalLive.indexOf("\tld xbc, 0"),
                        List.of("\tld wa, (04200h)", "\tcp wa, 0", "\tjr Z, .Lskip", "\tld (16400), bc", ".Lskip:"));
                    var conditionalOutput = AsmOptimizerRegisterParameters.run(conditionalLive);
                    require(conditionalOutput.stream().filter(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS))
                        .noneMatch(l -> AsmPatterns.operandBytes(l.substring(AsmOptimizerRegisterParameters.REGISTER_ARGS.length()))
                            .containsAll(AsmPatterns.registerBytes("bc"))), "all caller paths must discard the old BC");
                    assembled(conditionalLive, conditionalOutput, 4);
                    var restoredRead = new ArrayList<>(direct);
                    restoredRead.add(restoredRead.lastIndexOf("\tret"), "\tld (16400), bc");
                    var restoredOutput = AsmOptimizerRegisterParameters.run(restoredRead);
                    require(restoredOutput.stream().filter(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS))
                        .noneMatch(l -> AsmPatterns.operandBytes(l.substring(AsmOptimizerRegisterParameters.REGISTER_ARGS.length()))
                            .containsAll(AsmPatterns.registerBytes("bc"))), "a callee read after restoration still needs original BC");
                    assembled(restoredRead, restoredOutput, 4);
                    var otherCaller = new ArrayList<>(direct);
                    otherCaller.addAll(otherCaller.indexOf("_probe:"), List.of("_other:", AsmPatterns.VOID_SCRATCH_ABI,
                        "\tpushw 12346", "\tpushw 12345", "\tcall _probe", "\tinc 4, xsp",
                        "\tld (16400), bc", "\tld xwa, 0", "\tld xhl, 0", "\tcp wa, 0", "\tret"));
                    var otherOutput = AsmOptimizerRegisterParameters.run(otherCaller);
                    require(otherOutput.stream().filter(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS))
                        .noneMatch(l -> AsmPatterns.operandBytes(l.substring(AsmOptimizerRegisterParameters.REGISTER_ARGS.length()))
                            .containsAll(AsmPatterns.registerBytes("bc"))), "one live direct caller rejects BC for the whole function");
                    assembled(otherCaller, otherOutput, 4);
                }
            }
            for (String harmless : List.of("\tld wa, (xsp+8)", ".Lentry:")) {
                var valid = fixture(2, 2); valid.add(valid.indexOf("\tld bc, (xsp+8)"), harmless);
                require(AsmOptimizerRegisterParameters.run(valid).stream()
                    .anyMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)), "CFG intake " + harmless);
            }
            for (String reference : List.of("\tlda xhl, _probe", "\tjp _probe", "\tdd _probe")) {
                var input = fixture(2, 2); input.add(reference);
                require(AsmOptimizerRegisterParameters.run(input).equals(input), "non-call reference");
            }
            var partial = fixture(2); partial.add(0, AsmPatterns.PARTIAL_MODULE_MARKER);
            require(AsmOptimizerRegisterParameters.run(partial).equals(partial), "partial module");
            AsmPatterns.EXTERNAL_SYMBOLS.set(Set.of("_probe"));
            var input = fixture(2);
            require(AsmOptimizerRegisterParameters.run(input).equals(input), "external address reference");
            AsmPatterns.EXTERNAL_SYMBOLS.set(null);
            require(AsmOptimizerRegisterParameters.run(input).equals(input), "unknown includes");
            AsmPatterns.EXTERNAL_SYMBOLS.set(Set.of());
            require(AsmOptimizerRegisterParameters.run(fixture(4, 4, 1)).equals(fixture(4, 4, 1)), "over eight payload bytes");
            var clobbered = fixture(2, 2);
            clobbered.set(clobbered.indexOf("\tpushw 12346"), "\tpush wa");
            clobbered.set(clobbered.indexOf("\tpushw 12345"), "\tpush qwa");
            var reordered = AsmOptimizerRegisterParameters.run(clobbered);
            require(reordered.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + "qwa,hl"),
                "retry caller proof with a layout that avoids the parallel move: "
                    + reordered.stream().filter(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)).toList());
            assembled(clobbered, reordered, 4);
            var reused = fixture(2, 2);
            reused.set(reused.indexOf("\tpushw 12346"), "\tpush qwa");
            reused.set(reused.indexOf("\tpushw 12345"), "\tpush qwa");
            var reusedOutput = AsmOptimizerRegisterParameters.run(reused);
            require(reusedOutput.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + "wa,qwa"),
                "an identity upper-word argument leaves its value available to another argument");
            require(!reusedOutput.contains("\tld qwa, wa"), "identity arguments need no adapter");
            assembled(reused, reusedOutput, 4);
            var zeroDependency = fixture(1);
            int argument = zeroDependency.indexOf("\tpushw 128");
            zeroDependency.set(argument, "\tpush wa");
            zeroDependency.addAll(argument, List.of("\tld wa, 0", "\tld a, w"));
            require(AsmOptimizerRegisterParameters.run(zeroDependency).equals(zeroDependency),
                "a removed zero-extension setup cannot define the argument source");
            var flags = fixture(2);
            flags.set(flags.indexOf("\tld xwa, 0"), "\tadc wa, 0");
            require(AsmOptimizerRegisterParameters.run(flags).equals(flags), "cleanup flags live");
            var padded = fixture(1);
            padded.set(padded.indexOf("\tpushw 128"), "\tpushw 65408");
            var paddedOutput = AsmOptimizerRegisterParameters.run(padded);
            require(paddedOutput.contains("\tld a, 128"), "ignore byte argument padding");
            assembled(padded, paddedOutput, 2);
            var compact = fixture(1, 1, 1, 1, 1, 1, 1, 1);
            compact.set(compact.indexOf("\tadd xsp, 16"), "\tlda xsp, xsp+16");
            var compactOutput = AsmOptimizerRegisterParameters.run(compact);
            require(!compactOutput.contains("\tlda xsp, xsp+16"), "compact cleanup removed");
            assembled(compact, compactOutput, 16);
            var noncanonical = new ArrayList<>(compact);
            noncanonical.add(noncanonical.indexOf("\tpushw 135"), "\tld xsp, 0ff006b00h");
            require(AsmOptimizerRegisterParameters.run(noncanonical).equals(noncanonical), "LDA truncation cannot be discarded");
            var narrow = fixture(1, 1);
            narrow.replaceAll(l -> l.replace("ld c,", "ld a,").replace(", c", ", a"));
            var narrowOutput = AsmOptimizerRegisterParameters.run(narrow);
            require(narrowOutput.contains("\tld a, w"), "byte write preserves another incoming lane");
            assembled(narrow, narrowOutput, 4);
            var wide = new ArrayList<>(narrow);
            wide.add(wide.indexOf("\tld a, (xsp+10)"), "\tld wa, 0");
            wide.add(wide.indexOf("\tld wa, 0"), "\tld de, 0");
            var wideOutput = AsmOptimizerRegisterParameters.run(wide);
            require(wideOutput.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + "a,qa"),
                "direct first intake and keep the unread byte outside a clobbered word: "
                    + wideOutput.stream().filter(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)).toList());
            assembled(wide, wideOutput, 4);
            wide.addAll(wide.indexOf("\tld a, (xsp+10)"), List.of("\tld xwa, 0", "\tld xhl, 0"));
            require(AsmOptimizerRegisterParameters.run(wide).equals(wide), "all unread lanes are clobbered");
            var returned = fixture(2, 2);
            returned.set(returned.lastIndexOf(AsmPatterns.VOID_SCRATCH_ABI), AsmPatterns.WORD_RETURN_ABI);
            returned.add(returned.indexOf("\tpop xbc"), "\tld hl, bc");
            returned.add(returned.indexOf("\tld xwa, 0"), "\tld (0401eh), hl");
            var returnedOutput = AsmOptimizerRegisterParameters.run(returned);
            require(returnedOutput.stream().anyMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)), "word-return callee converted");
            assembled(returned, returnedOutput, 4);
            var stackSource = fixture(2, 2);
            stackSource.set(stackSource.indexOf("\tpushw 12345"), "\tld wa, (xsp+6)");
            stackSource.add(stackSource.indexOf("\tcall _probe"), "\tpush wa");
            var stackOutput = AsmOptimizerRegisterParameters.run(stackSource);
            require(stackOutput.contains("\tld wa, (xsp+4)"), "caller source rebased past removed push");
            var multiple = fixture(2);
            multiple.addAll(multiple.indexOf("\tld xwa, 0"), List.of("\tcall _probe", "\tinc 2, xsp"));
            require(AsmOptimizerRegisterParameters.run(multiple).equals(multiple), "all call sites must be safe");
            var upperMemory = fixture(2);
            upperMemory.set(upperMemory.indexOf("\tpushw 12345"), "\tld wa, (_DATA)");
            upperMemory.add(upperMemory.indexOf("\tcall _probe"), "\tpush wa");
            require(AsmOptimizerRegisterParameters.run(upperMemory).contains("\tld wa, (_DATA)"), "symbol case preserved");
            String ir = """
                define void @caller() {
                entry:
                  call void @probe(i8 7, i16 258, i8 9, i32 1234567)
                  ret void
                }
                define void @probe(i8 %a, i16 %b, i8 %c, i32 %d) {
                entry:
                  store volatile i8 %a, ptr inttoptr (i32 16384 to ptr)
                  store volatile i16 %b, ptr inttoptr (i32 16388 to ptr)
                  store volatile i8 %c, ptr inttoptr (i32 16392 to ptr)
                  store volatile i32 %d, ptr inttoptr (i32 16396 to ptr)
                  ret void
                }
                """;
            var translated = new Ir2Tlcs900.Translator(ir, "register_parameters").translate().lines().toList();
            require(translated.contains(AsmOptimizerRegisterParameters.STACK_ARGS + "1,2,1,4"), "typed metadata from LLVM");
            System.clearProperty("ngpc.registerParameters");
            require(new Ir2Tlcs900.Translator(ir, "register_parameters").translate().lines()
                .anyMatch(l -> l.equals(AsmOptimizerRegisterParameters.STACK_ARGS + "1,2,1,4")), "translator emits metadata by default");
            System.setProperty("ngpc.registerParameters", "true");
            var pipeline = AsmOptimizer.runPasses(fixture(1, 2, 1, 4), false,
                Set.of("passRegisterParameters", "shortenLocalCalls", "relaxLocalTransfers"));
            require(pipeline.stream().anyMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)), "pass dispatched in optimizer pipeline");
            assembled(fixture(1, 2, 1, 4), pipeline, 10);
            var fenced = fixture(2);
            fenced.add(0, "; experimental-loop-register-allocation");
            fenced.add(fenced.indexOf("_probe:"), AsmOptimizer.PROTECTED_BEGIN + "probe");
            fenced.add(AsmOptimizer.PROTECTED_END + "probe");
            require(AsmOptimizerRegisterParameters.run(fenced).equals(fenced), "fenced callee");
            for (int priority : new int[]{0, 1, 127, 128, 255}) {
                var entry = entryByteFixture(priority);
                var entryOutput = AsmOptimizerRegisterParameters.run(entry);
                require(entryOutput.contains("\tld w, 0") && !entryOutput.contains("\tld a, (xsp+4)"),
                    "preserve incoming A across zero extension");
                require(entryOutput.contains("\tjp _leaf"), "verified no-argument tail call retained");
                assembled(entry, entryOutput, 2, true);
            }
            for (String hazard : List.of("\tld a, (xsp+4)", "\tld (xsp+4), a", "\tlda xhl, xsp+4",
                    "\tpush wa", "\tcall _opaque", "\tjp xhl", "\tjr .Lforeign")) {
                var entry = entryByteFixture(128); entry.add(entry.indexOf("\tcp l, a"), hazard);
                require(AsmOptimizerRegisterParameters.run(entry).equals(entry), "entry-intake barrier " + hazard);
            }
            for (String reference : List.of("\tjp .Lallocate", "\tjp _probe.Lallocate", "\tlda xhl, .Lallocate")) {
                var entry = entryByteFixture(128); entry.add(entry.indexOf("_probe:"), reference);
                require(AsmOptimizerRegisterParameters.run(entry).equals(entry), "external body entry");
            }
            var stackTail = entryByteFixture(128);
            stackTail.add(stackTail.indexOf("\tld l, 42"), "\tld a, (xsp+6)");
            require(AsmOptimizerRegisterParameters.run(stackTail).equals(stackTail), "tail target depends on removed stack argument");
            var opaqueTail = entryByteFixture(128);
            opaqueTail.set(opaqueTail.indexOf("\tjp _leaf"), "\tjp _unknown");
            require(AsmOptimizerRegisterParameters.run(opaqueTail).equals(opaqueTail), "unknown tail target");
            var fallthrough = entryByteFixture(128);
            fallthrough.add(fallthrough.indexOf("\tcp l, a"), "\tjr .Lend");
            fallthrough.add(fallthrough.indexOf("_leaf:"), ".Lend:");
            require(AsmOptimizerRegisterParameters.run(fallthrough).equals(fallthrough), "body label cannot fall through into another function");
            var sprite = spriteFixture();
            var spriteOutput = AsmOptimizerRegisterParameters.run(sprite);
            require(spriteOutput.contains("\tpush xbc") && spriteOutput.contains("\tpop xbc"), "preserve a free home for three byte parameters");
            require(spriteOutput.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS + "a,l,h")
                && spriteOutput.contains("\tld c, a") && spriteOutput.contains("\tld b, l")
                && spriteOutput.contains("\tld qc, h"), "choose fewer capture moves with the same saved stack: "
                    + spriteOutput.subList(spriteOutput.indexOf("_probe:"), spriteOutput.size()));
            assembled(sprite, spriteOutput, 2);
            var bankedSprite = spriteFixture();
            for (int p = 0; p < 3; p++)
                bankedSprite.set(bankedSprite.indexOf("\tld a, (0410" + p + "h)"), "\tld a, ra" + (p + 1));
            var bankedOutput = AsmOptimizerRegisterParameters.run(bankedSprite);
            require(bankedOutput.contains("\tld h, ra1"), "banked byte arguments can use a direct current-register destination: "
                + bankedOutput.subList(0, bankedOutput.indexOf("_probe:")));
            assembled(bankedSprite, bankedOutput, 2);
            var interleavedSprite = interleavedSpriteFixture();
            var interleavedOutput = AsmOptimizerRegisterParameters.run(interleavedSprite);
            require(interleavedOutput.contains("\tld xhl, (xsp+0)"), "rebase an intervening pointer load");
            require(interleavedOutput.contains("\tand a, 3"), "preserve the byte computation");
            assembled(interleavedSprite, interleavedOutput, 2);
            var overwrittenLane = interleavedSpriteFixture();
            overwrittenLane.set(overwrittenLane.indexOf("\tld xhl, (xsp+4)"), "\tld xwa, (xsp+4)");
            require(AsmOptimizerRegisterParameters.run(overwrittenLane).equals(overwrittenLane),
                "intervening instructions cannot overwrite a packed argument");
            var dependentPreparation = interleavedSpriteFixture();
            dependentPreparation.set(dependentPreparation.indexOf("\tld xhl, (xsp+4)"), "\tld xhl, xwa");
            require(AsmOptimizerRegisterParameters.run(dependentPreparation).equals(dependentPreparation),
                "intervening instructions cannot read a changed scratch value");
            var temporaryStack = spriteFixture();
            temporaryStack.addAll(temporaryStack.indexOf("\tpush wa") + 1, List.of("\tpush bc", "\tpop bc"));
            require(AsmOptimizerRegisterParameters.run(temporaryStack).equals(temporaryStack),
                "intervening stack operations cannot be mistaken for argument pushes");
            var preservedExtension = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, AsmPatterns.STACK_POINTER_ABI,
                "_caller:", AsmPatterns.VOID_SCRATCH_ABI, "\tld a, (04102h)",
                "\tpushw 0", "\tpushw 0", "\textz wa", "\tpush wa", "\tcall _probe", "\tinc 6, xsp",
                "\tld xwa, 0", "\tld xhl, 0", "\tcp wa, 0", "\tret"));
            preservedExtension.addAll(sprite.subList(sprite.indexOf("_probe:"), sprite.size()));
            var extensionOutput = AsmOptimizerRegisterParameters.run(preservedExtension);
            require(!extensionOutput.contains("\textz wa"), "remove padding-only extension without losing A");
            assembled(preservedExtension, extensionOutput, 2);
            for (String cleanup : List.of("\tlda xsp, xsp+14", "\tadd xsp, 14")) {
                var merged = spriteFixture();
                merged.add(merged.indexOf(AsmPatterns.VOID_SCRATCH_ABI) + 1, "\tadd xsp, -8");
                merged.set(merged.indexOf("\tinc 6, xsp"), cleanup);
                var mergedOutput = AsmOptimizerRegisterParameters.run(merged);
                require(mergedOutput.contains(cleanup.replace("14", "8")), "retain merged caller-frame cleanup");
                assembled(merged, mergedOutput, 2);
            }
            var position = positionFixture();
            var positionOutput = AsmOptimizerRegisterParameters.run(position);
            require(positionOutput.contains("\tor b, l"), "read low byte of the word Y argument");
            require(positionOutput.contains("\tld qwa, wa"), "memory-to-upper-word packing uses a safe temporary");
            assembled(position, positionOutput, 6);
            var upperStack = positionFixture();
            upperStack.replaceAll(l -> l.replace("(xsp", "(XSP"));
            var upperOutput = AsmOptimizerRegisterParameters.run(upperStack);
            require(upperOutput.stream().anyMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)),
                "stack spelling is independent of symbol case");
            assembled(upperStack, upperOutput, 6);
            for (int number : new int[]{0, 7, 8, 63, 64, 255}) {
                var free = freeFixture(number);
                var freeOutput = AsmOptimizerRegisterParameters.run(free);
                require(freeOutput.contains("\tpush c") && freeOutput.contains("\tpop c"), "single-byte stable home on every return path");
                require(freeOutput.contains("\tld a, c"), "repeated reads use the captured argument");
                assembled(free, freeOutput, 0, true);
            }
            var byteSave = fixture(1);
            byteSave.replaceAll(l -> l.replace("push xbc", "push c").replace("pop xbc", "pop c")
                .replace("(xsp+8)", "(xsp+6)"));
            var byteSaveOutput = AsmOptimizerRegisterParameters.run(byteSave);
            require(byteSaveOutput.contains("\tld c, a"), "byte register saves use word stack slots");
            assembled(byteSave, byteSaveOutput, 2);
            var padding = positionFixture();
            padding.set(padding.indexOf("\tor b, (xsp+14)"), "\tld bc, (xsp+15)");
            require(AsmOptimizerRegisterParameters.run(padding).equals(padding), "parameter read cannot cross the end of a word");
            var foreign = positionFixture();
            foreign.add(foreign.indexOf("_probe:"), "\tjp _probe.Ldone");
            require(AsmOptimizerRegisterParameters.run(foreign).equals(foreign), "CFG body cannot have a qualified external entry");
            System.setProperty("ngpc.registerParameters", "false");
            require(AsmOptimizerRegisterParameters.run(input).equals(input), "explicit opt-out gate");
            require(new Ir2Tlcs900.Translator(ir, "register_parameters").translate().lines()
                .noneMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.STACK_ARGS)), "translator omits metadata on explicit opt-out");
        } finally {
            if (old == null) System.clearProperty("ngpc.registerParameters");
            else System.setProperty("ngpc.registerParameters", old);
            AsmPatterns.EXTERNAL_SYMBOLS.set(external);
        }
        System.out.println("AsmOptimizerRegisterParametersTest: PASS (" + checks + " checks)");
    }

    private static List<String> entryByteFixture(int priority) {
        return new ArrayList<>(List.of("_rest equ 04100h", "_count equ 04200h",
            AsmPatterns.BANK_ZERO_ABI, AsmPatterns.STACK_POINTER_ABI, "_caller:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpushw " + priority, "\tcall _probe", "\tinc 2, xsp", "\tld (0401eh), l",
            "\tld xwa, 0", "\tld xhl, 0", "\tcp wa, 0", "\tret",
            "_probe:", AsmPatterns.BYTE_RETURN_ABI, AsmOptimizerRegisterParameters.STACK_ARGS + "1",
            "\tld wa, 0", "\tld a, (xsp+4)", "\tlda xhl, _rest", "\tld a, (xhl+wa)",
            "\tld l, (_count)", "\tcp l, a", "\tjr UGT, .Lallocate", "\tld l, 255", "\tret",
            ".Lallocate:", "\tjp _leaf", "_leaf:", AsmPatterns.BYTE_RETURN_ABI,
            "\tpush bc", "\tld l, 42", "\tpop bc", "\tret"));
    }

    private static List<String> spriteFixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, AsmPatterns.STACK_POINTER_ABI,
            "_caller:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tld wa, 0", "\tld a, (04100h)", "\tpush wa",
            "\tld wa, 0", "\tld a, (04101h)", "\tpush wa",
            "\tld wa, 0", "\tld a, (04102h)", "\tpush wa",
            "\tcall _probe", "\tinc 6, xsp", "\tld xwa, 0", "\tld xhl, 0", "\tcp wa, 0", "\tret",
            "_probe:", AsmPatterns.VOID_SCRATCH_ABI, AsmOptimizerRegisterParameters.STACK_ARGS + "1,1,1",
            "\tld xwa, 0", "\tld a, (xsp+4)", "\tsla 2, xwa", "\tld xhl, 04001h", "\tadd xhl, xwa",
            "\tld a, (xhl+0)", "\tld w, 39", "\tand w, a", "\tld a, (xsp+8)",
            "\tor a, (xsp+6)", "\tor a, w", "\tld (xhl+0), a", "\tret"));
    }

    private static List<String> positionFixture() {
        return new ArrayList<>(List.of("_shadow equ 04400h", AsmPatterns.BANK_ZERO_ABI, AsmPatterns.STACK_POINTER_ABI,
            "_caller:", AsmPatterns.VOID_SCRATCH_ABI, "\tadd xsp, -6",
            "\tld wa, (04100h)", "\tld (xsp+0), wa", "\tld wa, (04102h)", "\tld (xsp+2), wa",
            "\tldw (xsp+4), 3", "\tpushw (xsp+0)", "\tpushw (xsp+4)", "\tpushw (xsp+8)",
            "\tcall _probe", "\tinc 6, xsp", "\tinc 6, xsp", "\tld xwa, 0", "\tld xhl, 0", "\tcp wa, 0", "\tret",
            "_probe:", AsmPatterns.VOID_SCRATCH_ABI, AsmOptimizerRegisterParameters.STACK_ARGS + "2,2,2",
            "\tpush bc", "\tpush xde", "\tld bc, (xsp+12)", "\tor b, (xsp+14)", "\tld wa, (xsp+10)",
            "\textz xwa", "\tld xde, xwa", "\tadd xwa, xwa", "\tlda xhl, _shadow", "\tadd xhl, xwa",
            "\tld wa, (xhl+0)", "\tcp wa, bc", "\tjr Z, .Ldone", "\tld (xhl+0), bc",
            "\tld xwa, xde", "\tsla 2, xwa", "\tld xhl, 04602h", "\tadd xhl, xwa",
            "\tld (xhl+0), bc", ".Ldone:", "\tpop xde", "\tpop bc", "\tret"));
    }

    private static List<String> interleavedSpriteFixture() {
        var code = spriteFixture();
        int start = code.indexOf(AsmPatterns.VOID_SCRATCH_ABI) + 1;
        code.addAll(start, List.of("\tadd xsp, -6", "\tld xhl, 04102h", "\tld (xsp+0), xhl"));
        int firstPush = code.indexOf("\tpush wa");
        code.addAll(firstPush, List.of("\tand a, 3", "\textz wa", "\tld (xsp+4), a"));
        int number = code.indexOf("\tld a, (04102h)");
        code.set(number, "\tld a, (xhl+0)");
        code.add(number - 1, "\tld xhl, (xsp+4)");
        code.add(code.indexOf("\tinc 6, xsp") + 1, "\tinc 6, xsp");
        return code;
    }

    private static List<String> freeFixture(int number) {
        return new ArrayList<>(List.of("_free equ 04400h", "_pool equ 04500h", "_count equ 04600h",
            AsmPatterns.BANK_ZERO_ABI, AsmPatterns.STACK_POINTER_ABI, "_caller:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tld wa, 0", "\tld a, " + number, "\textz wa", "\tpush wa", "\tcall _probe", "\tinc 2, xsp",
            "\tld xwa, 0", "\tld xhl, 0", "\tcp wa, 0", "\tret",
            "_probe:", AsmPatterns.VOID_SCRATCH_ABI, AsmOptimizerRegisterParameters.STACK_ARGS + "1",
            "\tld a, (xsp+4)", "\tadd a, 192", "\tcp a, 200", "\tjr C, .Ldone",
            "\tld xwa, 0", "\tld a, (xsp+4)", "\tlda xhl, _free", "\tadd xhl, xwa",
            "\tld a, (xhl+0)", "\tor a, a", "\tjr NZ, .Ldone", "\tldb (xhl+0), 1",
            "\tld a, (_count)", "\tld w, a", "\tcp a, 56", "\tjr NC, .Ldone",
            "\tinc 1, a", "\tld (_count), a", "\tld a, w", "\textz wa", "\tlda xhl, _pool",
            "\tadd xhl, xwa", "\tld a, (xsp+4)", "\tld (xhl+0), a", ".Ldone:", "\tret"));
    }

    private static void assembled(List<String> input, List<String> output, int savedBytes) throws Exception {
        assembled(input, output, savedBytes, false);
    }

    private static void assembled(List<String> input, List<String> output, int savedBytes, boolean faster) throws Exception {
        Path dir = Files.createTempDirectory("register-parameters-");
        try {
            byte[][] binaries = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : output); code.add("\tend");
                Files.write(dir.resolve("p" + v + ".asm"), code);
                Tlcs900Assembler.assembleBin(dir, "p" + v);
                binaries[v] = Files.readAllBytes(dir.resolve("p" + v + ".bin"));
            }
            long minimumSaving = Long.MAX_VALUE;
            for (int seed = 0; seed < 32; seed++) {
                Result before = execute(binaries[0], seed), after = execute(binaries[1], seed);
                require(before.state().equals(after.state()), "registers, flags and output memory");
                require(before.minimumSP() + savedBytes == after.minimumSP(), "exact stack saving: " + savedBytes
                    + ", before=" + before.minimumSP() + ", after=" + after.minimumSP() + ", seed=" + seed);
                if (faster) {
                    require(after.cycles() < before.cycles(), "register-argument conversion saves cycles on every tested path");
                    minimumSaving = Math.min(minimumSaving, before.cycles() - after.cycles());
                }
            }
            if (faster) System.out.println("Register-argument fixture: at least " + minimumSaving + " modeled cycles saved per call");
        } finally {
            try (var files = Files.list(dir)) {
                for (Path file : files.toList()) Files.delete(file);
            }
            Files.delete(dir);
        }
    }

    private record Result(List<Integer> state, int minimumSP, long cycles) {}
    private static Result execute(byte[] binary, int seed) {
        var memory = new Memory(binary); var r = new Registers(); var random = new Random(seed);
        r.setSR(0x800 | (seed & 255));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXIX(random.nextInt()); r.setXIY(random.nextInt()); r.setXIZ(random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        for (int i = 0x4000; i < 0x4700; i++) memory.writeByte(i, random.nextInt(256));
        memory.writeByte(0x4200, seed * 8);
        for (int i = 0; i < 64; i++) memory.writeByte(0x4400 + i, seed & 1);
        int xy = memory.readWord(0x4102) | ((memory.readWord(0x4100) & 255) << 8);
        memory.writeWord(0x4406, (seed & 1) == 0 ? xy : xy ^ 65535);
        memory.writeByte(0x4600, seed * 2);
        var cpu = new Cpu(memory, r);
        int minimum = r.getXSP();
        for (int i = 0; i < 200; i++) {
            if (r.getPC() == 0x123456) {
                var state = new ArrayList<Integer>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR()));
                for (int at = 0x4000; at < 0x4700; at++) state.add(memory.readByte(at));
                return new Result(state, minimum, cpu.getCycles());
            }
            cpu.step(); minimum = Math.min(minimum, r.getXSP());
        }
        throw new AssertionError("did not return");
    }
}

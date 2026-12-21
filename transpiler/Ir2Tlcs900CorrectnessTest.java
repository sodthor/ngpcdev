import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import sim.Cpu;
import sim.Memory;
import sim.Registers;

public final class Ir2Tlcs900CorrectnessTest {
    private static final int ROM_BASE = 0x200000;
    private static final int STACK_BASE = 0x6B00;
    private static final int DATA_BASE = 0x4000;
    private static final byte[] SEED = new byte[128];
    private static final Path TOOLCHAIN = Path.of("../../as/bin").toAbsolutePath().normalize();
    private record Fixture(String name, int bits, int expected, byte[] expectedMemory) {}
    private static final List<Fixture> fixtures = new ArrayList<>();
    private static Path output;
    private static int executions;

    private static void command(String... args) throws Exception {
        Path log = output.resolve("command.log");
        Process process = new ProcessBuilder(args).directory(output.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        // Wine service processes can inherit a pipe and keep it open after the assembler exits.
        if (process.waitFor() != 0)
            throw new AssertionError(String.join(" ", args) + "\n" + Files.readString(log));
    }

    private static void check(String name, String body, int bits, int expected,
                              byte[] expectedMemory) throws Exception {
        String ir = "define i" + bits + " @probe() {\nentry:\n" + body + "\n}\n"
                + "declare void @llvm.memmove.p0.p0.i32(ptr, ptr, i32, i1 immarg)\n"
                + "declare void @llvm.memcpy.p0.p0.i32(ptr, ptr, i32, i1 immarg)\n"
                + "declare void @llvm.memset.p0.i32(ptr, i8, i32, i1 immarg)\n";
            checkModule(name, ir, bits, expected, expectedMemory);
            }

            private static void checkModule(String name, String ir, int bits, int expected,
                            byte[] expectedMemory) throws Exception {
        verifyModule(name, ir);
        String assembly = new Ir2Tlcs900.Translator(ir, "probe").translate()
                .replaceAll("(?m)^\\s*include\\s+.*$", "")
                .replace("; ---- code ----", "\torg 0200000h\n; ---- code ----");
        Files.writeString(output.resolve(name + ".asm"), assembly);
        fixtures.add(new Fixture(name, bits, expected, expectedMemory));
        Files.write(output.resolve(name + "_opt.asm"),
                AsmOptimizer.runPasses(assembly.lines().toList(), false));
        fixtures.add(new Fixture(name + "_opt", bits, expected, expectedMemory));
    }

    private static void verifyModule(String name, String ir) throws Exception {
        Files.writeString(output.resolve(name + ".ll"), ir);
        command(System.getenv().getOrDefault("CLANG", "clang-22"), "-x", "ir", "-S",
                "-emit-llvm", name + ".ll", "-o", name + ".verified.ll");
    }

    private static String checkAllocated(String name, String body, byte[] expectedMemory) throws Exception {
        return checkAllocated(name, body, expectedMemory, true);
    }

    /**
     * Allocate a module that also declares a global, so the region can index a
     * {@code getelementptr ..., ptr @sym, ...} off a global base (lowered with
     * {@code lda <reg>, _sym}). Executes the allocated + optimized forms like
     * {@link #checkAllocated}; the global's `db` data is relocated above the code
     * (which must sit at ROM_BASE for the executor) so the sim reads it by label.
     * The preamble is prepended verbatim before {@code @probe}.
     */
    private static void checkAllocatedWithGlobals(String name, String preamble,
            String body, byte[] expectedMemory) throws Exception {
        String ir = preamble + "\ndefine i32 @probe() {\n" + body + "\n}\n";
        verifyModule(name, ir);
        var translator = new Ir2Tlcs900.Translator(ir, "probe");
        translator.experimentalRegisterFunctions.add("probe");
        // The executor starts PC at ROM_BASE (0x200000), so the CODE must live there.
        // The inline `; ---- ROM constants ----` section defaults to the same org,
        // which would overlap. Relocate the global data ABOVE the code: strip the
        // ROM-constants block, place the code at ROM_BASE, then re-append the data
        // under a higher org. `_blob`/`_wblob` are label-referenced (lda), so the
        // assembler resolves them wherever placed.
        List<String> raw = translator.translate()
            .replaceAll("(?m)^\\s*include\\s+.*$", "").lines().collect(java.util.stream.Collectors.toList());
        List<String> dataLines = new ArrayList<>();
        List<String> head = new ArrayList<>();
        int ci = raw.indexOf("; ---- ROM constants ----");
        int cj = raw.indexOf("; ---- code ----");
        require(cj >= 0, name + ": no code marker");
        if (ci >= 0) {
            // Everything between the ROM-constants marker and the code marker is data
            // (its own `org` line included); drop the data's org, keep the `db` lines.
            for (int k = ci + 1; k < cj; k++) {
                String ln = raw.get(k);
                if (ln.strip().startsWith("org")) continue;
                if (!ln.strip().isEmpty()) dataLines.add(ln);
            }
            for (int k = 0; k < ci; k++) head.add(raw.get(k));
        } else {
            for (int k = 0; k < cj; k++) head.add(raw.get(k));
        }
        List<String> rebuilt = new ArrayList<>(head);
        rebuilt.add("\torg 0200000h");
        for (int k = cj; k < raw.size(); k++) {
            String ln = raw.get(k);
            if (ln.strip().equals("end")) {
                if (!dataLines.isEmpty()) {
                    rebuilt.add("\torg 0201000h");
                    rebuilt.addAll(dataLines);
                }
                rebuilt.add(ln);
            } else {
                rebuilt.add(ln);
            }
        }
        String assembly = String.join("\n", rebuilt) + "\n";
        require(assembly.contains("experimental loop frame"), name + ": gate not applied");
        require(assembly.contains("lda "), name + ": expected an lda for the global-base GEP");
        Files.writeString(output.resolve(name + "_alloc.asm"), assembly);
        fixtures.add(new Fixture(name + "_alloc", 32, 17, expectedMemory));
        List<String> optimized = AsmOptimizer.runPasses(assembly.lines().toList(), false);
        require(protectedCode(optimized).equals(
                    protectedCodeOptimizedInIsolation(assembly.lines().toList())),
            name + ": protected optimization not fence-local");
        Files.write(output.resolve(name + "_alloc_opt.asm"), optimized);
        fixtures.add(new Fixture(name + "_alloc_opt", 32, 17, expectedMemory));
    }

    private static String checkAllocated(String name, String body, byte[] expectedMemory,
                                         boolean compareLegacy) throws Exception {
        String ir = "define i32 @probe() {\n" + body + "\n}\n";
        if (compareLegacy) checkModule(name, ir, 32, 17, expectedMemory);
        else verifyModule(name, ir);
        var translator = new Ir2Tlcs900.Translator(ir, "probe");
        translator.experimentalRegisterFunctions.add("probe");
        String assembly = translator.translate()
            .replaceAll("(?m)^\\s*include\\s+.*$", "")
            .replace("; ---- code ----", "\torg 0200000h\n; ---- code ----");
        require(assembly.contains("experimental loop frame"), name + ": gate not applied");
        Files.writeString(output.resolve(name + "_alloc.asm"), assembly);
        fixtures.add(new Fixture(name + "_alloc", 32, 17, expectedMemory));
        List<String> optimized = AsmOptimizer.runPasses(assembly.lines().toList(), false);
        require(protectedCode(optimized).equals(
                    protectedCodeOptimizedInIsolation(assembly.lines().toList())),
            name + ": protected optimization not fence-local");
        Files.write(output.resolve(name + "_alloc_opt.asm"), optimized);
        fixtures.add(new Fixture(name + "_alloc_opt", 32, 17, expectedMemory));
        return assembly;
    }

    private static List<List<String>> protectedCode(List<String> lines) {
        return AsmOptimizer.protectedFunctions(lines).stream()
            .map(f -> List.copyOf(lines.subList(f.start(), f.end()))).toList();
    }

    /**
     * The fence's real contract is NOT that the optimizer leaves protected code
     * byte-identical — the shipping pipeline deliberately optimizes the allocator's
     * output (e.g. MODE7 `update`), and 7 of the 8 "global" passes substantially
     * refine that protected region. The contract is FENCE-LOCALITY: a protected
     * function optimizes to the same thing whether other functions surround it or it
    * stands alone. This checks context independence, not semantic preservation;
    * assembled execution fixtures check the latter. This returns each optimized body when
     * optimized ISOLATED in a minimal module, to compare against the in-context run.
     */
    private static List<List<String>> protectedCodeOptimizedInIsolation(List<String> lines) {
        List<List<String>> isolated = new ArrayList<>();
        for (AsmOptimizer.ProtectedFunction f : AsmOptimizer.protectedFunctions(lines)) {
            List<String> solo = new ArrayList<>();
            solo.add("; experimental-loop-register-allocation");
            if (lines.contains(AsmPatterns.BANK_ZERO_ABI)) solo.add(AsmPatterns.BANK_ZERO_ABI);
            solo.addAll(lines.subList(f.start(), f.end()));
            // Provide any C9H helper label the body may reference so cleanup passes
            // behave the same as in-context; harmless if unreferenced.
            solo.add("_C9H_needed:");
            solo.add("\tret");
            solo.add("\tend");
            List<String> opt = AsmOptimizer.runPasses(solo, false);
            isolated.add(protectedCode(opt).get(0));
        }
        return isolated;
    }

    private static void execute(String name, int bits, int expected, byte[] expectedMemory) throws Exception {
        boolean volatileGlobal = name.startsWith("loop_volatile_global_alloc");
        int[] volatileReads = {0};
        Memory memory = new Memory(Files.readAllBytes(output.resolve(name + ".bin"))) {
            @Override
            public int readByte(int address) {
                if (volatileGlobal && (address & 0xFFFFFF) == ROM_BASE + 0x1000)
                    return ++volatileReads[0];
                return super.readByte(address);
            }
        };
        Registers registers = new Registers();
        registers.setPC(ROM_BASE);
        registers.setXSP(STACK_BASE);
        registers.setXWA(0x12345678);
        registers.setXHL(0x76543210);
        boolean allocated = name.contains("_alloc");
        if (allocated) {
            registers.setXBC(0x13572468);
            registers.setXDE(0x24681357);
            registers.setXIX(0x10203040);
            registers.setXIY(0x50607080);
            registers.setXIZ(0x90A0B0C0);
            for (int bank = 1; bank <= 2; bank++)
                for (int pair = 0; pair < 4; pair++)
                    registers.setBankGP32(bank, pair, 0x56780000 + bank * 16 + pair);
        }
        memory.setStackBase(STACK_BASE);
        for (int index = 0; index < SEED.length; index++) memory.writeByte(DATA_BASE + index, SEED[index]);
        int returnAddress = ROM_BASE + memory.getCartRom().length;
        memory.writeDword(STACK_BASE, returnAddress);
        Cpu cpu = new Cpu(memory, registers);
        int steps = 0;
        while (registers.getPC() != returnAddress && steps++ < 100000) cpu.step();
        require(registers.getPC() == returnAddress, name + ": did not return");
        if (volatileGlobal) require(volatileReads[0] == 5,
            name + ": expected five volatile reads, got " + volatileReads[0]);
        require(registers.getXSP() == STACK_BASE + 4, name + ": unbalanced stack");
        if (allocated) {
            require(registers.bank() == 0 && registers.getXBC() == 0x13572468
                && registers.getXDE() == 0x24681357 && registers.getXIX() == 0x10203040
                && registers.getXIY() == 0x50607080 && registers.getXIZ() == 0x90A0B0C0,
                name + ": primary callee-save corruption");
            for (int bank = 1; bank <= 2; bank++)
                for (int pair = 0; pair < 4; pair++)
                    require(registers.getBankGP32(bank, pair) == 0x56780000 + bank * 16 + pair,
                        name + ": bank callee-save corruption");
        }
        int mask = bits == 32 ? -1 : (1 << bits) - 1;
        int actual = registers.getXHL() & mask;
        require(actual == (expected & mask), name + ": expected " + (expected & mask) + ", got " + actual);
        if (expectedMemory != null) {
            for (int index = 0; index < expectedMemory.length; index++) {
                require(memory.readByte(DATA_BASE + index) == (expectedMemory[index] & 0xFF),
                        name + ": memory mismatch at byte " + index);
            }
        }
        executions++;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message + " (artifacts: " + output + ")");
    }

    private static void booleans() throws Exception {
        for (int bits : new int[] {8, 16, 32}) {
            for (boolean truth : new boolean[] {false, true}) {
                check("sext_bool_" + bits + "_" + truth,
                        "  %r = sext i1 " + truth + " to i" + bits + "\n  ret i" + bits + " %r",
                        bits, truth ? -1 : 0, null);
            }
        }
        for (int value : new int[] {0, 1, 2, 3, 128, 255}) {
            check("trunc_bool_" + value, "  %b = trunc i8 " + value + " to i1\n"
                    + "  %r = zext i1 %b to i32\n  ret i32 %r", 32, value & 1, null);
        }
        check("trunc_branch", "  %b = trunc i8 2 to i1\n"
                + "  br i1 %b, label %yes, label %no\nyes:\n  ret i32 1\nno:\n  ret i32 0", 32, 0, null);
        check("bool_wrap", "  %b = add i1 true, true\n  %r = zext i1 %b to i32\n  ret i32 %r", 32, 0, null);
        for (int value : new int[] {0, 7}) {
            for (String predicate : List.of("eq", "ult")) {
                boolean truth = predicate.equals("eq") ? value == 0 : value < 4;
                check("masked_branch_" + predicate + "_" + value,
                    "  store volatile i32 " + value + ", ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %value = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %condition = icmp " + predicate + " i32 %value, " + (predicate.equals("eq") ? 0 : 4) + "\n"
                    + "  br i1 %condition, label %yes, label %no\nyes:\n"
                    + "  %left = add i32 %value, 11\n  ret i32 %left\nno:\n"
                    + "  %right = add i32 %value, 23\n  ret i32 %right", 32,
                    value + (truth ? 11 : 23), null);
            }
        }
    }

    private static void comparisonBranches() throws Exception {
        for (int bits : new int[] {8, 16, 32}) {
            for (String predicate : List.of("eq", "ne", "slt", "sgt", "sle", "sge",
                    "ult", "ugt", "ule", "uge")) {
                for (int value : new int[] {-1, 0, 1}) {
                    for (boolean variableRight : new boolean[] {false, true}) {
                        boolean truth = switch (predicate) {
                            case "eq" -> value == 0;
                            case "ne" -> value != 0;
                            case "slt" -> value < 0;
                            case "sgt" -> value > 0;
                            case "sle" -> value <= 0;
                            case "sge" -> value >= 0;
                            case "ult" -> false;
                            case "ugt" -> value != 0;
                            case "ule" -> value == 0;
                            default -> true;
                        };
                        String type = "i" + bits;
                        String name = "cmp_branch_" + bits + "_" + predicate + "_"
                            + (value < 0 ? "negative" : value) + "_" + variableRight;
                        String body = "  store volatile " + type + " " + value
                            + ", ptr inttoptr (i32 16640 to ptr)\n"
                            + "  %left = load volatile " + type + ", ptr inttoptr (i32 16640 to ptr)\n";
                        if (variableRight) body += "  store volatile " + type
                            + " 0, ptr inttoptr (i32 16644 to ptr)\n"
                            + "  %right = load volatile " + type + ", ptr inttoptr (i32 16644 to ptr)\n";
                        body += "  %condition = icmp " + predicate + " " + type
                            + " %left, " + (variableRight ? "%right" : "0") + "\n"
                            + "  br i1 %condition, label %yes, label %no\n";
                        String yes = "yes:\n  ret i32 11\n";
                        String no = "no:\n  ret i32 23\n";
                        body += variableRight ? no + yes : yes + no;
                        check(name, body, 32, truth ? 11 : 23, null);
                        require(!Files.readString(output.resolve(name + ".asm")).contains("scc "),
                            name + ": comparison boolean was unnecessarily materialized");
                    }
                }
            }
        }
        for (int value : new int[] {0, 7}) {
            String prefix = "  store volatile i32 " + value + ", ptr inttoptr (i32 16640 to ptr)\n"
                + "  %left = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                + "  %condition = icmp ult i32 %left, 4\n";
            String branch = "  br i1 %condition, label %yes, label %no\n";
            for (String shape : List.of("both", "true", "false")) {
                String yes = shape.equals("false") ? "yes:\n  ret i32 11\n"
                    : "yes:\n  %y = phi i32 [ %left, %entry ]\n"
                        + "  %yr = add i32 %y, 11\n  ret i32 %yr\n";
                String no = shape.equals("true") ? "no:\n  ret i32 23\n"
                    : "no:\n  %n = phi i32 [ %left, %entry ]\n"
                        + "  %nr = add i32 %n, 23\n  ret i32 %nr\n";
                String name = "cmp_branch_phi_" + shape + "_" + value;
                int expected = value < 4 ? 11 + (shape.equals("false") ? 0 : value)
                    : 23 + (shape.equals("true") ? 0 : value);
                check(name, prefix + branch + yes + no, 32, expected, null);
                require(!Files.readString(output.resolve(name + ".asm")).contains("scc "),
                    name + ": PHI edge prevented fusion");
            }
            String multiple = "cmp_branch_multiple_use_" + value;
            check(multiple, prefix + "  %number = zext i1 %condition to i32\n" + branch
                + "yes:\n  ret i32 %number\nno:\n  ret i32 %number", 32, value < 4 ? 1 : 0, null);
            require(Files.readString(output.resolve(multiple + ".asm")).contains("scc "),
                multiple + ": multiply-used boolean was not materialized");
            String adjacentMultiple = "cmp_branch_adjacent_multiple_use_" + value;
            check(adjacentMultiple, prefix + branch
                + "yes:\n  %yn = zext i1 %condition to i32\n  ret i32 %yn\n"
                + "no:\n  %nn = zext i1 %condition to i32\n  ret i32 %nn", 32, value < 4 ? 1 : 0, null);
            require(Files.readString(output.resolve(adjacentMultiple + ".asm")).contains("scc "),
                adjacentMultiple + ": successor use of boolean was ignored");
            String intervening = "cmp_branch_intervening_" + value;
            check(intervening, prefix + "  store volatile i32 99, ptr inttoptr (i32 16644 to ptr)\n"
                + branch + "yes:\n  ret i32 11\nno:\n  ret i32 23", 32, value < 4 ? 11 : 23, null);
            require(Files.readString(output.resolve(intervening + ".asm")).contains("scc "),
                intervening + ": flags were forwarded across an intervening instruction");
        }
        check("cmp_branch_samesign", "  %condition = icmp samesign ugt i16 7, 4\n"
            + "  br i1 %condition, label %yes, label %no\nyes:\n  ret i32 11\nno:\n  ret i32 23",
            32, 11, null);
        for (int bits : new int[] {8, 16, 32}) {
            int min = bits == 32 ? Integer.MIN_VALUE : -(1 << (bits - 1));
            int max = bits == 32 ? Integer.MAX_VALUE : (1 << (bits - 1)) - 1;
            for (String predicate : List.of("eq", "ne", "slt", "sgt", "sle", "sge",
                    "ult", "ugt", "ule", "uge")) {
                boolean signed = predicate.startsWith("s");
                boolean truth = switch (predicate) {
                    case "eq" -> false;
                    case "ne" -> true;
                    case "slt", "ult", "sle", "ule" -> signed;
                    default -> !signed;
                };
                for (boolean variableRight : new boolean[] {false, true}) {
                    String type = "i" + bits;
                    String body = "  store volatile " + type + " " + min
                        + ", ptr inttoptr (i32 16640 to ptr)\n"
                        + "  %left = load volatile " + type + ", ptr inttoptr (i32 16640 to ptr)\n";
                    if (variableRight) body += "  store volatile " + type + " " + max
                        + ", ptr inttoptr (i32 16644 to ptr)\n"
                        + "  %right = load volatile " + type + ", ptr inttoptr (i32 16644 to ptr)\n";
                    body += "  %condition = icmp " + predicate + " " + type + " %left, "
                        + (variableRight ? "%right" : max) + "\n"
                        + "  br i1 %condition, label %yes, label %no\n"
                        + "yes:\n  ret i32 11\nno:\n  ret i32 23";
                    check("cmp_branch_boundary_" + bits + "_" + predicate + "_" + variableRight,
                        body, 32, truth ? 11 : 23, null);
                }
            }
        }
    }

    private static void comparisonSelectsAndByteBranches() throws Exception {
        for (int value : new int[] {-128, 127}) {
            for (String arm : List.of("true", "false", "both")) {
                String name = "cmp_select_scratch_" + arm + "_" + (value < 0 ? "negative" : value);
                String comparison = "%condition = icmp slt i8 " + value + ", 0";
                String select = "%chosen = select i1 %condition, i32 "
                    + (arm.equals("false") ? "77" : "%held") + ", i32 "
                    + (arm.equals("true") ? "77" : "%held");
                String ir = "define i32 @probe() {\nentry:\n"
                    + "  %held = add i32 305419896, 0\n  " + comparison + "\n  " + select
                    + "\n  ret i32 %chosen\n}";
                verifyModule(name, ir);
                var function = new Ir2Tlcs900.IrFunction("probe", "i32", "", new ArrayList<>(ir.lines().toList()));
                var emitter = new Ir2Tlcs900.FuncTranslator(function, Set.of(), Map.of());
                emitter.currentBlock = emitter.parseBody().get(0);
                emitter.currentInstrIndex = 1;
                emitter.regOnly.add("held");
                emitter.regOnly.add("chosen");
                emitter.slots.put(Ir2Tlcs900.FuncTranslator.SELSPILL_SLOT, new int[]{0, 4});
                emitter.emit("add xsp, -4");
                emitter.emit("ld xwa, 012345678h");
                emitter.waSlotName = "held";
                emitter.waSlotBits = 32;
                require(emitter.emitImmediateComparisonSelect(comparison, select, Map.of()),
                    name + ": regOnly operand prevented fusion");
                emitter.emit("ld xhl, xwa");
                emitter.emit("add xsp, 4");
                emitter.emit("ret");
                String assembly = "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n_probe:\n"
                    + String.join("\n", emitter.out) + "\n\tend\n";
                int expected = arm.equals("both") || (value < 0) == arm.equals("true") ? 0x12345678 : 77;
                Files.writeString(output.resolve(name + ".asm"), assembly);
                fixtures.add(new Fixture(name, 32, expected, null));
                Files.write(output.resolve(name + "_opt.asm"), AsmOptimizer.runPasses(assembly.lines().toList(), false));
                fixtures.add(new Fixture(name + "_opt", 32, expected, null));
            }
        }
        for (int bits : new int[] {8, 16, 32}) {
            for (String predicate : List.of("eq", "ne", "slt", "sgt", "sle", "sge",
                    "ult", "ugt", "ule", "uge")) {
                for (int value : new int[] {-1, 0, 1}) {
                    boolean truth = switch (predicate) {
                        case "eq", "ule" -> value == 0;
                        case "ne", "ugt" -> value != 0;
                        case "slt" -> value < 0;
                        case "sgt" -> value > 0;
                        case "sle" -> value <= 0;
                        case "sge" -> value >= 0;
                        case "ult" -> false;
                        default -> true;
                    };
                    String type = "i" + bits;
                    String name = "cmp_select_" + bits + "_" + predicate + "_"
                        + (value < 0 ? "negative" : value);
                    String body = "  store volatile " + type + " " + value
                        + ", ptr inttoptr (i32 16640 to ptr)\n"
                        + "  %left = load volatile " + type + ", ptr inttoptr (i32 16640 to ptr)\n"
                        + "  store volatile " + type + " 0, ptr inttoptr (i32 16644 to ptr)\n"
                        + "  %right = load volatile " + type + ", ptr inttoptr (i32 16644 to ptr)\n"
                        + "  %condition = icmp " + predicate + " " + type + " %left, %right\n"
                        + "  %chosen = select i1 %condition, " + type + " 17, " + type + " 23\n"
                        + "  ret " + type + " %chosen";
                    check(name, body, bits, truth ? 17 : 23, null);
                    require(!Files.readString(output.resolve(name + ".asm")).contains("scc "),
                        name + ": select condition was materialized");
                }
            }
        }
        for (int bits : new int[] {8, 16, 32}) {
            for (int value : new int[] {-128, 0, 127}) {
                for (boolean inputOnTrue : new boolean[] {false, true}) {
                    String type = "i" + bits;
                    String body = "  store volatile " + type + " " + value
                        + ", ptr inttoptr (i32 16640 to ptr)\n"
                        + "  %value = load volatile " + type + ", ptr inttoptr (i32 16640 to ptr)\n"
                        + "  %condition = icmp slt " + type + " %value, 0\n"
                        + "  %chosen = select i1 %condition, " + type + " "
                        + (inputOnTrue ? "%value" : "77") + ", " + type + " "
                        + (inputOnTrue ? "77" : "%value") + "\n  ret " + type + " %chosen";
                    check("cmp_select_live_" + bits + "_" + (value < 0 ? "negative" : value)
                        + "_" + inputOnTrue, body, bits, (value < 0) == inputOnTrue ? value : 77, null);
                }
            }
        }
        for (int value : new int[] {0, 1, 15, 16, 48, 127, 128, 255}) {
            for (boolean local : new boolean[] {false, true}) {
                String name = "byte_load_branch_" + value + "_" + local;
                String body = local ? "  %buffer = alloca [2 x i8], align 1\n"
                    + "  %p = getelementptr i8, ptr %buffer, i32 1\n"
                    + "  store volatile i8 " + value + ", ptr %p\n" : "";
                body += "  store volatile i32 " + (0x5a7f1200 | value)
                    + ", ptr inttoptr (i32 16640 to ptr)\n";
                if (local) body += "  %q = getelementptr i8, ptr %buffer, i32 1\n";
                body += "  %byte = load volatile i8, ptr "
                    + (local ? "%q" : "inttoptr (i32 16640 to ptr)") + "\n"
                    + "  %masked = and i8 %byte, 48\n"
                    + "  %condition = icmp ne i8 %masked, 0\n"
                    + "  br i1 %condition, label %yes, label %no\n"
                    + "yes:\n  ret i32 17\nno:\n  ret i32 23";
                check(name, body, 32, (value & 48) != 0 ? 17 : 23, null);
                if (!local) require(!Files.readString(output.resolve(name + ".asm")).contains("xor w, w"),
                    name + ": branch-only load still clears W");
            }
            for (int mask : new int[] {0, 1, 16, 48, 255}) {
                String name = "byte_branch_" + value + "_" + mask;
                String body = "  store volatile i32 " + (0x5a7f1200 | value)
                    + ", ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %wide = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %byte = trunc i32 %wide to i8\n  %masked = and i8 %byte, " + mask + "\n"
                    + "  %condition = icmp ne i8 %masked, 0\n"
                    + "  br i1 %condition, label %yes, label %no\n"
                    + "yes:\n  ret i32 17\nno:\n  ret i32 23";
                check(name, body, 32, (value & mask) != 0 ? 17 : 23, null);
                require(!Files.readString(output.resolve(name + ".asm")).contains("and wa, 0ffh"),
                    name + ": branch-only byte was normalized");
            }
            String prefix = "  store volatile i32 " + (0x5a7f1200 | value)
                + ", ptr inttoptr (i32 16640 to ptr)\n"
                + "  %wide = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                + "  %byte = trunc i32 %wide to i8\n";
            check("byte_branch_unmasked_" + value, prefix + "  %condition = icmp eq i8 %byte, 0\n"
                + "  br i1 %condition, label %yes, label %no\nyes:\n  ret i32 17\nno:\n  ret i32 23",
                32, value == 0 ? 17 : 23, null);
            check("byte_branch_wider_successor_" + value, prefix
                + "  %masked = and i8 %byte, 16\n  %condition = icmp eq i8 %masked, 0\n"
                + "  br i1 %condition, label %yes, label %no\n"
                + "yes:\n  %a = zext i8 %byte to i32\n  ret i32 %a\n"
                + "no:\n  %b = zext i8 %byte to i32\n  ret i32 %b", 32, value, null);
        }
        for (int value : new int[] {0, 7}) {
            String prefix = "  store volatile i32 " + value + ", ptr inttoptr (i32 16640 to ptr)\n"
                + "  %value = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                + "  %condition = icmp ult i32 %value, 4\n";
            String name = "cmp_select_multiple_use_" + value;
            check(name, prefix + "  %chosen = select i1 %condition, i32 17, i32 23\n"
                + "  %number = zext i1 %condition to i32\n"
                + "  %result = add i32 %chosen, %number\n  ret i32 %result",
                32, value < 4 ? 18 : 23, null);
            require(Files.readString(output.resolve(name + ".asm")).contains("scc "),
                name + ": multiply-used select condition was not materialized");
            check("cmp_select_intervening_" + value, prefix
                + "  store volatile i32 99, ptr inttoptr (i32 16644 to ptr)\n"
                + "  %chosen = select i1 %condition, i32 17, i32 23\n  ret i32 %chosen",
                32, value < 4 ? 17 : 23, null);
        }
    }

    private static void storeSelectCleanup() throws Exception {
        for (int value : new int[]{0, 127, 128, 255}) {
            for (boolean add : new boolean[]{false, true}) {
                String name = "byte_store_only_" + value + "_" + add;
                byte[] memory = SEED.clone();
                memory[0] = (byte) (value + (add ? 1 : 0));
                String body = "  store volatile i32 " + (0x5a7f1200 | value)
                    + ", ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %wide = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %byte = trunc i32 %wide to i8\n"
                    + (add ? "  %added = add i8 %byte, 1\n" : "")
                    + "  store volatile i8 %" + (add ? "added" : "byte")
                    + ", ptr inttoptr (i32 16384 to ptr)\n  ret i32 17";
                check(name, body, 32, 17, memory);
                require(!Files.readString(output.resolve(name + ".asm")).contains("and wa, 0ffh"),
                    name + ": byte-only store normalized W");
                check(name + "_wide_use", body.replace("  ret i32 17",
                    "  %result = zext i8 %byte to i32\n  ret i32 %result"), 32, value, memory);
            }
            byte[] memory = SEED.clone();
            memory[0] = (byte) (value + 1);
            check("byte_load_add_store_" + value,
                "  store volatile i8 " + value + ", ptr inttoptr (i32 16640 to ptr)\n"
                + "  %byte = load volatile i8, ptr inttoptr (i32 16640 to ptr)\n"
                + "  %added = add i8 %byte, 1\n"
                + "  store volatile i8 %added, ptr inttoptr (i32 16384 to ptr)\n  ret i32 17",
                32, 17, memory);
        }
        for (int value : new int[]{0, 1, 65536, 0x200000}) {
            for (String predicate : List.of("eq", "ne")) {
                for (boolean nullLeft : new boolean[]{false, true}) {
                    String name = "pointer_null_branch_" + value + "_" + predicate + "_" + nullLeft;
                    String body = "  store volatile i32 " + value + ", ptr inttoptr (i32 16640 to ptr)\n"
                        + "  %value = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                        + "  %pointer = inttoptr i32 %value to ptr\n"
                        + "  %condition = icmp " + predicate + " ptr "
                        + (nullLeft ? "null, %pointer" : "%pointer, null") + "\n"
                        + "  br i1 %condition, label %yes, label %no\n"
                        + "yes:\n  ret i32 17\nno:\n  ret i32 23";
                    check(name, body, 32, (value == 0) == predicate.equals("eq") ? 17 : 23, null);
                    require(!Files.readString(output.resolve(name + ".asm")).contains("scc "),
                        name + ": null test materialized a boolean");
                }
            }
        }
        for (int value : new int[]{0, 7}) {
            for (boolean fused : new boolean[]{false, true}) {
                String prefix = "  store volatile i32 " + value + ", ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %value = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %condition = icmp ult i32 %value, 4\n"
                    + (fused ? "" : "  store volatile i32 99, ptr inttoptr (i32 16644 to ptr)\n");
                for (String arm : List.of("true", "false", "both", "neither")) {
                    String left = arm.equals("true") || arm.equals("both") ? "%value" : "17";
                    String right = arm.equals("false") || arm.equals("both") ? "%value" : "23";
                    int selected = value < 4 ? (left.equals("%value") ? value : 17)
                        : (right.equals("%value") ? value : 23);
                    check("select_sink_" + value + "_" + fused + "_" + arm, prefix
                        + "  %chosen = select i1 %condition, i32 " + left + ", i32 " + right + "\n"
                        + "  %sum = add i32 %chosen, %value\n  ret i32 %sum", 32, selected + value, null);
                }
            }
        }
        for (int value : new int[]{0, 1, 128, 255, 256, 65535}) {
            String assembly = "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n_probe:\n"
                + "\tld xwa, " + value + "\n\tand wa, 1\n\tor a, a\n\tjr Z, .Lzero\n"
                + "\tld hl, 17\n\tcp hl, 0\n\tret\n.Lzero:\n\tld hl, 23\n\tcp hl, 0\n\tret\n\tend\n";
            String name = "byte_boolean_flags_" + value;
            Files.writeString(output.resolve(name + ".asm"), assembly);
            fixtures.add(new Fixture(name, 16, (value & 1) != 0 ? 17 : 23, null));
            List<String> optimized = AsmOptimizer.runPasses(assembly.lines().toList(), false);
            require(!optimized.contains("\tor a, a"), name + ": redundant boolean self-test");
            Files.write(output.resolve(name + "_opt.asm"), optimized);
            fixtures.add(new Fixture(name + "_opt", 16, (value & 1) != 0 ? 17 : 23, null));
        }
    }

    private static void arithmetic() throws Exception {
        for (String operation : new String[] {"ashr", "sdiv", "srem"}) {
            for (int left : new int[] {-128, -7, 7, 127}) {
                for (boolean variable : new boolean[] {false, true}) {
                    int right = operation.equals("ashr") ? 1 : (left > 0 ? -2 : 2);
                    int expected = switch (operation) {
                        case "ashr" -> left >> right;
                        case "sdiv" -> left / right;
                        default -> left % right;
                    };
                    String body = variable
                            ? "  store volatile i8 " + left + ", ptr inttoptr (i32 16640 to ptr)\n"
                                + "  store volatile i8 " + right + ", ptr inttoptr (i32 16644 to ptr)\n"
                                + "  %left = load volatile i8, ptr inttoptr (i32 16640 to ptr)\n"
                                + "  %right = load volatile i8, ptr inttoptr (i32 16644 to ptr)\n"
                                + "  %r = " + operation + " i8 %left, %right\n"
                            : "  %r = " + operation + " i8 " + left + ", " + right + "\n";
                    check(operation + "_" + Math.abs(left) + "_" + (left < 0) + "_" + variable,
                            body + "  ret i8 %r", 8, expected, null);
                }
            }
        }
    }

    private static String counterLoop(int bits, long seed, String flags, String predicate, long limit) {
        String type = "i" + bits;
        boolean inverted = predicate.endsWith("uge");
        return "entry:\n  br label %header\nheader:\n"
            + "  %i = phi " + type + " [ " + seed + ", %entry ], [ %next, %latch ]\n"
            + "  br label %latch\nlatch:\n"
            + "  %next = add " + flags + type + " %i, 1\n"
            + "  %condition = icmp " + predicate + " " + type + " %i, " + limit + "\n"
            + "  br i1 %condition, label %" + (inverted ? "exit" : "header")
            + ", label %" + (inverted ? "header" : "exit") + "\nexit:\n"
            + "  ret " + type + " %i";
    }

    private static void counterRewrite(String name, String body, String expected) {
        List<String> lines = new ArrayList<>(
            ("define void @probe() {\n" + body + "\n}").lines().toList());
        var function = new Ir2Tlcs900.IrFunction("probe", "void", "", lines);
        var translator = new Ir2Tlcs900.FuncTranslator(function, Set.of(), Map.of());
        Map<String, String> replacements = translator.rebaseLoopCounterComparisons();
        require(expected == null ? replacements.isEmpty()
                : replacements.size() == 1 && replacements.containsValue(expected), name);
        translator.normalizeBody();
        String normalized = String.join("\n", lines);
        if (expected != null) require(normalized.contains(expected), name + ": normalization wiring");
        translator.normalizeBody();
        require(String.join("\n", lines).equals(normalized), name + ": normalization idempotence");
    }

    private static void counterComparisons() throws Exception {
        String loop = counterLoop(16, 0, "nuw nsw ", "ult", 15);
        String rebased = "%condition = icmp ult i16 %next, 16";
        counterRewrite("counter rebase", loop, rebased);
        counterRewrite("counter commuted increment", loop.replace("%i, 1\n", "1, %i\n"), rebased);
        counterRewrite("counter flags reversed", loop.replace("nuw nsw", "nsw nuw"), rebased);
        counterRewrite("counter nuw only", loop.replace("nuw nsw", "nuw"), rebased);
        counterRewrite("counter single-block loop",
            loop.replace("%next, %latch", "%next, %header")
                .replace("  br label %latch\nlatch:\n", ""), rebased);
        counterRewrite("counter comments and metadata",
            loop.replace("  %condition", "  ; latch comparison\n  %condition")
                .replace("%i, 15", "%i, 15, !dbg !1")
                .replace("label %exit\n", "label %exit, !llvm.loop !2\n"), rebased);
        counterRewrite("counter zero bound", counterLoop(16, 0, "nuw ", "ult", 0),
            "%condition = icmp ult i16 %next, 1");
        counterRewrite("counter samesign boundary",
            counterLoop(16, 0, "nuw ", "samesign ult", 32767),
            "%condition = icmp ult i16 %next, 32768");
        counterRewrite("counter no nowrap", loop.replace("nuw nsw ", ""), null);
        counterRewrite("counter signed nowrap only", loop.replace("nuw ", ""), null);
        counterRewrite("counter signed comparison", loop.replace("icmp ult", "icmp slt"), null);
        counterRewrite("counter byte width", loop.replace("i16", "i8"), null);
        counterRewrite("counter wide width", loop.replace("i16", "i64"), null);
        counterRewrite("counter different lhs", loop.replace("ult i16 %i", "ult i16 %next"), null);
        counterRewrite("counter different type", loop.replace("ult i16", "ult i32"), null);
        counterRewrite("counter different branch", loop.replace("br i1 %condition", "br i1 %other"), null);
        counterRewrite("counter wrong edge", loop.replace("label %header, label %exit",
            "label %exit, label %header"), null);
        counterRewrite("counter same successors", loop.replace("label %header, label %exit",
            "label %header, label %header"), null);
        counterRewrite("counter wrong recurrence", loop.replace("[ %next, %latch ]", "[ %i, %latch ]"), null);
        counterRewrite("counter wrong predecessor", loop.replace("%next, %latch", "%next, %other"), null);
        counterRewrite("counter unknown seed", loop.replace("[ 0, %entry ]", "[ %seed, %entry ]"), null);
        counterRewrite("counter extra incoming", loop.replace("[ 0, %entry ]",
            "[ 0, %entry ], [ 65535, %other ]"), null);
        counterRewrite("counter intervening instruction", loop.replace("  %condition",
            "  store volatile i16 %next, ptr inttoptr (i32 16640 to ptr)\n  %condition"), null);
        counterRewrite("counter intervening block", loop.replace("  %condition",
            "  br label %other\nother:\n  %condition"), null);
        counterRewrite("counter non-unit step", loop.replace("%i, 1\n", "%i, 2\n"), null);
        counterRewrite("counter variable step", loop.replace("%i, 1\n", "%i, %step\n"), null);
        counterRewrite("counter no induction phi", loop.replace(
            "%i = phi i16 [ 0, %entry ], [ %next, %latch ]",
            "%i = load volatile i16, ptr inttoptr (i32 16640 to ptr)"), null);
        for (int bits : new int[] {16, 32}) {
            long max = bits == 16 ? 0xFFFFL : 0xFFFFFFFFL;
            for (String predicate : List.of("ult", "uge")) {
                String cmp = "%condition = icmp " + predicate + " i" + bits + " %next, 16";
                counterRewrite("counter " + bits + " " + predicate,
                    counterLoop(bits, 0, "nuw nsw ", predicate, 15), cmp);
                counterRewrite("counter wrapping seed " + bits + " " + predicate,
                    counterLoop(bits, max, "nuw ", predicate, 15), null);
                counterRewrite("counter overflowing bound " + bits + " " + predicate,
                    counterLoop(bits, max, "nuw ", predicate, max), null);
                counterRewrite("counter upper bound " + bits + " " + predicate,
                    counterLoop(bits, max - 1, "nuw ", predicate, max - 1),
                    "%condition = icmp " + predicate + " i" + bits + " %next, " + max);
                for (long seed : new long[] {0, 14, 15, 16, max}) {
                    String name = "counter_" + bits + "_" + predicate + "_" + seed;
                    checkModule(name, "define i" + bits + " @probe() {\n"
                        + counterLoop(bits, seed, "nuw ", predicate, 15) + "\n}\n",
                        bits, (int) Math.max(seed, 15), null);
                }
                for (long limit : new long[] {0, max - 1, max}) {
                    checkModule("counter_bound_" + bits + "_" + predicate + "_" + limit,
                        "define i" + bits + " @probe() {\n"
                            + counterLoop(bits, limit, "nuw ", predicate, limit) + "\n}\n",
                        bits, (int) limit, null);
                }
                long signedMax = max >>> 1;
                checkModule("counter_signed_boundary_" + bits + "_" + predicate,
                    "define i" + bits + " @probe() {\n"
                        + counterLoop(bits, signedMax - 1, "nuw nsw ",
                            "samesign " + predicate, signedMax) + "\n}\n",
                    bits, (int) signedMax, null);
                checkModule("counter_wrap_" + bits + "_" + predicate,
                    "define i" + bits + " @probe() {\n"
                        + counterLoop(bits, max, "", predicate, 15) + "\n}\n",
                    bits, (int) max, null);
            }
        }
        System.out.println("Counter comparison rewrite guards: PASS");
    }

    private static void directLoadCopies() throws Exception {
        AsmOptimizerDirectLoadTest.main(new String[0]);
        for (int bits : new int[]{8, 16, 32}) {
            String temporary = bits == 32 ? "xwa" : bits == 16 ? "wa" : "a";
            String destination = bits == 32 ? "xiy" : bits == 16 ? "iy" : "e";
            String parent = bits == 8 ? "xde" : "xiy";
            int mask = bits == 32 ? -1 : (1 << bits) - 1;
            for (String shape : List.of("immediate", "register", "bank", "absolute", "symbol",
                    "stack", "indirect", "indexed", "self_address", "dest_address")) {
                for (int carry : new int[]{0, 1}) {
                    for (boolean branch : new boolean[]{false, true}) {
                        String source = switch (shape) {
                            case "immediate" -> Ir2Tlcs900.fmtImm(0x12345678 & mask);
                            case "register" -> bits == 32 ? "xbc" : bits == 16 ? "bc" : "c";
                            case "bank" -> bits == 32 ? "xbc1" : bits == 16 ? "rbc1" : "rc1";
                            case "absolute" -> "(04000h)";
                            case "symbol" -> "(_data)";
                            case "stack" -> "(xsp+12)";
                            case "indirect" -> "(xix)";
                            case "indexed" -> "(xix+de)";
                            case "self_address" -> "(xwa)";
                            default -> bits == 8 ? "(xde)" : "(xiy)";
                        };
                        int value = switch (shape) {
                            case "immediate", "register", "bank", "stack" -> 0x12345678;
                            case "indexed" -> 0x08070605;
                            default -> 0x04030201;
                        };
                        value &= mask;
                        int initialParent = bits == 8 ? (shape.equals("indexed") ? 4 : 0x4000)
                            : shape.equals("dest_address") ? 0x4000 : 0xd00d0000;
                        int expected = (initialParent & ~mask) | value;
                        List<String> assembly = new ArrayList<>(List.of(
                            "\tcpu 93C141", "\tmaxmode on", "\torg 0200000h", "_data equ 04000h",
                            "; experimental-loop-register-allocation", AsmOptimizer.PROTECTED_BEGIN + "probe",
                            "_probe:", "\tadd xsp, -16", "\tld xbc, 012345678h", "\tld xbc1, 012345678h",
                            "\tld (xsp+12), xbc", "\tld xwa, 04000h", "\tld xix, 04000h",
                            "\tld xde, " + (shape.equals("indexed") ? "4" : "04000h"),
                            "\tld xiy, " + (shape.equals("dest_address") ? "04000h" : "0d00d0000h"),
                            "\tld xiz, 0", "\tcp xiz, " + carry,
                            "\tld " + temporary + ", " + source, "\tld " + destination + ", " + temporary));
                        if (branch) assembly.addAll(List.of("\tjr C, .Lother", "\tld xwa, 055aa33cch",
                            "\tjr .Ljoin", ".Lother:", "\tld xwa, 055aa33cch", ".Ljoin:"));
                        else assembly.addAll(List.of(".Ljoin:", "\tld xwa, 055aa33cch"));
                        assembly.addAll(List.of("\tscc C, l", "\tld (04010h), l", "\tscc Z, l",
                            "\tld (04011h), l", "\tld (04018h), xwa", "\tld (0401ch), " + parent,
                            "\tld xhl, " + parent, "\tadd xsp, 16", "\tret",
                            AsmOptimizer.PROTECTED_END + "probe", "\tend"));
                        List<String> folded = AsmOptimizer.foldDirectLoadCopies(assembly);
                        require(folded.contains("\tld " + destination + ", " + source)
                            && !folded.contains("\tld " + destination + ", " + temporary),
                            "direct-load fold fires: " + bits + " " + shape);
                        byte[] expectedMemory = SEED.clone();
                        expectedMemory[16] = (byte) carry;
                        expectedMemory[17] = (byte) (1 - carry);
                        for (int byteIndex = 0; byteIndex < 4; byteIndex++) {
                            expectedMemory[24 + byteIndex] = (byte) (0x55aa33cc >>> (8 * byteIndex));
                            expectedMemory[28 + byteIndex] = (byte) (expected >>> (8 * byteIndex));
                        }
                        List<List<String>> variants = List.of(assembly, folded, AsmOptimizer.runPasses(assembly, false));
                        for (int variant = 0; variant < variants.size(); variant++) {
                            String name = "direct_load_" + bits + "_" + shape + "_" + carry + "_" + branch + "_" + variant;
                            Files.write(output.resolve(name + ".asm"), variants.get(variant));
                            fixtures.add(new Fixture(name, 32, expected, expectedMemory));
                        }
                    }
                }
            }
        }
    }

    private static void aluFolds() throws Exception {
        for (String operation : List.of("add", "adc", "sub", "and", "or", "xor")) {
            for (int carry : new int[] {0, 1}) {
                for (String shape : List.of("reload16", "reload32", "roundtrip", "spill", "self16", "self32")) {
                    int bits = shape.endsWith("16") ? 16 : 32;
                    long mask = bits == 16 ? 0xFFFFL : 0xFFFFFFFFL;
                    boolean self = shape.startsWith("self");
                    boolean logical = List.of("and", "or", "xor").contains(operation);
                    int initial = self ? (operation.equals("and") ? 0 : -1) : carry == 0 ? 1 : -2;
                    int loaded = self ? (operation.equals("and") ? -1 : 0) : 2;
                    String accumulator = bits == 16 ? "wa" : "xwa";
                    String destination = bits == 16 ? "de" : "xde";
                    List<String> assembly = new ArrayList<>(List.of(
                        "\tcpu 93C141", "\tmaxmode on", "\torg 0200000h", "_probe:", "\tadd xsp, -16",
                        "\tld xwa, " + Ir2Tlcs900.fmtImm(loaded), "\tld (xsp+12), xwa",
                        "\tld xwa, " + Ir2Tlcs900.fmtImm(initial),
                        "\tld xiz, 0", "\tcp xiz, " + carry));
                    if (shape.startsWith("reload")) assembly.add("\tld xde, xwa");
                    if (shape.equals("roundtrip")) {
                        assembly.addAll(List.of("\tld xhl, xwa", "\tld xwa, (xsp+12)",
                            "\t" + operation + " xhl, xwa", "\tld xwa, xhl", "\tld xhl, 0", "\tld xde, xwa"));
                    } else if (shape.equals("spill")) {
                        assembly.addAll(List.of("\tld (xsp+8), xwa", "\tld xwa, (xsp+12)",
                            "\t" + operation + " xwa, (xsp+8)", "\tld xde, xwa"));
                    } else {
                        assembly.addAll(List.of("\tld " + accumulator + ", (xsp+12)",
                            "\t" + operation + " " + (self ? accumulator : destination) + ", " + accumulator));
                    }
                    assembly.addAll(List.of("\tscc C, l", "\tld (04000h), l", "\tscc Z, l",
                        "\tld (04001h), l", self ? "\tld xhl, 0" : "\tld xhl, xde",
                        "\tld xwa, 0", "\tadd xsp, 16", "\tret", "\tend"));
                    long left = (self ? loaded : shape.equals("spill") ? loaded : initial) & mask;
                    long right = (self ? loaded : shape.equals("spill") ? initial : loaded) & mask;
                    long incoming = operation.equals("adc") || operation.equals("sbc") ? carry : 0;
                    long result = switch (operation) {
                        case "add", "adc" -> left + right + incoming;
                        case "sub", "sbc" -> left - right - incoming;
                        case "and" -> left & right;
                        case "or" -> left | right;
                        case "xor" -> left ^ right;
                        default -> throw new AssertionError(operation);
                    };
                    boolean carryOut = !logical && (operation.equals("add") || operation.equals("adc")
                        ? result > mask : left < right + incoming);
                    byte[] expectedMemory = SEED.clone();
                    expectedMemory[0] = (byte) (carryOut ? 1 : 0);
                    expectedMemory[1] = (byte) ((result & mask) == 0 ? 1 : 0);
                    List<String> folded = switch (shape) {
                        case "roundtrip" -> AsmOptimizer.foldXhlLoadAddRoundtrip(assembly);
                        case "spill" -> AsmOptimizer.foldSpillReloadAdd(assembly);
                        default -> AsmOptimizer.foldReloadIntoAluMemOperand(assembly);
                    };
                    boolean shouldFold = !self && (!shape.equals("spill")
                        || List.of("add", "and", "or", "xor").contains(operation));
                    require(assembly.equals(folded) != shouldFold, "ALU fold admission: " + shape + " " + operation);
                    String name = "alu_fold_" + shape + "_" + operation + "_" + carry;
                    List<List<String>> variants = List.of(assembly, folded, AsmOptimizer.runPasses(assembly, false));
                    for (int variant = 0; variant < variants.size(); variant++) {
                        String fixtureName = name + "_" + variant;
                        Files.write(output.resolve(fixtureName + ".asm"), variants.get(variant));
                        fixtures.add(new Fixture(fixtureName, bits, self ? 0 : (int) result, expectedMemory));
                    }
                }
            }
        }
    }

        private static void spillAddition() throws Exception {
            for (String scenario : List.of("mask", "successor", "adjacent", "carry")) {
                int initial = scenario.equals("carry") ? -1 : 6;
                int loaded = scenario.equals("carry") ? 1 : 3;
                List<String> assembly = new ArrayList<>(List.of(
                    "\tcpu 93C141", "\tmaxmode on", "\torg 0200000h",
                    "; experimental-loop-register-allocation",
                    AsmOptimizer.PROTECTED_BEGIN + "probe", "_probe:", "\tadd xsp, -16",
                    "\tld xwa, " + Ir2Tlcs900.fmtImm(loaded), "\tld (xsp+12), xwa",
                    "\tld xwa, " + Ir2Tlcs900.fmtImm(initial), "\tld (xsp+8), xwa",
                    "\tld xwa, (xsp+12)"));
                if (scenario.equals("mask")) assembly.add("\tand xwa, 1");
                assembly.add("\tadd xwa, (xsp+8)");
                if (scenario.equals("successor"))
                    assembly.addAll(List.of("\tjrl .Lbb_probe_read", ".Lbb_probe_read:",
                        "\tld xhl, (xsp+8)"));
                else if (scenario.equals("carry"))
                    assembly.addAll(List.of("\tscc C, l", "\textz hl", "\textz xhl"));
                else assembly.add("\tld xhl, xwa");
                assembly.addAll(List.of("\tadd xsp, 16", "\tret",
                    AsmOptimizer.PROTECTED_END + "probe", "\tend"));
                int expected = scenario.equals("mask") ? 7 : scenario.equals("successor") ? 6
                    : scenario.equals("carry") ? 1 : 9;
                String name = "spill_add_" + scenario;
                Files.write(output.resolve(name + ".asm"), assembly);
                fixtures.add(new Fixture(name, 32, expected, null));
                Files.write(output.resolve(name + "_opt.asm"), AsmOptimizer.runPasses(assembly, false));
                fixtures.add(new Fixture(name + "_opt", 32, expected, null));
            }
        }

        private static void volatileGlobal() throws Exception {
                byte[] expected = SEED.clone();
                for (int lane = 0; lane < 4; lane++) expected[lane] = (byte) (15 >>> (8 * lane));
                checkAllocatedWithGlobals("loop_volatile_global",
                        "@hw = constant i8 7",
                    """
                    entry:
                        br label %header
                    header:
                        %i = phi i32 [ 0, %entry ], [ %next, %header ]
                        %acc = phi i32 [ 0, %entry ], [ %sum, %header ]
                        %v = load volatile i8, ptr @hw, align 1
                        %w = zext i8 %v to i32
                        %sum = add i32 %acc, %w
                        store i32 %sum, ptr inttoptr (i32 16384 to ptr)
                        %next = add i32 %i, 1
                        %again = icmp ult i32 %next, 5
                        br i1 %again, label %header, label %exit
                    exit:
                        ret i32 17
                    """, expected);
        }

        private static void globalGepScratch() throws Exception {
        for (String type : List.of("i8", "i16", "i32")) {
            for (String home : List.of("xbc1", "spill")) {
                var source = List.of(
                    new Ir2Tlcs900.FuncTranslator.BasicBlock("entry", List.of("br label %header")),
                    new Ir2Tlcs900.FuncTranslator.BasicBlock("header", List.of(
                        "%i = phi i32 [ 0, %entry ], [ %next, %header ]",
                        "%keep = add i32 123456789, 0",
                        "%p = getelementptr " + type + ", ptr @blob, i32 %i",
                        "%value = load " + type + ", ptr %p",
                        "store i32 %keep, ptr inttoptr (i32 16384 to ptr)",
                        "store " + type + " %value, ptr inttoptr (i32 16388 to ptr)",
                        "%next = add i32 %i, 1",
                        "%again = icmp ult i32 %next, 2",
                        "br i1 %again, label %header, label %exit")),
                    new Ir2Tlcs900.FuncTranslator.BasicBlock("exit", List.of("ret i32 17")));
                var plan = LoopRegisterAllocator.plan(source);
                plan.homes.put("%i", "xde");
                plan.homes.put("%next", "xde");
                plan.homes.put("%keep", "xhl");
                plan.homes.put("%p", home.equals("spill") ? null : home);
                plan.homes.put("%value", "xiy");
                plan.homes.put("%again", "xbc");
                List<String> assembly = new ArrayList<>(List.of(
                    "\tcpu 93C141", "\tmaxmode on", "\torg 0200000h",
                    "; experimental-loop-register-allocation",
                    AsmOptimizer.PROTECTED_BEGIN + "probe", "_probe:"));
                plan.emit(assembly, ".Lbb_probe_", (value, width, adjustment) ->
                    assembly.add("\tld xwa, 0"));
                assembly.addAll(List.of("\tld xhl, 17", "\tret",
                    AsmOptimizer.PROTECTED_END + "probe", "\torg 0201000h",
                    "_blob:", "\tdb 3, 5, 7, 11, 13, 17, 19, 23", "\tend"));
                byte[] expected = SEED.clone();
                for (int lane = 0; lane < 4; lane++)
                    expected[lane] = (byte) (123456789 >>> (lane * 8));
                int size = Integer.parseInt(type.substring(1)) / 8;
                byte[] blob = {3, 5, 7, 11, 13, 17, 19, 23};
                System.arraycopy(blob, size, expected, 4, size);
                String name = "loop_global_scratch_" + type + "_" + home;
                Files.write(output.resolve(name + "_alloc.asm"), assembly);
                fixtures.add(new Fixture(name + "_alloc", 32, 17, expected));
                Files.write(output.resolve(name + "_alloc_opt.asm"),
                    AsmOptimizer.runPasses(assembly, false));
                fixtures.add(new Fixture(name + "_alloc_opt", 32, 17, expected));
            }
        }
    }

    private static void loopAllocation() throws Exception {
        loopOptimizations();
        globalGepScratch();
        spillAddition();
                for (int iterations : new int[] {1, 2, 5}) {
            byte[] expected = SEED.clone();
            int a = (iterations & 1) == 1 ? 11 : 29;
            int b = (iterations & 1) == 1 ? 29 : 11;
            for (int k = 0; k < 4; k++) {
                expected[k] = (byte) (a >>> (8 * k));
                expected[k + 4] = (byte) (b >>> (8 * k));
            }
            checkAllocated("loop_swap_" + iterations, """
                entry:
                  br label %header
                header:
                  %a = phi i32 [ 11, %entry ], [ %b, %latch ]
                  %b = phi i32 [ 29, %entry ], [ %a, %latch ]
                  %i = phi i16 [ 0, %entry ], [ %next, %latch ]
                  store i32 %a, ptr inttoptr (i32 16384 to ptr)
                  store i32 %b, ptr inttoptr (i32 16388 to ptr)
                  br label %latch
                latch:
                  %next = add nuw i16 %i, 1
                  %again = icmp ult i16 %next, LIMIT
                  br i1 %again, label %header, label %exit
                exit:
                  ret i32 17
                """.replace("LIMIT", Integer.toString(iterations)), expected);
        }
        for (int width : new int[] {8, 16, 32}) {
            byte[] expected = SEED.clone();
            int result = width == 8 ? 253 : width == 16 ? 65533 : -3;
            for (int k = 0; k < 4; k++) expected[k] = (byte) (result >>> (k * 8));
            checkAllocated("loop_narrow_" + width, """
                entry:
                  br label %header
                header:
                  %i = phi i16 [ 0, %entry ], [ %next, %header ]
                  %n = add iWIDTH -4, 1
                  %r = CONVERSION
                  store i32 %r, ptr inttoptr (i32 16384 to ptr)
                  %next = add nuw i16 %i, 1
                  %again = icmp ult i16 %next, 3
                  br i1 %again, label %header, label %exit
                exit:
                  ret i32 17
                """.replace("WIDTH", Integer.toString(width))
                    .replace("CONVERSION", width == 32 ? "add i32 %n, 0" : "zext i" + width + " %n to i32"),
                expected);
        }
        byte[] expected = SEED.clone();
        expected[0] = 11; expected[1] = 0; expected[2] = 0; expected[3] = 0;
        checkAllocated("loop_diamond", """
            entry:
              br label %header
            header:
              %i = phi i32 [ 0, %entry ], [ %next, %join ]
              %acc = phi i32 [ 0, %entry ], [ %chosen, %join ]
              %bit = and i32 %i, 1
              %odd = icmp ne i32 %bit, 0
              br i1 %odd, label %yes, label %no
            yes:
              %left = add i32 %acc, 4
              br label %join
            no:
              %right = add i32 %acc, 1
              br label %join
            join:
              %chosen = phi i32 [ %left, %yes ], [ %right, %no ]
              store i32 %chosen, ptr inttoptr (i32 16384 to ptr)
              %next = add i32 %i, 1
              %again = icmp ult i32 %next, 5
              br i1 %again, label %header, label %exit
            exit:
              ret i32 17
            """, expected);
        StringBuilder pressure = new StringBuilder("entry:\n");
        int sum = 0;
        for (int n = 0; n < 20; n++) {
            pressure.append("  %p").append(n).append(" = inttoptr i32 ")
                .append(DATA_BASE + 4 * n).append(" to ptr\n  %v").append(n)
                .append(" = load i32, ptr %p").append(n).append("\n");
            for (int k = 0; k < 4; k++) sum += (SEED[4 * n + k] & 255) << (8 * k);
        }
        pressure.append("  br label %header\nheader:\n"
            + "  %i = phi i32 [ 0, %entry ], [ %next, %header ]\n");
        for (int n = 1; n < 20; n++)
            pressure.append("  %s").append(n).append(" = add i32 ")
                .append(n == 1 ? "%v0" : "%s" + (n - 1)).append(", %v").append(n).append("\n");
        pressure.append("  store i32 %s19, ptr inttoptr (i32 16384 to ptr)\n"
            + "  %next = add i32 %i, 1\n  %again = icmp ult i32 %next, 3\n"
            + "  br i1 %again, label %header, label %exit\nexit:\n  ret i32 17");
        expected = SEED.clone();
        for (int k = 0; k < 4; k++) expected[k] = (byte) (sum >>> (8 * k));
        checkAllocated("loop_pressure", pressure.toString(), expected);

        // Global-base GEP: sum a global byte array indexed by the loop counter via
        // `getelementptr i8, ptr @blob, i32 %i`, storing the total at DATA_BASE.
        // Exercises the lda-materialized global base + variable-index i8 stride that
        // game-logic loops (@curmap, @driver, @map_x ...) depend on.
        int blobSum = 3 + 5 + 7 + 11 + 13 + 17 + 19 + 23;
        expected = SEED.clone();
        for (int k = 0; k < 4; k++) expected[k] = (byte) (blobSum >>> (8 * k));
        checkAllocatedWithGlobals("loop_global_gep_i8",
            "@blob = constant [8 x i8] [i8 3, i8 5, i8 7, i8 11, i8 13, i8 17, i8 19, i8 23]",
            """
            entry:
              br label %header
            header:
              %i = phi i32 [ 0, %entry ], [ %next, %header ]
              %acc = phi i32 [ 0, %entry ], [ %sum, %header ]
              %p = getelementptr inbounds nuw i8, ptr @blob, i32 %i
              %b = load i8, ptr %p
              %w = zext i8 %b to i32
              %sum = add i32 %acc, %w
              store i32 %sum, ptr inttoptr (i32 16384 to ptr)
              %next = add i32 %i, 1
              %again = icmp ult i32 %next, 8
              br i1 %again, label %header, label %exit
            exit:
              ret i32 17
            """, expected);

        // Global-base GEP with a word stride (i16) and a variable index, to cover
        // the index-scaling path (sla) for the global base.
        int wblobSum = (100 & 0xFFFF) + (2000 & 0xFFFF) + (30000 & 0xFFFF) + (400 & 0xFFFF);
        expected = SEED.clone();
        for (int k = 0; k < 4; k++) expected[k] = (byte) (wblobSum >>> (8 * k));
        checkAllocatedWithGlobals("loop_global_gep_i16",
            "@wblob = constant [4 x i16] [i16 100, i16 2000, i16 30000, i16 400]",
            """
            entry:
              br label %header
            header:
              %i = phi i32 [ 0, %entry ], [ %next, %header ]
              %acc = phi i32 [ 0, %entry ], [ %sum, %header ]
              %p = getelementptr inbounds nuw i16, ptr @wblob, i32 %i
              %b = load i16, ptr %p
              %w = zext i16 %b to i32
              %sum = add i32 %acc, %w
              store i32 %sum, ptr inttoptr (i32 16384 to ptr)
              %next = add i32 %i, 1
              %again = icmp ult i32 %next, 4
              br i1 %again, label %header, label %exit
            exit:
              ret i32 17
            """, expected);

        volatileGlobal();

        expected = SEED.clone();
        for (int k = 0; k < 4; k++) expected[k] = (byte) (20 >>> (8 * k));
        String nested = """
            entry:
              br label %outer
            outer:
              %row = phi i32 [ 0, %entry ], [ %nr, %rowexit ]
              br label %header
            header:
              %i = phi i32 [ 0, %outer ], [ %next, %header ]
              %color = load i8, ptr inttoptr (i32 16400 to ptr)
              %wide = zext i8 %color to i32
              %r = add i32 %wide, %row
              store i32 %r, ptr inttoptr (i32 16384 to ptr)
              %next = add i32 %i, 1
              %again = icmp ult i32 %next, 3
              br i1 %again, label %header, label %rowexit
            rowexit:
              %nr = add i32 %row, 1
              %more = icmp ult i32 %nr, 4
              br i1 %more, label %outer, label %exit
            exit:
              ret i32 17
            """;
        checkAllocated("loop_nested_byte", nested, expected);
        expected = SEED.clone();
        for (int k = 0; k < 4; k++) expected[k] = (byte) (23 >>> (8 * k));
        checkAllocated("loop_phi_external", """
            entry:
              %outside = add i32 19, 4
              br label %header
            header:
              %i = phi i32 [ 0, %entry ], [ %next, %latch ]
              %carry = phi i32 [ 1, %entry ], [ %outside, %latch ]
              store i32 %carry, ptr inttoptr (i32 16384 to ptr)
              br label %latch
            latch:
              %next = add i32 %i, 1
              %again = icmp ult i32 %next, 3
              br i1 %again, label %header, label %exit
            exit:
              ret i32 17
            """, expected);
        for (String predicate : List.of("eq", "ne", "ult", "uge", "ugt", "ule")) {
            expected = SEED.clone();
            for (int k = 0; k < 4; k++) expected[k] = (byte) (2 >>> (8 * k));
            boolean exitOnTrue = Set.of("eq", "uge", "ugt").contains(predicate);
            int limit = Set.of("ugt", "ule").contains(predicate) ? 2 : 3;
            checkAllocated("loop_predicate_" + predicate,
                "entry:\n  br label %header\nheader:\n"
                + "  %i = phi i32 [ 0, %entry ], [ %next, %header ]\n"
                + "  store i32 %i, ptr inttoptr (i32 16384 to ptr)\n"
                + "  %next = add i32 %i, 1\n  %again = icmp " + predicate + " i32 %next, " + limit + "\n"
                + "  br i1 %again, label %" + (exitOnTrue ? "exit" : "header")
                + ", label %" + (exitOnTrue ? "header" : "exit")
                + "\nexit:\n  ret i32 17", expected);
        }
        for (String operation : List.of("zext i8 -1 to i32", "sext i1 true to i32",
                "ashr i8 -128, 3", "icmp ult i8 254, -1")) {
            int result = operation.startsWith("zext") ? 255 : operation.startsWith("sext") ? -1
                : operation.startsWith("ashr") ? 240 : 1;
            expected = SEED.clone();
            for (int k = 0; k < 4; k++) expected[k] = (byte) (result >>> (8 * k));
            String resultType = operation.startsWith("ashr") ? "i8" : operation.startsWith("icmp") ? "i1" : "i32";
            checkAllocated("loop_immediate_" + operation.substring(0, 4),
                "entry:\n  br label %header\nheader:\n"
                + "  %i = phi i32 [ 0, %entry ], [ %next, %header ]\n"
                + "  %v = " + operation + "\n"
                + (resultType.equals("i32") ? "  %r = add i32 %v, 0\n"
                    : "  %r = zext " + resultType + " %v to i32\n")
                + "  store i32 %r, ptr inttoptr (i32 16384 to ptr)\n"
                + "  %next = add i32 %i, 1\n  %again = icmp ult i32 %next, 2\n"
                + "  br i1 %again, label %header, label %exit\nexit:\n  ret i32 17", expected);
        }
        loopInstructionSelection();
        loopOptimizerIsolation();
        for (String body : List.of(
                nested.replace("%next = add i32 %i, 1", "%next = call i32 @other()"),
                nested.replace("ret i32 17", "ret i32 %next"),
                nested.replace("%next = add i32 %i, 1", "%next = shl i32 %i, %row"))) {
            var translator = new Ir2Tlcs900.Translator("define i32 @probe() {\n" + body + "\n}", "probe");
            translator.experimentalRegisterFunctions.add("probe");
            boolean rejected = false;
            try {
                translator.translate();
            } catch (IllegalArgumentException unsupported) {
                require(unsupported.getMessage().contains("no supported closed loop"),
                    "unexpected allocator rejection: " + unsupported.getMessage());
                rejected = true;
            }
            require(rejected, "unsupported experimental loop was accepted");
        }
    }

    private static void loopOptimizerIsolation() throws Exception {
        List<String> marked = List.of("; experimental-loop-register-allocation",
            "_before:", "\tld xwa, 7", "\tld xwa, 7", "\tret",
            AsmOptimizer.PROTECTED_BEGIN + "allocated", "_allocated:",
            "\tld xwa, 0", "\tld a, (xde)", "\tld xde, xwa",
            "\tld xwa, xwa", "\tjrl .Lbb_alloc_used", ".Lbb_alloc_used:",
            ".Lbb_alloc_unreferenced:", "\tcall _C9H_needed", "\tret",
            AsmOptimizer.PROTECTED_END + "allocated",
            "_after:", ".Lbb_after_target:", "\tld xwa, 7", "\tld xwa, 7", "\tret",
            AsmOptimizer.PROTECTED_BEGIN + "second", "_second:",
            "\tjrl .Lbb_after_target", ".Lbb_second_unreferenced:", "\tret",
            AsmOptimizer.PROTECTED_END + "second",
            "_C9H_needed:", "\tret", "_C9H_unused:", "\tret", "\tend");
        List<String> result = AsmOptimizer.runPasses(marked, false);
        // Fence-locality (the real contract): each protected function optimizes to the
        // same thing in-context as it does isolated. Semantic correctness is checked
        // separately by assembled execution fixtures.
        require(protectedCode(result).equals(protectedCodeOptimizedInIsolation(marked)),
            "protected function optimization is not fence-local (leaked across a fence)");
        require(result.stream().filter("\tld xwa, 7"::equals).count() == 2,
            "ordinary functions did not regain peephole optimization");
        require(result.contains(".Lbb_after_target:"),
            "label cleanup lost a reference from a protected function");
        require(protectedCode(AsmOptimizer.runPasses(result, false))
                .equals(protectedCode(result)),
            "optimization is not idempotent on protected functions");
        List<List<String>> protectedBeforeStrip = protectedCode(result);
        result = Ir2Tlcs900.stripUnusedRuntimeHelpers(result);
        require(result.contains("_C9H_needed:") && !result.contains("_C9H_unused:"),
            "runtime cleanup lost a reference inside a protected function");
        // Helper stripping removes only unused helper DEFINITIONS elsewhere; it must
        // never alter a protected function body (including its references to helpers).
        require(protectedCode(result).equals(protectedBeforeStrip),
            "runtime cleanup changed protected code");
        List<String> old = List.of("; experimental-loop-register-allocation", "_old:", "\tld xwa, xwa", "\tret");
        require(AsmOptimizer.runPasses(old, false).equals(old), "old unfenced experimental output was rewritten");
        for (List<String> invalid : List.of(
                List.of(AsmOptimizer.PROTECTED_BEGIN + "a", "_a:"),
                List.of(AsmOptimizer.PROTECTED_END + "a"),
                List.of(AsmOptimizer.PROTECTED_BEGIN + "a", "_a:", AsmOptimizer.PROTECTED_END + "b"),
                List.of(AsmOptimizer.PROTECTED_BEGIN + "a", "_a:",
                    AsmOptimizer.PROTECTED_BEGIN + "b", "_b:"),
                List.of(AsmOptimizer.PROTECTED_BEGIN + "a", "_a:", AsmOptimizer.PROTECTED_END + "a"))) {
            boolean rejected = false;
            try { AsmOptimizer.runPasses(invalid, false); }
            catch (IllegalArgumentException expected) { rejected = true; }
            require(rejected, "malformed/missing-marker function fences were accepted");
        }
        byte[] expected = SEED.clone();
        int divisor = 0, helperInput = 0;
        for (int k = 0; k < 4; k++) {
            divisor |= (SEED[k] & 255) << (8 * k);
            helperInput |= (SEED[12 + k] & 255) << (8 * k);
        }
        int quotient = Integer.MIN_VALUE / divisor;
        for (int k = 0; k < 4; k++) {
            expected[4 + k] = (byte) (quotient >>> (8 * k));
            expected[16 + k] = (byte) ((helperInput + 1) >>> (8 * k));
        }
        String assembly = checkAllocated("loop_isolation_mixed", """
            entry:
              call void @ordinary()
              %d = load volatile i32, ptr inttoptr (i32 16384 to ptr)
              %q = sdiv i32 -2147483648, %d
              br label %header
            header:
              %i = phi i32 [ 0, %entry ], [ %next, %header ]
              store i32 %q, ptr inttoptr (i32 16388 to ptr)
              %next = add i32 %i, 1
              %again = icmp ult i32 %next, 3
              br i1 %again, label %header, label %exit
            exit:
              ret i32 17
            }
            define void @ordinary() {
            entry:
              %value = load volatile i32, ptr inttoptr (i32 16396 to ptr)
              %next = add i32 %value, 1
              store i32 %next, ptr inttoptr (i32 16400 to ptr)
              ret void
            """, expected);
        String legacy = Files.readString(output.resolve("loop_isolation_mixed.asm"));
        Pattern ordinary = Pattern.compile("(?ms)^_ordinary:\\R.*?^\\tret$");
        var before = ordinary.matcher(legacy);
        var after = ordinary.matcher(assembly);
        require(before.find() && after.find() && before.group().equals(after.group()),
            "ordinary helper translation differs from the default pipeline");
    }

    private static void unsignedDivision() throws Exception {
        int index = 0;
        for (long dividend : new long[]{0, 65535, 65536, 0x80000000L, 0xFFFFFFFFL}) {
            for (int divisor : new int[]{1, 2, 256, 32768, 65535, 65536}) {
                for (boolean immediate : new boolean[]{false, true}) {
                    String name = "unsigned_div_" + index++;
                    String denominator = immediate ? Integer.toString(divisor) : "%d";
                    String load = immediate ? "" : (divisor <= 65535
                        ? "  %n = load volatile i16, ptr inttoptr (i32 16384 to ptr)\n  %d = zext i16 %n to i32\n"
                        : "  %d = load volatile i32, ptr inttoptr (i32 16384 to ptr)\n");
                    byte[] expected = SEED.clone();
                    for (int k = 0; k < 4; k++) expected[k] = (byte)(divisor >>> (8 * k));
                    String ir = "define i32 @probe() {\nentry:\n"
                        + "  store i32 " + divisor + ", ptr inttoptr (i32 16384 to ptr)\n"
                        + "  %a = load volatile i32, ptr inttoptr (i32 16388 to ptr)\n"
                        + load + "  %q = udiv i32 %a, " + denominator + "\n  ret i32 %q\n}\n";
                    // Runtime load prevents constant-folding; its initialized
                    // dividend is also checked by the normal memory oracle.
                    ir = ir.replace("  %a = load", "  store i32 " + dividend
                        + ", ptr inttoptr (i32 16388 to ptr)\n  %a = load");
                    for (int k = 0; k < 4; k++) expected[4 + k] = (byte)(dividend >>> (8 * k));
                    checkModule(name, ir, 32, (int)(dividend / divisor), expected);
                    String assembly = Files.readString(output.resolve(name + ".asm"));
                    require(assembly.contains("\tdiv xwa, hl") == (divisor <= 65535), "unsigned divisor width gate");
                    if (divisor <= 65535) require(assembly.contains("jr OV, .Ldiv_fb_")
                        && assembly.contains("call _C9H_divlu"), "quotient overflow fallback");
                }
            }
        }
        // Clang's byte + 1 promotion: divisor is 256, not truncated to zero.
        check("unsigned_div_byte_plus_one", """
              %n = load volatile i8, ptr inttoptr (i32 16384 to ptr)
              %wide = zext i8 %n to i32
              %d = add nuw nsw i32 %wide, 1
              %q = udiv i32 65536, %d
              ret i32 %q
            """, 32, 65536 / ((SEED[0] & 255) + 1), SEED);
        String phiIr = """
            define i32 @probe() {
            entry:
              %n = load volatile i8, ptr inttoptr (i32 16384 to ptr)
              %a = zext i8 %n to i32
              br label %join
            join:
              %b = phi i32 [ %a, %entry ], [ %c, %latch ]
              %d = add nuw nsw i32 %b, 1
              %q = udiv i32 65536, %d
              ret i32 %q
            latch:
              %other = load volatile i8, ptr inttoptr (i32 16385 to ptr)
              %c = zext i8 %other to i32
              br label %join
            }
            """;
        checkModule("unsigned_div_phi_byte", phiIr, 32, 65536 / ((SEED[0] & 255) + 1), SEED);
        require(Files.readString(output.resolve("unsigned_div_phi_byte.asm")).contains("div xwa, hl"), "PHI divisor proof");
        String cyclic = phiIr.replace("%c = zext i8 %other to i32", "%c = add i32 %b, 1");
        checkModule("unsigned_div_phi_cycle", cyclic, 32, 65536 / ((SEED[0] & 255) + 1), SEED);
        require(!Files.readString(output.resolve("unsigned_div_phi_cycle.asm")).contains("div xwa, hl"), "cyclic divisor stays unknown");
    }

    private static void scratchForwarding() throws Exception {
        List<String> diamond = List.of("\tld xix, xwa", "\tbit 2, ix", "\tjrl Z, .Lcombine",
            "\tsla 16, xix", "\tadd xix, 0fffd0000h", ".Lcombine:", "\tor xde, xix",
            "\tld xix, 0", "\tld xwa, 0");
        List<String> forwarded = new ArrayList<>(diamond);
        LoopRegisterAllocator.forwardScratchValues(forwarded);
        require(forwarded.equals(List.of("\tbit 2, wa", "\tjrl Z, .Lcombine", "\tsla 16, xwa",
            "\tadd xwa, 0fffd0000h", ".Lcombine:", "\tor xde, xwa", "\tld xix, 0", "\tld xwa, 0")),
            "scratch forwarding did not preserve the color diamond");
        List<String> bankIndependent = new ArrayList<>(diamond);
        bankIndependent.add(1, "\tld xwa1, 0");
        LoopRegisterAllocator.forwardScratchValues(bankIndependent);
        require(!bankIndependent.contains("\tld xix, xwa") && bankIndependent.contains("\tld xwa1, 0"),
            "alternate-bank scratch alias was confused with current scratch");
        List<String> loop = new ArrayList<>(List.of("\tld xix, xwa", ".Lrepeat:", "\tadd ix, 1",
            "\tcp ix, 3", "\tjrl C, .Lrepeat", "\tor xde, xix", "\tld xix, 0", "\tld xwa, 0"));
        LoopRegisterAllocator.forwardScratchValues(loop);
        require(loop.equals(List.of(".Lrepeat:", "\tadd wa, 1", "\tcp wa, 3", "\tjrl C, .Lrepeat",
            "\tor xde, xwa", "\tld xix, 0", "\tld xwa, 0")), "scratch loop or word alias was not preserved");
        for (String register : List.of("xbc", "xde", "xhl")) {
            String low = register.substring(2), high = register.substring(1, 2);
            List<String> aliases = new ArrayList<>(List.of("\tld " + register + ", xwa",
                "\tadd " + low + ", 1", "\tor " + high + ", 2", "\tld xiy, " + register,
                "\tld " + register + ", 0", "\tld xwa, 0"));
            LoopRegisterAllocator.forwardScratchValues(aliases);
            require(aliases.equals(List.of("\tadd a, 1", "\tor w, 2", "\tld xiy, xwa",
                "\tld " + register + ", 0", "\tld xwa, 0")), "scratch byte aliases: " + register);
        }
        List<List<String>> rejected = new ArrayList<>();
        for (String clobber : List.of("\tld xwa, 0", "\tld wa, 0", "\tld a, 0", "\tld w, 0",
                "\tcp xwa, 1", "\tcall _helper", "\tunknown xde")) {
            List<String> conflict = new ArrayList<>(diamond);
            conflict.add(1, clobber);
            rejected.add(conflict);
        }
        List<String> extraEntry = new ArrayList<>(diamond);
        extraEntry.add(0, "\tjrl Z, .Lcombine");
        rejected.add(extraEntry);
        List<String> branchClobber = new ArrayList<>(diamond);
        branchClobber.add(3, "\tld w, 0");
        rejected.add(branchClobber);
        rejected.add(List.of("\tld xix, xwa", "\tld ix, 0", "\tld xwa, 0", "\tor xde, xix",
            "\tld xix, 0", "\tld xwa, 0"));
        rejected.add(List.of("\tld xix, xwa", "\tadd xix, 1", "\tld xde, xix",
            "\tld xix, 0", "\tld xhl, xwa", "\tld xwa, 0"));
        rejected.add(List.of("\tld xix, xwa", "\tjrl .Lmissing", "\tor xde, xix",
            "\tld xix, 0", "\tld xwa, 0"));
        rejected.add(List.of("\tld xix, xwa", "\tld xde, (xix)", "\tld xix, 0", "\tld xwa, 0"));
        for (List<String> input : rejected) {
            List<String> unchanged = new ArrayList<>(input);
            LoopRegisterAllocator.forwardScratchValues(unchanged);
            require(unchanged.equals(input), "unsafe scratch lifetime was forwarded: " + input);
        }
        for (int initial : new int[] {0, 0x12345678, -1}) {
            byte[] expected = new byte[1024];
            int accumulator = initial;
            for (int value = 0; value < 256; value++) {
                accumulator += (value & 4) == 0 ? value : (value - 3) << 16;
                for (int lane = 0; lane < 4; lane++)
                    expected[value * 4 + lane] = (byte) (accumulator >>> (lane * 8));
            }
            String assembly = checkAllocated("loop_scratch_all_bytes_" + Integer.toUnsignedString(initial), """
                entry:
                  br label %header
                header:
                  %counter = phi i32 [ 0, %entry ], [ %next, %latch ]
                  %accumulator = phi i32 [ INITIAL, %entry ], [ %combined, %latch ]
                  %byte = trunc i32 %counter to i8
                  store i8 %byte, ptr inttoptr (i32 17408 to ptr)
                  %loaded = load i8, ptr inttoptr (i32 17408 to ptr)
                  %color = zext i8 %loaded to i32
                  %masked = and i32 %color, 4
                  %test = icmp eq i32 %masked, 0
                  br i1 %test, label %plain, label %convert
                convert:
                  %shifted = shl i32 %color, 16
                  %converted = add i32 %shifted, -196608
                  br label %latch
                plain:
                  br label %latch
                latch:
                  %encoded = phi i32 [ %color, %plain ], [ %converted, %convert ]
                  %combined = add i32 %accumulator, %encoded
                  %output = getelementptr i32, ptr inttoptr (i32 16384 to ptr), i32 %counter
                  store i32 %combined, ptr %output
                  %next = add i32 %counter, 1
                  %again = icmp ult i32 %next, 256
                  br i1 %again, label %header, label %exit
                exit:
                  ret i32 17
                """.replace("INITIAL", Integer.toString(initial)), expected);
            require(assembly.contains("\tbit 2, wa"), "byte color was not forwarded through scratch");
        }
    }

        private static void bridgeInputs() throws Exception {
            for (String scenario : List.of("acyclic", "cycle", "self")) {
                List<LoopRegisterAllocator.Instruction> instructions = new ArrayList<>();
                for (String name : List.of("%left", "%right", "%short"))
                    instructions.add(new LoopRegisterAllocator.Instruction(name, "phi",
                        name.equals("%short") ? "i16" : "i32", List.of(),
                        List.of(new LoopRegisterAllocator.Incoming("0", "entry")), List.of()));
                instructions.add(new LoopRegisterAllocator.Instruction(null, "store", "i32",
                    List.of("%left", "inttoptr (i32 16384 to ptr)"), List.of(), List.of()));
                instructions.add(new LoopRegisterAllocator.Instruction(null, "store", "i32",
                    List.of("%right", "inttoptr (i32 16388 to ptr)"), List.of(), List.of()));
                instructions.add(new LoopRegisterAllocator.Instruction(null, "store", "i16",
                    List.of("%short", "inttoptr (i32 16392 to ptr)"), List.of(), List.of()));
                instructions.add(new LoopRegisterAllocator.Instruction(null, "branch", null,
                    List.of(), List.of(), List.of("exit")));
                var plan = new LoopRegisterAllocator.Plan(
                    List.of(new LoopRegisterAllocator.Block("header", instructions)), "header", "exit", List.of());
                plan.homes.put("%left", "xbc");
                plan.homes.put("%right", "xde");
                plan.homes.put("%short", "xhl1");
                List<String> lines = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h",
                    "; experimental-loop-register-allocation", "; experimental-register-function-begin probe", "_probe:"));
                plan.emit(lines, ".Lbridge_", (value, type, adjustment) -> {
                    if (value.equals("%short")) lines.add("\tld wa, bc");
                    else if (value.equals("%left")) lines.add("\tld xwa, " + (scenario.equals("self") ? "xbc" : "xde"));
                    else lines.add("\tld xwa, " + (scenario.equals("acyclic") ? "xix"
                        : scenario.equals("cycle") ? "xbc" : "xde"));
                });
                List<String> setup = lines.subList(0, lines.indexOf(".Lbridge_header:"));
                long staged = setup.stream().filter(line -> line.startsWith("\tld (xsp+")).count();
                require(staged == (scenario.equals("cycle") ? 3 : 1), "bridge staging count: " + scenario);
                require(setup.indexOf("\tld wa, bc") < setup.indexOf("\tld xhl1, xwa"),
                    "narrow bridge input was not staged before final moves");
                lines.add("\tld xhl, 17");
                lines.add("\tret");
                lines.add("; experimental-register-function-end probe");
                byte[] expected = SEED.clone();
                int left = scenario.equals("self") ? 0x13572468 : 0x24681357;
                int right = scenario.equals("acyclic") ? 0x10203040
                    : scenario.equals("cycle") ? 0x13572468 : 0x24681357;
                for (int lane = 0; lane < 4; lane++) {
                    expected[lane] = (byte) (left >>> (lane * 8));
                    expected[lane + 4] = (byte) (right >>> (lane * 8));
                }
                expected[8] = 0x68;
                expected[9] = 0x24;
                String name = "loop_bridge_" + scenario + "_alloc";
                Files.write(output.resolve(name + ".asm"), lines);
                fixtures.add(new Fixture(name, 32, 17, expected));
                Files.write(output.resolve(name + "_opt.asm"), AsmOptimizer.runPasses(lines, false));
                fixtures.add(new Fixture(name + "_opt", 32, 17, expected));
            }
        }

        private static void shiftedConstants() throws Exception {
                for (int seed : new int[] {-8, 0x1234fff8})
                        for (int constant : new int[] {Integer.MIN_VALUE, -196608, 0, 65536, 196608, 2147418112})
                                for (boolean commuted : new boolean[] {false, true}) {
                                        byte[] expected = SEED.clone();
                                        for (int index = 0; index < 16; index++) {
                                                int result = ((seed + index) << 16) + constant;
                                                for (int lane = 0; lane < 4; lane++)
                                                        expected[index * 4 + lane] = (byte) (result >>> (lane * 8));
                                        }
                                        String assembly = checkAllocated("loop_shift_constant_" + Integer.toUnsignedString(seed)
                                                + "_" + Integer.toUnsignedString(constant) + "_" + commuted, """
                                                entry:
                                                    br label %header
                                                header:
                                                    %counter = phi i32 [ 0, %entry ], [ %next, %header ]
                                                    %value = add i32 %counter, SEED
                                                    %shifted = shl i32 %value, 16
                                                    %result = add i32 OPERANDS
                                                    %address = getelementptr i32, ptr inttoptr (i32 16384 to ptr), i32 %counter
                                                    store i32 %result, ptr %address
                                                    %next = add i32 %counter, 1
                                                    %again = icmp ult i32 %next, 16
                                                    br i1 %again, label %header, label %exit
                                                exit:
                                                    ret i32 17
                                                """.replace("SEED", Integer.toString(seed)).replace("OPERANDS", commuted
                                                        ? constant + ", %shifted" : "%shifted, " + constant), expected);
                                        int adjustment = (short) (constant >>> 16);
                                        if (adjustment != 0)
                                                require(Pattern.compile("(?m)^\\t" + (adjustment < 0 ? "sub " : "add ")
                                                        + "(?:wa|bc|de|hl|ix|iy|iz), " + Ir2Tlcs900.fmtImm(Math.abs(adjustment))
                                                        + "\\n\\tsla 16, x(?:wa|bc|de|hl|ix|iy|iz)$").matcher(assembly).find(),
                                                        "shifted constant did not use a word immediate");
                                }
                for (String variant : List.of("extra_use", "unaligned", "different_shift", "subtraction")) {
                        int shift = variant.equals("different_shift") ? 15 : 16;
                        int constant = variant.equals("unaligned") ? -196607 : -196608;
                        int shifted = 7 << shift;
                        int result = variant.equals("subtraction") ? shifted - constant : shifted + constant;
                        if (variant.equals("extra_use")) result ^= shifted;
                        byte[] expected = SEED.clone();
                        for (int lane = 0; lane < 4; lane++) expected[lane] = (byte) (result >>> (lane * 8));
                        String assembly = checkAllocated("loop_shift_constant_guard_" + variant, """
                                entry:
                                    br label %header
                                header:
                                    %counter = phi i32 [ 0, %entry ], [ %next, %header ]
                                    %shifted = shl i32 7, SHIFT
                                    %converted = OP i32 %shifted, CONSTANT
                                    RESULT
                                    store i32 %result, ptr inttoptr (i32 16384 to ptr)
                                    %next = add i32 %counter, 1
                                    %again = icmp ult i32 %next, 2
                                    br i1 %again, label %header, label %exit
                                exit:
                                    ret i32 17
                                """.replace("SHIFT", Integer.toString(shift)).replace("CONSTANT", Integer.toString(constant))
                                        .replace("OP", variant.equals("subtraction") ? "sub" : "add")
                                        .replace("RESULT", variant.equals("extra_use") ? "%result = xor i32 %converted, %shifted"
                                                : "%result = add i32 %converted, 0"), expected);
                        require(assembly.contains(Ir2Tlcs900.fmtImm(constant & 0xffffffffL)),
                                "ineligible shifted constant was folded: " + variant);
                }
        }

        private static void loopInstructionSelection() throws Exception {
            bridgeInputs();
                shiftedConstants();
        for (String home : List.of("xwa1", "xbc2", "xix", "xhl")) {
            List<String> roundTrip = new ArrayList<>(List.of("\tld " + home + ", xwa",
                "\tld xwa, " + home, "\tcp xwa, 16"));
            LoopRegisterAllocator.eliminateRegisterRoundTrips(roundTrip);
            require(roundTrip.equals(List.of("\tld " + home + ", xwa", "\tcp xwa, 16")),
                "full-register round trip was retained: " + home);
        }
        for (List<String> input : List.of(
                List.of("\tld xwa1, xwa", "\tld wa, wa1"),
                List.of("\tld xwa1, xwa", "\tld xwa, xwa2"),
                List.of("\tld (xsp+4), xwa", "\tld xwa, (xsp+4)"),
                List.of("\tld xwa1, xwa", "\tadd xwa, 1", "\tld xwa, xwa1"),
                List.of("\tld xwa1, xwa", ".Lentry:", "\tld xwa, xwa1"))) {
            List<String> unchanged = new ArrayList<>(input);
            LoopRegisterAllocator.eliminateRegisterRoundTrips(unchanged);
            require(unchanged.equals(input), "unsafe register round trip was removed: " + input);
        }
        scratchForwarding();
        List<String> shared = List.of("\tor xde, xix", "\tjrl .Ljoin", ".Lother:",
            "\tor xde, xix", ".Ljoin:");
        List<String> merged = new ArrayList<>(shared);
        LoopRegisterAllocator.mergeCommonTails(merged);
        require(merged.equals(List.of(".Lother:", "\tor xde, xix", ".Ljoin:")),
            "common register tail was not shared or labels were lost");
        for (List<String> rejected : List.of(
                List.of("\tld (xix), de", "\tjrl .Ljoin", ".Lother:", "\tld (xix), de", ".Ljoin:"),
                List.of("\tor xde, xix", "\tjrl NZ, .Ljoin", ".Lother:", "\tor xde, xix", ".Ljoin:"),
                List.of("\tor xde, xix", "\tjrl .Lelse", ".Lother:", "\tor xde, xix", ".Ljoin:"),
                List.of("\tor xde, xix", "\tjrl .Ljoin", ".Lother:", "\tor xde, xiy", ".Ljoin:"),
                List.of("\tor xde, (xix)", "\tjrl .Ljoin", ".Lother:", "\tor xde, (xix)", ".Ljoin:"),
                List.of("\tor xde2, xix", "\tjrl .Ljoin", ".Lother:", "\tor xde2, xix", ".Ljoin:"))) {
            List<String> unchanged = new ArrayList<>(rejected);
            LoopRegisterAllocator.mergeCommonTails(unchanged);
            require(unchanged.equals(rejected), "unsafe or mismatched common tail was merged");
        }
                for (int width : new int[] {8, 16})
                        for (String operation : List.of("lshr", "ashr"))
                                for (int amount : new int[] {32 - width - 1, 32 - width, 31}) {
                                        int shifted = operation.equals("lshr") ? -1 >>> amount : -1 >> amount;
                                        int result = shifted & ((1 << width) - 1);
                                        byte[] memory = SEED.clone();
                                        for (int index = 0; index < 4; index++)
                                                memory[index] = (byte) (result >>> (8 * index));
                                        String assembly = checkAllocated("loop_shift_trunc_" + width + "_" + operation + "_" + amount, """
                                                entry:
                                                    br label %header
                                                header:
                                                    %counter = phi i32 [ 0, %entry ], [ %next, %header ]
                                                    %shifted = OP i32 -1, AMOUNT
                                                    %narrow = trunc i32 %shifted to iWIDTH
                                                    %wide = zext iWIDTH %narrow to i32
                                                    store i32 %wide, ptr inttoptr (i32 16384 to ptr)
                                                    %next = add i32 %counter, 1
                                                    %again = icmp ult i32 %next, 2
                                                    br i1 %again, label %header, label %exit
                                                exit:
                                                    ret i32 17
                                                """.replace("OP", operation).replace("AMOUNT", Integer.toString(amount))
                                                        .replace("WIDTH", Integer.toString(width)), memory);
                                        boolean masked = Pattern.compile("(?m)^\\tand x\\w+, "
                                                + (width == 8 ? "0ffh" : "0ffffh") + "$").matcher(assembly).find();
                                        require(masked == (!operation.equals("lshr") || amount < 32 - width),
                                                "logical-shift truncation mask guard: " + width + "/" + operation + "/" + amount);
                                }
        for (int width : new int[] {8, 16, 32})
            for (String op : List.of("add", "sub", "and", "or", "xor")) {
                int mask = width == 32 ? -1 : (1 << width) - 1;
                int left = 0x1234fff8 & mask, literal = 0x55555555 & mask, right = 2 ^ literal;
                int result = (switch (op) {
                    case "add" -> left + right; case "sub" -> left - right;
                    case "and" -> left & right; case "or" -> left | right; default -> left ^ right;
                }) & mask;
                byte[] expected = SEED.clone();
                for (int k = 0; k < width / 8; k++) {
                    expected[k] = (byte) (result >>> (8 * k));
                    expected[k + 4] = (byte) (left >>> (8 * k));
                }
                String assembly = checkAllocated("loop_rhs_home_" + op + "_" + width, """
                    entry:
                      %held = add iWIDTH LEFT, 0
                      br label %header
                    header:
                      %i = phi i32 [ 0, %entry ], [ %next, %header ]
                      %index = CONVERSION
                      %rhs = xor iWIDTH %index, LITERAL
                      %r = OP iWIDTH %held, %rhs
                      store iWIDTH %r, ptr inttoptr (i32 16384 to ptr)
                      store iWIDTH %held, ptr inttoptr (i32 16388 to ptr)
                      %next = add i32 %i, 1
                      %again = icmp ult i32 %next, 3
                      br i1 %again, label %header, label %exit
                    exit:
                      ret i32 17
                    """.replace("OP", op).replace("WIDTH", Integer.toString(width))
                        .replace("LEFT", Integer.toString(left)).replace("LITERAL", Integer.toString(literal))
                        .replace("CONVERSION", width == 32 ? "add i32 %i, 0"
                            : "trunc i32 %i to i" + width), expected);
                if (!op.equals("sub"))
                    require(Pattern.compile("(?m)^\\t" + op
                        + " x(?:de|bc|hl|ix|iy|iz), x(?:de|bc|hl|wa)[12]$")
                        .matcher(assembly).find(), op + ": missing direct commuted ALU");
            }
        for (int width : new int[] {8, 16, 32}) {
            byte[] expected = SEED.clone();
            int position = 0;
            for (int step = 1; step <= 3; step++) {
                position += step * (width / 8);
                int value = 0;
                for (int k = 0; k < width / 8; k++) value |= (expected[position + k] & 255) << (8 * k);
                for (int k = 0; k < 4; k++) expected[k] = (byte) (value >>> (8 * k));
            }
            String assembly = checkAllocated("loop_gep_base_" + width, """
                entry:
                  br label %header
                header:
                  %p = phi ptr [ inttoptr (i32 16384 to ptr), %entry ], [ %address, %header ]
                  %i = phi i32 [ 0, %entry ], [ %next, %header ]
                  %offset = add i32 %i, 1
                  %address = getelementptr iWIDTH, ptr %p, i32 %offset
                  %value = load iWIDTH, ptr %address
                  %wide = CONVERSION
                  store i32 %wide, ptr inttoptr (i32 16384 to ptr)
                  %next = add i32 %i, 1
                  %again = icmp ult i32 %next, 3
                  br i1 %again, label %header, label %exit
                exit:
                  ret i32 17
                """.replace("WIDTH", Integer.toString(width))
                    .replace("CONVERSION", width == 32 ? "add i32 %value, 0"
                        : "zext i" + width + " %value to i32"), expected);
            if (width == 8)
                require(Pattern.compile("(?m)^\\tadd x(?:de|bc|hl|ix|iy|iz), x(?:de|bc|hl|ix|iy|iz)$")
                    .matcher(assembly).find(), "unscaled GEP still copies its index through scratch");
        }
        byte[] expected = SEED.clone();
        for (int k = 0; k < 4; k++) expected[k] = (byte) (36 >>> (8 * k));
        checkAllocated("loop_gep_index_home", """
            entry:
              %base = inttoptr i32 16416 to ptr
              br label %header
            header:
              %i = phi i32 [ 0, %entry ], [ %next, %header ]
              %offset = add i32 %i, 1
              %address = getelementptr i8, ptr %base, i32 %offset
              %value = load i8, ptr %address
              %wide = zext i8 %value to i32
              store i32 %wide, ptr inttoptr (i32 16384 to ptr)
              %next = add i32 %i, 1
              %again = icmp ult i32 %next, 3
              br i1 %again, label %header, label %exit
            exit:
              ret i32 17
            """, expected);
        for (int width : new int[] {8, 16, 32})
            for (int set : new int[] {0, 1}) {
                int bit = width == 8 ? 7 : 15;
                expected = SEED.clone();
                for (int k = 0; k < 4; k++) expected[k] = (byte) (set >>> (8 * k));
                String assembly = checkAllocated("loop_direct_bit_" + width + "_" + set, """
                    entry:
                      br label %header
                    header:
                      %i = phi i32 [ 0, %entry ], [ %next, %latch ]
                      %value = add iWIDTH VALUE, 0
                      %masked = and iWIDTH %value, MASK
                      %test = icmp ne iWIDTH %masked, 0
                      br i1 %test, label %yes, label %no
                    yes:
                      store i32 1, ptr inttoptr (i32 16384 to ptr)
                      br label %latch
                    no:
                      store i32 0, ptr inttoptr (i32 16384 to ptr)
                      br label %latch
                    latch:
                      %next = add i32 %i, 1
                      %again = icmp ult i32 %next, 2
                      br i1 %again, label %header, label %exit
                    exit:
                      ret i32 17
                    """.replace("WIDTH", Integer.toString(width))
                        .replace("VALUE", Integer.toString(set == 0 ? 1 : 1 << bit))
                        .replace("MASK", Integer.toString(1 << bit)), expected);
                require(Pattern.compile("(?m)^\\tbit " + bit + ", (?:de|bc|hl|ix|iy|iz)$")
                    .matcher(assembly).find(), "bit test still copies its primary source through scratch");
            }
        expected = SEED.clone();
        for (int k = 0; k < 4; k++) expected[k] = (byte) (1 >>> (8 * k));
        // Legacy byte-immediate emission cannot assemble the out-of-width constant.
        String assembly = checkAllocated("loop_bit_outside_width", """
            entry:
              br label %header
            header:
              %i = phi i32 [ 0, %entry ], [ %next, %latch ]
              %masked = and i8 -1, 256
              %test = icmp eq i8 %masked, 0
              br i1 %test, label %yes, label %no
            yes:
              store i32 1, ptr inttoptr (i32 16384 to ptr)
              br label %latch
            no:
              store i32 0, ptr inttoptr (i32 16384 to ptr)
              br label %latch
            latch:
              %next = add i32 %i, 1
              %again = icmp ult i32 %next, 2
              br i1 %again, label %header, label %exit
            exit:
              ret i32 17
            """, expected, false);
        require(!assembly.contains("\tbit 8,"), "out-of-width mask was fused before truncation");
    }

    private static void memory() throws Exception {
        for (String kind : new String[] {"memset", "memcpy", "memmove"}) {
            for (int length : new int[] {0, 1, 4, 6, 7, 10, 15, 16, 32, 40}) {
                for (boolean variable : new boolean[] {false, true}) {
                    int directions = kind.equals("memmove") ? 4 : 1;
                    for (int direction = 0; direction < directions; direction++) {
                        int source = kind.equals("memmove") ? (direction == 1 ? 1 : 0) : 64;
                        int destination = kind.equals("memmove") ? (direction == 0 ? 1 : direction == 3 ? 64 : 0) : 0;
                        byte[] expected = SEED.clone();
                        if (kind.equals("memset")) Arrays.fill(expected, destination, destination + length, (byte) 165);
                        else System.arraycopy(SEED, source, expected, destination, length);
                        String count = variable ? "%len" : Integer.toString(length);
                        String body = variable
                                ? "  store volatile i32 " + length + ", ptr inttoptr (i32 16640 to ptr)\n"
                                    + "  %len = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                                : "";
                        String intrinsic = kind.equals("memset") ? "memset.p0.i32" : kind + ".p0.p0.i32";
                        String auxiliary = kind.equals("memset") ? "i8 165"
                                : "ptr inttoptr (i32 " + (DATA_BASE + source) + " to ptr)";
                        body += "  call void @llvm." + intrinsic + "(ptr inttoptr (i32 "
                                + (DATA_BASE + destination) + " to ptr), " + auxiliary
                                + ", i32 " + count + ", i1 false)\n"
                                + "  %r = load volatile i8, ptr inttoptr (i32 " + (DATA_BASE + destination) + " to ptr)\n"
                                + "  ret i8 %r";
                        check(kind + "_" + length + "_" + variable + "_" + direction, body, 8,
                                expected[destination] & 0xFF, expected);
                    }
                }
            }
        }
        // Word transfers permit byte-aligned pointers on TLCS-900. Exercise
        // both odd/even source and destination addresses with boundary bytes.
        for(int source:new int[]{64,65})for(int destination:new int[]{0,1}) {
            byte[] expected=SEED.clone();System.arraycopy(SEED,source,expected,destination,10);
            check("unaligned_copy_"+source+"_"+destination,
                "  call void @llvm.memcpy.p0.p0.i32(ptr inttoptr (i32 "+(DATA_BASE+destination)
                +" to ptr), ptr inttoptr (i32 "+(DATA_BASE+source)+" to ptr), i32 10, i1 false)\n"
                +"  ret i8 "+(expected[destination]&255),8,expected[destination]&255,expected);
        }
    }

    private static void localArrays() throws Exception {
        for (String type : new String[] {"i8", "[80 x i8]", "[10 x [8 x i8]]"}) {
            checkModule("local_pointer_call_" + type.replaceAll("[^a-zA-Z0-9]", "_"),
                    "define i8 @probe() {\nentry:\n"
                    + "  %first = alloca " + type + ", align 1\n"
                    + "  %second = alloca i8, align 1\n"
                    + "  store volatile i8 23, ptr %first\n"
                    + "  store volatile i8 41, ptr %second\n"
                    + "  call void @update(ptr %first, i8 7, ptr %second, i16 80)\n"
                    + "  %left = load volatile i8, ptr %first\n"
                    + "  %right = load volatile i8, ptr %second\n"
                    + "  %result = add i8 %left, %right\n"
                    + "  ret i8 %result\n}\n"
                    + "define void @update(ptr %first, i8 %unused, ptr %second, i16 %size) {\nentry:\n"
                    + "  store volatile i8 42, ptr %first\n"
                    + "  store volatile i8 17, ptr %second\n"
                    + "  ret void\n}\n", 8, 59, null);
        }
        for (String operation : new String[] {"add", "sub", "shl", "mul"}) {
            int left = operation.equals("add") ? 1 : operation.equals("sub") ? 0 : 128;
            int right = operation.equals("add") ? 255 : operation.equals("sub") ? 1 : operation.equals("shl") ? 1 : 2;
            int wrapped = operation.equals("sub") ? 255 : 0;
            check("byte_wrap_compare_" + operation,
                    "  store volatile i8 " + left + ", ptr inttoptr (i32 16640 to ptr)\n"
                    + "  store volatile i8 " + right + ", ptr inttoptr (i32 16641 to ptr)\n"
                    + "  %left = load volatile i8, ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %right = load volatile i8, ptr inttoptr (i32 16641 to ptr)\n"
                    + "  %wrapped = " + operation + " i8 %left, %right\n"
                    + "  %equal = icmp eq i8 %wrapped, " + wrapped + "\n"
                    + "  %result = zext i1 %equal to i8\n"
                    + "  ret i8 %result", 8, 1, null);
        }
        checkModule("pointer_argument_stores", "define i32 @probe() {\nentry:\n"
            + "  store volatile i8 16, ptr inttoptr (i32 16384 to ptr)\n"
            + "  store volatile i8 24, ptr inttoptr (i32 16385 to ptr)\n"
            + "  %result = call i32 @update(ptr inttoptr (i32 16384 to ptr), ptr inttoptr (i32 16385 to ptr))\n"
            + "  ret i32 %result\n}\n"
            + "define i32 @update(ptr %first, ptr %second) {\nentry:\n"
            + "  %left = load volatile i8, ptr %first\n"
            + "  %right = load volatile i8, ptr %second\n"
            + "  %nextLeft = add i8 %left, 8\n"
            + "  %nextRight = add i8 %right, 8\n"
            + "  store volatile i8 %nextLeft, ptr %first\n"
            + "  store volatile i8 %nextRight, ptr %second\n"
            + "  %actualLeft = load volatile i8, ptr %first\n"
            + "  %actualRight = load volatile i8, ptr %second\n"
            + "  %wideLeft = zext i8 %actualLeft to i32\n"
            + "  %wideRight = zext i8 %actualRight to i32\n"
            + "  %total = add i32 %wideLeft, %wideRight\n"
            + "  ret i32 %total\n}\n", 32, 56, null);
        for (String type : new String[] {"[32 x i8]", "[2 x [16 x i8]]"}) {
            check(type.equals("[32 x i8]") ? "local_array" : "nested_local_array",
                    "  %first = alloca " + type + ", align 1\n"
                    + "  %second = alloca [9 x i8], align 1\n"
                    + "  call void @llvm.memset.p0.i32(ptr %first, i8 65, i32 32, i1 false)\n"
                    + "  call void @llvm.memset.p0.i32(ptr %second, i8 66, i32 9, i1 false)\n"
                    + "  %address = getelementptr i8, ptr %first, i32 4\n"
                    + "  %value = load volatile i8, ptr %address\n"
                    + "  ret i8 %value", 8, 65, null);
        }
    }

    private static void nestedAddresses() throws Exception {
        checkModule("constant_pointer_return",
            "define i32 @probe() {\nentry:\n"
            + "  %pointer = call ptr @field()\n"
            + "  %result = ptrtoint ptr %pointer to i32\n"
            + "  ret i32 %result\n}\n"
            + "define ptr @field() {\nentry:\n"
            + "  ret ptr getelementptr (i8, ptr @probe, i32 3)\n}\n",
            32, ROM_BASE + 3, null);
        check("promoted_loop_condition",
            "  store volatile i8 0, ptr inttoptr (i32 16389 to ptr)\n"
            + "  br label %loop\nloop:\n"
            + "  %index = phi i32 [ 0, %entry ], [ %next, %loop ]\n"
            + "  %address = getelementptr i8, ptr inttoptr (i32 16384 to ptr), i32 %index\n"
            + "  %value = load volatile i8, ptr %address\n"
            + "  %done = icmp eq i8 %value, 0\n"
            + "  %next = add i32 %index, 1\n"
            + "  br i1 %done, label %exit, label %loop\nexit:\n"
            + "  ret i32 %index", 32, 5, null);
        for (String type : new String[] {"i8", "i16", "i32", "[8 x i8]", "[4 x i16]"}) {
            int expected = 3 + 5 * (type.startsWith("[") ? 8 : type.equals("i8") ? 1 : type.equals("i16") ? 2 : 4);
            check("nested_base_" + type.replaceAll("[^a-zA-Z0-9]", "_"),
                    "  store volatile i32 5, ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %index = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                    + "  %address = getelementptr " + type
                    + ", ptr getelementptr (i8, ptr @probe, i32 3), i32 %index\n"
                    + "  %result = ptrtoint ptr %address to i32\n"
                    + "  ret i32 %result", 32, ROM_BASE + expected, null);
        }
        for (String base : new String[] {"@probe", "%base", "inttoptr (i32 2097152 to ptr)"}) {
            for (String index : new String[] {"%index", "5", "-1"}) {
                check("word_address_" + base.replaceAll("[^a-zA-Z0-9]", "_") + "_"
                                + index.replaceAll("[^a-zA-Z0-9]", "_"),
                        "  %base = getelementptr i8, ptr @probe, i32 0\n"
                        + "  store volatile i32 5, ptr inttoptr (i32 16640 to ptr)\n"
                        + "  %index = load volatile i32, ptr inttoptr (i32 16640 to ptr)\n"
                        + "  %address = getelementptr i32, ptr " + base + ", i32 " + index + "\n"
                        + "  %result = ptrtoint ptr %address to i32\n"
                        + "  ret i32 %result", 32, ROM_BASE + (index.equals("-1") ? -4 : 20), null);
            }
        }
    }

    private static void loopOptimizations() throws Exception {
        LoopRegisterAllocatorOptimizationTest.main(new String[0]);
        for (int width : new int[]{8, 16, 32}) for (int step : new int[]{-8, 8}) {
            byte[] expected = SEED.clone();
            int pointer = step < 0 ? 64 : 32, bytes = width / 8;
            for (int i = 0; i < 3; i++) {
                byte[] value = Arrays.copyOfRange(expected, pointer + step, pointer + step + bytes);
                System.arraycopy(value, 0, expected, pointer + 16, bytes);
                System.arraycopy(value, 0, expected, pointer + step, bytes);
                pointer += step;
            }
            String asm = checkAllocated("loop_offset_" + width + "_" + (step < 0 ? "neg" : "pos"), """
                entry:
                  br label %header
                header:
                  %p = phi ptr [ inttoptr (i32 BASE to ptr), %entry ], [ %pn, %latch ]
                  %i = phi i16 [ 0, %entry ], [ %next, %latch ]
                  %pn = getelementptr i8, ptr %p, i32 STEP
                  %q = getelementptr i8, ptr %p, i32 16
                  %value = load iWIDTH, ptr %pn
                  store iWIDTH %value, ptr %q
                  store iWIDTH %value, ptr %pn
                  br label %latch
                latch:
                  %next = add i16 %i, 1
                  %more = icmp ult i16 %next, 3
                  br i1 %more, label %header, label %exit
                exit:
                  ret i32 17
                """.replace("BASE", Integer.toString(DATA_BASE + (step < 0 ? 64 : 32)))
                    .replace("STEP", Integer.toString(step)).replace("WIDTH", Integer.toString(width)), expected);
            require(asm.contains("+16)"), "constant GEP load/store must use a displacement");
        }
        // Keep the deferred pointer base live across enough unrelated definitions
        // to require pressure spills. Extending liveness only after allocation fails.
        StringBuilder pressure = new StringBuilder("entry:\n  br label %header\nheader:\n"
            + "  %p = phi ptr [ inttoptr (i32 16464 to ptr), %entry ], [ %pn, %header ]\n"
            + "  %i = phi i16 [ 0, %entry ], [ %next, %header ]\n"
            + "  %pn = getelementptr i8, ptr %p, i32 4\n"
            + "  %q = getelementptr i8, ptr %p, i32 8\n");
        int total = 0;
        for (int n = 0; n < 20; n++) {
            pressure.append("  %v").append(n).append(" = load i32, ptr inttoptr (i32 ")
                .append(DATA_BASE + 4 * n).append(" to ptr)\n");
            for (int k = 0; k < 4; k++) total += (SEED[n * 4 + k] & 255) << (8 * k);
        }
        for (int n = 1; n < 20; n++) pressure.append("  %s").append(n).append(" = add i32 ")
            .append(n == 1 ? "%v0" : "%s" + (n - 1)).append(", %v").append(n).append('\n');
        pressure.append("  store i32 %s19, ptr %q\n  store i32 %s19, ptr %pn\n"
            + "  %next = add i16 %i, 1\n  %more = icmp ult i16 %next, 3\n"
            + "  br i1 %more, label %header, label %exit\nexit:\n  ret i32 17\n");
        byte[] expected = SEED.clone();
        for (int i = 0; i < 3; i++) for (int offset : new int[]{84 + i * 4, 88 + i * 4})
            for (int k = 0; k < 4; k++) expected[offset + k] = (byte) (total >>> (k * 8));
        checkAllocated("loop_offset_pressure", pressure.toString(), expected);

        boolean sawUpperWords = false, sawRangeAddress = false;
        int[][] coordinates = {{0, 0}, {65535, 65535}, {65536, 511}, {131071, 131071},
            {131072, 0}, {131073, 1}, {196607, 65535}, {0, 131072}, {-1, 0},
            {Integer.MIN_VALUE, 0}, {0, -1}, {Integer.MAX_VALUE, 1}};
        for (String predicate : List.of("ult", "uge")) for (int ci = 0; ci < coordinates.length; ci++) {
            int x = coordinates[ci][0], y = coordinates[ci][1];
            int result = Integer.compareUnsigned(x | y, 131072) < 0 ? (y << 1) & 261632 : x ^ y;
            expected = SEED.clone();
            for (int k = 0; k < 4; k++) expected[k] = (byte) (result >>> (8 * k));
            String body = """
                entry:
                  br label %header
                header:
                  %x = phi i32 [ X, %entry ], [ %nx, %latch ]
                  %y = phi i32 [ Y, %entry ], [ %ny, %latch ]
                  %i = phi i16 [ 0, %entry ], [ %next, %latch ]
                  %both = or i32 %x, %y
                  %ok = icmp PRED i32 %both, 131072
                  br i1 %ok, label %TRUE, label %FALSE
                inside:
                  %shift = shl i32 %y, 1
                  %mask = and i32 %shift, 261632
                  store i32 %mask, ptr inttoptr (i32 16384 to ptr)
                  br label %latch
                outside:
                  %other = xor i32 %x, %y
                  store i32 %other, ptr inttoptr (i32 16384 to ptr)
                  br label %latch
                latch:
                  %nx = add i32 %x, 0
                  %ny = add i32 %y, 0
                  %next = add i16 %i, 1
                  %more = icmp ult i16 %next, 3
                  br i1 %more, label %header, label %exit
                exit:
                  ret i32 17
                """.replace("PRED", predicate).replace("TRUE", predicate.equals("ult") ? "inside" : "outside")
                    .replace("FALSE", predicate.equals("ult") ? "outside" : "inside")
                    .replace("[ X,", "[ " + x + ",").replace("[ Y,", "[ " + y + ",");
            String asm = checkAllocated("loop_bound_" + predicate + "_" + ci, body, expected);
            sawUpperWords |= asm.matches("(?s).*\\bq(?:bc|de|hl)\\b.*");
            sawRangeAddress |= asm.contains("sla 9, ");
        }
        require(sawUpperWords, "assembled bounds matrix must exercise upper-word fusion");
        require(sawRangeAddress, "assembled bounds matrix must exercise range-aware shifts");

        int[][] operands = {{65535, 1}, {0, -1}, {32768, 65535}, {32767, 32768}, {1, 65535}, {65534, 2}};
        List<String> predicates = List.of("eq", "ne", "ult", "uge", "ugt", "ule");
        for (String op : List.of("add", "sub", "and", "or", "xor")) for (int oi = 0; oi < operands.length; oi++) {
            int value = operands[oi][0], rhs = operands[oi][1];
            for (int i = 0; i < 3; i++) value = switch (op) {
                case "add" -> value + rhs & 65535; case "sub" -> value - rhs & 65535;
                case "and" -> value & rhs & 65535; case "or" -> (value | rhs) & 65535;
                default -> (value ^ rhs) & 65535;
            };
            String pred = predicates.get(oi);
            int comparison = switch (pred) {
                case "eq" -> value == 65535 ? 1 : 0; case "ne" -> value != 65535 ? 1 : 0;
                case "ult" -> value < 65535 ? 1 : 0; case "uge" -> value >= 65535 ? 1 : 0;
                case "ugt" -> 0; default -> 1;
            };
            expected = SEED.clone();
            for (int k = 0; k < 4; k++) {
                expected[k] = (byte) (value >>> (8 * k));
                expected[k + 4] = (byte) (comparison >>> (8 * k));
            }
            checkAllocated("loop_word_" + op + "_" + oi, """
                entry:
                  br label %header
                header:
                  %i = phi i16 [ 0, %entry ], [ %next, %header ]
                  %v = phi i16 [ SEED, %entry ], [ %r, %header ]
                  %r = OP i16 %v, RHS
                  %wide = zext i16 %r to i32
                  store i32 %wide, ptr inttoptr (i32 16384 to ptr)
                  %test = icmp PRED i16 %r, -1
                  %boolean = zext i1 %test to i32
                  store i32 %boolean, ptr inttoptr (i32 16388 to ptr)
                  %next = add i16 %i, 1
                  %more = icmp ult i16 %next, 3
                  br i1 %more, label %header, label %exit
                exit:
                  ret i32 17
                """.replace("SEED", Integer.toString(operands[oi][0])).replace("OP", op)
                    .replace("RHS", Integer.toString(rhs)).replace("PRED", pred), expected);
        }
        loopContextArguments();
    }

    private static void loopContextArguments() throws Exception {
        String ir = """
            define i32 @probe() {
            entry:
              call void @worker(ptr inttoptr (i32 16416 to ptr), i16 -2, i32 65539)
              ret i32 17
            }
            define void @worker(ptr %p, i16 %seed, i32 %salt) {
            entry:
              %base = getelementptr i8, ptr %p, i32 0
              %initial = add i16 %seed, 0
              %narrow = trunc i32 %salt to i16
              br label %header
            header:
              %pointer = phi ptr [ %base, %entry ], [ %pn, %header ]
              %value = phi i16 [ %initial, %entry ], [ %sum, %header ]
              %i = phi i16 [ 0, %entry ], [ %next, %header ]
              %pn = getelementptr i8, ptr %pointer, i32 4
              %sum = add i16 %value, %narrow
              store i16 %sum, ptr %pn
              %wide = zext i16 %sum to i32
              store i32 %wide, ptr inttoptr (i32 16488 to ptr)
              %next = add i16 %i, 1
              %more = icmp ult i16 %next, 3
              br i1 %more, label %header, label %exit
            exit:
              ret void
            }
            """;
        byte[] expected = SEED.clone();
        for (int i = 0; i < 3; i++) {
            int value = (65534 + 3 * (i + 1)) & 65535;
            expected[36 + i * 4] = (byte) value;
            expected[37 + i * 4] = (byte) (value >>> 8);
            for (int k = 0; k < 4; k++) expected[104 + k] = (byte) (value >>> (8 * k));
        }
        checkModule("loop_context_args", ir, 32, 17, expected);
        var translator = new Ir2Tlcs900.Translator(ir, "probe");
        translator.experimentalRegisterFunctions.add("worker");
        String assembly = translator.translate().replaceAll("(?m)^\\s*include\\s+.*$", "")
            .replace("; ---- code ----", "\torg 0200000h\n; ---- code ----");
        require(assembly.contains("experimental loop frame") || assembly.contains(".Lbb_worker_alloc_header:"),
            "argument loop actually allocated, with a separate or mutualized context");
        Files.writeString(output.resolve("loop_context_args_alloc.asm"), assembly);
        fixtures.add(new Fixture("loop_context_args_alloc", 32, 17, expected));
        Files.write(output.resolve("loop_context_args_alloc_opt.asm"), AsmOptimizer.runPasses(assembly.lines().toList(), false));
        fixtures.add(new Fixture("loop_context_args_alloc_opt", 32, 17, expected));
    }

    private static void followups() throws Exception {
        // The pointer is reused after the first load, forcing a durable home
        // rather than the single-consumer XHL shortcut. O3 unrolled palette
        // uploads exercise this distinction between pointer and scalar homes.
        for (int bits : new int[]{8, 16, 32}) {
            checkModule("promoted_pointer_deref_" + bits, """
                define i32 @probe() {
                  store i32 37, ptr inttoptr (i32 16384 to ptr)
                  store ptr inttoptr (i32 16384 to ptr), ptr inttoptr (i32 16448 to ptr)
                  %p = load volatile ptr, ptr inttoptr (i32 16448 to ptr)
                """ + "  %a = load volatile i" + bits + ", ptr %p\n"
                + "  %b = load volatile i" + bits + ", ptr %p\n"
                + (bits < 32 ? "  %aa = zext i" + bits + " %a to i32\n  %bb = zext i" + bits + " %b to i32\n  %r = add i32 %aa, %bb\n"
                             : "  %r = add i32 %a, %b\n")
                + "  ret i32 %r\n}\n", 32, 74, null);
        }
        RawAsmClobberTest.main(new String[0]);
        var gepEmitter = new Ir2Tlcs900.FuncTranslator(
            new Ir2Tlcs900.IrFunction("struct_gep", "void", "", new ArrayList<>()), Set.of(),
            Map.of("Shot", Ir2Tlcs900.computeStructLayout("i8, i8, i8, i8, i8, i8")));
        gepEmitter.slots.put("result", new int[]{0, 4});
        gepEmitter.emitGEP("result", "%struct.Shot, ptr getelementptr (i8, ptr @storage, i32 96), i32 2", Map.of());
        require(gepEmitter.out.contains("\tlda xhl, _storage") && gepEmitter.out.contains("\tadd xhl, 108 " + AsmPatterns.POINTER_SUM_MARKER)
            && gepEmitter.out.stream().noneMatch(line -> line.contains("unhandled")),
            "struct over inline constant GEP exact address");
        checkModule("nested_struct_array_stride", """
            %struct.Shot = type { i8, i8, i8, i8, i8, i8 }
            define i32 @probe() {
              %result = call i32 @offset(ptr inttoptr (i32 16384 to ptr))
              ret i32 %result
            }
            define i32 @offset(ptr %storage) {
              %base = ptrtoint ptr %storage to i32
              %shot = getelementptr [2 x [16 x %struct.Shot]], ptr %storage, i32 0, i32 1, i32 2
              %ptr = ptrtoint ptr %shot to i32
              %offset = sub i32 %ptr, %base
              ret i32 %offset
            }
            """, 32, 96 + 12, null);
        // Pointer values loaded from globals and GEP-selected pointer cells
        // must be dereferenced before their immediate load/store consumer.
        for (boolean store : new boolean[]{false, true}) {
            checkModule("loaded_pointer_cell_" + store, """
                define i32 @probe() {
                  store i32 11, ptr inttoptr (i32 16384 to ptr)
                  store i32 37, ptr inttoptr (i32 16388 to ptr)
                  store ptr inttoptr (i32 16388 to ptr), ptr inttoptr (i32 16448 to ptr)
                  %cell = getelementptr i8, ptr inttoptr (i32 16444 to ptr), i32 4
                  %p = load ptr, ptr %cell
                """ + (store ? "  store i32 53, ptr %p\n  ret i32 53\n}\n"
                             : "  %v = load i32, ptr %p\n  ret i32 %v\n}\n"),
                32, store ? 53 : 37, null);
        }
        var nestedTypes = Ir2Tlcs900.parseIR("""
            %struct.Outer = type { i8, %struct.Inner, i16, [5 x i8] }
            %struct.Inner = type { i8, i8, i8, i8, i8, i8 }
            %struct.Game = type { ptr, i8, i8, i8, %union.Payload }
            %union.Payload = type { %struct.Vex, [78 x i8] }
            %struct.Vex = type { i16, i8, i8, i8, i8, i8, i8, i8, i8, i8, i8, i8, [10 x [8 x i8]], [96 x i8], i8, i8, i8, i8 }
            %struct.Gems = type { i8, i8, i8, [8 x [8 x i8]] }
            """).structLayouts;
        require(nestedTypes.get("Inner").size() == 6 && nestedTypes.get("Inner").alignment() == 1,
            "byte aggregate size/alignment");
        require(Arrays.equals(nestedTypes.get("Outer").fieldOffsets(), new int[]{0, 1, 8, 10})
            && nestedTypes.get("Outer").size() == 16, "nested aggregate and array alignment");
        require(nestedTypes.get("%union.Payload").size() == 272 && nestedTypes.get("%union.Payload").alignment() == 2,
            "union layout size/alignment");
        require(nestedTypes.get("Game").size() == 280 && nestedTypes.get("Game").fieldOffsets()[4] == 8,
            "struct containing union layout");
        var unionGep = new Ir2Tlcs900.FuncTranslator(
            new Ir2Tlcs900.IrFunction("union_gep", "void", "", new ArrayList<>()), Set.of("DATA"), nestedTypes);
        require(unionGep.constExprGepOffset("getelementptr inbounds (%struct.Game, ptr @DATA, i32 0, i32 4, i32 0, i32 16)").equals(java.util.OptionalLong.of(199)),
            "nested struct-union-struct const GEP offset");
        require(unionGep.constExprGepOffset("getelementptr inbounds (%struct.Gems, ptr getelementptr inbounds (%struct.Game, ptr @DATA, i32 0, i32 4), i32 0, i32 1)").equals(java.util.OptionalLong.of(9)),
            "nested const-expr union alias GEP offset");
        require(unionGep.constExprGepSymbol("getelementptr inbounds (%struct.Gems, ptr getelementptr inbounds (%struct.Game, ptr @DATA, i32 0, i32 4), i32 0, i32 1)").equals("DATA"),
            "nested const-expr union alias GEP symbol");
        String unionModuleAsm = new Ir2Tlcs900.Translator("""
            %struct.Game = type { ptr, i8, i8, i8, %union.Payload }
            %union.Payload = type { %struct.Vex, [78 x i8] }
            %struct.Vex = type { i16, i8, i8, i8, i8, i8, i8, i8, i8, i8, i8, i8, [10 x [8 x i8]], [96 x i8], i8, i8, i8, i8 }
            @DATA = global %struct.Game zeroinitializer, align 4
            define void @main() {
              store i8 13, ptr getelementptr inbounds (%struct.Game, ptr @DATA, i32 0, i32 4, i32 0, i32 16)
              ret void
            }
            """, "union_mod").translate();
        require(unionModuleAsm.contains("\tRAMBUF\t_DATA, 280")
            && unionModuleAsm.contains("\tadd xhl, 199")
            && !unionModuleAsm.contains("unhandled"),
            "union global RAMBUF size and nested const GEP emission");
        checkModule("nested_union_and_array_struct_gep", """
            %struct.Game = type { ptr, i8, i8, i8, %union.Payload }
            %union.Payload = type { %struct.Vex, [78 x i8] }
            %struct.Vex = type { i16, i8, i8, i8, i8, i8, i8, i8, i8, i8, i8, i8, [10 x [8 x i8]], [96 x i8], i8, i8, i8, i8 }
            %struct.Shot = type { i8, i8, i8, i8, i8, i8, [2 x i8] }
            define i32 @probe() {
              %r = call i32 @calc(ptr inttoptr (i32 16384 to ptr), ptr inttoptr (i32 16896 to ptr), i32 4, i32 3, i32 1, i32 5)
              ret i32 %r
            }
            define i32 @calc(ptr %data, ptr %sh, i32 %x, i32 %y, i32 %a, i32 %b) {
              %p = getelementptr inbounds %struct.Game, ptr %data, i32 0, i32 4, i32 0, i32 12, i32 %x, i32 %y
              store i8 42, ptr %p
              %c = getelementptr inbounds %struct.Game, ptr %data, i32 0, i32 4, i32 0, i32 16
              store i8 13, ptr %c
              %s = getelementptr inbounds [2 x [16 x %struct.Shot]], ptr %sh, i32 0, i32 %a, i32 %b, i32 3
              store i8 19, ptr %s
              %q1 = getelementptr inbounds i8, ptr %data, i32 56
              %q2 = getelementptr inbounds i8, ptr %data, i32 199
              %q3 = getelementptr inbounds i8, ptr %sh, i32 171
              %v1 = load i8, ptr %q1
              %v2 = load i8, ptr %q2
              %v3 = load i8, ptr %q3
              %z1 = zext i8 %v1 to i32
              %z2 = zext i8 %v2 to i32
              %z3 = zext i8 %v3 to i32
              %t1 = add i32 %z1, %z2
              %t2 = add i32 %t1, %z3
              ret i32 %t2
            }
            """, 32, 42 + 13 + 19, null);
        checkModule("escaped_alloca_call", """
            define i32 @probe() {
              %x = alloca i8, align 1
              %y = alloca i8, align 1
              store i8 32, ptr %x
              store i8 40, ptr %y
              call void @mutate(ptr %x, ptr %y)
              %a = load i8, ptr %x
              %b = load i8, ptr %y
              %aa = zext i8 %a to i32
              %bb = zext i8 %b to i32
              %r = add i32 %aa, %bb
              ret i32 %r
            }
            define void @mutate(ptr %x, ptr %y) {
              %a = load i8, ptr %x
              %b = load i8, ptr %y
              %c = add i8 %a, 1
              %d = add i8 %b, 2
              store i8 %c, ptr %x
              store i8 %d, ptr %y
              ret void
            }
            """, 32, 75, null);
        checkModule("distinct_stack_call_arguments", """
            define i32 @probe() {
              %r = call i32 @combine(i16 17, i16 70)
              ret i32 %r
            }
            define i32 @combine(i16 %x, i16 %y) {
              %a = zext i16 %x to i32
              %b = zext i16 %y to i32
              %c = mul i32 %a, 100
              %r = add i32 %c, %b
              ret i32 %r
            }
            """, 32, 1770, null);
        AsmOptimizerFollowupTest.main(new String[0]);
        List<String> frame = AsmOptimizerFollowupTest.frame();
        byte[] frameMemory = SEED.clone();
        System.arraycopy(new byte[]{(byte)0x88, 0x77, 0x66, 0x55, 0x44, 0x33, 0x22, 0x11, (byte)0xaa},
            0, frameMemory, 0, 9);
        byte[] counterMemory = SEED.clone();
        System.arraycopy(new byte[]{4, 0, 0, 0}, 0, counterMemory, 0, 4);
        for (String shape : List.of("frame", "counter", "counter_signed", "counter_wrap", "counter_indirect"))
                for (int variant = 0; variant < 3; variant++) {
            List<String> body = shape.equals("frame") ? frame : AsmOptimizerFollowupTest.counter();
            int counterEnd = 4;
            if (shape.equals("counter_signed") || shape.equals("counter_wrap")) {
                int seed = shape.equals("counter_signed") ? 0x7ffffffe : -2;
                counterEnd = shape.equals("counter_signed") ? 0x80000000 : 0;
                body = new ArrayList<>(body);
                body.set(body.indexOf("\tld xiy, 0"), "\tld xiy, " + Ir2Tlcs900.fmtImm(seed));
                body.set(body.indexOf("\tcp xwa, 4"), "\tcp xwa, " + Ir2Tlcs900.fmtImm(counterEnd));
            }
            if (shape.equals("counter_indirect")) {
                body = new ArrayList<>(body);
                int reload = body.indexOf("\tld xiy, (xsp+20)");
                body.set(reload, "\tld xwa, (xsp+20)");
                body.add(reload + 1, "\tld xiy, xwa");
            }
            if (variant > 0) body = shape.equals("frame") ? AsmOptimizer.compactAllocatedFrames(body)
                : AsmOptimizer.forwardAllocatedCounters(body);
            if (variant > 1) body = AsmOptimizer.runPasses(body, false);
            String preamble = "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n";
            if (shape.equals("frame")) preamble += "\tld xwa, 011223344h\n\tld (xsp+4), xwa\n";
            String name = "followup_" + shape + "_alloc_" + variant;
            Files.writeString(output.resolve(name + ".asm"), preamble + String.join("\n", body) + "\n");
            byte[] expected = shape.equals("frame") ? frameMemory : counterMemory.clone();
            if (!shape.equals("frame")) for (int b = 0; b < 4; b++) expected[b] = (byte)(counterEnd >>> (8 * b));
            fixtures.add(new Fixture(name, 32, 17, expected));
        }
        for (String condition : List.of("Z", "NZ", "C", "NC"))
            for (String branch : List.of("Z", "NZ")) for (int value : new int[]{2, 3, 4}) {
                boolean truth = switch (condition) {
                    case "Z" -> value == 3; case "NZ" -> value != 3;
                    case "C" -> value < 3; default -> value >= 3;
                };
                int expected = 0xdead0000 | ((branch.equals("NZ") == truth) ? 0x5678 : 0x1234);
                List<String> raw = AsmOptimizerFollowupTest.bool(value, condition, branch);
                for (int variant = 0; variant < 4; variant++) {
                    List<String> input = new ArrayList<>(raw);
                    if (variant >= 2) input.add(input.indexOf("\tcp wa, 0"), "\tinc 1, xbc");
                    List<String> body = variant % 2 == 0 ? input : Ir2Tlcs900.simplifyBoolBranchPatterns(input);
                    if (variant % 2 != 0) require(body.size() == input.size() - 3, "narrow successor must fuse");
                    String name = "followup_bool_" + condition + "_" + branch + "_" + value + "_" + variant;
                    Files.writeString(output.resolve(name + ".asm"), "\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n"
                        + String.join("\n", body) + "\n\tend\n");
                    fixtures.add(new Fixture(name, 32, expected, null));
                }
            }
    }

    private static void pointerSelects() throws Exception {
        for (int plane : List.of(0, 1, 2)) {
            int base = plane == 1 ? 36864 : 38912;
            String prefix = "  %plane = add i8 " + plane + ", 0\n"
                + "  %condition = icmp eq i8 %plane, 1\n"
                + "  %screen = select i1 %condition, ptr inttoptr (i32 36864 to ptr), ptr inttoptr (i32 38912 to ptr)\n";
            check("pointer_select_base_" + plane, prefix
                + "  %address = ptrtoint ptr %screen to i32\n  ret i32 %address", 32, base, null);
            check("pointer_select_tile_" + plane,
                "  store i16 0, ptr inttoptr (i32 " + (base + 198) + " to ptr)\n"
                + prefix + "  %row = getelementptr i8, ptr %screen, i32 192\n"
                + "  %tile = getelementptr i16, ptr %row, i32 3\n"
                + "  store i16 1573, ptr %tile\n"
                + "  %result = load i16, ptr inttoptr (i32 " + (base + 198) + " to ptr)\n"
                + "  ret i16 %result", 16, 1573, null);
        }
    }

    private static void absIntrinsics() throws Exception {
        for (int bits : new int[]{8, 16, 32}) {
            int minimum = bits == 32 ? Integer.MIN_VALUE : -(1 << (bits - 1));
            for (int value : new int[]{minimum, minimum + 1, -123, -1, 0, 1, 123}) {
                // Load from memory so the backend cannot constant-fold the operand.
                byte[] memory = SEED.clone();
                for (int i = 0; i < bits / 8; i++) memory[i] = (byte)(value >>> (i * 8));
                checkModule("abs_" + bits + "_" + Integer.toUnsignedString(value),
                    "define i" + bits + " @probe() {\nentry:\n"
                    + "  store i" + bits + " " + value + ", ptr inttoptr (i32 16384 to ptr)\n"
                    + "  %v = load volatile i" + bits + ", ptr inttoptr (i32 16384 to ptr)\n"
                    + "  %r = call i" + bits + " @llvm.abs.i" + bits + "(i" + bits + " %v, i1 false)\n"
                    + "  ret i" + bits + " %r\n}\n"
                    + "declare i" + bits + " @llvm.abs.i" + bits + "(i" + bits + ", i1 immarg)\n",
                    bits, Math.abs(value), memory);
            }
        }
    }

    private static void switchPhiEdges() throws Exception {
        for (int bits : new int[]{8,16,32}) for (int selector : new int[]{0,1,2,7,-1}) {
            int expected=selector==1||selector==2?31:selector==-1?47:59;
            checkModule("switch_phi_edges_"+bits+"_"+Integer.toUnsignedString(selector), """
                define i32 @probe() {
                entry:
                  %selector = load volatile iBITS, ptr inttoptr (i32 16384 to ptr)
                  switch iBITS %selector, label %fallback [
                    iBITS 1, label %shared
                    iBITS 2, label %shared
                    iBITS -1, label %negative
                  ]
                shared:
                  %a = phi i32 [ 31, %entry ], [ 31, %entry ]
                  ret i32 %a
                negative:
                  %b = phi i32 [ 47, %entry ]
                  ret i32 %b
                fallback:
                  %c = phi i32 [ 59, %entry ]
                  ret i32 %c
                }
                """.replace("BITS",Integer.toString(bits))
                    .replace("%selector = load volatile i"+bits+", ptr inttoptr (i32 16384 to ptr)",
                        "store i"+bits+" "+selector+", ptr inttoptr (i32 16384 to ptr)\n%selector = load volatile i"+bits+", ptr inttoptr (i32 16384 to ptr)"),32,expected,null);
        }
    }

    private static void rematerialization() throws Exception {
        for (String op : List.of("add", "sub", "mul", "and", "or", "xor", "shl", "lshr", "ashr")) {
            for (int bits : new int[]{8,16,32}) {
                long mask=(1L<<bits)-1,left=bits==8?128:bits==16?32768:2147483648L,right=3;
                long value=switch(op) {
                    case "add" -> left+right;case "sub" -> left-right;case "mul" -> left*right;
                    case "and" -> left&right;case "or" -> left|right;case "xor" -> left^right;
                    case "shl" -> left<<right;case "lshr" -> left>>>right;
                    default -> ((left<<(64-bits))>>(64-bits))>>right;
                };
                check("remat_"+op+bits,"%v = "+op+" i"+bits+" "+left+", 3\nret i"+bits+" %v",bits,(int)(value&mask),null);
            }
        }
        checkModule("remat_address", "@target = global [8 x i8] zeroinitializer\n"
            + "define i16 @probe() {\nentry:\n%p = getelementptr i8, ptr @target, i32 4\n"
            + "store i8 91, ptr %p\n%v = load i8, ptr %p\n%r = zext i8 %v to i16\nret i16 %r\n}\n",16,91,null);
        for (String name : List.of("remat_address", "remat_address_opt")) {
            Path asm = output.resolve(name + ".asm");
            Files.writeString(asm, Files.readString(asm)
                .replaceAll("(?m)^START_OF_RAM\\s+EVAL\\s+_MAINRAM\\s*$", "")
                .replaceAll("(?m)^\\s*RAMBUF\\s+_target,\\s*8\\s*$", "_target equ 04000h"));
        }
    }

    public static void main(String[] args) throws Exception {
        String[] packs = {"Classic Levels", "Classic II Levels", "Children's Pack",
                "Confusion Pack", "Impossible Pack", "Panic Pack", "Twister Levels",
                "Variety Pack", "Variety II Pack"};
        List<String> rows = new ArrayList<>();
        List<String> expectedPackBytes = new ArrayList<>();
        for (String pack : packs) {
            rows.add("[20 x i8] c\"" + pack + "\\00".repeat(20 - pack.length()) + "\"");
            for (int index = 0; index < 20; index++) {
                expectedPackBytes.add(Integer.toString(index < pack.length() ? pack.charAt(index) : 0));
            }
        }
        require(Ir2Tlcs900.flattenArrayItems("[20 x i8]", String.join(", ", rows))
                .equals(expectedPackBytes), "Vexed fixed-width pack names and zero padding");
        require(Ir2Tlcs900.decodeCString("\\CD^\\07\\\\\\87!\\BD\\06")
            .equals(List.of(205, 94, 7, 92, 135, 33, 189, 6)), "Binary string backslash decoding");
        require(Ir2Tlcs900.decodeCString("\\5C\\\\\\00\\FF")
            .equals(List.of(92, 92, 0, 255)), "Adjacent binary string escapes");
        if (args.length > 0 && args[0].equals("--gep-scratch-only")) {
            System.out.println("Ir2Tlcs900CorrectnessTest: PASS (binary string escapes and fixed-width rows)");
            return;
        }
        output = Files.createTempDirectory("ngpc-correctness-");
        for (int index = 0; index < SEED.length; index++) SEED[index] = (byte) (index + 1);
        System.out.println("Correctness test artifacts: " + output);
        if (args.length > 0 && args[0].equals("--unsigned-div-only")) {
            unsignedDivision();
        } else if (args.length > 0 && args[0].equals("--switch-phi-only")) {
            switchPhiEdges();
        } else if (args.length > 0 && args[0].equals("--rematerialization-only")) {
            rematerialization();
        } else if (args.length > 0 && args[0].equals("--abs-only")) {
            absIntrinsics();
        } else if (args.length > 0 && args[0].equals("--pointer-select-only")) {
            pointerSelects();
        } else if (args.length > 0 && args[0].equals("--direct-loads-only")) {
            directLoadCopies();
        } else if (args.length > 0 && args[0].equals("--alu-folds-only")) {
            aluFolds();
        } else if (args.length > 0 && args[0].equals("--gep-scratch-only")) {
            globalGepScratch();
        } else if (args.length > 0 && args[0].equals("--spill-add-only")) {
            spillAddition();
        } else if (args.length > 0 && args[0].equals("--volatile-only")) {
            volatileGlobal();
        } else if (args.length > 0 && args[0].equals("--allocator-only")) {
            loopAllocation();
        } else if (args.length > 0 && args[0].equals("--loop-optimizations-only")) {
            loopOptimizations();
        } else if (args.length > 0 && args[0].equals("--followups-only")) {
            followups();
        } else if (args.length > 0 && args[0].equals("--counter-only")) {
            counterComparisons();
        } else if (args.length > 0 && args[0].equals("--branches-only")) {
            comparisonBranches();
        } else if (args.length > 0 && args[0].equals("--select-byte-only")) {
            comparisonSelectsAndByteBranches();
        } else if (args.length > 0 && args[0].equals("--store-select-only")) {
            storeSelectCleanup();
        } else {
            absIntrinsics();
            unsignedDivision();
            pointerSelects();
            followups();
            directLoadCopies();
            aluFolds();
            localArrays();
            nestedAddresses();
            if (args.length == 0 || !args[0].equals("--alloca-only")) {
                booleans();
                comparisonBranches();
                comparisonSelectsAndByteBranches();
                storeSelectCleanup();
                arithmetic();
                memory();
                counterComparisons();
                loopAllocation();
            }
        }
        Path dir = output;
        System.out.println("Assembling " + fixtures.size() + " raw/optimized fixtures");
        for (Fixture fixture : fixtures) Tlcs900Assembler.assembleBin(dir, fixture.name());
        for (Fixture fixture : fixtures) {
            if (fixture.name().startsWith("direct_load_") && fixture.name().endsWith("_1")) {
                String raw = fixture.name().substring(0, fixture.name().length() - 1) + "0";
                require(Files.size(output.resolve(raw + ".bin"))
                    - Files.size(output.resolve(fixture.name() + ".bin")) == 2,
                    fixture.name() + ": direct load must save the two-byte register copy");
            }
            execute(fixture.name(), fixture.bits(), fixture.expected(), fixture.expectedMemory());
        }
        System.out.println("Ir2Tlcs900CorrectnessTest: PASS (" + executions + " assembled executions)");
    }
}

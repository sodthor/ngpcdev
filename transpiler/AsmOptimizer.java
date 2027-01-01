import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.OptionalLong;

/**
 * Standalone TLCS-900 assembly post-processor for transpiler-generated .asm files.
 * Active generic patterns and deliberately undispatched historical game windows
 * are inventoried in docs/OPTIMIZER_GENERICITY.md. Historical implementations
 * remain for regression-fixture comparisons, not as production fallbacks.
 *
 * Usage:
 *   java AsmOptimizer input.asm [output.asm] [-v] [--dry-run]
 *   java AsmOptimizer --dialect cc900 [--passes a,b,...] input.asm [output.asm] [-v] [--dry-run]
 *
 * With no output file: writes back to input.asm.
 * -v          : print per-pass statistics to stderr.
 * --dry-run   : print statistics but do not write any file.
 * --dialect cc900 : input is Toshiba cc900 output (asm900 syntax); see AsmOptimizerCc900.
 */
public class AsmOptimizer {

    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            System.err.println("Usage: java AsmOptimizer input.asm [output.asm] [-v] [--dry-run] [--pre-opt-output pre.asm]");
            System.exit(1);
        }

        String inputPath = null, outputPath = null, preOptOutput = null, dialect = null, passList = null;
        boolean verbose = false, dryRun = false, stripComments = false;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("-v".equals(a))          { verbose = true; }
            else if ("--dry-run".equals(a)) { dryRun = true; verbose = true; }
            else if ("--strip-comments".equals(a)) { stripComments = true; }
            else if ("--pre-opt-output".equals(a) && i + 1 < args.length) { preOptOutput = args[++i]; }
            else if ("--dialect".equals(a) && i + 1 < args.length) { dialect = args[++i]; }
            else if ("--passes".equals(a) && i + 1 < args.length) { passList = args[++i]; }
            else if (inputPath == null)  { inputPath = a; }
            else if (outputPath == null) { outputPath = a; }
        }
        if (inputPath == null) { System.err.println("No input file"); System.exit(1); }
        if (outputPath == null) outputPath = inputPath;

        if (dialect != null) {
            if ("asm900-runtime".equals(dialect)) {
                AsmOptimizerRuntime.run(inputPath, outputPath, verbose, dryRun);
                return;
            }
            if (!"cc900".equals(dialect)) { System.err.println("Unknown dialect: " + dialect); System.exit(1); }
            AsmOptimizerCc900.run(inputPath, outputPath, passList, verbose, dryRun, preOptOutput);
            return;
        }
        if (passList != null) { System.err.println("--passes requires --dialect cc900"); System.exit(1); }

        List<String> lines = Files.readAllLines(Path.of(inputPath));
        int before = lines.size();
        AsmPatterns.EXTERNAL_SYMBOLS.set(collectIncludedSymbols(Path.of(inputPath), lines));

        if (preOptOutput != null && !dryRun) {
            Files.writeString(Path.of(preOptOutput), String.join("\n", lines) + "\n");
        }

        lines = runPasses(lines, verbose);
        if (stripComments) lines = compactAssemblyBlankLines(stripExplanatoryComments(lines));

        int after = lines.size();
        if (verbose) {
            System.err.printf("[AsmOptimizer] total: %d → %d lines (-%d)%n",
                    before, after, before - after);
        }

        if (!dryRun) {
            Files.writeString(Path.of(outputPath), String.join("\n", lines) + "\n");
        }
    }

    /** Lower-case identifiers referenced by `include`d files that sit next to the
     *  input (generated data such as `--data-output` tables may hold function
     *  addresses). Returns null when an include cannot be read, which disables
     *  whole-module address-not-taken proofs. System includes from the assembler's
     *  include path (../asm) are resolved too. */
    static Set<String> collectIncludedSymbols(Path asm, List<String> lines) {
        Set<String> out = new HashSet<>();
        Path dir = asm.toAbsolutePath().getParent();
        Pattern inc = Pattern.compile("^\\s*include\\s+\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
        Pattern ident = Pattern.compile("(?<![\\w.$])_[\\w$]+");
        for (String l : lines) {
            Matcher m = inc.matcher(l);
            if (!m.find()) continue;
            Path p = dir.resolve(m.group(1));
            if (!Files.exists(p) && dir.getParent() != null) p = dir.getParent().resolve("asm").resolve(m.group(1));
            if (!Files.exists(p)) return null;
            try {
                for (String il : Files.readAllLines(p, java.nio.charset.StandardCharsets.ISO_8859_1)) {
                    String code = il.split(";", 2)[0];
                    Matcher im = ident.matcher(code);
                    while (im.find()) out.add(im.group().toLowerCase(Locale.ROOT));
                }
            } catch (IOException e) {
                return null;
            }
        }
        return out;
    }

    static List<String> stripExplanatoryComments(List<String> lines) {
        var out = new ArrayList<String>();
        for (String line : lines) {
            String trimmed = line.stripLeading();
            if (trimmed.startsWith("; register-bank-abi:") || trimmed.startsWith("; stack-pointer-abi:")
                    || trimmed.startsWith("; function-abi:")
                    || trimmed.startsWith(AsmOptimizerRegisterParameters.STACK_ARGS)
                    || trimmed.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)
                    || trimmed.equals("; experimental-loop-register-allocation")
                    || trimmed.startsWith(PROTECTED_BEGIN) || trimmed.startsWith(PROTECTED_END)
                    || trimmed.startsWith("; struct-padding")) {
                out.add(line);
                continue;
            }
            char quote = 0;
            int comment = -1;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (quote != 0) { if (c == quote) quote = 0; }
                else if (c == '\'' || c == '"') quote = c;
                else if (c == ';') { comment = i; break; }
            }
            if (comment < 0) out.add(line);
            else if (!line.substring(0, comment).isBlank()) out.add(line.substring(0, comment).stripTrailing());
        }
        return out;
    }

    static List<String> compactAssemblyBlankLines(List<String> lines) {
        var out = new ArrayList<String>();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).isBlank()) { out.add(lines.get(i)); continue; }
            int next = i + 1;
            while (next < lines.size() && lines.get(next).isBlank()) next++;
            if (!out.isEmpty() && next < lines.size()
                    && (lines.get(next).strip().matches("_[\\w.$]+:")
                        || lines.get(next).startsWith(PROTECTED_BEGIN))) out.add("");
            i = next - 1;
        }
        return out;
    }

    static List<String> runPasses(List<String> lines, boolean verbose) {
        return runPasses(lines, verbose, null);
    }

    /** @param onlyPasses when non-null, only passes with these exact names run (in pipeline order). */
    static List<String> runPasses(List<String> lines, boolean verbose, Set<String> onlyPasses) {
        // Legacy passes do not model incoming scratch lanes. A converted module
        // is final output, including on a second standalone optimizer invocation.
        if (lines.stream().anyMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS))) {
            if (verbose) System.err.println("[AsmOptimizer] register-parameter output already finalized");
            return new ArrayList<>(lines);
        }
        if (lines.contains("; experimental-loop-register-allocation") && protectedFunctions(lines).isEmpty()) {
            System.err.println("[AsmOptimizer] old experimental output without function fences: leaving unchanged");
            return new ArrayList<>(lines);
        }
        if (!protectedFunctions(lines).isEmpty())
            System.err.println("[AsmOptimizer] optimizing legacy code and global passes inside experimental functions");
        // global=true includes fenced functions; locality alone does not establish semantic safety.
        // functionLocal=true marks strictly intra-procedural passes that never inspect other functions.
        record Pass(String name, java.util.function.UnaryOperator<List<String>> fn, boolean global, boolean functionLocal) {
            Pass(String name, java.util.function.UnaryOperator<List<String>> fn) { this(name, fn, false, false); }
            Pass(String name, java.util.function.UnaryOperator<List<String>> fn, boolean global) { this(name, fn, global, false); }
        }
        List<Pass> passes = List.of(
            new Pass("scheduleIndependentAddressComputations", AsmPatterns::scheduleIndependentAddressComputations, true),
            new Pass("removeUnreferencedLabels[1]",  AsmOptimizer::removeUnreferencedLabels),
            new Pass("peepholeEliminate",            AsmOptimizer::peepholeEliminate, true, true),
            new Pass("eliminateRedundantRegReload",  AsmOptimizer::eliminateRedundantRegReload, false, true),
            new Pass("foldAddSubToIncDec",           linesForPass -> foldAddSubToIncDec(linesForPass, false), false, true),
            new Pass("foldImmLoadThroughAcc",        AsmOptimizer::foldImmLoadThroughAcc, false, true),
            new Pass("eliminateDeadWaZeroBeforeExtz",AsmOptimizer::eliminateDeadWaZeroBeforeExtz, false, true),
            new Pass("eliminateUnreadPrivateStores", AsmOptimizer::eliminateUnreadPrivateStores, false, true),
            new Pass("eliminateRedundantXorWW",      AsmOptimizer::eliminateRedundantXorWW, false, true),
            new Pass("eliminateClearsBeforeCalleeClear", AsmOptimizer::eliminateClearsBeforeCalleeClear, true),
            new Pass("eliminateByteMasksBeforeExtz", AsmOptimizer::eliminateByteMasksBeforeExtz, false, true),
            new Pass("simplifyByteMaskChains", AsmPatterns::simplifyByteMaskChains, true, true),
            // mergeConsecutiveShifts: RE-ENABLED. Collapses runs of same-reg shifts
            // into minimal count-1..16 instructions (0=>16 nibble, emitted as literal 16;
            // asl rejects a literal 0). The earlier revert was an implementation defect:
            // the decomposer capped chunks at 8, so `sra 8; sra 8` (>>16) re-expanded to
            // the same two instrs and never merged, while the single-instr `sra 16` form
            // DOES render correctly on real MODE7 hardware (confirmed by hand-merge).
            // Flags are guarded dead before merging. See memory asl-shift-count-write-16-not-0.
            new Pass("mergeConsecutiveShifts",       AsmOptimizer::mergeConsecutiveShifts, false, true),
            // Historical track/color/bounds windows are intentionally not run:
            // their exact game sequence is not a liveness or aliasing proof.
            new Pass("foldRestoredSingleBitTests", AsmPatterns::foldRestoredSingleBitTests, false, true),
            new Pass("removeRedundantExtz",          AsmOptimizer::removeRedundantExtz, false, true),
            new Pass("foldReloadIntoAluMemOperand",  AsmOptimizer::foldReloadIntoAluMemOperand, false, true),
            new Pass("foldPushImmediate",            AsmOptimizer::foldPushImmediate, false, true),
            new Pass("simplifyZeroCompareBranches",  AsmOptimizer::simplifyZeroCompareBranches, false, true),
            new Pass("foldStackLoadMovePairs",       AsmOptimizer::foldStackLoadMovePairs, true, true),
            new Pass("removeRedundantOrAfterAnd",    AsmOptimizer::removeRedundantOrAfterAndForZeroBranch, false, true),
            new Pass("removeUnreferencedLabels[2]",  AsmOptimizer::removeUnreferencedLabels),
            new Pass("eliminateRedundantRegLoads",   AsmOptimizer::eliminateRedundantRegLoads, false, true),
            new Pass("removeUnusedFrame",            AsmOptimizer::removeUnusedFrame, false, true),
            new Pass("foldAluRegisterRoundtrip",  AsmOptimizer::foldXhlAccumulatorRoundtrip, true, true),
            new Pass("eliminateRegisterRoundtrip",   AsmOptimizer::eliminateRegisterRoundtrip, true, true),
            new Pass("foldAluReloadRoundtrip",      AsmOptimizer::foldXhlLoadAddRoundtrip, true, true),
            new Pass("foldSpillReloadAdd",           AsmOptimizer::foldSpillReloadAdd, true, true),
            new Pass("foldImmediateAluStore",       AsmOptimizer::foldXhlImmAddToMem, true, true),
            new Pass("invertCondJumpPair",           AsmOptimizer::invertCondJumpPair, true, true),
            new Pass("eliminateUnreadPrivateStores[2]", AsmOptimizer::eliminateUnreadPrivateStores, false, true),
            new Pass("eliminateOverwrittenSpills", AsmOptimizer::eliminateOverwrittenSpills, false, true),
            new Pass("forwardPhiAccumulators", AsmOptimizer::forwardPhiAccumulators, false, true),
            new Pass("rescheduleAccumulatorCoordinates", AsmOptimizer::rescheduleAccumulatorCoordinates, false, true),
            new Pass("eliminateOverwrittenSpills[2]", AsmOptimizer::eliminateOverwrittenSpills, false, true),
            new Pass("foldShiftedWordSubtract", AsmOptimizer::foldShiftedWordSubtract, false, true),
            new Pass("fuseZeroExtendedByteLoads", AsmOptimizer::fuseZeroExtendedByteLoads, false, true),
            new Pass("foldDirectLoadCopies", AsmOptimizer::foldDirectLoadCopies, true, true),
            new Pass("foldSavedByteAddress", AsmOptimizer::foldSavedByteAddress, true, true),
            new Pass("foldCorpusIndexedLoads", AsmOptimizer::foldCorpusIndexedLoads, true, true),
            new Pass("foldSafeTailCalls", AsmOptimizerControlFlow::foldTailCalls, true),
            new Pass("removeDeadInstructions", AsmOptimizerControlFlow::removeDeadInstructions, true, true),
            new Pass("foldCorpusRegisterSwaps", AsmOptimizer::foldCorpusRegisterSwaps, true, true),
            new Pass("cleanupRegisterValuesAndSaves", AsmPatterns::cleanupRegisterValuesAndSaves, true),
            new Pass("removeUnusedIndexSaves", AsmOptimizer::removeUnusedIndexSaves, true),
            new Pass("promoteAllocatedFrameSlots", AsmOptimizer::promoteAllocatedFrameSlots, true),
            new Pass("compactAllocatedFrames[post-promotion]", AsmOptimizer::compactAllocatedFrames, true),
            new Pass("foldComputedRegisterCopies", AsmOptimizer::foldComputedRegisterCopies, true, true),
            new Pass("layoutPhiCopyBranches", AsmOptimizer::layoutPhiCopyBranches, true, true),
            new Pass("foldMasksThroughLogicalShifts", AsmPatterns::foldMasksThroughLogicalShifts, true, true),
            new Pass("narrowZeroExtendedByteShifts", AsmPatterns::narrowZeroExtendedByteShifts, true, true),
            new Pass("foldByteLoadsToHighLanes", AsmPatterns::foldByteLoadsToHighLanes, true, true),
            new Pass("foldHighByteWordOr", AsmPatterns::foldHighByteWordOr, true, true),
            new Pass("foldComparisonBooleanBranches", AsmOptimizerBooleanBranches::run, true),
            new Pass("branchOnMaterializedCondition", AsmOptimizerBooleanBranches::branchOnSetCondition, true, true),
            new Pass("reuseRegisterIndexedSymbolAddresses", AsmOptimizerAddressReuse::run, true),
            new Pass("foldPackedByteStackOr", AsmPatterns::foldPackedByteStackOr, true, true),
            new Pass("foldByteMemoryCounters", AsmPatterns::foldByteMemoryCounters, true, true),
            // Late allocation/address/mask passes expose dead lanes after the
            // earlier cleanup. Reuse its own fixed point rather than leaving
            // dead normalizations/reloads for a second standalone invocation.
            new Pass("cleanupRegisterValuesAndSaves[final]", AsmPatterns::cleanupRegisterValuesAndSaves, true),
            new Pass("foldAddSubToIncDec[final]", AsmOptimizer::foldAddSubToIncDec, true, true),
            new Pass("selectHighWordCopies", AsmPatterns::selectHighWordCopies, true),
            new Pass("selectFlagDeadMasks", AsmPatterns::selectFlagDeadMasks, true, true),
            new Pass("removeUnusedRegisterSaves[final]", AsmPatterns::removeUnusedRegisterSaves, true),
            new Pass("eliminateCallPrivateStores", AsmPatterns::eliminateCallPrivateStores, true),
            new Pass("cleanupRegisterValuesAndSaves[call-frames]", AsmPatterns::cleanupRegisterValuesAndSaves, true),
            new Pass("foldByteReturnCopies", AsmPatterns::foldByteReturnCopies, true),
            new Pass("allocateFreeOrdinaryRegisters", AsmOptimizerQAllocation::allocateOrdinary, true),
            new Pass("foldDirectLoadCopies[post-alloc]", AsmOptimizer::foldDirectLoadCopies, true, true),
            new Pass("foldCommutativeAluIntoReg", AsmPatterns::foldCommutativeAluIntoReg, true, true),
            new Pass("packByteHomesAndPointerRegions", AsmOptimizerBytePacking::run, true),
            new Pass("allocateLocalPointerRegions", AsmOptimizerPointerRegions::run, true),
            new Pass("allocateFreeQWords", AsmOptimizerQAllocation::run, true),
            // Frame recognizers must see the original allocation/cleanup pairs.
            new Pass("mergeConsecutiveImmediateOps", AsmOptimizer::mergeConsecutiveImmediateOps, true, true),
            new Pass("forwardOrdinaryBankCopySources", AsmPatterns::forwardOrdinaryBankCopySources, true, true),
            new Pass("foldImmediateBankCopies", AsmPatterns::foldImmediateBankCopies, true),
            new Pass("eliminateAvailableRegisterCopies[final]", AsmPatterns::eliminateAvailableRegisterCopies, true, true),
            new Pass("eliminateAvailableStackReloads[final]", AsmPatterns::eliminateAvailableStackReloads, true, true),
            new Pass("forwardStackStoresToFreeRegisters", AsmPatterns::forwardStackStoresToFreeRegisters, true, true),
            new Pass("foldDerivedTemporaries[late]", AsmOptimizerPointerRegions::foldDerivedTemporariesLate, true),
            new Pass("foldSymbolBaseStores[final]", AsmPatterns::foldSymbolBaseStores, true),
            new Pass("foldSingleUseSymbolOffsets", AsmPatterns::foldSingleUseSymbolOffsets, true),
            new Pass("eliminateUnreadCallFrameStores[final]", AsmPatterns::eliminateUnreadCallFrameStores, true),
            new Pass("foldRegisterBoundCounterCopies[final]", AsmPatterns::foldRegisterBoundCounterCopies, true),
            new Pass("foldCompareRegisterCopies[final]", AsmPatterns::foldCompareRegisterCopies, true),
            new Pass("eliminateLatePointerReloads[final]", AsmPatterns::eliminateLatePointerReloads, true),
            new Pass("foldImmediateMemoryStores[final]", AsmPatterns::foldImmediateMemoryStores, true),
            new Pass("foldDeadStackRoundtrips[final]", AsmPatterns::foldDeadStackRoundtrips, true, true),
            new Pass("rematerializeByteIndexedPointers", AsmPatterns::rematerializeByteIndexedPointers, true),
            new Pass("foldNarrowingShiftCopies", AsmPatterns::foldNarrowingShiftCopies, true),
            new Pass("mergeSeparatedStackAdjustments", AsmPatterns::mergeSeparatedStackAdjustments, true),
            new Pass("foldCopyThroughDeadTemporary", AsmPatterns::foldCopyThroughDeadTemporary, true),
            new Pass("foldByteCopyThroughDeadTemporary", AsmPatterns::foldByteCopyThroughDeadTemporary, true),
            new Pass("eliminateAvailableRegisterCopies[after-byte-copies]", AsmPatterns::eliminateAvailableRegisterCopies, true, true),
            new Pass("eliminateClearsBeforeCalleeClear[final]", AsmOptimizer::eliminateClearsBeforeCalleeClear, true),
            new Pass("foldDirectAndSwappedCompares", AsmPatterns::foldDirectAndSwappedCompares, true),
            new Pass("forwardStackStoresToFreeRegisters[after-compares]", AsmPatterns::forwardStackStoresToFreeRegisters, true, true),
            new Pass("hoistCommonBranchAddress", AsmOptimizerAddressReuse::hoistCommonBranchAddress, true),
            new Pass("foldLoadIntoImmediateCompare", AsmPatterns::foldLoadIntoImmediateCompare, true),
            new Pass("narrowDeadHighByteStackLoads", AsmPatterns::narrowDeadHighByteStackLoads, true, true),
            new Pass("forwardAvailableStackStores", AsmPatterns::forwardAvailableStackStores, true),
            new Pass("foldInPlaceCounterIncrements", AsmPatterns::foldInPlaceCounterIncrements, true),
            new Pass("strengthReduceStridedZeroLoops", AsmPatterns::strengthReduceStridedZeroLoops, true),
            new Pass("foldAdjacentStackReloads", AsmPatterns::foldAdjacentStackReloads, true, true),
            new Pass("foldAbsolutePointerStores", AsmPatterns::foldAbsolutePointerStores, true),
            new Pass("eliminateDeadByteMasks", AsmPatterns::eliminateDeadByteMasks, true),
            new Pass("foldAddSubToIncDec[cfg]", linesForPass -> foldAddSubToIncDec(linesForPass, true, true), true, true),
            new Pass("foldPackedByteLaneLoads", AsmPatterns::foldPackedByteLaneLoads, true),
            new Pass("eliminateRedundantLoads[late]", linesForPass -> Boolean.parseBoolean(System.getProperty("ngpc.repeatedRegisterCopies", "true"))
                ? AsmPatterns.eliminateRedundantLoads(linesForPass) : new ArrayList<>(linesForPass), true, true),
            new Pass("eliminateRepeatedRegisterCopies", AsmPatterns::eliminateRepeatedRegisterCopies, true, true),
            new Pass("promotePrivateByteSpillsToW", AsmPatterns::promotePrivateByteSpillsToW, true),
            new Pass("eliminateDeadPrivateStackStores", AsmPatterns::eliminateDeadPrivateStackStores, true),
            new Pass("foldLoadIntoImmediateCompare[late]", AsmPatterns::foldLoadIntoImmediateCompare, true),
            new Pass("compactPrivateLeafFrames[late]", AsmPatterns::compactPrivateLeafFrames, true),
            new Pass("foldImmediateAddIntoDisplacement", AsmPatterns::foldImmediateAddIntoDisplacement, true),
            new Pass("foldSingleUseSymbolOffsets[late]", AsmPatterns::foldSingleUseSymbolOffsets, true),
            new Pass("eliminateDeadZeroExtensions[late]", AsmPatterns::eliminateDeadZeroExtensions, true),
            new Pass("narrowLocalRegisterSaves", AsmPatterns::narrowLocalRegisterSaves, true, true),
            new Pass("forwardAvailablePointerCopy[late]", AsmPatterns::forwardAvailablePointerCopy, true),
            new Pass("promoteShortByteTempToW", AsmPatterns::promoteShortByteTempToW, true),
            new Pass("foldDeadLoadRegisterCopy", AsmPatterns::foldDeadLoadRegisterCopy, true),
            new Pass("foldIndirectAluOperand", AsmPatterns::foldIndirectAluOperand, true),
            new Pass("foldSignedByteExtendCompare", AsmPatterns::foldSignedByteExtendCompare, true),
            new Pass("eliminateKnownRegisterAssignments[late]", AsmPatterns::eliminateKnownRegisterAssignments, true),
            new Pass("strengthReduceContiguousFillLoops", AsmPatterns::strengthReduceContiguousFillLoops, true),
            new Pass("eliminateUnsignedAddOverflowCompare", AsmPatterns::eliminateUnsignedAddOverflowCompare, true),
            new Pass("eliminateDeadRegisterCopies[final]", AsmPatterns::eliminateDeadRegisterCopies, true),
            new Pass("narrowDeadUpperImmediateLoads", AsmPatterns::narrowDeadUpperImmediateLoads, true),
            new Pass("eliminateReturnSlotSpill", AsmPatterns::eliminateReturnSlotSpill, true),
            new Pass("forwardAvailableStackStores[late]", AsmPatterns::forwardAvailableStackStores, true),
            new Pass("foldDeadLoadRegisterCopy[pre-q]", AsmPatterns::foldDeadLoadRegisterCopy, true),
            new Pass("eliminateDeadPrivateStackStores[late]", AsmPatterns::eliminateDeadPrivateStackStores, true),
            new Pass("removeUnusedRegisterSaves[pre-q]", AsmPatterns::removeUnusedRegisterSaves, true),
            // Banked byte homes that no scratch register could take move to Q byte lanes of an already saved register.
            new Pass("allocateFreeQLanes", AsmOptimizerQAllocation::runLanes, true),
            new Pass("promoteBankStackSlots", AsmOptimizerQAllocation::promoteBankStackSlots, true),
            new Pass("promoteCc900StackSlots", AsmOptimizerCc900StackAlloc::run, true, true),
            new Pass("eliminateIncDecZeroComparisons", AsmPatterns::eliminateIncDecZeroComparisons, true),
            new Pass("expandCc900IndexedLda", AsmPatterns::expandCc900IndexedLda, true),
            new Pass("foldCc900SiblingAddresses", AsmPatterns::foldCc900SiblingAddresses, true),
            new Pass("threadCc900FlagEdges", AsmOptimizerCc900Passes::threadFlags, true),
            new Pass("reuseCc900IndexedAddresses", AsmOptimizerCc900Passes::reuseAddresses, true),
            new Pass("strengthReduceCc900IndexedLoops", AsmOptimizerCc900Passes::reduceLoops, true),
            new Pass("foldLoadIntoImmediateCompare[q-lanes]", AsmPatterns::foldLoadIntoImmediateCompare, true),
            new Pass("forwardOrdinaryBankCopySources[late]", AsmPatterns::forwardOrdinaryBankCopySources, true, true),
            new Pass("eliminateAvailableRegisterCopies[late]", AsmPatterns::eliminateAvailableRegisterCopies, true, true),
            new Pass("foldDirectAndSwappedCompares[late]", AsmPatterns::foldDirectAndSwappedCompares, true),
            new Pass("foldInPlaceCounterIncrements[late]", AsmPatterns::foldInPlaceCounterIncrements, true),
            new Pass("foldSingleUseSymbolOffsets[final]", AsmPatterns::foldSingleUseSymbolOffsets, true),
            new Pass("foldDeadRegisterCopyIntoUses", AsmPatterns::foldDeadRegisterCopyIntoUses, true),
            new Pass("foldKnownConstantRegisterCopies", AsmPatterns::foldKnownConstantRegisterCopies, true),
            new Pass("coalesceBytePairLoads", AsmPatterns::coalesceBytePairLoads, true),
            new Pass("eliminateDeadRegisterCopies[post-q]", AsmPatterns::eliminateDeadRegisterCopies, true),
            new Pass("eliminateKnownZeroExtensions[pre-sw]", AsmPatterns::eliminateKnownZeroExtensions, true),
            new Pass("coalesceCopiesWithReachingLoads", AsmPatterns::coalesceCopiesWithReachingLoads, true),
            new Pass("promoteFrameSlotsToSavedRegisters", AsmPatterns::promoteFrameSlotsToSavedRegisters, true),
            new Pass("removeUnusedRegisterSaves[late]", AsmPatterns::removeUnusedRegisterSaves, true),
            new Pass("colorPrivateFrameSlots", AsmPatterns::colorPrivateFrameSlots, true),
            new Pass("compactPrivateLeafFrames[final]", AsmPatterns::compactPrivateLeafFrames, true),
            new Pass("removeCallerDeadRegisterSaves[pre-sw]", AsmPatterns::removeCallerDeadRegisterSaves, true),
            new Pass("shrinkWrapEarlyExits", AsmOptimizer::shrinkWrapEarlyExits, true),
            new Pass("shrinkWrapDisjointPaths", AsmOptimizer::shrinkWrapDisjointPaths, true),
            new Pass("foldJumpToBareRet", AsmPatterns::foldJumpToBareRet, true, true),
            new Pass("foldMemoryAluRmw", AsmPatterns::foldMemoryAluRmw, true),
            new Pass("foldMemoryIncDecZeroTest", AsmPatterns::foldMemoryIncDecZeroTest, true),
            new Pass("foldCompareAllOnesToInc", AsmPatterns::foldCompareAllOnesToInc, true),
            new Pass("foldCommutativeStackOperands[late]", AsmPatterns::foldCommutativeStackOperands, true),
            new Pass("eliminateRedundantZeroTests", AsmPatterns::eliminateRedundantZeroTests, true),
            new Pass("regroupConstantStores", AsmPatterns::regroupConstantStores, true),
            new Pass("selectTier2Instructions", AsmPatterns::selectTier2Instructions, true),
            new Pass("branchOnMaterializedCondition[late]", AsmOptimizerBooleanBranches::branchOnSetCondition, true, true),
            new Pass("strengthReduceAffineLoopAddresses", AsmPatterns::strengthReduceAffineLoopAddresses, true),
            new Pass("rerollVramInitializationStores", AsmPatterns::rerollVramInitializationStores, true),
            new Pass("eliminateKnownZeroExtensions", AsmPatterns::eliminateKnownZeroExtensions, true),
            // Tier-2 selection turns flag-setting `and r16,0FFh` into flag-neutral EXTZ,
            // which is removable at a RET where the earlier AND was not.
            new Pass("eliminateDeadZeroExtensions[post-tier2]", AsmPatterns::eliminateDeadZeroExtensions, true),
            new Pass("foldDeadLoadRegisterCopy[late]", AsmPatterns::foldDeadLoadRegisterCopy, true),
            new Pass("inlineSingleLoadLeaves", AsmPatterns::inlineSingleLoadLeaves, true),
            new Pass("foldDeadLoadRegisterCopy[post-inline]", AsmPatterns::foldDeadLoadRegisterCopy, true),
            new Pass("foldDeadRegisterCopyIntoUses[late]", AsmPatterns::foldDeadRegisterCopyIntoUses, true),
            new Pass("foldRegisterHomeArithmetic", AsmPatterns::foldRegisterHomeArithmetic, true),
            new Pass("foldPushRegistersAndStack", AsmPatterns::foldPushRegistersAndStack, true, true),
            new Pass("rotateLoopBackedges", AsmOptimizer::rotateLoopBackedges, true, true),
            new Pass("removeCallerDeadRegisterSaves", AsmPatterns::removeCallerDeadRegisterSaves, true),
            // Forms the vendor compiler uses and this backend did not: memory push, single-bit memory
            // update, DJNZ. See docs/CC900_OPTIMIZATION.md ("Instruction forms").
            new Pass("foldPushMemory", AsmPatterns::foldPushMemory, true),
            new Pass("foldSingleBitMemory", AsmPatterns::foldSingleBitMemory, true),
            new Pass("foldAddSubToIncDec[final]", linesForPass -> foldAddSubToIncDec(linesForPass, true, true), true),
            new Pass("mergeDuplicateReturnTails", AsmPatterns::mergeDuplicateReturnTails, true),
            // Final encoding selection: do not hide canonical ADD frame adjustments
            // from earlier frame, allocation and save-removal analyses.
            new Pass("selectCompactStackAdjustments", AsmPatterns::selectCompactStackAdjustments, true),
            new Pass("colorPrivateFrameSlots[post-adj]", AsmPatterns::colorPrivateFrameSlots, true),
            new Pass("compactPrivateLeafFrames[post-adj]", AsmPatterns::compactPrivateLeafFrames, true),
            // Last: implicit pointer writes remain barriers to legacy passes.
            new Pass("foldRangeProvenRamMasks", AsmOptimizerUpperWord::foldRangeMasks, true, true),
            // Encoding-only narrowing must not hide word masks from EXTZ,
            // register-value, copy forwarding and dead-extension cleanup.
            new Pass("narrowHighByteLogicalImmediate", AsmOptimizer::narrowHighByteLogicalImmediate, true, true),
            new Pass("selectUpperWordImmediates", AsmOptimizerUpperWord::select, true, true),
            new Pass("narrowZeroLowImmediates", linesForPass -> AsmOptimizerPeepholes.narrowZeroLowImmediates(linesForPass, Map.of(), null), true),
            new Pass("foldMappedCopyDestination", AsmOptimizer::foldMappedCopyDestination, true, true),
            new Pass("foldAdjustedWordPush", AsmOptimizer::foldAdjustedWordPush, true, true),
            new Pass("foldBlockCopySetup", AsmOptimizerBlockCopy::fold, true),
            new Pass("narrowLocalRegisterSaves[final]", AsmPatterns::narrowLocalRegisterSaves, true, true),
            new Pass("narrowShrinkWrappedSaves", AsmPatterns::narrowShrinkWrappedSaves, true),
            new Pass("optimizeRegisterSaves", AsmOptimizerRegisterSaves::foldBankZero, false),
            new Pass("foldPeepholes", linesForPass -> AsmOptimizerPeepholes.fold(linesForPass, Map.of(), false), false),
            new Pass("removeDeadCarryOps", linesForPass -> AsmOptimizerPeepholes.removeDeadCarryOps(linesForPass, Map.of()), true),
            new Pass("mergeAdjacentShifts", linesForPass -> AsmOptimizerPeepholes.mergeAdjacentShifts(linesForPass, Map.of()), true),
            new Pass("mergeAdjacentIncDec", linesForPass -> AsmOptimizerPeepholes.mergeAdjacentIncDec(linesForPass, Map.of()), true),
            new Pass("narrowDeadUpperWordMasks", AsmOptimizerPeepholes::narrowDeadUpperWordMasks, true),
            new Pass("foldCancelingPtrDeltaMem", linesForPass -> AsmOptimizerPeepholes.foldCancelingPtrDeltaMem(linesForPass, Map.of()), true),
            new Pass("threadConditionalJumpTrampolines", AsmOptimizerJumpThreading::fold, true),
            new Pass("foldBranchesToRet", linesForPass -> AsmOptimizerControlFlow.foldBranchesToRet(linesForPass, true), false),
            new Pass("invertBranchOverJump", AsmOptimizerControlFlow::invertBranchOverJump, false),
            new Pass("removeFallthroughBranches", AsmOptimizerControlFlow::removeFallthroughBranches, false),
            new Pass("foldLabeledTailCalls", linesForPass -> AsmOptimizerControlFlow.foldTailCalls(linesForPass, true), false),
            new Pass("foldSmallAddressArithmetic", AsmOptimizerSmallAddressOps::fold, true),
            new Pass("foldAutoUpdateMemory", AsmPatterns::foldAutoUpdateMemory, true),
            new Pass("foldStridedAutoIncrementAndBlockCopy", AsmOptimizerAutoIncrement::fold, false),
            new Pass("foldCountedLoops", AsmOptimizerCountedLoops::fold, true),
            new Pass("unrollSmallLoops", linesForPass -> AsmOptimizerCountedLoops.unrollSmallLoops(linesForPass, Map.of()), true),
            new Pass("hoistImmediateFills", linesForPass -> AsmOptimizerAutoIncrement.hoistImmediateFills(linesForPass, Map.of()), true),
            new Pass("removeDeadPostIncrements", linesForPass -> AsmOptimizerAutoIncrement.removeDeadPostIncrements(linesForPass, Map.of()), true),
            new Pass("removeDeadRegisterWrites", linesForPass -> AsmOptimizerPeepholes.removeDeadRegisterWrites(linesForPass, Map.of()), true),
            new Pass("hoistLoopTableAddresses", AsmOptimizerLoopInvariants::fold, true),
            new Pass("splitCompactLoad32", AsmOptimizerPeepholes::splitCompactLoad32, true),
            new Pass("inlineSmallFunctions", AsmOptimizerSmallFunctions::run, true),
            new Pass("passRegisterParameters", AsmOptimizerRegisterParameters::run, true),
            new Pass("foldEpilogueTailCalls", AsmOptimizerControlFlow::foldEpilogueTailCalls, true),
            new Pass("inlineSmallFunctions[cc900]", AsmOptimizerSmallFunctions::runCc900, true),
            new Pass("shortenLocalCalls", AsmOptimizer::shortenLocalCalls, true),
            new Pass("relaxLocalTransfers", AsmOptimizerRelativeTransfers::fold, true)
        );

        if (onlyPasses != null) {
            Set<String> known = new HashSet<>();
            for (Pass p : passes) known.add(p.name());
            for (String name : onlyPasses)
                if (!known.contains(name)) throw new IllegalArgumentException("unknown optimizer pass: " + name);
            passes = passes.stream().filter(p -> onlyPasses.contains(p.name())).toList();
        }

        boolean timePasses = Boolean.getBoolean("ngpc.timePasses");
        boolean parallelOpt = Boolean.parseBoolean(System.getProperty("ngpc.parallelOpt", "true"));
        for (int idx = 0; idx < passes.size(); ) {
            Pass p = passes.get(idx);
            if (parallelOpt && p.functionLocal() && lines.size() >= 1000) {
                int endIdx = idx + 1;
                while (endIdx < passes.size() && passes.get(endIdx).functionLocal()) endIdx++;
                FunctionSplit split = splitFunctions(lines);
                if (split != null && split.functions().size() >= 2) {
                    int batchLen = endIdx - idx;
                    List<Pass> batch = passes.subList(idx, endIdx);
                    long t0 = timePasses ? System.nanoTime() : 0L;
                    int beforeAll = lines.size();
                    List<String> headerMarkers = split.headerMarkers();
                    int markerCount = headerMarkers.size();
                    List<List<String>> optimized = split.functions().parallelStream().map(chunk -> {
                        boolean isFenced = !chunk.isEmpty() && chunk.get(0).startsWith(PROTECTED_BEGIN);
                        List<String> cur = new ArrayList<>(chunk.size() + markerCount);
                        cur.addAll(headerMarkers);
                        cur.addAll(chunk);
                        for (Pass bp : batch) {
                            if (isFenced && !bp.global()) continue;
                            cur = keepEncodable(bp.name(), cur, bp.fn().apply(cur));
                        }
                        return cur.subList(markerCount, cur.size());
                    }).toList();
                    lines = split.reassemble(optimized);
                    if (timePasses) {
                        long ms = (System.nanoTime() - t0) / 1_000_000L;
                        if (ms >= 20) System.err.printf("[time] %5d ms  [parallel x%d: %s..%s] (%d -> %d)%n",
                            ms, batchLen, batch.get(0).name(), batch.get(batchLen - 1).name(), beforeAll, lines.size());
                    }
                    if (verbose && lines.size() != beforeAll) {
                        System.err.printf("[AsmOptimizer] %-40s %d → %d (-%d)%n",
                            batch.get(0).name() + (batchLen > 1 ? ".." + batch.get(batchLen - 1).name() : ""),
                            beforeAll, lines.size(), beforeAll - lines.size());
                    }
                    idx = endIdx;
                    continue;
                }
            }
            int before = lines.size();
            long t0 = timePasses ? System.nanoTime() : 0L;
            List<String> prior = lines;
            lines = p.name().startsWith("removeUnreferencedLabels")
                ? removeLabelsOutsideProtected(lines, p.fn())
                : p.global()
                    ? p.fn().apply(lines)
                    : optimizeUnprotected(lines, p.fn());
            lines = keepEncodable(p.name(), prior, lines);
            if (timePasses) {
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                if (ms >= 20) System.err.printf("[time] %5d ms  %-44s (%d -> %d)%n", ms, p.name(), before, lines.size());
            }
            if (verbose && lines.size() != before) {
                System.err.printf("[AsmOptimizer] %-40s %d → %d (-%d)%n",
                        p.name(), before, lines.size(), before - lines.size());
            }
            idx++;
        }
        return lines;
    }

    /** A pass result that introduces an instruction no TLCS-900 encoding exists for (see
     *  {@link AsmPatterns#unencodableRegisterForm}) is discarded: the input is kept unchanged. */
    static List<String> keepEncodable(String pass, List<String> before, List<String> after) {
        if (after == before) return after;
        int bSize = before.size(), aSize = after.size();
        int lo = 0, minSize = Math.min(bSize, aSize);
        while (lo < minSize && Objects.equals(before.get(lo), after.get(lo))) lo++;
        int bHi = bSize - 1, aHi = aSize - 1;
        while (bHi >= lo && aHi >= lo && Objects.equals(before.get(bHi), after.get(aHi))) { bHi--; aHi--; }
        if (lo > aHi) return after;
        boolean sameSpan = (bHi - lo) == (aHi - lo);
        Map<String, Integer> old = new HashMap<>((bHi - lo + 1) * 2);
        for (int i = lo; i <= bHi; i++) {
            String bl = before.get(i);
            if (sameSpan && Objects.equals(bl, after.get(i))) continue;
            old.merge(bl, 1, Integer::sum);
        }
        for (int i = lo; i <= aHi; i++) {
            String l = after.get(i);
            if (sameSpan && Objects.equals(before.get(i), l)) continue;
            Integer n = old.get(l);
            if (n != null && n > 0) { old.put(l, n - 1); continue; }
            if (AsmPatterns.unencodableRegisterForm(l)) {
                System.err.println("[AsmOptimizer] " + pass + ": discarded, it produced unencodable `" + l.strip() + "`");
                return before;
            }
        }
        return after;
    }

    record FunctionSplit(List<String> preamble, List<List<String>> functions, List<String> epilogue, List<String> headerMarkers) {
        List<String> reassemble(List<List<String>> optimized) {
            int total = preamble.size() + epilogue.size();
            for (List<String> fn : optimized) total += fn.size();
            List<String> out = new ArrayList<>(total);
            out.addAll(preamble);
            for (List<String> fn : optimized) out.addAll(fn);
            out.addAll(epilogue);
            return out;
        }
    }

    static FunctionSplit splitFunctions(List<String> lines) {
        int n = lines.size();
        List<Integer> boundaries = new ArrayList<>();
        boolean inFence = false;
        int epilogueStart = n;
        for (int i = 0; i < n; i++) {
            String line = lines.get(i);
            if (!inFence) {
                if (line.startsWith(PROTECTED_BEGIN)) {
                    boundaries.add(i);
                    inFence = true;
                } else if (AsmPatterns.isGlobalLabelRaw(line)) {
                    boundaries.add(i);
                } else if (AsmPatterns.coreLower(line).equals("end")) {
                    epilogueStart = i;
                    break;
                }
            } else if (line.startsWith(PROTECTED_END)) {
                inFence = false;
            }
        }
        if (inFence || boundaries.size() < 2) return null;
        int firstStart = boundaries.get(0);
        List<String> preamble = lines.subList(0, firstStart);
        List<String> markers = new ArrayList<>(3);
        if (lines.contains(AsmPatterns.BANK_ZERO_ABI)) markers.add(AsmPatterns.BANK_ZERO_ABI);
        if (lines.contains(AsmPatterns.PARTIAL_MODULE_MARKER)) markers.add(AsmPatterns.PARTIAL_MODULE_MARKER);
        if (lines.contains("; experimental-loop-register-allocation")) markers.add("; experimental-loop-register-allocation");
        List<List<String>> functions = new ArrayList<>(boundaries.size());
        for (int b = 0; b < boundaries.size(); b++) {
            int from = boundaries.get(b);
            int to = b + 1 < boundaries.size() ? boundaries.get(b + 1) : epilogueStart;
            functions.add(lines.subList(from, to));
        }
        List<String> epilogue = lines.subList(epilogueStart, n);
        return new FunctionSplit(preamble, functions, epilogue, markers);
    }

    static final String PROTECTED_BEGIN = "; experimental-register-function-begin ";
    static final String PROTECTED_END = "; experimental-register-function-end ";
    record ProtectedFunction(int start, int end, String name) {}

    // Translation-time cleanup, before standalone optimization. The compiler's
    // allocator uses the fixed current-bank-0 ABI; absolute banks 1/2 are disjoint.
    // Helper effects are checked using the complete generated module here, so
    // standalone fence-local optimization does not depend on outside context.
    static List<String> removeUnusedAllocatedBankSaves(List<String> lines) {
        return rewriteAllocatedContexts(lines, false);
    }

    /** Repack only private, nonescaping outer frames of allocated functions.
     * Four-byte cells retain alignment; accesses from nested contexts are mapped
     * using their proven stack delta, not their textual displacement.
     */
    static List<String> compactAllocatedFrames(List<String> lines) {
        return rewriteAllocatedContexts(lines, true);
    }

    /** Forward an outer counter without changing its outgoing accumulator or
     * compare flags. The speculative exit-side counter must die before a read.
     * Keep LD XWA,counter: deleting it would need a separate ABI/live-out proof.
     */
    static List<String> forwardAllocatedCounters(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        List<String> module = lines.stream().map(AsmPatterns::stripComment).filter(l -> !l.isEmpty()).toList();
        Map<String, Integer> moduleTokenLines = AsmPatterns.countIdentLines(module, false);
        List<ProtectedFunction> functions = protectedFunctions(lines);
        for (int fi = functions.size() - 1; fi >= 0; fi--) {
            ProtectedFunction function = functions.get(fi);
            List<Integer> positions = new ArrayList<>();
            List<String> code = new ArrayList<>();
            for (int i = function.start + 1; i < function.end - 1; i++) {
                String core = AsmPatterns.stripComment(out.get(i));
                if (!core.isEmpty()) { positions.add(i); code.add(core); }
            }
            int frameLine = 1, saves = 0;
            while (frameLine < code.size() && code.get(frameLine).startsWith("push ")) { frameLine++; saves++; }
            if (frameLine >= code.size()) continue;
            Matcher frame = Pattern.compile("add xsp, -(\\d+)").matcher(code.get(frameLine));
            int end = code.size() - saves - 2;
            if (!frame.matches() || end <= frameLine || !code.get(end).equals("add xsp, " + frame.group(1))) continue;
            int bytes = Integer.parseInt(frame.group(1));
            Map<Integer, Integer> depths = contextDepths(code, frameLine + 1, end, module, moduleTokenLines);
            if (depths == null) continue;
            Pattern copy = Pattern.compile("ld xwa, (x(?:bc|de|hl|ix|iy|iz))");
            for (int i = end - 7; i > frameLine; i--) {
                Matcher load = copy.matcher(code.get(i));
                if (!load.matches() || !code.get(i + 1).equals("add xwa, 1")) continue;
                String counter = load.group(1);
                Matcher store = Pattern.compile("ld \\(xsp\\+(\\d+)\\), xwa").matcher(code.get(i + 2));
                Matcher compare = Pattern.compile("cp xwa, (\\w+)").matcher(code.get(i + 3));
                Matcher branch = Pattern.compile("(?:jr|jrl) (\\w+), (\\.[\\w.$]+)").matcher(code.get(i + 4));
                if (!store.matches() || !compare.matches() || !branch.matches()) continue;
                boolean indirect = code.get(i + 5).equals("ld xwa, (xsp+" + store.group(1) + ")")
                    && code.get(i + 6).equals("ld " + counter + ", xwa");
                if (!(indirect || code.get(i + 5).equals("ld " + counter + ", (xsp+" + store.group(1) + ")"))) continue;
                int backedge = i + (indirect ? 7 : 6);
                if (backedge >= end || !code.get(backedge).matches("(?:jr|jrl) \\.[\\w.$]+")) continue;
                int target = code.indexOf(branch.group(2) + ":");
                if (target < 0 || !Ir2Tlcs900.registerLanesDeadFrom(code, target + 1, counter, -1)) continue;
                // No control-flow entry may bypass the original producer/compare.
                int slot = Integer.parseInt(store.group(1)) + depths.get(i + 2);
                if (slot < 0 || slot + 4 > bytes) continue;
                boolean safe = true;
                for (int j = frameLine + 1; j < end; j++) {
                    Matcher refs = Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(code.get(j));
                    while (refs.find()) {
                        int offset = Integer.parseInt(refs.group(1)) + depths.get(j);
                        int width = contextMemoryBytes(code.get(j));
                        if (width == 0 || offset < slot + 4 && offset + width > slot && j != i + 2 && j != i + 5) safe = false;
                    }
                }
                if (!safe) continue;
                out.set(positions.get(i), "\tadd " + counter + ", 1");
                out.set(positions.get(i + 1), "\tld xwa, " + counter);
                out.set(positions.get(i + 3), "\tcp " + counter + ", " + compare.group(1));
                if (indirect) out.remove((int) positions.get(i + 6));
                out.remove((int) positions.get(i + 5));
                out.remove((int) positions.get(i + 2));
                // Recompute positions and stack analysis before another candidate.
                return forwardAllocatedCounters(out);
            }
        }
        return out;
    }

    /** Merge a closed terminal allocator context into its enclosing callee frame.
     * The prefix is straight-line and the suffix is only the mirrored epilogue;
     * no outer value is needed after the region. Keep local slots disjoint until
     * the ordinary allocated-frame compactor proves which bytes can be removed. */
    static List<String> mergeTerminalLoopContext(List<String> lines) {
        if (!Boolean.parseBoolean(System.getProperty("ngpc.mergeLoopContext", "true"))) return new ArrayList<>(lines);
        Pattern slot = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        Pattern framePattern = Pattern.compile("\\tadd xsp, -(\\d+)\\t; frame: \\d+ bytes");
        Pattern innerPattern = Pattern.compile("\\tadd xsp, -(\\d+)\\t; experimental loop frame");
        for (ProtectedFunction function : protectedFunctions(lines)) {
            // A nonvoid epilogue may still consume its restored accumulator.
            if (lines.subList(function.start, Math.min(function.start + 5, function.end)).stream()
                    .noneMatch(s -> s.equals("; function-abi: return=void clobbers=xwa,xhl"))) continue;
            int outer = function.start + 2;
            while (outer < function.end && (lines.get(outer).strip().startsWith(";")
                    || lines.get(outer).matches("\\tpush \\w+"))) outer++;
            if (outer >= function.end) continue;
            Matcher outerMatch = framePattern.matcher(lines.get(outer));
            if (!outerMatch.matches()) continue;
            int outerBytes = Integer.parseInt(outerMatch.group(1));
            List<String> outerSaved = new ArrayList<>();
            for (int i = function.start + 2; i < outer; i++)
                if (lines.get(i).startsWith("\tpush ")) outerSaved.add(lines.get(i).substring(6));
            int inner = outer + 1;
            while (inner < function.end && !innerPattern.matcher(lines.get(inner)).matches()) inner++;
            if (inner >= function.end) continue;
            int innerBytes = Integer.parseInt(innerPattern.matcher(lines.get(inner)).replaceAll("$1"));
            int first = inner;
            while (first > outer && lines.get(first - 1).matches("\\tpush \\w+")) first--;
            List<String> innerSaved = new ArrayList<>();
            for (int i = first; i < inner; i++) innerSaved.add(lines.get(i).substring(6));
            if (innerSaved.isEmpty() || innerSaved.stream().anyMatch(r -> contextRegisterBytes(r) != 4)) continue;
            int end = inner + 1;
            while (end < function.end && !lines.get(end).equals(LoopRegisterAllocator.CONTEXT_END)) end++;
            int pops = end - innerSaved.size(), release = pops - 1;
            if (end >= function.end || release <= inner || !lines.get(release).equals("\tadd xsp, " + innerBytes)) continue;
            boolean safe = true;
            for (int i = 0; i < innerSaved.size(); i++)
                if (!lines.get(pops + i).equals("\tpop " + innerSaved.get(innerSaved.size() - 1 - i))) safe = false;
            int outerRelease = end + 1;
            while (outerRelease < function.end && (lines.get(outerRelease).endsWith(":")
                    || lines.get(outerRelease).strip().startsWith(";")
                    || lines.get(outerRelease).matches("\\tjrl \\.[\\w.$]+"))) outerRelease++;
            if (outerRelease >= function.end || !lines.get(outerRelease).equals("\tadd xsp, " + outerBytes + "\t; free frame")) continue;
            // Only jumps to labels in this suffix are allowed: no bypass or reentry.
            Set<String> suffixLabels = new HashSet<>();
            for (int i = end + 1; i < outerRelease; i++) if (lines.get(i).endsWith(":"))
                suffixLabels.add(lines.get(i).substring(0, lines.get(i).length() - 1));
            for (int i = end + 1; i < outerRelease; i++) if (lines.get(i).startsWith("\tjrl ")
                    && !suffixLabels.contains(lines.get(i).substring(5))) safe = false;
            int tail = outerRelease + 1;
            for (int i = outerSaved.size() - 1; i >= 0; i--)
                if (tail >= function.end || !lines.get(tail++).equals("\tpop " + outerSaved.get(i))) safe = false;
            if (tail >= function.end || !lines.get(tail).equals("\tret")) continue;
            for (int i = tail + 1; i < function.end; i++)
                if (!lines.get(i).isBlank() && !lines.get(i).startsWith(PROTECTED_END)) safe = false;
            for (int i = outer + 1; i < first; i++) {
                String code = lines.get(i).split(";", 2)[0].strip();
                if (code.isEmpty() || code.endsWith(":")) continue;
                if (code.startsWith("jrl ") && first > outer + 1
                        && lines.get(first - 1).equals(code.substring(4) + ":")) continue;
                if (!code.matches("(?:ld|lda|add|sub|and|or|xor|sla|srl|sra|extz|exts|cp|inc|dec) .+")) safe = false;
                if (slot.matcher(code).replaceAll("").matches(".*\\b(?:xsp|sp|qsp|sr|rfp|f)\\b.*")) safe = false;
            }
            int innerSaveBytes = 4 * innerSaved.size();
            Set<String> regionLabels = new HashSet<>();
            for (int i = inner + 1; i < release; i++) if (lines.get(i).endsWith(":"))
                regionLabels.add(lines.get(i).substring(0, lines.get(i).length() - 1));
            // Region labels have no additional entry/address-taking references.
            for (String label : regionLabels) {
                Pattern reference = Pattern.compile("(?<![\\w.$])" + Pattern.quote(label) + "(?![\\w.$])");
                for (int i = 0; i < lines.size(); i++) if ((i <= inner || i >= release)
                        && reference.matcher(lines.get(i).split(";", 2)[0]).find()) safe = false;
            }
            for (int i = inner + 1; i < release; i++) {
                String code = lines.get(i).split(";", 2)[0].strip();
                if (code.isEmpty() || code.endsWith(":")) continue;
                if (code.startsWith("jrl ")) {
                    String target = code.substring(code.lastIndexOf(' ') + 1);
                    if (!regionLabels.contains(target)) safe = false;
                } else if (!code.matches("(?:ld|lda|add|sub|and|or|xor|sla|srl|sra|extz|exts|cp|bit|scc|inc|dec) .+")) safe = false;
                if (slot.matcher(code).replaceAll("").matches(".*\\b(?:xsp|sp|qsp|sr|rfp|f)\\b.*")) safe = false;
                Matcher refs = slot.matcher(code);
                while (refs.find()) {
                    int offset = Integer.parseInt(refs.group(1)), width = contextMemoryBytes(code);
                    if (width == 0 || offset < innerBytes && offset + width > innerBytes
                            || offset >= innerBytes && offset < innerBytes + innerSaveBytes) safe = false;
                }
            }
            if (!safe) continue;
            List<String> flagCode = lines.subList(function.start + 1, function.end - 1).stream()
                .map(s -> s.split(";", 2)[0].strip()).filter(s -> !s.isEmpty()).toList();
            for (int i = 0; i < flagCode.size() && safe; i++)
                if (flagCode.get(i).matches("add xsp, -?\\d+")) safe = stackFlagsDeadAfter(flagCode, i);
            if (!safe) continue;
            List<String> mergedSaved = new ArrayList<>(outerSaved);
            for (String reg : innerSaved) {
                if (reg.equals("xwa") || reg.equals("xhl")) continue; // void ABI scratch
                Map<String, Integer> aliases = registerLanes(reg);
                int found = -1;
                for (int i = 0; i < mergedSaved.size(); i++) if (aliases.containsKey(mergedSaved.get(i))) {
                    if (found >= 0) { safe = false; break; }
                    found = i;
                }
                if (found < 0) mergedSaved.add(reg); else mergedSaved.set(found, reg);
            }
            if (!safe || outerSaved.stream().anyMatch(r -> contextRegisterBytes(r) == 0)) continue;
            int growth = mergedSaved.stream().mapToInt(AsmOptimizer::contextRegisterBytes).sum()
                - outerSaved.stream().mapToInt(AsmOptimizer::contextRegisterBytes).sum();
            List<String> result = new ArrayList<>(lines.subList(0, function.start + 2));
            for (int i = function.start + 2; i < outer; i++) if (!lines.get(i).startsWith("\tpush ")) result.add(lines.get(i));
            for (String reg : mergedSaved) result.add("\tpush " + reg);
            int mergedFrame = outerBytes + innerBytes;
            result.add("\tadd xsp, -" + mergedFrame + "\t; frame: " + mergedFrame + " bytes");
            for (int i = outer + 1; i < first; i++) {
                String line = shiftContextSlots(lines.get(i), outerBytes, growth);
                result.add(shiftContextSlots(line, 0, innerBytes));
            }
            for (int i = inner + 1; i < release; i++) {
                String line = shiftContextSlots(lines.get(i), innerBytes + innerSaveBytes + outerBytes, growth);
                result.add(shiftContextSlots(line, innerBytes + innerSaveBytes, -innerSaveBytes));
            }
            result.addAll(lines.subList(end + 1, outerRelease));
            result.add("\tadd xsp, " + mergedFrame + "\t; free frame");
            for (int i = mergedSaved.size() - 1; i >= 0; i--) result.add("\tpop " + mergedSaved.get(i));
            result.addAll(lines.subList(tail, lines.size()));
            return mergeTerminalLoopContext(result);
        }
        return new ArrayList<>(lines);
    }

    private static String shiftContextSlots(String line, int threshold, int adjustment) {
        Matcher refs = Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(line);
        StringBuilder patched = new StringBuilder();
        while (refs.find()) {
            int offset = Integer.parseInt(refs.group(1));
            refs.appendReplacement(patched, "(xsp+" + (offset >= threshold ? offset + adjustment : offset) + ")");
        }
        refs.appendTail(patched);
        return patched.toString();
    }

    /** Drop allocator-context saves of registers dead after the context in the
     * enclosing function, shifting the context's enclosing-frame accesses.
     * RET reads every register (except XWA/XHL of void functions); RETI, unknown
     * instructions, calls and jumps read everything.
     */
    static List<String> trimAllocatedLoopSaves(List<String> lines, Set<String> voidFunctions) {
        List<String> out = new ArrayList<>(lines);
        List<String> module = lines.stream().map(l -> l.split(";", 2)[0].strip()).filter(l -> !l.isEmpty()).toList();
        boolean division = divisionPreservesBank(module) && divisionUsesPrivateStack(module);
        Pattern frameAdd = Pattern.compile("\\tadd xsp, -(\\d+)\\t; experimental loop frame");
        Pattern slot = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        for (ProtectedFunction function : protectedFunctions(out)) {
            for (int frame = function.start + 1; frame < function.end; frame++) {
                String frameLine = out.get(frame);
                int bytes;
                Matcher sized = frameAdd.matcher(frameLine);
                if (sized.matches()) bytes = Integer.parseInt(sized.group(1));
                else if (frameLine.equals("\t; experimental loop frame: 0 bytes")) bytes = 0;
                else continue;
                int first = frame;
                while (out.get(first - 1).matches("\\tpush \\w+")) first--;
                List<String> saved = new ArrayList<>();
                for (int i = first; i < frame; i++) saved.add(out.get(i).substring(6));
                int end = frame + 1;
                while (end < function.end && !out.get(end).equals(LoopRegisterAllocator.CONTEXT_END)) end++;
                int pops = end - saved.size();
                if (saved.isEmpty() || end >= function.end || pops <= frame) continue;
                boolean mirrored = saved.stream().allMatch(r -> contextRegisterBytes(r) == 4);
                for (int i = 0; i < saved.size() && mirrored; i++)
                    mirrored = out.get(pops + i).equals("\tpop " + saved.get(saved.size() - 1 - i));
                int bodyEnd = bytes == 0 ? pops : pops - 1;
                if (!mirrored || bytes != 0 && !out.get(bodyEnd).equals("\tadd xsp, " + bytes)) continue;
                int saveBytes = 4 * saved.size();
                boolean simple = true;
                for (int i = frame + 1; i < bodyEnd && simple; i++) {
                    String code = out.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                    if (code.isEmpty() || code.endsWith(":")) continue;
                    if (code.matches("(?:push|pop|call) .*|ret|reti")
                            || slot.matcher(code).replaceAll("").matches(".*\\b(?:xsp|sp|qsp)\\b.*")) simple = false;
                    Matcher refs = slot.matcher(code);
                    while (refs.find()) {
                        int offset = Integer.parseInt(refs.group(1));
                        if (offset >= bytes && offset < bytes + saveBytes) simple = false;
                    }
                }
                if (!simple) continue;
                List<String> code = new ArrayList<>();
                Map<Integer, Integer> index = new HashMap<>();
                for (int i = function.start + 1; i < function.end; i++) {
                    String core = out.get(i).split(";", 2)[0].strip();
                    if (core.isEmpty()) continue;
                    index.put(i, code.size());
                    code.add(core);
                }
                Set<Integer> transparent = new HashSet<>();
                for (int i = first; i < frame; i++) transparent.add(index.get(i));
                for (int i = pops; i < end; i++) transparent.add(index.get(i));
                int after = code.size();
                for (int i = end + 1; i < function.end; i++)
                    if (index.containsKey(i)) { after = index.get(i); break; }
                boolean isVoid = voidFunctions.contains(function.name());
                List<String> removable = new ArrayList<>();
                for (String reg : saved)
                    if (!registerLiveAt(code, after, reg, transparent, division, isVoid)) removable.add(reg);
                if (removable.isEmpty()) continue;
                int shrink = 4 * removable.size();
                for (int i = frame + 1; i < bodyEnd; i++) {
                    Matcher refs = slot.matcher(out.get(i));
                    StringBuilder patched = new StringBuilder();
                    while (refs.find()) {
                        int offset = Integer.parseInt(refs.group(1));
                        refs.appendReplacement(patched, "(xsp+" + (offset >= bytes + saveBytes ? offset - shrink : offset) + ")");
                    }
                    refs.appendTail(patched);
                    out.set(i, patched.toString());
                }
                for (int i = end - 1; i >= first; i--) {
                    String line = out.get(i);
                    if ((i < frame || i >= pops) && removable.contains(line.substring(line.indexOf(' ') + 1)))
                        out.remove(i);
                }
                return trimAllocatedLoopSaves(out, voidFunctions);
            }
        }
        return out;
    }

    private static Map<String, Integer> registerLanes(String reg) {
        Map<String, Integer> lanes = new HashMap<>();
        lanes.put(reg, -1);
        Matcher bank = Pattern.compile("x(wa|bc|de|hl)([123])").matcher(reg);
        if (bank.matches()) {
            String pair = bank.group(1), n = bank.group(2);
            lanes.put("r" + pair + n, 0xffff);
            lanes.put("q" + pair + n, 0xffff0000);
            lanes.put("r" + pair.charAt(0) + n, 0xff00);
            lanes.put("r" + pair.charAt(1) + n, 0xff);
            lanes.put("q" + pair.charAt(0) + n, 0xff000000);
            lanes.put("q" + pair.charAt(1) + n, 0xff0000);
            return lanes;
        }
        String low = reg.substring(1);
        lanes.put(low, 0xffff);
        lanes.put("q" + low, 0xffff0000);
        if (low.startsWith("i")) {
            lanes.put(low + "l", 0xff); lanes.put(low + "h", 0xff00);
            lanes.put("q" + low + "l", 0xff0000); lanes.put("q" + low + "h", 0xff000000);
        } else {
            lanes.put(low.substring(0, 1), 0xff00); lanes.put(low.substring(1), 0xff);
            lanes.put("q" + low.charAt(0), 0xff000000); lanes.put("q" + low.charAt(1), 0xff0000);
        }
        return lanes;
    }

    /** Backward lane liveness of one register over comment-free function code. */
    static boolean registerLiveAt(List<String> code, int at, String reg, Set<Integer> transparent,
                                  boolean division, boolean isVoid) {
        Map<String, Integer> lanes = registerLanes(reg);
        Pattern tokens = Pattern.compile("(?<![\\w.$])(?:" + String.join("|", lanes.keySet()) + ")(?![\\w.$])");
        Pattern jump = Pattern.compile("(?:jr|jrl|jp) (?:(\\w+),\\s*)?([.\\w$]+)");
        Pattern known = Pattern.compile("(?:ld|lda|add|sub|adc|sbc|and|or|xor|cp|inc|dec|sla|sra|srl|sll|rl|rr|rlc|rrc"
            + "|extz|exts|bit|set|res|neg|cpl|divs|div|muls|mul|scc|push|pop) .+|nop|ei|di|ei .+");
        Map<String, Integer> labels = new HashMap<>();
        for (int i = 0; i < code.size(); i++)
            if (code.get(i).endsWith(":")) labels.put(code.get(i).substring(0, code.get(i).length() - 1), i);
        Set<Integer> opaque = new HashSet<>(transparent);
        if (reg.equals("xde"))
            for (int i = 0; i < code.size(); i++)
                if (division && divisionFallbackAt(code, i)) { opaque.add(i); opaque.add(i + 6); }
        int n = code.size();
        int[] read = new int[n], kill = new int[n];
        List<int[]> successors = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String line = code.get(i);
            int[] next = {i + 1};
            Matcher branch = jump.matcher(line);
            if (opaque.contains(i) || line.endsWith(":")) {
                // no effect
            } else if (branch.matches()) {
                Integer target = labels.get(branch.group(2));
                if (target == null) { read[i] = -1; next = branch.group(1) == null ? new int[0] : next; }
                else next = branch.group(1) == null ? new int[] {target} : new int[] {target, i + 1};
            } else if (line.equals("ret") || line.equals("reti")) {
                next = new int[0];
                read[i] = -1;
                if (isVoid && line.equals("ret") && Set.of("xwa", "xhl").contains(reg)) read[i] = 0;
            } else if (line.startsWith("call ")) {
                if (!(division && divisionFallbackAt(code, i - 3))) read[i] = -1;
            } else if (!known.matcher(line).matches()) {
                read[i] = -1;
            } else {
                String operands = line.substring(line.indexOf(' ') + 1);
                Matcher write = Pattern.compile("(?:ld|lda) ([^,(]+), (.+)|pop (\\w+)").matcher(line);
                if (write.matches()) {
                    String destination = (write.group(1) != null ? write.group(1) : write.group(3)).strip();
                    kill[i] = lanes.getOrDefault(destination, 0);
                    operands = write.group(2) == null ? "" : write.group(2);
                }
                Matcher mentioned = tokens.matcher(operands);
                while (mentioned.find()) read[i] |= lanes.get(mentioned.group());
            }
            successors.add(next);
        }
        int[] live = new int[n + 1];
        live[n] = -1;
        boolean changed;
        do {
            changed = false;
            for (int i = n - 1; i >= 0; i--) {
                int out = 0;
                for (int s : successors.get(i)) out |= live[Math.min(s, n)];
                int value = read[i] | (out & ~kill[i]);
                if (value != live[i]) { live[i] = value; changed = true; }
            }
        } while (changed);
        return live[Math.min(at, n)] != 0;
    }

    private static final Pattern PATTERN_CTX_BAD_REG = Pattern.compile("\\b(?:sr|rfp|f|sp|qsp)\\b");
    private static final Pattern PATTERN_CTX_ALLOWED = Pattern.compile("(?:ld|lda|add|sub|adc|sbc|and|or|xor|cp|sla|srl|sra|extz|exts|bit|scc|inc|dec|divs|push|pop|jr|jrl) .+");
    private static final Pattern PATTERN_CTX_XSP_SLOT = Pattern.compile("\\(xsp\\+\\d+\\)");
    private static final Pattern PATTERN_CTX_XSP_ADJ = Pattern.compile("(?:add xsp, -?\\d+|(?:inc|dec) \\d+, xsp)");
    private static final Pattern PATTERN_CTX_PUSH = Pattern.compile("(push|pop) (\\w+)");
    private static final Pattern PATTERN_CTX_ADJUST = Pattern.compile("add xsp, (-?\\d+)|(?:inc|dec) (\\d+), xsp");
    private static final Pattern PATTERN_CTX_BRANCH = Pattern.compile("(?:jr|jrl) (?:(\\w+),\\s*)?(\\.[\\w.$]+)");

    private static Map<Integer, Integer> contextDepths(List<String> code, int first, int end, List<String> module) {
        return contextDepths(code, first, end, module, AsmPatterns.countIdentLines(module, false));
    }

    private static Map<Integer, Integer> contextDepths(List<String> code, int first, int end, List<String> module,
            Map<String, Integer> moduleTokenLines) {
        Map<String, Integer> labels = new HashMap<>();
        for (int i = first; i <= end; i++)
            if (code.get(i).endsWith(":")) labels.put(code.get(i).substring(0, code.get(i).length() - 1), i);
        if (!labels.isEmpty()) {
            Map<String, Integer> localTokenLines = AsmPatterns.countIdentLines(code.subList(first, end), false);
            for (String label : labels.keySet()) {
                if (AsmPatterns.isAllIdentChars(label)) {
                    int local = localTokenLines.getOrDefault(label, 0);
                    int total = moduleTokenLines.getOrDefault(label, 0);
                    if (local != total) return null;
                } else {
                    Pattern reference = Pattern.compile("(?<![\\w.$])" + Pattern.quote(label) + "(?![\\w.$])");
                    long local = code.subList(first, end).stream().filter(l -> reference.matcher(l).find()).count();
                    long total = module.stream().filter(l -> reference.matcher(l).find()).count();
                    if (local != total) return null; // extra entry or address escape outside the function
                }
            }
        }
        Map<Integer, Integer> depths = new HashMap<>();
        ArrayDeque<int[]> work = new ArrayDeque<>();
        work.add(new int[]{first, 0});
        while (!work.isEmpty()) {
            int[] state = work.removeFirst();
            int i = state[0], delta = state[1];
            if (i == end) { if (delta != 0) return null; else continue; }
            if (i < first || i > end) return null;
            Integer previous = depths.putIfAbsent(i, delta);
            if (previous != null) { if (previous != delta) return null; else continue; }
            String instruction = code.get(i);
            if (instruction.endsWith(":")) { work.add(new int[]{i + 1, delta}); continue; }
            if (PATTERN_CTX_BAD_REG.matcher(instruction).find()) return null;
            if (instruction.startsWith("lda ") && instruction.contains("xsp")) return null;
            if (instruction.startsWith("call ")) {
                if (!divisionFallbackAt(code, i - 3) || !divisionPreservesBank(module)
                        || !divisionUsesPrivateStack(module)) return null;
            } else if (!PATTERN_CTX_ALLOWED.matcher(instruction).matches()) return null;
            if (instruction.contains("xsp")
                    && PATTERN_CTX_XSP_SLOT.matcher(instruction).replaceAll("").contains("xsp")
                    && !PATTERN_CTX_XSP_ADJ.matcher(instruction).matches()) return null;
            Matcher push = PATTERN_CTX_PUSH.matcher(instruction);
            if (push.matches()) {
                int width = contextRegisterBytes(push.group(2));
                if (width == 0) return null;
                delta += push.group(1).equals("push") ? -width : width;
            }
            Matcher adjust = PATTERN_CTX_ADJUST.matcher(instruction);
            if (adjust.matches()) delta += adjust.group(1) != null ? Integer.parseInt(adjust.group(1))
                : Integer.parseInt(adjust.group(2)) * (instruction.startsWith("dec ") ? -1 : 1);
            if (delta > 0) return null;
            if (instruction.startsWith("jr")) {
                Matcher branch = PATTERN_CTX_BRANCH.matcher(instruction);
                if (!branch.matches() || !labels.containsKey(branch.group(2))) return null;
                work.add(new int[]{labels.get(branch.group(2)), delta});
                if (branch.group(1) == null) continue;
            }
            work.add(new int[]{i + 1, delta});
        }
        return depths.size() == end - first ? depths : null;
    }

    private static List<String> rewriteAllocatedContexts(List<String> lines, boolean compact) {
        List<String> out = new ArrayList<>(lines);
        List<String> module = lines.stream().map(AsmPatterns::stripComment)
            .filter(l -> !l.isEmpty()).toList();
        Map<String, Integer> moduleTokenLines = AsmPatterns.countIdentLines(module, false);
        List<ProtectedFunction> functions = protectedFunctions(lines);
        for (int fi = functions.size() - 1; fi >= 0; fi--) {
            ProtectedFunction function = functions.get(fi);
            List<Integer> positions = new ArrayList<>();
            List<String> code = new ArrayList<>();
            for (int i = function.start + 1; i < function.end - 1; i++) {
                String core = AsmPatterns.stripComment(out.get(i));
                if (!core.isEmpty()) { positions.add(i); code.add(core); }
            }
            List<String> saved = new ArrayList<>();
            int frameLine = 1, saveBytes = 0;
            while (frameLine < code.size() && code.get(frameLine).startsWith("push ")) {
                String reg = code.get(frameLine++).substring(5);
                int width = contextRegisterBytes(reg);
                if (width == 0) { saveBytes = -1; break; }
                saved.add(reg); saveBytes += width;
            }
            if (saveBytes < 0 || frameLine >= code.size()) continue;
            Matcher frame = Pattern.compile("add xsp, -(\\d+)").matcher(code.get(frameLine));
            if (!frame.matches() || !code.get(code.size() - 1).equals("ret")) continue;
            int bytes = Integer.parseInt(frame.group(1));
            if (compact && bytes % 4 != 0) continue;
            int end = code.size() - saved.size() - 2;
            if (end <= frameLine || !code.get(end).equals("add xsp, " + bytes)) continue;
            boolean mirrored = true;
            for (int i = 0; i < saved.size(); i++)
                mirrored &= code.get(end + 1 + i).equals("pop " + saved.get(saved.size() - 1 - i));
            if (!mirrored) continue;
            List<String> body = code.subList(frameLine + 1, end);
            Set<String> unused = new LinkedHashSet<>();
            for (String reg : saved) {
                if (!reg.matches("x(?:wa|bc|de|hl)[123]")) continue;
                String pair = reg.substring(1, 3), bank = reg.substring(3);
                Pattern alias = Pattern.compile("\\b(?:" + reg + "|[rq]" + pair + bank + "|[rq][" + pair + "]" + bank + ")\\b");
                if (body.stream().noneMatch(l -> alias.matcher(l).find())) unused.add(reg);
            }
            if (!compact && unused.isEmpty()) continue;
            Map<Integer, Integer> depth = contextDepths(code, frameLine + 1, end, module, moduleTokenLines);
            if (depth == null) continue;
            boolean balanced = true;
            // Relocating XSP can change flags from any stack adjustment, not
            // just the outer prologue. Include nested allocator contexts.
            if (compact || !unused.isEmpty()) {
                boolean flagsSafe = stackFlagsDeadAfter(code, frameLine);
                for (int i = frameLine + 1; i < end && flagsSafe; i++)
                    if (code.get(i).matches("add xsp, -?\\d+")) flagsSafe = stackFlagsDeadAfter(code, i);
                if (!flagsSafe) continue;
            }
            boolean[] used = new boolean[bytes];
            for (int i = frameLine + 1; i < end && balanced; i++) {
                Matcher refs = Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(code.get(i));
                while (refs.find()) {
                    int normalized = Integer.parseInt(refs.group(1)) + depth.get(i);
                    int width = contextMemoryBytes(code.get(i));
                    if (width == 0 || normalized < 0 && (normalized < depth.get(i) || normalized + width > 0)
                            || normalized >= 0 && normalized < bytes && normalized + width > bytes
                            || normalized >= bytes && normalized < bytes + saveBytes + 4) {
                        balanced = false; break;
                    }
                    if (normalized >= 0 && normalized < bytes)
                        for (int b = normalized; b < normalized + width; b++) used[b] = true;
                }
            }
            if (!balanced) continue;
            int[] remap = new int[bytes];
            int newBytes = 0;
            for (int cell = 0; cell < bytes; cell += 4) {
                boolean keep = !compact;
                for (int b = cell; b < Math.min(cell + 4, bytes); b++) keep |= used[b];
                if (keep) {
                    for (int b = cell; b < Math.min(cell + 4, bytes); b++) remap[b] = newBytes + b - cell;
                    newBytes += Math.min(4, bytes - cell);
                }
            }
            int frameShrink = bytes - newBytes;
            int removedBytes = frameShrink + 4 * unused.size();
            if (removedBytes == 0) continue;
            Map<Integer, String> patched = new HashMap<>();
            for (int i = frameLine + 1; i < end && balanced; i++) {
                Matcher refs = Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(out.get(positions.get(i)));
                StringBuilder replacement = new StringBuilder();
                while (refs.find()) {
                    int offset = Integer.parseInt(refs.group(1));
                    int normalized = offset + depth.get(i);
                    int adjusted = normalized >= bytes + saveBytes + 4 ? offset - removedBytes
                        : normalized >= 0 ? remap[normalized] - depth.get(i) : offset;
                    // Keep the currently accepted positive signed-16 displacement form.
                    if (adjusted < 0 || adjusted > Short.MAX_VALUE) { balanced = false; break; }
                    refs.appendReplacement(replacement, "(xsp+" + adjusted + ")");
                }
                refs.appendTail(replacement);
                patched.put(positions.get(i), replacement.toString());
            }
            if (!balanced) continue;
            for (var entry : patched.entrySet()) out.set(entry.getKey(), entry.getValue());
            if (frameShrink != 0) {
                out.set(positions.get(frameLine), "\tadd xsp, -" + newBytes + "\t; frame: " + newBytes + " bytes");
                out.set(positions.get(end), "\tadd xsp, " + newBytes + "\t; free frame");
            }
            Set<Integer> removed = new HashSet<>();
            for (int i = 0; i < saved.size(); i++) if (unused.contains(saved.get(i))) {
                removed.add(positions.get(i + 1));
                removed.add(positions.get(end + saved.size() - i));
            }
            for (int i = function.end - 1; i >= function.start; i--) if (removed.contains(i)) out.remove(i);
        }
        return out;
    }

    // Promote complete, nonescaping outer-frame cells into banks unused by the
    // entire function (including nested allocator contexts). Keep frame layout
    // unchanged; new callee saves do not shift locals below the outer frame.
    static List<String> promoteAllocatedFrameSlots(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        List<String> module = lines.stream().map(AsmPatterns::stripComment)
                .filter(l -> !l.isEmpty()).toList();
        Map<String, Integer> moduleTokenLines = AsmPatterns.countIdentLines(module, false);
        List<ProtectedFunction> functions = protectedFunctions(lines);
        for (int fi = functions.size() - 1; fi >= 0; fi--) {
            ProtectedFunction function = functions.get(fi);
            List<String> code = new ArrayList<>();
            List<Integer> positions = new ArrayList<>();
            for (int i = function.start + 1; i < function.end; i++) {
                String core = AsmPatterns.stripComment(out.get(i));
                if (!core.isEmpty()) { code.add(core); positions.add(i); }
            }
            if (code.size() < 4 || !code.get(code.size() - 1).equals("ret")) continue;
            int frameLine = 1;
            List<String> saved = new ArrayList<>();
            while (frameLine < code.size() && code.get(frameLine).startsWith("push "))
                saved.add(code.get(frameLine++).substring(5));
            if (frameLine >= code.size()) continue;
            Matcher frame = Pattern.compile("add xsp, -(\\d+)").matcher(code.get(frameLine));
            if (!frame.matches()) continue;
            int frameBytes = Integer.parseInt(frame.group(1));
            int end = code.size() - saved.size() - 2;
            if (end <= frameLine || !code.get(end).equals("add xsp, " + frameBytes)) continue;
            boolean mirrored = true;
            for (int i = 0; i < saved.size(); i++) mirrored &= code.get(end + 1 + i)
                    .equals("pop " + saved.get(saved.size() - 1 - i));
            if (!mirrored) continue;
            Map<Integer, Integer> depths = contextDepths(code, frameLine + 1, end, module, moduleTokenLines);
            if (depths == null) continue;
            List<String> free = new ArrayList<>();
            for (String bank : BankRegisterConfig.extend(List.of("xwa2", "xbc2", "xhl2", "xde2", "xwa1", "xbc1", "xhl1", "xde1"))) {
                String pair = bank.substring(1, 3), number = bank.substring(3);
                Pattern mention = Pattern.compile("(?<![\\w.$])(?:" + bank + "|[rq]" + pair + number
                        + "|[rq][" + pair + "]" + number + ")(?![\\w.$])");
                if (code.stream().noneMatch(c -> mention.matcher(c).find())) free.add(bank);
            }
            if (free.isEmpty()) continue;
            Pattern slot = Pattern.compile("\\(xsp\\+(\\d+)\\)");
            Map<Integer, List<Integer>> references = new LinkedHashMap<>();
            Set<Integer> rejected = new HashSet<>();
            boolean valid = true;
            for (int i = frameLine + 1; i < end; i++) {
                Matcher refs = slot.matcher(code.get(i));
                while (refs.find()) {
                    int offset = Integer.parseInt(refs.group(1)) + depths.get(i);
                    int width = contextMemoryBytes(code.get(i));
                    if (width == 0 || offset >= frameBytes) { valid = false; break; }
                    if (offset < 0) {
                        if (offset + width > 0) valid = false;
                        continue; // nested context's private cells
                    }
                    for (int cell = offset / 4 * 4; cell < offset + width; cell += 4) {
                        if (width != 4 || offset % 4 != 0 || offset + width > frameBytes
                                || !code.get(i).matches("(?:ld|add|sub|adc|sbc|and|or|xor|cp) .+")) rejected.add(cell);
                    }
                    references.computeIfAbsent(offset, key -> new ArrayList<>()).add(i);
                }
                if (!valid) break;
            }
            if (!valid) continue;
            int bodyFirst = frameLine + 1;
            List<Integer> candidates = new ArrayList<>(references.keySet());
            candidates.removeIf(cell -> cell % 4 != 0 || cell + 4 > frameBytes
                    || rejected.contains(cell) || references.get(cell).size() < 4
                    || !frameSlotDefinedBeforeReads(code, depths, bodyFirst, end, cell));
            candidates.sort(Comparator.comparingInt((Integer cell) -> references.get(cell).size()).reversed());
            Map<Integer, String> homes = new LinkedHashMap<>();
            for (int i = 0; i < Math.min(free.size(), candidates.size()); i++) homes.put(candidates.get(i), free.get(i));
            if (homes.isEmpty()) continue;
            for (int i = frameLine + 1; i < end; i++) {
                String raw = out.get(positions.get(i));
                Matcher refs = slot.matcher(raw.split(";", 2)[0]);
                StringBuffer rewritten = new StringBuffer();
                while (refs.find()) {
                    String home = homes.get(Integer.parseInt(refs.group(1)) + depths.get(i));
                    refs.appendReplacement(rewritten, Matcher.quoteReplacement(home == null ? refs.group() : home));
                }
                refs.appendTail(rewritten);
                int comment = raw.indexOf(';');
                out.set(positions.get(i), rewritten + (comment < 0 ? "" : raw.substring(comment)));
            }
            List<String> banks = new ArrayList<>(homes.values());
            for (String bank : banks) out.add(positions.get(end) + 1, "\tpop " + bank);
            List<String> pushes = banks.stream().map(bank -> "\tpush " + bank).toList();
            out.addAll(positions.get(frameLine), pushes);
        }
        return out;
    }

    private static boolean frameSlotDefinedBeforeReads(List<String> code, Map<Integer, Integer> depths,
                                                       int first, int end, int cell) {
        Map<String, Integer> labels = new HashMap<>();
        for (int i = first; i < end; i++) if (code.get(i).endsWith(":"))
            labels.put(code.get(i).substring(0, code.get(i).length() - 1), i);
        record State(int line, boolean defined) {}
        ArrayDeque<State> work = new ArrayDeque<>();
        Set<State> visited = new HashSet<>();
        work.add(new State(first, false));
        while (!work.isEmpty()) {
            State state = work.removeFirst();
            if (state.line == end || !visited.add(state)) continue;
            int i = state.line;
            boolean defined = state.defined;
            String reference = "(xsp+" + (cell - depths.get(i)) + ")";
            if (code.get(i).contains(reference)) {
                if (code.get(i).startsWith("ld " + reference + ", ")) defined = true;
                else if (!defined) return false;
            }
            Matcher jump = Pattern.compile("(?:jr|jrl) (?:(\\w+),\\s*)?(\\.[\\w.$]+)").matcher(code.get(i));
            if (jump.matches()) {
                work.add(new State(labels.get(jump.group(2)), defined));
                if (jump.group(1) == null) continue;
            }
            work.add(new State(i + 1, defined));
        }
        return true;
    }

    private static int contextRegisterBytes(String reg) {
        if (reg.matches("x(?:wa|bc|de|hl)[123]?|x(?:ix|iy|iz)")) return 4;
        if (reg.matches("(?:wa|bc|de|hl|ix|iy|iz)|[rq](?:wa|bc|de|hl)[123]")) return 2;
        if (reg.matches("[wabcdehl]|[rq][wabcdehl][123]|i[xyz][hl]")) return 1;
        return 0;
    }

    private static int contextMemoryBytes(String instruction) {
        if (instruction.startsWith("bit ")) return 1;
        Matcher operation = Pattern.compile("(?:ld|add|sub|adc|sbc|and|or|xor|cp) ([^,]+), (.+)").matcher(instruction);
        if (!operation.matches()) return 0;
        return contextRegisterBytes(operation.group(operation.group(1).startsWith("(") ? 2 : 1));
    }

    /** Bank neutrality alone is insufficient for moving the enclosing stack.
     * Each helper may access only its own pushed bytes and its eight argument
     * bytes, never the return address or its caller's locals/saves.
     */
    private static boolean divisionUsesPrivateStack(List<String> module) {
        for (String name : List.of("_C9H_divls", "_C9H_divlu")) {
            int first = module.indexOf(name + ":");
            if (first < 0) { if (name.endsWith("divls")) return false; else continue; }
            int end = first + 1;
            while (end < module.size() && !module.get(end).matches("_[\\w.$]+:")
                    && !module.get(end).equals("end")) end++;
            Map<String, Integer> labels = new HashMap<>();
            for (int i = first + 1; i < end; i++)
                if (module.get(i).endsWith(":")) labels.put(module.get(i).substring(0, module.get(i).length() - 1), i);
            Map<Integer, Integer> depths = new HashMap<>();
            ArrayDeque<int[]> work = new ArrayDeque<>();
            work.add(new int[]{first + 1, 0});
            while (!work.isEmpty()) {
                int[] state = work.removeFirst();
                int i = state[0], delta = state[1];
                if (i >= end || delta > 0) return false;
                Integer previous = depths.putIfAbsent(i, delta);
                if (previous != null) { if (previous != delta) return false; else continue; }
                String instruction = module.get(i);
                if (instruction.equals("ret")) { if (delta != 0) return false; else continue; }
                Matcher refs = Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(instruction);
                while (refs.find()) {
                    int offset = Integer.parseInt(refs.group(1)) + delta;
                    int width = contextMemoryBytes(instruction);
                    if (width == 0 || !(offset >= delta && offset + width <= 0
                            || offset >= 4 && offset + width <= 12)) return false;
                }
                Matcher push = Pattern.compile("(push|pop) (\\w+)").matcher(instruction);
                if (push.matches()) {
                    int width = contextRegisterBytes(push.group(2));
                    if (width == 0) return false;
                    delta += push.group(1).equals("push") ? -width : width;
                }
                Matcher adjust = Pattern.compile("add xsp, (-?\\d+)|(?:inc|dec) (\\d+), xsp").matcher(instruction);
                if (adjust.matches()) {
                    if (adjust.group(1) != null
                            && !stackFlagsDeadAfter(module.subList(first, end), i - first)) return false;
                    delta += adjust.group(1) != null ? Integer.parseInt(adjust.group(1))
                            : Integer.parseInt(adjust.group(2)) * (instruction.startsWith("dec ") ? -1 : 1);
                }
                if (instruction.startsWith("call ") && !(instruction.equals("call _C9H_divlu")
                        && i >= first + 3 && module.get(i - 2).equals("push xwa")
                        && module.get(i - 1).equals("push xbc")
                        && i + 1 < end && Set.of("add xsp, 8", "inc 8, xsp").contains(module.get(i + 1)))) return false;
                Matcher branch = Pattern.compile("(?:jr|jrl) (?:(\\w+),\\s*)?(\\.[\\w.$]+)").matcher(instruction);
                if (branch.matches()) {
                    Integer target = labels.get(branch.group(2));
                    if (target == null) return false;
                    work.add(new int[]{target, delta});
                    if (branch.group(1) == null) continue;
                }
                work.add(new int[]{i + 1, delta});
            }
        }
        return true;
    }

    /** Track only flags possibly changed by relocating a stack ADD. BIT proves
     * Z independently, but must not be mistaken for a full carry overwrite.
     * Returns/calls do not promise flags in the compiler ABI; unknown calls are
     * nevertheless barriers here. Further stack ADDs cannot kill this taint.
     */
    private static boolean stackFlagsDeadAfter(List<String> code, int start) {
        Map<String, Integer> labels = new HashMap<>();
        for (int i = 0; i < code.size(); i++) if (code.get(i).endsWith(":"))
            labels.put(code.get(i).substring(0, code.get(i).length() - 1), i);
        record State(int index, int flags) {}
        ArrayDeque<State> work = new ArrayDeque<>();
        Set<State> seen = new HashSet<>();
        work.add(new State(start + 1, 63)); // C,Z,S,V,H,N
        while (!work.isEmpty()) {
            State state = work.removeFirst();
            int i = state.index(), flags = state.flags();
            if (i >= code.size() || seen.size() > 1000) return false;
            if (!seen.add(state)) continue;
            String instruction = code.get(i).toLowerCase(Locale.ROOT);
            if (instruction.endsWith(":")) { work.add(new State(i + 1, flags)); continue; }
            if (instruction.matches(".*\\b(?:sr|rfp|f)\\b.*")) return false;
            if (instruction.equals("ret")) continue;
            if (instruction.matches("(?:cp|add|sub|and|or|xor) .+") && !instruction.startsWith("add xsp,")) continue;
            if (instruction.matches("(?:adc|sbc) .+")) {
                if ((flags & 1) != 0) return false;
                continue;
            }
            if (instruction.startsWith("bit ")) flags &= ~2;
            // Shifts overwrite C/Z/S/V. H/N need not be assumed overwritten:
            // carry/condition consumers below still check the surviving mask.
            if (instruction.matches("(?:sla|sll|sra|srl) (?:[1-9]|1[0-6]), \\w+")) {
                work.add(new State(i + 1, flags & ~15));
                continue;
            }
            Matcher branch = Pattern.compile("(?:jr|jrl) (?:(\\w+),\\s*)?(\\.[\\w.$]+)").matcher(instruction);
            if (branch.matches()) {
                Integer target = null;
                for (var entry : labels.entrySet()) if (entry.getKey().equalsIgnoreCase(branch.group(2))) target = entry.getValue();
                if (target == null) return false;
                if (branch.group(1) != null) {
                    int read = switch (branch.group(1)) {
                        case "c", "nc", "ult", "uge" -> 1;
                        case "z", "nz", "eq", "ne" -> 2;
                        case "m", "p", "mi", "pl" -> 4;
                        case "v", "nv", "ov", "nov", "pe", "po" -> 8;
                        case "lt", "ge" -> 4 | 8;
                        case "gt", "le" -> 2 | 4 | 8;
                        case "ugt", "ule" -> 1 | 2;
                        default -> 63;
                    };
                    if ((flags & read) != 0) return false;
                    work.add(new State(i + 1, flags));
                }
                work.add(new State(target, flags));
            } else if (instruction.matches("(?:ld|lda|push|pop|extz|exts|inc|dec|bit) .+")
                    || instruction.matches("add xsp, -?\\d+")) {
                work.add(new State(i + 1, flags));
            } else return false;
        }
        return true;
    }

    static List<ProtectedFunction> protectedFunctions(List<String> lines) {
        List<ProtectedFunction> result = new ArrayList<>();
        int start = -1;
        String name = null;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.startsWith("; experimental-register-function-")) {
                if (line.startsWith(PROTECTED_BEGIN)) {
                    String next = line.substring(PROTECTED_BEGIN.length());
                    if (start >= 0 || !next.matches("[\\w.$]+") || i + 1 >= lines.size()
                            || !lines.get(i + 1).equals("_" + next + ":"))
                        throw new IllegalArgumentException("invalid experimental function fence at line " + (i + 1));
                    start = i;
                    name = next;
                } else if (line.startsWith(PROTECTED_END)) {
                    if (start < 0 || !line.substring(PROTECTED_END.length()).equals(name))
                        throw new IllegalArgumentException("unmatched experimental function fence at line " + (i + 1));
                    result.add(new ProtectedFunction(start, i + 1, name));
                    start = -1;
                } else {
                    throw new IllegalArgumentException("invalid experimental function fence at line " + (i + 1));
                }
            }
        }
        if (start >= 0) throw new IllegalArgumentException("unterminated experimental function fence: " + name);
        if (!result.isEmpty() && !lines.contains("; experimental-loop-register-allocation"))
            throw new IllegalArgumentException("experimental function fences require the module marker");
        return result;
    }

    static List<String> optimizeUnprotected(List<String> lines,
                                            java.util.function.UnaryOperator<List<String>> pass) {
        List<ProtectedFunction> functions = protectedFunctions(lines);
        if (functions.isEmpty()) return pass.apply(lines);
        List<String> result = new ArrayList<>();
        int from = 0;
        for (ProtectedFunction function : functions) {
            if (from < function.start) result.addAll(pass.apply(new ArrayList<>(lines.subList(from, function.start))));
            result.addAll(lines.subList(function.start, function.end));
            from = function.end;
        }
        if (from < lines.size()) result.addAll(pass.apply(new ArrayList<>(lines.subList(from, lines.size()))));
        return result;
    }

    static List<String> removeLabelsOutsideProtected(List<String> lines,
                                                     java.util.function.UnaryOperator<List<String>> pass) {
        List<String> pinned = new ArrayList<>(lines);
        for (ProtectedFunction function : protectedFunctions(lines))
            for (String line : lines.subList(function.start, function.end)) {
                String code = line.split(";", 2)[0].strip();
                if (code.matches("\\.Lbb_[\\w.$]+:"))
                    pinned.add("\tjrl " + code.substring(0, code.length() - 1));
            }
        int extra = pinned.size() - lines.size();
        List<String> result = pass.apply(pinned);
        return new ArrayList<>(result.subList(0, result.size() - extra));
    }

    // =========================================================================
    // Pass: removeUnreferencedLabels
    // Drop .Lbb_* labels with zero references (enables other passes).
    // =========================================================================
    static List<String> removeUnreferencedLabels(List<String> lines) {
        Pattern pLabel  = Pattern.compile("^(\\.Lbb_\\w+):.*$");
        Pattern pAnyRef = Pattern.compile("(?<![\\w.])(\\.Lbb_\\w+)");
        Map<String, Integer> refCount = new HashMap<>();
        for (String line : lines) {
            Matcher mL = pLabel.matcher(line.trim());
            if (mL.matches()) {
                refCount.putIfAbsent(mL.group(1), 0);
                continue;
            }
            Matcher m = pAnyRef.matcher(line);
            while (m.find()) refCount.merge(m.group(1), 1, Integer::sum);
        }
        List<String> out = new ArrayList<>(lines.size());
        for (String line : lines) {
            Matcher mL = pLabel.matcher(line.trim());
            if (mL.matches() && refCount.getOrDefault(mL.group(1), 0) <= 0) continue;
            out.add(line);
        }
        return out;
    }

    // =========================================================================
    // Pass: peepholeEliminate
    // Remove `jrl .Lbb_N` immediately before `.Lbb_N:` (fall-through jump removal).
    // =========================================================================
    static List<String> peepholeEliminate(List<String> lines) {
        Map<String, Integer> refCount = new HashMap<>();
        Pattern pJrl    = Pattern.compile("^\\s+jrl?\\s+(\\.Lbb_\\S+)\\s*$");
        Pattern pLabel  = Pattern.compile("^(\\.Lbb_\\S+):.*$");
        Pattern pAnyRef = Pattern.compile("(?<![\\w.])(\\.Lbb_\\w+)");
        for (String line : lines) {
            Matcher m = pAnyRef.matcher(line);
            while (m.find()) refCount.merge(m.group(1), 1, Integer::sum);
        }
        int n = lines.size();
        boolean[] keep = new boolean[n];
        Arrays.fill(keep, true);
        for (int i = 0; i < n - 1; i++) {
            if (!keep[i]) continue;
            Matcher mJ = pJrl.matcher(lines.get(i));
            if (!mJ.matches()) continue;
            String target = mJ.group(1);
            int next = i + 1;
            while (next < n && lines.get(next).isBlank()) next++;
            if (next >= n) continue;
            Matcher mL = pLabel.matcher(lines.get(next));
            if (!mL.matches() || !mL.group(1).equals(target)) continue;
            keep[i] = false;
            refCount.merge(target, -1, Integer::sum);
            if (refCount.getOrDefault(target, 0) <= 0) keep[next] = false;
        }
        List<String> result = new ArrayList<>(n);
        for (int i = 0; i < n; i++) if (keep[i]) result.add(lines.get(i));
        return mergeConsecutiveLabels(result);
    }

    static List<String> mergeConsecutiveLabels(List<String> lines) {
        Pattern pLabel = Pattern.compile("^(\\.Lbb_\\w+):$");
        Map<String, String> alias = new LinkedHashMap<>();
        int n = lines.size();
        for (int i = 0; i < n - 1; i++) {
            Matcher mC = pLabel.matcher(lines.get(i).trim());
            Matcher mN = pLabel.matcher(lines.get(i + 1).trim());
            if (mC.matches() && mN.matches()) alias.put(mC.group(1), mN.group(1));
        }
        if (alias.isEmpty()) return lines;
        for (String k : new ArrayList<>(alias.keySet())) {
            String v = alias.get(k);
            while (alias.containsKey(v)) v = alias.get(v);
            alias.put(k, v);
        }
        Pattern pAnyRef = Pattern.compile("(\\.Lbb_\\w+)");
        List<String> out = new ArrayList<>(n);
        for (String line : lines) {
            Matcher mL = pLabel.matcher(line.trim());
            if (mL.matches() && alias.containsKey(mL.group(1))) continue;
            Matcher mR = pAnyRef.matcher(line);
            StringBuffer sb = new StringBuffer();
            boolean changed = false;
            while (mR.find()) {
                String rep = alias.getOrDefault(mR.group(1), mR.group(1));
                mR.appendReplacement(sb, Matcher.quoteReplacement(rep));
                if (!rep.equals(mR.group(1))) changed = true;
            }
            mR.appendTail(sb);
            out.add(changed ? sb.toString() : line);
        }
        return out;
    }

    // =========================================================================
    // Pass: eliminateRedundantRegReload (intra-block CSE)
    //
    // Within a basic block (bounded by labels, branches, calls, ret):
    //   ld DST, SRC    ; first load
    //   <no clobber of DST or SRC>
    //   ld DST, SRC    ; drop this — DST already holds SRC
    //
    // DST/SRC may be register-to-register or stack-relative (xsp+N) loads.
    // For stack-relative sources, xsp delta is tracked.
    // Conservative: any unrecognized write to DST or SRC flushes the entry.
    // =========================================================================
    static List<String> eliminateRedundantRegReload(List<String> lines) {
        return AsmPatterns.eliminateRedundantLoads(lines);
    }

    private static List<String> legacyRedundantRegReload(List<String> lines) {
        // Patterns
        Pattern pLd = Pattern.compile(
            "^\\s+ld\\s+(x?[a-z][a-z0-9]*),\\s*(.+?)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        Pattern pBranch = Pattern.compile(
            "^\\s+(?:jr|jrl|jp|call|calr|ret|reti|halt|djnz|swi)\\b",
            Pattern.CASE_INSENSITIVE);
        Pattern pStackAdj = Pattern.compile(
            "^\\s+add\\s+xsp,\\s*(-?(?:0x[0-9a-f]+|[0-9][0-9a-f]*h|[0-9]+))\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pPush = Pattern.compile("^\\s+push(?:w)?\\s+(\\S+)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pPop  = Pattern.compile("^\\s+pop\\s+(\\S+)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        // Writes to a register as FIRST operand: ld/add/sub/and/or/xor/lda/adc/sbc DST, ...
        Pattern pWritesDst = Pattern.compile(
            "^\\s+(?:ld|add|sub|adc|sbc|and|or|xor|lda|mul|muls|div|divs)\\s+(x?[a-z][a-z0-9]*),",
            Pattern.CASE_INSENSITIVE);
        // Writes to a register as SECOND operand: sla/srl/sra/sll/neg/extz/exts/inc/dec N, DST
        Pattern pWritesDst2 = Pattern.compile(
            "^\\s+(?:scc|sla|srl|sra|sll|neg|extz|exts|inc|dec)\\s+[^,]+,\\s*(x?[a-z][a-z0-9]*)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pXspLoad = Pattern.compile(
            "^\\(xsp\\+(-?\\d+)\\)$", Pattern.CASE_INSENSITIVE);

        // cache: key = "DST:normalizedSRC" -> spDeltaAtCapture
        // We only cache when the source is a simple register name or (xsp+N) form.
        // For (xsp+N): we store the original N and the spDelta at capture time.
        // On a later ld DST, (xsp+M): check if M == N + (currentDelta - captureDelta).

        // key format for reg-reg: "dst:src" (both lowercased)
        // key format for stack:   "dst:xsp+<originalN>"
        // value: spDelta at capture
        Map<String, Long> cache = new LinkedHashMap<>();
        long spDelta = 0;

        List<String> out = new ArrayList<>(lines);

        for (int i = 0; i < out.size(); i++) {
            String line = out.get(i);
            if (line == null) continue;
            String stripped = line.strip();

            // Blank / comment — skip
            if (stripped.isEmpty() || stripped.startsWith(";")) continue;

            // Label — flush cache (join point)
            if (pLabel.matcher(stripped).matches()) {
                cache.clear();
                spDelta = 0;
                continue;
            }

            // Branch/call/ret — flush cache
            if (pBranch.matcher(line).find()) {
                cache.clear();
                spDelta = 0;
                continue;
            }

            // push — adjusts xsp and may clobber pushed register in cache
            Matcher mPush = pPush.matcher(line);
            if (mPush.matches()) {
                String pushReg = mPush.group(1).toLowerCase(Locale.ROOT);
                long width = pushReg.startsWith("x") ? 4 : 2;
                // pushw is always 2 bytes (immediate push)
                if (line.trim().toLowerCase(Locale.ROOT).startsWith("pushw")) width = 2;
                spDelta -= width;
                // invalidate cached entries where DST or SRC == pushReg
                invalidateCacheForReg(cache, pushReg);
                continue;
            }

            // pop
            Matcher mPop = pPop.matcher(line);
            if (mPop.matches()) {
                String popReg = mPop.group(1).toLowerCase(Locale.ROOT);
                long width = popReg.startsWith("x") ? 4 : 2;
                spDelta += width;
                // pop writes to popReg — invalidate all entries mentioning it as dst OR src
                invalidateCacheForReg(cache, popReg);
                continue;
            }

            // add xsp, K
            Matcher mAdj = pStackAdj.matcher(line);
            if (mAdj.matches()) {
                try {
                    spDelta += parseSignedImm(mAdj.group(1));
                } catch (NumberFormatException e) {
                    cache.clear(); // conservative
                }
                continue;
            }

            // Check for ld DST, SRC
            Matcher mLd = pLd.matcher(line);
            if (mLd.matches()) {
                String dst = mLd.group(1).toLowerCase(Locale.ROOT);
                String src = mLd.group(2).trim().toLowerCase(Locale.ROOT);

                // Reject complex addressing except plain reg or (xsp+N)
                boolean isReg = src.matches("[a-z][a-z0-9]*");
                boolean isXspRel = src.matches("\\(xsp\\+\\d+\\)");
                boolean isGlobal = src.matches("\\(\\w+\\)");  // (_globalVar)

                if (isReg || isGlobal) {
                    String key = dst + ":" + src;
                    if (cache.containsKey(key)) {
                        // Redundant reload — drop it
                        out.set(i, null);
                        continue;
                    }
                    // Cache this load
                    cache.put(key, spDelta);
                    // Writing to dst invalidates any other cache entries with dst as key
                    invalidateCacheForDst(cache, dst);
                    cache.put(key, spDelta); // re-insert after invalidation
                } else if (isXspRel) {
                    Matcher mN = pXspLoad.matcher(src);
                    if (mN.matches()) {
                        long origN = Long.parseLong(mN.group(1));
                        String key = dst + ":xsp+" + origN;
                        // Check if we have a cached entry for (dst, some xsp slot)
                        // that resolves to the same physical address
                        String found = null;
                        for (Map.Entry<String, Long> e : cache.entrySet()) {
                            if (!e.getKey().startsWith(dst + ":xsp+")) continue;
                            String cachedSrc = e.getKey().substring(dst.length() + 1);
                            if (!cachedSrc.startsWith("xsp+")) continue;
                            long cachedOrigN = Long.parseLong(cachedSrc.substring(4));
                            long cacheDelta = e.getValue();
                            // Physical address at time of this load: cachedOrigN + cacheDelta
                            // Physical address now: origN + spDelta
                            if (cachedOrigN + cacheDelta == origN + spDelta) {
                                found = e.getKey();
                                break;
                            }
                        }
                        if (found != null) {
                            out.set(i, null);
                            continue;
                        }
                        invalidateCacheForDst(cache, dst);
                        cache.put(key, spDelta);
                    }
                } else {
                    // Complex source — still invalidate dst
                    invalidateCacheForDst(cache, dst);
                }
                continue;
            }

            // Block-move instructions (ldir/ldirw/lddr/lddrw/ldi/ldib/etc.) clobber their
            // operand register pairs and bc (loop counter) — flush entire cache conservatively.
            if (stripped.toLowerCase(Locale.ROOT).matches("(?:ldir|lddr|ldiw|lddw|ldirw|lddrw|ldib|ldirb|lddb|lddrb|ldi|ldd)\\b.*")) {
                cache.clear();
                continue;
            }

            // Any other write — invalidate cache entries for any register written
            Matcher mW = pWritesDst.matcher(line);
            if (mW.find()) {
                String writtenReg = mW.group(1).toLowerCase(Locale.ROOT);
                invalidateCacheForReg(cache, writtenReg);
            }
            // Shifts and unary ops write to the SECOND operand: sla N, REG
            Matcher mW2 = pWritesDst2.matcher(line);
            if (mW2.find()) {
                String writtenReg = mW2.group(1).toLowerCase(Locale.ROOT);
                invalidateCacheForReg(cache, writtenReg);
            }

            // If line stores to an xsp-relative address, invalidate stack-sourced cache entries
            // for the specific slot (and conservatively all if slot can't be determined).
            // Note: stores to (xhl+N) or (xde+N) do NOT affect (xsp+N) slots.
            if (line.contains("ld (xsp+") || line.contains("ld (XSP+")) {
                // Specific slot store: ld (xsp+N), R  → invalidate entries sourced from that slot
                Matcher mSlotStore = Pattern.compile(
                    "^\\s+ld\\s+\\(xsp\\+(\\d+)\\),\\s*(\\S+)\\s*(?:;.*)?$",
                    Pattern.CASE_INSENSITIVE).matcher(line);
                if (mSlotStore.matches()) {
                    long storedN = Long.parseLong(mSlotStore.group(1));
                    final long spDeltaSnap = spDelta;
                    // Invalidate any cache entry whose physical address resolves to this slot
                    cache.entrySet().removeIf(e -> {
                        String key = e.getKey();
                        int colon = key.indexOf(':');
                        if (colon < 0) return false;
                        String src = key.substring(colon + 1);
                        if (!src.startsWith("xsp+")) return false;
                        long cachedOrigN = Long.parseLong(src.substring(4));
                        long cacheDelta = e.getValue();
                        return cachedOrigN + cacheDelta == storedN + spDeltaSnap;
                    });
                } else {
                    // Unknown xsp store form — conservatively flush all stack entries
                    cache.entrySet().removeIf(e -> e.getKey().contains(":xsp+"));
                }
            }
            // Stores to (_global) invalidate global-sourced entries
            if (line.matches("^\\s+ld\\s+\\(_\\w+\\),.*$")) {
                cache.entrySet().removeIf(e -> {
                    String src = e.getKey().substring(e.getKey().indexOf(':') + 1);
                    return src.startsWith("(");
                });
            }
        }

        out.removeIf(Objects::isNull);
        return out;
    }

    private static void invalidateCacheForDst(Map<String, Long> cache, String dst) {
        // Remove all entries where the destination overlaps with dst (aliases).
        Set<String> aliases = registerAliases(dst);
        cache.entrySet().removeIf(e -> {
            int colon = e.getKey().indexOf(':');
            return colon >= 0 && aliases.contains(e.getKey().substring(0, colon));
        });
    }

    private static void invalidateCacheForReg(Map<String, Long> cache, String reg) {
        // Remove all entries where dst or src mentions reg (and their sub-registers)
        Set<String> aliases = registerAliases(reg);
        cache.entrySet().removeIf(e -> {
            String key = e.getKey();
            int colon = key.indexOf(':');
            if (colon < 0) return false;
            String d = key.substring(0, colon);
            String s = key.substring(colon + 1);
            return aliases.contains(d) || aliases.contains(s);
        });
    }

    // Returns the set of register names that overlap with the given register.
    // E.g. xwa overlaps wa, w, a; xhl overlaps hl, h, l; etc.
    private static Set<String> registerAliases(String reg) {
        reg = reg.toLowerCase(Locale.ROOT);
        // Banked registers only alias themselves (xbc1, etc.)
        if (reg.endsWith("1") || reg.endsWith("2")) return Set.of(reg);
        // Primary 32-bit and their sub-registers
        Map<String, Set<String>> groups = Map.of(
            "xwa", Set.of("xwa", "wa", "w", "a"),
            "xhl", Set.of("xhl", "hl", "h", "l"),
            "xbc", Set.of("xbc", "bc", "b", "c"),
            "xde", Set.of("xde", "de", "d", "e"),
            "xix", Set.of("xix", "ix"),
            "xiy", Set.of("xiy", "iy"),
            "xiz", Set.of("xiz", "iz"),
            "xsp", Set.of("xsp", "sp")
        );
        // Find which group this register belongs to
        for (Set<String> group : groups.values()) {
            if (group.contains(reg)) return group;
        }
        return Set.of(reg);
    }

    // =========================================================================
    // Pass: mergeConsecutiveShifts
    //
    // Collapse runs of consecutive sla/srl/sra N, REG into a minimal sequence
    // of <=16-count shifts (TLCS-900 max per instruction).
    //
    // Key wins in _update:
    //   sla 7 + sla 7 + sla 2 → sla 8 + sla 8  (saves 1 instruction, x8 in loop)
    //   srl 7 + srl 1          → srl 8           (saves 1 instruction, x8 in loop)
    //   srl 7 + srl 7 + srl 2  → srl 8 + srl 8  (saves 1 instruction)
    //
    // Safety: intermediate flags must be dead (checked via flagsAreDeadAfter).
    // Barrier: label, branch, call, ret, any instruction touching REG.
    // =========================================================================
    static List<String> mergeConsecutiveShifts(List<String> lines) {
        Pattern pShift = Pattern.compile(
            "^(\\s+)(sla|srl|sra)\\s+([1-9]|[1-9][0-9]*),\\s*(x?[a-z][a-z0-9]*)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");

        List<String> out = new ArrayList<>(lines);
        boolean[] drop = new boolean[out.size()];

        int i = 0;
        while (i < out.size()) {
            if (drop[i] || out.get(i) == null) { i++; continue; }
            Matcher m0 = pShift.matcher(out.get(i));
            if (!m0.matches()) { i++; continue; }

            String indent = m0.group(1);
            String mnem   = m0.group(2).toLowerCase(Locale.ROOT);
            String reg    = m0.group(4).toLowerCase(Locale.ROOT);
            int total = Integer.parseInt(m0.group(3));

            // Collect the run: consecutive shifts with same mnemonic and register,
            // with no flag consumer between them.
            List<Integer> runIdx = new ArrayList<>();
            runIdx.add(i);

            for (int j = i + 1; j < out.size(); j++) {
                if (drop[j] || out.get(j) == null) continue;
                String l = out.get(j).strip();
                if (l.isEmpty() || l.startsWith(";")) continue;
                // Label or branch terminates the run
                if (pLabel.matcher(l).matches()) break;
                if (l.toLowerCase(Locale.ROOT).matches("(?:jr|jrl|jp|call|calr|ret|reti|halt|djnz|swi).*")) break;
                // Check if this is another shift of same kind+reg
                Matcher mn = pShift.matcher(out.get(j));
                if (mn.matches()
                        && mn.group(2).equalsIgnoreCase(mnem)
                        && mn.group(4).equalsIgnoreCase(reg)) {
                    // Check that intermediate flags are dead at each step
                    // (the shift at runIdx.last sets flags; we check they're dead before j)
                    int prevRunLine = runIdx.get(runIdx.size() - 1);
                    if (!flagsAreDeadAfterLine(out, prevRunLine, pLabel)) break;
                    total += Integer.parseInt(mn.group(3));
                    runIdx.add(j);
                    continue;
                }
                // Any other instruction touching any alias of reg terminates the run.
                // Use word-boundary-like check: reg must appear as a whole token.
                // Check all aliases (e.g. wa → {wa, w, a}).
                boolean touchesReg = false;
                for (String alias : registerAliases(reg)) {
                    if (Pattern.compile("(?<![\\w.])"+Pattern.quote(alias)+"(?![\\w.])",
                            Pattern.CASE_INSENSITIVE).matcher(l).find()) {
                        touchesReg = true; break;
                    }
                }
                if (touchesReg) break;
                // flag consumers also terminate
                String t = l.toLowerCase(Locale.ROOT);
                if (asmConsumesFlags(t)) break;
                // Do not move a merged flag writer across another flag
                // writer, status change or instruction of unknown effects.
                if (!asmNeutralForFlags(t) || t.matches(".*\\b(?:sr|f|rfp)\\b.*")) break;
            }

            // Only rewrite if run has ≥2 instructions
            if (runIdx.size() < 2) { i++; continue; }

            // The final merged shift produces a different carry flag than the original last
            // shift (carry = different bit position). Only merge if flags are dead after the
            // last run instruction (i.e., no consumer of the post-shift flags).
            int lastRunLine = runIdx.get(runIdx.size() - 1);
            if (!flagsAreDeadAfterLine(out, lastRunLine, pLabel)
                    && !AsmPatterns.flagsDeadAlongSuccessors(lines, lastRunLine)) { i++; continue; }

            // Decompose total into <=16-count instructions. TLCS-900 SLA/SRL/SRA
            // take a 4-bit immediate count encoded as 1..15 and 0 => 16, so a SINGLE
            // instruction can shift by any amount 1..16 (`sra 16, xde` = EA ED 00,
            // `sra 8, xde` = EA ED 08, verified with asl -L + p2bin on as/bin).
            //
            // CRITICAL: the assembler range-checks the SOURCE literal as 1..16 and
            // REJECTS a literal `0` ("range overflow"). To emit the all-zeros count
            // nibble you must write the mnemonic count 16, NOT 0. So `sra 8; sra 8`
            // (>>16) folds to `sra 16` — never `sra 0`, which would not assemble.
            // See memory asl-shift-count-write-16-not-0. The hand-merged `sra 16`
            // form was confirmed to render correctly on real MODE7 hardware.
            List<String> replacement = new ArrayList<>();
            int rem = total;
            while (rem > 0) {
                int chunk = Math.min(rem, 16);
                replacement.add(indent + mnem + " " + chunk + ", " + reg);
                rem -= chunk;
            }

            // If the count of replacements >= run size, no net saving (can happen if total > 8*8)
            if (replacement.size() >= runIdx.size()) { i++; continue; }

            // Drop all run lines, emit new instructions at the first line
            for (int idx : runIdx) drop[idx] = true;
            // Insert replacement lines at position of first run line
            // We'll reconstruct below; use the first line slot for the first replacement,
            // and mark others null to be dropped, then re-insert remainder.
            // Simpler: rebuild via null + insertion list approach.
            out.set(runIdx.get(0), String.join("\n", replacement));
            for (int k = 1; k < runIdx.size(); k++) out.set(runIdx.get(k), null);

            i = runIdx.get(0) + 1;
        }

        // Expand any multi-line entries and filter nulls
        List<String> result = new ArrayList<>();
        for (String s : out) {
            if (s == null) continue;
            if (s.contains("\n")) {
                for (String part : s.split("\n", -1)) result.add(part);
            } else {
                result.add(s);
            }
        }
        return result;
    }

    // =========================================================================
    // Pass: removeRedundantExtz
    //
    // Drop consecutive duplicate `extz REG` / `extz REG` (idempotent).
    // =========================================================================
    static List<String> removeRedundantExtz(List<String> lines) {
        Pattern pExtz  = Pattern.compile("^\\s+extz\\s+(x?[a-z][a-z0-9]*)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");

        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i + 1 < out.size(); i++) {
            if (out.get(i) == null) continue;
            Matcher m1 = pExtz.matcher(out.get(i));
            if (!m1.matches()) continue;
            String reg = m1.group(1).toLowerCase(Locale.ROOT);
            // Find next significant line
            int j = i + 1;
            while (j < out.size()) {
                if (out.get(j) == null) { j++; continue; }
                String s = out.get(j).strip();
                if (s.isEmpty() || s.startsWith(";")) { j++; continue; }
                break;
            }
            if (j >= out.size()) continue;
            if (pLabel.matcher(out.get(j).strip()).matches()) continue;
            Matcher m2 = pExtz.matcher(out.get(j));
            if (m2.matches() && m2.group(1).equalsIgnoreCase(reg)) {
                out.set(j, null);
            }
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Helper: word/dword register test for the logical mem-source size guard.
    // Byte registers are a single letter a..l, optionally bank-suffixed
    // (a, b1, l2, ...). Everything else the ALU regex admits (wa.., bc.., x..)
    // is word or dword width, where the sim decodes logical R,(mem) forms.
    // =========================================================================
    private static final Pattern BYTE_REG =
        Pattern.compile("^(?:[a-l]\\d?|i[xyz][hl])$", Pattern.CASE_INSENSITIVE);

    static boolean isWordOrDwordReg(String reg) {
        return !BYTE_REG.matcher(reg).matches();
    }

    // =========================================================================
    // Pass: foldReloadIntoAluMemOperand
    //
    // ld xwa,(xsp+N) ; add R, xwa  →  add R, (xsp+N)  (drop the reload)
    // Ported from Ir2Tlcs900.java.
    //
    // Covers both the arithmetic (add/adc/sub/sbc) and logical (and/or/xor)
    // R,(mem) source forms. Operand order is preserved (R OP xwa → R OP (mem)),
    // so this fold does not rely on commutativity. The logical R,(mem) forms
    // exist on TLCS-900 (word/dword prefix, op2 0xC0/0xD0/0xE0) and the sim
    // decodes them for msz>=2 — see memory [[mode7-logical-mem-operand-alu]].
    // =========================================================================
    static List<String> foldReloadIntoAluMemOperand(List<String> lines) {
        return AsmPatterns.foldReloadAlu(lines);
    }

    private static List<String> legacyReloadIntoAluMemOperand(List<String> lines) {
        Pattern pLoad = Pattern.compile(
            "^\\s+ld\\s+(xwa|wa),\\s*(\\(xsp\\+(\\d+)\\))\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pAlu = Pattern.compile(
            "^\\s+(add|adc|sub|sbc|and|or|xor)\\s+(x?[a-z]+\\d?),\\s*(xwa|wa)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        Pattern pTouchesAcc = Pattern.compile(
            "(?<![\\w.])(xwa|wa|w|a)(?![\\w.])", Pattern.CASE_INSENSITIVE);
        Pattern pStackDisturb = Pattern.compile(
            "^\\s+(push|pop)\\b|(?<![\\w.])xsp(?![\\w.])", Pattern.CASE_INSENSITIVE);
        Pattern pMemStore = Pattern.compile("^\\s+ld\\s+\\(", Pattern.CASE_INSENSITIVE);

        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) == null) continue;
            Matcher mLoad = pLoad.matcher(out.get(i));
            if (!mLoad.matches()) continue;
            String acc   = mLoad.group(1).toLowerCase(Locale.ROOT);
            String memOp = mLoad.group(2);
            long n = Long.parseLong(mLoad.group(3));
            if (n < 0 || n > 0x7FFF) continue;

            int consumerAt = -1;
            boolean bail = false;
            for (int j = i + 1; j < out.size(); j++) {
                if (out.get(j) == null) continue;
                String core = out.get(j).split(";", 2)[0];
                if (core.trim().isEmpty()) continue;
                if (pLabel.matcher(core.trim()).matches()) { bail = true; break; }
                String lc = core.trim().toLowerCase(Locale.ROOT);
                if (lc.startsWith("jr") || lc.startsWith("jp") || lc.startsWith("jrl")
                        || lc.startsWith("call") || lc.startsWith("calr") || lc.startsWith("ret")
                        || lc.startsWith("djnz") || lc.startsWith("reti") || lc.startsWith("halt")
                        || lc.startsWith("swi")) { bail = true; break; }

                Matcher mAlu = pAlu.matcher(core);
                if (mAlu.matches() && mAlu.group(3).equalsIgnoreCase(acc)) {
                    // The logical R,(mem) source forms are decoded by the sim
                    // only at word/dword size (msz>=2); a byte-size logical
                    // mem-source uses the 8F prefix shared with bit-ops/JP and
                    // must not be emitted. Restrict and/or/xor to word (wa..)
                    // or dword (x..) destinations. Arithmetic ops are unaffected.
                    String aluOp  = mAlu.group(1).toLowerCase(Locale.ROOT);
                    String aluDst = mAlu.group(2).toLowerCase(Locale.ROOT);
                    if (registerAliases(acc).contains(aluDst)) { bail = true; break; }
                    boolean logical = aluOp.equals("and") || aluOp.equals("or") || aluOp.equals("xor");
                    if (logical && !isWordOrDwordReg(aluDst)) { bail = true; break; }
                    consumerAt = j; break;
                }
                if (pStackDisturb.matcher(core).find()) { bail = true; break; }
                if (pMemStore.matcher(core).find())     { bail = true; break; }
                if (pTouchesAcc.matcher(core).find())   { bail = true; break; }
            }

            if (bail || consumerAt < 0) continue;
            if (!accDeadAfter(out, consumerAt, acc, pLabel)) continue;

            String consumer = out.get(consumerAt);
            String repl = consumer.replaceFirst(
                ",\\s*(?i:" + acc + ")(?![\\w.])",
                Matcher.quoteReplacement(", " + memOp));
            out.set(consumerAt, repl);
            out.set(i, null);
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Pass: foldPushImmediate
    //
    // ld wa, K ; push wa  →  pushw K   (when WA dead after push and 0 <= K <= 0xFFFF)
    // Ported from Ir2Tlcs900.java.
    // =========================================================================
    static List<String> foldPushImmediate(List<String> lines) {
        return AsmPatterns.foldPushImmediates(lines);
    }

    private static List<String> legacyPushImmediate(List<String> lines) {
        Pattern pLdWa = Pattern.compile(
            "^\\s+ld\\s+wa,\\s*(-?(?:0x[0-9a-f]+|[0-9][0-9a-f]*h|[0-9]+))\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pPushWa = Pattern.compile("^\\s+push\\s+wa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pLabel  = Pattern.compile("^[.\\w].*:.*$");
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i + 1 < out.size(); i++) {
            if (out.get(i) == null || out.get(i + 1) == null) continue;
            Matcher mLd = pLdWa.matcher(out.get(i));
            if (!mLd.matches()) continue;
            if (!pPushWa.matcher(out.get(i + 1)).matches()) continue;
            long v;
            try { v = parseSignedImm(mLd.group(1)); } catch (NumberFormatException e) { continue; }
            if (v < 0 || v > 0xFFFF) continue;
            boolean deadViaCall = false;
            for (int k = i + 2; k < out.size(); k++) {
                if (out.get(k) == null) continue;
                String c = out.get(k).split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                if (c.isEmpty()) continue;
                deadViaCall = c.startsWith("call") || c.startsWith("calr");
                break;
            }
            if (!deadViaCall && !accDeadAfter(out, i + 1, "wa", pLabel)) continue;
            out.set(i, null);
            out.set(i + 1, "\tpushw " + mLd.group(1));
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Pass: simplifyZeroCompareBranches
    //
    // cp {a|wa|xwa}, 0 ; jr Z/NZ, L  →  or {reg},{reg} ; jr Z/NZ, L
    // Ported from Ir2Tlcs900.java.
    // =========================================================================
    static List<String> eliminateByteMasksBeforeExtz(List<String> lines) {
        return AsmPatterns.eliminateByteMasksBeforeExtend(lines);
    }

    private static List<String> legacyByteMasksBeforeExtz(List<String> lines) {
        Pattern mask = Pattern.compile("^\\s+and\\s+wa,\\s*(?:0ffh|255|0xff)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern extend = Pattern.compile("^\\s+extz\\s+wa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern label = Pattern.compile("^[.\\w].*:.*$");
        List<String> out = new ArrayList<>(lines.size());
        for (int index = 0; index < lines.size(); index++) {
            int flagsStart = index + 1;
            if (index + 2 < lines.size() && lines.get(index + 2).matches("(?i)^\\s+extz\\s+xwa\\s*(?:;.*)?$"))
                flagsStart++;
            if (index + 1 < lines.size() && mask.matcher(lines.get(index)).matches()
                    && extend.matcher(lines.get(index + 1)).matches()
                    && flagsAreDeadAfterLine(lines, flagsStart, label)) continue;
            out.add(lines.get(index));
        }
        return out;
    }

    static List<String> simplifyZeroCompareBranches(List<String> lines) {
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        Pattern pBr = Pattern.compile("^\\s+jr(?:l)?\\s+(Z|NZ),\\s*(\\S+)\\s*(?:;.*)?$");
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            String raw = out.get(i);
            String core = raw.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (!core.startsWith("cp ")) continue;
            String ops = core.substring(3).trim();
            int comma = ops.indexOf(',');
            if (comma < 0) continue;
            String lhs = ops.substring(0, comma).trim();
            String rhs = ops.substring(comma + 1).trim();
            if (AsmPatterns.width(lhs) == 0) continue;
            if (!(rhs.equals("0") || rhs.equals("0h") || rhs.equals("00h")
                    || rhs.equals("0000h") || rhs.equals("00000000h"))) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).matches("^\\s*(;.*)?$")) j++;
            if (j >= out.size()) continue;
            if (pLabel.matcher(out.get(j).trim()).matches()) continue;
            if (!pBr.matcher(out.get(j)).matches()) continue;
            out.set(i, "\tor " + lhs + ", " + lhs);
        }
        return out;
    }

    // =========================================================================
    // Utilities (ported from Ir2Tlcs900.java)
    // =========================================================================

    static boolean flagsAreDeadAfterLine(List<String> lines, int startIdx, Pattern pLabel) {
        for (int k = startIdx + 1; k < lines.size(); k++) {
            String raw = lines.get(k);
            if (raw == null) continue;
            if (raw.matches("^\\s*(;.*)?$")) continue;
            String t = raw.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (t.isEmpty()) continue;
            if (pLabel.matcher(t).matches()) return false;
            if (t.matches(".*\\b(?:sr|f|rfp)\\b.*")) return false;
            if (asmConsumesFlags(t)) return false;
            if (asmClobbersFlags(t)) return true;
            if (asmNeutralForFlags(t)) continue;
            return false;
        }
        return false;
    }

    static boolean accDeadAfter(List<String> out, int consumerAt, String acc, Pattern pLabel) {
        boolean pendA = true, pendW = true, pendU = acc.equalsIgnoreCase("xwa");
        Pattern pMentionAcc = Pattern.compile(
            "(?<![\\w.])(xwa|wa|w|a)(?![\\w.])", Pattern.CASE_INSENSITIVE);
        Pattern pLdXwa = Pattern.compile("^\\s+ld\\s+xwa,\\s*(.*)$", Pattern.CASE_INSENSITIVE);
        Pattern pLdWa  = Pattern.compile("^\\s+ld\\s+wa,\\s*(.*)$",  Pattern.CASE_INSENSITIVE);
        Pattern pLdA   = Pattern.compile("^\\s+ld\\s+a,\\s*(.*)$",   Pattern.CASE_INSENSITIVE);
        Pattern pLdW   = Pattern.compile("^\\s+ld\\s+w,\\s*(.*)$",   Pattern.CASE_INSENSITIVE);
        Pattern pXorWW = Pattern.compile("^\\s+xor\\s+w,\\s*w\\s*$", Pattern.CASE_INSENSITIVE);
        Pattern pExtWa = Pattern.compile("^\\s+ext[zs]\\s+(?:wa|xwa)\\s*$", Pattern.CASE_INSENSITIVE);

        for (int k = consumerAt + 1; k < out.size(); k++) {
            if (out.get(k) == null) continue;
            String core = out.get(k).split(";", 2)[0];
            if (core.trim().isEmpty()) continue;
            if (pLabel.matcher(core.trim()).matches()) return false;
            String lc = core.trim().toLowerCase(Locale.ROOT);
            if (lc.startsWith("jr") || lc.startsWith("jp") || lc.startsWith("jrl")
                    || lc.startsWith("call") || lc.startsWith("calr") || lc.startsWith("ret")
                    || lc.startsWith("djnz") || lc.startsWith("reti") || lc.startsWith("halt")
                    || lc.startsWith("swi")) return false;

            Matcher m;
            if ((m = pLdXwa.matcher(core)).matches()) {
                if (!pMentionAcc.matcher(m.group(1)).find()) { pendA = pendW = pendU = false; }
                else return false;
            } else if ((m = pLdWa.matcher(core)).matches()) {
                if (!pMentionAcc.matcher(m.group(1)).find()) { pendA = pendW = false; }
                else return false;
            } else if ((m = pLdA.matcher(core)).matches()) {
                if (!pMentionAcc.matcher(m.group(1)).find()) { pendA = false; }
                else return false;
            } else if ((m = pLdW.matcher(core)).matches()) {
                if (!pMentionAcc.matcher(m.group(1)).find()) { pendW = false; }
                else return false;
            } else if (pXorWW.matcher(core).matches()) {
                pendW = false;
            } else if (pExtWa.matcher(core).matches()) {
                if (pendA || pendW) return false;
                pendU = false;
            } else if (pMentionAcc.matcher(core).find()) {
                return false;
            }
            if (!pendA && !pendW && !pendU) return true;
        }
        return false;
    }

    static boolean asmConsumesFlags(String t) {
        if (t.startsWith("scc ")) return true;
        if (t.startsWith("adc ") || t.startsWith("sbc ")) return true;
        if (t.startsWith("retc ") || t.startsWith("callc ")) return true;
        if (t.startsWith("ret ")) {
            String cc = t.substring(4).trim();
            return !cc.isEmpty();
        }
        Matcher mJ = Pattern.compile("^(?:jr|jrl|jp)\\s+([a-z]+)\\s*,").matcher(t);
        if (mJ.find()) {
            String cc = mJ.group(1).toUpperCase(Locale.ROOT);
            // Every conditional branch reads flags, including MI/PL/V/NV and
            // unfamiliar assembler aliases. A missing alias must not mean dead.
            return !cc.isEmpty();
        }
        return false;
    }

    static boolean asmClobbersFlags(String t) {
        return t.startsWith("cp ")
            || t.startsWith("add ") || t.startsWith("sub ")
            || t.startsWith("and ") || t.startsWith("or ") || t.startsWith("xor ")
            || t.startsWith("sla ") || t.startsWith("sra ") || t.startsWith("srl ")
            || t.startsWith("neg ");
    }

    static boolean asmNeutralForFlags(String t) {
        if (t.startsWith("ld ") || t.startsWith("lda ")) return true;
        // EXTZ changes only the upper register lanes, not status flags.
        // A later logical operation may kill the preceding shift's flags.
        if (t.matches("extz (?:wa|bc|de|hl|ix|iy|iz|xwa|xbc|xde|xhl|xix|xiy|xiz)")) return true;
        if (t.startsWith("push ") || t.startsWith("pop ") || t.startsWith("pushw ")) return true;
        if (t.equals("di") || t.equals("ei")) return true;
        return false;
    }

    static long parseSignedImm(String s) {
        s = s.trim();
        boolean neg = s.startsWith("-");
        if (neg) s = s.substring(1);
        long v;
        if (s.startsWith("0x") || s.startsWith("0X")) v = Long.parseLong(s.substring(2), 16);
        else if (s.endsWith("h") || s.endsWith("H"))  v = Long.parseLong(s.substring(0, s.length() - 1), 16);
        else v = Long.parseLong(s);
        return neg ? -v : v;
    }

    static OptionalLong parseAsmImmediate(String s) {
        int len = s.length();
        int start = 0;
        while (start < len && s.charAt(start) <= ' ') start++;
        while (len > start && s.charAt(len - 1) <= ' ') len--;
        if (start == len) return OptionalLong.empty();
        boolean neg = false;
        char c0 = s.charAt(start);
        if (c0 == '-') {
            neg = true;
            start++;
            if (start == len) return OptionalLong.empty();
            c0 = s.charAt(start);
        }
        int radix = 10;
        if (c0 == '0' && start + 1 < len && (s.charAt(start + 1) == 'x' || s.charAt(start + 1) == 'X')) {
            radix = 16;
            start += 2;
            if (start == len) return OptionalLong.empty();
        } else if (len - start >= 2 && (s.charAt(len - 1) == 'h' || s.charAt(len - 1) == 'H')) {
            radix = 16;
            len--;
        } else if (c0 < '0' || c0 > '9') {
            if (c0 != '+') return OptionalLong.empty();
        }
        for (int i = start; i < len; i++) {
            char c = s.charAt(i);
            if (i == start && (c == '+' || c == '-')) continue;
            if (radix == 10) {
                if (c < '0' || c > '9') return OptionalLong.empty();
            } else {
                boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
                if (!hex) return OptionalLong.empty();
            }
        }
        try { return OptionalLong.of(parseSignedImm(s)); }
        catch (NumberFormatException e) { return OptionalLong.empty(); }
    }

    // =========================================================================
    // Pass: foldStackLoadMovePairs
    //
    // ld xwa, (xsp+N) ; ld xhl|xbc|xde, xwa  →  ld xhl|xbc|xde, (xsp+N)
    // ld  wa, (xsp+N) ; ld  hl| bc| de,  wa  →  ld  hl| bc| de, (xsp+N)
    // Ported from Ir2Tlcs900.java.
    // =========================================================================
    static List<String> foldStackLoadMovePairs(List<String> lines) {
        return foldDirectLoadCopies(lines);
    }

    private static List<String> legacyStackLoadMovePairs(List<String> lines) {
        Pattern pLdWaStack  = Pattern.compile("^\\s+ld\\s+wa,\\s*(\\(xsp\\+[^)]+\\))\\s*(?:;.*)?$",
                                              Pattern.CASE_INSENSITIVE);
        Pattern pLdXwaStack = Pattern.compile("^\\s+ld\\s+xwa,\\s*(\\(xsp\\+[^)]+\\))\\s*(?:;.*)?$",
                                              Pattern.CASE_INSENSITIVE);
        Pattern pLdFromWa   = Pattern.compile("^\\s+ld\\s+(hl|bc|de),\\s*wa\\s*(?:;.*)?$",
                                              Pattern.CASE_INSENSITIVE);
        Pattern pLdFromXwa  = Pattern.compile("^\\s+ld\\s+(xhl|xbc|xde|xiz|xiy|xix),\\s*xwa\\s*(?:;.*)?$",
                                              Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");

        List<String> out = new ArrayList<>(lines);
        boolean[] drop = new boolean[out.size()];
        for (int i = 0; i < out.size(); i++) {
            if (drop[i]) continue;
            Matcher mWa  = pLdWaStack.matcher(out.get(i));
            Matcher mXwa = pLdXwaStack.matcher(out.get(i));
            if (!mWa.matches() && !mXwa.matches()) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).matches("^\\s*(;.*)?$")) j++;
            if (j >= out.size() || pLabel.matcher(out.get(j).trim()).matches()) continue;
            if (mWa.matches()) {
                Matcher mDst = pLdFromWa.matcher(out.get(j));
                if (mDst.matches() && accDeadAfter(out, j, "wa", pLabel)) {
                    out.set(i, "\tld " + mDst.group(1).toLowerCase(Locale.ROOT) + ", " + mWa.group(1));
                    drop[j] = true;
                }
            } else {
                Matcher mDst = pLdFromXwa.matcher(out.get(j));
                if (mDst.matches() && accDeadAfter(out, j, "xwa", pLabel)) {
                    out.set(i, "\tld " + mDst.group(1).toLowerCase(Locale.ROOT) + ", " + mXwa.group(1));
                    drop[j] = true;
                }
            }
        }
        List<String> shrunk = new ArrayList<>(out.size());
        for (int i = 0; i < out.size(); i++) if (!drop[i]) shrunk.add(out.get(i));
        return shrunk;
    }

    // =========================================================================
    // Pass: removeRedundantOrAfterAndForZeroBranch
    //
    // and REG, IMM ; or REG, REG ; jr Z/NZ, L  →  drop the `or REG, REG`
    // `and` already sets Z/NZ, so the self-test OR is redundant.
    // Also: and wa, IMM8 ; or xwa, xwa when upper16(xwa) is provably zero.
    // Ported from Ir2Tlcs900.java.
    // =========================================================================
    static List<String> removeRedundantOrAfterAndForZeroBranch(List<String> lines) {
        Pattern pAnd   = Pattern.compile("^\\s+and\\s+([wabcdehl]|x?(?:wa|bc|de|hl)),\\s*([^\\s;]+)\\s*(?:;.*)?$",
                                         Pattern.CASE_INSENSITIVE);
        Pattern pOrSelf = Pattern.compile("^\\s+or\\s+([wabcdehl]|x?(?:wa|bc|de|hl)),\\s*([wabcdehl]|x?(?:wa|bc|de|hl))\\s*(?:;.*)?$",
                                          Pattern.CASE_INSENSITIVE);
        Pattern pJ     = Pattern.compile("^\\s+(?:jr|jrl|jp)\\s+([a-z]+)\\s*,\\s*([^;]+?)\\s*(?:;.*)?$",
                                         Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");

        List<String> out = new ArrayList<>(lines);
        boolean[] xwaUpper16Zero = computeXwaUpper16ZeroBefore(out);
        boolean[] drop = new boolean[out.size()];

        for (int i = 0; i < out.size(); i++) {
            Matcher mAnd = pAnd.matcher(out.get(i));
            if (!mAnd.matches()) continue;
            String andReg = mAnd.group(1).toLowerCase(Locale.ROOT);
            int j = i + 1;
            while (j < out.size()) {
                AsmPatterns.Instruction copy = AsmPatterns.parse(out.get(j));
                if (copy.op().isEmpty()) { j++; continue; }
                // Flag-neutral ordinary register copies may save the tested
                // value without changing it. No memory auto-update or bank state.
                if (copy.op().equals("ld") && AsmPatterns.width(copy.left()) != 0
                        && AsmPatterns.width(copy.left()) == AsmPatterns.width(copy.right())
                        && !AsmPatterns.aliases(andReg).contains(copy.left())) { j++; continue; }
                break;
            }
            if (j >= out.size() || pLabel.matcher(out.get(j).trim()).matches()) continue;
            Matcher mOr = pOrSelf.matcher(out.get(j));
            if (!mOr.matches()) continue;
            String lhs = mOr.group(1).toLowerCase(Locale.ROOT);
            String rhs = mOr.group(2).toLowerCase(Locale.ROOT);
            if (!lhs.equals(rhs)) continue;
            boolean sameReg   = lhs.equals(andReg);
            boolean waToXwa   = andReg.equals("wa") && lhs.equals("xwa") && xwaUpper16Zero[i];
            boolean wideToByte = lowByteMaskDefinesZero(andReg, lhs, mAnd.group(2));
            if (!(sameReg || waToXwa || wideToByte)) continue;
            int k = j + 1;
            while (k < out.size() && out.get(k).matches("^\\s*(;.*)?$")) k++;
            if (k >= out.size() || pLabel.matcher(out.get(k).trim()).matches()) continue;
            Matcher mJ = pJ.matcher(out.get(k));
            if (!mJ.matches()) continue;
            String cc = mJ.group(1).toUpperCase(Locale.ROOT);
            if (!(cc.equals("Z") || cc.equals("NZ") || cc.equals("EQ") || cc.equals("NE"))) continue;
            if (wideToByte && !flagsDeadOnBranchSuccessors(out, k, mJ.group(2).trim())) continue;
            drop[j] = true;
        }

        List<String> shrunk = new ArrayList<>(out.size());
        for (int i = 0; i < out.size(); i++) if (!drop[i]) shrunk.add(out.get(i));
        return shrunk;
    }

    static boolean lowByteMaskDefinesZero(String source, String destination, String immediate) {
        OptionalLong mask = parseAsmImmediate(immediate);
        String pair = source.startsWith("x") ? source.substring(1) : source;
        return pair.matches("wa|bc|de|hl") && destination.equals(pair.substring(1))
            && mask.isPresent() && mask.getAsLong() >= 0 && mask.getAsLong() <= 255;
    }

    /** The byte and wider logical operations agree on Z but can differ on S/P/H. */
    static boolean flagsDeadOnBranchSuccessors(List<String> lines, int branch, String target) {
        int[] range = enclosingFunctionRange(lines, branch);
        List<String> slice = lines.subList(range[0], range[1]);
        Map<String, Integer> labels = collectLocalLabels(slice);
        Integer destination = labels.get(target.toLowerCase(Locale.ROOT));
        if (destination == null) return false;
        return flagsDeadFromStarts(slice, labels, List.of(branch - range[0] + 1, destination));
    }

    /** True when every path after index overwrites all flags before any flag read. */
    static boolean flagsDeadAfterInstruction(List<String> lines, int index) {
        int[] range = enclosingFunctionRange(lines, index);
        List<String> slice = lines.subList(range[0], range[1]);
        return flagsDeadFromStarts(slice, collectLocalLabels(slice), List.of(index - range[0] + 1));
    }

    private static int[] enclosingFunctionRange(List<String> lines, int index) {
        int start = index;
        while (start >= 0 && !lines.get(start).split(";", 2)[0].strip().matches("_[\\w.$]+:")) start--;
        if (start < 0) return new int[]{0, lines.size()};
        int end = index + 1;
        while (end < lines.size()) {
            String core = lines.get(end).split(";", 2)[0].strip();
            if (core.matches("_[\\w.$]+:") || core.equalsIgnoreCase("end")) break;
            end++;
        }
        return new int[]{start, end};
    }

    private static Map<String, Integer> collectLocalLabels(List<String> lines) {
        Map<String, Integer> labels = new HashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String t = lines.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (t.endsWith(":")) labels.put(t.substring(0, t.length() - 1), i);
        }
        return labels;
    }

    private static boolean flagsDeadFromStarts(List<String> lines, Map<String, Integer> labels, List<Integer> starts) {
        ArrayDeque<Integer> work = new ArrayDeque<>(starts);
        Set<Integer> seen = new HashSet<>();
        while (!work.isEmpty()) {
            int i = work.removeFirst();
            if (i >= lines.size() || seen.size() > 1000) return false;
            if (!seen.add(i)) continue;
            String t = lines.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (t.isEmpty() || t.startsWith(".") && t.endsWith(":")) {
                work.add(i + 1);
            } else if (t.matches("(?:cp[bw]?|add[bw]?|sub[bw]?|and|or|xor)\\s+.+")
                    || t.matches("(?:sla|sra|srl|sll)\\s+(?:1[0-6]|[1-9]),\\s*.+")) {
                // All flags potentially changed are now overwritten.
            } else if (t.matches("(?:ld[bw]?|lda|extz|exts|inc|dec|pushw?|pop)\\s+.+")
                    && !t.matches(".*\\b(?:sr|f|rfp|af)\\b.*")) {
                work.add(i + 1);
            } else if (t.startsWith("bit ")) {
                int j = i + 1;
                while (j < lines.size() && lines.get(j).split(";", 2)[0].strip().isEmpty()) j++;
                if (j >= lines.size()) return false;
                Matcher zBranch = Pattern.compile("(?:jr|jrl|jp)\\s+(?:z|nz),\\s*([.\\w$]+)").matcher(
                    lines.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT));
                if (!zBranch.matches() || !labels.containsKey(zBranch.group(1))) return false;
                work.add(j + 1);
                work.add(labels.get(zBranch.group(1)));
            } else {
                Matcher jump = Pattern.compile("(?:jr|jrl|jp)\\s+([.\\w$]+)").matcher(t);
                if (!jump.matches() || !labels.containsKey(jump.group(1))) return false;
                work.add(labels.get(jump.group(1)));
            }
        }
        return true;
    }

    /** Hoist zero-dependency early-exit guards ahead of prologue pushes and frame
     * allocation in VOID_SCRATCH_ABI functions, preserving exact memory effects and
     * verifying that the main path does not consume flags from the hoisted guard. */
    static List<String> shrinkWrapEarlyExits(List<String> lines) {
        var out = new ArrayList<>(lines);
        if (!lines.contains(AsmPatterns.BANK_ZERO_ABI)) return out;
        String allText = String.join("\n", out);
        for (int start = out.size() - 1; start >= 0; start--) {
            String header = out.get(start).split(";", 2)[0].strip();
            if (!header.matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !out.get(end).split(";", 2)[0].strip().matches("_[\\w.$]+:")
                    && !out.get(end).split(";", 2)[0].strip().equalsIgnoreCase("end")) end++;
            boolean voidScratch = false;
            for (int k = start + 1; k < end; k++) {
                String raw = out.get(k).strip();
                if (raw.equals(AsmPatterns.VOID_SCRATCH_ABI)) voidScratch = true;
                if (!raw.split(";", 2)[0].isBlank()) break;
            }
            if (!voidScratch) continue;
            var pos = new ArrayList<Integer>();
            var code = new ArrayList<AsmPatterns.Instruction>();
            for (int k = start + 1; k < end; k++) {
                String c = out.get(k).split(";", 2)[0].strip();
                if (c.isEmpty() || c.toLowerCase(Locale.ROOT).matches("[\\w.$]+\\s+(?:equ|eval)\\s+.+")) continue;
                pos.add(k); code.add(AsmPatterns.parse(out.get(k)));
            }
            int saves = 0, savedBytes = 0;
            var savedLanes = new HashSet<String>();
            while (saves < code.size() && code.get(saves).op().equals("push")
                    && AsmPatterns.registerBytes(code.get(saves).left()).size() >= 2) {
                var lb = AsmPatterns.registerBytes(code.get(saves).left());
                savedLanes.addAll(lb);
                savedBytes += lb.size();
                saves++;
            }
            int last = code.size() - 1;
            if (last <= 2 * saves || !code.get(last).equals(new AsmPatterns.Instruction("ret", "", ""))) continue;
            boolean mirrored = true;
            for (int k = 0; k < saves; k++)
                if (!code.get(last - 1 - k).equals(new AsmPatterns.Instruction("pop", code.get(k).left(), ""))) mirrored = false;
            if (!mirrored) continue;
            int body = saves, epilogueEnd = last - saves;
            int frame = 0;
            if (body < epilogueEnd && code.get(body).op().equals("add")
                    && code.get(body).left().equals("xsp") && code.get(body).right().matches("-\\d+")) {
                frame = Integer.parseInt(code.get(body).right().substring(1));
                epilogueEnd--;
                if (epilogueEnd <= body || !(code.get(epilogueEnd).equals(
                        new AsmPatterns.Instruction("add", "xsp", Integer.toString(frame)))
                        || (frame <= 8 && code.get(epilogueEnd).equals(
                            new AsmPatterns.Instruction("inc", Integer.toString(frame), "xsp"))))) continue;
                body++;
            } else if (body < epilogueEnd && code.get(body).op().equals("dec")
                    && code.get(body).right().equals("xsp") && code.get(body).left().matches("[1-8]")) {
                frame = Integer.parseInt(code.get(body).left());
                epilogueEnd--;
                if (epilogueEnd <= body || !(code.get(epilogueEnd).equals(
                        new AsmPatterns.Instruction("add", "xsp", Integer.toString(frame)))
                        || code.get(epilogueEnd).equals(
                            new AsmPatterns.Instruction("inc", Integer.toString(frame), "xsp")))) continue;
                body++;
            }
            if (saves == 0 && frame == 0) continue;
            // Reject any extra ret inside body.
            boolean midRet = false;
            for (int k = body; k < epilogueEnd; k++)
                if (code.get(k).op().matches("ret|reti|retd")) { midRet = true; break; }
            if (midRet || body + 2 >= epilogueEnd) continue;

            // Shape B: ld a, (_sym) ; [ld R_copy, a] ; or a, a ; jr/jrl NZ|Z, .Lmain ; ldb (xsp+K), IMM ; jr/jrl .Lexit ; .Lmain:
            // where .Lexit: ld a, (xsp+K) ; ld (_sym2), a ; [add xsp, frame] ; pop... ; ret
            int k = body;
            var load = code.get(k);
            if (saves >= 2 && load.op().equals("ld") && load.left().equals("a") && load.right().matches("\\(_[\\w.$]+(?:\\+\\d+)?\\)")) {
                int copyIdx = -1;
                int afterLoad = k + 1;
                if (afterLoad < epilogueEnd && code.get(afterLoad).op().equals("ld")
                        && code.get(afterLoad).right().equals("a")
                        && ((AsmPatterns.registerBytes(code.get(afterLoad).left()).size() == 1
                                && !code.get(afterLoad).left().equals("a")
                                && savedLanes.containsAll(AsmPatterns.registerBytes(code.get(afterLoad).left())))
                            || (frame > 0 && AsmPatterns.stackMemory(code.get(afterLoad).left())
                                && Integer.parseInt(code.get(afterLoad).left().substring(5, code.get(afterLoad).left().length() - 1)) < frame))) {
                    copyIdx = afterLoad;
                    afterLoad++;
                }
                if (afterLoad + 4 < epilogueEnd
                        && code.get(afterLoad).equals(new AsmPatterns.Instruction("or", "a", "a"))
                        && code.get(afterLoad + 1).op().matches("jr|jrl")
                        && code.get(afterLoad + 1).left().matches("z|nz")
                        && !code.get(afterLoad + 1).right().isEmpty()
                        && parseAsmImmediate(code.get(afterLoad + 2).right()).isPresent()
                        && code.get(afterLoad + 3).op().matches("jr|jrl")
                        && code.get(afterLoad + 3).right().isEmpty()
                        && code.get(afterLoad + 4).op().equals(code.get(afterLoad + 1).right() + ":")) {
                    var initOp = code.get(afterLoad + 2);
                    long initImm = parseAsmImmediate(initOp.right()).getAsLong();
                    boolean stackSlotInit = initOp.op().equals("ldb") && AsmPatterns.stackMemory(initOp.left());
                    int regInitBytes = initOp.op().equals("ld") ? AsmPatterns.registerBytes(initOp.left()).size() : 0;
                    boolean regSlotInit = (regInitBytes == 1 || regInitBytes == 2)
                        && savedLanes.containsAll(AsmPatterns.registerBytes(initOp.left()))
                        && initImm >= 0 && initImm <= 255;
                    String slot = initOp.left();
                    String exitLbl = code.get(afterLoad + 3).left();
                    boolean epilogueLoadMatches = epilogueEnd - 3 > afterLoad + 4
                        && ((stackSlotInit && code.get(epilogueEnd - 2).equals(new AsmPatterns.Instruction("ld", "a", slot)))
                            || (regSlotInit && code.get(epilogueEnd - 2).equals(
                                new AsmPatterns.Instruction("ld", regInitBytes == 1 ? "a" : "wa", slot))));
                    if ((stackSlotInit || regSlotInit) && epilogueLoadMatches
                            && code.get(epilogueEnd - 3).op().equals(exitLbl + ":")
                            && code.get(epilogueEnd - 1).op().equals("ld")
                            && code.get(epilogueEnd - 1).right().equals("a")
                            && code.get(epilogueEnd - 1).left().matches("\\(_[\\w.$]+(?:\\+\\d+)?\\)")) {
                        if (flagsDeadAfterInstruction(out.subList(start, end), pos.get(afterLoad + 4) - start)) {
                            String rawLoadSrc = out.get(pos.get(k)).split(";", 2)[0].strip();
                            rawLoadSrc = rawLoadSrc.substring(rawLoadSrc.indexOf(',') + 1).strip();
                            String rawImm = out.get(pos.get(afterLoad + 2)).split(";", 2)[0].strip();
                            rawImm = rawImm.substring(rawImm.indexOf(',') + 1).strip();
                            String rawStoreDst = out.get(pos.get(epilogueEnd - 1)).split(";", 2)[0].strip();
                            rawStoreDst = rawStoreDst.substring(rawStoreDst.indexOf(' ') + 1, rawStoreDst.indexOf(',')).strip();
                            String cc = code.get(afterLoad + 1).left().toUpperCase(Locale.ROOT);
                            String enterLbl = ".Lsw_enter_" + start;
                            while (allText.contains(enterLbl)) enterLbl += "_";
                            allText += "\n" + enterLbl;
                            String guard = "\tld a, " + rawLoadSrc + "\n"
                                + "\tor a, a\n"
                                + "\tjr " + cc + ", " + enterLbl + "\n"
                                + "\tldb " + rawStoreDst + ", " + rawImm + "\n"
                                + "\tret\n"
                                + enterLbl + ":\n"
                                + out.get(pos.get(0));
                            out.set(pos.get(0), guard);
                            out.set(pos.get(k), AsmPatterns.emit(out.get(pos.get(k)), "; shrink-wrapped early-exit guard"));
                            for (int r = afterLoad; r <= afterLoad + 3; r++)
                                out.set(pos.get(r), AsmPatterns.emit(out.get(pos.get(r)), "; shrink-wrapped early-exit"));
                            continue;
                        }
                    }
                }
            }

            // Shape A: cpb/cpw (_sym), imm ; jr/jrl cc, .Lexit  where .Lexit: is directly at epilogueEnd.
            if (saves >= 2 && (code.get(body).op().matches("cpb|cpw")
                        && code.get(body).left().matches("\\(_[\\w.$]+(?:\\+\\d+)?\\)")
                        && parseAsmImmediate(code.get(body).right()).isPresent())
                    && code.get(body + 1).op().matches("jr|jrl")
                    && !code.get(body + 1).right().isEmpty()
                    && epilogueEnd - 1 > body + 1
                    && code.get(epilogueEnd - 1).op().equals(code.get(body + 1).right() + ":")
                    && flagsDeadAfterInstruction(out.subList(start, end), pos.get(body + 1) - start)) {
                String inv = switch (code.get(body + 1).left()) {
                    case "z" -> "NZ"; case "nz" -> "Z";
                    case "c", "ult" -> "NC"; case "nc", "uge" -> "C";
                    case "ule" -> "UGT"; case "ugt" -> "ULE";
                    case "lt" -> "GE"; case "ge" -> "LT";
                    case "le" -> "GT"; case "gt" -> "LE";
                    default -> null;
                };
                if (inv != null) {
                    String rawGuard = out.get(pos.get(body)).split(";", 2)[0].strip();
                    String enterLbl = ".Lsw_enter_" + start;
                    while (allText.contains(enterLbl)) enterLbl += "_";
                    allText += "\n" + enterLbl;
                    String prefix = "\t" + rawGuard + "\n"
                        + "\tjr " + inv + ", " + enterLbl + "\n"
                        + "\tret\n"
                        + enterLbl + ":\n"
                        + out.get(pos.get(0));
                    out.set(pos.get(0), prefix);
                    out.set(pos.get(body), AsmPatterns.emit(out.get(pos.get(body)), "; shrink-wrapped early-exit guard"));
                    out.set(pos.get(body + 1), AsmPatterns.emit(out.get(pos.get(body + 1)), "; shrink-wrapped early-exit branch"));
                    continue;
                }
            }

            // Shape C: pure xwa/xhl incoming-arg guard ending in `jr/jrl cc, .Lexit` where `.Lexit:` is at epilogueEnd.
            if (epilogueEnd - 1 > body + 1 && code.get(epilogueEnd - 1).op().endsWith(":")) {
                String exitLbl = code.get(epilogueEnd - 1).op().substring(0, code.get(epilogueEnd - 1).op().length() - 1);
                int brIdx = -1;
                boolean pure = true;
                int maxGuard = Math.min(epilogueEnd - 1, body + 6);
                for (int g = body; g < maxGuard; g++) {
                    var gn = code.get(g);
                    if (gn.op().matches("jr|jrl") && !gn.right().isEmpty() && gn.right().equals(exitLbl)) {
                        brIdx = g;
                        break;
                    }
                    String gCore = out.get(pos.get(g)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                    if (gCore.endsWith(":") || !AsmPatterns.dataflowInstruction(gn, gCore)
                            || !gn.op().matches("ld|or|and|xor|add|sub|cp|extz|exts|sla|sra|srl|bit")
                            || !gn.left().matches("a|w|wa|xwa|l|h|hl|xhl")) {
                        pure = false; break;
                    }
                    var used = AsmPatterns.operandBytes(gCore);
                    for (String b : used) {
                        if (!b.startsWith("wa0:") && !b.startsWith("hl0:")) { pure = false; break; }
                    }
                    if (!pure) break;
                    if (gCore.contains("xsp")) {
                        String stripped = gCore.replaceAll("\\(xsp\\+\\d+\\)", "");
                        if (stripped.contains("xsp")) { pure = false; break; }
                        Matcher ms = Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(gCore);
                        while (ms.find()) {
                            int off = Integer.parseInt(ms.group(1));
                            if (off < frame + savedBytes + 4) { pure = false; break; }
                        }
                        if (!pure) break;
                    }
                }
                if (pure && brIdx > body && flagsDeadAfterInstruction(out.subList(start, end), pos.get(brIdx) - start)) {
                    String retCc = switch (code.get(brIdx).left()) {
                        case "z" -> "Z"; case "nz" -> "NZ";
                        case "c", "ult" -> "C"; case "nc", "uge" -> "NC";
                        case "ule" -> "ULE"; case "ugt" -> "UGT";
                        case "lt" -> "LT"; case "ge" -> "GE";
                        case "le" -> "LE"; case "gt" -> "GT";
                        default -> null;
                    };
                    if (retCc != null) {
                        int delta = frame + savedBytes;
                        StringBuilder prefix = new StringBuilder();
                        for (int g = body; g < brIdx; g++) {
                            String gRaw = out.get(pos.get(g)).split(";", 2)[0].strip();
                            Matcher ms = Pattern.compile("\\((xsp)\\+(\\d+)\\)", Pattern.CASE_INSENSITIVE).matcher(gRaw);
                            StringBuffer sb = new StringBuffer();
                            while (ms.find()) {
                                int newOff = Integer.parseInt(ms.group(2)) - delta;
                                ms.appendReplacement(sb, "(" + ms.group(1) + "+" + newOff + ")");
                            }
                            ms.appendTail(sb);
                            prefix.append('\t').append(sb).append('\n');
                        }
                        prefix.append("\tret ").append(retCc).append('\n').append(out.get(pos.get(0)));
                        out.set(pos.get(0), prefix.toString());
                        for (int g = body; g <= brIdx; g++)
                            out.set(pos.get(g), AsmPatterns.emit(out.get(pos.get(g)), "; shrink-wrapped early-exit"));
                    }
                }
            }
        }
        var flat = new ArrayList<String>();
        for (String s : out) flat.addAll(Arrays.asList(s.split("\n", -1)));
        return flat;
    }

    /** Generalized shrink-wrapping for functions whose entry branches into two
     *  CFG-disjoint paths (rejoining only at the shared epilogue). Each callee-saved
     *  register untouched by the entry prefix is pushed/popped only on the path(s)
     *  that actually use it, with exact stack-offset rebasing on both paths. */
    static List<String> shrinkWrapDisjointPaths(List<String> lines) {
        var out = new ArrayList<>(lines);
        if (!lines.contains(AsmPatterns.BANK_ZERO_ABI)) return out;
        String allText = String.join("\n", out);
        Pattern slotRef = Pattern.compile("\\((xsp)\\+(\\d+)\\)", Pattern.CASE_INSENSITIVE);
        Pattern ldaXspRef = Pattern.compile("\\b(xsp)(?:\\+(\\d+))?\\b", Pattern.CASE_INSENSITIVE);
        Pattern identTok = Pattern.compile("(?<![\\w.$])[a-z][a-z0-9]*(?![\\w.$])");

        for (int start = out.size() - 1; start >= 0; start--) {
            String header = out.get(start).split(";", 2)[0].strip();
            if (!header.matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !out.get(end).split(";", 2)[0].strip().matches("_[\\w.$]+:")
                    && !out.get(end).split(";", 2)[0].strip().equalsIgnoreCase("end")) end++;
            if (out.subList(Math.max(0, start - 3), end).stream()
                    .anyMatch(s -> s.startsWith(PROTECTED_BEGIN) || s.startsWith(PROTECTED_END))) continue;

            var pos = new ArrayList<Integer>();
            var code = new ArrayList<AsmPatterns.Instruction>();
            for (int k = start + 1; k < end; k++) {
                String c = out.get(k).split(";", 2)[0].strip();
                if (c.isEmpty() || c.toLowerCase(Locale.ROOT).matches("[\\w.$]+\\s+(?:equ|eval)\\s+.+")) continue;
                pos.add(k); code.add(AsmPatterns.parse(out.get(k)));
            }
            int saves = 0, origSavedBytes = 0;
            var origSaveRegs = new ArrayList<String>();
            boolean savesOk = true;
            while (saves < code.size() && code.get(saves).op().equals("push")) {
                String r = code.get(saves).left();
                var lb = AsmPatterns.registerBytes(r);
                if (lb.size() < 2) break;
                if (r.matches("x?(?:wa|hl)")) { savesOk = false; break; }
                origSaveRegs.add(r);
                origSavedBytes += lb.size();
                saves++;
            }
            if (!savesOk || saves < 2) continue;
            int last = code.size() - 1;
            if (last <= 2 * saves || !code.get(last).equals(new AsmPatterns.Instruction("ret", "", ""))) continue;
            boolean mirrored = true;
            for (int k = 0; k < saves; k++)
                if (!code.get(last - 1 - k).equals(new AsmPatterns.Instruction("pop", origSaveRegs.get(k), ""))) mirrored = false;
            if (!mirrored) continue;

            int body = saves, epilogueEnd = last - saves;
            int frame = 0;
            String allocLine = null, freeLine = null;
            if (body < epilogueEnd && code.get(body).op().equals("add")
                    && code.get(body).left().equals("xsp") && code.get(body).right().matches("-\\d+")) {
                frame = Integer.parseInt(code.get(body).right().substring(1));
                epilogueEnd--;
                if (epilogueEnd <= body || !(code.get(epilogueEnd).equals(new AsmPatterns.Instruction("add", "xsp", Integer.toString(frame)))
                        || (frame <= 8 && code.get(epilogueEnd).equals(new AsmPatterns.Instruction("inc", Integer.toString(frame), "xsp"))))) continue;
                allocLine = out.get(pos.get(body));
                freeLine = out.get(pos.get(epilogueEnd));
                body++;
            } else if (body < epilogueEnd && code.get(body).op().equals("dec")
                    && code.get(body).right().equals("xsp") && code.get(body).left().matches("[1-8]")) {
                frame = Integer.parseInt(code.get(body).left());
                epilogueEnd--;
                if (epilogueEnd <= body || !(code.get(epilogueEnd).equals(new AsmPatterns.Instruction("add", "xsp", Integer.toString(frame)))
                        || code.get(epilogueEnd).equals(new AsmPatterns.Instruction("inc", Integer.toString(frame), "xsp")))) continue;
                allocLine = out.get(pos.get(body));
                freeLine = out.get(pos.get(epilogueEnd));
                body++;
            }

            // Validate bank stability, unique labels, no mid-ret, no indirect jumps.
            var labelPos = new HashMap<String, Integer>();
            boolean valid = true;
            for (int k = body; k < epilogueEnd; k++) {
                var n = code.get(k);
                String core = out.get(pos.get(k)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (core.matches(".*\\b(?:sr|rfp|f)\\b.*") || core.matches("(?:incf|decf|ldf|ex|exx)\\b.*")
                        || n.op().matches("ret|reti|retd")) { valid = false; break; }
                if (n.op().endsWith(":")) {
                    String lbl = n.op().substring(0, n.op().length() - 1);
                    if (labelPos.put(lbl, k) != null) { valid = false; break; }
                }
            }
            if (!valid) continue;

            var depths = AsmPatterns.saveRemovalStackDepths(code, body, epilogueEnd);
            if (depths == null || depths.size() != epilogueEnd - body) continue;

            int escaped = frame > 0
                ? AsmPatterns.escapedFrameBytes(out, start, code, pos, saves, epilogueEnd, frame, depths)
                : (AsmPatterns.frameAddressUnescaped(out, start) ? 0 : -1);
            if (escaped < 0) continue;

            // Collect shared exit labels immediately before epilogueEnd, allowing a 0..2-instruction
            // pure straight-line shared exit tail (e.g. `ld l, (xsp+12)` or `ld l, re2`).
            int exitTailStart = epilogueEnd;
            for (int tailLen = 0; tailLen <= 2; tailLen++) {
                int cand = epilogueEnd - tailLen;
                if (cand - 1 < body) break;
                if (code.get(cand - 1).op().endsWith(":")) {
                    boolean tailOk = true;
                    for (int k = cand; k < epilogueEnd; k++) {
                        var tn = code.get(k);
                        String tCore = out.get(pos.get(k)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                        if (tn.op().endsWith(":")
                                || tn.op().matches("jr|jrl|jp|djnz|call|calr|ret|reti|retd|pushw?|pop")
                                || tn.left().equals("xsp") || tn.right().equals("xsp")
                                || !AsmPatterns.dataflowInstruction(AsmPatterns.memoryImmediateEffect(tn), tCore)
                                || depths.get(k) != 0) {
                            tailOk = false; break;
                        }
                    }
                    if (tailOk) { exitTailStart = cand; break; }
                }
            }
            int exitStart = exitTailStart;
            var exitLabels = new HashSet<String>();
            while (exitStart > body && code.get(exitStart - 1).op().endsWith(":")) {
                String lbl = code.get(exitStart - 1).op();
                exitLabels.add(lbl.substring(0, lbl.length() - 1));
                exitStart--;
            }
            if (exitStart <= body + 2) continue;

            // Find the first conditional branch after a straight-line entry prefix (stack-balanced at branch).
            int branchIdx = findShrinkWrapBranch(code, depths, body, exitStart, false);
            if (branchIdx < body || branchIdx + 1 >= exitStart) continue;

            String takenLabel = code.get(branchIdx).right();
            Integer takenIdx = labelPos.get(takenLabel);
            if (takenIdx == null || takenIdx <= branchIdx) continue;
            int fallIdx = branchIdx + 1;

            // Build CFG reachability from fallIdx and takenIdx, stopping at exitStart.
            Set<Integer> reachA = new LinkedHashSet<>(), reachB = new LinkedHashSet<>();
            if (!buildDisjointReach(code, labelPos, depths, fallIdx, takenIdx, exitStart, branchIdx, reachA, reachB)) continue;

            var calleeClobberCache = new HashMap<String, Set<String>>();
            var prefixSet = new LinkedHashSet<Integer>();
            for (int k = body; k <= branchIdx; k++) prefixSet.add(k);
            var exitTailSet = new LinkedHashSet<Integer>();
            for (int k = exitTailStart; k < epilogueEnd; k++) exitTailSet.add(k);
            Set<String> lanesPrefix = collectUsedLanes(lines, out, pos, code, prefixSet, origSaveRegs, identTok, calleeClobberCache);
            Set<String> lanesExitTail = collectUsedLanes(lines, out, pos, code, exitTailSet, origSaveRegs, identTok, calleeClobberCache);
            Set<String> lanesCommon = new HashSet<>(lanesPrefix);
            lanesCommon.addAll(lanesExitTail);
            Set<String> lanesA = collectUsedLanes(lines, out, pos, code, reachA, origSaveRegs, identTok, calleeClobberCache);
            Set<String> lanesB = collectUsedLanes(lines, out, pos, code, reachB, origSaveRegs, identTok, calleeClobberCache);

            var commonSaves = new ArrayList<String>();
            var savesA = new ArrayList<String>();
            var savesB = new ArrayList<String>();
            int commonBytes = 0, bytesA = 0, bytesB = 0;
            for (String r : origSaveRegs) {
                Set<String> rl = AsmPatterns.registerBytes(r);
                if (!Collections.disjoint(rl, lanesCommon)) {
                    commonSaves.add(r); commonBytes += rl.size();
                } else {
                    if (!Collections.disjoint(rl, lanesA)) { savesA.add(r); bytesA += rl.size(); }
                    if (!Collections.disjoint(rl, lanesB)) { savesB.add(r); bytesB += rl.size(); }
                }
            }
            int nonCommon = origSaveRegs.size() - commonSaves.size();
            int minDrop = Math.max(nonCommon - savesA.size(), nonCommon - savesB.size());
            if (minDrop < 2) continue;

            int lastBody = exitStart - 1;
            var lastInsn = code.get(lastBody);
            boolean fallsThrough = !(lastInsn.op().matches("jr|jrl|jp") && lastInsn.right().isEmpty());
            boolean bFallsThrough = fallsThrough && reachB.contains(lastBody);

            // Check whether takenIdx has any predecessor other than branchIdx (needs trampoline if so).
            boolean takenHasOtherPred = takenIdx < exitStart
                && hasOtherPredecessor(code, body, exitStart, branchIdx, takenIdx, takenLabel, reachA, reachB);

            // Try multi-stage early-exit guard chain when Path A is a zero-extra-save early exit
            // and Path B is a single-entry continuation ending at the inline epilogue.
            if (savesA.isEmpty() && savesB.size() >= 2 && bFallsThrough && takenIdx < exitStart && !takenHasOtherPred) {
                record Stage(int entryIdx, int branchIdx, Set<Integer> prefix, Set<Integer> exitReach,
                             List<String> pushRegs, int cumBytes) {}
                var stages = new ArrayList<Stage>();
                stages.add(new Stage(-1, branchIdx, prefixSet, reachA, commonSaves, 0));
                int curStart = takenIdx;
                var curRem = new ArrayList<>(savesB);
                int curCum = 0;
                Set<Integer> curRegion = reachB;
                while (stages.size() < 4 && curRem.size() >= 2) {
                    int br = findShrinkWrapBranch(code, depths, curStart, exitStart, true);
                    if (br < curStart || br + 1 >= exitStart) break;
                    String tLbl = code.get(br).right();
                    Integer tIdx = labelPos.get(tLbl);
                    if (tIdx == null || tIdx <= br || tIdx >= exitStart) break;
                    if (hasOtherPredecessor(code, body, exitStart, br, tIdx, tLbl, curRegion, Set.of())) break;
                    Set<Integer> rExit = new LinkedHashSet<>(), rCont = new LinkedHashSet<>();
                    if (!buildDisjointReach(code, labelPos, depths, br + 1, tIdx, exitStart, br, rExit, rCont)) break;
                    if (!curRegion.containsAll(rExit) || !curRegion.containsAll(rCont)) break;
                    if (fallsThrough && !rCont.contains(lastBody)) break;
                    var pfx = new LinkedHashSet<Integer>();
                    for (int k = curStart; k <= br; k++) pfx.add(k);
                    var stageSet = new LinkedHashSet<Integer>(pfx);
                    stageSet.addAll(rExit);
                    Set<String> stageLanes = collectUsedLanes(lines, out, pos, code, stageSet, curRem, identTok, calleeClobberCache);
                    var stagePush = new ArrayList<String>();
                    var nextRem = new ArrayList<String>();
                    int stagePushBytes = 0;
                    for (String r : curRem) {
                        Set<String> rl = AsmPatterns.registerBytes(r);
                        if (!Collections.disjoint(rl, stageLanes)) { stagePush.add(r); stagePushBytes += rl.size(); }
                        else nextRem.add(r);
                    }
                    if (nextRem.size() < 2) break;
                    curCum += stagePushBytes;
                    stages.add(new Stage(curStart, br, pfx, rExit, stagePush, curCum));
                    curStart = tIdx;
                    curRem = nextRem;
                    curRegion = rCont;
                }
                if (stages.size() >= 2) {
                    int finalPushBytes = 0;
                    for (String r : curRem) finalPushBytes += AsmPatterns.registerBytes(r).size();
                    int finalCum = curCum + finalPushBytes;
                    // Map every body instruction to its cumulative pathBytes below local frame.
                    int[] instPathBytes = new int[exitStart];
                    Arrays.fill(instPathBytes, -1);
                    for (Stage st : stages) {
                        for (int k : st.prefix()) instPathBytes[k] = st.cumBytes();
                        for (int k : st.exitReach()) instPathBytes[k] = st.cumBytes();
                    }
                    for (int k : curRegion) instPathBytes[k] = finalCum;
                    boolean chainOk = true;
                    for (int k = body; k < exitStart && chainOk; k++) {
                        if (instPathBytes[k] < 0) continue;
                        if (!validateShrinkWrapOffsets(out.get(pos.get(k)), code.get(k), depths.get(k),
                                frame, escaped, origSavedBytes, commonBytes, instPathBytes[k], slotRef, ldaXspRef))
                            chainOk = false;
                    }
                    for (int k = exitTailStart; k < epilogueEnd && chainOk; k++) {
                        if (!validateShrinkWrapOffsets(out.get(pos.get(k)), code.get(k), 0,
                                frame, escaped, origSavedBytes, commonBytes, finalCum, slotRef, ldaXspRef))
                            chainOk = false;
                        for (Stage st : stages) {
                            if (!validateShrinkWrapOffsets(out.get(pos.get(k)), code.get(k), 0,
                                    frame, escaped, origSavedBytes, commonBytes, st.cumBytes(), slotRef, ldaXspRef)) {
                                chainOk = false; break;
                            }
                        }
                    }
                    if (chainOk) {
                        // 1) Allocate pop-chain labels (shared when stage pushed nothing) and optional exit-tail stubs.
                        String[] popLabels = new String[stages.size()];
                        String[] exitStubLabels = new String[stages.size()];
                        boolean hasExitTail = exitTailStart < epilogueEnd;
                        for (int s = 0; s < stages.size(); s++) {
                            if (s > 0 && stages.get(s).pushRegs().isEmpty()) {
                                popLabels[s] = popLabels[s - 1];
                                exitStubLabels[s] = exitStubLabels[s - 1];
                            } else {
                                String pl = ".Lsw_ep" + s + "_" + start;
                                while (allText.contains(pl)) pl += "_";
                                allText += "\n" + pl;
                                popLabels[s] = pl;
                                if (hasExitTail) {
                                    String el = ".Lsw_e" + s + "_" + start;
                                    while (allText.contains(el)) el += "_";
                                    allText += "\n" + el;
                                    exitStubLabels[s] = el;
                                } else {
                                    exitStubLabels[s] = pl;
                                }
                            }
                        }
                        // 2) Capture raw exitTail lines before mutating out.
                        var rawExitTail = new ArrayList<String>();
                        for (int k = exitTailStart; k < epilogueEnd; k++) rawExitTail.add(out.get(pos.get(k)));
                        // 3) Rewrite all stack/lda offsets across stages and final region.
                        for (int k = body; k < exitStart; k++) {
                            if (instPathBytes[k] < 0) continue;
                            out.set(pos.get(k), rewriteShrinkWrapOffsets(out.get(pos.get(k)), code.get(k), depths.get(k),
                                frame, origSavedBytes, commonBytes, instPathBytes[k], slotRef, ldaXspRef));
                        }
                        // 4) Rewrite jumps to exitLabels inside each early-exit stage.
                        for (int s = 0; s < stages.size(); s++) {
                            String targetLbl = exitStubLabels[s];
                            for (int k : stages.get(s).exitReach()) {
                                var n = code.get(k);
                                if (!n.op().matches("jr|jrl|jp|djnz")) continue;
                                String tgt = n.right().isEmpty() ? n.left() : n.right();
                                if (!exitLabels.contains(tgt)) continue;
                                String rawCore = out.get(pos.get(k)).split(";", 2)[0].strip();
                                String newOp = n.op().equals("jr") ? "jrl" : n.op();
                                String rebuilt = n.right().isEmpty()
                                    ? newOp + " " + targetLbl
                                    : newOp + " " + rawCore.substring(rawCore.indexOf(' ') + 1, rawCore.lastIndexOf(',')).trim() + ", " + targetLbl;
                                out.set(pos.get(k), "\t" + rebuilt);
                            }
                        }
                        // 5) Insert pushes at each stage's entry label (s >= 1) and at curStart (final region).
                        for (int s = 1; s < stages.size(); s++) {
                            Stage st = stages.get(s);
                            if (st.pushRegs().isEmpty()) continue;
                            var sb = new StringBuilder(out.get(pos.get(st.entryIdx())));
                            for (String r : st.pushRegs()) sb.append("\n\tpush ").append(r);
                            out.set(pos.get(st.entryIdx()), sb.toString());
                        }
                        if (!curRem.isEmpty()) {
                            var sb = new StringBuilder(out.get(pos.get(curStart)));
                            for (String r : curRem) sb.append("\n\tpush ").append(r);
                            out.set(pos.get(curStart), sb.toString());
                        }
                        // 6) Keep only commonSaves in entry prologue.
                        var commonSet = new HashSet<>(commonSaves);
                        for (int k = 0; k < saves; k++) {
                            if (!commonSet.contains(origSaveRegs.get(k))) out.set(pos.get(k), null);
                        }
                        // 7) Emit shared fallthrough pop-chain epilogue + optional exitTail stubs.
                        for (int k = exitTailStart; k < last; k++) out.set(pos.get(k), null);
                        var ep = new StringBuilder();
                        for (int t = 0; t < rawExitTail.size(); t++) {
                            ep.append(rewriteShrinkWrapOffsets(rawExitTail.get(t), code.get(exitTailStart + t), 0,
                                frame, origSavedBytes, commonBytes, finalCum, slotRef, ldaXspRef)).append('\n');
                        }
                        for (int k = curRem.size() - 1; k >= 0; k--) ep.append("\tpop ").append(curRem.get(k)).append('\n');
                        for (int s = stages.size() - 1; s >= 1; s--) {
                            Stage st = stages.get(s);
                            if (st.pushRegs().isEmpty()) continue;
                            ep.append(popLabels[s]).append(":\n");
                            for (int k = st.pushRegs().size() - 1; k >= 0; k--)
                                ep.append("\tpop ").append(st.pushRegs().get(k)).append('\n');
                        }
                        ep.append(popLabels[0]).append(":\n");
                        if (freeLine != null) ep.append(freeLine).append('\n');
                        for (int k = commonSaves.size() - 1; k >= 0; k--)
                            ep.append("\tpop ").append(commonSaves.get(k)).append('\n');
                        ep.append("\tret");
                        if (hasExitTail) {
                            for (int s = stages.size() - 1; s >= 0; s--) {
                                if (s > 0 && stages.get(s).pushRegs().isEmpty()) continue;
                                ep.append('\n').append(exitStubLabels[s]).append(":\n");
                                for (int t = 0; t < rawExitTail.size(); t++) {
                                    ep.append(rewriteShrinkWrapOffsets(rawExitTail.get(t), code.get(exitTailStart + t), 0,
                                        frame, origSavedBytes, commonBytes, stages.get(s).cumBytes(), slotRef, ldaXspRef)).append('\n');
                                }
                                ep.append("\tjrl ").append(popLabels[s]);
                            }
                        }
                        out.set(pos.get(last), ep.toString());
                        continue;
                    }
                }
            }

            // Validate every (xsp+off) / lda reference in prefix / reachA / reachB / exitTail before mutating.
            boolean offsetsOk = true;
            for (int k = body; k < exitStart && offsetsOk; k++) {
                int pathBytes;
                if (k <= branchIdx) pathBytes = 0;
                else if (reachA.contains(k)) pathBytes = bytesA;
                else if (reachB.contains(k)) pathBytes = bytesB;
                else continue;
                if (!validateShrinkWrapOffsets(out.get(pos.get(k)), code.get(k), depths.get(k),
                        frame, escaped, origSavedBytes, commonBytes, pathBytes, slotRef, ldaXspRef)) {
                    offsetsOk = false;
                }
            }
            int inlineBytes = bFallsThrough ? bytesB : bytesA;
            int altBytes = bFallsThrough ? bytesA : bytesB;
            for (int k = exitTailStart; k < epilogueEnd && offsetsOk; k++) {
                if (!validateShrinkWrapOffsets(out.get(pos.get(k)), code.get(k), 0,
                        frame, escaped, origSavedBytes, commonBytes, inlineBytes, slotRef, ldaXspRef)
                    || !validateShrinkWrapOffsets(out.get(pos.get(k)), code.get(k), 0,
                        frame, escaped, origSavedBytes, commonBytes, altBytes, slotRef, ldaXspRef)) {
                    offsetsOk = false;
                }
            }
            if (!offsetsOk) continue;

            // Decide epilogue placement: whichever side falls through keeps the inline epilogue at epilogueEnd.
            String altExitLbl = (bFallsThrough ? ".Lsw_ea_" : ".Lsw_eb_") + start;
            while (allText.contains(altExitLbl)) altExitLbl += "_";
            allText += "\n" + altExitLbl;

            boolean takenNeedsTrampoline = !savesB.isEmpty() && takenHasOtherPred;
            String trampLbl = null;
            if (takenNeedsTrampoline) {
                trampLbl = ".Lsw_tb_" + start;
                while (allText.contains(trampLbl)) trampLbl += "_";
                allText += "\n" + trampLbl;
            }

            var rawExitTail = new ArrayList<String>();
            for (int k = exitTailStart; k < epilogueEnd; k++) rawExitTail.add(out.get(pos.get(k)));

            // 1) Rewrite (xsp+off) and lda xsp across prefix, reachA, reachB.
            for (int k = body; k < exitStart; k++) {
                int pathBytes;
                if (k <= branchIdx) pathBytes = 0;
                else if (reachA.contains(k)) pathBytes = bytesA;
                else if (reachB.contains(k)) pathBytes = bytesB;
                else continue;
                out.set(pos.get(k), rewriteShrinkWrapOffsets(out.get(pos.get(k)), code.get(k), depths.get(k),
                    frame, origSavedBytes, commonBytes, pathBytes, slotRef, ldaXspRef));
            }

            // 2) Rewrite jumps to exitLabels on the non-fallthrough side to altExitLbl.
            Set<Integer> altReach = bFallsThrough ? reachA : reachB;
            for (int k : altReach) {
                var n = code.get(k);
                if (!n.op().matches("jr|jrl|jp|djnz")) continue;
                String tgt = n.right().isEmpty() ? n.left() : n.right();
                if (!exitLabels.contains(tgt)) continue;
                String rawCore = out.get(pos.get(k)).split(";", 2)[0].strip();
                String newOp = n.op().equals("jr") ? "jrl" : n.op();
                String rebuilt = n.right().isEmpty()
                    ? newOp + " " + altExitLbl
                    : newOp + " " + rawCore.substring(rawCore.indexOf(' ') + 1, rawCore.lastIndexOf(',')).trim() + ", " + altExitLbl;
                out.set(pos.get(k), "\t" + rebuilt);
            }

            // 3) Rewrite entry branch target if takenIdx is an exitLabel or needs a trampoline.
            {
                String rawBr = out.get(pos.get(branchIdx)).split(";", 2)[0].strip();
                String cc = rawBr.substring(rawBr.indexOf(' ') + 1, rawBr.lastIndexOf(',')).trim();
                if (takenIdx >= exitStart && !bFallsThrough) {
                    out.set(pos.get(branchIdx), "\tjrl " + cc + ", " + altExitLbl);
                } else if (trampLbl != null) {
                    out.set(pos.get(branchIdx), "\tjrl " + cc + ", " + trampLbl);
                }
            }

            // 4) Insert Path A pushes right after branchIdx, and Path B pushes at takenIdx (if no trampoline).
            if (!savesA.isEmpty()) {
                var sb = new StringBuilder(out.get(pos.get(branchIdx)));
                for (String r : savesA) sb.append("\n\tpush ").append(r);
                out.set(pos.get(branchIdx), sb.toString());
            }
            if (!savesB.isEmpty() && trampLbl == null && takenIdx < exitStart) {
                var sb = new StringBuilder(out.get(pos.get(takenIdx)));
                for (String r : savesB) sb.append("\n\tpush ").append(r);
                out.set(pos.get(takenIdx), sb.toString());
            }

            // 5) Replace prologue saves with commonSaves only.
            var commonSet = new HashSet<>(commonSaves);
            for (int k = 0; k < saves; k++) {
                if (!commonSet.contains(origSaveRegs.get(k))) out.set(pos.get(k), null);
            }

            // 6) Replace epilogue with inline side epilogue + altExitLbl epilogue (+ optional trampoline).
            List<String> inlineSaves = bFallsThrough ? savesB : savesA;
            List<String> altSaves = bFallsThrough ? savesA : savesB;
            for (int k = exitTailStart; k < last; k++) out.set(pos.get(k), null);
            var ep = new StringBuilder();
            for (int t = 0; t < rawExitTail.size(); t++) {
                ep.append(rewriteShrinkWrapOffsets(rawExitTail.get(t), code.get(exitTailStart + t), 0,
                    frame, origSavedBytes, commonBytes, inlineBytes, slotRef, ldaXspRef)).append('\n');
            }
            for (int k = inlineSaves.size() - 1; k >= 0; k--) ep.append("\tpop ").append(inlineSaves.get(k)).append('\n');
            if (freeLine != null) ep.append(freeLine).append('\n');
            for (int k = commonSaves.size() - 1; k >= 0; k--) ep.append("\tpop ").append(commonSaves.get(k)).append('\n');
            ep.append("\tret\n");
            ep.append(altExitLbl).append(":\n");
            for (int t = 0; t < rawExitTail.size(); t++) {
                ep.append(rewriteShrinkWrapOffsets(rawExitTail.get(t), code.get(exitTailStart + t), 0,
                    frame, origSavedBytes, commonBytes, altBytes, slotRef, ldaXspRef)).append('\n');
            }
            for (int k = altSaves.size() - 1; k >= 0; k--) ep.append("\tpop ").append(altSaves.get(k)).append('\n');
            if (freeLine != null) ep.append(freeLine).append('\n');
            for (int k = commonSaves.size() - 1; k >= 0; k--) ep.append("\tpop ").append(commonSaves.get(k)).append('\n');
            ep.append("\tret");
            if (trampLbl != null) {
                ep.append('\n').append(trampLbl).append(":\n");
                for (String r : savesB) ep.append("\tpush ").append(r).append('\n');
                ep.append("\tjrl ").append(out.get(pos.get(takenIdx)).split(";", 2)[0].strip().replaceFirst(":$", ""));
            }
            out.set(pos.get(last), ep.toString());
        }
        var flat = new ArrayList<String>();
        for (String s : out) {
            if (s == null) continue;
            flat.addAll(Arrays.asList(s.split("\n", -1)));
        }
        return flat;
    }

    private static int findShrinkWrapBranch(List<AsmPatterns.Instruction> code, Map<Integer, Integer> depths,
            int fromIdx, int exitStart, boolean skipLeadingLabels) {
        int k = fromIdx;
        if (skipLeadingLabels && k < exitStart && code.get(k).op().endsWith(":")) k++;
        for (; k < exitStart; k++) {
            var n = code.get(k);
            if (n.op().endsWith(":")) return -1;
            if (n.op().equals("djnz")) return -1;
            if (n.op().matches("jr|jrl|jp")) {
                if (n.right().isEmpty() || n.left().startsWith("(")) return -1;
                return Integer.valueOf(0).equals(depths.get(k)) ? k : -1;
            }
        }
        return -1;
    }

    private static boolean buildDisjointReach(List<AsmPatterns.Instruction> code, Map<String, Integer> labelPos,
            Map<Integer, Integer> depths, int fallIdx, int takenIdx, int exitStart, int branchIdx,
            Set<Integer> reachA, Set<Integer> reachB) {
        for (int side = 0; side < 2; side++) {
            int seed = side == 0 ? fallIdx : takenIdx;
            Set<Integer> reach = side == 0 ? reachA : reachB;
            var q = new ArrayDeque<Integer>();
            if (seed < exitStart) { reach.add(seed); q.add(seed); }
            while (!q.isEmpty()) {
                int cur = q.removeFirst();
                var n = code.get(cur);
                if (n.op().endsWith(":")) {
                    if (cur + 1 < exitStart && reach.add(cur + 1)) q.add(cur + 1);
                    continue;
                }
                if (n.op().matches("jr|jrl|jp|djnz")) {
                    String tgt = n.right().isEmpty() ? n.left() : n.right();
                    Integer tIdx = labelPos.get(tgt);
                    if (tIdx == null || tgt.startsWith("(")) return false;
                    if (tIdx < exitStart && reach.add(tIdx)) q.add(tIdx);
                    if (tIdx >= exitStart && depths.get(cur) != 0) return false;
                    boolean conditional = !n.right().isEmpty() || n.op().equals("djnz");
                    if (conditional) {
                        if (cur + 1 < exitStart && reach.add(cur + 1)) q.add(cur + 1);
                        else if (cur + 1 >= exitStart && depths.get(cur) != 0) return false;
                    }
                    continue;
                }
                if (cur + 1 < exitStart && reach.add(cur + 1)) q.add(cur + 1);
                else if (cur + 1 >= exitStart && depths.get(cur) != 0) return false;
            }
        }
        if (!Collections.disjoint(reachA, reachB)) return false;
        for (int idx : reachA) if (idx <= branchIdx) return false;
        for (int idx : reachB) if (idx <= branchIdx) return false;
        return true;
    }

    private static boolean hasOtherPredecessor(List<AsmPatterns.Instruction> code, int body, int exitStart,
            int branchIdx, int takenIdx, String takenLabel, Set<Integer> region1, Set<Integer> region2) {
        if (takenIdx > body) {
            var prev = code.get(takenIdx - 1);
            boolean prevUncond = prev.op().matches("jr|jrl|jp") && prev.right().isEmpty();
            if (!prevUncond && (region1.contains(takenIdx - 1) || region2.contains(takenIdx - 1) || takenIdx - 1 <= branchIdx))
                return true;
        }
        for (int k = body; k < exitStart; k++) {
            if (k == branchIdx) continue;
            var n = code.get(k);
            if (n.op().matches("jr|jrl|jp|djnz")) {
                String tgt = n.right().isEmpty() ? n.left() : n.right();
                if (tgt.equals(takenLabel)) return true;
            }
        }
        return false;
    }

    private static boolean validateShrinkWrapOffsets(String line, AsmPatterns.Instruction inst, int depth,
            int frame, int escaped, int origSavedBytes, int commonBytes, int pathBytes,
            Pattern slotRef, Pattern ldaXspRef) {
        String rawCore = line.split(";", 2)[0].strip();
        String lower = rawCore.toLowerCase(Locale.ROOT);
        if (!lower.contains("xsp")) return true;
        if (inst.op().equals("lda")) {
            if (escaped <= 0 || inst.left().contains("xsp")) return false;
            int rawOff;
            if (inst.right().equals("xsp")) rawOff = 0;
            else if (inst.right().matches("xsp\\+\\d+")) rawOff = Integer.parseInt(inst.right().substring(4));
            else return false;
            int norm = rawOff - depth;
            int newOff = rawOff + pathBytes;
            return norm >= 0 && norm < escaped && newOff >= 0 && newOff <= 32767;
        }
        Matcher m = slotRef.matcher(rawCore);
        while (m.find()) {
            int off = Integer.parseInt(m.group(2));
            int norm = off - depth;
            int w = AsmPatterns.stackAccessWidth(inst);
            if (w == 0) return false;
            int newOff;
            if (norm < 0) newOff = off;
            else if (norm + w <= frame) newOff = off + pathBytes;
            else if (norm >= frame + origSavedBytes + 4) newOff = off - origSavedBytes + commonBytes + pathBytes;
            else return false;
            if (newOff < 0 || newOff > 32767) return false;
        }
        return true;
    }

    private static String rewriteShrinkWrapOffsets(String line, AsmPatterns.Instruction inst, int depth,
            int frame, int origSavedBytes, int commonBytes, int pathBytes,
            Pattern slotRef, Pattern ldaXspRef) {
        int semi = line.indexOf(';');
        String head = semi < 0 ? line : line.substring(0, semi);
        String tail = semi < 0 ? "" : line.substring(semi);
        if (inst.op().equals("lda") && head.toLowerCase(Locale.ROOT).contains("xsp")) {
            if (pathBytes == 0) return line;
            Matcher m = ldaXspRef.matcher(head);
            if (!m.find()) return line;
            int rawOff = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
            int newOff = rawOff + pathBytes;
            var sb = new StringBuffer();
            m.appendReplacement(sb, m.group(1) + "+" + newOff);
            m.appendTail(sb);
            return sb + tail;
        }
        Matcher m = slotRef.matcher(head);
        if (!m.find()) return line;
        var sb = new StringBuffer();
        m.reset();
        while (m.find()) {
            int off = Integer.parseInt(m.group(2));
            int norm = off - depth;
            int newOff = norm < 0 ? off
                : norm < frame ? off + pathBytes
                : off - origSavedBytes + commonBytes + pathBytes;
            m.appendReplacement(sb, "(" + m.group(1) + "+" + newOff + ")");
        }
        m.appendTail(sb);
        return sb + tail;
    }

    private static Set<String> collectUsedLanes(List<String> origLines, List<String> curLines, List<Integer> pos,
            List<AsmPatterns.Instruction> code, Set<Integer> region, List<String> origSaveRegs,
            Pattern identTok, Map<String, Set<String>> calleeClobberCache) {
        var used = new HashSet<String>();
        for (int idx : region) {
            var n = code.get(idx);
            if (n.op().endsWith(":")) continue;
            if (n.op().matches("call|calr")) {
                Set<String> clobbered = calleeClobberCache.computeIfAbsent(n.left(), callee -> {
                    var c = new HashSet<String>();
                    var summaries = AsmOptimizerCalleeSummaries.of(origLines);
                    for (String reg : origSaveRegs) {
                        Set<String> rl = AsmPatterns.registerBytes(reg);
                        if (!summaries.preservesPatterns(callee, rl)) c.addAll(rl);
                    }
                    return c;
                });
                used.addAll(clobbered);
                continue;
            }
            String core = curLines.get(pos.get(idx)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            used.addAll(AsmPatterns.operandBytes(core));
            Matcher m = identTok.matcher(core);
            while (m.find()) used.addAll(AsmOptimizerQAllocation.lanes(m.group()));
        }
        return used;
    }

    /** Compatibility alias for the final conservative call-only relaxation. */
    static List<String> shortenLocalCalls(List<String> lines) {
        return AsmOptimizerRelativeTransfers.calls(lines);
    }

    /** Strictly conservative upper bound on encoded bytes for a single assembly line,
     * or -1 for directives/includes/unknown forms whose size cannot be bounded. */
    static int conservativeInstructionBytes(String raw) {
        String core = raw.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        if (core.isEmpty() || core.endsWith(":")) return 0;
        if (core.matches("(?:cpu|maxmode|end)\\b.*")
                || core.matches("[\\w.$]+\\s+(?:equ|eval)\\s+.+")
                || core.matches("(?:ramdb|ramdw|ramdd|rambuf)\\b.*")) return 0;
        Matcher data = Pattern.compile("^(db|dw|dd)\\s+(.+)$").matcher(core);
        if (data.matches()) {
            String rest = data.group(2);
            if (rest.contains("\"") || rest.contains("'") || rest.contains("dup")) return -1;
            int elem = data.group(1).equals("db") ? 1 : data.group(1).equals("dw") ? 2 : 4;
            return rest.split(",").length * elem;
        }
        AsmPatterns.Instruction n = AsmPatterns.parse(core);
        String op = n.op();
        if (op.matches("ret|reti|nop|halt|rcf|scf|ccf|zcf|incf|decf")) return 2;
        if (op.equals("jr")) return 2;
        if (op.matches("jrl|calr|djnz|retd")) return 3;
        if (op.matches("call|jp")) return 4;
        if (op.matches("push|pop")) {
            return n.left().matches("(?:x?(?:wa|bc|de|hl|ix|iy|iz)|sr|af|a|f)") ? 2 : 6;
        }
        if (op.equals("pushw")) return 3;
        if (op.matches("ldir[bw]?|lddr[bw]?|ldi[bw]?|ldd[bw]?")) return 3;
        if (op.equals("lda")) return 6;
        if (op.matches("(?:ld|add|sub|cp|inc|dec|and|or|xor)[bw]")) return 8;
        if (op.matches("ldl|ldc")) return 8;
        if (op.matches("ld|add|sub|adc|sbc|and|or|xor|cp|inc|dec|sla|sra|srl|sll|rlc|rrc|rl|rr|extz|exts|neg|cpl|scc|bit|res|set|chg|mul|muls|div|divs|ex|swap|daa|ei|di|ldf|swi")) {
            if (core.contains("(")) return 6;
            if (op.matches("extz|exts|neg|cpl|daa|swap|ei|di|ldf|swi")) return 3;
            if (op.matches("inc|dec|sla|sra|srl|sll|rlc|rrc|rl|rr|scc")) return 4;
            boolean hasImm = !n.right().isEmpty() && AsmPatterns.registerBytes(n.right()).isEmpty();
            if (!hasImm) return 3;
            return n.left().startsWith("x") ? 7 : 5;
        }
        return -1;
    }

    // =========================================================================
    // Pass: foldAddSubToIncDec
    //
    // add R, N  →  inc N, R   (N = 1..8, affected flags dead after)
    // sub R, N  →  dec N, R   (N = 1..8, affected flags dead after)
    //
    // Word/dword INC/DEC preserve flags; byte forms preserve carry only.
    // Require a complete flag overwrite before any consumer, not just dead carry.
    // =========================================================================
    /** Combine adjacent immediate arithmetic/bitwise operations when flags are dead.
     * Stack epilogues use the allocator's return-flags ABI analysis; ordinary
     * registers require an explicit flag overwrite before a return/barrier.
     */
    static List<String> mergeConsecutiveAdds(List<String> lines) {
        return mergeConsecutiveImmediateOps(lines, true);
    }

    static List<String> mergeConsecutiveImmediateOps(List<String> lines) {
        return mergeConsecutiveImmediateOps(lines, false);
    }

    private static List<String> mergeConsecutiveImmediateOps(List<String> lines, boolean addsOnly) {
        var out = new ArrayList<>(lines);
        Pattern labels = Pattern.compile("^[.\\w].*:.*$");
        for (int i = 0; i + 1 < out.size(); i++) {
            var first = AsmPatterns.parse(out.get(i));
            var second = AsmPatterns.parse(out.get(i + 1));
            String reg = first.left();
            int bits = reg.equals("xsp") ? 32 : AsmPatterns.width(reg);
            boolean arithmetic = first.op().matches("add|sub") && second.op().matches("add|sub");
            boolean bitwise = first.op().matches("and|or|xor") && first.op().equals(second.op());
            if (addsOnly ? !first.op().equals("add") || !second.op().equals("add") : !arithmetic && !bitwise) continue;
            if (!reg.equals(second.left()) || bits == 0 || reg.matches("i[xyz][hl]")) continue;
            var a = parseAsmImmediate(first.right());
            var b = parseAsmImmediate(second.right());
            if (a.isEmpty() || b.isEmpty()) continue;
            long mask = (1L << bits) - 1, min = -(1L << (bits - 1));
            if (a.getAsLong() < min || a.getAsLong() > mask
                    || b.getAsLong() < min || b.getAsLong() > mask) continue;
            boolean safe = flagsAreDeadAfterLine(out, i + 1, labels);
            if (!safe && reg.equals("xsp") && arithmetic) {
                List<String> code = out.subList(i + 1, out.size()).stream()
                    .map(s -> s.split(";", 2)[0].strip()).filter(s -> !s.isEmpty()).toList();
                safe = stackFlagsDeadAfter(code, 0);
            }
            if (!safe) continue;
            String op = first.op();
            long sum;
            if (arithmetic) {
                long delta = (first.op().equals("sub") ? -a.getAsLong() : a.getAsLong())
                    + (second.op().equals("sub") ? -b.getAsLong() : b.getAsLong());
                // Keep SUB/SUB as SUB; normalize mixed arithmetic to ADD.
                op = first.op().equals("sub") && second.op().equals("sub") ? "sub" : "add";
                sum = (op.equals("sub") ? -delta : delta) & mask;
            } else {
                sum = switch (op) {
                    case "and" -> a.getAsLong() & b.getAsLong();
                    case "or" -> a.getAsLong() | b.getAsLong();
                    case "xor" -> a.getAsLong() ^ b.getAsLong();
                    default -> throw new AssertionError(op);
                };
                sum &= mask;
            }
            if (sum > mask / 2) sum -= 1L << bits;
            String merged = AsmPatterns.emit(out.get(i), op + " " + reg + ", " + sum);
            int comment = out.get(i + 1).indexOf(';');
            if (comment >= 0) merged += " ; " + out.get(i + 1).substring(comment + 1).strip();
            out.set(i, merged);
            out.remove(i + 1);
            i--; // Also collapse chains of three or more operations.
        }
        return out;
    }

    static List<String> foldAddSubToIncDec(List<String> lines) {
        return foldAddSubToIncDec(lines, true);
    }

    private static List<String> foldAddSubToIncDec(List<String> lines, boolean expanded) {
        return foldAddSubToIncDec(lines, expanded, false);
    }

    static List<String> foldAddSubToIncDec(List<String> lines, boolean expanded, boolean cfg) {
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        boolean hasBankZero = cfg && lines.contains(AsmPatterns.BANK_ZERO_ABI);
        List<String> out = hasBankZero ? AsmPatterns.workingCopy(lines) : new ArrayList<>(lines);
        boolean protectedFn = false;
        for (int i = 0; i < out.size(); i++) {
            String line = out.get(i);
            if (line == null) continue;
            if (line.startsWith(PROTECTED_BEGIN)) { protectedFn = true; continue; }
            if (line.startsWith(PROTECTED_END)) { protectedFn = false; continue; }
            var instruction = AsmPatterns.parse(line);
            // Preserve early canonical forms consumed by exact structural
            // specialization gates. Expanded signed/hex selection runs late.
            if (!expanded && !instruction.right().matches("[1-8]")) continue;
            String reg = instruction.left();
            int bits = reg.equals("xsp") ? 32 : AsmPatterns.width(reg);
            // Ordinary encodings only; do not infer width from arbitrary names.
            if (!instruction.op().matches("add|sub") || bits == 0
                    || reg.matches("i[xyz][hl]")) continue;
            OptionalLong immediate = parseAsmImmediate(instruction.right());
            if (immediate.isEmpty()) continue;
            long mask = (1L << bits) - 1;
            long value = immediate.getAsLong();
            // Reject out-of-width literals instead of repairing invalid assembly.
            if (value < -(1L << (bits - 1)) || value > mask) continue;
            long delta = (instruction.op().equals("sub") ? -value : value) & mask;
            if (delta >= (1L << (bits - 1))) delta -= 1L << bits;
            if (delta == 0 || delta < -8 || delta > 8) continue;
            // Check affected flags dead after this instruction
            if (!flagsAreDeadAfterLine(out, i, pLabel)
                    && !(cfg && (flagsDeadAfterInstruction(out, i)
                        || (hasBankZero && !protectedFn && AsmPatterns.saveFlagsKilledBeforeReadFull(out, i + 1))))) continue;
            out.set(i, AsmPatterns.emit(line, (delta > 0 ? "inc" : "dec") + " " + Math.abs(delta) + ", " + reg));
        }
        return out;
    }

    // Returns true if the carry flag is provably dead (clobbered before any consumer)
    // starting from the line AFTER startIdx.
    private static boolean carryDeadAfter(List<String> lines, int startIdx, Pattern pLabel) {
        for (int k = startIdx + 1; k < lines.size(); k++) {
            String raw = lines.get(k);
            if (raw == null) continue;
            if (raw.matches("^\\s*(;.*)?$")) continue;
            String t = raw.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (t.isEmpty()) continue;
            if (pLabel.matcher(t).matches()) return false; // join point — conservative
            // Carry consumers
            if (t.startsWith("adc ") || t.startsWith("sbc ")) return false;
            if (t.matches("(?:jr|jrl|jp)\\s+(c|nc|ugt|ult|uge|ule)\\b.*")) return false;
            if (t.startsWith("rla") || t.startsWith("rra") || t.startsWith("rl ")
                    || t.startsWith("rr ") || t.startsWith("rlc ") || t.startsWith("rrc ")) return false;
            // Branches/calls — conservative
            if (t.matches("(?:jr|jrl|jp|call|calr|ret|reti|halt|djnz|swi).*")) return false;
            // Carry clobbers (any flag-setting instruction)
            if (t.startsWith("add ") || t.startsWith("sub ") || t.startsWith("and ")
                    || t.startsWith("or ")  || t.startsWith("xor ") || t.startsWith("cp ")
                    || t.startsWith("sla ") || t.startsWith("srl ") || t.startsWith("sra ")
                    || t.startsWith("neg ") || t.startsWith("bit ")) return true;
            // Flag-neutral: ld, push, pop, inc, dec — keep scanning
        }
        return false;
    }

    // =========================================================================
    // Pass: foldImmLoadThroughAcc
    //
    // ld xwa, N ; ld xREG, xwa  →  ld xREG, N   (when xwa dead after)
    //
    // The transpiler routes all immediate loads through xwa.  TLCS-900 can
    // load an immediate directly into any 32-bit register.
    // =========================================================================
    static List<String> foldImmLoadThroughAcc(List<String> lines) {
        return foldDirectLoadCopies(lines);
    }

    private static List<String> legacyImmLoadThroughAcc(List<String> lines) {
        Pattern pLdXwaImm = Pattern.compile(
            "^(\\s+)ld\\s+xwa,\\s*(-?(?:0x[0-9a-fA-F]+|[0-9][0-9a-fA-F]*[hH]?|[0-9]+))\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pLdRegXwa = Pattern.compile(
            "^(\\s+)ld\\s+(xhl|xbc|xde|xix|xiy|xiz),\\s*xwa\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");

        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) == null) continue;
            Matcher mImm = pLdXwaImm.matcher(out.get(i));
            if (!mImm.matches()) continue;
            String indent = mImm.group(1);
            String imm    = mImm.group(2);

            // Find next significant line
            int j = i + 1;
            while (j < out.size()) {
                if (out.get(j) == null) { j++; continue; }
                if (out.get(j).matches("^\\s*(;.*)?$")) { j++; continue; }
                break;
            }
            if (j >= out.size()) continue;
            if (pLabel.matcher(out.get(j).trim()).matches()) continue;

            Matcher mMov = pLdRegXwa.matcher(out.get(j));
            if (!mMov.matches()) continue;
            String dstReg = mMov.group(2).toLowerCase(Locale.ROOT);

            // xwa must be dead after the move
            if (!accDeadAfter(out, j, "xwa", pLabel)) continue;

            // Fold: replace move with direct immediate load, drop the ld xwa,N
            out.set(j, mMov.group(1) + "ld " + dstReg + ", " + imm);
            out.set(i, null);
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Pass: foldDirectLoadCopies
    //
    // ld TMP, SRC ; ld DST, TMP -> ld DST, SRC, for equal-width ordinary
    // registers and a dead TMP. Retarget at the original load (not the copy),
    // preserving memory access order and effective-address inputs. Ordinary
    // destinations have the same load encoding/cost; a register copy is saved.
    // No stack-pointer destinations, mixed widths, or auto-update addresses.
    // Numeric immediates may also target absolute 32-bit bank registers. Keep
    // other sources restricted to ordinary destinations: banked addressing
    // encodings and RFP-dependent source aliases need separate proofs.
    // Safe inside experimental functions: the adjacent copy has no intervening
    // instruction or entry point, and no live temporary value is lost. Local
    // labels/branches are traversed only in the dead-
    // temporary proof; a label between the load and copy remains a barrier.
    // =========================================================================
    static List<String> foldDirectLoadCopies(List<String> lines) {
        Pattern load = Pattern.compile("^(\\s*)ld\\s+(\\w+),\\s*(.*?)\\s*(;.*)?$",
                Pattern.CASE_INSENSITIVE);
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            Matcher first = load.matcher(out.get(i));
            if (!first.matches()) continue;
            String temporary = first.group(2).toLowerCase(Locale.ROOT);
            int width = directLoadRegisterWidth(temporary);
            if (width == 0) continue;
            String source = first.group(3).trim();
            if (!directLoadSource(source, width)) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).split(";", 2)[0].isBlank()) j++;
            if (j >= out.size()) continue;
            Matcher copy = load.matcher(out.get(j));
            if (!copy.matches() || !copy.group(3).equalsIgnoreCase(temporary)) continue;
            String destination = copy.group(2).toLowerCase(Locale.ROOT);
            boolean bankImmediate = width == 32
                    && destination.matches("x(?:wa|bc|de|hl)[0-3]")
                    && parseAsmImmediate(source).isPresent();
            if ((!bankImmediate && directLoadRegisterWidth(destination) != width)
                    || registerAliases(temporary).contains(destination)
                    || !loadTemporaryDeadAfter(out, j, temporary)) continue;
            out.set(i, first.group(1) + "ld " + destination + ", " + source
                    + (first.group(4) == null ? "" : " " + first.group(4)));
            if (copy.group(4) == null) out.remove(j);
            else out.set(j, copy.group(1) + copy.group(4));
            i--; // expose chains without moving a load across an instruction
        }
        return out;
    }

    private static int directLoadRegisterWidth(String register) {
        return switch (register.toLowerCase(Locale.ROOT)) {
            case "xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz" -> 32;
            case "wa", "bc", "de", "hl", "ix", "iy", "iz" -> 16;
            case "w", "a", "b", "c", "d", "e", "h", "l" -> 8;
            default -> 0;
        };
    }

    // Retarget a straight-line, equal-width computation to its final ordinary
    // register. No memory ALU operands, entry points, calls or partial writes.
    // Arithmetic and flags are unchanged; the temporary must be dead on every
    // successor, and no operand may depend on the old destination value.
    static List<String> foldComputedRegisterCopies(List<String> lines) {
        List<String> out = foldRegisterCounterCopies(lines);
        Pattern load = Pattern.compile("ld (\\w+), (.+)");
        Pattern alu = Pattern.compile("(add|sub|and|or|xor) (\\w+), (.+)");
        Pattern shift = Pattern.compile("(sla|sra|srl|sll) (\\d+), (\\w+)");
        for (int i = 0; i < out.size(); i++) {
            Matcher first = load.matcher(out.get(i).split(";", 2)[0].strip());
            if (!first.matches()) continue;
            String temp = first.group(1), source = first.group(2);
            int width = directLoadRegisterWidth(temp);
            if (width != 32 || !directLoadSource(source, width)) continue;
            int j = i + 1;
            for (; j < out.size() && j <= i + 8; j++) {
                String core = out.get(j).split(";", 2)[0].strip();
                Matcher a = alu.matcher(core), s = shift.matcher(core);
                if (a.matches() && a.group(2).equals(temp)
                        && (parseAsmImmediate(a.group(3)).isPresent()
                            || directLoadRegisterWidth(a.group(3)) == width)
                        && !registerAliases(temp).contains(a.group(3))) continue;
                if (s.matches() && s.group(3).equals(temp)) continue;
                break;
            }
            if (j == i + 1 || j >= out.size()) continue;
            Matcher last = load.matcher(out.get(j).split(";", 2)[0].strip());
            if (!last.matches() || !last.group(2).equals(temp)) continue;
            String dest = last.group(1);
            if (directLoadRegisterWidth(dest) != width || dest.equals(temp)
                    || !loadTemporaryDeadAfter(out, j, temp)) continue;
            Pattern destinationUse = Pattern.compile("(?<![\\w.$])(?:"
                    + String.join("|", registerAliases(dest)) + ")(?![\\w.$])");
            boolean safe = true;
            for (int k = i + 1; k < j; k++)
                if (destinationUse.matcher(out.get(k).split(";", 2)[0]).find()) safe = false;
            if (!safe) continue;
            Pattern temporaryUse = Pattern.compile("(?<![\\w.$])" + temp + "(?![\\w.$])");
            for (int k = i; k < j; k++) {
                String raw = out.get(k);
                int comment = raw.indexOf(';');
                // Only the destination of the first load is changed: its
                // source/address is evaluated using the original registers.
                String core = k == i ? "\tld " + dest + ", " + source
                        : temporaryUse.matcher(raw.split(";", 2)[0]).replaceAll(dest);
                out.set(k, core + (comment < 0 ? "" : raw.substring(comment)));
            }
            String tail = out.get(j);
            int comment = tail.indexOf(';');
            if (comment < 0) out.remove(j);
            else out.set(j, "\t" + tail.substring(comment));
        }
        return out;
    }

    // Keep the final reload: callers may still use the temporary (e.g. cp wa).
    // Equal-width counter registers end with the same values even if RFP makes
    // the ordinary and absolute-bank names aliases. INC/DEC flags are unchanged.
    static List<String> foldRegisterCounterCopies(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        Pattern first = Pattern.compile("ld (wa|bc|de|hl), ([rq](?:wa|bc|de|hl)[0-3])");
        for (int i = 0; i + 2 < out.size(); i++) {
            String a = out.get(i).split(";", 2)[0].strip();
            Matcher m = first.matcher(a);
            if (!m.matches()) continue;
            String temp = m.group(1), home = m.group(2);
            Matcher op = Pattern.compile("(inc|dec) ([1-8]), " + temp)
                    .matcher(out.get(i + 1).split(";", 2)[0].strip());
            if (!op.matches() || !out.get(i + 2).split(";", 2)[0].strip()
                    .equals("ld " + home + ", " + temp)) continue;
            String[] cores = {"\t" + op.group(1) + " " + op.group(2) + ", " + home,
                    "\tld " + temp + ", " + home};
            List<String> comments = new ArrayList<>();
            for (int k = i; k <= i + 2; k++) {
                int c = out.get(k).indexOf(';');
                if (c >= 0) comments.add("\t" + out.get(k).substring(c));
            }
            out.set(i, cores[0]);
            out.set(i + 1, cores[1]);
            out.remove(i + 2);
            out.addAll(i + 2, comments);
        }
        return out;
    }

    private static boolean directLoadSource(String source, int width) {
        String lower = source.toLowerCase(Locale.ROOT);
        if (directLoadRegisterWidth(lower) == width || parseAsmImmediate(source).isPresent()) return true;
        if (lower.matches(switch (width) {
                case 32 -> "x(?:wa|bc|de|hl)[0-3]";
                case 16 -> "[rq](?:wa|bc|de|hl)[0-3]";
                default -> "[rq][wabcdehl][0-3]";
            })) return true;
        // Symbol immediates and the non-updating absolute/indirect/indexed modes
        // emitted by the backend. Reject unfamiliar assembler expressions.
        String symbol = "[_.$][\\w.$]+";
        if (source.matches(symbol)) return true;
        String number = "(?:0x[0-9a-f]+|[0-9][0-9a-f]*h|[0-9]+)";
        String address = "x(?:wa|bc|de|hl|ix|iy|iz|sp)";
        String index = "(?:wa|bc|de|hl|ix|iy|iz)";
        return lower.matches("\\(\\s*(?:" + symbol + "|" + number + "|" + address
                + ")(?:\\s*[+-]\\s*(?:" + number + "|" + index + "))?\\s*\\)");
    }

    private static boolean loadTemporaryDeadAfter(List<String> lines, int copy, String temporary) {
        return loadTemporaryDeadAfter(lines, copy, temporary, -1);
    }

    private static boolean loadTemporaryDeadAfter(List<String> lines, int copy, String temporary, int affectedBytes) {
        // Only the bytes written by the removed load need to be dead. Reads of
        // a wider alias still observe any pending bytes; partial overwrites do
        // not kill the untouched bytes.
        Set<String> aliases = registerAliases(temporary);
        Map<String, Integer> masks = new HashMap<>();
        for (String alias : aliases) {
            int width = directLoadRegisterWidth(alias);
            int mask = width == 32 ? -1 : width == 16 ? 0xffff : 0xff;
            if (Set.of("w", "b", "d", "h").contains(alias)) mask <<= 8;
            masks.put(alias, mask);
        }
        Pattern mention = Pattern.compile("(?<![\\w.$])(?:" + String.join("|", aliases) + ")(?![\\w.$])");
        // Absolute bank aliases can overlap an ordinary GP register depending
        // on RFP. Do not assume a bank number or pass a bank/flag-register write.
        Pattern bankAlias = Pattern.compile("(?<![\\w.$])(?:(?:"
                + String.join("|", aliases) + ")[0-3]|[rq](?:wa|bc|de|hl|ix|iy|iz|sp|i[xyz][hl]|[wabcdehl])[0-9]*"
                + "|sr|rfp|f)(?![\\w.$])");
        Pattern localLabel = Pattern.compile("\\.[\\w.$]+:");
        Pattern boundary = Pattern.compile("_[\\w.$]+:|end");
        Pattern write = Pattern.compile("(?:ld|lda)\\s+(\\w+),\\s*(.+)");
        Pattern pop = Pattern.compile("pop\\s+(\\w+)");
        Pattern branch = Pattern.compile("(?:jr|jrl|jp)\\s+(?:(\\w+),\\s*)?(\\.[\\w.$]+)");
        Pattern ordinary = Pattern.compile("(?:ld|lda|pushw?|pop|add|sub|adc|sbc|and|or|xor|cp|"
                + "sla|sra|srl|sll|rl|rr|rlc|rrc|extz|exts|bit|res|set|chg|inc|dec|neg|cpl|nop)\\b.*");
        int begin = copy;
        while (begin > 0 && !boundary.matcher(lines.get(begin).split(";", 2)[0]
                .strip().toLowerCase(Locale.ROOT)).matches()) begin--;
        int end = copy + 1;
        while (end < lines.size() && !boundary.matcher(lines.get(end).split(";", 2)[0]
                .strip().toLowerCase(Locale.ROOT)).matches()
                && !lines.get(end).startsWith(PROTECTED_END)) end++;
        Map<String, Integer> labels = new HashMap<>();
        for (int k = begin; k < end; k++) {
            String core = lines.get(k).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (localLabel.matcher(core).matches()) {
                if (labels.put(core.substring(0, core.length() - 1), k) != null) return false;
            }
        }
        record Pending(int line, int bytes) {}
        ArrayDeque<Pending> work = new ArrayDeque<>();
        Set<Pending> visited = new HashSet<>();
        work.add(new Pending(copy + 1, masks.get(temporary) & affectedBytes));
        while (!work.isEmpty()) {
            Pending state = work.removeFirst();
            if (!visited.add(state)) continue;
            if (state.line() >= end || visited.size() > 10000) return false;
            String core = lines.get(state.line()).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (core.isEmpty() || localLabel.matcher(core).matches()) {
                work.add(new Pending(state.line() + 1, state.bytes()));
                continue;
            }
            // Branch conditions such as C are flags, not register aliases.
            Matcher jump = branch.matcher(core);
            if (jump.matches()) {
                Integer target = labels.get(jump.group(2));
                if (target == null) return false;
                work.add(new Pending(target, state.bytes()));
                if (jump.group(1) != null) work.add(new Pending(state.line() + 1, state.bytes()));
                continue;
            }
            if (bankAlias.matcher(core).find() || core.contains("+:") || core.contains("-:")) return false;
            int pending = state.bytes();
            Matcher assignment = write.matcher(core);
            Matcher restore = pop.matcher(core);
            String reads = core;
            int overwritten = 0;
            if (assignment.matches()) {
                overwritten = masks.getOrDefault(assignment.group(1), 0);
                reads = assignment.group(2);
            } else if (restore.matches()) {
                overwritten = masks.getOrDefault(restore.group(1), 0);
                reads = "";
            }
            Matcher read = mention.matcher(reads);
            while (read.find()) {
                if ((pending & masks.get(read.group())) != 0) return false;
            }
            pending &= ~overwritten;
            if (pending == 0) continue;
            if (!ordinary.matcher(core).matches()) return false;
            work.add(new Pending(state.line() + 1, pending));
        }
        return true;
    }

    // =========================================================================
    // Pass: eliminateRedundantXorWW
    //
    //   xor w, w            ; clears the high byte of wa (zero-extends a byte in a)
    //   ld  a, <src>        ; touches a / other regs, NEVER w / wa / xwa
    //   ld  e, a
    //   ...
    //   xor w, w            ; <- REDUNDANT: w is still 0, drop it
    //
    // The transpiler emits `xor w, w` before every byte->word zero-extend. When
    // several byte operations run back to back with no word-write to w in between,
    // every `xor w, w` after the first is a dead re-clear. AND word/wide,low8
    // also establishes a zero high byte. Track all four byte-register pairs;
    // writes to the low byte preserve the high-byte fact.
    //
    // SAFETY:
    //   1. w must still be provably 0 at the second xor -- NOTHING between the two
    //      xors writes w / wa / xwa (a barrier or a w-writer aborts the window).
    //   2. `xor w, w` SETS FLAGS (Z=1, C=0). Removing it changes the flag state at
    //      that point, so the flags it produces must be DEAD. Uses
    //      flagsAreDeadAfterLine().
    //
    // Bomberman: 233 removals. MODE7: 0 (word-math hot path). SAMPLE_2: 6.
    // =========================================================================
    static List<String> eliminateRedundantXorWW(List<String> lines) {
        return AsmPatterns.eliminateRepeatedByteZeroes(lines);
    }

    /** A matching unconditional clear at callee entry kills both the byte and
     * flags. Do not infer this from ABI clobbers (which are not read-before-write guarantees). */
    static List<String> eliminateClearsBeforeCalleeClear(List<String> lines) {
        var entries = new HashMap<String, AsmPatterns.Instruction>();
        var duplicates = new HashSet<String>();
        for (int i = 0; i < lines.size(); i++) {
            String label = lines.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (!label.matches("_[\\w.$]+:")) continue;
            String name = label.substring(0, label.length() - 1);
            int next = i + 1;
            while (next < lines.size() && lines.get(next).split(";", 2)[0].isBlank()) next++;
            if (next < lines.size() && entries.putIfAbsent(name, AsmPatterns.parse(lines.get(next))) != null)
                duplicates.add(name);
        }
        var out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            var clear = AsmPatterns.parse(out.get(i));
            if (!clear.op().equals("xor") || !clear.left().equals(clear.right())
                    || AsmPatterns.registerBytes(clear.left()).size() != 1) continue;
            var lanes = AsmPatterns.registerBytes(clear.left());
            for (int j = i + 1; j < out.size(); j++) {
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (core.isEmpty()) continue;
                var n = AsmPatterns.parse(core);
                if (n.op().equals("call")) {
                    if (n.right().isEmpty() && !duplicates.contains(n.left()) && clear.equals(entries.get(n.left())))
                        out.set(i, "");
                    break;
                }
                if (!AsmPatterns.dataflowInstruction(n, core)
                        || !Collections.disjoint(AsmPatterns.operandBytes(core), lanes)) break;
                if (n.op().equals("ld") || n.op().equals("nop")) continue;
                if (n.op().equals("pushw") && parseAsmImmediate(n.left()).isPresent()) continue;
                break;
            }
        }
        return out;
    }

    private static List<String> legacyRedundantXorWW(List<String> lines) {
        Pattern pXorWW = Pattern.compile("^\\s+xor\\s+w,\\s*w\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pWritesW = Pattern.compile(
            // Any op whose DESTINATION is w/wa/xwa. Two operand shapes:
            //   `op REG, ...`      (ld/add/pop/...): register is first operand
            //   `op COUNT, REG`    (sla/sra/srl/inc/dec/rlc/...): register is SECOND operand
            // Must catch BOTH — `sla 2, wa` and `inc 1, wa` write wa. (The old pattern only
            // saw the first shape AND used .matches() on a prefix-anchored regex, so it never
            // fired at all → non-redundant `xor w,w` were deleted → mode7 _SetPalette black screen.)
            "^\\s+(?:ld|add|sub|adc|sbc|and|or|xor|neg|cpl|mul|muls|div|divs|ext[sz]|pop|rld|rrd|inc|dec|sla|sra|srl|rlc|rrc|rl|rr)\\s+(?:[^,;]+,\\s*)?(?:w|wa|xwa)(?![\\w])",
            Pattern.CASE_INSENSITIVE);
        Pattern pLabel  = Pattern.compile("^[.\\w].*:.*$");
        Pattern pBranch = Pattern.compile(
            "^\\s+(?:jr|jrl|jp|call|calr|ret|reti|halt|djnz|swi)\\b", Pattern.CASE_INSENSITIVE);

        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) == null) continue;
            if (!pXorWW.matcher(out.get(i)).matches()) continue;

            for (int j = i + 1; j < out.size(); j++) {
                String raw = out.get(j);
                if (raw == null) continue;
                String s = raw.strip();
                if (s.isEmpty() || s.startsWith(";")) continue;
                if (pLabel.matcher(s).matches() || pBranch.matcher(raw).find()) break;

                if (pXorWW.matcher(raw).matches()) {
                    // w is still 0 here. Drop this xor iff its flags are dead.
                    if (flagsAreDeadAfterLine(out, j, pLabel)) {
                        out.set(j, null);
                    }
                    // Either way, w is (still) 0 past this point; keep scanning.
                    continue;
                }
                if (pWritesW.matcher(raw).find()) break;
            }
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Pass: eliminateDeadWaZeroBeforeExtz
    //
    // ld wa, 0           ← dead store: extz will zero w anyway
    // [ld a, X | ld w, X | (blank/comment)]   ← optional intermediate writes
    // extz wa / extz xwa ← zeroes w unconditionally
    //
    // The `ld wa, 0` is a dead store when extz follows within a window and
    // nothing between reads wa/w (only writes to a or w are allowed between).
    // =========================================================================
    static List<String> eliminateDeadWaZeroBeforeExtz(List<String> lines) {
        return AsmPatterns.eliminateZeroBeforeByteExtend(lines);
    }

    private static List<String> legacyDeadWaZeroBeforeExtz(List<String> lines) {
        Pattern pLdWa0  = Pattern.compile("^\\s+ld\\s+wa,\\s*0\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pExtzWa = Pattern.compile("^\\s+extz\\s+(?:wa|xwa)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // Reads wa or w (not a write to them): any instruction that uses wa/w as a SOURCE
        // Conservative: flag anything mentioning xwa/wa/w except writes-only forms
        Pattern pWriteAorW = Pattern.compile(
            "^\\s+ld\\s+[aw],\\s*.+$", Pattern.CASE_INSENSITIVE);
        Pattern pMentionsWaOrW = Pattern.compile(
            "(?<![.\\w])(?:xwa|wa|w)(?![.\\w])", Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        Pattern pBranch = Pattern.compile(
            "^\\s+(?:jr|jrl|jp|call|calr|ret|reti|halt|djnz|swi)\\b", Pattern.CASE_INSENSITIVE);

        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) == null) continue;
            if (!pLdWa0.matcher(out.get(i)).matches()) continue;

            // Scan forward up to 5 instructions for extz wa
            boolean found = false;
            boolean safe  = true;
            for (int j = i + 1; j < Math.min(i + 6, out.size()); j++) {
                String raw = out.get(j);
                if (raw == null) continue;
                String s = raw.strip();
                if (s.isEmpty() || s.startsWith(";")) continue;
                if (pLabel.matcher(s).matches() || pBranch.matcher(raw).find()) {
                    safe = false; break;
                }
                if (pExtzWa.matcher(raw).matches()) {
                    found = true; break;
                }
                // ld a, X or ld w, X: writes to a or w — OK, don't read old wa
                if (pWriteAorW.matcher(raw).matches()) continue;
                // Anything else mentioning wa or w would be reading the zero — not safe to drop
                if (pMentionsWaOrW.matcher(s).find()) {
                    safe = false; break;
                }
            }
            if (found && safe) {
                out.set(i, null);
            }
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    static boolean[] computeXwaUpper16ZeroBefore(List<String> lines) {
        Pattern pLabel         = Pattern.compile("^[.\\w].*:.*$");
        Pattern pLdXwaImm      = Pattern.compile("^ld\\s+xwa,\\s*([^\\s;]+)\\s*$", Pattern.CASE_INSENSITIVE);
        Pattern pAndXwaImm     = Pattern.compile("^and\\s+xwa,\\s*([^\\s;]+)\\s*$", Pattern.CASE_INSENSITIVE);
        Pattern pWriteXwa      = Pattern.compile(
            "^(?:ld|add|sub|and|or|xor|adc|sbc|exts|mul|div|inc|dec|neg)\\s+xwa(?:\\s|,).*$",
            Pattern.CASE_INSENSITIVE);
        Pattern pShiftXwa      = Pattern.compile("^(?:sla|sra|srl)\\s+[^,]+,\\s*xwa\\s*$",
                                                  Pattern.CASE_INSENSITIVE);

        boolean[] before = new boolean[lines.size()];
        boolean upperZero = false;
        for (int i = 0; i < lines.size(); i++) {
            before[i] = upperZero;
            String t = lines.get(i).split(";", 2)[0].trim();
            if (t.isEmpty()) continue;
            if (pLabel.matcher(t).matches()) { upperZero = false; continue; }
            String lc = t.toLowerCase(Locale.ROOT);
            if (lc.equals("extz xwa") || lc.equals("xor xwa, xwa")) { upperZero = true; continue; }
            Matcher mLd = pLdXwaImm.matcher(t);
            if (mLd.matches()) {
                OptionalLong imm = parseAsmImmediate(mLd.group(1));
                upperZero = imm.isPresent() && ((imm.getAsLong() & 0xFFFFFFFFL) <= 0xFFFFL);
                continue;
            }
            Matcher mAnd = pAndXwaImm.matcher(t);
            if (mAnd.matches()) {
                OptionalLong imm = parseAsmImmediate(mAnd.group(1));
                upperZero = imm.isPresent() && ((imm.getAsLong() & 0xFFFFFFFFL) <= 0xFFFFL);
                continue;
            }
            if (pWriteXwa.matcher(t).matches() || pShiftXwa.matcher(t).matches()
                    || !lc.matches("(?:ld|lda|cp|and|or|xor|add|sub|extz|exts|sla|srl|sra)\\s+.*")
                    || lc.matches(".*\\b(?:rfp|sr|xwa[0-3]|[rq]\\w*[0-3])\\b.*")
                    || lc.matches(".*\\(xwa[+-]\\).*")) upperZero = false;
        }
        return before;
    }

    // =========================================================================
    // Pass: eliminateDeadSlotStore
    //
    // Removes dead stores of the form:
    //
    //   ld (xsp+N), xhl     ; transpiler spills intermediate GEP result to stack
    //   add xhl, (xsp+M)    ; xhl is still alive (immediately used)
    //   ld a, (xhl+0)       ; xhl used as pointer => confirms intermediate-store pattern
    //
    // Scanning forward within the current basic block: if (xsp+N) is not read
    // before the block ends, the store is safe to drop.
    //
    // Safety gates:
    //   - Trigger only on `ld (xsp+N), xhl` (xhl specifically).
    //   - Belt-and-suspenders: verify next two instructions are add xhl,... + ld ?,(xhl...).
    //   - Stop scanning at any label or branch (end of basic block).
    //   - Stop scanning if push/pop or xsp appears (stack shift).
    // =========================================================================
    static List<String> eliminateDeadSlotStore(List<String> lines) {
        // Pattern: ld (xsp+N), xhl  (the candidate dead store)
        Pattern pStoreXhl = Pattern.compile(
            "^(\\s+)ld\\s+\\(xsp\\+(\\d+)\\),\\s*xhl\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        // Pattern: anything containing (xsp+N) — used for read detection
        Pattern pAnyRef = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        // Pattern: label
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        // Pattern: control flow / stack disturbing
        Pattern pHazard = Pattern.compile(
            "^\\s+(?:jr|jrl|jp|call|calr|ret|reti|djnz|halt|swi|push|pop)\\b"
            + "|(?<![\\w.])xsp(?![\\w.])",
            Pattern.CASE_INSENSITIVE);

        // Belt-and-suspenders: verify the two instructions after the store are
        // `add xhl, ...` then `ld ?, (xhl...)`.
        Pattern pAddXhl = Pattern.compile(
            "^\\s+add\\s+xhl,\\s*.+$", Pattern.CASE_INSENSITIVE);
        Pattern pLoadViaXhl = Pattern.compile(
            "^\\s+ld\\s+[a-z]+,\\s*\\(xhl[^)]*\\)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);

        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) == null) continue;
            Matcher mStore = pStoreXhl.matcher(out.get(i));
            if (!mStore.matches()) continue;
            long slotN = Long.parseLong(mStore.group(2));

            // Verify the next two non-null non-comment lines are: add xhl, ... ; ld ?, (xhl...)
            int next1 = -1, next2 = -1;
            for (int j = i + 1; j < out.size() && next2 < 0; j++) {
                String s = out.get(j);
                if (s == null) continue;
                String t = s.strip();
                if (t.isEmpty() || t.startsWith(";")) continue;
                if (next1 < 0) { next1 = j; }
                else           { next2 = j; }
            }
            if (next1 < 0 || next2 < 0) continue;
            if (!pAddXhl.matcher(out.get(next1)).matches()) continue;
            if (!pLoadViaXhl.matcher(out.get(next2)).matches()) continue;

            // Scan forward within the current basic block.
            // If (xsp+N) is NOT read in the remainder of this block, the store is dead.
            boolean safe = true;
            for (int j = i + 1; j < out.size(); j++) {
                String s = out.get(j);
                if (s == null) continue;
                String t = s.split(";", 2)[0].trim();
                if (t.isEmpty()) continue;
                if (pLabel.matcher(t).matches()) break;   // end of block
                if (pHazard.matcher(s).find()) break;     // branch/call → end of block
                Matcher mRef = pAnyRef.matcher(t);
                while (mRef.find()) {
                    if (Long.parseLong(mRef.group(1)) == slotN) {
                        safe = false; break;
                    }
                }
                if (!safe) break;
            }

            if (safe) out.set(i, null);
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Pass: foldTrackAddressComputation
    //
    // In the mode7 inner loop, each pixel's track lookup computes:
    //   track[(aX >> 8) + ((aY & FMASK_INV) << 1)]
    // The transpiler emits two redundant spills through stack slots before
    // adding to XHL:
    //
    //   srl 8, xwa
    //   ld (xsp+A), xwa          ; spill X_int
    //   ld xwa, <reg_or_slot>    ; load Y  (single load instruction)
    //   sla 1, xwa
    //   and xwa, 03fe00h
    //   ld (xsp+B), xwa          ; spill Y_masked
    //   ld xhl, xbc              ; load track base pointer
    //   add xhl, (xsp+A)         ; add X_int via memory
    //   add xhl, (xsp+B)         ; add Y_masked via memory
    //
    // Replace with register-to-register adds (saves 2 instr per pixel):
    //
    //   srl 8, xwa
    //   ld xhl, xbc              ; moved earlier
    //   add xhl, xwa             ; add X_int directly
    //   ld xwa, <reg_or_slot>    ; load Y
    //   sla 1, xwa
    //   and xwa, 03fe00h
    //   add xhl, xwa             ; add Y_masked directly
    //
    // Preconditions (all checked):
    //   - The 9-instruction window is contiguous (no labels or branches).
    //   - Slots A and B are not read anywhere else in the window before their
    //     respective add-from-mem instructions (they're write-then-read once).
    //   - The "load Y" instruction is a single 'ld xwa, ...' that does not
    //     reference xhl or xbc.
    //   - After the substitution, A and B are no longer read in this window.
    //     (The stores to A and B are dropped; remaining uses of A or B later
    //     in the block are NOT affected — those stores remain in place.)
    // =========================================================================
    static List<String> fuseZeroExtendedByteLoads(List<String> lines) {
        Pattern byteLoad = Pattern.compile("^(\\s*)ld\\s+([acel]),\\s*(\\(.*\\))\\s*(;.*)?$",
                Pattern.CASE_INSENSITIVE);
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i + 2 < out.size(); i++) {
            Matcher load = byteLoad.matcher(out.get(i));
            if (!load.matches()) continue;
            String pair = switch (load.group(2).toLowerCase(Locale.ROOT)) {
                case "a" -> "wa"; case "c" -> "bc"; case "e" -> "de"; default -> "hl";
            };
            String wideRegister = "x" + pair;
            String memory = load.group(3);
            Pattern accumulatorAddress = Pattern.compile(
                "(?i)(?<![\\w.$])(?:x" + pair + "[0-3]?|" + pair + "|[" + pair + "]|[rq](?:" + pair + "|[" + pair + "])[0-9]*)(?![\\w.$])");
            if (!directLoadSource(memory, 8) || accumulatorAddress.matcher(memory).find()) continue;
            int word = i + 1;
            while (word < out.size() && out.get(word).split(";", 2)[0].isBlank()) word++;
            int wide = word + 1;
            while (wide < out.size() && out.get(wide).split(";", 2)[0].isBlank()) wide++;
            if (wide >= out.size()
                    || !out.get(word).split(";", 2)[0].strip().matches("(?i)extz\\s+" + pair)
                    || !out.get(wide).split(";", 2)[0].strip().matches("(?i)extz\\s+" + wideRegister)) continue;
            // Clearing first is flag-neutral and leaves the effective address
            // unchanged. Keep the byte load and all comments verbatim.
            for (int index : new int[]{wide, word}) {
                int comment = out.get(index).indexOf(';');
                if (comment < 0) out.remove(index);
                else out.set(index, load.group(1) + out.get(index).substring(comment));
            }
            out.add(i, load.group(1) + "ld " + wideRegister + ", 0");
            i++;
        }
        return out;
    }

    /** Narrow word logical masks affecting one byte only; flags must be dead.
     * OR/XOR leave a zero-mask byte unchanged; AND leaves an FF-mask byte unchanged. */
    static List<String> narrowHighByteLogicalImmediate(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        Pattern p = Pattern.compile("(or|xor|and) (wa|bc|de|hl|ix|iy|iz), ([^,\\s]+)");
        for (int i = 0; i < out.size(); i++) {
            Matcher m = p.matcher(AsmPatterns.stripComment(out.get(i)));
            if (!m.matches()) continue;
            var value = parseAsmImmediate(m.group(3));
            if (value.isEmpty() || value.getAsLong() < 0 || value.getAsLong() > 65535
                    || !AsmOptimizerUpperWord.flagsDiscarded(out, i)) continue;
            int mask = (int) value.getAsLong(), low = mask & 255, highMask = mask >>> 8;
            int neutral = m.group(1).equals("and") ? 255 : 0;
            boolean highByte;
            if (low == neutral && highMask != neutral) highByte = true;
            else if (highMask == neutral && low != neutral) highByte = false;
            else continue; // Entirely neutral masks still set flags; leave to a separate pass.
            String high = switch (m.group(2)) {
                case "wa" -> "w"; case "bc" -> "b"; case "de" -> "d"; case "hl" -> "h";
                default -> m.group(2) + "h";
            };
            String lowReg = switch (m.group(2)) {
                case "wa" -> "a"; case "bc" -> "c"; case "de" -> "e"; case "hl" -> "l";
                default -> m.group(2) + "l";
            };
            String raw = out.get(i);
            int comment = raw.indexOf(';');
            out.set(i, raw.substring(0, raw.length() - raw.stripLeading().length())
                    + m.group(1) + " " + (highByte ? high : lowReg) + ", " + (highByte ? highMask : low)
                    + (comment < 0 ? "" : " " + raw.substring(comment)));
        }
        return out;
    }

    /** Compute the word saved in a dword push before pushing it instead of
     * patching the stack. Requires the original temporary word to be dead. */
    static List<String> foldAdjustedWordPush(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i + 4 < out.size(); i++) {
            String[] pattern = {"push xbc", "ld iz, bc", "sub iz, wa", "ld (xsp), iz", "ld bc, wa"};
            boolean matches = true;
            for (int j = 0; j < 5; j++) matches &= AsmPatterns.stripComment(out.get(i+j)).equals(pattern[j]);
            if (!matches || !loadTemporaryDeadAfter(out, i + 4, "iz")) continue;
            String[] replacement = {"sub bc, wa", "push xbc", null, null, "ld bc, wa"};
            List<String> changed = new ArrayList<>();
            for (int j = 0; j < 5; j++) {
                String raw = out.get(i+j); int c=raw.indexOf(';');
                String indent=raw.substring(0,raw.length()-raw.stripLeading().length());
                if (replacement[j]!=null) changed.add(indent+replacement[j]+(c<0?"":" "+raw.substring(c)));
                else if(c>=0)changed.add(indent+raw.substring(c));
            }
            out.subList(i,i+5).clear();out.addAll(i,changed);
        }
        return out;
    }

    /** Redirect the mapped destination through DE directly only if XIZ is dead. */
    static List<String> foldMappedCopyDestination(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i + 4 < out.size(); i++) {
            if (!AsmPatterns.stripComment(out.get(i)).equals("ld iz, de")) continue;
            Matcher a = Pattern.compile("and iz, (\\S+)").matcher(AsmPatterns.stripComment(out.get(i + 1)));
            Matcher b = Pattern.compile("or iz, (\\S+)").matcher(AsmPatterns.stripComment(out.get(i + 2)));
            if (!a.matches() || !b.matches() || parseAsmImmediate(a.group(1)).orElse(-1) != 0x1fff
                    || parseAsmImmediate(b.group(1)).orElse(-1) != 0x4000
                    || !AsmPatterns.stripComment(out.get(i + 3)).equals("extz xiz")
                    || !AsmPatterns.stripComment(out.get(i + 4)).equals("ld xde, xiz")
                    || !AsmOptimizerUpperWord.flagsDiscarded(out, i + 4)
                    || !loadTemporaryDeadAfter(out, i + 4, "xiz")) continue;
            String[] replacement = {null, "and d, 31", "or d, 64", "extz xde", null};
            List<String> changed = new ArrayList<>();
            for (int j = 0; j < 5; j++) {
                String raw = out.get(i + j); int c = raw.indexOf(';');
                String indent = raw.substring(0, raw.length() - raw.stripLeading().length());
                if (replacement[j] != null) changed.add(indent + replacement[j] + (c < 0 ? "" : " " + raw.substring(c)));
                else if (c >= 0) changed.add(indent + raw.substring(c));
            }
            out.subList(i, i + 5).clear(); out.addAll(i, changed);
        }
        return out;
    }

    /** EX word-register form: require an immediate full overwrite of the scratch
     * word, so no ABI or cross-block scratch liveness assumption is necessary. */
    static List<String> foldCorpusRegisterSwaps(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        Pattern copy = Pattern.compile("ld (wa|bc|de|hl), (wa|bc|de|hl)");
        for (int i = 0; i + 3 < out.size(); i++) {
            Matcher a = copy.matcher(AsmPatterns.stripComment(out.get(i)));
            Matcher b = copy.matcher(AsmPatterns.stripComment(out.get(i + 1)));
            Matcher c = copy.matcher(AsmPatterns.stripComment(out.get(i + 2)));
            if (!a.matches() || !b.matches() || !c.matches()) continue;
            String temp = a.group(1), left = a.group(2), right = b.group(2);
            if (temp.equals(left) || temp.equals(right) || left.equals(right)
                    || !b.group(1).equals(left) || !c.group(1).equals(right)
                    || !c.group(2).equals(temp)) continue;
            String kill = AsmPatterns.stripComment(out.get(i + 3));
            String prefix = "ld " + temp + ", ";
            if (!kill.startsWith(prefix) || parseAsmImmediate(kill.substring(prefix.length())).isEmpty()) continue;
            // Retain all comments; leave comment-only lines for the usual cleanup.
            for (int j = 0; j < 3; j++) {
                String raw = out.get(i + j);
                int comment = raw.indexOf(';');
                String indent = raw.substring(0, raw.length() - raw.stripLeading().length());
                out.set(i + j, indent + (j == 1 ? "ex " + left + ", " + right : "")
                        + (comment < 0 ? "" : (j == 1 ? " " : "") + raw.substring(comment)));
            }
        }
        return out;
    }

    /** Fold an address calculation consumed by a load that completely overwrites
     * its temporary. Corpus examples include ld xiz,(xiz+0x6000) and (xiz+w).
     * No pointer liveness assumption, unsigned-index conversion, or memory
     * reordering is involved. Labels and intervening instructions are barriers. */
    static List<String> foldCorpusIndexedLoads(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        String reg = "x(?:wa|bc|de|hl|ix|iy|iz)";
        Pattern address = Pattern.compile("lda (" + reg + "), \\((" + reg
                + ")(?:([+-])([^()\\s]+))?\\)");
        Pattern add = Pattern.compile("add (" + reg + "), ([^,\\s]+)");
        for (int i = 0; i + 1 < out.size(); i++) {
            String first = AsmPatterns.stripComment(out.get(i));
            String next = AsmPatterns.stripComment(out.get(i + 1));
            Matcher a = address.matcher(first), b = add.matcher(first);
            String dst, base, offset;
            if (a.matches()) {
                dst = a.group(1); base = a.group(2);
                offset = a.group(3) == null ? "" : a.group(3) + a.group(4);
                if (!offset.isEmpty()) {
                    var immediate = parseAsmImmediate(offset.substring(1));
                    if (immediate.isPresent()) {
                        long value = immediate.getAsLong();
                        if (offset.startsWith("-")) value = -value;
                        if (value < -32768 || value > 32767) continue;
                    } else if (!offset.startsWith("+")
                            || !offset.substring(1).matches("(?:[wabcdehl]|wa|bc|de|hl|ix|iy|iz)")) continue;
                }
            } else if (b.matches()) {
                dst = base = b.group(1);
                var immediate = parseAsmImmediate(b.group(2));
                if (immediate.isEmpty() || immediate.getAsLong() < -32768
                        || immediate.getAsLong() > 32767
                        || !flagsDeadAfterInstruction(out, i + 1)) continue;
                offset = immediate.getAsLong() < 0 ? Long.toString(immediate.getAsLong())
                        : "+" + immediate.getAsLong();
            } else continue;
            if (!next.equals("ld " + dst + ", (" + dst + ")")
                    && !next.equals("ld " + dst + ", (" + dst + "+0)")) continue;
            String raw = out.get(i + 1);
            int comment = raw.indexOf(';');
            String indent = raw.substring(0, raw.length() - raw.stripLeading().length());
            out.set(i + 1, indent + "ld " + dst + ", (" + base + offset + ")"
                    + (comment < 0 ? "" : " " + raw.substring(comment)));
            raw = out.get(i);
            comment = raw.indexOf(';');
            if (comment >= 0) out.set(i, raw.substring(0, raw.length() - raw.stripLeading().length())
                    + raw.substring(comment));
            else { out.remove(i); i--; }
        }
        return out;
    }

    // Preserve the byte in WA while computing an address without routing the
    // index through XWA. Only numeric bases and disjoint ordinary registers.
    static List<String> foldSavedByteAddress(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        Pattern save = Pattern.compile("ld (bc|de|hl|ix|iy|iz), wa");
        Pattern index = Pattern.compile("ld xwa, (x(?:bc|de|hl|ix|iy|iz))");
        Pattern base = Pattern.compile("ld (x(?:bc|de|hl|ix|iy|iz)), (\\S+)");
        Pattern label = Pattern.compile("^[.\\w].*:.*$");
        for (int i = 0; i + 5 < out.size(); i++) {
            List<String> core = new ArrayList<>();
            for (int j = 0; j < 6; j++) core.add(out.get(i + j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT));
            Matcher saved = save.matcher(core.get(0)), indexed = index.matcher(core.get(1)),
                    based = base.matcher(core.get(2));
            if (!saved.matches() || !indexed.matches() || !based.matches()
                    || parseAsmImmediate(based.group(2)).isEmpty()
                    || AsmPatterns.mentions(indexed.group(1), saved.group(1))
                    || AsmPatterns.mentions(based.group(1), saved.group(1))
                    || !AsmPatterns.disjoint(based.group(1), indexed.group(1))
                    || !core.get(3).equals("add " + based.group(1) + ", xwa")
                    || !core.get(4).equals("ld wa, " + saved.group(1))
                    || !core.get(5).matches("and wa, (?:0ffh|255|0x0*ff)")
                    || !loadTemporaryDeadAfter(out, i + 5, "xwa", 0xffff0000)
                    || !savedByteAddressFlagsDead(out, i + 5, label)) continue;
            boolean savedDead = loadTemporaryDeadAfter(out, i + 5, saved.group(1));
            // Keep comments at their original positions; no label or intervening
            // instruction is accepted by the six-line matcher.
            String[] replacement = savedDead
                    ? new String[]{core.get(5), "ld " + based.group(1) + ", " + based.group(2),
                        "add " + based.group(1) + ", " + indexed.group(1), null, null, null}
                    : new String[]{core.get(0), core.get(5), "ld " + based.group(1) + ", " + based.group(2),
                        "add " + based.group(1) + ", " + indexed.group(1), null, null};
            List<String> rewritten = new ArrayList<>();
            for (int j = 0; j < 6; j++) {
                String raw = out.get(i + j);
                String indent = raw.substring(0, raw.length() - raw.stripLeading().length());
                int comment = raw.indexOf(';');
                if (replacement[j] != null) rewritten.add(indent + replacement[j]
                        + (comment < 0 ? "" : " " + raw.substring(comment)));
                else if (comment >= 0) rewritten.add(indent + raw.substring(comment));
            }
            out.subList(i, i + 6).clear();
            out.addAll(i, rewritten);
        }
        return out;
    }

    // Function-local index cleanup. Stack-relative functions need offset
    // relocation and are deliberately excluded. Unknown callees/traps remain
    // barriers; only the NGPC INTLVSET syscall's explicit bank-3 ABI is known.
    static List<String> removeUnusedIndexSaves(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        Set<Integer> drop = new HashSet<>();
        Pattern function = Pattern.compile("_[\\w.$]+:");
        for (int start = 0; start < out.size(); start++) {
            if (!function.matcher(out.get(start).split(";", 2)[0].strip()).matches()) continue;
            int end = start + 1;
            while (end < out.size() && !function.matcher(out.get(end).split(";", 2)[0].strip()).matches()
                    && !out.get(end).startsWith(PROTECTED_END)) end++;
            List<Integer> positions = new ArrayList<>();
            List<String> code = new ArrayList<>();
            for (int i = start + 1; i < end; i++) {
                String core = out.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (!core.isEmpty()) { positions.add(i); code.add(core); }
            }
            if (code.isEmpty() || !code.get(code.size() - 1).equals("ret")) continue;
            int prologue = 0;
            while (prologue < code.size() && code.get(prologue).matches("push \\w+")) prologue++;
            int epilogue = code.size() - 2;
            while (epilogue >= prologue && code.get(epilogue).matches("pop \\w+")) epilogue--;
            if (code.size() - 2 - epilogue != prologue) continue;
            boolean balanced = true;
            for (int i = 0; i < prologue; i++)
                balanced &= code.get(code.size() - 2 - i).equals("pop " + code.get(i).substring(5));
            if (!balanced) continue;
            Set<String> localTargets = new HashSet<>();
            for (String core : code)
                if (core.matches("\\.[\\w.$]+:")) localTargets.add(core.substring(0, core.length() - 1));
            for (int saved = 0; saved < prologue; saved++) {
                String register = code.get(saved).substring(5);
                if (!register.matches("x?i[xyz]")) continue;
                String narrow = register.replaceFirst("^x", "");
                Pattern alias = Pattern.compile("(?<![\\w.$])(?:x?" + narrow + ")(?![\\w.$])");
                List<Integer> writes = new ArrayList<>();
                boolean safe = true;
                for (int i = prologue; i <= epilogue && safe; i++) {
                    String core = code.get(i);
                    if (core.matches("\\.[\\w.$]+:") || core.isEmpty()) continue;
                    if (core.matches(".*\\b(?:xsp|sp|sr|rfp|f|[rq]i[xyz][0-9]*)\\b.*")) { safe = false; break; }
                    if (core.equals("swi 1")) {
                        // SYSTEM.INC: INTLVSET takes RW3=4, RB3=level,
                        // RC3=source. The dispatcher preserves XIX; the service
                        // uses bank-3 GP registers, not IX/IY/IZ.
                        safe = i >= 3 && code.get(i - 3).matches("ldb? rw3,\\s*(?:4|04h)")
                                && code.get(i - 2).matches("ldb? rb3,\\s*[0-5]")
                                && code.get(i - 1).matches("ldb? rc3,\\s*[0-9]");
                        continue;
                    }
                    if (!core.matches("(?:ld|ldb|ldw|lda|add|sub|and|or|xor|cp|inc|dec|extz|exts|sla|srl|sra|bit|scc|jr|jrl)\\s+.*|di|ei|nop")) {
                        safe = false; break;
                    }
                    if (core.matches("(?:jr|jrl)\\s+.*")
                            && !core.matches("(?:jr|jrl)\\s+(?:[a-z]+,\\s*)?\\.[\\w.$]+")) { safe = false; break; }
                    if (core.matches("(?:jr|jrl)\\s+.*")) {
                        String target = core.substring(core.lastIndexOf(' ') + 1);
                        if (!localTargets.contains(target)) { safe = false; break; }
                    }
                    if (!alias.matcher(core).find()) continue;
                    Matcher write = Pattern.compile("ld (x?" + narrow + "),\\s*(\\w+|-?\\d+)").matcher(core);
                    if (!write.matches() || register.equals(narrow) && !write.group(1).equals(narrow)
                            || alias.matcher(write.group(2)).find()
                            || !(directLoadRegisterWidth(write.group(2)) == directLoadRegisterWidth(write.group(1))
                                || parseAsmImmediate(write.group(2)).isPresent())) { safe = false; break; }
                    writes.add(positions.get(i));
                }
                if (safe) {
                    drop.add(positions.get(saved));
                    drop.add(positions.get(code.size() - 2 - saved));
                    drop.addAll(writes);
                }
            }
        }
        for (int i = out.size() - 1; i >= 0; i--) {
            if (!drop.contains(i)) continue;
            int comment = out.get(i).indexOf(';');
            if (comment < 0) out.remove(i);
            else out.set(i, "\t" + out.get(i).substring(comment));
        }
        return out;
    }

    private static boolean savedByteAddressFlagsDead(List<String> lines, int start, Pattern label) {
        for (int i = start + 1; i < lines.size(); i++) {
            String core = lines.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (core.isEmpty()) continue;
            if (label.matcher(core).matches() || core.matches(".*\\b(?:sr|f|rfp)\\b.*")
                    || asmConsumesFlags(core)) return false;
            if (asmClobbersFlags(core)) return true;
            // TLCS-900 register INC/DEC preserve flags, unlike ADD/SUB.
            if (asmNeutralForFlags(core)
                    || core.matches("(?:inc|dec)\\s+[1-8],\\s*(?:x(?:wa|bc|de|hl|ix|iy|iz)|wa|bc|de|hl|ix|iy|iz)")) continue;
            return false;
        }
        return false;
    }

    static List<String> eliminateUnreadPrivateStores(List<String> lines) {
        return AsmPatterns.eliminateUnreadPrivateStores(lines);
    }

    static List<String> foldShiftedWordSubtract(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        Pattern shift = Pattern.compile("sla\\s+16,\\s*(x(?:wa|bc|de|hl|ix|iy|iz))");
        for (int i = 0; i + 1 < out.size(); i++) {
            Matcher shifted = shift.matcher(out.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT));
            AsmPatterns.Instruction arithmetic = AsmPatterns.parse(out.get(i + 1));
            OptionalLong immediate = parseAsmImmediate(arithmetic.right());
            if (!shifted.matches() || !arithmetic.op().matches("add|sub")
                    || !arithmetic.left().equals(shifted.group(1)) || immediate.isEmpty()
                    || !shiftedSubtractFlagsDead(out, i + 2)) continue;
            long delta = (arithmetic.op().equals("sub") ? -immediate.getAsLong() : immediate.getAsLong()) & 0xffffffffL;
            if ((delta & 0xffff) != 0) continue;
            int amount = (short) (delta >>> 16);
            if (amount == 0 || Math.abs(amount) > 8) continue;
            String wide = shifted.group(1), narrow = wide.substring(1);
            out.set(i, AsmPatterns.emit(out.get(i), (amount < 0 ? "dec " : "inc ") + Math.abs(amount) + ", " + narrow));
            out.set(i + 1, AsmPatterns.emit(out.get(i + 1), "sla 16, " + wide));
        }
        return out;
    }

    private static boolean shiftedSubtractFlagsDead(List<String> lines, int start) {
        for (int i = start; i < lines.size(); i++) {
            String code = lines.get(i).split(";", 2)[0].strip();
            if (code.isEmpty()) continue;
            if (code.matches(".*\\b(?:sr|f|rfp)\\b.*")) return false;
            if (code.matches("^(?:ld|lda|extz|exts)\\s+.*")) continue;
            return code.matches("^(?:cp|add|sub|and|or|xor)\\s+.*");
        }
        return false;
    }

    static List<String> scheduleAddressOffsets(List<String> lines) {
        List<String> code = new ArrayList<>();
        List<String> original = new ArrayList<>();
        StringBuilder pending = new StringBuilder();
        for (String line : lines) {
            String instruction = line.split(";", 2)[0].strip();
            pending.append(line).append('\n');
            if (!instruction.isEmpty()) {
                code.add(instruction);
                original.add(pending.toString());
                pending.setLength(0);
            }
        }
        Map<String, Integer> labels = new HashMap<>();
        for (int i = 0; i < code.size(); i++)
            if (code.get(i).endsWith(":"))
                labels.put(code.get(i).substring(0, code.get(i).length() - 1), i);
        Pattern home = Pattern.compile("ld (x(?:wa|bc|de|hl)[12]|\\(xsp\\+\\d+\\)), xwa");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < code.size(); i++) {
            if (!code.get(i).equals("srl 8, xwa") || i + 9 >= code.size()) {
                out.add(original.get(i));
                continue;
            }
            Matcher first = home.matcher(code.get(i + 1));
            Matcher second = home.matcher(code.get(i + 5));
            String yLoad = code.get(i + 2);
            if (!first.matches() || !second.matches()
                    || !yLoad.matches("ld xwa, x(?:wa|bc|de|hl)[12]|ld xwa, x(?:bc|de|ix|iy|iz)")
                    || !code.get(i + 3).equals("sla 1, xwa")
                    || !code.get(i + 4).equals("and xwa, 03fe00h")
                    || !code.get(i + 6).equals("ld xhl, xbc")) {
                out.add(original.get(i));
                continue;
            }
            String xHome = first.group(1), yHome = second.group(1);
            if (xHome.equals(yHome) || overlappingAddressHomes(xHome, yHome)
                    || yLoad.equals("ld xwa, " + xHome)) {
                out.add(original.get(i));
                continue;
            }
            int next = addressAddEnd(code, i + 7, xHome);
            String intermediate = null;
            if (next >= 0 && next < code.size()
                    && code.get(next).matches("ld \\(xsp\\+\\d+\\), xhl")) {
                intermediate = code.get(next++);
                String slot = intermediate.substring(3, intermediate.indexOf(','));
                if (overlappingAddressHomes(slot, xHome) || overlappingAddressHomes(slot, yHome)) next = -1;
            }
            int end = next < 0 ? -1 : addressAddEnd(code, next, yHome);
            if (end < 0 || end >= code.size() || !code.get(end).equals("ld a, (xhl+0)")) {
                out.add(original.get(i));
                continue;
            }
            out.add("\tsrl 8, xwa");
            appendAddressHome(out, code, labels, end, xHome);
            out.add("\tld xhl, xbc");
            out.add("\tadd xhl, xwa");
            if (intermediate != null) out.add("\t" + intermediate);
            out.add("\t" + yLoad);
            out.add("\tsla 1, xwa");
            out.add("\tand xwa, 03fe00h");
            appendAddressHome(out, code, labels, end, yHome);
            out.add("\tadd xhl, xwa");
            i = end - 1;
        }
        out.add(pending.toString());
        return out.stream().flatMap(String::lines).toList();
    }

    private static int addressAddEnd(List<String> code, int start, String home) {
        if (start >= code.size()) return -1;
        if (home.startsWith("(") && code.get(start).equals("add xhl, " + home)) return start + 1;
        if (start + 1 < code.size() && code.get(start).equals("ld xwa, " + home)
                && code.get(start + 1).equals("add xhl, xwa")) return start + 2;
        return -1;
    }

    private static boolean overlappingAddressHomes(String a, String b) {
        if (!a.startsWith("(") || !b.startsWith("(")) return a.equals(b);
        int x = Integer.parseInt(a.substring(5, a.length() - 1));
        int y = Integer.parseInt(b.substring(5, b.length() - 1));
        return Math.abs(x - y) < 4;
    }

    private static void appendAddressHome(List<String> out, List<String> code,
            Map<String, Integer> labels, int end, String home) {
        if (!home.startsWith("(")) {
            String pair = home.substring(1, 3), bank = home.substring(3);
            Pattern aliases = Pattern.compile("\\b(?:x" + pair + bank + "|r" + pair + bank
                + "|r" + pair.charAt(0) + bank + "|r" + pair.charAt(1) + bank + ")\\b");
            if (scratchDeadOnAllPaths(code, end, code.size(), labels, aliases, home)) return;
        }
        out.add("\tld " + home + ", xwa");
    }

    static List<String> foldTrackAddressComputation(List<String> lines) {
        // srl 8, xwa
        Pattern pSrl8 = Pattern.compile(
            "^(\\s+)srl\\s+8,\\s*xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // ld (xsp+A), xwa  — spill
        Pattern pSpillA = Pattern.compile(
            "^\\s+ld\\s+\\(xsp\\+(\\d+)\\),\\s*xwa\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        // ld xwa, <anything except instructions with xhl/xbc> — load Y
        Pattern pLoadXwa = Pattern.compile(
            "^\\s+ld\\s+xwa,\\s*(.+?)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // sla 1, xwa
        Pattern pSla1 = Pattern.compile(
            "^\\s+sla\\s+1,\\s*xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // and xwa, 03fe00h
        Pattern pAnd3fe = Pattern.compile(
            "^\\s+and\\s+xwa,\\s*03fe00h\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // ld (xsp+B), xwa  — spill (same regex as A)
        // ld xhl, xbc
        Pattern pLdXhlXbc = Pattern.compile(
            "^\\s+ld\\s+xhl,\\s*xbc\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // add xhl, (xsp+N)
        Pattern pAddXhlSlot = Pattern.compile(
            "^\\s+add\\s+xhl,\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);

        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i + 8 < out.size(); i++) {
            String l0 = out.get(i);
            if (l0 == null) continue;
            Matcher m0 = pSrl8.matcher(l0);
            if (!m0.matches()) continue;
            String indent = m0.group(1);

            // Gather the next 8 lines (skip nulls — shouldn't be any mid-block)
            String[] w = new String[8];
            int[] idx = new int[8];
            int filled = 0;
            for (int j = i + 1; j < out.size() && filled < 8; j++) {
                String s = out.get(j);
                if (s == null) continue;
                w[filled] = s;
                idx[filled] = j;
                filled++;
            }
            if (filled < 8) continue;

            // Match: w[0]=ld(xsp+A),xwa  w[1]=ld xwa,<Y>  w[2]=sla 1,xwa
            //        w[3]=and xwa,03fe00h  w[4]=ld(xsp+B),xwa
            //        w[5]=ld xhl,xbc      w[6]=add xhl,(xsp+A)  w[7]=add xhl,(xsp+B)
            Matcher mA = pSpillA.matcher(w[0]);
            if (!mA.matches()) continue;
            int slotA = Integer.parseInt(mA.group(1));

            Matcher mLY = pLoadXwa.matcher(w[1]);
            if (!mLY.matches()) continue;
            String yOperand = mLY.group(1).trim();
            // The Y load must not reference xhl (bare — the register we just set) or xbc.
            // Bank registers xhl1/xhl2 are safe — they're independent of xhl.
            String yLower = yOperand.toLowerCase();
            if (yLower.matches(".*\\bxhl\\b.*") || yLower.matches(".*\\bxbc\\b.*")) continue;

            if (!pSla1.matcher(w[2]).matches()) continue;
            if (!pAnd3fe.matcher(w[3]).matches()) continue;

            Matcher mB = pSpillA.matcher(w[4]);  // same pattern
            if (!mB.matches()) continue;
            int slotB = Integer.parseInt(mB.group(1));
            if (slotA == slotB) continue;  // should be different slots

            if (!pLdXhlXbc.matcher(w[5]).matches()) continue;

            Matcher mAdd1 = pAddXhlSlot.matcher(w[6]);
            if (!mAdd1.matches()) continue;
            int addSlot1 = Integer.parseInt(mAdd1.group(1));

            Matcher mAdd2 = pAddXhlSlot.matcher(w[7]);
            if (!mAdd2.matches()) continue;
            int addSlot2 = Integer.parseInt(mAdd2.group(1));

            // Verify: add1 uses slotA, add2 uses slotB (in either order)
            boolean add1isA = (addSlot1 == slotA && addSlot2 == slotB);
            boolean add1isB = (addSlot1 == slotB && addSlot2 == slotA);
            if (!add1isA && !add1isB) continue;

            // Rewrite: srl 8,xwa / ld xhl,xbc / add xhl,xwa / ld xwa,Y / sla 1 / and / add xhl,xwa
            // (drop the two spills and the two add-from-mem, replace with 2 reg-reg adds)
            out.set(i,      indent + "srl 8, xwa");
            out.set(idx[0], indent + "ld xhl, xbc");   // was: ld (xsp+A), xwa
            out.set(idx[1], indent + "add xhl, xwa");  // was: ld xwa, <Y>  -- but Y load must follow!
            // We need to keep the Y load — insert it after the add, but we're replacing in-place.
            // Actually: shift the Y load to idx[1], put the add at a new slot.
            // Since we can't insert lines easily, restructure by placing into the 9 slots:
            //   i=srl8, idx[0]=ld xhl,xbc, idx[1]=add xhl,xwa (X), idx[2]=ld xwa,Y
            //   idx[3]=sla 1,xwa (unchanged), idx[4]=and xwa,03fe00h (unchanged)
            //   idx[5]=add xhl,xwa (Y) [was: ld (xsp+B),xwa], idx[6]=null, idx[7]=null
            // But idx[5] was "ld xhl, xbc" and idx[6/7] were the two adds.
            // We need to reuse the 9 available slots.
            out.set(i,      indent + "srl 8, xwa");          // slot 0
            out.set(idx[0], indent + "ld xhl, xbc");         // slot 1: was spill-A
            out.set(idx[1], indent + "add xhl, xwa");        // slot 2: add X; was ld-Y
            // idx[2] is sla 1,xwa — shift it to hold ld xwa,Y
            out.set(idx[2], indent + "ld xwa, " + yOperand); // slot 3: ld Y; was sla 1
            // idx[3] is and xwa — shift it to hold sla 1
            out.set(idx[3], indent + "sla 1, xwa");          // slot 4: sla1; was and
            // idx[4] is spill-B — shift it to hold and
            out.set(idx[4], indent + "and xwa, 03fe00h");    // slot 5: and; was spill-B
            // idx[5] was ld xhl,xbc — now holds add xhl,xwa (Y)
            out.set(idx[5], indent + "add xhl, xwa");        // slot 6: add Y
            // idx[6] and idx[7] were the two add xhl,(xsp+N) — now dead
            out.set(idx[6], null);
            out.set(idx[7], null);
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Pass: foldColorSaveToXhl
    //
    // In the mode7 PIXEL inner loop, after a track-byte load through XHL, the
    // color byte is zero-extended to XWA and then spilled to a stack slot for
    // use across a branch:
    //
    //   ld a, (xhl+0)
    //   extz wa
    //   extz xwa
    //   ld (xsp+N), xwa        ; spill color to stack
    //   and xwa, 4             ; test transparency bit (clobbers xwa)
    //   jr Z, .notTransparent
    //   ld xwa, (xsp+N)        ; reload color (transparent path)
    //   sla 16, xwa
    //   add xwa, 0fffd0000h
    //   or xwa, <acc>
    //   ...
    //   jr .done
    //   .notTransparent:
    //   ld xwa, <acc>
    //   or xwa, (xsp+N)        ; use color via mem operand
    //
    // XHL is free at this point (just used to address the track byte).
    // Replace the stack slot with XHL:
    //
    //   ld a, (xhl+0)
    //   extz wa
    //   extz xwa
    //   ld xhl, xwa            ; save color in XHL (reg-reg, 4 cyc vs 8 cyc)
    //   and xwa, 4
    //   jr Z, .notTransparent
    //   ld xwa, xhl            ; reload from reg (4 cyc vs 8 cyc)
    //   sla 16, xwa
    //   ...
    //   .notTransparent:
    //   ld xwa, <acc>
    //   or xwa, xhl            ; reg-reg (4 cyc vs ~12 cyc mem operand)
    //
    // Correctness: XHL stays dead from the save until the end of the two
    // descendant blocks (confirmed: the next use of XHL is the NEXT pixel's
    // foldTrackAddressComputation sequence).
    //
    // Only fires when slot N is used EXACTLY as: one save (the ld (xsp+N),xwa
    // above) and two uses (ld xwa,(xsp+N) in the transparent path and
    // or xwa,(xsp+N) in the non-transparent path) within the scan window.
    // Any other pattern aborts the match.
    // =========================================================================
    static List<String> foldColorSaveToXhl(List<String> lines) {
        // Anchor: ld a, (xhl+0)
        Pattern pLdA   = Pattern.compile("^(\\s+)ld\\s+a,\\s*\\(xhl\\+0\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pExtzWa  = Pattern.compile("^\\s+extz\\s+wa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pExtzXwa = Pattern.compile("^\\s+extz\\s+xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // ld (xsp+N), xwa  — the spill
        Pattern pSpill = Pattern.compile("^\\s+ld\\s+\\(xsp\\+(\\d+)\\),\\s*xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // and xwa, 4
        Pattern pAnd4  = Pattern.compile("^\\s+and\\s+xwa,\\s*4\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // jr Z, label  (or jr NZ, or jrl variants)
        Pattern pJrZ   = Pattern.compile("^\\s+jrl?\\s+(?:Z|NZ),\\s*(\\S+)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // ld xwa, (xsp+N)
        Pattern pReload = Pattern.compile("^\\s+ld\\s+xwa,\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // or xwa, (xsp+N)
        Pattern pOrMem  = Pattern.compile("^\\s+or\\s+xwa,\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // any reference to (xsp+N) — used for safety check
        Pattern pAnySlot = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        // label line
        Pattern pLabel  = Pattern.compile("^[.\\w].*:\\s*(?:;.*)?$");
        // hazard: push/pop/call/ret (shift stack or destroy context)
        Pattern pHazard = Pattern.compile("^\\s+(?:call|ret|reti|push|pop|swi|djnz)\\b", Pattern.CASE_INSENSITIVE);

        List<String> out = new ArrayList<>(lines);
        outer:
        for (int i = 0; i + 4 < out.size(); i++) {
            String l0 = out.get(i);
            if (l0 == null) continue;
            Matcher m0 = pLdA.matcher(l0);
            if (!m0.matches()) continue;
            String indent = m0.group(1);

            // Collect next 4 lines without nulls
            int[] ni = new int[4]; String[] nl = new String[4];
            int got = 0;
            for (int j = i+1; j < out.size() && got < 4; j++) {
                if (out.get(j) == null) continue;
                ni[got] = j; nl[got] = out.get(j); got++;
            }
            if (got < 4) continue;

            if (!pExtzWa.matcher(nl[0]).matches())  continue;
            if (!pExtzXwa.matcher(nl[1]).matches()) continue;
            Matcher mSpill = pSpill.matcher(nl[2]);
            if (!mSpill.matches()) continue;
            int slotN = Integer.parseInt(mSpill.group(1));
            if (!pAnd4.matcher(nl[3]).matches()) continue;

            // Next line should be jr Z / jr NZ
            int jrIdx = -1; String jrLine = null;
            for (int j = ni[3]+1; j < out.size(); j++) {
                String s = out.get(j); if (s == null) continue;
                String t = s.strip();
                if (t.isEmpty() || t.startsWith(";")) continue;
                Matcher mJr = pJrZ.matcher(s);
                if (!mJr.matches()) continue outer; // next non-comment must be the branch
                jrIdx = j; jrLine = s;
                break;
            }
            if (jrIdx < 0) continue;

            // Now scan forward up to 40 lines looking for:
            //   exactly one ld xwa,(xsp+slotN)   [transparent reload]
            //   exactly one or xwa,(xsp+slotN)    [non-transparent use]
            //   no other references to (xsp+slotN) writes
            //   no hazards that would change xhl
            int reloadIdx = -1, orIdx = -1;
            int writes = 0; // other writes to slot N
            for (int j = jrIdx+1; j < out.size() && j < jrIdx+50; j++) {
                String s = out.get(j); if (s == null) continue;
                String t = s.strip();
                if (t.isEmpty() || t.startsWith(";")) continue;
                // Write to xhl = hazard (but label is OK)
                if (pLabel.matcher(t).matches()) continue; // labels OK within scan
                // Check for xhl write hazard (but not ld xhl,xwa which we intend to insert,
                // and not add xhl,xwa — those are the track address computation for next pixel,
                // which is the end of our window)
                String tLow = t.toLowerCase();
                if (tLow.matches(".*\\bld\\s+xhl,.*") && !tLow.contains("ld xhl, xwa")) {
                    // A different ld xhl,... would clobber xhl — only safe if it's after
                    // both our uses (reload and or).
                    if (reloadIdx >= 0 && orIdx >= 0) break; // both found — window done
                    continue outer; // xhl clobbered before both uses
                }
                // Check for push/pop/call/ret that shifts stack or changes PC
                if (pHazard.matcher(s).find()) continue outer;
                // Check slot N references
                Matcher mRef = pAnySlot.matcher(t);
                while (mRef.find()) {
                    if (Integer.parseInt(mRef.group(1)) != slotN) continue;
                    // It's our slot
                    Matcher mRel = pReload.matcher(s);
                    Matcher mOr  = pOrMem.matcher(s);
                    boolean isStore = t.matches("\\s*ld\\s+\\(xsp\\+" + slotN + "\\).*");
                    if (isStore) { writes++; continue outer; } // another write = unsafe
                    if (mRel.matches()) {
                        if (reloadIdx >= 0) continue outer; // two reloads — unexpected
                        reloadIdx = j;
                    } else if (mOr.matches()) {
                        if (orIdx >= 0) continue outer; // two or-uses — unexpected
                        orIdx = j;
                    } else {
                        continue outer; // some other use pattern — bail
                    }
                }
                // If we found both uses, the window is complete
                if (reloadIdx >= 0 && orIdx >= 0) break;
            }
            if (reloadIdx < 0 || orIdx < 0) continue; // didn't find both uses

            // Apply: replace spill with ld xhl,xwa; replace reload with ld xwa,xhl; replace or-mem with or xwa,xhl
            out.set(ni[2], indent + "ld xhl, xwa");              // was: ld (xsp+N), xwa
            out.set(reloadIdx, indent + "ld xwa, xhl");          // was: ld xwa, (xsp+N)
            out.set(orIdx,     indent + "or xwa, xhl");          // was: or xwa, (xsp+N)
        }
        return out;
    }

    // =========================================================================
    // Pass: foldColorAndBitTestToRegBit
    //
    // After foldColorSaveToXhl, B-block tile-lookup sequences have:
    //
    //   ld a, (xhl+0)
    //   extz wa
    //   extz xwa
    //   ld xhl, xwa          ; save color in XHL  ← foldColorSaveToXhl output
    //   and xwa, 4           ; test flip bit (clobbers xwa)
    //   jr Z, .LABEL_NF      ; jump if no-flip
    //   ld xwa, xhl          ; restore color (flip path)
    //   sla 16, xwa
    //   add xwa, 0fffd0000h
    //   or xwa, (xsp+N)      ; merge with acc low (mem-folded)
    //   ld (xsp+M), xwa
    //   jr .NEXT
    //   .LABEL_NF:
    //   ld xwa, (xsp+N)      ; reload acc low
    //   or xwa, xhl          ; merge color from xhl
    //   ld (xsp+M), xwa
    //
    // Since XWA holds the color byte after extz xwa, bit 2 of A (the byte
    // register) is the same as bit 2 of XWA. The `bit 2, a` instruction tests
    // this bit without modifying any register, so XWA stays = color:
    //
    //   ld a, (xhl+0)
    //   extz wa
    //   extz xwa              ; xwa = color, a = color byte
    //   bit 2, a              ; test flip bit, non-destructive (Z=1 if no-flip)
    //   jr Z, .LABEL_NF
    //   ; flip path: xwa = color unchanged
    //   sla 16, xwa
    //   add xwa, 0fffd0000h
    //   or xwa, (xsp+N)
    //   ld (xsp+M), xwa
    //   jr .NEXT
    //   .LABEL_NF:
    //   or xwa, (xsp+N)       ; color | acc (xwa still = color)
    //   ld (xsp+M), xwa
    //
    // Removes 3 instructions per B-block tile lookup (ld xhl,xwa + ld xwa,xhl
    // in flip path + ld xwa,(xsp+N) in no-flip path that collapses into the
    // or-mem).
    // =========================================================================
    static List<String> foldColorAndBitTestToRegBit(List<String> lines) {
        Pattern pExtzWa  = Pattern.compile("^\\s+extz\\s+wa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pExtzXwa = Pattern.compile("^\\s+extz\\s+xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pSaveXhl = Pattern.compile("^(\\s+)ld\\s+xhl,\\s*xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pSaveStack = Pattern.compile("^(\\s+)ld\\s+\\(xsp\\+(\\d+)\\),\\s*xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        // Bank-register save/restore: ld <bankReg>, xwa / ld xwa, <bankReg>
        // bankReg = xwa1..xwa3, xbc1..xbc3, xde1..xde3, xhl1..xhl3
        Pattern pSaveBank    = Pattern.compile("^(\\s+)ld\\s+(x(?:wa|bc|de|hl)[123]),\\s*xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pRestoreBankAny = Pattern.compile("^\\s+ld\\s+xwa,\\s*(x(?:wa|bc|de|hl)[123])\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pOrBankAny   = Pattern.compile("^\\s+or\\s+xwa,\\s*(x(?:wa|bc|de|hl)[123])\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pAnd4    = Pattern.compile("^\\s+and\\s+xwa,\\s*4\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pJrZ     = Pattern.compile("^\\s+jrl?\\s+(Z|NZ),\\s*(\\S+)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pJrUnc   = Pattern.compile("^\\s+jrl?\\s+(\\S+)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pLdA     = Pattern.compile("^\\s+ld\\s+a,\\s*\\(xhl\\+0\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pRestoreXhl = Pattern.compile("^\\s+ld\\s+xwa,\\s*xhl\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pLoadMem = Pattern.compile("^\\s+ld\\s+xwa,\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pOrXhl   = Pattern.compile("^\\s+or\\s+xwa,\\s*xhl\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pOrMem   = Pattern.compile("^\\s+or\\s+xwa,\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pLabel   = Pattern.compile("^[.\\w].*:\\s*(?:;.*)?$");
        Pattern pHazard  = Pattern.compile("^\\s+(?:call|ret|reti|push|pop|swi|djnz)\\b", Pattern.CASE_INSENSITIVE);

        List<String> out = new ArrayList<>(lines);
        outer:
        for (int i = 0; i + 4 < out.size(); i++) {
            String l0 = out.get(i);
            if (l0 == null) continue;
            // Anchor: ld a, (xhl+0)
            if (!pLdA.matcher(l0).matches()) continue;

            // Collect: extz wa, extz xwa, ld xhl xwa, and xwa 4
            int[] ni = new int[4]; String[] nl = new String[4];
            int got = 0;
            for (int j = i+1; j < out.size() && got < 4; j++) {
                String s = out.get(j); if (s == null) continue;
                String t = s.strip();
                if (t.isEmpty() || t.startsWith(";") || pLabel.matcher(t).matches()) continue;
                ni[got] = j; nl[got] = s; got++;
            }
            if (got < 4) continue;
            if (!pExtzWa.matcher(nl[0]).matches())  continue;
            if (!pExtzXwa.matcher(nl[1]).matches()) continue;

            Matcher stackSave = pSaveStack.matcher(nl[2]);
            if (stackSave.matches() && pAnd4.matcher(nl[3]).matches()) {
                int[] positions = new int[12];
                String[] sequence = new String[12];
                int count = 0;
                for (int scan = ni[3] + 1; scan < out.size() && count < sequence.length; scan++) {
                    String candidate = out.get(scan);
                    if (candidate == null || candidate.isBlank() || candidate.strip().startsWith(";")) continue;
                    positions[count] = scan;
                    sequence[count++] = candidate.strip();
                }
                if (count == sequence.length) {
                    Matcher branch = pJrZ.matcher("\t" + sequence[0]);
                    Matcher mergeJump = pJrUnc.matcher("\t" + sequence[3]);
                    String reload = "ld xwa, (xsp+" + stackSave.group(2) + ")";
                    if (branch.matches() && branch.group(1).equalsIgnoreCase("NZ")
                            && mergeJump.matches()
                            && sequence[1].equals(reload) && sequence[5].equals(reload)
                            && pSaveStack.matcher("\t" + sequence[2]).matches()
                            && sequence[4].equals(branch.group(2) + ":")
                            && sequence[6].equals("sla 16, xwa")
                            && sequence[7].equals("add xwa, 0fffd0000h")
                            && sequence[8].equals(sequence[2])
                            && sequence[9].equals(mergeJump.group(1) + ":")
                            && sequence[10].startsWith("ld xwa, ")
                            && sequence[11].startsWith("add xwa, ")) {
                        Pattern targetRef = Pattern.compile("(?<![\\w.])" + Pattern.quote(branch.group(2)) + "(?![\\w.])");
                        int references = 0;
                        for (String candidate : out) {
                            if (candidate == null) continue;
                            Matcher reference = targetRef.matcher(candidate.split(";", 2)[0]);
                            while (reference.find()) references++;
                        }
                        if (references == 2) {
                            out.set(ni[3], stackSave.group(1) + "bit 2, a");
                            out.set(positions[1], null);
                            out.set(positions[5], null);
                        }
                    }
                }
                continue;
            }

            // Determine save type: xhl (B-block) or bank register (A-block)
            Matcher mSaveXhl  = pSaveXhl.matcher(nl[2]);
            Matcher mSaveBank = pSaveBank.matcher(nl[2]);
            boolean isXhlSave  = mSaveXhl.matches();
            boolean isBankSave = !isXhlSave && mSaveBank.matches();
            if (!isXhlSave && !isBankSave) continue;
            String indent   = isXhlSave ? mSaveXhl.group(1) : mSaveBank.group(1);
            String bankReg  = isBankSave ? mSaveBank.group(2).toLowerCase() : null; // e.g. "xde1"
            if (!pAnd4.matcher(nl[3]).matches()) continue;

            // Next non-comment/label must be jr Z or jr NZ
            int jrIdx = -1; Matcher mJrZ = null;
            for (int j = ni[3]+1; j < out.size(); j++) {
                String s = out.get(j); if (s == null) continue;
                String t = s.strip();
                if (t.isEmpty() || t.startsWith(";")) continue;
                Matcher m = pJrZ.matcher(s);
                if (!m.matches()) continue outer;
                jrIdx = j; mJrZ = m; break;
            }
            if (jrIdx < 0) continue;

            String cc       = mJrZ.group(1);   // "Z" or "NZ"
            String brTarget = mJrZ.group(2);   // branch target label

            if (isXhlSave) {
                // ── B-block path: jr Z → no-flip label, sacc on stack ──
                if (!cc.equalsIgnoreCase("Z")) continue;
                String nfLabel = brTarget;

                int restoreIdx  = -1;
                int nfLabelIdx  = -1;
                int loadSaccIdx = -1; String loadSaccSlot = null;
                int orXhlIdx    = -1;

                for (int j = jrIdx+1; j < out.size() && j < jrIdx+60; j++) {
                    String s = out.get(j); if (s == null) continue;
                    String t = s.strip();
                    if (t.isEmpty() || t.startsWith(";")) continue;
                    if (pHazard.matcher(s).find()) continue outer;
                    if (pLabel.matcher(t).matches()) {
                        String lbl = t.replaceFirst(":.*", "").strip();
                        if (lbl.equals(nfLabel)) nfLabelIdx = j;
                        continue;
                    }
                    if (nfLabelIdx < 0) {
                        if (restoreIdx < 0 && pRestoreXhl.matcher(s).matches()) restoreIdx = j;
                    } else {
                        if (loadSaccIdx < 0) {
                            Matcher mLd = pLoadMem.matcher(s);
                            if (mLd.matches()) { loadSaccIdx = j; loadSaccSlot = mLd.group(1); continue; }
                            continue outer;
                        } else if (orXhlIdx < 0) {
                            if (pOrXhl.matcher(s).matches()) { orXhlIdx = j; }
                            else continue outer;
                        } else { break; }
                    }
                }
                if (restoreIdx < 0 || nfLabelIdx < 0 || loadSaccIdx < 0 || orXhlIdx < 0) continue;

                // Confirm flip-path or-mem uses same slot as loadSacc
                int flipOrIdx = -1;
                for (int j = restoreIdx+1; j < nfLabelIdx; j++) {
                    String s = out.get(j); if (s == null) continue;
                    String t = s.strip();
                    if (t.isEmpty() || t.startsWith(";") || pLabel.matcher(t).matches()) continue;
                    Matcher mOr = pOrMem.matcher(s);
                    if (mOr.matches()) {
                        if (!mOr.group(1).equals(loadSaccSlot)) continue outer;
                        flipOrIdx = j; break;
                    }
                }
                if (flipOrIdx < 0) continue;

                out.set(ni[2], null);                                              // delete ld xhl,xwa
                out.set(ni[3], indent + "bit 2, a");                              // and xwa,4 → bit 2,a
                out.set(restoreIdx, null);                                         // delete ld xwa,xhl (flip)
                out.set(loadSaccIdx, indent + "or xwa, (xsp+" + loadSaccSlot + ")"); // ld+or → or mem
                out.set(orXhlIdx, null);                                           // delete or xwa,xhl

            } else {
                // ── A-block path: bank register save, Z or NZ form ──
                final String bReg = bankReg;

                if (cc.equalsIgnoreCase("Z")) {
                    // block 99 style: jr Z, <nfLabel>; flip falls through; no-flip at label
                    // no-flip path: ld xwa,<saccBankReg>; or xwa,<bankReg>  →  or xwa,<saccBankReg>
                    String nfLabel = brTarget;

                    int restoreFlipIdx = -1;
                    int nfLabelIdx     = -1;
                    int loadSaccBRIdx  = -1; String saccBReg = null;
                    int orBankIdx      = -1;

                    for (int j = jrIdx+1; j < out.size() && j < jrIdx+80; j++) {
                        String s = out.get(j); if (s == null) continue;
                        String t = s.strip();
                        if (t.isEmpty() || t.startsWith(";")) continue;
                        if (pHazard.matcher(s).find()) continue outer;
                        if (pLabel.matcher(t).matches()) {
                            String lbl = t.replaceFirst(":.*", "").strip();
                            if (lbl.equals(nfLabel)) nfLabelIdx = j;
                            continue;
                        }
                        if (nfLabelIdx < 0) {
                            // flip path (fall-through): find ld xwa, <bankReg>
                            if (restoreFlipIdx < 0) {
                                Matcher mR = pRestoreBankAny.matcher(s);
                                if (mR.matches() && mR.group(1).equalsIgnoreCase(bReg)) {
                                    restoreFlipIdx = j;
                                }
                            }
                        } else {
                            // no-flip path: ld xwa,<saccBankReg> then or xwa,<bankReg>
                            if (loadSaccBRIdx < 0) {
                                Matcher mR = pRestoreBankAny.matcher(s);
                                if (mR.matches() && !mR.group(1).equalsIgnoreCase(bReg)) {
                                    loadSaccBRIdx = j; saccBReg = mR.group(1).toLowerCase();
                                    continue;
                                }
                                continue outer; // first stmt in no-flip must be ld xwa,<saccReg>
                            } else if (orBankIdx < 0) {
                                Matcher mO = pOrBankAny.matcher(s);
                                if (mO.matches() && mO.group(1).equalsIgnoreCase(bReg)) {
                                    orBankIdx = j;
                                } else continue outer;
                            } else { break; }
                        }
                    }
                    if (restoreFlipIdx < 0 || nfLabelIdx < 0 || loadSaccBRIdx < 0 || orBankIdx < 0) continue;

                    // Confirm flip-path also has or xwa,<saccBankReg>
                    boolean saccOrFoundInFlip = false;
                    for (int j = restoreFlipIdx+1; j < nfLabelIdx; j++) {
                        String s = out.get(j); if (s == null) continue;
                        String t = s.strip();
                        if (t.isEmpty() || t.startsWith(";") || pLabel.matcher(t).matches()) continue;
                        Matcher mO = pOrBankAny.matcher(s);
                        if (mO.matches() && mO.group(1).equalsIgnoreCase(saccBReg)) {
                            saccOrFoundInFlip = true; break;
                        }
                    }
                    if (!saccOrFoundInFlip) continue;

                    out.set(ni[2], null);                                          // delete ld bankReg,xwa
                    out.set(ni[3], indent + "bit 2, a");                           // and xwa,4 → bit 2,a
                    out.set(restoreFlipIdx, null);                                 // delete ld xwa,bankReg (flip)
                    // no-flip: ld xwa,saccBReg + or xwa,bankReg → or xwa,saccBReg
                    out.set(loadSaccBRIdx, indent + "or xwa, " + saccBReg);
                    out.set(orBankIdx, null);                                      // delete or xwa,bankReg

                } else {
                    // NZ form: jr NZ, <flipLabel>; no-flip falls through; flip at label
                    // block 77 style: no sacc merge; both paths just store color to phi slot
                    String flipLabel = brTarget;

                    // Find all ld xwa,<bankReg> in no-flip (fall-through) and flip (at label)
                    // No-flip: scan from jr to the next unconditional-jr or flipLabel definition
                    // Flip: scan from flipLabel onwards

                    int restoreNFIdx   = -1;
                    int flipLabelIdx   = -1;
                    int restoreFlipIdx = -1;

                    for (int j = jrIdx+1; j < out.size() && j < jrIdx+80; j++) {
                        String s = out.get(j); if (s == null) continue;
                        String t = s.strip();
                        if (t.isEmpty() || t.startsWith(";")) continue;
                        if (pHazard.matcher(s).find()) continue outer;
                        if (pLabel.matcher(t).matches()) {
                            String lbl = t.replaceFirst(":.*", "").strip();
                            if (lbl.equals(flipLabel)) flipLabelIdx = j;
                            continue;
                        }
                        if (flipLabelIdx < 0) {
                            // no-flip fall-through: find first ld xwa,<bankReg>
                            if (restoreNFIdx < 0) {
                                Matcher mR = pRestoreBankAny.matcher(s);
                                if (mR.matches() && mR.group(1).equalsIgnoreCase(bReg)) restoreNFIdx = j;
                            }
                        } else {
                            // flip path: find first ld xwa,<bankReg>
                            if (restoreFlipIdx < 0) {
                                Matcher mR = pRestoreBankAny.matcher(s);
                                if (mR.matches() && mR.group(1).equalsIgnoreCase(bReg)) restoreFlipIdx = j;
                                else if (restoreFlipIdx < 0 && !pLabel.matcher(t).matches()) {
                                    // first non-label in flip path must be the restore, or we skip
                                    // (don't bail — just scan on, it might appear shortly)
                                }
                            } else {
                                break;
                            }
                        }
                    }
                    if (restoreNFIdx < 0 || flipLabelIdx < 0 || restoreFlipIdx < 0) continue;

                    out.set(ni[2], null);                                          // delete ld bankReg,xwa
                    out.set(ni[3], indent + "bit 2, a");                           // and xwa,4 → bit 2,a
                    out.set(restoreNFIdx, null);                                   // delete ld xwa,bankReg (no-flip)
                    out.set(restoreFlipIdx, null);                                 // delete ld xwa,bankReg (flip)
                }
            }
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Pass: foldIncrCounterPhiRoundtrip
    //
    // Eliminates temp-slot round-trips for loop counter increment+phi patterns.
    //
    // Sub-case A: incremented value stays in register through compare+branch
    //   ld xwa, <src>
    //   inc 1, xwa
    //   ld (xsp+M), xwa      ; temp store  ← DELETE
    //   cp xwa, K            ; compare (doesn't clobber xwa)
    //   jr Z/NZ/C/NC, label
    //   ; fall-through phi:
    //   ld xwa, (xsp+M)      ; ← DELETE (xwa already = incremented value)
    //   ld <dst>, xwa        ; phi copy to destination
    //
    // Sub-case B: compare uses old value (reload before compare)
    //   ld wa, (xsp+N)
    //   inc 1, wa
    //   ld (xsp+M), wa       ; temp store  ← DELETE
    //   ld wa, (xsp+N)       ; reload old  ← DELETE
    //   cp wa, K             ; compare old value (→ change K to K+1)
    //   jr NC/C, label
    //   ; phi:
    //   ld wa, (xsp+M)       ; ← DELETE
    //   ld (xsp+N), wa       ; write back new counter
    // =========================================================================
    static List<String> foldIncrCounterPhiRoundtrip(List<String> lines) {
        // Broad register: wa/bc/de/hl with optional x prefix + bank suffix, plus index regs
        String BREG = "x?(?:wa|bc|de|hl)[123]?|wa|bc|de|hl|x(?:ix|iy|iz)";
        Pattern pLdReg   = Pattern.compile("^(\\s+)ld\\s+(" + BREG + "),\\s*(.+?)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pLdAnySrc= Pattern.compile("^\\s+ld\\s+(?:" + BREG + "),\\s*(\\S+.*)$", Pattern.CASE_INSENSITIVE);
        Pattern pInc1    = Pattern.compile("^\\s+inc\\s+1,\\s*(" + BREG + ")\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pLdMem   = Pattern.compile("^\\s+ld\\s+(?:" + BREG + "),\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pStoreMem= Pattern.compile("^\\s+ld\\s+\\(xsp\\+(\\d+)\\),\\s*(" + BREG + ")\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pCp      = Pattern.compile("^(\\s+)cp\\s+(" + BREG + "),\\s*([0-9a-fA-F]+h?)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pJr      = Pattern.compile("^\\s+jrl?\\s+(?:Z|NZ|C|NC|V|NV|M|P),\\s*(\\S+)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pLabel   = Pattern.compile("^[.\\w].*:\\s*(?:;.*)?$");
        Pattern pHazard  = Pattern.compile("^\\s+(?:call|ret|reti|push|pop|swi|djnz)\\b", Pattern.CASE_INSENSITIVE);
        Pattern pJrUnc   = Pattern.compile("^\\s+jrl?\\s+\\S", Pattern.CASE_INSENSITIVE);

        List<String> out = new ArrayList<>(lines);

        outer:
        for (int i = 0; i + 4 < out.size(); i++) {
            String l0 = out.get(i);
            if (l0 == null) continue;

            // Line 0: ld <reg>, <src>
            Matcher mLd0 = pLdReg.matcher(l0);
            if (!mLd0.matches()) continue;
            String indent = mLd0.group(1);
            String reg    = mLd0.group(2).toLowerCase();

            // Next non-blank: inc 1, <reg>
            int incIdx = -1;
            for (int j = i+1; j < out.size() && j < i+4; j++) {
                String s = out.get(j); if (s == null) continue;
                String t = s.strip(); if (t.isEmpty() || t.startsWith(";")) continue;
                Matcher m = pInc1.matcher(s);
                if (!m.matches() || !m.group(1).equalsIgnoreCase(reg)) continue outer;
                incIdx = j; break;
            }
            if (incIdx < 0) continue;

            // Next: ld (xsp+M), <reg>  (temp store)
            int tempStoreIdx = -1; String tempSlot = null;
            for (int j = incIdx+1; j < out.size() && j < incIdx+4; j++) {
                String s = out.get(j); if (s == null) continue;
                String t = s.strip(); if (t.isEmpty() || t.startsWith(";")) continue;
                Matcher m = pStoreMem.matcher(s);
                if (!m.matches() || !m.group(2).equalsIgnoreCase(reg)) continue outer;
                tempStoreIdx = j; tempSlot = m.group(1); break;
            }
            if (tempStoreIdx < 0) continue;

            // Next line determines sub-case
            int nextIdx = -1; String nextLine = null;
            for (int j = tempStoreIdx+1; j < out.size() && j < tempStoreIdx+4; j++) {
                String s = out.get(j); if (s == null) continue;
                String t = s.strip(); if (t.isEmpty() || t.startsWith(";")) continue;
                nextIdx = j; nextLine = s; break;
            }
            if (nextIdx < 0) continue;

            // Sub-case B: ld <reg>, (xsp+N) reload (same slot as load at i)
            Matcher mReload = pLdMem.matcher(nextLine);
            // Sub-case A: cp <reg>, K (compare uses incremented value directly)
            Matcher mCpA = pCp.matcher(nextLine);

            if (mReload.matches()) {
                // Sub-case B: reload old value before compare
                // Line at i must be ld <16-bit-reg>, (xsp+N)
                Matcher mLd0b = pStoreMem.matcher(""); // just checking format
                // Re-check that the original load was from a stack slot
                Matcher mSrc = Pattern.compile("^\\s+ld\\s+(wa|bc|de|hl|x\\w+),\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE).matcher(l0);
                if (!mSrc.matches()) continue;
                String origSlot = mSrc.group(2);
                // Confirm reload is from same slot
                if (!mReload.group(1).equals(origSlot)) continue;
                String reloadReg = mReload.group(0).replaceAll(".*ld\\s+(\\S+),.*", "$1").toLowerCase().trim();
                // Actually, re-extract reload reg from original pattern
                Matcher mRR = Pattern.compile("^\\s+ld\\s+(" + BREG + "),\\s*\\(xsp\\+" + origSlot + "\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE).matcher(nextLine);
                if (!mRR.matches()) continue;
                String reloadedReg = mRR.group(1).toLowerCase();
                if (!reloadedReg.equalsIgnoreCase(reg)) continue;

                // Next: cp <reg>, K
                int cpIdx = -1; Matcher mCpB = null; String cpLine = null;
                for (int j = nextIdx+1; j < out.size() && j < nextIdx+4; j++) {
                    String s = out.get(j); if (s == null) continue;
                    String t = s.strip(); if (t.isEmpty() || t.startsWith(";")) continue;
                    mCpB = pCp.matcher(s);
                    if (!mCpB.matches() || !mCpB.group(2).equalsIgnoreCase(reg)) continue outer;
                    cpIdx = j; cpLine = s; break;
                }
                if (cpIdx < 0) continue;

                // Next: jr NC/C (some condition)
                int jrIdx = -1; Matcher mJrB = null;
                for (int j = cpIdx+1; j < out.size() && j < cpIdx+4; j++) {
                    String s = out.get(j); if (s == null) continue;
                    String t = s.strip(); if (t.isEmpty() || t.startsWith(";")) continue;
                    mJrB = pJr.matcher(s);
                    if (!mJrB.matches()) continue outer;
                    jrIdx = j; break;
                }
                if (jrIdx < 0) continue;

                // Phi region: scan for ld <reg>, (xsp+M) then ld (xsp+origSlot), <reg>
                int phiLoadIdx = -1, phiStoreIdx = -1;
                // Phi region scan: find ld <reg>,(xsp+M) and ld (xsp+origSlot),<reg>
                // These may not be adjacent — other phi copies can appear between them.
                // Safety: no instruction between entry and phiLoadIdx must clobber <reg>.
                Pattern pPhiLd  = Pattern.compile("^\\s+ld\\s+(" + BREG + "),\\s*\\(xsp\\+" + tempSlot + "\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
                Pattern pPhiSt  = Pattern.compile("^\\s+ld\\s+\\(xsp\\+" + origSlot + "\\),\\s*(" + BREG + ")\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
                // Clobber check: for 16-bit reg like "wa", also watch for writes to "xwa"
                // (since ld xwa,... overwrites all 32 bits including wa)
                String clobberPat = reg.startsWith("x") ? reg : "x?" + reg;
                Pattern pWritesReg = Pattern.compile("^\\s+(?:ld|add|sub|adc|sbc|and|or|xor|inc|dec|sla|srl|sra|sll|extz|exts|neg)\\s+(" + clobberPat + ")(?:[, \\t]|$)", Pattern.CASE_INSENSITIVE);
                for (int j = jrIdx+1; j < out.size() && j < jrIdx+30; j++) {
                    String s = out.get(j); if (s == null) continue;
                    String t = s.strip();
                    if (t.isEmpty() || t.startsWith(";")) continue;
                    if (pLabel.matcher(t).matches()) continue;
                    if (pHazard.matcher(s).find()) continue outer;
                    if (pJrUnc.matcher(s).find()) { break; }
                    if (phiLoadIdx < 0) {
                        Matcher m = pPhiLd.matcher(s);
                        if (m.matches() && m.group(1).equalsIgnoreCase(reg)) { phiLoadIdx = j; continue; }
                        // Check this instruction doesn't clobber <reg> before we find the phi load
                        if (pWritesReg.matcher(s).find()) continue outer; // <reg> overwritten before phi load
                    } else if (phiStoreIdx < 0) {
                        Matcher m = pPhiSt.matcher(s);
                        if (m.matches() && m.group(1).equalsIgnoreCase(reg)) { phiStoreIdx = j; break; }
                        // Check this instruction doesn't clobber <reg> between load and store
                        if (pWritesReg.matcher(s).find()) continue outer;
                    }
                }
                if (phiLoadIdx < 0 || phiStoreIdx < 0) continue;

                // Parse old comparison constant K and compute K+1
                String kStr = mCpB.group(3);
                long kVal;
                try {
                    if (kStr.endsWith("h") || kStr.endsWith("H")) kVal = Long.parseLong(kStr.substring(0, kStr.length()-1), 16);
                    else kVal = Long.parseLong(kStr);
                } catch (NumberFormatException e) { continue; }
                long newK = kVal + 1;
                String newKStr = Long.toHexString(newK) + "h";
                String newCpLine = indent + "cp " + reg + ", " + newKStr;

                // Apply: delete tempStore, delete reload, change cp constant, delete phiLoad
                out.set(tempStoreIdx, null);
                out.set(nextIdx, null);
                out.set(cpIdx, newCpLine);
                out.set(phiLoadIdx, null);

            } else if (mCpA.matches() && mCpA.group(2).equalsIgnoreCase(reg)) {
                // Sub-case A: compare uses incremented value directly
                // Next: jr <cc>, label
                int jrIdx = -1;
                for (int j = nextIdx+1; j < out.size() && j < nextIdx+4; j++) {
                    String s = out.get(j); if (s == null) continue;
                    String t = s.strip(); if (t.isEmpty() || t.startsWith(";")) continue;
                    if (!pJr.matcher(s).matches()) continue outer;
                    jrIdx = j; break;
                }
                if (jrIdx < 0) continue;

                // Phi region: scan for ld <reg>, (xsp+M) then ld <dst>, <reg>
                int phiLoadIdx = -1, phiCopyIdx = -1;
                for (int j = jrIdx+1; j < out.size() && j < jrIdx+20; j++) {
                    String s = out.get(j); if (s == null) continue;
                    String t = s.strip();
                    if (t.isEmpty() || t.startsWith(";")) continue;
                    if (pLabel.matcher(t).matches()) { if (phiLoadIdx >= 0) continue; continue; }
                    if (pHazard.matcher(s).find()) continue outer;
                    if (pJrUnc.matcher(s).find()) { if (phiLoadIdx < 0) continue outer; break; }
                    if (phiLoadIdx < 0) {
                        Matcher m = Pattern.compile("^\\s+ld\\s+(" + BREG + "),\\s*\\(xsp\\+" + tempSlot + "\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE).matcher(s);
                        if (m.matches() && m.group(1).equalsIgnoreCase(reg)) { phiLoadIdx = j; continue; }
                        continue outer;
                    } else if (phiCopyIdx < 0) {
                        // Any ld <dst>, <reg> — the phi copy to final destination
                        Matcher m = Pattern.compile("^\\s+ld\\s+(" + BREG + "),\\s*(" + BREG + ")\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE).matcher(s);
                        if (m.matches() && m.group(2).equalsIgnoreCase(reg)) { phiCopyIdx = j; break; }
                        continue outer;
                    }
                }
                if (phiLoadIdx < 0 || phiCopyIdx < 0) continue;

                // Apply: delete tempStore, delete phiLoad
                out.set(tempStoreIdx, null);
                out.set(phiLoadIdx, null);
            } else {
                continue;
            }
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Pass: hoistBoundsCheckBeforeAccShift
    //
    // In the mode7 inner loop, each PIXEL_SHIFT emits:
    //   ld (xsp+S2), xwa          ; S2: store new aY  [XWA = new aY]
    //   ld xwa, (xsp+ACC)         ; L3: load acc (clobbers XWA!)
    //   sla 2, xwa
    //   ld (xsp+SACC), xwa        ; S3: store shifted acc
    //   ld xwa, (xsp+S2)          ; L4: REDUNDANT reload of new aY
    //   or xwa, (xsp+AX)          ; M-OR: bounds check (new aY | new aX)
    //   cp xwa, 020000h
    //   jr C, IB_LABEL
    //   ; OOB path: ld xwa,(xsp+SACC); or xwa,3; ...; jr .NEXT
    //   IB_LABEL: ; in-bounds track lookup
    //
    // The acc-shift (L3+sla2+S3) runs before the bounds check only because of
    // code ordering, but it is not needed until after the branch. Moving the
    // bounds check up (right after S2, where XWA = new aY) eliminates L4 and
    // moves the acc-shift into both paths. On the hot in-bounds path the
    // `ld xwa,(xsp+SACC)` at the start of the OOB path is also eliminated
    // (XWA already holds shifted acc from the newly inserted acc-shift).
    //
    // Savings: ~8 cycles on in-bounds path, ~16 cycles on OOB path per iteration.
    // =========================================================================
    static List<String> hoistBoundsCheckBeforeAccShift(List<String> lines) {
        Pattern pStoreXwa = Pattern.compile(
            "^(\\s+)ld\\s+\\(xsp\\+(\\d+)\\),\\s*xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pLoadXwa = Pattern.compile(
            "^\\s+ld\\s+xwa,\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pSla2 = Pattern.compile(
            "^\\s+sla\\s+2,\\s*xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pOrMem = Pattern.compile(
            "^\\s+or\\s+xwa,\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pCp020000 = Pattern.compile(
            "^\\s+cp\\s+xwa,\\s*020000h\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pJrC = Pattern.compile(
            "^\\s+jrl?\\s+C,\\s*(\\S+)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pJrUncond = Pattern.compile(
            "^\\s+jrl?\\s+(\\S+)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile(
            "^(\\S[^:]*):.*$");

        List<String> out = new ArrayList<>(lines);
        int i = 0;
        while (i < out.size()) {
            String l = out.get(i);
            if (l == null) { i++; continue; }

            // Match S2: ld (xsp+S2), xwa
            Matcher mS2 = pStoreXwa.matcher(l);
            if (!mS2.matches()) { i++; continue; }
            String indent = mS2.group(1);
            String slotS2 = mS2.group(2);

            // Need at least 8 more lines
            if (i + 7 >= out.size()) { i++; continue; }

            // L3: ld xwa, (xsp+ACC)
            String l1 = out.get(i+1);
            if (l1 == null) { i++; continue; }
            Matcher mL3 = pLoadXwa.matcher(l1);
            if (!mL3.matches()) { i++; continue; }
            String slotAcc = mL3.group(1);

            // sla 2, xwa
            String l2 = out.get(i+2);
            if (l2 == null || !pSla2.matcher(l2).matches()) { i++; continue; }

            // S3: ld (xsp+SACC), xwa
            String l3 = out.get(i+3);
            if (l3 == null) { i++; continue; }
            Matcher mS3 = pStoreXwa.matcher(l3);
            if (!mS3.matches()) { i++; continue; }
            String slotSacc = mS3.group(2);

            // L4: ld xwa, (xsp+S2) — redundant reload of S2
            String l4 = out.get(i+4);
            if (l4 == null) { i++; continue; }
            Matcher mL4 = pLoadXwa.matcher(l4);
            if (!mL4.matches() || !mL4.group(1).equals(slotS2)) { i++; continue; }

            // M-OR: or xwa, (xsp+AX)
            String l5 = out.get(i+5);
            if (l5 == null) { i++; continue; }
            Matcher mOr = pOrMem.matcher(l5);
            if (!mOr.matches()) { i++; continue; }
            String slotAx = mOr.group(1);

            // cp xwa, 020000h
            String l6 = out.get(i+6);
            if (l6 == null || !pCp020000.matcher(l6).matches()) { i++; continue; }

            // jr C, IB_LABEL
            String l7 = out.get(i+7);
            if (l7 == null) { i++; continue; }
            Matcher mJrC = pJrC.matcher(l7);
            if (!mJrC.matches()) { i++; continue; }
            String ibLabel = mJrC.group(1).trim();

            // Verify OOB[0] = ld xwa, (xsp+SACC)  (the acc reload we'll remove)
            if (i + 8 >= out.size()) { i++; continue; }
            String oob0 = out.get(i+8);
            if (oob0 == null) { i++; continue; }
            Matcher mOob0 = pLoadXwa.matcher(oob0);
            if (!mOob0.matches() || !mOob0.group(1).equals(slotSacc)) { i++; continue; }

            // Find OOB path terminator: the unconditional jr .NEXT_BLOCK
            // Scan from i+9 for a `jr .label` or `jrl .label`
            int oobJrIdx = -1;
            int ibLabelIdx = -1;
            for (int j = i + 9; j < out.size() && j < i + 20; j++) {
                String s = out.get(j);
                if (s == null) continue;
                String t = s.strip();
                // Look for the unconditional jump ending the OOB path
                Matcher mJr = pJrUncond.matcher(s);
                if (mJr.matches()) {
                    // Make sure it's not a conditional (already excluded by pJrUncond shape)
                    // pJrUncond matches `jrl? LABEL` — could also be `jr C,...` type
                    // We want the bare unconditional `jr .Lbb_update_NNN` or `jrl .Lbb_update_NNN`
                    String lineContent = t.toLowerCase(Locale.ROOT);
                    if (!lineContent.startsWith("jr c,") && !lineContent.startsWith("jr nc,")
                            && !lineContent.startsWith("jr z,") && !lineContent.startsWith("jr nz,")
                            && !lineContent.startsWith("jr ov,") && !lineContent.startsWith("jr nov,")) {
                        oobJrIdx = j;
                        break;
                    }
                }
            }
            if (oobJrIdx < 0) { i++; continue; }

            // Find IB_LABEL: in the lines after oobJrIdx
            for (int j = oobJrIdx + 1; j < out.size() && j < oobJrIdx + 5; j++) {
                String s = out.get(j);
                if (s == null) continue;
                String t = s.strip();
                if (t.isEmpty() || t.startsWith(";")) continue;
                Matcher mLbl = pLabel.matcher(t);
                if (mLbl.matches() && (t.startsWith(ibLabel) || t.startsWith("." + ibLabel)
                        || t.replace(" ", "").startsWith(ibLabel.replace(".", "") + ":"))) {
                    ibLabelIdx = j;
                    break;
                }
                // The label line might have the label with full name
                if (t.startsWith(ibLabel.replace(".", "").isEmpty() ? ibLabel : ibLabel)) {
                    ibLabelIdx = j;
                    break;
                }
            }
            // Simpler label match: look for a line that starts (trimmed) with ibLabel + ":"
            if (ibLabelIdx < 0) {
                for (int j = oobJrIdx + 1; j < out.size() && j < oobJrIdx + 5; j++) {
                    String s = out.get(j);
                    if (s == null) continue;
                    String t = s.trim();
                    if (t.startsWith(ibLabel + ":") || t.equals(ibLabel + ":")) {
                        ibLabelIdx = j;
                        break;
                    }
                }
            }
            if (ibLabelIdx < 0) { i++; continue; }

            // === Apply transformation ===
            // Build acc-shift snippet
            String accShift0 = indent + "ld xwa, (xsp+" + slotAcc + ")";
            String accShift1 = indent + "sla 2, xwa";
            String accShift2 = indent + "ld (xsp+" + slotSacc + "), xwa";

            // 1. Remove L3 (i+1), sla2 (i+2), S3 (i+3), L4 (i+4) by nulling
            out.set(i+1, null); // L3
            out.set(i+2, null); // sla 2
            out.set(i+3, null); // S3
            out.set(i+4, null); // L4

            // 2. Remove OOB[0]: the ld xwa,(xsp+SACC) at i+8
            out.set(i+8, null);

            // 3. Insert acc-shift at OOB path start (after oobJrIdx-1 nulls, before oob[1])
            //    We insert BEFORE oobJrIdx position (i.e., right after oob0 position, which is now null)
            //    The OOB path goes: oob0(null), oob1, oob2, oob3, oobJr
            //    We need to insert after oob0(null) but before oob1.
            //    oob0 is at index i+8 (now null). oob1 is at i+9.
            //    Insert 3 lines before oob1 = insert at i+9.
            out.add(i + 9, accShift2);
            out.add(i + 9, accShift1);
            out.add(i + 9, accShift0);
            // After adding 3 lines, oobJrIdx shifted by 3, ibLabelIdx shifted by 3
            oobJrIdx += 3;
            ibLabelIdx += 3;

            // 4. Insert acc-shift after the IB_LABEL line
            out.add(ibLabelIdx + 1, accShift2);
            out.add(ibLabelIdx + 1, accShift1);
            out.add(ibLabelIdx + 1, accShift0);

            // 5. Remove nulls now (compact the list)
            out.removeIf(Objects::isNull);

            // Restart from i (the S2 store remains at same position, re-check next block)
            // But S2 is now followed by M-OR,cp,jrC — skip past this match
            // Actually we restart from i since we compacted; advance by 1 to not re-match
            i++;
            continue;
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    static List<String> eliminateOverwrittenSpills(List<String> lines) {
        Pattern functionLabel = Pattern.compile("^_[\\w.$]+:$");
        Pattern frame = Pattern.compile("^add\\s+xsp,\\s*-(\\d+)$");
        Pattern stackAccess = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        Pattern stackStore = Pattern.compile("^ld\\s+\\(xsp\\+(\\d+)\\),\\s*(\\w+)$");
        Pattern stackAdjustment = Pattern.compile("^(?:(?:add|sub)\\s+xsp,\\s*-?\\d+|(?:inc|dec)\\s+\\d+,\\s*xsp)$");
        List<String> code = new ArrayList<>(lines.size());
        for (String line : lines) code.add(line.split(";", 2)[0].strip().toLowerCase(Locale.ROOT));
        Set<Integer> removed = new HashSet<>();
        for (int begin = 0; begin < code.size(); begin++) {
            if (!functionLabel.matcher(code.get(begin)).matches()) continue;
            int end = begin + 1;
            while (end < code.size() && !functionLabel.matcher(code.get(end)).matches()) end++;
            int frameSize = 0, frameLine = -1;
            boolean unsafe = false;
            Map<String, Integer> labels = new HashMap<>();
            for (int index = begin; index < end; index++) {
                String instruction = code.get(index);
                if (instruction.endsWith(":")) labels.put(instruction.substring(0, instruction.length() - 1), index);
                Matcher allocation = frame.matcher(instruction);
                if (allocation.matches()) {
                    if (frameLine >= 0) unsafe = true;
                    frameSize = Integer.parseInt(allocation.group(1));
                    frameLine = index;
                }
                if (instruction.matches(".*\\b(?:xsp|sp)\\b.*")) {
                    String withoutAccess = stackAccess.matcher(instruction).replaceAll("");
                    if (instruction.startsWith("lda ")
                            || (withoutAccess.matches(".*\\b(?:xsp|sp)\\b.*")
                                && !stackAdjustment.matcher(instruction).matches())) unsafe = true;
                }
            }
            if (!unsafe && frameLine >= 0) {
                for (int index = frameLine + 1; index < end; index++) {
                    Matcher store = stackStore.matcher(code.get(index));
                    if (!store.matches()) continue;
                    int offset = Integer.parseInt(store.group(1));
                    int bytes = spillRegisterBytes(store.group(2));
                    if (bytes == 0 || offset > frameSize - bytes) continue;
                    if (spillOverwrittenOnAllPaths(code, index + 1, end, offset, bytes,
                            labels, stackAccess, stackStore)) removed.add(index);
                }
            }
            begin = end - 1;
        }
        List<String> result = new ArrayList<>(lines.size() - removed.size());
        for (int index = 0; index < lines.size(); index++)
            if (!removed.contains(index)) result.add(lines.get(index));
        return result;
    }

    private static int spillRegisterBytes(String register) {
        if (register.matches("x(?:wa|bc|de|hl|ix|iy|iz)[123]?")) return 4;
        if (register.matches("(?:wa|bc|de|hl|ix|iy|iz)")) return 2;
        if (register.matches("[wabcdehl]")) return 1;
        return 0;
    }

    private static boolean spillOverwrittenOnAllPaths(List<String> code, int first, int end,
            int offset, int bytes, Map<String, Integer> labels, Pattern stackAccess, Pattern stackStore) {
        record Visit(int index, int pending) {}
        Pattern branch = Pattern.compile("^(?:jr|jrl|jp)\\s+(?:(\\w+),\\s*)?([.\\w$]+)$");
        Pattern ordinary = Pattern.compile("^(?:ld|ldb|ldw|ldl|lda|add|adc|sub|sbc|and|or|xor|cp|inc|dec|extz|exts|sra|srl|sla|sll|rl|rr|rlc|rrc|bit|set|res|neg|cpl|mul|muls|div|divs|nop|ex)\\b.*$");
        ArrayDeque<Visit> work = new ArrayDeque<>();
        Set<Visit> visited = new HashSet<>();
        work.add(new Visit(first, (1 << bytes) - 1));
        while (!work.isEmpty()) {
            Visit visit = work.removeFirst();
            if (!visited.add(visit)) continue;
            if (visited.size() > 100000 || visit.index() >= end) return false;
            String instruction = code.get(visit.index());
            int pending = visit.pending();
            Matcher jump = branch.matcher(instruction);
            if (jump.matches()) {
                Integer target = labels.get(jump.group(2));
                if (target == null) return false;
                work.add(new Visit(target, pending));
                if (jump.group(1) != null) work.add(new Visit(visit.index() + 1, pending));
                continue;
            }
            if (!instruction.isEmpty() && !instruction.endsWith(":")) {
                if (!ordinary.matcher(instruction).matches()
                        || instruction.matches(".*\\b(?:xsp|sp)\\b.*")
                            && !stackAccess.matcher(instruction).find()) return false;
                Matcher store = stackStore.matcher(instruction);
                int width = store.matches() ? spillRegisterBytes(store.group(2)) : 0;
                if (width > 0) {
                    int written = Integer.parseInt(store.group(1));
                    for (int index = 0; index < bytes; index++)
                        if (offset + index >= written && offset + index < written + width)
                            pending &= ~(1 << index);
                    if (pending == 0) continue;
                } else {
                    Matcher access = stackAccess.matcher(instruction);
                    while (access.find()) {
                        int read = Integer.parseInt(access.group(1));
                        for (int index = 0; index < bytes; index++)
                            if ((pending & (1 << index)) != 0
                                    && offset + index >= read && offset + index < read + 4) return false;
                    }
                }
            }
            work.add(new Visit(visit.index() + 1, pending));
        }
        return true;
    }

    // =========================================================================
    // Pass: eliminateDeadPhiOutputStores
    // Within each assembly function, remove stack stores that are written but
    // never read — SSA phi-output slots the transpiler emits alongside the
    // phi-input slot (the only one actually consumed by successor blocks).
    //
    // Safety: a store is only eliminated if no post-prologue push/pop/pushw
    // instruction appears AFTER its line within the function. Any push/pop after
    // a store could shift the SP so that the store's data is subsequently read at
    // a different raw offset; eliminating such a store could corrupt the function.
    // In practice this restricts the pass to the inner-loop body of _update (where
    // all push/pop sequences precede the phi-output dead stores).
    // =========================================================================
    static List<String> eliminateDeadPhiOutputStores(List<String> lines) {
        Pattern pWrite    = Pattern.compile("^\\s+ld\\s+\\(xsp\\+(\\d+)\\)\\s*,\\s*\\w+");
        Pattern pReadAny  = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        Pattern pFuncLabel= Pattern.compile("^\\w+:\\s*$");
        Pattern pPrologue = Pattern.compile("^\\s+add\\s+xsp\\s*,\\s*-\\d+");
        // Any push after a store (SP moves down) could shift subsequent reads to a larger
        // raw offset, making a live store look dead. Pop/popw moves SP up, which would
        // require reads at smaller raw offsets — safe to ignore for our dead-store patterns.
        Pattern pSpMover  = Pattern.compile("^\\s+(push|pushw)");

        // Find function boundaries
        List<int[]> funcRanges = new ArrayList<>();
        int funcStart = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (pFuncLabel.matcher(lines.get(i)).matches()) {
                if (funcStart >= 0) funcRanges.add(new int[]{funcStart, i});
                funcStart = i;
            }
        }
        if (funcStart >= 0) funcRanges.add(new int[]{funcStart, lines.size()});

        Set<Integer> toRemove = new HashSet<>();

        for (int[] range : funcRanges) {
            // Collect all writes (raw slot → line indices) and reads (raw slot set)
            Map<Integer, List<Integer>> writeLines = new HashMap<>();
            Set<Integer> readSlots = new HashSet<>();
            for (int i = range[0]; i < range[1]; i++) {
                String line = lines.get(i);
                Matcher mw = pWrite.matcher(line);
                if (mw.find()) {
                    writeLines.computeIfAbsent(Integer.parseInt(mw.group(1)), k -> new ArrayList<>()).add(i);
                    continue; // a store line is not also a read
                }
                Matcher mr = pReadAny.matcher(line);
                while (mr.find()) readSlots.add(Integer.parseInt(mr.group(1)));
            }

            // Candidate dead slots: written but never read (naive, ignoring SP movement)
            Set<Integer> deadCandidates = new HashSet<>(writeLines.keySet());
            deadCandidates.removeAll(readSlots);
            if (deadCandidates.isEmpty()) continue;

            // Safety: find the earliest prologue line; we only care about post-prologue SP movers
            int prologueLine = range[1]; // default: no prologue found
            for (int i = range[0]; i < range[1]; i++) {
                if (pPrologue.matcher(lines.get(i)).find()) { prologueLine = i; break; }
            }

            // For each candidate dead slot, check if any post-prologue SP-moving instruction
            // appears AFTER the first write of that slot. If yes, conservatively skip it.
            for (int slot : new HashSet<>(deadCandidates)) {
                List<Integer> wlines = writeLines.get(slot);
                int firstWrite = wlines.stream().mapToInt(x -> x).min().getAsInt();
                if (firstWrite <= prologueLine) continue; // pre-prologue write, always safe

                // Check for any SP mover after firstWrite within this function
                boolean hasMoverAfter = false;
                for (int i = firstWrite + 1; i < range[1]; i++) {
                    if (i <= prologueLine) continue; // only post-prologue movers matter
                    if (pSpMover.matcher(lines.get(i)).find()) { hasMoverAfter = true; break; }
                }
                if (hasMoverAfter) deadCandidates.remove(slot);
            }

            // Schedule write lines for dead slots
            for (int slot : deadCandidates) {
                toRemove.addAll(writeLines.get(slot));
            }
        }

        if (toRemove.isEmpty()) return lines;
        List<String> out = new ArrayList<>(lines.size() - toRemove.size());
        for (int i = 0; i < lines.size(); i++) {
            if (!toRemove.contains(i)) out.add(lines.get(i));
        }
        return out;
    }

    // =========================================================================
    // Pass: removeUnusedFrame
    // Remove `add xsp, -N` / `add xsp, N` frame allocations when the body
    // never accesses any (xsp+K) slot. Handles early-return or early-reti paths
    // as long as every exit point that has `add xsp, N` is also removed.
    //
    // Safety: only fires when:
    //   1. Exactly one `add xsp, -N` (the allocation) is present.
    //   2. No `(xsp+` appears anywhere between that line and the end of the function.
    //   3. Every `add xsp, N` (deallocation) that matches the allocation size
    //      is removed together with the allocation.
    //
    // Pattern from SL_SoundInit:
    //   add xsp, -4   ; frame: 4 bytes   ← no (xsp+K) in body
    //   ...
    //   add xsp, 4    ; free frame        ← removed
    //   ret
    // =========================================================================
    static List<String> removeUnusedFrame(List<String> lines) {
        Pattern pLabel    = Pattern.compile("^_[\\w.$]+:\\s*$");
        Pattern pFrameAlloc  = Pattern.compile("^\\s+add\\s+xsp,\\s*(-\\d+)\\s*;\\s*frame:.*$");
        Pattern pFrameFree   = Pattern.compile("^\\s+add\\s+xsp,\\s*(\\d+)\\s*;\\s*free frame\\s*$");
        Pattern pXspAccess   = Pattern.compile("\\bxsp\\b");

        List<String> out = new ArrayList<>(lines.size());
        int i = 0;
        while (i < lines.size()) {
            // Collect a single function body: from label to (but not including) next label.
            String labelLine = lines.get(i);
            if (!pLabel.matcher(labelLine).matches()) { out.add(labelLine); i++; continue; }

            int start = i + 1;
            int end = lines.size();
            for (int k = start; k < lines.size(); k++) {
                if (pLabel.matcher(lines.get(k)).matches()) { end = k; break; }
            }

            // Scan body for a single frame-alloc, and whether any (xsp+ access exists.
            int allocLine = -1;
            int allocSize = 0;
            boolean hasXspAccess = false;
            for (int k = start; k < end; k++) {
                String raw = lines.get(k);
                String t = raw.trim();
                Matcher ma = pFrameAlloc.matcher(raw);
                if (ma.matches()) {
                    if (allocLine != -1) { allocLine = -1; break; } // more than one alloc: bail
                    allocLine = k;
                    allocSize = -Integer.parseInt(ma.group(1)); // -N → N
                }
                if (!ma.matches() && !pFrameFree.matcher(raw).matches()
                        && pXspAccess.matcher(t.split(";", 2)[0]).find()) {
                    hasXspAccess = true;
                    break;
                }
            }

            if (allocLine == -1 || hasXspAccess || allocSize <= 0) {
                // Not applicable — copy verbatim
                for (int k = i; k < end; k++) out.add(lines.get(k));
                i = end; continue;
            }

            // Find all matching dealloc lines
            Set<Integer> dropLines = new LinkedHashSet<>();
            dropLines.add(allocLine);
            for (int k = start; k < end; k++) {
                if (k == allocLine) continue;
                Matcher mf = pFrameFree.matcher(lines.get(k));
                if (mf.matches() && Integer.parseInt(mf.group(1)) == allocSize)
                    dropLines.add(k);
            }

            out.add(labelLine);
            for (int k = start; k < end; k++) {
                if (!dropLines.contains(k)) out.add(lines.get(k));
            }
            i = end;
        }
        return out;
    }

    // =========================================================================
    // Pass: eliminateRedundantRegLoads  (unified CSE for constant register loads)
    //
    // Eliminates any `lda xreg, LABEL`, `ld xreg, LABEL`, or `ld xreg/reg, K`
    // where the register already holds the same value and hasn't been clobbered.
    //
    // Tracked registers: xwa (+ sub-regs wa/w/a), xhl (+ hl/h/l),
    //                    xbc (+ bc/b/c), xde (+ de/d/e), xix (+ix), xiy (+iy).
    //
    // Key stored per register: "lda:<label>", "ld:<label>", or "imm:<reg>:<val>"
    // so that lda vs ld vs numeric immediate don't collide.
    //
    // Clobber rules:
    //   - Any instruction whose first-operand destination is a tracked (sub-)reg
    //   - pop xreg / pop reg
    //   - call  → clobbers all primary regs (library fns like SetSprite don't save xhl)
    //   - ldir/ldirw/ldi/ldib → auto-increments (Rreg+), clobbers that reg
    //   - Any label (function or BB) resets all tracking
    // =========================================================================
    static List<String> eliminateRedundantRegLoads(List<String> lines) {
        return AsmPatterns.eliminateRedundantLoads(lines);
    }

    private static List<String> legacyRedundantRegLoads(List<String> lines) {
        // lda xreg, LABEL
        Pattern pLda    = Pattern.compile("^\\s*lda\\s+(x\\w+),\\s*([_.]\\S+)\\s*$");
        // ld xreg, LABEL  (symbol address; not a numeric)
        Pattern pLdLbl  = Pattern.compile("^\\s*ld\\s+(x\\w+),\\s*([_.]\\S+)\\s*$");
        // ld xreg/reg, K  (numeric immediate, hex or decimal; not memory, not register)
        Pattern pLdImm  = Pattern.compile("^\\s*ld\\s+(x?\\w+),\\s*([0-9][0-9a-fA-FhH]*)\\s*$");
        // Any label: reset all tracking
        Pattern pLabel  = Pattern.compile("^[_.]\\S+:.*");
        // First-operand destination extractor
        Pattern pDst    = Pattern.compile("^\\s*\\w+\\s+(x?\\w+)(?:\\s*,|\\s*$)");
        Pattern pSccDst = Pattern.compile("^scc\\s+[^,]+,\\s*(\\w+)$");

        // Sub-register → 32-bit parent map (conservative: any write to a sub-reg
        // invalidates the parent's known value)
        Map<String, String> subToParent = new java.util.LinkedHashMap<>();
        for (String[] group : new String[][]{
                {"xwa","wa","w","a"}, {"xhl","hl","h","l"},
                {"xbc","bc","b","c"}, {"xde","de","d","e"},
                {"xix","ix"},         {"xiy","iy"}}) {
            String parent = group[0];
            for (String sub : group) subToParent.put(sub, parent);
        }

        Map<String, String> known = new java.util.LinkedHashMap<>();
        List<String> out = new ArrayList<>(lines.size());

        for (String line : lines) {
            String t = line.trim();

            // Reset everything at any label
            if (pLabel.matcher(t).matches()) {
                known.clear(); out.add(line); continue;
            }

            // Blank / comment
            if (t.isEmpty() || t.startsWith(";")) { out.add(line); continue; }

            // --- lda xreg, LABEL ---
            Matcher m = pLda.matcher(t);
            if (m.matches()) {
                String parent = subToParent.get(m.group(1).toLowerCase());
                if (parent != null) {
                    String key = "lda:" + m.group(2);
                    if (key.equals(known.get(parent))) continue;
                    known.put(parent, key);
                }
                out.add(line); continue;
            }

            // --- ld xreg, LABEL ---
            m = pLdLbl.matcher(t);
            if (m.matches()) {
                String parent = subToParent.get(m.group(1).toLowerCase());
                if (parent != null) {
                    String key = "ld:" + m.group(2);
                    if (key.equals(known.get(parent))) continue;
                    known.put(parent, key);
                }
                out.add(line); continue;
            }

            // --- ld xreg/reg, K ---
            m = pLdImm.matcher(t);
            if (m.matches()) {
                String sub    = m.group(1).toLowerCase();
                String parent = subToParent.get(sub);
                if (parent != null) {
                    // Key encodes both the sub-register name and the value so that
                    // `ld wa, 0` and `ld xwa, 0` are treated as distinct loads
                    // (they have different widths; only an exact same-reg match is safe).
                    String key = "imm:" + sub + ":" + m.group(2);
                    if (key.equals(known.get(parent))) continue;
                    known.put(parent, key);
                }
                out.add(line); continue;
            }

            // --- call: invalidate all primary registers ---
            // Transpiler-generated functions push/pop their used regs, but library
            // functions (SetSprite, Print, SL_PlaySFX, etc.) compiled with cc900
            // clobber xhl/xbc/xde without saving — so we cannot assume any primary
            // register survives a call.  Bank-1/2 regs (xwa1…) are not tracked here.
            if (t.startsWith("call ") || t.equals("call")) {
                known.clear(); out.add(line); continue;
            }

            // --- Block-move family: ldi/ldir/ldirw/ldib/ldirb, ldd/lddr/lddrw/lddb/lddrb ---
            // All forms: BC = repeat counter (consumed to 0); pointer regs auto-±1.
            // Pointer regs appear as (Rreg+) or (Rreg-) in the operands.
            if (t.matches("(?i)(?:ldi(?:rw|r|w|rb|b)?|ldd(?:rw|r|w|rb|b)?)\\b.*")) {
                java.util.regex.Matcher mAuto = Pattern.compile("\\(([a-z]+)[+-]\\)").matcher(t);
                while (mAuto.find()) {
                    String p = subToParent.get(mAuto.group(1));
                    if (p != null) known.remove(p);
                }
                known.remove("xbc"); // BC is the repeat counter, consumed to 0
                out.add(line); continue;
            }

            // --- General instruction: invalidate destination register ---
            Matcher sccDst = pSccDst.matcher(t);
            if (sccDst.matches()) {
                String parent = subToParent.get(sccDst.group(1).toLowerCase());
                if (parent != null) known.remove(parent);
            }
            // push/pushw are reads (not writes) — skip pDst for them.
            if (!t.startsWith("push") && !t.startsWith("pushw")) {
                Matcher mDst = pDst.matcher(t);
                if (mDst.find()) {
                    String p = subToParent.get(mDst.group(1).toLowerCase());
                    if (p != null) known.remove(p);
                }
            }
            // pop xreg writes the register (pDst above handles it, but be explicit)
            if (t.startsWith("pop ")) {
                String p = subToParent.get(t.substring(4).trim().toLowerCase());
                if (p != null) known.remove(p);
            }

            out.add(line);
        }
        return out;
    }

    // =========================================================================
    // Pass: narrowIsrPushes
    // In an ISR body, replace `push xwa` / `pop xwa` with `push wa` / `pop wa`
    // when only the lower 16 bits of XWA (wa/a/w) are ever written in the body.
    // Saves 2 bytes per push/pop pair.
    // Similarly xhl→hl, xde→de, xbc→bc (xix/xiy have no narrow form).
    //
    // Detection: a function whose ISR-prologue consists of push xwa/xhl/... and
    // whose epilogue pops them before reti. Only narrows when the upper half of
    // the 32-bit register is demonstrably never written (no ld xwa,... etc.).
    // =========================================================================
    static List<String> narrowIsrPushes(List<String> lines) {
        // Pairs: wide reg → narrow reg (only these four have a 16-bit narrow form)
        Map<String, String> narrow = Map.of("xwa","wa", "xhl","hl", "xde","de", "xbc","bc");
        // Patterns that write the upper 16 bits of a 32-bit reg (force keep wide)
        // ld xwa, ... or any 32-bit op with xwa as dest
        // We use a simple conservative rule: if "xwa" appears as a destination
        // anywhere in the body (excluding push/pop) → upper half may be written.
        Pattern pIsrLabel = Pattern.compile("^_[\\w.$]+:\\s*$");

        List<String> out = new ArrayList<>(lines.size());
        int i = 0;
        while (i < lines.size()) {
            String labelLine = lines.get(i);
            if (!pIsrLabel.matcher(labelLine).matches()) { out.add(labelLine); i++; continue; }

            // Found a function label. Collect lines until next function label.
            int start = i + 1;
            int end = lines.size();
            for (int k = start; k < lines.size(); k++) {
                if (pIsrLabel.matcher(lines.get(k)).matches()) { end = k; break; }
            }

            // Check ISR prologue: leading push xwa [xhl xde xbc xix xiy] (subset)
            List<Integer> pushLines = new ArrayList<>();
            List<String>  pushRegs  = new ArrayList<>();
            int j = start;
            while (j < end) {
                String t = lines.get(j).trim();
                if (t.isEmpty() || t.startsWith(";")) { j++; continue; }
                Matcher m = Pattern.compile("^push\\s+(xwa|xhl|xde|xbc|xix|xiy)$").matcher(t);
                if (m.matches()) { pushLines.add(j); pushRegs.add(m.group(1)); j++; }
                else break;
            }
            // Also check for frame sub (`add xsp, -N`) right after pushes
            if (j < end) {
                String t = lines.get(j).trim();
                if (t.startsWith("add xsp, -")) j++;
            }
            int bodyStart = j;

            // Must have at least one ISR push and at least one reti to qualify
            boolean hasReti = false;
            for (int k = bodyStart; k < end; k++) {
                if (lines.get(k).trim().equals("reti")) { hasReti = true; break; }
            }
            if (pushRegs.isEmpty() || !hasReti) {
                for (int k = i; k < end; k++) out.add(lines.get(k));
                i = end; continue;
            }

            // For each pushed wide reg, check if body ever writes its upper 16 bits
            // Conservative: any "ld xwa,..." OR any op with "xwa" as first operand
            // (other than push/pop) is considered a wide write.
            Set<String> keepWide = new HashSet<>();
            for (String reg : pushRegs) {
                if (!narrow.containsKey(reg)) { keepWide.add(reg); continue; }
                String wideReg = reg;          // e.g. "xwa"
                boolean wideWrite = false;
                for (int k = bodyStart; k < end && !wideWrite; k++) {
                    String t = lines.get(k).trim().toLowerCase();
                    if (t.startsWith("push ") || t.startsWith("pop ")) continue;
                    // Does this instruction write the wide (32-bit) form?
                    // Pattern: `ld xwa, ...` or any ALU where xwa is the dest (first op)
                    if (t.matches(".*\\b" + wideReg + "\\s*,.*") &&
                        !t.startsWith("cp ") && !t.startsWith("or ") &&
                        !t.startsWith("and ") && !t.startsWith("xor ") &&
                        !t.startsWith("add " + wideReg.replace("x","x?")) ) {
                        // It's a write to the wide reg
                        // Exception: `ld xwa, (xsp+N)` and arithmetic targeting xwa
                        // are definitely wide writes
                        wideWrite = true;
                    }
                    // Also: explicit ld xwa/xhl/xde/xbc from anywhere
                    if (t.startsWith("ld " + wideReg + ",")) wideWrite = true;
                    // add/sub/and/or/xor/sla/srl/etc. targeting xwa
                    if (t.matches("(add|sub|and|or|xor|sla|srl|sra|mul|muls|exts|extz)\\s+" + wideReg + "\\s*,.*"))
                        wideWrite = true;
                }
                if (wideWrite) keepWide.add(reg);
            }

            // Now rewrite: replace push/pop of narrowable regs
            // Build set of line indices to rewrite (push lines already known; find pop lines)
            Map<String, Integer> pushLineMap = new HashMap<>();
            for (int k = 0; k < pushLines.size(); k++) pushLineMap.put(pushRegs.get(k), pushLines.get(k));
            Map<String, List<Integer>> popLinesMap = new HashMap<>();
            for (String reg : pushRegs) popLinesMap.put(reg, new ArrayList<>());
            for (int k = bodyStart; k < end; k++) {
                String t = lines.get(k).trim();
                for (String reg : pushRegs) {
                    if (t.equals("pop " + reg)) popLinesMap.get(reg).add(k);
                }
            }

            // Copy all lines in this function, substituting where needed
            out.add(labelLine);
            for (int k = start; k < end; k++) {
                String line = lines.get(k);
                String t    = line.trim();
                boolean replaced = false;
                for (String reg : pushRegs) {
                    if (keepWide.contains(reg)) continue;
                    String nreg = narrow.get(reg);
                    if (t.equals("push " + reg) && pushLineMap.containsKey(reg) && pushLineMap.get(reg) == k) {
                        out.add("\tpush " + nreg); replaced = true; break;
                    }
                    if (t.equals("pop " + reg) && popLinesMap.get(reg).contains(k)) {
                        out.add("\tpop " + nreg); replaced = true; break;
                    }
                }
                if (!replaced) out.add(line);
            }
            i = end;
        }
        return out;
    }

    // =========================================================================
    // Pass: foldXhlAccumulatorRoundtrip
    // Folds:  ld xhl, xwa          into:  add xwa, <mem>
    //         add xhl, <mem>
    //         ld xwa, xhl
    // XHL is loaded from XWA (clobbering its prior value), used as scratch for
    // one ALU mem-operand op, then written back into XWA — the round-trip is
    // unnecessary when the op supports XWA as destination directly.
    // Handles add/sub/adc/sbc/and/or/xor with any memory source operand.
    // =========================================================================
    static List<String> forwardPhiAccumulators(List<String> lines) {
        List<String> result = lines;
        while (true) {
            List<String> next = forwardPhiAccumulator(result);
            if (next == result) return result;
            result = next;
        }
    }

    static List<String> forwardPhiAccumulator(List<String> lines) {
        List<String> code = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            String instruction = lines.get(index).split(";", 2)[0].strip();
            if (instruction.isEmpty()) continue;
            code.add(instruction);
            positions.add(index);
        }
        Pattern function = Pattern.compile("^_[\\w.$]+:$");
        Pattern load = Pattern.compile("^ld xwa, \\(xsp\\+(\\d+)\\)$");
        Pattern access = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        Pattern scratch = Pattern.compile("(?<![\\w])(?:xhl|hl|h|l)(?![\\w])");
        Pattern register = Pattern.compile("x(?:wa|bc|de|hl|ix|iy|iz)[12]?");
        for (int join = 0; join + 1 < code.size(); join++) {
            if (!code.get(join).matches("^\\.[\\w.$]+:$")) continue;
            boolean safe = true;
            int reloadAt = join + 1;
            while (reloadAt + 2 < code.size()
                    && code.get(reloadAt).matches("ld xwa, x(?:wa|bc|de|hl|ix|iy|iz)[12]?")
                    && code.get(reloadAt + 1).matches("add xwa, x(?:wa|bc|de|hl|ix|iy|iz)[12]?")
                    && code.get(reloadAt + 2).matches("ld (?:x(?:wa|bc|de|hl|ix|iy|iz)[12]?|\\(xsp\\+\\d+\\)), xwa")) reloadAt += 3;
            if (reloadAt >= code.size()) continue;
            for (int step = 1; join + step < reloadAt; step++) {
                String instruction = code.get(join + step);
                String expected = switch ((step - 1) % 3) {
                    case 0 -> "ld xwa, ";
                    case 1 -> "add xwa, ";
                    default -> "";
                };
                if (step % 3 == 0) {
                    if (!instruction.matches("ld (?:x(?:wa|bc|de|hl|ix|iy|iz)[12]?|\\(xsp\\+\\d+\\)), xwa")) safe = false;
                } else if (!instruction.startsWith(expected)
                        || !register.matcher(instruction.substring(expected.length())).matches()) safe = false;
                if (scratch.matcher(instruction).find()) safe = false;
            }
            Matcher reload = load.matcher(code.get(reloadAt));
            if (!safe || !reload.matches()) continue;
            int offset = Integer.parseInt(reload.group(1));
            int begin = join;
            while (begin >= 0 && !function.matcher(code.get(begin)).matches()) begin--;
            if (begin < 0) continue;
            int end = join + 1;
            while (end < code.size() && !function.matcher(code.get(end)).matches()) end++;
            String target = code.get(join).substring(0, code.get(join).length() - 1);
            String store = "ld (xsp+" + offset + "), xwa";
            List<Integer> stores = new ArrayList<>();
            Set<Integer> predecessors = new HashSet<>();
            Map<String, Integer> labels = new HashMap<>();
            Set<Integer> balancedStackOperations = new HashSet<>();
            List<String> division = List.of("push xde", "push xwa", "push xhl", "call _C9H_divls",
                    "inc 8, xsp", "ld xwa, xhl", "pop xde");
            for (int index = begin; index + division.size() <= end; index++) {
                if (code.subList(index, index + division.size()).equals(division)) {
                    for (int step : List.of(0, 1, 2, 4, 6)) balancedStackOperations.add(index + step);
                }
            }
            int frameSize = 0;
            int frameStart = -1;
            int frameEnd = -1;
            for (int index = begin; index < end && safe; index++) {
                String instruction = code.get(index);
                if (instruction.endsWith(":")) labels.put(instruction.substring(0, instruction.length() - 1), index);
                if (instruction.matches("add xsp, -\\d+")) {
                    if (frameStart >= 0) safe = false;
                    frameSize = Integer.parseInt(instruction.substring(10));
                    frameStart = index;
                } else if (instruction.equals("add xsp, " + frameSize) && frameStart >= 0 && frameEnd < 0) {
                    frameEnd = index;
                } else if (instruction.matches("(?:pushw?|pop)\\s+.*") && frameStart >= 0 && frameEnd < 0
                    && !balancedStackOperations.contains(index)) {
                    safe = false;
                }
                String withoutAccess = access.matcher(instruction).replaceAll("");
                if (instruction.startsWith("lda ") && access.matcher(instruction).find()
                        || withoutAccess.matches(".*\\b(?:xsp|sp)\\b.*")
                            && !(index == frameStart || index == frameEnd
                                || balancedStackOperations.contains(index))) safe = false;
                Matcher stack = access.matcher(instruction);
                while (stack.find()) {
                    int other = Integer.parseInt(stack.group(1));
                    if (other < offset + 4 && other + 4 > offset) {
                        if (instruction.equals(store)) stores.add(index);
                        else if (index != reloadAt) safe = false;
                    }
                }
                if (instruction.contains(target) && index != join) {
                    if (!(instruction.equals("jr " + target) || instruction.equals("jrl " + target))
                            || index == begin || !code.get(index - 1).equals(store)) safe = false;
                    else predecessors.add(index - 1);
                }
                if (instruction.matches("(?:jp|jr|jrl|djnz)\\s+.*")
                        && !instruction.matches("(?:jr|jrl)\\s+(?:\\w+,\\s*)?\\.[\\w.$]+")) safe = false;
            }
            if (!safe || offset > frameSize - 4 || frameEnd <= reloadAt || stores.isEmpty()
                    || join == 0 || !code.get(join - 1).equals(store)) continue;
            predecessors.add(join - 1);
            if (!predecessors.equals(new HashSet<>(stores))) continue;
            for (int index : stores) {
                if (index <= frameStart || index >= frameEnd) safe = false;
                if (index + 1 != join && !(code.get(index + 1).equals("jr " + target)
                        || code.get(index + 1).equals("jrl " + target))) safe = false;
            }
            if (!safe || !scratchDeadOnAllPaths(code, reloadAt + 1, end, labels, scratch)) continue;
            List<String> result = new ArrayList<>(lines);
            for (int index : stores) result.set(positions.get(index), "\tld xhl, xwa");
            result.set(positions.get(reloadAt), "\tld xwa, xhl");
            return result;
        }
        return lines;
    }

    static List<String> forwardShiftedAccumulators(List<String> lines) {
        List<String> result = lines;
        while (true) {
            List<String> next = forwardShiftedAccumulator(result);
            if (next == result) return result;
            result = next;
        }
    }

    static List<String> forwardShiftedAccumulator(List<String> lines) {
        List<String> code = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            String instruction = lines.get(index).split(";", 2)[0].strip();
            if (instruction.startsWith("jrl ")) instruction = "jr " + instruction.substring(4);
            if (instruction.isEmpty()) continue;
            code.add(instruction);
            positions.add(index);
        }
        Pattern store = Pattern.compile("ld (\\(xsp\\+(\\d+)\\)), xwa");
        Pattern function = Pattern.compile("^_[\\w.$]+:$");
        Pattern scratch = Pattern.compile("(?<![\\w])(?:xbc2|[qr]?bc2|[qr]?[bc]2)(?![\\w])");
        for (int first = 1; first + 40 < code.size(); first++) {
            Matcher spill = store.matcher(code.get(first));
            if (!spill.matches() || !code.get(first - 1).equals("sla 2, xwa")) continue;
            String slot = spill.group(1);
            String inside = code.get(first + 9);
            String plain = code.get(first + 28);
            String join = code.get(first + 31);
            if (!inside.matches("\\.[\\w.$]+:") || !plain.matches("\\.[\\w.$]+:")
                    || !join.matches("\\.[\\w.$]+:") || inside.equals(plain)
                    || inside.equals(join) || plain.equals(join)) continue;
            List<String> expected = List.of(
                "ld " + slot + ", xwa", "ld xwa, xde1", "or xwa, xde2", "cp xwa, 020000h",
                "jr C, " + inside.substring(0, inside.length() - 1), "ld xwa, " + slot, "or xwa, 3",
                "ld xhl, xwa", "jr " + join.substring(0, join.length() - 1), inside,
                "ld xwa, xde2", "srl 8, xwa", "ld xhl, xbc", "add xhl, xwa", "ld xwa, xde1",
                "sla 1, xwa", "and xwa, 03fe00h", "add xhl, xwa", "ld a, (xhl+0)", "extz wa",
                "extz xwa", "bit 2, a", "jr Z, " + plain.substring(0, plain.length() - 1),
                "sla 16, xwa", "add xwa, 0fffd0000h", "or xwa, " + slot, "ld xhl, xwa",
                "jr " + join.substring(0, join.length() - 1), plain, "or xwa, " + slot,
                "ld xhl, xwa", join, "ld xwa, xde2", "add xwa, xde", "ld xde2, xwa",
                "ld xwa, xde1", "add xwa, xix", "ld xde1, xwa", "ld xwa, xhl", "sla 2, xwa",
                "ld " + slot + ", xwa");
            if (!code.subList(first, first + expected.size()).equals(expected)) continue;
            int begin = first;
            while (begin >= 0 && !function.matcher(code.get(begin)).matches()) begin--;
            if (begin < 0) continue;
            int end = first + expected.size();
            while (end < code.size() && !function.matcher(code.get(end)).matches()) end++;
            boolean safe = true;
            Map<String, Integer> labels = new HashMap<>();
            int frameSize = 0;
            int frameStart = -1;
            int frameEnd = -1;
            Set<Integer> balancedStackOperations = new HashSet<>();
            for (int index = begin; index + 7 <= end; index++) {
                if (divisionFallbackAt(code, index)) {
                    for (int step : List.of(0, 1, 2, 4, 6)) balancedStackOperations.add(index + step);
                }
            }
            for (int index = begin; index < end && safe; index++) {
                String instruction = code.get(index);
                if (instruction.endsWith(":")) labels.put(instruction.substring(0, instruction.length() - 1), index);
                if (instruction.matches("add xsp, -\\d+")) {
                    if (frameStart >= 0) safe = false;
                    frameStart = index;
                    frameSize = Integer.parseInt(instruction.substring(10));
                } else if (instruction.equals("add xsp, " + frameSize) && frameStart >= 0 && frameEnd < 0) {
                    frameEnd = index;
                } else if (instruction.matches("(?:pushw?|pop)\\s+.*") && frameStart >= 0 && frameEnd < 0
                        && !balancedStackOperations.contains(index)) safe = false;
                if (instruction.startsWith("lda ") && instruction.contains("xsp")
                        || instruction.replaceAll("\\(xsp\\+\\d+\\)", "").matches(".*\\b(?:xsp|sp)\\b.*")
                            && !(index == frameStart || index == frameEnd
                                || balancedStackOperations.contains(index))) safe = false;
                if (instruction.matches("(?:jp|jr|jrl|djnz)\\s+.*")
                        && !instruction.matches("(?:jr|jrl)\\s+(?:\\w+,\\s*)?\\.[\\w.$]+")) safe = false;
                for (String label : List.of(inside, plain, join)) {
                    String target = label.substring(0, label.length() - 1);
                    if (instruction.contains(target) && (index < first || index >= first + 32)) safe = false;
                }
            }
                    if (!safe || frameStart >= first || frameEnd <= first + 40
                    || Integer.parseInt(spill.group(2)) > frameSize - 4
                    || !scratchDeadOnAllPaths(code, first + 32, end, labels, scratch, "xbc2")) continue;
            List<String> result = new ArrayList<>(lines);
            result.set(positions.get(first), "\tld xbc2, xwa");
            result.set(positions.get(first + 5), "\tld xwa, xbc2");
            result.set(positions.get(first + 25), "\tor xwa, xbc2");
            result.set(positions.get(first + 29), "\tor xwa, xbc2");
            return result;
        }
        return lines;
    }

    static List<String> rescheduleAccumulatorCoordinates(List<String> lines) {
        List<String> code = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            String instruction = lines.get(index).split(";", 2)[0].strip();
            if (instruction.isEmpty()) continue;
            code.add(instruction);
            positions.add(index);
        }
        Pattern function = Pattern.compile("^_[\\w.$]+:$");
        Pattern register = Pattern.compile("(?:x(?:bc|de|ix|iy|iz)[12]?|x(?:wa|hl)[12])");
        Pattern destination = Pattern.compile("(?:" + register.pattern() + "|\\(xsp\\+\\d+\\))");
        Pattern scratch = Pattern.compile("(?<![\\w])(?:xhl|hl|h|l)(?![\\w])");
        for (int join = 1; join + 1 < code.size(); join++) {
            if (!code.get(join).matches("\\.[\\w.$]+:")
                    || !code.get(join - 1).equals("ld xhl, xwa")) continue;
            int reloadAt = join + 1;
            while (reloadAt + 2 < code.size()
                    && code.get(reloadAt).startsWith("ld xwa, ")
                    && register.matcher(code.get(reloadAt).substring(8)).matches()
                    && code.get(reloadAt + 1).startsWith("add xwa, ")
                    && register.matcher(code.get(reloadAt + 1).substring(9)).matches()
                    && code.get(reloadAt + 2).matches("ld .+, xwa")) reloadAt += 3;
            if (reloadAt == join + 1 || reloadAt >= code.size() || !code.get(reloadAt).equals("ld xwa, xhl")) continue;
            boolean safe = true;
            for (int step = 1; join + step < reloadAt; step++) {
                String instruction = code.get(join + step);
                String prefix = step % 3 == 1 ? "ld xwa, " : "add xwa, ";
                if (step % 3 == 0) {
                    if (!instruction.endsWith(", xwa")
                            || !instruction.startsWith("ld ")
                            || !destination.matcher(instruction.substring(3, instruction.length() - 5)).matches()) safe = false;
                } else if (!instruction.startsWith(prefix)
                        || !register.matcher(instruction.substring(prefix.length())).matches()) safe = false;
            }
            if (!safe) continue;
            int begin = join;
            while (begin >= 0 && !function.matcher(code.get(begin)).matches()) begin--;
            if (begin < 0) continue;
            int end = reloadAt + 1;
            while (end < code.size() && !function.matcher(code.get(end)).matches()) end++;
            String target = code.get(join).substring(0, code.get(join).length() - 1);
            List<Integer> copies = new ArrayList<>();
            copies.add(join - 1);
            Map<String, Integer> labels = new HashMap<>();
            for (int index = begin; index < end; index++) {
                String instruction = code.get(index);
                if (instruction.endsWith(":")) labels.put(instruction.substring(0, instruction.length() - 1), index);
                if (instruction.contains(target) && index != join) {
                    if (!(instruction.equals("jr " + target) || instruction.equals("jrl " + target))
                            || index <= begin || !code.get(index - 1).equals("ld xhl, xwa")) safe = false;
                    else copies.add(index - 1);
                }
                if (instruction.matches("(?:jp|jr|jrl|djnz)\\s+.*")
                        && !instruction.matches("(?:jr|jrl)\\s+(?:\\w+,\\s*)?\\.[\\w.$]+")) safe = false;
            }
            if (!safe || new HashSet<>(copies).size() != copies.size()
                    || !scratchDeadOnAllPaths(code, reloadAt + 1, end, labels, scratch)) continue;
            List<String> result = new ArrayList<>(lines);
            for (int step = 1; join + step < reloadAt; step++) {
                result.set(positions.get(join + step), "\t" + code.get(join + step).replaceAll("\\bxwa\\b", "xhl"));
            }
            Set<Integer> removed = new HashSet<>();
            for (int copy : copies) removed.add(positions.get(copy));
            removed.add(positions.get(reloadAt));
            List<String> filtered = new ArrayList<>();
            for (int index = 0; index < result.size(); index++) {
                if (!removed.contains(index)) filtered.add(result.get(index));
            }
            return rescheduleAccumulatorCoordinates(filtered);
        }
        return lines;
    }

    private static boolean divisionFallbackAt(List<String> code, int index) {
        List<String> division = List.of("push xde", "push xwa", "push xhl", "call _C9H_divls",
                "inc 8, xsp", "ld xwa, xhl", "pop xde");
        return index >= 0 && index + division.size() <= code.size()
                && code.subList(index, index + division.size()).equals(division);
    }

    private static boolean divisionPreservesBank(List<String> code) {
        Pattern function = Pattern.compile("^_[\\w.$]+:$");
        Pattern bank = Pattern.compile("(?<![\\w])(?:x?[a-z]+[123]|r[bcdehlwa]+[123]|q[bcdehlwa]+[123]|sr|rfp)(?![\\w])");
        Pattern ordinary = Pattern.compile("^(?:ld|add|sub|adc|sbc|and|or|xor|cp|sla|sra|srl|sll|rl|rr|rlc|rrc|"
                + "extz|exts|bit|inc|dec|divs?|push|pop|ret)\\b.*$");
        ArrayDeque<String> work = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        work.add("_C9H_divls");
        while (!work.isEmpty()) {
            String helper = work.removeFirst();
            if (!visited.add(helper)) continue;
            int begin = code.indexOf(helper + ":");
            if (begin < 0) return false;
            int end = begin + 1;
            while (end < code.size() && !function.matcher(code.get(end)).matches()
                    && !code.get(end).equals("end")) end++;
            Set<String> localLabels = new HashSet<>();
            for (int index = begin + 1; index < end; index++) {
                if (code.get(index).endsWith(":")) localLabels.add(code.get(index).substring(0, code.get(index).length() - 1));
            }
            for (int index = begin + 1; index < end; index++) {
                String instruction = code.get(index);
                if (bank.matcher(instruction).find()) return false;
                if (instruction.replaceAll("\\(xsp\\+\\d+\\)", "").contains("(")) return false;
                if (instruction.endsWith(":")) continue;
                if (instruction.matches("call _C9H_divl[us]")) {
                    work.add(instruction.substring(5));
                } else if (instruction.matches("(?:jr|jrl) (?:\\w+,\\s*)?\\.[\\w.$]+")) {
                    String target = instruction.substring(instruction.lastIndexOf(' ') + 1);
                    if (!localLabels.contains(target)) return false;
                } else if (!ordinary.matcher(instruction).matches()) return false;
            }
        }
        return true;
    }

    private static boolean scratchDeadOnAllPaths(List<String> code, int first, int end,
            Map<String, Integer> labels, Pattern scratch) {
        return scratchDeadOnAllPaths(code, first, end, labels, scratch, "xhl");
    }

    private static boolean scratchDeadOnAllPaths(List<String> code, int first, int end,
            Map<String, Integer> labels, Pattern scratch, String scratchRegister) {
        Pattern branch = Pattern.compile("^(?:jr|jrl) (?:(\\w+),\\s*)?(\\.[\\w.$]+)$");
        Pattern ordinary = Pattern.compile("^(?:ld|add|sub|and|or|xor|cp|sla|sra|srl|extz|exts|bit|inc|dec|divs?)\\b.*$");
        ArrayDeque<Integer> work = new ArrayDeque<>();
        Set<Integer> visited = new HashSet<>();
        work.add(first);
        while (!work.isEmpty()) {
            int index = work.removeFirst();
            if (!visited.add(index)) continue;
            if (index >= end) return false;
            String instruction = code.get(index);
            if (scratchRegister.equals("xbc2") && divisionFallbackAt(code, index)
                    && divisionPreservesBank(code)) {
                work.add(index + 7);
                continue;
            }
            if (instruction.equals("pop " + scratchRegister)) continue;
            if (instruction.matches("(?:ld|lda) " + scratchRegister + ", .*")
                    && !scratch.matcher(instruction.substring(instruction.indexOf(',') + 1)).find()) continue;
            if (scratch.matcher(instruction).find()) return false;
            if (scratchRegister.equals("xbc2") && instruction.matches("pop x(?:wa|bc|de|hl|ix|iy|iz)[12]?")) {
                work.add(index + 1);
                continue;
            }
            Matcher jump = branch.matcher(instruction);
            if (jump.matches()) {
                Integer target = labels.get(jump.group(2));
                if (target == null) return false;
                work.add(target);
                if (jump.group(1) != null) work.add(index + 1);
            } else {
                if (!instruction.endsWith(":") && !ordinary.matcher(instruction).matches()) return false;
                work.add(index + 1);
            }
        }
        return true;
    }

    static List<String> foldXhlAccumulatorRoundtrip(List<String> lines) {
        return AsmPatterns.foldAluRoundtrip(lines, false);
    }

    // Historical implementation retained for comparison; not dispatched.
    private static List<String> legacyXhlAccumulatorRoundtrip(List<String> lines) {
        Pattern pLdXhlXwa = Pattern.compile("^(\\s+)ld\\s+xhl,\\s*xwa\\s*(?:;.*)?$");
        Pattern pAluXhl   = Pattern.compile("^\\s+(add|sub|adc|sbc|and|or|xor)\\s+xhl,\\s*(\\(.*\\))\\s*(?:;.*)?$");
        Pattern pLdXwaXhl = Pattern.compile("^\\s+ld\\s+xwa,\\s*xhl\\s*(?:;.*)?$");

        List<String> out = new ArrayList<>(lines.size());
        int i = 0;
        while (i < lines.size()) {
            String line0 = lines.get(i);
            Matcher m0 = pLdXhlXwa.matcher(line0);
            if (m0.matches() && i + 2 < lines.size()) {
                String line1 = lines.get(i + 1);
                String line2 = lines.get(i + 2);
                Matcher m1 = pAluXhl.matcher(line1);
                Matcher m2 = pLdXwaXhl.matcher(line2);
                if (m1.matches() && m2.matches() && xhlOverwrittenBeforeUse(lines, i + 3)
                    && !Pattern.compile("(?i)\\b(?:xhl|hl|h|l)\\b").matcher(m1.group(2)).find()) {
                    String indent = m0.group(1);
                    String op  = m1.group(1);
                    String mem = m1.group(2);
                    out.add(indent + op + " xwa, " + mem);
                    i += 3;
                    continue;
                }
            }
            out.add(line0);
            i++;
        }
        return out;
    }

    private static boolean xhlOverwrittenBeforeUse(List<String> lines, int start) {
        Pattern alias = Pattern.compile("(?i)\\b(?:xhl|hl|h|l)\\b");
        Pattern overwrite = Pattern.compile("(?i)^(?:ld|lda|pop)\\s+xhl(?:,\\s*(.+))?$");
        for (int index = start; index < lines.size(); index++) {
            String instruction = lines.get(index).split(";", 2)[0].strip();
            if (instruction.isEmpty()) continue;
            if (instruction.contains(":") || instruction.matches("(?i)^(?:j\\w*|call|calr|ret|reti|djnz|swi)\\b.*"))
                return false;
            Matcher written = overwrite.matcher(instruction);
            if (written.matches()) return written.group(1) == null || !alias.matcher(written.group(1)).find();
            if (alias.matcher(instruction).find()) return false;
        }
        return false;
    }

    // =========================================================================
    // Pass: eliminateRegisterRoundtrip  (Rule A)
    //
    //   ld xDeN, xwa          <- saves xwa into a bank/index reg
    //   ld xwa, xDeN          <- immediately reloads it back (no-op: xwa unchanged)
    //
    // Only fires when save and reload are consecutive (no instructions between them,
    // only blank lines or comments).  This is the safe conservative form: xwa is
    // guaranteed unchanged because no instruction executed between the two moves.
    // =========================================================================
    static List<String> eliminateRegisterRoundtrip(List<String> lines) {
        // Matches:  ld xDeN, xwa  (bank/index reg on the left, xwa on the right)
        Pattern pSaveXwa = Pattern.compile(
            "^(\\s+)ld\\s+(\\w+),\\s*(\\w+)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        // Matches:  ld xwa, xDeN  (xwa on the left, same bank/index reg on the right)
        Pattern pReloadXwa = Pattern.compile(
            "^\\s+ld\\s+(\\w+),\\s*(\\w+)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);

        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) == null) continue;
            Matcher mSave = pSaveXwa.matcher(out.get(i));
            if (!mSave.matches()) continue;
            String reg = mSave.group(2).toLowerCase(Locale.ROOT);  // e.g. "xde1"
            String source = mSave.group(3).toLowerCase(Locale.ROOT);
            if (!AsmPatterns.disjoint(reg, source)) continue;
            // Find the very next non-blank/non-comment line
            int j = i + 1;
            while (j < out.size()) {
                if (out.get(j) == null) { j++; continue; }
                String raw = out.get(j);
                if (raw.matches("^\\s*(;.*)?$")) { j++; continue; }
                break;
            }
            if (j >= out.size()) continue;
            // The very next instruction must be the reload ld xwa, same-reg
            Matcher mReload = pReloadXwa.matcher(out.get(j));
            if (!mReload.matches()) continue;
            if (!mReload.group(1).equalsIgnoreCase(source) || !mReload.group(2).equalsIgnoreCase(reg)) continue;
            // Safe: save immediately followed by reload — xwa is unchanged, drop reload
            out.set(j, null);
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Pass: foldXhlLoadAddRoundtrip  (Rule C)
    //
    //   ld xhl, xwa            <- save xwa in xhl
    //   ld xwa, (xsp+N)        <- overwrite xwa with stack value
    //   OP xhl, xwa            <- xhl = xwa_orig OP (xsp+N)
    //   ld xwa, xhl            <- move result back
    //
    //  =>  OP xwa, (xsp+N)     <- in-place: xwa = xwa_orig OP (xsp+N)
    //
    // OP is any ordinary binary ALU op (add/adc/sub/sbc/and/or/xor). Both the
    // original `OP xhl,xwa` and the folded `OP xwa,(mem)` compute
    // xwa_orig OP mem with identical operand order, so this does not rely on
    // commutativity. The logical R,(mem) source forms are TLCS-900-encodable
    // and sim-decoded — see memory [[mode7-logical-mem-operand-alu]].
    //
    // Requires xhl to be overwritten before any later use (same guard as
    // foldXhlAccumulatorRoundtrip).  Does not fire if the mem operand itself
    // involves xhl.
    // =========================================================================
    static List<String> foldXhlLoadAddRoundtrip(List<String> lines) {
        return AsmPatterns.foldAluRoundtrip(lines, true);
    }

    private static List<String> legacyXhlLoadAddRoundtrip(List<String> lines) {
        Pattern pSaveXhl   = Pattern.compile("^(\\s+)ld\\s+xhl,\\s*xwa\\s*(?:;.*)?$",
                                              Pattern.CASE_INSENSITIVE);
        Pattern pLdXwaMem  = Pattern.compile("^\\s+ld\\s+xwa,\\s*(\\(xsp\\+[^)]+\\))\\s*(?:;.*)?$",
                                              Pattern.CASE_INSENSITIVE);
        Pattern pAddXhlXwa = Pattern.compile("^\\s+(add|adc|sub|sbc|and|or|xor)\\s+xhl,\\s*xwa\\s*(?:;.*)?$",
                                              Pattern.CASE_INSENSITIVE);
        Pattern pLdXwaXhl  = Pattern.compile("^\\s+ld\\s+xwa,\\s*xhl\\s*(?:;.*)?$",
                                              Pattern.CASE_INSENSITIVE);
        Pattern pXhlRef    = Pattern.compile("(?i)\\b(?:xhl|hl|h|l)\\b");

        List<String> out = new ArrayList<>(lines.size());
        int i = 0;
        while (i < lines.size()) {
            String line0 = lines.get(i);
            Matcher m0 = pSaveXhl.matcher(line0);
            if (m0.matches() && i + 3 < lines.size()) {
                String line1 = lines.get(i + 1);
                String line2 = lines.get(i + 2);
                String line3 = lines.get(i + 3);
                Matcher m1 = pLdXwaMem.matcher(line1);
                Matcher m2 = pAddXhlXwa.matcher(line2);
                Matcher m3 = pLdXwaXhl.matcher(line3);
                if (m1.matches() && m2.matches() && m3.matches()
                        && !pXhlRef.matcher(m1.group(1)).find()
                        && xhlOverwrittenBeforeUse(lines, i + 4)) {
                    String indent = m0.group(1);
                    String op  = m2.group(1).toLowerCase(Locale.ROOT);
                    String mem = m1.group(1);
                    out.add(indent + op + " xwa, " + mem);
                    i += 4;
                    continue;
                }
            }
            out.add(line0);
            i++;
        }
        return out;
    }

    // =========================================================================
    // Pass: foldSpillReloadAdd  (Rule D)
    //
    //   ld (xsp+T), xwa        <- spill xwa to temp slot T
    //   ld xwa, (xsp+M)        <- load a different stack value into xwa
    //   OP xwa, (xsp+T)        <- combine with the spilled value
    //
    //  =>  ld (xsp+T), xwa    <- preserve the value for later readers
    //      OP xwa, (xsp+M)    <- load + OP in-place
    //
    // The original computes mem_M OP xwa_orig; the fold computes
    // xwa_orig OP mem_M. These are equal ONLY for commutative ops, so OP is
    // restricted to add/and/or/xor — sub/sbc/adc are NOT commutative and must
    // not be admitted here. The logical R,(mem) source forms are
    // TLCS-900-encodable and sim-decoded — see [[mode7-logical-mem-operand-alu]].
    //
    // Only adjacent instructions are accepted. Store removal belongs to the
    // separate CFG-aware dead-store pass.
    // =========================================================================
    static List<String> foldSpillReloadAdd(List<String> lines) {
        return AsmPatterns.foldSpillAlu(lines);
    }

    private static List<String> legacySpillReloadAdd(List<String> lines) {
        // ld (xsp+T), xwa
        Pattern pSpill = Pattern.compile(
            "^(\\s+)ld\\s+(\\(xsp\\+(\\d+)\\)),\\s*xwa\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        // ld xwa, (xsp+M)  where M != T
        Pattern pLoad = Pattern.compile(
            "^\\s+ld\\s+xwa,\\s*(\\(xsp\\+(\\d+)\\))\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        // OP xwa, (xsp+T)  — commutative op, must have same slot
        Pattern pAddBack = Pattern.compile(
            "^\\s+(add|and|or|xor)\\s+xwa,\\s*(\\(xsp\\+(\\d+)\\))\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) == null) continue;
            Matcher mSpill = pSpill.matcher(out.get(i));
            if (!mSpill.matches()) continue;
            String indent = mSpill.group(1);
            long slotN = Long.parseLong(mSpill.group(3));

            // Next non-null non-blank line must be ld xwa,(xsp+M)
            int j = i + 1;
            while (j < out.size() && (out.get(j) == null || out.get(j).isBlank())) j++;
            if (j >= out.size()) continue;
            Matcher mLoad = pLoad.matcher(out.get(j));
            if (!mLoad.matches()) continue;
            long loadN = Long.parseLong(mLoad.group(2));
            if (loadN == slotN) continue;
            String loadMem = mLoad.group(1);

            int addBackAt = j + 1;
            while (addBackAt < out.size()
                    && (out.get(addBackAt) == null || out.get(addBackAt).isBlank())) addBackAt++;
            if (addBackAt >= out.size()) continue;
            Matcher mAdd = pAddBack.matcher(out.get(addBackAt));
            if (!mAdd.matches() || Long.parseLong(mAdd.group(3)) != slotN) continue;
            String op = mAdd.group(1).toLowerCase(Locale.ROOT);
            out.set(j, indent + op + " xwa, " + loadMem);
            out.set(addBackAt, null);
        }
        out.removeIf(Objects::isNull);
        return out;
    }

    // =========================================================================
    // Pass: foldXhlImmAddToMem  (Rule E)
    //
    //   ld xhl, IMM            <- load immediate into xhl
    //   add xhl, xwa           <- xhl = IMM + xwa  (commutative)
    //   ld (mem), xhl          <- store result
    //
    //  =>  add xwa, IMM        <- in-place accumulate
    //      ld (mem), xwa       <- store from xwa
    //
    // Requires xhl to be overwritten before any later use.
    // =========================================================================
    static List<String> foldXhlImmAddToMem(List<String> lines) {
        return AsmPatterns.foldImmediateAluStore(lines);
    }

    private static List<String> legacyXhlImmAddToMem(List<String> lines) {
        // ld xhl, IMM  (hex or decimal immediate, no register or memory operand)
        Pattern pLdXhlImm  = Pattern.compile(
            "^(\\s+)ld\\s+xhl,\\s*(0[0-9a-fA-F]*h|[0-9]+)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pAddXhlXwa = Pattern.compile(
            "^\\s+add\\s+xhl,\\s*xwa\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pStoreXhl  = Pattern.compile(
            "^\\s+ld\\s+(\\([^)]+\\)),\\s*xhl\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pXhlRef    = Pattern.compile("(?i)\\b(?:xhl|hl|h|l)\\b");

        List<String> out = new ArrayList<>(lines.size());
        int i = 0;
        while (i < lines.size()) {
            String line0 = lines.get(i);
            Matcher m0 = pLdXhlImm.matcher(line0);
            if (m0.matches() && i + 2 < lines.size()) {
                String line1 = lines.get(i + 1);
                String line2 = lines.get(i + 2);
                Matcher m1 = pAddXhlXwa.matcher(line1);
                Matcher m2 = pStoreXhl.matcher(line2);
                if (m1.matches() && m2.matches()) {
                    String indent = m0.group(1);
                    String imm = m0.group(2);
                    String mem = m2.group(1);
                    // mem must not involve xhl/hl
                    if (!pXhlRef.matcher(mem).find() && xhlOverwrittenBeforeUse(lines, i + 3)) {
                        out.add(indent + "add xwa, " + imm);
                        out.add(indent + "ld " + mem + ", xwa");
                        i += 3;
                        continue;
                    }
                }
            }
            out.add(line0);
            i++;
        }
        return out;
    }

    // =========================================================================
    // Pass: invertCondJumpPair  (Rule G)
    //
    //   jr CC, .Lbb_edge       <- conditional jump to edge block
    //   jr .Lbb_exit           <- unconditional fall-through to exit
    // .Lbb_edge:               <- edge label immediately follows
    //
    //  =>  jr NCC, .Lbb_exit   <- invert condition; fall through into edge block
    //
    // Eliminates one taken-branch penalty and one instruction.  The NCC map
    // covers the standard TLCS-900 condition codes.
    // =========================================================================
    static List<String> layoutPhiCopyBranches(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        Pattern conditional = Pattern.compile("(jr|jrl) (Z|NZ|z|nz), (\\.Lbb_\\w+_phi_edge_\\d+)");
        Pattern jump = Pattern.compile("(?:jr|jrl) (\\.Lbb_\\w+)");
        for (int i = 0; i < out.size(); i++) {
            Matcher cond = conditional.matcher(out.get(i).split(";", 2)[0].strip());
            if (!cond.matches()) continue;
            String edge = cond.group(3);
            Pattern mention = Pattern.compile("(?<![\\w.$])" + Pattern.quote(edge) + "(?![\\w.$])");
            long references = out.stream().map(l -> l.split(";", 2)[0])
                    .filter(l -> mention.matcher(l).find()).count();
            if (references != 2) continue; // exactly this branch and one definition
            int aEnd = phiCopyBlockEnd(out, i + 1);
            if (aEnd < 0) continue;
            Matcher exitJump = jump.matcher(out.get(aEnd).split(";", 2)[0].strip());
            if (!exitJump.matches()) continue;
            int edgeLine = aEnd + 1;
            while (edgeLine < out.size() && out.get(edgeLine).split(";", 2)[0].isBlank()) edgeLine++;
            if (edgeLine >= out.size() || !out.get(edgeLine).strip().equals(edge + ":")) continue;
            int bEnd = phiCopyBlockEnd(out, edgeLine + 1);
            if (bEnd < 0 || !jump.matcher(out.get(bEnd).split(";", 2)[0].strip()).matches()) continue;
            int exitLine = bEnd + 1;
            while (exitLine < out.size() && out.get(exitLine).split(";", 2)[0].isBlank()) exitLine++;
            if (exitLine >= out.size() || !out.get(exitLine).strip().equals(exitJump.group(1) + ":")) continue;
            List<String> replacement = new ArrayList<>();
            String raw = out.get(i);
            int comment = raw.indexOf(';');
            replacement.add("\t" + cond.group(1) + " "
                    + (cond.group(2).equalsIgnoreCase("z") ? "NZ" : "Z") + ", " + edge
                    + (comment < 0 ? "" : " " + raw.substring(comment)));
            replacement.addAll(out.subList(edgeLine + 1, bEnd + 1));
            replacement.addAll(out.subList(bEnd + 1, exitLine));
            replacement.add(out.get(edgeLine));
            replacement.addAll(out.subList(i + 1, aEnd));
            int jumpComment = out.get(aEnd).indexOf(';');
            if (jumpComment >= 0) replacement.add("\t" + out.get(aEnd).substring(jumpComment));
            replacement.addAll(out.subList(aEnd + 1, edgeLine));
            out.subList(i, exitLine).clear();
            out.addAll(i, replacement);
            i += replacement.size() - 1;
        }
        return out;
    }

    private static int phiCopyBlockEnd(List<String> lines, int first) {
        int copies = 0;
        for (int i = first; i < lines.size(); i++) {
            String core = lines.get(i).split(";", 2)[0].strip();
            if (core.isEmpty()) continue;
            // Small LD-only blocks keep relocated short-branch distances bounded.
            // Reject updating addresses, stack-pointer writes and unknown syntax.
            if (core.matches("ld (?:x(?:wa|bc|de|hl|ix|iy|iz)[12]?|wa|bc|de|hl|ix|iy|iz|[rq](?:wa|bc|de|hl)[12]|\\(xsp\\+\\d+\\)), [\\w]+|ld (?:x(?:wa|bc|de|hl|ix|iy|iz)[12]?|wa|bc|de|hl|ix|iy|iz), \\(xsp\\+\\d+\\)")) {
                if (++copies > 8) return -1;
                continue;
            }
            return copies > 0 && core.matches("(?:jr|jrl) \\.Lbb_\\w+") ? i : -1;
        }
        return -1;
    }

    /** jr cc, X ; jr Y (Y a backward label) -> jrl !cc, Y ; jrl X: the loop
     * back edge becomes one taken conditional branch. */
    static List<String> rotateLoopBackedges(List<String> lines) {
        if (!Boolean.parseBoolean(System.getProperty("ngpc.rotateLoopBackedges", "true"))) return new ArrayList<>(lines);
        Pattern pCond = Pattern.compile("^(\\s+)(?:jrl?)\\s+(\\w+),\\s*(\\.L[\\w$]+)\\s*$", Pattern.CASE_INSENSITIVE);
        Pattern pUncond = Pattern.compile("^(\\s+)(?:jrl?)\\s+(\\.L[\\w$]+)\\s*$", Pattern.CASE_INSENSITIVE);
        Map<String, String> negate = new HashMap<>();
        String[][] pairs = {{"c","nc"},{"z","nz"},{"eq","ne"},{"m","p"},{"mi","pl"},{"ov","nov"},{"pe","po"},
            {"gt","le"},{"ge","lt"},{"ugt","ule"},{"uge","ult"}};
        for (String[] p : pairs) { negate.put(p[0], p[1]); negate.put(p[1], p[0]); }
        List<String> out = new ArrayList<>(lines);
        Map<String, Integer> labelAt = new HashMap<>();
        int fnStart = 0;
        for (int i = 0; i < out.size(); i++) {
            String core = out.get(i).split(";", 2)[0].strip();
            if (core.matches("_[\\w.$]+:")) { labelAt.clear(); fnStart = i; continue; }
            if (core.matches("\\.L[\\w$]+:")) { labelAt.put(core.substring(0, core.length() - 1), i); continue; }
            Matcher mc = pCond.matcher(out.get(i).split(";", 2)[0]);
            if (!mc.matches()) continue;
            String neg = negate.get(mc.group(2).toLowerCase(Locale.ROOT));
            if (neg == null) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).split(";", 2)[0].isBlank()) j++;
            if (j >= out.size()) continue;
            Matcher mu = pUncond.matcher(out.get(j).split(";", 2)[0]);
            if (!mu.matches()) continue;
            String back = mu.group(2), exit = mc.group(3);
            Integer at = labelAt.get(back);
            if (at == null || at < fnStart || back.equals(exit)) continue;
            int k = j + 1;
            while (k < out.size() && out.get(k).split(";", 2)[0].isBlank()) k++;
            if (k < out.size() && out.get(k).split(";", 2)[0].strip().equals(exit + ":")) continue;
            out.set(i, mc.group(1) + "jrl " + neg + ", " + back);
            out.set(j, mu.group(1) + "jrl " + exit);
        }
        return out;
    }

    static List<String> invertCondJumpPair(List<String> lines) {
        // jrl? CC, .Lbb_target  (short jr or long jrl conditional jump)
        Pattern pCondJr  = Pattern.compile(
            "^(\\s+)(jrl?)\\s+(\\w+),\\s*(\\.Lbb_\\S+)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        // jrl? .Lbb_exit  (unconditional jump)
        Pattern pUncondJr = Pattern.compile(
            "^\\s+(jrl?)\\s+(\\.Lbb_\\S+)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        // label line: .Lbb_X:
        Pattern pLabel = Pattern.compile("^(\\.Lbb_\\S+):.*$");

        // Negation table for TLCS-900 condition codes
        Map<String, String> negate = new HashMap<>();
        negate.put("c",   "nc");  negate.put("nc",  "c");
        negate.put("z",   "nz");  negate.put("nz",  "z");
        negate.put("m",   "p");   negate.put("p",   "m");
        negate.put("v",   "nv");  negate.put("nv",  "v");
        negate.put("ov",  "nov"); negate.put("nov", "ov");
        negate.put("gt",  "le");  negate.put("le",  "gt");
        negate.put("ge",  "lt");  negate.put("lt",  "ge");
        negate.put("ugt", "ule"); negate.put("ule", "ugt");
        negate.put("uge", "ult"); negate.put("ult", "uge");

        // Count all label references so we can update them
        Map<String, Integer> refCount = new HashMap<>();
        Pattern pAnyRef = Pattern.compile("(?<![\\w.])(\\.Lbb_\\w+)");
        for (String line : lines) {
            Matcher m = pAnyRef.matcher(line);
            while (m.find()) refCount.merge(m.group(1), 1, Integer::sum);
        }

        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size() - 1; i++) {
            if (out.get(i) == null) continue;
            Matcher mCond = pCondJr.matcher(out.get(i));
            if (!mCond.matches()) continue;
            String indent  = mCond.group(1);
            String jmpInsn = mCond.group(2).toLowerCase(Locale.ROOT);   // "jr" or "jrl"
            String cc      = mCond.group(3).toLowerCase(Locale.ROOT);
            String edge    = mCond.group(4);   // the label jumped-to conditionally

            String negCC = negate.get(cc);
            if (negCC == null) continue;   // unknown condition code — skip

            // Next line (skip blanks) must be unconditional jr/jrl to exit
            int j = i + 1;
            while (j < out.size() && out.get(j) != null && out.get(j).isBlank()) j++;
            if (j >= out.size() || out.get(j) == null) continue;
            Matcher mUncond = pUncondJr.matcher(out.get(j));
            if (!mUncond.matches()) continue;
            String uncondInsn = mUncond.group(1).toLowerCase(Locale.ROOT);
            String exit = mUncond.group(2);
            if (exit.equals(edge)) continue;   // same target — no benefit

            // Line after the unconditional jr must be the edge label
            int k = j + 1;
            while (k < out.size() && out.get(k) != null && out.get(k).isBlank()) k++;
            if (k >= out.size() || out.get(k) == null) continue;
            Matcher mEdge = pLabel.matcher(out.get(k).trim());
            if (!mEdge.matches() || !mEdge.group(1).equals(edge)) continue;

            // Use the same jump instruction form as the unconditional jump
            // (so jrl CC stays jrl, jr CC stays jr)
            String newInsn = uncondInsn.equals("jrl") ? "jrl" : jmpInsn;
            // Transform: replace conditional jump with negated jump to exit; drop the unconditional jump
            out.set(i, indent + newInsn + " " + negCC + ", " + exit);
            refCount.merge(edge, -1, Integer::sum);   // one fewer reference to edge
            refCount.merge(exit, 1, Integer::sum);    // one more reference to exit
            out.set(j, null);
            refCount.merge(exit, -1, Integer::sum);   // the original unconditional jr is gone
            // Note: the edge label refCount drop from the conditional jr is already accounted for above.
            // exit gets +1 from the new jr NC, exit and -1 from removing the old jr exit => net 0. ✓
        }
        out.removeIf(Objects::isNull);
        return out;
    }

}

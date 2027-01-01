import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.Arrays;
import java.util.stream.*;

/**
 * Ir2Tlcs900 — LLVM IR → TLCS-900/H assembly translator for the Neo Geo Pocket Color.
 *
 * Output targets the "AS" cross-assembler (asl.exe) with "cpu 93C141" / maxmode syntax,
 * matching the style used in the columns/ sample project.
 *
 * Calling convention: CC900 __cdecl
 *   - Args pushed right-to-left, minimum 2 bytes each (1-byte args padded to 2)
 *   - Far return address = 4 bytes at (XSP+0) after CALL
 *   - Return u8  → L   (low byte of HL)
 *   - Return u16 → HL
 *   - Return u32 → XHL
 *   - Caller cleans stack via "ld xsp,xsp+N"
 *
 * Usage:
 *   javac Ir2Tlcs900.java
 *   java  Ir2Tlcs900 input.ll [output.asm]
 *   java  Ir2Tlcs900 main.ll library.ll -o output.asm
 */

public class Ir2Tlcs900 {

    // =========================================================================
    // NGPC constants

    // =========================================================================

    static final Map<Integer, String> MMIO = new LinkedHashMap<>();
    static {
        MMIO.put(0x006F, "rWDCR");
        MMIO.put(0x6F80, "rBV");
        MMIO.put(0x6F82, "rSL");
        MMIO.put(0x6F83, "rUSERB");
        MMIO.put(0x6F84, "rUSERB");
        MMIO.put(0x6F85, "rUSERS");
        MMIO.put(0x6F86, "rUSERA");
        MMIO.put(0x6F87, "rLANG");
        MMIO.put(0x6F91, "rOSV");
        MMIO.put(0x6FB8, "rSWI3");
        MMIO.put(0x6FCC, "rVBI");
        MMIO.put(0x8000, "rICR");
        MMIO.put(0x8002, "rWBAX");
        MMIO.put(0x8003, "rWBAY");
        MMIO.put(0x8004, "rWSIX");
        MMIO.put(0x8005, "rWSIY");
        MMIO.put(0x8009, "rRASV");
        MMIO.put(0x8010, "r2DSR");
        MMIO.put(0x8020, "rPOX");
        MMIO.put(0x8021, "rPOY");
        MMIO.put(0x8030, "rPF");
        MMIO.put(0x8032, "rSCR1X");
        MMIO.put(0x8033, "rSCR1Y");
        MMIO.put(0x8034, "rSCR2X");
        MMIO.put(0x8035, "rSCR2Y");
        MMIO.put(0x8118, "rBGCPAL");
        MMIO.put(0x8200, "rSPRPAL");
        MMIO.put(0x8280, "rSCR1PAL");
        MMIO.put(0x8300, "rSCR2PAL");
        MMIO.put(0x83E0, "rBGPAL");
        MMIO.put(0x8800, "rSPRAM");
        MMIO.put(0x8C00, "rSPRCOL");
        MMIO.put(0x9000, "rSCR1MAP");
        MMIO.put(0x9800, "rSCR2MAP");
        MMIO.put(0xA000, "rTILERAM");
        MMIO.put(0x7000, "rZ80RAM");
    }

    // =========================================================================
    // Data model

    // =========================================================================

    record GlobalVar(String name, String kind, String init, int align) {}

    record IrFunction(String name, String retType, String params, List<String> body) {}

    static String returnAbiTag(String rawRetType) {
        if (rawRetType == null) return null;
        String[] toks = rawRetType.trim().split("\\s+");
        if (toks.length == 0) return null;
        return switch (toks[toks.length - 1]) {
            case "void" -> AsmPatterns.VOID_SCRATCH_ABI;
            case "i1", "i8" -> AsmPatterns.BYTE_RETURN_ABI;
            case "i16" -> AsmPatterns.WORD_RETURN_ABI;
            case "i32", "ptr" -> AsmPatterns.LONG_RETURN_ABI;
            default -> null;
        };
    }

    static boolean isVoidRetType(String rawRetType) {
        return AsmPatterns.VOID_SCRATCH_ABI.equals(returnAbiTag(rawRetType));
    }

    record TranslationOutput(String assembly, String staticData) {}

    /** A sequence of lines that loads a value from a stack slot into a register,
     *  optionally preceded by "ld wa, 0" and followed by extend instructions. */

    record LoadUnit(int first, int last, String reg, String off) {}

    // =========================================================================
    // Entry point

    // =========================================================================

    public static void main(String[] args) throws IOException {
        if (args.length == 3 && "--shorten-jumps-from-warnings".equals(args[0])) {
            System.out.println(shortenJumpsFromWarnings(Path.of(args[1]), Path.of(args[2])));
            return;
        }

        if (args.length == 0) {
            System.err.println("Usage: java Ir2Tlcs900 <file1.ll> [file2.ll ...] [-o output.asm] [--data-output data.asm]");
            System.err.println("       java Ir2Tlcs900 --shorten-jumps-from-warnings output.asm assembler.log");
            System.err.println("       --experimental-register-allocation FUNCTION enables closed-loop allocation");
            System.exit(1);
        }

        List<String> inputs = new ArrayList<>();
        String output = null;
        String dataOutput = null;
        Set<String> experimentalRegisterFunctions = new LinkedHashSet<>();
        boolean autoRegisterAllocation = false;
        String registerAllocationSurvey = null;
        for (int i = 0; i < args.length; i++) {
            if ("-o".equals(args[i]) && i + 1 < args.length) {
                output = args[++i];
            } else if ("--data-output".equals(args[i]) && i + 1 < args.length) {
                dataOutput = args[++i];
            } else if ("--experimental-register-allocation".equals(args[i])) {
                if (i + 1 >= args.length || args[i + 1].startsWith("-"))
                    throw new IllegalArgumentException("--experimental-register-allocation requires a function name");
                experimentalRegisterFunctions.add(args[++i]);
            } else if ("--auto-register-allocation".equals(args[i])) {
                autoRegisterAllocation = true;
            } else if ("--register-allocation-survey".equals(args[i]) && i + 1 < args.length) {
                // Observation-only: run plan()/profitability() on every function and
                // write a CSV of (function, outcome, score, reason). Does NOT change
                // emitted code — used to calibrate the profitability threshold and to
                // rank rejection reasons across ROMs.
                registerAllocationSurvey = args[++i];
            } else {
                inputs.add(args[i]);
            }
        }

        if (inputs.isEmpty()) {
            System.err.println("Error: no input files");
            System.exit(1);
        }

        // Auto-include every *.ll in the same directory as the first input
        // that was not already listed explicitly.
        Path baseDir = Path.of(inputs.get(0)).toAbsolutePath().getParent();
        Set<Path> explicit = inputs.stream()
            .map(s -> Path.of(s).toAbsolutePath())
            .collect(Collectors.toCollection(LinkedHashSet::new));
        try (var ds = Files.newDirectoryStream(baseDir, "*.ll")) {
            List<Path> extras = new ArrayList<>();
            for (Path p : ds) extras.add(p);
            extras.sort(Comparator.naturalOrder());
            for (Path p : extras) {
                if (!explicit.contains(p.toAbsolutePath())) {
                    inputs.add(p.toString());
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        for (String f : inputs) {
            String stem = Path.of(f).getFileName().toString()
                              .replaceAll("\\.ll$", "").replaceAll("[^A-Za-z0-9_]", "_");
            sb.append(uniquifyPrivateGlobals(Files.readString(Path.of(f)), stem));
            sb.append("\n");
        }

        Translator translator = new Translator(sb.toString(), inputs.get(0).replaceAll("\\.ll$", ""));
        translator.experimentalRegisterFunctions.addAll(experimentalRegisterFunctions);
        translator.autoRegisterAllocation = autoRegisterAllocation;
        translator.registerAllocationSurvey = registerAllocationSurvey;
        TranslationOutput translated = dataOutput == null
            ? new TranslationOutput(translator.translate(), null)
            : translator.translate(dataOutput.replace('\\', '/'));
        if (output != null) {
            Files.writeString(Path.of(output), translated.assembly());
        } else {
            System.out.print(translated.assembly());
        }

        if (dataOutput != null) {
            Files.writeString(Path.of(dataOutput), translated.staticData());
        }
    }

    // =========================================================================
    // Utilities

    // =========================================================================

    /**
     * clang names module-private constants `@.str`, `@.str.1`, ... Every module
     * reuses the same names, so concatenating several .ll files produces
     * duplicate symbols. Prefix every `@.name` with the module stem.
     * `c"..."` blobs are copied verbatim so that binary data which happens to
     * contain an `@.` byte pair is left untouched.
     */
    static String uniquifyPrivateGlobals(String ir, String stem) {
        Pattern priv = Pattern.compile("@\\.([A-Za-z0-9_.]+)");
        StringBuilder out = new StringBuilder(ir.length());
        int i = 0;
        while (i < ir.length()) {
            int blob = ir.indexOf("c\"", i);
            int end = blob < 0 ? ir.length() : blob;
            Matcher m = priv.matcher(ir.substring(i, end));
            StringBuilder seg = new StringBuilder();
            while (m.find()) {
                m.appendReplacement(seg, Matcher.quoteReplacement(
                    "@" + stem + "_" + m.group(1).replace('.', '_')));
            }

            m.appendTail(seg);
            out.append(seg);
            if (blob < 0) break;
            // Copy the c"..." blob verbatim. LLVM escapes a quote inside the
            // blob as \22, so the next bare '"' always terminates it.
            int close = ir.indexOf('"', blob + 2);
            if (close < 0) { out.append(ir.substring(blob)); break; }
            out.append(ir, blob, close + 1);
            i = close + 1;
        }

        return out.toString();
    }

    static int shortenJumpsFromWarnings(Path assemblyPath, Path warningPath) throws IOException {
        List<String> warnings = Files.readAllLines(warningPath);
        Set<Integer> passTwoLines = new LinkedHashSet<>();
        Pattern warning = Pattern.compile("^.*\\((\\d+)\\): warning: short jump possible\\s*$");
        boolean passTwo = false;
        for (String line : warnings) {
            if (line.strip().equals("PASS 2")) {
                passTwo = true;
                continue;
            }

            if (!passTwo) continue;
            Matcher matcher = warning.matcher(line);
            if (matcher.matches()) passTwoLines.add(Integer.parseInt(matcher.group(1)));
        }

        List<String> assembly = Files.readAllLines(assemblyPath);
        int changed = 0;
        for (int lineNumber : passTwoLines) {
            int index = lineNumber - 1;
            if (index < 0 || index >= assembly.size()) continue;
            String line = assembly.get(index);
            String shortened = line.replaceFirst("^(\\s*)jrl(\\s+)", "$1jr$2");
            if (!shortened.equals(line)) {
                assembly.set(index, shortened);
                changed++;
            }
        }

        if (changed != 0) {
            Files.writeString(assemblyPath, String.join("\n", assembly) + "\n");
            System.err.println("[short-jumps] shortened " + changed + " jump(s)");
        }

        return changed;
    }

    static int irTypeBits(String t) {
        t = t.trim();
        Matcher m = Pattern.compile("i(\\d+)").matcher(t);
        if (m.matches()) return Integer.parseInt(m.group(1));
        if (t.equals("ptr"))    return 32;
        if (t.equals("float"))  return 32;
        if (t.equals("double")) return 64;
        return 32;
    }

    static int irTypeBytes(String t) {
        return irTypeBytes(t, null);
    }

    /**
     * Result width in bits of the SSA value defined by an IR instruction, or -1 when it
     * cannot be determined confidently.
     *
     * Only the unambiguous forms are recognised; everything else returns -1 so the
     * caller keeps its existing default. Used to seed a promoted register's width, which
     * otherwise starts at 32 and is only corrected once the value's defining store is
     * emitted â€" so blocks emitted earlier read XBC instead of B for a byte value.
     */
    static int irDefBits(String instr) {
        String s = instr.strip();
        int eq = s.indexOf('=');
        if (eq < 0) return -1;
        String rhs = s.substring(eq + 1).strip();
        if (rhs.startsWith("alloca")) return -1;   // width comes from the alloca type
        Matcher m;
        if ((m = Pattern.compile("^phi\\s+(i\\d+|ptr)\\s").matcher(rhs)).find())
            return irTypeBits(m.group(1));
        if ((m = Pattern.compile("^load\\s+(i\\d+|ptr),").matcher(rhs)).find())
            return irTypeBits(m.group(1));
        if ((m = Pattern.compile("^select\\s+i1\\s+[^,]+,\\s*(i\\d+|ptr)\\s").matcher(rhs)).find())
            return irTypeBits(m.group(1));
        if ((m = Pattern.compile("^(?:zext|sext|trunc)\\b.*\\bto\\s+(i\\d+)\\s*$").matcher(rhs)).find())
            return irTypeBits(m.group(1));
        if ((m = Pattern.compile("^(?:add|sub|mul|and|or|xor|shl|lshr|ashr|udiv|sdiv|urem|srem)"
                               + "(?:\\s+(?:nuw|nsw|exact|disjoint))*\\s+(i\\d+)\\s").matcher(rhs)).find())
            return irTypeBits(m.group(1));
        return -1;
    }

    static StructLayout lookupNamedType(Map<String, StructLayout> layouts, String type) {
        if (layouts == null || type == null) return null;
        String t = type.trim();
        StructLayout sl = layouts.get(t);
        if (sl != null) return sl;
        if (t.startsWith("%struct.")) return layouts.get(t.substring(8));
        if (t.startsWith("%union.")) return layouts.get(t.substring(7));
        return null;
    }

    static int irTypeBytes(String t, Map<String, StructLayout> sl) {
        t = t.trim();
        Matcher m = Pattern.compile("\\[(\\d+)\\s+x\\s+(.+)\\]", Pattern.DOTALL).matcher(t);
        if (m.matches()) return Integer.parseInt(m.group(1)) * irTypeBytes(m.group(2), sl);
        StructLayout layout = lookupNamedType(sl, t);
        if (layout != null) return layout.size();
        if (t.startsWith("{") && t.endsWith("}"))
            return computeStructLayout(t.substring(1, t.length() - 1), sl).size();
        return (irTypeBits(t) + 7) / 8;
    }

    static String directiveFor(String t) {
        int b = irTypeBytes(t.split("\\s+")[0]);
        return switch (b) {
            case 1 -> "db";
            case 2 -> "dw";
            default -> "dd";
        };
    }

    private static final Pattern PATTERN_STRIP_ALIGN = Pattern.compile(",?\\s*align\\s+\\d+\\s*$");
    private static final Pattern PATTERN_INTTOPTR_LIT = Pattern.compile("inttoptr\\s*\\(i(?:32|64)\\s+(\\d+)\\s+to\\s+ptr\\)");
    private static final Pattern PATTERN_PTRTOINT_CE = Pattern.compile("ptrtoint\\s*\\(\\s*ptr\\s+(.*)\\s+to\\s+(i\\d+)\\s*\\)", Pattern.DOTALL);
    private static final Pattern PATTERN_FIRST_TOK_REST = Pattern.compile("^\\S+\\s+(.*)", Pattern.DOTALL);
    private static final Pattern PATTERN_CSTRING_ARRAY = Pattern.compile("\\[(\\d+)\\s+x\\s+i8\\]\\s+c\"(.*)\"", Pattern.DOTALL);
    private static final Pattern PATTERN_STRIP_META = Pattern.compile("(?:,\\s*!\\S+\\s+!?\\d+)+\\s*$");

    static String stripAlign(String s) {
        if (!s.contains("align")) return s.trim();
        return PATTERN_STRIP_ALIGN.matcher(s).replaceAll("").trim();
    }

    static String stripAttrs(String s) {
        s = s.replaceAll("\\bdereferenceable(?:_or_null)?\\s*\\(\\s*\\d+\\s*\\)", "");
        s = s.replaceAll("\\balign\\s+\\d+\\b", "");
        // clang-22 replaced the bare `nocapture` attribute with `captures(none)` /
        // `captures(...)`; strip the whole parenthesised form.
        s = s.replaceAll("\\bcaptures\\s*\\([^)]*\\)", "");
        // clang-22 value-range and initializes attributes. `initializes((0, 4))` nests
        // parentheses and `range(i8 0, 2)` contains a comma; if either survives, the
        // parameter type is unrecognized and later arguments get the wrong stack offsets.
        s = s.replaceAll("\\brange\\s*\\([^)]*\\)", "");
        s = s.replaceAll("\\binitializes\\s*\\(\\s*(?:\\([^)]*\\)\\s*,?\\s*)+\\)", "");
        s = s.replaceAll("\\b(noundef|zeroext|signext|noalias|readonly|writeonly|nonnull|nocapture|readnone|immarg|inreg|returned|nofree|dead_on_unwind|writable)\\b", "");
        return s.replaceAll("\\s{2,}", " ").trim();
    }

    static OptionalLong parseImmediate(String v) {
        int start = 0, end = v.length();
        while (start < end && v.charAt(start) <= ' ') start++;
        while (end > start && v.charAt(end - 1) <= ' ') end--;
        if (end > start && v.charAt(end - 1) == ',') end--;
        if (start == end) return OptionalLong.empty();
        String s = (start == 0 && end == v.length()) ? v : v.substring(start, end);
        char c0 = s.charAt(0);
        if (c0 == 't') return s.equals("true") ? OptionalLong.of(1) : OptionalLong.empty();
        if (c0 == 'f') return s.equals("false") ? OptionalLong.of(0) : OptionalLong.empty();
        if (c0 == 'n') return s.equals("null") ? OptionalLong.of(0) : OptionalLong.empty();
        if (c0 != '-' && c0 != '+' && (c0 < '0' || c0 > '9')) return OptionalLong.empty();
        try {
            if (s.length() > 2 && c0 == '0' && (s.charAt(1) == 'x' || s.charAt(1) == 'X'))
                return OptionalLong.of(Long.parseLong(s.substring(2), 16));
            return OptionalLong.of(Long.parseLong(s));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }

    static boolean isZeroInit(String init) {
        String s = init.trim();
        if (s.equals("null") || s.equals("zeroinitializer") || s.equals("0") || s.equals("ptr null")) return true;
        if (Pattern.compile("i\\d+\\s+0$").matcher(s).matches()) return true;
        Matcher m = Pattern.compile("\\[(\\d+)\\s+x\\s+(\\S+)\\]\\s+(zeroinitializer|\\[(.+)\\])", Pattern.DOTALL).matcher(s);
        if (m.matches()) {
            if ("zeroinitializer".equals(m.group(3))) return true;
            List<String> vals = parseInitList(m.group(4), m.group(2));
            return vals.stream().allMatch(x -> x.trim().equals("0"));
        }

        return false;
    }

    static List<String> parseInitList(String s, String elemType) {
        List<String> result = new ArrayList<>();
        int depth = 0;
        StringBuilder cur = new StringBuilder();
        for (char ch : s.toCharArray()) {
            if (ch == '[' || ch == '{') { depth++; cur.append(ch); }
            else if (ch == ']' || ch == '}') { depth--; cur.append(ch); }
            else if (ch == ',' && depth == 0) { result.add(cur.toString().trim()); cur.setLength(0); }
            else cur.append(ch);
        }

        if (!cur.toString().isBlank()) result.add(cur.toString().trim());
        List<String> values = new ArrayList<>();
        for (String item : result) {
            Matcher m = Pattern.compile("^\\S+\\s+(.*)").matcher(item.trim());
            values.add(m.matches() ? m.group(1).trim() : item.trim());
        }

        return values;
    }

    /** Decode LLVM IR string-literal escapes (\XX two-digit hex, and \\ ) into
     *  raw characters. LLVM emits every non-printable/special byte in an inline-asm
     *  string as \XX -- most importantly \09 (tab) and \0A (newline) that appear when
     *  the C source uses tabs to lay out asm. asl treats the raw tab as whitespace, but
     *  chokes on a literal backslash sequence, so this must run before the asm passes
     *  through verbatim. A lone backslash not followed by two hex digits (or another
     *  backslash) is left as-is. */
    static String unescapeLlvmString(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(i + 1);
                if (n == '\\') { out.append('\\'); i += 1; continue; }
                if (i + 2 < s.length()
                        && isHexDigit(n) && isHexDigit(s.charAt(i + 2))) {
                    out.append((char) Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                    continue;
                }
            }

            out.append(c);
        }

        return out.toString();
    }

    static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    static String irValLiteral(String v, String irType) {
        v = v.trim();
        if (v.isEmpty()) return v;
        char c0 = v.charAt(0);
        if (c0 == '@') return "_" + v.substring(1);
        if (c0 == 'i' && v.startsWith("inttoptr")) {
            Matcher m = PATTERN_INTTOPTR_LIT.matcher(v);
            if (m.matches()) return String.valueOf(Long.parseLong(m.group(1)));
        }
        if (v.equals("null") || v.equals("zeroinitializer")) return "0";
        OptionalLong n = parseImmediate(v);
        if (n.isPresent()) {
            long val = n.getAsLong();
            if (val < 0) {
                int bits = irTypeBits(irType);
                if (bits < 64) val = val & ((1L << bits) - 1);
                else val = val;
            }

            return String.valueOf(val);
        }

        return v;
    }

    // Format an address for AS assembler: use hex if > 9
    static String fmtAddr(int addr) {
        if (addr > 9) return String.format("0%xh", addr);
        return String.valueOf(addr);
    }

    static String fmtImm(long v) {
        if (v < 0 || v > 9) return String.format("0%xh", v & 0xFFFFFFFFL);
        return String.valueOf(v);
    }

    // =========================================================================
    // IR Parser

    // =========================================================================

    static class ParseResult {
        List<GlobalVar>   globals   = new ArrayList<>();
        List<IrFunction>  functions = new ArrayList<>();
        List<String>      declares  = new ArrayList<>();
        // struct name -> computed layout (field byte offsets + total size)
        Map<String, StructLayout> structLayouts = new LinkedHashMap<>();
    }

    /** Field byte offsets and total size for a struct, under target alignment rules. */

    record StructLayout(int[] fieldOffsets, int size, int alignment, String[] fieldTypes) {
        StructLayout(int[] fieldOffsets, int size) { this(fieldOffsets, size, 4, new String[0]); }
        StructLayout(int[] fieldOffsets, int size, int alignment) { this(fieldOffsets, size, alignment, new String[0]); }
    }

    static StructLayout computeStructLayout(String fieldTypesStr) {
        return computeStructLayout(fieldTypesStr, null);
    }

    static int irTypeAlignment(String type, Map<String, StructLayout> layouts) {
        String t = type.trim();
        Matcher array = Pattern.compile("\\[\\d+\\s+x\\s+(.+)\\]", Pattern.DOTALL).matcher(t);
        if (array.matches()) return irTypeAlignment(array.group(1), layouts);
        StructLayout layout = lookupNamedType(layouts, t);
        if (layout != null) return layout.alignment();
        if (t.startsWith("{") && t.endsWith("}"))
            return computeStructLayout(t.substring(1, t.length() - 1), layouts).alignment();
        return Math.min(Math.max(irTypeBytes(t, layouts), 1), 4);
    }

    static StructLayout computeStructLayout(String fieldTypesStr, Map<String, StructLayout> layouts) {
        List<String> fields = splitTopLevel(fieldTypesStr);
        int[] offsets = new int[fields.size()];
        String[] types = new String[fields.size()];
        int off = 0, maxAlign = 1;
        for (int i = 0; i < fields.size(); i++) {
            String ft = fields.get(i).trim();
            types[i] = ft;
            int sz    = irTypeBytes(ft, layouts);
            int align = irTypeAlignment(ft, layouts);
            if (align > maxAlign) maxAlign = align;
            if (off % align != 0) off += align - (off % align);
            offsets[i] = off;
            off += sz;
        }
        if (maxAlign > 1 && off % maxAlign != 0) off += maxAlign - (off % maxAlign);
        return new StructLayout(offsets, off, maxAlign, types);
    }

    static ParseResult parseIR(String text) {
        ParseResult pr = new ParseResult();
        String[] lines = text.split("\r?\n");
        Map<String, String> pendingTypes = new LinkedHashMap<>();
        Pattern namedTypeDef = Pattern.compile("%(struct|union)\\.([\\w.]+)\\s*=\\s*type\\s+\\{(.*)\\}");
        Pattern namedTypeRef = Pattern.compile("%(?:struct|union)\\.[\\w.]+");
        for (String raw : lines) {
            Matcher definition = namedTypeDef.matcher(raw.strip());
            if (definition.matches()) {
                String key = "%" + definition.group(1) + "." + definition.group(2);
                pendingTypes.put(key, definition.group(3));
            }
        }
        while (!pendingTypes.isEmpty()) {
            int before = pendingTypes.size();
            for (String key : new ArrayList<>(pendingTypes.keySet())) {
                String fields = pendingTypes.get(key);
                Matcher dependency = namedTypeRef.matcher(fields);
                boolean ready = true;
                while (dependency.find()) if (!pr.structLayouts.containsKey(dependency.group())) ready = false;
                if (ready) {
                    StructLayout layout = computeStructLayout(fields, pr.structLayouts);
                    pr.structLayouts.put(key, layout);
                    if (key.startsWith("%struct.")) pr.structLayouts.put(key.substring(8), layout);
                    else if (key.startsWith("%union.")) pr.structLayouts.putIfAbsent(key.substring(7), layout);
                    pendingTypes.remove(key);
                }
            }
            if (pendingTypes.size() == before)
                throw new IllegalArgumentException("Unresolved by-value struct/union types: " + pendingTypes.keySet());
        }
        int i = 0;
        while (i < lines.length) {
            String line = lines[i].strip();
            if (namedTypeDef.matcher(line).matches()) {
                i++; continue;
            }

            // Global variable/constant. clang -O3 inserts linkage / attribute
            // keywords between "=" and the global|constant keyword, e.g.
            //   @map = dso_local local_unnamed_addr global ptr null, align 8
            //   @levels = external local_unnamed_addr constant [...]
            // Skip any run of such keywords (dso_local, local_unnamed_addr,
            // external, internal, private, unnamed_addr, thread_local, ...).
            Matcher mGlob = Pattern.compile(
                "@(\\S+)\\s*=\\s*"
                + "(?:(?:dso_local|dso_preemptable|external|internal|private|weak|"
                + "linkonce(?:_odr)?|common|appending|available_externally|extern_weak|"
                + "local_unnamed_addr|unnamed_addr|thread_local(?:\\([^)]*\\))?|"
                + "hidden|protected|default)\\s+)*"
                + "(global|constant)\\s+(.+)").matcher(line);
            if (mGlob.matches()) {
                String name = mGlob.group(1);
                String kind = mGlob.group(2);
                String rest = mGlob.group(3);
                // `external` / `extern_weak` / `available_externally` globals are
                // DECLARATIONS only â€" the definition (and its data) lives in another
                // module. Emitting them here would double-define the symbol at link
                // time and, since they carry only a type (no initializer), produce
                // garbage data. Skip them; the linker resolves the reference.
                boolean isExternal = Pattern.compile(
                    "@\\S+\\s*=\\s*(?:\\w+\\s+)*?(?:external|extern_weak|available_externally)\\b")
                    .matcher(line).find();
                if (isExternal) { i++; continue; }
                // Collect continuation lines for multi-line arrays.
                // Skip continuation for c"..." byte blobs: their raw binary content
                // can contain literal '[' and ']' bytes that fool the bracket counter.
                StringBuilder full = new StringBuilder(rest);
                if (!rest.contains("c\"")) {
                    while (countChar(full.toString(), '[') > countChar(full.toString(), ']')
                        || countChar(full.toString(), '{') > countChar(full.toString(), '}')) {
                        i++;
                        if (i >= lines.length) break;
                        full.append(' ').append(lines[i].strip());
                    }
                }

                String fullStr = full.toString().trim();
                Matcher mAlign = Pattern.compile(",?\\s*align\\s+(\\d+)\\s*$").matcher(fullStr);
                int globalAlign = mAlign.find() ? Integer.parseInt(mAlign.group(1)) : 1;
                String init = stripAlign(fullStr);
                pr.globals.add(new GlobalVar(name, kind, init, globalAlign));
                i++; continue;
            }

            // External declare
            Matcher mDecl = Pattern.compile("declare\\s+\\S+\\s+@(\\S+)\\(").matcher(line);
            if (mDecl.find()) {
                pr.declares.add(mDecl.group(1));
                i++; continue;
            }

            // Function definition. The param list is captured with a GREEDY (.*)
            // that backtracks to the last ')' before the trailing attributes/brace â€"
            // NOT "[^)]*", which would stop at the first ')' inside a parenthesised
            // param attribute such as clang-22's `captures(none)` and silently
            // truncate the parameter list.
            Matcher mFunc = Pattern.compile("define\\s+(?:dso_local\\s+)?(.+?)\\s+@(\\S+)\\((.*)\\)\\s*(?:[A-Za-z_][\\w()]*\\s+)*(?:#\\d+\\s*)*\\{?\\s*$").matcher(line);
            if (mFunc.find()) {
                String retType = mFunc.group(1);
                String fname   = mFunc.group(2);
                String params  = mFunc.group(3);
                List<String> bodyLines = new ArrayList<>();
                int braceDepth = 0;
                while (i < lines.length) {
                    String l = lines[i];
                    for (char c : l.toCharArray()) {
                        if (c == '{') braceDepth++;
                        if (c == '}') braceDepth--;
                    }

                    bodyLines.add(l);
                    i++;
                    if (braceDepth == 0) break;
                }

                pr.functions.add(new IrFunction(fname, retType, params, bodyLines));
                continue;
            }

            i++;
        }

        return pr;
    }

    static int countChar(String s, char c) {
        int n = 0;
        for (char ch : s.toCharArray()) if (ch == c) n++;
        return n;
    }

    // =========================================================================
    // Globals emitter

    // =========================================================================
    static void emitGlobals(List<GlobalVar> globals, List<String> out, String moduleName,
                            Map<String, StructLayout> structLayouts) {
        List<GlobalVar> constants   = globals.stream().filter(g -> g.kind().equals("constant")).toList();
        List<GlobalVar> variables   = globals.stream().filter(g -> g.kind().equals("global")).toList();
        List<GlobalVar> zeroVars    = variables.stream().filter(g -> isZeroInit(g.init())).toList();
        List<GlobalVar> nonZeroVars = variables.stream().filter(g -> !isZeroInit(g.init())).toList();
        // RAM variables: RAMDB/RAMDW/RAMDD/RAMBUF macros (from HARDWARE.INC)
        if (!zeroVars.isEmpty() || !nonZeroVars.isEmpty()) {
            out.add("START_OF_RAM\tEVAL\t_MAINRAM");
            int ramOff = 0;
            for (GlobalVar g : zeroVars) {
                if (g.align() >= 16) {
                    int pad = (g.align() - (ramOff % g.align())) % g.align();
                    if (pad > 0) {
                        out.add("START_OF_RAM\tEVAL\tSTART_OF_RAM+" + pad);
                        ramOff += pad;
                    }
                }
                int sz = initSize(g.init(), structLayouts);
                if (sz > 4 || (sz != 1 && sz != 2 && sz != 4)) {
                    out.add("\tRAMBUF\t_" + g.name() + ", " + sz);
                } else {
                    out.add("\t" + ramMacro(sz) + "\t_" + g.name());
                }
                ramOff += sz;
            }

            for (GlobalVar g : nonZeroVars) {
                if (g.align() >= 16) {
                    int pad = (g.align() - (ramOff % g.align())) % g.align();
                    if (pad > 0) {
                        out.add("START_OF_RAM\tEVAL\tSTART_OF_RAM+" + pad);
                        ramOff += pad;
                    }
                }
                int sz = initSize(g.init(), structLayouts);
                if (sz > 4 || (sz != 1 && sz != 2 && sz != 4)) {
                    out.add("\tRAMBUF\t_" + g.name() + ", " + sz);
                } else {
                    out.add("\t" + ramMacro(sz) + "\t_" + g.name());
                }
                ramOff += sz;
            }

            out.add("");
        }

        // ROM constants: labeled data placed at cart ROM base
        if (!constants.isEmpty()) {
            out.add("; ---- ROM constants ----");
            out.add("\torg\t0200000h");
            for (GlobalVar g : constants) {
                if (g.align() >= 16) out.add("\talign\t" + g.align());
                out.add("_" + g.name() + ":");
                emitInitializer(g.init(), out, structLayouts);
            }

            out.add("");
        }
    }

    /** Choose the appropriate RAM macro for a scalar variable. */
    static String ramMacro(int sz) {
        if (sz == 1) return "RAMDB";
        if (sz == 2) return "RAMDW";
        return "RAMDD"; // 4 bytes
    }

    static int initSize(String init, Map<String, StructLayout> sl) {
        String s = init.trim();
        if (s.startsWith("[")) {
            int depth = 0, end = -1;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '[') depth++;
                else if (c == ']' && --depth == 0) { end = i; break; }
            }
            if (end > 0) return irTypeBytes(s.substring(0, end + 1), sl);
        }
        Matcher m = Pattern.compile("^(%(?:struct|union)\\.[\\w.]+|\\S+)\\s*").matcher(s);
        if (m.find()) return irTypeBytes(m.group(1), sl);
        return 2;
    }

    static int initSize(String init) {
        return initSize(init, null);
    }

    static void emitInitializer(String initStr, List<String> out,
                                Map<String, StructLayout> structLayouts) {
        String s = stripAlign(initStr.trim());
        // String literal: [N x i8] c"..."
        Matcher mStr = Pattern.compile("\\[(\\d+)\\s+x\\s+i8\\]\\s+c\"(.*)\"", Pattern.DOTALL).matcher(s);
        if (mStr.matches()) {
            emitByteChunks(decodeCString(mStr.group(2)), out);
            return;
        }

        Matcher mStruct = Pattern.compile("(%(?:struct|union)\\.[\\w.]+)\\s*(\\{.+\\})", Pattern.DOTALL).matcher(s);
        if (mStruct.matches()) {
            emitStructInstance(mStruct.group(1), mStruct.group(2), out, structLayouts);
            return;
        }

        // Anonymous struct with an explicit inline type: "{ T1, T2, ... } { V1, V2, ... }"
        // clang-22 emits aggregate globals this way (vs clang-18's named `%struct.NAME
        // { ... }`). The inline type carries explicit padding fields ([N x i8]), so
        // emitting each value field in order reproduces the exact byte layout â€" no
        // struct-layout table needed. Detect a leading balanced {..} (the type)
        // FOLLOWED by another {..} (the value); flatten the value's fields.
        if (s.startsWith("{")) {
            int typeEnd = matchBrace(s, 0);
            if (typeEnd > 0) {
                String afterType = s.substring(typeEnd + 1).trim();
                if (afterType.startsWith("{") && afterType.endsWith("}")) {
                    String values = afterType.substring(1, afterType.length() - 1).trim();
                    for (String field : splitTopLevel(values)) {
                        emitInitializer(field.trim(), out, structLayouts);
                    }

                    return;
                }
            }
        }

        // Bare struct literal: { fields }
        if (s.startsWith("{")) {
            emitStructInstance("", s, out, structLayouts);
            return;
        }

        // Packed anonymous struct: "<{ T1, T2, ... }> <{ V1, V2, ... }>"
        // No padding, no alignment â€" each field is a standalone initializer
        // (typically an array of scalars). Flatten each field in order.
        if (s.startsWith("<{")) {
            int typeEnd = findPackedStructEnd(s, 0);
            if (typeEnd > 0) {
                String afterType = s.substring(typeEnd + 1).trim();  // skip past "}>"
                if (afterType.startsWith("<{")) {
                    int valEnd = findPackedStructEnd(afterType, 0);
                    if (valEnd > 0) {
                        String values = afterType.substring(2, valEnd - 1).trim(); // strip "<{" ... "}>"
                        for (String field : splitTopLevel(values)) {
                            emitInitializer(field, out, structLayouts);
                        }

                        return;
                    }
                }
            }
        }

        // Array: [N x T] zeroinitializer or [...]
        // Handles nested arrays such as [71 x [4028 x i16]] by flattening to a
        // single sequence of scalar values of the innermost element type.
        // Also handles arrays of named or anonymous structs.
        String[] hdr = parseArrayHeader(s);
        if (hdr != null) {
            int    count    = Integer.parseInt(hdr[0]);
            String elemType = hdr[1];
            String body     = hdr[2];
            String scalarType = innermostElemType(elemType);
            if ("zeroinitializer".equals(body)) {
                emitZeroBytes(count * irTypeBytes(elemType, structLayouts), out);
            } else if (elemType.startsWith("%struct.") || elemType.startsWith("%union.") || elemType.startsWith("{")) {
                String sName = (elemType.startsWith("%struct.") || elemType.startsWith("%union.")) ? elemType : "";
                // clang writes an all-zero element as a bare `zeroinitializer` (no braces),
                // which the brace-based instance splitter cannot see: walk the elements in
                // order so the table keeps its length and the later entries their offsets.
                for (String element : splitTopLevel(body)) {
                    if (element.trim().endsWith("zeroinitializer")) {
                        emitZeroBytes(irTypeBytes(elemType, structLayouts), out);
                        continue;
                    }
                    for (String inst : splitStructInstances(element)) {
                        emitStructInstance(sName, inst, out, structLayouts);
                    }
                }

            } else {
                List<String> items = flattenArrayItems(elemType, body);
                emitDataChunks(directiveFor(scalarType), items, scalarType, out);
            }

            return;
        }

        // Scalar: 'type value' or 'ptr @sym'
        String[] parts = s.split("\\s+", 2);
        if (parts.length == 2) {
            String t = parts[0];
            String v = stripAlign(parts[1]);
            out.add("\t" + directiveFor(t) + " " + irValLiteral(v, t));
            return;
        }

        out.add("\t; unhandled initializer: " + s);
    }

    /** Decode an LLVM `c"..."` byte-string body (with \XX hex escapes) into byte
     *  values. Shared by the top-level string initializer and the nested-array
     *  ([N x i8] c"...") element path. */
    static List<Integer> decodeCString(String raw) {
        List<Integer> bytes = new ArrayList<>();
        for (char value : unescapeLlvmString(raw).toCharArray()) {
            bytes.add((int) value);
        }

        return bytes;
    }

    static void emitByteChunks(List<Integer> bytes, List<String> out) {        for (int i = 0; i < bytes.size(); i += 16) {
            List<Integer> chunk = bytes.subList(i, Math.min(i + 16, bytes.size()));
            out.add("\tdb " + chunk.stream().map(String::valueOf).collect(Collectors.joining(", ")));
        }
    }

    static void emitZeroBytes(int count, List<String> out) {
        List<Integer> zeros = new ArrayList<>(Collections.nCopies(count, 0));
        emitByteChunks(zeros, out);
    }

    static void emitDataChunks(String dir, List<String> items, String elemType, List<String> out) {
        for (int i = 0; i < items.size(); i += 8) {
            List<String> chunk = new ArrayList<>();
            for (int j = i; j < Math.min(i + 8, items.size()); j++) {
                chunk.add(irValLiteral(items.get(j), elemType));
            }

            out.add("\t" + dir + " " + String.join(", ", chunk));
        }
    }

    /**
     * Parse an array initializer header "[N x T] BODY" where T itself may be a
     * nested "[M x U]" and BODY is either "zeroinitializer" or "[ ... ]".
     * Returns {countStr, elemType, body} on success, or null if s is not an
     * array initializer. Bracket-aware â€" unlike a plain regex, this correctly
     * accepts an element type that contains further "[...]".
     */
    static String[] parseArrayHeader(String s) {
        s = s.trim();
        if (s.isEmpty() || s.charAt(0) != '[') return null;
        // Find matching ']' for the type prefix
        int depth = 0, end = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '[') depth++;
            else if (c == ']') {
                depth--;
                if (depth == 0) { end = i; break; }
            }
        }

        if (end < 0) return null;
        String type = s.substring(1, end).trim();           // "N x T"
        Matcher mt = Pattern.compile("(\\d+)\\s+x\\s+(.+)", Pattern.DOTALL).matcher(type);
        if (!mt.matches()) return null;
        String count    = mt.group(1);
        String elemType = mt.group(2).trim();
        String rest     = s.substring(end + 1).trim();
        if (rest.equals("zeroinitializer")) {
            return new String[]{count, elemType, "zeroinitializer"};
        }

        if (rest.startsWith("[") && rest.endsWith("]")) {
            return new String[]{count, elemType, rest.substring(1, rest.length() - 1).trim()};
        }

        return null;
    }

    /** Innermost scalar element type of a (possibly nested) array type. */
    static String innermostElemType(String t) {
        t = t.trim();
        while (t.startsWith("[")) {
            String[] hdr = parseArrayHeader(t + " zeroinitializer");
            if (hdr == null) break;
            t = hdr[1];
        }

        return t;
    }

    /**
     * Flatten a (possibly nested) array initializer body into a flat list of
     * scalar-typed value strings. `elemType` is the type of each element of
     * the outer body â€" it may itself be "[M x U]", in which case each element
     * is recursively flattened.
     */
    static List<String> flattenArrayItems(String elemType, String body) {
        // Split top-level (respecting [] and {} nesting).
        List<String> rawItems = splitTopLevel(body);
        // If elemType is not an array, strip the leading type token from each
        // item (same convention as parseInitList) and return.
        if (!elemType.trim().startsWith("[")) {
            List<String> values = new ArrayList<>(rawItems.size());
            for (String item : rawItems) {
                String t = item.trim();
                int sp = -1;
                for (int k = 0; k < t.length(); k++) {
                    if (Character.isWhitespace(t.charAt(k))) { sp = k; break; }
                }
                values.add(sp >= 0 ? t.substring(sp + 1).trim() : t);
            }

            return values;
        }

        // Nested array elements. Each item is itself "[M x U] [...]" or
        // "[M x U] zeroinitializer" or the string-literal form "[M x i8] c"..."" â€"
        // recurse / decode.
        List<String> out = new ArrayList<>();
        for (String item : rawItems) {
            String it = item.trim();
            // String-literal element: [N x i8] c"..." â€" decode to byte values.
            if (it.contains("c\"")) {
                Matcher mS = PATTERN_CSTRING_ARRAY.matcher(it);
                if (mS.matches()) {
                    for (int b : decodeCString(mS.group(2))) out.add(String.valueOf(b));
                    continue;
                }
            }

            String[] hdr = parseArrayHeader(it);
            if (hdr == null) {
                // Shouldn't happen for well-formed IR; fall back to a raw token.
                out.add(it);
                continue;
            }

            int    innerCount = Integer.parseInt(hdr[0]);
            String innerType  = hdr[1];
            String innerBody  = hdr[2];
            if ("zeroinitializer".equals(innerBody)) {
                String scalarType = innermostElemType(innerType);
                int totalScalars  = innerCount * (irTypeBytes(innerType) / Math.max(1, irTypeBytes(scalarType)));
                for (int k = 0; k < totalScalars; k++) out.add("0");
            } else {
                out.addAll(flattenArrayItems(innerType, innerBody));
            }
        }

        return out;
    }

    /** Split a comma-separated list at top level, respecting [] and {} nesting.
     *  `c"..."` blobs are skipped verbatim: they may contain commas and brackets. */
    static List<String> splitTopLevel(String s) {
        List<String> result = new ArrayList<>();
        int depth = 0;
        boolean inStr = false;
        StringBuilder cur = new StringBuilder();
        for (char ch : s.toCharArray()) {
            if (inStr) {
                cur.append(ch);
                // LLVM escapes a quote inside c"..." as \22, so a bare '"' always ends it.
                if (ch == '"') inStr = false;
            }
            else if (ch == '"') { inStr = true; cur.append(ch); }
            else if (ch == '[' || ch == '{') { depth++; cur.append(ch); }
            else if (ch == ']' || ch == '}') { depth--; cur.append(ch); }
            else if (ch == ',' && depth == 0) { result.add(cur.toString().trim()); cur.setLength(0); }
            else cur.append(ch);
        }

        if (!cur.toString().isBlank()) result.add(cur.toString().trim());
        return result;
    }

    /**
     * Given s[start..start+1] == "<{", return the index of the '>' that
     * closes the matching "}>", tracking [] and {} depth. Returns -1 if
     * unmatched.
     */

    /** Index of the '}' matching the '{' at position `start` (brackets/braces
     *  nested), or -1 if unbalanced / not a '{'. */
    static int matchBrace(String s, int start) {
        if (start >= s.length() || s.charAt(start) != '{') return -1;
        int depth = 0;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{' || c == '[') depth++;
            else if (c == '}' || c == ']') { if (--depth == 0) return i; }
        }

        return -1;
    }

    static int findPackedStructEnd(String s, int start) {
        if (start + 1 >= s.length() || s.charAt(start) != '<' || s.charAt(start + 1) != '{') return -1;
        int depth = 0;
        boolean quoted = false;
        for (int i = start + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quoted && c == '\\') { i++; continue; }
            if (c == '"') { quoted = !quoted; continue; }
            if (quoted) continue;
            if (c == '{' || c == '[') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0 && i + 1 < s.length() && s.charAt(i + 1) == '>') return i + 1;
            } else if (c == ']') depth--;
        }

        return -1;
    }

    /**
     * Split a comma-separated list of struct instances like
     * "%struct.FOO { i8 1, i8 2, ptr @BAR }, %struct.FOO { ... }"
     * into individual "{ ... }" bodies, respecting brace depth.
     */
    static List<String> splitStructInstances(String body) {
        List<String> result = new ArrayList<>();
        int depth = 0;
        int start = -1;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '{') {
                if (depth == 0) start = i;
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && start >= 0) {
                    result.add(body.substring(start, i + 1).trim());
                    start = -1;
                }
            }
        }

        return result;
    }

    /**
     * Emit a single struct instance `{ field, field, ... }` for a named struct.
     * When a StructLayout is available the fields are emitted with explicit padding
     * (`ds N`) between them so the target (NGPC) memory layout is exact.
     * Unknown structs fall back to emitting each field with its declared type and
     * no padding.
     */
    static void emitStructInstance(String structName, String braceExpr, List<String> out,
                                   Map<String, StructLayout> structLayouts) {
        // Strip outer braces
        String inner = braceExpr.trim();
        if (inner.startsWith("{")) inner = inner.substring(1);
        if (inner.endsWith("}"))   inner = inner.substring(0, inner.length() - 1);
        inner = inner.trim();
        // Parse typed fields:  "i8 48, i8 48, ptr @LEVEL0_MAP"  etc.
        List<String[]> fields = parseTypedFields(inner); // each entry: [type, value]
        // Bare literal struct (structName == "") has no named %struct type, so no
        // precomputed layout is available and the field list carries whatever padding
        // the *host* compiler baked in. clang-18 emits a named %struct.LEVEL and the
        // layout comes from computeStructLayout; clang-22 instead inlines the struct as
        // a literal aggregate with explicit host padding, e.g.
        //   { i8, i8, [6 x i8], ptr }   (x86-64: ptr 8-byte aligned -> 6-byte filler)
        // That 6-byte filler is host-specific and wrong for the TLCS900 (4-byte ptr).
        // Drop the zero-initialized [N x i8] filler fields and let the transpiler's own
        // target-correct layout rule (computeStructLayout) place the real fields, so both
        // clang versions produce identical output that agrees with the named-struct GEP
        // offsets used on the code side (main.ll).
        StructLayout sl = lookupNamedType(structLayouts, structName);
        if (sl == null && (structName == null || structName.isEmpty()) && !fields.isEmpty()) {
            List<String[]> real = new ArrayList<>();
            boolean strippedPad = false;
            for (String[] f : fields) {
                if (isPaddingField(f[0], f[1])) { strippedPad = true; continue; }
                real.add(f);
            }
            if (strippedPad && !real.isEmpty()) {
                fields = real;
                String fieldTypes = fields.stream().map(f -> f[0])
                                          .collect(java.util.stream.Collectors.joining(", "));
                sl = computeStructLayout(fieldTypes, structLayouts);
            }
        }
        if (sl != null && fields.size() == sl.fieldOffsets().length) {
            int cursor = 0;
            for (int i = 0; i < fields.size(); i++) {
                int targetOff = sl.fieldOffsets()[i];
                if (targetOff > cursor) {
                    out.add("\tds " + (targetOff - cursor) + "\t; alignment padding");
                    cursor = targetOff;
                }
                String type = fields.get(i)[0], val = fields.get(i)[1];
                emitInitializer(type + " " + val, out, structLayouts);
                cursor += irTypeBytes(type, structLayouts);
            }
            if (sl.size() > cursor) {
                out.add("\tds " + (sl.size() - cursor) + "\t; trailing padding");
            }
            return;
        }

        // Generic fallback: emit each field with its natural directive (no padding)
        for (String[] f : fields) {
            emitInitializer(f[0] + " " + f[1], out, structLayouts);
        }
    }

    /**
     * True for a compiler-inserted alignment-padding field: an [N x i8] array whose
     * value is all-zero (`zeroinitializer`, an empty aggregate, or an explicit list of
     * `i8 0`). Such fields exist only to reproduce the *host* ABI's alignment and must
     * be dropped so the target layout can be recomputed. A non-zero i8 array is a real
     * data member (e.g. an embedded char buffer) and is preserved.
     */
    static boolean isPaddingField(String type, String val) {
        String t = type.trim();
        if (!t.matches("\\[\\d+\\s*x\\s*i8\\]")) return false;
        String v = val == null ? "" : val.trim();
        if (v.equals("zeroinitializer") || v.isEmpty()) return true;
        if (v.startsWith("[") && v.endsWith("]")) {
            String body = v.substring(1, v.length() - 1).trim();
            if (body.equals("zeroinitializer")) return true;
            for (String item : splitTopLevel(body)) {
                if (!item.trim().matches("i8\\s+0")) return false;
            }

            return true;
        }


        return false;
    }

    /** Parse "type val, type val, ..." respecting nested parens/brackets. */
    static List<String[]> parseTypedFields(String s) {
        List<String[]> result = new ArrayList<>();
        List<String> tokens = splitCommaDepth(s);
        for (String tok : tokens) {
            tok = tok.trim();
            int sp = 0, depth = 0;
            while (sp < tok.length()) {
                char c = tok.charAt(sp);
                if (c == '[' || c == '{' || c == '<' || c == '(') depth++;
                else if (c == ']' || c == '}' || c == '>' || c == ')') depth--;
                else if (c == ' ' && depth == 0) break;
                sp++;
            }

            if (sp >= tok.length()) continue;
            String type = tok.substring(0, sp).trim();
            String val  = tok.substring(sp + 1).trim();
            // Strip attribute keywords
            val = val.replaceAll("^(noundef|zeroext|signext)\\s+", "").trim();
            result.add(new String[]{type, val});
        }

        return result;
    }

    static List<String> splitCommaDepth(String s) {
        List<String> result = new ArrayList<>();
        int depth = 0;
        StringBuilder cur = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '(' || c == '[' || c == '{') { depth++; cur.append(c); }
            else if (c == ')' || c == ']' || c == '}') { depth--; cur.append(c); }
            else if (c == ',' && depth == 0) { result.add(cur.toString().trim()); cur.setLength(0); }
            else cur.append(c);
        }

        if (!cur.toString().isBlank()) result.add(cur.toString().trim());
        return result;
    }

    static boolean isHexChar(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    // =========================================================================
    // Call-argument parser

    // =========================================================================

    record Arg(String type, String val) {}
    static List<Arg> parseCallArgs(String argsStr) {
        if (argsStr == null || argsStr.isBlank()) return List.of();
        List<String> parts = new ArrayList<>();
        int depth = 0;
        StringBuilder cur = new StringBuilder();
        for (char ch : argsStr.toCharArray()) {
            if (ch == '(' || ch == '[') { depth++; cur.append(ch); }
            else if (ch == ')' || ch == ']') { depth--; cur.append(ch); }
            else if (ch == ',' && depth == 0) { parts.add(cur.toString().trim()); cur.setLength(0); }
            else cur.append(ch);
        }

        if (!cur.toString().isBlank()) parts.add(cur.toString().trim());
        List<Arg> result = new ArrayList<>();
        for (String part : parts) {
            part = part.trim();
            Matcher m = Pattern.compile("^(\\S+)\\s+(.*)$", Pattern.DOTALL).matcher(part);
            String argType, rest;
            if (m.matches()) {
                argType = stripAttrs(m.group(1));
                // Strip any parameter attributes (noundef, nonnull, align N,
                // dereferenceable(N), ...) that clang -O3 places between the type
                // and the actual value operand.
                rest = stripAttrs(m.group(2)).trim();
            } else {
                argType = "i32";
                rest = part;
            }

            result.add(new Arg(argType, rest.trim()));
        }

        return result;
    }

    // WORKAROUND: StringBuilder.toString() is a method, not a field
    // (Fix the parseCallArgs method's compilation error)

    // =========================================================================
    // Function Translator

    // =========================================================================

    static class FuncTranslator {
        // Module-wide set of `equ` symbols already emitted. asl makes `equ` global,
        // so the same hardware-constant equ appearing in several inline-asm functions
        // (e.g. _TILERAM in both hc_load and mp_load) would be a "symbol double
        // defined" error. Emit each symbol's equ once; skip later identical ones.

        static final Map<String, String> emittedEqu = new HashMap<>();
        final IrFunction func;
        final Set<String> globalNames;
        final Map<String, StructLayout> structLayouts;
        final String bbPrefix; // per-function BB label prefix, e.g. ".Lbb_main_"
        final boolean regChain;
        // slot name → [frameOffset, sizeBytes]
        final Map<String, int[]> slots = new LinkedHashMap<>();
        int frameSize = 0;
        int escapedFrameBytes = 0;
        final Set<String> allocaSlots = new LinkedHashSet<>();
        final Set<String> escapingAllocaNames = new LinkedHashSet<>();
        record DeferredCallLoad(String irType, String src) {}
        final Map<String, DeferredCallLoad> deferredCallLoads = new LinkedHashMap<>();
        final List<String> out = new ArrayList<>();
        boolean suppressAddressRecurrences;
        int intrinLabelCtr = 0;   // unique suffix for intrinsic-lowering local labels
        // Tracks which SSA slot (name) is currently live in XWA/WA/A after the
        // last storeWAtoSlot. Cleared at every basic-block boundary (label emit)
        // and whenever a non-WA register is loaded into WA by a different source.
        // Allows loadToWA to skip a redundant reload when the value is already there.
        String waSlotName = null;   // slot whose value is currently in WA/XWA
        int    waSlotBits = 0;
        int    memLoopSeq = 0;      // unique-label counter for memfill/memcopy loops
        int    divSeq = 0;          // unique-label counter for inline hardware divide fallbacks
        String xhlSlotName = null;  // slot whose value is currently in XHL
        // When a GEP whose result is xhlOnly has its base in XHL and its
        // (possibly pre-scaled) index still live in XWA — i.e. the `add xhl,xwa`
        // was deliberately NOT emitted — this holds the GEP result name.
        // The immediately-following consuming load/store then emits `(xhl+wa)` directly.
        // Cleared with xhlSlotName at the BB boundary and on any WA/XWA write in emit().
        String xhlIndexPending = null;
        record DeferredExt(String op, String srcType, String src) {}
        final Map<String, DeferredExt> deferredExt = new HashMap<>();
        final Map<String, String> phiRegAlias = new HashMap<>();
        boolean isSimpleLeafFunction = false;

        String canonicalRegName(String name) {
            return name == null ? null : phiRegAlias.getOrDefault(name, name);
        }

        private Map<String, String> irDefRhs;
        /** Returns (knownZero << 8) | knownOne for an i8 LLVM SSA value or constant. */
        int knownBitsI8(String val, int depth) {
            if (val == null || depth > 8) return 0;
            String v = val.trim();
            OptionalLong imm = parseImmediate(v);
            if (imm.isPresent()) {
                int c = (int) (imm.getAsLong() & 0xffL);
                return (((~c) & 0xff) << 8) | c;
            }
            if (!v.startsWith("%")) return 0;
            if (irDefRhs == null) {
                irDefRhs = new HashMap<>();
                for (String raw : func.body) {
                    String s = raw.trim();
                    if (!s.startsWith("%")) continue;
                    int eq = s.indexOf(" = ");
                    if (eq > 1) irDefRhs.put(s.substring(0, eq).trim(), s.substring(eq + 3).trim());
                }
            }
            String rhs = irDefRhs.get(v);
            if (rhs == null) return 0;
            // Strip trailing metadata (", !dbg ...")
            int meta = rhs.indexOf(", !");
            if (meta >= 0) rhs = rhs.substring(0, meta).trim();
            if (rhs.startsWith("zext i1 ") && rhs.endsWith(" to i8")) return 0xfe << 8;
            Matcher mBin = Pattern.compile("^(and|or|lshr|shl)(?:\\s+(?:disjoint|exact|nuw|nsw))*\\s+i8\\s+([^,]+),\\s*(.+)$").matcher(rhs);
            if (!mBin.matches()) return 0;
            String op = mBin.group(1), a = mBin.group(2).trim(), b = mBin.group(3).trim();
            int ka = knownBitsI8(a, depth + 1);
            int kzA = (ka >>> 8) & 0xff, koA = ka & 0xff;
            if (op.equals("and") || op.equals("or")) {
                int kb = knownBitsI8(b, depth + 1);
                int kzB = (kb >>> 8) & 0xff, koB = kb & 0xff;
                if (op.equals("and")) return ((kzA | kzB) << 8) | (koA & koB);
                return ((kzA & kzB) << 8) | (koA | koB);
            }
            OptionalLong shift = parseImmediate(b);
            if (shift.isEmpty() || shift.getAsLong() < 0 || shift.getAsLong() >= 8) return 0;
            int k = (int) shift.getAsLong();
            if (op.equals("lshr")) {
                int kz = ((kzA >>> k) | (0xff << (8 - k))) & 0xff;
                int ko = (koA >>> k) & 0xff;
                return (kz << 8) | ko;
            }
            int kz = ((kzA << k) | ((1 << k) - 1)) & 0xff;
            int ko = (koA << k) & 0xff;
            return (kz << 8) | ko;
        }

        // SSA names promoted to XBC / XDE / XIX / XIY / XIZ instead of a stack slot.
        // Chosen in prePass: the up-to-five most-accessed alloca slots.
        // All five are callee-saved: push/pop emitted in prologue/epilogue.
        String bcSlotName = null;   // SSA name living in XBC/BC/B (set by prePass)
        String deSlotName = null;   // SSA name living in XDE/DE/E (set by prePass)
        String ixSlotName = null;   // SSA name living in XIX/IX (set by prePass)
        String iySlotName = null;   // SSA name living in XIY/IY (set by prePass)
        String izSlotName = null;   // SSA name living in XIZ/IZ (set by prePass)
        int    bcSlotBits = 32;     // width of the value in XBC
        int    deSlotBits = 32;     // width of the value in XDE
        int    ixSlotBits = 32;     // width of the value in XIX
        int    iySlotBits = 32;     // width of the value in XIY
        int    izSlotBits = 32;     // width of the value in XIZ
        // Allocation-time widths used to choose symmetric callee saves. Unlike the
        // live slot widths above, these never change while instructions are emitted.
        int    bcSaveBits = 32;
        int    deSaveBits = 32;
        int    ixSaveBits = 32;
        int    iySaveBits = 32;
        int    izSaveBits = 32;
        boolean useXBC = false;     // true if XBC is allocated to any SSA name
        boolean useXDE = false;     // true if XDE is allocated to any SSA name
        boolean useXIX = false;     // true if XIX is allocated to any SSA name
        boolean useXIY = false;     // true if XIY is allocated to any SSA name
        boolean useXIZ = false;     // true if XIZ is allocated to any SSA name

        // ---- Alternate-bank general registers (TLCS-900/H).
        // The CPU has 4 banks of WA/BC/DE/HL; the transpiler runs in bank 0 (RBS never
        // changes here except the BIOS `ldf 3` idiom in hand-written library code, which
        // uses bank 3 and restores RBS). Banks 1 and 2 are otherwise unused, so their
        // 8 registers extend the promotion pool from 5 to 13. asl names them xwaN/xbcN/
        // xdeN/xhlN (32-bit), rwaN/rbcN/... (16-bit), raN/rcN/... (8-bit); encoded via the
        // "R" register-file-direct prefix (C7/D7/E7). They are physically separate register
        // files. Generated callees save their allocated lanes. Optional bank 3
        // requires full ISR saves and preservation around raw BIOS calls; see
        // BankRegisterConfig and configureRawCallSaves. Mixed inline-asm functions
        // reserve bank 3 rather than home SSA values across opaque effects.
        // Fixed pool order for deterministic output: bc1,de1,hl1,wa1, bc2,de2,hl2,wa2.
        static final String[] BANK_REG_KEYS = BankRegisterConfig.extendKeys("bc1","de1","hl1","wa1","bc2","de2","hl2","wa2");
        // 32/16/8-bit assembly mnemonics keyed by BANK_REG_KEYS index.
        static final String[] BANK_REG_X = Arrays.stream(BANK_REG_KEYS).map(k -> "x"+k).toArray(String[]::new);
        static final String[] BANK_REG_R = Arrays.stream(BANK_REG_KEYS).map(k -> "r"+k).toArray(String[]::new);
        static final String[] BANK_REG_B = Arrays.stream(BANK_REG_KEYS).map(k -> "r"+k.charAt(1)+k.charAt(2)).toArray(String[]::new);
        final String[] bankSlotName = new String[BANK_REG_KEYS.length];  // SSA name in each bank reg
        final int[]    bankSlotBits = new int[BANK_REG_KEYS.length];     // live width
        final int[]    bankSaveBits = new int[BANK_REG_KEYS.length];     // allocation-time width (for save)
        final boolean[] useBank     = new boolean[BANK_REG_KEYS.length]; // allocated?
        final String[] bankLive     = new String[BANK_REG_KEYS.length];  // current runtime contents
        // Mixed inline assembly can use bank 3 internally (e.g. LDF 3 BIOS
        // sequences). Do not home SSA values there in that function.
        int bankRegisterCount() {
            return func.body().stream().anyMatch(s -> s.contains(" asm "))
                ? Math.min(8, BANK_REG_KEYS.length) : BANK_REG_KEYS.length;
        }
        // Interval coalescing: additional SSA names that share a bank register with
        // bankSlotName[idx] because their live ranges are disjoint (e.g. the per-step
        // x/y accumulators of an unrolled loop). Maps alias name -> bank index. The
        // emitter's bank store/load paths consult this so all names in a chain use the
        // one physical register. Populated by coalesceBankChains(); empty otherwise.
        final Map<String, Integer> bankAlias = new LinkedHashMap<>();
        // Immutable reload widths for proven mixed-width loop colors. Textual
        // emission order must not determine the width of a value on another edge.
        final Map<String, Integer> loopBankValueBits = new LinkedHashMap<>();
        final Map<String, Integer> bankWriteBits = new HashMap<>();
        // SSA values defined by zext/sext. Recorded in analyzeValues(); used by
        // coalesceBankChains() to reclaim bank registers that assignRegisters() wasted
        // on these WA-cache-resident values (see that pass for the rationale).
        final Set<String> extendDefNames = new LinkedHashSet<>();

        // Promoted values live in callee-saved registers under the CC900 convention
        // used by this emitter (callee prologues push/pop any allocated BC/DE/IX/IY/IZ),
        // so they do not need stack spill/reload around calls.
        boolean bcNeedsSpillAroundCall = false;
        boolean deNeedsSpillAroundCall = false;
        boolean ixNeedsSpillAroundCall = false;
        boolean iyNeedsSpillAroundCall = false;
        boolean izNeedsSpillAroundCall = false;
        // Current runtime contents of XBC / XDE / XIX / XIY / XIZ (tracks live value name)
        String bcLive = null;
        String deLive = null;
        String ixLive = null;
        String iyLive = null;
        String izLive = null;
        // Analysis results shared between analyzeValues(), assignRegisters(), allocSlots().
        // accessCounts: per-slot access count used for promotion ranking.
        // needsSpillSet: slots accessed in BBs that contain calls (spill-around-call candidates).
        // valueSizeBytes: byte size of each named value (alloca type size or 4 for SSA temps).
        //   Populated during analysis so assignRegisters() can determine slot width
        //   before slots are allocated.
        Map<String, Integer> accessCounts  = new LinkedHashMap<>();
        // Constant-offset GEPs used only as load/store addresses: name -> {base, offset}.
        // Active entries (base homed in an exclusive XBC/XDE/XIX/XIY/XIZ register) are
        // never materialized; their accesses use the (xR+d) addressing mode directly.
        final Map<String, String> addressAliasBase = new LinkedHashMap<>();
        final Map<String, Integer> addressAliasOffset = new LinkedHashMap<>();
        final Map<String, Integer> addressAliasCounts = new LinkedHashMap<>();
        final Map<String, String> activeAddressAliases = new LinkedHashMap<>(); // name -> "(xR+d)"
        // Constant-offset GEPs derived from an escaping stack alloca: name -> (root alloca, byte offset).
        // Rematerialized directly as `(xsp+off)` for load/store and `lda reg, xsp+off` for pointer values
        // without allocating a 4-byte spill slot in the frame.
        final Map<String, String> allocaConstGepBase = new LinkedHashMap<>();
        final Map<String, Integer> allocaConstGepOffset = new LinkedHashMap<>();

        int allocaConstGepStackOffset(String vname) {
            String base = allocaConstGepBase.get(vname);
            if (base == null) return -1;
            int[] s = slots.get(base);
            return s == null ? -1 : s[0] + allocaConstGepOffset.get(vname);
        }
        Set<String> needsSpillSet          = new LinkedHashSet<>();
        Set<String> callArgValues          = new LinkedHashSet<>();
        Map<String, Integer> valueSizeBytes = new LinkedHashMap<>();
        // Declared result width (bits) of SSA temps whose defining instruction has an
        // unambiguous type. Seeds the promoted-register width (see promotedBits).
        Map<String, Integer> valueDefBits = new LinkedHashMap<>();
        // Conservative unsigned upper bound (saturating at 0x10000 = "wide") for each
        // i32 SSA value in this function. Computed once in translate() via computeBounds.
        // Used by emitBinop's mul lowering to prove a 32-bit multiply's operands both
        // fit in 16 bits, so it can use the hardware 16x16->32 `mul` (a single
        // instruction giving the exact 32-bit product) instead of calling the
        // _C9H_mul32 software shift-add helper. Null until computed.
        Map<String, Long> valueBounds = null;
        // i32 SSA values known to be sign-extended from i8/i16. Two such operands
        // can use the native signed 16x16->32 multiply without losing high bits.
        Set<String> signed16Values = Set.of();
        // Names of i32 SSA values whose ONLY uses are as getelementptr index operands.
        // This is use information only; it must not imply that the address fits 16 bits.
        // Large objects such as Mode 7's 256 KiB track require the full i32 offset.
        // Null until computed.
        Set<String> addrOnlyMulResults = null;
        // i32 SSA values that are a widened 16-bit C quantity: built from zext i8/i16,
        // small loop-induction phis, and/or immediates, combined only with
        // add/sub/and/or/xor/mul/shl. clang widens these to i32 to satisfy this
        // pseudo-target's 32-bit `int` promotion rules, but the real TLCS-900 (and the
        // CC900 compiler this transpiler must match) has a 16-bit `int`, so the
        // ORIGINAL C semantics are 16-bit wrapping arithmetic throughout. Truncating
        // such a value to its low 16 bits before feeding the hardware `mul` therefore
        // reproduces CC900's output exactly -- unlike valueBounds (a true numeric upper
        // bound), this set says nothing about magnitude and must NEVER be used where the
        // actual numeric range matters (e.g. finishGepIndexed). Populated once in
        // translate() via computeU16TruncSafe(); null until computed.
        Set<String> u16TruncSafeValues = null;
        // Names that were alloca instructions in the original IR (before scalarization).
        // Populated in analyzeValues() so allocSlots() can correctly identify allocas
        // even when scalarizeLocalAllocas() has removed the alloca instructions.
        Set<String> originalAllocaNames    = new LinkedHashSet<>();
        // Parsed basic blocks for switch scanning
        List<BasicBlock> parsedBlocks = null;
        BasicBlock currentBlock = null;
        int currentInstrIndex = -1;
        String booleanAndLeftInL = null;

        static final List<String> ISR_REGS = List.of("xwa", "xhl", "xde", "xbc", "xix", "xiy");
        final boolean isInterrupt;
        final boolean isEntryPoint;
        // An interrupt handler with no real code (body is only ret/ret void) needs
        // no register save/restore â€" just reti. Computed lazily on first use since
        // it depends on the parsed body. Read by both translate() (prologue) and
        // translateInstr() (epilogue), so it must be a field, not a local.
        Boolean isrHasBodyCache;
        boolean isrHasBody() {
            if (isrHasBodyCache == null) {
                isrHasBodyCache = isInterrupt && parseBody().stream()
                    .flatMap(bb -> bb.instrs().stream())
                    .anyMatch(i -> !i.equals("ret void") && !i.equals("ret"));
            }

            return isrHasBodyCache;
        }

        // A function written as raw inline asm (the hand-written `memcpy` pattern)
        // manages the stack itself and reads its arguments at fixed (XSP+N) offsets
        // relative to the ENTRY stack pointer. We must NOT allocate a local frame or
        // spill params for such a function â€" doing so shifts XSP and invalidates every
        // hardcoded offset in the inline asm (and its early `ret`s would then skip a
        // frame-cleanup epilogue). When set, the prologue/epilogue and all
        // frame-relative boilerplate are suppressed and the asm is emitted verbatim.
        //
        // This is INTENTIONALLY narrow: a function qualifies only if it contains
        // inline asm AND every other instruction is pure boilerplate (alloca, a
        // param→alloca spill store, or a terminator). A function that also does real
        // work â€" loads, GEPs, arithmetic, compares, branches, calls, MMIO stores
        // (e.g. InitNGPC, which has a lone `ei`) â€" is a NORMAL function and keeps its
        // frame; its inline asm is emitted inline but the surrounding IR is compiled.
        final boolean isRawAsm;
        boolean experimentalRegisterAllocation;
        // True when allocation was requested by auto self-selection rather than an
        // explicit --experimental-register-allocation name. In auto mode an
        // unsupported or unprofitable region is a graceful decline (the caller retries
        // with the default backend); explicitly named functions stay fatal on failure.
        boolean autoRegisterAllocation;
        Set<String> rawAsmCallees = Set.of();
        Map<String, Set<String>> rawAsmClobbers = Map.of();
        List<String> interruptSaves = ISR_REGS;

        static final List<String> RAW_CALLEE_SAVES = BankRegisterConfig.extend(List.of("xbc", "xde", "xix", "xiy", "xiz",
            "xbc1", "xde1", "xhl1", "xwa1", "xbc2", "xde2", "xhl2", "xwa2"));

        /** User-selected contract for known project BIOS wrappers. This is NOT
         * a proof that the wrapper assembly itself preserves its registers.
         * Keep disabled globally; project builds opt in with a JVM property. */
        static boolean trustedBiosWrapper(String name, List<String> assembly) {
            if (!Set.of("SysShutdown", "SysSetSystemFont", "CpuSpeed", "flash").contains(name)) return false;
            String code = assembly.stream().map(line -> line.split(";", 2)[0].trim().toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")).collect(Collectors.joining("\n"));
            if (name.equals("flash")) return code.contains("swi 1") && code.contains("vect_flashwrite")
                && code.contains("vect_flashers");
            return code.contains("ldf 3") && code.contains("0fffe00h")
                && code.contains("ld xix,(xix+w)") && code.contains("call xix");
        }

        /** Over-approximate raw register effects. Reads count as clobbers too;
         * unknown effects/bank changes return null, preserving the old fallback. */
        static Set<String> summarizeRawClobbers(List<String> assembly) {
            Set<String> touched = new LinkedHashSet<>();
            List<String> all = new ArrayList<>(RAW_CALLEE_SAVES);
            all.addAll(List.of("xwa", "xhl"));
            Set<String> labels = new HashSet<>();
            for (String raw : assembly) {
                String line = raw.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                if (line.endsWith(":")) labels.add(line.substring(0, line.length() - 1));
            }
            for (String raw : assembly) {
                String core = raw.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                if (core.isEmpty() || core.endsWith(":")) continue;
                String[] words = core.split("\\s+", 2);
                String op = words[0];
                if (op.equals("db")) {
                    // Existing movie raster waits: BIT 7,(8009h); JR Z/NZ,-9.
                    String bytes = core.replaceAll("\\s+", "");
                    if (!Set.of("db0c1h,09h,80h,23h", "db0cbh,0cch,07h", "db6eh,0f7h", "db66h,0f7h").contains(bytes)) return null;
                    touched.add("xbc");
                    continue;
                }
                if (core.contains("equ") || op.equals("ret") || op.equals("reti")) continue;
                if (op.matches("ldc[bwl]?")) {
                    // Control-register transfer: safe when accessing a DMA control register
                    // (dmas/dmad/dmac/dmam 0..3), which cannot alter register banks or flags.
                    if (!core.matches("ldc[bwl]?\\s+(?:dma[sdcm][0-3]\\s*,\\s*\\S+|\\S+\\s*,\\s*dma[sdcm][0-3])")) return null;
                } else if (!op.matches("ld[bwl]?|lda|push|pop|add|sub|and[bwl]?|or[bwl]?|xor[bwl]?|cp[bwl]?|bit|inc|dec|incw|decw|sla|srl|sra|extz|exts|djnz|jr|jrl|jp|nop|ldir[bw]?")) return null;
                if (core.matches(".*\\b(?:sr|rfp|f)\\b.*")) return null;
                if (!BankRegisterConfig.enabled() && core.matches(".*\\b(?:x|r)(?:wa|bc|de|hl|[wabcdehl])3\\b.*")) return null;
                if (op.matches("jr|jrl|jp|djnz")) {
                    String target = core.substring(Math.max(core.lastIndexOf(','), core.indexOf(' ')) + 1).trim();
                    if (!labels.contains(target)) return null; // indirect/nonlocal transfer
                }
                if (op.startsWith("ldir")) touched.addAll(List.of("xbc", "xde", "xhl"));
                for (String reg : all) {
                    Set<String> lanes = AsmPatterns.registerBytes(reg);
                    if (!Collections.disjoint(lanes, AsmPatterns.operandBytes(core))) touched.add(reg);
                    String base = reg.substring(1);
                    if (reg.matches("x(?:wa|bc|de|hl)") && core.matches(".*\\bq" + base + "\\b.*")) touched.add(reg);
                }
            }
            return Set.copyOf(touched);
        }
        // Survey-only sink: when non-null, the plan()/profitability() probe records a
        // {function, outcome, score, detail} row here instead of only logging. Set by
        // the --register-allocation-survey driver; null in normal builds.
        java.util.function.Consumer<String[]> surveySink;
        FuncTranslator(IrFunction func, Set<String> globalNames,
                       Map<String, StructLayout> structLayouts) {
            this.func          = func;
            this.globalNames   = globalNames;
            this.structLayouts = structLayouts;
            this.regChain      = func.body().stream()
                .noneMatch(line -> line.contains(" alloca "));
            this.bbPrefix      = ".Lbb_" + func.name() + "_";
            this.isInterrupt   = func.name().toLowerCase().contains("interrupt");
            this.isEntryPoint  = func.name().equals("main");
            this.isRawAsm      = computeIsRawAsm(func);
        }

        /** True only for the "body is entirely inline asm + param-spill boilerplate"
         *  pattern (see the isRawAsm doc comment). */
        static boolean computeIsRawAsm(IrFunction func) {
            boolean hasAsm = false;
            boolean inFunc = false;
            for (String raw : func.body()) {
                String s = raw.strip();
                if (s.isEmpty() || s.startsWith(";")) continue;
                if (s.startsWith("define ")) { inFunc = true; continue; }
                if (s.equals("{")) { inFunc = true; continue; }
                if (s.equals("}")) break;
                if (!inFunc) continue;
                // Labels / block terminators structure only.
                if (s.matches("^[A-Za-z_][\\w.]*:.*$") || s.matches("^\\d+:.*$")) continue;
                boolean isAsm    = s.contains("asm sideeffect") || s.contains("asm \"");
                boolean isAlloca = s.matches("%[^=]+=\\s*alloca\\s+.*");
                // A param spill: `store <ty> %p, ptr %slot` (dest is an SSA alloca slot).
                boolean isSpill  = s.matches("store\\s+\\S+\\s+%[^,]+,\\s*ptr\\s+%[^,\\s]+.*");
                boolean isRet    = s.equals("ret void") || s.equals("ret")
                                   || s.matches("ret\\s+\\S+\\s+\\S+");
                if (isAsm) { hasAsm = true; continue; }
                if (isAlloca || isSpill || isRet) continue;
                // Any real computation disqualifies the whole function.
                return false;
            }

            return hasAsm;
        }

        // -- slot management --
        int allocSlot(String name, int size) {
            if (slots.containsKey(name)) return slots.get(name)[0];
            size = Math.max(size, 2);
            slots.put(name, new int[]{frameSize, size});
            frameSize += size;
            if ((frameSize & 1) != 0) frameSize++; // 2-byte align
            return slots.get(name)[0];
        }

        int tmpSlot(String tag) {
            String name = "__t_" + tag;
            if (!slots.containsKey(name)) allocSlot(name, 4);
            return slots.get(name)[0];
        }

        // -- slot compaction (liveness-based stack-slot reuse) --------------------
        //
        // The allocator above assigns every SSA temporary its own permanent frame
        // slot and never reuses them, so a branch-heavy function ends up with a huge
        // frame (e.g. _doMove: 462 bytes / 135 slots for ~7 real locals). This pass
        // reassigns the frame OFFSETS of reusable slots so that slots whose live
        // ranges do not overlap share the same physical offset, then recomputes a
        // smaller frameSize.
        //
        // It runs after prePass()+preallocTmpSlots() (all up-front slots known) and
        // BEFORE any instruction is emitted. Every emit reads its offset live via
        // slots.get(name)[0] (+ a relative stackAdj), and frameSize drives the
        // prologue/epilogue and incoming-arg offsets uniformly â€" so rewriting the
        // map here is transparent to the whole emitter. Lazily-created gepptr_ tmps
        // (allocated during emission) simply append past the compacted frame.
        //
        // Two tiers:
        //   A. __t_* scratch tmps (gep_/gep16_/gepst_/gepptr_/store_) are live only
        //      within the expansion of a SINGLE IR instruction and never two-at-once,
        //      so ALL of them collapse onto one shared scratch offset.
        //   B. value slots (%N spilled by storeWAtoSlot) get real CFG liveness and
        //      are greedily colored onto shared offsets grouped by size.
        //
        // Excluded (kept at private, whole-function offsets): address-escaping allocas
        // and scratch values whose lifetimes are implicit in the emitter.
        void compactSlots() {
            if (slots.isEmpty()) return;
            List<BasicBlock> bbs = parseBody();
            // Names that must NOT be remapped: address-escaping allocas and implicit
            // emitter scratch values. Keep all phi participants private as well: phi
            // edge copies are emitted sequentially and interact with the emitter's WA
            // residency cache, so ordinary interval coloring is not sufficient to
            // preserve every loop-carried copy.
            // Non-escaping allocas (only direct load/store ptr %slot) are safe to compact.
            // Promoted names (bcSlotName etc.) no longer have stack slots at all in the
            // new multi-pass design, so there is nothing to pin here.
            Set<String> pinned = new LinkedHashSet<>();
            for (String a : allocaSlots) {
                if (allocaEscapes(a, bbs)) pinned.add(a);
            }

            pinned.addAll(phiParticipantNames());
            // The branch-condition spill slot (see maybeSpillBranchCond) must keep a
            // fixed private offset: it holds a value live across phi copies, so it must
            // not alias the shared __t_ scratch or any compacted value slot.
            if (slots.containsKey(CONDSPILL_SLOT)) pinned.add(CONDSPILL_SLOT);
            if (slots.containsKey(SELSPILL_SLOT))  pinned.add(SELSPILL_SLOT);
            if (slots.containsKey("__phi_register_cycle")) pinned.add("__phi_register_cycle");
            // memfill/memcopy scratch: three distinct offsets held live simultaneously.
            if (slots.containsKey(MEM_DST_SLOT)) pinned.add(MEM_DST_SLOT);
            if (slots.containsKey(MEM_LEN_SLOT)) pinned.add(MEM_LEN_SLOT);
            if (slots.containsKey(MEM_AUX_SLOT)) pinned.add(MEM_AUX_SLOT);
            // Partition current slots into: scratch tmps, remappable value slots,
            // and pinned (left exactly where they are).
            List<String> scratch = new ArrayList<>();
            List<String> valueSlots = new ArrayList<>();
            for (String name : slots.keySet()) {
                if (name.startsWith("__t_")) { scratch.add(name); continue; }
                if (pinned.contains(name))   continue;
                valueSlots.add(name);
            }

            // ---- Liveness for value slots over the BB CFG --------------------
            // Flatten blocks in body order; each instruction gets a global index.
            // A slot's live interval is [firstAccess, lastAccess] extended across the
            // CFG so a value defined before a loop and used inside stays live across
            // the whole loop body. We compute per-block use/def sets at slot
            // granularity and iterate live-in/live-out to a fixpoint, then derive a
            // conservative [min,max] global-index interval per slot.
            Map<String, Integer> firstIdx = new HashMap<>();
            Map<String, Integer> lastIdx  = new HashMap<>();
            Map<String, int[]> blockRange = new HashMap<>();   // label -> [startIdx,endIdx]
            List<String> labelsInOrder = new ArrayList<>();
            Set<String> valueSlotSet = new HashSet<>(valueSlots);
            Map<String, String> refAliases = deferredRefAliases(false);

            {

                int gi = 0;
                for (BasicBlock bb : bbs) {
                    int start = gi;
                    labelsInOrder.add(bb.label());
                    for (String instr : bb.instrs()) {
                        for (String n : slotRefs(instr, valueSlotSet, refAliases)) {
                            firstIdx.merge(n, gi, Math::min);
                            lastIdx.merge(n, gi, Math::max);
                        }

                        gi++;
                    }

                    blockRange.put(bb.label(), new int[]{start, gi});
                }
            }

            // CFG successors from terminators.
            Map<String, List<String>> succ = new HashMap<>();
            for (BasicBlock bb : bbs) succ.put(bb.label(), successorsOf(bb));
            // Per-block upward-exposed use and def sets (proper SSA liveness with
            // kill). def[B] = value slots defined (%n = ...) in B; use[B] = value
            // slots referenced in B BEFORE being defined in B. A single-def SSA value
            // is killed at its definition, so it is NOT live-in to blocks that precede
            // its def â€" this keeps intervals tight so disjoint values can coalesce.
            Map<String, Set<String>> useB = new HashMap<>();
            Map<String, Set<String>> defB = new HashMap<>();
            for (BasicBlock bb : bbs) {
                Set<String> u = new LinkedHashSet<>();
                Set<String> d = new LinkedHashSet<>();
                for (String instr : bb.instrs()) {
                    String s = instr.strip();
                    // Definition (LHS) of this instruction, if any.
                    String defName = null;
                    Matcher md = Pattern.compile("^%([^\\s,=]+)\\s*=").matcher(s);
                    if (md.find()) defName = md.group(1).replaceAll(",$", "");
                    // Uses = RHS references (exclude the LHS token itself).
                    String rhs = s.contains("=") ? s.substring(s.indexOf('=') + 1) : s;
                    for (String n : slotRefs(rhs, valueSlotSet, refAliases)) {
                        if (!d.contains(n)) u.add(n);   // upward-exposed only
                    }

                    if (defName != null && valueSlotSet.contains(defName)) d.add(defName);
                }

                useB.put(bb.label(), u);
                defB.put(bb.label(), d);
            }

            Map<String, Set<String>> liveIn  = new HashMap<>();
            Map<String, Set<String>> liveOut = new HashMap<>();
            for (BasicBlock bb : bbs) { liveIn.put(bb.label(), new LinkedHashSet<>());
                                        liveOut.put(bb.label(), new LinkedHashSet<>()); }
            boolean changed = true;
            int guard = 0;
            while (changed && guard++ < 100000) {
                changed = false;
                for (int bi = bbs.size() - 1; bi >= 0; bi--) {
                    String lbl = bbs.get(bi).label();
                    Set<String> out = new LinkedHashSet<>();
                    for (String s : succ.getOrDefault(lbl, List.of()))
                        out.addAll(liveIn.getOrDefault(s, Set.of()));
                    // liveIn = use âˆª (liveOut âˆ’ def)
                    Set<String> in = new LinkedHashSet<>(out);
                    in.removeAll(defB.get(lbl));
                    in.addAll(useB.get(lbl));
                    if (!out.equals(liveOut.get(lbl))) { liveOut.put(lbl, out); changed = true; }
                    if (!in.equals(liveIn.get(lbl)))   { liveIn.put(lbl, in);   changed = true; }
                }
            }

            // Extend each slot's interval to cover every block where it is live-in or
            // live-out (handles back-edges / loop bodies). A value that is live-in to
            // a block is live from that block's start; live-out extends to its end.
            for (BasicBlock bb : bbs) {
                String lbl = bb.label();
                int[] r = blockRange.get(lbl);
                for (String n : liveIn.get(lbl))  firstIdx.merge(n, r[0], Math::min);
                for (String n : liveOut.get(lbl)) lastIdx.merge(n, r[1], Math::max);
            }

            // ---- Reassign offsets --------------------------------------------
            // Rebuild the frame from zero. Pinned slots keep their relative layout
            // first (stable, contiguous), then one shared scratch offset, then the
            // colored value slots.
            Map<String, int[]> newSlots = new LinkedHashMap<>();
            int newFrame = 0;
            // 1. Pinned slots: escaping allocas strictly first in [0..escapedFrameBytes),
            //    followed by remaining pinned slots in their original offset order.
            List<String> pinnedOrdered = new ArrayList<>();
            for (String name : slots.keySet())
                if (pinned.contains(name) && !name.startsWith("__t_")) pinnedOrdered.add(name);
            pinnedOrdered.sort(Comparator.<String>comparingInt(n -> escapingAllocaNames.contains(n) ? 0 : 1)
                    .thenComparingInt(n -> slots.get(n)[0]));
            int newEscapedFrame = 0;
            for (String name : pinnedOrdered) {
                int sz = slots.get(name)[1];
                newSlots.put(name, new int[]{newFrame, sz});
                newFrame += sz; if ((newFrame & 1) != 0) newFrame++;
                if (escapingAllocaNames.contains(name)) newEscapedFrame = newFrame;
            }
            escapedFrameBytes = newEscapedFrame;

            // 2. Single shared scratch slot for ALL __t_* tmps (4 bytes, max width).
            if (!scratch.isEmpty()) {
                int scratchOff = newFrame;
                newFrame += 4; if ((newFrame & 1) != 0) newFrame++;
                for (String name : scratch) newSlots.put(name, new int[]{scratchOff, 4});
            }

            // 3. Color value slots: greedy linear-scan over [first,last] intervals.
            //    Prefer exact-size reuse; allow narrower values to reuse wider bins
            //    when intervals do not overlap to avoid frame fragmentation.
            valueSlots.sort(Comparator.comparingInt(n -> firstIdx.getOrDefault(n, 0)));
            // Each physical bin: {offset, size, lastEnd (exclusive high-water)}.
            List<int[]> bins = new ArrayList<>();          // [offset, size, freeAt]
            for (String name : valueSlots) {
                int sz  = slots.get(name)[1];
                int lo  = firstIdx.getOrDefault(name, 0);
                int hi  = lastIdx.getOrDefault(name, lo) + 1;   // exclusive
                int chosen = -1;
                int bestIdx = -1;
                int bestSize = Integer.MAX_VALUE;
                for (int bi = 0; bi < bins.size(); bi++) {
                    int[] bin = bins.get(bi);
                    if (bin[1] >= sz && bin[2] <= lo && bin[1] < bestSize) {
                        bestIdx = bi;
                        bestSize = bin[1];
                    }
                }

                if (bestIdx >= 0) {
                    int[] bin = bins.get(bestIdx);
                    chosen = bin[0];
                    bin[2] = hi;
                }

                if (chosen < 0) {
                    chosen = newFrame;
                    newFrame += sz; if ((newFrame & 1) != 0) newFrame++;
                    bins.add(new int[]{chosen, sz, hi});
                }

                newSlots.put(name, new int[]{chosen, sz});
            }

            // Edge copies are emitted sequentially. If one phi destination aliases a
            // different copy's source, writing it could destroy that source before it
            // is read. Keep own-source coalescing, but relocate cross-copy conflicts to
            // fresh slots so sequential emission retains parallel-copy semantics.
            Pattern pPhi = Pattern.compile("%([^\\s,=]+)\\s*=\\s*phi\\s+(\\S+)\\s+(.*)");
            Map<String, List<String[]>> copiesByPred = new LinkedHashMap<>();
            for (BasicBlock bb : bbs) {
                for (String instr : bb.instrs()) {
                    Matcher matcher = pPhi.matcher(instr.strip());
                    if (!matcher.matches()) continue;
                    String dst = matcher.group(1).replaceAll(",$", "");
                    for (String pair : extractPhiPairs(matcher.group(3))) {
                        int comma = lastTopLevelComma(pair);
                        if (comma < 0) continue;
                        String val = pair.substring(0, comma).trim().replaceAll(",$", "");
                        String pred = pair.substring(comma + 1).trim().replaceFirst("^%", "")
                            .replaceAll("[\\]\\s]+$", "").trim();
                        copiesByPred.computeIfAbsent(pred, key -> new ArrayList<>())
                            .add(new String[]{dst, val});
                    }
                }
            }

            Set<String> relocate = new LinkedHashSet<>();
            for (List<String[]> copies : copiesByPred.values()) {
                for (int i = 0; i < copies.size(); i++) {
                    String dst = copies.get(i)[0];
                    int[] dstSlot = newSlots.get(dst);
                    if (dstSlot == null) continue;
                    for (int j = 0; j < copies.size(); j++) {
                        if (i == j || !copies.get(j)[1].startsWith("%")) continue;
                        int[] srcSlot = newSlots.get(copies.get(j)[1].substring(1));
                        if (srcSlot != null && srcSlot[0] == dstSlot[0]) relocate.add(dst);
                    }
                }
            }

            for (String name : relocate) {
                int size = newSlots.get(name)[1];
                newSlots.put(name, new int[]{newFrame, size});
                newFrame += size;
                if ((newFrame & 1) != 0) newFrame++;
            }

            // Commit.
            slots.clear();
            slots.putAll(newSlots);
            frameSize = newFrame;
            PhiSpillCoalescer.run(this);
        }

        /**
         * True if an alloca slot's address is used in a context other than direct
         * load/store on ptr %slot. Such allocas must keep a stable dedicated slot.
         */
        static boolean allocaEscapes(String name, List<BasicBlock> bbs) {
            String q = Pattern.quote(name);
            Pattern pDef   = Pattern.compile("^%" + q + "\\s*=\\s*alloca\\b.*");
            Pattern pLoad  = Pattern.compile("^%[^=]+=\\s*load\\s+\\S+,\\s*ptr\\s+%" + q + "(?:\\s|,|$).*");
            Pattern pStore = Pattern.compile("^store\\s+\\S+\\s+[^,]+,\\s*ptr\\s+%" + q + "(?:\\s|,|$).*");
            for (BasicBlock bb : bbs) {
                for (String instr : bb.instrs()) {
                    String s = instr.strip();
                    if (!containsSsaToken(s, name)) continue;
                    if (s.startsWith("%" + name) && pDef.matcher(s).matches()) continue;
                    int eq = s.indexOf('=');
                    String rhs = eq >= 0 ? s.substring(eq + 1).strip() : s;
                    if (rhs.startsWith("load ") && pLoad.matcher(s).matches()) continue;
                    if (rhs.startsWith("store ") && pStore.matcher(s).matches()) continue;
                    return true;
                }
            }

            return false;
        }

        /** Map deferred/aliased SSA names (skipped at their own def) to the
         *  underlying SSA value actually read when the alias is consumed. */
        Map<String, String> deferredRefAliases(boolean includeAllAddressAliases) {
            Map<String, String> aliases = new HashMap<>();
            for (var e : deferredExt.entrySet()) {
                String src = e.getValue().src();
                if (src.startsWith("%")) aliases.put(e.getKey(), src.substring(1));
            }
            for (var e : deferredCallLoads.entrySet()) {
                String src = e.getValue().src();
                if (src.startsWith("%")) aliases.put(e.getKey(), src.substring(1));
            }
            Map<String, String> addrMap = includeAllAddressAliases ? addressAliasBase : activeAddressAliases;
            for (String k : addrMap.keySet()) {
                String base = addressAliasBase.get(k);
                if (base != null) aliases.put(k, base);
            }
            return aliases;
        }

        static void addResolvedRef(String name, Collection<String> candidates,
                                   Set<String> out, Map<String, String> aliases) {
            String cur = name;
            for (int hops = 0; cur != null && hops < 8; hops++) {
                if (candidates.contains(cur)) out.add(cur);
                cur = aliases.get(cur);
            }
        }

        /** SSA slot names referenced (as %name) by this instruction that are in the
         *  candidate set. Used for liveness; matches both def (LHS) and uses. */
        static Set<String> slotRefs(String instr, Collection<String> candidates) {
            return slotRefs(instr, candidates, Map.of());
        }

        static Set<String> slotRefs(String instr, Collection<String> candidates, Map<String, String> aliases) {
            if (candidates.isEmpty()) return Set.of();
            Set<String> refs = new LinkedHashSet<>();
            Matcher m = Pattern.compile("%([^\\s,=()\\[\\]]+)").matcher(instr);
            while (m.find()) {
                String n = m.group(1).replaceAll(",$", "");
                addResolvedRef(n, candidates, refs, aliases);
            }

            return refs;
        }

        /** Successor block labels named by a block's terminator (br/switch). */
        static List<String> successorsOf(BasicBlock bb) {
            List<String> instrs = bb.instrs();
            if (instrs.isEmpty()) return List.of();
            List<String> succ = new ArrayList<>();
            boolean switchCases = false;
            for (String instr : instrs) {
                String s = instr.strip();
                if (s.startsWith("switch ")) switchCases = true;
                if (s.equals("]")) { switchCases = false; continue; }
                if (!isTerminator(s) && !switchCases) continue;
                Matcher m = Pattern.compile("label\\s+%([\\w.]+)").matcher(s);
                while (m.find()) succ.add(m.group(1));
            }

            return succ;
        }

        // -- body parser --

        record BasicBlock(String label, List<String> instrs) {}
        // A phi incoming value that must be copied into the phi's slot at the end
        // of the named predecessor block (SSA phi -> predecessor copy lowering).

        record PhiCopy(String targetLabel, String dstName, String type, String val) {}
        // predecessor block label -> phi copies to perform before that block's
        // terminator. Built by scanPhis(), consumed in translate().
        Map<String, List<PhiCopy>> phiCopiesByPred = null;

        /** Scan all phi nodes and record, per predecessor block, the copies needed. */
        void scanPhis() {
            phiCopiesByPred = new LinkedHashMap<>();
            Pattern pPhi = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*phi\\s+(\\S+)\\s+(.*)");
            for (BasicBlock bb : parseBody()) {
                for (String instr : bb.instrs()) {
                    Matcher m = pPhi.matcher(instr.strip());
                    if (!m.matches()) continue;
                    String dst  = m.group(1).replaceAll(",$", "");
                    String type = m.group(2);
                    // Each pair is "[ <value>, %<pred> ]" where <value> may itself
                    // contain commas/parens (e.g. inttoptr (i64 N to ptr)). Extract
                    // bracket groups honoring nested parens, then split each on its
                    // LAST top-level comma to separate the value from the predecessor.
                    for (String pair : extractPhiPairs(m.group(3))) {
                        int comma = lastTopLevelComma(pair);
                        if (comma < 0) continue;
                        String val  = pair.substring(0, comma).trim().replaceAll(",$", "");
                        String pred = pair.substring(comma + 1).trim();
                        if (pred.startsWith("%")) pred = pred.substring(1);
                        pred = pred.replaceAll("[\\]\\s]+$", "").trim();
                        List<PhiCopy> copies = phiCopiesByPred.computeIfAbsent(pred, k -> new ArrayList<>());
                        PhiCopy copy = new PhiCopy(bb.label(), dst, type, val);
                        // LLVM repeats the same incoming value when multiple
                        // switch cases have the same predecessor/successor.
                        // It is one simultaneous assignment, not repeated writes.
                        if (!copies.contains(copy)) copies.add(copy);
                    }
                }
            }
        }

        /** Split a phi operand list into the inner text of each "[ ... ]" group,
         *  honoring nested parens/brackets. */
        static List<String> extractPhiPairs(String s) {
            List<String> out = new ArrayList<>();
            int depth = 0, start = -1;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '[') { if (depth == 0) start = i + 1; depth++; }
                else if (c == ']') { depth--; if (depth == 0 && start >= 0) { out.add(s.substring(start, i)); start = -1; } }
                else if (c == '(') depth++;
                else if (c == ')') depth--;
            }

            return out;
        }

        /** Index of the last comma at paren/bracket depth 0 in s, or -1. */
        static int lastTopLevelComma(String s) {
            int depth = 0, idx = -1;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '(' || c == '[') depth++;
                else if (c == ')' || c == ']') depth--;
                else if (c == ',' && depth == 0) idx = i;
            }

            return idx;
        }

        /** Let the loop bridge read header phi entry values in place of the
         *  predecessor's copies, when every copy into the header is replaced and
         *  each outside value has a stable home at the end of that predecessor. */
        void substituteLoopEntryValues(LoopRegisterAllocator.Plan plan, Map<String, int[]> argOffsets) {
            String pred = plan.entryPredecessor;
            List<PhiCopy> copies = pred == null || phiCopiesByPred == null ? null : phiCopiesByPred.get(pred);
            if (copies == null) return;
            for (String value : plan.entryValues.values()) {
                if (!value.startsWith("%")) continue;
                String name = value.substring(1);
                boolean promoted = name.equals(bcSlotName) || name.equals(deSlotName)
                    || name.equals(ixSlotName) || name.equals(iySlotName)
                    || name.equals(izSlotName) || isBankPromoted(name);
                if (regOnly.contains(name) || xhlOnly.contains(name)
                        || (!promoted && !slots.containsKey(name) && !argOffsets.containsKey(name))) return;
            }
            for (PhiCopy copy : copies)
                if (copy.targetLabel().equals(plan.header)
                        && !copy.val().equals(plan.entryValues.get("%" + copy.dstName()))) return;
            if (!plan.substituteEntryValues()) return;
            copies.removeIf(copy -> copy.targetLabel().equals(plan.header));
        }

        /** Emit the phi copies registered for the given predecessor block, if any.
         *  Copies are grouped by successor target and each group is lowered as an
         *  independent parallel copy (a phi edge is a simultaneous assignment). */
        void emitPhiCopies(String predLabel, Map<String, int[]> argOffsets) {
            List<PhiCopy> copies = phiCopiesByPred == null ? null
                                 : phiCopiesByPred.get(predLabel);
            if (copies == null || copies.isEmpty()) return;
            emitComment("phi copies for block " + predLabel);
            // Preserve first-seen target order so hazard-free lists emit verbatim.
            java.util.LinkedHashMap<String, List<PhiCopy>> byTarget = new java.util.LinkedHashMap<>();
            for (PhiCopy c : copies) byTarget.computeIfAbsent(c.targetLabel(), k -> new ArrayList<>()).add(c);
            for (List<PhiCopy> group : byTarget.values()) {
                emitParallelPhiCopies(group, argOffsets);
            }
        }

        void emitPhiCopy(PhiCopy copy, Map<String, int[]> argOffsets) {
            if (slots.containsKey("__phi_coalesced_cycle") || slots.containsKey("__phi_register_cycle")) {
                // A former SSA spill may now contain another edge's value. Do
                // not let a cached SSA name bypass its physical-slot reload.
                waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
            }
            String val = copy.val().trim().replaceAll(",$", "");
            if (val.startsWith("%")) {
                String src = val.substring(1);
                int[] srcSlot = slots.get(src);
                int[] dstSlot = slots.get(copy.dstName());
                if (srcSlot != null && dstSlot != null && srcSlot[0] == dstSlot[0]) {
                    if (src.equals(waSlotName)) waSlotName = copy.dstName();
                    return;
                }
            }

            loadToWA(copy.val(), copy.type(), argOffsets);
            storeWAtoSlot(copy.dstName(), Math.min(irTypeBits(copy.type()), 32));
        }

        /** Physical destination location of a phi copy target name:
         *  "REG:<family>" if promoted, "SLOT:<off>" if it has a stack slot, else null.
         *  regOnly names have no stable phi-edge home and are treated as null. */
        String phiCopyLoc(String name) {
            name = canonicalRegName(name);
            if (name.equals(bcSlotName)) return "REG:bc";
            if (name.equals(deSlotName)) return "REG:de";
            if (name.equals(ixSlotName)) return "REG:ix";
            if (name.equals(iySlotName)) return "REG:iy";
            if (name.equals(izSlotName)) return "REG:iz";
            int bi = bankIndexOf(name); // resolves interval-coalesced aliases too
            if (bi >= 0) return "REG:" + BANK_REG_KEYS[bi];
            int[] s = slots.get(name);
            if (s != null) return "SLOT:" + s[0];
            return null;
        }

        /** Physical source location of a phi copy value (the SSA name it reads from),
         *  or null for immediates / globals / args / regOnly (pure sources — never a dst). */
        String phiCopySrcLoc(String val) {
            String v = val.trim().replaceAll(",$", "");
            if (!v.startsWith("%")) return null;   // immediate / global / inttoptr
            return phiCopyLoc(v.substring(1));
        }

        /** Lower one phi EDGE's copies as a simultaneous (parallel) assignment.
         *  A phi edge assigns all its copies at once, so no copy may clobber a
         *  location another copy still needs to read. We sequentialise by:
         *   1. dropping self-copies (src loc == dst loc),
         *   2. order-stable topological emit (emit a copy only when its dst is not a
         *      still-pending source — on a hazard-free list this is exactly list order,
         *      so strict-gate output is byte-identical to the old linear emitter),
         *   3. breaking any residual cycles via a scratch stack slot.
         *  The incoming WA-residency (waSlotName) is preserved so a first copy whose
         *  source is already in WA still skips its reload exactly as the old emitter
         *  did. Residency is invalidated only inside the cycle-break path, where the
         *  scratch save/restore must not be defeated by the "already in WA" fast path. */
        void emitParallelPhiCopies(List<PhiCopy> copies, Map<String, int[]> argOffsets) {
            if (copies == null || copies.isEmpty()) return;
            if (slots.containsKey("__phi_coalesced_cycle") || slots.containsKey("__phi_register_cycle")) {
                waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
            }

            // Build the working set, dropping copies whose src and dst resolve to the
            // same physical location (nothing to move). Null dst loc (regOnly/unresolved)
            // is emitted as-is via emitPhiCopy, which handles it.
            List<PhiCopy> pending = new ArrayList<>();
            for (PhiCopy c : copies) {
                String dl = phiCopyLoc(c.dstName());
                String sl = phiCopySrcLoc(c.val());
                if (dl != null && dl.equals(sl)) {
                    // pure self-move: preserve the old waSlotName rename so a later
                    // consumer that expected the value under the dst name still resolves.
                    String src = c.val().trim().replaceAll(",$", "");
                    if (src.startsWith("%") && src.substring(1).equals(waSlotName)) waSlotName = c.dstName();
                    String dstCanon = canonicalRegName(c.dstName());
                    if (dl.startsWith("REG:") && bankIndexOf(dstCanon) >= 0) {
                        int cbits = Math.min(irTypeBits(c.type()), 32);
                        bankWriteBits.put(c.dstName(), cbits);
                        bankWriteBits.put(dstCanon, cbits);
                    }
                    continue;
                }
                pending.add(c);
            }
            if (pending.isEmpty()) return;

            // srcCount[loc] = number of still-pending copies that READ from loc.
            java.util.Map<String, Integer> srcCount = new java.util.HashMap<>();
            for (PhiCopy c : pending) {
                String sl = phiCopySrcLoc(c.val());
                if (sl != null) srcCount.merge(sl, 1, Integer::sum);
            }

            // Order-stable topological drain: repeatedly emit, in list order, every copy
            // whose destination is not currently a pending source. Emitting a copy stops
            // it reading its source (decrement srcCount), which may unblock others.
            // No WA invalidation here: emitPhiCopy maintains waSlotName correctly and on a
            // hazard-free list the emit order equals list order, so the fast path fires
            // identically to the old linear emitter (byte-identical output).
            java.util.List<PhiCopy> work = new ArrayList<>(pending);
            boolean progress = true;
            while (!work.isEmpty() && progress) {
                progress = false;
                java.util.Iterator<PhiCopy> it = work.iterator();
                while (it.hasNext()) {
                    PhiCopy c = it.next();
                    String dl = phiCopyLoc(c.dstName());
                    // Safe to emit if writing dl clobbers nothing still needed.
                    if (dl == null || srcCount.getOrDefault(dl, 0) == 0) {
                        emitPhiCopy(c, argOffsets);
                        String sl = phiCopySrcLoc(c.val());
                        if (sl != null) srcCount.merge(sl, -1, Integer::sum);
                        it.remove();
                        progress = true;
                    }
                }
            }

            // Any copies left form disjoint cycles (each dst is still someone's source).
            // Break each cycle: park one member's source value in XHL (caller scratch,
            // never read by phi-copy loads/stores), emit the rest of the cycle normally,
            // then satisfy the parked edge from XHL.
            // Here the WA fast path MUST be defeated, so invalidate around every step.
            while (!work.isEmpty()) {
                PhiCopy start = work.remove(0);
                waSlotName = null; waSlotBits = 0;
                xhlSlotName = null; xhlIndexPending = null;
                // Save start's SOURCE value into the scratch register.
                loadToWA(start.val(), start.type(), argOffsets);
                int startBits = Math.min(irTypeBits(start.type()), 32);
                if (startBits <= 8)       emit("ld l, a");
                else if (startBits <= 16) emit("ld hl, wa");
                else                      emit("ld xhl, xwa");
                waSlotName = null; waSlotBits = 0;
                String startSrc = phiCopySrcLoc(start.val());
                if (startSrc != null) srcCount.merge(startSrc, -1, Integer::sum);

                // Drain the rest of this cycle in dependency order (now that start's
                // read is satisfied from the scratch copy, the cycle is a chain).
                boolean prog = true;
                while (prog) {
                    prog = false;
                    java.util.Iterator<PhiCopy> it = work.iterator();
                    while (it.hasNext()) {
                        PhiCopy c = it.next();
                        String dl = phiCopyLoc(c.dstName());
                        if (dl == null || srcCount.getOrDefault(dl, 0) == 0) {
                            emitPhiCopy(c, argOffsets);
                            waSlotName = null; waSlotBits = 0;
                            String sl = phiCopySrcLoc(c.val());
                            if (sl != null) srcCount.merge(sl, -1, Integer::sum);
                            it.remove();
                            prog = true;
                        }
                    }
                }

                // Finally write start's destination from the scratch value.
                if (startBits <= 8)       { emit("ld wa, 0"); emit("ld a, l"); }
                else if (startBits <= 16)   emit("ld wa, hl");
                else                        emit("ld xwa, xhl");
                waSlotName = null; waSlotBits = 0;
                xhlSlotName = null; xhlIndexPending = null;
                storeWAtoSlot(start.dstName(), startBits);
                waSlotName = null; waSlotBits = 0;
            }
        }

        List<PhiCopy> phiCopiesForEdge(String predLabel, String targetLabel) {
            List<PhiCopy> copies = phiCopiesByPred == null ? null
                                 : phiCopiesByPred.get(predLabel);
            if (copies == null || copies.isEmpty()) return List.of();
            return copies.stream()
                .filter(copy -> copy.targetLabel().equals(targetLabel))
                .filter(copy -> {
                    String dl = phiCopyLoc(copy.dstName());
                    String sl = phiCopySrcLoc(copy.val());
                    return dl == null || !dl.equals(sl);
                })
                .toList();
        }

        void emitPhiCopiesForEdge(String predLabel, String targetLabel,
                                  List<PhiCopy> copies, Map<String, int[]> argOffsets) {
            if (copies.isEmpty()) return;
            emitComment("phi copies for edge " + predLabel + " -> " + targetLabel);
            emitParallelPhiCopies(copies, argOffsets);
        }

        /** True if this stripped instruction is a block terminator (ends the block). */
        static boolean isTerminator(String s) {
            return s.startsWith("br ") || s.equals("br")
                || s.startsWith("switch ")
                || s.startsWith("ret ") || s.equals("ret") || s.equals("ret void")
                || s.equals("unreachable");
        }

        List<BasicBlock> parseBody() {
            if (parsedBlocks != null) return parsedBlocks;
            List<BasicBlock> blocks = new ArrayList<>();
            String curLabel = computeEntryLabel();
            List<String> curInstrs = new ArrayList<>();
            boolean inFunc = false;
            for (String line : func.body()) {
                String s = line.strip();
                if (s.startsWith("define ") && s.endsWith("{")) { inFunc = true; continue; }
                if (s.equals("{")) { inFunc = true; continue; }
                if (s.equals("}")) {
                    if (!curInstrs.isEmpty()) blocks.add(new BasicBlock(curLabel, curInstrs));
                    break;
                }

                if (!inFunc || s.isEmpty() || s.startsWith(";")) continue;
                // Named block label: "name:"
                Matcher mLbl = Pattern.compile("^([A-Za-z_][\\w.]*):.*$").matcher(s);
                if (mLbl.matches()) {
                    if (!curInstrs.isEmpty()) blocks.add(new BasicBlock(curLabel, curInstrs));
                    curLabel = mLbl.group(1);
                    curInstrs = new ArrayList<>();
                    continue;
                }

                // Numeric block label: "N:"
                Matcher mNum = Pattern.compile("^(\\d+):\\s*(?:;.*)?$").matcher(s);
                if (mNum.matches()) {
                    if (!curInstrs.isEmpty()) blocks.add(new BasicBlock(curLabel, curInstrs));
                    curLabel = mNum.group(1);
                    curInstrs = new ArrayList<>();
                    continue;
                }

                // strip trailing loop metadata
                s = s.replaceAll(",?\\s*!llvm\\.\\S+\\s+!\\d+\\s*$", "").strip();
                if (!s.isEmpty()) curInstrs.add(s);
            }

            rewritePowerOfTwoSwitches(blocks);
            parsedBlocks = blocks;
            return blocks;
        }

        /** Collapse Clang's SimplifyCFG power-of-two switch idiom:
         *    %pop = call iN @llvm.ctpop.iN(iN %x)
         *    %cmp = icmp eq iN %pop, 1
         *    br i1 %cmp, label %disp, label %def
         *  disp:
         *    %tz = call iN @llvm.cttz.iN(iN %x, i1 ...)
         *    switch iN %tz, label %def [ iN k, label %Lk ... ]
         *  into a direct switch on %x with case values (1 << k). */
        private static void rewritePowerOfTwoSwitches(List<BasicBlock> blocks) {
            Pattern pCtpop = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*(?:tail\\s+|notail\\s+|musttail\\s+)?call\\s+(?:(?:zeroext|signext|noundef|range\\([^)]*\\))\\s+)*"
                + "(i8|i16|i32)\\s+@llvm\\.ctpop\\.(i8|i16|i32)\\(\\2\\s+%([^\\s,)]+)\\)(?:\\s+#\\d+)?");
            Pattern pIcmp1 = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?eq\\s+(i8|i16|i32)\\s+%([^\\s,]+),\\s*1");
            Pattern pBr = Pattern.compile(
                "br\\s+i1\\s+%([^\\s,]+),\\s*label\\s+%([\\w.]+),\\s*label\\s+%([\\w.]+)");
            Pattern pCttz = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*(?:tail\\s+|notail\\s+|musttail\\s+)?call\\s+(?:(?:zeroext|signext|noundef|range\\([^)]*\\))\\s+)*"
                + "(i8|i16|i32)\\s+@llvm\\.cttz\\.(i8|i16|i32)\\(\\2\\s+%([^\\s,]+),\\s*i1\\s+(?:true|false)\\)(?:\\s+#\\d+)?");
            Pattern pSwitch = Pattern.compile(
                "switch\\s+(i8|i16|i32)\\s+%([^\\s,]+),\\s*label\\s+%([\\w.]+)\\s*\\[");
            Pattern pCase = Pattern.compile("(i8|i16|i32)\\s+(\\d+),\\s*label\\s+%([\\w.]+)");
            Pattern pZext8 = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*zext\\s+(?:nneg\\s+)?i8\\s+%([^\\s,]+)\\s+to\\s+(i16|i32)");
            Pattern pPhi = Pattern.compile("(%[^\\s,=]+\\s*=\\s*phi\\s+\\S+\\s+)(.*)");
            Pattern pToken = Pattern.compile("%([^\\s,=()\\[\\]]+)");

            boolean changed = true;
            while (changed) {
                changed = false;
                Map<String, Integer> uses = new HashMap<>();
                Map<String, Integer> predCount = new HashMap<>();
                Map<String, Integer> blockIdx = new HashMap<>();
                for (int bi = 0; bi < blocks.size(); bi++) {
                    BasicBlock bb = blocks.get(bi);
                    blockIdx.put(bb.label(), bi);
                    for (String succ : successorsOf(bb)) predCount.merge(succ, 1, Integer::sum);
                    for (String ins : bb.instrs()) {
                        String rhs = ins.contains("=") ? ins.substring(ins.indexOf('=') + 1) : ins;
                        Matcher mt = pToken.matcher(rhs);
                        while (mt.find()) uses.merge(mt.group(1).replaceAll(",$", ""), 1, Integer::sum);
                    }
                }
                for (int bi = 0; bi < blocks.size(); bi++) {
                    BasicBlock entry = blocks.get(bi);
                    List<String> ins = entry.instrs();
                    if (ins.size() < 3) continue;
                    Matcher mBr = pBr.matcher(stripMeta(ins.get(ins.size() - 1).strip()));
                    Matcher mCmp = pIcmp1.matcher(stripMeta(ins.get(ins.size() - 2).strip()));
                    Matcher mPop = pCtpop.matcher(stripMeta(ins.get(ins.size() - 3).strip()));
                    if (!mBr.matches() || !mCmp.matches() || !mPop.matches()) continue;
                    String popVar = mPop.group(1), ty = mPop.group(2), xVar = mPop.group(4);
                    String cmpVar = mCmp.group(1), dispLbl = mBr.group(2), defLbl = mBr.group(3);
                    if (!mPop.group(3).equals(ty) || !mCmp.group(2).equals(ty)
                            || !mCmp.group(3).equals(popVar) || !mBr.group(1).equals(cmpVar)) continue;
                    if (uses.getOrDefault(popVar, 0) != 1 || uses.getOrDefault(cmpVar, 0) != 1) continue;
                    if (dispLbl.equals(entry.label()) || dispLbl.equals(defLbl)) continue;
                    Integer dispIdx = blockIdx.get(dispLbl);
                    if (dispIdx == null || dispIdx == 0 || predCount.getOrDefault(dispLbl, 0) != 1) continue;

                    BasicBlock disp = blocks.get(dispIdx);
                    List<String> dIns = disp.instrs();
                    if (dIns.size() < 4 || !dIns.get(dIns.size() - 1).strip().equals("]")) continue;
                    Matcher mTz = pCttz.matcher(stripMeta(dIns.get(0).strip()));
                    Matcher mSw = pSwitch.matcher(stripMeta(dIns.get(1).strip()));
                    if (!mTz.matches() || !mSw.matches()) continue;
                    String tzVar = mTz.group(1);
                    if (!mTz.group(2).equals(ty) || !mTz.group(3).equals(ty)
                            || !mTz.group(4).equals(xVar)
                            || !mSw.group(1).equals(ty) || !mSw.group(2).equals(tzVar)
                            || !mSw.group(3).equals(defLbl)) continue;
                    if (uses.getOrDefault(tzVar, 0) != 1) continue;

                    int bits = Integer.parseInt(ty.substring(1));
                    List<long[]> caseShifts = new ArrayList<>();
                    List<String> caseTargets = new ArrayList<>();
                    boolean casesOk = true;
                    boolean allUnder8 = true;
                    for (int ci = 2; ci < dIns.size() - 1; ci++) {
                        Matcher mc = pCase.matcher(stripMeta(dIns.get(ci).strip()));
                        if (!mc.matches() || !mc.group(1).equals(ty)) { casesOk = false; break; }
                        long k = Long.parseLong(mc.group(2));
                        if (k < 0 || k >= bits || mc.group(3).equals(dispLbl)) { casesOk = false; break; }
                        if (k >= 8) allUnder8 = false;
                        caseShifts.add(new long[]{k});
                        caseTargets.add(mc.group(3));
                    }
                    if (!casesOk || caseTargets.isEmpty()) continue;

                    // Validate PHI rewrites across all blocks before mutating anything.
                    Map<Integer, Map<Integer, String>> phiEdits = new HashMap<>();
                    boolean phiOk = true;
                    for (int ti = 0; ti < blocks.size() && phiOk; ti++) {
                        if (ti == dispIdx) continue;
                        BasicBlock tb = blocks.get(ti);
                        for (int ii = 0; ii < tb.instrs().size(); ii++) {
                            Matcher mp = pPhi.matcher(tb.instrs().get(ii).strip());
                            if (!mp.matches()) continue;
                            List<String> pairs = extractPhiPairs(mp.group(2));
                            String dispVal = null, entryVal = null;
                            for (String pair : pairs) {
                                int comma = lastTopLevelComma(pair);
                                if (comma < 0) continue;
                                String val = pair.substring(0, comma).trim().replaceAll(",$", "");
                                String pred = pair.substring(comma + 1).trim();
                                if (pred.startsWith("%")) pred = pred.substring(1);
                                pred = pred.replaceAll("[\\]\\s]+$", "").trim();
                                if (pred.equals(dispLbl)) dispVal = val;
                                if (pred.equals(entry.label())) entryVal = val;
                            }
                            if (dispVal == null) continue;
                            if (tb.label().equals(defLbl)) {
                                if (entryVal == null || !entryVal.equals(dispVal)) { phiOk = false; break; }
                            } else if (entryVal != null && !entryVal.equals(dispVal)) {
                                phiOk = false; break;
                            }
                            List<String> rebuilt = new ArrayList<>();
                            for (String pair : pairs) {
                                int comma = lastTopLevelComma(pair);
                                if (comma < 0) continue;
                                String val = pair.substring(0, comma).trim().replaceAll(",$", "");
                                String pred = pair.substring(comma + 1).trim();
                                if (pred.startsWith("%")) pred = pred.substring(1);
                                pred = pred.replaceAll("[\\]\\s]+$", "").trim();
                                if (pred.equals(dispLbl)) {
                                    if (entryVal == null) rebuilt.add("[ " + val + ", %" + entry.label() + " ]");
                                } else {
                                    rebuilt.add("[ " + val + ", %" + pred + " ]");
                                }
                            }
                            phiEdits.computeIfAbsent(ti, k -> new HashMap<>())
                                .put(ii, mp.group(1) + String.join(", ", rebuilt));
                        }
                    }
                    if (!phiOk) continue;

                    // Optional narrow switch if %x was immediately zext'd from i8 for this switch only.
                    String swType = ty, swVar = xVar;
                    int dropCount = 3;
                    if (allUnder8 && ins.size() >= 4 && uses.getOrDefault(xVar, 0) == 2) {
                        Matcher mz = pZext8.matcher(stripMeta(ins.get(ins.size() - 4).strip()));
                        if (mz.matches() && mz.group(1).equals(xVar) && mz.group(3).equals(ty)) {
                            swType = "i8";
                            swVar = mz.group(2);
                            dropCount = 4;
                        }
                    }

                    // Apply PHI rewrites, replace entry tail with direct switch, drop disp block.
                    for (var be : phiEdits.entrySet()) {
                        List<String> updated = new ArrayList<>(blocks.get(be.getKey()).instrs());
                        for (var ie : be.getValue().entrySet()) updated.set(ie.getKey(), ie.getValue());
                        blocks.set(be.getKey(), new BasicBlock(blocks.get(be.getKey()).label(), updated));
                    }
                    List<String> newEntry = new ArrayList<>(blocks.get(bi).instrs().subList(0, ins.size() - dropCount));
                    newEntry.add("switch " + swType + " %" + swVar + ", label %" + defLbl + " [");
                    for (int ci = 0; ci < caseTargets.size(); ci++) {
                        long val = 1L << caseShifts.get(ci)[0];
                        newEntry.add(swType + " " + val + ", label %" + caseTargets.get(ci));
                    }
                    newEntry.add("]");
                    blocks.set(bi, new BasicBlock(entry.label(), newEntry));
                    blocks.remove((int) dispIdx);
                    changed = true;
                    break;
                }
            }
        }

        // LLVM gives the entry block an implicit number (no "N:" label line). When a
        // phi lists the entry block as a predecessor (common under -O3, which merges
        // paths that feed values from entry), that number must match the label we use
        // for the entry block internally â€" otherwise emitPhiCopies(entry) finds nothing
        // and the phi destination is left uninitialized.
        //
        // The entry number is the one referenced by branches/phi-preds/`preds =`
        // comments but never DEFINED by a "N:" label line. Fall back to "0".
        String cachedEntryLabel = null;
        String computeEntryLabel() {
            if (cachedEntryLabel != null) return cachedEntryLabel;
            Set<String> defined = new LinkedHashSet<>();
            Set<String> referenced = new LinkedHashSet<>();
            boolean inFunc = false;
            for (String line : func.body()) {
                String s = line.strip();
                if (s.startsWith("define ") && s.endsWith("{")) { inFunc = true; continue; }
                if (s.equals("{")) { inFunc = true; continue; }
                if (s.equals("}")) break;
                if (!inFunc) continue;
                Matcher mNum = Pattern.compile("^(\\d+):.*$").matcher(s);
                if (mNum.matches()) { defined.add(mNum.group(1)); continue; }
                // Branch / switch targets: "label %N"
                Matcher mt = Pattern.compile("label\\s+%(\\d+)").matcher(s);
                while (mt.find()) referenced.add(mt.group(1));
                // phi predecessors: "[ val, %N ]"
                if (s.contains("= phi")) {
                    Matcher mp = Pattern.compile(",\\s*%(\\d+)\\s*\\]").matcher(s);
                    while (mp.find()) referenced.add(mp.group(1));
                }

                // "preds = %N, %M" comments
                Matcher mc = Pattern.compile("preds\\s*=\\s*(.*)$").matcher(s);
                if (mc.find()) {
                    Matcher mn = Pattern.compile("%(\\d+)").matcher(mc.group(1));
                    while (mn.find()) referenced.add(mn.group(1));
                }
            }

            referenced.removeAll(defined);
            String entry = "0";
            long best = Long.MAX_VALUE;
            for (String r : referenced) {
                try { long v = Long.parseLong(r); if (v < best) { best = v; entry = r; } }
                catch (NumberFormatException ignore) {}
            }

            cachedEntryLabel = entry;
            return entry;
        }

        // -- pre-pass: discover all frame slots --
        // SSA names that can live purely in registers â€" defined once and used
        // exactly once by the immediately following instruction in the same BB,
        // never referenced across a block boundary or by a phi.
        // These never need a stack slot: storeWAtoSlot/loadToWA skip them.
        final Set<String> regOnly = new LinkedHashSet<>();
        // GEP results whose address lands in XHL and is consumed only by the
        // immediately following load/store instruction in the same BB.
        // These never need a stack slot: emitGEP sets xhlSlotName instead of
        // spilling, and loadToXHL skips the reload when xhlSlotName matches.
        final Set<String> xhlOnly = new LinkedHashSet<>();
        int mem2rPhiSerial = 0;

        /**
         * Generic mem2reg-style scalar promotion for non-escaping allocas.
         *
         * Works across CFG (including loops/branches) for scalar allocas used only
         * by direct load/store ptr %slot. Inserts phi nodes at merge points when
         * incoming values differ, then removes alloca/load/store for promoted slots.
         */
        void scalarizeLocalAllocas() {
            if (isRawAsm) return;
            List<BasicBlock> bbs = parseBody();
            if (bbs.isEmpty()) return;
            Map<String, List<String>> succ = new LinkedHashMap<>();
            Map<String, List<String>> preds = new LinkedHashMap<>();
            for (BasicBlock bb : bbs) {
                succ.put(bb.label(), new ArrayList<>(successorsOf(bb)));
                preds.putIfAbsent(bb.label(), new ArrayList<>());
            }

            for (Map.Entry<String, List<String>> e : succ.entrySet()) {
                String from = e.getKey();
                for (String to : e.getValue()) {
                    preds.computeIfAbsent(to, k -> new ArrayList<>()).add(from);
                }
            }

            Pattern pAlloca = Pattern.compile("^%([^\\s,=]+)\\s*=\\s*alloca\\s+(\\S+).*$");
            Pattern pLoad = Pattern.compile("^%([^\\s,=]+)\\s*=\\s*load\\s+(?:volatile\\s+)?(\\S+),\\s*ptr\\s+%([^\\s,]+).*$");
            Pattern pStore = Pattern.compile("^store\\s+(?:volatile\\s+)?(\\S+)\\s+(.+?),\\s*ptr\\s+%([^\\s,]+).*$");
            boolean progress = true;
            Set<String> attempted = new HashSet<>();
            while (progress) {
                progress = false;
                // Discover alloca slots + declared type.
                Map<String, String> allocaType = new LinkedHashMap<>();
                for (BasicBlock bb : bbs) {
                    for (String instr : bb.instrs()) {
                        Matcher ma = pAlloca.matcher(instr.strip());
                        if (ma.find()) {
                            allocaType.put(ma.group(1).replaceAll(",$", ""), normIrType(ma.group(2)));
                        }
                    }
                }

                if (allocaType.isEmpty()) break;
                // Keep only safe scalar candidates.
                Map<String, String> candidates = new LinkedHashMap<>();
                for (Map.Entry<String, String> e : allocaType.entrySet()) {
                    String slot = e.getKey();
                    if (attempted.contains(slot)) continue;
                    String declTy = e.getValue();
                    if (allocaEscapes(slot, bbs)) continue;
                    int bits = irTypeBits(declTy);
                    if (bits > 32) continue;
                    boolean ok = true;
                    for (BasicBlock bb : bbs) {
                        for (String instr : bb.instrs()) {
                            String s = instr.strip();
                            if (!containsSsaToken(s, slot)) continue;
                            Matcher ma = pAlloca.matcher(s);
                            if (ma.matches() && ma.group(1).replaceAll(",$", "").equals(slot)) continue;
                            if (s.startsWith("load volatile ") || s.startsWith("store volatile ")) {
                                ok = false; break;
                            }

                            Matcher ml = pLoad.matcher(s);
                            if (ml.matches() && ml.group(3).replaceAll(",$", "").equals(slot)) {
                                if (!normIrType(ml.group(2)).equals(declTy)) { ok = false; break; }
                                continue;
                            }

                            Matcher ms = pStore.matcher(s);
                            if (ms.matches() && ms.group(3).replaceAll(",$", "").equals(slot)) {
                                if (!normIrType(ms.group(1)).equals(declTy)) { ok = false; break; }
                                continue;
                            }

                            ok = false;
                            break;
                        }

                        if (!ok) break;
                    }

                    if (ok) candidates.put(slot, declTy);
                }

                if (candidates.isEmpty()) break;
                for (Map.Entry<String, String> ce : candidates.entrySet()) {
                    String slot = ce.getKey();
                    String slotType = ce.getValue();
                    attempted.add(slot);
                    if (!promoteAllocaAcrossCfg(slot, slotType, bbs, preds, pAlloca, pLoad, pStore)) {
                        continue;
                    }

                    progress = true;
                }

                if (progress) cleanupDeadM2rDefs(bbs);
            }
        }

        /** Drop now-unused synthetic mem2reg phi defs created as %__m2r_* names. */
        void cleanupDeadM2rDefs(List<BasicBlock> bbs) {
            Pattern pDef = Pattern.compile("^%([^\\s,=]+)\\s*=");
            Pattern pUse = Pattern.compile("%([^\\s,=()\\[\\]]+)");
            boolean changed = true;
            int guard = 0;
            while (changed && guard++ < 100000) {
                changed = false;
                Map<String, Integer> uses = new HashMap<>();
                for (BasicBlock bb : bbs) {
                    for (String instr : bb.instrs()) {
                        String rhs = instr.contains("=")
                            ? instr.substring(instr.indexOf('=') + 1)
                            : instr;
                        Matcher mu = pUse.matcher(rhs);
                        while (mu.find()) uses.merge(mu.group(1), 1, Integer::sum);
                    }
                }

                for (BasicBlock bb : bbs) {
                    List<String> next = new ArrayList<>();
                    for (String instr : bb.instrs()) {
                        String s = instr.strip();
                        Matcher md = pDef.matcher(s);
                        if (md.find()) {
                            String n = md.group(1);
                            if (n.startsWith("__m2r_") && uses.getOrDefault(n, 0) == 0) {
                                changed = true;
                                continue;
                            }
                        }

                        next.add(instr);
                    }

                    bb.instrs().clear();
                    bb.instrs().addAll(next);
                }
            }
        }

        boolean promoteAllocaAcrossCfg(
                String slot,
                String slotType,
                List<BasicBlock> bbs,
                Map<String, List<String>> preds,
                Pattern pAlloca,
                Pattern pLoad,
                Pattern pStore) {
            if (bbs.isEmpty()) return false;
            final String V_UNDEF = "#m2r_undef";
            final String V_MIXED = "#m2r_mixed";
            Map<String, String> inVal = new LinkedHashMap<>();
            Map<String, String> outVal = new LinkedHashMap<>();
            Map<String, String> phiByBlock = new LinkedHashMap<>();
            String entry = bbs.get(0).label();
            inVal.put(entry, V_UNDEF);
            boolean changed = true;
            int guard = 0;
            while (changed && guard++ < 100000) {
                changed = false;
                for (BasicBlock bb : bbs) {
                    String lbl = bb.label();
                    String merged;
                    if (lbl.equals(entry)) {
                        merged = V_UNDEF;
                    } else {
                        List<String> ps = preds.getOrDefault(lbl, List.of());
                        merged = null;
                        boolean any = false;
                        for (String p : ps) {
                            String pv = outVal.get(p);
                            if (pv == null) continue;
                            any = true;
                            merged = meetMem2rValue(merged, pv, lbl, phiByBlock, slot, V_UNDEF, V_MIXED);
                        }

                        if (!any) merged = V_UNDEF;
                    }

                    if (!Objects.equals(inVal.get(lbl), merged)) {
                        inVal.put(lbl, merged);
                        changed = true;
                    }

                    String cur = merged == null ? V_UNDEF : merged;
                    Map<String, String> alias = new LinkedHashMap<>();
                    for (String raw : bb.instrs()) {
                        String line = substituteAliases(raw, alias);
                        String s = line.strip();
                        int eq = s.indexOf('=');
                        String rhs = eq >= 0 ? s.substring(eq + 1).strip() : s;
                        if (rhs.startsWith("load ")) {
                            Matcher ml = pLoad.matcher(s);
                            if (ml.matches() && ml.group(3).replaceAll(",$", "").equals(slot)) {
                                String dstTok = "%" + ml.group(1).replaceAll(",$", "");
                                if (isMem2rUnknown(cur, V_UNDEF, V_MIXED)) {
                                    // Unknown memory on some incoming paths: keep this load
                                    // in rewrite mode and use its SSA result as the new value.
                                    cur = dstTok;
                                } else {
                                    alias.put(dstTok, resolveAliasToken(cur, alias));
                                }

                                continue;
                            }
                        }

                        if (rhs.startsWith("store ")) {
                            Matcher ms = pStore.matcher(s);
                            if (ms.matches() && ms.group(3).replaceAll(",$", "").equals(slot)) {
                                cur = resolveAliasToken(ms.group(2).trim().replaceAll(",$", ""), alias);
                                continue;
                            }
                        }
                    }

                    if (!Objects.equals(outVal.get(lbl), cur)) {
                        outVal.put(lbl, cur);
                        changed = true;
                    }
                }
            }

            // Partial mode: if any load may see unknown incoming memory, keep
            // alloca+stores and only forward known loads.
            boolean partialMode = false;
            for (BasicBlock bb : bbs) {
                String cur = inVal.getOrDefault(bb.label(), V_UNDEF);
                Map<String, String> alias = new LinkedHashMap<>();
                for (String raw : bb.instrs()) {
                    String line = substituteAliases(raw, alias);
                    String s = line.strip();
                    int eq = s.indexOf('=');
                    String rhs = eq >= 0 ? s.substring(eq + 1).strip() : s;
                    if (rhs.startsWith("load ")) {
                        Matcher ml = pLoad.matcher(s);
                        if (ml.matches() && ml.group(3).replaceAll(",$", "").equals(slot)) {
                            String dstTok = "%" + ml.group(1).replaceAll(",$", "");
                            if (isMem2rUnknown(cur, V_UNDEF, V_MIXED)) {
                                partialMode = true;
                                cur = dstTok;
                            } else {
                                alias.put(dstTok, resolveAliasToken(cur, alias));
                            }

                            continue;
                        }
                    }

                    if (rhs.startsWith("store ")) {
                        Matcher ms = pStore.matcher(s);
                        if (ms.matches() && ms.group(3).replaceAll(",$", "").equals(slot)) {
                            cur = resolveAliasToken(ms.group(2).trim().replaceAll(",$", ""), alias);
                        }
                    }
                }
            }

            boolean fullMode = !partialMode;
            // Rewrite blocks and materialize phi nodes where needed.
            boolean changedAny = false;
            Map<String, String> removedLoads = new LinkedHashMap<>();
            for (BasicBlock bb : bbs) {
                String lbl = bb.label();
                String cur = inVal.getOrDefault(lbl, V_UNDEF);
                Map<String, String> alias = new LinkedHashMap<>();
                List<String> rewritten = new ArrayList<>();
                String phiName = phiByBlock.get(lbl);
                if (phiName != null && Objects.equals(cur, phiName)) {
                    List<String> incoming = new ArrayList<>();
                    for (String p : preds.getOrDefault(lbl, List.of())) {
                        String pv = outVal.get(p);
                        if (pv == null || isMem2rUnknown(pv, V_UNDEF, V_MIXED)) {
                            return false;
                        }

                        incoming.add("[ " + pv + ", %" + p + " ]");
                    }

                    if (incoming.isEmpty()) return false;
                    rewritten.add(phiName + " = phi " + slotType + " " + String.join(", ", incoming));
                    changedAny = true;
                }

                for (String raw : bb.instrs()) {
                    String line = substituteAliases(raw, alias);
                    String s = line.strip();
                    int eq = s.indexOf('=');
                    String rhs = eq >= 0 ? s.substring(eq + 1).strip() : s;
                    if (rhs.startsWith("alloca ")) {
                        Matcher ma = pAlloca.matcher(s);
                        if (ma.matches() && ma.group(1).replaceAll(",$", "").equals(slot)) {
                            if (fullMode) {
                                changedAny = true;
                                continue;
                            }

                            rewritten.add(line);
                            continue;
                        }
                    }

                    if (rhs.startsWith("load ")) {
                        Matcher ml = pLoad.matcher(s);
                        if (ml.matches() && ml.group(3).replaceAll(",$", "").equals(slot)) {
                            String dstTok = "%" + ml.group(1).replaceAll(",$", "");
                            if (isMem2rUnknown(cur, V_UNDEF, V_MIXED)) {
                                rewritten.add(line);
                                cur = dstTok;
                            } else {
                                alias.put(dstTok, resolveAliasToken(cur, alias));
                                changedAny = true;
                            }

                            continue;
                        }
                    }

                    if (rhs.startsWith("store ")) {
                        Matcher ms = pStore.matcher(s);
                        if (ms.matches() && ms.group(3).replaceAll(",$", "").equals(slot)) {
                            cur = resolveAliasToken(ms.group(2).trim().replaceAll(",$", ""), alias);
                            if (fullMode) {
                                changedAny = true;
                                continue;
                            }

                            rewritten.add(line);
                            continue;
                        }
                    }

                    rewritten.add(line);
                }

                bb.instrs().clear();
                bb.instrs().addAll(rewritten);
                removedLoads.putAll(alias);
            }

            // An earlier promotion may have recorded a load of this slot as a phi
            // incoming value; the load is gone now, so forward those operands too.
            if (!removedLoads.isEmpty()) {
                for (BasicBlock bb : bbs) {
                    List<String> instrs = bb.instrs();
                    for (int i = 0; i < instrs.size(); i++)
                        if (instrs.get(i).contains(" = phi "))
                            instrs.set(i, substituteAliases(instrs.get(i), removedLoads));
                }
            }

            return changedAny;
        }

        static boolean isMem2rUnknown(String v, String undef, String mixed) {
            return v == null || undef.equals(v) || mixed.equals(v);
        }

        String meetMem2rValue(
                String a,
                String b,
                String blockLabel,
                Map<String, String> phiByBlock,
                String slot,
                String undef,
                String mixed) {
            if (a == null) return b;
            if (b == null) return a;
            if (a.equals(b)) return a;
            if (mixed.equals(a) || mixed.equals(b)) return mixed;
            if (undef.equals(a) && undef.equals(b)) return undef;
            if (undef.equals(a) || undef.equals(b)) return mixed;
            String phi = phiByBlock.get(blockLabel);
            if (phi == null) {
                phi = "%__m2r_" + slot + "_" + blockLabel + "_" + (mem2rPhiSerial++);
                phiByBlock.put(blockLabel, phi);
            }

            return phi;
        }

        static boolean containsSsaToken(String text, String name) {
            String token = "%" + name;
            int from = 0;
            while (true) {
                int at = text.indexOf(token, from);
                if (at < 0) return false;
                int end = at + token.length();
                boolean leftBoundary = at == 0 || !isSsaNameChar(text.charAt(at - 1));
                boolean rightBoundary = end == text.length() || !isSsaNameChar(text.charAt(end));
                if (leftBoundary && rightBoundary) return true;
                from = at + 1;
            }
        }

        static boolean isSsaNameChar(char c) {
            return c == '.' || c == '_' || c >= '0' && c <= '9'
                || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z';
        }

        static String normIrType(String t) {
            return stripAttrs(t).replaceAll(",$", "").trim();
        }

        static String resolveAliasToken(String tok, Map<String, String> alias) {
            String cur = tok.trim();
            Set<String> seen = new HashSet<>();
            while (alias.containsKey(cur) && seen.add(cur)) cur = alias.get(cur);
            return cur;
        }

        static String substituteAliases(String line, Map<String, String> alias) {
            if (alias.isEmpty() || !line.contains("%")) return line;
            String head = "";
            String tail = line;
            Matcher mDef = Pattern.compile("^(\\s*%[^=]+?=)(.*)$").matcher(line);
            if (mDef.matches()) {
                head = mDef.group(1);
                tail = mDef.group(2);
            }

            List<String> keys = new ArrayList<>(alias.keySet());
            keys.sort((a, b) -> Integer.compare(b.length(), a.length()));
            for (String k : keys) {
                tail = tail.replaceAll(Pattern.quote(k) + "(?![\\w.])",
                    Matcher.quoteReplacement(alias.get(k)));
            }

            return head + tail;
        }

        // -----------------------------------------------------------------------
        // Multi-pass slot allocation pipeline

        // -----------------------------------------------------------------------
        // Pass 1: analyse values â€" use counts, regOnly/xhlOnly/aResident classification,
        // access counts for promotion ranking. Does NOT allocate any slots.
        void analyzeValues() {
            // Scan for alloca instructions BEFORE scalarization, since
            // scalarizeLocalAllocas() removes successfully-promoted alloca instructions
            // from the body. We need their names and sizes for promotion decisions.
            for (String raw : func.body()) {
                String s = raw.strip();
                Matcher ma = Pattern.compile("%([^\\s,=]+)\\s*=\\s*alloca\\s+(.+)").matcher(s);
                if (ma.find()) {
                    String n = ma.group(1).replaceAll(",$", "");
                    String t = splitTopLevel(ma.group(2)).get(0).trim();
                    int sz = Math.max(irTypeBytes(t, structLayouts), 2);
                    originalAllocaNames.add(n);
                    valueSizeBytes.put(n, sz);
                }
            }

            scalarizeLocalAllocas();
            // Count all uses of each SSA name across the whole function.
            Map<String, Integer> useCount = new HashMap<>();
            Map<String, Integer> defBlock = new HashMap<>();
            Map<String, Integer> defPos   = new HashMap<>();
            List<BasicBlock> bbs = parseBody();
            for (int bi = 0; bi < bbs.size(); bi++) {
                List<String> instrs = bbs.get(bi).instrs();
                for (int ii = 0; ii < instrs.size(); ii++) {
                    String instr = instrs.get(ii);
                    Matcher mDef = Pattern.compile("^\\s*%([^\\s,=]+)\\s*=").matcher(instr);
                    if (mDef.find()) { defBlock.put(mDef.group(1), bi); defPos.put(mDef.group(1), ii); }
                    String rhs = instr.contains("=") ? instr.substring(instr.indexOf('=') + 1) : instr;
                    Matcher mUse = Pattern.compile("%([^\\s,=()]+)").matcher(rhs);
                    while (mUse.find()) useCount.merge(mUse.group(1), 1, Integer::sum);
                }
            }

            Set<String> phiUsed = new HashSet<>();
            for (BasicBlock bb : bbs) {
                for (String instr : bb.instrs()) {
                    if (instr.contains("= phi")) {
                        Matcher mUse = Pattern.compile("%([^\\s,=()\\[\\]]+)").matcher(instr);
                        while (mUse.find()) phiUsed.add(mUse.group(1));
                    }
                }
            }

            Pattern pCallArgs = Pattern.compile("\\bcall\\b.*@[^\\s(]+\\((.*)\\)");
            for (BasicBlock bb : bbs) {
                for (String instr : bb.instrs()) {
                    Matcher mc = pCallArgs.matcher(instr);
                    if (!mc.find()) continue;
                    for (Arg a : parseCallArgs(mc.group(1))) {
                        String av = a.val().trim().replaceAll(",$", "");
                        if (av.startsWith("%")) callArgValues.add(av.substring(1));
                    }
                }
            }

            Set<Integer> loopBlockIndexes = naturalLoopBlockIndexes(bbs);
            int[] loopDepth = null; // loopDepths() breaks bomberman register allocation
            // Identify xhlOnly: GEP/ptr-load results consumed only by the immediately
            // Identify xhlOnly: GEP/ptr-load results consumed only by the immediately
            // following load/store (or a chained single-use const-offset GEP that is
            // itself xhlOnly) in the same BB. Scan backward so chains propagate.
            Pattern pConstGepNext = Pattern.compile(
                "^%([^\\s,=]+)\\s*=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*(?:i8|i16|i32|ptr),\\s*ptr\\s+%([^\\s,]+),\\s*i(?:32|64)\\s+-?\\d+\\s*$");
            for (int bi = 0; bi < bbs.size(); bi++) {
                List<String> instrs = bbs.get(bi).instrs();
                for (int ii = instrs.size() - 2; ii >= 0; ii--) {
                    String instr = instrs.get(ii);
                    Matcher mPtrDef = Pattern.compile(
                        "^%([^\\s,=]+)\\s*=\\s*(?:getelementptr\\b|load\\s+ptr\\s*,)").matcher(instr);
                    if (!mPtrDef.find()) continue;
                    String n = mPtrDef.group(1);
                    if (useCount.getOrDefault(n, 0) == 1
                            && !phiUsed.contains(n)
                            && bi == defBlock.getOrDefault(n, -1)) {
                        String consumer = instrs.get(ii + 1);
                        String qn = Pattern.quote(n);
                        boolean isLoadPtr  = consumer.matches(".*load\\s+\\S+,\\s*ptr\\s+%" + qn + "(?![\\w.]).*");
                        boolean isStorePtr = consumer.matches(".*store\\s+\\S+\\s+[^,]+,\\s*ptr\\s+%" + qn + "(?![\\w.]).*");
                        boolean isChainedConstGep = false;
                        if (!isLoadPtr && !isStorePtr) {
                            Matcher mcg = pConstGepNext.matcher(stripMeta(consumer.strip()));
                            if (mcg.matches() && mcg.group(2).equals(n) && xhlOnly.contains(mcg.group(1))) {
                                isChainedConstGep = true;
                            }
                        }
                        if (isLoadPtr || isStorePtr || isChainedConstGep) {
                            xhlOnly.add(n);
                        }
                    }
                }
            }
            // Identify A-resident values (no slot needed).
            Set<String> aResident = new LinkedHashSet<>();
            for (int bi = 0; bi < bbs.size(); bi++) {
                List<String> instrs = bbs.get(bi).instrs();
                for (int ii = 0; ii < instrs.size(); ii++) {
                    Matcher md = Pattern.compile("^\\s*%([^\\s,=]+)\\s*=\\s*(.*)").matcher(instrs.get(ii));
                    if (!md.find()) continue;
                    String n = md.group(1).replaceAll(",$", "");
                    String rhs = md.group(2);
                    if (rhs.startsWith("getelementptr") || rhs.startsWith("call ")
                            || rhs.startsWith("inttoptr")
                            || rhs.matches("select\\s+i1\\s+[^,]+,\\s*ptr\\b.*")
                            || rhs.contains(" call ") || rhs.startsWith("phi")
                            || rhs.startsWith("alloca")) continue;
                    if (phiUsed.contains(n)) continue;
                    int uses = useCount.getOrDefault(n, 0);
                    if (uses < 2) continue;
                    boolean ok = true;
                    int seen = 0;
                    for (int k = ii + 1; k < instrs.size() && seen < uses; k++) {
                        String consumer = instrs.get(k);
                        boolean usesN = consumer.matches(".*%" + Pattern.quote(n) + "(?![\\w.]).*");
                        if (!usesN) { ok = false; break; }
                        if (consumer.contains("getelementptr")) { ok = false; break; }
                        seen++;
                        boolean isLast = (seen == uses);
                        if (!isLast) {
                            String ct = consumer.trim();
                            if (!ct.startsWith("store ")) { ok = false; break; }
                            // A store keeps `n` live in WA only if its destination address
                            // is materialized WITHOUT touching WA/XWA. Stores to a global
                            // (@sym) or an inttoptr immediate use `lda`/immediate addressing
                            // and are WA-safe. A store through an SSA `%`-pointer (a GEP
                            // result) may need XWA to compute its index, clobbering the
                            // value we are trying to keep resident.
                            int comma = ct.lastIndexOf(',');
                            String destOperand = comma >= 0 ? ct.substring(comma + 1).trim() : "";
                            boolean waSafeDest = destOperand.startsWith("@")
                                              || destOperand.startsWith("inttoptr");
                            if (!waSafeDest) { ok = false; break; }
                        }
                    }

                    if (ok && seen == uses) aResident.add(n);
                }
            }

            // Classify every SSA value as regOnly, xhlOnly, or needing a slot.
            // Also record the size of each value for promotion and slot allocation.
            // Alloca names are already in valueSizeBytes/originalAllocaNames from the
            // pre-scalarization scan above; skip alloca instructions here.
            // (allocSlot is NOT called here â€" sizes go into valueSizeBytes.)
            for (int bi = 0; bi < bbs.size(); bi++) {
                List<String> instrs = bbs.get(bi).instrs();
                for (int ii = 0; ii < instrs.size(); ii++) {
                    String instr = instrs.get(ii);
                    // Skip alloca instructions â€" already recorded pre-scalarization.
                    if (instr.strip().matches("%[^=]+=\\s*alloca\\s+.*")) continue;
                    Matcher mSSA = Pattern.compile("%([^\\s,=]+)\\s*=").matcher(instr);
                    if (mSSA.find() && !instr.contains("alloca")) {
                        String n = mSSA.group(1);
                        boolean singleNextUse = false;
                        if (useCount.getOrDefault(n, 0) == 1
                                && !phiUsed.contains(n)
                                && !instr.contains("getelementptr")
                                && !instr.strip().matches("%[^=]+=\\s*inttoptr\\s.*")
                                && !instr.strip().matches("%[^=]+=\\s*select\\s+i1\\s+[^,]+,\\s*ptr\\b.*")
                                && !instr.contains("call ")
                                && !instr.contains("alloca")
                                && bi == defBlock.getOrDefault(n, -1)
                                && ii + 1 < instrs.size()) {
                            String consumer = instrs.get(ii + 1);
                            Pattern exactUse = Pattern.compile("%" + Pattern.quote(n) + "(?![\\w.])");
                            if (exactUse.matcher(consumer).find()) {
                                boolean isGepConsumer = consumer.contains("getelementptr");
                                int lastComma = consumer.lastIndexOf(',');
                                boolean onlyAfterComma = lastComma >= 0
                                    && !exactUse.matcher(consumer.substring(0, lastComma)).find()
                                    && exactUse.matcher(consumer.substring(lastComma)).find();
                                    boolean commutativeRhsConsumer = regChain && onlyAfterComma
                                        && consumer.matches("^\\s*%[^=]+\\s*=\\s*(?:add|and|or|xor|mul)\\b.*%" + Pattern.quote(n) + "(?![\\w.]).*");
                                if (consumer.contains("call ")) {
                                    // Direct non-intrinsic non-asm calls push arguments strictly right-to-left
                                    // in emitCall, so the LAST argument is consumed first while WA is still live.
                                    boolean isSafeLastCallArg = false;
                                    int parenOpen = consumer.indexOf('(');
                                    int parenClose = consumer.lastIndexOf(')');
                                    if (!consumer.contains(" asm ") && parenOpen >= 0 && parenClose > parenOpen) {
                                        Matcher mCallee = Pattern.compile("@([^\\s(]+)\\s*$")
                                            .matcher(consumer.substring(0, parenOpen));
                                        if (mCallee.find() && !mCallee.group(1).startsWith("llvm.")) {
                                            List<Arg> callArgs = parseCallArgs(consumer.substring(parenOpen + 1, parenClose));
                                            if (!callArgs.isEmpty()
                                                    && callArgs.get(callArgs.size() - 1).val().trim().equals("%" + n)) {
                                                isSafeLastCallArg = true;
                                            }
                                        }
                                    }
                                    singleNextUse = isSafeLastCallArg;
                                } else if (isGepConsumer) {
                                    // Global-base and MMIO-base single-index GEPs consume the index in XWA
                                    // first (lda xhl, _sym never touches XWA), so the index can stay regOnly.
                                    String cs = stripMeta(consumer.strip());
                                    String qn = Pattern.quote(n);
                                    singleNextUse =
                                        cs.matches("^%[^=]+=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*(?:i8|i16|i32|ptr|%struct\\.\\w+),\\s*ptr\\s+@\\S+,\\s*i32\\s+%" + qn + "\\s*$")
                                        || cs.matches("^%[^=]+=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*\\[\\d+\\s+x\\s+(?:i8|i16|%struct\\.\\w+)\\],\\s*ptr\\s+@\\S+,\\s*i32\\s+0,\\s*i32\\s+%" + qn + "(?:\\s*,\\s*i32\\s+\\d+)?\\s*$")
                                        || cs.matches("^%[^=]+=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*(?:i8|i16),\\s*ptr\\s+inttoptr\\s*\\(i(?:32|64)\\s+\\d+\\s+to\\s+ptr\\),\\s*i32\\s+%" + qn + "\\s*$");
                                } else {
                                    singleNextUse = (!onlyAfterComma || commutativeRhsConsumer);
                                }
                            }
                        }

                        if (singleNextUse || aResident.contains(n)) {
                            regOnly.add(n);
                        } else if (!xhlOnly.contains(n)) {
                            String defRhs = instr.contains("=")
                                ? instr.substring(instr.indexOf('=') + 1).strip() : "";
                            if (defRhs.startsWith("zext") || defRhs.startsWith("sext"))
                                extendDefNames.add(n);
                            int db = irDefBits(instr);
                            if (db > 0) {
                                valueDefBits.put(n, db);
                                valueSizeBytes.put(n, db <= 16 ? 2 : 4);
                            } else {
                                // Pointer and otherwise unclassified SSA results use the
                                // target's full 32-bit representation.
                                valueSizeBytes.put(n, 4);
                            }
                        }
                    }
                }
            }

            // Count accesses for promotion ranking.
            // Mirrors the original two-loop approach exactly:
            //   (a) alloca reads via load/store ptr %name
            //   (b) SSA value RHS references (non-alloca, non-regOnly, non-xhlOnly,
            //       non-GEP/call result)
            // originalAllocaNames was populated above (from pre-scalarization alloca scan).
            if (!isInterrupt) {
                Set<String> localAllocaNames = originalAllocaNames;
                Set<String> nonWAStore = new LinkedHashSet<>();
                for (BasicBlock bb : bbs)
                    for (String instr : bb.instrs()) {
                        Matcher md = Pattern.compile("^%([^\\s,=]+)\\s*=\\s*(.*)").matcher(instr.strip());
                        if (!md.find()) continue;
                        String n = md.group(1).replaceAll(",$","");
                        String rhs = md.group(2);
                        // GEP results are written from XHL by gepStoreXHL, which
                        // supports register homes; only call results stay excluded.
                        if (rhs.startsWith("call ") || rhs.contains(" call "))
                            nonWAStore.add(n);
                    }

                // (a) alloca accesses: count loads; track call BBs for spill flag.
                for (int bi = 0; bi < bbs.size(); bi++) {
                    BasicBlock bb = bbs.get(bi);
                    int accessWeight = promotionWeight(loopBlockIndexes, loopDepth, bi);
                    boolean bbHasCall = bb.instrs().stream().anyMatch(s -> s.contains("call "));
                    for (String instr : bb.instrs()) {
                        Matcher mAcc = Pattern.compile(
                            "(?:load\\s+\\S+,\\s*ptr\\s+%([^\\s,]+))" +
                            "|(?:store\\s+\\S+\\s+[^,]+,\\s*ptr\\s+%([^\\s,]+))")
                            .matcher(instr);
                        while (mAcc.find()) {
                            String n = mAcc.group(1) != null ? mAcc.group(1) : mAcc.group(2);
                            n = n.replaceAll(",$","");
                            if (!localAllocaNames.contains(n)) continue;
                            if (mAcc.group(1) != null) accessCounts.merge(n, accessWeight, Integer::sum);
                            if (bbHasCall) needsSpillSet.add(n);
                        }
                    }
                }

                // (b) SSA value RHS uses (non-alloca candidates).
                for (int bi = 0; bi < bbs.size(); bi++) {
                    BasicBlock bb = bbs.get(bi);
                    int accessWeight = promotionWeight(loopBlockIndexes, loopDepth, bi);
                    boolean bbHasCall = bb.instrs().stream().anyMatch(s -> s.contains("call "));
                    for (String instr : bb.instrs()) {
                        String rhs = instr.contains("=") ? instr.substring(instr.indexOf('=') + 1) : instr;
                        Matcher mu = Pattern.compile("%([^\\s,=()\\[\\]]+)").matcher(rhs);
                        while (mu.find()) {
                            String n = mu.group(1).replaceAll(",$","");
                            if (localAllocaNames.contains(n)) continue; // counted above
                            if (!valueSizeBytes.containsKey(n)) continue;
                            if (regOnly.contains(n) || xhlOnly.contains(n)) continue;
                            if (nonWAStore.contains(n)) continue;
                            accessCounts.merge(n, accessWeight, Integer::sum);
                            if (bbHasCall) needsSpillSet.add(n);
                        }
                    }
                }
                detectAllocaConstGeps(bbs);
                detectAddressAliases(bbs, loopBlockIndexes, loopDepth, phiUsed);
                // A GEP pointer home costs a callee save/restore; keep the former
                // stack treatment (and the late leaf-pointer passes) for cold pointers.
                Set<String> geps = new HashSet<>();
                for (BasicBlock bb : bbs) for (String instr : bb.instrs()) {
                    Matcher md = Pattern.compile("^%([^\\s,=]+)\\s*=\\s*getelementptr\\b").matcher(instr.strip());
                    if (md.find()) geps.add(md.group(1));
                }
                Set<String> loopUsed = new HashSet<>();
                for (int bi : loopBlockIndexes) for (String instr : bbs.get(bi).instrs()) {
                    Matcher mu = Pattern.compile("%([\\w.]+)").matcher(instr);
                    while (mu.find()) {
                        loopUsed.add(mu.group(1));
                        String base = addressAliasBase.get(mu.group(1));
                        if (base != null) loopUsed.add(base);
                    }
                }
                Set<String> directLoadPtrs = new HashSet<>(), directStorePtrs = new HashSet<>();
                for (BasicBlock bb : bbs) for (String instr : bb.instrs()) {
                    String st = instr.strip();
                    Matcher ml = Pattern.compile("^%[\\w.]+\\s*=\\s*load\\s+(?:volatile\\s+)?\\S+,\\s*ptr\\s+%([\\w.]+)\\b").matcher(st);
                    if (ml.find()) directLoadPtrs.add(ml.group(1));
                    Matcher ms = Pattern.compile("^store\\s+(?:volatile\\s+)?\\S+\\s+.+?,\\s*ptr\\s+%([\\w.]+)\\b").matcher(st);
                    if (ms.find()) directStorePtrs.add(ms.group(1));
                }
                isSimpleLeafFunction = !isInterrupt && !isRawAsm && !experimentalRegisterAllocation
                        && loopBlockIndexes.isEmpty() && originalAllocaNames.isEmpty()
                        && bbs.stream().flatMap(b -> b.instrs().stream()).noneMatch(s -> s.contains("call ") || s.contains("asm "));
                for (String n : geps) {
                    int weight = accessCounts.getOrDefault(n, addressAliasCounts.getOrDefault(n, 0));
                    if (isSimpleLeafFunction && weight >= 2 && directLoadPtrs.contains(n) && directStorePtrs.contains(n)) continue;
                    if (!loopUsed.contains(n) || weight < MIN_GEP_POINTER_PROMOTION_WEIGHT) coldGepPointers.add(n);
                }
                accessCounts.keySet().removeIf(coldGepPointers::contains);
                detectDeferredExt(bbs, phiUsed);
                suppressFusedSelectAddCounts(bbs);
            }
        }

        void detectDeferredExt(List<BasicBlock> bbs, Set<String> phiUsed) {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation) return;
            Pattern pExt = Pattern.compile("^%([\\w.]+)\\s*=\\s*(zext|sext)\\s+(?:nneg\\s+)?(i8|i16)\\s+%([\\w.]+)\\s+to\\s+i32$");
            for (BasicBlock bb : bbs) {
                List<String> ins = bb.instrs();
                for (int i = 0; i < ins.size(); i++) {
                    Matcher m = pExt.matcher(stripMeta(ins.get(i).strip()));
                    if (!m.matches()) continue;
                    String dst = m.group(1), op = m.group(2), st = m.group(3), src = m.group(4);
                    if (phiUsed.contains(dst) || regOnly.contains(dst) || xhlOnly.contains(dst)) continue;
                    if (regOnly.contains(src) || xhlOnly.contains(src) || originalAllocaNames.contains(src)) continue;
                    if (valueUseCount(dst) != 1) continue;
                    // Verify the sole use is a getelementptr index in this same basic block.
                    Pattern usePat = Pattern.compile("%" + Pattern.quote(dst) + "(?![\\w.])");
                    boolean gepUseInBlock = false;
                    for (int j = i + 1; j < ins.size(); j++) {
                        String u = stripMeta(ins.get(j).strip());
                        if (!usePat.matcher(u).find()) continue;
                        if (u.contains("= getelementptr ") && !u.contains("ptr %" + dst)) {
                            gepUseInBlock = true;
                        }
                        break;
                    }
                    if (!gepUseInBlock) continue;
                    deferredExt.put(dst, new DeferredExt(op, st, "%" + src));
                    accessCounts.remove(dst);
                }
            }
        }

        void suppressFusedSelectAddCounts(List<BasicBlock> bbs) {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation) return;
            Pattern pCmp = Pattern.compile("^%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?"
                + "(eq|ne|slt|sgt|sle|sge|ult|ugt|ule|uge)\\s+(i8|i16|i32)\\s+(%[\\w.]+|-?\\d+),\\s*(%[\\w.]+|-?\\d+)$");
            for (BasicBlock bb : bbs) {
                List<String> ins = bb.instrs();
                for (int i = 0; i + 4 < ins.size(); i++) {
                    Matcher mc = pCmp.matcher(stripMeta(ins.get(i).strip()));
                    if (!mc.matches()) continue;
                    String cond = mc.group(1);
                    int totalUses = valueUseCount(cond);
                    if (totalUses < 2 || totalUses > 4) continue;
                    Pattern pSel = Pattern.compile("^%([\\w.]+)\\s*=\\s*select\\s+i1\\s+%" + Pattern.quote(cond)
                        + ",\\s*(i8|i16|i32)\\s+(%[\\w.]+|-?\\d+),\\s*(i8|i16|i32)\\s+(%[\\w.]+|-?\\d+)$");
                    List<String> selNames = new ArrayList<>();
                    int lim = Math.min(ins.size(), i + 12);
                    for (int k = i + 1; k < lim; k++) {
                        Matcher ms = pSel.matcher(stripMeta(ins.get(k).strip()));
                        if (ms.matches() && (ms.group(3).equals("0") || ms.group(5).equals("0")) && valueUseCount(ms.group(1)) == 1)
                            selNames.add(ms.group(1));
                    }
                    if (selNames.size() == totalUses) {
                        accessCounts.remove(cond);
                        for (String sn : selNames) accessCounts.remove(sn);
                    }
                }
            }
        }

        void coalescePhiValues() {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation) return;
            List<BasicBlock> bbs = parseBody();
            if (bbs.isEmpty()) return;
            Pattern pPhi = Pattern.compile("^%([\\w.]+)\\s*=\\s*phi\\s+(i8|i16|i32)\\s+(.+)$");
            Pattern pArm = Pattern.compile("\\[\\s*([^,\\]]+?),\\s*%([^\\]\\s]+)\\s*\\]");
            Pattern pDef = Pattern.compile("^%([^\\s,=]+)\\s*=");
            Pattern pUse = Pattern.compile("%([^\\s,=()\\[\\]]+)");

            Map<String, List<String>> phiDefsByBlock = new HashMap<>();
            Map<String, Map<String, Set<String>>> edgePhiUses = new HashMap<>();
            Map<String, List<String>> phiIncomings = new LinkedHashMap<>();
            Set<String> allPhis = new HashSet<>();
            Set<String> params = new HashSet<>();
            for (Param p : parseParams()) if (p.name() != null) params.add(p.name());

            for (BasicBlock bb : bbs) {
                List<String> pds = new ArrayList<>();
                for (String raw : bb.instrs()) {
                    String s = stripMeta(raw.strip());
                    Matcher mp = pPhi.matcher(s);
                    if (!mp.matches()) continue;
                    String phi = mp.group(1);
                    allPhis.add(phi);
                    pds.add(phi);
                    Matcher ma = pArm.matcher(mp.group(3));
                    List<String> incs = new ArrayList<>();
                    while (ma.find()) {
                        String val = ma.group(1).trim(), pred = ma.group(2).trim();
                        if (val.startsWith("%")) {
                            String vn = val.substring(1);
                            incs.add(vn);
                            edgePhiUses.computeIfAbsent(pred, k -> new HashMap<>())
                                .computeIfAbsent(bb.label(), k -> new LinkedHashSet<>()).add(vn);
                        }
                    }
                    phiIncomings.put(phi, incs);
                }
                phiDefsByBlock.put(bb.label(), pds);
            }
            if (phiIncomings.isEmpty()) return;

            // Collect candidate non-phi incoming scalar values that could share their phi's register.
            Set<String> definedInFunc = new HashSet<>();
            for (BasicBlock bb : bbs) {
                for (String raw : bb.instrs()) {
                    Matcher md = pDef.matcher(raw.strip());
                    if (md.find()) definedInFunc.add(md.group(1));
                }
            }
            Set<String> tracked = new LinkedHashSet<>(allPhis);
            for (var e : phiIncomings.entrySet()) {
                for (String vn : e.getValue()) {
                    if (allPhis.contains(vn) || params.contains(vn) || !definedInFunc.contains(vn)) continue;
                    if (originalAllocaNames.contains(vn) || regOnly.contains(vn) || xhlOnly.contains(vn)
                            || deferredExt.containsKey(vn) || addressAliasBase.containsKey(vn)
                            || allocaConstGepBase.containsKey(vn)) continue;
                    tracked.add(vn);
                }
            }

            // Edge-accurate CFG liveness over `tracked` values.
            Map<String, String> refAliases = deferredRefAliases(true);
            Map<String, List<String>> succ = new HashMap<>();
            Map<String, Set<String>> useB = new HashMap<>(), defB = new HashMap<>();
            for (BasicBlock bb : bbs) {
                succ.put(bb.label(), successorsOf(bb));
                Set<String> u = new LinkedHashSet<>(), d = new LinkedHashSet<>();
                for (String p : phiDefsByBlock.get(bb.label())) if (tracked.contains(p)) d.add(p);
                for (String raw : bb.instrs()) {
                    String s = stripMeta(raw.strip());
                    if (pPhi.matcher(s).matches()) continue;
                    String dn = null;
                    Matcher md = pDef.matcher(s);
                    if (md.find()) dn = md.group(1);
                    String rhs = s.contains("=") ? s.substring(s.indexOf('=') + 1) : s;
                    Matcher mu = pUse.matcher(rhs);
                    while (mu.find()) {
                        for (String n : slotRefs("%" + mu.group(1), tracked, refAliases)) {
                            if (!d.contains(n)) u.add(n);
                        }
                    }
                    if (dn != null && tracked.contains(dn)) d.add(dn);
                }
                useB.put(bb.label(), u);
                defB.put(bb.label(), d);
            }
            Map<String, Set<String>> liveIn = new HashMap<>(), liveOut = new HashMap<>();
            for (BasicBlock bb : bbs) {
                liveIn.put(bb.label(), new LinkedHashSet<>());
                liveOut.put(bb.label(), new LinkedHashSet<>());
            }
            boolean changed = true; int guard = 0;
            while (changed && guard++ < 100000) {
                changed = false;
                for (int bi = bbs.size() - 1; bi >= 0; bi--) {
                    String lbl = bbs.get(bi).label();
                    Set<String> outSet = new LinkedHashSet<>();
                    for (String sLbl : succ.getOrDefault(lbl, List.of())) {
                        Set<String> sIn = new LinkedHashSet<>(liveIn.getOrDefault(sLbl, Set.of()));
                        for (String pd : phiDefsByBlock.getOrDefault(sLbl, List.of())) sIn.remove(pd);
                        outSet.addAll(sIn);
                        Set<String> eu = edgePhiUses.getOrDefault(lbl, Map.of()).getOrDefault(sLbl, Set.of());
                        for (String v : eu) if (tracked.contains(v)) outSet.add(v);
                    }
                    Set<String> inSet = new LinkedHashSet<>(outSet);
                    inSet.removeAll(defB.get(lbl));
                    inSet.addAll(useB.get(lbl));
                    for (String pd : phiDefsByBlock.getOrDefault(lbl, List.of()))
                        if (tracked.contains(pd)) inSet.add(pd);
                    if (!outSet.equals(liveOut.get(lbl))) { liveOut.put(lbl, outSet); changed = true; }
                    if (!inSet.equals(liveIn.get(lbl))) { liveIn.put(lbl, inSet); changed = true; }
                }
            }

            Map<String, Set<String>> interfere = new HashMap<>();
            for (String v : tracked) interfere.put(v, new HashSet<>());
            for (BasicBlock bb : bbs) {
                Set<String> live = new LinkedHashSet<>(liveOut.get(bb.label()));
                List<String> ins = bb.instrs();
                for (int ii = ins.size() - 1; ii >= 0; ii--) {
                    String s = stripMeta(ins.get(ii).strip());
                    if (pPhi.matcher(s).matches()) continue;
                    String dn = null;
                    Matcher md = pDef.matcher(s);
                    if (md.find()) dn = md.group(1);
                    if (dn != null && tracked.contains(dn)) {
                        for (String x : live) {
                            if (x.equals(dn)) continue;
                            interfere.get(dn).add(x);
                            interfere.get(x).add(dn);
                        }
                        live.remove(dn);
                    }
                    String rhs = s.contains("=") ? s.substring(s.indexOf('=') + 1) : s;
                    Matcher mu = pUse.matcher(rhs);
                    while (mu.find()) addResolvedRef(mu.group(1), tracked, live, refAliases);
                }
                // All phis defined at entry of bb interfere with each other and with live-through values.
                List<String> pds = phiDefsByBlock.get(bb.label());
                for (String pd : pds) {
                    if (!tracked.contains(pd)) continue;
                    for (String x : live) {
                        if (x.equals(pd)) continue;
                        interfere.get(pd).add(x);
                        interfere.get(x).add(pd);
                    }
                    for (String pd2 : pds) {
                        if (pd2.equals(pd) || !tracked.contains(pd2)) continue;
                        interfere.get(pd).add(pd2);
                        interfere.get(pd2).add(pd);
                    }
                }
            }

            Map<String, List<String>> groups = new LinkedHashMap<>();
            for (String phi : phiIncomings.keySet()) groups.put(phi, new ArrayList<>(List.of(phi)));
            for (var e : phiIncomings.entrySet()) {
                String phi = e.getKey();
                int pBits = promotedBits(phi);
                if (pBits != 8 && pBits != 16 && pBits != 32) continue;
                List<String> grp = groups.get(phi);
                for (String vn : e.getValue()) {
                    if (!tracked.contains(vn) || allPhis.contains(vn) || phiRegAlias.containsKey(vn)) continue;
                    if (promotedBits(vn) != pBits) continue;
                    boolean conflict = false;
                    for (String m : grp) {
                        if (interfere.get(vn).contains(m)) { conflict = true; break; }
                    }
                    if (!conflict) {
                        phiRegAlias.put(vn, phi);
                        grp.add(vn);
                        int addW = accessCounts.getOrDefault(vn, 0);
                        accessCounts.merge(phi, addW, Integer::sum);
                        accessCounts.remove(vn);
                    }
                }
            }
            for (var e : phiIncomings.entrySet()) {
                String rPhi = canonicalRegName(e.getKey());
                int pBits = promotedBits(rPhi);
                if (pBits != 8 && pBits != 16 && pBits != 32) continue;
                if (originalAllocaNames.contains(rPhi) || regOnly.contains(rPhi) || xhlOnly.contains(rPhi)
                        || deferredExt.containsKey(rPhi) || addressAliasBase.containsKey(rPhi)
                        || allocaConstGepBase.containsKey(rPhi)) continue;
                List<String> grpA = groups.get(rPhi);
                if (grpA == null) continue;
                for (String vn : e.getValue()) {
                    if (!allPhis.contains(vn) || !tracked.contains(vn)) continue;
                    String rVn = canonicalRegName(vn);
                    if (rVn.equals(rPhi) || promotedBits(rVn) != pBits) continue;
                    if (originalAllocaNames.contains(rVn) || regOnly.contains(rVn) || xhlOnly.contains(rVn)
                            || deferredExt.containsKey(rVn) || addressAliasBase.containsKey(rVn)
                            || allocaConstGepBase.containsKey(rVn)) continue;
                    List<String> grpB = groups.get(rVn);
                    if (grpB == null) continue;
                    boolean conflict = false;
                    for (String m1 : grpA) {
                        Set<String> inf = interfere.get(m1);
                        for (String m2 : grpB) {
                            if (inf.contains(m2)) { conflict = true; break; }
                        }
                        if (conflict) break;
                    }
                    if (!conflict) {
                        for (String m2 : grpB) phiRegAlias.put(m2, rPhi);
                        grpA.addAll(grpB);
                        groups.remove(rVn);
                        int addW = accessCounts.getOrDefault(rVn, 0);
                        accessCounts.merge(rPhi, addW, Integer::sum);
                        accessCounts.remove(rVn);
                    }
                }
            }
        }

        void pruneUnpromotedPhiAliases() {
            if (phiRegAlias.isEmpty()) return;
            phiRegAlias.entrySet().removeIf(e -> {
                String p = e.getValue();
                boolean promoted = p.equals(bcSlotName) || p.equals(deSlotName)
                    || p.equals(ixSlotName) || p.equals(iySlotName) || p.equals(izSlotName)
                    || isBankPromoted(p);
                return !promoted;
            });
        }

        // A GEP pointer home costs a callee save/restore; pointers that are not
        // accessed in a loop, or rarely, keep the stack treatment and late leaf passes.
        static final int MIN_GEP_POINTER_PROMOTION_WEIGHT = 4;
        final Set<String> coldGepPointers = new HashSet<>();

        /** Find `%p = getelementptr <scalar>, ptr %alloca, i32 C` (including chained
         *  constant GEPs) whose base is an escaping stack alloca. Rematerializing them
         *  directly as `(xsp+off)` / `lda reg, xsp+off` avoids 4-byte pointer spill slots
         *  and indirect loads/stores through XHL. */
        void detectAllocaConstGeps(List<BasicBlock> bbs) {
            if (experimentalRegisterAllocation || isRawAsm || originalAllocaNames.isEmpty()) return;
            Pattern gepScalar = Pattern.compile(
                "^%([\\w.]+)\\s*=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*(i8|i16|i32),\\s*ptr\\s+%([\\w.]+),\\s*i(?:32|64)\\s+(-?\\d+)\\s*(?:,\\s*!.*)?$");
            Pattern gepArr = Pattern.compile(
                "^%([\\w.]+)\\s*=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*\\[\\d+\\s+x\\s+(i8|i16|i32)\\],\\s*ptr\\s+%([\\w.]+),\\s*i(?:32|64)\\s+0,\\s*i(?:32|64)\\s+(-?\\d+)\\s*(?:,\\s*!.*)?$");
            boolean progress = true;
            while (progress) {
                progress = false;
                for (BasicBlock bb : bbs) for (String raw : bb.instrs()) {
                    String s = raw.strip();
                    Matcher m = gepScalar.matcher(s);
                    if (!m.matches()) m = gepArr.matcher(s);
                    if (!m.matches()) continue;
                    String dst = m.group(1);
                    if (allocaConstGepBase.containsKey(dst)) continue;
                    String ty = m.group(2);
                    String base = m.group(3);
                    long idx;
                    try { idx = Long.parseLong(m.group(4)); } catch (NumberFormatException ex) { continue; }
                    String root;
                    long prevOff;
                    if (originalAllocaNames.contains(base)) {
                        root = base;
                        prevOff = 0;
                    } else if (allocaConstGepBase.containsKey(base)) {
                        root = allocaConstGepBase.get(base);
                        prevOff = allocaConstGepOffset.get(base);
                    } else {
                        continue;
                    }
                    int elemSize = ty.equals("i8") ? 1 : (ty.equals("i16") ? 2 : 4);
                    long totalOff = prevOff + idx * elemSize;
                    int allocSize = valueSizeBytes.getOrDefault(root, 0);
                    if (totalOff < 0 || totalOff >= allocSize || totalOff > 32000) continue;
                    allocaConstGepBase.put(dst, root);
                    allocaConstGepOffset.put(dst, (int) totalOff);
                    xhlOnly.remove(dst);
                    regOnly.remove(dst);
                    accessCounts.remove(dst);
                    progress = true;
                }
            }
        }

        /** Find `%p = getelementptr i8, ptr %base, i32 C` whose every use is the address
         * operand of a load/store. Their access weight is credited to the base, so a hot
         * struct pointer can win an exclusive register and fold the field offsets. */
        void detectAddressAliases(List<BasicBlock> bbs, Set<Integer> loopBlockIndexes,
                                  int[] loopDepth, Set<String> phiUsed) {
            if (experimentalRegisterAllocation || isRawAsm) return;
            Pattern gep = Pattern.compile(
                "^%([\\w.]+)\\s*=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*i8,\\s*ptr\\s+%([\\w.]+),\\s*i(?:32|64)\\s+(\\d+)\\s*(?:,\\s*!.*)?$");
            Set<String> params = new HashSet<>();
            for (Param p : parseParams()) if (p.name() != null) params.add(p.name());
            Map<String, String> base = new LinkedHashMap<>();
            Map<String, Integer> offset = new LinkedHashMap<>();
            for (BasicBlock bb : bbs) for (String raw : bb.instrs()) {
                Matcher m = gep.matcher(raw.strip());
                if (!m.matches()) continue;
                int c = Integer.parseInt(m.group(3));
                String b = m.group(2);
                if (c > 127 || phiUsed.contains(m.group(1)) || originalAllocaNames.contains(b)
                        || allocaConstGepBase.containsKey(m.group(1)) || allocaConstGepBase.containsKey(b)
                        || params.contains(b) || regOnly.contains(b) || xhlOnly.contains(b)) continue;
                base.put(m.group(1), b);
                offset.put(m.group(1), c);
            }
            if (base.isEmpty()) return;
            base.keySet().removeIf(base::containsValue);
            Map<String, Integer> weights = new HashMap<>();
            Set<String> rejected = new HashSet<>();
            Pattern name = Pattern.compile("%([\\w.]+)");
            Pattern load = Pattern.compile("^%[\\w.]+\\s*=\\s*load\\s+(?:volatile\\s+)?\\S+,\\s*ptr\\s+%([\\w.]+)\\s*(?:,.*)?$");
            Pattern store = Pattern.compile("^store\\s+(?:volatile\\s+)?\\S+\\s+(.*?),\\s*ptr\\s+%([\\w.]+)\\s*(?:,.*)?$");
            for (int bi = 0; bi < bbs.size(); bi++) {
                int weight = promotionWeight(loopBlockIndexes, loopDepth, bi);
                for (String raw : bbs.get(bi).instrs()) {
                    String s = raw.strip();
                    Matcher def = gep.matcher(s);
                    String defined = def.matches() ? def.group(1) : null;
                    String address = null;
                    Matcher l = load.matcher(s), st = store.matcher(s);
                    if (l.matches()) address = l.group(1);
                    else if (st.matches()) address = st.group(2);
                    String rhs = s.contains("=") && !s.startsWith("store ") ? s.substring(s.indexOf('=') + 1) : s;
                    Matcher uses = name.matcher(rhs);
                    int addressUses = 0;
                    while (uses.find()) {
                        String n = uses.group(1);
                        if (!base.containsKey(n) || n.equals(defined)) continue;
                        if (n.equals(address) && addressUses++ == 0) weights.merge(n, weight, Integer::sum);
                        else rejected.add(n);
                    }
                }
            }
            for (String n : base.keySet()) {
                if (rejected.contains(n) || !weights.containsKey(n)) continue;
                addressAliasBase.put(n, base.get(n));
                addressAliasOffset.put(n, offset.get(n));
                Integer own = accessCounts.remove(n);
                if (own != null) addressAliasCounts.put(n, own);
                accessCounts.merge(base.get(n), weights.get(n), Integer::sum);
            }
        }

        /** 32-bit register name homing pointer `name` exclusively, or null. */
        String ordinaryPointerRegister(String name) {
            if (name == null || originalAllocaNames.contains(name)) return null;
            if (name.equals(bcSlotName) && bcSlotBits == 32) return "xbc";
            if (name.equals(deSlotName) && deSlotBits == 32) return "xde";
            if (name.equals(ixSlotName) && ixSlotBits == 32) return "xix";
            if (name.equals(iySlotName) && iySlotBits == 32) return "xiy";
            if (name.equals(izSlotName) && izSlotBits == 32) return "xiz";
            return null;
        }

        String ordinaryPointerMemory(String name) {
            String reg = ordinaryPointerRegister(name);
            return reg == null ? null : "(" + reg + "+0)";
        }

        /** Activate aliases whose base won an exclusive ordinary register; return the
         * others' access counts so later bank passes can still home them. */
        void activateAddressAliases() {
            for (var entry : addressAliasBase.entrySet()) {
                String n = entry.getKey(), b = entry.getValue();
                String reg = ordinaryPointerRegister(b);
                if (reg != null) {
                    activeAddressAliases.put(n, "(" + reg + "+" + addressAliasOffset.get(n) + ")");
                    xhlOnly.remove(n);
                } else if (addressAliasCounts.containsKey(n) && !coldGepPointers.contains(n)) {
                    accessCounts.put(n, addressAliasCounts.get(n));
                }
            }
        }

        static Set<Integer> naturalLoopBlockIndexes(List<BasicBlock> bbs) {
            Map<String, Integer> byLabel = new HashMap<>();
            for (int i = 0; i < bbs.size(); i++) byLabel.put(bbs.get(i).label(), i);
            Set<Integer> loopBlocks = new LinkedHashSet<>();
            for (int i = 0; i < bbs.size(); i++) {
                for (String succ : successorsOf(bbs.get(i))) {
                    Integer header = byLabel.get(succ);
                    if (header == null || header > i) continue;
                    for (int j = header; j <= i; j++) loopBlocks.add(j);
                }
            }

            return loopBlocks;
        }

        /**
         * Loop-nesting depth of each basic block, indexed by block position.
         *
         * A back-edge i->header (header <= i) defines a natural loop spanning
         * blocks [header..i]; every block in that span gets +1 depth. Nested
         * loops therefore accumulate depth. Used by the register-promotion
         * ranking to weight promotion candidates by 4^depth so that values live
         * in the hottest (deepest) loops win the five callee-saved registers.
         */
        static int[] loopDepths(List<BasicBlock> bbs) {
            Map<String, Integer> byLabel = new HashMap<>();
            for (int i = 0; i < bbs.size(); i++) byLabel.put(bbs.get(i).label(), i);
            int[] depth = new int[bbs.size()];
            for (int i = 0; i < bbs.size(); i++) {
                for (String succ : successorsOf(bbs.get(i))) {
                    Integer header = byLabel.get(succ);
                    if (header == null || header > i) continue;   // only back-edges
                    for (int j = header; j <= i; j++) depth[j]++;
                }
            }

            return depth;
        }

        /** Promotion access weight for block bi: 1, or 2 inside any loop.
         *  Depth-weighted variant (4^depth): available via loopDepths(),
         *  currently unused (measured cycle-neutral on reference ROMs). */
        static int promotionWeight(Set<Integer> loopBlockIndexes, int[] loopDepth, int bi) {
            if (loopDepth == null) return loopBlockIndexes.contains(bi) ? 2 : 1;
            int d = Math.min(loopDepth[bi], 10);   // 4^10 fits comfortably in int
            int w = 1;
            for (int k = 0; k < d; k++) w *= 4;
            return w;
        }

        // Pass 2: assign promoted registers (BC/DE/IX/IY/IZ) to the top-5 most-accessed
        // values. Must run after analyzeValues() and before allocSlots().
        void assignRegisters() {
            if (isInterrupt) return;
            // Promotion threshold: >=2 accesses. BC/DE/IX/IY/IZ are callee-saved by
            // generated functions, so values used in call-containing blocks are still
            // profitable register candidates instead of forced through stack slots.
            Map<String, Integer> candidates = new LinkedHashMap<>(accessCounts);
            candidates.entrySet().removeIf(e -> e.getValue() < 2);
            // An addressable alloca can be read or written through a passed
            // pointer. Callee-save registers preserve registers, not coherence
            // with that memory cell; do not promote escaped storage.
            List<BasicBlock> bbs = parseBody();
            for (String name : originalAllocaNames)
                if (allocaEscapes(name, bbs)) candidates.remove(name);
            // All phi participants are now eligible for promotion. The parallel-copy
            // sequencer (emitParallelPhiCopies) uses a scratch stack slot to break any
            // register-to-register cycles on phi edges, so no pre-filter is needed.
            // Pick top-5 by weighted access count. For ties, prefer values that are
            // passed to calls; promoting them removes concrete argument spill/reload
            // traffic in call-heavy loops.
            List<Map.Entry<String, Integer>> ranked = new ArrayList<>(candidates.entrySet());
            ranked.sort((a, b) -> {
                int byCount = Integer.compare(b.getValue(), a.getValue());
                if (byCount != 0) return byCount;
                int byCallArg = Boolean.compare(callArgValues.contains(b.getKey()), callArgValues.contains(a.getKey()));
                if (byCallArg != 0) return byCallArg;
                return 0;
            });

            List<String> picks = new ArrayList<>();
            for (int i = 0; i < 5 && i < ranked.size(); i++) picks.add(ranked.get(i).getKey());
            // Fixed rank order BC, DE, IX, IY, IZ. This order is deliberately
            // not reshuffled by access-frequency. An earlier experiment routed
            // narrow values to BC/DE and pointer/32-bit values to IX/IY/IZ;
            // it regressed (_mp_play_hw in bomberman crashed due to an
            // emitter path that produced a mishandled addressing form).
            // ISR save trimming (trimIsrSaves) provides the register-allocation
            // win without changing register assignment.
            assignBC(picks.size() > 0 ? picks.get(0) : null);
            assignDE(picks.size() > 1 ? picks.get(1) : null);
            assignIX(picks.size() > 2 ? picks.get(2) : null);
            assignIY(picks.size() > 3 ? picks.get(3) : null);
            assignIZ(picks.size() > 4 ? picks.get(4) : null);

            // Ranks 6..13 spill over into the bank-1/2 register pool (see BANK_REG_KEYS),
            // in fixed order. Same callee-saved treatment as BC/DE/IX/IY/IZ.
            for (int i = 0; i < bankRegisterCount(); i++) {
                int rank = 5 + i;
                assignBank(i, rank < ranked.size() ? ranked.get(rank).getKey() : null);
            }
        }

        private void assignBank(int idx, String n) {
            if (n == null) return;
            bankSlotName[idx] = n;
            bankSlotBits[idx] = promotedBits(n);
            bankSaveBits[idx] = bankSlotBits[idx];
            useBank[idx] = true;
        }

        // Pass 2b: interval-based bank-register coalescing.
        //
        // assignRegisters() homes at most 13 whole-function values (5 main + 8 bank),
        // one physical register per SSA name. In an unrolled hot loop that mints a
        // fresh short-lived temporary per iteration (e.g. MODE7._update's 8 pixel
        // steps, each with its own x/y accumulator), those temporaries never overlap
        // in time, so one register could serve the whole chain. assignRegisters cannot
        // see that — it ranks names individually and the chain members tie with dozens
        // of other per-step temporaries, so they land on the stack.
        //
        // This pass claims any bank register left UNUSED by assignRegisters() and fills
        // it with a chain of mutually-disjoint-lifetime value names (highest total
        // access count first), removing their stack traffic. It never displaces a value
        // assignRegisters() already promoted, and only coalesces names that would
        // otherwise be spilled — so it can only remove stack traffic, never add a net
        // register store. Phi participants and escaping allocas are excluded.
        void coalesceBankChains() {
            if (isInterrupt) return;
            List<BasicBlock> bbs = parseBody();
            if (bbs.isEmpty()) return;
            // Reclaimable bank registers: those left unused by assignRegisters(), PLUS
            // those currently homing a zext/sext value. A zext/sext result is computed
            // in the WA accumulator and served from the WA cache at every use, so its
            // promoted register is never actually read (its store/reloads are dead and
            // get stripped by AsmOptimizer) — reclaiming it for a real disjoint-lifetime
            // chain removes genuine stack traffic at zero cost. The displaced zext value
            // falls back to the stack+WA-cache path it effectively already uses.
            List<Integer> freeBanks = new ArrayList<>();
            for (int i = 0; i < bankRegisterCount(); i++) {
                if (!useBank[i]) { freeBanks.add(i); continue; }
                String occ = bankSlotName[i];
                if (occ != null && extendDefNames.contains(occ)) {
                    // Reclaim: drop the zext occupant from register homing.
                    useBank[i] = false;
                    bankSlotName[i] = null;
                    freeBanks.add(i);
                }
            }
            if (freeBanks.isEmpty() && !hasShareableBankOccupants(bbs)) return;
            coalesceBankChainsImpl(bbs, freeBanks);
        }

        /** Existing homes remain fixed. Only ordinary SSA occupants in functions
         * with calls may lend their bank to a noninterfering value. Allocas and
         * PHI participants retain their conservative whole-function reservation. */
        boolean hasShareableBankOccupants(List<BasicBlock> bbs) {
            if (!Boolean.parseBoolean(System.getProperty("ngpc.shareOccupiedBanks", "true"))) return false;
            return bbs.stream().flatMap(bb -> bb.instrs().stream()).anyMatch(s -> s.contains("call "));
        }

        private int chainScore(List<String> chain) {
            int s = 0;
            for (String n : chain) s += accessCounts.getOrDefault(n, 0);
            return s;
        }

        private void coalesceBankChainsImpl(List<BasicBlock> bbs, List<Integer> freeBanks) {
            Set<String> phis = phiParticipantNames();
            Set<String> escaping = new LinkedHashSet<>();
            for (String a : originalAllocaNames) if (allocaEscapes(a, bbs)) escaping.add(a);
            Map<String, Integer> occupants = new LinkedHashMap<>();
            if (hasShareableBankOccupants(bbs)) {
                for (int bank = 0; bank < BANK_REG_KEYS.length; bank++) {
                    String name = bankSlotName[bank];
                    if (useBank[bank] && name != null && !phis.contains(name)
                            && !phiRegAlias.containsValue(name)
                            && !originalAllocaNames.contains(name)) occupants.put(name, bank);
                }
            }

            List<String> cands = new ArrayList<>();
            int minCandWeight = isSimpleLeafFunction ? 1 : 2;
            for (Map.Entry<String, Integer> e : accessCounts.entrySet()) {
                String n = e.getKey();
                if (e.getValue() < minCandWeight) continue;
                if (regOnly.contains(n) || xhlOnly.contains(n) || deferredExt.containsKey(n)
                        || deferredCallLoads.containsKey(n) || phiRegAlias.containsKey(n)) continue;
                if (phis.contains(n) || escaping.contains(n) || isBankPromoted(n) && !occupants.containsKey(n)) continue;
                if (n.equals(bcSlotName) || n.equals(deSlotName) || n.equals(ixSlotName)
                        || n.equals(iySlotName) || n.equals(izSlotName)) continue;
                cands.add(n);
            }
            if (cands.isEmpty()) return;

            // Two values may share a bank register only if they never interfere (are
            // never simultaneously live). We compute that from proper CFG liveness, NOT
            // a textual [def..lastUse] interval — with branchy SSA, textual block order
            // differs from execution order, so disjoint index ranges do NOT imply
            // disjoint lifetimes (an interval test miscompiled a track-tile fetch and
            // SAMPLE_2's 54-block doMove wall-collision check).
            Set<String> candSet = new LinkedHashSet<>(cands);
            Map<String, String> refAliases = deferredRefAliases(false);
            // Record which candidates are both defined and used (skip pure-def dead temps).
            Set<String> defined = new HashSet<>(), used = new HashSet<>();
            for (BasicBlock bb : bbs) {
                for (String instr : bb.instrs()) {
                    Matcher md = Pattern.compile("^%([^\\s,=]+)\\s*=").matcher(instr.strip());
                    if (md.find() && candSet.contains(md.group(1))) defined.add(md.group(1));
                    String rhs = instr.contains("=") ? instr.substring(instr.indexOf('=') + 1) : instr;
                    Matcher mu = Pattern.compile("%([^\\s,=()\\[\\]]+)").matcher(rhs);
                    while (mu.find()) addResolvedRef(mu.group(1), candSet, used, refAliases);
                }
            }

            // Per-block upward-exposed use / def sets over the candidate set, then a
            // backward live-in/live-out fixpoint (same algorithm as compactSlots).
            Map<String, List<String>> succ = new HashMap<>();
            for (BasicBlock bb : bbs) succ.put(bb.label(), successorsOf(bb));
            Map<String, Set<String>> useB = new HashMap<>();
            Map<String, Set<String>> defB = new HashMap<>();
            for (BasicBlock bb : bbs) {
                Set<String> u = new LinkedHashSet<>(), d = new LinkedHashSet<>();
                for (String instr : bb.instrs()) {
                    String s = instr.strip();
                    String defName = null;
                    Matcher md = Pattern.compile("^%([^\\s,=]+)\\s*=").matcher(s);
                    if (md.find()) defName = md.group(1).replaceAll(",$", "");
                    String rhs = s.contains("=") ? s.substring(s.indexOf('=') + 1) : s;
                    for (String n : slotRefs(rhs, candSet, refAliases)) {
                        if (!d.contains(n)) u.add(n);
                    }
                    if (defName != null && candSet.contains(defName)) d.add(defName);
                }
                useB.put(bb.label(), u);
                defB.put(bb.label(), d);
            }
            Map<String, Set<String>> liveIn = new HashMap<>(), liveOut = new HashMap<>();
            for (BasicBlock bb : bbs) { liveIn.put(bb.label(), new LinkedHashSet<>());
                                        liveOut.put(bb.label(), new LinkedHashSet<>()); }
            boolean changed = true; int guard = 0;
            while (changed && guard++ < 100000) {
                changed = false;
                for (int bi = bbs.size() - 1; bi >= 0; bi--) {
                    String lbl = bbs.get(bi).label();
                    Set<String> out = new LinkedHashSet<>();
                    for (String s : succ.getOrDefault(lbl, List.of()))
                        out.addAll(liveIn.getOrDefault(s, Set.of()));
                    Set<String> in = new LinkedHashSet<>(out);
                    in.removeAll(defB.get(lbl));
                    in.addAll(useB.get(lbl));
                    if (!out.equals(liveOut.get(lbl))) { liveOut.put(lbl, out); changed = true; }
                    if (!in.equals(liveIn.get(lbl)))   { liveIn.put(lbl, in);   changed = true; }
                }
            }
            List<String> safe = new ArrayList<>();
            for (String n : cands) {
                if (defined.contains(n) && used.contains(n)) safe.add(n);
            }
            if (safe.isEmpty()) return;

            // Build a precise INTERFERENCE graph (not interval overlap). With branchy
            // SSA, textual block order != execution order, so two values with disjoint
            // [first,last] index ranges can still be simultaneously live (verified: a
            // contiguous-interval test miscompiled SAMPLE_2's 54-block doMove). Two
            // values interfere iff one is live at the other's definition point. We walk
            // every instruction backward within each block, carrying a running live set
            // seeded from liveOut, and union it into the interference graph at each step.
            Set<String> safeSet = new LinkedHashSet<>(safe);
            Map<String, Set<String>> interfere = new HashMap<>();
            for (String n : safe) interfere.put(n, new LinkedHashSet<>());
            for (BasicBlock bb : bbs) {
                Set<String> live = new LinkedHashSet<>();
                for (String n : liveOut.get(bb.label())) if (safeSet.contains(n)) live.add(n);
                List<String> ins = bb.instrs();
                for (int ii = ins.size() - 1; ii >= 0; ii--) {
                    String s = ins.get(ii).strip();
                    String defName = null;
                    Matcher md = Pattern.compile("^%([^\\s,=]+)\\s*=").matcher(s);
                    if (md.find()) defName = md.group(1).replaceAll(",$", "");
                    // Everything live here mutually interferes.
                    for (String x : live)
                        for (String y : live)
                            if (!x.equals(y)) interfere.get(x).add(y);
                    // Definition kills the value; its def point interferes with all
                    // currently-live values (so a later-defined value sharing its reg is
                    // forbidden if still live here).
                    if (defName != null && safeSet.contains(defName)) {
                        for (String x : live) {
                            if (x.equals(defName)) continue;
                            interfere.get(defName).add(x);
                            interfere.get(x).add(defName);
                        }
                        live.remove(defName);
                    }
                    String rhs = s.contains("=") ? s.substring(s.indexOf('=') + 1) : s;
                    Matcher mu = Pattern.compile("%([^\\s,=()\\[\\]]+)").matcher(rhs);
                    while (mu.find()) addResolvedRef(mu.group(1), safeSet, live, refAliases);
                }
            }

            // Greedy graph coloring into chains (each chain = one register's non-
            // interfering value set). Process by descending access count so the hottest
            // values are placed first.
            safe.sort((a, b) -> Integer.compare(accessCounts.getOrDefault(b, 0),
                                                accessCounts.getOrDefault(a, 0)));
            List<List<String>> chains = new ArrayList<>();
            // Seed fixed colors before spilling candidates. Never evict a live
            // occupant or change the original primary register rank order.
            for (String occupant : occupants.keySet()) {
                if (safeSet.contains(occupant)) chains.add(new ArrayList<>(List.of(occupant)));
            }
            int fixedChains = chains.size();
            for (String n : safe) {
                if (occupants.containsKey(n)) continue;
                int placed = -1;
                for (int c = 0; c < chains.size(); c++) {
                    if (c < fixedChains && promotedBits(n) != promotedBits(chains.get(c).get(0))) continue;
                    boolean conflict = false;
                    for (String m : chains.get(c))
                        if (interfere.get(n).contains(m)) { conflict = true; break; }
                    if (!conflict) { placed = c; break; }
                }
                if (placed < 0) { chains.add(new ArrayList<>()); placed = chains.size() - 1; }
                chains.get(placed).add(n);
            }

            for (int c = 0; c < fixedChains; c++) {
                List<String> chain = chains.get(c);
                int bank = occupants.get(chain.get(0));
                for (int k = 1; k < chain.size(); k++) {
                    bankAlias.put(chain.get(k), bank);
                    bankSlotBits[bank] = Math.max(bankSlotBits[bank], promotedBits(chain.get(k)));
                }
                bankSaveBits[bank] = Math.max(bankSaveBits[bank], bankSlotBits[bank]);
            }
            chains = new ArrayList<>(chains.subList(fixedChains, chains.size()));
            chains.sort((x, y) -> Integer.compare(chainScore(y), chainScore(x)));
            int taken = 0;
            int minChainScore = isSimpleLeafFunction ? 2 : 3;
            for (List<String> chain : chains) {
                if (taken >= freeBanks.size()) break;
                if (chainScore(chain) < minChainScore) continue; // must save >= def + reloads
                int bank = freeBanks.get(taken++);
                int maxBits = 0;
                for (String n : chain) maxBits = Math.max(maxBits, promotedBits(n));
                bankSlotName[bank] = chain.get(0);
                bankSlotBits[bank] = maxBits;
                bankSaveBits[bank] = maxBits;
                useBank[bank] = true;
                for (int k = 1; k < chain.size(); k++) bankAlias.put(chain.get(k), bank);
            }
        }

        /** Lend fixed/free bank colors to equal-width PHI participants using edge
         * liveness. Every existing alias participates in the interference proof;
         * mutable, unresolved and mixed-width colors remain reserved. */
        void coalescePhiBankHomes() {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation
                    || !Boolean.parseBoolean(System.getProperty("ngpc.coalescePhiBanks", "true"))) return;
            List<BasicBlock> blocks = parseBody();
            if (!hasShareableBankOccupants(blocks)
                    || blocks.stream().flatMap(b -> b.instrs().stream()).anyMatch(s -> s.contains("asm "))) return;
            Set<String> phis = phiParticipantNames();
            Set<String> candidates = new LinkedHashSet<>();
            Map<Integer, List<String>> groups = new LinkedHashMap<>();
            List<Integer> freeBanks = new ArrayList<>();
            boolean allocateFree = Boolean.parseBoolean(System.getProperty("ngpc.allocatePhiBanks", "true"));
            for (int bank = 0; bank < bankRegisterCount(); bank++)
                if (allocateFree && !useBank[bank] && bankSlotName[bank] == null
                        && !bankAlias.containsValue(bank)) freeBanks.add(bank);
            Set<String> definitions = new LinkedHashSet<>();
            Pattern definitionPattern = Pattern.compile("^%([\\w.]+)\\s*=");
            for (BasicBlock block : blocks) for (String instruction : block.instrs()) {
                Matcher definition = definitionPattern.matcher(instruction.strip());
                if (definition.find()) definitions.add(definition.group(1));
            }
            for (int bank = 0; bank < BANK_REG_KEYS.length; bank++) {
                String occupant = bankSlotName[bank];
                if (!useBank[bank] || occupant == null) continue;
                List<String> members = new ArrayList<>(List.of(occupant));
                for (var alias : bankAlias.entrySet()) if (alias.getValue() == bank) members.add(alias.getKey());
                List<String> phiMembers = new ArrayList<>();
                for (var alias : phiRegAlias.entrySet()) if (members.contains(alias.getValue())) phiMembers.add(alias.getKey());
                members.addAll(phiMembers);
                final int colorBits = bankSlotBits[bank];
                if (members.stream().anyMatch(name -> originalAllocaNames.contains(name)
                        || !definitions.contains(name) || promotedBits(name) != colorBits)) continue;
                groups.put(bank, members); candidates.addAll(members);
            }
            if (groups.isEmpty() && freeBanks.isEmpty()) return;
            // Build candidate PHI units: either a singleton PHI participant, or a
            // phiRegAlias root together with all its coalesced loop-update members.
            Map<String, List<String>> candUnits = new LinkedHashMap<>();
            for (String name : accessCounts.keySet()) {
                if (!phis.contains(name) || !definitions.contains(name)
                        || accessCounts.get(name) < 2 || isBankPromoted(name)
                        || phiRegAlias.containsKey(name)
                        || originalAllocaNames.contains(name) || regOnly.contains(name) || xhlOnly.contains(name)
                        || deferredExt.containsKey(name) || deferredCallLoads.containsKey(name)
                        || name.equals(bcSlotName) || name.equals(deSlotName) || name.equals(ixSlotName)
                        || name.equals(iySlotName) || name.equals(izSlotName)) continue;
                int bits = promotedBits(name);
                if (bits != 8 && bits != 16 && bits != 32) continue;
                List<String> unit = new ArrayList<>();
                unit.add(name);
                boolean unitOk = true;
                if (phiRegAlias.containsValue(name)) {
                    for (var alias : phiRegAlias.entrySet()) {
                        if (!alias.getValue().equals(name)) continue;
                        String m = alias.getKey();
                        if (!definitions.contains(m) || isBankPromoted(m)
                                || originalAllocaNames.contains(m) || regOnly.contains(m) || xhlOnly.contains(m)
                                || deferredExt.containsKey(m) || deferredCallLoads.containsKey(m)
                                || m.equals(bcSlotName) || m.equals(deSlotName) || m.equals(ixSlotName)
                                || m.equals(iySlotName) || m.equals(izSlotName)
                                || promotedBits(m) != bits) {
                            unitOk = false;
                            break;
                        }
                        unit.add(m);
                    }
                }
                if (!unitOk) continue;
                candUnits.put(name, unit);
                candidates.addAll(unit);
            }
            if (candUnits.isEmpty()) return;
            Map<String, Set<String>> interference;
            try { interference = PhiSpillCoalescer.interference(blocks, candidates, deferredRefAliases(false)); }
            catch (IllegalArgumentException ex) { return; }
            boolean changed = false;
            List<String> orderedRoots = new ArrayList<>(candUnits.keySet());
            orderedRoots.sort((a, b) -> Integer.compare(chainScore(candUnits.get(b)), chainScore(candUnits.get(a))));
            List<List<String>> unplacedUnits = new ArrayList<>();
            for (String root : orderedRoots) {
                List<String> unit = candUnits.get(root);
                // Verify internal non-interference among all members of this PHI alias group.
                boolean internalOk = true;
                for (int i = 0; i < unit.size() && internalOk; i++) {
                    Set<String> adj = interference.get(unit.get(i));
                    for (int j = i + 1; j < unit.size(); j++) {
                        if (adj.contains(unit.get(j))) { internalOk = false; break; }
                    }
                }
                if (!internalOk) continue;
                int bits = promotedBits(root);
                boolean placed = false;
                for (var entry : groups.entrySet()) {
                    int bank = entry.getKey(); List<String> group = entry.getValue();
                    if (bits != bankSlotBits[bank]) continue;
                    boolean conflicts = false;
                    for (String m : unit) {
                        if (group.stream().anyMatch(interference.get(m)::contains)) { conflicts = true; break; }
                    }
                    if (conflicts) continue;
                    bankAlias.put(root, bank);
                    group.addAll(unit);
                    changed = true;
                    placed = true;
                    break;
                }
                if (!placed) unplacedUnits.add(unit);
            }
            // Existing homes stay fixed. Color only remaining immutable units,
            // at one physical width per color, then pay a new callee save only
            // for groups meeting the ordinary bank-chain profitability threshold.
            List<List<List<String>>> newUnitGroups = new ArrayList<>();
            for (List<String> unit : unplacedUnits) {
                int bits = promotedBits(unit.get(0));
                List<List<String>> chosen = null;
                for (List<List<String>> ug : newUnitGroups) {
                    if (bits != promotedBits(ug.get(0).get(0))) continue;
                    boolean conflicts = false;
                    for (String m : unit) {
                        for (List<String> other : ug) {
                            if (other.stream().anyMatch(interference.get(m)::contains)) { conflicts = true; break; }
                        }
                        if (conflicts) break;
                    }
                    if (!conflicts) { chosen = ug; break; }
                }
                if (chosen == null) { chosen = new ArrayList<>(); newUnitGroups.add(chosen); }
                chosen.add(unit);
            }
            newUnitGroups.sort((a, b) -> Integer.compare(
                a.stream().mapToInt(this::chainScore).sum(),
                b.stream().mapToInt(this::chainScore).sum()) * -1);
            int taken = 0;
            for (List<List<String>> ug : newUnitGroups) {
                if (taken >= freeBanks.size()) break;
                int score = ug.stream().mapToInt(this::chainScore).sum();
                if (score < 3) continue;
                int bank = freeBanks.get(taken++);
                assignBank(bank, ug.get(0).get(0));
                for (int k = 1; k < ug.size(); k++) bankAlias.put(ug.get(k).get(0), bank);
                changed = true;
            }
            // Reserve before parameter offsets: PHI cycles may not grow the
            // frame lazily, nor share the GEP/store emitter scratch slot.
            if (changed && !slots.containsKey("__phi_register_cycle")) allocSlot("__phi_register_cycle", 4);
        }

        /** True if SSA value `n` is homed in a bank-1/bank-2 register (no stack slot). */
        private boolean isBankPromoted(String n) {
            return bankIndexOf(n) >= 0;
        }

        /** Index into BANK_REG_* for the bank register homing `n`, or -1. Includes
         *  interval-coalesced alias names (see bankAlias). */
        private int bankIndexOf(String n) {
            if (n == null) return -1;
            for (int i = 0; i < BANK_REG_KEYS.length; i++) {
                if (useBank[i] && n.equals(bankSlotName[i])) return i;
            }
            Integer aliased = bankAlias.get(n);
            if (aliased != null && useBank[aliased]) return aliased;
            return -1;
        }

        int bankValueBits(String name, int bank) {
            Integer loopBits = loopBankValueBits.get(name);
            if (loopBits != null) return loopBits;
            // Width the value was actually written with. The live width in bankSlotBits
            // follows emission order, not control flow: the block that reads a value can
            // be emitted after another chain member changed the register's live width.
            Integer written = bankWriteBits.get(name);
            return written != null ? written : promotedBits(name);
        }

        /** Bounded residency for hot single-block PHI loops. A narrow fixed
         * color may be widened only with complete immutable-member interference
         * and name-specific reload widths. No eviction or lane packing. */
        void allocateLoopPhiBanks() {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation
                    || !Boolean.parseBoolean(System.getProperty("ngpc.loopPhiBanks", "true"))) return;
            List<BasicBlock> blocks = parseBody();
            if (!hasShareableBankOccupants(blocks)
                    || blocks.stream().flatMap(b -> b.instrs().stream()).anyMatch(s -> s.contains("asm "))) return;
            Set<String> definitions = new LinkedHashSet<>(), phis = new LinkedHashSet<>();
            Pattern definition = Pattern.compile("^%([\\w.]+)\\s*=");
            Pattern phi = Pattern.compile("^%([\\w.]+)\\s*=\\s*phi\\s+i32\\s+.*");
            for (BasicBlock block : blocks) {
                boolean loop = successorsOf(block).contains(block.label())
                    && block.instrs().stream().noneMatch(s -> s.contains("call ") || s.contains("asm ")
                        || s.startsWith("memfill ") || s.startsWith("memcopy ") || s.startsWith("memmove "));
                for (String raw : block.instrs()) {
                    String s = raw.strip(); Matcher d = definition.matcher(s);
                    if (d.find()) definitions.add(d.group(1));
                    Matcher p = phi.matcher(s);
                    if (loop && p.matches()) phis.add(p.group(1));
                }
            }
            phis.removeIf(n -> accessCounts.getOrDefault(n, 0) < 6 || promotedBits(n) != 32
                || originalAllocaNames.contains(n) || regOnly.contains(n) || xhlOnly.contains(n)
                || isBankPromoted(n) || phiRegAlias.containsValue(n) || phiRegAlias.containsKey(n) || n.equals(bcSlotName) || n.equals(deSlotName)
                || n.equals(ixSlotName) || n.equals(iySlotName) || n.equals(izSlotName));
            if (phis.isEmpty()) return;
            Map<Integer, List<String>> groups = new LinkedHashMap<>();
            Set<String> candidates = new LinkedHashSet<>(phis);
            for (int bank = 0; bank < BANK_REG_KEYS.length; bank++) {
                if (!useBank[bank] || bankSlotName[bank] == null || bankSaveBits[bank] >= 32) continue;
                List<String> members = new ArrayList<>(List.of(bankSlotName[bank]));
                for (var entry : bankAlias.entrySet()) if (entry.getValue() == bank) members.add(entry.getKey());
                List<String> phiMembers = new ArrayList<>();
                for (var entry : phiRegAlias.entrySet()) if (members.contains(entry.getValue())) phiMembers.add(entry.getKey());
                members.addAll(phiMembers);
                if (members.stream().anyMatch(n -> !definitions.contains(n) || originalAllocaNames.contains(n)
                        || regOnly.contains(n) || xhlOnly.contains(n)
                        || (promotedBits(n) != 8 && promotedBits(n) != 16))) continue;
                groups.put(bank, members); candidates.addAll(members);
            }
            if (groups.isEmpty()) return;
            Map<String, Set<String>> graph;
            try { graph = PhiSpillCoalescer.interference(blocks, candidates, deferredRefAliases(false)); }
            catch (IllegalArgumentException ex) { return; }
            for (String name : phis) for (var entry : groups.entrySet()) {
                List<String> members = entry.getValue();
                if (members.stream().anyMatch(graph.get(name)::contains)) continue;
                int bank = entry.getKey();
                for (String member : members) loopBankValueBits.put(member, promotedBits(member));
                loopBankValueBits.put(name, 32); bankAlias.put(name, bank); members.add(name);
                bankSaveBits[bank] = 32; bankSlotBits[bank] = 32;
                if (!slots.containsKey("__phi_register_cycle")) allocSlot("__phi_register_cycle", 4);
                break;
            }
        }


        private void assignBC(String n) {
            if (n == null) return;
            bcSlotName = n; bcSlotBits = promotedBits(n); bcSaveBits = bcSlotBits; useXBC = true; bcNeedsSpillAroundCall = false;
        }

        private void assignDE(String n) {
            if (n == null) return;
            deSlotName = n; deSlotBits = promotedBits(n); deSaveBits = deSlotBits; useXDE = true; deNeedsSpillAroundCall = false;
        }

        private void assignIX(String n) {
            if (n == null) return;
            ixSlotName = n; ixSlotBits = promotedBits(n); ixSaveBits = ixSlotBits; useXIX = true; ixNeedsSpillAroundCall = false;
        }

        private void assignIY(String n) {
            if (n == null) return;
            iySlotName = n; iySlotBits = promotedBits(n); iySaveBits = iySlotBits; useXIY = true; iyNeedsSpillAroundCall = false;
        }

        private void assignIZ(String n) {
            if (n == null) return;
            izSlotName = n; izSlotBits = promotedBits(n); izSaveBits = izSlotBits; useXIZ = true; izNeedsSpillAroundCall = false;
        }

        Set<String> phiParticipantNames() {
            Set<String> names = new LinkedHashSet<>();
            Pattern phi = Pattern.compile("%([^\\s,=]+)\\s*=\\s*phi\\s+\\S+\\s+(.*)");
            for (BasicBlock bb : parseBody()) {
                for (String instr : bb.instrs()) {
                    Matcher matcher = phi.matcher(instr.strip());
                    if (!matcher.matches()) continue;
                    names.add(matcher.group(1).replaceAll(",$", ""));
                    for (String pair : extractPhiPairs(matcher.group(2))) {
                        int comma = lastTopLevelComma(pair);
                        if (comma < 0) continue;
                        String value = pair.substring(0, comma).trim().replaceAll(",$", "");
                        if (value.startsWith("%")) names.add(value.substring(1));
                    }
                }
            }

            return names;
        }

        /**
         * True if a phi participant is safe to promote to a callee-saved register.
         *
         * Phi copies on an edge are emitted sequentially (loadToWA src; storeWAtoSlot
         * dst). The parallel-copy hazard: a value that is BOTH the source of one copy
         * and the destination of another on the same edge can be clobbered before it
         * is read. We sidestep it entirely by promoting only phi RESULTS that never
         * appear as a phi SOURCE anywhere — their register is only ever written by an
         * edge copy (dst), never read-then-overwritten on an edge. Loop-carried vars
         * that feed themselves (source == result) are therefore excluded.
         */
        boolean phiSafeToPromote(String name) {
            Pattern phi = Pattern.compile("%([^\\s,=]+)\\s*=\\s*phi\\s+\\S+\\s+(.*)");
            boolean isResult = false;
            for (BasicBlock bb : parseBody()) {
                for (String instr : bb.instrs()) {
                    Matcher m = phi.matcher(instr.strip());
                    if (!m.matches()) continue;
                    if (m.group(1).replaceAll(",$", "").equals(name)) isResult = true;
                    for (String pair : extractPhiPairs(m.group(2))) {
                        int comma = lastTopLevelComma(pair);
                        if (comma < 0) continue;
                        String value = pair.substring(0, comma).trim().replaceAll(",$", "");
                        if (value.startsWith("%") && value.substring(1).equals(name))
                            return false; // appears as a phi source -> unsafe
                    }
                }
            }
            return isResult;
        }

        /**
         * Initial width of a value promoted to XBC/XDE/XIX/XIY/XIZ.
         *
         * Prefers the SSA def's declared width when it is narrower than the default, so
         * blocks emitted before the def read the register at the same width the def will
         * write it. Falls back to the recorded byte size (allocas, parameters).
         */
        int promotedBits(String name) {
            int fallback = valueSizeBytes.getOrDefault(name, 4) * 8;
            Integer db = valueDefBits.get(name);
            if (db == null || db <= 0 || db >= fallback) return fallback;
            return db <= 8 ? 8 : (db <= 16 ? 16 : 32);
        }

        /** Defer pure single-use non-volatile call-argument loads into emitCall's
         *  right-to-left push loop so multi-argument calls don't spill earlier
         *  loaded arguments to stack slots only to reload them two instructions later. */
        void deferCallArgLoads() {
            List<BasicBlock> bbs = parseBody();
            // Compute exact SSA use counts and PHI/inttoptr-derived pointer sets.
            Map<String, Integer> useCount = new HashMap<>();
            Set<String> phiUsed = new HashSet<>();
            Set<String> inttoptrDerived = new HashSet<>();
            Pattern pDef = Pattern.compile("^%([^\\s,=]+)\\s*=\\s*(.*)$");
            Pattern pUse = Pattern.compile("%([^\\s,=()\\[\\]]+)");
            for (BasicBlock bb : bbs) {
                for (String raw : bb.instrs()) {
                    String s = raw.strip();
                    if (s.contains("= phi")) {
                        Matcher mu = pUse.matcher(s);
                        while (mu.find()) phiUsed.add(mu.group(1));
                    }
                    String rhs = s.contains("=") ? s.substring(s.indexOf('=') + 1) : s;
                    Matcher mu = pUse.matcher(rhs);
                    while (mu.find()) useCount.merge(mu.group(1), 1, Integer::sum);
                    Matcher md = pDef.matcher(s);
                    if (md.find() && md.group(2).contains("inttoptr")) {
                        inttoptrDerived.add(md.group(1));
                    }
                }
            }
            // Propagate inttoptr taint through pointer derivations so MMIO loads are never reordered.
            boolean grew = true;
            while (grew) {
                grew = false;
                for (BasicBlock bb : bbs) {
                    for (String raw : bb.instrs()) {
                        Matcher md = pDef.matcher(raw.strip());
                        if (!md.find()) continue;
                        String dst = md.group(1);
                        if (inttoptrDerived.contains(dst)) continue;
                        String rhs = md.group(2);
                        if (rhs.startsWith("load ")) continue;
                        Matcher mu = pUse.matcher(rhs);
                        while (mu.find()) {
                            if (inttoptrDerived.contains(mu.group(1))) {
                                inttoptrDerived.add(dst);
                                grew = true;
                                break;
                            }
                        }
                    }
                }
            }

            Pattern pLoad = Pattern.compile("^%([^\\s,=]+)\\s*=\\s*load\\s+(i1|i8|i16|i32|ptr),\\s*ptr\\s+(.*)$");
            Pattern pCallee = Pattern.compile("@([^\\s(]+)\\s*$");
            for (BasicBlock bb : bbs) {
                List<String> instrs = bb.instrs();
                for (int ii = 0; ii < instrs.size(); ii++) {
                    String callInstr = instrs.get(ii).strip();
                    if (!callInstr.contains("call ") || callInstr.contains(" asm ")) continue;
                    int parenOpen = callInstr.indexOf('(');
                    int parenClose = callInstr.lastIndexOf(')');
                    if (parenOpen < 0 || parenClose <= parenOpen) continue;
                    Matcher mCallee = pCallee.matcher(callInstr.substring(0, parenOpen));
                    if (!mCallee.find() || mCallee.group(1).startsWith("llvm.")) continue;
                    List<Arg> callArgs = parseCallArgs(callInstr.substring(parenOpen + 1, parenClose));
                    if (callArgs.size() < 2) continue;

                    Map<String, String> argTypesByName = new HashMap<>();
                    for (Arg a : callArgs) {
                        String av = a.val().trim();
                        if (av.startsWith("%")) argTypesByName.put(av.substring(1), a.type());
                    }
                    if (argTypesByName.isEmpty()) continue;

                    for (int k = ii - 1; k >= 0; k--) {
                        String prev = instrs.get(k).strip();
                        if (prev.isEmpty() || prev.startsWith(";")) continue;
                        // Stop at any memory-writing, volatile, control-flow, or call/asm barrier.
                        if (prev.startsWith("store ") || prev.contains("call ") || prev.contains(" asm ")
                                || prev.contains("volatile") || prev.contains("atomic")
                                || prev.contains("cmpxchg") || prev.startsWith("fence")
                                || prev.startsWith("invoke ") || prev.startsWith("br ")
                                || prev.startsWith("switch ") || prev.startsWith("ret ")
                                || prev.contains("= phi")) break;

                        Matcher ml = pLoad.matcher(prev);
                        if (!ml.matches()) continue;
                        String v = ml.group(1);
                        String ty = ml.group(2);
                        String src = stripAlign(ml.group(3).trim());
                        String callArgTy = argTypesByName.get(v);
                        if (callArgTy == null || irTypeBits(callArgTy) != irTypeBits(ty)) continue;
                        if (useCount.getOrDefault(v, 0) != 1 || phiUsed.contains(v)) continue;
                        if (regOnly.contains(v) || xhlOnly.contains(v) || deferredExt.containsKey(v)) continue;
                        if (v.equals(bcSlotName) || v.equals(deSlotName) || v.equals(ixSlotName)
                                || v.equals(iySlotName) || v.equals(izSlotName) || isBankPromoted(v)) continue;
                        if (src.contains("inttoptr")) continue;

                        boolean safeSrc = false;
                        if (src.matches("^@[\\w.$]+$")) {
                            safeSrc = true;
                        } else if (constExprGepOffset(src).isPresent()) {
                            safeSrc = true;
                        } else if (src.startsWith("%")) {
                            String p = src.substring(1);
                            String base = activeAddressAliases.containsKey(p) ? addressAliasBase.get(p) : p;
                            boolean promotedAlloca = originalAllocaNames.contains(p)
                                && (p.equals(bcSlotName) || p.equals(deSlotName) || p.equals(ixSlotName)
                                    || p.equals(iySlotName) || p.equals(izSlotName) || isBankPromoted(p));
                            if (!promotedAlloca && !inttoptrDerived.contains(p)
                                    && (base == null || !inttoptrDerived.contains(base))
                                    && !regOnly.contains(p) && !xhlOnly.contains(p)
                                    && !deferredExt.containsKey(p) && !deferredCallLoads.containsKey(p)
                                    && (base == null || (!regOnly.contains(base) && !xhlOnly.contains(base)))) {
                                safeSrc = true;
                            }
                        }
                        if (safeSrc) {
                            deferredCallLoads.put(v, new DeferredCallLoad(ty, src));
                        }
                    }
                }
                // Also defer a single-use, same-block, non-volatile direct `@global` load
                // used as the LHS of an `icmp` when no store/call/asm/volatile barrier sits
                // between the load and the compare (e.g. `g_oam_pool_n > oam_prio_rest[p]`).
                Pattern pIcmpLhs = Pattern.compile("^%[^\\s,=]+\\s*=\\s*icmp\\s+(?:samesign\\s+)?\\w+\\s+(i8|i16|i32)\\s+%([^\\s,]+),\\s*(.+)$");
                for (int ii = 0; ii < instrs.size(); ii++) {
                    String cmpInstr = instrs.get(ii).strip();
                    Matcher mc = pIcmpLhs.matcher(cmpInstr);
                    if (!mc.matches()) continue;
                    String cmpTy = mc.group(1), lhsName = mc.group(2), rhsRaw = mc.group(3).trim();
                    if (rhsRaw.equals("%" + lhsName)) continue;
                    if (useCount.getOrDefault(lhsName, 0) != 1 || phiUsed.contains(lhsName)) continue;
                    if (regOnly.contains(lhsName) || xhlOnly.contains(lhsName)
                            || deferredExt.containsKey(lhsName) || deferredCallLoads.containsKey(lhsName)) continue;
                    if (lhsName.equals(bcSlotName) || lhsName.equals(deSlotName) || lhsName.equals(ixSlotName)
                            || lhsName.equals(iySlotName) || lhsName.equals(izSlotName) || isBankPromoted(lhsName)) continue;
                    for (int k = ii - 1; k >= 0; k--) {
                        String prev = instrs.get(k).strip();
                        if (prev.isEmpty() || prev.startsWith(";")) continue;
                        if (prev.startsWith("store ") || prev.contains("call ") || prev.contains(" asm ")
                                || prev.contains("volatile") || prev.contains("atomic")
                                || prev.contains("cmpxchg") || prev.startsWith("fence")
                                || prev.startsWith("invoke ") || prev.startsWith("br ")
                                || prev.startsWith("switch ") || prev.startsWith("ret ")
                                || prev.contains("= phi")) break;
                        Matcher ml = pLoad.matcher(prev);
                        if (!ml.matches() || !ml.group(1).equals(lhsName)) continue;
                        String ty = ml.group(2);
                        String src = stripAlign(ml.group(3).trim());
                        if (ty.equals(cmpTy) && src.matches("^@[\\w.$]+$")) {
                            deferredCallLoads.put(lhsName, new DeferredCallLoad(ty, src));
                        }
                        break;
                    }
                }
            }
        }

        // Pass 3: allocate stack slots â€" ONLY for values not assigned to a register.
        // Promoted non-escaping allocas get no stack slot at all.
        void allocSlots() {
            List<BasicBlock> bbs = parseBody();
            // Step A: allocate escaping allocas strictly first so [0..escapedFrameBytes)
            // is a contiguous escaped prefix and [escapedFrameBytes..frameSize) is private.
            List<String> nonEscapingAllocas = new ArrayList<>();
            for (String n : originalAllocaNames) {
                allocaSlots.add(n);
                boolean escaping = allocaEscapes(n, bbs);
                if (escaping) {
                    escapingAllocaNames.add(n);
                    int sz = valueSizeBytes.getOrDefault(n, 2);
                    allocSlot(n, sz);
                } else {
                    nonEscapingAllocas.add(n);
                }
            }
            escapedFrameBytes = frameSize;
            for (String n : nonEscapingAllocas) {
                boolean promoted = n.equals(bcSlotName) || n.equals(deSlotName)
                        || n.equals(ixSlotName) || n.equals(iySlotName) || n.equals(izSlotName)
                        || isBankPromoted(n);
                if (!promoted) {
                    int sz = valueSizeBytes.getOrDefault(n, 2);
                    allocSlot(n, sz);
                }
            }

            // Step B: handle SSA value temps from the scalarized body.
            for (int bi = 0; bi < bbs.size(); bi++) {
                List<String> instrs = bbs.get(bi).instrs();
                for (int ii = 0; ii < instrs.size(); ii++) {
                    String instr = instrs.get(ii);
                    // Skip alloca instructions â€" handled above via originalAllocaNames.
                    if (instr.strip().matches("%[^=]+=\\s*alloca\\s+.*")) continue;
                    Matcher mSSA = Pattern.compile("%([^\\s,=]+)\\s*=").matcher(instr);
                    if (mSSA.find()) {
                        String n = mSSA.group(1);
                        if (regOnly.contains(n) || xhlOnly.contains(n) || deferredExt.containsKey(n)
                                || deferredCallLoads.containsKey(n)) continue;
                        if (activeAddressAliases.containsKey(n)) continue;
                        if (allocaConstGepBase.containsKey(n)) continue;
                        if (allocaSlots.contains(n)) continue; // already handled
                        String cn = canonicalRegName(n);
                        boolean promoted = cn.equals(bcSlotName) || cn.equals(deSlotName)
                                || cn.equals(ixSlotName) || cn.equals(iySlotName) || cn.equals(izSlotName)
                                || isBankPromoted(cn);
                        if (!promoted && !slots.containsKey(n)) {
                            allocSlot(n, valueSizeBytes.getOrDefault(n, 4));
                        }
                    }
                }
            }
        }

        // Legacy entry point kept for reference; now replaced by the three passes above.
        // Called nowhere â€" exists only to make the diff readable.
        void prePass() {
            analyzeValues();
            assignRegisters();
            allocSlots();
        }

        /** Find the index of the first instruction at or after `start` that references %name. */
        static int findNextUse(List<String> instrs, String name, int start) {
            for (int i = start; i < instrs.size(); i++) {
                if (instrs.get(i).contains("%" + name)) return i;
            }

            return -1;
        }

        // -- param parsing --

        record Param(String type, String name) {}
        List<Param> parseParams() {
            List<Param> params = new ArrayList<>();
            if (func.params() == null || func.params().isBlank()) return params;
            List<String> parts = splitCommaRespectingParens(func.params());
            for (String part : parts) {
                part = part.trim();
                Matcher m = Pattern.compile("(.+?)\\s+%([^\\s,]+)$").matcher(part);
                if (m.matches()) {
                    params.add(new Param(stripAttrs(m.group(1)).trim(), m.group(2)));
                }
            }

            return params;
        }

        static List<String> splitCommaRespectingParens(String s) {
            List<String> result = new ArrayList<>();
            int depth = 0;
            StringBuilder cur = new StringBuilder();
            for (char ch : s.toCharArray()) {
                if (ch == '(' || ch == '[') { depth++; cur.append(ch); }
                else if (ch == ')' || ch == ']') { depth--; cur.append(ch); }
                else if (ch == ',' && depth == 0) { result.add(cur.toString().trim()); cur.setLength(0); }
                else cur.append(ch);
            }

            if (!cur.toString().isBlank()) result.add(cur.toString().trim());
            return result;
        }

        // -- main entry --
        // Pre-scan the IR body for patterns that call tmpSlot() during emission
        // (GEP instructions, pointer stores) so that frameSize is finalised
        // before param spills are emitted.  Without this, params are read from
        // wrong stack offsets when tmpSlot() later grows the frame.
        void preallocTmpSlots() {
            Pattern pPtrStore = Pattern.compile(
                "store\\s+\\S+\\s+[^,]+,\\s*ptr\\s+%([^\\s,]+).*");
            boolean hasCondBr = false, hasPhi = false, hasSelect = false;
            boolean hasMemFill = false, hasMemCopy = false;
            for (BasicBlock bb : parseBody()) {
                for (String raw : bb.instrs()) {
                    String s = raw.strip();
                    Matcher m = pPtrStore.matcher(s);
                    if (m.matches()) {
                        String vname = m.group(1).replaceAll(",$", "");
                        if (slots.containsKey(vname) && !allocaSlots.contains(vname))
                            tmpSlot("store_" + vname);
                        if (parseParams().stream().anyMatch(param -> vname.equals(param.name())))
                            tmpSlot("store_arg_" + vname);
                    }

                    if (s.startsWith("br i1 ")) hasCondBr = true;
                    if (s.matches("%[^=]+=\\s*phi\\b.*")) hasPhi = true;
                    if (s.matches("%[^=]+=\\s*select\\s+i1\\b.*")) hasSelect = true;
                    if (s.startsWith("memfill ")) hasMemFill = true;
                    if (s.startsWith("memcopy ") && smallBlockCopyLength(s) > 0) {
                        if (!slots.containsKey(MEM_DST_SLOT)) allocSlot(MEM_DST_SLOT, 4);
                    } else if (s.startsWith("memcopy ") || s.startsWith("memmove ")) hasMemCopy = true;
                }
            }

            // Pre-reserve the scratch slots emitMemPseudo() needs. Without this, the
            // first memfill/memcopy grows frameSize DURING emission â€" after the
            // function's incoming-argument stack offsets were already emitted with the
            // smaller frame â€" so every arg load in a function that clears/copies memory
            // reads from the wrong XSP offset (e.g. ClearScreen's switch reads garbage
            // and falls through to default, leaving the tilemap uncleared).
            //
            // These four values are LIVE SIMULTANEOUSLY inside emitMemPseudo, so they
            // must NOT go through the shared `__t_` scratch slot (compactSlots collapses
            // all __t_ tmps onto one offset). Use dedicated pinned slots instead.
            if (hasMemFill || hasMemCopy) {
                if (!slots.containsKey(MEM_DST_SLOT)) allocSlot(MEM_DST_SLOT, 4);
                if (!slots.containsKey(MEM_LEN_SLOT)) allocSlot(MEM_LEN_SLOT, 4);
                if (!slots.containsKey(MEM_AUX_SLOT)) allocSlot(MEM_AUX_SLOT, 4);
            }

            // Reserve the branch-condition spill slot up front when the function has a
            // conditional branch that could be preceded by phi copies. Allocating it
            // lazily during emission would grow frameSize AFTER argument offsets were
            // already emitted with the smaller frame, corrupting every incoming-arg load.
            if (hasCondBr && hasPhi && !slots.containsKey(CONDSPILL_SLOT))
                allocSlot(CONDSPILL_SLOT, 4);
            if (hasSelect && !slots.containsKey(SELSPILL_SLOT))
                allocSlot(SELSPILL_SLOT, 4);
        }

        // =====================================================================
        // -O3 normalization (pass 0)
        //
        // clang -O3 emits IR forms the scalar backend below never learned to read:
        //   * `tail`/`musttail`/`notail` prefixes on call / inline-asm
        //   * poison-generating flags on integer ops: nsw nuw exact disjoint nneg
        //   * SIMD vector load/store (<N x T>) from the SLP/loop vectorizers
        //   * the @llvm.memset / @llvm.memcpy intrinsics
        // The TLCS-900/H has no SIMD and the rest of the translator is strictly
        // scalar, so this pass rewrites each of these into equivalent scalar IR
        // *before* value analysis and slot allocation see the body. Everything
        // downstream then works unchanged.
        //
        // Inline-asm lines are passed through verbatim (their string bodies may
        // legitimately contain any of these tokens).

        // =====================================================================
        void normalizeBody() {
            if (isRawAsm) return;
            Map<String, String> counterComparisons = rebaseLoopCounterComparisons();
            List<String> in = func.body();
            List<String> out = new ArrayList<>(in.size());
            // Vector loads pending a paired store: SSA name -> per-element SSA names.
            Map<String, List<String>> vecLoadElems = new LinkedHashMap<>();
            int veCounter = 0;
            for (String raw : in) {
                String indent = raw.substring(0, raw.length() - raw.stripLeading().length());
                String s = raw.strip();
                // Structural / comment / asm lines: emit unchanged.
                boolean isAsm = s.contains("asm sideeffect") || s.contains(" asm \"")
                             || s.contains("call void asm") || s.contains("call i")  // asm with result
                                && s.contains(" asm ");
                if (s.isEmpty() || s.startsWith(";") || s.startsWith("define ")
                        || s.equals("{") || s.equals("}")
                        || s.matches("^[A-Za-z_][\\w.]*:.*$") || s.matches("^\\d+:.*$")
                        || isAsm) {
                    // Still strip a leading tail/musttail/notail on inline-asm calls so
                    // the raw-asm passthrough in translateInstr recognizes them.
                    if (isAsm) s = stripTailPrefix(s);
                    out.add(isAsm ? indent + s : raw);
                    continue;
                }

                // --- vector store ---
                // store <N x T> <val>, ptr <dest>[, align A][, !meta]
                Matcher mVStore = Pattern.compile(
                    "store\\s+(?:volatile\\s+)?<(\\d+)\\s+x\\s+([^>]+)>\\s+(.*?),\\s*ptr\\s+(.*)")
                    .matcher(s);
                if (mVStore.matches()) {
                    int n        = Integer.parseInt(mVStore.group(1));
                    String elemT = mVStore.group(2).trim();
                    String val   = mVStore.group(3).trim();
                    String dest  = stripAlign(stripMeta(mVStore.group(4).trim()));
                    int esz      = irTypeBytes(elemT);
                    List<String> elems;   // per-element scalar value strings
                    if (val.startsWith("%")) {
                        // Value is a previously-scalarized vector load.
                        String vn = val.substring(1).replaceAll(",$", "");
                        elems = vecLoadElems.get(vn);
                        if (elems == null) {            // unexpected: leave for the TODO path
                            out.add(raw); continue;
                        }

                    } else {
                        // Constant vector literal: <T c0, T c1, ...> or zeroinitializer.
                        elems = new ArrayList<>();
                        String body = val.trim();
                        if (body.equals("zeroinitializer")) {
                            for (int k = 0; k < n; k++) elems.add("0");
                        } else {
                            if (body.startsWith("<")) body = body.substring(1);
                            if (body.endsWith(">")) body = body.substring(0, body.length() - 1);
                            for (String part : splitCommaRespectingParens(body.trim())) {
                                // each part is "T const"; keep only the constant token(s)
                                elems.add(part.trim().replaceFirst("^\\S+\\s+", ""));
                            }
                        }
                    }

                    // Emit N scalar stores at dest + k*esz.
                    for (int k = 0; k < n; k++) {
                        String p = elemPtr(indent, out, dest, elemT, esz, k, "vsd", veCounter++);
                        out.add(indent + "store " + elemT + " " + elems.get(k)
                                + ", ptr " + p + ", align 1");
                    }

                    continue;
                }

                // --- vector load ---
                // %D = load <N x T>, ptr <src>[, align A][, !meta]
                Matcher mVLoad = Pattern.compile(
                    "%([^\\s,=]+)\\s*=\\s*load\\s+(?:volatile\\s+)?<(\\d+)\\s+x\\s+([^>]+)>\\s*,\\s*ptr\\s+(.*)")
                    .matcher(s);
                if (mVLoad.matches()) {
                    String dst   = mVLoad.group(1).replaceAll(",$", "");
                    int n        = Integer.parseInt(mVLoad.group(2));
                    String elemT = mVLoad.group(3).trim();
                    String src   = stripAlign(stripMeta(mVLoad.group(4).trim()));
                    int esz      = irTypeBytes(elemT);
                    List<String> elemNames = new ArrayList<>();
                    for (int k = 0; k < n; k++) {
                        String p = elemPtr(indent, out, src, elemT, esz, k, "vld", veCounter++);
                        String en = "%__ve_" + dst + "_" + k;
                        out.add(indent + en + " = load " + elemT + ", ptr " + p + ", align 1");
                        elemNames.add(en);
                    }

                    vecLoadElems.put(dst, elemNames);
                    continue;
                }

                // --- @llvm.memset / @llvm.memcpy / @llvm.memmove intrinsics ---
                Matcher mMemIntr = Pattern.compile(
                    ".*@llvm\\.(memset|memcpy|memmove)\\.[^(]*\\((.*)\\)\\s*(?:#\\d+)?$")
                    .matcher(stripMeta(s));
                if (mMemIntr.matches()) {
                    List<String> expanded = expandMemIntrinsic(
                        indent, mMemIntr.group(1), mMemIntr.group(2), veCounter++);
                    if (expanded != null) { out.addAll(expanded); continue; }
                    // Large/variable length → emit a compact pseudo-op that the asm
                    // layer lowers to an LDIR block copy / fill loop instead of
                    // unrolling thousands of scalar stores.
                    String pseudo = memPseudo(mMemIntr.group(1), mMemIntr.group(2));
                    if (pseudo != null) { out.add(indent + pseudo); continue; }
                    // Fall through to generic handling if we couldn't lower it.
                }

                // --- scalar line: strip trailing metadata, tail prefix, opt flags ---
                s = stripMeta(s);
                s = counterComparisons.getOrDefault(s, s);
                s = stripTailPrefix(s);
                s = stripOpFlags(s);
                out.add(indent + s);
            }

            in.clear();
            in.addAll(out);
            parsedBlocks = null;   // invalidate any cached parse
        }

        Map<String, String> rebaseLoopCounterComparisons() {
            Pattern increment = Pattern.compile(
                "(%[\\w.]+)\\s*=\\s*add\\s+((?:(?:nuw|nsw)\\s+)*)(i16|i32)"
                + "\\s+(%[\\w.]+|1),\\s*(%[\\w.]+|1)");
            Pattern compare = Pattern.compile(
                "(%[\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?(ult|uge)"
                + "\\s+(i16|i32)\\s+(%[\\w.]+),\\s*(\\d+)");
            Pattern branch = Pattern.compile(
                "br\\s+i1\\s+(%[\\w.]+),\\s*label\\s+%([\\w.]+),\\s*label\\s+%([\\w.]+)");
            List<BasicBlock> blocks = parseBody();
            Map<String, String> replacements = new HashMap<>();
            for (BasicBlock latch : blocks) {
                List<String> instrs = latch.instrs();
                int size = instrs.size();
                if (size < 3) continue;
                Matcher add = increment.matcher(stripMeta(instrs.get(size - 3)));
                String cmpLine = stripMeta(instrs.get(size - 2));
                Matcher cmp = compare.matcher(cmpLine);
                Matcher br = branch.matcher(stripMeta(instrs.get(size - 1)));
                if (!add.matches() || !cmp.matches() || !br.matches()
                        || !add.group(2).contains("nuw")
                        || !add.group(3).equals(cmp.group(3))
                        || !cmp.group(1).equals(br.group(1))) continue;
                String counter = add.group(4).equals("1") ? add.group(5) : add.group(4);
                String step = add.group(4).equals("1") ? add.group(4) : add.group(5);
                if (!counter.equals(cmp.group(4)) || !step.equals("1")) continue;
                OptionalLong limit = parseImmediate(cmp.group(5));
                long max = cmp.group(3).equals("i16") ? 0xFFFFL : 0xFFFFFFFFL;
                if (limit.isEmpty() || limit.getAsLong() < 0 || limit.getAsLong() >= max) continue;
                String header = br.group(cmp.group(2).equals("ult") ? 2 : 3);
                String exit = br.group(cmp.group(2).equals("ult") ? 3 : 2);
                if (header.equals(exit)) continue;
                Pattern phi = Pattern.compile(Pattern.quote(counter) + "\\s*=\\s*phi\\s+"
                    + cmp.group(3) + "\\s+(.+)");
                for (BasicBlock block : blocks) {
                    if (!block.label().equals(header)) continue;
                    for (String instr : block.instrs()) {
                        Matcher incoming = phi.matcher(stripMeta(instr));
                        if (!incoming.matches()) continue;
                        List<String> pairs = extractPhiPairs(incoming.group(1));
                        if (pairs.size() != 2) continue;
                        boolean seeded = false, recurs = false;
                        for (String pair : pairs) {
                            int comma = lastTopLevelComma(pair);
                            if (comma < 0) continue;
                            String value = pair.substring(0, comma).trim();
                            String pred = pair.substring(comma + 1).trim();
                            if (pred.equals("%" + latch.label())) {
                                recurs = value.equals(add.group(1));
                            } else {
                                OptionalLong seed = parseImmediate(value);
                                seeded = seed.isPresent() && seed.getAsLong() >= 0
                                    && seed.getAsLong() <= limit.getAsLong();
                            }
                        }
                        // The seed and guarded recurrence bound the old counter by K.
                        // nuw alone is insufficient: overflow may produce unused poison.
                        if (seeded && recurs) {
                            // Do not carry samesign across a possible signed-boundary crossing.
                            replacements.put(cmpLine, cmp.group(1) + " = icmp " + cmp.group(2)
                                + " " + cmp.group(3) + " " + add.group(1) + ", "
                                + (limit.getAsLong() + 1));
                        }
                    }
                }
            }
            return replacements;
        }

        /** Remove a leading tail/musttail/notail keyword before `call`, and any
         *  calling-convention keyword after it. LLVM gives internal (static) functions
         *  `fastcc`; every function here uses the one stack-argument convention. */
        static String stripTailPrefix(String s) {
            s = s.replaceFirst("^(%[^=]+=\\s*)?(?:tail\\s+|musttail\\s+|notail\\s+)(call\\b)",
                               "$1$2");
            return s.replaceFirst("^((?:%[^=]+=\\s*)?call\\s+)(?:fastcc|ccc|coldcc|cc\\s+\\d+)\\s+", "$1");
        }

        /** Strip poison-generating / optimization flag keywords that clang -O3
         *  places between an integer opcode and its type. Safe on scalar lines
         *  only (never called on inline-asm or vector lines). */
        static String stripOpFlags(String s) {
            // Flags that appear as standalone tokens after an opcode: remove each.
            // (nsw nuw exact disjoint nneg â€" plus GEP `inbounds`.)
            s = s.replaceAll("\\b(nsw|nuw|exact|disjoint|nneg|inbounds)\\b\\s*", "");
            // Collapse any doubled whitespace left behind.
            return s.replaceAll("\\s{2,}", " ").trim();
        }

        static String stripMeta(String s) {
            // Remove one-or-more trailing metadata attachments, e.g.
            //   ", !tbaa !5"      ", !tbaa !5, !range !6"      ", !llvm.loop !31"
            if (s.indexOf('!') < 0) return s.trim();
            return PATTERN_STRIP_META.matcher(s).replaceAll("").trim();
        }

        /** Extract the actual value operand from a call-argument value string that
         *  may still carry pointer/int parameter attributes, e.g.
         *    "nonnull align 2048 dereferenceable(2048) %4"  -> "%4"
         *    "inttoptr (i64 40960 to ptr)"                  -> "inttoptr (i64 40960 to ptr)"
         *    "0"                                            -> "0" */
        static String memOperand(String v) {
            v = v.trim().replaceAll(",$", "");
            // Keep composite expressions (inttoptr/ptrtoint/getelementptr/bitcast) intact.
            if (v.startsWith("inttoptr") || v.startsWith("ptrtoint")
                    || v.startsWith("getelementptr") || v.startsWith("bitcast")) return v;
            // Drop leading attribute tokens (nonnull, align N, dereferenceable(N),
            // readonly, writeonly, noundef, immarg, ...). The real operand is the
            // final %reg / @sym / numeric token.
            String[] toks = v.split("\\s+");
            return toks.length == 0 ? v : toks[toks.length - 1];
        }

        /** Build a synthetic pointer name for element k, emitting the getelementptr
         *  needed to reach base + k*elemSize when k>0. Returns the ptr operand string
         *  to use in the scalar load/store (either the base itself for k==0, or a
         *  fresh %__ve_gep_* SSA temp). */
        String elemPtr(String indent, List<String> out, String base, String elemT,
                       int esz, int k, String tag, int uid) {
            if (k == 0) return base;
            String gp = "%__ve_gep_" + tag + "_" + uid + "_" + k;
            out.add(indent + gp + " = getelementptr " + elemT + ", ptr " + base
                    + ", i64 " + k);
            return gp;
        }

        /** Expand a memset/memcpy/memmove intrinsic call into scalar stores/loads
         *  when the length is a small compile-time constant; otherwise return null
         *  so the caller can leave the original line for downstream handling.
         *  Args string (already inside the parens) example:
         *    ptr ... %4, i8 0, i64 2048, i1 false */
        List<String> expandMemIntrinsic(String indent, String kind, String argsStr, int uid) {
            List<Arg> args = parseCallArgs(argsStr);
            if (args.size() < 3) return null;
            // length is the 3rd argument for memset(dst,val,len) and
            // memcpy(dst,src,len). Must be a constant to unroll.
            String lenTok = memOperand(args.get(2).val());
            OptionalLong lenOpt = parseImmediate(lenTok);
            if (lenOpt.isEmpty()) return null;
            long len = lenOpt.getAsLong();
            if (len == 0) return List.of();
            if (kind.equals("memmove")) return null;
            // Only unroll SMALL constant lengths inline. Larger fills/copies are
            // lowered to an LDIR / counted loop by memPseudo() to avoid emitting
            // thousands of scalar stores.
            if (len <= 0 || len > MEM_UNROLL_MAX) return null;
            // Preserve the intrinsic's non-overlap proof instead of recovering
            // it from scalar assembly after allocation. Tiny copies still avoid
            // the block setup/save cost; volatile intrinsics retain scalar order.
            if (kind.equals("memcpy") && len >= 6 && args.size() == 4
                    && memOperand(args.get(3).val()).equals("false")
                    && Boolean.parseBoolean(System.getProperty("ngpc.smallBlockCopies", "true")))
                return null;
            String dst = memOperand(args.get(0).val());
            List<String> out = new ArrayList<>();
            if (kind.equals("memset")) {
                String valTok = memOperand(args.get(1).val());
                // Emit byte stores. Unrolling 4096 bytes is large but bounded and
                // matches -O3's own decision to inline the fill.
                for (long k = 0; k < len; k++) {
                    String p = (k == 0) ? dst : "%__ms_" + uid + "_" + k;
                    if (k != 0)
                        out.add(indent + p + " = getelementptr i8, ptr " + dst + ", i64 " + k);
                    out.add(indent + "store i8 " + valTok + ", ptr " + p + ", align 1");
                }

            } else {
                String src = memOperand(args.get(1).val());
                for (long k = 0; k < len; k++) {
                    String sp = (k == 0) ? src : "%__mcs_" + uid + "_" + k;
                    String dp = (k == 0) ? dst : "%__mcd_" + uid + "_" + k;
                    if (k != 0) {
                        out.add(indent + sp + " = getelementptr i8, ptr " + src + ", i64 " + k);
                        out.add(indent + dp + " = getelementptr i8, ptr " + dst + ", i64 " + k);
                    }

                    String tv = "%__mcv_" + uid + "_" + k;
                    out.add(indent + tv + " = load i8, ptr " + sp + ", align 1");
                    out.add(indent + "store i8 " + tv + ", ptr " + dp + ", align 1");
                }
            }

            return out;
        }

        // Above this many bytes, a constant-length (or any variable-length) mem
        // intrinsic is lowered to an LDIR/loop instead of being unrolled inline.

        static final int MEM_UNROLL_MAX = 32;

        /** Build a compact pseudo-instruction lowered by translateInstr into an
         *  LDIR block copy (memcpy/memmove) or a counted fill loop (memset):
         *    memfill <dstOperand> ; <valOperand> ; <lenOperand>
         *    memcopy <dstOperand> ; <srcOperand> ; <lenOperand>
         *  Operands are kept as raw IR value strings (%reg / @sym / inttoptr / const);
         *  the emitter resolves them with loadToXHL/loadToWA. Returns null if the
         *  intrinsic shape is unexpected. */
        String memPseudo(String kind, String argsStr) {
            List<Arg> args = parseCallArgs(argsStr);
            if (args.size() < 3) return null;
            String dst = memOperand(args.get(0).val());
            String a1  = memOperand(args.get(1).val());   // val (memset) or src (memcpy)
            String len = memOperand(args.get(2).val());
            String op = switch (kind) {
                case "memset" -> "memfill";
                case "memmove" -> "memmove";
                default -> "memcopy";
            };
            return op + " " + dst + " ; " + a1 + " ; " + len;
        }

        List<String> translate() {
            if (experimentalRegisterAllocation && (isInterrupt || isRawAsm))
                throw new IllegalArgumentException("experimental register allocation does not support ISR/raw asm");
            normalizeBody();    // pass 0: -O3 normalization (flags, tail, vectors, intrinsics)
            rematerializeConstants();
            narrowClosedIntegerExpressions();
            materializeLoopAddressRecurrences();
            combineChainedSameTypeGeps();
            foldSelectOfConditionalOp();
            sinkSingleUseComparisons();
            sinkSingleUseExtToUseBlock();
            sinkSingleUsePureExprs();
            sinkConstantOffsetGeps();
            // Unsigned value-range bounds over the (normalized) body, so mul lowering can
            // prove a 32-bit multiply's operands both fit 16 bits and use the hardware mul.
            valueBounds = Translator.computeBounds(func.body(),
                    Pattern.compile("^\\s*%([\\w.]+)\\s*=\\s*(.*)$"),
                    Pattern.compile("%([\\w.]+)"));
                signed16Values = computeSigned16Values();
            addrOnlyMulResults = computeAddrOnlyMulResults();
            u16TruncSafeValues = computeU16TruncSafe();
            analyzeValues();    // pass 1: classify values, compute access counts
            coalescePhiValues();
            assignRegisters();  // pass 2: assign top-5 to BC/DE/IX/IY/IZ
            activateAddressAliases();
            deferCallArgLoads();
            coalesceBankChains(); // pass 2b: share one bank reg across disjoint-lifetime chains
            coalescePhiBankHomes();
            allocateLoopPhiBanks();
            pruneUnpromotedPhiAliases();
            allocSlots();       // pass 3: stack slots only for non-promoted values
            preallocTmpSlots(); // finalise frameSize before emitting param spills
            compactSlots();     // reuse non-overlapping stack slots (shrinks frame)
            // An interrupt handler with no real code (body is only ret/ret void) needs
            // no register save/restore â€" just reti.
            boolean isrHasBody = isrHasBody();
            List<Param> params = parseParams();
            // Build arg offset map: param name → (stack offset from XSP after frame)
            // For interrupt handlers: 6 registers (xwa/xhl/xde/xbc/xix/xiy) × 4 bytes
            // are pushed before the local frame, so args are 24 bytes further up.
            Map<String, int[]> argOffsets = new LinkedHashMap<>();
            int argSp = 4 + (isrHasBody ? interruptSaves.size() * 4 : 0); // past far return address (+ saved regs)
            for (Param p : params) {
                if (p.name() != null && !p.name().isBlank()) {
                    argOffsets.put(p.name(), new int[]{argSp, irTypeBits(p.type())});
                }

                argSp += Math.max(irTypeBytes(p.type()), 2);
            }

            out.add("_" + func.name() + ":");
            // Pure 32x32 multiply thunk: `define i32 @f(i32 %0, i32 %1) { %r = mul i32 %1, %0; ret i32 %r }`
            // Tail-jump directly to _C9H_mul32 with identical incoming stack layout.
            if (!isEntryPoint && !isInterrupt && !isRawAsm && func.retType().trim().endsWith("i32")
                    && params.size() == 2 && irTypeBits(params.get(0).type()) == 32 && irTypeBits(params.get(1).type()) == 32) {
                List<BasicBlock> thunkBbs = parseBody();
                if (thunkBbs.size() == 1 && thunkBbs.get(0).instrs().size() == 2) {
                    String i0 = stripMeta(thunkBbs.get(0).instrs().get(0).strip());
                    String i1 = stripMeta(thunkBbs.get(0).instrs().get(1).strip());
                    Matcher mMul = Pattern.compile("^%([\\w.]+)\\s*=\\s*mul\\s+(?:(?:nsw|nuw)\\s+)*i32\\s+%([\\w.]+),\\s*%([\\w.]+)$").matcher(i0);
                    if (mMul.matches() && i1.equals("ret i32 %" + mMul.group(1))) {
                        String p0 = params.get(0).name(), p1 = params.get(1).name();
                        String a = mMul.group(2), b = mMul.group(3);
                        if ((a.equals(p0) && b.equals(p1)) || (a.equals(p1) && b.equals(p0))) {
                            out.add("\tjp _C9H_mul32");
                            return out;
                        }
                    }
                }
            }
            // Entry point: initialize the stack pointer to the top of RAM (0x006C00).
            // RAM is org=0x4000 len=0x2C00; XSP points past the top so the first push
            // lands at 0x006BFC. Without this the stack starts at whatever XSP holds
            // after reset, which is undefined on real hardware.
            if (isEntryPoint) out.add("\tld xsp, 006C00h\t; top of RAM");
            // Raw inline-asm function: emit the asm verbatim with NO frame prologue,
            // NO param spill, and NO epilogue. The inline asm owns the stack and its
            // args live at their entry (XSP+N) positions. Only `asm sideeffect` and
            // terminators are emitted; alloca/store/load boilerplate is dropped.
            if (isRawAsm) {
                for (BasicBlock bb : parseBody()) {
                    if (!bb.label().equals("0")) {
                        out.add(bbPrefix + bb.label() + ":");
                    }

                    for (String instr : bb.instrs()) {
                        translateInstr(instr, argOffsets);
                    }
                }

                return out;
            }

            if (Boolean.parseBoolean(System.getProperty("ngpc.registerParameters", "true")) && !isEntryPoint && !isInterrupt
                    && !func.params().contains("...")
                    && !params.isEmpty()
                    && params.stream().allMatch(p -> Set.of("i1", "i8", "i16", "i32", "ptr").contains(p.type()))) {
                out.add(AsmOptimizerRegisterParameters.STACK_ARGS
                    + String.join(",", params.stream().map(p -> Integer.toString(irTypeBytes(p.type()))).toList()));
            }

            if (isrHasBody) {
                for (String reg : interruptSaves) out.add("\tpush " + reg);
            }

            // Save only the portion of each callee-saved register this function can
            // modify. Narrow promoted values write BC/DE/IX/IY/IZ but leave the upper
            // half of XBC/XDE/XIX/XIY/XIZ untouched. Allocation-time save widths keep
            // the prologue and epilogue symmetric even if live widths later change.
            if (!isEntryPoint) {
                if (useXBC) out.add("\tpush " + savedRegister("bc", bcSaveBits));
                if (useXDE) out.add("\tpush " + savedRegister("de", deSaveBits));
                if (useXIX) out.add("\tpush " + savedRegister("ix", ixSaveBits));
                if (useXIY) out.add("\tpush " + savedRegister("iy", iySaveBits));
                if (useXIZ) out.add("\tpush " + savedRegister("iz", izSaveBits));
                // Callee-saved bank-1/bank-2 registers (fixed order 0..N).
                for (int i = 0; i < BANK_REG_KEYS.length; i++)
                    if (useBank[i]) out.add("\tpush " + bankSavedReg(i, bankSaveBits[i]));
            }

            // Emit a placeholder; back-patched below once tmpSlot() calls
            // during translation may have grown frameSize beyond prePass's value.
            int frameLine = -1;
            final int initialFrameSize = frameSize;
            if (frameSize > 0) {
                frameLine = out.size();
                out.add(null); // placeholder
            }

            // argOffsets are relative to XSP at function entry (after far-ret address).
            // Adjust parameter offsets by the actual mix of word/dword saves.
            int regSaveBytes = promotedRegisterSaveBytes();
            if (regSaveBytes > 0) {
                Map<String, int[]> adjusted = new LinkedHashMap<>();
                for (Map.Entry<String, int[]> e : argOffsets.entrySet())
                    adjusted.put(e.getKey(), new int[]{e.getValue()[0] + regSaveBytes, e.getValue()[1]});
                argOffsets = adjusted;
            }

            scanPhis();
            List<BasicBlock> bbs = parseBody();
            LoopRegisterAllocator.Plan loopPlan = null;
            if (experimentalRegisterAllocation) {
                Map<String, String> paramTypes = new LinkedHashMap<>();
                for (Param p : parseParams()) {
                    if (Set.of("i1", "i8", "i16", "i32", "ptr").contains(p.type()))
                        paramTypes.put("%" + p.name(), p.type());
                }
                try {
                    loopPlan = LoopRegisterAllocator.plan(bbs, paramTypes);
                } catch (IllegalArgumentException reject) {
                    if (surveySink != null)
                        surveySink.accept(new String[]{func.name(), "rejected", "",
                            reject.getMessage() == null ? "" : reject.getMessage()});
                    throw reject;
                }
                int score = loopPlan.profitability();
                if (surveySink != null) {
                    boolean admitted = !autoRegisterAllocation
                        || score >= Translator.AUTO_PROFITABILITY_THRESHOLD;
                    surveySink.accept(new String[]{func.name(),
                        admitted ? "accepted" : "below-threshold", Integer.toString(score),
                        loopPlan.header + "|" + loopPlan.labels.size() + "blk|"
                            + loopPlan.frameSize + "B"});
                }
                System.err.println("[experimental-register-allocation] " + func.name()
                    + ": header " + loopPlan.header + ", " + loopPlan.labels.size()
                    + " blocks, " + loopPlan.frameSize + " temporary stack bytes"
                    + ", profitability " + score);
                if (autoRegisterAllocation && score < Translator.AUTO_PROFITABILITY_THRESHOLD)
                    throw new LoopRegisterAllocator.Unprofitable(func.name() + ": profitability "
                        + score + " below auto threshold " + Translator.AUTO_PROFITABILITY_THRESHOLD);
                substituteLoopEntryValues(loopPlan, argOffsets);
            }
            for (int bi = 0; bi < bbs.size(); bi++) {
                BasicBlock bb = bbs.get(bi);
                if (loopPlan != null && loopPlan.labels.contains(bb.label())) {
                    if (bb.label().equals(loopPlan.header)) {
                        waSlotName = null;
                        xhlSlotName = null;
                        xhlIndexPending = null;
                        out.add(bbPrefix + bb.label() + ":");
                        Map<String, int[]> loopArgOffsets = argOffsets;
                        for (String input : loopPlan.inputs) {
                            String name = input.substring(1);
                            boolean promoted = name.equals(bcSlotName) || name.equals(deSlotName)
                                || name.equals(ixSlotName) || name.equals(iySlotName)
                                || name.equals(izSlotName) || isBankPromoted(name);
                            if (regOnly.contains(name) || xhlOnly.contains(name)
                                    || (!promoted && !slots.containsKey(name) && !loopArgOffsets.containsKey(name)))
                                throw new IllegalArgumentException("experimental loop input has no stable home: " + input);
                        }
                        loopPlan.emit(out, bbPrefix + "alloc_",
                            (value, type, adjustment) -> loadToWA(value, type, loopArgOffsets, adjustment));
                        out.add("\tjrl " + bbPrefix + loopPlan.exit);
                    }
                    continue;
                }
                // Tell emitCondBr which BB label comes next in emit order.
                nextBBLabel = (bi + 1 < bbs.size()) ? bbs.get(bi + 1).label() : null;
                if (bi != 0) {
                    waSlotName = null; xhlSlotName = null; xhlIndexPending = null; bcLive = null; deLive = null; ixLive = null; iyLive = null; izLive = null;
                    out.add(bbPrefix + bb.label() + ":");
                }

                currentBlock = bb;
                for (int ii = 0; ii < bb.instrs().size(); ii++) {
                    currentInstrIndex = ii;
                    String instr = bb.instrs().get(ii);
                    if (ii + 3 < bb.instrs().size()
                            && emitPackedByteExpression(bb.instrs().subList(ii, ii + 4), argOffsets)) {
                        ii += 3;
                        continue;
                    }
                    if (ii + 2 < bb.instrs().size()
                            && emitPackedShiftedByteExpression(bb.instrs().subList(ii, ii + 3), argOffsets)) {
                        ii += 2;
                        continue;
                    }
                    int conjunction = emitPowerOfTwoRangeBranch(bb.instrs().subList(ii, bb.instrs().size()), argOffsets);
                    if (conjunction == 0) {
                        conjunction = emitComparisonChain(bb.instrs().subList(ii, bb.instrs().size()), argOffsets);
                    }
                    if (conjunction == 0) {
                        conjunction = emitComparisonConjunction(bb.instrs().subList(ii, bb.instrs().size()), argOffsets);
                    }
                    if (conjunction == 0) {
                        conjunction = emitMaterializedBoolBranch(bb.instrs().subList(ii, bb.instrs().size()), argOffsets);
                    }
                    if (conjunction > 0) {
                        ii += conjunction - 1;
                        continue;
                    }
                    int fusedSelectAdd = emitFusedConditionalSelectAdd(bb.instrs().subList(ii, bb.instrs().size()), argOffsets);
                    if (fusedSelectAdd > 0) {
                        ii += fusedSelectAdd - 1;
                        continue;
                    }
                    if (ii + 1 < bb.instrs().size()
                            && emitImmediateComparisonBranch(instr, bb.instrs().get(ii + 1), argOffsets)) {
                        ii++; // The branch was emitted together with its single-use comparison.
                        continue;
                    }
                    if (ii + 1 < bb.instrs().size()
                            && emitImmediateComparisonSelect(instr, bb.instrs().get(ii + 1), argOffsets)) {
                        ii++; // Select consumes the comparison flags without a boolean home.
                        continue;
                    }
                    // Before this block's terminator, materialize any phi values that
                    // successor blocks expect from this predecessor (SSA phi lowering).
                    if (isTerminator(instr.strip())) {
                        // Conditional branches emit successor-specific phi copies after
                        // choosing an edge. Other terminators keep the conservative
                        // predecessor-copy lowering used by switches and direct branches.
                        if (!instr.strip().startsWith("br i1 ") && !instr.strip().startsWith("switch ")) {
                            maybeSpillBranchCond(instr.strip(), bb.label());
                            emitPhiCopies(bb.label(), argOffsets);
                        }
                    }

                    translateInstr(instr, argOffsets);
                }
            }

            currentBlock = null;
            currentInstrIndex = -1;
            // Back-patch frame allocation with the final frameSize (may have grown
            // during translation due to lazy tmpSlot() allocations).
            String frameTag = escapedFrameBytes > 0
                ? "\t; frame: " + frameSize + " bytes, escaped: " + escapedFrameBytes
                : "\t; frame: " + frameSize + " bytes";
            if (frameLine >= 0) {
                if (frameSize != initialFrameSize && !argOffsets.isEmpty())
                    System.err.println("[frame-growth] " + func.name() + ": " + initialFrameSize + " -> " + frameSize
                        + " after incoming-argument offsets were fixed");
                out.set(frameLine, "\tadd xsp, -" + frameSize + frameTag);
            } else if (frameSize > 0) {
                if (!argOffsets.isEmpty())
                    System.err.println("[frame-growth] " + func.name() + ": 0 -> " + frameSize
                        + " after incoming-argument offsets were fixed");
                // frameSize grew from zero after prePass â€" insert the line now.
                // Find insertion point: after the label (and after any ISR/reg-save pushes).
                int insertAt = out.indexOf("_" + func.name() + ":") + 1;
                if (isrHasBody) insertAt += interruptSaves.size();
                if (!isEntryPoint) {
                    insertAt += (useXBC ? 1 : 0) + (useXDE ? 1 : 0) + (useXIX ? 1 : 0) + (useXIY ? 1 : 0) + (useXIZ ? 1 : 0);
                    for (int i = 0; i < BANK_REG_KEYS.length; i++) if (useBank[i]) insertAt++;
                }
                out.add(insertAt, "\tadd xsp, -" + frameSize + frameTag);
            }

            return out;
        }

        // -----------------------------------------------------------------------
        // Core value resolution â€" load into XWA/WA/A

        // -----------------------------------------------------------------------
        void emitDirectDeferredLoad(String mem, int bits) {
            if (bits <= 8)       { emit("ld wa, 0"); emit("ld a, " + mem); }
            else if (bits <= 16) emit("ld wa, " + mem);
            else                 emit("ld xwa, " + mem);
            if (bits == 1) emit("and wa, 1");
            waSlotName = null;
        }

        void emitDeferredCallLoad(DeferredCallLoad dcl, Map<String, int[]> argOffsets, int stackAdj) {
            String src = dcl.src();
            int bits = irTypeBits(dcl.irType());
            if (src.matches("^@[\\w.$]+$")) {
                emitDirectDeferredLoad("(_" + src.substring(1) + ")", bits);
                return;
            }
            OptionalLong ceOff = constExprGepOffset(src);
            if (ceOff.isPresent()) {
                String sym = "_" + constExprGepSymbol(src);
                long off = ceOff.getAsLong();
                if (off == 0) {
                    emitDirectDeferredLoad("(" + sym + ")", bits);
                } else {
                    emit("lda xhl, " + sym + (off > 0 ? "+" + off : Long.toString(off)));
                    xhlSlotName = null;
                    xhlIndexPending = null;
                    emitDirectDeferredLoad("(xhl+0)", bits);
                }
                return;
            }
            if (src.startsWith("%")) {
                String p = src.substring(1);
                if (activeAddressAliases.containsKey(p)) {
                    emitDirectDeferredLoad(activeAddressAliases.get(p), bits);
                    return;
                }
                String ordMem = ordinaryPointerMemory(p);
                if (ordMem != null) {
                    emitDirectDeferredLoad(ordMem, bits);
                    return;
                }
                if (allocaSlots.contains(p) && slots.containsKey(p)) {
                    emitDirectDeferredLoad("(xsp+" + (slots.get(p)[0] + stackAdj) + ")", bits);
                    return;
                }
                int allocaGepOff = allocaConstGepStackOffset(p);
                if (allocaGepOff >= 0) {
                    emitDirectDeferredLoad("(xsp+" + (allocaGepOff + stackAdj) + ")", bits);
                    return;
                }
                loadToWA(src, "ptr", argOffsets, stackAdj);
                emit("ld xhl, xwa");
                xhlSlotName = null;
                xhlIndexPending = null;
                emitDirectDeferredLoad("(xhl+0)", bits);
                return;
            }
            throw new IllegalStateException("Unsupported deferred call-arg load source: " + src);
        }

        void loadToWA(String val, String irType, Map<String, int[]> argOffsets) {
            loadToWA(val, irType, argOffsets, 0);
        }

        // stackAdj: bytes already pushed since function frame was set up (e.g. during
        // emitCall's right-to-left push loop). Frame-relative slot offsets must be
        // increased by this amount because XSP has moved down.
        void loadToWA(String val, String irType, Map<String, int[]> argOffsets, int stackAdj) {
            val = val.trim().replaceAll(",$", "");
            int bits = irTypeBits(irType);
            // Immediate
            OptionalLong n = parseImmediate(val);
            if (n.isPresent()) {
                long v = n.getAsLong();
                if (v < 0) v = v & ((bits < 64) ? ((1L << bits) - 1) : 0xFFFFFFFFFFFFFFFFL);
                if (bits <= 16) emit("ld wa, " + fmtImm(v));
                else            emit("ld xwa, " + fmtImm(v));
                waSlotName = null;
                return;
            }

            // inttoptr MMIO
            Matcher mITP = Pattern.compile("inttoptr\\s*\\(i(?:32|64)\\s+(\\d+)\\s+to\\s+ptr\\)").matcher(val);
            if (mITP.matches()) {
                int addr = Integer.parseInt(mITP.group(1));
                emit("ld xwa, " + fmtAddr(addr));
                waSlotName = null;
                return;
            }

            // Inline constant-expression ptrtoint (e.g. ptrtoint (ptr @sym to i32))
            Matcher mPtiCe = PATTERN_PTRTOINT_CE.matcher(val);
            if (mPtiCe.matches()) {
                loadToWA(mPtiCe.group(1).trim(), "ptr", argOffsets, stackAdj);
                int dstBits = irTypeBits(mPtiCe.group(2));
                if (dstBits <= 8) emit("and wa, 0ffh");
                waSlotName = null;
                return;
            }

            // Global address
            if (val.startsWith("@")) {
                emit("lda xwa, _" + val.substring(1));
                waSlotName = null;
                return;
            }

            // SSA register
            if (val.startsWith("%")) {
                String vname = val.substring(1).replaceAll(",$", "");
                if (activeAddressAliases.containsKey(vname)) {
                    loadToWA("%" + addressAliasBase.get(vname), "ptr", argOffsets, stackAdj);
                    int offset = addressAliasOffset.get(vname);
                    if (offset != 0) emit("add xwa, " + offset);
                    waSlotName = null;
                    return;
                }
                if (irType.equals("ptr") && allocaSlots.contains(vname) && slots.containsKey(vname)) {
                    emit("lda xwa, xsp+" + (slots.get(vname)[0] + stackAdj));
                    waSlotName = null;
                    return;
                }
                int allocaGepOff = allocaConstGepStackOffset(vname);
                if (allocaGepOff >= 0) {
                    emit("lda xwa, xsp+" + (allocaGepOff + stackAdj));
                    waSlotName = null;
                    return;
                }
                // Register-only value: never spilled, value is in WA from last store.
                if (regOnly.contains(vname)) {
                    if (!vname.equals(waSlotName)) {
                        if (System.getProperty("ngpc.debugResidency") != null)
                            out.subList(Math.max(0, out.size() - 25), out.size()).forEach(System.err::println);
                        throw new IllegalStateException("register-only value %" + vname
                            + " is not resident in WA while translating " + func.name());
                    }

                    return;
                }

                if (deferredCallLoads.containsKey(vname)) {
                    emitDeferredCallLoad(deferredCallLoads.get(vname), argOffsets, stackAdj);
                    return;
                }

                if (deferredExt.containsKey(vname)) {
                    DeferredExt de = deferredExt.get(vname);
                    loadToWA(de.src(), de.srcType(), argOffsets, stackAdj);
                    int sb = irTypeBits(de.srcType());
                    if (de.op().equals("zext")) {
                        if (sb <= 8) emit("extz wa");
                        emit("extz xwa");
                    } else {
                        if (sb <= 8) emit("exts wa");
                        emit("exts xwa");
                    }
                    waSlotName = vname;
                    waSlotBits = 32;
                    return;
                }

                // Register-promoted value: load from its physical register family.
                String cn = canonicalRegName(vname);
                if (cn.equals(bcSlotName)) {
                    if (bcSlotBits <= 8)       { emit("ld wa, 0"); emit("ld a, b"); }
                    else if (bcSlotBits <= 16)   emit("ld wa, bc");
                    else                         emit("ld xwa, xbc");
                    waSlotName = vname; waSlotBits = bcSlotBits; return;
                }

                if (cn.equals(deSlotName)) {
                    if (deSlotBits <= 8)       { emit("ld wa, 0"); emit("ld a, e"); }
                    else if (deSlotBits <= 16)   emit("ld wa, de");
                    else                         emit("ld xwa, xde");
                    waSlotName = vname; waSlotBits = deSlotBits; return;
                }

                if (cn.equals(ixSlotName)) {
                    if (ixSlotBits <= 8)      { emit("ld wa, ix"); emit("and wa, 0ffh"); }
                    else if (ixSlotBits <= 16) emit("ld wa, ix");
                    else                        emit("ld xwa, xix");
                    waSlotName = vname; waSlotBits = ixSlotBits; return;
                }

                if (cn.equals(iySlotName)) {
                    if (iySlotBits <= 8)      { emit("ld wa, iy"); emit("and wa, 0ffh"); }
                    else if (iySlotBits <= 16) emit("ld wa, iy");
                    else                        emit("ld xwa, xiy");
                    waSlotName = vname; waSlotBits = iySlotBits; return;
                }

                if (cn.equals(izSlotName)) {
                    if (izSlotBits <= 8)      { emit("ld wa, iz"); emit("and wa, 0ffh"); }
                    else if (izSlotBits <= 16) emit("ld wa, iz");
                    else                        emit("ld xwa, xiz");
                    waSlotName = vname; waSlotBits = izSlotBits; return;
                }

                // Bank-1/2 register-promoted value: load from its bank register into WA.
                // bankIndexOf also resolves interval-coalesced alias names (bankAlias).
                {
                    int i = bankIndexOf(cn);
                    if (i >= 0) {
                        int bb = bankValueBits(cn, i);
                        if (bb <= 8)       { emit("ld wa, 0"); emit("ld a, " + BANK_REG_B[i]); }
                        else if (bb <= 16)   emit("ld wa, " + BANK_REG_R[i]);
                        else                 emit("ld xwa, " + BANK_REG_X[i]);
                        waSlotName = vname; waSlotBits = bb; return;
                    }
                }


                if (slots.containsKey(vname)) {
                    // Skip reload if this slot's value is already in WA/XWA
                    if (vname.equals(waSlotName)) return;
                    int off = slots.get(vname)[0] + stackAdj;
                    int sz  = slots.get(vname)[1];
                    if (sz <= 1 || bits <= 8) {
                        emit("ld wa, 0");
                        emit("ld a, (xsp+" + off + ")");
                    } else if (sz <= 2 || bits <= 16) {
                        emit("ld wa, (xsp+" + off + ")");
                    } else {
                        emit("ld xwa, (xsp+" + off + ")");
                    }

                    waSlotName = vname;
                    waSlotBits = sz * 8;
                    return;
                }

                if (argOffsets.containsKey(vname)) {
                    int aoff  = argOffsets.get(vname)[0];
                    int abits = argOffsets.get(vname)[1];
                    int total = frameSize + aoff + stackAdj;
                    if (abits <= 8) {
                        emit("ld wa, 0");
                        emit("ld a, (xsp+" + total + ")");
                    } else if (abits <= 16) {
                        emit("ld wa, (xsp+" + total + ")");
                    } else {
                        emit("ld xwa, (xsp+" + total + ")");
                    }

                    waSlotName = null;
                    return;
                }

                emitComment("unresolved val: " + val);
                return;
            }

            // undef/poison as a value: any bit pattern is valid; use 0.
            if (val.equals("undef") || val.equals("poison")) {
                emit("ld xwa, 0");
                waSlotName = null;
                return;
            }

            // Inline constant-expression GEP used as a pointer VALUE (e.g. &data[N]).

            {

                OptionalLong ceOff = constExprGepOffset(val.trim());
                if (ceOff.isPresent()) {
                    emit("lda xwa, _" + constExprGepSymbol(val.trim()));
                    if (ceOff.getAsLong() != 0) emit("add xwa, " + ceOff.getAsLong());
                    waSlotName = null;
                    return;
                }
            }

            emitComment("unresolved val: " + val);
        }

        /** If `val` is a full-dword (>=4 byte) spill slot, return its `(xsp+N)`
         *  memory operand for a direct src-mem ALU op; else null. Requires the
         *  slot to be a genuine 32-bit spill (not a narrow value whose stored
         *  dword has stale high bytes) and NOT WA-resident (a resident value is
         *  cheaper to read from WA). Only usable for add/sub, whose src-mem
         *  encoding (E3 pfx, op2 0x80/0xA0) the sim decodes at execMemOp:724. */
        String dwordSlotMem(String val, int stackAdj) {
            val = val.trim().replaceAll(",$", "");
            if (!val.startsWith("%")) return null;
            String vname = val.substring(1).replaceAll(",$", "");
            if (vname.equals(waSlotName)) return null;
            int[] s = slots.get(vname);
            if (s == null || s[1] < 4) return null;
            return "(xsp+" + (s[0] + stackAdj) + ")";
        }

        // Word (16-bit) analogue of dwordSlotMem: the (xsp+N) operand for a
        // %value that lives in a stack slot of at least 2 bytes and is NOT the
        // value currently cached in WA (we would otherwise fold against ourselves).
        // Used by the 16-bit mem-source ALU fast path (op wa,(xsp+N)).
        String wordSlotMem(String val) {
            val = val.trim().replaceAll(",$", "");
            if (!val.startsWith("%")) return null;
            String vname = val.substring(1).replaceAll(",$", "");
            if (vname.equals(waSlotName)) return null;
            int[] s = slots.get(vname);
            if (s == null || s[1] < 2) return null;
            return "(xsp+" + s[0] + ")";
        }

        void loadToXHL(String val, String irType, Map<String, int[]> argOffsets) {
            loadToXHL(val, irType, argOffsets, true);
        }

        void loadToXHL(String val, String irType, Map<String, int[]> argOffsets, boolean extend32) {
            val = val.trim().replaceAll(",$", "");
            int bits = irTypeBits(irType);
            OptionalLong n = parseImmediate(val);
            if (n.isPresent()) {
                long v = n.getAsLong();
                if (v < 0) v = v & ((bits < 64) ? ((1L << bits) - 1) : 0xFFFFFFFFFFFFFFFFL);
                if (bits <= 16) {
                    emit("ld hl, " + fmtImm(v));
                    if (extend32) emit("extz xhl");
                } else {
                    emit("ld xhl, " + fmtImm(v));
                }

                xhlSlotName = null;
                return;
            }

            Matcher mITP = Pattern.compile("inttoptr\\s*\\(i(?:32|64)\\s+(\\d+)\\s+to\\s+ptr\\)").matcher(val);
            if (mITP.matches()) {
                emit("ld xhl, " + fmtAddr(Integer.parseInt(mITP.group(1))));
                xhlSlotName = null;
                return;
            }

            if (val.startsWith("@")) {
                emit("lda xhl, _" + val.substring(1));
                xhlSlotName = null;
                return;
            }

            if (val.startsWith("%")) {
                String vname = val.substring(1).replaceAll(",$", "");
                if (activeAddressAliases.containsKey(vname)) {
                    loadToXHL("%" + addressAliasBase.get(vname), "ptr", argOffsets);
                    int offset = addressAliasOffset.get(vname);
                    if (offset != 0) emitPointerOffset(offset);
                    xhlSlotName = null;
                    return;
                }
                // GEP result that was left in XHL without a stack spill — no reload needed.
                if (xhlOnly.contains(vname) && vname.equals(xhlSlotName)) {
                    if (vname.equals(xhlIndexPending)) {
                        // Pending (xhl+wa) non-negative 15-bit offset: materialize full address.
                        emit("extz xwa");
                        emit("add xhl, xwa");
                        waSlotName = null;
                        xhlIndexPending = null;
                    }
                    return;
                }

                // If this value is already in XWA/WA, use a register-to-register copy
                // instead of going through the stack.
                if (vname.equals(waSlotName) || (regOnly.contains(vname) && waSlotName != null && waSlotName.equals(vname))) {
                    if (bits <= 16) {
                        emit("ld hl, wa");
                        if (bits <= 8) emit("and hl, 0ffh");
                        if (extend32) emit("extz xhl");
                    } else {
                        emit("ld xhl, xwa");
                    }

                    xhlSlotName = vname;
                    return;
                }

                // Register-promoted: load from XBC / XDE / XIX / XIY directly into XHL.
                // Honor both the LLVM operand width and the register's byte lane. Promoted
                // i8 values live in B and E (not C and D), whereas IX/IY/IZ use their low
                // byte. Copying BC/DE and masking to 8 bits would therefore select the
                // adjacent, unrelated C/D byte.
                String cn = canonicalRegName(vname);
                if (cn.equals(bcSlotName)) {
                    if (bits <= 8)       { emit("ld hl, 0"); emit("ld l, b"); if (extend32) emit("extz xhl"); }
                    else if (bits <= 16) { emit("ld hl, bc"); if (extend32) emit("extz xhl"); }
                    else                  emit("ld xhl, xbc");
                    xhlSlotName = vname; return;
                }

                if (cn.equals(deSlotName)) {
                    if (bits <= 8)       { emit("ld hl, 0"); emit("ld l, e"); if (extend32) emit("extz xhl"); }
                    else if (bits <= 16) { emit("ld hl, de"); if (extend32) emit("extz xhl"); }
                    else                  emit("ld xhl, xde");
                    xhlSlotName = vname; return;
                }

                if (cn.equals(ixSlotName)) {
                    if (bits <= 16) { emit("ld hl, ix"); if (bits <= 8) emit("and hl, 0ffh"); if (extend32) emit("extz xhl"); }
                    else                   emit("ld xhl, xix");
                    xhlSlotName = vname; return;
                }

                if (cn.equals(iySlotName)) {
                    if (bits <= 16) { emit("ld hl, iy"); if (bits <= 8) emit("and hl, 0ffh"); if (extend32) emit("extz xhl"); }
                    else                   emit("ld xhl, xiy");
                    xhlSlotName = vname; return;
                }

                if (cn.equals(izSlotName)) {
                    if (bits <= 16) { emit("ld hl, iz"); if (bits <= 8) emit("and hl, 0ffh"); if (extend32) emit("extz xhl"); }
                    else                   emit("ld xhl, xiz");
                    xhlSlotName = vname; return;
                }

                {
                    int i = bankIndexOf(cn); // resolves interval-coalesced aliases too
                    if (i >= 0) {
                        if (bits <= 8)       { emit("ld hl, 0"); emit("ld l, " + BANK_REG_B[i]); if (extend32) emit("extz xhl"); }
                        else if (bits <= 16) { emit("ld hl, " + BANK_REG_R[i]); if (extend32) emit("extz xhl"); }
                        else                  emit("ld xhl, " + BANK_REG_X[i]);
                        xhlSlotName = vname; return;
                    }
                }

                int allocaGepOff = allocaConstGepStackOffset(vname);
                if (allocaGepOff >= 0) {
                    emit("lda xhl, xsp+" + allocaGepOff);
                    xhlSlotName = vname;
                    return;
                }

                if (slots.containsKey(vname)) {
                    int off = slots.get(vname)[0];
                    int sz  = slots.get(vname)[1];
                    if (allocaSlots.contains(vname)) {
                        // Escaping alloca: the slot IS the data; load its address.
                        emit("lda xhl, xsp+" + off);
                    } else if (bits <= 16 || sz <= 2) {
                        emit("ld hl, (xsp+" + off + ")");
                        if (bits <= 8) emit("and hl, 0ffh");
                        if (extend32) emit("extz xhl");
                    } else {
                        emit("ld xhl, (xsp+" + off + ")");
                    }

                    xhlSlotName = vname;
                    // Loading XHL invalidates WA (XHL and XWA share no registers)
                    // but does NOT invalidate waSlotName — they are independent.
                    return;
                }

                if (argOffsets.containsKey(vname)) {
                    int total = frameSize + argOffsets.get(vname)[0];
                    int abits = argOffsets.get(vname)[1];
                    if (bits <= 16 || abits <= 16) {
                        emit("ld hl, (xsp+" + total + ")");
                        if (bits <= 8) emit("and hl, 0ffh");
                        if (extend32) emit("extz xhl");
                    } else {
                        emit("ld xhl, (xsp+" + total + ")");
                    }

                    xhlSlotName = null;
                    return;
                }

                emitComment("unresolved xhl val: " + val);
                return;
            }

            // Inline constant-expression GEP used as a pointer VALUE in XHL (e.g. &data[N]).

            {
                Matcher mPtiCe = PATTERN_PTRTOINT_CE.matcher(val.trim());
                if (mPtiCe.matches()) {
                    loadToXHL(mPtiCe.group(1).trim(), "ptr", argOffsets, true);
                    int dstBits = irTypeBits(mPtiCe.group(2));
                    if (dstBits <= 8) { emit("and hl, 0ffh"); if (extend32) emit("extz xhl"); }
                    else if (dstBits <= 16 && extend32) emit("extz xhl");
                    xhlSlotName = null;
                    return;
                }

                OptionalLong ceOff = constExprGepOffset(val.trim());
                if (ceOff.isPresent()) {
                    emit("lda xhl, _" + constExprGepSymbol(val.trim()));
                    if (ceOff.getAsLong() != 0) emitPointerOffset(ceOff.getAsLong());
                    xhlSlotName = null;
                    return;
                }
            }

            emitComment("unresolved xhl val: " + val);
        }

        /** Mirror a just-stored promoted value (still in WA/XWA) to its backing stack
         *  slot, so the spill-around-call reload after a call finds a current value.
         *  No-op unless the value is live across a call and actually has a slot. */
        void syncPromotedToSlot(String name, int bits, boolean needsSpillAroundCall) {
            if (!needsSpillAroundCall) return;
            if (!slots.containsKey(name)) return;
            int off = slots.get(name)[0];
            if (bits <= 8)       emit("ld (xsp+" + off + "), a");
            else if (bits <= 16) emit("ld (xsp+" + off + "), wa");
            else                 emit("ld (xsp+" + off + "), xwa");
        }

        void storeWAtoSlot(String name, int bits) {
            if (bits == 1) emit("and wa, 1");
            else if (bits <= 8 && !isBranchOnlyByteValue(name) && !isByteOnlyStoreValue(name))
                emit("and wa, 0ffh");
            // Register-only values are never spilled; the consumer reads WA directly.
            if (regOnly.contains(name)) { waSlotName = name; waSlotBits = bits; return; }
            // Register-promoted values go to XBC or XDE instead of the stack.
            String cn = canonicalRegName(name);
            if (cn.equals(bcSlotName)) {
                if (bits <= 8)       emit("ld b, a");
                else if (bits <= 16) emit("ld bc, wa");
                else                 emit("ld xbc, xwa");
                bcSlotBits = bits; bcLive = name; waSlotName = name; waSlotBits = bits;
                syncPromotedToSlot(cn, bits, bcNeedsSpillAroundCall);
                return;
            }

            if (cn.equals(deSlotName)) {
                if (bits <= 8)       emit("ld e, a");
                else if (bits <= 16) emit("ld de, wa");
                else                 emit("ld xde, xwa");
                deSlotBits = bits; deLive = name; waSlotName = name; waSlotBits = bits;
                syncPromotedToSlot(cn, bits, deNeedsSpillAroundCall);
                return;
            }

            if (cn.equals(ixSlotName)) {
                if (bits <= 8)      { emit("and wa, 0ffh"); emit("ld ix, wa"); }
                else if (bits <= 16) emit("ld ix, wa");
                else                 emit("ld xix, xwa");
                ixSlotBits = bits; ixLive = name; waSlotName = name; waSlotBits = bits;
                syncPromotedToSlot(cn, bits, ixNeedsSpillAroundCall);
                return;
            }

            if (cn.equals(iySlotName)) {
                if (bits <= 8)      { emit("and wa, 0ffh"); emit("ld iy, wa"); }
                else if (bits <= 16) emit("ld iy, wa");
                else                 emit("ld xiy, xwa");
                iySlotBits = bits; iyLive = name; waSlotName = name; waSlotBits = bits;
                syncPromotedToSlot(cn, bits, iyNeedsSpillAroundCall);
                return;
            }

            if (cn.equals(izSlotName)) {
                if (bits <= 8)      { emit("and wa, 0ffh"); emit("ld iz, wa"); }
                else if (bits <= 16) emit("ld iz, wa");
                else                 emit("ld xiz, xwa");
                izSlotBits = bits; izLive = name; waSlotName = name; waSlotBits = bits;
                syncPromotedToSlot(cn, bits, izNeedsSpillAroundCall);
                return;
            }

            // Bank-1/2 register-promoted value: store WA into its bank register. The R
            // operand cannot be an arithmetic destination on this CPU, but a plain
            // `ld <bankreg>, wa` is fine — the value was already computed in WA. Bank
            // registers are a separate physical file, so no stack sync is needed.
            // bankIndexOf also resolves interval-coalesced alias names (bankAlias).
            {
                int i = bankIndexOf(cn);
                if (i >= 0) {
                    if (bits <= 8)      { emit("and wa, 0ffh"); emit("ld " + BANK_REG_B[i] + ", a"); }
                    else if (bits <= 16) emit("ld " + BANK_REG_R[i] + ", wa");
                    else                 emit("ld " + BANK_REG_X[i] + ", xwa");
                    bankSlotBits[i] = bits; bankLive[i] = name; waSlotName = name; waSlotBits = bits;
                    bankWriteBits.put(cn, bits); bankWriteBits.put(name, bits);
                    return;
                }
            }

            if (!slots.containsKey(name)) return;
            int off = slots.get(name)[0];
            if (bits <= 8)       emit("ld (xsp+" + off + "), a");
            else if (bits <= 16) emit("ld (xsp+" + off + "), wa");
            else                 emit("ld (xsp+" + off + "), xwa");
            waSlotName = name;
            waSlotBits = bits;
        }

        // -----------------------------------------------------------------------
        // Instruction dispatch

        // -----------------------------------------------------------------------
        void translateInstr(String instr, Map<String, int[]> argOffsets) {
            String s = instr.strip();
            if (s.startsWith(";") || s.isEmpty()) return;
            // -- alloca (already pre-allocated) --
            if (s.matches("%[^=]+=\\s*alloca\\s+.*")) { emitComment(s); return; }
            // -- memfill / memcopy pseudo-ops (lowered from llvm.memset/memcpy) --
            if (s.startsWith("memfill ") || s.startsWith("memcopy ") || s.startsWith("memmove ")) {
                emitMemPseudo(s, argOffsets);
                return;
            }

            // Raw inline-asm function: pass through only the inline asm itself and
            // plain terminators. Drop all frame-relative boilerplate (param spills,
            // slot loads/stores) â€" the asm reads its args directly from the stack.
            if (isRawAsm) {
                Matcher mRawAsm = Pattern.compile(
                    "(?:tail\\s+|musttail\\s+|notail\\s+)?call\\s+void\\s+asm\\s+sideeffect\\s+\"([^\"]*)\".*").matcher(s);
                if (mRawAsm.matches()) {
                    String insn = unescapeLlvmString(mRawAsm.group(1)).trim();
                    if (!insn.isEmpty()) emit(insn);
                    return;
                }

                if (s.equals("ret void") || s.equals("ret")) {
                    if (isInterrupt) emit("reti"); else emit("ret");
                    return;
                }

                // Non-void ret or any other IR: the inline asm already returns on its
                // own paths; drop the residual instruction (recorded as a comment).
                emitComment("raw-asm fn: dropped " + s);
                return;
            }

            if (s.startsWith("store ")) {
                Matcher mStoreHead = Pattern.compile("store\\s+(?:volatile\\s+)?(\\S+)\\s+(.*)").matcher(s);
                if (mStoreHead.matches()) {
                    List<String> storeParts = splitCommaDepth(mStoreHead.group(2));
                    if (storeParts.size() >= 2 && storeParts.get(1).startsWith("ptr ")) {
                        emitStore(mStoreHead.group(1), storeParts.get(0).trim(),
                                  stripAlign(storeParts.get(1).substring(3).trim()), argOffsets);
                        return;
                    }
                }
            }

            // -- load --
            Matcher mLoad = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*load\\s+(volatile\\s+)?(\\S+),\\s*ptr\\s+(.*)")
                .matcher(s);
            if (mLoad.matches()) {
                if (deferredCallLoads.containsKey(mLoad.group(1))) return;
                emitLoad(mLoad.group(1), mLoad.group(3), stripAlign(mLoad.group(4).trim()), argOffsets);
                return;
            }

            // -- getelementptr --
            // clang-20+ decorates the opcode with any combination of the
            // `inbounds` / `nuw` / `nusw` flag keywords (e.g. `getelementptr
            // inbounds nuw ...`). Strip every leading flag before the type so the
            // per-shape patterns in emitGEP see the bare `<type>, ptr ...` operand.
            Matcher mGep = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*(.*)")
                .matcher(s);
            if (mGep.matches()) {
                String gepDst = mGep.group(1).replaceAll(",$", "");
                if (activeAddressAliases.containsKey(gepDst) || allocaConstGepBase.containsKey(gepDst)) return;
                emitGEP(gepDst, mGep.group(2), argOffsets);
                return;
            }

            // -- zext --
            Matcher mZext = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*zext\\s+(\\S+)\\s+(%?\\S+)\\s+to\\s+(\\S+)")
                .matcher(s);
            if (mZext.matches()) {
                String dst = mZext.group(1).replaceAll(",$","");
                if (deferredExt.containsKey(dst)) return;
                String st  = mZext.group(2), src = mZext.group(3), dt = mZext.group(4);
                loadToWA(src, st, argOffsets);
                int sb = irTypeBits(st), db = irTypeBits(dt);
                // Zero-extend explicitly by SOURCE width. loadToWA only clears the
                // upper lanes when it emits a fresh byte/word load; when the source
                // value is already resident in WA (e.g. a prior i8 load left it in A
                // with W dirty), the upper lanes still hold garbage, so we must clear
                // them here based on the declared source type, not on residency.
                if (sb <= 8) {
                    if (db > 8)  emit("extz wa");    // i8 -> i16: A -> W = 0
                    if (db > 16) emit("extz xwa");   // i8 -> i32/i64: clear XWA[31:16]
                } else if (sb <= 16 && db > 16) {
                    emit("extz xwa");                // i16 -> i32/i64
                }

                storeWAtoSlot(dst, Math.min(db, 32));
                return;
            }

            // -- sext --
            Matcher mSext = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*sext\\s+(\\S+)\\s+(%?\\S+)\\s+to\\s+(\\S+)")
                .matcher(s);
            if (mSext.matches()) {
                String dst = mSext.group(1).replaceAll(",$","");
                if (deferredExt.containsKey(dst)) return;
                String st  = mSext.group(2), src = mSext.group(3), dt = mSext.group(4);
                loadToWA(src, st, argOffsets);
                int sb = irTypeBits(st), db = irTypeBits(dt);
                // Byte source: `EXTS WA` sign-extends the low byte (A, bit 7) into the
                // high byte W â€" the i8->i16 form. (There is no byte-register `exts a`;
                // asl rejects it as an invalid operand size.)
                if (sb == 1) {
                    emit("and wa, 1");
                    emit("neg wa");
                } else if (sb <= 8 && db > 8) {
                    emit("exts wa");
                }
                if (sb <= 16 && db > 16) emit("exts xwa");  // word -> long
                storeWAtoSlot(dst, Math.min(db, 32));
                return;
            }

            // -- trunc --
            Matcher mTrunc = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*trunc\\s+(\\S+)\\s+(%?\\S+)\\s+to\\s+(\\S+)")
                .matcher(s);
            if (mTrunc.matches()) {
                String dst = mTrunc.group(1).replaceAll(",$","");
                loadToWA(mTrunc.group(3), mTrunc.group(2), argOffsets);
                storeWAtoSlot(dst, irTypeBits(mTrunc.group(4)));
                return;
            }

            // -- freeze --
            // `%dst = freeze <ty> %src` yields a fixed (non-poison) copy of %src.
            // For codegen it is just a copy: materialize src, store into dst's slot.
            Matcher mFreeze = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*freeze\\s+(\\S+)\\s+(%?\\S+)")
                .matcher(s);
            if (mFreeze.matches()) {
                String dst = mFreeze.group(1).replaceAll(",$","");
                String ty  = mFreeze.group(2);
                loadToWA(mFreeze.group(3).replaceAll(",$",""), ty, argOffsets);
                storeWAtoSlot(dst, irTypeBits(ty));
                return;
            }

            // -- ptrtoint --
            Matcher mPti = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*ptrtoint\\s+(\\S+)\\s+(%?\\S+)\\s+to\\s+(\\S+)")
                .matcher(s);
            if (mPti.matches()) {
                String dst = mPti.group(1).replaceAll(",$","");
                loadToWA(mPti.group(3), mPti.group(2), argOffsets);
                storeWAtoSlot(dst, irTypeBits(mPti.group(4)));
                return;
            }

            // -- inttoptr --
            Matcher mItp = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*inttoptr\\s+(\\S+)\\s+(%?\\S+)\\s+to\\s+(\\S+)")
                .matcher(s);
            if (mItp.matches()) {
                String dst = mItp.group(1).replaceAll(",$","");
                loadToWA(mItp.group(3), mItp.group(2), argOffsets);
                storeWAtoSlot(dst, 32);
                return;
            }

            // -- binary ops --
            // Allow any number of poison-generating flags (e.g. `mul nuw nsw`, `add nsw`,
            // `shl nuw nsw`) before the type â€" LLVM emits them in combination.
            Matcher mBin = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*(add|sub|and|or|xor|shl|ashr|lshr|mul|srem|urem|sdiv|udiv)" +
                "\\s+(?:(?:nsw|nuw|exact)\\s+)*(\\S+)\\s+(%?\\S+),\\s*(%?\\S+)")
                .matcher(s);
            if (mBin.matches()) {
                emitBinop(mBin.group(1).replaceAll(",$",""), mBin.group(2), mBin.group(3),
                          mBin.group(4).replaceAll(",$",""), mBin.group(5).replaceAll(",$",""),
                          argOffsets);
                return;
            }

            // -- icmp --
            // clang-20+ may prefix the predicate with the `samesign` flag
            // (e.g. `icmp samesign ugt`); it is a hint only, so skip it.
            Matcher mIcmp = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?(eq|ne|slt|sgt|sle|sge|ult|ugt|ule|uge)" +
                "\\s+(\\S+)\\s+(%?\\S+),\\s*(%?\\S+)")
                .matcher(s);
            if (mIcmp.matches()) {
                emitIcmp(mIcmp.group(1).replaceAll(",$",""), mIcmp.group(2), mIcmp.group(3),
                         mIcmp.group(4).replaceAll(",$",""), mIcmp.group(5).replaceAll(",$",""),
                         argOffsets);
                return;
            }

            // -- fcmp (floating point â€" approximate with integer) --
            Matcher mFcmp = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*fcmp\\s+(\\S+)\\s+(\\S+)\\s+(%?\\S+),\\s*(%?\\S+)")
                .matcher(s);
            if (mFcmp.matches()) {
                emitComment("fcmp (float) approximated: " + s);
                String dst = mFcmp.group(1).replaceAll(",$","");
                emit("ld wa, 0");
                storeWAtoSlot(dst, 16);   // clean 16-bit boolean (see emitIcmp)
                return;
            }

            // -- unconditional branch --
            Matcher mBr = Pattern.compile("br\\s+label\\s+%([\\w.]+)").matcher(s);
            if (mBr.matches()) {
                emit("jrl " + bbPrefix + mBr.group(1));
                return;
            }

            // -- conditional branch --
            Matcher mCbr = Pattern.compile(
                "br\\s+i1\\s+%([^\\s,]+),\\s*label\\s+%([\\w.]+),\\s*label\\s+%([\\w.]+)")
                .matcher(s);
            if (mCbr.matches()) {
                emitCondBr(mCbr.group(1).replaceAll(",$",""),
                           mCbr.group(2), mCbr.group(3), argOffsets);
                return;
            }

            // -- switch --
            Matcher mSwitch = Pattern.compile(
                "switch\\s+(\\S+)\\s+%([^\\s,]+),\\s*label\\s+%([\\w.]+)\\s*\\[")
                .matcher(s);
            if (mSwitch.matches()) {
                emitSwitch(mSwitch.group(1), mSwitch.group(2).replaceAll(",$",""),
                           mSwitch.group(3), argOffsets);
                return;
            }

            // switch case and bracket lines (collected by emitSwitch)
            if (s.matches("i\\d+\\s+-?\\d+,\\s*label\\s+%[\\w.]+")) return;
            if (s.equals("]")) return;
            // -- call with return value --
            // The optional prefix tolerates multiple call/return attributes in any
            // order, including clang-22's `range(iN A, B)` return-range attribute
            // (e.g. `%x = tail call range(i32 0, 9) i32 @llvm.ctpop.i32(...)`).
            Matcher mCallRet = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*call\\s+(?:(?:zeroext|signext|noundef|tail|notail|musttail|range\\([^)]*\\))\\s+)*" +
                "(\\S+)\\s+@(\\S+)\\((.*)\\)\\s*(?:#\\d+)?\\s*$")
                .matcher(s);
            if (mCallRet.matches()) {
                emitCall(mCallRet.group(1).replaceAll(",$",""),
                         mCallRet.group(2), mCallRet.group(3), mCallRet.group(4), argOffsets);
                return;
            }

            // -- void call --
            Matcher mCallVoid = Pattern.compile(
                "call\\s+(?:(?:zeroext|signext|noundef|tail|notail|musttail|range\\([^)]*\\))\\s+)*" +
                "(\\S+)\\s+@(\\S+)\\((.*)\\)\\s*(?:#\\d+)?\\s*$")
                .matcher(s);
            if (mCallVoid.matches()) {
                emitCall(null, mCallVoid.group(1), mCallVoid.group(2), mCallVoid.group(3), argOffsets);
                return;
            }

            // -- inline asm sideeffect --
            Matcher mAsm = Pattern.compile(
                "call\\s+void\\s+asm\\s+sideeffect\\s+\"([^\"]*)\".*")
                .matcher(s);
            if (mAsm.matches()) {
                String insn = unescapeLlvmString(mAsm.group(1)).trim();
                if (!insn.isEmpty()) {
                    if (!isRawAsm && insn.split(";", 2)[0].toLowerCase(Locale.ROOT).matches("(?s).*\\bxsp\\b.*")) {
                        throw new IllegalStateException(
                            "inline asm references xsp inside framed function '" + func.name()
                            + "' (missing noinline on a raw-asm helper?): " + insn);
                    }
                    emit(insn);
                }
                return;
            }

            // -- ret non-void --
            Matcher mRet = Pattern.compile("ret\\s+(\\S+)\\s+(.+)").matcher(s);
            if (mRet.matches()) {
                String irType = mRet.group(1);
                String val    = mRet.group(2).replaceAll(",$","");
                int bits = irTypeBits(irType);
                loadToWA(val, irType, argOffsets);
                // CC900: return in XHL/HL/L
                if (bits <= 8)       emit("ld l, a");
                else if (bits <= 16) emit("ld hl, wa");
                else                 emit("ld xhl, xwa");
                if (frameSize > 0) emit("add xsp, " + frameSize + "\t; free frame");
                if (isInterrupt) {
                    if (isrHasBody()) {
                        for (int ri = interruptSaves.size() - 1; ri >= 0; ri--) emit("pop " + interruptSaves.get(ri));
                    }

                    emit("reti");
                } else {
                    emitRegRestore();
                    emit("ret");
                }

                return;
            }

            // -- ret void --
            if (s.equals("ret void") || s.equals("ret")) {
                if (frameSize > 0) emit("add xsp, " + frameSize + "\t; free frame");
                if (isInterrupt) {
                    if (isrHasBody()) {
                        for (int ri = interruptSaves.size() - 1; ri >= 0; ri--) emit("pop " + interruptSaves.get(ri));
                    }

                    emit("reti");
                } else {
                    emitRegRestore();
                    emit("ret");
                }

                return;
            }

            // -- select (ternary) --
            Matcher mSel = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*select\\s+i1\\s+%([^,]+),\\s*(.*)")
                .matcher(s);
            if (mSel.matches()) {
                // Constant-expression arms (notably MMIO inttoptr pointers)
                // contain spaces and may contain nested commas.
                List<String> arms = splitCommaDepth(mSel.group(3));
                if (arms.size() != 2)
                    throw new IllegalArgumentException("Unsupported select: " + s);
                Matcher trueArm = Pattern.compile("(\\S+)\\s+(.+)").matcher(arms.get(0).trim());
                Matcher falseArm = Pattern.compile("(\\S+)\\s+(.+)").matcher(arms.get(1).trim());
                if (!trueArm.matches() || !falseArm.matches())
                    throw new IllegalArgumentException("Unsupported select: " + s);
                emitSelect(mSel.group(1).replaceAll(",$",""), mSel.group(2).replaceAll(",$",""),
                           trueArm.group(1), trueArm.group(2),
                           falseArm.group(1), falseArm.group(2), argOffsets);
                return;
            }

            // -- phi node --
            // Values are materialized by the predecessors (see scanPhis/emitPhiCopies),
            // so the phi itself is a no-op here. Its dst slot is allocated in prePass.
            Matcher mPhi = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*phi\\s+(\\S+)\\s+.*")
                .matcher(s);
            if (mPhi.matches()) {
                emitComment("phi (materialized by predecessors): " + s);
                return;
            }

            // -- bitcast / addrspacecast --
            Matcher mCast = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*(?:bitcast|addrspacecast)\\s+(\\S+)\\s+(%?\\S+)\\s+to\\s+(\\S+)")
                .matcher(s);
            if (mCast.matches()) {
                String dst = mCast.group(1).replaceAll(",$","");
                loadToWA(mCast.group(3), mCast.group(2), argOffsets);
                storeWAtoSlot(dst, 32);
                return;
            }

            // -- unreachable --
            if (s.equals("unreachable")) {
                emit("jp 0ffffh\t; unreachable");
                return;
            }

            throw new IllegalStateException("unsupported instruction in " + func.name() + ": " + s);
        }

        // -----------------------------------------------------------------------
        // memfill / memcopy  (lowered from llvm.memset / llvm.memcpy / memmove)
        //
        //   memfill <dst> ; <val> ; <len>   → fill <len> bytes at <dst> with <val>
        //   memcopy <dst> ; <src> ; <len>   → copy <len> bytes <src>→<dst> (LDIR)
        //
        // Operands are raw IR value strings. XIX/XIY/XBC are used as scratch and
        // saved/restored around the operation so any register-promoted live value
        // is preserved. Length is treated as a byte count (matching LDIR's BC).

        // -----------------------------------------------------------------------
        void emitMemPseudo(String s, Map<String, int[]> argOffsets) {
            int smallLength = smallBlockCopyLength(s);
            if (smallLength > 0) {
                String[] operands = s.substring(s.indexOf(' ') + 1).split("\\s*;\\s*");
                String source = operands[1].trim();
                String sourceName = source.startsWith("%") ? source.substring(1).replaceAll(",$", "") : null;
                boolean sourceNeedsWa = sourceName != null
                    && (regOnly.contains(sourceName) || sourceName.equals(waSlotName));
                boolean words = (smallLength & 1) == 0
                    && Boolean.parseBoolean(System.getProperty("ngpc.wordBlockCopies", "true"));
                if (!sourceNeedsWa) {
                    // XWA is caller scratch: carry the destination there instead of
                    // round-tripping it through the frame. Loading the source into XHL
                    // never reads WA unless the source is WA-resident (excluded above).
                    loadToXHL(operands[0].trim(), "ptr", argOffsets);
                    emit("ld xwa, xhl");
                    waSlotName = null;
                    xhlSlotName = null;
                    loadToXHL(source, "ptr", argOffsets);
                    emit("push xde");
                    emit("push xbc");
                    emit("ld xde, xwa");
                } else {
                    int dstOff = slots.get(MEM_DST_SLOT)[0];
                    // Resolve both operands before borrowing registers: either may
                    // be resident in BC/DE. XHL is the ordinary pointer scratch.
                    loadToXHL(operands[0].trim(), "ptr", argOffsets);
                    emit("ld (xsp+" + dstOff + "), xhl");
                    loadToXHL(source, "ptr", argOffsets);
                    emit("push xde");
                    emit("push xbc");
                    emit("ld xde, (xsp+" + (dstOff + 8) + ")");
                }
                emit("ld bc, " + (words ? smallLength / 2 : smallLength));
                emit((words ? "ldirw" : "ldirb") + " (xde+), (xhl+)");
                emit("pop xbc");
                emit("pop xde");
                waSlotName = null;
                xhlSlotName = null;
                return;
            }
            boolean fill = s.startsWith("memfill ");
            boolean move = s.startsWith("memmove ");
            String rest = s.substring(s.indexOf(' ') + 1);
            String[] p = rest.split("\\s*;\\s*");
            if (p.length < 3) { emitComment("bad mem pseudo: " + s); return; }
            String dst = p[0].trim(), a1 = p[1].trim(), len = p[2].trim();
            // Stash operands into dedicated scratch slots first (their loads may read
            // promoted registers we are about to clobber). All addresses/counts are
            // 32-bit. These slots are preallocated + pinned (see MEM_*_SLOT) so they do
            // not grow the frame here and keep three distinct offsets.
            int dstOff = slots.containsKey(MEM_DST_SLOT) ? slots.get(MEM_DST_SLOT)[0] : tmpSlot("mem_dst");
            int lenOff = slots.containsKey(MEM_LEN_SLOT) ? slots.get(MEM_LEN_SLOT)[0] : tmpSlot("mem_len");
            int auxOff = slots.containsKey(MEM_AUX_SLOT) ? slots.get(MEM_AUX_SLOT)[0] : tmpSlot("mem_aux");
            loadToXHL(dst, "ptr", argOffsets);
            emit("ld (xsp+" + dstOff + "), xhl");
            loadToWA(len, "i32", argOffsets);
            emit("ld (xsp+" + lenOff + "), xwa");
            int srcOff = -1, valOff = -1;
            if (!fill) {
                srcOff = auxOff;
                loadToXHL(a1, "ptr", argOffsets);
                emit("ld (xsp+" + srcOff + "), xhl");
            } else {
                // Byte fill value into A (constant → immediate; else low byte).
                OptionalLong fv = parseImmediate(a1);
                if (fv.isPresent()) {
                    emit("ld a, " + fmtImm(fv.getAsLong() & 0xFF));
                } else {
                    loadToWA(a1, "i8", argOffsets);   // low byte in A
                }

                valOff = auxOff;
                emit("ld (xsp+" + valOff + "), a");
            }

            // Save scratch registers; adjust slot offsets for the pushes below.
            emit("push xix");
            emit("push xiy");
            emit("push xbc");
            int adj = 12;   // three 4-byte pushes
            String done = ".Lmem_done_" + func.name() + "_" + (memLoopSeq++);
            emit("ld xbc, (xsp+" + (lenOff + adj) + ")");
            emit("cp xbc, 0");
            emit("jrl Z, " + done);
            if (fill) {
                // memset via overlapping LDIR: seed dst[0] with the fill byte, then
                // copy dst -> dst+1 for len-1 bytes so the byte propagates. Uses only
                // LDIR + supported addressing (no DJNZ / no plain post-increment).
                emit("ld xiy, (xsp+" + (dstOff + adj) + ")");   // src = dst
                emit("ld a, (xsp+" + (valOff + adj) + ")");
                emit("ld (xiy+0), a");                          // seed first byte
                emit("ld xix, xiy");
                emit("inc 1, xix");                             // dst = dst + 1
                emit("dec 1, xbc");                            // count = len - 1
                // If len was 1, count is 0 → LDIR would wrap (copies 65536). Guard it.
                String skip = ".Lmf_" + func.name() + "_" + (memLoopSeq++);
                emit("cp xbc, 0");
                emit("jr Z, " + skip);
                emit("ldir (xix+), (xiy+)");
                emit(skip + ":");
            } else {
                emit("ld xix, (xsp+" + (dstOff + adj) + ")");   // dst
                emit("ld xiy, (xsp+" + (srcOff + adj) + ")");   // src
                if (move) {
                    String forward = done + "_forward";
                    String backward = done + "_backward";
                    String loop = done + "_loop";
                    emit("cp xix, xiy");
                    emit("jr ULE, " + forward);
                    emit("add xix, xbc");
                    emit("add xiy, xbc");
                    emit(backward + ":");
                    emit("dec 1, xix");
                    emit("dec 1, xiy");
                    emit("ld a, (xiy+0)");
                    emit("ld (xix+0), a");
                    emit("dec 1, xbc");
                    emit("cp xbc, 0");
                    emit("jr NZ, " + backward);
                    emit("jr " + done);
                    emit(forward + ":");
                    emit(loop + ":");
                    emit("ld a, (xiy+0)");
                    emit("ld (xix+0), a");
                    emit("inc 1, xix");
                    emit("inc 1, xiy");
                    emit("dec 1, xbc");
                    emit("cp xbc, 0");
                    emit("jr NZ, " + loop);
                } else {
                    emit("ldir (xix+), (xiy+)");
                }
            }

            emit(done + ":");
            emit("pop xbc");
            emit("pop xiy");
            emit("pop xix");
            // These scratch uses invalidate any tracked register residency.
            waSlotName = null;
            xhlSlotName = null;
        }

        static int smallBlockCopyLength(String s) {
            if (!s.startsWith("memcopy ")
                    || !Boolean.parseBoolean(System.getProperty("ngpc.smallBlockCopies", "true"))) return 0;
            String[] p = s.substring(s.indexOf(' ') + 1).split("\\s*;\\s*");
            if (p.length != 3) return 0;
            OptionalLong length = parseImmediate(p[2].trim());
            return length.isPresent() && length.getAsLong() >= 6 && length.getAsLong() <= MEM_UNROLL_MAX
                ? (int) length.getAsLong() : 0;
        }

        // -----------------------------------------------------------------------
        // store

        // -----------------------------------------------------------------------
        void emitStore(String irType, String valStr, String destStr, Map<String, int[]> argOffsets) {
            int bits = irTypeBits(irType);
            // MMIO inttoptr
            Matcher mITP = Pattern.compile("inttoptr\\s*\\(i(?:32|64)\\s+(\\d+)\\s+to\\s+ptr\\)").matcher(destStr);
            if (mITP.matches()) {
                int addr = Integer.parseInt(mITP.group(1));
                // Special: storing a function pointer (ptr type)
                if (irType.equals("ptr")) {
                    String v = valStr.trim();
                    if (v.startsWith("@")) {
                        emit("lda xwa, _" + v.substring(1));
                        emit("ld (" + fmtAddr(addr) + "), xwa");
                    } else {
                        loadToWA(valStr, irType, argOffsets);
                        emit("ld (" + fmtAddr(addr) + "), xwa");
                    }

                    return;
                }

                loadToWA(valStr, irType, argOffsets);
                if (bits <= 8)       emit("ld (" + fmtAddr(addr) + "), a");
                else if (bits <= 16) emit("ld (" + fmtAddr(addr) + "), wa");
                else                 emit("ld (" + fmtAddr(addr) + "), xwa");
                return;
            }

            // Global symbol
            if (destStr.startsWith("@")) {
                String sym = "_" + destStr.substring(1);
                loadToWA(valStr, irType, argOffsets);
                if (bits <= 8)       emit("ld (" + sym + "), a");
                else if (bits <= 16) emit("ld (" + sym + "), wa");
                else                 emit("ld (" + sym + "), xwa");
                return;
            }

            // Inline constant-expression GEP destination:
            //   getelementptr ([N x iK], ptr @sym, i32 0, i32 CONST)   (and the i8/struct
            //   forms handled by constExprGepOffset). clang -O3 emits these for unrolled
            //   stores into a global array. Load the value into WA first (lda/add below do
            //   not touch WA), then compute the byte address in XHL and store through it.

            {

                OptionalLong ceOff = constExprGepOffset(destStr.trim());
                if (ceOff.isPresent()) {
                    String sym = "_" + constExprGepSymbol(destStr.trim());
                    long off = ceOff.getAsLong();
                    loadToWA(valStr, irType, argOffsets);
                    emit("lda xhl, " + sym);
                    if (off != 0) emitPointerOffset(off);
                    if (bits <= 8)       emit("ld (xhl+0), a");
                    else if (bits <= 16) emit("ld (xhl+0), wa");
                    else                 emit("ld (xhl+0), xwa");
                    return;
                }
            }

            // SSA register (alloca slot or pointer)
            if (destStr.startsWith("%")) {
                String vname = destStr.substring(1).replaceAll(",$","");
                String aliasMem = activeAddressAliases.get(vname);
                if (aliasMem != null) {
                    loadToWA(valStr, irType, argOffsets);
                    if (bits <= 8)       emit("ld " + aliasMem + ", a");
                    else if (bits <= 16) emit("ld " + aliasMem + ", wa");
                    else                 emit("ld " + aliasMem + ", xwa");
                    return;
                }
                int allocaGepOff = allocaConstGepStackOffset(vname);
                if (allocaGepOff >= 0) {
                    loadToWA(valStr, irType, argOffsets);
                    if (bits <= 8)       emit("ld (xsp+" + allocaGepOff + "), a");
                    else if (bits <= 16) emit("ld (xsp+" + allocaGepOff + "), wa");
                    else                 emit("ld (xsp+" + allocaGepOff + "), xwa");
                    return;
                }
                // GEP result left in XHL without a stack spill — store through it directly.
                if (xhlOnly.contains(vname)) {
                    if (vname.equals(xhlIndexPending)) {
                        // Immediate byte/word store can use `(xhl+wa)` directly without touching WA.
                        OptionalLong immVal = parseImmediate(valStr);
                        if (immVal.isPresent() && bits <= 16) {
                            long v = immVal.getAsLong();
                            if (bits <= 8) emit("ldb (xhl+wa), " + fmtImm(v & 0xFFL));
                            else           emit("ldw (xhl+wa), " + fmtImm(v & 0xFFFFL));
                            xhlIndexPending = null;
                            xhlSlotName = null;
                            return;
                        }
                        // Promoted current-bank non-WA/HL register can also store directly to `(xhl+wa)`.
                        String directReg = null;
                        if (valStr.startsWith("%")) {
                            String sv = valStr.substring(1).replaceAll(",$", "");
                            if (!originalAllocaNames.contains(sv) && !regOnly.contains(sv)
                                    && !deferredExt.containsKey(sv) && !deferredCallLoads.containsKey(sv)) {
                                String scn = canonicalRegName(sv);
                                if (bits <= 8) {
                                    if (scn.equals(bcSlotName)) directReg = bcSlotBits <= 8 ? "b" : "c";
                                    else if (scn.equals(deSlotName)) directReg = "e";
                                } else if (bits <= 16) {
                                    if (scn.equals(bcSlotName) && bcSlotBits >= 16) directReg = "bc";
                                    else if (scn.equals(deSlotName) && deSlotBits >= 16) directReg = "de";
                                    else if (scn.equals(ixSlotName) && ixSlotBits >= 16) directReg = "ix";
                                    else if (scn.equals(iySlotName) && iySlotBits >= 16) directReg = "iy";
                                    else if (scn.equals(izSlotName) && izSlotBits >= 16) directReg = "iz";
                                } else {
                                    if (scn.equals(bcSlotName) && bcSlotBits == 32) directReg = "xbc";
                                    else if (scn.equals(deSlotName) && deSlotBits == 32) directReg = "xde";
                                    else if (scn.equals(ixSlotName) && ixSlotBits == 32) directReg = "xix";
                                    else if (scn.equals(iySlotName) && iySlotBits == 32) directReg = "xiy";
                                    else if (scn.equals(izSlotName) && izSlotBits == 32) directReg = "xiz";
                                }
                            }
                        }
                        if (directReg != null) {
                            emit("ld (xhl+wa), " + directReg);
                            xhlIndexPending = null;
                            xhlSlotName = null;
                            return;
                        }
                        // Otherwise WA is needed for the datum: materialize the address first.
                        emit("extz xwa");
                        emit("add xhl, xwa");
                        waSlotName = null;
                        xhlIndexPending = null;
                    }

                    loadToWA(valStr, irType, argOffsets);
                    if (bits <= 8)       emit("ld (xhl+0), a");
                    else if (bits <= 16) emit("ld (xhl+0), wa");
                    else                 emit("ld (xhl+0), xwa");
                    xhlSlotName = null;
                    return;
                }

                if (!allocaSlots.contains(vname) && (vname.equals(bcSlotName)
                        || vname.equals(deSlotName) || vname.equals(ixSlotName)
                        || vname.equals(iySlotName) || vname.equals(izSlotName)
                        || isBankPromoted(vname))) {
                    // SSA pointer homes contain addresses, not scalar allocas.
                    // Resolve the address before loading the store datum.
                    String direct = ordinaryPointerMemory(vname);
                    if (direct != null) {
                        loadToWA(valStr, irType, argOffsets);
                        if (bits <= 8) emit("ld " + direct + ", a");
                        else if (bits <= 16) emit("ld " + direct + ", wa");
                        else emit("ld " + direct + ", xwa");
                        return;
                    }
                    loadToXHL(destStr, "ptr", argOffsets);
                    loadToWA(valStr, irType, argOffsets);
                    if (bits <= 8) emit("ld (xhl+0), a");
                    else if (bits <= 16) emit("ld (xhl+0), wa");
                    else emit("ld (xhl+0), xwa");
                    xhlSlotName = null;
                    return;
                }

                // Register-promoted value (alloca or SSA temp). In the multi-pass design
                // a non-escaping promoted value has NO stack slot, so this MUST be handled
                // before the slots.containsKey() guard below â€" otherwise the store is lost.
                // If the value also has a backing slot (escaping alloca), keep it in sync
                // when spill-around-call is required.

                {

                    Integer promoOff = slots.containsKey(vname) ? slots.get(vname)[0] : null;
                    if (vname.equals(bcSlotName)) {
                        loadToWA(valStr, irType, argOffsets);
                        if (bits <= 8)       emit("ld b, a");
                        else if (bits <= 16) emit("ld bc, wa");
                        else                 emit("ld xbc, xwa");
                        bcLive = vname; bcSlotBits = bits;
                        if (bcNeedsSpillAroundCall && promoOff != null) {
                            if (bits <= 8)       emit("ld (xsp+" + promoOff + "), a");
                            else if (bits <= 16) emit("ld (xsp+" + promoOff + "), wa");
                            else                 emit("ld (xsp+" + promoOff + "), xwa");
                        }

                        return;
                    }

                    if (vname.equals(deSlotName)) {
                        loadToWA(valStr, irType, argOffsets);
                        if (bits <= 8)       emit("ld e, a");
                        else if (bits <= 16) emit("ld de, wa");
                        else                 emit("ld xde, xwa");
                        deLive = vname; deSlotBits = bits;
                        if (deNeedsSpillAroundCall && promoOff != null) {
                            if (bits <= 8)       emit("ld (xsp+" + promoOff + "), a");
                            else if (bits <= 16) emit("ld (xsp+" + promoOff + "), wa");
                            else                 emit("ld (xsp+" + promoOff + "), xwa");
                        }

                        return;
                    }

                    if (vname.equals(ixSlotName)) {
                        loadToWA(valStr, irType, argOffsets);
                        if (bits <= 8)      { emit("and wa, 0ffh"); emit("ld ix, wa"); }
                        else if (bits <= 16) emit("ld ix, wa");
                        else                 emit("ld xix, xwa");
                        ixLive = vname; ixSlotBits = bits;
                        if (ixNeedsSpillAroundCall && promoOff != null) {
                            if (bits <= 8)       emit("ld (xsp+" + promoOff + "), a");
                            else if (bits <= 16) emit("ld (xsp+" + promoOff + "), wa");
                            else                 emit("ld (xsp+" + promoOff + "), xwa");
                        }

                        return;
                    }

                    if (vname.equals(iySlotName)) {
                        loadToWA(valStr, irType, argOffsets);
                        if (bits <= 8)      { emit("and wa, 0ffh"); emit("ld iy, wa"); }
                        else if (bits <= 16) emit("ld iy, wa");
                        else                 emit("ld xiy, xwa");
                        iyLive = vname; iySlotBits = bits;
                        if (iyNeedsSpillAroundCall && promoOff != null) {
                            if (bits <= 8)       emit("ld (xsp+" + promoOff + "), a");
                            else if (bits <= 16) emit("ld (xsp+" + promoOff + "), wa");
                            else                 emit("ld (xsp+" + promoOff + "), xwa");
                        }

                        return;
                    }

                    if (vname.equals(izSlotName)) {
                        loadToWA(valStr, irType, argOffsets);
                        if (bits <= 8)      { emit("and wa, 0ffh"); emit("ld iz, wa"); }
                        else if (bits <= 16) emit("ld iz, wa");
                        else                 emit("ld xiz, xwa");
                        izLive = vname; izSlotBits = bits;
                        if (izNeedsSpillAroundCall && promoOff != null) {
                            if (bits <= 8)       emit("ld (xsp+" + promoOff + "), a");
                            else if (bits <= 16) emit("ld (xsp+" + promoOff + "), wa");
                            else                 emit("ld (xsp+" + promoOff + "), xwa");
                        }

                        return;
                    }

                    int bidx = bankIndexOf(vname);
                    if (bidx >= 0) {
                        if (allocaSlots.contains(vname)) {
                            // Promoted scalar home: store the value INTO the bank register.
                            // A bank reg can never be an arith/ld dst except via WA, so
                            // route through WA (loadToWA already left the datum there).
                            loadToWA(valStr, irType, argOffsets);
                            if (bits <= 8)       emit("ld " + BANK_REG_B[bidx] + ", a");
                            else if (bits <= 16) emit("ld " + BANK_REG_R[bidx] + ", wa");
                            else                 emit("ld " + BANK_REG_X[bidx] + ", xwa");
                            bankLive[bidx] = vname; bankSlotBits[bidx] = bits;
                            bankWriteBits.put(vname, bits); bankWriteBits.put(canonicalRegName(vname), bits);
                        } else {
                            // Genuine pointer value in the bank register: dereference.
                            // Spill the datum, move the pointer to XHL, store (xhl+0).
                            loadToWA(valStr, irType, argOffsets);
                            int tmp = tmpSlot("store_bank_" + vname);
                            if (bits <= 8)       emit("ld (xsp+" + tmp + "), a");
                            else if (bits <= 16) emit("ld (xsp+" + tmp + "), wa");
                            else                 emit("ld (xsp+" + tmp + "), xwa");
                            emit("ld xhl, " + BANK_REG_X[bidx]);
                            if (bits <= 8)       { emit("ld a, (xsp+" + tmp + ")");   emit("ld (xhl+0), a"); }
                            else if (bits <= 16) { emit("ld wa, (xsp+" + tmp + ")");  emit("ld (xhl+0), wa"); }
                            else                 { emit("ld xwa, (xsp+" + tmp + ")"); emit("ld (xhl+0), xwa"); }
                            xhlSlotName = null;
                        }

                        return;
                    }
                }

                if (slots.containsKey(vname)) {
                    int off = slots.get(vname)[0];
                    if (allocaSlots.contains(vname)) {
                        loadToWA(valStr, irType, argOffsets);
                        if (bits <= 8)       emit("ld (xsp+" + off + "), a");
                        else if (bits <= 16) emit("ld (xsp+" + off + "), wa");
                        else                 emit("ld (xsp+" + off + "), xwa");
                    } else {
                        // Pointer slot â€" dereference
                        loadToWA(valStr, irType, argOffsets);
                        int tmp = tmpSlot("store_" + vname);
                        if (bits <= 8)       emit("ld (xsp+" + tmp + "), a");
                        else if (bits <= 16) emit("ld (xsp+" + tmp + "), wa");
                        else                 emit("ld (xsp+" + tmp + "), xwa");
                        emit("ld xhl, (xsp+" + off + ")");
                        if (bits <= 8)       { emit("ld a, (xsp+" + tmp + ")");  emit("ld (xhl+0), a"); }
                        else if (bits <= 16) { emit("ld wa, (xsp+" + tmp + ")"); emit("ld (xhl+0), wa"); }
                        else                 { emit("ld xwa, (xsp+" + tmp + ")"); emit("ld (xhl+0), xwa"); }
                    }

                    return;
                }

                // Pointer that is a function parameter (lives on the arg stack, e.g.
                // `store <ty> %v, ptr %0` where %0 is a `ptr` param). Materialize the
                // value, then load the pointer from its arg slot and store through it.
                if (argOffsets.containsKey(vname)) {
                    loadToWA(valStr, irType, argOffsets);
                    int tmp = tmpSlot("store_arg_" + vname);
                    if (bits <= 8)       emit("ld (xsp+" + tmp + "), a");
                    else if (bits <= 16) emit("ld (xsp+" + tmp + "), wa");
                    else                 emit("ld (xsp+" + tmp + "), xwa");
                    emit("ld xhl, (xsp+" + (frameSize + argOffsets.get(vname)[0]) + ")");
                    if (bits <= 8)       { emit("ld a, (xsp+" + tmp + ")");   emit("ld (xhl+0), a"); }
                    else if (bits <= 16) { emit("ld wa, (xsp+" + tmp + ")");  emit("ld (xhl+0), wa"); }
                    else                 { emit("ld xwa, (xsp+" + tmp + ")"); emit("ld (xhl+0), xwa"); }
                    return;
                }

                emitComment("store to unknown slot: " + destStr);
                return;
            }

            emitComment("store unhandled dest: " + destStr);
        }

        // -----------------------------------------------------------------------
        // load

        // -----------------------------------------------------------------------
        void emitLoad(String dst, String irType, String srcStr, Map<String, int[]> argOffsets) {
            int bits = irTypeBits(irType);
            boolean normalizeByte = bits != 8 || !(isBranchOnlyByteValue(dst) || isByteOnlyStoreValue(dst));
            String aliasMem = srcStr.startsWith("%")
                ? activeAddressAliases.get(srcStr.substring(1).replaceAll(",$", "")) : null;
            if (aliasMem == null && srcStr.startsWith("%")) {
                int allocaGepOff = allocaConstGepStackOffset(srcStr.substring(1).replaceAll(",$", ""));
                if (allocaGepOff >= 0) aliasMem = "(xsp+" + allocaGepOff + ")";
            }
            if (aliasMem != null) {
                if (xhlOnly.contains(dst) && irType.equals("ptr")) {
                    emit("ld xhl, " + aliasMem);
                    xhlSlotName = dst;
                    return;
                }
                if (bits <= 8) { if (normalizeByte) emit("ld wa, 0"); emit("ld a, " + aliasMem); }
                else if (bits <= 16) emit("ld wa, " + aliasMem);
                else emit("ld xwa, " + aliasMem);
                storeWAtoSlot(dst, Math.min(bits, 32));
                return;
            }
            // Pointer load whose result is xhlOnly: load the address into XHL directly
            // so the consuming load/store can use (xhl+0) without a stack round-trip.
            if (xhlOnly.contains(dst) && irType.equals("ptr")) {
                loadToXHL(srcStr, irType, argOffsets);
                // srcStr denotes the cell containing the pointer, not the
                // loaded pointer itself. Resolve any deferred indexed address.
                if (srcStr.startsWith("%") && srcStr.substring(1).equals(xhlIndexPending)) {
                    emit("add xhl, xwa");
                    xhlIndexPending = null;
                }
                emit("ld xhl, (xhl)");
                xhlSlotName = dst;
                return;
            }

            // MMIO inttoptr
            Matcher mITP = Pattern.compile("inttoptr\\s*\\(i(?:32|64)\\s+(\\d+)\\s+to\\s+ptr\\)").matcher(srcStr);
            if (mITP.matches()) {
                int addr = Integer.parseInt(mITP.group(1));
                if (bits <= 8) {
                    if (normalizeByte) emit("ld wa, 0");
                    emit("ld a, (" + fmtAddr(addr) + ")");
                } else if (bits <= 16) {
                    emit("ld wa, (" + fmtAddr(addr) + ")");
                } else {
                    emit("ld xwa, (" + fmtAddr(addr) + ")");
                }

                storeWAtoSlot(dst, bits);
                return;
            }

            // Constant-expression GEP as the load source, off a global symbol.
            // Two shapes appear depending on clang version:
            //   clang-22: getelementptr inbounds nuw (i8, ptr @levels, i32 4)
            //             â€" pre-folded to a byte offset.
            //   clang-18: getelementptr inbounds ([2 x %struct.LEVEL], ptr @levels,
            //             i32 0, i32 0, i32 2)  â€" array elem + struct field indices.
            // Both address `@sym + constByteOffset`; compute that offset, load the
            // address into XHL, then dereference.
            OptionalLong ceOff = constExprGepOffset(srcStr.trim());
            if (ceOff.isPresent()) {
                String sym = "_" + constExprGepSymbol(srcStr.trim());
                long off = ceOff.getAsLong();
                emit("lda xhl, " + sym);
                if (off != 0) emitPointerOffset(off);
                if (bits <= 8)       { if (normalizeByte) emit("ld wa, 0"); emit("ld a, (xhl+0)"); }
                else if (bits <= 16)   emit("ld wa, (xhl+0)");
                else                   emit("ld xwa, (xhl+0)");
                storeWAtoSlot(dst, Math.min(bits, 32));
                return;
            }

            // Global symbol
            if (srcStr.startsWith("@")) {
                String sym = "_" + srcStr.substring(1);
                if (bits <= 8) {
                    if (normalizeByte) emit("ld wa, 0");
                    emit("ld a, (" + sym + ")");
                } else if (bits <= 16) {
                    emit("ld wa, (" + sym + ")");
                } else {
                    emit("ld xwa, (" + sym + ")");
                }

                storeWAtoSlot(dst, Math.min(bits, 32));
                return;
            }

            // SSA register
            if (srcStr.startsWith("%")) {
                String vname = srcStr.substring(1).replaceAll(",$","");
                // GEP result left in XHL without a stack spill â€" dereference directly.
                if (xhlOnly.contains(vname)) {
                    // If the GEP deferred its `add xhl,xwa` (base in XHL, index
                    // still in XWA), fuse into a single (xhl+wa) indexed load.
                    if (vname.equals(xhlIndexPending)) {
                        if (bits <= 8) {
                            // Read the byte FIRST (WA still holds the index), then zero-extend.
                            emit("ld a, (xhl+wa)");
                            if (normalizeByte) emit("extz wa");
                        } else if (bits <= 16) {
                            emit("ld wa, (xhl+wa)");
                        } else {
                            emit("ld xwa, (xhl+wa)");
                        }

                        xhlIndexPending = null;
                        xhlSlotName = null;
                        storeWAtoSlot(dst, Math.min(bits, 32));
                        return;
                    }

                    if (bits <= 8)       { if (normalizeByte) emit("ld wa, 0"); emit("ld a, (xhl+0)"); }
                    else if (bits <= 16) emit("ld wa, (xhl+0)");
                    else                 emit("ld xwa, (xhl+0)");
                    xhlSlotName = null;
                    storeWAtoSlot(dst, Math.min(bits, 32));
                    return;
                }

                // A promoted SSA pointer is an address, not a promoted scalar
                // alloca's stored value. Dereference every ordinary register
                // home just as the bank-register path below does. This matters
                // especially for unrolled loads through one live palette pointer.
                if (!allocaSlots.contains(vname) && (vname.equals(bcSlotName)
                        || vname.equals(deSlotName) || vname.equals(ixSlotName)
                        || vname.equals(iySlotName) || vname.equals(izSlotName))) {
                    String direct = ordinaryPointerMemory(vname);
                    if (direct != null) {
                        if (bits <= 8) { if (normalizeByte) emit("ld wa, 0"); emit("ld a, " + direct); }
                        else if (bits <= 16) emit("ld wa, " + direct);
                        else emit("ld xwa, " + direct);
                        storeWAtoSlot(dst, Math.min(bits, 32));
                        return;
                    }
                    loadToXHL(srcStr, "ptr", argOffsets);
                    if (bits <= 8) { if (normalizeByte) emit("ld wa, 0"); emit("ld a, (xhl+0)"); }
                    else if (bits <= 16) emit("ld wa, (xhl+0)");
                    else emit("ld xwa, (xhl+0)");
                    xhlSlotName = null;
                    storeWAtoSlot(dst, Math.min(bits, 32));
                    return;
                }

                // Register-promoted value: read from the register directly. In the
                // multi-pass design a non-escaping promoted value has NO stack slot,
                // so this MUST run before the slots.containsKey() guard below â€"
                // otherwise the load falls through to "load from unknown".
                if (vname.equals(bcSlotName)) {
                    if (bits <= 8)       { if (normalizeByte) emit("ld wa, 0"); emit("ld a, b"); }
                    else if (bits <= 16)   emit("ld wa, bc");
                    else                   emit("ld xwa, xbc");
                    storeWAtoSlot(dst, bits); return;
                }

                if (vname.equals(deSlotName)) {
                    if (bits <= 8)       { if (normalizeByte) emit("ld wa, 0"); emit("ld a, e"); }
                    else if (bits <= 16)   emit("ld wa, de");
                    else                   emit("ld xwa, xde");
                    storeWAtoSlot(dst, bits); return;
                }

                if (vname.equals(ixSlotName)) {
                    if (bits <= 8)       { emit("ld wa, ix"); if (normalizeByte) emit("and wa, 0ffh"); }
                    else if (bits <= 16)   emit("ld wa, ix");
                    else                   emit("ld xwa, xix");
                    storeWAtoSlot(dst, bits); return;
                }

                if (vname.equals(iySlotName)) {
                    if (bits <= 8)       { emit("ld wa, iy"); if (normalizeByte) emit("and wa, 0ffh"); }
                    else if (bits <= 16)   emit("ld wa, iy");
                    else                   emit("ld xwa, xiy");
                    storeWAtoSlot(dst, bits); return;
                }

                if (vname.equals(izSlotName)) {
                    if (bits <= 8)       { emit("ld wa, iz"); if (normalizeByte) emit("and wa, 0ffh"); }
                    else if (bits <= 16)   emit("ld wa, iz");
                    else                   emit("ld xwa, xiz");
                    storeWAtoSlot(dst, bits); return;
                }

                {
                    int bi = bankIndexOf(vname);
                    if (bi >= 0) {
                        if (allocaSlots.contains(vname)) {
                            // Promoted scalar home: the register holds the value itself.
                            if (bits <= 8)       { if (normalizeByte) emit("ld wa, 0"); emit("ld a, " + BANK_REG_B[bi]); }
                            else if (bits <= 16)   emit("ld wa, " + BANK_REG_R[bi]);
                            else                   emit("ld xwa, " + BANK_REG_X[bi]);
                            storeWAtoSlot(dst, bits); return;
                        }
                        // Genuine pointer value in the bank register: dereference via XHL.
                        emit("ld xhl, " + BANK_REG_X[bi]);
                        if (bits <= 8)       { if (normalizeByte) emit("ld wa, 0"); emit("ld a, (xhl+0)"); }
                        else if (bits <= 16)   emit("ld wa, (xhl+0)");
                        else                   emit("ld xwa, (xhl+0)");
                        xhlSlotName = null;
                        storeWAtoSlot(dst, Math.min(bits, 32)); return;
                    }
                }

                if (slots.containsKey(vname)) {
                    int off = slots.get(vname)[0];
                    if (allocaSlots.contains(vname)) {
                        if (bits <= 8)  {
                            if (normalizeByte) emit("ld wa, 0");
                            emit("ld a, (xsp+" + off + ")");
                        } else if (bits <= 16) {
                            emit("ld wa, (xsp+" + off + ")");
                        } else {
                            emit("ld xwa, (xsp+" + off + ")");
                        }

                        storeWAtoSlot(dst, bits);
                    } else {
                        // Pointer dereference
                        emit("ld xhl, (xsp+" + off + ")");
                        if (bits <= 8)  {
                            if (normalizeByte) emit("ld wa, 0");
                            emit("ld a, (xhl+0)");
                        } else if (bits <= 16) {
                            emit("ld wa, (xhl+0)");
                        } else {
                            emit("ld xwa, (xhl+0)");
                        }

                        storeWAtoSlot(dst, Math.min(bits, 32));
                    }

                    return;
                }

                if (argOffsets.containsKey(vname)) {
                    // The source is a pointer-typed function argument; `load T, ptr %arg`
                    // means DEREFERENCE it. Load the pointer from its incoming arg slot
                    // into XHL, then read T from (xhl+0). (Previously this loaded the
                    // argument value itself and skipped the dereference, so e.g.
                    // `%c = load i8, ptr %s` returned the low byte of the pointer `%s`
                    // instead of `s[0]`.)
                    int total = frameSize + argOffsets.get(vname)[0];
                    emit("ld xhl, (xsp+" + total + ")");
                    if (bits <= 8)  {
                        if (normalizeByte) emit("ld wa, 0");
                        emit("ld a, (xhl+0)");
                    } else if (bits <= 16) {
                        emit("ld wa, (xhl+0)");
                    } else {
                        emit("ld xwa, (xhl+0)");
                    }

                    storeWAtoSlot(dst, Math.min(bits, 32));
                    return;
                }

                emitComment("load from unknown: " + srcStr);
                return;
            }

            emitComment("load unhandled src: " + srcStr);
        }

        // -----------------------------------------------------------------------
        // getelementptr

        // -----------------------------------------------------------------------
        // Emit the GEP result pointer: if dst is xhlOnly, skip the stack spill and
        // record xhlSlotName so the consuming load/store can skip its reload too.
        void gepStoreXHL(String dst) {
            if (xhlOnly.contains(dst)) {
                xhlSlotName = dst;
            } else if (storeXhlToRegisterHome(dst)) {
                xhlSlotName = dst;
            } else if (slots.containsKey(dst)) {
                emit("ld (xsp+" + slots.get(dst)[0] + "), xhl");
                xhlSlotName = dst;
            }
        }

        /** Copy a 32-bit pointer from XHL into its promoted register home, if any. */
        boolean storeXhlToRegisterHome(String dst) {
            if (allocaSlots.contains(dst)) return false;
            if (dst.equals(bcSlotName)) { emit("ld xbc, xhl"); bcSlotBits = 32; bcLive = dst; return true; }
            if (dst.equals(deSlotName)) { emit("ld xde, xhl"); deSlotBits = 32; deLive = dst; return true; }
            if (dst.equals(ixSlotName)) { emit("ld xix, xhl"); ixSlotBits = 32; ixLive = dst; return true; }
            if (dst.equals(iySlotName)) { emit("ld xiy, xhl"); iySlotBits = 32; iyLive = dst; return true; }
            if (dst.equals(izSlotName)) { emit("ld xiz, xhl"); izSlotBits = 32; izLive = dst; return true; }
            int bank = bankIndexOf(dst);
            if (bank < 0) return false;
            emit("ld " + BANK_REG_X[bank] + ", xhl");
            bankSlotBits[bank] = 32; bankLive[bank] = dst;
            bankWriteBits.put(dst, 32); bankWriteBits.put(canonicalRegName(dst), 32);
            return true;
        }

        // Finalize a variable-index GEP whose base is in XHL and whose (possibly
        // pre-scaled) index is in XWA. TLCS-900's `(xhl+wa)` indexed form uses only
        // the low 16 bits of the offset. LLVM pointer indices are 32-bit here and can
        // exceed 64 KiB (for example Mode 7's 512x512 byte track), so always
        // materialize the full address unless a future range analysis proves that the
        // offset fits WA.
        /** Introduce a separate address induction value without changing the
         * original index or its exit comparison. Only canonical zero-start,
         * two-edge integer loops with constant global bases are admitted. */
        void materializeLoopAddressRecurrences() {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation
                    || suppressAddressRecurrences
                    || !Boolean.parseBoolean(System.getProperty("ngpc.loopAddressRecurrences", "false"))) return;
            List<BasicBlock> blocks = parseBody();
            Map<String,BasicBlock> byLabel = new LinkedHashMap<>();
            Map<String,Set<String>> predecessors = new LinkedHashMap<>();
            Map<String,Set<String>> successors = new LinkedHashMap<>();
            for (BasicBlock b : blocks) { byLabel.put(b.label(),b);predecessors.put(b.label(),new HashSet<>()); }
            Pattern target = Pattern.compile("label\\s+%([\\w.]+)");
            for (BasicBlock b : blocks) {
                Set<String> next = new HashSet<>();
                for (String instruction : b.instrs()) if (isTerminator(instruction.strip())) {
                    if (!instruction.strip().startsWith("br ") && !instruction.strip().startsWith("ret ")) return;
                    Matcher m = target.matcher(instruction);while (m.find()) next.add(m.group(1));
                }
                successors.put(b.label(),next);
                for (String label : next) { if (!predecessors.containsKey(label)) return;predecessors.get(label).add(b.label()); }
            }
            if (blocks.isEmpty()) return;
            Set<String> all = byLabel.keySet();
            Map<String,Set<String>> dom = new HashMap<>();
            for (String label : all) dom.put(label,new HashSet<>(label.equals(blocks.get(0).label())?Set.of(label):all));
            boolean changed;
            do {
                changed = false;
                for (BasicBlock b : blocks.subList(1,blocks.size())) {
                    if (predecessors.get(b.label()).isEmpty()) continue;
                    Set<String> d = new HashSet<>(all);
                    for (String pred : predecessors.get(b.label())) d.retainAll(dom.get(pred));
                    d.add(b.label());if (!d.equals(dom.get(b.label()))) {dom.put(b.label(),d);changed=true;}
                }
            } while (changed);
            Pattern phi = Pattern.compile("%([\\w.]+)\\s*=\\s*phi\\s+i32\\s+\\[\\s*0,\\s*%([\\w.]+)\\s*\\],\\s*\\[\\s*%([\\w.]+),\\s*%([\\w.]+)\\s*\\]");
            Pattern reversePhi = Pattern.compile("%([\\w.]+)\\s*=\\s*phi\\s+i32\\s+\\[\\s*%([\\w.]+),\\s*%([\\w.]+)\\s*\\],\\s*\\[\\s*0,\\s*%([\\w.]+)\\s*\\]");
            Map<String,List<String>> before = new LinkedHashMap<>();
            Map<String,String> replacement = new LinkedHashMap<>();int sequence=0;
            for (BasicBlock header : blocks) for (String rawPhi : header.instrs()) {
                String core = stripMeta(rawPhi.strip());Matcher m=phi.matcher(core),r=reversePhi.matcher(core);
                String index,pre,update,latch;
                if(m.matches()) {index=m.group(1);pre=m.group(2);update=m.group(3);latch=m.group(4);}
                else if(r.matches()) {index=r.group(1);update=r.group(2);latch=r.group(3);pre=r.group(4);}
                else continue;
                if (!byLabel.containsKey(pre)||!byLabel.containsKey(latch)||pre.equals(latch)
                        ||!predecessors.get(header.label()).equals(Set.of(pre,latch))
                        ||!successors.get(pre).equals(Set.of(header.label()))
                        ||!dom.get(latch).contains(header.label())||dom.get(pre).contains(header.label())) continue;
                String updateRaw=null;long step=0;
                Pattern increment=Pattern.compile("%"+Pattern.quote(update)+"\\s*=\\s*add\\s+(?:(?:nuw|nsw)\\s+)*i32\\s+%"+Pattern.quote(index)+",\\s*(\\d+)");
                for(String ins:byLabel.get(latch).instrs()) {Matcher inc=increment.matcher(stripMeta(ins.strip()));if(inc.matches()){updateRaw=ins;step=Long.parseLong(inc.group(1));}}
                if(updateRaw==null||step<1||step>8)continue;
                // The latch must not jump back to the preheader: it would reset
                // only one recurrence. Dominance rejects all alternate entries.
                for(String rawGep:header.instrs()) {
                    if(replacement.containsKey(rawGep))continue;
                    Matcher gep=Pattern.compile("%([\\w.]+)\\s*=\\s*getelementptr\\s+(?:(?:inbounds|nuw)\\s+)*(.+),\\s*i32\\s+%"+Pattern.quote(index)).matcher(stripMeta(rawGep.strip()));
                    if(!gep.matches())continue;
                    List<String> parts=splitCommaDepth(gep.group(2));
                    if(parts.size()!=2||!parts.get(1).strip().startsWith("ptr "))continue;
                    String type=parts.get(0).strip(),base=parts.get(1).strip().substring(4).strip();
                    Matcher offsetBase=Pattern.compile("getelementptr\\s+(?:(?:inbounds|nuw)\\s+)*\\(i8,\\s*ptr\\s+(@[\\w.]+),\\s*i32\\s+(\\d+)\\)").matcher(base);
                    boolean displaced=offsetBase.matches();
                    if(!displaced&&!base.matches("@[\\w.]+|inttoptr\\s*\\(i32\\s+\\d+\\s+to\\s+ptr\\)"))continue;
                    int stride=type.matches("i8|i16|i32")?Integer.parseInt(type.substring(1))/8
                        :type.matches("%struct\\.\\w+")?structSize(type.substring(8)):0;
                    if(stride<=0||stride>256)continue;
                    String stem="__addrrec_"+(sequence++);
                    if(func.body().stream().anyMatch(s->s.contains("%"+stem)))continue;
                    String preTerm=byLabel.get(pre).instrs().get(byLabel.get(pre).instrs().size()-1);
                    String latchTerm=byLabel.get(latch).instrs().get(byLabel.get(latch).instrs().size()-1);
                    if(List.of(preTerm,latchTerm,rawPhi,rawGep).stream().anyMatch(key->
                            func.body().stream().filter(s->stripMeta(s.strip()).equals(key.strip())).count()!=1))continue;
                    if(displaced) {
                        before.computeIfAbsent(preTerm,k->new ArrayList<>()).add("%"+stem+"_base = getelementptr i8, ptr "+offsetBase.group(1)+", i32 "+offsetBase.group(2));
                        base="%"+stem+"_base";
                    }
                    if(base.startsWith("inttoptr")) {
                        Matcher address=Pattern.compile("inttoptr\\s*\\(i32\\s+(\\d+)\\s+to\\s+ptr\\)").matcher(base);
                        if(!address.matches())continue;
                        before.computeIfAbsent(preTerm,k->new ArrayList<>()).add("%"+stem+"_initial = add i32 0, "+address.group(1));
                    } else before.computeIfAbsent(preTerm,k->new ArrayList<>()).add("%"+stem+"_initial = ptrtoint ptr "+base+" to i32");
                    before.computeIfAbsent(rawPhi,k->new ArrayList<>()).add("%"+stem+" = phi i32 [ %"+stem+"_initial, %"+pre+" ], [ %"+stem+"_next, %"+latch+" ]");
                    before.computeIfAbsent(latchTerm,k->new ArrayList<>()).add("%"+stem+"_next = add i32 %"+stem+", "+(step*stride));
                    replacement.put(rawGep,"%"+gep.group(1)+" = inttoptr i32 %"+stem+" to ptr");
                }
            }
            if(replacement.isEmpty())return;
            List<String> body=new ArrayList<>();
            for(String raw:func.body()) {String key=stripMeta(raw.strip());body.addAll(before.getOrDefault(key,List.of()));body.add(replacement.getOrDefault(key,raw));}
            func.body().clear();func.body().addAll(body);
            parsedBlocks=null;
        }

        void finishGepIndexed(String dst, String index, long stride) {
            final long WIDE = 0x1_0000L;
            long bound = valueBounds == null ? WIDE
                : Translator.operandBound(index, valueBounds, WIDE);
            // TLCS-900 (xhl+wa) sign-extends the 16-bit index register WA, so only
            // non-negative offsets in [0, 0x7FFF] fit without flipping negative.
            boolean fitsWA = bound < WIDE && stride > 0 && bound * stride <= 0x7FFFL;
            if (xhlOnly.contains(dst) && fitsWA) {
                xhlSlotName = dst;
                xhlIndexPending = dst;
                return;
            }

            emit("add xhl, xwa");
            gepStoreXHL(dst);
        }

        void loadLow16ToWA(String val, Map<String, int[]> argOffsets) {
            String v = val.trim().replaceAll(",$", "");
            if (v.startsWith("%")) {
                String vname = v.substring(1);
                if (vname.equals(waSlotName) && waSlotBits >= 16) return;
                String cn = canonicalRegName(vname);
                if (cn.equals(bcSlotName)) { emit("ld wa, bc"); waSlotName = vname; waSlotBits = 16; return; }
                if (cn.equals(deSlotName)) { emit("ld wa, de"); waSlotName = vname; waSlotBits = 16; return; }
                if (cn.equals(ixSlotName)) { emit("ld wa, ix"); waSlotName = vname; waSlotBits = 16; return; }
                if (cn.equals(iySlotName)) { emit("ld wa, iy"); waSlotName = vname; waSlotBits = 16; return; }
                if (cn.equals(izSlotName)) { emit("ld wa, iz"); waSlotName = vname; waSlotBits = 16; return; }
                int bi = bankIndexOf(cn);
                if (bi >= 0) { emit("ld wa, " + BANK_REG_R[bi]); waSlotName = vname; waSlotBits = 16; return; }
            }
            loadToWA(val, "i32", argOffsets);
        }

        void emitGEP(String dst, String rest, Map<String, int[]> argOffsets) {
            rest = rest.trim();
            if (rest.startsWith("i32,")) {
                List<String> operands = splitCommaDepth(rest);
                if (operands.size() == 3 && operands.get(1).startsWith("ptr ")) {
                    Matcher index = Pattern.compile("i(?:32|64)\\s+(-?\\d+|%[^,\\s]+)")
                            .matcher(operands.get(2));
                    if (index.matches()) {
                        String value = index.group(1);
                        loadToXHL(operands.get(1).substring(4).trim(), "ptr", argOffsets);
                        if (value.startsWith("%")) {
                            loadToWA(value, "i32", argOffsets);
                            emit("sla 2, xwa");
                            finishGepIndexed(dst, value, 4);
                        } else {
                            long offset = Long.parseLong(value) * 4;
                            if (offset != 0) emitPointerOffset(offset);
                            gepStoreXHL(dst);
                        }
                        return;
                    }
                }
            }
            Matcher m = Pattern.compile("^\\[(\\d+)\\s+x\\s+i8\\],\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+0,\\s*i(?:32|64)\\s+%([^,\\s]+)\\s*$").matcher(rest);
            if (m.matches()) {
                String sym = m.group(2); String idx = m.group(3).replaceAll(",$","");
                long bound = valueBounds == null ? 0x1_0000L : Translator.operandBound("%" + idx, valueBounds, 0x1_0000L);
                if (xhlOnly.contains(dst) && bound < 0x1_0000L && bound <= 0x7FFFL) loadLow16ToWA("%" + idx, argOffsets);
                else loadToWA("%" + idx, "i32", argOffsets);
                emit("lda xhl, _" + sym);
                finishGepIndexed(dst, "%" + idx, 1);
                return;
            }
            m = Pattern.compile("^\\[(\\d+)\\s+x\\s+i16\\],\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+0,\\s*i(?:32|64)\\s+%([^,\\s]+)\\s*$").matcher(rest);
            if (m.matches()) {
                String sym = m.group(2); String idx = m.group(3).replaceAll(",$","");
                loadToWA("%" + idx, "i32", argOffsets);
                emit("sla 1, xwa");
                emit("lda xhl, _" + sym);
                finishGepIndexed(dst, "%" + idx, 2);
                return;
            }
            m = Pattern.compile("^\\[\\d+\\s+x\\s+%struct\\.(\\w+)\\],\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+0,\\s*i(?:32|64)\\s+%([^,\\s]+)((?:\\s*,\\s*i32\\s+\\d+)?)\\s*$").matcher(rest);
            if (m.matches()) {
                String sname = m.group(1), sym = m.group(2), idx = m.group(3).replaceAll(",$","");
                int fOff = structTrailingFieldOffset(sname, m.group(4));
                int esz = structSize(sname);
                loadToWA("%" + idx, "i32", argOffsets);
                emitMulImm(esz, false);
                emit("lda xhl, _" + sym);
                if (fOff != 0) {
                    emit("add xhl, xwa");
                    emitPointerOffset(fOff);
                    gepStoreXHL(dst);
                } else {
                    finishGepIndexed(dst, "%" + idx, esz);
                }
                return;
            }

            // i16, ptr inttoptr(addr), i64 %idx  (MMIO i16 array)
            m = Pattern.compile("i16,\\s*ptr\\s+inttoptr\\s*\\(i(?:32|64)\\s+(\\d+)\\s+to\\s+ptr\\),\\s*i(?:32|64)\\s+%([^,\\s]+)").matcher(rest);
            if (m.find()) {
                int addr = Integer.parseInt(m.group(1)); String idx = m.group(2).replaceAll(",$","");
                loadToWA("%" + idx, "i32", argOffsets);
                emit("sla 1, xwa");
                if (!xhlOnly.contains(dst)) {
                    emit("add xwa, " + fmtAddr(addr));
                    waSlotName = null;
                    String cn = canonicalRegName(dst);
                    if (cn.equals(bcSlotName)) { emit("ld xbc, xwa"); bcSlotBits = 32; bcLive = dst; }
                    else if (cn.equals(deSlotName)) { emit("ld xde, xwa"); deSlotBits = 32; deLive = dst; }
                    else if (cn.equals(ixSlotName)) { emit("ld xix, xwa"); ixSlotBits = 32; ixLive = dst; }
                    else if (cn.equals(iySlotName)) { emit("ld xiy, xwa"); iySlotBits = 32; iyLive = dst; }
                    else if (cn.equals(izSlotName)) { emit("ld xiz, xwa"); izSlotBits = 32; izLive = dst; }
                    else { emit("ld xhl, xwa"); gepStoreXHL(dst); }
                    return;
                }
                emit("ld xhl, " + fmtAddr(addr));
                finishGepIndexed(dst, "%" + idx, 2);
                return;
            }

            // i8, ptr inttoptr(addr), i64 %idx  (MMIO i8 array, variable index)
            m = Pattern.compile("i8,\\s*ptr\\s+inttoptr\\s*\\(i(?:32|64)\\s+(\\d+)\\s+to\\s+ptr\\),\\s*i(?:32|64)\\s+%([^,\\s]+)").matcher(rest);
            if (m.find()) {
                int addr = Integer.parseInt(m.group(1)); String idx = m.group(2).replaceAll(",$","");
                loadToWA("%" + idx, "i32", argOffsets);
                emit("ld xhl, " + fmtAddr(addr));
                finishGepIndexed(dst, "%" + idx, 1);
                return;
            }

            // <ty>, ptr inttoptr(addr), i64 N  (MMIO array, constant index) â€" any elem size
            m = Pattern.compile("(i8|i16|i32|ptr),\\s*ptr\\s+inttoptr\\s*\\(i(?:32|64)\\s+(\\d+)\\s+to\\s+ptr\\),\\s*i(?:32|64)\\s+(-?\\d+)").matcher(rest);
            if (m.find()) {
                int esz  = irTypeBytes(m.group(1));
                int addr = Integer.parseInt(m.group(2));
                long n   = Long.parseLong(m.group(3));
                emit("ld xhl, " + fmtAddr((int)(addr + n * esz)));
                gepStoreXHL(dst);
                return;
            }

            // i8, ptr @sym, <ity> %idx  (global byte array, single index)
            // clang canonicalizes `[N x i8], ptr @sym, i32 0, i32 %idx` to this
            // single-index byte GEP off the global symbol directly. The index type
            // is i32 on a 32-bit target (arm-none-eabi datalayout) or i64 on a
            // 64-bit host layout, so accept either.
            m = Pattern.compile("^i8,\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+%([^,\\s]+)").matcher(rest);
            if (m.find()) {
                String sym = m.group(1).replaceAll(",$",""), idx = m.group(2).replaceAll(",$","");
                long bound = valueBounds == null ? 0x1_0000L : Translator.operandBound("%" + idx, valueBounds, 0x1_0000L);
                if (xhlOnly.contains(dst) && bound < 0x1_0000L && bound <= 0x7FFFL) loadLow16ToWA("%" + idx, argOffsets);
                else loadToWA("%" + idx, "i32", argOffsets);
                emit("lda xhl, _" + sym);
                finishGepIndexed(dst, "%" + idx, 1);
                return;
            }

            // i8, ptr @sym, <ity> N  (global byte array, constant index)
            m = Pattern.compile("^i8,\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+(-?\\d+)").matcher(rest);
            if (m.find()) {
                String sym = m.group(1).replaceAll(",$",""); int off = Integer.parseInt(m.group(2));
                emit("lda xhl, _" + sym);
                if (off != 0) emitPointerOffset(off);
                gepStoreXHL(dst);
                return;
            }

            // i16, ptr @sym, <ity> %idx  (global word array, single variable index)
            m = Pattern.compile("^i16,\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+%([^,\\s]+)").matcher(rest);
            if (m.find()) {
                String sym = m.group(1).replaceAll(",$",""), idx = m.group(2).replaceAll(",$","");
                long bound = valueBounds == null ? 0x1_0000L : Translator.operandBound("%" + idx, valueBounds, 0x1_0000L);
                boolean fitsWA = xhlOnly.contains(dst) && bound < 0x1_0000L && bound * 2 <= 0x7FFFL;
                if (fitsWA) {
                    loadLow16ToWA("%" + idx, argOffsets);
                    emit("sla 1, wa");
                    waSlotName = null;
                } else {
                    loadToWA("%" + idx, "i32", argOffsets);
                    emit("sla 1, xwa");   // *2
                }
                emit("lda xhl, _" + sym);
                finishGepIndexed(dst, "%" + idx, 2);
                return;
            }

            // i16, ptr @sym, <ity> N  (global word array, constant index)
            m = Pattern.compile("^i16,\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+(-?\\d+)").matcher(rest);
            if (m.find()) {
                String sym = m.group(1).replaceAll(",$",""); int n = Integer.parseInt(m.group(2));
                emit("lda xhl, _" + sym);
                if (n != 0) emitPointerOffset((n * 2));
                gepStoreXHL(dst);
                return;
            }

            // ptr, ptr @sym, <ity> %idx  (global array of pointers, 4-byte elems, variable index)
            m = Pattern.compile("ptr,\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+%([^,\\s]+)").matcher(rest);
            if (m.find()) {
                String sym = m.group(1).replaceAll(",$",""), idx = m.group(2).replaceAll(",$","");
                long bound = valueBounds == null ? 0x1_0000L : Translator.operandBound("%" + idx, valueBounds, 0x1_0000L);
                if (xhlOnly.contains(dst) && bound < 0x1_0000L && bound * 4 <= 0x7FFFL) {
                    loadLow16ToWA("%" + idx, argOffsets);
                    emit("sla 2, wa");
                    waSlotName = null;
                } else {
                    loadToWA("%" + idx, "i32", argOffsets);
                    emit("sla 2, xwa");   // *4
                }
                emit("lda xhl, _" + sym);
                finishGepIndexed(dst, "%" + idx, 4);
                return;
            }

            // ptr, ptr @sym, <ity> N  (global array of pointers, constant index)
            m = Pattern.compile("^ptr,\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+(-?\\d+)\\s*$").matcher(rest);
            if (m.matches()) {
                String sym = m.group(1).replaceAll(",$",""); int n = Integer.parseInt(m.group(2));
                emit("lda xhl, _" + sym);
                if (n != 0) emitPointerOffset((n * 4));
                gepStoreXHL(dst);
                return;
            }
            m = Pattern.compile("^%struct\\.(\\w+),\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+%([^,\\s]+)\\s*$").matcher(rest);
            if (m.matches()) {
                String sname = m.group(1), sym = m.group(2).replaceAll(",$",""), idx = m.group(3).replaceAll(",$","");
                int esz = structSize(sname);
                loadToWA("%" + idx, "i32", argOffsets);
                emitMulImm(esz, false);
                emit("lda xhl, _" + sym);
                finishGepIndexed(dst, "%" + idx, esz);
                return;
            }
            m = Pattern.compile("^%struct\\.(\\w+),\\s*ptr\\s+@(\\S+),\\s*i(?:32|64)\\s+(-?\\d+)\\s*$").matcher(rest);
            if (m.matches()) {
                String sname = m.group(1), sym = m.group(2).replaceAll(",$",""); int n = Integer.parseInt(m.group(3));
                int esz = structSize(sname);
                emit("lda xhl, _" + sym);
                if (n != 0) emitPointerOffset((n * esz));
                gepStoreXHL(dst);
                return;
            }

            // i8, ptr %base, <ity> %idx
            m = Pattern.compile("i8,\\s*ptr\\s+%([^,\\s]+),\\s*i(?:32|64)\\s+%([^,\\s]+)").matcher(rest);
            if (m.find()) {
                String base = m.group(1).replaceAll(",$",""), idx = m.group(2).replaceAll(",$","");
                loadToXHL("%" + base, "ptr", argOffsets);
                // loadToWA never touches XHL, so XHL still holds the base pointer.
                long bound = valueBounds == null ? 0x1_0000L : Translator.operandBound("%" + idx, valueBounds, 0x1_0000L);
                if (xhlOnly.contains(dst) && bound < 0x1_0000L && bound <= 0x7FFFL) loadLow16ToWA("%" + idx, argOffsets);
                else loadToWA("%" + idx, "i32", argOffsets);
                finishGepIndexed(dst, "%" + idx, 1);
                return;
            }

            // i8, ptr %base, i32 N  (constant offset)
            m = Pattern.compile("i8,\\s*ptr\\s+%([^,\\s]+),\\s*i(?:32|64)\\s+(-?\\d+)").matcher(rest);
            if (m.find()) {
                String base = m.group(1).replaceAll(",$",""); int off = Integer.parseInt(m.group(2));
                loadToXHL("%" + base, "ptr", argOffsets);
                if (off != 0) emitPointerOffset(off);
                gepStoreXHL(dst);
                return;
            }

            // i16, ptr %base, i64 %idx
            m = Pattern.compile("i16,\\s*ptr\\s+%([^,\\s]+),\\s*i(?:32|64)\\s+%([^,\\s]+)").matcher(rest);
            if (m.find()) {
                String base = m.group(1).replaceAll(",$",""), idx = m.group(2).replaceAll(",$","");
                loadToXHL("%" + base, "ptr", argOffsets);
                // loadToWA never touches XHL, so XHL still holds the base pointer.
                loadToWA("%" + idx, "i32", argOffsets);
                emit("sla 1, xwa");
                finishGepIndexed(dst, "%" + idx, 2);
                return;
            }

            // i16, ptr %base, i32/i64 N  (constant index)
            m = Pattern.compile("i16,\\s*ptr\\s+%([^,\\s]+),\\s*i(?:32|64)\\s+(-?\\d+)").matcher(rest);
            if (m.find()) {
                String base = m.group(1).replaceAll(",$",""); int n = Integer.parseInt(m.group(2));
                loadToXHL("%" + base, "ptr", argOffsets);
                int byteOff = n * 2;
                if (byteOff != 0) emitPointerOffset(byteOff);
                gepStoreXHL(dst);
                return;
            }

            m = Pattern.compile("^%struct\\.(\\w+),\\s*ptr\\s+%([^,\\s]+),\\s*i(?:32|64)\\s+%([^,\\s]+)\\s*$").matcher(rest);
            if (m.matches()) {
                String sname = m.group(1), base = m.group(2).replaceAll(",$",""), idx = m.group(3).replaceAll(",$","");
                int esz = structSize(sname);
                loadToXHL("%" + base, "ptr", argOffsets);
                loadToWA("%" + idx, "i32", argOffsets);
                emitMulImm(esz);
                finishGepIndexed(dst, "%" + idx, esz);
                return;
            }
            m = Pattern.compile("^%struct\\.(\\w+),\\s*ptr\\s+%([^,\\s]+),\\s*i32\\s+0,\\s*i32\\s+(\\d+)\\s*$").matcher(rest);
            if (m.matches()) {
                String sname = m.group(1), base = m.group(2).replaceAll(",$",""); int fIdx = Integer.parseInt(m.group(3));
                int fOff = structFieldOffset(sname, fIdx);
                loadToXHL("%" + base, "ptr", argOffsets);
                if (fOff != 0) emitPointerOffset(fOff);
                gepStoreXHL(dst);
                return;
            }
            m = Pattern.compile("^ptr,\\s*ptr\\s+%([^,\\s]+),\\s*i(?:32|64)\\s+%([^,\\s]+)\\s*$").matcher(rest);
            if (m.matches()) {
                String base = m.group(1).replaceAll(",$",""), idx = m.group(2).replaceAll(",$","");
                loadToXHL("%" + base, "ptr", argOffsets);
                loadToWA("%" + idx, "i32", argOffsets);
                emit("sla 2, xwa");
                finishGepIndexed(dst, "%" + idx, 4);
                return;
            }
            m = Pattern.compile(
                "^(i8|i16|i32|ptr|%(?:struct|union)\\.[\\w.]+),\\s*ptr\\s+(getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*\\(.*\\)),\\s*i(?:32|64)\\s+(-?\\d+|%[^,\\s]+)\\s*$")
                .matcher(rest);
            if (m.matches()) {
                String elemTy = m.group(1);
                String innerGep = m.group(2).trim();
                String idx = m.group(3).replaceAll(",$","");
                ConstGep inner = parseConstExprGep(innerGep);
                if (inner != null) {
                    int esz = irTypeBytes(elemTy, structLayouts);
                    if (idx.startsWith("%")) {
                        loadToWA(idx, "i32", argOffsets);
                        if (esz != 1) emitMulImm(esz, false);
                        emit("lda xhl, _" + inner.symbol());
                        if (inner.offset() != 0) emitPointerOffset(inner.offset());
                        emit("add xhl, xwa");
                        gepStoreXHL(dst);
                    } else {
                        long total = inner.offset() + Long.parseLong(idx) * esz;
                        emit("lda xhl, _" + inner.symbol());
                        if (total != 0) emitPointerOffset(total);
                        gepStoreXHL(dst);
                    }
                    return;
                }
            }
            if (emitAggregateGep(dst, rest, argOffsets)) return;
            emitComment("gep unhandled: " + rest.substring(0, Math.min(rest.length(), 80)));
        }

        boolean emitAggregateGep(String dst, String rest, Map<String, int[]> argOffsets) {
            List<String> operands = splitCommaDepth(rest.trim());
            if (operands.size() < 3) return false;
            String aggType = operands.get(0).trim();
            if (!aggType.startsWith("[") && !aggType.startsWith("%struct.")
                    && !aggType.startsWith("%union.") && !aggType.startsWith("{")) return false;
            String baseOp = operands.get(1).trim();
            if (!baseOp.startsWith("ptr")) return false;
            String base = baseOp.substring(3).trim();
            long baseOffset = 0;
            if (base.startsWith("getelementptr")) {
                ConstGep cg = parseConstExprGep(base);
                if (cg == null) return false;
                base = "@" + cg.symbol();
                baseOffset = cg.offset();
            } else if (!base.matches("@[\\w.$]+|%[^,\\s]+")) {
                return false;
            }
            List<String> idxVals = new ArrayList<>(operands.size() - 2);
            Pattern pIdx = Pattern.compile("i(?:8|16|32|64)\\s+(-?\\d+|%[\\w.$]+)");
            for (int k = 2; k < operands.size(); k++) {
                Matcher mi = pIdx.matcher(operands.get(k).trim());
                if (!mi.matches()) return false;
                idxVals.add(mi.group(1));
            }
            long constOff = baseOffset;
            List<String> varIdxs = new ArrayList<>();
            List<Long> varStrides = new ArrayList<>();
            long stride0 = irTypeBytes(aggType, structLayouts);
            if (idxVals.get(0).startsWith("%")) {
                varIdxs.add(idxVals.get(0));
                varStrides.add(stride0);
            } else {
                constOff += Long.parseLong(idxVals.get(0)) * stride0;
            }
            String curType = aggType;
            for (int j = 1; j < idxVals.size(); j++) {
                String v = idxVals.get(j);
                if (curType == null) return false;
                if (curType.startsWith("[")) {
                    String[] hdr = parseArrayHeader(curType + " zeroinitializer");
                    if (hdr == null) return false;
                    String elemTy = hdr[1].trim();
                    long stride = irTypeBytes(elemTy, structLayouts);
                    if (v.startsWith("%")) {
                        varIdxs.add(v);
                        varStrides.add(stride);
                    } else {
                        constOff += Long.parseLong(v) * stride;
                    }
                    curType = elemTy;
                } else if (curType.startsWith("%struct.") || curType.startsWith("%union.") || curType.startsWith("{")) {
                    if (v.startsWith("%")) return false;
                    int fIdx = (int) Long.parseLong(v);
                    StructLayout sl = curType.startsWith("{") && curType.endsWith("}")
                        ? computeStructLayout(curType.substring(1, curType.length() - 1), structLayouts)
                        : lookupNamedType(structLayouts, curType);
                    if (sl == null || fIdx < 0 || fIdx >= sl.fieldOffsets().length) return false;
                    constOff += sl.fieldOffsets()[fIdx];
                    curType = fIdx < sl.fieldTypes().length ? sl.fieldTypes()[fIdx] : null;
                } else {
                    return false;
                }
            }
            if (varIdxs.size() == 1 && base.startsWith("@")) {
                long varStride = varStrides.get(0);
                String idxTok = varIdxs.get(0);
                long bound = valueBounds == null ? 0x1_0000L : Translator.operandBound(idxTok, valueBounds, 0x1_0000L);
                if (constOff == 0 && bound < 0x1_0000L && varStride > 0 && (varStride & (varStride - 1)) == 0
                        && bound * varStride <= 0x7FFFL) {
                    emit("lda xhl, _" + base.substring(1));
                    loadLow16ToWA(idxTok, argOffsets);
                    int sh = Long.numberOfTrailingZeros(varStride);
                    if (sh > 0) { emit("sla " + sh + ", wa"); waSlotName = null; }
                    if (xhlOnly.contains(dst)) {
                        xhlSlotName = dst;
                        xhlIndexPending = dst;
                    } else {
                        emit("lda xhl, (xhl+wa)");
                        gepStoreXHL(dst);
                    }
                    return true;
                }
                loadToWA(idxTok, "i32", argOffsets);
                if (varStride != 1) emitMulImm((int) varStride, false);
                emit("lda xhl, _" + base.substring(1));
                if (constOff != 0) {
                    emit("add xhl, xwa");
                    emitPointerOffset(constOff);
                    gepStoreXHL(dst);
                } else {
                    finishGepIndexed(dst, idxTok, varStride);
                }
                return true;
            }
            if (base.startsWith("@") && varIdxs.size() >= 2) {
                loadToWA(varIdxs.get(0), "i32", argOffsets);
                long firstStride = varStrides.get(0);
                if (firstStride != 1) emitMulImm((int) firstStride, false);
                emit("lda xhl, _" + base.substring(1));
                emit("add xhl, xwa");
                for (int j = 1; j < varIdxs.size(); j++) {
                    loadToWA(varIdxs.get(j), "i32", argOffsets);
                    long stride = varStrides.get(j);
                    if (stride != 1) emitMulImm((int) stride, true);
                    emit("add xhl, xwa");
                }
                if (constOff != 0) emitPointerOffset(constOff);
                gepStoreXHL(dst);
                return true;
            }
            if (base.startsWith("@")) emit("lda xhl, _" + base.substring(1));
            else                      loadToXHL(base, "ptr", argOffsets);
            if (varIdxs.isEmpty()) {
                if (constOff != 0) emitPointerOffset(constOff);
                gepStoreXHL(dst);
                return true;
            }
            if (varIdxs.size() == 1) {
                long varStride = varStrides.get(0);
                String idxTok = varIdxs.get(0);
                long bound = valueBounds == null ? 0x1_0000L : Translator.operandBound(idxTok, valueBounds, 0x1_0000L);
                if (constOff == 0 && bound < 0x1_0000L && varStride > 0 && (varStride & (varStride - 1)) == 0
                        && bound * varStride <= 0x7FFFL) {
                    loadLow16ToWA(idxTok, argOffsets);
                    int sh = Long.numberOfTrailingZeros(varStride);
                    if (sh > 0) { emit("sla " + sh + ", wa"); waSlotName = null; }
                    if (xhlOnly.contains(dst)) {
                        xhlSlotName = dst;
                        xhlIndexPending = dst;
                    } else {
                        emit("lda xhl, (xhl+wa)");
                        gepStoreXHL(dst);
                    }
                    return true;
                }
                loadToWA(idxTok, "i32", argOffsets);
                if (varStride != 1) emitMulImm((int) varStride);
                if (constOff != 0) {
                    emit("add xhl, xwa");
                    emitPointerOffset(constOff);
                    gepStoreXHL(dst);
                } else {
                    finishGepIndexed(dst, idxTok, varStride);
                }
                return true;
            }
            for (int j = 0; j < varIdxs.size(); j++) {
                loadToWA(varIdxs.get(j), "i32", argOffsets);
                long stride = varStrides.get(j);
                if (stride != 1) emitMulImm((int) stride);
                emit("add xhl, xwa");
            }
            if (constOff != 0) emitPointerOffset(constOff);
            gepStoreXHL(dst);
            return true;
        }

        int structSize(String sname) {
            StructLayout sl = lookupNamedType(structLayouts, sname);
            if (sl != null) return sl.size();
            return 16;
        }

        int structFieldOffset(String sname, int fIdx) {
            StructLayout sl = lookupNamedType(structLayouts, sname);
            if (sl != null) {
                return fIdx < sl.fieldOffsets().length ? sl.fieldOffsets()[fIdx] : sl.size();
            }
            return fIdx * 2;
        }

        int structTrailingFieldOffset(String sname, String trailing) {
            if (trailing == null || trailing.isBlank()) return 0;
            Matcher fm = Pattern.compile("i32\\s+(\\d+)").matcher(trailing);
            int off = 0;
            String curType = sname.startsWith("%") ? sname : "%struct." + sname;
            while (fm.find()) {
                int fIdx = Integer.parseInt(fm.group(1));
                StructLayout sl = lookupNamedType(structLayouts, curType);
                if (sl != null && fIdx >= 0 && fIdx < sl.fieldOffsets().length) {
                    off += sl.fieldOffsets()[fIdx];
                    curType = fIdx < sl.fieldTypes().length ? sl.fieldTypes()[fIdx] : null;
                } else if (curType != null && curType.startsWith("%struct.")) {
                    off += structFieldOffset(curType.substring(8), fIdx);
                    curType = null;
                } else {
                    break;
                }
            }
            return off;
        }

        record ConstGep(String symbol, long offset) {}

        ConstGep parseConstExprGep(String s) {
            s = s.trim();
            if (!s.startsWith("getelementptr")) return null;
            int open = s.indexOf('(');
            if (open < 0 || !s.endsWith(")")) return null;
            String head = s.substring(0, open).trim();
            if (!head.matches("getelementptr(?:\\s+(?:inbounds|nuw|nusw))*")) return null;
            int depth = 0;
            for (int i = open; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '(') depth++;
                else if (c == ')') {
                    if (--depth == 0 && i != s.length() - 1) return null;
                }
            }
            if (depth != 0) return null;
            String inner = s.substring(open + 1, s.length() - 1).trim();
            List<String> parts = splitCommaDepth(inner);
            if (parts.size() < 3) return null;
            String aggType = parts.get(0).trim();
            String basePart = parts.get(1).trim();
            if (!basePart.startsWith("ptr")) return null;
            String base = basePart.substring(3).trim();
            String symbol;
            long baseOff;
            if (base.startsWith("@")) {
                symbol = base.substring(1).trim();
                if (symbol.isEmpty() || symbol.contains(" ") || symbol.contains(",")) return null;
                baseOff = 0;
            } else if (base.startsWith("getelementptr")) {
                ConstGep innerGep = parseConstExprGep(base);
                if (innerGep == null) return null;
                symbol = innerGep.symbol();
                baseOff = innerGep.offset();
            } else {
                return null;
            }
            List<Long> idx = new ArrayList<>(parts.size() - 2);
            Pattern pConstIdx = Pattern.compile("i(?:8|16|32|64)\\s+(-?\\d+)");
            for (int k = 2; k < parts.size(); k++) {
                Matcher mi = pConstIdx.matcher(parts.get(k).trim());
                if (!mi.matches()) return null;
                idx.add(Long.parseLong(mi.group(1)));
            }
            long off = baseOff + idx.get(0) * irTypeBytes(aggType, structLayouts);
            String t = aggType;
            for (int j = 1; j < idx.size(); j++) {
                if (t == null) return null;
                if (t.startsWith("[")) {
                    String[] hdr = parseArrayHeader(t + " zeroinitializer");
                    if (hdr == null) return null;
                    String elemTy = hdr[1].trim();
                    off += idx.get(j) * irTypeBytes(elemTy, structLayouts);
                    t = elemTy;
                } else if (t.startsWith("%struct.") || t.startsWith("%union.") || t.startsWith("{")) {
                    int fIdx = (int) (long) idx.get(j);
                    StructLayout sl = t.startsWith("{") && t.endsWith("}")
                        ? computeStructLayout(t.substring(1, t.length() - 1), structLayouts)
                        : lookupNamedType(structLayouts, t);
                    if (sl != null && fIdx >= 0 && fIdx < sl.fieldOffsets().length) {
                        off += sl.fieldOffsets()[fIdx];
                        t = fIdx < sl.fieldTypes().length ? sl.fieldTypes()[fIdx] : null;
                    } else if (sl == null && t.startsWith("%struct.") && j + 1 == idx.size()) {
                        off += structFieldOffset(t.substring(8), fIdx);
                        t = null;
                    } else {
                        return null;
                    }
                } else {
                    return null;
                }
            }
            return new ConstGep(symbol, off);
        }

        OptionalLong constExprGepOffset(String s) {
            ConstGep g = parseConstExprGep(s);
            return g == null ? OptionalLong.empty() : OptionalLong.of(g.offset());
        }

        String constExprGepSymbol(String s) {
            ConstGep g = parseConstExprGep(s);
            if (g != null) return g.symbol();
            Matcher m = Pattern.compile("ptr\\s+@(\\S+?)[,\\s)]").matcher(s);
            return m.find() ? m.group(1) : "";
        }

        // Emit multiplication of XWA by immediate.
        // Strategy:
        //   1 → nothing
        //   power-of-2 → sla chunks (â‰¤7 per instruction)
        //   n â‰¤ 255 → native `mul bc, e`: load n into BC, A (low byte) into E, BC = BC*E
        //   else → _C9H_mullu / _C9H_mul32 helper
        void emitMulImm(int n) {
            emitMulImm(n, true);
        }

        void emitMulImm(int n, boolean preserveXhl) {
            if (n == 1) return;
            if (n > 0 && (n & (n - 1)) == 0) {
                int shift = Long.numberOfTrailingZeros(n);
                while (shift > 0) {
                    int chunk = Math.min(shift, 16);
                    emit("sla " + chunk + ", xwa");
                    shift -= chunk;
                }
            } else if (isShiftAddReducible(n)) {
                int s = reduceShift(n);
                boolean add = (n == (1 << s) + 1);
                if (preserveXhl) emit("push xhl");
                emit("ld xhl, xwa");
                emit("sla " + s + ", xwa");
                emit((add ? "add" : "sub") + " xwa, xhl");
                if (preserveXhl) emit("pop xhl");
                else { xhlSlotName = null; xhlIndexPending = null; }
            } else if (twoShiftReduce(n) != null) {
                int[] r = twoShiftReduce(n);
                int b = r[1], gap = r[2] - r[1];
                if (preserveXhl) emit("push xhl");
                if (b > 0) emit("sla " + b + ", xwa");
                emit("ld xhl, xwa");
                emit("sla " + gap + ", xwa");
                emit((r[0] > 0 ? "add" : "sub") + " xwa, xhl");
                if (preserveXhl) emit("pop xhl");
                else { xhlSlotName = null; xhlIndexPending = null; }
            } else if (n > 0 && n <= 255) {
                emit("push xde");
                emit("ld e, a");
                emit("push xbc");
                emit("ld bc, " + n);
                emit("mul bc, e");
                emit("extz xbc");
                emit("ld xwa, xbc");
                emit("pop xbc");
                emit("pop xde");
            } else {
                if (preserveXhl) emit("push xhl");
                emit("ld xhl, " + n);
                emit("push xwa");
                emit("push xhl");
                emit("call _C9H_mul32");
                emit("add xsp, 8");
                emit("ld xwa, xhl");
                if (preserveXhl) emit("pop xhl");
                else { xhlSlotName = null; xhlIndexPending = null; }
            }
            waSlotName = null;
        }

        // -----------------------------------------------------------------------
        // Binary operations

        // -----------------------------------------------------------------------
        // True when a 32-bit `mul lhs, rhs` can be lowered to the hardware 16x16->32
        // `mul` (which yields the EXACT 32-bit product in XWA when both operands fit
        // 16 bits) instead of the _C9H_mul32 software shift-add helper. Sound because
        // computeBounds over-approximates: a returned bound <= 0xFFFF is a proof the
        // value's high 16 bits are zero, so loading it at 32-bit width leaves the low
        // 16 in WA/HL and `mul xwa,hl` reads exactly those. Constants <= 0xFFFF qualify
        // directly. Any operand whose bound is unknown (WIDE) fails the check, so we
        // fall back to the software helper and never lose correctness.
        boolean mul32OperandsFit16(String lhs, String rhs) {
            if (valueBounds == null) return false;
            final long WIDE = 0x1_0000L;
            return Translator.operandBound(lhs, valueBounds, WIDE) <= 0xFFFFL
                && Translator.operandBound(rhs, valueBounds, WIDE) <= 0xFFFFL;
        }

        // True when the DIVISOR of a signed 32-bit divide/rem is provably in [-32768,32767],
        // so the TLCS-900 hardware DIVS (32/16 -> 16-bit quotient + 16-bit remainder) reads
        // the exact divisor. The DIVIDEND is unrestricted (it is the full 32-bit RR); a
        // 16-bit-quotient overflow is caught at runtime by the V flag and routed to the
        // software helper. v1: for an immediate divisor accept only the positive signed
        // range — a negative i32 immediate arrives here already zero-extended (the caller
        // masks it), so its numeric value exceeds 0x7FFF and it correctly falls to the
        // helper. For a value operand, an unsigned bound <= 0x7FFF proves a positive i16,
        // and operandFitsSigned16 covers sext-derived (possibly negative) i16 values.
        boolean divisorFitsSigned16(String divisor, boolean rhsImm, long rhsVal) {
            if (rhsImm) return rhsVal >= 0 && rhsVal <= 0x7FFFL;
            final long WIDE = 0x1_0000L;
            return (valueBounds != null
                        && Translator.operandBound(divisor, valueBounds, WIDE) <= 0x7FFFL)
                || operandFitsSigned16(divisor);
        }

        boolean divisorFitsUnsigned16(String divisor, boolean rhsImm, long rhsVal) {
            if (rhsImm) return rhsVal >= 0 && rhsVal <= 0xFFFFL;
            return unsignedDivisorBound(divisor, new HashSet<>()) <= 0xFFFFL;
        }

        // Deliberately separate from truncation-oriented bounds: a divisor may
        // never be truncated merely because its producers originated in C u16.
        // Cycles and unsupported arithmetic are unknown, not optimistic seeds.
        long unsignedDivisorBound(String operand, Set<String> visiting) {
            final long wide = 0x1_0000L;
            OptionalLong immediate = parseImmediate(operand);
            if (immediate.isPresent()) {
                long n = immediate.getAsLong();
                return n >= 0 && n < wide ? n : wide;
            }
            if (!operand.startsWith("%") || !visiting.add(operand)) return wide;
            try {
                String definition = null;
                for (String line : func.body()) {
                    Matcher def = Pattern.compile("^\\s*" + Pattern.quote(operand) + "\\s*=\\s*(.*)$").matcher(line);
                    if (def.matches()) { definition = def.group(1).strip(); break; }
                }
                if (definition == null) return wide;
                int bits = irDefBits(operand + " = " + definition);
                if (bits > 0 && bits <= 16) return (1L << bits) - 1;
                Matcher extend = Pattern.compile("zext(?:\\s+nneg)?\\s+i(\\d+)\\s+\\S+\\s+to i32").matcher(definition);
                if (extend.matches()) {
                    int from = Integer.parseInt(extend.group(1));
                    return from <= 16 ? (1L << from) - 1 : wide;
                }
                Matcher phi = Pattern.compile("phi i32 (.*)").matcher(definition);
                if (phi.matches()) {
                    Matcher incoming = Pattern.compile("\\[\\s*(%[\\w.$]+|-?\\d+),\\s*%[\\w.$]+\\s*\\]").matcher(phi.group(1));
                    long bound = 0; int count = 0;
                    while (incoming.find()) {
                        bound = Math.max(bound, unsignedDivisorBound(incoming.group(1), visiting)); count++;
                    }
                    String rest = phi.group(1).replaceAll("\\[\\s*(%[\\w.$]+|-?\\d+),\\s*%[\\w.$]+\\s*\\]", "").replace(",", "").strip();
                    return count > 0 && rest.isEmpty() ? bound : wide;
                }
                Matcher add = Pattern.compile("add(?:\\s+(?:nuw|nsw))* i32 (\\S+), (\\S+)").matcher(definition);
                if (add.matches()) return Math.min(wide, unsignedDivisorBound(add.group(1), visiting)
                    + unsignedDivisorBound(add.group(2), visiting));
                return wide;
            } finally { visiting.remove(operand); }
        }

        // True when both operands of a 32-bit `mul` are u16TruncSafeValues (see field
        // doc): each represents a 16-bit C quantity clang widened to i32, so truncating
        // to the low 16 bits before the hardware `mul` matches CC900 bit-for-bit, even
        // in the (unreachable for these programs) case where the untruncated i32 sum
        // would exceed 0xFFFF.
        boolean mul32OperandsAreU16TruncSafe(String lhs, String rhs) {
            return u16TruncSafeOperand(lhs) && u16TruncSafeOperand(rhs);
        }

        boolean u16TruncSafeOperand(String operand) {
            if (u16TruncSafeValues == null) return false;
            OptionalLong immediate = parseImmediate(operand);
            if (immediate.isPresent()) {
                long value = immediate.getAsLong();
                return value >= 0 && value <= 0xFFFFL;
            }

            if (!operand.startsWith("%")) return false;
            return u16TruncSafeValues.contains(operand.substring(1).replaceAll(",$", ""));
        }

        // Computes u16TruncSafeValues (see field doc) with a two-pass forward scan over
        // the function body, mirroring computeBounds: pass 1 seeds direct zext-from-<=16-
        // bit results and loop-induction phis (via Translator.seedInductionBounds); pass
        // 2 lets values derived from those (through add/sub/and/or/xor/mul/shl) settle.
        Set<String> computeU16TruncSafe() {
            Set<String> safe = new LinkedHashSet<>();
            Pattern pDef    = Pattern.compile("^\\s*%([\\w.]+)\\s*=\\s*(.*)$");
            Pattern pZext16 = Pattern.compile("^zext\\s+i\\d+\\s+\\S+\\s+to\\s+i32$");
            Pattern pOp     = Pattern.compile(
                "^(?:add|sub|and|or|xor|mul)\\s+(?:(?:nsw|nuw|exact|disjoint)\\s+)*i32\\s+(\\S+?),\\s*(\\S+)$");
            Pattern pShl    = Pattern.compile("^shl\\s+(?:(?:nsw|nuw)\\s+)*i32\\s+(\\S+?),\\s*(\\S+)$");
            // Loop counters are always tiny (bounded by the trip count), so they are
            // safe ingredients even though they are not zext-derived.
            Set<String> inductionVars = Translator.seedInductionBounds(func.body(), pDef, 0x1_0000L).keySet();
            for (int pass = 0; pass < 2; pass++) {
                for (String line : func.body()) {
                    Matcher md = pDef.matcher(line);
                    if (!md.matches()) continue;
                    String dst = md.group(1);
                    if (safe.contains(dst)) continue;
                    String rhs = md.group(2).trim().replaceAll(",?\\s*align\\s+\\d+\\s*$", "").trim();
                    if (inductionVars.contains(dst) || pZext16.matcher(rhs).matches()) {
                        safe.add(dst);
                        continue;
                    }

                    Matcher mo = pOp.matcher(rhs);
                    Matcher ms = pShl.matcher(rhs);
                    if (mo.matches()) {
                        if (isU16TruncSafeIngredient(mo.group(1), safe, inductionVars)
                            && isU16TruncSafeIngredient(mo.group(2), safe, inductionVars)) {
                            safe.add(dst);
                        }

                    } else if (ms.matches()) {
                        OptionalLong shiftAmt = parseImmediate(ms.group(2));
                        if (shiftAmt.isPresent() && shiftAmt.getAsLong() >= 0 && shiftAmt.getAsLong() < 32
                            && isU16TruncSafeIngredient(ms.group(1), safe, inductionVars)) {
                            safe.add(dst);
                        }
                    }
                }
            }

            return safe;
        }

        boolean isU16TruncSafeIngredient(String operand, Set<String> safe, Set<String> inductionVars) {
            OptionalLong imm = parseImmediate(operand);
            if (imm.isPresent()) {
                long v = imm.getAsLong();
                return v >= 0 && v <= 0xFFFFL;
            }

            if (!operand.startsWith("%")) return false;
            String name = operand.substring(1).replaceAll(",$", "");
            return safe.contains(name) || inductionVars.contains(name);
        }

        boolean operandFitsSigned16(String operand) {
            OptionalLong immediate = parseImmediate(operand);
            if (immediate.isPresent()) {
                long value = immediate.getAsLong();
                return value >= Short.MIN_VALUE && value <= Short.MAX_VALUE;
            }

            if (!operand.startsWith("%")) return false;
            String name = operand.substring(1).replaceAll(",$", "");
            if (signed16Values.contains(name)) return true;
            // Any value proven to lie in [0, 0x7FFF] (e.g. a zext from i8/i15) is also a
            // valid signed 16-bit multiplicand: the signed 16x16->32 product is exact.
            final long WIDE = 0x1_0000L;
            return valueBounds != null && Translator.operandBound(operand, valueBounds, WIDE) <= 0x7FFFL;
        }

        boolean mul32OperandsFitSigned16(String lhs, String rhs) {
            return operandFitsSigned16(lhs) && operandFitsSigned16(rhs);
        }

        Set<String> computeSigned16Values() {
            Set<String> result = new LinkedHashSet<>();
            Pattern sext = Pattern.compile("^\\s*%([\\w.]+)\\s*=\\s*sext\\s+i(?:8|16)\\s+.+\\s+to\\s+i32\\s*$");
            for (String line : func.body()) {
                Matcher matcher = sext.matcher(line);
                if (matcher.matches()) result.add(matcher.group(1));
            }

            return result;
        }

        // True when a 32-bit mul may be lowered to the hardware 16x16->32 operation.
        // Address use alone is not sufficient: arrays can exceed 64 KiB, so both operands
        // must be proven to fit 16 bits to preserve the exact 32-bit byte offset. Falls
        // back to mul32OperandsAreU16TruncSafe (see field doc on u16TruncSafeValues) for
        // operands whose numeric bound cannot be proven <= 0xFFFF only because they add
        // a small loop counter to an unbounded-looking (but genuinely 16-bit) global.
        boolean mul32CanUseHardware(String dst, String lhs, String rhs) {
            return mul32OperandsFit16(lhs, rhs) || mul32OperandsAreU16TruncSafe(lhs, rhs);
        }

        // Find every i32 SSA value whose sole uses are getelementptr index operands.
        // A GEP is written `getelementptr [inbounds] <ty>, ptr <base>, i32 <idx>...`; the
        // base pointer is a `ptr` operand and the index/indices are the trailing operands.
        // A value qualifies only if EVERY textual use of it appears strictly as a GEP
        // index (never as the base ptr, never in any non-GEP instruction). Conservative:
        // any unrecognized use disqualifies it.
        Set<String> computeAddrOnlyMulResults() {
            Pattern pDef  = Pattern.compile("^\\s*%([\\w.]+)\\s*=\\s*(.*)$");
            Pattern pMul  = Pattern.compile("^mul\\s+(?:(?:nsw|nuw)\\s+)*i32\\s+\\S+.*$");
            Pattern pName = Pattern.compile("%([\\w.]+)");
            Pattern pGep  = Pattern.compile("getelementptr\\b(.*)$");
            // Candidate mul results (i32).
            Set<String> muls = new LinkedHashSet<>();
            for (String line : func.body()) {
                Matcher md = pDef.matcher(line);
                if (md.matches() && pMul.matcher(md.group(2).trim()).matches()) muls.add(md.group(1));
            }

            if (muls.isEmpty()) return Set.of();
            // For each candidate, scan all uses. Disqualify on any non-GEP-index use.
            Set<String> disq = new HashSet<>();
            for (String line : func.body()) {
                Matcher md = pDef.matcher(line);
                String rhs = md.matches() ? md.group(2).trim() : line.trim();
                Matcher mg = pGep.matcher(rhs);
                if (mg.find()) {
                    // GEP: the base pointer token is the first `ptr <tok>` after the type;
                    // index operands are the rest. Disqualify a candidate used as the base.
                    // Tokens of the form `ptr %x` → %x is a base (disqualifies); every other
                    // %name in a GEP is an index (allowed).
                    String gep = mg.group(1);
                    Matcher pb = Pattern.compile("ptr\\s+%([\\w.]+)").matcher(gep);
                    Set<String> bases = new HashSet<>();
                    while (pb.find()) bases.add(pb.group(1));
                    for (String b : bases) if (muls.contains(b)) disq.add(b);
                    // (index uses are fine â€" do nothing)
                } else {
                    // Non-GEP line: any candidate appearing here (as operand or anywhere)
                    // is disqualified.
                    Matcher mu = pName.matcher(rhs);
                    while (mu.find()) if (muls.contains(mu.group(1))) disq.add(mu.group(1));
                }
            }

            Set<String> ok = new LinkedHashSet<>(muls);
            ok.removeAll(disq);
            return ok;
        }

        /** Byte register holding the low lane of a BC/DE home, as loadToWA reads it. */
        String byteHomeRegister(String word) {
            if ("bc".equals(word)) return bcSlotBits <= 8 ? "b" : "c";
            if ("de".equals(word)) return "e";
            return null;
        }

        String bank0AluRegister(String name, int bits) {
            if (name == null) return null;
            name = canonicalRegName(name);
            if (name.equals(bcSlotName) && bcSlotBits >= bits) return bits == 32 ? "xbc" : "bc";
            if (name.equals(deSlotName) && deSlotBits >= bits) return bits == 32 ? "xde" : "de";
            if (name.equals(ixSlotName) && ixSlotBits >= bits) return bits == 32 ? "xix" : "ix";
            if (name.equals(iySlotName) && iySlotBits >= bits) return bits == 32 ? "xiy" : "iy";
            if (name.equals(izSlotName) && izSlotBits >= bits) return bits == 32 ? "xiz" : "iz";
            return null;
        }

        String promotedAluRegister(String name, int bits) {
            if (name == null) return null;
            name = canonicalRegName(name);
            String b0 = bank0AluRegister(name, bits);
            if (b0 != null) return b0;
            int i = bankIndexOf(name);
            if (i >= 0 && bankValueBits(name, i) >= bits) return bits == 32 ? BANK_REG_X[i] : BANK_REG_R[i];
            return null;
        }

        String directStackOperand(String val, int bits, Map<String, int[]> argOffsets) {
            if (val == null || !val.startsWith("%")) return null;
            String n = val.substring(1).replaceAll(",$", "");
            if (regOnly.contains(n) || xhlOnly.contains(n) || deferredExt.containsKey(n) || allocaSlots.contains(n)
                    || allocaConstGepBase.containsKey(n)) return null;
            String cn = canonicalRegName(n);
            if (cn.equals(bcSlotName) || cn.equals(deSlotName) || cn.equals(ixSlotName)
                    || cn.equals(iySlotName) || cn.equals(izSlotName) || bankIndexOf(cn) >= 0) return null;
            int needBytes = bits == 32 ? 4 : 2;
            if (slots.containsKey(n) && slots.get(n)[1] >= needBytes) return "(xsp+" + slots.get(n)[0] + ")";
            if (argOffsets.containsKey(n) && argOffsets.get(n)[1] >= bits) return "(xsp+" + (frameSize + argOffsets.get(n)[0]) + ")";
            return null;
        }

        /** Single-instruction byte source for `ld a, <op>` that does not touch `w` or `xhl`. */
        String directByteLoadOperand(String val, Map<String, int[]> argOffsets) {
            if (val == null || !val.startsWith("%")) return null;
            String n = val.substring(1).replaceAll(",$", "");
            if (n.equals(waSlotName) || regOnly.contains(n) || xhlOnly.contains(n)
                    || deferredExt.containsKey(n) || allocaSlots.contains(n)
                    || activeAddressAliases.containsKey(n) || allocaConstGepBase.containsKey(n)) return null;
            String cn = canonicalRegName(n);
            int bi = bankIndexOf(cn);
            if (bi >= 0) return BANK_REG_B[bi];
            if (slots.containsKey(n)) return "(xsp+" + slots.get(n)[0] + ")";
            if (argOffsets.containsKey(n)) return "(xsp+" + (frameSize + argOffsets.get(n)[0]) + ")";
            return null;
        }

        void emitBinop(String dst, String op, String itype, String lhs, String rhs,
                       Map<String, int[]> argOffsets) {
            int bits = irTypeBits(itype);
            OptionalLong rhsN = parseImmediate(rhs);
            // If the RHS already has a permanent promoted register, use it directly
            // instead of shuttling LHS through HL and reloading RHS into WA. These are
            // ordinary register-register forms already used throughout the emitter.
            boolean isCommutativeAlu = op.equals("add") || op.equals("and") || op.equals("or") || op.equals("xor");
            // In-place update when dst and lhs share the same bank-0 register (e.g. phi-coalesced counter/coord).
            if ((bits == 16 || bits == 32) && (isCommutativeAlu || op.equals("sub")) && !regOnly.contains(dst)) {
                String dstReg = bank0AluRegister(dst, bits);
                String lhsName = lhs.startsWith("%") ? lhs.substring(1).replaceAll(",$", "") : null;
                String rhsName = rhs.startsWith("%") ? rhs.substring(1).replaceAll(",$", "") : null;
                boolean lhsMatches = dstReg != null && lhsName != null && dstReg.equals(bank0AluRegister(lhsName, bits));
                boolean rhsMatches = dstReg != null && isCommutativeAlu && rhsName != null && dstReg.equals(bank0AluRegister(rhsName, bits));
                if (lhsMatches || rhsMatches) {
                    String other = lhsMatches ? rhs : lhs;
                    String otherName = other.startsWith("%") ? other.substring(1).replaceAll(",$", "") : null;
                    String otherOp = null;
                    OptionalLong oImm = parseImmediate(other);
                    if (oImm.isPresent()) {
                        long v = oImm.getAsLong();
                        if (v < 0 && bits < 64) v &= ((1L << bits) - 1);
                        otherOp = fmtImm(v);
                    } else if (otherName != null) {
                        otherOp = promotedAluRegister(otherName, bits);
                        if (otherOp == null) otherOp = directStackOperand(other, bits, argOffsets);
                    }
                    if (otherOp != null) {
                        emit(op + " " + dstReg + ", " + otherOp);
                        if (waSlotName != null && canonicalRegName(waSlotName).equals(canonicalRegName(dst))) waSlotName = null;
                        if (xhlSlotName != null && canonicalRegName(xhlSlotName).equals(canonicalRegName(dst))) xhlSlotName = null;
                        return;
                    }
                }
            }
            if (bits >= 16 && bits <= 32 && rhsN.isEmpty() && rhs.startsWith("%")
                    && (isCommutativeAlu || op.equals("sub"))) {
                String rhsName = rhs.substring(1).replaceAll(",$", "");
                String rhsReg = promotedAluRegister(rhsName, bits);
                if (rhsReg != null) {
                    loadToWA(lhs, itype, argOffsets);
                    emit(op + " " + (bits == 32 ? "xwa" : "wa") + ", " + rhsReg);
                    storeWAtoSlot(dst, bits);
                    return;
                }
            }
            if (bits >= 16 && bits <= 32 && rhsN.isEmpty() && isCommutativeAlu && lhs.startsWith("%")) {
                String lhsName = lhs.substring(1).replaceAll(",$", "");
                String lhsReg = promotedAluRegister(lhsName, bits);
                if (lhsReg != null) {
                    loadToWA(rhs, itype, argOffsets);
                    emit(op + " " + (bits == 32 ? "xwa" : "wa") + ", " + lhsReg);
                    storeWAtoSlot(dst, bits);
                    return;
                }
            }

            // For a COMMUTATIVE op with a non-immediate RHS, if the
            // RHS value is already resident in WA (e.g. it was just produced by the
            // preceding instruction) but the LHS is not, swapping operands lets us copy
            // the resident RHS into HL with no reload, then load LHS into WA. Because the
            // op is commutative the result is identical, and we save one stack reload.
            // Guarded by the WA cache (waSlotName), which emit() invalidates soundly.
            boolean commutative = switch (op) { case "add","and","or","xor","mul" -> true; default -> false; };
            boolean rhsResident = regChain && rhsN.isEmpty() && commutative
                    && rhs.startsWith("%")
                    && waSlotName != null
                    && rhs.substring(1).replaceAll(",$","").equals(waSlotName)
                    // The resident value must be at least as wide as the op, so the
                    // `ld hl,wa` copy carries all the bits the op reads (no stale high byte).
                    && waSlotBits >= Math.min(bits, 32);
            if (rhsResident && bits <= 8 && !op.equals("mul")
                    && Boolean.parseBoolean(System.getProperty("ngpc.byteResidentAlu", "true"))) {
                String lhsName = lhs.startsWith("%") ? lhs.substring(1).replaceAll(",$", "") : null;
                String word = lhsName == null || regOnly.contains(lhsName) ? null : bank0AluRegister(lhsName, 8);
                String low = byteHomeRegister(word);
                if (low != null) {
                    emit(op + " a, " + low);
                } else {
                    emit("ld l, a");
                    waSlotName = null;
                    loadToWA(lhs, itype, argOffsets);
                    emit(op + " a, l");
                }
                waSlotName = null;
                storeWAtoSlot(dst, bits);
                return;
            }
            if (rhsResident) {
                // RHS already in WA → HL; then load LHS into WA; then commutative op.
                if (bits <= 16) emit("ld hl, wa");
                else            emit("ld xhl, xwa");
                waSlotName = null;
                loadToWA(lhs, itype, argOffsets);
                switch (op) {
                    case "add" -> { if (bits<=16) emit("add hl, wa"); else emit("add xhl, xwa"); }
                    case "and" -> { if (bits<=16) emit("and hl, wa"); else emit("and xhl, xwa"); }
                    case "or"  -> { if (bits<=16) emit("or hl, wa");  else emit("or xhl, xwa"); }
                    case "xor" -> { if (bits<=16) emit("xor hl, wa"); else emit("xor xhl, xwa"); }
                    case "mul" -> {
                        if (bits <= 16) {
                            emit("mul xwa, hl");
                            storeWAtoSlot(dst, Math.min(bits, 32));
                            return;
                        }

                        // 32-bit mul whose operands both fit 16 bits, or whose result is
                        // only an address index (low 16 bits are all that's observable):
                        // the hardware 16x16->32 `mul xwa,hl` computes it in one
                        // instruction (LHS in WA, RHS in HL). Avoids _C9H_mul32.
                        if (mul32CanUseHardware(dst, lhs, rhs)) {
                            emit("mul xwa, hl");
                            storeWAtoSlot(dst, Math.min(bits, 32));
                            return;
                        }

                        if (mul32OperandsFitSigned16(lhs, rhs)) {
                            emit("muls xwa, hl");
                            storeWAtoSlot(dst, Math.min(bits, 32));
                            return;
                        }

                        emit("push xwa");
                        emit("push xhl");
                        emit("call _C9H_mul32");
                        emit("add xsp, 8");
                        emit("ld xwa, xhl");
                        storeWAtoSlot(dst, Math.min(bits, 32));
                        return;
                    }

                    default -> {}
                }

                if (bits <= 16) emit("ld wa, hl");
                else            emit("ld xwa, xhl");
                storeWAtoSlot(dst, Math.min(bits, 32));
                return;
            }

            // Inline hardware variable shift (TLCS-900/H `sla/srl/sra a, r` shifts by A&0x0F, 0=16).
            if (rhsN.isEmpty() && (op.equals("shl") || op.equals("lshr") || op.equals("ashr"))
                    && bits <= 32 && !(op.equals("ashr") && bits < 16)) {
                boolean canDirect = parseImmediate(lhs).isPresent();
                if (!canDirect && lhs.startsWith("%")) {
                    String lv = lhs.substring(1).replaceAll(",$", "");
                    String lcn = canonicalRegName(lv);
                    boolean inHome = slots.containsKey(lv) || argOffsets.containsKey(lv)
                        || lcn.equals(bcSlotName) || lcn.equals(deSlotName)
                        || lcn.equals(ixSlotName) || lcn.equals(iySlotName) || lcn.equals(izSlotName)
                        || bankIndexOf(lcn) >= 0;
                    canDirect = inHome && !regOnly.contains(lv) && !xhlOnly.contains(lv)
                        && !deferredExt.containsKey(lv) && !deferredCallLoads.containsKey(lv)
                        && !activeAddressAliases.containsKey(lv);
                }
                if (canDirect) {
                    String mnem = op.equals("shl") ? "sla" : op.equals("ashr") ? "sra" : "srl";
                    loadToWA(rhs, itype, argOffsets);
                    loadToXHL(lhs, itype, argOffsets, bits > 16);
                    int lid = phiEdgeLabelCtr++;
                    String doneLbl = bbPrefix + "vsh_d_" + lid;
                    if (bits <= 16) {
                        emit("or a, a");
                        emit("jr Z, " + doneLbl);
                        emit(mnem + " a, hl");
                        out.add(doneLbl + ":");
                        emit("ld wa, hl");
                    } else {
                        boolean fits4 = valueBounds != null
                            && Translator.operandBound(rhs, valueBounds, 0x1_0000L) <= 15;
                        if (fits4) {
                            emit("or a, a");
                            emit("jr Z, " + doneLbl);
                            emit(mnem + " a, xhl");
                            out.add(doneLbl + ":");
                        } else {
                            String loLbl = bbPrefix + "vsh_lo_" + lid;
                            emit("bit 4, a");
                            emit("jr Z, " + loLbl);
                            emit(mnem + " 16, xhl");
                            out.add(loLbl + ":");
                            emit("and a, 0fh");
                            emit("jr Z, " + doneLbl);
                            emit(mnem + " a, xhl");
                            out.add(doneLbl + ":");
                        }
                        emit("ld xwa, xhl");
                    }
                    waSlotName = null;
                    xhlSlotName = null;
                    storeWAtoSlot(dst, Math.min(bits, 32));
                    return;
                }
            }

            loadToWA(lhs, itype, argOffsets);
            if (op.equals("ashr") && bits < 16) emitSignExtendToWord("wa", bits);
            if (rhsN.isPresent()) {
                long rv = rhsN.getAsLong();
                if (rv < 0 && bits < 64) rv = rv & ((1L << bits) - 1);
                switch (op) {
                    case "add"  -> { if (bits<=8) emit("add a, " + fmtImm(rv)); else if (bits<=16) emit("add wa, " + fmtImm(rv)); else emit("add xwa, " + fmtImm(rv)); }
                    case "sub"  -> { if (bits<=8) emit("sub a, " + fmtImm(rv)); else if (bits<=16) emit("sub wa, " + fmtImm(rv)); else emit("sub xwa, " + fmtImm(rv)); }
                    case "and"  -> { if (bits<=8) emit("and a, " + fmtImm(rv)); else if (bits<=16) emit("and wa, " + fmtImm(rv)); else emit("and xwa, " + fmtImm(rv)); }
                    case "or"   -> { if (bits<=8) emit("or a, "  + fmtImm(rv)); else if (bits<=16) emit("or wa, "  + fmtImm(rv)); else emit("or xwa, "  + fmtImm(rv)); }
                    case "xor"  -> { if (bits<=8) emit("xor a, " + fmtImm(rv)); else if (bits<=16) emit("xor wa, " + fmtImm(rv)); else emit("xor xwa, " + fmtImm(rv)); }
                    case "shl"  -> emitShift("sla", (int)rv, bits<=16?"wa":"xwa");
                    case "ashr" -> emitShift("sra", (int)rv, bits<=16?"wa":"xwa");
                    case "lshr" -> emitShift("srl", (int)rv, bits<=16?"wa":"xwa");
                    case "mul"  -> emitMulImmBinop(bits, rv, lhs);
                    case "sdiv","udiv" -> emitDiv(op, dst, itype, argOffsets, true, rv, rhs);
                    case "srem","urem" -> emitRem(op, dst, itype, argOffsets, true, rv, rhs);
                    default -> emitComment("binop: " + op);
                }

            } else {
                // For add/sub/and/or/xor: save LHS via reg-to-reg copy into XHL/HL,
                // then load RHS into XWA/WA, then operate â€" no tmp stack slot needed.
                // For shift/mul/div where RHS must go into XHL and LHS must be in XWA,
                // we still need a tmp spill for the LHS.
                boolean canUseLdHL = switch (op) {
                    case "add","sub","and","or","xor" -> true;
                    default -> false;
                };

                if (canUseLdHL) {
                    // Fast path: when RHS is a spill slot, operate directly on
                    // memory. LHS is already in XWA/WA (loaded above), so
                    // `op xwa,(xsp+N)` computes the result in place — eliminating
                    // the ld xhl,xwa / reload / ld xwa,xhl round-trip (4 instrs->1).
                    // add is commutative; sub is A-B with A already in XWA, so
                    // `sub xwa,(mem_B)` is correct. and/or/xor are commutative.
                    //
                    // Op coverage tracks what the sim's execMemOp decodes in the
                    // R,(mem) SOURCE direction:
                    //   add/adc/sub/sbc  — op2 0x80/0x90/0xA0/0xB0 (any width)
                    //   and/xor/or       — op2 0xC0/0xD0/0xE0, WORD/DWORD prefix
                    //                      only (asl: AF..C0 etc; byte prefix in
                    //                      that op2 range is bit-ops/JP — so gate
                    //                      and/or/xor to bits>=16).
                    boolean memAddSub = (op.equals("add") || op.equals("sub"));
                    boolean memLogic  = (op.equals("and") || op.equals("or") || op.equals("xor"))
                                        && bits >= 16;
                    String rhsMem = null;
                    if (bits == 32 && (memAddSub || memLogic)) {
                        rhsMem = dwordSlotMem(rhs, 0);          // (xsp+N) full dword
                        if (rhsMem == null) rhsMem = directStackOperand(rhs, 32, argOffsets);
                    } else if (bits == 16 && (memAddSub || memLogic)) {
                        rhsMem = wordSlotMem(rhs);              // (xsp+N) word slot
                        if (rhsMem == null) rhsMem = directStackOperand(rhs, 16, argOffsets);
                    }
                    if (rhsMem != null) {
                        emit(op + " " + (bits == 32 ? "xwa" : "wa") + ", " + rhsMem);
                        waSlotName = null;
                        storeWAtoSlot(dst, Math.min(bits, 32));
                        return;
                    }

                    if (bits <= 8 && Boolean.parseBoolean(System.getProperty("ngpc.byteResidentAlu", "true"))) {
                        String rhsName = rhs.startsWith("%") ? rhs.substring(1).replaceAll(",$", "") : null;
                        String word = rhsName == null || regOnly.contains(rhsName) ? null : bank0AluRegister(rhsName, 8);
                        String low = byteHomeRegister(word);
                        if (low == null && (memAddSub || op.equals("and") || op.equals("or") || op.equals("xor")))
                            low = directStackOperand(rhs, 8, argOffsets);
                        if (low != null) {
                            emit(op + " a, " + low);
                            waSlotName = null;
                            storeWAtoSlot(dst, bits);
                            return;
                        }
                        if (!op.equals("sub")) {
                            String directByte = directByteLoadOperand(rhs, argOffsets);
                            if (directByte != null) {
                                emit("ld w, a");
                                emit("ld a, " + directByte);
                                emit(op + " a, w");
                                waSlotName = null;
                                storeWAtoSlot(dst, bits);
                                return;
                            }
                            emit("ld l, a");
                            waSlotName = null;
                            loadToWA(rhs, itype, argOffsets);
                            emit(op + " a, l");
                            waSlotName = null;
                            storeWAtoSlot(dst, bits);
                            return;
                        }
                    }
                    // LHS is in XWA. Copy to XHL, then load RHS into XWA.
                    if (bits <= 16) emit("ld hl, wa");
                    else            emit("ld xhl, xwa");
                    // waSlotName is now stale (we're about to overwrite XWA with RHS)
                    waSlotName = null;
                    loadToWA(rhs, itype, argOffsets);
                    switch (op) {
                        case "add" -> { if (bits<=16) emit("add hl, wa");   else emit("add xhl, xwa"); }
                        case "sub" -> { if (bits<=16) emit("sub hl, wa");   else emit("sub xhl, xwa"); }
                        case "and" -> { if (bits<=16) emit("and hl, wa");   else emit("and xhl, xwa"); }
                        case "or"  -> { if (bits<=16) emit("or hl, wa");    else emit("or xhl, xwa"); }
                        case "xor" -> { if (bits<=16) emit("xor hl, wa");   else emit("xor xhl, xwa"); }
                        default -> {}
                    }

                    // Result is now in XHL/HL â€" move to XWA/WA for storeWAtoSlot.
                    if (bits <= 16) emit("ld wa, hl");
                    else            emit("ld xwa, xhl");
                } else {
                    // shift / mul / div: LHS is in XWA, load RHS into XHL.
                    // loadToXHL only emits ld xhl,... â€" it never touches XWA â€"
                    // so LHS is still in XWA after the call; no tmp spill needed.
                    loadToXHL(rhs, itype, argOffsets);
                    switch (op) {
                        case "shl"  -> {
                            if (bits <= 16) { emit("push wa"); emit("push hl"); emit("call _C9H_sll"); emit("add xsp, 4"); emit("ld wa, hl"); }
                            else            { emit("push xwa"); emit("push hl"); emit("call _C9H_sll32"); emit("add xsp, 6"); emit("ld xwa, xhl"); }
                        }

                        case "ashr" -> {
                            if (bits <= 16) { emit("push wa"); emit("push hl"); emit("call _C9H_sra"); emit("add xsp, 4"); emit("ld wa, hl"); }
                            else            { emit("push xwa"); emit("push hl"); emit("call _C9H_sra32"); emit("add xsp, 6"); emit("ld xwa, xhl"); }
                        }

                        case "lshr" -> {
                            if (bits <= 16) { emit("push wa"); emit("push hl"); emit("call _C9H_srl"); emit("add xsp, 4"); emit("ld wa, hl"); }
                            else            { emit("push xwa"); emit("push hl"); emit("call _C9H_srl32"); emit("add xsp, 6"); emit("ld xwa, xhl"); }
                        }

                        case "mul"  -> {
                            if (bits <= 16) {
                                // Native word-form multiply: XWA <- WA(16) x HL(16), a
                                // full 16x16->32 product (TLCS-900 spec p81). The low 16
                                // (WA) is exactly the 16-bit product for all inputs, so
                                // this is bit-identical to the old _C9H_mullu shift-add
                                // loop but a single instruction. LHS is in WA, RHS in HL.
                                emit("mul xwa, hl");
                            } else if (mul32CanUseHardware(dst, lhs, rhs)) {
                                // 32-bit mul, either operands proven to fit 16 bits or the
                                // result used only as an address index: the hardware `mul`
                                // gives the (low-16-correct) product in XWA. Avoids _C9H_mul32.
                                emit("mul xwa, hl");
                            } else if (mul32OperandsFitSigned16(lhs, rhs)) {
                                emit("muls xwa, hl");
                            } else {
                                emit("push xwa");   // LHS
                                emit("push xhl");   // RHS → (xsp+4)
                                emit("call _C9H_mul32");
                                emit("add xsp, 8");
                                emit("ld xwa, xhl");
                            }
                        }

                        case "sdiv","udiv" -> emitDiv(op, dst, itype, argOffsets, false, 0, rhs);
                        case "srem","urem" -> emitRem(op, dst, itype, argOffsets, false, 0, rhs);
                        default -> emitComment("binop: " + op);
                    }
                }
            }

            storeWAtoSlot(dst, Math.min(bits, 32));
        }

        void emitShift(String mnemonic, int count, String reg) {
            while (count > 0) {
                int chunk = Math.min(count, 16);
                emit(mnemonic + " " + chunk + ", " + reg);
                count -= chunk;
            }
        }

        // Immediate multiply for emitBinop: LHS already in XWA/WA. `lhs` is the LHS
        // operand name (for the 16-bit-fit check on the wide path).
        void emitMulImmBinop(int bits, long rv, String lhs) {
            if (rv == 1) { /* no-op */ return; }
            if (bits <= 16) {
                long signed16 = (short) rv;
                if (rv > 0 && (rv & (rv - 1)) == 0) {
                    int shift = Long.numberOfTrailingZeros(rv);
                    while (shift > 0) { int c = Math.min(shift, 16); emit("sla " + c + ", wa"); shift -= c; }
                } else if (signed16 < 0 && ((-signed16) & ((-signed16) - 1)) == 0 && (-signed16) <= 32768) {
                    int shift = Long.numberOfTrailingZeros(-signed16);
                    while (shift > 0) { int c = Math.min(shift, 16); emit("sla " + c + ", wa"); shift -= c; }
                    emit("neg wa");
                } else if (isShiftAddReducible(rv)) {
                    // x*(2^n+1) = (x<<n)+x ; x*(2^n-1) = (x<<n)-x. One shift + one reg-reg
                    // add/sub beats the sequential multiply. HL is the mul-path scratch
                    // (caller-saved, clobbered here), so it safely stashes the original x.
                    int n = reduceShift(rv);
                    boolean add = (rv == (1L << n) + 1);
                    emit("ld hl, wa");
                    emit("sla " + n + ", wa");
                    emit((add ? "add" : "sub") + " wa, hl");
                } else if (twoShiftReduce(rv) != null) {
                    // x*(2^a ± 2^b) = (x<<b) ± (x<<a): shift to smaller power, stash,
                    // shift to larger, add/sub. HL scratch (caller-saved, mul-path scratch).
                    int[] r = twoShiftReduce(rv);
                    int b = r[1], gap = r[2] - r[1];
                    if (b > 0) emit("sla " + b + ", wa");
                    emit("ld hl, wa");
                    emit("sla " + gap + ", wa");
                    emit((r[0] > 0 ? "add" : "sub") + " wa, hl");
                } else if (rv > 0 && rv <= 255) {
                    // `mul bc, e`: load rv into BC, WA low byte (A) into E → BC = BC*E.
                    // Preserve XBC and XDE: both are allocatable and may hold live
                    // values (see emitMulImm) that the multiply would otherwise destroy.
                    emit("push xde");
                    emit("ld e, a");
                    emit("push xbc");
                    emit("ld bc, " + fmtImm(rv));
                    emit("mul bc, e");
                    emit("ld wa, bc");
                    emit("pop xbc");
                    emit("pop xde");
                } else {
                    // Native word-form multiply: load the constant into HL and multiply
                    // XWA <- WA(16) x HL(16). Low 16 = the 16-bit product (spec p81).
                    emit("ld hl, " + fmtImm(rv));
                    emit("mul xwa, hl");
                }

            } else {
                if (rv > 0 && (rv & (rv - 1)) == 0) {
                    int shift = Long.numberOfTrailingZeros(rv);
                    while (shift > 0) { int c = Math.min(shift, 16); emit("sla " + c + ", xwa"); shift -= c; }
                } else if (isShiftAddReducible(rv)) {
                    // x*(2^n+1) = (x<<n)+x ; x*(2^n-1) = (x<<n)-x. XHL is the mul-path
                    // scratch (caller-saved, clobbered here), so it safely stashes x.
                    int n = reduceShift(rv);
                    boolean add = (rv == (1L << n) + 1);
                    emit("ld xhl, xwa");
                    emit("sla " + n + ", xwa");
                    emit((add ? "add" : "sub") + " xwa, xhl");
                } else if (twoShiftReduce(rv) != null) {
                    // x*(2^a ± 2^b) = (x<<b) ± (x<<a): shift to smaller, stash, shift gap, add/sub.
                    // XHL is the mul-path scratch (caller-saved, clobbered here).
                    int[] r = twoShiftReduce(rv);
                    int b = r[1], gap = r[2] - r[1];
                    if (b > 0) emit("sla " + b + ", xwa");
                    emit("ld xhl, xwa");
                    emit("sla " + gap + ", xwa");
                    emit((r[0] > 0 ? "add" : "sub") + " xwa, xhl");
                } else if (rv >= 0 && rv <= 0xFFFFL && (mul32OperandsFit16(lhs, Long.toString(rv))
                        || mul32OperandsAreU16TruncSafe(lhs, Long.toString(rv)))) {
                    // 32-bit mul by a constant that fits 16 bits, with the LHS proven (or
                    // known u16-trunc-safe; see mul32OperandsAreU16TruncSafe) to fit 16
                    // bits too: hardware 16x16->32 `mul` gives the exact product.
                    emit("ld hl, " + fmtImm(rv));
                    emit("mul xwa, hl");
                } else if (mul32OperandsFitSigned16(lhs, Long.toString(rv))) {
                    emit("muls xwa, " + fmtImm(rv));
                } else {
                    emit("push xwa");
                    emit("ld xhl, " + fmtImm(rv));
                    emit("push xhl");
                    emit("call _C9H_mul32");
                    emit("add xsp, 8");
                    emit("ld xwa, xhl");
                }
            }
        }

        // Strength reduction for a constant multiplier of the form 2^n ± 1: the product
        // is a single shift plus one register-register add/sub, which beats the TLCS-900's
        // sequential MULS (whose cost scales with the multiplier). Emitted by emitMulImmBinop.
        //
        // True when rv == 2^n ± 1 with n in 1..15. The n<=15 cap keeps the shift a single
        // legal `sla n` count (1..15); count 0 would mean shift-16, which asl rejects. For
        // rv >= 16 (n >= 4) the match is unambiguous; rv == 3 matches BOTH families and is
        // resolved PLUS-first by reduceShift (x*3 = (x<<1)+x).
        private static boolean isShiftAddReducible(long rv) {
            if (rv < 3) return false;
            long p = rv - 1, m = rv + 1;
            boolean plus  = (p & (p - 1)) == 0;   // rv-1 is 2^n  -> (x<<n)+x
            boolean minus = (m & (m - 1)) == 0;   // rv+1 is 2^n  -> (x<<n)-x
            int n = plus ? Long.numberOfTrailingZeros(p)
                         : (minus ? Long.numberOfTrailingZeros(m) : -1);
            return (plus || minus) && n >= 1 && n <= 15;
        }

        // Shift count n for the chosen 2^n ± 1 decomposition. PLUS preferred when both match.
        private static int reduceShift(long rv) {
            long p = rv - 1;
            if ((p & (p - 1)) == 0) return Long.numberOfTrailingZeros(p);  // 2^n + 1
            return Long.numberOfTrailingZeros(rv + 1);                     // 2^n - 1
        }

        // Two-shift reduction for rv = 2^a + 2^b or 2^a - 2^b (a > b >= 1, both counts <= 15).
        // Returns int[]{sign(+1/-1), b, a} so the caller emits: sla b; stash; sla (a-b); add/sub.
        // b >= 1 ensures this never overlaps the 2^n±1 family (b=0 case) handled above.
        // Returns null when no such decomposition fits.
        private static int[] twoShiftReduce(long rv) {
            if (rv < 6) return null;
            // ADD: rv = 2^a + 2^b — rv must have exactly 2 set bits, both in 1..15
            if (Long.bitCount(rv) == 2) {
                int b = Long.numberOfTrailingZeros(rv);
                int a = 63 - Long.numberOfLeadingZeros(rv);
                if (b >= 1 && a <= 15 && (a - b) >= 1 && (a - b) <= 15)
                    return new int[]{+1, b, a};
            }
            // SUB: rv = 2^a - 2^b — try each b in 1..15
            for (int b = 1; b <= 15; b++) {
                long candidate = rv + (1L << b);
                if (candidate > 0 && (candidate & (candidate - 1)) == 0) {
                    int a = Long.numberOfTrailingZeros(candidate);
                    if (a > b && a <= 15 && (a - b) >= 1 && (a - b) <= 15)
                        return new int[]{-1, b, a};
                }
            }
            return null;
        }

        // Returns {M, totalShift} s.t. floor(x/d) = (x*M)>>totalShift for all x in
        // [0, 2^inputBits-1], M fitting in 16 bits. Returns null if none found.
        private static long[] magicDivInfo(long d, int bits) {
            if (d <= 1) return null;
            int inputBits = Math.min(bits, 16);
            long maxInput = (1L << inputBits) - 1;
            for (int sh = 0; sh <= inputBits; sh++) {
                long M = ((1L << (inputBits + sh)) + d - 1) / d; // ceil(2^(bits+sh) / d)
                if (M > 0xFFFFL) continue;
                boolean ok = true;
                for (long x = 0; x <= maxInput && ok; x++) {
                    if ((x * M >> (inputBits + sh)) != (x / d)) ok = false;
                }
                if (ok) return new long[]{M, inputBits + sh};
            }
            return null;
        }

        void emitSrl(int count, String reg) {
            while (count > 0) {
                int chunk = Math.min(count, 16);
                emit("srl " + chunk + ", " + reg);
                count -= chunk;
            }
        }

        void emitSignExtendToWord(String reg, int bits) {
            if (bits >= 16) return;
            if (bits == 8) {
                emit("exts " + reg);
            } else {
                emitShift("sla", 16 - bits, reg);
                emitShift("sra", 16 - bits, reg);
            }
        }

        void emitDiv(String op, String dst, String itype, Map<String, int[]> argOffsets,
                     boolean rhsImm, long rhsVal, String rhs) {
            boolean isUnsigned = op.equals("udiv");
            int bits = irTypeBits(itype);
            // Magic-number strength reduction for udiv by small constants: HW-PENDING, disabled.
            // Native word-form divide for 16-bit ops (spec p85-88):
            //   DIV  RR,r : RR(32) / r(16) -> quotient in RR low 16, remainder in high 16
            //   DIVS RR,r : signed variant.
            // A 16-bit dividend extended to 32 bits guarantees the quotient fits 16 bits
            // (no overflow) and the remainder is < divisor, so this is exact. LHS is in
            // WA; extend it into XBC, load divisor into HL, and use the register-source
            // form (op2=0x51/0x59) — NOT the immediate form (op2=0x0A/0x0B), which the
            // simulator does not decode.
            if (bits <= 16) {
                if (!isUnsigned) emitSignExtendToWord("wa", bits);
                if (isUnsigned) emit("extz xwa"); else emit("exts xwa");
                if (rhsImm) emit("ld hl, " + fmtImm(rhsVal));
                // else: divisor already in HL (loadToXHL by caller)
                if (!isUnsigned) emitSignExtendToWord("hl", bits);
                emit(isUnsigned ? "div xwa, hl" : "divs xwa, hl");
                return;
            }

            // Inline hardware DIVS for a 32-bit SIGNED divide when the divisor is proven to
            // fit signed i16. DIVS XWA,HL: 32/16 -> quotient in WA (low 16), remainder in
            // XWA high 16. V when quotient overflows i16 or divide-by-zero; fall back to
            // software helper.
            //
            // When the dividend was just loaded from a stack slot (waSlotName is set),
            // the fallback can reload it from that same slot — no push/pop of XWA needed.
            // Otherwise we push XWA before the divide and the fast path discards it.
            // Unsigned DIV has the same packed quotient/remainder layout and V
            // overflow guard. A narrow divisor alone does NOT prove the quotient
            // fits: preserve the full dividend and retain the helper fallback.
            if (bits == 32 && (isUnsigned ? divisorFitsUnsigned16(rhs, rhsImm, rhsVal)
                    : divisorFitsSigned16(rhs, rhsImm, rhsVal))) {
                String fb   = ".Ldiv_fb_" + func.name() + "_" + divSeq;
                String done = ".Ldiv_dn_" + func.name() + "_" + (divSeq++);
                // Can we reload the dividend from its spill slot in the fallback?
                int[] dividendSlot = (waSlotName != null) ? slots.get(waSlotName) : null;
                boolean canReload = (dividendSlot != null && dividendSlot[1] >= 4);
                String divSlotMem = canReload ? "(xsp+" + dividendSlot[0] + ")" : null;
                if (!canReload) emit("push xwa");    // save dividend for fallback
                if (rhsImm) emit("ld hl, " + fmtImm(rhsVal));   // else divisor already in HL
                emit(isUnsigned ? "div xwa, hl" : "divs xwa, hl");
                emit("jr OV, " + fb);
                if (!canReload) emit("add xsp, 4");  // discard saved dividend (fast path)
                emit(isUnsigned ? "extz xwa" : "exts xwa");
                emit("jr " + done);
                emit(fb + ":");
                if (canReload) {
                    // Reload dividend before push xde so slot offset is unchanged.
                    emit("ld xwa, " + divSlotMem);
                    emit("push xde");
                    emit("push xwa");
                    if (rhsImm) { emit("ld xhl, " + fmtImm(rhsVal)); }
                    emit("push xhl");
                } else {
                    // stack at fb: (xsp+0)=saved xwa; push xde shifts it to (xsp+4).
                    emit("push xde");
                    if (rhsImm) {
                        emit("ld xwa, (xsp+4)");
                        emit("push xwa");
                        emit("ld xhl, " + fmtImm(rhsVal));
                        emit("push xhl");
                    } else {
                        emit("ld xwa, (xsp+4)");
                        emit("push xwa");
                        emit("push xhl");
                    }
                }
                emit(isUnsigned ? "call _C9H_divlu" : "call _C9H_divls");
                emit("inc 8, xsp");
                emit("ld xwa, xhl");
                emit("pop xde");
                if (!canReload) emit("add xsp, 4");  // discard saved dividend
                emit(done + ":");
                return;
            }

            String helper = op.equals("sdiv") ? "_C9H_divls" : "_C9H_divlu";
            // The helper returns its secondary result in XDE, which is otherwise
            // callee-saved and may hold a promoted value in the caller.
            emit("push xde");
            if (rhsImm) {
                emit("push xwa");
                emit("ld xhl, " + fmtImm(rhsVal));
                emit("push xhl");
            } else {
                emit("push xwa");
                emit("push xhl"); // rhs already in XHL
            }

            emit("call " + helper);
            emit("add xsp, 8");
            emit("ld xwa, xhl"); // quotient
            emit("pop xde");
        }

        void emitRem(String op, String dst, String itype, Map<String, int[]> argOffsets,
                     boolean rhsImm, long rhsVal, String rhs) {
            boolean isUnsigned = op.equals("urem");
            int bits = irTypeBits(itype);
            // Magic-number strength reduction for urem by small constants: HW-PENDING, disabled.
            // Native word-form divide for 16-bit ops: the remainder lands in the UPPER
            // 16 bits of XBC (spec p85-88). Extend the 16-bit dividend into XBC, divide
            // by HL (register-source form), then relocate the high word to WA. Sound for
            // any 16-bit dividend/divisor (see emitDiv). Signed uses DIVS; the remainder
            // takes the dividend's sign, matching C srem.
            if (bits <= 16) {
                if (!isUnsigned) emitSignExtendToWord("wa", bits);
                if (isUnsigned) emit("extz xwa"); else emit("exts xwa");
                if (rhsImm) emit("ld hl, " + fmtImm(rhsVal));
                if (!isUnsigned) emitSignExtendToWord("hl", bits);
                emit(isUnsigned ? "div xwa, hl" : "divs xwa, hl");
                // remainder is XWA<31:16>; bring it down to WA.
                emit("srl 16, xwa");
                return;
            }

            // Inline hardware DIVS for a 32-bit SIGNED remainder when the divisor fits
            // signed i16. DIVS XWA,HL: remainder lands in XWA high 16; sra 8 x2 sign-extends
            // it to the exact i32 remainder. Same canReload logic as emitDiv.
            if (bits == 32 && op.equals("srem") && divisorFitsSigned16(rhs, rhsImm, rhsVal)) {
                String fb   = ".Lrem_fb_" + func.name() + "_" + divSeq;
                String done = ".Lrem_dn_" + func.name() + "_" + (divSeq++);
                int[] dividendSlot = (waSlotName != null) ? slots.get(waSlotName) : null;
                boolean canReload = (dividendSlot != null && dividendSlot[1] >= 4);
                String divSlotMem = canReload ? "(xsp+" + dividendSlot[0] + ")" : null;
                if (!canReload) emit("push xwa");
                if (rhsImm) emit("ld hl, " + fmtImm(rhsVal));
                emit("divs xwa, hl");                // quot -> WA (low 16), rem -> XWA high 16
                emit("jr OV, " + fb);
                if (!canReload) emit("add xsp, 4");
                emit("sra 8, xwa");                  // arithmetic >>16: sign-extends remainder
                emit("sra 8, xwa");
                emit("jr " + done);
                emit(fb + ":");
                if (canReload) {
                    emit("ld xwa, " + divSlotMem);
                    emit("push xde");
                    emit("push xwa");
                    if (rhsImm) { emit("ld xhl, " + fmtImm(rhsVal)); }
                    emit("push xhl");
                } else {
                    emit("push xde");
                    if (rhsImm) {
                        emit("ld xwa, (xsp+4)");
                        emit("push xwa");
                        emit("ld xhl, " + fmtImm(rhsVal));
                        emit("push xhl");
                    } else {
                        emit("ld xwa, (xsp+4)");
                        emit("push xwa");
                        emit("push xhl");
                    }
                }
                emit("call _C9H_divls");
                emit("inc 8, xsp");
                emit("ld xwa, xde");
                emit("pop xde");
                if (!canReload) emit("add xsp, 4");
                emit(done + ":");
                return;
            }

            String helper = op.equals("srem") ? "_C9H_divls" : "_C9H_divlu";
            // Preserve a promoted XDE value, but copy the helper's remainder out first.
            emit("push xde");
            if (rhsImm) {
                emit("push xwa");
                emit("ld xhl, " + fmtImm(rhsVal));
                emit("push xhl");
            } else {
                emit("push xwa");
                emit("push xhl");
            }

            emit("call " + helper);
            emit("add xsp, 8");
            emit("ld xwa, xde"); // remainder
            emit("pop xde");
        }

        // -----------------------------------------------------------------------
        // icmp

        // -----------------------------------------------------------------------
        void emitIcmp(String dst, String pred, String itype, String lhs, String rhs,
                      Map<String, int[]> argOffsets) {
            String cc = emitIcmpCompare(pred, itype, lhs, rhs, argOffsets);
            emit("scc " + cc + ", a");
            if (isFirstOfImmediateBooleanAnd(dst)) {
                emit("ld l, a");
                booleanAndLeftInL = dst;
                waSlotName = null;
                return;
            }

            // Materialized booleans need a clean byte value for cached wider reuse.
            storeWAtoSlot(dst, 8);
        }

        /** Emit only the comparison; callers choose whether to materialize its boolean. */
        // Numeric interval proof, NOT the C-compatibility truncation set. Unknown
        // definitions/PHIs/cycles remain wide; each admitted arithmetic result
        // must fit signed i32 without wrapping.
        long[] comparisonInterval(String operand, Set<String> visiting) {
            OptionalLong immediate = parseImmediate(operand);
            if (immediate.isPresent()) {
                long value = immediate.getAsLong();
                if (value < Integer.MIN_VALUE || value > 0xffffffffL) return null;
                value = (int)value;
                return new long[]{value, value};
            }
            if (!operand.matches("%[\\w.]+") || visiting.size() >= 24 || !visiting.add(operand)) return null;
            try {
                String definition = null;
                Pattern def = Pattern.compile(Pattern.quote(operand) + "\\s*=\\s*(.*)");
                for (String raw : func.body()) {
                    Matcher m = def.matcher(stripMeta(raw.strip()));
                    if (m.matches()) {
                        if (definition != null) return null;
                        definition = m.group(1);
                    }
                }
                if (definition == null) return null;
                Matcher extension = Pattern.compile("(zext|sext)\\s+(?:nneg\\s+)?i(8|16)\\s+%[\\w.]+\\s+to\\s+i32").matcher(definition);
                if (extension.matches()) {
                    int bits = Integer.parseInt(extension.group(2));
                    return extension.group(1).equals("zext") ? new long[]{0, (1L << bits) - 1}
                        : new long[]{-(1L << (bits - 1)), (1L << (bits - 1)) - 1};
                }
                Matcher select = Pattern.compile("select\\s+i1\\s+%[\\w.]+,\\s*i32\\s+(%[\\w.]+|-?\\d+),\\s*i32\\s+(%[\\w.]+|-?\\d+)").matcher(definition);
                if (select.matches()) {
                    long[] a = comparisonInterval(select.group(1), visiting), b = comparisonInterval(select.group(2), visiting);
                    return a == null || b == null ? null : new long[]{Math.min(a[0],b[0]), Math.max(a[1],b[1])};
                }
                Matcher arithmetic = Pattern.compile("(add|sub)\\s+(?:(?:nuw|nsw)\\s+)*i32\\s+(%[\\w.]+|-?\\d+),\\s*(%[\\w.]+|-?\\d+)").matcher(definition);
                if (!arithmetic.matches()) return null;
                long[] a = comparisonInterval(arithmetic.group(2), visiting), b = comparisonInterval(arithmetic.group(3), visiting);
                if (a == null || b == null) return null;
                long low = arithmetic.group(1).equals("add") ? a[0]+b[0] : a[0]-b[1];
                long high = arithmetic.group(1).equals("add") ? a[1]+b[1] : a[1]-b[0];
                return low < Integer.MIN_VALUE || high > Integer.MAX_VALUE ? null : new long[]{low,high};
            } finally { visiting.remove(operand); }
        }

        /** Narrow a closed group before allocation, never just its final CP.
         * All definitions and consumers change atomically. Unsupported uses
         * (including GEP/calls/stores/PHIs) retain their original i32 group. */
        void narrowZextByteBitTests() {
            Pattern zextPat = Pattern.compile("%([\\w.]+)\\s*=\\s*zext\\s+(?:nneg\\s+)?i8\\s+(%[\\w.]+)\\s+to\\s+(i16|i32)");
            Pattern andPat = Pattern.compile("%([\\w.]+)\\s*=\\s*and\\s+(i16|i32)\\s+(%[\\w.]+|-?\\d+),\\s*(%[\\w.]+|-?\\d+)");
            Pattern cmpPat = Pattern.compile("%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?(eq|ne|ult|ugt|ule|uge)\\s+(i16|i32)\\s+(%[\\w.]+|-?\\d+),\\s*(%[\\w.]+|-?\\d+)");
            List<String> body = func.body();
            boolean changed = false;
            for (int zi = 0; zi < body.size(); zi++) {
                Matcher zm = zextPat.matcher(stripMeta(body.get(zi).strip()));
                if (!zm.matches()) continue;
                String zName = "%" + zm.group(1), src = zm.group(2), wide = zm.group(3);
                Pattern zUse = Pattern.compile(Pattern.quote(zName) + "(?![\\w.])");
                Map<Integer, String> andRewrites = new LinkedHashMap<>();
                Map<Integer, String> cmpRewrites = new LinkedHashMap<>();
                List<String> andNames = new ArrayList<>();
                boolean ok = true;
                for (int i = 0; i < body.size() && ok; i++) {
                    if (i == zi) continue;
                    String core = stripMeta(body.get(i).strip());
                    int eq = core.indexOf('=');
                    String rhs = eq < 0 ? core : core.substring(eq + 1);
                    if (!zUse.matcher(rhs).find()) continue;
                    Matcher am = andPat.matcher(core);
                    if (!am.matches() || !am.group(2).equals(wide)) { ok = false; break; }
                    String a1 = am.group(3), a2 = am.group(4), maskStr;
                    if (a1.equals(zName) && !a2.startsWith("%")) maskStr = a2;
                    else if (a2.equals(zName) && !a1.startsWith("%")) maskStr = a1;
                    else { ok = false; break; }
                    OptionalLong mask = parseImmediate(maskStr);
                    if (mask.isEmpty() || mask.getAsLong() < 0 || mask.getAsLong() > 255) { ok = false; break; }
                    andNames.add("%" + am.group(1));
                    andRewrites.put(i, "  %" + am.group(1) + " = and i8 " + src + ", " + mask.getAsLong());
                }
                if (!ok || andNames.isEmpty()) continue;
                for (String aName : andNames) {
                    Pattern aUse = Pattern.compile(Pattern.quote(aName) + "(?![\\w.])");
                    for (int i = 0; i < body.size() && ok; i++) {
                        String core = stripMeta(body.get(i).strip());
                        int eq = core.indexOf('=');
                        String rhs = eq < 0 ? core : core.substring(eq + 1);
                        if (!aUse.matcher(rhs).find()) continue;
                        Matcher cm = cmpPat.matcher(core);
                        if (!cm.matches() || !cm.group(3).equals(wide)) { ok = false; break; }
                        String c1 = cm.group(4), c2 = cm.group(5), immStr;
                        if (c1.equals(aName) && !c2.startsWith("%")) immStr = c2;
                        else if (c2.equals(aName) && !c1.startsWith("%")) immStr = c1;
                        else { ok = false; break; }
                        OptionalLong imm = parseImmediate(immStr);
                        if (imm.isEmpty() || imm.getAsLong() < 0 || imm.getAsLong() > 255) { ok = false; break; }
                        String lhs = c1.equals(aName) ? aName : Long.toString(imm.getAsLong());
                        String rhsCmp = c2.equals(aName) ? aName : Long.toString(imm.getAsLong());
                        cmpRewrites.put(i, "  %" + cm.group(1) + " = icmp " + cm.group(2) + " i8 " + lhs + ", " + rhsCmp);
                    }
                }
                if (!ok) continue;
                for (var e : andRewrites.entrySet()) body.set(e.getKey(), e.getValue());
                for (var e : cmpRewrites.entrySet()) body.set(e.getKey(), e.getValue());
                body.remove(zi);
                zi--;
                changed = true;
            }
            if (changed) parsedBlocks = null;
        }

        void narrowClosedIntegerExpressions() {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation
                    || !Boolean.parseBoolean(System.getProperty("ngpc.narrowIntegerExpressions", "true"))) return;
            narrowZextByteBitTests();
            Pattern definition = Pattern.compile("%([\\w.]+)\\s*=\\s*(.*)");
            Pattern supported = Pattern.compile("(?:zext|sext)\\s+(?:nneg\\s+)?i8\\s+%[\\w.]+\\s+to\\s+i32"
                + "|(?:add|sub)\\s+(?:(?:nuw|nsw)\\s+)*i32\\s+(?:%[\\w.]+|-?\\d+),\\s*(?:%[\\w.]+|-?\\d+)"
                + "|select\\s+i1\\s+%[\\w.]+,\\s*i32\\s+(?:%[\\w.]+|-?\\d+),\\s*i32\\s+(?:%[\\w.]+|-?\\d+)");
            Pattern compare = Pattern.compile("%[\\w.]+\\s*=\\s*icmp\\s+(?:samesign\\s+)?"
                + "(eq|ne|slt|sgt|sle|sge|ult|ugt|ule|uge)\\s+i32\\s+(%[\\w.]+|-?\\d+),\\s*(%[\\w.]+|-?\\d+)");
            Pattern operand = Pattern.compile("%[\\w.]+");
            Map<String,Integer> positions = new LinkedHashMap<>();
            Map<String,String> expressions = new LinkedHashMap<>();
            Set<String> eligible = new LinkedHashSet<>();
            for (int i = 0; i < func.body().size(); i++) {
                Matcher m = definition.matcher(stripMeta(func.body().get(i).strip()));
                if (!m.matches() || !supported.matcher(m.group(2)).matches()) continue;
                String name = "%" + m.group(1);
                long[] range = comparisonInterval(name, new HashSet<>());
                if (range == null || range[0] < -32768 || range[1] > 32767) continue;
                Matcher constants = Pattern.compile("(?:i32\\s+|,\\s*)(-?\\d+)").matcher(m.group(2));
                boolean constantsFit = true;
                while (constants.find()) {
                    long[] constant = comparisonInterval(constants.group(1),new HashSet<>());
                    if (constant == null || constant[0] < -32768 || constant[1] > 32767) constantsFit = false;
                }
                if (!constantsFit) continue;
                positions.put(name,i); expressions.put(name,m.group(2)); eligible.add(name);
            }
            boolean changed;
            do {
                changed = false;
                for (String name : new ArrayList<>(eligible)) {
                    String expression = expressions.get(name);
                    // Every i32 SSA ingredient must participate. Extension
                    // operands and select conditions retain their narrow type.
                    String ingredients = expression.startsWith("select")
                        ? expression.substring(expression.indexOf(',') + 1)
                        : expression.matches("(?:zext|sext).*" ) ? "" : expression;
                    Matcher deps = operand.matcher(ingredients);
                    boolean safe = true;
                    while (deps.find()) if (!eligible.contains(deps.group())) safe = false;
                    Pattern use = Pattern.compile(Pattern.quote(name) + "(?![\\w.])");
                    for (int i = 0; safe && i < func.body().size(); i++) {
                        if (i == positions.get(name)) continue;
                        String core = stripMeta(func.body().get(i).strip());
                        int equal = core.indexOf('=');
                        String rhs = equal < 0 ? core : core.substring(equal + 1);
                        if (!use.matcher(rhs).find()) continue;
                        Matcher def = definition.matcher(core), cmp = compare.matcher(core);
                        if (def.matches() && eligible.contains("%" + def.group(1))) continue;
                        if (cmp.matches()) {
                            for (String value : List.of(cmp.group(2),cmp.group(3))) {
                                if (value.startsWith("%") && !eligible.contains(value)) safe = false;
                                long[] range = comparisonInterval(value,new HashSet<>());
                                if (range == null || range[0] < -32768 || range[1] > 32767
                                        || !cmp.group(1).startsWith("s") && range[0] < 0) safe = false;
                            }
                            continue;
                        }
                        if (core.matches("%[\\w.]+\\s*=\\s*trunc\\s+i32\\s+" + Pattern.quote(name)
                                + "\\s+to\\s+i(?:1|8)")) continue;
                        safe = false;
                    }
                    if (!safe) { eligible.remove(name); changed = true; }
                }
            } while (changed);
            if (eligible.isEmpty()) return;
            for (int i = 0; i < func.body().size(); i++) {
                String raw = func.body().get(i), core = stripMeta(raw.strip());
                Matcher def = definition.matcher(core), cmp = compare.matcher(core);
                boolean rewrite = def.matches() && eligible.contains("%" + def.group(1));
                if (cmp.matches()) rewrite = List.of(cmp.group(2),cmp.group(3)).stream().anyMatch(eligible::contains);
                if (core.matches("%[\\w.]+\\s*=\\s*trunc\\s+i32\\s+.*")) {
                    Matcher uses = operand.matcher(core.substring(core.indexOf('=') + 1));
                    while (uses.find()) rewrite |= eligible.contains(uses.group());
                }
                if (rewrite) func.body().set(i, raw.replaceAll("\\bi32\\b", "i16"));
            }
            parsedBlocks=null;
        }

        boolean comparisonFitsWord(String pred, String lhs, String rhs) {
            long[] a = comparisonInterval(lhs, new HashSet<>()), b = comparisonInterval(rhs, new HashSet<>());
            if (a == null || b == null) return false;
            if (pred.startsWith("s")) return a[0]>=-32768 && a[1]<=32767 && b[0]>=-32768 && b[1]<=32767;
            // Equality and unsigned order require nonnegative word operands.
            return a[0]>=0 && a[1]<=65535 && b[0]>=0 && b[1]<=65535;
        }

        String emitIcmpCompare(String pred, String itype, String lhs, String rhs,
                               Map<String, int[]> argOffsets) {
            int bits = irTypeBits(itype);
            boolean narrow = bits == 32
                && Boolean.parseBoolean(System.getProperty("ngpc.narrowRangeComparisons", "false"))
                && comparisonFitsWord(pred, lhs, rhs);
            boolean isSigned = pred.equals("slt") || pred.equals("sgt")
                            || pred.equals("sle") || pred.equals("sge");
            // Signed byte compares must sign-extend. loadToWA zero-extends bytes,
            // which turns a negative i8 into a positive 16-bit value and breaks
            // LT/GT/LE/GE. Widen to i16 with sign extension.
            boolean signByte = isSigned && bits <= 8;
            String lhsReg = bits <= 8 ? "a" : bits <= 16 ? "wa" : "xwa";
            String rhsReg = bits <= 8 ? "l" : bits <= 16 ? "hl" : "xhl";
            if (signByte) { lhsReg = "wa"; rhsReg = "hl"; }
            if (narrow) { lhsReg = "wa"; rhsReg = "hl"; }
            OptionalLong rhsN = parseImmediate(rhs);
            // Direct bank-0 compare: `cp bc, (xsp+N)` or `cp bc, r16` or `cp bc, imm` (no WA/HL needed).
            if (bits == 16 && !signByte && !narrow && lhs.startsWith("%")) {
                String lReg = bank0AluRegister(lhs.substring(1).replaceAll(",$", ""), 16);
                if (lReg != null) {
                    if (rhsN.isPresent()) {
                        long rv = rhsN.getAsLong() & 0xFFFF;
                        emit("cp " + lReg + ", " + fmtImm(rv));
                    } else {
                        String rOp = rhs.startsWith("%") ? promotedAluRegister(rhs.substring(1).replaceAll(",$", ""), 16) : null;
                        if (rOp == null) rOp = directStackOperand(rhs, 16, argOffsets);
                        if (rOp != null) {
                            emit("cp " + lReg + ", " + rOp);
                        } else {
                            loadToXHL(rhs, itype, argOffsets, false);
                            emit("cp " + lReg + ", hl");
                        }
                    }
                    return switch (pred) {
                        case "eq"  -> "Z";
                        case "ne"  -> "NZ";
                        case "slt" -> "LT";
                        case "sgt" -> "GT";
                        case "sle" -> "LE";
                        case "sge" -> "GE";
                        case "ult" -> "C";
                        case "ugt" -> "UGT";
                        case "ule" -> "ULE";
                        case "uge" -> "NC";
                        default    -> "NZ";
                    };
                }
            }
            if (rhsN.isPresent()) {
                // RHS is an immediate â€" load LHS into WA/XWA, compare directly.
                long rv = rhsN.getAsLong();
                if (rv < 0 && bits < 64 && !signByte) rv = rv & ((1L << bits) - 1);
                if (signByte && rv < 0) rv = rv & 0xFFFF;
                if (narrow) rv &= 0xFFFF;
                loadToWA(lhs, itype, argOffsets);
                if (signByte) emit("exts wa");
                emit("cp " + lhsReg + ", " + fmtImm(rv));
            } else {
                // RHS is a variable â€" load RHS into XHL first (doesn't touch XWA),
                // then load LHS into XWA and compare. No tmp spill needed.
                if (signByte) {
                    loadToWA(rhs, itype, argOffsets);
                    emit("exts wa");
                    emit("ld hl, wa");
                } else {
                    loadToXHL(rhs, itype, argOffsets, bits > 16 && !narrow);
                }

                loadToWA(lhs, itype, argOffsets);
                if (signByte) emit("exts wa");
                emit("cp " + lhsReg + ", " + rhsReg);
            }

            return switch (pred) {
                case "eq"  -> "Z";
                case "ne"  -> "NZ";
                case "slt" -> "LT";
                case "sgt" -> "GT";
                case "sle" -> "LE";
                case "sge" -> "GE";
                case "ult" -> "C";
                case "ugt" -> "UGT";
                case "ule" -> "ULE";
                case "uge" -> "NC";
                default    -> "NZ";
            };
        }

        /** Select byte lanes before intermediate SSA values are spilled.
         * The low operand must have a stable home: evaluating it cannot borrow
         * XHL or depend on the accumulator overwritten by the high operand. */
        boolean emitPackedByteExpression(List<String> code, Map<String,int[]> argOffsets) {
            if (!Boolean.parseBoolean(System.getProperty("ngpc.packedByteExpressions", "true"))) return false;
            Pattern extension=Pattern.compile("%([\\w.]+)\\s*=\\s*zext\\s+(?:nneg\\s+)?i8\\s+(%[\\w.]+|\\d+)\\s+to\\s+i16");
            Matcher high=extension.matcher(stripMeta(code.get(0).strip())),low=extension.matcher(stripMeta(code.get(2).strip()));
            if(!high.matches()||!low.matches())return false;
            Matcher shift=Pattern.compile("%([\\w.]+)\\s*=\\s*shl\\s+(?:(?:nuw|nsw)\\s+)*i16\\s+%"
                +Pattern.quote(high.group(1))+",\\s*8").matcher(stripMeta(code.get(1).strip()));
            if(!shift.matches())return false;
            Matcher combine=Pattern.compile("%([\\w.]+)\\s*=\\s*or\\s+(?:disjoint\\s+)?i16\\s+%"
                +Pattern.quote(shift.group(1))+",\\s*%"+Pattern.quote(low.group(1))).matcher(stripMeta(code.get(3).strip()));
            if(!combine.matches()||valueUseCount(high.group(1))!=1||valueUseCount(shift.group(1))!=1||valueUseCount(low.group(1))!=1)return false;
            String source=low.group(2);
            if(source.startsWith("%")) {
                String name=source.substring(1);
                String cn=canonicalRegName(name);
                boolean stable=slots.containsKey(name)||argOffsets.containsKey(name)||isBankPromoted(cn)
                    ||cn.equals(bcSlotName)||cn.equals(deSlotName)||cn.equals(ixSlotName)||cn.equals(iySlotName)||cn.equals(izSlotName);
                if(!stable||regOnly.contains(name)||xhlOnly.contains(name))return false;
            }
            loadToWA(high.group(2),"i8",argOffsets);
            emit("ld h, a");
            xhlSlotName=null;xhlIndexPending=null;
            if(!source.equals(high.group(2)))waSlotName=null;
            loadToWA(source,"i8",argOffsets);
            emit("ld w, h");
            storeWAtoSlot(combine.group(1),16);
            return true;
        }

        /** shl i16 X, 8 | (and i16 Y, 255 / zext i8 Y): select byte lanes. */
        boolean emitPackedShiftedByteExpression(List<String> code, Map<String,int[]> argOffsets) {
            if (!Boolean.parseBoolean(System.getProperty("ngpc.packedShiftedBytes", "true"))
                    || !Boolean.parseBoolean(System.getProperty("ngpc.packedByteExpressions", "true"))) return false;
            Matcher shift=Pattern.compile("%([\\w.]+)\\s*=\\s*shl\\s+(?:(?:nuw|nsw)\\s+)*i16\\s+(%[\\w.]+),\\s*8")
                .matcher(stripMeta(code.get(0).strip()));
            if(!shift.matches())return false;
            String lowLine=stripMeta(code.get(1).strip());
            Matcher mask=Pattern.compile("%([\\w.]+)\\s*=\\s*and\\s+i16\\s+(%[\\w.]+),\\s*255").matcher(lowLine);
            Matcher ext=Pattern.compile("%([\\w.]+)\\s*=\\s*zext\\s+(?:nneg\\s+)?i8\\s+(%[\\w.]+)\\s+to\\s+i16").matcher(lowLine);
            String lowName,source,sourceType;
            if(mask.matches()){lowName=mask.group(1);source=mask.group(2);sourceType="i16";}
            else if(ext.matches()){lowName=ext.group(1);source=ext.group(2);sourceType="i8";}
            else return false;
            String s=Pattern.quote(shift.group(1)),l=Pattern.quote(lowName);
            Matcher combine=Pattern.compile("%([\\w.]+)\\s*=\\s*or\\s+(?:disjoint\\s+)?i16\\s+(?:%"+s+",\\s*%"+l+"|%"+l+",\\s*%"+s+")")
                .matcher(stripMeta(code.get(2).strip()));
            if(!combine.matches()||valueUseCount(shift.group(1))!=1||valueUseCount(lowName)!=1)return false;
            String name=source.substring(1);
            String cn=canonicalRegName(name);
            boolean stable=slots.containsKey(name)||argOffsets.containsKey(name)||isBankPromoted(cn)
                ||cn.equals(bcSlotName)||cn.equals(deSlotName)||cn.equals(ixSlotName)||cn.equals(iySlotName)||cn.equals(izSlotName);
            if(!stable||regOnly.contains(name)||xhlOnly.contains(name))return false;
            loadToWA(shift.group(2),"i16",argOffsets);
            emit("ld h, a");
            xhlSlotName=null;xhlIndexPending=null;
            if(!source.equals(shift.group(2)))waSlotName=null;
            loadToWA(source,sourceType,argOffsets);
            emit("ld w, h");
            storeWAtoSlot(combine.group(1),16);
            return true;
        }

        private String durableHomeKey(String val) {
            if (val == null || !val.startsWith("%")) return null;
            String n = val.substring(1).replaceAll(",$", "");
            if (regOnly.contains(n) || xhlOnly.contains(n)) return null;
            String cn = canonicalRegName(n);
            if (cn.equals(bcSlotName)) return "REG:bc";
            if (cn.equals(deSlotName)) return "REG:de";
            if (cn.equals(ixSlotName)) return "REG:ix";
            if (cn.equals(iySlotName)) return "REG:iy";
            if (cn.equals(izSlotName)) return "REG:iz";
            int bi = bankIndexOf(cn);
            if (bi >= 0) return "BANK:" + bi;
            if (slots.containsKey(n)) return "SLOT:" + slots.get(n)[0];
            return null;
        }

        private void emitAddToWA(int bits, String rhs, String itype, Map<String, int[]> argOffsets) {
            String acc = bits <= 8 ? "a" : bits <= 16 ? "wa" : "xwa";
            OptionalLong imm = parseImmediate(rhs);
            if (imm.isPresent()) {
                long v = imm.getAsLong();
                if (v == 0) return;
                if (v < 0 && bits < 64) v &= ((1L << bits) - 1);
                emit("add " + acc + ", " + fmtImm(v));
                waSlotName = null;
                return;
            }
            if (bits >= 16 && bits <= 32 && rhs.startsWith("%")) {
                String rReg = promotedAluRegister(rhs.substring(1).replaceAll(",$", ""), bits);
                if (rReg != null) {
                    emit("add " + acc + ", " + rReg);
                    waSlotName = null;
                    return;
                }
                String mem = directStackOperand(rhs, bits, argOffsets);
                if (mem != null) {
                    emit("add " + acc + ", " + mem);
                    waSlotName = null;
                    return;
                }
            }
            loadToXHL(rhs, itype, argOffsets, bits > 16);
            emit("add " + acc + ", " + (bits <= 8 ? "l" : bits <= 16 ? "hl" : "xhl"));
            waSlotName = null;
        }

        int emitPowerOfTwoRangeBranch(List<String> instructions, Map<String, int[]> argOffsets) {
            if (instructions.size() < 7) return 0;
            Matcher mOr = Pattern.compile("^%([\\w.]+)\\s*=\\s*or\\s+(?:disjoint\\s+)?(i8|i16|i32)\\s+(%[\\w.]+),\\s*(%[\\w.]+)$")
                .matcher(stripMeta(instructions.get(0).strip()));
            if (!mOr.matches()) return 0;
            String orName = mOr.group(1), itype = mOr.group(2), a = mOr.group(3), b = mOr.group(4);
            if (valueUseCount(orName) != 1) return 0;
            Matcher mSlt = Pattern.compile("^%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?slt\\s+" + itype + "\\s+%"
                + Pattern.quote(orName) + ",\\s*0$").matcher(stripMeta(instructions.get(1).strip()));
            if (!mSlt.matches() || valueUseCount(mSlt.group(1)) != 1) return 0;
            String c1 = mSlt.group(1);
            Pattern pSgt = Pattern.compile("^%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?sgt\\s+" + itype + "\\s+(%[\\w.]+),\\s*(\\d+)$");
            Matcher mC2 = pSgt.matcher(stripMeta(instructions.get(2).strip()));
            if (!mC2.matches() || valueUseCount(mC2.group(1)) != 1) return 0;
            String c2 = mC2.group(1), x = mC2.group(2);
            long lim = Long.parseLong(mC2.group(3));
            int bits = irTypeBits(itype);
            long maxSigned = (1L << (bits - 1)) - 1;
            if (lim <= 0 || lim >= maxSigned || (lim & (lim + 1)) != 0) return 0;
            if (!x.equals(a) && !x.equals(b)) return 0;
            String otherVar = x.equals(a) ? b : a;
            String o1 = matchBoolOrPair(stripMeta(instructions.get(3).strip()), c1, c2);
            if (o1 == null || valueUseCount(o1) != 1) return 0;
            Matcher mC3 = pSgt.matcher(stripMeta(instructions.get(4).strip()));
            if (!mC3.matches() || valueUseCount(mC3.group(1)) != 1) return 0;
            if (!mC3.group(2).equals(otherVar) || Long.parseLong(mC3.group(3)) != lim) return 0;
            String c3 = mC3.group(1);
            String o2 = matchBoolOrPair(stripMeta(instructions.get(5).strip()), o1, c3);
            if (o2 == null || valueUseCount(o2) != 1) return 0;
            Matcher mBr = Pattern.compile("^br\\s+i1\\s+%" + Pattern.quote(o2)
                + ",\\s*label\\s+%([\\w.]+),\\s*label\\s+%([\\w.]+)$").matcher(stripMeta(instructions.get(6).strip()));
            if (!mBr.matches()) return 0;
            String tLabel = mBr.group(1), fLabel = mBr.group(2);
            String acc = bits <= 8 ? "a" : bits <= 16 ? "wa" : "xwa";
            String bReg = bits >= 16 ? promotedAluRegister(b.substring(1), bits) : null;
            String aReg = bits >= 16 ? promotedAluRegister(a.substring(1), bits) : null;
            if (bReg != null) {
                loadToWA(a, itype, argOffsets);
                emit("or " + acc + ", " + bReg);
            } else if (aReg != null) {
                loadToWA(b, itype, argOffsets);
                emit("or " + acc + ", " + aReg);
            } else {
                String bMem = bits >= 16 ? directStackOperand(b, bits, argOffsets) : null;
                if (bMem != null) {
                    loadToWA(a, itype, argOffsets);
                    emit("or " + acc + ", " + bMem);
                } else {
                    loadToWA(a, itype, argOffsets);
                    loadToXHL(b, itype, argOffsets, bits > 16);
                    emit("or " + acc + ", " + (bits <= 8 ? "l" : bits <= 16 ? "hl" : "xhl"));
                }
            }
            waSlotName = null;
            emit("cp " + acc + ", " + fmtImm(lim));
            List<PhiCopy> tPhis = phiCopiesForEdge(currentBlock.label(), tLabel);
            List<PhiCopy> fPhis = phiCopiesForEdge(currentBlock.label(), fLabel);
            if (tPhis.isEmpty() && fPhis.isEmpty()) {
                emit("jrl UGT, " + bbPrefix + tLabel);
                emit("jrl " + bbPrefix + fLabel);
            } else {
                String shortEdge = bbPrefix + "range_oob_" + (phiEdgeLabelCtr++);
                emit("jrl UGT, " + shortEdge);
                clearComparisonEdgeCaches();
                emitPhiCopiesForEdge(currentBlock.label(), fLabel, fPhis, argOffsets);
                emit("jrl " + bbPrefix + fLabel);
                out.add(shortEdge + ":");
                clearComparisonEdgeCaches();
                emitPhiCopiesForEdge(currentBlock.label(), tLabel, tPhis, argOffsets);
                emit("jrl " + bbPrefix + tLabel);
            }
            clearComparisonEdgeCaches();
            return 7;
        }

        private String matchBoolOrPair(String line, String u, String v) {
            Matcher mo = Pattern.compile("^%([\\w.]+)\\s*=\\s*or\\s+i1\\s+%([\\w.]+),\\s*%([\\w.]+)$").matcher(line);
            if (mo.matches()) {
                String a = mo.group(2), b = mo.group(3);
                if ((a.equals(u) && b.equals(v)) || (a.equals(v) && b.equals(u))) return mo.group(1);
            }
            Matcher ms = Pattern.compile("^%([\\w.]+)\\s*=\\s*select\\s+i1\\s+%([\\w.]+),\\s*i1\\s+true,\\s*i1\\s+%([\\w.]+)$").matcher(line);
            if (ms.matches()) {
                String a = ms.group(2), b = ms.group(3);
                if ((a.equals(u) && b.equals(v)) || (a.equals(v) && b.equals(u))) return ms.group(1);
            }
            return null;
        }

        int emitFusedConditionalSelectAdd(List<String> instructions, Map<String, int[]> argOffsets) {
            if (instructions.size() < 5) return 0;
            Matcher mCmp = Pattern.compile("^%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?"
                + "(eq|ne|slt|sgt|sle|sge|ult|ugt|ule|uge)\\s+(i8|i16|i32)\\s+(%[\\w.]+|-?\\d+),\\s*(%[\\w.]+|-?\\d+)$")
                .matcher(stripMeta(instructions.get(0).strip()));
            if (!mCmp.matches()) return 0;
            String cond = mCmp.group(1), pred = mCmp.group(2), cmpType = mCmp.group(3),
                   cmpLhs = mCmp.group(4), cmpRhs = mCmp.group(5);
            int totalUses = valueUseCount(cond);
            if (totalUses < 2 || totalUses > 4) return 0;

            record SelInfo(String delta, String itype, boolean onTrue) {}
            record TmpOp(String op, String itype, String u, String v) {}
            record CondAdd(String res, String itype, int bits, String base, TmpOp baseTmp, String delta) {}

            Map<String, SelInfo> sels = new LinkedHashMap<>();
            Map<String, TmpOp> tmps = new LinkedHashMap<>();
            Set<String> consumedSels = new HashSet<>();
            Set<String> consumedTmps = new HashSet<>();
            List<CondAdd> condAdds = new ArrayList<>();
            Boolean polarity = null;

            Pattern pSel = Pattern.compile("^%([\\w.]+)\\s*=\\s*select\\s+i1\\s+%" + Pattern.quote(cond)
                + ",\\s*(i8|i16|i32)\\s+(%[\\w.]+|-?\\d+),\\s*(i8|i16|i32)\\s+(%[\\w.]+|-?\\d+)$");
            Pattern pBin = Pattern.compile("^%([\\w.]+)\\s*=\\s*(add|sub)\\s+(?:(?:nsw|nuw)\\s+)*(i8|i16|i32)\\s+(%[\\w.]+|-?\\d+),\\s*(%[\\w.]+|-?\\d+)$");

            int endIdx = -1;
            int limit = Math.min(instructions.size(), 12);
            for (int k = 1; k < limit; k++) {
                String s = stripMeta(instructions.get(k).strip());
                Matcher ms = pSel.matcher(s);
                if (ms.matches()) {
                    String selName = ms.group(1), t1 = ms.group(2), v1 = ms.group(3), t2 = ms.group(4), v2 = ms.group(5);
                    if (!t1.equals(t2) || valueUseCount(selName) != 1) return 0;
                    boolean onTrue; String delta;
                    if (v2.equals("0")) { onTrue = true; delta = v1; }
                    else if (v1.equals("0")) { onTrue = false; delta = v2; }
                    else return 0;
                    if (polarity == null) polarity = onTrue;
                    else if (polarity != onTrue) return 0;
                    sels.put(selName, new SelInfo(delta, t1, onTrue));
                    continue;
                }
                Matcher mb = pBin.matcher(s);
                if (!mb.matches()) return 0;
                String dst = mb.group(1), op = mb.group(2), itype = mb.group(3), u = mb.group(4), v = mb.group(5);
                String uSel = u.startsWith("%") && sels.containsKey(u.substring(1)) ? u.substring(1) : null;
                String vSel = v.startsWith("%") && sels.containsKey(v.substring(1)) ? v.substring(1) : null;
                if (op.equals("add") && ((uSel != null) ^ (vSel != null))) {
                    String selName = uSel != null ? uSel : vSel;
                    String base = uSel != null ? v : u;
                    SelInfo si = sels.get(selName);
                    if (!si.itype().equals(itype)) return 0;
                    TmpOp baseTmp = null;
                    if (base.startsWith("%") && tmps.containsKey(base.substring(1))) {
                        baseTmp = tmps.get(base.substring(1));
                        if (!baseTmp.itype().equals(itype)) return 0;
                        consumedTmps.add(base.substring(1));
                    }
                    consumedSels.add(selName);
                    condAdds.add(new CondAdd(dst, itype, irTypeBits(itype), base, baseTmp, si.delta()));
                    if (sels.size() == totalUses && consumedSels.size() == totalUses && consumedTmps.size() == tmps.size()) {
                        endIdx = k + 1;
                        break;
                    }
                    continue;
                }
                if (uSel != null || vSel != null || valueUseCount(dst) != 1) return 0;
                tmps.put(dst, new TmpOp(op, itype, u, v));
            }
            if (endIdx < 0 || polarity == null || condAdds.size() != totalUses) return 0;

            Set<String> resNames = new HashSet<>();
            List<String> resHomes = new ArrayList<>();
            for (CondAdd ca : condAdds) {
                String h = durableHomeKey("%" + ca.res());
                if (h == null) return 0;
                resNames.add("%" + ca.res());
                resHomes.add(h);
            }
            for (int i = 0; i < condAdds.size(); i++) {
                CondAdd ca = condAdds.get(i);
                List<String> inputs = ca.baseTmp() != null
                    ? List.of(ca.baseTmp().u(), ca.baseTmp().v(), ca.delta())
                    : List.of(ca.base(), ca.delta());
                for (String inp : inputs) {
                    if (resNames.contains(inp)) return 0;
                    String ih = durableHomeKey(inp);
                    if (ih != null) {
                        for (int j = 0; j < i; j++) {
                            if (ih.equals(resHomes.get(j))) return 0;
                        }
                    }
                }
            }

            if (pred.equals("sgt") && cmpRhs.equals("-1")) { pred = "sge"; cmpRhs = "0"; }
            else if (pred.equals("slt") && cmpRhs.equals("1")) { pred = "sle"; cmpRhs = "0"; }

            String cc = emitIcmpCompare(pred, cmpType, cmpLhs, cmpRhs, argOffsets);
            // Check if the false arm can be completely empty:
            // every condAdd either preserves its own home (baseTmp == null && home(res)==home(base))
            // or is `add(u, v) + delta` with home(res)==home(u) so `+ delta` runs inside the `if`
            // and `+ v` runs ONCE unconditionally after the `if`.
            boolean emptyFalseArm = true;
            for (int i = 0; i < condAdds.size(); i++) {
                CondAdd ca = condAdds.get(i);
                String rh = resHomes.get(i);
                if (ca.baseTmp() == null) {
                    if (!rh.equals(durableHomeKey(ca.base()))) { emptyFalseArm = false; break; }
                } else if (ca.baseTmp().op().equals("add") && rh.equals(durableHomeKey(ca.baseTmp().u()))) {
                    // Check v is not clobbered by any condAdd in this window.
                    String vh = durableHomeKey(ca.baseTmp().v());
                    if (vh != null && resHomes.contains(vh)) { emptyFalseArm = false; break; }
                } else {
                    emptyFalseArm = false; break;
                }
            }
            if (emptyFalseArm) {
                String doneLabel = ".Lcsa_d_" + cond;
                emit("jrl " + (polarity ? invertCond(cc) : cc) + ", " + doneLabel);
                clearComparisonEdgeCaches();
                for (CondAdd ca : condAdds) {
                    String baseOperand = ca.baseTmp() != null ? ca.baseTmp().u() : ca.base();
                    emitBinop(ca.res(), "add", ca.itype(), baseOperand, ca.delta(), argOffsets);
                }
                out.add(doneLabel + ":");
                clearComparisonEdgeCaches();
                for (CondAdd ca : condAdds) {
                    if (ca.baseTmp() != null) {
                        emitBinop(ca.res(), "add", ca.itype(), "%" + ca.res(), ca.baseTmp().v(), argOffsets);
                    }
                }
                clearComparisonEdgeCaches();
                return endIdx;
            }
            String falseLabel = ".Lcsa_f_" + cond;
            String doneLabel = ".Lcsa_d_" + cond;
            emit("jrl " + (polarity ? invertCond(cc) : cc) + ", " + falseLabel);
            clearComparisonEdgeCaches();
            for (CondAdd ca : condAdds) {
                if (ca.baseTmp() != null) {
                    loadToWA(ca.baseTmp().u(), ca.itype(), argOffsets);
                    if (ca.baseTmp().op().equals("add")) emitAddToWA(ca.bits(), ca.baseTmp().v(), ca.itype(), argOffsets);
                    else {
                        loadToXHL(ca.baseTmp().v(), ca.itype(), argOffsets, ca.bits() > 16);
                        emit("sub " + (ca.bits() <= 8 ? "a, l" : ca.bits() <= 16 ? "wa, hl" : "xwa, xhl"));
                        waSlotName = null;
                    }
                    emitAddToWA(ca.bits(), ca.delta(), ca.itype(), argOffsets);
                    storeWAtoSlot(ca.res(), ca.bits());
                } else {
                    emitBinop(ca.res(), "add", ca.itype(), ca.base(), ca.delta(), argOffsets);
                }
            }
            emit("jrl " + doneLabel);
            out.add(falseLabel + ":");
            clearComparisonEdgeCaches();
            for (CondAdd ca : condAdds) {
                if (ca.baseTmp() != null) {
                    emitBinop(ca.res(), ca.baseTmp().op(), ca.itype(), ca.baseTmp().u(), ca.baseTmp().v(), argOffsets);
                } else {
                    String rh = durableHomeKey("%" + ca.res());
                    String bh = durableHomeKey(ca.base());
                    if (rh == null || !rh.equals(bh)) {
                        loadToWA(ca.base(), ca.itype(), argOffsets);
                        storeWAtoSlot(ca.res(), ca.bits());
                    }
                }
            }
            out.add(doneLabel + ":");
            clearComparisonEdgeCaches();
            return endIdx;
        }

        /** Branch-only comparisons joined by AND or select false.
         * Keep the original comparison widths; no speculative range narrowing.
         * Both predicates and the joined value must have exactly one use. Pure
         * single-use arithmetic feeding only the second comparison may sit between
         * the comparisons; it is evaluated only when the first comparison holds.
         * Returns the number of consumed IR instructions, or 0. */
        /** AND (or OR) trees of three or more single-use comparisons feeding one
         *  br: one compare-and-branch per leaf in program order. */
        private static final Pattern PURE_SC_STEP = Pattern.compile(
            "%([\\w.]+)\\s*=\\s*(?:(?:add|sub|and|or|xor|shl|lshr|ashr|zext|sext|trunc)\\s+(?!i1\\b).*|getelementptr\\b.*|load\\s+(?:i8|i16|i32),\\s*ptr\\b.*)");

        private String matchPureShortCircuitStep(String s, Set<String> gapDefined) {
            Matcher m = PURE_SC_STEP.matcher(s);
            if (!m.matches()) return null;
            if (s.contains("load ") && (s.contains("volatile") || s.contains("atomic") || s.contains("inttoptr"))) return null;
            String dst = m.group(1);
            if (valueUseCount(dst) != 1 || deferredCallLoads.containsKey(dst)) return null;
            Matcher refs = Pattern.compile("%([\\w.]+)").matcher(s.substring(s.indexOf('=') + 1));
            while (refs.find()) {
                String u = refs.group(1);
                if (!gapDefined.contains(u) && (xhlOnly.contains(u) || regOnly.contains(u))) return null;
            }
            return dst;
        }

        private boolean cmpOperandsSafeAfterBranch(Matcher c, Set<String> gapDefined) {
            for (int g = 4; g <= 5; g++) {
                String op = c.group(g);
                if (op.startsWith("%")) {
                    String u = op.substring(1);
                    if (!gapDefined.contains(u) && (xhlOnly.contains(u) || regOnly.contains(u))) return false;
                }
            }
            return true;
        }

        int emitComparisonChain(List<String> instructions, Map<String, int[]> argOffsets) {
            if (!Boolean.parseBoolean(System.getProperty("ngpc.comparisonChains", "true"))) return 0;
            Pattern cmp = Pattern.compile("%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?"
                + "(eq|ne|slt|sgt|sle|sge|ult|ugt|ule|uge)\\s+(i8|i16|i32)\\s+(%[\\w.]+|-?\\d+),\\s*(%[\\w.]+|-?\\d+)");
            Pattern selAnd = Pattern.compile("%([\\w.]+)\\s*=\\s*select\\s+i1\\s+%([\\w.]+),\\s*i1\\s+%([\\w.]+),\\s*i1\\s+false");
            Pattern selOr = Pattern.compile("%([\\w.]+)\\s*=\\s*select\\s+i1\\s+%([\\w.]+),\\s*i1\\s+true,\\s*i1\\s+%([\\w.]+)");
            Pattern andI1 = Pattern.compile("%([\\w.]+)\\s*=\\s*and\\s+i1\\s+%([\\w.]+),\\s*%([\\w.]+)");
            Pattern orI1 = Pattern.compile("%([\\w.]+)\\s*=\\s*or\\s+i1\\s+%([\\w.]+),\\s*%([\\w.]+)");
            List<Matcher> leaves = new ArrayList<>();
            List<Integer> leafAt = new ArrayList<>();
            Set<String> values = new HashSet<>(), joins = new HashSet<>(), arith = new LinkedHashSet<>();
            Set<String> consumed = new HashSet<>(), gapDefined = new HashSet<>();
            Boolean isOr = null;
            String last = null;
            int at = 0;
            for (; at < instructions.size() && at < 24; at++) {
                String s = stripMeta(instructions.get(at).strip());
                Matcher c = cmp.matcher(s);
                if (c.matches()) {
                    if (valueUseCount(c.group(1)) != 1) return 0;
                    if (!leaves.isEmpty() && !cmpOperandsSafeAfterBranch(c, gapDefined)) return 0;
                    leaves.add(c); leafAt.add(at); values.add(c.group(1));
                    for (int g = 4; g <= 5; g++) if (c.group(g).startsWith("%")) consumed.add(c.group(g).substring(1));
                    gapDefined.clear();
                    continue;
                }
                Matcher j = null; boolean orJoin = false;
                for (Pattern p : List.of(selAnd, andI1, selOr, orI1)) {
                    Matcher m = p.matcher(s);
                    if (m.matches()) { j = m; orJoin = p == selOr || p == orI1; break; }
                }
                if (j != null) {
                    if (isOr != null && isOr != orJoin) return 0;
                    isOr = orJoin;
                    if (valueUseCount(j.group(1)) != 1 || !values.contains(j.group(2)) || !values.contains(j.group(3))
                            || j.group(2).equals(j.group(3))) return 0;
                    if (!consumed.add("join:" + j.group(2)) || !consumed.add("join:" + j.group(3))) return 0;
                    values.add(j.group(1)); joins.add(j.group(1)); last = j.group(1);
                    continue;
                }
                if (!leaves.isEmpty()) {
                    String pureDst = matchPureShortCircuitStep(s, gapDefined);
                    if (pureDst != null) {
                        arith.add(pureDst);
                        gapDefined.add(pureDst);
                        Matcher refs = Pattern.compile("%([\\w.]+)").matcher(s.substring(s.indexOf('=') + 1));
                        while (refs.find()) consumed.add(refs.group(1));
                        continue;
                    }
                }
                break;
            }
            if (leaves.size() < 3 || last == null || isOr == null || at >= instructions.size()) return 0;
            if (joins.size() != leaves.size() - 1) return 0;
            for (String v : values) if (!v.equals(last) && !consumed.contains("join:" + v)) return 0;
            for (String v : arith) if (!consumed.contains(v)) return 0;
            if (leafAt.get(0) != 0) return 0;
            Matcher branch = Pattern.compile("br\\s+i1\\s+%" + Pattern.quote(last)
                + ",\\s*label\\s+%([\\w.]+),\\s*label\\s+%([\\w.]+)").matcher(stripMeta(instructions.get(at).strip()));
            if (!branch.matches()) return 0;
            String fallTarget = isOr ? branch.group(2) : branch.group(1);
            String shortTarget = isOr ? branch.group(1) : branch.group(2);
            List<PhiCopy> shortPhis = phiCopiesForEdge(currentBlock.label(), shortTarget);
            String shortDest = shortPhis.isEmpty() ? bbPrefix + shortTarget
                : bbPrefix + (isOr ? "cmp_true_" : "cmp_false_") + (phiEdgeLabelCtr++);
            int leaf = 0;
            for (int k = 0; k < at; k++) {
                if (k > 0) currentInstrIndex += 1;
                String s = stripMeta(instructions.get(k).strip());
                if (leaf < leaves.size() && leafAt.get(leaf) == k) {
                    Matcher c = leaves.get(leaf++);
                    String cc = emitIcmpCompare(c.group(2), c.group(3), c.group(4), c.group(5), argOffsets);
                    emit("jrl " + (isOr ? cc : invertCond(cc)) + ", " + shortDest);
                    clearComparisonEdgeCaches();
                } else if (PURE_SC_STEP.matcher(s).matches()) {
                    translateInstr(instructions.get(k), argOffsets);
                }
            }
            currentInstrIndex += 1;
            clearComparisonEdgeCaches();
            emitPhiCopiesForEdge(currentBlock.label(), fallTarget,
                phiCopiesForEdge(currentBlock.label(), fallTarget), argOffsets);
            emit("jrl " + bbPrefix + fallTarget);
            if (!shortPhis.isEmpty()) {
                out.add(shortDest + ":");
                clearComparisonEdgeCaches();
                emitPhiCopiesForEdge(currentBlock.label(), shortTarget, shortPhis, argOffsets);
                emit("jrl " + bbPrefix + shortTarget);
            }
            clearComparisonEdgeCaches();
            return at + 1;
        }

        int emitComparisonConjunction(List<String> instructions, Map<String, int[]> argOffsets) {
            if (!Boolean.parseBoolean(System.getProperty("ngpc.comparisonConjunctions", "true"))) return 0;
            if (instructions.size() < 4) return 0;
            Pattern pattern = Pattern.compile("%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?"
                + "(eq|ne|slt|sgt|sle|sge|ult|ugt|ule|uge)\\s+(i8|i16|i32)\\s+(%[\\w.]+|-?\\d+),\\s*(%[\\w.]+|-?\\d+)");
            Matcher first = pattern.matcher(stripMeta(instructions.get(0).strip()));
            if (!first.matches() || valueUseCount(first.group(1)) != 1) return 0;
            Set<String> between = new LinkedHashSet<>();
            int at = 1;
            for (; at < instructions.size() && at <= 6; at++) {
                String stepDst = matchPureShortCircuitStep(stripMeta(instructions.get(at).strip()), between);
                if (stepDst == null) break;
                between.add(stepDst);
            }
            if (at + 2 >= instructions.size()) return 0;
            Matcher second = pattern.matcher(stripMeta(instructions.get(at).strip()));
            if (!second.matches() || valueUseCount(second.group(1)) != 1
                    || !cmpOperandsSafeAfterBranch(second, between)) return 0;
            // Every skipped value must be consumed by the second comparison (or by a
            // later skipped value), never by anything outside the fused window.
            Set<String> consumers = new HashSet<>();
            for (int k = 1; k <= at; k++) {
                String text = stripMeta(instructions.get(k).strip());
                String rhs = text.substring(text.indexOf('=') + 1);
                for (String name : between)
                    if (Pattern.compile("%" + Pattern.quote(name) + "(?![\\w.])").matcher(rhs).find()) consumers.add(name);
            }
            if (!consumers.containsAll(between)) return 0;
            String joined = stripMeta(instructions.get(at + 1).strip());
            String fQ = Pattern.quote(first.group(1)), sQ = Pattern.quote(second.group(1));
            Matcher selectAnd = Pattern.compile("%([\\w.]+)\\s*=\\s*select\\s+i1\\s+%"
                + fQ + ",\\s*i1\\s+%" + sQ + ",\\s*i1\\s+false").matcher(joined);
            Matcher and = Pattern.compile("%([\\w.]+)\\s*=\\s*and\\s+i1\\s+(?:%" + fQ + ",\\s*%" + sQ + "|%" + sQ + ",\\s*%" + fQ + ")").matcher(joined);
            Matcher selectOr = Pattern.compile("%([\\w.]+)\\s*=\\s*select\\s+i1\\s+%"
                + fQ + ",\\s*i1\\s+true,\\s*i1\\s+%" + sQ).matcher(joined);
            Matcher or = Pattern.compile("%([\\w.]+)\\s*=\\s*or\\s+i1\\s+(?:%" + fQ + ",\\s*%" + sQ + "|%" + sQ + ",\\s*%" + fQ + ")").matcher(joined);
            String name;
            boolean isOr = false;
            if (selectAnd.matches()) name = selectAnd.group(1);
            else if (and.matches()) name = and.group(1);
            else if (selectOr.matches()) { name = selectOr.group(1); isOr = true; }
            else if (or.matches()) { name = or.group(1); isOr = true; }
            else return 0;
            Matcher branch = Pattern.compile("br\\s+i1\\s+%" + Pattern.quote(name)
                + ",\\s*label\\s+%([\\w.]+),\\s*label\\s+%([\\w.]+)")
                .matcher(stripMeta(instructions.get(at + 2).strip()));
            if (!branch.matches() || valueUseCount(name) != 1) return 0;
            String fallTarget = isOr ? branch.group(2) : branch.group(1);
            String shortTarget = isOr ? branch.group(1) : branch.group(2);
            List<PhiCopy> shortPhis = phiCopiesForEdge(currentBlock.label(), shortTarget);
            String shortDest = shortPhis.isEmpty() ? bbPrefix + shortTarget
                : bbPrefix + (isOr ? "cmp_true_" : "cmp_false_") + (phiEdgeLabelCtr++);
            String cc = emitIcmpCompare(first.group(2), first.group(3), first.group(4), first.group(5), argOffsets);
            emit("jrl " + (isOr ? cc : invertCond(cc)) + ", " + shortDest);
            clearComparisonEdgeCaches();
            for (int k = 1; k < at; k++) {
                currentInstrIndex += 1;
                translateInstr(instructions.get(k), argOffsets);
            }
            currentInstrIndex += 1;
            cc = emitIcmpCompare(second.group(2), second.group(3), second.group(4), second.group(5), argOffsets);
            emit("jrl " + (isOr ? cc : invertCond(cc)) + ", " + shortDest);
            clearComparisonEdgeCaches();
            emitPhiCopiesForEdge(currentBlock.label(), fallTarget,
                phiCopiesForEdge(currentBlock.label(), fallTarget), argOffsets);
            emit("jrl " + bbPrefix + fallTarget);
            if (!shortPhis.isEmpty()) {
                out.add(shortDest + ":");
                clearComparisonEdgeCaches();
                emitPhiCopiesForEdge(currentBlock.label(), shortTarget, shortPhis, argOffsets);
                emit("jrl " + bbPrefix + shortTarget);
            }
            clearComparisonEdgeCaches();
            return at + 3;
        }

        private int emitMaterializedBoolBranch(List<String> instructions, Map<String, int[]> argOffsets) {
            if (!Boolean.parseBoolean(System.getProperty("ngpc.comparisonConjunctions", "true"))) return 0;
            if (instructions.size() < 3) return 0;
            Pattern cmpPat = Pattern.compile("%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?"
                + "(eq|ne|slt|sgt|sle|sge|ult|ugt|ule|uge)\\s+(i8|i16|i32)\\s+(%[\\w.]+|-?\\d+),\\s*(%[\\w.]+|-?\\d+)");
            Set<String> between = new LinkedHashSet<>();
            int at = 0;
            for (; at < instructions.size() && at <= 6; at++) {
                String line = stripMeta(instructions.get(at).strip());
                if (cmpPat.matcher(line).matches()) break;
                String stepDst = matchPureShortCircuitStep(line, between);
                if (stepDst == null) return 0;
                between.add(stepDst);
            }
            if (at + 2 >= instructions.size()) return 0;
            Matcher second = cmpPat.matcher(stripMeta(instructions.get(at).strip()));
            if (!second.matches() || valueUseCount(second.group(1)) != 1
                    || !cmpOperandsSafeAfterBranch(second, between)) return 0;
            Set<String> consumers = new HashSet<>();
            for (int k = 0; k <= at; k++) {
                String text = stripMeta(instructions.get(k).strip());
                String rhs = text.substring(text.indexOf('=') + 1);
                for (String name : between)
                    if (Pattern.compile("%" + Pattern.quote(name) + "(?![\\w.])").matcher(rhs).find()) consumers.add(name);
            }
            if (!consumers.containsAll(between)) return 0;
            String joined = stripMeta(instructions.get(at + 1).strip());
            String sName = Pattern.quote(second.group(1));
            Matcher mSelAnd = Pattern.compile("%([\\w.]+)\\s*=\\s*select\\s+i1\\s+%([\\w.]+),\\s*i1\\s+%" + sName + ",\\s*i1\\s+false").matcher(joined);
            Matcher mAnd    = Pattern.compile("%([\\w.]+)\\s*=\\s*and\\s+i1\\s+(?:%([\\w.]+),\\s*%" + sName + "|%" + sName + ",\\s*%([\\w.]+))").matcher(joined);
            Matcher mSelOr  = Pattern.compile("%([\\w.]+)\\s*=\\s*select\\s+i1\\s+%([\\w.]+),\\s*i1\\s+true,\\s*i1\\s+%" + sName).matcher(joined);
            Matcher mOr     = Pattern.compile("%([\\w.]+)\\s*=\\s*or\\s+i1\\s+(?:%([\\w.]+),\\s*%" + sName + "|%" + sName + ",\\s*%([\\w.]+))").matcher(joined);
            String name, firstVar;
            boolean isOr = false;
            if (mSelAnd.matches()) { name = mSelAnd.group(1); firstVar = mSelAnd.group(2); }
            else if (mAnd.matches()) { name = mAnd.group(1); firstVar = mAnd.group(2) != null ? mAnd.group(2) : mAnd.group(3); }
            else if (mSelOr.matches()) { name = mSelOr.group(1); firstVar = mSelOr.group(2); isOr = true; }
            else if (mOr.matches()) { name = mOr.group(1); firstVar = mOr.group(2) != null ? mOr.group(2) : mOr.group(3); isOr = true; }
            else return 0;
            if (firstVar.equals(second.group(1)) || between.contains(firstVar)) return 0;
            if (waSlotName != null && regOnly.contains(waSlotName) && !waSlotName.equals(firstVar)) return 0;
            if (valueUseCount(name) != 1) return 0;
            Matcher branch = Pattern.compile("br\\s+i1\\s+%" + Pattern.quote(name)
                + ",\\s*label\\s+%([\\w.]+),\\s*label\\s+%([\\w.]+)")
                .matcher(stripMeta(instructions.get(at + 2).strip()));
            if (!branch.matches()) return 0;
            String fallTarget = isOr ? branch.group(2) : branch.group(1);
            String shortTarget = isOr ? branch.group(1) : branch.group(2);
            List<PhiCopy> shortPhis = phiCopiesForEdge(currentBlock.label(), shortTarget);
            String shortDest = shortPhis.isEmpty() ? bbPrefix + shortTarget
                : bbPrefix + (isOr ? "cmp_true_" : "cmp_false_") + (phiEdgeLabelCtr++);
            loadToWA("%" + firstVar, "i1", argOffsets);
            emit("or a, a");
            emit("jrl " + (isOr ? "NZ" : "Z") + ", " + shortDest);
            clearComparisonEdgeCaches();
            for (int k = 0; k < at; k++) {
                if (k > 0) currentInstrIndex += 1;
                translateInstr(instructions.get(k), argOffsets);
            }
            if (at > 0) currentInstrIndex += 1;
            String cc = emitIcmpCompare(second.group(2), second.group(3), second.group(4), second.group(5), argOffsets);
            emit("jrl " + (isOr ? cc : invertCond(cc)) + ", " + shortDest);
            clearComparisonEdgeCaches();
            emitPhiCopiesForEdge(currentBlock.label(), fallTarget,
                phiCopiesForEdge(currentBlock.label(), fallTarget), argOffsets);
            emit("jrl " + bbPrefix + fallTarget);
            if (!shortPhis.isEmpty()) {
                out.add(shortDest + ":");
                clearComparisonEdgeCaches();
                emitPhiCopiesForEdge(currentBlock.label(), shortTarget, shortPhis, argOffsets);
                emit("jrl " + bbPrefix + shortTarget);
            }
            clearComparisonEdgeCaches();
            return at + 3;
        }

        private void clearComparisonEdgeCaches() {
            waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
            bcLive = null; deLive = null; ixLive = null; iyLive = null; izLive = null;
            booleanAndLeftInL = null;
        }

        /** Fuse adjacent single-use icmp/br without exposing flags across another IR instruction. */
        boolean emitImmediateComparisonBranch(String comparison, String branch,
                                               Map<String, int[]> argOffsets) {
            if (!comparison.contains("icmp")) return false;
            Matcher cmp = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?"
                + "(eq|ne|slt|sgt|sle|sge|ult|ugt|ule|uge)\\s+(i8|i16|i32|ptr)"
                + "\\s+(%?\\S+),\\s*(%?\\S+)").matcher(stripMeta(comparison.strip()));
            if (!cmp.matches()) return false;
            if (cmp.group(3).equals("ptr") && (!Set.of("eq", "ne").contains(cmp.group(2))
                    || !(cmp.group(4).equals("null") || cmp.group(5).equals("null")))) return false;
            Matcher br = Pattern.compile(
                "br\\s+i1\\s+%([^\\s,]+),\\s*label\\s+%([\\w.]+),\\s*label\\s+%([\\w.]+)")
                .matcher(stripMeta(branch.strip()));
            if (!br.matches() || !cmp.group(1).equals(br.group(1))
                    || valueUseCount(cmp.group(1)) != 1) return false;
            String cc;
            if (cmp.group(3).equals("i8") && Set.of("eq", "ne").contains(cmp.group(2))
                    && parseImmediate(cmp.group(5)).orElse(-1) == 0) {
                // Test only A: branch-only byte producers need not normalize W.
                boolean resident = cmp.group(4).equals("%" + waSlotName);
                loadToWA(cmp.group(4), "i8", argOffsets);
                String last = out.isEmpty() ? "" : out.get(out.size() - 1).strip();
                if (!resident || !last.matches("(?:and|or|xor|add|sub) a, .+|(?:inc|dec) \\d+, a"))
                    emit("or a, a");
                waSlotName = null;
                cc = cmp.group(2).equals("eq") ? "Z" : "NZ";
            } else {
                boolean nullLeft = cmp.group(3).equals("ptr") && cmp.group(4).equals("null");
                cc = emitIcmpCompare(cmp.group(2), cmp.group(3),
                    nullLeft ? cmp.group(5) : cmp.group(4), nullLeft ? "null" : cmp.group(5), argOffsets);
            }
            emitFlagCondBr(cc, br.group(2), br.group(3), argOffsets);
            return true;
        }

        /** A private byte used only by a byte store (optionally through byte immediate arithmetic). */
        boolean isByteOnlyStoreValue(String name) {
            if (!regOnly.contains(name) || currentBlock == null || currentInstrIndex < 0
                    || valueUseCount(name) != 1) return false;
            int next = currentInstrIndex + 1;
            List<String> instructions = currentBlock.instrs();
            if (next >= instructions.size()) return false;
            String input = name;
            Matcher operation = Pattern.compile("%([\\w.]+)\\s*=\\s*(?:add|sub|and|or|xor)\\s+"
                + "(?:(?:nuw|nsw|disjoint)\\s+)*i8\\s+%" + Pattern.quote(name) + ",\\s*-?\\d+")
                .matcher(stripMeta(instructions.get(next).strip()));
            if (operation.matches()) {
                input = operation.group(1);
                if (!regOnly.contains(input) || valueUseCount(input) != 1) return false;
                next++;
            }
            return next < instructions.size() && stripMeta(instructions.get(next).strip()).matches(
                "store\\s+(?:volatile\\s+)?i8\\s+%" + Pattern.quote(input) + ",\\s*ptr\\s+.+");
        }

        /** Only omit normalization for private byte values consumed by an immediate zero branch. */
        boolean isBranchOnlyByteValue(String name) {
            if (!regOnly.contains(name) || currentBlock == null || currentInstrIndex < 0
                    || valueUseCount(name) != 1) return false;
            int next = currentInstrIndex + 1;
            List<String> instructions = currentBlock.instrs();
            if (next >= instructions.size()) return false;
            String input = name;
            Matcher mask = Pattern.compile("%([\\w.]+)\\s*=\\s*and\\s+i8\\s+%"
                + Pattern.quote(name) + ",\\s*(-?\\d+)")
                .matcher(stripMeta(instructions.get(next).strip()));
            if (mask.matches()) {
                input = mask.group(1);
                if (!regOnly.contains(input) || valueUseCount(input) != 1) return false;
                next++;
            }
            if (next + 1 >= instructions.size()) return false;
            Matcher cmp = Pattern.compile("%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?"
                + "(?:eq|ne)\\s+i8\\s+%" + Pattern.quote(input) + ",\\s*0")
                .matcher(stripMeta(instructions.get(next).strip()));
            if (!cmp.matches() || valueUseCount(cmp.group(1)) != 1) return false;
            String after = stripMeta(instructions.get(next + 1).strip());
            if (after.matches("br\\s+i1\\s+%" + Pattern.quote(cmp.group(1)) + ",\\s*label\\s+%[\\w.]+,\\s*label\\s+%[\\w.]+"))
                return true;
            if (next + 3 < instructions.size() && after.matches("%[\\w.]+\\s*=\\s*icmp\\s+.*")) {
                String join = stripMeta(instructions.get(next + 2).strip());
                Matcher jm = Pattern.compile("%([\\w.]+)\\s*=\\s*(?:select\\s+i1\\s+|(?:and|or)\\s+i1\\s+)%"
                    + Pattern.quote(cmp.group(1)) + "(?![\\w.]).*").matcher(join);
                if (jm.matches() && valueUseCount(jm.group(1)) == 1
                        && stripMeta(instructions.get(next + 3).strip()).matches("br\\s+i1\\s+%"
                            + Pattern.quote(jm.group(1)) + ",\\s*label\\s+%[\\w.]+,\\s*label\\s+%[\\w.]+"))
                    return true;
            }
            return false;
        }

        /** Fuse adjacent single-use scalar icmp/select, preserving live WA operands before comparing. */
        boolean emitImmediateComparisonSelect(String comparison, String select,
                                               Map<String, int[]> argOffsets) {
            if (!comparison.contains("icmp")) return false;
            Matcher cmp = Pattern.compile("%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?"
                + "(eq|ne|slt|sgt|sle|sge|ult|ugt|ule|uge)\\s+(i8|i16|i32)\\s+(%?\\S+),\\s*(%?\\S+)")
                .matcher(stripMeta(comparison.strip()));
            Matcher sel = Pattern.compile("%([\\w.]+)\\s*=\\s*select\\s+i1\\s+%([\\w.]+),\\s*"
                + "(i1|i8|i16|i32)\\s+(%?\\S+),\\s*(i1|i8|i16|i32)\\s+(%?\\S+)")
                .matcher(stripMeta(select.strip()));
            if (!cmp.matches() || !sel.matches() || !cmp.group(1).equals(sel.group(2))
                    || !sel.group(3).equals(sel.group(5)) || valueUseCount(cmp.group(1)) != 1) return false;
            String trueV = sel.group(4), falseV = sel.group(6), type = sel.group(3);
            boolean saveTrue = trueV.startsWith("%") && regOnly.contains(trueV.substring(1));
            boolean saveFalse = falseV.startsWith("%") && regOnly.contains(falseV.substring(1));
            // An XHL-only pointer or an unresident regOnly operand cannot be recovered after cp.
            for (String value : List.of(trueV, falseV)) {
                if (value.startsWith("%") && (xhlOnly.contains(value.substring(1))
                        || regOnly.contains(value.substring(1)) && !value.substring(1).equals(waSlotName)))
                    return false;
            }
            if (saveTrue || saveFalse) {
                if (!slots.containsKey(SELSPILL_SLOT)) return false;
                int off = slots.get(SELSPILL_SLOT)[0];
                emit("ld (xsp+" + off + "), " + (irTypeBits(type) <= 16 ? "wa" : "xwa"));
                if (saveTrue) trueV = "%" + SELSPILL_SLOT;
                if (saveFalse) falseV = "%" + SELSPILL_SLOT;
            }
            String cc = emitIcmpCompare(cmp.group(2), cmp.group(3), cmp.group(4), cmp.group(5), argOffsets);
            String skip = ".Lsel_f_" + sel.group(1), done = ".Lsel_d_" + sel.group(1);
            // CP leaves its left operand in WA. When it is a selected arm of the same
            // width, keep it as the default and only load the other arm when needed.
            boolean keepTrue = type.equals(cmp.group(3)) && sel.group(4).equals(cmp.group(4));
            boolean keepFalse = type.equals(cmp.group(3)) && sel.group(6).equals(cmp.group(4));
            if (keepTrue || keepFalse) {
                if (!(keepTrue && keepFalse)) {
                    emit("jrl " + (keepTrue ? cc : invertCond(cc)) + ", " + done);
                    waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
                    loadToWA(keepTrue ? falseV : trueV, type, argOffsets);
                }
                out.add(done + ":");
                waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
                storeWAtoSlot(sel.group(1), irTypeBits(type));
                return true;
            }
            emit("jrl " + invertCond(cc) + ", " + skip);
            loadToWA(trueV, type, argOffsets);
            emit("jrl " + done);
            out.add(skip + ":");
            // False-arm residency must not inherit writes made only by the true arm.
            waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
            bcLive = null; deLive = null; ixLive = null; iyLive = null; izLive = null;
            loadToWA(falseV, type, argOffsets);
            out.add(done + ":");
            waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
            storeWAtoSlot(sel.group(1), irTypeBits(type));
            return true;
        }

        boolean isFirstOfImmediateBooleanAnd(String name) {
            if (currentBlock == null || currentInstrIndex < 0
                    || currentInstrIndex + 2 >= currentBlock.instrs().size()
                    || valueUseCount(name) != 1) return false;
            String next = currentBlock.instrs().get(currentInstrIndex + 1).strip();
            Matcher nextCmp = Pattern.compile(
                "%([^\\s,=]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?"
                + "(?:eq|ne|slt|sgt|sle|sge|ult|ugt|ule|uge)\\s+\\S+\\s+%?\\S+,\\s*(%?\\S+)")
                .matcher(next);
            if (!nextCmp.matches() || parseImmediate(nextCmp.group(2)).isEmpty()) return false;
            String select = currentBlock.instrs().get(currentInstrIndex + 2).strip();
            return select.matches("%[^\\s,=]+\\s*=\\s*select\\s+i1\\s+%"
                + Pattern.quote(name) + ",\\s*i1\\s+%" + Pattern.quote(nextCmp.group(1))
                + ",\\s*i1\\s+false");
        }

        int valueUseCount(String name) {
            String needle = "%" + name;
            int nlen = needle.length();
            int count = 0;
            for (BasicBlock block : parseBody()) {
                for (String instr : block.instrs()) {
                    int eq = instr.indexOf('=');
                    int pos = eq >= 0 ? eq + 1 : 0;
                    int len = instr.length();
                    while ((pos = instr.indexOf(needle, pos)) >= 0) {
                        int after = pos + nlen;
                        if (after >= len || !(Character.isLetterOrDigit(instr.charAt(after))
                                || instr.charAt(after) == '_' || instr.charAt(after) == '.')) {
                            count++;
                        }
                        pos = after;
                    }
                }
            }
            return count;
        }

        /** Number of uses of every SSA name in the current body (the defining
         * left-hand side does not count). Scans the body once; callers that
         * query many names should hold on to the result. */
        Map<String, Integer> useCounts() {
            Map<String, Integer> counts = new HashMap<>();
            for (BasicBlock block : parseBody()) {
                for (String instr : block.instrs()) {
                    int eq = instr.indexOf('=');
                    int len = instr.length();
                    int pos = eq >= 0 ? eq + 1 : 0;
                    while ((pos = instr.indexOf('%', pos)) >= 0) {
                        int end = pos + 1;
                        while (end < len && (Character.isLetterOrDigit(instr.charAt(end))
                                || instr.charAt(end) == '_' || instr.charAt(end) == '.')) end++;
                        if (end > pos + 1) counts.merge(instr.substring(pos + 1, end), 1, Integer::sum);
                        pos = end;
                    }
                }
            }
            return counts;
        }

        /** Replace pure constant definitions with their immediate value before
         * allocation. No loads, calls, PHIs or escaping local addresses are
         * rematerialized. Constant global byte GEPs preserve symbol spelling. */
        void rematerializeConstants() {
            if (isRawAsm || isInterrupt || experimentalRegisterAllocation) return;
            if (func.body().stream().anyMatch(s -> s.contains("asm "))) return;
            Map<String, String> aliases = new LinkedHashMap<>();
            List<String> rewritten = new ArrayList<>();
            Pattern binary = Pattern.compile("%([\\w.]+)\\s*=\\s*(add|sub|mul|and|or|xor|shl|lshr|ashr)\\s+i(8|16|32)\\s+(-?\\d+),\\s*(-?\\d+)");
            Pattern gep = Pattern.compile("%([\\w.]+)\\s*=\\s*getelementptr\\s+i8,\\s*ptr\\s+@([\\w.$]+),\\s*i32\\s+(-?\\d+)");
            for (String raw : func.body()) {
                // Do not substitute inside inline assembly strings or metadata.
                if (raw.contains("asm ") || raw.strip().startsWith("define ") || raw.strip().startsWith(";")) {
                    rewritten.add(raw); continue;
                }
                String line = substituteAliases(raw, aliases);
                String core = stripMeta(line.strip());
                Matcher b = binary.matcher(core), g = gep.matcher(core);
                if (b.matches()) {
                    int bits = Integer.parseInt(b.group(3)); long mask = (1L << bits) - 1;
                    long left = Long.parseLong(b.group(4)) & mask, right = Long.parseLong(b.group(5)) & mask;
                    String op = b.group(2);
                    if (op.matches("shl|lshr|ashr") && right >= bits) { rewritten.add(line); continue; }
                    long value = switch (op) {
                        case "add" -> left + right; case "sub" -> left - right; case "mul" -> left * right;
                        case "and" -> left & right; case "or" -> left | right; case "xor" -> left ^ right;
                        case "shl" -> left << right; case "lshr" -> left >>> right;
                        default -> ((left << (64 - bits)) >> (64 - bits)) >> right;
                    };
                    aliases.put("%" + b.group(1), Long.toString(value & mask));
                    continue;
                }
                if (g.matches()) {
                    aliases.put("%" + g.group(1), "getelementptr (i8, ptr @" + g.group(2) + ", i32 " + g.group(3) + ")");
                    continue;
                }
                rewritten.add(line);
            }
            // PHI operands may reference a later textual block. Apply the final
            // aliases there too, without touching definition names or labels.
            List<String> finalBody = new ArrayList<>();
            for (String line : rewritten) {
                finalBody.add(line.strip().startsWith("define ") || line.strip().endsWith(":")
                    || line.strip().startsWith(";") ? line : substituteAliases(line, aliases));
            }
            func.body().clear(); func.body().addAll(finalBody);
        }

        /** Move a pure, single-use comparison next to its branch/select within
         * one block. Never cross calls, memory, PHIs, or another control effect.
         * SSA operands are immutable; classification runs after this scheduling. */
        void combineChainedSameTypeGeps() {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation) return;
            Pattern pGep = Pattern.compile(
                "^%([\\w.]+)\\s*=\\s*getelementptr\\s+((?:(?:inbounds|nuw|nusw)\\s+)*)(i8|i16|i32),\\s*ptr\\s+(.+?),\\s*i32\\s+%([\\w.]+)$");
            Pattern pConstGep = Pattern.compile(
                "^%([\\w.]+)\\s*=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*(i8|i16|i32),\\s*ptr\\s+%([\\w.]+),\\s*i(?:32|64)\\s+(-?\\d+)$");
            Pattern pZext16 = Pattern.compile("^%([\\w.]+)\\s*=\\s*zext\\s+(?:nneg\\s+)?i16\\s+%([\\w.]+)\\s+to\\s+i32$");
            Map<String, Map<String, Long>> guardedBlockBounds = computeGuardedBlockBounds();
            List<String> body = new ArrayList<>(func.body());
            boolean changed = true;
            int idCtr = 0;
            while (changed) {
                changed = false;
                Map<String, Integer> useCounts = new HashMap<>();
                Pattern pTok = Pattern.compile("%([\\w.]+)");
                for (String raw : body) {
                    String s = stripMeta(raw.strip());
                    String rhs = s.contains("=") && !s.startsWith("store ") ? s.substring(s.indexOf('=') + 1) : s;
                    Matcher mt = pTok.matcher(rhs);
                    while (mt.find()) useCounts.merge(mt.group(1), 1, Integer::sum);
                }
                String curLbl = "0";
                Map<String, String> zextSrc = new HashMap<>();
                Map<String, Long> localBounds = new HashMap<>(guardedBlockBounds.getOrDefault(curLbl, Map.of()));
                for (int i = 0; i < body.size(); i++) {
                    String raw = body.get(i);
                    String st = raw.strip();
                    if (st.matches("^[\\w.$]+:.*") && !st.startsWith(";")) {
                        curLbl = st.substring(0, st.indexOf(':'));
                        localBounds = new HashMap<>(guardedBlockBounds.getOrDefault(curLbl, Map.of()));
                        zextSrc.clear();
                        continue;
                    }
                    String s = stripMeta(st);
                    updateLocal16Bounds(s, localBounds);
                    Matcher mz = pZext16.matcher(s);
                    if (mz.matches()) zextSrc.put(mz.group(1), mz.group(2));
                    Matcher m1 = pGep.matcher(s);
                    if (!m1.matches()) continue;
                    String p1 = m1.group(1), flags1 = m1.group(2), ty1 = m1.group(3), base1 = m1.group(4), idx1 = m1.group(5);
                    if (useCounts.getOrDefault(p1, 0) != 1) continue;
                    int j = -1;
                    Matcher m2 = null;
                    Matcher mConst = null;
                    for (int k = i + 1; k < body.size(); k++) {
                        String kt = body.get(k).strip();
                        if (kt.matches("^[\\w.$]+:.*") && !kt.startsWith(";")) break;
                        String ks = stripMeta(kt);
                        updateLocal16Bounds(ks, localBounds);
                        Matcher mzk = pZext16.matcher(ks);
                        if (mzk.matches()) zextSrc.put(mzk.group(1), mzk.group(2));
                        if (!ks.contains("%" + p1)) continue;
                        Matcher mk = pGep.matcher(ks);
                        if (mk.matches() && mk.group(3).equals(ty1) && mk.group(4).equals("%" + p1)) {
                            j = k; m2 = mk;
                        } else if (ty1.equals("i8")) {
                            Matcher mc = pConstGep.matcher(ks);
                            if (mc.matches() && mc.group(3).equals(p1)) {
                                Matcher mb = PATTERN_INTTOPTR_LIT.matcher(base1.trim());
                                if (mb.matches()) { j = k; mConst = mc; }
                            }
                        }
                        break;
                    }
                    if (j >= 0 && mConst != null) {
                        Matcher mb = PATTERN_INTTOPTR_LIT.matcher(base1.trim());
                        if (mb.matches()) {
                            long baseAddr = Long.parseLong(mb.group(1));
                            long off = Long.parseLong(mConst.group(4)) * irTypeBytes(mConst.group(2));
                            long newBase = baseAddr + off;
                            if (newBase >= 0 && newBase <= 0xFFFFFFFFL) {
                                String indent = raw.substring(0, raw.indexOf('%'));
                                body.set(j, indent + "%" + mConst.group(1) + " = getelementptr " + flags1
                                    + "i8, ptr inttoptr (i32 " + newBase + " to ptr), i32 %" + idx1);
                                body.remove(i);
                                changed = true;
                                break;
                            }
                        }
                    }
                    if (j < 0 || m2 == null) continue;
                    String p2 = m2.group(1), idx2 = m2.group(5);
                    String z1 = zextSrc.get(idx1), z2 = zextSrc.get(idx2);
                    Long b1 = z1 != null ? localBounds.get(z1) : null;
                    Long b2 = z2 != null ? localBounds.get(z2) : null;
                    String indent = raw.substring(0, raw.indexOf('%'));
                    if (z1 != null && z2 != null && b1 != null && b2 != null && b1 >= 0 && b2 >= 0 && b1 + b2 <= 0xFFFFL) {
                        String sum16 = "__gsum16_" + (idCtr++);
                        String sum32 = "__gsum32_" + (idCtr++);
                        body.set(j, indent + "%" + p2 + " = getelementptr " + flags1 + ty1 + ", ptr " + base1 + ", i32 %" + sum32);
                        body.add(j, indent + "%" + sum32 + " = zext i16 %" + sum16 + " to i32");
                        body.add(j, indent + "%" + sum16 + " = add nuw i16 %" + z1 + ", %" + z2);
                        body.remove(i);
                        if (useCounts.getOrDefault(idx1, 0) == 1) removeDefLine(body, idx1);
                        if (useCounts.getOrDefault(idx2, 0) == 1) removeDefLine(body, idx2);
                    } else {
                        String sum32 = "__gsum32_" + (idCtr++);
                        body.set(j, indent + "%" + p2 + " = getelementptr " + flags1 + ty1 + ", ptr " + base1 + ", i32 %" + sum32);
                        body.add(j, indent + "%" + sum32 + " = add i32 %" + idx1 + ", %" + idx2);
                        body.remove(i);
                    }
                    changed = true;
                    break;
                }
            }
            if (!body.equals(func.body())) {
                func.body().clear();
                func.body().addAll(body);
                parsedBlocks = null;
            }
        }

        private void removeDefLine(List<String> body, String varName) {
            Pattern p = Pattern.compile("^\\s*%" + Pattern.quote(varName) + "\\s*=.*");
            for (int i = 0; i < body.size(); i++) {
                if (p.matcher(body.get(i)).matches()) { body.remove(i); return; }
            }
        }

        private void updateLocal16Bounds(String s, Map<String, Long> bounds) {
            Matcher ma = Pattern.compile("^%([\\w.]+)\\s*=\\s*and\\s+i16\\s+%([\\w.]+),\\s*(-?\\d+)$").matcher(s);
            if (ma.matches()) {
                long mask = Long.parseLong(ma.group(3)) & 0xFFFFL;
                Long sb = bounds.get(ma.group(2));
                bounds.put(ma.group(1), sb != null ? Math.min(sb, mask) : mask);
                return;
            }
            Matcher ms = Pattern.compile("^%([\\w.]+)\\s*=\\s*shl\\s+(?:(?:nsw|nuw)\\s+)*i16\\s+%([\\w.]+),\\s*(\\d+)$").matcher(s);
            if (ms.matches()) {
                int sh = Integer.parseInt(ms.group(3));
                Long sb = bounds.get(ms.group(2));
                if (sb != null && sh >= 0 && sh < 16 && (sb << sh) <= 0xFFFFL) bounds.put(ms.group(1), sb << sh);
                return;
            }
            Matcher madd = Pattern.compile("^%([\\w.]+)\\s*=\\s*add\\s+(?:(?:nsw|nuw)\\s+)*i16\\s+%([\\w.]+),\\s*%([\\w.]+)$").matcher(s);
            if (madd.matches()) {
                Long b1 = bounds.get(madd.group(2)), b2 = bounds.get(madd.group(3));
                if (b1 != null && b2 != null && b1 + b2 <= 0xFFFFL) bounds.put(madd.group(1), b1 + b2);
            }
        }

        private Map<String, Map<String, Long>> computeGuardedBlockBounds() {
            Map<String, Map<String, Long>> result = new HashMap<>();
            List<BasicBlock> bbs = parseBody();
            Map<String, Integer> predCount = new HashMap<>();
            for (BasicBlock bb : bbs) {
                for (String s : successorsOf(bb)) predCount.merge(s, 1, Integer::sum);
            }
            for (BasicBlock bb : bbs) {
                List<String> ins = bb.instrs();
                if (ins.size() < 7) continue;
                int base = ins.size() - 7;
                Matcher mOr = Pattern.compile("^%([\\w.]+)\\s*=\\s*or\\s+(?:disjoint\\s+)?i16\\s+%([\\w.]+),\\s*%([\\w.]+)$")
                    .matcher(stripMeta(ins.get(base).strip()));
                if (!mOr.matches()) continue;
                String orName = mOr.group(1), a = mOr.group(2), b = mOr.group(3);
                Matcher mSlt = Pattern.compile("^%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?slt\\s+i16\\s+%"
                    + Pattern.quote(orName) + ",\\s*0$").matcher(stripMeta(ins.get(base + 1).strip()));
                if (!mSlt.matches()) continue;
                Pattern pSgt = Pattern.compile("^%([\\w.]+)\\s*=\\s*icmp\\s+(?:samesign\\s+)?sgt\\s+i16\\s+%([\\w.]+),\\s*(\\d+)$");
                Matcher mC2 = pSgt.matcher(stripMeta(ins.get(base + 2).strip()));
                if (!mC2.matches()) continue;
                long lim = Long.parseLong(mC2.group(3));
                if (lim <= 0 || lim >= 32767 || (lim & (lim + 1)) != 0) continue;
                String x = mC2.group(2);
                if (!x.equals(a) && !x.equals(b)) continue;
                String other = x.equals(a) ? b : a;
                String o1 = matchBoolOrPair(stripMeta(ins.get(base + 3).strip()), mSlt.group(1), mC2.group(1));
                if (o1 == null) continue;
                Matcher mC3 = pSgt.matcher(stripMeta(ins.get(base + 4).strip()));
                if (!mC3.matches() || !mC3.group(2).equals(other) || Long.parseLong(mC3.group(3)) != lim) continue;
                String o2 = matchBoolOrPair(stripMeta(ins.get(base + 5).strip()), o1, mC3.group(1));
                if (o2 == null) continue;
                Matcher mBr = Pattern.compile("^br\\s+i1\\s+%" + Pattern.quote(o2)
                    + ",\\s*label\\s+%([\\w.]+),\\s*label\\s+%([\\w.]+)$").matcher(stripMeta(ins.get(base + 6).strip()));
                if (!mBr.matches()) continue;
                String fLabel = mBr.group(2);
                if (predCount.getOrDefault(fLabel, 0) == 1) {
                    Map<String, Long> bm = new HashMap<>();
                    bm.put(a, lim);
                    bm.put(b, lim);
                    result.put(fLabel, bm);
                }
            }
            return result;
        }

        void sinkSingleUseExtToUseBlock() {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation) return;
            Pattern pExt = Pattern.compile("^%([\\w.]+)\\s*=\\s*(?:zext|sext)\\s+(?:nneg\\s+)?i(?:8|16)\\s+%([\\w.]+)\\s+to\\s+i(?:16|32)$");
            Pattern pTok = Pattern.compile("%([\\w.]+)");
            List<String> body = new ArrayList<>(func.body());
            Map<String, Integer> useCounts = new HashMap<>();
            Set<String> phiUsed = new HashSet<>();
            Set<String> allocas = new HashSet<>();
            for (String raw : body) {
                String s = stripMeta(raw.strip());
                if (s.matches("^%[\\w.]+\\s*=\\s*alloca\\b.*")) {
                    allocas.add(s.substring(1, s.indexOf('=')).trim());
                }
                boolean isPhi = s.matches("^%[\\w.]+\\s*=\\s*phi\\b.*");
                String rhs = s.contains("=") && !s.startsWith("store ") ? s.substring(s.indexOf('=') + 1) : s;
                Matcher mt = pTok.matcher(rhs);
                while (mt.find()) {
                    useCounts.merge(mt.group(1), 1, Integer::sum);
                    if (isPhi) phiUsed.add(mt.group(1));
                }
            }
            List<BasicBlock> bbs = parseBody();
            Set<Integer> loopBlocks = naturalLoopBlockIndexes(bbs);
            Set<String> loopLabels = new HashSet<>();
            for (int bi : loopBlocks) loopLabels.add(bbs.get(bi).label());
            boolean changed = false;
            for (int i = body.size() - 1; i >= 0; i--) {
                String s = stripMeta(body.get(i).strip());
                Matcher me = pExt.matcher(s);
                if (!me.matches()) continue;
                String v = me.group(1), src = me.group(2);
                if (useCounts.getOrDefault(v, 0) != 1 || phiUsed.contains(v) || allocas.contains(src)) continue;
                Pattern pUseV = Pattern.compile("%" + Pattern.quote(v) + "(?![\\w.])");
                int defBlockStart = 0;
                String defLbl = bbs.isEmpty() ? "0" : bbs.get(0).label();
                for (int b = i; b >= 0; b--) {
                    String bt = body.get(b).strip();
                    if (bt.matches("^[\\w.$]+:.*") && !bt.startsWith(";")) {
                        defBlockStart = b;
                        defLbl = bt.substring(0, bt.indexOf(':'));
                        break;
                    }
                }
                int useIdx = -1, useBlockStart = -1;
                String useLbl = null;
                for (int j = i + 1; j < body.size(); j++) {
                    String jt = body.get(j).strip();
                    if (jt.matches("^[\\w.$]+:.*") && !jt.startsWith(";")) {
                        useBlockStart = j;
                        useLbl = jt.substring(0, jt.indexOf(':'));
                        continue;
                    }
                    String js = stripMeta(jt);
                    if (pUseV.matcher(js).find()) { useIdx = j; break; }
                }
                if (useIdx < 0 || useBlockStart <= defBlockStart) continue;
                // Never sink a loop-invariant extend from outside a natural loop into a loop body.
                if (useLbl != null && loopLabels.contains(useLbl) && !loopLabels.contains(defLbl)) continue;
                // Insert right after any phi nodes at the start of useBlockStart.
                int insertAt = useBlockStart + 1;
                while (insertAt < useIdx && stripMeta(body.get(insertAt).strip()).matches("^%[\\w.]+\\s*=\\s*phi\\b.*")) insertAt++;
                String moved = body.remove(i);
                body.add(insertAt - 1, moved);
                changed = true;
            }
            if (changed) {
                func.body().clear();
                func.body().addAll(body);
                parsedBlocks = null;
            }
        }

        /** `%b = or|xor|add iN %a, K` (only used by the select) +
         *  `%s = select i1 %c, iN %a, iN %b` (or with arms swapped) ->
         *  `%b = select i1 %c, iN 0, iN K ; %s = op iN %a, %b`. Exact (op with 0 is the
         *  identity); turns a two-value select into a constant select plus one ALU op, so
         *  neither arm needs a home across the branch. */
        void foldSelectOfConditionalOp() {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation
                    || !Boolean.parseBoolean(System.getProperty("ngpc.selectConditionalOp", "true"))) return;
            Pattern op = Pattern.compile(
                "^%([\\w.]+)\\s*=\\s*(or|xor|add)\\s+(?:(?:nsw|nuw|disjoint)\\s+)*(i8|i16|i32)\\s+(%[\\w.]+),\\s*(-?\\d+)$");
            Pattern pTok = Pattern.compile("%([\\w.]+)");
            List<String> body = new ArrayList<>(func.body());
            Map<String, Integer> useCounts = new HashMap<>();
            for (String raw : body) {
                String s = stripMeta(raw.strip());
                String rhs = s.contains("=") && !s.startsWith("store ") ? s.substring(s.indexOf('=') + 1) : s;
                Matcher mt = pTok.matcher(rhs);
                while (mt.find()) useCounts.merge(mt.group(1), 1, Integer::sum);
            }
            boolean changed = false;
            for (int i = 0; i < body.size(); i++) {
                Matcher mo = op.matcher(stripMeta(body.get(i).strip()));
                if (!mo.matches()) continue;
                String b = mo.group(1), kind = mo.group(2), ty = mo.group(3), a = mo.group(4), k = mo.group(5);
                if (useCounts.getOrDefault(b, 0) != 1) continue;
                Pattern sel = Pattern.compile("^%([\\w.]+)\\s*=\\s*select\\s+i1\\s+(%[\\w.]+|true|false),\\s*"
                    + ty + "\\s+(%[\\w.]+),\\s*" + ty + "\\s+(%[\\w.]+)$");
                for (int j = i + 1; j < body.size(); j++) {
                    String js = stripMeta(body.get(j).strip());
                    if ((js.matches("^[\\w.$]+:.*") && !js.startsWith(";")) || isTerminator(js)) break;
                    Matcher ms = sel.matcher(js);
                    if (!ms.matches()) {
                        if (Pattern.compile("%" + Pattern.quote(b) + "(?![\\w.])").matcher(js).find()) break;
                        continue;
                    }
                    String s = ms.group(1), c = ms.group(2), tv = ms.group(3), fv = ms.group(4);
                    boolean bFalse = tv.equals(a) && fv.equals("%" + b);
                    boolean bTrue = fv.equals(a) && tv.equals("%" + b);
                    if (!bFalse && !bTrue) break;
                    String mask = bFalse ? (ty + " 0, " + ty + " " + k) : (ty + " " + k + ", " + ty + " 0");
                    body.set(j, "  %" + b + " = select i1 " + c + ", " + mask);
                    body.add(j + 1, "  %" + s + " = " + kind + " " + ty + " " + a + ", %" + b);
                    body.remove(i);
                    i--;
                    changed = true;
                    break;
                }
            }
            if (changed) {
                func.body().clear();
                func.body().addAll(body);
                parsedBlocks = null;
            }
        }

        void sinkSingleUsePureExprs() {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation) return;
            Pattern pPure = Pattern.compile(
                "^%([\\w.]+)\\s*=\\s*(?:and|or|xor|add|sub|shl|lshr|ashr|zext|sext|trunc)\\s+(?:(?:nsw|nuw|exact|nneg|disjoint)\\s+)*i(?:8|16|32)\\b.*");
            Pattern pDef = Pattern.compile("^%([\\w.]+)\\s*=");
            Pattern pTok = Pattern.compile("%([\\w.]+)");
            List<String> body = new ArrayList<>(func.body());
            Map<String, Integer> useCounts = new HashMap<>();
            Set<String> phiUsed = new HashSet<>();
            for (String raw : body) {
                String s = stripMeta(raw.strip());
                boolean isPhi = s.matches("^%[\\w.]+\\s*=\\s*phi\\b.*");
                String rhs = s.contains("=") && !s.startsWith("store ") ? s.substring(s.indexOf('=') + 1) : s;
                Matcher mt = pTok.matcher(rhs);
                while (mt.find()) {
                    useCounts.merge(mt.group(1), 1, Integer::sum);
                    if (isPhi) phiUsed.add(mt.group(1));
                }
            }
            boolean changed = true;
            int passes = 0;
            while (changed && passes++ < 8) {
                changed = false;
                for (int i = body.size() - 1; i >= 0; i--) {
                    String s = stripMeta(body.get(i).strip());
                    Matcher mp = pPure.matcher(s);
                    if (!mp.matches()) continue;
                    String v = mp.group(1);
                    if (useCounts.getOrDefault(v, 0) != 1 || phiUsed.contains(v)) continue;
                    // Only sink single-variable pure ops (unary ext/trunc or binary op with immediate);
                    // sinking a 2-variable op across loads can increase live-value pressure.
                    String rhsS = s.substring(s.indexOf('=') + 1);
                    int rhsVars = 0;
                    Matcher mrv = pTok.matcher(rhsS);
                    while (mrv.find()) rhsVars++;
                    if (rhsVars > 1) continue;
                    Pattern pUseV = Pattern.compile("%" + Pattern.quote(v) + "(?![\\w.])");
                    int useIdx = -1;
                    for (int j = i + 1; j < body.size(); j++) {
                        String jt = body.get(j).strip();
                        if (jt.matches("^[\\w.$]+:.*") && !jt.startsWith(";")) break;
                        String js = stripMeta(jt);
                        if (isTerminator(js)) break;
                        if (pUseV.matcher(js).find()) { useIdx = j; break; }
                    }
                    if (useIdx <= i + 1) continue;
                    String consumer = stripMeta(body.get(useIdx).strip());
                    if (!consumer.matches("^%[\\w.]+\\s*=\\s*(?:and|or|xor|add|sub|shl|lshr|ashr|zext|sext|trunc|getelementptr|icmp)\\b.*")) continue;
                    String prevOfUse = stripMeta(body.get(useIdx - 1).strip());
                    if (prevOfUse.contains("= getelementptr ") && consumer.contains("= getelementptr ")) {
                        Matcher mdp = pDef.matcher(prevOfUse);
                        if (mdp.find() && consumer.contains("ptr %" + mdp.group(1))) continue;
                    }
                    // Do not sink when doing so breaks an existing single-use regOnly adjacency
                    // (either our own input immediately above us, or the consumer's other
                    // single-use operand immediately before consumer).
                    boolean breaksInput = false;
                    if (i > 0) {
                        String prevOfMe = stripMeta(body.get(i - 1).strip());
                        Matcher mdm = pDef.matcher(prevOfMe);
                        if (mdm.find()) {
                            String u = mdm.group(1);
                            if (useCounts.getOrDefault(u, 0) == 1 && !phiUsed.contains(u)
                                    && Pattern.compile("%" + Pattern.quote(u) + "(?![\\w.])").matcher(rhsS).find()) {
                                breaksInput = true;
                            }
                        }
                    }
                    boolean breaksPrev = false;
                    Matcher mdp = pDef.matcher(prevOfUse);
                    if (mdp.find()) {
                        String p = mdp.group(1);
                        String consRhs = consumer.substring(consumer.indexOf('=') + 1);
                        if (useCounts.getOrDefault(p, 0) == 1 && !phiUsed.contains(p)
                                && Pattern.compile("%" + Pattern.quote(p) + "(?![\\w.])").matcher(consRhs).find()) {
                            breaksPrev = true;
                        }
                    }
                    if (breaksInput && breaksPrev) continue;
                    String moved = body.remove(i);
                    body.add(useIdx - 1, moved);
                    changed = true;
                }
            }
            if (!body.equals(func.body())) {
                func.body().clear();
                func.body().addAll(body);
                parsedBlocks = null;
            }
        }

        /** Sink a single-use constant-offset GEP to just before its load/store
         *  consumer in the same block so the derived pointer needs no home. */
        void sinkConstantOffsetGeps() {
            if (isInterrupt || isRawAsm || experimentalRegisterAllocation
                    || !Boolean.parseBoolean(System.getProperty("ngpc.sinkConstantGeps", "true"))) return;
            Pattern gep = Pattern.compile(
                "^%([\\w.]+)\\s*=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*[^,]+,\\s*ptr\\s+%[\\w.]+(?:,\\s*i\\d+\\s+-?\\d+)+$");
            Pattern varIdxConstBase = Pattern.compile(
                "^%([\\w.]+)\\s*=\\s*getelementptr\\s+(?:(?:inbounds|nuw|nusw)\\s+)*(?:i8|i16|i32),\\s*ptr\\s+(?:@[\\w.$]+|inttoptr\\s*\\(i32\\s+\\d+\\s+to\\s+ptr\\)),\\s*i32\\s+%([\\w.]+)$");
            Pattern pTok = Pattern.compile("%([\\w.]+)");
            List<String> body = new ArrayList<>(func.body());
            Map<String, Integer> useCounts = new HashMap<>();
            Set<String> phiUsed = new HashSet<>();
            for (String raw : body) {
                String s = stripMeta(raw.strip());
                boolean isPhi = s.matches("^%[\\w.]+\\s*=\\s*phi\\b.*");
                String rhs = s.contains("=") && !s.startsWith("store ") ? s.substring(s.indexOf('=') + 1) : s;
                Matcher mt = pTok.matcher(rhs);
                while (mt.find()) {
                    useCounts.merge(mt.group(1), 1, Integer::sum);
                    if (isPhi) phiUsed.add(mt.group(1));
                }
            }
            for (int i = body.size() - 1; i >= 0; i--) {
                String gs = stripMeta(body.get(i).strip());
                Matcher mg = gep.matcher(gs);
                Matcher mv = varIdxConstBase.matcher(gs);
                boolean constOff = mg.matches();
                boolean varIdx = !constOff && mv.matches();
                if (!constOff && !varIdx) continue;
                String v = constOff ? mg.group(1) : mv.group(1);
                if (useCounts.getOrDefault(v, 0) != 1 || phiUsed.contains(v)) continue;
                Pattern use = Pattern.compile("%" + Pattern.quote(v) + "(?![\\w.])");
                int useIdx = -1;
                for (int j = i + 1; j < body.size(); j++) {
                    String jt = body.get(j).strip();
                    if (jt.matches("^[\\w.$]+:.*") && !jt.startsWith(";")) break;
                    String js = stripMeta(jt);
                    if (isTerminator(js)) break;
                    if (use.matcher(js).find()) { useIdx = j; break; }
                }
                if (useIdx <= i + 1) continue;
                String consumer = stripMeta(body.get(useIdx).strip());
                boolean memUse = consumer.matches("^%[\\w.]+\\s*=\\s*load\\s+(?:volatile\\s+)?[^,]+,\\s*ptr\\s+%" + Pattern.quote(v) + "(?:,.*)?$")
                    || consumer.matches("^store\\s+(?:volatile\\s+)?\\S+\\s+[^,]+,\\s*ptr\\s+%" + Pattern.quote(v) + "(?:,.*)?$");
                if (!memUse || consumer.matches("^store\\s+\\S+\\s+%" + Pattern.quote(v) + "(?![\\w.]).*")) continue;
                if (varIdx) {
                    // The index must be live past the GEP anyway (another later use), so sinking
                    // only trades the derived pointer's live range for an extension of the index's.
                    String idx = mv.group(2);
                    Pattern idxUse = Pattern.compile("%" + Pattern.quote(idx) + "(?![\\w.])");
                    boolean liveAfter = false;
                    for (int j = i + 1; j <= useIdx; j++) {
                        String js = stripMeta(body.get(j).strip());
                        String rhs = js.contains("=") && !js.startsWith("store ") ? js.substring(js.indexOf('=') + 1) : js;
                        if (idxUse.matcher(rhs).find()) { liveAfter = true; break; }
                    }
                    if (!liveAfter) continue;
                }
                String moved = body.remove(i);
                body.add(useIdx - 1, moved);
            }
            if (!body.equals(func.body())) {
                func.body().clear();
                func.body().addAll(body);
                parsedBlocks = null;
            }
        }

        /** One body line of sinkSingleUseComparisons: the stripped text is computed
         * once and the "pure or comparison" classification is memoized, so long
         * straight-line runs are not re-matched by regex for every candidate. */
        private static final class SinkLine {
            final String raw;
            final String text;
            int passable = -1;
            boolean moved;
            SinkLine(String raw) { this.raw = raw; this.text = stripMeta(raw.strip()); }
        }

        private static boolean mentionsValue(String text, String name) {
            String needle = "%" + name;
            int pos = 0;
            while ((pos = text.indexOf(needle, pos)) >= 0) {
                int after = pos + needle.length();
                if (after >= text.length()) return true;
                char c = text.charAt(after);
                boolean word = c == '_' || c == '.' || (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
                if (!word) return true;
                pos = after;
            }
            return false;
        }

        void sinkSingleUseComparisons() {
            Pattern cmp = Pattern.compile("%([\\w.]+)\\s*=\\s*icmp\\s+.*");
            Pattern boolJoin = Pattern.compile("%([\\w.]+)\\s*=\\s*(?:select\\s+i1\\s+%[\\w.]+,\\s*i1\\s+(?:%[\\w.]+|true|false),\\s*i1\\s+(?:%[\\w.]+|true|false)|(?:and|or)\\s+i1\\s+%[\\w.]+,\\s*%[\\w.]+)");
            Pattern pure = Pattern.compile("%[\\w.]+\\s*=\\s*(?:add|sub|mul|and|or|xor|shl|lshr|ashr|zext|sext|trunc|select|getelementptr|load(?!\\s+volatile))\\b.*");
            Map<String, Integer> uses = useCounts();
            List<SinkLine> body = new ArrayList<>(func.body().size());
            for (String line : func.body()) body.add(new SinkLine(line));
            boolean changed = false;
            for (int i = 0; i < body.size(); i++) {
                Matcher mj = boolJoin.matcher(body.get(i).text);
                if (!mj.matches() || uses.getOrDefault(mj.group(1), 0) != 1) continue;
                String joinName = mj.group(1);
                for (int j = i + 1; j < body.size(); j++) {
                    SinkLine next = body.get(j);
                    if (mentionsValue(next.text, joinName)) {
                        if (j > i + 1 && next.text.startsWith("br i1 ") && !body.get(i).moved) {
                            SinkLine joinInstr = body.remove(i);
                            joinInstr.moved = true;
                            body.add(j - 1, joinInstr);
                            changed = true;
                            i--;
                        }
                        break;
                    }
                    if (!sinkPassable(next, pure, cmp)) break;
                }
            }
            for (int i = 0; i < body.size(); i++) {
                Matcher m = cmp.matcher(body.get(i).text);
                if (!m.matches() || uses.getOrDefault(m.group(1), 0) != 1) continue;
                String cmpName = m.group(1);
                for (int j = i + 1; j < body.size(); j++) {
                    SinkLine nextLine = body.get(j);
                    String next = nextLine.text;
                    if (mentionsValue(next, cmpName)) {
                        Matcher mj = boolJoin.matcher(next);
                        boolean joinMatch = mj.matches();
                        boolean isBrJoin = joinMatch && j + 1 < body.size()
                            && body.get(j + 1).text.matches("br\\s+i1\\s+%" + Pattern.quote(mj.group(1)) + ",\\s*label\\s+%[\\w.]+,\\s*label\\s+%[\\w.]+");
                        boolean isValSelect = !joinMatch && next.matches("%[\\w.]+\\s*=\\s*select\\s+i1\\s+.*");
                        if (j > i + 1 && (next.startsWith("br i1 ") || isValSelect || isBrJoin)) {
                            int target = j - 1;
                            if (isBrJoin && j >= i + 2
                                    && cmp.matcher(body.get(j - 1).text).matches()
                                    && next.matches("%[\\w.]+\\s*=\\s*(?:select\\s+i1\\s+|(?:and|or)\\s+i1\\s+)%" + Pattern.quote(cmpName) + "(?![\\w.]).*")) {
                                target = j - 2;
                            }
                            // Each comparison is moved at most once: several comparisons feeding one
                            // select/br would otherwise swap each other back and forth forever.
                            if (target > i && !body.get(i).moved) {
                                SinkLine comparison = body.remove(i);
                                comparison.moved = true;
                                body.add(target, comparison);
                                changed = true;
                                i--;
                            }
                        }
                        break;
                    }
                    if (!sinkPassable(nextLine, pure, cmp)) break;
                }
            }
            if (changed) {
                List<String> raw = new ArrayList<>(body.size());
                for (SinkLine line : body) raw.add(line.raw);
                func.body().clear();
                func.body().addAll(raw);
                parsedBlocks = null;
            }
        }

        private static boolean sinkPassable(SinkLine line, Pattern pure, Pattern cmp) {
            if (line.passable < 0)
                line.passable = pure.matcher(line.text).matches() || cmp.matcher(line.text).matches() ? 1 : 0;
            return line.passable == 1;
        }

        // -----------------------------------------------------------------------
        // Conditional branch

        // -----------------------------------------------------------------------
        // nextBB: label of the BB immediately following the current one in emit order,
        // or null if unknown. Used to suppress a redundant fall-through jump.
        String nextBBLabel = null;
        int phiEdgeLabelCtr = 0;
        // When a conditional branch's condition is a regOnly value (expected live in
        // WA), but phi copies must be emitted before the branch (which clobber WA),
        // the condition is spilled to this slot first. emitCondBr then reads it from
        // here instead of the stale register. Reset after each branch. See the
        // terminator handling in the block emit loop.
        // Fixed frame slot name for the branch-condition spill (see maybeSpillBranchCond).
        // Pre-allocated in preallocTmpSlots so frameSize is final before any argument
        // offset is emitted; pinned in compactSlots so it never aliases other slots.

        static final String CONDSPILL_SLOT = "__condspill";
        // Scratch slot for emitSelect: when a select operand (trueV/falseV) is a
        // regOnly value currently live in WA, evaluating the condition would clobber
        // WA before the arm consumes it. We spill the operand here first and reload
        // it from the slot inside the arm. Preallocated so frameSize is final before
        // any argument offset is emitted.

        static final String SELSPILL_SLOT  = "__selspill";
        // Dedicated scratch slots for emitMemPseudo (llvm.memset/memcpy/memmove lowered
        // to memfill/memcopy). dst, len, and aux (= fill value OR copy src) are all live
        // AT THE SAME TIME during the operation, so they cannot share the collapsed __t_
        // scratch slot. They are preallocated in preallocTmpSlots (so frameSize is final
        // before incoming-arg offsets are emitted) and pinned in compactSlots (so they
        // keep three distinct offsets instead of being merged).

        static final String MEM_DST_SLOT = "__mem_dst";

        static final String MEM_LEN_SLOT = "__mem_len";

        static final String MEM_AUX_SLOT = "__mem_aux";
        String condSpillVar = null;   // the cvar that was spilled
        int    condSpillOff = -1;     // frame offset it was spilled to
        int    condSpillBits = 8;     // width of the spilled boolean

        /**
         * If `term` is a conditional branch or a switch whose operand is a regOnly value
         * currently live in WA, and this block emits phi copies before the terminator
         * (which would clobber WA and the flags), spill the operand to a scratch slot now.
         * emitCondBr / emitSwitch then reloads it from condSpillOff instead of the stale
         * register.
         */
        void maybeSpillBranchCond(String term, String blockLabel) {
            List<PhiCopy> copies = phiCopiesByPred == null ? null : phiCopiesByPred.get(blockLabel);
            if (copies == null || copies.isEmpty()) return;   // no phi copies -> WA stays valid
            String cvar = null;
            int spillBits;
            Matcher m = Pattern.compile("br\\s+i1\\s+%([^\\s,]+),").matcher(term);
            if (m.find()) {
                cvar = m.group(1);
                spillBits = Math.min(waSlotBits, 16);
            } else {
                // A `switch iN %v, ...` reads its operand AFTER these phi copies clobber
                // WA. Spill a regOnly operand now; emitSwitch reloads it from the slot.
                Matcher ms = Pattern.compile("switch\\s+i(\\d+)\\s+%([^\\s,]+),").matcher(term);
                if (!ms.find()) return;
                cvar = ms.group(2);
                spillBits = Math.min(Integer.parseInt(ms.group(1)), 32);
            }

            if (!regOnly.contains(cvar)) return;               // has a slot; reloaded anyway
            if (!cvar.equals(waSlotName)) return;              // not the live WA value; leave it
            if (!slots.containsKey(CONDSPILL_SLOT)) allocSlot(CONDSPILL_SLOT, 4); // fallback (should be prealloc'd)
            int off = slots.get(CONDSPILL_SLOT)[0];
            int bits = spillBits;
            if (bits <= 8)       emit("ld (xsp+" + off + "), a");
            else if (bits <= 16) emit("ld (xsp+" + off + "), wa");
            else                 emit("ld (xsp+" + off + "), xwa");
            condSpillVar = cvar; condSpillOff = off; condSpillBits = bits;
        }

        void emitCondBr(String cvar, String tbb, String fbb, Map<String, int[]> argOffsets) {
            // True branch falls through when tbb is the next label in emit order.
            boolean tbbFallsThrough = tbb.equals(nextBBLabel);
            // False branch falls through when fbb is the next label.
            boolean fbbFallsThrough = fbb.equals(nextBBLabel);
            // If this condition was spilled before the block's phi copies (which
            // clobber WA), reload it from the spill slot rather than a stale register.
            if (cvar.equals(condSpillVar) && condSpillOff >= 0) {
                if (condSpillBits <= 8) { emit("ld a, (xsp+" + condSpillOff + ")"); emit("or a, a"); }
                else                    { emit("ld wa, (xsp+" + condSpillOff + ")"); emit("or wa, wa"); }
                condSpillVar = null; condSpillOff = -1;
                emitCondBrJumps(tbb, fbb, tbbFallsThrough, fbbFallsThrough);
                return;
            }

            String cvarCanon = canonicalRegName(cvar);
            if (cvar.equals(waSlotName)) {
                if (waSlotBits <= 8) emit("or a, a");
                else                 emit("or wa, wa");
            } else if (cvarCanon.equals(bcSlotName)) {
                if (bcSlotBits <= 8) { emit("ld wa, 0"); emit("ld a, b"); emit("or a, a"); }
                else if (bcSlotBits <= 16) { emit("ld wa, bc"); emit("or wa, wa"); }
                else { emit("ld xwa, xbc"); emit("or wa, wa"); }
            } else if (cvarCanon.equals(deSlotName)) {
                if (deSlotBits <= 8) { emit("ld wa, 0"); emit("ld a, e"); emit("or a, a"); }
                else if (deSlotBits <= 16) { emit("ld wa, de"); emit("or wa, wa"); }
                else { emit("ld xwa, xde"); emit("or wa, wa"); }
            } else if (isBankPromoted(cvarCanon)) {
                int bi = bankIndexOf(cvarCanon);
                if (bankValueBits(cvarCanon, bi) <= 8) { emit("ld wa, 0"); emit("ld a, " + BANK_REG_B[bi]); emit("or a, a"); }
                else if (bankValueBits(cvarCanon, bi) <= 16) { emit("ld wa, " + BANK_REG_R[bi]); emit("or wa, wa"); }
                else { emit("ld xwa, " + BANK_REG_X[bi]); emit("or wa, wa"); }
            } else if (cvarCanon.equals(ixSlotName) || cvarCanon.equals(iySlotName) || cvarCanon.equals(izSlotName)) {
                loadToWA("%" + cvar, "i1", argOffsets);
                emit("or a, a");
            } else if (slots.containsKey(cvar)) {
                int off = slots.get(cvar)[0];
                // A conditional branch operand is always i1. Slot compaction may
                // reuse its byte with a wider value, so the physical slot size
                // must not determine the reload width.
                emit("ld a, (xsp+" + off + ")");
                emit("or a, a");
            } else if (argOffsets.containsKey(cvar)) {
                int total = frameSize + argOffsets.get(cvar)[0];
                emit("ld a, (xsp+" + total + ")");
                emit("or a, a");
            } else if (regOnly.contains(cvar)) {
                // regOnly value lives in WA/XWA from the preceding instruction.
                if (waSlotBits <= 8) emit("or a, a");
                else                 emit("or wa, wa");
            } else {
                emitComment("cond_br: var " + cvar + " not in slots");
                emit("jrl " + bbPrefix + fbb);
                return;
            }

            emitFlagCondBr("NZ", tbb, fbb, argOffsets);
        }

        /** Choose the edge before emitting PHI copies, which may overwrite the flags. */
        void emitFlagCondBr(String cc, String tbb, String fbb, Map<String, int[]> argOffsets) {
            String inverse = invertCond(cc);
            boolean tbbFallsThrough = tbb.equals(nextBBLabel);
            boolean fbbFallsThrough = fbb.equals(nextBBLabel);
            List<PhiCopy> trueCopies = phiCopiesForEdge(currentBlock.label(), tbb);
            List<PhiCopy> falseCopies = phiCopiesForEdge(currentBlock.label(), fbb);
            if (trueCopies.isEmpty() && falseCopies.isEmpty()) {
                emitCondBrJumps(cc, tbb, fbb, tbbFallsThrough, fbbFallsThrough);
                return;
            }

            if (trueCopies.isEmpty()) {
                emit("jrl " + cc + ", " + bbPrefix + tbb);
                emitPhiCopiesForEdge(currentBlock.label(), fbb, falseCopies, argOffsets);
                emit("jrl " + bbPrefix + fbb);
                return;
            }

            if (falseCopies.isEmpty()) {
                emit("jrl " + inverse + ", " + bbPrefix + fbb);
                emitPhiCopiesForEdge(currentBlock.label(), tbb, trueCopies, argOffsets);
                emit("jrl " + bbPrefix + tbb);
                return;
            }

            String falseEdge = bbPrefix + "phi_edge_" + (phiEdgeLabelCtr++);
            emit("jrl " + inverse + ", " + falseEdge);
            emitPhiCopiesForEdge(currentBlock.label(), tbb, trueCopies, argOffsets);
            emit("jrl " + bbPrefix + tbb);
            out.add(falseEdge + ":");
            // The false edge cannot reuse residency established by the true edge's copies.
            waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
            bcLive = null; deLive = null; ixLive = null; iyLive = null; izLive = null;
            emitPhiCopiesForEdge(currentBlock.label(), fbb, falseCopies, argOffsets);
            emit("jrl " + bbPrefix + fbb);
        }

        /** Emit the Z/NZ conditional jumps for a branch whose condition already set the Z flag. */
        void emitCondBrJumps(String tbb, String fbb, boolean tbbFallsThrough, boolean fbbFallsThrough) {
            emitCondBrJumps("NZ", tbb, fbb, tbbFallsThrough, fbbFallsThrough);
        }

        void emitCondBrJumps(String cc, String tbb, String fbb,
                             boolean tbbFallsThrough, boolean fbbFallsThrough) {
            if (fbbFallsThrough) {
                // False branch falls through â€" only need the conditional jump for true.
                emit("jrl " + cc + ", " + bbPrefix + tbb);
            } else if (tbbFallsThrough) {
                // True branch falls through â€" only need the conditional jump for false.
                emit("jrl " + invertCond(cc) + ", " + bbPrefix + fbb);
            } else {
                emit("jrl " + invertCond(cc) + ", " + bbPrefix + fbb);
                emit("jrl " + bbPrefix + tbb);
            }
        }

        // -----------------------------------------------------------------------
        // switch

        // -----------------------------------------------------------------------
        void emitSwitch(String irType, String val, String defaultBB, Map<String, int[]> argOffsets) {
            // Case lines immediately follow this exact switch terminator in its block.
            // Do not search by SSA operand name: one function may switch on the same value
            // more than once, and doing so made later switches reuse the first case table.
            List<String[]> cases = new ArrayList<>();
            if (currentBlock != null && currentInstrIndex >= 0) {
                for (int i = currentInstrIndex + 1; i < currentBlock.instrs().size(); i++) {
                    String instr = currentBlock.instrs().get(i).strip();
                    if (instr.equals("]")) break;
                    Matcher m = Pattern.compile(
                        "i\\d+\\s+(-?\\d+),\\s*label\\s+%([\\w.]+)").matcher(instr);
                    if (m.find()) cases.add(new String[]{m.group(1), m.group(2)});
                }
            }

            // If this operand was spilled before the block's phi copies (which clobber
            // WA), reload it from the spill slot rather than a stale register.
            if (val.equals(condSpillVar) && condSpillOff >= 0) {
                int sb = condSpillBits;
                if (sb <= 8)       { emit("ld wa, 0"); emit("ld a, (xsp+" + condSpillOff + ")"); }
                else if (sb <= 16) emit("ld wa, (xsp+" + condSpillOff + ")");
                else               emit("ld xwa, (xsp+" + condSpillOff + ")");
                condSpillVar = null; condSpillOff = -1;
            } else {
                loadToWA("%" + val, irType, argOffsets);
            }

            int bits = irTypeBits(irType);
            long mask = bits >= 64 ? -1L : ((1L << bits) - 1);
            // Decide the destination before any PHI write can destroy WA or
            // the tested flags. Multiple cases for one successor share a stub.
            Map<String, String> edgeLabels = new LinkedHashMap<>();
            if (currentBlock != null) {
                for (String[] cas : cases) {
                    String target = cas[1];
                    if (!phiCopiesForEdge(currentBlock.label(), target).isEmpty())
                        edgeLabels.computeIfAbsent(target, k -> bbPrefix + "switch_edge_" + (phiEdgeLabelCtr++));
                }
                if (!phiCopiesForEdge(currentBlock.label(), defaultBB).isEmpty())
                    edgeLabels.computeIfAbsent(defaultBB, k -> bbPrefix + "switch_edge_" + (phiEdgeLabelCtr++));
            }
            for (String[] cas : cases) {
                // Mask negative case values to the operand width so the compare matches
                // the (already width-masked) value in A/WA/XWA (e.g. i8 -2 -> 254 / 0feh).
                long cv = Long.parseLong(cas[0]) & mask;
                if (bits <= 8)       emit("cp a, " + cv);
                else if (bits <= 16) emit("cp wa, " + cv);
                else                 emit("cp xwa, " + cv);
                emit("jrl Z, " + edgeLabels.getOrDefault(cas[1], bbPrefix + cas[1]));
            }

            emit("jrl " + edgeLabels.getOrDefault(defaultBB, bbPrefix + defaultBB));
            for (var edge : edgeLabels.entrySet()) {
                out.add(edge.getValue() + ":");
                waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
                bcLive = null; deLive = null; ixLive = null; iyLive = null; izLive = null;
                emitPhiCopiesForEdge(currentBlock.label(), edge.getKey(),
                    phiCopiesForEdge(currentBlock.label(), edge.getKey()), argOffsets);
                emit("jrl " + bbPrefix + edge.getKey());
            }
        }

        // -----------------------------------------------------------------------
        // Call

        // -----------------------------------------------------------------------
        void emitCall(String dst, String retType, String callee, String argsStr,
                      Map<String, int[]> argOffsets) {
            List<Arg> args = parseCallArgs(argsStr);

            // --- LLVM intrinsics that must not become a real `call _llvm.*` ---
            if (callee.startsWith("llvm.")) {
                // Lifetime markers are no-ops with no result: drop them.
                if (callee.startsWith("llvm.lifetime.")) return;
                // Absolute value wraps at the signed minimum when poison=false.
                // When poison=true that input is undefined, so wrapping is valid too.
                Matcher mAbs = Pattern.compile("llvm\\.abs\\.i(8|16|32)").matcher(callee);
                if (mAbs.matches() && args.size() == 2 && dst != null) {
                    int bits = Integer.parseInt(mAbs.group(1));
                    String reg = bits == 8 ? "a" : bits == 16 ? "wa" : "xwa";
                    loadToWA(args.get(0).val(), args.get(0).type(), argOffsets);
                    String done = bbPrefix + "intr_" + (intrinLabelCtr++);
                    emit("cp " + reg + ", 0");
                    emit("jrl GE, " + done);
                    if (bits == 32) {
                        // NEG only has byte/word forms on TLCS-900/H.
                        emit("xor xwa, 0ffffffffh");
                        emit("add xwa, 1");
                    } else emit("neg " + reg);
                    out.add(done + ":");
                    storeWAtoSlot(dst, bits);
                    return;
                }
                // Integer min/max: llvm.{u,s}{min,max}.iN(a, b). Lower to
                // load a -> WA, compare against immediate or (X)HL, keep the winner in WA.
                Matcher mMM = Pattern.compile("llvm\\.(u|s)(min|max)\\.i(\\d+)").matcher(callee);
                if (mMM.matches() && args.size() == 2 && dst != null) {
                    boolean unsigned = mMM.group(1).equals("u");
                    boolean isMax    = mMM.group(2).equals("max");
                    int bits = Integer.parseInt(mMM.group(3));
                    String aReg = bits <= 16 ? "wa" : "xwa";
                    String bReg = bits <= 16 ? "hl" : "xhl";
                    String keepCC = isMax
                        ? (unsigned ? "UGE" : "GE")   // a >= b -> a already the max
                        : (unsigned ? "ULE" : "LE");  // a <= b -> a already the min
                    String lbl = bbPrefix + "intr_" + (intrinLabelCtr++);
                    OptionalLong imm1 = parseImmediate(args.get(1).val().trim());
                    OptionalLong imm0 = imm1.isPresent() ? OptionalLong.empty() : parseImmediate(args.get(0).val().trim());
                    if (imm1.isPresent() || imm0.isPresent()) {
                        Arg varArg = imm1.isPresent() ? args.get(0) : args.get(1);
                        long rv = imm1.isPresent() ? imm1.getAsLong() : imm0.getAsLong();
                        if (rv < 0) rv &= (bits < 64) ? ((1L << bits) - 1) : -1L;
                        String immStr = fmtImm(rv);
                        loadToWA(varArg.val(), varArg.type(), argOffsets);
                        emit("cp " + aReg + ", " + immStr);
                        emit("jrl " + keepCC + ", " + lbl);
                        emit("ld " + aReg + ", " + immStr);
                        out.add(lbl + ":");
                        storeWAtoSlot(dst, Math.min(bits, 32));
                        return;
                    }
                    loadToXHL(args.get(1).val(), args.get(1).type(), argOffsets); // b -> (X)HL
                    loadToWA(args.get(0).val(), args.get(0).type(), argOffsets);  // a -> (X)WA
                    emit("cp " + aReg + ", " + bReg);
                    emit("jrl " + keepCC + ", " + lbl);
                    emit("ld " + aReg + ", " + bReg);
                    out.add(lbl + ":");
                    storeWAtoSlot(dst, Math.min(bits, 32));
                    return;
                }

                // Population count: llvm.ctpop.iN(x) -> number of set bits.
                Matcher mPop = Pattern.compile("llvm\\.ctpop\\.i(\\d+)").matcher(callee);
                if (mPop.matches() && args.size() == 1 && dst != null) {
                    int bits = Integer.parseInt(mPop.group(1));
                    loadToWA(args.get(0).val(), args.get(0).type(), argOffsets); // x -> XWA
                    if (bits <= 8) emit("extz wa");
                    if (bits <= 16) emit("extz xwa");
                    String loop = bbPrefix + "intr_" + (intrinLabelCtr++);
                    String done = bbPrefix + "intr_" + (intrinLabelCtr++);
                    // XHL may hold a promoted value live across this intrinsic.
                    emit("push xhl");
                    emit("ld xhl, 0");                 // count
                    out.add(loop + ":");
                    emit("cp xwa, 0");
                    emit("jrl Z, " + done);
                    emit("srl 1, xwa");                // bit0 -> Carry
                    emit("jr NC, " + loop);
                    emit("inc 1, xhl");
                    emit("jr " + loop);
                    out.add(done + ":");
                    emit("ld xwa, xhl");
                    emit("pop xhl");
                    storeWAtoSlot(dst, Math.min(bits, 32));
                    return;
                }

                // Count trailing zeros: llvm.cttz.iN(x, is_zero_poison).
                Matcher mCtz = Pattern.compile("llvm\\.cttz\\.i(\\d+)").matcher(callee);
                if (mCtz.matches() && args.size() >= 1 && dst != null) {
                    int bits = Integer.parseInt(mCtz.group(1));
                    boolean zeroPoison = args.size() >= 2 && args.get(1).val().trim().equals("true");
                    loadToWA(args.get(0).val(), args.get(0).type(), argOffsets); // x -> XWA
                    if (bits <= 8) emit("extz wa");
                    if (bits <= 16) emit("extz xwa");
                    String loop = bbPrefix + "intr_" + (intrinLabelCtr++);
                    String done = bbPrefix + "intr_" + (intrinLabelCtr++);
                    emit("push xhl");
                    emit("ld xhl, " + (zeroPoison ? "0" : Integer.toString(bits)));
                    emit("cp xwa, 0");
                    emit("jrl Z, " + done);
                    if (!zeroPoison) emit("ld xhl, 0");
                    out.add(loop + ":");
                    emit("bit 0, a");
                    emit("jr NZ, " + done);
                    emit("inc 1, xhl");
                    emit("srl 1, xwa");
                    emit("jr " + loop);
                    out.add(done + ":");
                    emit("ld xwa, xhl");
                    emit("pop xhl");
                    storeWAtoSlot(dst, Math.min(bits, 32));
                    return;
                }

                // Saturating unsigned subtract: llvm.usub.sat.iN(a, b) -> a>=b ? a-b : 0.
                Matcher mUSub = Pattern.compile("llvm\\.usub\\.sat\\.i(\\d+)").matcher(callee);
                if (mUSub.matches() && args.size() == 2 && dst != null) {
                    int bits = Integer.parseInt(mUSub.group(1));
                    String aReg = bits <= 16 ? "wa" : "xwa";
                    String bReg = bits <= 16 ? "hl" : "xhl";
                    loadToXHL(args.get(1).val(), args.get(1).type(), argOffsets); // b
                    loadToWA(args.get(0).val(), args.get(0).type(), argOffsets);  // a
                    String lbl = bbPrefix + "intr_" + (intrinLabelCtr++);
                    emit("cp " + aReg + ", " + bReg);
                    emit("jrl UGE, " + lbl);
                    emit("ld " + aReg + ", " + bReg);   // a<b: make the difference 0
                    out.add(lbl + ":");
                    emit("sub " + aReg + ", " + bReg);
                    storeWAtoSlot(dst, Math.min(bits, 32));
                    return;
                }

                // Three-way compare: llvm.{u,s}cmp.iR.iN(a, b) -> -1 / 0 / 1.
                Matcher mCmp = Pattern.compile("llvm\\.(u|s)cmp\\.i(\\d+)\\.i(\\d+)").matcher(callee);
                if (mCmp.matches() && args.size() == 2 && dst != null) {
                    boolean unsigned = mCmp.group(1).equals("u");
                    int resBits = Integer.parseInt(mCmp.group(2));
                    int opBits  = Integer.parseInt(mCmp.group(3));
                    String aReg = opBits <= 16 ? "wa" : "xwa";
                    String bReg = opBits <= 16 ? "hl" : "xhl";
                    String wReg = resBits <= 16 ? "wa" : "xwa";
                    loadToXHL(args.get(1).val(), args.get(1).type(), argOffsets); // b
                    loadToWA(args.get(0).val(), args.get(0).type(), argOffsets);  // a
                    String less = bbPrefix + "intr_" + (intrinLabelCtr++);
                    String done = bbPrefix + "intr_" + (intrinLabelCtr++);
                    String eq   = bbPrefix + "intr_" + (intrinLabelCtr++);
                    emit("cp " + aReg + ", " + bReg);
                    emit("jrl Z, " + eq);
                    emit("jrl " + (unsigned ? "ULT" : "LT") + ", " + less);
                    emit("ld " + wReg + ", 1");
                    emit("jrl " + done);
                    out.add(less + ":");
                    emit("ld " + wReg + ", " + (resBits <= 16 ? "0ffffh" : "0ffffffffh"));
                    emit("jrl " + done);
                    out.add(eq + ":");
                    emit("ld " + wReg + ", 0");
                    out.add(done + ":");
                    storeWAtoSlot(dst, Math.min(resBits, 32));
                    return;
                }

                // Any other llvm.* intrinsic falls through to a normal call and will
                // surface as an undefined symbol — intentional, so it is not silent.
                // Rotate: llvm.fshl/fshr.iN(x, x, k) with a constant count is RLC/RRC.
                Matcher mRot = Pattern.compile("llvm\\.fsh([lr])\\.i(8|16|32)").matcher(callee);
                if (mRot.matches() && args.size() == 3 && dst != null
                        && args.get(0).val().trim().equals(args.get(1).val().trim())) {
                    OptionalLong count = parseImmediate(args.get(2).val().trim());
                    int bits = Integer.parseInt(mRot.group(2));
                    if (count.isPresent()) {
                        int k = (int) Math.floorMod(count.getAsLong(), (long) bits);
                        String reg = bits == 8 ? "a" : bits == 16 ? "wa" : "xwa";
                        boolean left = mRot.group(1).equals("l");
                        loadToWA(args.get(0).val(), args.get(0).type(), argOffsets);
                        if (bits == 8) emit("ld w, 0");
                        else if (bits == 16) emit("extz xwa");
                        if (k != 0) {
                            // RLC/RRC encode counts 1..16 (16 only for the wider registers).
                            boolean useLeft = left;
                            if (k > bits / 2) { k = bits - k; useLeft = !left; }
                            emit((useLeft ? "rlc " : "rrc ") + k + ", " + reg);
                        }
                        storeWAtoSlot(dst, Math.min(bits, 32));
                        return;
                    }
                }

                // Bit reversal of a byte: specialize when known-bits narrow the varying
                // lanes (e.g. `bitreverse(x & 3)` from NGPC sprite H/V flip flags), and
                // otherwise use a 13-instruction SWAR parallel swap in WA alone.
                if (callee.equals("llvm.bitreverse.i8") && args.size() == 1 && dst != null) {
                    String rawArg = args.get(0).val().trim();
                    int kb = knownBitsI8(rawArg, 0);
                    int knownZero = (kb >>> 8) & 0xff;
                    int knownOne = kb & 0xff;
                    int varMask = ~(knownZero | knownOne) & 0xff;
                    int revOne = Integer.reverse(knownOne) >>> 24;
                    if (varMask == 0) {
                        emit("ld wa, " + fmtImm(revOne));
                    } else if ((varMask & ~0x01) == 0) {
                        loadToWA(rawArg, args.get(0).type(), argOffsets);
                        if (knownOne != 0) emit("and a, 1");
                        emit("srl 1, a");
                        emit("ld a, 0");
                        emit("rr 1, a");
                        if (revOne != 0) emit("or a, " + fmtImm(revOne));
                        emit("ld w, 0");
                    } else if ((varMask & ~0x03) == 0) {
                        loadToWA(rawArg, args.get(0).type(), argOffsets);
                        if (knownOne != 0) emit("and a, 3");
                        emit("srl 1, a");
                        emit("ld w, 0");
                        emit("rr 1, w");
                        emit("rrc 2, a");
                        emit("or a, w");
                        if (revOne != 0) emit("or a, " + fmtImm(revOne));
                        emit("ld w, 0");
                    } else {
                        loadToWA(rawArg, args.get(0).type(), argOffsets);
                        emit("rrc 4, a");
                        emit("ld w, a");
                        emit("and a, 0cch");
                        emit("srl 2, a");
                        emit("and w, 033h");
                        emit("sla 2, w");
                        emit("or a, w");
                        emit("ld w, a");
                        emit("and a, 0aah");
                        emit("srl 1, a");
                        emit("and w, 055h");
                        emit("sla 1, w");
                        emit("or a, w");
                        emit("ld w, 0");
                    }
                    storeWAtoSlot(dst, 8);
                    return;
                }
            }

            // Raw assembly functions own their stack and do not implement the
            // generated C callee-save convention. Preserve the complete ABI
            // state in the caller, before arguments, so raw XSP+N accesses keep
            // their entry offsets and frame-relative argument loads are rebased.
            List<String> rawSaves = new ArrayList<>();
            if (rawAsmCallees.contains(callee)) {
                Set<String> effects = rawAsmClobbers.get(callee);
                for (String reg : RAW_CALLEE_SAVES)
                    if (effects == null || effects.contains(reg) && !(isInterrupt && interruptSaves.contains(reg)))
                        rawSaves.add(reg);
                for (String register : rawSaves) emit("push " + register);
            }
            int savedBytes = rawSaves.size() * 4;
            int pushBytes = savedBytes;
            // Push args right-to-left (CC900 __cdecl)
            for (int i = args.size() - 1; i >= 0; i--) {
                Arg a = args.get(i);
                String av = a.val().trim();
                if (rawAsmCallees.contains(callee) && (av.equals("poison") || av.equals("undef"))) {
                    throw new IllegalStateException(
                        "call to raw-asm function '@" + callee + "' in '" + func.name()
                        + "' passes " + av + " argument #" + i
                        + " (LLVM Dead Argument Elimination dropped an argument read via xsp; "
                        + "pin parameters with an empty volatile asm input)");
                }
                // inttoptr address as value
                Matcher mITP = Pattern.compile("inttoptr\\s*\\(i(?:32|64)\\s+(\\d+)\\s+to\\s+ptr\\)").matcher(av);
                if (mITP.matches()) {
                    emit("ld xwa, " + fmtAddr(Integer.parseInt(mITP.group(1))));
                    emit("push xwa");
                    pushBytes += 4;
                    continue;
                }

                // Function pointer @sym
                if (av.startsWith("@") && a.type().equals("ptr")) {
                    emit("lda xwa, _" + av.substring(1));
                    emit("push xwa");
                    pushBytes += 4;
                    continue;
                }

                int abits = irTypeBits(a.type());
                loadToWA(av, a.type(), argOffsets, pushBytes);
                int sz = Math.max(irTypeBytes(a.type()), 2);
                if (sz <= 2) {
                    emit("push wa");
                    pushBytes += 2;
                } else {
                    emit("push xwa");
                    pushBytes += 4;
                }
            }

            // Absolute call: `calr` is PC-relative with limited range and overflows
            // ("distance too big") in large ROMs where caller and callee are far apart.
            emit("call _" + callee);
            if (pushBytes > savedBytes) emit("add xsp, " + (pushBytes - savedBytes));
            for (int i = rawSaves.size() - 1; i >= 0; i--) emit("pop " + rawSaves.get(i));
            // Reload promoted registers clobbered by the call.
            // The stack slot was kept in sync by emitStore (bcNeedsSpillAroundCall path),
            // so we can reload from (xsp+N) now that the arg stack is cleaned up.
            if (bcNeedsSpillAroundCall && bcSlotName != null && slots.containsKey(bcSlotName)) {
                int off = slots.get(bcSlotName)[0];
                if (bcSlotBits <= 8)       { emit("ld wa, 0"); emit("ld a, (xsp+" + off + ")"); emit("ld b, a"); }
                else if (bcSlotBits <= 16) { emit("ld wa, (xsp+" + off + ")"); emit("ld bc, wa"); }
                else                       { emit("ld xwa, (xsp+" + off + ")"); emit("ld xbc, xwa"); }
                bcLive = bcSlotName;
            }

            if (deNeedsSpillAroundCall && deSlotName != null && slots.containsKey(deSlotName)) {
                int off = slots.get(deSlotName)[0];
                if (deSlotBits <= 8)       { emit("ld wa, 0"); emit("ld a, (xsp+" + off + ")"); emit("ld e, a"); }
                else if (deSlotBits <= 16) { emit("ld wa, (xsp+" + off + ")"); emit("ld de, wa"); }
                else                       { emit("ld xwa, (xsp+" + off + ")"); emit("ld xde, xwa"); }
                deLive = deSlotName;
            }

            if (ixNeedsSpillAroundCall && ixSlotName != null && slots.containsKey(ixSlotName)) {
                int off = slots.get(ixSlotName)[0];
                if (ixSlotBits <= 8)       { emit("ld wa, 0"); emit("ld a, (xsp+" + off + ")"); emit("ld ix, wa"); }
                else if (ixSlotBits <= 16) { emit("ld wa, (xsp+" + off + ")"); emit("ld ix, wa"); }
                else                       { emit("ld xwa, (xsp+" + off + ")"); emit("ld xix, xwa"); }
                ixLive = ixSlotName;
            }

            if (iyNeedsSpillAroundCall && iySlotName != null && slots.containsKey(iySlotName)) {
                int off = slots.get(iySlotName)[0];
                if (iySlotBits <= 8)       { emit("ld wa, 0"); emit("ld a, (xsp+" + off + ")"); emit("ld iy, wa"); }
                else if (iySlotBits <= 16) { emit("ld wa, (xsp+" + off + ")"); emit("ld iy, wa"); }
                else                       { emit("ld xwa, (xsp+" + off + ")"); emit("ld xiy, xwa"); }
                iyLive = iySlotName;
            }

            if (izNeedsSpillAroundCall && izSlotName != null && slots.containsKey(izSlotName)) {
                int off = slots.get(izSlotName)[0];
                if (izSlotBits <= 8)       { emit("ld wa, 0"); emit("ld a, (xsp+" + off + ")"); emit("ld iz, wa"); }
                else if (izSlotBits <= 16) { emit("ld wa, (xsp+" + off + ")"); emit("ld iz, wa"); }
                else                       { emit("ld xwa, (xsp+" + off + ")"); emit("ld xiz, xwa"); }
                izLive = izSlotName;
            }

            if (dst != null) {
                String rname = dst.replaceAll("^%","").replaceAll(",$","");
                int retBits = irTypeBits(retType.split("\\s+")[0]);
                if (slots.containsKey(rname)) {
                    int off = slots.get(rname)[0];
                    if (retBits <= 8)       emit("ld (xsp+" + off + "), l");
                    else if (retBits <= 16) emit("ld (xsp+" + off + "), hl");
                    else                   emit("ld (xsp+" + off + "), xhl");
                } else {
                    String cn = canonicalRegName(rname);
                    if (cn.equals(bcSlotName) || cn.equals(deSlotName) || cn.equals(ixSlotName)
                            || cn.equals(iySlotName) || cn.equals(izSlotName) || isBankPromoted(cn)) {
                        if (retBits <= 8)       { emit("ld wa, 0"); emit("ld a, l"); }
                        else if (retBits <= 16) emit("ld wa, hl");
                        else                    emit("ld xwa, xhl");
                        storeWAtoSlot(rname, Math.min(retBits, 32));
                    }
                }
            }
        }

        // -----------------------------------------------------------------------
        // select (ternary: cond ? a : b)

        // -----------------------------------------------------------------------
        void emitSelect(String dst, String cond, String typeT, String trueV,
                        String typeF, String falseV, Map<String, int[]> argOffsets) {
            // Clang represents short-circuit boolean AND as
            // `select i1 %cond, i1 %value, i1 false`. LLVM i1 operands are
            // canonical 0/1 values, so a byte AND is equivalent and avoids two
            // labels plus stack materialization in unrolled conditions.
            if (typeT.equals("i1") && typeF.equals("i1") && falseV.trim().equals("false")) {
                String trueName = trueV.trim().replaceAll("^%|,$", "");
                boolean conditionInL = cond.equals(booleanAndLeftInL);
                if (!conditionInL && trueV.trim().startsWith("%") && trueName.equals(waSlotName)) {
                    emit("ld l, a");
                } else if (!conditionInL) {
                    loadToXHL(trueV, typeT, argOffsets);
                }

                if (conditionInL && trueV.trim().startsWith("%") && trueName.equals(waSlotName)) {
                    booleanAndLeftInL = null;
                } else if (slots.containsKey(cond)) {
                    emit("ld a, (xsp+" + slots.get(cond)[0] + ")");
                } else if (argOffsets.containsKey(cond)) {
                    emit("ld a, (xsp+" + (frameSize + argOffsets.get(cond)[0]) + ")");
                } else {
                    loadToWA("%" + cond, "i1", argOffsets);
                }

                emit("and a, l");
                if (isSoleImmediateBranchUse(dst)) {
                    waSlotName = dst;
                    waSlotBits = 8;
                } else {
                    storeWAtoSlot(dst, 8);
                }

                return;
            }
            if (typeT.equals("i1") && typeF.equals("i1") && trueV.trim().equals("true")) {
                String falseName = falseV.trim().replaceAll("^%|,$", "");
                boolean conditionInL = cond.equals(booleanAndLeftInL);
                if (!conditionInL && cond.equals(waSlotName) && !(falseV.trim().startsWith("%") && falseName.equals(waSlotName))) {
                    emit("ld l, a");
                    loadToWA(falseV, typeF, argOffsets);
                } else {
                    if (!conditionInL && falseV.trim().startsWith("%") && falseName.equals(waSlotName)) {
                        emit("ld l, a");
                    } else if (!conditionInL) {
                        loadToXHL(falseV, typeF, argOffsets);
                    }
                    if (conditionInL && falseV.trim().startsWith("%") && falseName.equals(waSlotName)) {
                        booleanAndLeftInL = null;
                    } else if (slots.containsKey(cond)) {
                        emit("ld a, (xsp+" + slots.get(cond)[0] + ")");
                    } else if (argOffsets.containsKey(cond)) {
                        emit("ld a, (xsp+" + (frameSize + argOffsets.get(cond)[0]) + ")");
                    } else {
                        loadToWA("%" + cond, "i1", argOffsets);
                    }
                }
                emit("or a, l");
                if (isSoleImmediateBranchUse(dst)) {
                    waSlotName = dst;
                    waSlotBits = 8;
                } else {
                    storeWAtoSlot(dst, 8);
                }
                return;
            }

            // if cond != 0, result = trueV else result = falseV
            String skipLabel  = ".Lsel_f_" + dst;
            String doneLabel  = ".Lsel_d_" + dst;
            // Hazard: an operand that is a regOnly value currently live in WA has no
            // stack home. Testing the condition below clobbers A/WA, destroying that
            // operand before its arm can consume it (loadToWA would then no-op on a
            // stale register â€" the historical select miscompile). Spill any such
            // operand to the select scratch slot NOW and rewrite the operand to read
            // from that slot inside its arm.
            String tV = trueV.trim().replaceAll(",$", "");
            String fV = falseV.trim().replaceAll(",$", "");
            boolean tAtRisk = tV.startsWith("%") && tV.substring(1).equals(waSlotName)
                              && regOnly.contains(tV.substring(1));
            boolean fAtRisk = fV.startsWith("%") && fV.substring(1).equals(waSlotName)
                              && regOnly.contains(fV.substring(1));
            String selSpillReg = null;   // "wa" or "xwa" size actually spilled
            if ((tAtRisk || fAtRisk) && slots.containsKey(SELSPILL_SLOT)) {
                int soff = slots.get(SELSPILL_SLOT)[0];
                int sbits = tAtRisk ? irTypeBits(typeT) : irTypeBits(typeF);
                if (sbits <= 16) { emit("ld (xsp+" + soff + "), wa");  selSpillReg = "wa"; }
                else             { emit("ld (xsp+" + soff + "), xwa"); selSpillReg = "xwa"; }
                // Only ONE of the two operands can be the live-WA value at a time
                // (there is a single WA), so at most one arm is rewritten.
            }

            String condCanon = canonicalRegName(cond);
            if (slots.containsKey(cond)) {
                int off = slots.get(cond)[0];
                emit("ld a, (xsp+" + off + ")");
                emit("or a, a");
            } else if (argOffsets.containsKey(cond)) {
                int total = frameSize + argOffsets.get(cond)[0];
                emit("ld a, (xsp+" + total + ")");
                emit("or a, a");
            } else if (condCanon.equals(bcSlotName)) {
                if (bcSlotBits <= 8) { emit("ld wa, 0"); emit("ld a, b"); emit("or a, a"); }
                else if (bcSlotBits <= 16) { emit("ld wa, bc"); emit("or wa, wa"); }
                else { emit("ld xwa, xbc"); emit("or wa, wa"); }
            } else if (condCanon.equals(deSlotName)) {
                if (deSlotBits <= 8) { emit("ld wa, 0"); emit("ld a, e"); emit("or a, a"); }
                else if (deSlotBits <= 16) { emit("ld wa, de"); emit("or wa, wa"); }
                else { emit("ld xwa, xde"); emit("or wa, wa"); }
            } else if (condCanon.equals(ixSlotName)) {
                emit("ld wa, ix"); if (ixSlotBits <= 8) emit("and wa, 0ffh"); emit("or wa, wa");
            } else if (condCanon.equals(iySlotName)) {
                emit("ld wa, iy"); if (iySlotBits <= 8) emit("and wa, 0ffh"); emit("or wa, wa");
            } else if (condCanon.equals(izSlotName)) {
                emit("ld wa, iz"); if (izSlotBits <= 8) emit("and wa, 0ffh"); emit("or wa, wa");
            } else if (isBankPromoted(condCanon)) {
                int bi = bankIndexOf(condCanon);
                if (bankValueBits(condCanon, bi) <= 8) { emit("ld wa, 0"); emit("ld a, " + BANK_REG_B[bi]); emit("or a, a"); }
                else if (bankValueBits(condCanon, bi) <= 16) { emit("ld wa, " + BANK_REG_R[bi]); emit("or wa, wa"); }
                else { emit("ld xwa, " + BANK_REG_X[bi]); emit("or wa, wa"); }
            } else if (regOnly.contains(cond) && cond.equals(waSlotName)) {
                // Still live in WA from the icmp that produced it.
                if (waSlotBits <= 8) emit("or a, a");
                else                 emit("or wa, wa");
            } else {
                // `ld a, 0` does not set the flags, so without this the `jr Z` below
                // branched on the leftover flags of the condition's own `cp`.
                emit("ld a, 0");
                emit("or a, a");
            }

            emit("jr Z, " + skipLabel);
            // True arm
            if (tAtRisk && selSpillReg != null) {
                int soff = slots.get(SELSPILL_SLOT)[0];
                emit("ld " + selSpillReg + ", (xsp+" + soff + ")");
                waSlotName = null;
            } else {
                loadToWA(trueV, typeT, argOffsets);
            }

            emit("jrl " + doneLabel);
            out.add(skipLabel + ":");
            waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
            bcLive = null; deLive = null; ixLive = null; iyLive = null; izLive = null;
            // False arm
            if (fAtRisk && selSpillReg != null) {
                int soff = slots.get(SELSPILL_SLOT)[0];
                emit("ld " + selSpillReg + ", (xsp+" + soff + ")");
                waSlotName = null;
            } else {
                loadToWA(falseV, typeF, argOffsets);
            }

            out.add(doneLabel + ":");
            waSlotName = null; xhlSlotName = null; xhlIndexPending = null;
            storeWAtoSlot(dst, irTypeBits(typeT));
        }

            boolean isSoleImmediateBranchUse(String name) {
                if (currentBlock == null || currentInstrIndex < 0
                    || currentInstrIndex + 1 >= currentBlock.instrs().size()) return false;
                String quoted = Pattern.quote(name);
                String next = currentBlock.instrs().get(currentInstrIndex + 1).strip();
                if (!next.matches("br\\s+i1\\s+%" + quoted
                    + ",\\s*label\\s+%[\\w.]+,\\s*label\\s+%[\\w.]+")) return false;
                Pattern use = Pattern.compile("%" + quoted + "(?![\\w.])");
                int count = 0;
                for (BasicBlock block : parseBody()) {
                for (String instr : block.instrs()) {
                    String rhs = instr.contains("=")
                        ? instr.substring(instr.indexOf('=') + 1) : instr;
                    Matcher matcher = use.matcher(rhs);
                    while (matcher.find()) count++;
                }
                }

                return count == 1;
            }

        // -----------------------------------------------------------------------
        // Emit helpers

        // -----------------------------------------------------------------------
        static String savedRegister(String wordRegister, int bits) {
            return bits <= 16 ? wordRegister : "x" + wordRegister;
        }

        static int savedRegisterBytes(int bits) {
            return bits <= 16 ? 2 : 4;
        }

        /** Bank register push/pop mnemonic by save width: 16-bit → R form, 32-bit → X form. */
        String bankSavedReg(int idx, int bits) {
            return bits <= 16 ? BANK_REG_R[idx] : BANK_REG_X[idx];
        }

        int promotedRegisterSaveBytes() {
            if (isEntryPoint) return 0;
            int n = (useXBC ? savedRegisterBytes(bcSaveBits) : 0)
                + (useXDE ? savedRegisterBytes(deSaveBits) : 0)
                + (useXIX ? savedRegisterBytes(ixSaveBits) : 0)
                + (useXIY ? savedRegisterBytes(iySaveBits) : 0)
                + (useXIZ ? savedRegisterBytes(izSaveBits) : 0);
            for (int i = 0; i < BANK_REG_KEYS.length; i++)
                if (useBank[i]) n += savedRegisterBytes(bankSaveBits[i]);
            return n;
        }

        void emitRegRestore() {
            if (isEntryPoint) return;
            // Pop in reverse push order, using the same allocation-time widths.
            for (int i = BANK_REG_KEYS.length - 1; i >= 0; i--)
                if (useBank[i]) out.add("\tpop " + bankSavedReg(i, bankSaveBits[i]));
            if (useXIZ) out.add("\tpop " + savedRegister("iz", izSaveBits));
            if (useXIY) out.add("\tpop " + savedRegister("iy", iySaveBits));
            if (useXIX) out.add("\tpop " + savedRegister("ix", ixSaveBits));
            if (useXDE) out.add("\tpop " + savedRegister("de", deSaveBits));
            if (useXBC) out.add("\tpop " + savedRegister("bc", bcSaveBits));
        }

        /** Constant GEP offset on XHL. The marker tells the optimizer the sum is a C
         *  pointer, so a 24-bit LDA (Y+K) computes the same address. */
        void emitPointerOffset(long offset) {
            emit("add xhl, " + offset + " " + AsmPatterns.POINTER_SUM_MARKER);
        }

        void emit(String s) {
            // Normalize negative displacements: asl wants `(xhl-1)`, not `(xhl+-1)`
            // (clang-22 produces negative constant GEP indices more often).
            if (s.indexOf("+-") >= 0) s = s.replace("+-", "-");
            String t0 = s.trim();
            // asl requires the symbol of an `equ` (or `:` label) to sit in column 0;
            // an indented `SYM equ VALUE` is parsed as an instruction ("unknown
            // instruction"). Inline asm passed through verbatim keeps its leading
            // whitespace, so strip it for these directive forms.
            if (t0.matches("(?i)[A-Za-z_.$][\\w.$]*\\s+equ\\s+.*")) {
                Matcher me = Pattern.compile("(?i)([A-Za-z_.$][\\w.$]*)\\s+equ\\s+(.*)").matcher(t0);
                if (me.matches()) {
                    String sym = me.group(1);
                    String val = me.group(2).trim();
                    String prev = emittedEqu.get(sym);
                    if (prev != null) {
                        // Already defined module-wide; asl would reject a redefinition.
                        // Skip identical ones silently; flag a genuine value conflict.
                        if (!prev.equals(val))
                            out.add("\t; equ conflict for " + sym + " (" + prev + " vs " + val + ")");
                        return;
                    }

                    emittedEqu.put(sym, val);
                }

                out.add(t0);
                return;
            }

            out.add("\t" + s);
            String t = s.trim();
            // Stack stores set waSlotName via storeWAtoSlot â€" don't re-invalidate.
            if (t.startsWith("ld (xsp+")) return;
            // Any other memory store invalidates nothing in registers.
            if (t.startsWith("ld (")) return;
            // Invalidate xhlSlotName when XHL/HL is written.
            if (xhlSlotName != null && (t.contains("xhl") || t.contains(", hl")
                    || t.startsWith("ld hl,") || t.startsWith("add hl")
                    || t.startsWith("sub hl") || t.startsWith("and hl")
                    || t.startsWith("or hl")  || t.startsWith("xor hl")
                    || t.startsWith("pop ")
                    || t.startsWith("calr") || t.startsWith("call"))) {
                xhlSlotName = null;
            }

            // A pending index-address needs BOTH the base in XHL and the
            // index in XWA to survive to the consumer. Any write to XHL/HL OR XWA/WA/A
            // invalidates it. (The consumer reads and clears it before emitting, so its
            // own `(xhl+wa)` instruction never reaches this guard with it still set.)
            if (xhlIndexPending != null && (
                    t.contains("xhl") || t.contains(", hl")
                    || t.startsWith("ld hl,") || t.startsWith("add hl")
                    || t.startsWith("sub hl") || t.startsWith("and hl")
                    || t.startsWith("or hl")  || t.startsWith("xor hl")
                    || t.contains("xwa") || t.contains(", wa")
                    || t.startsWith("ld wa,") || t.contains(", a")
                    || t.startsWith("ld a,") || t.startsWith("add ")
                    || t.startsWith("sub ") || t.startsWith("and ")
                    || t.startsWith("or ")  || t.startsWith("xor ")
                    || t.startsWith("sla ") || t.startsWith("srl ")
                    || t.startsWith("sra ") || t.startsWith("extz")
                    || t.startsWith("exts") || t.startsWith("scc ")
                    || t.startsWith("pop ") || t.startsWith("calr")
                    || t.startsWith("call"))) {
                xhlIndexPending = null;
            }

            // Invalidate waSlotName when XWA/WA/A is written. Be operand-aware:
            // shift/extend/ALU ops that target a NON-WA register (e.g. `extz xhl`,
            // `and hl, 0ffh`, `sla 1, xhl`) do NOT clobber the value held in WA and
            // must not spuriously invalidate it. calr/call clobber caller-saved regs.
            if (waSlotName != null && asmWritesWA(t)) {
                waSlotName = null;
            }

            // Invalidate bcLive/deLive when XBC or XDE are clobbered.
            // calr/call clobbers all caller-saved regs (including XBC, XDE as used here).
            boolean isCall = t.startsWith("calr") || t.startsWith("call");
            if (bcLive != null && (isCall
                    || t.contains("xbc") || t.startsWith("ld bc,")
                    || t.startsWith("ld b,") || t.startsWith("mul ")
                    || t.startsWith("div "))) {
                bcLive = null;
            }

            if (deLive != null && (isCall
                    || t.contains("xde") || t.startsWith("ld de,")
                    || t.startsWith("ld e,") || t.startsWith("ld d,"))) {
                deLive = null;
            }
        }

        void emitComment(String s)  { out.add("\t; " + s); }

        /**
         * True if asm instruction `t` (already trimmed+lowercased) writes the WA/A/XWA
         * register lane, thereby destroying a value cached there (waSlotName). Operand-
         * aware: `extz xhl`, `sla 1, xhl`, `and hl, 0ffh` target other registers and do
         * NOT clobber WA. calr/call clobber caller-saved registers, so they do.
         */
        static boolean asmWritesWA(String t) {
            String core = t.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            AsmPatterns.Instruction n = AsmPatterns.parse(core);
            if (core.isEmpty()) return false;
            if (n.op().matches("call|calr|cal|swi|ldf|incf|decf|ex|exx")
                    || core.matches(".*\\b(?:sr|rfp)\\b.*")) return true;
            Set<String> wa = AsmPatterns.registerBytes("xwa");
            // Auto-updated address registers are writes too, not ordinary
            // source reads. Unknown addressing forms remain conservative.
            if (core.matches(".*\\([^)]*(?:\\+\\+|--)[^)]*\\).*"))
                if (!Collections.disjoint(AsmPatterns.operandBytes(core), wa)) return true;
            String destination;
            if (n.op().matches("scc|inc|dec|sla|sra|srl|rl|rr|rlc|rrc")) destination = n.right();
            else if (n.op().matches("ld|lda|pop|add|sub|adc|sbc|and|or|xor|extz|exts|neg|cpl|daa|mul|muls|div|divs")) destination = n.left();
            else if (n.op().matches("cp|bit|push|pushw|jr|jrl|jp|ret|reti|nop|di|ei")) return false;
            else return true;
            // Ordinary XWA and explicit bank zero alias; banks 1..3 do not.
            // Reading WA as a source does not invalidate its resident SSA value.
            return !Collections.disjoint(AsmPatterns.registerBytes(destination), wa);
        }
    }

    // =========================================================================
    // Translator (top-level)

    // =========================================================================

    static class Translator {
        static List<String> addressCostOptimized(List<String> code) {
            List<String> probe = new ArrayList<>();
            probe.add(AsmPatterns.BANK_ZERO_ABI);
            probe.addAll(eliminateSpills(new ArrayList<>(code)));
            return AsmOptimizer.runPasses(probe,false);
        }

        static Map<String,Long> addressBlockCosts(List<String> lines) {
            Map<String,Long> result=new LinkedHashMap<>();String label="";
            List<String> block=new ArrayList<>();
            for(String raw:lines) {
                String core=raw.split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                if(core.endsWith(":")) {
                    result.put(label,addressRecurrenceCost(block));block.clear();label=core;
                } else block.add(raw);
            }
            result.put(label,addressRecurrenceCost(block));return result;
        }

        /** Conservative allocation admission estimate, not hardware timing.
         * Weight textual backward-edge regions and actual memory/copy costs so
         * adding a spilled recurrence cannot win merely by removing a multiply. */
        static long addressRecurrenceCost(List<String> lines) {
            return addressRecurrenceCost(lines,false);
        }

        static long addressRecurrenceCost(List<String> lines, boolean instructionCountOnly) {
            Map<String,Integer> labels = new HashMap<>();
            for(int i=0;i<lines.size();i++) {
                String core=lines.get(i).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                if(core.endsWith(":"))labels.put(core.substring(0,core.length()-1),i);
            }
            int[] weights=new int[lines.size()];Arrays.fill(weights,1);
            for(int i=0;i<lines.size();i++) {
                AsmPatterns.Instruction n=AsmPatterns.parse(lines.get(i));
                if(!n.op().matches("jr|jrl|jp"))continue;
                Integer target=labels.get(n.right().isEmpty()?n.left():n.right());
                if(target!=null&&target<i)for(int j=target;j<=i;j++)weights[j]=8;
            }
            long result=0;
            for(int i=0;i<lines.size();i++) {
                String core=lines.get(i).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                AsmPatterns.Instruction n=AsmPatterns.parse(lines.get(i));
                if(core.isEmpty()||core.endsWith(":"))continue;
                long cost=8;
                if(core.contains("(xsp"))cost+=16;
                else if(core.contains("("))cost+=10;
                if(n.op().matches("pushw?|pop"))cost+=14;
                if(n.op().matches("call|calr|div|divs|mul|muls"))cost+=40;
                if(n.op().equals("lda"))cost+=8;
                if(n.op().equals("ld") && AsmOptimizer.parseAsmImmediate(n.right()).isPresent())cost+=8;
                if(n.op().equals("scc"))cost+=4;
                result+=(instructionCountOnly ? 1 : cost)*weights[i];
            }
            return result;
        }

        private static void configureRawCallSaves(FuncTranslator ft, Map<String, Set<String>> summaries) {
            ft.rawAsmClobbers = summaries;
            if (!ft.isInterrupt || ft.isRawAsm) return;
            Set<String> union = new LinkedHashSet<>(FuncTranslator.ISR_REGS);
            // BIOS/inline assembly may switch RBS to 3. Preserve the entire
            // foreground bank before any handler body, not just allocated lanes.
            if (BankRegisterConfig.enabled()) union.addAll(BankRegisterConfig.BANK3);
            Pattern call = Pattern.compile("@([\\w.$]+)\\(");
            for (String line : ft.func.body()) {
                if (!line.contains("call") || line.contains("asm")) continue;
                Matcher target = call.matcher(line);
                if (!target.find() || !ft.rawAsmCallees.contains(target.group(1))) continue;
                Set<String> effects = summaries.get(target.group(1));
                if (effects == null) continue; // unknown raw calls retain local full saves
                for (String reg : FuncTranslator.RAW_CALLEE_SAVES) if (effects.contains(reg)) union.add(reg);
            }
            ft.interruptSaves = List.copyOf(union);
        }
        final String  irText;
        final String  moduleName;
        final Set<String> experimentalRegisterFunctions = new LinkedHashSet<>();
        boolean autoRegisterAllocation = false;
        // When set, write a per-function allocator survey CSV to this path instead
        // of (not in addition to) relying on it to change codegen. Observation only.
        String registerAllocationSurvey = null;
        // Minimum profitability() for auto self-selection to allocate a function.
        // Calibrated so the deep MODE7 `update` loop (808) is admitted with wide
        // margin while short single-block loaders that previously regressed (<=33)
        // fall back to the default backend. Explicitly named functions ignore this.
        static final int AUTO_PROFITABILITY_THRESHOLD = 150;
        Translator(String irText, String moduleName) {
            this.irText     = irText;
            this.moduleName = moduleName;
        }

        String translate() {
            return translate(null).assembly();
        }

        /** Clang's scalarized eight-byte array copies must not enter the 32-bit
         * value allocator as i64. Split pure load/store copies into two dwords,
         * reading both halves before either store (including overlapping copies).
         * This is not general i64 arithmetic support. */
        static void lowerWideMemoryCopies(IrFunction function) {
            List<String> body = function.body();
            Pattern load = Pattern.compile("^\\s*(%[\\w.]+) = load i64, ptr (.*?), align \\d+(?:,.*)?$");
            Pattern store = Pattern.compile("^\\s*store i64 ([^,]+), ptr (.*?), align \\d+(?:,.*)?$");
            Pattern trunc = Pattern.compile("^(\\s*%[\\w.]+ = trunc)(?: nuw| nsw)* i64 (%[\\w.]+) to i(8|16|32)\\s*$");
            Pattern shift = Pattern.compile("^\\s*(%[\\w.]+) = lshr (?:exact )?i64 (%[\\w.]+), (\\d+)\\s*$");
            // Byte extraction from a wide copy: lshr by a constant whose only users are truncs.
            Map<String, String[]> shifts = new LinkedHashMap<>();
            for (String line : body) {
                Matcher m = shift.matcher(line);
                if (!m.matches() || Integer.parseInt(m.group(3)) >= 64) continue;
                Pattern reference = Pattern.compile(Pattern.quote(m.group(1)) + "(?![\\w.])");
                boolean onlyTruncs = true;
                for (String user : body) {
                    if (!reference.matcher(user).find() || user.equals(line)) continue;
                    Matcher narrow = trunc.matcher(user);
                    if (!narrow.matches() || !narrow.group(2).equals(m.group(1))
                            || Integer.parseInt(m.group(3)) % 32 + Integer.parseInt(narrow.group(3)) > 32) { onlyTruncs = false; break; }
                }
                if (onlyTruncs) shifts.put(m.group(1), new String[] {m.group(2), m.group(3)});
            }
            Map<String, String> sources = new LinkedHashMap<>();
            for (String line : body) {
                Matcher m = load.matcher(line);
                if (m.matches()) sources.put(m.group(1), m.group(2));
            }
            Set<String> copies = new LinkedHashSet<>();
            for (String value : sources.keySet()) {
                Pattern reference = Pattern.compile(Pattern.quote(value) + "(?![\\w.])");
                boolean valid = true, used = false;
                for (String line : body) {
                    if (!reference.matcher(line).find()) continue;
                    Matcher definition = load.matcher(line), consumer = store.matcher(line), narrow = trunc.matcher(line);
                    Matcher shifted = shift.matcher(line);
                    if (definition.matches() && definition.group(1).equals(value)) continue;
                    if (shifted.matches() && shifted.group(2).equals(value) && shifts.containsKey(shifted.group(1))) { used = true; continue; }
                    if (consumer.matches() && consumer.group(1).equals(value)) used = true;
                    else if (narrow.matches() && narrow.group(2).equals(value)) used = true;
                    else { valid = false; break; }
                }
                if (valid && used) copies.add(value);
            }
            List<String> lowered = new ArrayList<>();
            int uid = 0;
            for (String line : body) {
                Matcher narrow = trunc.matcher(line);
                Matcher shifted = shift.matcher(line);
                if (shifted.matches() && shifts.containsKey(shifted.group(1)) && copies.contains(shifted.group(2))) continue;
                if (narrow.matches() && shifts.containsKey(narrow.group(2)) && copies.contains(shifts.get(narrow.group(2))[0])) {
                    String[] origin = shifts.get(narrow.group(2));
                    int amount = Integer.parseInt(origin[1]);
                    String part = origin[0] + (amount >= 32 ? ".wide_hi" : ".wide_lo"), name = narrow.group(1).strip().split(" ")[0];
                    String width = narrow.group(3);
                    if (amount % 32 == 0) {
                        lowered.add(width.equals("32") ? "  " + name + " = or i32 " + part + ", 0"
                                                       : narrow.group(1) + " i32 " + part + " to i" + width);
                    } else {
                        lowered.add("  " + name + ".sh = lshr i32 " + part + ", " + amount % 32);
                        lowered.add(narrow.group(1) + " i32 " + name + ".sh to i" + width);
                    }
                    continue;
                }
                if (narrow.matches() && copies.contains(narrow.group(2))) {
                    if (narrow.group(3).equals("32"))
                        lowered.add("  " + narrow.group(1).strip().split(" ")[0] + " = or i32 " + narrow.group(2) + ".wide_lo, 0");
                    else lowered.add(narrow.group(1) + " i32 " + narrow.group(2) + ".wide_lo to i" + narrow.group(3));
                    continue;
                }
                Matcher m = load.matcher(line);
                if (m.matches() && copies.contains(m.group(1))) {
                    String value = m.group(1), pointer = m.group(2), upper = value + ".wide_ptr";
                    lowered.add("  " + upper + " = getelementptr i8, ptr " + pointer + ", i32 4");
                    lowered.add("  " + value + ".wide_lo = load i32, ptr " + pointer + ", align 1");
                    lowered.add("  " + value + ".wide_hi = load i32, ptr " + upper + ", align 1");
                    continue;
                }
                m = store.matcher(line);
                if (m.matches()) {
                    String value = m.group(1), pointer = m.group(2);
                    if (copies.contains(value) || parseImmediate(value).isPresent()) {
                        String lo, hi;
                        if (copies.contains(value)) { lo = value + ".wide_lo"; hi = value + ".wide_hi"; }
                        else {
                            long constant = parseImmediate(value).getAsLong();
                            lo = Long.toString(constant & 0xffffffffL);
                            hi = Long.toString((constant >>> 32) & 0xffffffffL);
                        }
                        String upper = "%__wide_store_" + uid++;
                        lowered.add("  " + upper + " = getelementptr i8, ptr " + pointer + ", i32 4");
                        lowered.add("  store i32 " + lo + ", ptr " + pointer + ", align 1");
                        lowered.add("  store i32 " + hi + ", ptr " + upper + ", align 1");
                        continue;
                    }
                }
                if (line.strip().matches("(?:%[\\w.]+ = load|store)(?: volatile)? i64,?.*"))
                    throw new IllegalArgumentException(function.name() + ": unsupported i64 memory value: " + line.strip());
                lowered.add(line);
            }
            body.clear(); body.addAll(lowered);
        }

        TranslationOutput translate(String staticDataInclude) {
            ParseResult pr = parseIR(irText);
            for (IrFunction function : pr.functions) lowerWideMemoryCopies(function);
            runDCE(pr);
            for (String name : experimentalRegisterFunctions)
                if (pr.functions.stream().noneMatch(f -> f.name().equals(name)))
                    throw new IllegalArgumentException("experimental register-allocation function not found: " + name);
            List<String> out = new ArrayList<>();
            out.add("");
            if (!experimentalRegisterFunctions.isEmpty() || autoRegisterAllocation)
                out.add("; experimental-loop-register-allocation");
            out.add("\tcpu\t93C141");
            out.add(AsmPatterns.BANK_ZERO_ABI);
            out.add(AsmPatterns.STACK_POINTER_ABI);
            out.add("\tmaxmode\ton");
            out.add("\tinclude\t\"stddef96.inc\"");
            out.add("\tinclude\t\"HARDWARE.INC\"");
            out.add("\tinclude\t\"SYSTEM.INC\"");
            out.add("");
            // Globals
            Set<String> globalNames = pr.globals.stream().map(GlobalVar::name).collect(Collectors.toSet());
            Set<String> rawAsmCallees = pr.functions.stream().filter(FuncTranslator::computeIsRawAsm)
                .map(IrFunction::name).collect(Collectors.toSet());
            Map<String, Set<String>> rawAsmClobbers = new LinkedHashMap<>();
            for (IrFunction raw : pr.functions) if (rawAsmCallees.contains(raw.name())) {
                Map<String, String> equates = new HashMap<>(FuncTranslator.emittedEqu);
                List<String> rawCode = new FuncTranslator(raw, globalNames, pr.structLayouts).translate();
                Set<String> effects = Boolean.parseBoolean(System.getProperty("ngpc.trustBiosWrappers", "true"))
                    && FuncTranslator.trustedBiosWrapper(raw.name(), rawCode)
                    ? (BankRegisterConfig.enabled() ? Set.copyOf(BankRegisterConfig.BANK3) : Set.of())
                    : FuncTranslator.summarizeRawClobbers(rawCode);
                FuncTranslator.emittedEqu.clear();
                FuncTranslator.emittedEqu.putAll(equates);
                if (effects != null) rawAsmClobbers.put(raw.name(), effects);
            }
            emitGlobals(pr.globals, out, moduleName, pr.structLayouts);
            // Code
            out.add("; ---- code ----");
            out.add("");
            List<String[]> surveyRows = registerAllocationSurvey != null
                ? new ArrayList<>() : null;
            boolean parallelTranslate = surveyRows == null
                && Boolean.parseBoolean(System.getProperty("ngpc.parallelOpt", "true"))
                && pr.functions.size() >= 2;
            java.util.function.Function<IrFunction, List<String>> translateOne = func -> {
                foldSextI64Idiom(func);
                elideRedundantGlobalLoads(func);
                boolean hasOriginalAllocas = func.body().stream()
                    .anyMatch(line -> line.contains(" alloca "));
                if (!hasOriginalAllocas) narrowFunction(func);
                if (surveyRows != null) {
                    // Observation-only probe: run plan()/profitability() on every
                    // function (as if auto) without using the result for codegen.
                    FuncTranslator probe = new FuncTranslator(func, globalNames, pr.structLayouts);
                    probe.rawAsmCallees = rawAsmCallees;
                    configureRawCallSaves(probe, rawAsmClobbers);
                    probe.experimentalRegisterAllocation = true;
                    probe.autoRegisterAllocation = true;
                    probe.surveySink = surveyRows::add;
                    try {
                        probe.translate();
                    } catch (IllegalArgumentException | LoopRegisterAllocator.Unprofitable ignored) {
                        // The sink already recorded the outcome before the throw.
                    }
                }
                boolean explicit = experimentalRegisterFunctions.contains(func.name());
                IrFunction originalForAddressCost = new IrFunction(func.name(),func.retType(),func.params(),new ArrayList<>(func.body()));
                FuncTranslator ft = new FuncTranslator(func, globalNames, pr.structLayouts);
                ft.rawAsmCallees = rawAsmCallees;
                configureRawCallSaves(ft, rawAsmClobbers);
                ft.experimentalRegisterAllocation = explicit || autoRegisterAllocation;
                ft.autoRegisterAllocation = autoRegisterAllocation && !explicit;
                List<String> fnOut;
                boolean allocated;
                try {
                    fnOut = ft.translate();
                    allocated = ft.experimentalRegisterAllocation;
                } catch (IllegalArgumentException | LoopRegisterAllocator.Unprofitable decline) {
                    // Auto self-selection: an unsupported or unprofitable region reverts
                    // to the default backend. An explicitly requested function keeps the
                    // failure fatal so an opt-in that cannot be honored is loud.
                    if (!ft.autoRegisterAllocation) throw decline;
                    FuncTranslator fallback = new FuncTranslator(func, globalNames, pr.structLayouts);
                    fallback.rawAsmCallees = rawAsmCallees;
                    configureRawCallSaves(fallback, rawAsmClobbers);
                    fnOut = fallback.translate();
                    allocated = false;
                }
                if (!allocated && Boolean.parseBoolean(System.getProperty("ngpc.loopAddressRecurrences", "false"))
                        && Boolean.parseBoolean(System.getProperty("ngpc.costGateAddressRecurrences", "true"))
                        && func.body().stream().anyMatch(s -> s.contains("%__addrrec_"))) {
                    FuncTranslator baseline = new FuncTranslator(originalForAddressCost,globalNames,pr.structLayouts);
                    baseline.suppressAddressRecurrences = true;
                    baseline.rawAsmCallees = rawAsmCallees;
                    configureRawCallSaves(baseline,rawAsmClobbers);
                    baseline.experimentalRegisterAllocation = explicit || autoRegisterAllocation;
                    baseline.autoRegisterAllocation = autoRegisterAllocation && !explicit;
                    List<String> unchanged;
                    try { unchanged = baseline.translate(); }
                    catch (IllegalArgumentException | LoopRegisterAllocator.Unprofitable decline) {
                        if (!baseline.autoRegisterAllocation) throw decline;
                        baseline = new FuncTranslator(originalForAddressCost,globalNames,pr.structLayouts);
                        baseline.suppressAddressRecurrences = true;
                        baseline.rawAsmCallees = rawAsmCallees;
                        configureRawCallSaves(baseline,rawAsmClobbers);
                        unchanged = baseline.translate();
                    }
                    List<String> beforeEstimate = addressCostOptimized(unchanged);
                    List<String> afterEstimate = addressCostOptimized(fnOut);
                    long beforeCost = addressRecurrenceCost(beforeEstimate), afterCost = addressRecurrenceCost(afterEstimate);
                    long beforeInstructions=addressRecurrenceCost(beforeEstimate,true);
                    long afterInstructions=addressRecurrenceCost(afterEstimate,true);
                    Map<String,Long> beforeBlocks=addressBlockCosts(beforeEstimate),afterBlocks=addressBlockCosts(afterEstimate);
                    boolean worseBlock=beforeBlocks.entrySet().stream().anyMatch(e ->
                        afterBlocks.containsKey(e.getKey()) && afterBlocks.get(e.getKey())>e.getValue());
                    if (afterCost >= beforeCost || afterInstructions >= beforeInstructions || worseBlock) {
                        fnOut = unchanged;
                        func.body().clear();
                        func.body().addAll(originalForAddressCost.body());
                        System.err.println("[address-recurrence-cost] rejected " + func.name() + ": " + beforeCost + " -> " + afterCost
                            + "; weighted instructions " + beforeInstructions + " -> " + afterInstructions);
                    } else System.err.println("[address-recurrence-cost] accepted " + func.name() + ": " + beforeCost + " -> " + afterCost);
                }
                if (!allocated) fnOut = eliminateSpills(fnOut);
                if (ft.interruptSaves.equals(FuncTranslator.ISR_REGS)) fnOut = trimIsrSaves(fnOut);
                String abiTag = returnAbiTag(func.retType());
                if (abiTag != null && !ft.isInterrupt && !ft.isRawAsm
                        && fnOut.stream().noneMatch(line -> AsmPatterns.parse(line).op().equals("reti"))) {
                    fnOut = new ArrayList<>(fnOut);
                    int entry = fnOut.indexOf("_" + func.name() + ":");
                    if (entry >= 0) fnOut.add(entry + 1, abiTag);
                }
                List<String> block = new ArrayList<>(fnOut.size() + 3);
                if (allocated) block.add(AsmOptimizer.PROTECTED_BEGIN + func.name());
                block.addAll(fnOut);
                if (allocated) block.add(AsmOptimizer.PROTECTED_END + func.name());
                block.add("");
                return block;
            };
            if (parallelTranslate) {
                int fnCount = pr.functions.size();
                @SuppressWarnings("unchecked")
                List<String>[] translated = new List[fnCount];
                List<Integer> parallelIdx = new ArrayList<>(fnCount);
                for (int fi = 0; fi < fnCount; fi++) {
                    IrFunction func = pr.functions.get(fi);
                    if (FuncTranslator.computeIsRawAsm(func)) translated[fi] = translateOne.apply(func);
                    else parallelIdx.add(fi);
                }
                parallelIdx.parallelStream().forEach(fi -> translated[fi] = translateOne.apply(pr.functions.get(fi)));
                for (int fi = 0; fi < fnCount; fi++) out.addAll(translated[fi]);
            } else {
                for (IrFunction func : pr.functions) out.addAll(translateOne.apply(func));
            }
            // In auto mode the module marker is emitted eagerly; if no function was
            // actually allocated (all declined), drop it so AsmOptimizer does not see
            // a marker without fences and skip optimizing the whole module.
            if (out.stream().noneMatch(l -> l.startsWith(AsmOptimizer.PROTECTED_BEGIN)))
                out.remove("; experimental-loop-register-allocation");

            if (surveyRows != null) {
                StringBuilder csv = new StringBuilder("function,outcome,score,detail\n");
                for (String[] r : surveyRows) {
                    csv.append(r[0]).append(',').append(r[1]).append(',')
                       .append(r[2]).append(',').append(r[3].replace(',', ';')).append('\n');
                }
                try {
                    Files.writeString(Path.of(registerAllocationSurvey), csv.toString());
                    System.err.println("[register-allocation-survey] wrote " + surveyRows.size()
                        + " rows to " + registerAllocationSurvey);
                } catch (java.io.IOException e) {
                    System.err.println("[register-allocation-survey] write failed: " + e.getMessage());
                }
            }

            out.add("");
            emitC9HRuntime(out);
            out.add("\tend");
            out = AsmOptimizer.forwardAllocatedCounters(out);
            out = AsmOptimizer.mergeTerminalLoopContext(out);
            out = AsmOptimizer.trimAllocatedLoopSaves(out, pr.functions.stream()
                .filter(f -> isVoidRetType(f.retType())).map(IrFunction::name).collect(Collectors.toSet()));
            out.removeIf(LoopRegisterAllocator.CONTEXT_END::equals);
            out = AsmOptimizer.removeUnusedAllocatedBankSaves(out);
            out = AsmOptimizer.compactAllocatedFrames(out);
            List<String> finalOut = out;
            // Scoped allocator frames require whole-function fences, not just loop fences.
            {
                finalOut = AsmOptimizer.optimizeUnprotected(out, Ir2Tlcs900::peepholeEliminate);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::simplifyBoolBranchPatterns);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::simplifyZeroCompareBranches);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::optimizeByteZeroExtendPairs);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::removeRedundantByteClearBeforeMask);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::removeRedundantMaskBeforeMask);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::removeRedundantOrAfterAndForZeroBranch);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::foldXhlDisplacement);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::foldReloadIntoAluMemOperand);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::foldPushImmediate);
                // NOTE: foldIncDec (add/sub r,#n -> inc/dec n,r) is DISABLED. It caused a
                // bomberman regression (black screen in-game): bisected to a single fold
                // (`add xwa,7`->`inc 7,xwa` in the cursor-palette setup) that flips a
                // good VRAM state to broken, even though inc/add are arithmetically equal
                // and the flag-liveness gate (flagsAreDeadAfter) reports flags dead. The
                // mechanism (likely a code-size/layout or jump-shortening interaction —
                // inc is 4 bytes shorter than add r,#imm32) is not fully understood, and an
                // optimization that can't be proven safe and demonstrably breaks a target
                // must not ship. The win is marginal (a few bytes). foldPushImmediate is
                // proven safe (stack-effect stream byte-identical) and stays enabled.
                finalOut = AsmOptimizer.removeLabelsOutsideProtected(finalOut, Ir2Tlcs900::removeUnreferencedLabels);
                finalOut = stripUnusedRuntimeHelpers(finalOut);
                finalOut = AsmOptimizer.removeLabelsOutsideProtected(finalOut, Ir2Tlcs900::removeUnreferencedLabels);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::simplifyBoolBranchPatterns);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::simplifyZeroCompareBranches);
                finalOut = AsmOptimizer.optimizeUnprotected(finalOut, Ir2Tlcs900::removeRedundantOrAfterAndForZeroBranch);
            }
            if (staticDataInclude == null) {
                return new TranslationOutput(String.join("\n", finalOut) + "\n", null);
            }

            int dataStart = finalOut.indexOf("; ---- ROM constants ----");
            int codeStart = finalOut.indexOf("; ---- code ----");
            if (dataStart < 0 || codeStart <= dataStart) {
                return new TranslationOutput(String.join("\n", finalOut) + "\n", "");
            }

            List<String> assembly = new ArrayList<>(finalOut.subList(0, dataStart));
            assembly.add("\tinclude\t\"" + staticDataInclude + "\"");
            assembly.add("");
            assembly.addAll(finalOut.subList(codeStart, finalOut.size()));
            String staticData = String.join("\n", finalOut.subList(dataStart, codeStart)) + "\n";
            return new TranslationOutput(String.join("\n", assembly) + "\n", staticData);
        }

        /**
         * Whole-program dead-code elimination.
         *
         * Roots:
         *   - `main` (if present) â€" the sole entry point in CC900 ABI.
         *   - Any function or global whose address is taken in a live global
         *     initializer (transitively). Function pointers stashed in ROM
         *     tables and struct fields (e.g. `sod_img.draw` callbacks) are
         *     reachable this way, not via `call`.
         *
         * Edges: every "@name" token that appears in a live function's body
         * or a live global's initializer is a reference to another function
         * or global. We take the transitive closure over these edges and
         * drop everything not reached.
         *
         * External-linkage note: because inputs are all *.ll files
         * concatenated (whole-program view), there is no "someone else might
         * call it" case â€" if nothing in the linked set references a symbol
         * and it isn't `main` or address-taken from a live root, it's dead.
         */
        static void runDCE(ParseResult pr) {
            Map<String, IrFunction> funcByName = new LinkedHashMap<>();
            for (IrFunction f : pr.functions) funcByName.put(f.name(), f);
            Map<String, GlobalVar> globByName = new LinkedHashMap<>();
            for (GlobalVar g : pr.globals) globByName.put(g.name(), g);
            // Mandatory cart-header globals â€" always kept regardless of reachability.
            Set<String> mandatoryGlobals = Set.of(
                "Licensed", "ptr", "CartID", "System", "CartTitle", "Reserved");
            Set<String> liveFuncs   = new LinkedHashSet<>();
            Set<String> liveGlobals = new LinkedHashSet<>();
            Deque<String> worklist  = new ArrayDeque<>();
            // Seed mandatory globals so they are never pruned.
            for (String mg : mandatoryGlobals) {
                if (globByName.containsKey(mg)) {
                    if (liveGlobals.add(mg)) worklist.push(mg);
                }
            }

            // Seed roots: main() is always live if present.
            if (funcByName.containsKey("main")) {
                liveFuncs.add("main");
                worklist.push("main");
            }

            // Include a leading '.' so private globals like @.str.18 are matched;
            // the old [A-Za-z_] start missed every @.str reference, letting DCE drop
            // string constants that live functions actually use.
            Pattern refPat = Pattern.compile("@([A-Za-z_.][A-Za-z0-9_.]*)");
            while (!worklist.isEmpty()) {
                String name = worklist.pop();
                String body;
                if (funcByName.containsKey(name)) {
                    body = String.join("\n", funcByName.get(name).body());
                } else if (globByName.containsKey(name)) {
                    body = globByName.get(name).init();
                } else {
                    // External symbol (declare-only, or C9H runtime) â€" no body to scan.
                    continue;
                }

                Matcher m = refPat.matcher(body);
                while (m.find()) {
                    String ref = m.group(1);
                    if (ref.equals(name)) continue;                 // self-ref
                    if (funcByName.containsKey(ref)) {
                        if (liveFuncs.add(ref)) worklist.push(ref);
                    } else if (globByName.containsKey(ref)) {
                        if (liveGlobals.add(ref)) worklist.push(ref);
                    }

                    // else: external declare or _C9H_* helper â€" nothing to do.
                }
            }

            // Report and filter.
            List<String> deadFuncs = pr.functions.stream()
                .map(IrFunction::name)
                .filter(n -> !liveFuncs.contains(n))
                .toList();
            List<String> deadGlobals = pr.globals.stream()
                .map(GlobalVar::name)
                .filter(n -> !liveGlobals.contains(n))
                .toList();
            if (!funcByName.containsKey("main")) {
                System.err.println("[DCE] no `main` found across inputs -- leaving all symbols in place");
                return;
            }

            pr.functions.removeIf(f -> !liveFuncs.contains(f.name()));
            pr.globals.removeIf(g -> !liveGlobals.contains(g.name()));
            System.err.println("[DCE] kept " + liveFuncs.size() + " function(s), "
                + liveGlobals.size() + " global(s); "
                + "dropped " + deadFuncs.size() + " function(s), "
                + deadGlobals.size() + " global(s)");
            if (!deadFuncs.isEmpty()) {
                System.err.println("[DCE] dead functions: " + String.join(", ", deadFuncs));
            }

            if (!deadGlobals.isEmpty()) {
                System.err.println("[DCE] dead globals: "   + String.join(", ", deadGlobals));
            }
        }

        /**
         * i32 -> i16 narrowing pre-pass.
         *
         * clang at -O0 integer-promotes u16 C arithmetic to i32:
         *   %a = zext i16 %x to i32 ; %b = add i32 %a, %c ; ... ; %t = trunc i32 %r to i16
         * The translator emits full 32-bit code (xwa/xhl pairs, extz, 4-byte slots) for
         * every i32 op. On the 16-bit TLCS-900 that is wasteful when the value is
         * semantically u16. Codegen width is driven entirely by the type token
         * (irTypeBits), so retyping a provably-narrowable computation cone from i32 to
         * i16 in the raw IR text makes emitBinop/etc. emit compact 16-bit code with no
         * other change.
         *
         * A "narrowable cone" is a set of i32 SSA values such that every value:
         *   (a) is produced by a narrowable op â€" add/sub/mul/and/or/xor, or shl by a
         *       CONSTANT amount â€" or is a `zext iK->i32` leaf (K<=16); AND
         *   (b) has every use either as an operand of another narrowable cone member, or
         *       as the source of a `trunc i32->i16` (the ONLY permitted cone exit).
         *
         * Soundness: add/sub/mul/and/or/xor/shl produce identical LOW 16 bits in 16-bit
         * vs 32-bit two's complement. Because the only cone exit is trunc->i16, no
         * consumer ever reads bits >= 16, so the high half is dead. Every operation that
         * DOES read bits >= 16 â€" lshr/ashr, variable-amount shl, div/rem, icmp, i64
         * widening (sext/zext to i64), store of the i32, call arg, ret, ptrtoint, use as
         * a GEP index â€" is a hard poison barrier and keeps its whole cone i32. "Narrow
         * the whole cone or none": computed by fixpoint. DO NOT admit an i32 store/ret/
         * icmp as a cone exit â€" that would make shl/mul unsound.
         *
         * Poison discrimination needs no special-casing: a poison consumer line (GEP,
         * store, call, icmp, shift-RHS, i64 cast, ...) never matches the PRODUCER or
         * TRUNC regex, so the value's use on it falls through to POISON automatically.
         */
        // Loop-invariant global-load hoisting.

        // -------------------------------------------------------------------------
        // Interprocedural mod-check: for each function, which @globals may be written
        // (transitively), and whether it (transitively) reaches an external/unknown
        // callee (which could write anything). Computed once for the whole module.

        static final class ModInfo {
            final Map<String, Set<String>> modGlobals = new HashMap<>();   // fn -> globals it/callees write
            final Map<String, Boolean>     reachesExternal = new HashMap<>();
            // A call to `callee` inside a loop is safe to hoist `@g` past iff the callee
            // reaches no external code and does not (transitively) write @g.
            boolean callSafeFor(String callee, String g) {
                if (reachesExternal.getOrDefault(callee, true)) return false;
                return !modGlobals.getOrDefault(callee, Set.of()).contains(g);
            }
        }

        static final Pattern P_STORE_GLOBAL =
            Pattern.compile("\\bstore\\b.*,\\s*ptr\\s+@([A-Za-z0-9_.$]+)\\b");

        static final Pattern P_CALL_TARGET =
            Pattern.compile("\\bcall\\b[^@]*@([A-Za-z0-9_.$]+)\\s*\\(");
        static ModInfo computeModInfo(List<IrFunction> functions) {
            ModInfo mi = new ModInfo();
            Set<String> defined = functions.stream().map(IrFunction::name).collect(Collectors.toSet());
            // Direct writes + direct callees + external flag.
            Map<String, Set<String>> directWrites = new HashMap<>();
            Map<String, Set<String>> callees      = new HashMap<>();
            Map<String, Boolean>     directExternal = new HashMap<>();
            for (IrFunction f : functions) {
                Set<String> w = new HashSet<>();
                Set<String> c = new HashSet<>();
                boolean ext = false;
                for (String raw : f.body()) {
                    Matcher ms = P_STORE_GLOBAL.matcher(raw);
                    while (ms.find()) w.add(ms.group(1));
                    Matcher mc = P_CALL_TARGET.matcher(raw);
                    while (mc.find()) {
                        String callee = mc.group(1);
                        c.add(callee);
                        if (!defined.contains(callee)) ext = true;   // unknown/external
                    }
                }

                directWrites.put(f.name(), w);
                callees.put(f.name(), c);
                directExternal.put(f.name(), ext);
            }

            // Transitive closure over the call graph (bounded fixpoint).
            for (IrFunction f : functions) {
                mi.modGlobals.put(f.name(), new HashSet<>(directWrites.get(f.name())));
                mi.reachesExternal.put(f.name(), directExternal.get(f.name()));
            }

            boolean changed = true;
            while (changed) {
                changed = false;
                for (IrFunction f : functions) {
                    String fn = f.name();
                    Set<String> mg = mi.modGlobals.get(fn);
                    boolean rx = mi.reachesExternal.get(fn);
                    for (String callee : callees.get(fn)) {
                        if (!defined.contains(callee)) continue; // external already flagged
                        if (mg.addAll(mi.modGlobals.getOrDefault(callee, Set.of()))) changed = true;
                        if (!rx && mi.reachesExternal.getOrDefault(callee, true)) { rx = true; changed = true; }
                    }

                    mi.reachesExternal.put(fn, rx);
                }
            }

            return mi;
        }

        // Hoist loop-invariant `load T, ptr @global` out of natural loops into the
        // Hoist loop-invariant `load T, ptr @global` out of natural loops into the
        // loop preheader. Sound and conservative. Runs on raw IR
        static void hoistLoopInvariantGlobals(IrFunction f, ModInfo mods) {
            List<String> body = f.body();
            if (body.isEmpty() || mods == null) return;

            // --- split into IR-order blocks (label -> [startIdx, endIdxExclusive]) ---
            // A label line looks like "N:" or "name:"; the entry block has no label.
            List<String> labels = new ArrayList<>();       // block label ("" for entry)
            List<Integer> starts = new ArrayList<>();       // first instr index (after label line)
            List<Integer> labelLineIdx = new ArrayList<>(); // index of the label line itself (-1 for entry)
            labels.add(""); starts.add(0); labelLineIdx.add(-1);
            Pattern pLabel = Pattern.compile("^([A-Za-z0-9_.$]+):\\s*(;.*)?$");
            for (int i = 0; i < body.size(); i++) {
                Matcher ml = pLabel.matcher(body.get(i).strip());
                if (ml.matches()) {
                    labels.add(ml.group(1));
                    labelLineIdx.add(i);
                    starts.add(i + 1);
                }
            }

            int nb = labels.size();
            if (nb < 2) return;   // no labelled blocks → no loop
            // block end = next block's label line (or body end)
            int[] blkEnd = new int[nb];
            for (int b = 0; b < nb; b++) {
                blkEnd[b] = (b + 1 < nb) ? labelLineIdx.get(b + 1) : body.size();
            }

            Map<String, Integer> labelToBlk = new HashMap<>();
            for (int b = 0; b < nb; b++) labelToBlk.put(labels.get(b), b);
            Pattern pBr    = Pattern.compile("\\bbr\\s+label\\s+%([A-Za-z0-9_.$]+)");
            Pattern pBrCc  = Pattern.compile("\\bbr\\s+i1\\s+\\S+,\\s*label\\s+%([A-Za-z0-9_.$]+),\\s*label\\s+%([A-Za-z0-9_.$]+)");
            Pattern pLoadG = Pattern.compile("^%([A-Za-z0-9_.$]+)\\s*=\\s*load\\s+([^,\\s]+),\\s*ptr\\s+@([A-Za-z0-9_.$]+),");
            Pattern pStoreNonGlobal = Pattern.compile("^store\\b.*,\\s*ptr\\s+%");
            Pattern pStoreGlobal    = Pattern.compile("^store\\b.*,\\s*ptr\\s+@([A-Za-z0-9_.$]+)");
            Pattern pCall  = Pattern.compile("\\bcall\\b");
            Pattern pCallTgt = P_CALL_TARGET;

            // --- find one natural loop: a back-edge br to an earlier block ---
            // header block index hb, latch block lb with hb <= (blk of br target) and
            // the branch target block index < the branching block index.
            int headerBlk = -1, latchBlk = -1;
            outer:
            for (int b = nb - 1; b >= 1; b--) {
                for (int i = starts.get(b); i < blkEnd[b]; i++) {
                    String s = body.get(i).strip();
                    Matcher mb = pBr.matcher(s);
                    if (mb.find()) {
                        Integer tgt = labelToBlk.get(mb.group(1));
                        if (tgt != null && tgt < b) { headerBlk = tgt; latchBlk = b; break outer; }
                    }
                }
            }

            if (headerBlk < 0) return;   // no loop found
            // Loop body = contiguous blocks [headerBlk .. latchBlk]. Require contiguity
            // (all these blocks form the loop; no external entries other than via header).
            // Instruction index range of the loop:
            int loopLo = starts.get(headerBlk);
            int loopHi = blkEnd[latchBlk];
            // Preheader = the UNIQUE block (outside the loop) whose terminator branches to
            // the header. If not unique, skip.
            int preheaderBlk = -1;
            for (int b = 0; b < nb; b++) {
                if (b >= headerBlk && b <= latchBlk) continue;   // inside loop
                boolean branchesToHeader = false;
                for (int i = starts.get(b); i < blkEnd[b]; i++) {
                    String s = body.get(i).strip();
                    Matcher mb = pBr.matcher(s);
                    while (mb.find()) if (labels.get(headerBlk).equals(mb.group(1))) branchesToHeader = true;
                    Matcher mc = pBrCc.matcher(s);
                    if (mc.find()) {
                        if (labels.get(headerBlk).equals(mc.group(1))
                            || labels.get(headerBlk).equals(mc.group(2))) branchesToHeader = true;
                    }
                }

                if (branchesToHeader) {
                    if (preheaderBlk >= 0) return;   // not unique → skip
                    preheaderBlk = b;
                }
            }

            if (preheaderBlk < 0) return;

            // --- gather loop facts ---
            // Local allocas: stores through these %ptrs are stack writes that provably
            // cannot alias a @global, so they don't block hoisting. Only a store through
            // an UNKNOWN pointer (not a local alloca) forces the conservative bail.
            Set<String> localAllocas = new HashSet<>();
            Pattern pAllocaDef = Pattern.compile("^%([A-Za-z0-9_.$]+)\\s*=\\s*alloca\\b");
            for (String raw : body) {
                Matcher ma = pAllocaDef.matcher(raw.strip());
                if (ma.find()) localAllocas.add(ma.group(1));
            }

            Pattern pStorePtrName = Pattern.compile(",\\s*ptr\\s+%([A-Za-z0-9_.$]+)");
            Set<String> storedGlobals = new HashSet<>();   // @globals stored in the loop
            boolean unknownPtrStore = false;               // store through a non-alloca %ptr
            List<String> loopCallTargets = new ArrayList<>();
            boolean loopHasUnknownCall = false;
            for (int i = loopLo; i < loopHi; i++) {
                String s = body.get(i).strip();
                Matcher mg = pStoreGlobal.matcher(s);
                if (mg.find()) storedGlobals.add(mg.group(1));
                if (pStoreNonGlobal.matcher(s).find()) {
                    // store ..., ptr %p â€" safe only if %p is a known local alloca.
                    Matcher mp = pStorePtrName.matcher(s);
                    if (mp.find()) {
                        if (!localAllocas.contains(mp.group(1))) unknownPtrStore = true;
                    } else {
                        unknownPtrStore = true;
                    }
                }

                if (pCall.matcher(s).find()) {
                    Matcher mc = pCallTgt.matcher(s);
                    if (mc.find()) loopCallTargets.add(mc.group(1));
                    else loopHasUnknownCall = true;   // indirect call → unknown
                }
            }

            if (unknownPtrStore) return;   // conservative anti-alias: unknown pointer may hit a global

            // --- find hoistable invariant global loads in the loop body ---
            // Candidate: `%k = load T, ptr @g` where @g not stored in loop, not volatile,
            // and every in-loop call is safe to hoist @g past.
            // Track the max numeric SSA id to mint fresh temp names.
            long maxId = 0;
            Pattern pNumId = Pattern.compile("%(\\d+)\\b");
            for (String raw : body) {
                Matcher mn = pNumId.matcher(raw);
                while (mn.find()) maxId = Math.max(maxId, Long.parseLong(mn.group(1)));
            }

            record Hoist(int lineIdx, String oldName, String type, String global, String newName) {}
            List<Hoist> hoists = new ArrayList<>();
            long nextId = maxId + 1;
            for (int i = loopLo; i < loopHi; i++) {
                String s = body.get(i).strip();
                if (s.contains("volatile")) continue;
                Matcher ml = pLoadG.matcher(s);
                if (!ml.find()) continue;
                String oldName = "%" + ml.group(1), type = ml.group(2), g = ml.group(3);
                if (storedGlobals.contains(g)) continue;      // written in loop → variant
                if (loopHasUnknownCall) continue;             // indirect call → unsafe
                boolean callsSafe = true;
                for (String callee : loopCallTargets) {
                    if (!mods.callSafeFor(callee, g)) { callsSafe = false; break; }
                }

                if (!callsSafe) continue;
                hoists.add(new Hoist(i, oldName, type, g, "%__licm" + (nextId++)));
            }

            if (hoists.isEmpty()) return;

            // --- rewrite: delete in-loop loads, substitute uses, insert preheader loads ---
            // Build substitution map old->new, and the set of lines to delete.
            Map<String, String> subst = new HashMap<>();
            Set<Integer> deleteLines = new HashSet<>();
            for (Hoist h : hoists) { subst.put(h.oldName(), h.newName()); deleteLines.add(h.lineIdx()); }
            List<String> newBody = new ArrayList<>(body.size() + hoists.size());
            int preheaderTerminatorIdx = -1;
            // find the terminator line of the preheader (its last br/ret in the block range)
            for (int i = starts.get(preheaderBlk); i < blkEnd[preheaderBlk]; i++) {
                String s = body.get(i).strip();
                if (s.startsWith("br ") || s.startsWith("ret") || s.startsWith("switch")) {
                    preheaderTerminatorIdx = i; break;
                }
            }

            for (int i = 0; i < body.size(); i++) {
                if (i == preheaderTerminatorIdx) {
                    // Insert hoisted loads just before the preheader's terminator.
                    for (Hoist h : hoists) {
                        newBody.add("  " + h.newName() + " = load " + h.type()
                                    + ", ptr @" + h.global() + ", align 2");
                    }
                }

                if (deleteLines.contains(i)) continue;   // drop the in-loop load
                String line = body.get(i);
                // Substitute uses of hoisted names (word-boundary on the % token).
                if (!subst.isEmpty()) {
                    for (Map.Entry<String, String> e : subst.entrySet()) {
                        // %old not followed by an identifier char → replace with %new
                        line = line.replaceAll(Pattern.quote(e.getKey()) + "(?![A-Za-z0-9_.$])",
                                               Matcher.quoteReplacement(e.getValue()));
                    }
                }

                newBody.add(line);
            }

            body.clear();
            body.addAll(newBody);
            System.err.println("[licm] " + f.name() + ": hoisted " + hoists.size()
                + " invariant global load(s): "
                + hoists.stream().map(Hoist::global).distinct().collect(Collectors.joining(", ")));
        }

        /**
         * Correctness pre-pass: fold LLVM's 32→64 sign-extension idiom.
         *
         * clang expresses `sext i32 -> i64` (typically to feed a signed GEP index) as a
         * pair of full-width i64 shifts:
         *     %b = shl  i64 %a, 32
         *     %c = ashr i64 %b, 32          ; ("ashr exact" when a nsw guarantees it)
         * %c is %a with its low 32 bits sign-extended through bits 32..63.
         *
         * The translator models every value in a 32-bit register (XWA) â€" bits >= 32 are
         * never represented. It lowers each shift literally via emitShift, so `shl i64,32`
         * becomes `sla 32, xwa` on a 32-BIT register: the count exceeds the register width
         * and the value is annihilated (then `sra 32, xwa` on the result yields 0/-1).
         * The GEP index collapses to 0/garbage â€" the collision/array read hits the wrong
         * tile. (This is exactly the LEFT/UP wall miscompile: the negative index arm
         * `map_x + (spr>>3) - 1 + ...` is the only place a signed i64 GEP index appears.)
         *
         * Because we only ever consume the low 32 bits (24-bit addresses, 32-bit value
         * model), sign-extension into bits 32..63 is dead: %c is semantically identical to
         * %a for every downstream use. So we drop both shifts and alias %b and %c to %a.
         * This is unconditional (a correctness fix, not an optimization) and general: any
         * `shl i64 X,32 ; ashr i64 X,32` sext idiom is folded, in any function.
         */
        static void foldSextI64Idiom(IrFunction f) {
            List<String> body = f.body();
            Pattern pShl  = Pattern.compile(
                "^\\s*%([\\w.]+)\\s*=\\s*shl\\s+(?:(?:nsw|nuw)\\s+)*i64\\s+(%[\\w.]+),\\s*32\\s*$");
            Pattern pAshr = Pattern.compile(
                "^\\s*%([\\w.]+)\\s*=\\s*ashr\\s+(?:exact\\s+)?i64\\s+(%[\\w.]+),\\s*32\\s*$");
            Map<String,String> alias = new HashMap<>();   // %shl / %ashr result -> %source
            for (int i = 0; i < body.size() - 1; i++) {
                Matcher ms = pShl.matcher(body.get(i));
                if (!ms.matches()) continue;
                String shlDst = "%" + ms.group(1), src = ms.group(2);
                Matcher ma = pAshr.matcher(body.get(i + 1));
                if (!ma.matches() || !ma.group(2).equals(shlDst)) continue;
                String ashrDst = "%" + ma.group(1);
                // Resolve source through any alias already recorded.
                String root = alias.getOrDefault(src, src);
                alias.put(shlDst, root);
                alias.put(ashrDst, root);
                body.set(i,     "  ; sext-i64 idiom folded: " + shlDst + " = shl "  + src + ", 32");
                body.set(i + 1, "  ; sext-i64 idiom folded: " + ashrDst + " = ashr " + shlDst + ", 32");
            }

            if (alias.isEmpty()) return;
            // Rewrite every remaining use of an aliased value to its root source.
            for (int i = 0; i < body.size(); i++) {
                String line = body.get(i);
                if (line.contains("; sext-i64 idiom folded")) continue;
                for (Map.Entry<String,String> e : alias.entrySet()) {
                    // Whole-token replacement: %old not followed by an identifier char.
                    line = line.replaceAll(Pattern.quote(e.getKey()) + "(?![\\w.$])",
                                           Matcher.quoteReplacement(e.getValue()));
                }

                body.set(i, line);
            }

            System.err.println("[sext-i64] " + f.name() + ": folded "
                + (alias.size() / 2) + " sign-extend idiom(s)");
        }

        /**
         * Redundant global-load elimination (per basic block).
         *
         * clang `-O3` reloads a linker global (`%x = load T, ptr @g`) after every store it
         * cannot prove non-aliasing â€" notably stores to a fixed hardware address expressed
         * as `store ..., ptr inttoptr (i32 N to ptr)` (e.g. the 0x9000 scroll-plane VRAM
         * write in the unrolled fill body). On this target a linker `@global` and a fixed
         * MMIO/VRAM constant address never alias, so those reloads are pure overhead â€" in
         * initScreen alone, @map_x/@map_y/@map/@map_w are reloaded ~42 times.
         *
         * This value-numbers global loads within each basic block: the first `load @g`
         * caches its SSA result; a later `load @g` (same type) with no intervening
         * invalidation is rewritten to reuse the cached value and deleted. Invalidation is
         * deliberately conservative:
         *   - a `store ..., ptr @g` invalidates @g;
         *   - a `store` through ANY pointer that is NOT a fixed `inttoptr(...)` constant
         *     invalidates ALL cached globals (an unknown %ptr might alias a global â€" a GEP
         *     into a *different* named global would be safe, but we don't prove that here);
         *   - any `call` invalidates ALL cached globals;
         *   - a label (block boundary) clears the cache entirely (keeps it a sound,
         *     dominator-free per-block pass â€" the unrolled fill is one straight-line block).
         * volatile loads/stores are never cached or reused.
         */
        static void elideRedundantGlobalLoads(IrFunction f) {
            List<String> body = f.body();
            Pattern pLoadG  = Pattern.compile(
                "^\\s*%([\\w.]+)\\s*=\\s*load\\s+(?:volatile\\s+)?([^,\\s]+),\\s*ptr\\s+@([\\w.$]+)\\s*(?:,.*)?$");
            Pattern pStoreG = Pattern.compile("^\\s*store\\b.*,\\s*ptr\\s+@([\\w.$]+)\\s*(?:,.*)?$");
            // store through a destination pointer token: capture the pointer operand.
            Pattern pStoreDst = Pattern.compile("^\\s*store\\b.*$");
            Pattern pLabel  = Pattern.compile("^\\s*[\\w.$]+:\\s*(;.*)?$");
            Pattern pCall   = Pattern.compile("\\bcall\\b");
            Map<String,String> avail = new HashMap<>();   // "@g|type" -> SSA value (e.g. %11)
            Map<String,String> alias = new HashMap<>();    // redundant %load -> cached %value
            Set<Integer> deleteLines = new HashSet<>();
            for (int i = 0; i < body.size(); i++) {
                String s = body.get(i);
                String t = s.strip();
                if (pLabel.matcher(t).matches()) { avail.clear(); continue; }

                Matcher ml = pLoadG.matcher(s);
                if (ml.matches() && !t.contains("volatile")) {
                    String dst = "%" + ml.group(1), type = ml.group(2), g = ml.group(3);
                    String key = "@" + g + "|" + type;
                    String cached = avail.get(key);
                    if (cached != null) {
                        alias.put(dst, cached);      // reuse the earlier load's value
                        deleteLines.add(i);
                    } else {
                        avail.put(key, dst);         // first load of @g in this block
                    }

                    continue;
                }

                // Invalidations.
                Matcher msg = pStoreG.matcher(s);
                if (msg.matches()) {
                    // store to @g: drop every cached entry for that global (any type).
                    String g = msg.group(1);
                    avail.keySet().removeIf(k -> k.startsWith("@" + g + "|"));
                    continue;
                }

                Matcher mst = pStoreDst.matcher(s);
                if (mst.matches()) {
                    // An integer-derived pointer is not an alias proof: arbitrary
                    // code may deliberately address a linker global numerically.
                    // Also accept complete inline expressions, not just one token.
                    avail.clear();
                    continue;
                }

                if (pCall.matcher(s).find()) { avail.clear(); continue; }
                if (t.matches(".*\\b(?:atomicrmw|cmpxchg|fence|invoke)\\b.*")) avail.clear();
            }

            if (alias.isEmpty()) return;
            // Rewrite uses of every redundant load to its cached value, then drop the loads.
            List<String> out = new ArrayList<>(body.size());
            for (int i = 0; i < body.size(); i++) {
                if (deleteLines.contains(i)) continue;
                String line = body.get(i);
                for (Map.Entry<String,String> e : alias.entrySet()) {
                    line = line.replaceAll(Pattern.quote(e.getKey()) + "(?![\\w.$])",
                                           Matcher.quoteReplacement(e.getValue()));
                }

                out.add(line);
            }

            body.clear();
            body.addAll(out);
            System.err.println("[gvn-load] " + f.name() + ": elided "
                + alias.size() + " redundant global load(s)");
        }

        static void narrowFunction(IrFunction f) {
            List<String> body = f.body();
            final int n = body.size();
            Pattern pDef    = Pattern.compile("^\\s*%([\\w.]+)\\s*=\\s*(.*)$");
            Pattern pProd   = Pattern.compile(
                "^(add|sub|mul|and|or|xor|shl)\\s+((?:(?:nsw|nuw|exact)\\s+)*)i32\\s+(\\S+?),\\s*(\\S+)$");
            Pattern pZext16 = Pattern.compile("^zext\\s+(i\\d+)\\s+(\\S+?)\\s+to\\s+i32$");
            Pattern pTrunc  = Pattern.compile("^trunc\\s+i32\\s+(\\S+?)\\s+to\\s+i16$");
            Pattern pDivRem = Pattern.compile(
                "^(udiv|sdiv|urem|srem)\\s+((?:(?:nsw|nuw|exact)\\s+)*)i32\\s+(\\S+?),\\s*(\\S+)$");
            Pattern pName   = Pattern.compile("%([\\w.]+)");
            // Conservative unsigned upper bound for each i32 SSA value (saturating past
            // 0xFFFF to WIDE). Used to prove a div/rem dividend fits so the op can narrow
            // to the native 16-bit DIV/DIVS (32/16 word form). Sound because every bound
            // is an over-approximation: if we say <=0x7FFF it truly is.
            final long WIDE = 0x1_0000L;   // "does not fit 16 bits"
            Map<String,Long> bound = computeBounds(body, pDef, pName);
            // Phase 1: classify every SSA def.
            Map<String,Integer> defLine = new HashMap<>();
            Map<String,String>  defKind = new HashMap<>();   // PRODUCER | ZEXT16 | OTHER
            Map<String,String>  rhsOf   = new HashMap<>();
            for (int i = 0; i < n; i++) {
                Matcher md = pDef.matcher(body.get(i));
                if (!md.matches()) continue;
                String dst = md.group(1);
                String rhs = md.group(2).trim().replaceAll(",?\\s*align\\s+\\d+\\s*$", "").trim();
                defLine.put(dst, i);
                rhsOf.put(dst, rhs);
                Matcher mp = pProd.matcher(rhs);
                if (mp.matches()) {
                    // shl narrowable only with a constant shift amount (variable-count
                    // 16- vs 32-bit shifts differ for count >= 16).
                    boolean ok = !mp.group(1).equals("shl") || parseImmediate(mp.group(4)).isPresent();
                    defKind.put(dst, ok ? "PRODUCER" : "OTHER");
                    continue;
                }

                // Divide/remainder: normally a poison barrier (right-shift-like: it reads
                // bits >= 16). BUT it can narrow to the native 16-bit DIV/DIVS when the
                // dividend provably fits the width the result is interpreted in:
                //   unsigned (udiv/urem): dividend and divisor <= 0xFFFF
                //   signed   (sdiv/srem): dividend and divisor <= 0x7FFF   (else i16 would
                //     read them as negative and disagree with the i32 op)
                Matcher mdr = pDivRem.matcher(rhs);
                if (mdr.matches()) {
                    boolean signed = mdr.group(1).startsWith("s");
                    long lim = signed ? 0x7FFFL : 0xFFFFL;
                    long bl = operandBound(mdr.group(3), bound, WIDE);
                    long br = operandBound(mdr.group(4), bound, WIDE);
                    defKind.put(dst, (bl <= lim && br <= lim && br >= 1) ? "PRODUCER" : "OTHER");
                    continue;
                }

                Matcher mz = pZext16.matcher(rhs);
                if (mz.matches() && irTypeBits(mz.group(1)) <= 16) { defKind.put(dst, "ZEXT16"); continue; }
                defKind.put(dst, "OTHER");
            }

            // Phase 2: build use edges. kind: 0=NARROW_OP operand, 1=TRUNC_SINK, 2=POISON.
            Map<String,List<int[]>> uses = new HashMap<>();
            Map<Integer,String>     lineDefName = new HashMap<>();
            for (int i = 0; i < n; i++) {
                Matcher md = pDef.matcher(body.get(i));
                String dstHere = md.matches() ? md.group(1) : null;
                String rhs = md.matches() ? md.group(2).trim() : body.get(i).trim();
                lineDefName.put(i, dstHere);
                Matcher mt = pTrunc.matcher(rhs);
                Matcher mp = pProd.matcher(rhs);
                boolean prodConsumer = mp.matches()
                    && (!mp.group(1).equals("shl") || parseImmediate(mp.group(4)).isPresent());
                boolean truncConsumer = mt.matches();
                Set<String> ops = new LinkedHashSet<>();
                Matcher mu = pName.matcher(rhs);
                while (mu.find()) ops.add(mu.group(1));
                for (String v : ops) {
                    if (!defLine.containsKey(v)) continue;   // param / global / not our def
                    int kind;
                    if (truncConsumer && mt.group(1).equals("%" + v)) kind = 1;
                    else if (prodConsumer
                             && (mp.group(3).equals("%" + v) || mp.group(4).equals("%" + v))) kind = 0;
                    else kind = 2;
                    uses.computeIfAbsent(v, k -> new ArrayList<>()).add(new int[]{i, kind});
                }
            }

            // Phase 3: fixpoint. Start optimistic (all producers + zext16 leaves), then
            // drop any value with a poison use or a narrow-op use whose consumer is not
            // (or no longer) narrowable. Monotone removal => terminates.
            Set<String> N = new LinkedHashSet<>();
            for (var e : defKind.entrySet())
                if (e.getValue().equals("PRODUCER") || e.getValue().equals("ZEXT16")) N.add(e.getKey());
            boolean changed = true;
            while (changed) {
                changed = false;
                List<String> drop = new ArrayList<>();
                for (String v : N) {
                    for (int[] u : uses.getOrDefault(v, List.of())) {
                        if (u[1] == 2) { drop.add(v); break; }
                        if (u[1] == 0) {
                            String c = lineDefName.get(u[0]);
                            if (c == null || !N.contains(c)) { drop.add(v); break; }
                        }
                    }
                }

                if (!drop.isEmpty()) { N.removeAll(drop); changed = true; }
            }

            // Phase 4: rewrite the narrowable set.
            //
            // Producers are retyped i32 -> i16 in place. zext16 leaves and trunc sinks
            // become identities once their cone is i16 (a zext of an i16 value that is
            // now used as i16, and a trunc-to-i16 of a value that is now i16), so instead
            // of emitting `add i16 %x, 0` no-op copies we copy-propagate: alias the dead
            // def to its source and substitute references. This removes the def line
            // entirely (SSA dominance guarantees the source is in scope at every use).
            int narrowed = 0;
            Map<String,String> alias = new LinkedHashMap<>();  // deadDef -> source value token (e.g. "%8")
            // 4a: producers -> retype operand i32 -> i16; zext16 leaves -> alias to source.
            for (String v : N) {
                int i = defLine.get(v);
                String line = body.get(i);
                if (defKind.get(v).equals("PRODUCER")) {
                    // Anchored after "= op flags" so only the operand type token is hit,
                    // never a cast's "to i32". Includes div/rem when a bounds check
                    // classified them narrowable (dividend/divisor provably fit).
                    body.set(i, line.replaceFirst(
                        "(=\\s*(?:add|sub|mul|and|or|xor|shl|udiv|sdiv|urem|srem)\\s+(?:(?:nsw|nuw|exact)\\s+)*)i32(\\s)",
                        "$1i16$2"));
                } else { // ZEXT16: the zext is now identity â€" alias %v to its source.
                    Matcher mz = pZext16.matcher(rhsOf.get(v)); mz.matches();
                    alias.put("%" + v, mz.group(2));           // e.g. %9 -> %8
                    String indent = line.substring(0, line.indexOf('%'));
                    body.set(i, indent + "; narrowed: %" + v + " = zext " + mz.group(2));
                }

                narrowed++;
            }

            // 4b: trunc sinks whose source is narrowed -> alias to source (now i16).
            for (int i = 0; i < n; i++) {
                Matcher md = pDef.matcher(body.get(i));
                if (!md.matches()) continue;
                Matcher mt = pTrunc.matcher(md.group(2).trim());
                if (!mt.matches() || !mt.group(1).startsWith("%")) continue;
                String src = mt.group(1).substring(1);
                if (!N.contains(src)) continue;
                alias.put("%" + md.group(1), mt.group(1));     // %t -> %v
                String line = body.get(i);
                String indent = line.substring(0, line.indexOf('%'));
                body.set(i, indent + "; narrowed: %" + md.group(1) + " = trunc " + mt.group(1));
            }

            // 4c: resolve alias chains (a trunc of a value that is itself an alias target,
            // or a zext whose source is later aliased), then substitute every reference.
            if (!alias.isEmpty()) {
                for (String k : new ArrayList<>(alias.keySet())) {
                    String t = alias.get(k);
                    Set<String> seen = new HashSet<>();
                    while (alias.containsKey(t) && seen.add(t)) t = alias.get(t);
                    alias.put(k, t);
                }

                // Word-boundary-safe replacement of each dead SSA name with its source.
                // Sort longest-first so %12 is not partially matched inside %120.
                List<String> deads = new ArrayList<>(alias.keySet());
                deads.sort((a, b) -> b.length() - a.length());
                for (int i = 0; i < n; i++) {
                    String line = body.get(i);
                    if (line.contains("; narrowed:") || !line.contains("%")) continue;
                    boolean hit = false;
                    for (String dead : deads) if (line.contains(dead)) { hit = true; break; }
                    if (!hit) continue;
                    for (String dead : deads) {
                        // \Q..\E literal; negative lookahead so %12 doesn't match %123.
                        line = line.replaceAll(java.util.regex.Pattern.quote(dead) + "(?![\\w.])",
                                               java.util.regex.Matcher.quoteReplacement(alias.get(dead)));
                    }

                    body.set(i, line);
                }
            }

            if (narrowed > 0) {
                System.err.println("[narrow] " + f.name() + ": narrowed " + narrowed + " i32 value(s) to i16");
            }
        }

        /**
         * Conservative unsigned upper bound for every i32 SSA value in the body,
         * saturating at WIDE (0x10000) meaning "may exceed 0xFFFF / unknown". Used only
         * to prove a div/rem dividend&divisor fit so the op can safely narrow to the
         * native 16-bit DIV/DIVS. Every bound over-approximates, so a reported "<=0x7FFF"
         * is always true. Single linear pass in SSA order (defs precede uses at -O0).
         */
        static Map<String,Long> computeBounds(List<String> body, Pattern pDef, Pattern pName) {
            final long WIDE = 0x1_0000L;
            Map<String,Long> b = new HashMap<>();
            Pattern pZ = Pattern.compile("^zext\\s+(?:nneg\\s+)?(i\\d+)\\s+(\\S+)\\s+to\\s+i(?:16|32)$");
            Pattern pOp = Pattern.compile(
                "^(add|sub|and|or|xor|mul|shl|lshr)\\s+(?:(?:nsw|nuw|exact)\\s+)*i(8|16|32)\\s+(\\S+?),\\s*(\\S+)$");
            Map<String,Long> phiSeed = seedInductionBounds(body, pDef, WIDE);
            for (int pass = 0; pass < 2; pass++) {
            for (String line : body) {
                Matcher md = pDef.matcher(line);
                if (!md.matches()) continue;
                String dst = md.group(1);
                String rhs = md.group(2).trim().replaceAll(",?\\s*align\\s+\\d+\\s*$", "").trim();
                long v;
                Matcher mz = pZ.matcher(rhs);
                Matcher mo = pOp.matcher(rhs);
                if (phiSeed.containsKey(dst)) {
                    v = phiSeed.get(dst);
                } else if (mz.matches()) {
                    int k = irTypeBits(mz.group(1));
                    long typeMax = k >= 16 ? 0xFFFFL : ((1L << k) - 1);
                    long srcB = boundOf(mz.group(2), b, WIDE);
                    v = Math.min(srcB, typeMax);
                } else if (mo.matches()) {
                    String op = mo.group(1);
                    int opBits = Integer.parseInt(mo.group(2));
                    long typeMax = opBits >= 32 ? WIDE : ((1L << opBits) - 1);
                    long l = boundOfTyped(mo.group(3), b, opBits, WIDE);
                    long r = boundOfTyped(mo.group(4), b, opBits, WIDE);
                    v = switch (op) {
                        case "add" -> opBits == 32 ? sat(l + r, WIDE) : (l + r <= typeMax ? l + r : typeMax);
                        case "sub" -> (opBits == 32 && rhs.contains("nuw")) ? l : (opBits == 32 ? WIDE : typeMax);
                        case "and" -> Math.min(l, r);
                        case "or", "xor" -> Math.min(sat(l + r, WIDE), typeMax);
                        case "lshr" -> (parseImmediate(mo.group(4)).isPresent() && r < 32)
                                ? Math.min((opBits == 32 && l >= WIDE ? 0xFFFF_FFFFL : Math.min(l, typeMax)) >>> r, WIDE)
                                : typeMax;
                        default -> WIDE;
                    };
                } else {
                    v = WIDE;
                }
                b.put(dst, Math.min(v, WIDE));
            }
            }
            return b;
        }

        static long boundOfTyped(String tok, Map<String, Long> b, int opBits, long WIDE) {
            OptionalLong imm = parseImmediate(tok);
            if (imm.isPresent()) {
                long v = imm.getAsLong();
                if (opBits < 32) v &= ((1L << opBits) - 1);
                return (v < 0 || v >= WIDE) ? WIDE : v;
            }
            return boundOf(tok, b, WIDE);
        }

        // Recognize counted-loop induction variables and return a sound unsigned upper
        // bound for each. A phi `%i = phi i32 [ C0, ... ], [ %next, ... ]` where
        // `%next = add [nuw nsw] i32 %i, C1` (C1 >= 0) and %i or %next is compared against
        // a constant limit N (`icmp eq/ne/ult/ule/slt/sle`) is bounded by max(C0, N-1) â€"
        // clamped to <= 0xFFFF only when that proof holds, else omitted (caller sees WIDE).
        static Map<String,Long> seedInductionBounds(List<String> body, Pattern pDef, long WIDE) {
            Map<String,Long> seed = new HashMap<>();
            Pattern pPhi = Pattern.compile(
                "^phi\\s+i32\\s+\\[\\s*(\\S+?),.*?\\],\\s*\\[\\s*(\\S+?),.*?\\]\\s*$");
            Pattern pInc = Pattern.compile(
                "^add\\s+(?:(?:nuw|nsw)\\s+)*i32\\s+(\\S+?),\\s*(\\S+)$");
            Pattern pCmp = Pattern.compile(
                "^icmp\\s+(eq|ne|ult|ule|slt|sle)\\s+i32\\s+(\\S+?),\\s*(\\S+)$");
            // Collect def rhs per name.
            Map<String,String> rhsOf = new HashMap<>();
            for (String line : body) {
                Matcher md = pDef.matcher(line);
                if (md.matches()) rhsOf.put(md.group(1),
                        md.group(2).trim().replaceAll(",?\\s*align\\s+\\d+\\s*$", "").trim());
            }

            for (Map.Entry<String,String> e : rhsOf.entrySet()) {
                String phiName = e.getKey();
                Matcher mphi = pPhi.matcher(e.getValue());
                if (!mphi.matches()) continue;
                String initTok = mphi.group(1), stepTok = mphi.group(2);
                OptionalLong initImm = parseImmediate(initTok);
                if (initImm.isEmpty() || initImm.getAsLong() < 0) continue;
                if (!stepTok.startsWith("%")) continue;
                // The back-edge value must be `add %phi, C1` (C1 >= 0), i.e. a monotone
                // non-decreasing counter derived from this same phi.
                String stepRhs = rhsOf.get(stepTok.substring(1));
                if (stepRhs == null) continue;
                Matcher minc = pInc.matcher(stepRhs);
                if (!minc.matches()) continue;
                String incBase = minc.group(1), incAmt = minc.group(2);
                OptionalLong incImm = parseImmediate(incAmt);
                if (!("%" + phiName).equals(incBase) || incImm.isEmpty() || incImm.getAsLong() < 0) continue;
                // Find a constant limit N from an icmp on the phi or its increment.
                long limit = -1;
                for (String rhs2 : rhsOf.values()) {
                    Matcher mc = pCmp.matcher(rhs2);
                    if (!mc.matches()) continue;
                    String a = mc.group(2), c = mc.group(3);
                    boolean onIv = a.equals("%" + phiName) || a.equals(stepTok);
                    if (!onIv) continue;
                    OptionalLong lim = parseImmediate(c);
                    if (lim.isPresent() && lim.getAsLong() >= 0) { limit = lim.getAsLong(); break; }
                }

                if (limit < 0) continue;
                // Sound upper bound: the counter starts at C0 and every value reaching a
                // use is < N (the compare exits at N), so max is max(C0, N-1). Only seed
                // when it proves the value fits 16 bits.
                long bnd = Math.max(initImm.getAsLong(), limit - 1);
                if (bnd <= 0xFFFFL) {
                    seed.put(phiName, bnd);
                    seed.put(stepTok.substring(1), Math.min(bnd + incImm.getAsLong(), WIDE));
                }
            }

            return seed;
        }

        /** Bound of a producer operand token: constant -> its value; %name -> its bound; else WIDE. */
        static long boundOf(String tok, Map<String,Long> b, long WIDE) {
            OptionalLong imm = parseImmediate(tok);
            if (imm.isPresent()) { long v = imm.getAsLong(); return (v < 0 || v >= WIDE) ? WIDE : v; }
            if (tok.startsWith("%")) return b.getOrDefault(tok.substring(1), WIDE);
            return WIDE;
        }

        /** Public helper mirroring boundOf for the div/rem operand check in narrowFunction. */
        static long operandBound(String tok, Map<String,Long> b, long WIDE) {
            return boundOf(tok, b, WIDE);
        }

        static long sat(long v, long WIDE) { return (v < 0 || v >= WIDE) ? WIDE : v; }
        static void emitC9HRuntime(List<String> out) {
            out.add("");
            // _C9H_mullu : unsigned 16×16 → low-16  (far __cdecl)
            //   (XSP+0..3)=far-ret, (XSP+4..5)=RHS, (XSP+6..7)=LHS
            //   Returns: HL = product low 16.  Clobbers WA, BC, DE.
            //   Algorithm: shift-and-add, 16 iterations.
            //   Counter goes in HL (saved/restored around XDE accumulator use).
            //   We use XDE as accumulator and keep the loop counter in L so it
            //   is not clobbered by "sla 1, wa" (which shifts the A register).
            out.add("_C9H_mullu:");
            out.add("\tpush xbc");
            out.add("\tpush xde");
            out.add("\tld de, 0");
            out.add("\tld wa, (xsp+14)");  // multiplicand â€" offset +8 due to push xbc + push xde
            out.add("\tld bc, (xsp+12)");  // multiplier   â€" offset +8 due to push xbc + push xde
            out.add("\tld hl, 16");        // loop counter in HL (not WA!)
            out.add("._mul16_loop:");
            out.add("\tsrl 1, bc");
            out.add("\tjr NC, ._mul16_skip");
            out.add("\tadd de, wa");
            out.add("._mul16_skip:");
            out.add("\tsla 1, wa");
            out.add("\tsub hl, 1");        // decrement counter (HL, not A)
            out.add("\tjr NZ, ._mul16_loop");
            out.add("\tld hl, de");
            out.add("\tpop xde");
            out.add("\tpop xbc");
            out.add("\tret");
            out.add("");
            // _C9H_divlu : unsigned 32÷32 → quot:XHL, rem:XDE  (far __cdecl)
            //   (XSP+4..7)=divisor, (XSP+8..11)=dividend
            //   Algorithm: shift-and-subtract (non-restoring), 32 iterations.
            //   Registers: XWA=running dividend, XBC=divisor, XDE=remainder, XHL=quotient
            out.add("_C9H_divlu:");
            out.add("\tpush xbc");
            out.add("\tld xwa, (xsp+12)");  // dividend  â€" offset +4 due to push xbc
            out.add("\tld xbc, (xsp+8)");   // divisor   â€" offset +4 due to push xbc
            out.add("\tld xde, 0");
            out.add("\tld xhl, 0");
            out.add("\tld l, 32");           // loop counter in L (low byte of XHL, safe: XHL=0 until end)
            out.add("._div32u_loop:");
            out.add("\tsla 1, xwa");           // CF = old MSB of dividend
            out.add("\tadc xde, xde");         // remainder = (remainder<<1)|CF
            out.add("\tcp xde, xbc");
            out.add("\tjr C, ._div32u_nosub");
            out.add("\tsub xde, xbc");
            out.add("\tor xwa, 1");            // set quotient bit in LSB of XWA
            out.add("._div32u_nosub:");
            out.add("\tsub l, 1");             // decrement counter (L not aliased to XWA/XDE/XBC)
            out.add("\tjr NZ, ._div32u_loop");
            out.add("\tld xhl, xwa");          // quotient → XHL
            out.add("\tpop xbc");
            out.add("\tret");
            //   Sign strategy: negate the operands if needed, delegate to _C9H_divlu,
            //   then derive both result signs from the original stack arguments. Do not
            //   keep the quotient sign in B: loading the divisor into XBC overwrites B.
            //   The remainder takes the dividend's sign; the quotient is negative when
            //   the original operand signs differ.
            out.add("_C9H_divls:");
            out.add("\tpush xbc");
            // Fast path for the common i32/i16 case. DIVS performs signed 32/16
            // division and packs remainder:quotient into XWA. Fall back to the
            // full software divider when the divisor or quotient does not fit i16.
            out.add("\tld xbc, (xsp+8)");
            out.add("\tld wa, bc");
            out.add("\texts xwa");
            out.add("\tcp xwa, xbc");
            out.add("\tjr NZ, ._div32s_full");
            out.add("\tld xwa, (xsp+12)");
            out.add("\tdivs xwa, bc");
            out.add("\tjr OV, ._div32s_full");
            out.add("\tld xde, xwa");
            out.add("\tsra 8, xde");
            out.add("\tsra 8, xde");
            out.add("\tld hl, wa");
            out.add("\texts xhl");
            out.add("\tpop xbc");
            out.add("\tret");
            out.add("._div32s_full:");
            out.add("\tld xwa, (xsp+12)");        // dividend â€" offset +4 due to push xbc
            out.add("\tbit 7, (xsp+15)");          // sign bit of dividend high byte
            out.add("\tjr Z, ._divs_div_ok");
            out.add("\txor xwa, 0FFFFFFFFh");       // negate xwa: ~x + 1
            out.add("\tadd xwa, 1");
            out.add("._divs_div_ok:");
            out.add("\tld xbc, (xsp+8)");          // divisor â€" offset +4 due to push xbc
            out.add("\tbit 7, (xsp+11)");          // sign bit of divisor high byte
            out.add("\tjr Z, ._divs_dvs_ok");
            out.add("\txor xbc, 0FFFFFFFFh");       // negate xbc: ~x + 1
            out.add("\tadd xbc, 1");
            out.add("._divs_dvs_ok:");
            out.add("\tpush xwa");                 // dividend → (xsp+8)
            out.add("\tpush xbc");                 // divisor  → (xsp+4)
            out.add("\tcall _C9H_divlu");
            out.add("\tadd xsp, 8");
            out.add("\tbit 7, (xsp+15)");          // dividend negative?
            out.add("\tjr Z, ._divs_rem_ok");
            out.add("\txor xde, 0FFFFFFFFh");       // negate xde: ~x + 1
            out.add("\tadd xde, 1");
            out.add("._divs_rem_ok:");
            out.add("\tbit 7, (xsp+15)");          // compare original operand signs
            out.add("\tjr Z, ._divs_div_positive");
            out.add("\tbit 7, (xsp+11)");
            out.add("\tjr NZ, ._divs_quot_ok");     // negative / negative
            out.add("\tjr ._divs_quot_negative");   // negative / positive
            out.add("._divs_div_positive:");
            out.add("\tbit 7, (xsp+11)");
            out.add("\tjr Z, ._divs_quot_ok");
            out.add("._divs_quot_negative:");       // positive / negative
            out.add("\txor xhl, 0FFFFFFFFh");       // negate xhl: ~x + 1
            out.add("\tadd xhl, 1");
            out.add("._divs_quot_ok:");
            out.add("\tpop xbc");
            out.add("\tret");
            out.add("");
            // _C9H_sll / _C9H_sra / _C9H_srl — shift HL by A bits, return HL
            //   (XSP+4..5)=shift count, (XSP+6..7)=value.  Returns HL.
            // Uses hardware variable shift `<mnem> a, hl` (A&0x0F, 0=16) for 1..15.
            for (String[] helper : new String[][]{
                    {"_C9H_sll", "sll"},
                    {"_C9H_sra", "sra"},
                    {"_C9H_srl", "srl"}}) {
                String hname = helper[0], mnem = helper[1];
                out.add(hname + ":");
                out.add("\tld hl, (xsp+6)");
                out.add("\tld a, (xsp+4)");
                out.add("\tor a, a");
                out.add("\tjr Z, ._" + mnem + "_done");
                out.add("\tcp a, 16");
                out.add("\tjr C, ._" + mnem + "_var");
                out.add(mnem.equals("sra") ? "\tsra 16, hl" : "\tld hl, 0");
                out.add("\tret");
                out.add("._" + mnem + "_var:");
                out.add("\t" + mnem + " a, hl");
                out.add("._" + mnem + "_done:");
                out.add("\tret");
                out.add("");
            }

            // _C9H_mul32 : 32×32 → low-32  (far __cdecl)
            //   (XSP+4..7)=RHS, (XSP+8..11)=LHS.  Returns XHL = product low 32 bits.
            //   Signed and unsigned agree on the low 32 bits, so one helper serves both.
            // Three unsigned 16x16 products; high*high is outside low 32 bits.
            // Preserve the existing far-cdecl stack and callee-save contract.
            out.addAll(mul32HelperAssembly());
            out.add("");
            // _C9H_sll32 / _C9H_sra32 / _C9H_srl32 — shift XHL by count, return XHL.
            //   (XSP+4..5)=shift count (16-bit), (XSP+6..9)=value (32-bit). Returns XHL.
            // Uses hardware `<mnem> 16, xhl` + variable `<mnem> a, xhl` instead of a 1-bit loop.
            for (String[] helper : new String[][]{
                    {"_C9H_sll32", "sla"},   // logical left == arithmetic left
                    {"_C9H_sra32", "sra"},
                    {"_C9H_srl32", "srl"}}) {
                String hname = helper[0], mnem = helper[1];
                out.add(hname + ":");
                out.add("\tld xhl, (xsp+6)");
                out.add("\tld a, (xsp+4)");
                out.add("\tcp a, 32");
                out.add("\tjr C, ._" + hname + "_ok");
                if (mnem.equals("sra")) {
                    out.add("\tsra 16, xhl");
                    out.add("\tsra 16, xhl");
                } else {
                    out.add("\tld xhl, 0");
                }
                out.add("\tret");
                out.add("._" + hname + "_ok:");
                out.add("\tbit 4, a");
                out.add("\tjr Z, ._" + hname + "_lo");
                out.add("\t" + mnem + " 16, xhl");
                out.add("._" + hname + "_lo:");
                out.add("\tand a, 0fh");
                out.add("\tjr Z, ._" + hname + "_done");
                out.add("\t" + mnem + " a, xhl");
                out.add("._" + hname + "_done:");
                out.add("\tret");
                out.add("");
            }
        }
    }

    /** Generic far-cdecl low-32 product, based on three 16x16 partial products.
     * After saves: RHS at SP+12, LHS at SP+16. XBC/XDE are preserved;
     * XWA and flags are scratch, XHL is the returned product. */
    static List<String> mul32HelperAssembly() {
        return List.of("_C9H_mul32:", "\tpush xbc", "\tpush xde",
            "\tld xwa, (xsp+16)", "\tld xbc, (xsp+12)",
            "\tld hl, qwa", "\tmul xhl, bc",
            "\tld de, qbc", "\tmul xde, wa", "\tadd xhl, xde",
            "\tld qhl, hl", "\tld hl, 0",
            "\tmul xwa, bc", "\tadd xhl, xwa",
            "\tpop xde", "\tpop xbc", "\tret");
    }

    // =========================================================================
    // Peephole: redundant stack-spill elimination
    //
    // The SSA-to-stack translator emits a spill for every SSA value, which
    // produces chains like:
    //
    //   ld wa, 0 / ld a, (xsp+N)   <- load from alloca slot N
    //   ld (xsp+M), a               <- spill to SSA slot M
    //   ld wa, 0 / ld a, (xsp+M)   <- immediately reload from M
    //   ld (xsp+P), a               <- spill to another slot P
    //   ld wa, 0 / ld a, (xsp+P)   <- immediately reload from P
    //   ... actual use ...
    //
    // Two rules, applied to a fixed point:
    //
    //   Rule A â€" store/load same slot same register:
    //     ld (xsp+N), R  followed immediately by  ld R, (xsp+N)
    //     → drop the load (value is already in R)
    //
    //   Rule B â€" load/store/reload triple:
    //     ld R, (xsp+N)  /  ld (xsp+M), R  /  ld R, (xsp+M)
    //     → drop lines 2 and 3 (value stays in R)
    //
    // "Immediately" means: no intervening non-comment, non-blank lines that
    // touch R or branch.  Labels are treated as barriers (a reload after a
    // label might be reached from elsewhere with a different register state).

    // =========================================================================

    // =========================================================================
    // Peephole: redundant stack-spill elimination
    //
    // Every IR value gets its own stack slot, producing chains like:
    //
    //   ld wa, 0 / ld a, (xsp+N)   <- load slot N (byte)
    //   extz xwa                    <- optional transform (zext/sext)
    //   ld (xsp+M), xwa             <- spill result to slot M
    //   ld xwa, (xsp+M)             <- immediate reload
    //   ... actual use of xwa ...
    //
    // A "load unit" is: optional "ld wa, 0", a stack load, and optional
    // single-register transforms (extz/exts).  The unit's effective register
    // is the register as it stands after all transforms.
    //
    // Two rules applied to a fixed point:
    //   Rule A: ld (xsp+N), R  then  ld R, (xsp+N)  → drop the reload
    //   Rule B: load-unit(→R, from N) / ld (xsp+M), R / load-unit(→R, from M)
    //           → drop the store and the second load-unit
    //
    // Labels are barriers.  Comments and blank lines are transparent.

    // =========================================================================

    /** Index of next non-dropped, non-blank, non-comment line >= start, or -1. */
    static int nextSig(List<String> lines, boolean[] drop, int start) {
        for (int i = start; i < lines.size(); i++) {
            if (!drop[i] && !lines.get(i).matches("^\\s*(;.*)?$")) return i;
        }

        return -1;
    }

    /**
     * ISR save trimming.
     *
     * An interrupt handler emitted by this translator opens with an unconditional
     * `push xwa/xhl/xde/xbc/xix/xiy` prologue and closes each return path with the
     * mirrored `pop` sequence before `reti`. That saves all six pairs even when the
     * body only clobbers, say, WA and HL — 4 wasted push/pop pairs on every entry
     * of a per-frame handler.
     *
     * This pass removes the push (and its matching pops before every reti in the
     * same function) for any of the six registers that the body never writes.
     * Correctness: a register that is never written cannot be corrupted, so the
     * interrupted code sees it unchanged whether or not we saved it. Dropping a
     * push and ALL its matching pops keeps XSP balanced on every path.
     *
     * Guard: only functions whose prologue is EXACTLY the six-push ISR sequence
     * right after the label are touched, and only registers proven unclobbered are
     * dropped. `add xsp,N` frame lines and argument offsets are unaffected because
     * they are computed relative to XSP AFTER the (retained) saves — and ISRs in
     * practice take no parameters, so no arg offset depends on the dropped saves.
     */
    static List<String> trimIsrSaves(List<String> in) {
        final List<String> isrRegs = List.of("xwa", "xhl", "xde", "xbc", "xix", "xiy");
        // Locate a function label line (column-0 "_name:") whose next six non-blank
        // lines are exactly the ISR pushes in order.
        int labelIdx = -1;
        for (int i = 0; i < in.size(); i++) {
            String t = in.get(i);
            if (!t.matches("^_[\\w.$]+:\\s*$")) continue;
            // Collect the next 6 significant lines.
            List<Integer> pushIdx = new ArrayList<>();
            int j = i + 1;
            for (; j < in.size() && pushIdx.size() < 6; j++) {
                String s = in.get(j).trim();
                if (s.isEmpty() || s.startsWith(";")) continue;
                if (s.equals("push " + isrRegs.get(pushIdx.size()))) pushIdx.add(j);
                else break;
            }

            if (pushIdx.size() != 6) continue;   // not the ISR prologue shape
            // Function body spans until the next column-0 label or end of list.
            int end = in.size();
            for (int k = j; k < in.size(); k++) {
                if (in.get(k).matches("^_[\\w.$]+:\\s*$")) { end = k; break; }
            }

            // Determine which of the six regs the body clobbers. Belt-and-braces:
            // a reg counts as clobbered if clobbersReg says so OR its family name
            // is even mentioned anywhere in the body (guards against any opcode
            // clobbersReg does not model — we never drop a save we're unsure about).
            Map<String, Set<String>> fam = Map.of(
                "xwa", Set.of("xwa","wa","a","w"), "xhl", Set.of("xhl","hl","l","h"),
                "xde", Set.of("xde","de","e","d"), "xbc", Set.of("xbc","bc","b","c"),
                "xix", Set.of("xix","ix"), "xiy", Set.of("xiy","iy"));
            // A call anywhere in the ISR body means we cannot safely trim any saves:
            // the callee (and its transitive callees, including inline asm) may use
            // any register without saving it, so we must keep all 6 ISR saves.
            boolean hasCall = false;
            for (int k = j; k < end; k++) {
                String s = in.get(k).trim();
                if (s.startsWith("call ") || s.startsWith("calr ")) { hasCall = true; break; }
            }
            if (hasCall) { labelIdx = i; continue; }

            Set<String> clobbered = new LinkedHashSet<>();
            for (String reg : isrRegs) {
                boolean touched = false;
                for (int k = j; k < end && !touched; k++) {
                    String raw = in.get(k).trim();
                    // The handler's own save/restore of an ISR reg is not a clobber of
                    // the interrupted code's value — skip push/pop of any isrReg so the
                    // mirrored epilogue pops don't spuriously mark a reg as used.
                    if (raw.matches("(push|pop)\\s+(xwa|xhl|xde|xbc|xix|xiy)")) continue;
                    String body = raw.toLowerCase(Locale.ROOT);
                    if (clobbersReg(in.get(k), reg)) { touched = true; break; }
                    for (String r : fam.get(reg)) {
                        // Word-boundary match so "a" does not match inside "add"/"and".
                        if (body.matches(".*(?<![a-z0-9])" + r + "(?![a-z0-9]).*")) { touched = true; break; }
                    }
                }

                if (touched) clobbered.add(reg);
            }

            if (clobbered.size() == 6) { labelIdx = i; continue; } // nothing to trim; move on
            // Drop unclobbered pushes and their mirrored pops (before every reti).
            Set<Integer> dropLines = new LinkedHashSet<>();
            for (String reg : isrRegs) {
                if (clobbered.contains(reg)) continue;
                dropLines.add(pushIdx.get(isrRegs.indexOf(reg)));
                for (int k = j; k < end; k++) {
                    if (in.get(k).trim().equals("pop " + reg)) dropLines.add(k);
                }
            }

            if (!dropLines.isEmpty()) {
                List<String> out = new ArrayList<>(in.size());
                for (int k = 0; k < in.size(); k++) if (!dropLines.contains(k)) out.add(in.get(k));
                return trimIsrSaves(out);   // re-scan for further ISR functions
            }

            labelIdx = i;
        }

        return in;
    }

    static List<String> eliminateSpills(List<String> in) {
        Pattern pStore    = Pattern.compile("^\\s+ld\\s+\\(xsp\\+(\\d+)\\),\\s*(\\S+)\\s*(?:;.*)?$");
        Pattern pLoad     = Pattern.compile("^\\s+ld\\s+(\\S+),\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$");
        // Src-mem arithmetic/logical ALU instructions read slot N (group 1).
        Pattern pAluMemRead = Pattern.compile("^\\s+(?:add|sub|adc|sbc|and|or|xor)\\s+\\S+,\\s*\\(xsp\\+(\\d+)\\)\\s*(?:;.*)?$");
        Pattern pWaClear  = Pattern.compile("^\\s+ld\\s+wa,\\s*0\\s*(?:;.*)?$");
        Pattern pTransform = Pattern.compile("^\\s+(extz|exts)\\s+(xwa|xhl|a)\\s*(?:;.*)?$");
        Pattern pLabel    = Pattern.compile("^[.\\w].*:.*$");
        // Pure register-to-register move: "ld DST, SRC" where both operands are
        // register names (bare identifiers â€" no memory operand '(', no immediate).
        Pattern pRegMove  = Pattern.compile("^\\s+ld\\s+([a-z]\\w*),\\s*([a-z]\\w*)\\s*(?:;.*)?$");
        // A load unit: a sequence of lines that loads a value from a stack slot
        // into a register (possibly transforming it), with no side-effects on
        // other slots or branches.
        List<String> cur = new ArrayList<>(in);
        boolean changed = true;
        while (changed) {
            changed = false;
            boolean[] drop = new boolean[cur.size()];
            // Rule D: dead-store elimination.
            // Build a set of frame offsets that are actually read (adjusting for
            // SP changes from push instructions before each load).
            // A store ld(xsp+N) is live if a load reads the same physical slot
            // before the store is overwritten. Because push/pop shift XSP, the
            // reload's literal offset M relates to the store's offset N by the
            // net SP delta between them: M = N + (bytes pushed since the store).
            // We therefore scan forward from each store, tracking the SP delta,
            // and keep the store if any matching load is found.
            //
            // NB: only argument-marshalling pushes emitted after this store count.
            // The prologue callee-save pushes (push xbc/xde/xix/xiy) and the frame
            // `add xsp,-N` happen before the body and are already baked into every
            // slot offset, so they must never enter this delta â€" we only start
            // counting at the store itself, so they are naturally excluded.

            {

                Pattern pPush = Pattern.compile("\\s*push\\s+(\\S+)\\s*(?:;.*)?");
                Pattern pPop  = Pattern.compile("\\s*pop\\s+(\\S+)\\s*(?:;.*)?");
                Pattern pAddSp = Pattern.compile("\\s*add\\s+xsp,\\s*(-?\\d+)\\s*(?:;.*)?");
                for (int i = 0; i < cur.size(); i++) {
                    if (drop[i]) continue;
                    Matcher mSt = pStore.matcher(cur.get(i));
                    if (!mSt.matches()) continue;
                    int stOff = Integer.parseInt(mSt.group(1));
                    int spDelta = 0;       // bytes XSP has moved DOWN since the store
                    boolean live = false;
                    for (int j = i + 1; j < cur.size(); j++) {
                        if (drop[j]) continue;
                        String lj = cur.get(j);
                        // A label starts a new basic block: the slot may be read on a
                        // successor path we can't follow linearly. Treat as live
                        // (conservative â€" keep the store) rather than risk dropping a
                        // store whose only reader is in another block.
                        if (pLabel.matcher(lj).matches()) { live = true; break; }
                        Matcher mPush = pPush.matcher(lj);
                        if (mPush.matches()) {
                            spDelta += mPush.group(1).toLowerCase().startsWith("x") ? 4 : 2;
                            continue;
                        }

                        Matcher mPop = pPop.matcher(lj);
                        if (mPop.matches()) {
                            spDelta -= mPop.group(1).toLowerCase().startsWith("x") ? 4 : 2;
                            continue;
                        }

                        Matcher mAdd = pAddSp.matcher(lj);
                        if (mAdd.matches()) { spDelta -= Integer.parseInt(mAdd.group(1)); continue; }
                        Matcher mLd = pLoad.matcher(lj);
                        if (mLd.matches() && Integer.parseInt(mLd.group(2)) == stOff + spDelta) {
                            live = true; break;
                        }

                        // A src-mem ALU op reads the slot as its source operand.
                        Matcher mAlu = pAluMemRead.matcher(lj);
                        if (mAlu.matches() && Integer.parseInt(mAlu.group(1)) == stOff + spDelta) {
                            live = true; break;
                        }

                        // A later store to the same physical slot kills this store's value.
                        Matcher mSt2 = pStore.matcher(lj);
                        if (mSt2.matches() && Integer.parseInt(mSt2.group(1)) == stOff + spDelta) break;
                        // A branch may reach a reader earlier in textual order (a loop
                        // backedge) or on another successor. Linear forward scanning
                        // cannot prove the store dead across that CFG edge. Keep it.
                        String tj = lj.trim().toLowerCase(Locale.ROOT);
                        // A callee may read an escaped alloca, including one
                        // whose address was formed before this store. Likewise
                        // forming/passing a stack address defeats a linear
                        // direct-slot-only proof of deadness.
                        if (tj.startsWith("call ") || tj.startsWith("calr ")
                                || tj.contains("xsp") && !tj.startsWith("ld (xsp+")
                                    && !pLoad.matcher(lj).matches()
                                    && !pAluMemRead.matcher(lj).matches()) {
                            live = true; break;
                        }
                        if (tj.startsWith("jr ") || tj.startsWith("jrl ")
                                || tj.startsWith("jp ") || tj.startsWith("ret")
                                || tj.startsWith("reti")) {
                            live = true; break;
                        }
                    }

                    if (!live) { drop[i] = true; changed = true; }
                }
            }

            if (changed) {
                List<String> next = new ArrayList<>(cur.size());
                for (int i = 0; i < cur.size(); i++) if (!drop[i]) next.add(cur.get(i));
                cur = next;
                // Restart the full loop after dead-store removal; reload patterns
                // may now be eligible for elimination.
                drop = new boolean[cur.size()];
            }

            // Rule F: stack-slot copy-forward.
            //   ld R, (xsp+S)
            //   ld (xsp+D), R
            //   ...
            //   ld R, (xsp+D)
            // -> rewrite last load to ld R, (xsp+S) until S/D are redefined/barrier.
            // This is generic and especially helps O0-style temporary slot churn.
            for (int i = 0; i < cur.size(); i++) {
                if (drop[i]) continue;
                Matcher mLd = pLoad.matcher(cur.get(i));
                if (!mLd.matches()) continue;
                String reg = mLd.group(1);
                String srcOff = mLd.group(2);
                int j = nextSig(cur, drop, i + 1);
                if (j < 0) continue;
                Matcher mSt = pStore.matcher(cur.get(j));
                if (!mSt.matches()) continue;
                String dstOff = mSt.group(1);
                String stReg  = mSt.group(2);
                if (!stReg.equals(reg) || dstOff.equals(srcOff)) continue;
                int k = j;
                while (true) {
                    k = nextSig(cur, drop, k + 1);
                    if (k < 0) break;
                    String lk = cur.get(k);
                    if (isSlotForwardBarrier(lk, pLabel)) break;
                    Matcher mSt2 = pStore.matcher(lk);
                    if (mSt2.matches()) {
                        String off = mSt2.group(1);
                        if (off.equals(srcOff) || off.equals(dstOff)) break;
                        continue;
                    }

                    Matcher mLd2 = pLoad.matcher(lk);
                    if (mLd2.matches() && mLd2.group(1).equals(reg) && mLd2.group(2).equals(dstOff)) {
                        cur.set(k, "\tld " + reg + ", (xsp+" + srcOff + ")");
                        changed = true;
                    }
                }
            }

            Map<String, Integer> slotReads = null, slotWrites = null;
            for (int i = 0; i < cur.size(); i++) {
                if (drop[i]) continue;
                String line = cur.get(i);
                // Try to parse a load unit starting at i.
                LoadUnit lu = parseLoadUnit(cur, drop, i, pWaClear, pLoad, pTransform, pLabel);
                if (lu == null) {
                    // Rule E: register↔register round-trip.
                    //   ld R2, R1   (pure reg-to-reg move)
                    //   ld R1, R2   (immediate inverse move)
                    // The second move reads back a value R1 already holds, so it is
                    // dead. This appears when an SSA value is promoted into an index
                    // register (ld xix, xwa) and then reloaded on the very next
                    // instruction (ld xwa, xix). Because the reload is the *next*
                    // significant line, nothing runs between the two, R1 is unchanged,
                    // and dropping the reload is always safe. A label at j is a barrier
                    // (the reload may be reached from elsewhere with a different state).
                    Matcher mRR = pRegMove.matcher(line);
                    if (mRR.matches()) {
                        String dst = mRR.group(1), src = mRR.group(2);
                        int j = nextSig(cur, drop, i + 1);
                        if (j >= 0 && !pLabel.matcher(cur.get(j)).matches()) {
                            Matcher mRR2 = pRegMove.matcher(cur.get(j));
                            if (mRR2.matches()
                                    && mRR2.group(1).equals(src)   // ld R1, ...
                                    && mRR2.group(2).equals(dst)) { // ..., R2
                                drop[j] = true; changed = true;
                            }
                        }

                        continue;
                    }

                    // Rule A: ld (xsp+N), R  /  ld R, (xsp+N)  → drop the reload
                    Matcher mSt = pStore.matcher(line);
                    if (mSt.matches()) {
                        String off = mSt.group(1), reg = mSt.group(2);
                        int j = nextSig(cur, drop, i + 1);
                        if (j >= 0 && !pLabel.matcher(cur.get(j)).matches()) {
                            Matcher mLd = pLoad.matcher(cur.get(j));
                            if (mLd.matches() && mLd.group(1).equals(reg) && mLd.group(2).equals(off)) {
                                drop[j] = true; changed = true;
                            }
                        }

                        // Rule A-windowed: ld (xsp+N), R  /  <lines that neither clobber R
                        // nor touch slot N>  /  ld R, (xsp+N)  → drop the reload.
                        // The store leaves R holding slot N's value; if nothing in between
                        // changes R OR rewrites slot N, the reload is redundant. This
                        // catches the common `ld (N),xwa; ld (M),xother; ld xwa,(N)`
                        // spill-pair interleaving that adjacent Rule A misses. A write to
                        // slot N (a store to N, or a mem-dest ALU op on N) is a hard
                        // barrier: the reload would then fetch the *new* value.
                        {
                            int k = i;
                            int win = 0;
                            final int MAXWIN = 8;
                            while (win < MAXWIN) {
                                k = nextSig(cur, drop, k + 1);
                                if (k < 0) break;
                                String lk = cur.get(k);
                                if (pLabel.matcher(lk).matches()) break;   // barrier
                                if (isSlotForwardBarrier(lk, pLabel)) break;
                                // Reload of the same slot into the same register → redundant.
                                Matcher mLdk = pLoad.matcher(lk);
                                if (mLdk.matches() && mLdk.group(1).equals(reg)
                                        && mLdk.group(2).equals(off)) {
                                    drop[k] = true; changed = true;
                                    break;
                                }
                                // A write to slot N ends the window (value would change).
                                // Store to N:
                                Matcher mStk = pStore.matcher(lk);
                                if (mStk.matches() && mStk.group(1).equals(off)) break;
                                // Any other reference to (xsp+N) as a memory operand that
                                // could WRITE it (mem-dest ALU: `op (xsp+N), R`). Reads
                                // (`op R,(xsp+N)`, `ld R,(xsp+N)`) are harmless — the slot
                                // is unchanged — but a mem-DEST op writes it.
                                String memDest = "^\\s+\\S+\\s+\\(xsp\\+" + off + "\\),.*";
                                if (lk.matches(memDest)) break;
                                // R clobbered → value no longer valid for the reload.
                                if (clobbersReg(lk, reg)) break;
                                win++;
                            }
                        }

                        // Rule C: cross-register forwarding.
                        // ld (xsp+N), R1  /  [up to 3 instructions that don't clobber R1]
                        // /  ld R2, (xsp+N)  →  drop the store+reload, emit ld R2, R1
                        // (in-place: replace the reload with ld R2, R1, drop the store).
                        // Safe only when the slot has exactly one write (this store) and
                        // one read (the load), confirmed by counting occurrences.
                        if (j >= 0 && !pLabel.matcher(cur.get(j)).matches()) {
                            if (slotReads == null) {
                                slotReads = new HashMap<>();
                                slotWrites = new HashMap<>();
                                for (String s : cur) {
                                    Matcher r = pLoad.matcher(s);
                                    if (r.matches()) slotReads.merge(r.group(2), 1, Integer::sum);
                                    Matcher w = pStore.matcher(s);
                                    if (w.matches()) slotWrites.merge(w.group(1), 1, Integer::sum);
                                }
                            }
                            int reads = slotReads.getOrDefault(off, 0);
                            int writes = slotWrites.getOrDefault(off, 0);

                            if (reads == 1 && writes == 1) {
                                // Scan forward up to 3 significant instructions for the reload.
                                int window = 0;
                                int k = i;
                                boolean r1Safe = true;
                                String xferInstr = null;
                                int reloadIdx = -1;
                                while (window <= 3) {
                                    k = nextSig(cur, drop, k + 1);
                                    if (k < 0 || pLabel.matcher(cur.get(k)).matches()) break;
                                    if (isSlotForwardBarrier(cur.get(k), pLabel)) break;
                                    Matcher mLd2 = pLoad.matcher(cur.get(k));
                                    if (mLd2.matches() && mLd2.group(2).equals(off)) {
                                        // Found the reload into R2.
                                        String r2 = mLd2.group(1);
                                        if (!r2.equals(reg) && xferInstr == null) {
                                            xferInstr = regToRegMove(reg, r2);
                                            if (xferInstr != null) reloadIdx = k;
                                        }

                                        break;
                                    }

                                    if (clobbersReg(cur.get(k), reg)) { r1Safe = false; break; }
                                    window++;
                                }

                                if (r1Safe && reloadIdx >= 0) {
                                    // Replace reload with reg-to-reg move, drop the store.
                                    cur.set(reloadIdx, "\t" + xferInstr);
                                    slotReads.put(off, 0);
                                    drop[i] = true; changed = true;
                                }
                            }
                        }
                    }

                    continue;
                }

                // Rule B: load-unit(→R from N) / ld (xsp+M), R / load-unit(→R from M)
                //         → drop store + second load-unit
                int j = nextSig(cur, drop, lu.last() + 1);
                if (j < 0 || pLabel.matcher(cur.get(j)).matches()) continue;
                Matcher mSt = pStore.matcher(cur.get(j));
                if (!mSt.matches() || !mSt.group(2).equals(lu.reg())) continue;
                String off2 = mSt.group(1);
                int k = nextSig(cur, drop, j + 1);
                if (k < 0 || pLabel.matcher(cur.get(k)).matches()) continue;
                LoadUnit lu2 = parseLoadUnit(cur, drop, k, pWaClear, pLoad, pTransform, pLabel);
                if (lu2 != null && lu2.reg().equals(lu.reg()) && lu2.off().equals(off2)) {
                    drop[j] = true;
                    for (int x = k; x <= lu2.last(); x++) drop[x] = true;
                    changed = true;
                }
            }

            // Rule H: dead accumulator load.
            //   ld ACC, <src1>          (ACC in {a, wa, xwa})
            //   ld ACC, <src2>          (next significant line fully overwrites ACC,
            //                            and does not read ACC in its source)
            // The first load's value is never observed â€" drop it. This cleans up the
            // orphaned load left behind when Rule F/D forward a stack-slot copy and
            // remove the intervening store (e.g. `ld wa,(xsp+24)` feeding a now-dead
            // `ld (xsp+0),wa`). A label at j is a barrier.
            for (int i = 0; i < cur.size(); i++) {
                if (drop[i]) continue;
                Matcher mLd1 = pLoad.matcher(cur.get(i));
                boolean isAccLoad = false;
                String acc = null;
                if (mLd1.matches()) {
                    acc = mLd1.group(1);
                    isAccLoad = acc.equals("a") || acc.equals("wa") || acc.equals("xwa");
                }

                // Also handle immediate/global/address loads into the accumulator.
                if (!isAccLoad) {
                    Matcher mImm = Pattern.compile(
                        "^\\s+ld[a]?\\s+(a|wa|xwa),\\s*(?!\\(xsp\\+)([^,]+?)\\s*(?:;.*)?$")
                        .matcher(cur.get(i));
                    if (mImm.matches()) { isAccLoad = true; acc = mImm.group(1); }
                }

                if (!isAccLoad) continue;
                int j = nextSig(cur, drop, i + 1);
                if (j < 0 || pLabel.matcher(cur.get(j)).matches()) continue;
                String next = cur.get(j);
                // The next instruction must write the SAME accumulator width-family as
                // its destination, and must not read the accumulator in its source.
                Matcher mLd2 = pLoad.matcher(next);
                String dst2 = null, src2 = null;
                if (mLd2.matches()) { dst2 = mLd2.group(1); src2 = "(xsp+" + mLd2.group(2) + ")"; }
                else {
                    Matcher mAny = Pattern.compile(
                        "^\\s+ld[a]?\\s+(a|wa|xwa),\\s*(.+?)\\s*(?:;.*)?$").matcher(next);
                    if (mAny.matches()) { dst2 = mAny.group(1); src2 = mAny.group(2); }
                }

                if (dst2 == null) continue;
                // Both destinations must be the exact same accumulator name so that the
                // second load fully overwrites the first (a→a, wa→wa, xwa→xwa; also a
                // wider write like xwa overwrites a/wa, and wa overwrites a).
                boolean fullyOverwrites =
                    dst2.equals(acc)
                    || (dst2.equals("xwa") && (acc.equals("wa") || acc.equals("a")))
                    || (dst2.equals("wa")  && acc.equals("a"));
                if (!fullyOverwrites) continue;
                // The overwriting load must not read the accumulator as a source.
                if (registersOverlap2(src2, acc)) continue;
                drop[i] = true; changed = true;
            }

            if (changed) {
                List<String> next = new ArrayList<>(cur.size());
                for (int i = 0; i < cur.size(); i++) if (!drop[i]) next.add(cur.get(i));
                cur = next;
            }
        }

        return cur;
    }

    /** Conservative barrier for stack-slot forward propagation. */
    static boolean isSlotForwardBarrier(String line, Pattern pLabel) {
        String t = line.trim();
        if (t.isEmpty() || t.startsWith(";")) return false;
        if (pLabel.matcher(t).matches()) return true;
        if (t.startsWith("jr ") || t.startsWith("jrl ") || t.startsWith("jp ")) return true;
        if (t.startsWith("ret") || t.startsWith("reti")) return true;
        if (t.startsWith("calr ") || t.startsWith("call ")) return true;
        if (t.startsWith("push ") || t.startsWith("pop ")) return true;
        if (t.startsWith("add xsp,")) return true;
        // Any non-stack memory store could alias through pointer-based stack access.
        if (t.startsWith("ld (") && !t.startsWith("ld (xsp+")) return true;
        return false;
    }

    /** Return a reg-to-reg move instruction for R1→R2, or null if not directly expressible. */

    private static String regToRegMove(String r1, String r2) {
        // Cross-family moves supported by TLCS-900/H:
        // xwa family ↔ xhl family
        if (r1.equals("xwa") && r2.equals("xhl")) return "ld xhl, xwa";
        if (r1.equals("wa")  && r2.equals("hl"))  return "ld hl, wa";
        if (r1.equals("xhl") && r2.equals("xwa")) return "ld xwa, xhl";
        if (r1.equals("hl")  && r2.equals("wa"))  return "ld wa, hl";
        // xwa family ↔ xbc/bc/b
        if (r1.equals("xwa") && r2.equals("xbc")) return "ld xbc, xwa";
        if (r1.equals("wa")  && r2.equals("bc"))  return "ld bc, wa";
        if (r1.equals("a")   && r2.equals("b"))   return "ld b, a";
        if (r1.equals("xbc") && r2.equals("xwa")) return "ld xwa, xbc";
        if (r1.equals("bc")  && r2.equals("wa"))  return "ld wa, bc";
        if (r1.equals("b")   && r2.equals("a"))   return "ld a, b";
        // xwa family ↔ xde/de/e
        if (r1.equals("xwa") && r2.equals("xde")) return "ld xde, xwa";
        if (r1.equals("wa")  && r2.equals("de"))  return "ld de, wa";
        if (r1.equals("a")   && r2.equals("e"))   return "ld e, a";
        if (r1.equals("xde") && r2.equals("xwa")) return "ld xwa, xde";
        if (r1.equals("de")  && r2.equals("wa"))  return "ld wa, de";
        if (r1.equals("e")   && r2.equals("a"))   return "ld a, e";
        // xwa family ↔ xix / xiy / xiz  (only full 32-bit moves exist)
        if (r1.equals("xwa") && r2.equals("xix")) return "ld xix, xwa";
        if (r1.equals("xwa") && r2.equals("xiy")) return "ld xiy, xwa";
        if (r1.equals("xwa") && r2.equals("xiz")) return "ld xiz, xwa";
        if (r1.equals("xix") && r2.equals("xwa")) return "ld xwa, xix";
        if (r1.equals("xiy") && r2.equals("xwa")) return "ld xwa, xiy";
        if (r1.equals("xiz") && r2.equals("xwa")) return "ld xwa, xiz";
        // xwa family ↔ bank-1/bank-2 registers (R register-file-direct).
        // Only WA is a legal partner: a bank reg can be LD src/dst against WA and can
        // be the 2nd operand of an arith whose dst is WA, but never an arith dst itself.
        // 32-bit dword forms use the X mnemonic; 16-bit the R (rwa1…) mnemonic;
        // 8-bit the low-byte mnemonic (ra1…) paired with A.
        for (int i = 0; i < FuncTranslator.BANK_REG_KEYS.length; i++) {
            String x = FuncTranslator.BANK_REG_X[i];
            String r = FuncTranslator.BANK_REG_R[i];
            String b = FuncTranslator.BANK_REG_B[i];
            if (r1.equals("xwa") && r2.equals(x)) return "ld " + x + ", xwa";
            if (r1.equals(x) && r2.equals("xwa")) return "ld xwa, " + x;
            if (r1.equals("wa")  && r2.equals(r)) return "ld " + r + ", wa";
            if (r1.equals(r) && r2.equals("wa"))  return "ld wa, " + r;
            if (r1.equals("a")   && r2.equals(b)) return "ld " + b + ", a";
            if (r1.equals(b) && r2.equals("a"))   return "ld a, " + b;
        }
        return null;
    }

    /** Return true if the assembly instruction line clobbers (writes) register R. */

    private static boolean clobbersReg(String line, String reg) {
        String t = line.trim();
        // Labels and comments never clobber.
        if (t.isEmpty() || t.startsWith(";") || t.endsWith(":")) return false;
        // Calls clobber caller-saved registers (xwa, xhl) but NOT callee-saved (xbc/xde/xix/xiy).
        if (t.startsWith("calr ") || t.startsWith("call ")) {
            return reg.equals("xwa") || reg.equals("wa") || reg.equals("a")
                || reg.equals("xhl") || reg.equals("hl") || reg.equals("l");
        }

        // push/pop: pop writes a register.
        if (t.startsWith("pop ")) {
            String popped = t.substring(4).trim();
            return registersOverlap(popped, reg);
        }

        // ld / lda dest, src — dest is the first operand (before the comma).
        if (t.startsWith("ld ") || t.startsWith("lda ")) {
            String rest = t.substring(t.indexOf(' ') + 1).trim();
            int comma = rest.indexOf(',');
            if (comma > 0) {
                String dest = rest.substring(0, comma).trim();
                // Memory destination ld (xsp+N), R does NOT clobber reg-file registers.
                if (dest.startsWith("(")) return false;
                return registersOverlap(dest, reg);
            }
        }

        // Arithmetic. TLCS-900 ALU ops write their FIRST operand in place
        // (add/sub/and/or/xor/adc/sbc/mul/muls/div/divs/neg/cpl/extz/exts),
        // while the shift/rotate and inc/dec forms are "op count, reg" with the
        // register LAST. Picking the wrong operand as the destination made
        // clobbersReg miss e.g. `add xhl, 32` (it read the immediate "32"),
        // which let the windowed spill-reload elimination drop a still-live
        // reload. Split the two operand conventions.
        for (String pfx : new String[]{"add ","adc ","sub ","sbc ","and ","or ","xor ",
                                        "neg ","cpl ","extz ","exts ","mul ","muls ","div ","divs "}) {
            if (t.startsWith(pfx)) {
                // dest = FIRST operand: "op reg, src" or single-operand "op reg".
                String rest = t.substring(pfx.length()).trim();
                int comma = rest.indexOf(',');
                String dest = (comma >= 0 ? rest.substring(0, comma) : rest).trim();
                return registersOverlap(dest, reg);
            }
        }
        for (String pfx : new String[]{"sla ","sra ","srl ","rlc ","rrc ","rl ","rr ",
                                        "inc ","dec "}) {
            if (t.startsWith(pfx)) {
                // dest = LAST operand: "op count, reg" (or bare "op reg").
                String[] parts = t.split("[,\s]+");
                String dest = parts[parts.length - 1];
                return registersOverlap(dest, reg);
            }
        }
        // scc writes its destination register (last operand, usually a).
        if (t.startsWith("scc ")) {
            String[] parts = t.split("[,\\s]+");
            return registersOverlap(parts[parts.length - 1], reg);
        }
        if (t.startsWith("ldir") || t.startsWith("lddr")) {
            return registersOverlap("xhl", reg) || registersOverlap("xde", reg) || registersOverlap("bc", reg);
        }
        return false;
    }

    /** True if an instruction source-operand string references any register that
     *  overlaps the accumulator family of `acc` (a/wa/xwa/w). Used to check whether
     *  an overwriting load actually reads the accumulator it overwrites (e.g.
     *  `ld xwa, (xwa+4)` or `ld wa, bc` â€" the latter does NOT overlap wa). Memory
     *  offsets and immediates never overlap; only bare register tokens do. */

    private static boolean registersOverlap2(String src, String acc) {
        if (src == null) return false;
        // Extract candidate register tokens (letter-led identifiers).
        Matcher m = Pattern.compile("[a-z][a-z0-9]*").matcher(src.toLowerCase());
        while (m.find()) {
            String tok = m.group();
            if (registersOverlap(tok, acc)) return true;
        }

        return false;
    }

    /** True if two register names refer to overlapping hardware registers. */

    private static boolean registersOverlap(String a, String b) {
        a = a.trim(); b = b.trim();
        if (a.equals(b)) return true;
        Set<String> xwaFamily = Set.of("xwa", "wa", "a", "w");
        Set<String> xhlFamily = Set.of("xhl", "hl", "l", "h");
        Set<String> xbcFamily = Set.of("xbc", "bc", "b", "c");
        Set<String> xdeFamily = Set.of("xde", "de", "e", "d");
        Set<String> xixFamily = Set.of("xix", "ix");
        Set<String> xiyFamily = Set.of("xiy", "iy");
        Set<String> xizFamily = Set.of("xiz", "iz");
        // Bank-1 / bank-2 register families (R register-file-direct operands).
        // Each pair aliases its 32/16/hi-byte/lo-byte views onto one physical register.
        Set<String> wa1Family = Set.of("xwa1", "rwa1", "rw1", "ra1");
        Set<String> bc1Family = Set.of("xbc1", "rbc1", "rb1", "rc1");
        Set<String> de1Family = Set.of("xde1", "rde1", "rd1", "re1");
        Set<String> hl1Family = Set.of("xhl1", "rhl1", "rh1", "rl1");
        Set<String> wa2Family = Set.of("xwa2", "rwa2", "rw2", "ra2");
        Set<String> bc2Family = Set.of("xbc2", "rbc2", "rb2", "rc2");
        Set<String> de2Family = Set.of("xde2", "rde2", "rd2", "re2");
        Set<String> hl2Family = Set.of("xhl2", "rhl2", "rh2", "rl2");
        return (xwaFamily.contains(a) && xwaFamily.contains(b))
            || (xhlFamily.contains(a) && xhlFamily.contains(b))
            || (xbcFamily.contains(a) && xbcFamily.contains(b))
            || (xdeFamily.contains(a) && xdeFamily.contains(b))
            || (xixFamily.contains(a) && xixFamily.contains(b))
            || (xiyFamily.contains(a) && xiyFamily.contains(b))
            || (xizFamily.contains(a) && xizFamily.contains(b))
            || (wa1Family.contains(a) && wa1Family.contains(b))
            || (bc1Family.contains(a) && bc1Family.contains(b))
            || (de1Family.contains(a) && de1Family.contains(b))
            || (hl1Family.contains(a) && hl1Family.contains(b))
            || (wa2Family.contains(a) && wa2Family.contains(b))
            || (bc2Family.contains(a) && bc2Family.contains(b))
            || (de2Family.contains(a) && de2Family.contains(b))
            || (hl2Family.contains(a) && hl2Family.contains(b));
    }

    /**
     * Try to parse a "load unit" starting at index i.
     * A load unit is:
     *   [ld wa, 0]  ld R, (xsp+N)  [extz/exts ...]
     * The effective register after all transforms is returned in LoadUnit.reg().
     * LoadUnit.off() is the stack offset of the actual load instruction.
     * Returns null if line i does not start a load unit.
     */

    private static LoadUnit parseLoadUnit(List<String> cur, boolean[] drop, int i,
            Pattern pWaClear, Pattern pLoad, Pattern pTransform, Pattern pLabel) {
        int first = i;
        String reg, off;
        // Optional "ld wa, 0" prefix for byte loads
        boolean hadWaClear = false;
        if (pWaClear.matcher(cur.get(i)).matches()) {
            hadWaClear = true;
            i = nextSig(cur, drop, i + 1);
            if (i < 0 || pLabel.matcher(cur.get(i)).matches()) return null;
        }

        Matcher mLd = pLoad.matcher(cur.get(i));
        if (!mLd.matches()) return null;
        if (hadWaClear && !mLd.group(1).equals("a")) return null; // wa,0 must pair with a load
        reg = mLd.group(1);
        off = mLd.group(2);
        int last = i;
        // Absorb trailing single-register transforms (extz xwa, exts a, etc.)
        // Only absorb if they operate on a register in the same family as reg.
        while (true) {
            int j = nextSig(cur, drop, last + 1);
            if (j < 0 || pLabel.matcher(cur.get(j)).matches()) break;
            Matcher mTr = pTransform.matcher(cur.get(j));
            if (!mTr.matches()) break;
            String trReg = mTr.group(2);
            // Accept transforms that widen the current register:
            // a → xwa (extz/exts a then exts/extz xwa), or xwa directly
            if (!trReg.equals("xwa") && !trReg.equals("a") && !trReg.equals("xhl")) break;
            reg = trReg;  // effective register after transform
            last = j;
        }

        return new LoadUnit(first, last, reg, off);
    }

    //   1. Collect every label that is still referenced by a branch other than
    //      the fall-through jump we intend to delete.
    //   2. Walk the list; when we see the pattern, remove the jrl and, if the
    //      target label is no longer referenced by anyone, remove it too.

    // =========================================================================

    // =========================================================================
    // Fold a constant pointer adjust into the following (XHL+0) access.
    //
    //   add xhl, N            (N a nonzero constant in signed-16 range)
    //   ... (lines that do NOT touch XHL) ...
    //   ld REG, (xhl+0)   ->  ld REG, (xhl+N)     (and drop the `add`)
    //   ld (xhl+0), REG   ->  ld (xhl+N), REG
    //
    // This is exactly the shape emitGEP produces for a struct/array field at a
    // constant byte offset (`add xhl, fOff` then a plain `(xhl+0)` load/store).
    // TLCS-900/H has (XHL+d8)/(XHL+d16) displacement addressing, so the separate
    // `add` is redundant. Between the add and the consumer the backend may emit
    // the datum load for a store (loadToWA â€" touches WA, never XHL) and the
    // byte-load high-clear `ld wa,0`; those are safe to skip over.
    //
    // Conservative bail-outs (keep the `add`, fold nothing) if before the first
    // (xhl+0) access we hit: a label, any branch/call/ret, or ANY other use or
    // redefinition of XHL (push/pop xhl, ld xhl,.., lda xhl,.., add/sub xhl,..,
    // ld ..,xhl, an (xhl+<nonzero>) access, etc.). The GEP results this targets
    // are single-consumer (`xhlOnly`), so one fold per `add` is the common case.
    //
    // Architecture-generic; not tied to any project/function names. Verified
    // decodable by the bundled simulator (Cpu.ea cases (XHL+d8)/(XHL+d16)).

    // =========================================================================
    static List<String> foldXhlDisplacement(List<String> lines) {
        Pattern pAddXhl = Pattern.compile("^\\s+add\\s+xhl,\\s*(-?(?:\\d+|0x[0-9a-fA-F]+|[0-9a-fA-F]+h))\\s*(?:;.*)?$");
        Pattern pLabel  = Pattern.compile("^[.\\w].*:.*$");
        Pattern pXhl0   = Pattern.compile("^(\\s+ld\\s+)(.*)\\(xhl\\+0\\)(.*)$");
        // Any mention of xhl that is NOT the (xhl+0) we want to fold means the
        // base register is live for another purpose â€" do not fold.
        Pattern pTouchesXhl = Pattern.compile("(?<![\\w.])x?hl(?![\\w.])", Pattern.CASE_INSENSITIVE);
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            Matcher mAdd = pAddXhl.matcher(out.get(i));
            if (!mAdd.matches()) continue;
            long disp = parseSignedImm(mAdd.group(1));
            // Must be nonzero and encodable as a signed 8-bit displacement. asl emits
            // the compact (XHL+d8) form (prefix nibble B) only for -128..127; larger
            // offsets use a multi-byte index-prefix encoding the simulator does not
            // decode, so restrict the fold to the d8 range to stay verifiable.
            if (disp == 0 || disp < -128 || disp > 127) continue;
            int foldAt = -1;
            boolean bail = false;
            for (int j = i + 1; j < out.size(); j++) {
                String core = out.get(j).split(";", 2)[0];
                if (core.trim().isEmpty()) continue;
                if (pLabel.matcher(core.trim()).matches()) { bail = true; break; }
                String lc = core.trim().toLowerCase(Locale.ROOT);
                // Control flow ends the linear window.
                if (lc.startsWith("jr") || lc.startsWith("jp") || lc.startsWith("call")
                        || lc.startsWith("calr") || lc.startsWith("ret") || lc.startsWith("djnz")
                        || lc.startsWith("reti") || lc.startsWith("halt") || lc.startsWith("swi")) {
                    bail = true; break;
                }

                Matcher mUse = pXhl0.matcher(core);
                if (mUse.matches()) { foldAt = j; break; }
                // The line does not contain (xhl+0) but mentions XHL/HL in any
                // other form → the base is used/redefined; do not fold.
                if (pTouchesXhl.matcher(core).find()) { bail = true; break; }
            }

            if (bail || foldAt < 0) continue;
            // Prove XHL is dead after foldAt before removing `add xhl, disp`:
            // if a later instruction reads XHL/HL/L/H (e.g. a second `(xhl+0)` store
            // in a read-modify-write), dropping the add would corrupt that access.
            Pattern pTouchesAnyHl = Pattern.compile("(?<![\\w.])(?:xhl|qhl|hl|h|l)(?![\\w.])", Pattern.CASE_INSENSITIVE);
            boolean xhlDead = false;
            for (int k = foldAt + 1; k < out.size(); k++) {
                String c2 = out.get(k).split(";", 2)[0].trim();
                if (c2.isEmpty()) continue;
                if (pLabel.matcher(c2).matches()) break;
                String lc2 = c2.toLowerCase(Locale.ROOT);
                if (lc2.startsWith("call ") || lc2.startsWith("calr ")) { xhlDead = true; break; }
                if (lc2.startsWith("jr") || lc2.startsWith("jp") || lc2.startsWith("ret")
                        || lc2.startsWith("djnz") || lc2.startsWith("halt") || lc2.startsWith("swi")) break;
                if ((lc2.startsWith("ld xhl,") || lc2.startsWith("lda xhl,"))
                        && !pTouchesAnyHl.matcher(lc2.substring(lc2.indexOf(',') + 1)).find()) {
                    xhlDead = true; break;
                }
                if (pTouchesAnyHl.matcher(lc2).find()) break;
            }
            if (!xhlDead) continue;
            // Rewrite the consumer's (xhl+0) → (xhl+N) and drop the add.
            // Format a negative displacement as (xhl-N), not (xhl+-N) â€" asl rejects
            // the "+-" form.
            String dispStr = disp < 0 ? ("-" + (-disp)) : ("+" + disp);
            String consumer = out.get(foldAt);
            String repl = consumer.replaceFirst(
                "\\(xhl\\+0\\)", Matcher.quoteReplacement("(xhl" + dispStr + ")"));
            out.set(foldAt, repl);
            out.set(i, null);   // mark the add for removal
        }

        out.removeIf(Objects::isNull);
        return out;
    }

    // Fold the accumulator round-trip
    //     ld  {xwa|wa}, (xsp+N)      ; producer: reload a spilled value
    //     ... (no interference) ...
    //     {add|adc|sub|sbc} R, {xwa|wa}   ; consumer: ALU with accumulator as 2nd operand
    // into the TLCS-900 memory-source ALU form
    //     {add|adc|sub|sbc} R, (xsp+N)
    // and delete the reload. cc900 emits this form directly (e.g. `add HL,(XSP+6)`); the
    // transpiler's accumulator machine instead spills+reloads through WA/XWA, so recovering
    // it here removes one instruction and one register round-trip per site, biggest impact
    // in the unrolled mode7 PIXEL loop.
    //
    // Soundness: the folded `op R,(mem)` sets flags identically to `op R,acc` (same op, same
    // operand values) and the removed load is flag-neutral, so flags are preserved. The
    // sim (sim/Cpu.java execMemOp) decodes the R,(ea) source form ONLY for ADD/ADC/SUB/SBC,
    // so the fold is restricted to those four ops. Restricted to (xsp+N), 0<=N<=127 (the d8
    // form), and requires: (a) a clean linear window from producer to consumer with no
    // label/branch, no touch of the accumulator alias set, no store, and no stack
    // disturbance (push/pop or any xsp mention, since the operand is SP-relative); and
    // (b) the accumulator is DEAD after the consumer (fully redefined before any read), so
    // deleting the load loses no live value. The consumer overwrites its first operand
    // (e.g. xhl), never the accumulator, which is why the post-consumer deadness scan is
    // required.
    static List<String> foldReloadIntoAluMemOperand(List<String> lines) {
        return AsmOptimizer.foldReloadIntoAluMemOperand(lines);
    }

    private static List<String> legacyReloadIntoAluMemOperand(List<String> lines) {
        // Producer: ld xwa|wa , (xsp+N)   g1=accWidth reg, g2=full mem operand, g3=N
        Pattern pLoad = Pattern.compile(
            "^\\s+ld\\s+(xwa|wa),\\s*(\\(xsp\\+(\\d+)\\))\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        // Consumer: (add|adc|sub|sbc) <reg>, <acc>   g1=op, g2=firstReg, g3=accReg
        Pattern pAlu = Pattern.compile(
            "^\\s+(add|adc|sub|sbc)\\s+(x?[a-z]+\\d?),\\s*(xwa|wa)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        // Any mention of the accumulator alias set {xwa,wa,w,a} (word-boundary, dot excluded
        // so it never matches inside a label or symbol name).
        Pattern pTouchesAcc = Pattern.compile(
            "(?<![\\w.])(xwa|wa|w|a)(?![\\w.])", Pattern.CASE_INSENSITIVE);
        // Stack disturbance invalidates an (xsp+N) displacement.
        Pattern pStackDisturb = Pattern.compile(
            "^\\s+(push|pop)\\b|(?<![\\w.])xsp(?![\\w.])", Pattern.CASE_INSENSITIVE);
        Pattern pMemStore = Pattern.compile("^\\s+ld\\s+\\(", Pattern.CASE_INSENSITIVE);

        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) == null) continue;
            Matcher mLoad = pLoad.matcher(out.get(i));
            if (!mLoad.matches()) continue;
            String acc   = mLoad.group(1).toLowerCase(Locale.ROOT);   // "xwa" | "wa"
            String memOp = mLoad.group(2);                            // "(xsp+N)"
            long n = Long.parseLong(mLoad.group(3));
            // xsp spill offsets are non-negative. d8 form covers 0..127; asl encodes
            // 128..32767 via the two-byte (xsp+d16) prefix (marker 0xFD), which the sim
            // decodes in ea() (case 0x3 + peek 0xFD). Both are valid ALU-source operands.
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

                // Is this the consumer we want?  op R, acc  (with matching width).
                Matcher mAlu = pAlu.matcher(core);
                if (mAlu.matches() && mAlu.group(3).equalsIgnoreCase(acc)) {
                    consumerAt = j; break;
                }
                // Otherwise the line must not disturb the operand or the accumulator.
                if (pStackDisturb.matcher(core).find()) { bail = true; break; }
                if (pMemStore.matcher(core).find())     { bail = true; break; }
                if (pTouchesAcc.matcher(core).find())    { bail = true; break; }
            }

            if (bail || consumerAt < 0) continue;
            if (!accDeadAfter(out, consumerAt, acc, pLabel)) continue;

            // Rewrite the consumer's 2nd operand `, acc` -> `, (xsp+N)`, keep the rest.
            String consumer = out.get(consumerAt);
            String repl = consumer.replaceFirst(
                ",\\s*(?i:" + acc + ")(?![\\w.])",
                Matcher.quoteReplacement(", " + memOp));
            out.set(consumerAt, repl);
            out.set(i, null);   // delete the reload
        }

        out.removeIf(Objects::isNull);
        return out;
    }

    // True when the accumulator `acc` (and its alias set) is DEAD starting at line C+1:
    // the next mention of any alias is a full definition of `acc` (or a wider container)
    // reached with no intervening read, label, or branch. Conservative: a label, a branch,
    // any read, a partial def (e.g. `ld wa,..` when acc is `xwa`), or end-of-list all return
    // false (treat as possibly-live -> do not fold).
    //
    // Byte-granular liveness over the accumulator parts A (bits 7-0), W (bits 15-8) and
    // U (upper 16 bits of XWA). The reload we want to delete left its value in these parts;
    // the accumulator is DEAD once every part still holding that value is overwritten before
    // being read. Common kill idioms (`xor w,w`, `ld a,(...)`, `ld wa,...`, `ld xwa,...`)
    // are recognized precisely. ANY instruction whose effect on the parts cannot be
    // classified is treated as a read of all still-pending parts -> live -> do not fold.
    static boolean accDeadAfter(List<String> out, int consumerAt, String acc,
                                Pattern pLabel) {
        // Parts still holding the reloaded value: [A, W, U]. For a 16-bit acc (wa) only
        // A and W are pending; U is not part of the value, mark it already-settled (false).
        boolean pendA = true, pendW = true, pendU = acc.equals("xwa");
        Pattern pMentionAcc = Pattern.compile(
            "(?<![\\w.])(xwa|wa|w|a)(?![\\w.])", Pattern.CASE_INSENSITIVE);
        // Full-width acc load: `ld xwa, rhs` (kills A,W,U) / `ld wa, rhs` (kills A,W).
        Pattern pLdXwa = Pattern.compile("^\\s+ld\\s+xwa,\\s*(.*)$", Pattern.CASE_INSENSITIVE);
        Pattern pLdWa  = Pattern.compile("^\\s+ld\\s+wa,\\s*(.*)$",  Pattern.CASE_INSENSITIVE);
        Pattern pLdA   = Pattern.compile("^\\s+ld\\s+a,\\s*(.*)$",   Pattern.CASE_INSENSITIVE);
        Pattern pLdW   = Pattern.compile("^\\s+ld\\s+w,\\s*(.*)$",   Pattern.CASE_INSENSITIVE);
        Pattern pXorWW = Pattern.compile("^\\s+xor\\s+w,\\s*w\\s*$", Pattern.CASE_INSENSITIVE);
        // extz/exts wa|xwa: write the upper 16 (U) from the lower half; they READ WA (A,W)
        // but do NOT read the old U. Safe to treat as killing U iff A and W are no longer
        // pending (already overwritten); otherwise they read a pending part -> live.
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

            // Classify writes that kill pending parts WITHOUT reading them.
            Matcher m;
            if ((m = pLdXwa.matcher(core)).matches()) {
                if (!pMentionAcc.matcher(m.group(1)).find()) { pendA = pendW = pendU = false; }
                else return false;                    // rhs reads acc: value still live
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
                pendW = false;                        // w ^= w -> 0, independent of old value
            } else if (pExtWa.matcher(core).matches()) {
                // reads A,W to fill U. Safe only if A,W already dead; then it kills U.
                if (pendA || pendW) return false;
                pendU = false;
            } else if (pMentionAcc.matcher(core).find()) {
                // Any other instruction that touches the accumulator reads a pending part.
                return false;
            }

            if (!pendA && !pendW && !pendU) return true;   // fully overwritten -> dead
        }
        return false;   // reached end without killing every part: conservatively live-out
    }

    // Parse a signed immediate that may be decimal, 0x-hex, or trailing-h hex.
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

    /** Invert a TLCS-900 condition code used by scc/jrl. Returns null if unknown. */
    static String invertCond(String cc) {
        return switch (cc) {
            case "Z"   -> "NZ";
            case "NZ"  -> "Z";
            case "LT"  -> "GE";
            case "GE"  -> "LT";
            case "GT"  -> "LE";
            case "LE"  -> "GT";
            case "C"   -> "NC";
            case "NC"  -> "C";
            case "UGT" -> "ULE";
            case "ULE" -> "UGT";
            case "ULT" -> "UGE";
            case "UGE" -> "ULT";
            default      -> null;
        };
    }

    // =========================================================================
    // Generic zero-compare branch canonicalization
    //
    // cp REG, 0 ; jrl Z/NZ, L  ->  or REG, REG ; jrl Z/NZ, L
    //
    // Safe for Z/NZ branches because both forms test zero/non-zero, and branch
    // consumes only Z. This is generic and target-idiomatic for TLCS-900.

    // =========================================================================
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
            if (!(lhs.equals("a") || lhs.equals("wa") || lhs.equals("xwa"))) continue;
            if (!(rhs.equals("0") || rhs.equals("0h") || rhs.equals("00h") || rhs.equals("0000h") || rhs.equals("00000000h"))) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).matches("^\\s*(;.*)?$")) j++;
            if (j >= out.size()) continue;
            if (pLabel.matcher(out.get(j).trim()).matches()) continue;
            Matcher mJ = pBr.matcher(out.get(j));
            if (!mJ.matches()) continue;
            out.set(i, "\tor " + lhs + ", " + lhs);
        }

        return out;
    }

    // =========================================================================
    // Generic bool/branch simplification
    //
    // 1) cp X,0 ; scc CC,a ; or a,a ; jrl Z/NZ,L  -> cp X,0 ; jrl CC/L inverse
    // 2) ld wa,0 ; ld a,(mem) ; cp wa,0 ; jrl Z/NZ,L -> ld a,(mem) ; or a,a ; jrl Z/NZ,L
    //
    // These patterns are architecture-generic for this backend and not tied to
    // any specific project/function names.

    // =========================================================================
    static List<String> simplifyBoolBranchPatterns(List<String> lines) {
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        Pattern pSccA  = Pattern.compile("^\\s+scc\\s+([A-Z]+),\\s*a\\s*(?:;.*)?$");
        Pattern pByteMask = Pattern.compile("^\\s+and\\s+wa,\\s*(?:0ffh|255|0xff|1)\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pOrAA  = Pattern.compile("^\\s+or\\s+a,\\s*a\\s*(?:;.*)?$");
        Pattern pJrl   = Pattern.compile("^\\s+jrl\\s+(Z|NZ),\\s*(\\S+)\\s*(?:;.*)?$");
        Pattern pLdWa0 = Pattern.compile("^\\s+ld\\s+wa,\\s*0\\s*(?:;.*)?$");
        Pattern pLdASt = Pattern.compile("^\\s+ld\\s+a,\\s*\\([^)]*\\)\\s*(?:;.*)?$");
        Pattern pCpWa0 = Pattern.compile("^\\s+cp\\s+wa,\\s*(?:0|0+h)\\s*(?:;.*)?$");
        List<String> cur = new ArrayList<>(lines);
        boolean changed = true;
        while (changed) {
            changed = false;
            boolean[] drop = new boolean[cur.size()];
            for (int i = 0; i < cur.size(); i++) {
                if (drop[i]) continue;
                if (pLabel.matcher(cur.get(i).trim()).matches()) continue;
                // Rule 1: scc CC,a ; or a,a ; jrl Z/NZ,L  ->  jrl CC or inverse, L
                Matcher mS = pSccA.matcher(cur.get(i));
                if (mS.matches()) {
                    int i1 = nextSig(cur, drop, i + 1);
                    int maskAt = -1;
                    if (i1 >= 0 && pByteMask.matcher(cur.get(i1)).matches()) {
                        maskAt = i1;
                        i1 = nextSig(cur, drop, i1 + 1);
                    }
                    if (i1 >= 0 && !pLabel.matcher(cur.get(i1).trim()).matches()
                            && pOrAA.matcher(cur.get(i1)).matches()) {
                        int i2 = nextSig(cur, drop, i1 + 1);
                        if (i2 >= 0 && !pLabel.matcher(cur.get(i2).trim()).matches()) {
                            Matcher mJ = pJrl.matcher(cur.get(i2));
                            if (mJ.matches()) {
                                String sccCc = mS.group(1);
                                String brCc  = mJ.group(1);
                                String tgt   = mJ.group(2);
                                String outCc = brCc.equals("NZ") ? sccCc : invertCond(sccCc);
                                if (outCc != null) {
                                    if (maskAt >= 0) {
                                        int target = cur.indexOf(tgt + ":");
                                        if (target < 0 || !maskedBranchAccumulatorDeadAfter(cur, i2)
                                            || !maskedBranchAccumulatorDeadAfter(cur, target)
                                                || !maskedBranchFlagsDeadAfter(cur, i2)
                                                || !maskedBranchFlagsDeadAfter(cur, target)) continue;
                                        drop[maskAt] = true;
                                    }
                                    cur.set(i2, "\tjrl " + outCc + ", " + tgt);
                                    drop[i] = true;
                                    drop[i1] = true;
                                    changed = true;
                                    continue;
                                }
                            }
                        }
                    }
                }

                // Rule 2: ld wa,0 ; ld a,(mem) ; cp wa,0 ; jrl Z/NZ -> ld a,(mem); or a,a ; jrl Z/NZ
                // Removing `ld wa, 0` leaves high byte `w` undefined, and `or a, a` sets S/V/H/N/C
                // differently from `cp wa, 0`. Both `w` and flags must be dead on both outgoing edges.
                Matcher mLd0 = pLdWa0.matcher(cur.get(i));
                if (!mLd0.matches()) continue;
                int j1 = nextSig(cur, drop, i + 1);
                if (j1 < 0 || pLabel.matcher(cur.get(j1).trim()).matches()) continue;
                Matcher mLdA = pLdASt.matcher(cur.get(j1));
                if (!mLdA.matches()) continue;
                int j2 = nextSig(cur, drop, j1 + 1);
                if (j2 < 0 || pLabel.matcher(cur.get(j2).trim()).matches()) continue;
                Matcher mCpWa = pCpWa0.matcher(cur.get(j2));
                if (!mCpWa.matches()) continue;
                int j3 = nextSig(cur, drop, j2 + 1);
                if (j3 < 0 || pLabel.matcher(cur.get(j3).trim()).matches()) continue;
                Matcher mJ = pJrl.matcher(cur.get(j3));
                if (!mJ.matches()) continue;
                int target2 = cur.indexOf(mJ.group(2) + ":");
                if (target2 < 0
                        || !registerLanesDeadFrom(cur, j3 + 1, "xwa", 0xff00)
                        || !registerLanesDeadFrom(cur, target2 + 1, "xwa", 0xff00)
                        || !maskedBranchFlagsDeadAfter(cur, j3)
                        || !maskedBranchFlagsDeadAfter(cur, target2)) continue;
                cur.set(i, cur.get(j1));
                cur.set(j1, "\tor a, a");
                drop[j2] = true;
                changed = true;
            }

            if (changed) {
                List<String> next = new ArrayList<>(cur.size());
                for (int i = 0; i < cur.size(); i++) if (!drop[i]) next.add(cur.get(i));
                cur = next;
            }
        }

        return cur;
    }

    static boolean maskedBranchAccumulatorDeadAfter(List<String> lines, int start) {
        // SCC A and the word mask change only the low word, not QWA. Track
        // individual lanes so a successor's LD WA is a sufficient overwrite.
        return registerLanesDeadFrom(lines, start + 1, "xwa", 0xffff);
    }

    static boolean registerLanesDeadFrom(List<String> lines, int first, String register, int pending) {
        String low = register.substring(1);
        Map<String, Integer> aliases = new HashMap<>();
        aliases.put(register, -1); aliases.put(low, 0xffff); aliases.put("q" + low, 0xffff0000);
        if (Set.of("wa", "bc", "de", "hl").contains(low)) {
            aliases.put(low.substring(0, 1), 0xff00); aliases.put(low.substring(1), 0xff);
        }
        Pattern tokens = Pattern.compile("\\b(?:" + String.join("|", aliases.keySet()) + ")\\b");
        Set<Integer> visited = new HashSet<>();
        int index = first;
        while (index < lines.size() && visited.add(index)) {
            String instruction = lines.get(index).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (instruction.isEmpty() || instruction.startsWith(".") && instruction.endsWith(":")) {
                index++; continue;
            }
            if (instruction.matches(".*\\b(?:sr|rfp|f)\\b.*")) return false;
            Matcher jump = Pattern.compile("(?:jr|jrl) (\\.[\\w.$]+)").matcher(instruction);
            if (jump.matches()) {
                int target = -1;
                for (int i = 0; i < lines.size(); i++)
                    if (lines.get(i).split(";", 2)[0].strip().equalsIgnoreCase(jump.group(1) + ":")) { target = i; break; }
                if (target < 0) return false;
                index = target + 1; continue;
            }
            if (!instruction.matches("(?:ld|lda|pop|push|add|sub|and|or|xor|cp|bit|extz|exts|sla|srl|sra|inc|dec|scc) .+")) return false;
            String reads = instruction;
            int killed = 0;
            Matcher overwrite = Pattern.compile("(?:ld|lda) (\\w+), (.+)|pop (\\w+)").matcher(instruction);
            if (overwrite.matches()) {
                String destination = overwrite.group(1) != null ? overwrite.group(1) : overwrite.group(3);
                killed = aliases.getOrDefault(destination, 0);
                reads = overwrite.group(2) == null ? "" : overwrite.group(2);
            }
            Matcher read = tokens.matcher(reads);
            while (read.find()) if ((pending & aliases.get(read.group())) != 0) return false;
            pending &= ~killed;
            if (pending == 0) return true;
            index++;
        }
        return false;
    }

    static boolean maskedBranchFlagsDeadAfter(List<String> lines, int start) {
        Set<Integer> visited = new HashSet<>();
        Pattern jump = Pattern.compile("^(?:jr|jrl)\\s+(\\.[\\w.$]+)$");
        int index = start + 1;
        while (index < lines.size() && visited.add(index)) {
            String instruction = lines.get(index).split(";", 2)[0].strip();
            String lower = instruction.toLowerCase(Locale.ROOT);
            if (instruction.isEmpty() || instruction.startsWith(".") && instruction.endsWith(":")) {
                index++;
                continue;
            }
            if (asmConsumesFlags(lower)) return false;
            // The generic asmClobbersFlags helper proves S/Z, not every status
            // bit. A shift cannot discharge the removed mask/test's H/N flags.
            if (lower.matches("(?:cp|add|sub|and|or|xor|neg) .+")) return true;
            if (lower.matches(".*\\b(?:sr|f|rfp)\\b.*")) return false;
            Matcher branch = jump.matcher(instruction);
            if (branch.matches()) {
                int target = lines.indexOf(branch.group(1) + ":");
                if (target < 0) return false;
                index = target + 1;
            } else if ((asmNeutralForFlags(lower) || lower.matches("(?:extz|exts) \\w+")
                    // INC/DEC do not consume incoming flags. Treat them as a
                    // partial overwrite and keep searching for a full overwrite.
                    || lower.matches("(?:inc|dec) [1-8], (?:x?(?:wa|bc|de|hl)[12]?|x?i[xyz])")) && !lower.startsWith("pop ")
                    && !lower.equals("di") && !lower.equals("ei")) {
                index++;
            } else {
                return false;
            }
        }
        return false;
    }

    // =========================================================================
    // Micro-peephole: drop redundant byte clear before low-byte mask
    //
    // Pattern:
    //   ld wa, 0    (or xor w, w / xor wa, wa)
    //   ld a, SRC
    //   and wa|xwa, IMM
    //
    // If IMM keeps only low 8 bits (IMM & ~0xFF == 0), the AND itself guarantees
    // upper bits are zero, so the initial clear is redundant and can be removed.
    // This is always flag-safe because ld does not affect flags and the retained
    // and remains the first flag-producing instruction in the sequence.

    // =========================================================================
    static List<String> removeRedundantByteClearBeforeMask(List<String> lines) {
        Pattern pClr = Pattern.compile(
            "^\\s+(?:ld\\s+wa,\\s*(?:0|0h|00h|0000h|00000000h)|xor\\s+w,\\s*w|xor\\s+wa,\\s*wa)\\s*(?:;.*)?$",
            Pattern.CASE_INSENSITIVE);
        Pattern pLdA   = Pattern.compile("^\\s+ld\\s+a,\\s*([^;]+?)\\s*(?:;.*)?$",
                                         Pattern.CASE_INSENSITIVE);
        Pattern pAnd   = Pattern.compile("^\\s+and\\s+(wa|xwa),\\s*([^\\s;]+)\\s*(?:;.*)?$",
                                         Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        List<String> out = new ArrayList<>(lines);
        boolean[] drop = new boolean[out.size()];
        for (int i = 0; i < out.size(); i++) {
            if (!pClr.matcher(out.get(i)).matches()) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).matches("^\\s*(;.*)?$")) j++;
            if (j >= out.size() || pLabel.matcher(out.get(j).trim()).matches()) continue;
            if (!pLdA.matcher(out.get(j)).matches()) continue;
            int k = j + 1;
            while (k < out.size() && out.get(k).matches("^\\s*(;.*)?$")) k++;
            if (k >= out.size() || pLabel.matcher(out.get(k).trim()).matches()) continue;
            Matcher mAnd = pAnd.matcher(out.get(k));
            if (!mAnd.matches()) continue;
            OptionalLong imm = parseAsmImmediate(mAnd.group(2));
            if (imm.isEmpty()) continue;
            long mask = imm.getAsLong() & 0xFFFFFFFFL;
            if ((mask & ~0xFFL) != 0) continue;
            drop[i] = true;
        }

        List<String> shrunk = new ArrayList<>(out.size());
        for (int i = 0; i < out.size(); i++) if (!drop[i]) shrunk.add(out.get(i));
        return shrunk;
    }

    // =========================================================================
    // Micro-peephole: fold stack load + move into direct destination load
    //
    // Patterns:
    //   ld wa,  (xsp+N) ; ld hl|bc|de, wa   -> ld hl|bc|de,   (xsp+N)
    //   ld xwa, (xsp+N) ; ld xhl|xbc|xde,xwa -> ld xhl|xbc|xde,(xsp+N)
    //
    // This removes a temporary register hop and keeps semantics identical.
    // Intentionally excludes XI* destinations due prior runtime regressions.

    // =========================================================================
    static List<String> foldStackLoadMovePairs(List<String> lines) {
        Pattern pLdWaStack = Pattern.compile("^\\s+ld\\s+wa,\\s*(\\(xsp\\+[^)]+\\))\\s*(?:;.*)?$",
                                             Pattern.CASE_INSENSITIVE);
        Pattern pLdXwaStack = Pattern.compile("^\\s+ld\\s+xwa,\\s*(\\(xsp\\+[^)]+\\))\\s*(?:;.*)?$",
                                              Pattern.CASE_INSENSITIVE);
        Pattern pLdFromWa = Pattern.compile("^\\s+ld\\s+(hl|bc|de),\\s*wa\\s*(?:;.*)?$",
                                            Pattern.CASE_INSENSITIVE);
        Pattern pLdFromXwa = Pattern.compile("^\\s+ld\\s+(xhl|xbc|xde),\\s*xwa\\s*(?:;.*)?$",
                                             Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        List<String> out = new ArrayList<>(lines);
        boolean[] drop = new boolean[out.size()];
        for (int i = 0; i < out.size(); i++) {
            if (drop[i]) continue;
            Matcher mWa = pLdWaStack.matcher(out.get(i));
            Matcher mXwa = pLdXwaStack.matcher(out.get(i));
            if (!mWa.matches() && !mXwa.matches()) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).matches("^\\s*(;.*)?$")) j++;
            if (j >= out.size() || pLabel.matcher(out.get(j).trim()).matches()) continue;
            if (mWa.matches()) {
                Matcher mDst = pLdFromWa.matcher(out.get(j));
                if (mDst.matches()) {
                    out.set(i, "\tld " + mDst.group(1).toLowerCase(Locale.ROOT) + ", " + mWa.group(1));
                    drop[j] = true;
                    continue;
                }
            }

            if (mXwa.matches()) {
                Matcher mDst = pLdFromXwa.matcher(out.get(j));
                if (mDst.matches()) {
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
    // Micro-peephole: drop redundant low-byte mask before stricter low-byte mask
    //
    // Pattern:
    //   and wa, 0ffh
    //   ... (flag-neutral only)
    //   and wa|xwa, IMM(low8)
    //
    // The first mask is redundant because the second mask already confines the
    // value to low 8 bits. This also preserves flag behavior at the consumer
    // branch because the second AND remains the nearest flag producer.

    // =========================================================================
    static List<String> removeRedundantMaskBeforeMask(List<String> lines) {
        return AsmPatterns.simplifyByteMaskChains(lines);
    }

    private static List<String> legacyRedundantMaskBeforeMask(List<String> lines) {
        Pattern pAndFF = Pattern.compile("^\\s+and\\s+wa,\\s*(?:0ffh|255|0x0*ff)\\s*(?:;.*)?$",
                                         Pattern.CASE_INSENSITIVE);
        Pattern pAnd   = Pattern.compile("^\\s+and\\s+(wa|xwa),\\s*([^\\s;]+)\\s*(?:;.*)?$",
                                         Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        List<String> out = new ArrayList<>(lines);
        boolean[] drop = new boolean[out.size()];
        for (int i = 0; i < out.size(); i++) {
            if (!pAndFF.matcher(out.get(i)).matches()) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).matches("^\\s*(;.*)?$")) j++;
            if (j >= out.size()) continue;
            boolean blocked = false;
            while (j < out.size()) {
                String raw = out.get(j);
                if (raw.matches("^\\s*(;.*)?$")) { j++; continue; }
                String trimmed = raw.trim();
                if (pLabel.matcher(trimmed).matches()) { blocked = true; break; }
                Matcher mAnd = pAnd.matcher(raw);
                if (mAnd.matches()) {
                    OptionalLong imm = parseAsmImmediate(mAnd.group(2));
                    if (imm.isPresent()) {
                        long mask = imm.getAsLong() & 0xFFFFFFFFL;
                        if ((mask & ~0xFFL) == 0) {
                            drop[i] = true;
                        }
                    }

                    break;
                }

                String t = trimmed.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                if (asmConsumesFlags(t) || asmClobbersFlags(t) || !asmNeutralForFlags(t)) {
                    blocked = true;
                    break;
                }

                j++;
            }

            if (blocked) continue;
        }

        List<String> shrunk = new ArrayList<>(out.size());
        for (int i = 0; i < out.size(); i++) if (!drop[i]) shrunk.add(out.get(i));
        return shrunk;
    }

    // =========================================================================
    // Micro-peephole: drop redundant OR self-test after AND before Z/NZ branch
    //
    // Pattern:
    //   and REG, IMM
    //   or  REG, REG
    //   jrl Z|NZ|EQ|NE, label
    //
    // `and` already sets Z/NZ from REG, so the OR self-test is redundant.
    // Restricting to zero/not-zero conditions keeps this conservative.

    // =========================================================================
    static List<String> removeRedundantOrAfterAndForZeroBranch(List<String> lines) {
        Pattern pAnd = Pattern.compile("^\\s+and\\s+(a|wa|xwa),\\s*([^\\s;]+)\\s*(?:;.*)?$",
                                       Pattern.CASE_INSENSITIVE);
        Pattern pOrSelf = Pattern.compile("^\\s+or\\s+(a|wa|xwa),\\s*(a|wa|xwa)\\s*(?:;.*)?$",
                                          Pattern.CASE_INSENSITIVE);
        Pattern pJ = Pattern.compile("^\\s+(?:jr|jrl|jp)\\s+([a-z]+)\\s*,\\s*([^;]+?)\\s*(?:;.*)?$",
                                     Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        List<String> out = new ArrayList<>(lines);
        boolean[] xwaUpper16ZeroBefore = computeXwaUpper16ZeroBefore(out);
        boolean[] drop = new boolean[out.size()];
        for (int i = 0; i < out.size(); i++) {
            Matcher mAnd = pAnd.matcher(out.get(i));
            if (!mAnd.matches()) continue;
            String andReg = mAnd.group(1).toLowerCase(Locale.ROOT);
            int j = i + 1;
            while (j < out.size() && out.get(j).matches("^\\s*(;.*)?$")) j++;
            if (j >= out.size() || pLabel.matcher(out.get(j).trim()).matches()) continue;
            Matcher mOr = pOrSelf.matcher(out.get(j));
            if (!mOr.matches()) continue;
            String lhs = mOr.group(1).toLowerCase(Locale.ROOT);
            String rhs = mOr.group(2).toLowerCase(Locale.ROOT);
            if (!lhs.equals(rhs)) continue;
            // Also allow: and wa, low8 ; or xwa, xwa ; j{z|nz}
            // only when xwa[31:16] is definitely zero at the AND site.
            boolean sameRegCase = lhs.equals(andReg);
            boolean waToXwaCase = andReg.equals("wa") && lhs.equals("xwa") && xwaUpper16ZeroBefore[i];
            boolean wideToByte = AsmOptimizer.lowByteMaskDefinesZero(andReg, lhs, mAnd.group(2));
            if (!(sameRegCase || waToXwaCase || wideToByte)) continue;
            int k = j + 1;
            while (k < out.size() && out.get(k).matches("^\\s*(;.*)?$")) k++;
            if (k >= out.size() || pLabel.matcher(out.get(k).trim()).matches()) continue;
            Matcher mJ = pJ.matcher(out.get(k));
            if (!mJ.matches()) continue;
            String cc = mJ.group(1).toUpperCase(Locale.ROOT);
            if (!(cc.equals("Z") || cc.equals("NZ") || cc.equals("EQ") || cc.equals("NE"))) continue;
            if (wideToByte && !AsmOptimizer.flagsDeadOnBranchSuccessors(out, k, mJ.group(2).trim())) continue;
            drop[j] = true;
        }

        List<String> shrunk = new ArrayList<>(out.size());
        for (int i = 0; i < out.size(); i++) if (!drop[i]) shrunk.add(out.get(i));
        return shrunk;
    }

    /**
     * For each line index i, returns whether xwa[31:16] is definitely zero
     * just before executing line i, using conservative linear-block tracking.
     * Labels reset knowledge.
     */
    static boolean[] computeXwaUpper16ZeroBefore(List<String> lines) {
        return AsmOptimizer.computeXwaUpper16ZeroBefore(lines);
    }

    private static boolean[] legacyXwaUpper16ZeroBefore(List<String> lines) {
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        Pattern pLdXwaImm = Pattern.compile("^ld\\s+xwa,\\s*([^\\s;]+)\\s*$",
                                            Pattern.CASE_INSENSITIVE);
        Pattern pAndXwaImm = Pattern.compile("^and\\s+xwa,\\s*([^\\s;]+)\\s*$",
                                             Pattern.CASE_INSENSITIVE);
        Pattern pWriteXwaDirect = Pattern.compile(
            "^(?:ld|add|sub|and|or|xor|adc|sbc|exts|mul|div|inc|dec|neg)\\s+xwa(?:\\s|,).*$",
            Pattern.CASE_INSENSITIVE);
        Pattern pShiftWriteXwa = Pattern.compile("^(?:sla|sra|srl)\\s+[^,]+,\\s*xwa\\s*$",
                                                 Pattern.CASE_INSENSITIVE);
        boolean[] before = new boolean[lines.size()];
        boolean upperZero = false;
        for (int i = 0; i < lines.size(); i++) {
            before[i] = upperZero;
            String raw = lines.get(i);
            String t = raw.split(";", 2)[0].trim();
            if (t.isEmpty()) continue;
            if (pLabel.matcher(t).matches()) { upperZero = false; continue; }
            String lc = t.toLowerCase(Locale.ROOT);
            if (lc.equals("extz xwa") || lc.equals("xor xwa, xwa")) {
                upperZero = true;
                continue;
            }

            Matcher mLd = pLdXwaImm.matcher(t);
            if (mLd.matches()) {
                OptionalLong imm = parseAsmImmediate(mLd.group(1));
                upperZero = imm.isPresent() && ((imm.getAsLong() & 0xFFFFFFFFL) <= 0xFFFFL);
                continue;
            }

            Matcher mAnd = pAndXwaImm.matcher(t);
            if (mAnd.matches()) {
                OptionalLong imm = parseAsmImmediate(mAnd.group(1));
                if (!imm.isPresent()) {
                    upperZero = false;
                } else {
                    long mask = imm.getAsLong() & 0xFFFFFFFFL;
                    upperZero = (mask & ~0xFFFFL) == 0;
                }

                continue;
            }

            if (pWriteXwaDirect.matcher(t).matches() || pShiftWriteXwa.matcher(t).matches()) {
                upperZero = false;
            }
        }

        return before;
    }

    /** Parse asm immediates like 7, 0x7, 07h, 0ffh, 0FFFFh. */
    static OptionalLong parseAsmImmediate(String s) {
        String t = s.trim().toLowerCase(Locale.ROOT);
        if (t.endsWith("h")) {
            String hex = t.substring(0, t.length() - 1);
            if (hex.isEmpty()) return OptionalLong.empty();
            try { return OptionalLong.of(Long.parseUnsignedLong(hex, 16)); }
            catch (NumberFormatException e) { return OptionalLong.empty(); }
        }

        if (t.startsWith("0x")) {
            try { return OptionalLong.of(Long.parseUnsignedLong(t.substring(2), 16)); }
            catch (NumberFormatException e) { return OptionalLong.empty(); }
        }

        try { return OptionalLong.of(Long.parseLong(t)); }
        catch (NumberFormatException e) { return OptionalLong.empty(); }
    }

    // =========================================================================
    // Micro-peephole: zero-extend byte load with flag-safety
    //
    // Pattern:
    //   ld wa, 0
    //   ld a, SRC
    //
    // Rewrites to:
    //   xor w, w
    //   ld a, SRC
    //
    // but only when flags from the replacement cannot be observed: the next
    // flag-relevant instruction in the same linear block must clobber flags
    // before any instruction consumes them. Labels are treated as barriers.

    // =========================================================================
    static List<String> optimizeByteZeroExtendPairs(List<String> lines) {
        Pattern pLdWa0 = Pattern.compile("^\\s+ld\\s+wa,\\s*(?:0|0h|00h|0000h|00000000h)\\s*(?:;.*)?$",
                                         Pattern.CASE_INSENSITIVE);
        Pattern pLdA   = Pattern.compile("^\\s+ld\\s+a,\\s*([^;]+?)\\s*(?:;.*)?$",
                                         Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            if (!pLdWa0.matcher(out.get(i)).matches()) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).matches("^\\s*(;.*)?$")) j++;
            if (j >= out.size()) continue;
            if (pLabel.matcher(out.get(j).trim()).matches()) continue;
            if (!pLdA.matcher(out.get(j)).matches()) continue;
            if (!flagsAreDeadAfter(out, j, pLabel)) continue;
            out.set(i, "\txor w, w");
        }

        return out;
    }

    /**
     * Returns true if the first flag-relevant instruction after startIdx in the
     * same linear block clobbers flags before any consumer appears.
     */
    static boolean flagsAreDeadAfter(List<String> lines, int startIdx, Pattern pLabel) {
        for (int k = startIdx + 1; k < lines.size(); k++) {
            String raw = lines.get(k);
            if (raw.matches("^\\s*(;.*)?$")) continue;
            String t = raw.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (t.isEmpty()) continue;
            if (pLabel.matcher(t).matches()) return false;
            if (asmConsumesFlags(t)) return false;
            if (asmClobbersFlags(t)) return true;
            if (asmNeutralForFlags(t)) continue;
            // Unknown instruction kind: keep original conservative form.
            return false;
        }

        return false;
    }

    /** True if instruction reads condition flags. */
    static boolean asmConsumesFlags(String t) {
        if (t.startsWith("scc ")) return true;
        if (t.startsWith("adc ") || t.startsWith("sbc ")) return true;
        if (t.startsWith("ret ")) {
            String cc = t.substring(4).trim();
            return !cc.isEmpty();
        }

        Matcher mJ = Pattern.compile("^(?:jr|jrl|jp)\\s+([a-z]+)\\s*,").matcher(t);
        if (mJ.find()) {
            String cc = mJ.group(1).toUpperCase(Locale.ROOT);
            Set<String> cond = Set.of("Z", "NZ", "LT", "GE", "GT", "LE", "C", "NC", "UGT", "ULE", "ULT", "UGE", "EQ", "NE");
            return cond.contains(cc);
        }

        return false;
    }

    /** True if instruction definitely overwrites the flags a consumer might read
     *  (S and Z at minimum), at EVERY operand size. Used by flagsAreDeadAfter to
     *  find the point where a producer's flags become dead. Membership here must be
     *  conservative: an op that only *sometimes* clobbers, or clobbers only a subset
     *  a consumer might not read, must NOT be listed — it would let the analysis
     *  declare flags dead early and enable an unsound rewrite. Ops verified against
     *  the Toshiba TLCS-900/H flag table (specs/TLCS900_MEMORY_FAMILY.md §5):
     *    - cp/add/sub/and/or/xor/neg  -> set S,Z (all sizes)          -> clobber
     *    - sla/sra/srl                -> set S,Z                      -> clobber
     *    - bit                        -> sets Z                       -> clobber
     *  Deliberately EXCLUDED (they preserve the flags a consumer reads, so listing
     *  them would be a correctness bug — they fall through to the conservative
     *  "unknown" path in flagsAreDeadAfter instead):
     *    - extz/exts                  -> NO flags changed (any size)
     *    - mul/muls                   -> NO flags changed
     *    - div/divs                   -> only V changed (S/Z preserved)
     *    - inc #n,r / dec #n,r        -> word/long: NO flags; byte: S,Z,H,V but
     *                                    NEVER C  (register form; the (mem) form is
     *                                    similar and also preserves C). Not a
     *                                    dependable full clobber, so excluded. */
    static boolean asmClobbersFlags(String t) {
        return t.startsWith("cp ")
            || t.startsWith("add ") || t.startsWith("sub ")
            || t.startsWith("and ") || t.startsWith("or ") || t.startsWith("xor ")
            || t.startsWith("sla ") || t.startsWith("sra ") || t.startsWith("srl ")
            || t.startsWith("neg ")
            || t.startsWith("bit ");
    }

    /** True if instruction is known to neither consume nor clobber flags — verified
     *  against the Toshiba flag table (LD/LDA/PUSH/POP appear in NO flag row).
     *  NOTE: `add xsp,N` is a long ADD and DOES clobber flags, so it is not listed
     *  here; it is (correctly) caught by asmClobbersFlags's `add ` prefix. */
    static boolean asmNeutralForFlags(String t) {
        if (t.startsWith("ld ") || t.startsWith("lda ")) return true;
        if (t.startsWith("push ") || t.startsWith("pop ")) return true;
        if (t.equals("di") || t.equals("ei")) return true;
        return false;
    }

    // =========================================================================
    // Fold add/sub of a small constant (1..8) into INC/DEC #n,r.
    //
    //   add {a|wa|xwa}, N   ->  inc N, {a|wa|xwa}     (N in 1..8)
    //   sub {a|wa|xwa}, N   ->  dec N, {a|wa|xwa}
    //
    // INC/DEC #3 is 1 byte shorter than ADD/SUB #imm and, per the TLCS-900 spec,
    // does NOT affect the carry flag (and changes NO flags at all for word/long
    // operands). Because the flag effect differs from ADD/SUB, this is only sound
    // when the flags produced by the original ADD/SUB are dead â€" i.e. the next
    // flag-touching instruction clobbers them before any consumer. We reuse the
    // same flag-liveness analysis that gates the ld-wa-0 -> xor-w-w rewrite.
    //
    // Architecture-generic; the bundled simulator decodes INC/DEC #3 (reg-op2
    // 0x60..0x6F) for a/wa/xwa. Verified via asl: `inc 1,a`=C9 61, `inc 1,wa`=D8 61.

    // =========================================================================
    /** Fold `ld wa,#K ; push wa` into a single `pushw #K`.
     *
     *  The transpiler materializes every constant call-argument in the WA accumulator and
     *  then pushes it (`ld wa,K`=3B + `push wa`=1B, and the load clobbers WA). `push wa`
     *  (opcode 28) is a WORD push: XSP-=2. The only immediate push that also decrements XSP
     *  by 2 is `pushw #imm16` (0B lo hi, 3B). **Do NOT use `push #imm8` (09 imm): that is a
     *  BYTE push (XSP-=1) — folding a word push into it misaligns the stack by one byte and
     *  corrupts every following call arg / return address on real hardware.** (The datasheet
     *  lists only `PUSH<W> #` for the word-immediate push; 09 is the byte form.)
     *  The fold only fires when WA is dead after the push (the loaded constant is not read
     *  back out of WA) — accDeadAfter / call-clobber guards that.
     *
     *  Only the word push (`push wa`) is foldable: `push xwa` pushes 4 bytes and there is no
     *  short immediate form that pushes a long, so those are left untouched. */
    static List<String> foldPushImmediate(List<String> lines) {
        return AsmOptimizer.foldPushImmediate(lines);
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
            if (v < 0 || v > 0xFFFF) continue;                 // pushw imm is 16-bit
            // WA must not be read after the push. accDeadAfter is the general check, but it
            // conservatively bails at any call; a call clobbers WA (scratch/return reg in
            // this ABI) and args are passed on the stack, so a `call`/`calr` immediately
            // after the push also makes WA dead. Accept either.
            boolean deadViaCall = false;
            for (int k = i + 2; k < out.size(); k++) {
                if (out.get(k) == null) continue;
                String c = out.get(k).split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                if (c.isEmpty()) continue;
                deadViaCall = c.startsWith("call") || c.startsWith("calr");
                break;
            }

            if (!deadViaCall && !accDeadAfter(out, i + 1, "wa", pLabel)) continue;
            out.set(i, null);                                  // drop the `ld wa,K`
            out.set(i + 1, "\tpushw " + mLd.group(1));         // 0B imm16 (word push, XSP-=2)
        }

        out.removeIf(java.util.Objects::isNull);
        return out;
    }

    // DISABLED — see the call site in the driver. Kept for reference; folding
    // add/sub r,#n -> inc/dec n,r regressed bomberman (a specific `add xwa,7` fold
    // corrupted in-game rendering). Restricted here to the original a/wa/xwa scope.
    static List<String> foldIncDec(List<String> lines) {
        Pattern pAddSub = Pattern.compile(
            "^\\s+(add|sub)\\s+(a|wa|xwa),\\s*([1-8])\\s*(?:;.*)?$", Pattern.CASE_INSENSITIVE);
        Pattern pLabel = Pattern.compile("^[.\\w].*:.*$");
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            Matcher m = pAddSub.matcher(out.get(i));
            if (!m.matches()) continue;
            if (!flagsAreDeadAfter(out, i, pLabel)) continue;
            String op  = m.group(1).toLowerCase(Locale.ROOT);
            String reg = m.group(2).toLowerCase(Locale.ROOT);
            String n   = m.group(3);
            out.set(i, "\t" + (op.equals("add") ? "inc" : "dec") + " " + n + ", " + reg);
        }

        return out;
    }

    // =========================================================================
    // Runtime helper DCE
    //
    // Keep only _C9H_* helpers that are reachable from non-helper code, plus
    // their transitive helper-to-helper dependencies.

    // =========================================================================
    static List<String> stripUnusedRuntimeHelpers(List<String> lines) {
        Pattern pHelperLabel = Pattern.compile("^(_C9H_\\w+):\\s*$");
        Pattern pHelperRef   = Pattern.compile("(?<![\\w.])(_C9H_\\w+)");

        // Locate the runtime-helper region by its first _C9H_* label. (There is no
        // "; ---- inline runtime helpers" comment emitted — the old marker-based scan
        // never matched, so this DCE pass silently did nothing. Anchor on the label.)
        int firstHelper = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (pHelperLabel.matcher(lines.get(i).trim()).matches()) { firstHelper = i; break; }
        }

        if (firstHelper < 0) return lines;
        // hdr is used as an exclusive lower bound (hdr+1) and as the lower edge of the
        // "outside any helper body" root-scan window, so place it just before the first helper.
        int hdr = firstHelper - 1;
        int end = -1;
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (lines.get(i).trim().equals("end")) { end = i; break; }
        }

        if (end < 0 || end <= hdr) return lines;
        List<String> helperOrder = new ArrayList<>();
        Map<String, int[]> helperRange = new LinkedHashMap<>(); // name -> [start, endExclusive)
        List<Integer> starts = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (int i = hdr + 1; i < end; i++) {
            Matcher m = pHelperLabel.matcher(lines.get(i).trim());
            if (m.matches()) {
                starts.add(i);
                names.add(m.group(1));
            }
        }

        if (starts.isEmpty()) return lines;
        for (int i = 0; i < starts.size(); i++) {
            int s = starts.get(i);
            int e = (i + 1 < starts.size()) ? starts.get(i + 1) : end;
            String n = names.get(i);
            helperOrder.add(n);
            helperRange.put(n, new int[]{s, e});
        }

        // Build helper->helper dependency graph from helper bodies.
        Map<String, Set<String>> deps = new LinkedHashMap<>();
        for (String h : helperOrder) {
            int[] r = helperRange.get(h);
            Set<String> ds = new LinkedHashSet<>();
            for (int i = r[0]; i < r[1]; i++) {
                Matcher m = pHelperRef.matcher(lines.get(i));
                while (m.find()) {
                    String ref = m.group(1);
                    if (!ref.equals(h) && helperRange.containsKey(ref)) ds.add(ref);
                }
            }

            deps.put(h, ds);
        }

        // Roots: helper references that appear outside helper ranges.
        Set<String> roots = new LinkedHashSet<>();
        for (int i = 0; i < lines.size(); i++) {
            if (i >= hdr && i < end) {
                boolean inHelperBody = false;
                for (int[] r : helperRange.values()) {
                    if (i >= r[0] && i < r[1]) { inHelperBody = true; break; }
                }

                if (inHelperBody) continue;
            }

            Matcher m = pHelperRef.matcher(lines.get(i));
            while (m.find()) {
                String ref = m.group(1);
                if (helperRange.containsKey(ref)) roots.add(ref);
            }
        }

        Set<String> keep = new LinkedHashSet<>();
        Deque<String> q = new ArrayDeque<>(roots);
        while (!q.isEmpty()) {
            String h = q.removeFirst();
            if (!keep.add(h)) continue;
            for (String d : deps.getOrDefault(h, Set.of())) {
                if (!keep.contains(d)) q.addLast(d);
            }
        }

        // If nothing is referenced, drop the whole runtime helper section.
        if (keep.isEmpty()) {
            List<String> out = new ArrayList<>(lines.size());
            for (int i = 0; i < lines.size(); i++) {
                if (i >= hdr && i < end) continue;
                out.add(lines.get(i));
            }

            return out;
        }

        boolean[] drop = new boolean[lines.size()];
        for (String h : helperOrder) {
            if (keep.contains(h)) continue;
            int[] r = helperRange.get(h);
            for (int i = r[0]; i < r[1]; i++) drop[i] = true;
        }

        List<String> out = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            if (drop[i]) continue;
            out.add(lines.get(i));
        }

        return out;
    }

    static List<String> peepholeEliminate(List<String> lines) {

        // --- Pass 1: mark which labels are referenced after we remove

        //     fall-through jumps -------------------------------------------
        // We need to know, for each candidate (jrl L / L:) pair, whether L is
        // referenced elsewhere.  Build a full reference count first.
        Map<String, Integer> refCount = new HashMap<>();
        Pattern pJrl   = Pattern.compile("^\\s+jrl\\s+(\\.Lbb_\\S+)\\s*$");
        Pattern pLabel = Pattern.compile("^(\\.Lbb_\\S+):.*$");
        // count every jrl / jr / jp reference  (no \b â€" dot is non-word, boundary never fires)
        Pattern pAnyRef = Pattern.compile("(?<![\\w.])(\\.Lbb_\\w+)");
        for (String line : lines) {
            Matcher m = pAnyRef.matcher(line);
            while (m.find()) {
                refCount.merge(m.group(1), 1, Integer::sum);
            }
        }

        // --- Pass 2: identify fall-through pairs and remove -----------------
        // Build a boolean mask: true = keep this line.
        int n = lines.size();
        boolean[] keep = new boolean[n];
        Arrays.fill(keep, true);
        for (int i = 0; i < n - 1; i++) {
            if (!keep[i]) continue;
            Matcher mJ = pJrl.matcher(lines.get(i));
            if (!mJ.matches()) continue;
            String target = mJ.group(1);
            // Find the next non-empty line
            int next = i + 1;
            while (next < n && lines.get(next).isBlank()) next++;
            if (next >= n) continue;
            Matcher mL = pLabel.matcher(lines.get(next));
            if (!mL.matches()) continue;
            if (!mL.group(1).equals(target)) continue;
            // It's a fall-through jump â€" remove it.
            keep[i] = false;
            refCount.merge(target, -1, Integer::sum);
            // If the label is now unreferenced, remove it too (cosmetic).
            if (refCount.getOrDefault(target, 0) <= 0) {
                keep[next] = false;
            }
        }

        List<String> result = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (keep[i]) result.add(lines.get(i));
        }

        return mergeConsecutiveLabels(result);
    }

    // Collapse runs of consecutive label lines into a single label.
    // All removed labels are rewritten to the survivor throughout the file.
    static List<String> mergeConsecutiveLabels(List<String> lines) {
        Pattern pLabel = Pattern.compile("^(\\.Lbb_\\w+):$");
        // Pass 1: build alias map â€" survivor is the last label in each consecutive run.
        Map<String, String> alias = new LinkedHashMap<>();
        int n = lines.size();
        for (int i = 0; i < n - 1; i++) {
            String cur = lines.get(i).trim();
            String nxt = lines.get(i + 1).trim();
            Matcher mC = pLabel.matcher(cur);
            Matcher mN = pLabel.matcher(nxt);
            if (mC.matches() && mN.matches()) {
                // cur is an alias for nxt (or nxt's eventual survivor)
                alias.put(mC.group(1), mN.group(1));
            }
        }

        if (alias.isEmpty()) return lines;
        // Resolve chains: A→B, B→C  =>  A→C, B→C
        for (String k : new ArrayList<>(alias.keySet())) {
            String v = alias.get(k);
            while (alias.containsKey(v)) v = alias.get(v);
            alias.put(k, v);
        }

        // Pass 2: drop aliased label lines; rewrite all references.
        Pattern pAnyRef = Pattern.compile("(\\.Lbb_\\w+)");
        List<String> out2 = new ArrayList<>(n);
        for (String line : lines) {
            String t = line.trim();
            Matcher mL = pLabel.matcher(t);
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
            out2.add(changed ? sb.toString() : line);
        }

        return out2;
    }
}

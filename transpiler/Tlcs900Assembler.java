import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Stand-alone TLCS-900/H (93C141) assembler for the assembly emitted by {@code Ir2Tlcs900} and
 * {@code AsmOptimizer}.  It replaces the {@code asl} + {@code p2bin} build step: it reads the generated
 * {@code .asm} (with its {@code include}d {@code .inc} data and the NGPC system includes), applies the
 * "short jump possible" pass ({@code jrl} to {@code jr}) to a fixed point, and writes the flat cartridge
 * image ({@code .ngp}) and the symbol/line {@code .map} file.
 *
 * <pre>
 * java Tlcs900Assembler [-U] [-i includeDir]... [--shorten-jumps] [--update-asm]
 *                       [-o out.ngp] [--map out.map] [--no-map] input.asm
 * </pre>
 */
public final class Tlcs900Assembler {

    // =========================================================================
    // Errors / diagnostics

    static final class AsmError extends RuntimeException {
        AsmError(String message) { super(message, null, false, false); }
    }

    // =========================================================================
    // Registers and condition codes

    static final class Reg {
        final String name;
        final int size;     // 0 = byte, 1 = word, 2 = long
        final int code;     // register-file address byte
        final int idx;      // 3-bit index when addressable as a current-bank register, else -1
        Reg(String name, int size, int code) {
            this.name = name;
            this.size = size;
            this.code = code;
            this.idx = shortIndex(size, code);
        }
        static int shortIndex(int size, int code) {
            if (size == 0) return (code & 0xF2) == 0xE0 ? ((code & 0x0C) >> 1) + ((code & 1) ^ 1) : -1;
            return (code & 0xE3) == 0xE0 ? (code & 0x1C) >> 2 : -1;
        }
    }

    static final Map<String, Reg> REGS = new HashMap<>();
    static final Map<String, Integer> CC = new HashMap<>();
    static final Map<String, Integer> CONTROL_REGS = new HashMap<>();

    private static void reg(String name, int size, int code) { REGS.put(name, new Reg(name, size, code)); }

    static {
        String l8 = "AWCBEDLH";
        String[] n16 = {"WA", "BC", "DE", "HL", "IX", "IY", "IZ", "SP"};
        for (int z = 0; z < 8; z++) {
            String ch = String.valueOf(l8.charAt(z));
            int b8 = ((z & 6) << 1) + (z & 1);
            reg(ch, 0, 0xE0 + b8);
            reg("Q" + ch, 0, 0xE2 + b8);
            reg(ch + "'", 0, 0xD0 + b8);
            reg("Q" + ch + "'", 0, 0xD2 + b8);
            reg(n16[z], 1, 0xE0 + (z << 2));
            reg("X" + n16[z], 2, 0xE0 + (z << 2));
            reg("Q" + n16[z], 1, 0xE2 + (z << 2));
            for (int bank = 0; bank < 4; bank++) {
                reg("R" + ch + bank, 0, (bank << 4) + b8);
                reg("Q" + ch + bank, 0, (bank << 4) + b8 + 2);
            }
            if (z < 4) {
                reg(n16[z] + "'", 1, 0xD0 + (z << 2));
                reg("X" + n16[z] + "'", 2, 0xD0 + (z << 2));
                reg("Q" + n16[z] + "'", 1, 0xD2 + (z << 2));
                for (int bank = 0; bank < 4; bank++) {
                    reg("R" + n16[z] + bank, 1, (bank << 4) + (z << 2));
                    reg("Q" + n16[z] + bank, 1, (bank << 4) + (z << 2) + 2);
                    reg("X" + n16[z] + bank, 2, (bank << 4) + (z << 2));
                }
            } else {
                for (int half = 0; half < 2; half++) {
                    String hl = half == 0 ? "L" : "H";
                    reg(n16[z] + hl, 0, 0xF0 + ((z - 4) << 2) + half);
                    reg("Q" + n16[z] + hl, 0, 0xF0 + ((z - 4) << 2) + 2 + half);
                }
            }
        }
        String[] cc = {"F", "LT", "LE", "ULE", "OV", "MI", "Z", "C", "T", "GE", "GT", "UGT", "NOV", "PL", "NZ", "NC"};
        for (int i = 0; i < 16; i++) CC.put(cc[i], i);
        CC.put("PE", 4); CC.put("M", 5); CC.put("EQ", 6); CC.put("ULT", 7); CC.put("PO", 12);
        CC.put("P", 13); CC.put("NE", 14); CC.put("UGE", 15); CC.put("SGE", 9);
        for (int i = 0; i < 4; i++) {
            CONTROL_REGS.put("DMAS" + i, i * 4);
            CONTROL_REGS.put("DMAD" + i, 0x10 + i * 4);
            CONTROL_REGS.put("DMAC" + i, 0x20 + i * 4);
            CONTROL_REGS.put("DMAM" + i, 0x22 + i * 4);
        }
    }

    static int controlRegSize(String name) {
        char k = name.charAt(3);
        return k == 'M' ? 0 : k == 'C' ? 1 : 2;
    }

    // =========================================================================
    // Expressions

    abstract static class Expr {
        abstract long eval(Tlcs900Assembler a);
    }

    static final class Num extends Expr {
        final long v;
        Num(long v) { this.v = v; }
        long eval(Tlcs900Assembler a) { return v; }
    }

    static final class PcRef extends Expr {
        long eval(Tlcs900Assembler a) { return a.stmtPc; }
    }

    static final class SymRef extends Expr {
        final String key;
        final boolean local;
        SymRef(String key, boolean local) { this.key = key; this.local = local; }
        long eval(Tlcs900Assembler a) { return a.lookup(this); }
    }

    static final class Un extends Expr {
        final char op;
        final Expr e;
        Un(char op, Expr e) { this.op = op; this.e = e; }
        long eval(Tlcs900Assembler a) {
            long v = e.eval(a);
            return switch (op) {
                case '-' -> -v;
                case '~' -> ~v;
                case '!' -> v == 0 ? 1 : 0;
                default -> v;
            };
        }
    }

    static final class Bin extends Expr {
        final String op;
        final Expr l, r;
        Bin(String op, Expr l, Expr r) { this.op = op; this.l = l; this.r = r; }
        long eval(Tlcs900Assembler a) {
            long x = l.eval(a), y = r.eval(a);
            switch (op) {
                case "+": return x + y;
                case "-": return x - y;
                case "*": return x * y;
                case "/": if (y == 0) throw new AsmError("division by zero"); return x / y;
                case "%": if (y == 0) throw new AsmError("division by zero"); return x % y;
                case "<<": return x << y;
                case ">>": return x >> y;
                case "&": return x & y;
                case "|": return x | y;
                case "^": return x ^ y;
                case "=": case "==": return x == y ? 1 : 0;
                case "<>": case "!=": return x != y ? 1 : 0;
                case "<": return x < y ? 1 : 0;
                case ">": return x > y ? 1 : 0;
                case "<=": return x <= y ? 1 : 0;
                case ">=": return x >= y ? 1 : 0;
                case "&&": return (x != 0 && y != 0) ? 1 : 0;
                case "||": return (x != 0 || y != 0) ? 1 : 0;
                default: throw new AsmError("bad operator " + op);
            }
        }
    }

    static final class Str extends Expr {
        final byte[] bytes;
        Str(byte[] b) { bytes = b; }
        long eval(Tlcs900Assembler a) {
            long v = 0;
            for (int i = 0; i < bytes.length && i < 4; i++) v |= (long) (bytes[i] & 0xFF) << (8 * i);
            return v;
        }
    }

    final class ExprParser {
        final String s;
        int p;
        ExprParser(String s) { this.s = s; }

        Expr parseAll() {
            Expr e = parse(0);
            skipWs();
            if (p != s.length()) throw new AsmError("junk in expression: " + s);
            return e;
        }

        void skipWs() { while (p < s.length() && Character.isWhitespace(s.charAt(p))) p++; }

        int binPrec(String op) {
            return switch (op) {
                case "||" -> 1;
                case "&&" -> 2;
                case "=", "==", "<>", "!=", "<", ">", "<=", ">=" -> 3;
                case "|" -> 4;
                case "^" -> 5;
                case "&" -> 6;
                case "<<", ">>" -> 7;
                case "+", "-" -> 8;
                case "*", "/", "%" -> 9;
                default -> -1;
            };
        }

        String peekOp() {
            skipWs();
            if (p >= s.length()) return null;
            char c = s.charAt(p);
            char d = p + 1 < s.length() ? s.charAt(p + 1) : 0;
            switch (c) {
                case '|': return d == '|' ? "||" : "|";
                case '&': return d == '&' ? "&&" : "&";
                case '<': return d == '<' ? "<<" : d == '=' ? "<=" : d == '>' ? "<>" : "<";
                case '>': return d == '>' ? ">>" : d == '=' ? ">=" : ">";
                case '=': return d == '=' ? "==" : "=";
                case '!': return d == '=' ? "!=" : null;
                case '+': case '-': case '*': case '/': case '%': case '^': return String.valueOf(c);
                default: return null;
            }
        }

        Expr parse(int minPrec) {
            Expr left = unary();
            for (;;) {
                String op = peekOp();
                if (op == null) return left;
                int prec = binPrec(op);
                if (prec < 0 || prec < minPrec) return left;
                p += op.length();
                Expr right = parse(prec + 1);
                left = new Bin(op, left, right);
            }
        }

        Expr unary() {
            skipWs();
            if (p >= s.length()) throw new AsmError("expression expected: " + s);
            char c = s.charAt(p);
            if (c == '-' || c == '+' || c == '~' || c == '!') {
                p++;
                Expr e = unary();
                if (c == '-' && e instanceof Num n) return new Num(-n.v);
                return c == '+' ? e : new Un(c, e);
            }
            if (c == '(') {
                p++;
                Expr e = parse(0);
                skipWs();
                if (p >= s.length() || s.charAt(p) != ')') throw new AsmError("missing ) in " + s);
                p++;
                return e;
            }
            if (c == '$') {
                int q = p + 1;
                while (q < s.length() && Character.digit(s.charAt(q), 16) >= 0) q++;
                if (q == p + 1) { p++; return new PcRef(); }
                long v = Long.parseLong(s.substring(p + 1, q), 16);
                p = q;
                return new Num(v);
            }
            if (c == '"' || c == '\'') {
                int q = s.indexOf(c, p + 1);
                if (q < 0) throw new AsmError("unterminated string: " + s);
                byte[] b = s.substring(p + 1, q).getBytes(StandardCharsets.ISO_8859_1);
                p = q + 1;
                if (b.length == 1) return new Num(b[0] & 0xFF);
                return new Str(b);
            }
            if (Character.isDigit(c)) {
                int q = p;
                while (q < s.length() && (Character.isLetterOrDigit(s.charAt(q)) || s.charAt(q) == '_')) q++;
                String tok = s.substring(p, q);
                p = q;
                return new Num(parseNumber(tok));
            }
            if (Character.isLetter(c) || c == '_' || c == '.') {
                int q = p;
                while (q < s.length()) {
                    char d = s.charAt(q);
                    if (Character.isLetterOrDigit(d) || d == '_' || d == '.') q++;
                    else break;
                }
                String name = s.substring(p, q);
                p = q;
                return new SymRef(caseSensitive ? name : name.toUpperCase(), name.charAt(0) == '.');
            }
            throw new AsmError("bad expression: " + s);
        }
    }

    static long parseNumber(String t) {
        try {
            int n = t.length();
            if (n > 2 && t.charAt(0) == '0' && (t.charAt(1) == 'x' || t.charAt(1) == 'X')) return Long.parseLong(t.substring(2), 16);
            char last = t.charAt(n - 1);
            if ((last == 'h' || last == 'H') && n > 1) return Long.parseLong(t.substring(0, n - 1), 16);
            if ((last == 'b' || last == 'B') && n > 1 && t.chars().limit(n - 1).allMatch(ch -> ch == '0' || ch == '1'))
                return Long.parseLong(t.substring(0, n - 1), 2);
            return Long.parseLong(t);
        } catch (NumberFormatException e) {
            throw new AsmError("bad number: " + t);
        }
    }

    // =========================================================================
    // Source files and statements

    static final class SrcFile {
        final Path path;
        final String display;
        final String[] lines;
        Stmt[] stmts;
        SrcFile(Path path, String display, String[] lines) { this.path = path; this.display = display; this.lines = lines; }
    }

    static final class Stmt {
        final SrcFile file;
        final int line;
        String label;
        String op;
        String args = "";
        Op[] ops;
        Item[] items;
        String[] argv;
        boolean shortJr;
        boolean longJp;
        Stmt(SrcFile file, int line) { this.file = file; this.line = line; }
    }

    static final class Item {
        Expr expr;      // null for constants and strings
        long value;
        byte[] str;
    }

    static boolean isWs(char c) { return c == ' ' || c == '\t'; }

    static String stripComment(String s) {
        char q = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (q != 0) { if (c == q) q = 0; }
            else if (c == '"' || c == '\'') q = c;
            else if (c == ';') return s.substring(0, i);
        }
        return s;
    }

    Stmt parseStmt(SrcFile f, int lineNo, String raw) {
        Stmt st = new Stmt(f, lineNo);
        String s = stripComment(raw);
        int n = s.length();
        while (n > 0 && Character.isWhitespace(s.charAt(n - 1))) n--;
        if (n == 0) return st;
        boolean col0 = !isWs(s.charAt(0));
        int i = 0;
        while (i < n && isWs(s.charAt(i))) i++;
        int t1 = i;
        while (i < n && !isWs(s.charAt(i))) i++;
        String tok = s.substring(t1, i);
        int rest = i;
        if (tok.endsWith(":") && tok.length() > 1) {
            st.label = tok.substring(0, tok.length() - 1);
        } else if (col0) {
            st.label = tok;
        } else {
            st.op = tok.toLowerCase();
            st.args = s.substring(rest, n).trim();
            return st;
        }
        i = rest;
        while (i < n && isWs(s.charAt(i))) i++;
        if (i < n) {
            int t2 = i;
            while (i < n && !isWs(s.charAt(i))) i++;
            st.op = s.substring(t2, i).toLowerCase();
            st.args = s.substring(i, n).trim();
        }
        return st;
    }

    static List<String> splitArgs(String s) {
        List<String> out = new ArrayList<>();
        int depth = 0, start = 0;
        char q = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (q != 0) { if (c == q) q = 0; continue; }
            if (c == '"' || c == '\'') q = c;
            else if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == ',' && depth == 0) { out.add(s.substring(start, i).trim()); start = i + 1; }
        }
        String last = s.substring(start).trim();
        if (!last.isEmpty() || !out.isEmpty()) out.add(last);
        return out;
    }

    // =========================================================================
    // Operands

    static final class Op {
        static final int REG = 1, MEM = 2, IMM = 3;
        int kind;
        Reg reg;
        Reg base, index;
        Expr disp;          // IMM expression or memory displacement / absolute address
        boolean pre, post;
        boolean bareMem;    // `reg+disp` written without parentheses (LDA source form)
        String name;        // upper-cased bare identifier text for IMM (condition / control register lookup)
    }

    Op parseOperand(String text) {
        String t = text.trim();
        if (t.isEmpty()) throw new AsmError("operand expected");
        Op o = new Op();
        Reg r = REGS.get(t.toUpperCase());
        if (r != null) { o.kind = Op.REG; o.reg = r; return o; }
        if (t.charAt(0) == '(' && matchingParen(t, 0) == t.length() - 1) {
            parseMemInner(t.substring(1, t.length() - 1), o);
            return o;
        }
        int w = 0;
        while (w < t.length() && (Character.isLetterOrDigit(t.charAt(w)) || t.charAt(w) == '_')) w++;
        if (w > 0 && w < t.length()) {
            Reg b = REGS.get(t.substring(0, w).toUpperCase());
            char sep = t.charAt(w);
            if (b != null && b.size == 2 && (sep == '+' || sep == '-')) {
                parseMemInner(t, o);
                o.bareMem = true;
                return o;
            }
        }
        o.kind = Op.IMM;
        o.name = t.toUpperCase();
        o.disp = new ExprParser(t).parseAll();
        return o;
    }

    static int matchingParen(String t, int open) {
        int depth = 0;
        for (int i = open; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') { depth--; if (depth == 0) return i; }
        }
        return -1;
    }

    void parseMemInner(String inner, Op o) {
        o.kind = Op.MEM;
        String t = inner.trim();
        if (t.startsWith("-")) {
            Reg r = REGS.get(t.substring(1).trim().toUpperCase());
            if (r != null && r.size == 2) { o.pre = true; o.base = r; return; }
        }
        if (t.endsWith("+")) {
            Reg r = REGS.get(t.substring(0, t.length() - 1).trim().toUpperCase());
            if (r != null && r.size == 2) { o.post = true; o.base = r; return; }
        }
        List<String> terms = new ArrayList<>();
        List<Character> signs = new ArrayList<>();
        int depth = 0, start = 0;
        char sign = '+';
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if ((c == '+' || c == '-') && depth == 0) {
                String piece = t.substring(start, i).trim();
                if (piece.isEmpty() && terms.isEmpty()) { sign = c; start = i + 1; continue; }
                terms.add(piece);
                signs.add(sign);
                sign = c;
                start = i + 1;
            }
        }
        terms.add(t.substring(start).trim());
        signs.add(sign);
        Expr disp = null;
        for (int k = 0; k < terms.size(); k++) {
            String term = terms.get(k);
            char sg = signs.get(k);
            Reg r = REGS.get(term.toUpperCase());
            if (r != null) {
                if (sg == '-') throw new AsmError("negative register in address");
                if (r.size == 2) {
                    if (o.base != null) throw new AsmError("two base registers");
                    o.base = r;
                } else {
                    if (o.index != null) throw new AsmError("two index registers");
                    o.index = r;
                }
            } else {
                Expr e = new ExprParser(term).parseAll();
                if (disp == null) disp = sg == '-' ? new Un('-', e) : e;
                else disp = new Bin(sg == '-' ? "-" : "+", disp, e);
            }
        }
        o.disp = disp;
    }

    Op[] ops(Stmt s) {
        if (s.ops == null) {
            List<String> a = splitArgs(s.args);
            Op[] r = new Op[a.size()];
            for (int i = 0; i < r.length; i++) r[i] = parseOperand(a.get(i));
            s.ops = r;
        }
        return s.ops;
    }

    // =========================================================================
    // Configuration and state

    boolean caseSensitive;
    final List<Path> includeDirs = new ArrayList<>();
    boolean shortenJumps;
    Path mainPath;
    String mainDisplay;

    static final class Sym {
        long value;
        String type = "Int";
        String text;        // printed value for String / Float symbols
        boolean label;
        boolean builtin;
        boolean hidden;
        boolean changeable;
        Sym(long v) { value = v; }
    }

    static final class Macro {
        final List<String> params;
        final List<String> body;
        Macro(List<String> params, List<String> body) { this.params = params; this.body = body; }
    }

    static final class IfState {
        final boolean parentActive;
        boolean taken;
        boolean active;
        IfState(boolean parentActive, boolean cond) {
            this.parentActive = parentActive;
            this.taken = cond;
            this.active = parentActive && cond;
        }
    }

    static final class JrlRecord {
        final Stmt stmt;
        final int pc;
        final long target;
        JrlRecord(Stmt s, int pc, long target) { this.stmt = s; this.pc = pc; this.target = target; }
    }

    static final class Image {
        final HashMap<Integer, byte[]> pages = new HashMap<>();
        int lo = Integer.MAX_VALUE, hi = -1;
        byte[] lastPage;
        int lastKey = -1;
        void put(int addr, int v) {
            addr &= 0xFFFFFF;
            int key = addr >>> 16;
            byte[] p;
            if (key == lastKey) p = lastPage;
            else {
                p = pages.get(key);
                if (p == null) { p = new byte[65536]; Arrays.fill(p, (byte) 0xFF); pages.put(key, p); }
                lastKey = key;
                lastPage = p;
            }
            p[addr & 0xFFFF] = (byte) v;
            if (addr < lo) lo = addr;
            if (addr > hi) hi = addr;
        }
        byte[] toBytes() {
            if (hi < 0) return new byte[0];
            byte[] out = new byte[hi - lo + 1];
            Arrays.fill(out, (byte) 0xFF);
            for (int a = lo; a <= hi; ) {
                byte[] p = pages.get(a >>> 16);
                int off = a & 0xFFFF;
                int n = Math.min(65536 - off, hi - a + 1);
                if (p != null) System.arraycopy(p, off, out, a - lo, n);
                a += n;
            }
            return out;
        }
    }

    final Map<Path, SrcFile> files = new HashMap<>();
    Map<String, Sym> cur = new HashMap<>(), prev = new HashMap<>();
    Set<String> used = new HashSet<>();
    Set<String> undefined = new HashSet<>();
    Map<String, Macro> macros = new HashMap<>();
    ArrayDeque<IfState> ifs = new ArrayDeque<>();
    List<String> errors = new ArrayList<>();
    /** {@code jrl} statements out of the +-32 KB range in the current pass (see {@link #run}). */
    List<Stmt> overflowJrl = new ArrayList<>();
    List<JrlRecord> jrlRecords = new ArrayList<>();
    Image image;
    int pc;
    int stmtPc;
    String scope = "";
    int passNo;
    boolean ended;
    int includeDepth;
    PrintStream listing;
    StringBuilder listingBuf;
    MapData mapData;

    // map line records: file -> (line, address) pairs in emission order
    static final class MapData {
        final LinkedHashMap<SrcFile, List<int[]>> lines = new LinkedHashMap<>();
        void add(SrcFile f, int line, int addr) {
            lines.computeIfAbsent(f, k -> new ArrayList<>()).add(new int[] {line, addr});
        }
    }

    // =========================================================================
    // Symbols

    String normalize(String name) { return caseSensitive ? name : name.toUpperCase(); }

    long lookup(SymRef r) {
        String key = r.local ? scope + r.key : r.key;
        Sym s = cur.get(key);
        if (s == null) s = prev.get(key);
        if (s == null) {
            undefined.add(key);
            return stmtPc;
        }
        used.add(key);
        return s.value;
    }

    void define(String rawName, long value, boolean label, boolean redefinable) {
        boolean local = rawName.startsWith(".");
        String key = normalize(rawName);
        if (local) key = scope + key;
        Sym old = cur.get(key);
        if (old != null && !redefinable && !old.builtin) throw new AsmError("symbol double defined: " + rawName);
        Sym s = new Sym(value);
        s.label = label;
        s.changeable = redefinable;
        cur.put(key, s);
        if (label && !local) scope = key;
    }

    void defineBuiltins() {
        cur = new HashMap<>();
        defineBuiltin("ARCHITECTURE", "String", "i386-unknown-win32");
        defineBuiltin("ASL_VERSION", 0x12A013B);
        defineBuiltin("CASESENSITIVE", caseSensitive ? 1 : 0);
        defineBuiltin("CONSTPI", "Float", "3.141592653589793239");
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        defineBuiltin("DATE", "String", String.format("%02d/%02d/%04d", now.getMonthValue(), now.getDayOfMonth(), now.getYear()));
        defineBuiltin("FALSE", 0);
        defineBuiltin("FLOATMAX", "Float", "1.18973149535725E4932");
        defineBuiltin("HAS64", 1);
        defineBuiltin("INMAXMODE", 1);
        defineBuiltin("INSUPMODE", 0);
        defineBuiltin("INTWIDTH", 64);
        defineBuiltin("LISTON", 1);
        defineBuiltin("MACEXP", 7);
        defineBuiltin("MOMCPU", 0x93C141);
        defineBuiltin("MOMCPUNAME", "String", "93C141");
        defineBuiltin("NESTMAX", 256);
        defineBuiltin("RELAXED", 0);
        defineBuiltin("TIME", "String", String.format("%02d:%02d:%02d", now.getHour(), now.getMinute(), now.getSecond()));
        defineBuiltin("TRUE", 1);
        defineBuiltin("VERSION", 0x142F);
        defineBuiltin("MOMPASS", passNo);
        cur.get("MOMPASS").hidden = true;
    }

    void defineBuiltin(String name, long v) {
        Sym s = new Sym(v);
        s.builtin = true;
        s.changeable = true;
        cur.put(name, s);
    }

    void defineBuiltin(String name, String type, String text) {
        Sym s = new Sym(0);
        s.builtin = true;
        s.changeable = true;
        s.type = type;
        s.text = text;
        cur.put(name, s);
    }

    boolean symbolsEqual(Map<String, Sym> a, Map<String, Sym> b) {
        for (Map.Entry<String, Sym> e : a.entrySet()) {
            if (e.getValue().builtin) continue;
            Sym o = b.get(e.getKey());
            if (o == null || o.value != e.getValue().value) return false;
        }
        for (Map.Entry<String, Sym> e : b.entrySet()) {
            if (!e.getValue().builtin && !a.containsKey(e.getKey())) return false;
        }
        return true;
    }

    // =========================================================================
    // File loading and the pass driver

    SrcFile load(Path p, String display) throws IOException {
        Path key = p.toAbsolutePath().normalize();
        SrcFile f = files.get(key);
        if (f == null) {
            String text = new String(Files.readAllBytes(key), StandardCharsets.ISO_8859_1);
            List<String> ls = new ArrayList<>();
            int s = 0;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    int e = i;
                    if (e > s && text.charAt(e - 1) == '\r') e--;
                    ls.add(text.substring(s, e));
                    s = i + 1;
                }
            }
            if (s < text.length()) ls.add(text.substring(s));
            f = new SrcFile(key, display, ls.toArray(new String[0]));
            files.put(key, f);
        }
        return f;
    }

    Stmt[] stmts(SrcFile f) {
        if (f.stmts == null) {
            Stmt[] out = new Stmt[f.lines.length];
            for (int i = 0; i < out.length; i++) out[i] = parseStmt(f, i + 1, f.lines[i]);
            f.stmts = out;
        }
        return f.stmts;
    }

    Path resolveInclude(String name, SrcFile from) {
        List<Path> cand = new ArrayList<>();
        Path dir = from.path.getParent();
        if (dir != null) cand.add(dir.resolve(name));
        cand.add(Paths.get(name));
        Path mainDir = mainPath.toAbsolutePath().getParent();
        for (Path d : includeDirs) {
            cand.add(d.isAbsolute() ? d.resolve(name) : Paths.get("").toAbsolutePath().resolve(d).resolve(name));
            if (mainDir != null && !d.isAbsolute()) cand.add(mainDir.resolve(d).resolve(name));
        }
        for (Path c : cand) if (Files.isRegularFile(c)) return c;
        throw new AsmError("include file not found: " + name);
    }

    void runPass() throws IOException {
        passNo++;
        defineBuiltins();
        used = new HashSet<>();
        undefined = new HashSet<>();
        macros = new HashMap<>();
        ifs.clear();
        errors = new ArrayList<>();
        overflowJrl = new ArrayList<>();
        jrlRecords = new ArrayList<>();
        image = new Image();
        listingBuf = new StringBuilder();
        mapData = new MapData();
        pc = 0;
        scope = "";
        ended = false;
        includeDepth = 0;
        SrcFile main = load(mainPath, mainDisplay);
        runStmts(stmts(main), main);
        if (!ifs.isEmpty()) errors.add("missing endif");
    }

    boolean active() { return ifs.isEmpty() || ifs.peek().active; }

    void runStmts(Stmt[] sts, SrcFile file) throws IOException {
        for (int i = 0; i < sts.length && !ended; i++) {
            Stmt s = sts[i];
            if (s.op == null && s.label == null) continue;
            try {
                i = exec(sts, i, s, file);
            } catch (AsmError e) {
                errors.add(s.file.display + "(" + s.line + "): " + e.getMessage());
            }
        }
    }

    int findEndm(Stmt[] sts, int from) {
        for (int j = from + 1; j < sts.length; j++) if ("endm".equals(sts[j].op)) return j;
        throw new AsmError("endm missing");
    }

    int exec(Stmt[] sts, int i, Stmt s, SrcFile file) throws IOException {
        String op = s.op;
        if (op != null) {
            switch (op) {
                case "if", "ifdef", "ifndef": {
                    boolean parent = active();
                    boolean cond = false;
                    if (parent) {
                        if (op.equals("if")) cond = evalIf(s.args) != 0;
                        else {
                            String key = normalize(s.args.trim());
                            boolean def = cur.containsKey(key);
                            cond = op.equals("ifdef") ? def : !def;
                        }
                    }
                    ifs.push(new IfState(parent, cond));
                    return i;
                }
                case "else": {
                    IfState st = ifs.peek();
                    if (st == null) throw new AsmError("else without if");
                    st.active = st.parentActive && !st.taken;
                    st.taken = true;
                    return i;
                }
                case "elseif": {
                    IfState st = ifs.peek();
                    if (st == null) throw new AsmError("elseif without if");
                    boolean c = st.parentActive && !st.taken && evalIf(s.args) != 0;
                    st.active = c;
                    st.taken |= c;
                    return i;
                }
                case "endif": {
                    if (ifs.isEmpty()) throw new AsmError("endif without if");
                    ifs.pop();
                    return i;
                }
                case "macro": {
                    int end = findEndm(sts, i);
                    if (active()) {
                        if (s.label == null) throw new AsmError("macro needs a name");
                        List<String> params = new ArrayList<>();
                        for (String p : splitArgs(s.args)) if (!p.isEmpty()) params.add(p);
                        List<String> body = new ArrayList<>();
                        for (int j = i + 1; j < end; j++) body.add(sts[j].file.lines[sts[j].line - 1]);
                        macros.put(s.label.toUpperCase(), new Macro(params, body));
                    }
                    return end;
                }
                default:
                    break;
            }
        }
        if (!active()) return i;
        if (op == null) {
            defineLabel(s);
            return i;
        }
        switch (op) {
            case "equ", "=": {
                if (s.label == null) throw new AsmError("equ needs a label");
                define(s.label, evalExpr(s.args), false, false);
                return i;
            }
            case "eval", "set": {
                if (s.label == null) {
                    defineLabel(s);
                    assembleInstruction(s);
                    return i;
                }
                define(s.label, evalExpr(s.args), false, true);
                return i;
            }
            case "cpu", "maxmode", "listing", "save", "restore", "page", "title", "newpage", "relaxed", "message", "warning",
                 "assume", "nopage", "radix", "supmode", "extmode": {
                defineLabel(s);
                if (op.equals("listing")) {
                    String w = s.args.trim().toUpperCase();
                    if (w.equals("OFF") && !cur.containsKey("OFF")) defineBuiltin("OFF", 0);
                    else if (w.equals("ON") && !cur.containsKey("ON")) defineBuiltin("ON", 1);
                }
                return i;
            }
            case "fatal", "error": {
                defineLabel(s);
                throw new AsmError(s.args);
            }
            case "end": {
                defineLabel(s);
                ended = true;
                return i;
            }
            case "include": {
                defineLabel(s);
                String name = s.args.trim();
                if (name.length() >= 2 && (name.charAt(0) == '"' || name.charAt(0) == '\'')) name = name.substring(1, name.length() - 1);
                Path p = resolveInclude(name, file);
                SrcFile inc = load(p, winPath(p));
                if (++includeDepth > 99) throw new AsmError("include nesting too deep");
                runStmts(stmts(inc), inc);
                includeDepth--;
                return i;
            }
            case "org": {
                defineLabel(s);
                pc = (int) evalExpr(s.args) & 0xFFFFFF;
                return i;
            }
            case "align": {
                defineLabel(s);
                int start = pc;
                List<String> a = splitArgs(s.args);
                long n = evalExpr(a.get(0));
                if (n > 0) pc = (int) (((pc + n - 1) / n) * n);
                mapData.add(s.file, s.line, start);
                return i;
            }
            case "ds", "dfs": {
                defineLabel(s);
                mapData.add(s.file, s.line, pc);
                List<String> a = splitArgs(s.args);
                pc += (int) evalExpr(a.get(0));
                return i;
            }
            case "db", "dw", "dd": {
                defineLabel(s);
                emitData(s, op.charAt(1) == 'b' ? 1 : op.charAt(1) == 'w' ? 2 : 4);
                return i;
            }
            default:
                break;
        }
        Macro m = macros.get(op.toUpperCase());
        if (m != null) {
            defineLabel(s);
            expandMacro(m, s, file);
            return i;
        }
        defineLabel(s);
        assembleInstruction(s);
        return i;
    }

    void defineLabel(Stmt s) {
        if (s.label != null) {
            stmtPc = pc;
            define(s.label, pc, true, false);
        }
    }

    long evalIf(String args) {
        return evalExpr(args);
    }

    long evalExpr(String text) {
        Expr e = new ExprParser(text.trim()).parseAll();
        return e.eval(this);
    }

    static String winPath(Path p) {
        String abs = p.toAbsolutePath().normalize().toString();
        if (abs.startsWith("/")) return "Z:" + abs.replace('/', '\\');
        return abs;
    }

    void expandMacro(Macro m, Stmt call, SrcFile file) throws IOException {
        List<String> args = splitArgs(call.args);
        Stmt[] expanded = new Stmt[m.body.size()];
        for (int k = 0; k < expanded.length; k++) {
            String line = m.body.get(k);
            for (int p = 0; p < m.params.size(); p++) {
                String val = p < args.size() ? args.get(p) : "";
                line = replaceWord(line, m.params.get(p), val);
            }
            expanded[k] = parseStmt(call.file, call.line, line);
        }
        runStmts(expanded, file);
    }

    static String replaceWord(String line, String word, String val) {
        StringBuilder sb = new StringBuilder();
        int i = 0, n = line.length();
        while (i < n) {
            char c = line.charAt(i);
            if (Character.isLetter(c) || c == '_' || c == '.') {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(line.charAt(j)) || line.charAt(j) == '_' || line.charAt(j) == '.')) j++;
                String tok = line.substring(i, j);
                sb.append(tok.equalsIgnoreCase(word) ? val : tok);
                i = j;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    // =========================================================================
    // Data directives

    void emitData(Stmt s, int size) {
        stmtPc = pc;
        curStmt = s;
        if (s.items == null) {
            List<String> a = splitArgs(s.args);
            Item[] items = new Item[a.size()];
            for (int k = 0; k < items.length; k++) {
                String t = a.get(k);
                Item it = new Item();
                Long c = fastInt(t);
                if (c != null) it.value = c;
                else if (t.length() >= 2 && t.charAt(0) == '"' && t.charAt(t.length() - 1) == '"')
                    it.str = t.substring(1, t.length() - 1).getBytes(StandardCharsets.ISO_8859_1);
                else it.expr = new ExprParser(t).parseAll();
                items[k] = it;
            }
            s.items = items;
        }
        int start = pc;
        for (Item it : s.items) {
            if (it.str != null) {
                for (byte b : it.str) {
                    if (size == 1) put(b & 0xFF);
                    else putLe(b & 0xFF, size);
                }
                continue;
            }
            long v = it.expr != null ? it.expr.eval(this) : it.value;
            checkRange(v, size);
            putLe(v, size);
        }
        if (pc != start) mapData.add(s.file, s.line, start);
    }

    static Long fastInt(String t) {
        int n = t.length();
        if (n == 0 || n > 10) return null;
        int i = 0;
        boolean neg = false;
        if (t.charAt(0) == '-') { neg = true; i = 1; if (n == 1) return null; }
        long v = 0;
        for (; i < n; i++) {
            char c = t.charAt(i);
            if (c < '0' || c > '9') return null;
            v = v * 10 + (c - '0');
        }
        return neg ? -v : v;
    }

    void put(int b) {
        image.put(pc, b);
        pc++;
    }

    void putLe(long v, int size) {
        for (int i = 0; i < size; i++) put((int) (v >> (8 * i)) & 0xFF);
    }

    // =========================================================================
    // Instruction assembly

    final byte[] buf = new byte[32];
    int bn;

    void b(int v) { buf[bn++] = (byte) v; }

    void checkRange(long v, int bytes) {
        long lo = -(1L << (8 * bytes - 1)), hi = (1L << (8 * bytes)) - 1;
        if (v < lo || v > hi) errors.add(curLoc() + "range overflow: " + v);
    }

    void imm(long v, int zz) {
        int n = zz == 0 ? 1 : zz == 1 ? 2 : 4;
        checkRange(v, n);
        for (int i = 0; i < n; i++) b((int) (v >> (8 * i)));
    }

    void assembleInstruction(Stmt s) {
        stmtPc = pc;
        curStmt = s;
        bn = 0;
        encode(s);
        for (int i = 0; i < bn; i++) put(buf[i] & 0xFF);
        if (bn > 0) {
            mapData.add(s.file, s.line, stmtPc);
            if (listing != null) {
                StringBuilder sb = new StringBuilder();
                sb.append(String.format("%06X:", stmtPc));
                for (int i = 0; i < bn; i++) sb.append(String.format(" %02X", buf[i] & 0xFF));
                listingBuf.append(sb).append('\t').append(s.file.display).append(':').append(s.line).append('\t')
                          .append(s.label != null ? s.label + ": " : "").append(s.op).append(' ').append(s.args).append('\n');
            }
        }
    }

    // ---- memory operand resolution

    int memMode;
    final byte[] memExt = new byte[4];
    int memExtN;

    void resolveMem(Op m, int zz) {
        memExtN = 0;
        if (m.pre || m.post) {
            memMode = m.pre ? 20 : 21;
            memExt[memExtN++] = (byte) (m.base.code + zz);
            return;
        }
        if (m.base == null && m.index == null) {
            long v = m.disp.eval(this);
            if (v <= 0xFF) { memMode = 16; memExt[memExtN++] = (byte) v; }
            else if (v < 0xFFFF) { memMode = 17; memExt[memExtN++] = (byte) v; memExt[memExtN++] = (byte) (v >> 8); }
            else {
                memMode = 18;
                memExt[memExtN++] = (byte) v; memExt[memExtN++] = (byte) (v >> 8); memExt[memExtN++] = (byte) (v >> 16);
            }
            return;
        }
        if (m.index != null) {
            if (m.base == null) throw new AsmError("index register without base");
            memMode = 19;
            memExt[memExtN++] = (byte) (m.index.size == 0 ? 3 : 7);
            memExt[memExtN++] = (byte) m.base.code;
            memExt[memExtN++] = (byte) m.index.code;
            return;
        }
        long d = m.disp == null ? 0 : m.disp.eval(this);
        if (d == 0) {
            if (m.base.idx >= 0) memMode = m.base.idx;
            else { memMode = 19; memExt[memExtN++] = (byte) m.base.code; }
        } else if (m.base.idx >= 0 && d >= -128 && d <= 127) {
            memMode = 8 + m.base.idx;
            memExt[memExtN++] = (byte) d;
        } else if (d >= -32768 && d <= 32767) {
            memMode = 19;
            memExt[memExtN++] = (byte) (m.base.code + 1);
            memExt[memExtN++] = (byte) d;
            memExt[memExtN++] = (byte) (d >> 8);
        } else throw new AsmError("displacement out of range");
    }

    void srcPrefix(Op m, int zz) {
        resolveMem(m, zz);
        b(memMode < 16 ? 0x80 + 0x10 * zz + memMode : 0xC0 + 0x10 * zz + (memMode - 16));
        for (int i = 0; i < memExtN; i++) b(memExt[i]);
    }

    void dstPrefix(Op m, int zz) {
        resolveMem(m, zz);
        b(memMode < 16 ? 0xB0 + memMode : 0xF0 + (memMode - 16));
        for (int i = 0; i < memExtN; i++) b(memExt[i]);
    }

    void regPrefix(Reg r) {
        if (r.idx >= 0) b(0xC8 + 0x10 * r.size + r.idx);
        else { b(0xC7 + 0x10 * r.size); b(r.code); }
    }

    static Op asMem(Op o) {
        if (o.kind == Op.MEM) return o;
        if (o.kind == Op.REG && o.reg.size == 2) {
            Op m = new Op();
            m.kind = Op.MEM;
            m.base = o.reg;
            return m;
        }
        if (o.kind == Op.IMM) {
            Op m = new Op();
            m.kind = Op.MEM;
            m.disp = o.disp;
            return m;
        }
        throw new AsmError("address operand expected");
    }

    // ---- mnemonic tables

    static final Map<String, Integer> ALU = new HashMap<>();
    static final Map<String, Integer> SHIFT = new HashMap<>();
    static final Map<String, Integer> BLOCK = new HashMap<>();
    static final Map<String, Integer> UNARY_REG = new HashMap<>();
    static final Map<String, Integer> FIXED = new HashMap<>();

    static {
        String[] alu = {"add", "adc", "sub", "sbc", "and", "xor", "or", "cp"};
        for (int i = 0; i < 8; i++) ALU.put(alu[i], i);
        String[] sh = {"rlc", "rrc", "rl", "rr", "sla", "sra", "sll", "srl"};
        for (int i = 0; i < 8; i++) SHIFT.put(sh[i], i);
        String[] blk = {"ldi", "ldir", "ldd", "lddr", "cpi", "cpir", "cpd", "cpdr"};
        for (int i = 0; i < 8; i++) BLOCK.put(blk[i], 0x10 + i);
        UNARY_REG.put("cpl", 0x06); UNARY_REG.put("neg", 0x07); UNARY_REG.put("extz", 0x12);
        UNARY_REG.put("exts", 0x13); UNARY_REG.put("daa", 0x10); UNARY_REG.put("paa", 0x14);
        FIXED.put("nop", 0x00); FIXED.put("halt", 0x05); FIXED.put("reti", 0x07); FIXED.put("rcf", 0x10);
        FIXED.put("scf", 0x11); FIXED.put("ccf", 0x12); FIXED.put("zcf", 0x13); FIXED.put("incf", 0x0C);
        FIXED.put("decf", 0x0D);
    }

    long value(Op o) { return o.disp.eval(this); }

    void encode(Stmt s) {
        String m = s.op;
        Op[] o = ops(s);
        encodeMn(s, m, o, -1);
    }

    int forcedSize(String suffix) {
        return switch (suffix) { case "b" -> 0; case "w" -> 1; case "l" -> 2; default -> -1; };
    }

    void encodeMn(Stmt s, String m, Op[] o, int forced) {
        // `reg+disp` without parentheses is an address expression, only meaningful for LDA;
        // anywhere else it used to be taken silently as a memory operand.
        if (!m.equals("lda"))
            for (Op op : o) if (op.bareMem) throw new AsmError(m + ": memory operand needs parentheses");
        Integer fx = FIXED.get(m);
        if (fx != null) { b(fx); return; }
        Integer alu = ALU.get(m);
        if (alu != null) { encAlu(alu, o, forced); return; }
        Integer sh = SHIFT.get(m);
        if (sh != null) { encShift(sh, o); return; }
        Integer un = UNARY_REG.get(m);
        if (un != null) {
            if (o.length != 1 || o[0].kind != Op.REG) throw new AsmError(m + ": register expected");
            regPrefix(o[0].reg);
            b(un);
            return;
        }
        switch (m) {
            case "ld": encLd(o, forced); return;
            case "lda": encLda(o); return;
            case "push": encPush(o, forced); return;
            case "pop": encPop(o, forced); return;
            case "inc": encIncDec(false, o, forced); return;
            case "dec": encIncDec(true, o, forced); return;
            case "bit": encBit(0x33, 0xC8, o); return;
            case "res": encBit(0x30, 0xB0, o); return;
            case "set": encBit(0x31, 0xB8, o); return;
            case "chg": encBit(0x32, 0xC0, o); return;
            case "tset": encBit(0x34, 0xA8, o); return;
            case "scc": {
                if (o.length != 2 || o[1].kind != Op.REG) throw new AsmError("scc cc, reg");
                regPrefix(o[1].reg);
                b(0x70 + condition(o[0]));
                return;
            }
            case "mul": encMulDiv(0x40, o); return;
            case "muls": encMulDiv(0x48, o); return;
            case "div": encMulDiv(0x50, o); return;
            case "divs": encMulDiv(0x58, o); return;
            case "ret": {
                int cc = o.length == 0 ? 8 : condition(o[0]);
                if (cc == 8) b(0x0E);
                else { b(0xB0); b(0xF0 + cc); }
                return;
            }
            case "retd": b(0x0F); imm(value(o[0]), 1); return;
            case "di": b(0x06); b(0x07); return;
            case "ei": b(0x06); b(o.length == 0 ? 0 : (int) value(o[0])); return;
            case "swi": b(0xF8 + (o.length == 0 ? 7 : (int) value(o[0]) & 7)); return;
            case "ldf": b(0x17); b((int) value(o[0])); return;
            case "jr": encJr(s, o, false); return;
            case "jrl": encJr(s, o, true); return;
            case "djnz": encDjnz(o); return;
            case "calr": {
                long t = value(o[0]);
                b(0x1E);
                relative16(t, stmtPc + 3);
                return;
            }
            case "jp": encJpCall(o, true); return;
            case "call": encJpCall(o, false); return;
            case "ldc": encLdc(o); return;
            case "ldi": case "ldir": case "ldd": case "lddr": case "cpi": case "cpir": case "cpd": case "cpdr":
                encBlock(m, 0, o); return;
            case "ldib": case "ldirb": case "lddb": case "lddrb":
                encBlock(m.substring(0, m.length() - 1), 0, o); return;
            case "ldiw": case "ldirw": case "lddw": case "lddrw": case "cpiw": case "cpirw": case "cpdw": case "cpdrw":
                encBlock(m.substring(0, m.length() - 1), 1, o); return;
            default:
                break;
        }
        if (forced < 0 && m.length() > 1) {
            int f = forcedSize(m.substring(m.length() - 1));
            if (f >= 0) {
                String base = m.substring(0, m.length() - 1);
                if (ALU.containsKey(base) || base.equals("ld") || base.equals("inc") || base.equals("dec")
                        || base.equals("push") || base.equals("pop")) {
                    encodeMn(s, base, o, f);
                    return;
                }
            }
        }
        throw new AsmError("unknown instruction: " + m);
    }

    int condition(Op o) {
        if (o.kind == Op.IMM && o.name != null) {
            Integer c = CC.get(o.name);
            if (c != null) return c;
        }
        if (o.kind == Op.REG) {
            Integer c = CC.get(o.reg.name);
            if (c != null) return c;
        }
        throw new AsmError("condition code expected");
    }

    // ---- ALU

    void encAlu(int a, Op[] o, int forced) {
        if (o.length != 2) throw new AsmError("two operands expected");
        Op d = o[0], s = o[1];
        if (d.kind == Op.REG) {
            Reg r = d.reg;
            if (s.kind == Op.REG) {
                if (d.reg.idx < 0) throw new AsmError("destination must be a current-bank register");
                regPrefix(s.reg);
                b(0x80 + 0x10 * a + d.reg.idx);
                return;
            }
            if (s.kind == Op.IMM) {
                long v = value(s);
                regPrefix(r);
                if (a == 7 && r.size < 2 && v >= 0 && v <= 7) { b(0xD8 + (int) v); return; }
                b(0xC8 + a);
                imm(v, r.size);
                return;
            }
            if (s.kind == Op.MEM) {
                if (r.idx < 0) throw new AsmError("destination must be a current-bank register");
                srcPrefix(s, r.size);
                b(0x80 + 0x10 * a + r.idx);
                return;
            }
        }
        if (d.kind == Op.MEM) {
            if (s.kind == Op.REG) {
                if (s.reg.idx < 0) throw new AsmError("source must be a current-bank register");
                srcPrefix(d, s.reg.size);
                b(0x88 + 0x10 * a + s.reg.idx);
                return;
            }
            if (s.kind == Op.IMM) {
                int zz = forced < 0 ? 0 : forced;
                srcPrefix(d, zz);
                b(0x38 + a);
                imm(value(s), zz);
                return;
            }
        }
        throw new AsmError("unsupported operands");
    }

    // ---- LD

    void encLd(Op[] o, int forced) {
        if (o.length != 2) throw new AsmError("ld: two operands expected");
        Op d = o[0], s = o[1];
        if (d.kind == Op.REG) {
            Reg r = d.reg;
            if (forced >= 0 && forced != r.size) throw new AsmError("operand size mismatch");
            if (s.kind == Op.REG) {
                if (r.idx >= 0) { regPrefix(s.reg); b(0x88 + r.idx); }
                else if (s.reg.idx >= 0) { regPrefix(r); b(0x98 + s.reg.idx); }
                else throw new AsmError("ld between two banked registers");
                return;
            }
            if (s.kind == Op.IMM) {
                long v = value(s);
                if (r.idx >= 0) {
                    if (v >= 0 && v <= 7) { regPrefix(r); b(0xA8 + (int) v); return; }
                    b(0x20 + 0x10 * r.size + r.idx);
                    imm(v, r.size);
                    return;
                }
                regPrefix(r);
                if (v >= 0 && v <= 7) { b(0xA8 + (int) v); return; }
                b(0x03);
                imm(v, r.size);
                return;
            }
            if (s.kind == Op.MEM) {
                if (r.idx < 0) throw new AsmError("ld: destination must be a current-bank register");
                srcPrefix(s, r.size);
                b(0x20 + r.idx);
                return;
            }
        }
        if (d.kind == Op.MEM) {
            if (s.kind == Op.REG) {
                if (s.reg.idx < 0) throw new AsmError("ld: source must be a current-bank register");
                if (forced >= 0 && forced != s.reg.size) throw new AsmError("operand size mismatch");
                dstPrefix(d, s.reg.size);
                b(0x40 + 0x10 * s.reg.size + s.reg.idx);
                return;
            }
            if (s.kind == Op.IMM) {
                int zz = forced < 0 ? 0 : forced;
                if (zz > 1) throw new AsmError("ld (mem), #imm supports byte and word only");
                resolveMem(d, zz);
                if (memMode == 16) { b(zz == 0 ? 0x08 : 0x0A); b(memExt[0]); }
                else {
                    b(memMode < 16 ? 0xB0 + memMode : 0xF0 + (memMode - 16));
                    for (int i = 0; i < memExtN; i++) b(memExt[i]);
                    b(zz == 0 ? 0x00 : 0x02);
                }
                imm(value(s), zz);
                return;
            }
        }
        throw new AsmError("ld: unsupported operands");
    }

    void encLda(Op[] o) {
        if (o.length != 2 || o[0].kind != Op.REG || o[0].reg.idx < 0 || o[0].reg.size == 0)
            throw new AsmError("lda: word/long register expected");
        Op m = asMem(o[1]);
        dstPrefix(m, o[0].reg.size);
        b((o[0].reg.size == 2 ? 0x30 : 0x20) + o[0].reg.idx);
    }

    // ---- stack

    void encPush(Op[] o, int forced) {
        Op a = o[0];
        if (a.kind == Op.REG) {
            Reg r = a.reg;
            if (r.idx >= 0) {
                if (r.size == 1) { b(0x28 + r.idx); return; }
                if (r.size == 2) { b(0x38 + r.idx); return; }
                if (r.idx == 1) { b(0x14); return; }
            }
            regPrefix(r);
            b(0x04);
            return;
        }
        if (a.kind == Op.IMM) {
            String nm = a.name;
            if ("SR".equals(nm)) { b(0x02); return; }
            if ("F".equals(nm)) { b(0x18); return; }
            if (forced == 1) { b(0x0B); imm(value(a), 1); return; }
            b(0x09); imm(value(a), 0);
            return;
        }
        srcPrefix(a, forced < 0 ? 0 : forced);
        b(0x04);
    }

    void encPop(Op[] o, int forced) {
        Op a = o[0];
        if (a.kind == Op.REG) {
            Reg r = a.reg;
            if (r.idx >= 0) {
                if (r.size == 1) { b(0x48 + r.idx); return; }
                if (r.size == 2) { b(0x58 + r.idx); return; }
                if (r.idx == 1) { b(0x15); return; }
            }
            regPrefix(r);
            b(0x05);
            return;
        }
        if (a.kind == Op.IMM) {
            String nm = a.name;
            if ("SR".equals(nm)) { b(0x03); return; }
            if ("F".equals(nm)) { b(0x19); return; }
            throw new AsmError("pop: bad operand");
        }
        dstPrefix(a, forced < 0 ? 0 : forced);
        b(forced == 1 ? 0x06 : 0x04);
    }

    // ---- inc / dec / shifts / bits

    void encIncDec(boolean dec, Op[] o, int forced) {
        if (o.length != 2 || o[0].kind != Op.IMM) throw new AsmError("inc/dec: count, target expected");
        long n = value(o[0]);
        if (n < 1 || n > 8) throw new AsmError("inc/dec count out of range");
        int f = (int) (n & 7) + (dec ? 0x68 : 0x60);
        Op t = o[1];
        if (t.kind == Op.REG) { regPrefix(t.reg); b(f); return; }
        srcPrefix(t, forced < 0 ? 0 : forced);
        b(f);
    }

    void encShift(int sh, Op[] o) {
        if (o.length == 1 && o[0].kind == Op.MEM) {
            srcPrefix(o[0], 0);
            b(0x78 + sh);
            return;
        }
        if (o.length != 2 || o[1].kind != Op.REG) throw new AsmError("shift: count, register expected");
        Op c = o[0];
        regPrefix(o[1].reg);
        if (c.kind == Op.REG) {
            if (c.reg.size != 0 || c.reg.idx != 1) throw new AsmError("shift count register must be A");
            b(0xF8 + sh);
            return;
        }
        long n = value(c);
        if (n < 1 || n > 16) throw new AsmError("shift count out of range");
        b(0xE8 + sh);
        b((int) (n & 15));
    }

    void encBit(int regOp, int memBase, Op[] o) {
        if (o.length != 2) throw new AsmError("bit: bit number, target expected");
        long n = value(o[0]);
        Op t = o[1];
        if (t.kind == Op.REG) {
            regPrefix(t.reg);
            b(regOp);
            b((int) n);
            return;
        }
        dstPrefix(t, 0);
        b(memBase + (int) (n & 7));
    }

    void encMulDiv(int base, Op[] o) {
        if (o.length != 2 || o[0].kind != Op.REG) throw new AsmError("mul/div: register pair expected");
        Reg d = o[0].reg;
        int dstCode = d.size == 2 ? d.idx : 2 * d.idx + 1;
        if (o[1].kind == Op.REG) {
            regPrefix(o[1].reg);
            b(base + dstCode);
        } else if (o[1].kind == Op.MEM) {
            srcPrefix(o[1], d.size - 1);
            b(base + dstCode);
        } else {
            Reg low = d.size == 2 ? REGS.get(d.name.substring(1)) : REGS.get(String.valueOf("AWCBEDLH".charAt(2 * d.idx)));
            regPrefix(low);
            b(0x08 + ((base - 0x40) >> 3));
            imm(value(o[1]), d.size - 1);
        }
    }

    // ---- control flow

    void relative16(long target, int end) {
        long d = target - end;
        if (d < -32768 || d > 32767) { errors.add(curLoc() + "jump distance too big"); d = 0; }
        b((int) d);
        b((int) (d >> 8));
    }

    String curLoc() { return curStmt == null ? "" : curStmt.file.display + "(" + curStmt.line + "): "; }

    Stmt curStmt;

    void encJr(Stmt s, Op[] o, boolean longForm) {
        int cc = 8;
        Op t;
        if (o.length == 2) { cc = condition(o[0]); t = o[1]; }
        else if (o.length == 1) t = o[0];
        else throw new AsmError("jr: target expected");
        long target = value(t);
        boolean isShort = !longForm || s.shortJr;
        if (isShort) {
            long d = target - (stmtPc + 2);
            if (d < -128 || d > 127) { errors.add(curLoc() + "jump distance too big"); d = 0; }
            b(0x60 + cc);
            b((int) d);
        } else if (s.longJp) {
            encJpCall(o, true);
        } else {
            long reach = target - (stmtPc + 3);
            if (shortenJumps && (reach < -32768 || reach > 32767)) overflowJrl.add(s);
            jrlRecords.add(new JrlRecord(s, stmtPc, target));
            b(0x70 + cc);
            relative16(target, stmtPc + 3);
        }
    }

    void encDjnz(Op[] o) {
        Reg r;
        Op t;
        if (o.length == 2) { r = o[0].reg; t = o[1]; }
        else { r = REGS.get("B"); t = o[0]; }
        if (r == null) throw new AsmError("djnz: register expected");
        regPrefix(r);
        b(0x1C);
        long d = value(t) - (stmtPc + bn + 1);
        if (d < -128 || d > 127) { errors.add(curLoc() + "jump distance too big"); d = 0; }
        b((int) d);
    }

    void encJpCall(Op[] o, boolean jp) {
        int cc = 8;
        Op t;
        if (o.length == 2) { cc = condition(o[0]); t = o[1]; }
        else if (o.length == 1) t = o[0];
        else throw new AsmError("jp/call: target expected");
        Op mem = asMem(t);
        boolean plainAddress = mem.base == null && mem.index == null && !mem.pre && !mem.post;
        if (cc == 8 && plainAddress) {
            long v = mem.disp.eval(this);
            if (v > 0xFF) {
                if (v < 0xFFFF) { b(jp ? 0x1A : 0x1C); b((int) v); b((int) (v >> 8)); }
                else { b(jp ? 0x1B : 0x1D); b((int) v); b((int) (v >> 8)); b((int) (v >> 16)); }
                return;
            }
        }
        dstPrefix(mem, 0);
        b((jp ? 0xD0 : 0xE0) + cc);
    }

    void encLdc(Op[] o) {
        if (o.length != 2) throw new AsmError("ldc: two operands expected");
        if (o[0].kind == Op.IMM && CONTROL_REGS.containsKey(o[0].name) && o[1].kind == Op.REG) {
            regPrefix(o[1].reg);
            b(0x2E);
            b(CONTROL_REGS.get(o[0].name));
            return;
        }
        if (o[1].kind == Op.IMM && CONTROL_REGS.containsKey(o[1].name) && o[0].kind == Op.REG) {
            regPrefix(o[0].reg);
            b(0x2F);
            b(CONTROL_REGS.get(o[1].name));
            return;
        }
        throw new AsmError("ldc: unsupported operands");
    }

    void encBlock(String base, int zz, Op[] o) {
        Integer op2 = BLOCK.get(base);
        if (op2 == null) throw new AsmError("unknown block instruction");
        int src;
        if (o.length == 0) src = 3;
        else {
            Reg r = o.length == 2 && o[1].kind == Op.MEM ? o[1].base : null;
            if (r == null) throw new AsmError("block instruction operands");
            src = r.idx;
        }
        b(0x80 + 0x10 * zz + src);
        b(op2);
    }

    // =========================================================================
    // Driver

    static final int MAX_PASSES = 40;

    /** Assembles to a fixed point; returns true when the final pass had no errors. */
    boolean havePrev;

    boolean assembleToFixedPoint() throws IOException {
        for (int k = 0; k < MAX_PASSES; k++) {
            runPass();
            boolean stable = havePrev && symbolsEqual(cur, prev);
            if (stable) {
                if (!undefined.isEmpty()) errors.add("undefined symbol(s): " + new java.util.TreeSet<>(undefined));
                return errors.isEmpty();
            }
            prev = cur;
            havePrev = true;
        }
        throw new AsmError("assembly did not converge");
    }

    int shortenPass() {
        int changed = 0;
        for (JrlRecord r : jrlRecords) {
            long d = r.target - (r.pc + 2);
            if (d >= -128 && d <= 127 && !r.stmt.shortJr) {
                r.stmt.shortJr = true;
                changed++;
            }
        }
        return changed;
    }

    byte[] rom;

    static final class MapWriter {
        static String hex(long v) {
            String h = Long.toHexString(v & 0xFFFFFFFFL).toUpperCase();
            return Character.isLetter(h.charAt(0)) ? "0" + h : h;
        }

        static void symbolRows(StringBuilder sb, Tlcs900Assembler a, boolean labels) {
            TreeMap<String, Sym> sorted = new TreeMap<>();
            for (Map.Entry<String, Sym> e : a.cur.entrySet()) {
                Sym s = e.getValue();
                if (s.hidden || s.label != labels) continue;
                sorted.put(e.getKey(), s);
            }
            for (Map.Entry<String, Sym> e : sorted.entrySet()) {
                Sym s = e.getValue();
                String type = s.type, value = s.text != null ? s.text : hex(s.value);
                sb.append(String.format("%-37s %-6s %-25s -1  %d %d\r\n", e.getKey(), type, value,
                        a.used.contains(e.getKey()) ? 1 : 0, s.changeable ? 1 : 0));
            }
        }

        static String render(Tlcs900Assembler a) {
            StringBuilder sb = new StringBuilder();
            sb.append("Segment CODE\r\n");
            for (Map.Entry<SrcFile, List<int[]>> e : a.mapData.lines.entrySet()) {
                sb.append("File ").append(e.getKey().display).append("\r\n");
                int n = 0;
                for (int[] r : e.getValue()) {
                    sb.append(String.format("%5d:%08X ", r[0], r[1]));
                    if (++n % 5 == 0) sb.append("\r\n");
                }
                if (n % 5 != 0) sb.append("\r\n");
            }
            sb.append("\r\nSymbols in Segment NOTHING\r\n");
            symbolRows(sb, a, false);
            sb.append("\r\nSymbols in Segment CODE\r\n");
            symbolRows(sb, a, true);
            return sb.toString();
        }
    }

    public static void main(String[] args) throws IOException {
        Tlcs900Assembler a = new Tlcs900Assembler();
        String out = null, map = null, listingFile = null, input = null;
        boolean noMap = false, updateAsm = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-U": a.caseSensitive = true; break;
                case "-i": a.includeDirs.add(Paths.get(args[++i])); break;
                case "-o": out = args[++i]; break;
                case "--map": map = args[++i]; break;
                case "--no-map": noMap = true; break;
                case "--shorten-jumps": a.shortenJumps = true; break;
                case "--update-asm": updateAsm = true; a.shortenJumps = true; break;
                case "--dump-listing": listingFile = args[++i]; break;
                default:
                    if (args[i].startsWith("-")) throw new IllegalArgumentException("unknown option " + args[i]);
                    input = args[i];
            }
        }
        if (input == null) {
            System.err.println("usage: java Tlcs900Assembler [-U] [-i dir]... [--shorten-jumps|--update-asm] [-o out.ngp] [--map out.map] [--no-map] input.asm");
            System.exit(2);
        }
        a.mainPath = Paths.get(input);
        a.mainDisplay = input;
        String base = input.replaceAll("\\.[^.\\\\/]*$", "");
        if (out == null) out = base + ".ngp";
        if (map == null && !noMap) map = base + ".map";
        if (listingFile != null) a.listing = new PrintStream(Files.newOutputStream(Paths.get(listingFile)), false, "ISO-8859-1");
        try {
            a.run(System.err);
        } catch (IllegalStateException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
        if (updateAsm) a.rewriteShortened();
        Files.write(Paths.get(out), a.rom);
        if (map != null) Files.write(Paths.get(map), a.mapText().getBytes(StandardCharsets.ISO_8859_1));
        System.err.printf("%s: %d bytes (0x%06X-0x%06X)%n", out, a.rom.length, a.image.lo, a.image.hi);
    }

    /** Assembles one source file (and its includes) and returns the finished assembler; see {@link #rom()} and {@link #mapText()}. */
    public static Tlcs900Assembler assemble(Path input, String display, boolean caseSensitive, List<Path> includeDirs,
                                            boolean shortenJumps) throws IOException {
        Tlcs900Assembler a = new Tlcs900Assembler();
        a.mainPath = input;
        a.mainDisplay = display;
        a.caseSensitive = caseSensitive;
        a.includeDirs.addAll(includeDirs);
        a.shortenJumps = shortenJumps;
        a.run(null);
        return a;
    }

    /** Runs the fixed-point assembly (plus the short-jump pass); throws {@link IllegalStateException} listing the errors. */
    void run(PrintStream log) throws IOException {
        for (;;) {
            if (listing != null) listing.flush();
            if (!assembleToFixedPoint()) {
                // A jrl beyond +-32 KB (a huge inlined function) becomes an absolute jp.
                if (shortenJumps && !overflowJrl.isEmpty() && errors.size() == overflowJrl.size()) {
                    int widened = 0;
                    for (Stmt s : overflowJrl) {
                        if (!s.longJp) { s.longJp = true; widened++; }
                    }
                    if (widened > 0) {
                        longJpTotal += widened;
                        if (log != null) log.println("[long-jumps] widened " + widened + " jump(s) to jp");
                        havePrev = false;
                        continue;
                    }
                }
                StringBuilder sb = new StringBuilder();
                for (String e : errors) sb.append("error: ").append(e).append('\n');
                throw new IllegalStateException(sb.toString().stripTrailing());
            }
            if (!shortenJumps) break;
            int changed = shortenPass();
            shortenedTotal += changed;
            if (log != null) log.println("[short-jumps] shortened " + changed + " jump(s)");
            if (changed == 0) break;
        }
        rom = image.toBytes();
        if (listing != null) { listing.print(listingBuf); listing.flush(); }
    }

    int shortenedTotal;
    int longJpTotal;

    /** The assembled cartridge image, as written by {@code p2bin -r $-$}: lowest to highest written address, gaps 0xFF. */
    public byte[] rom() { return rom; }

    /** The {@code asl -g map} debug map for the assembled program (CRLF line endings). */
    public String mapText() { return MapWriter.render(this); }

    /**
     * Assembles {@code dir/name.asm} and writes {@code dir/name.bin}: the same bytes as running
     * {@code asl name.asm} followed by {@code p2bin -r $-$ name.p name.bin}.
     */
    public static byte[] assembleBin(Path dir, String name) throws IOException {
        Tlcs900Assembler a = assemble(dir.resolve(name + ".asm"), name + ".asm", false, List.of(), false);
        Files.write(dir.resolve(name + ".bin"), a.rom());
        return a.rom();
    }

    /** Number of {@code jrl} instructions converted to {@code jr}. */
    public int shortenedJumps() { return shortenedTotal; }

    void rewriteShortened() throws IOException {
        Map<SrcFile, Set<Integer>> byFile = new HashMap<>();
        Map<SrcFile, Set<Integer>> widened = new HashMap<>();
        for (SrcFile f : files.values()) {
            if (f.stmts == null) continue;
            for (Stmt s : f.stmts) {
                if (s != null && s.shortJr) byFile.computeIfAbsent(f, k -> new HashSet<>()).add(s.line - 1);
                if (s != null && s.longJp) widened.computeIfAbsent(f, k -> new HashSet<>()).add(s.line - 1);
            }
        }
        Set<SrcFile> touched = new HashSet<>(byFile.keySet());
        touched.addAll(widened.keySet());
        for (SrcFile f : touched) {
            String[] lines = f.lines.clone();
            for (int idx : byFile.getOrDefault(f, Set.of()))
                lines[idx] = lines[idx].replaceFirst("^(\\s*(?:\\S+:)?\\s*)(?i:jrl)(\\s+)", "$1jr$2");
            for (int idx : widened.getOrDefault(f, Set.of()))
                lines[idx] = lines[idx].replaceFirst("^(\\s*(?:\\S+:)?\\s*)(?i:jrl)(\\s+)", "$1jp$2");
            Files.writeString(f.path, String.join("\n", lines) + "\n", StandardCharsets.ISO_8859_1);
        }
    }
}

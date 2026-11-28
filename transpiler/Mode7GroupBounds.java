import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Project-specific, fail-closed specialization; never a generic ASM pass. */
public final class Mode7GroupBounds {
    static final String MARKER = "; mode7-group-bounds: validated-v1";
    static final String FIXTURE = "fixtures/mode7_update_allocated.asm";
    record Result(String text, String reason) {}
    private Mode7GroupBounds() {}

    static String canonical(String text) {
        var lines = new ArrayList<String>();
        for (String line : text.split("\\R")) {
            String code = line.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (!code.isEmpty()) lines.add(code.replaceAll("\\s+", " ").replace("jrl ", "jr "));
        }
        return String.join("\n", lines);
    }

    static Result specialize(String text, String expected) {
        if (text.contains(MARKER)) return new Result(text, "already specialized");
        if (text.lines().noneMatch(line -> line.equals("; register-bank-abi: current=0")))
            return new Result(text, "missing current-bank ABI");
        Matcher entries = Pattern.compile("(?m)^_update:\\s*$").matcher(text);
        if (!entries.find()) return new Result(text, "missing or ambiguous update entry");
        int entryStart = entries.start(), start = entries.end();
        if (entries.find()) return new Result(text, "missing or ambiguous update entry");
        String fence = "; experimental-register-function-end update";
        int end = text.indexOf(fence, start);
        if (end < 0) return new Result(text, "missing allocator fence");
        end += fence.length();
        String function = text.substring(start, end);
        if (function.lines().noneMatch(line -> line.equals("; function-abi: return=void clobbers=xwa,xhl")))
            return new Result(text, "missing void scratch ABI");
        if (!canonical(function).equals(canonical(expected)))
            return new Result(text, "allocated update differs from validated fixture");
        String outside = text.substring(0, entryStart) + text.substring(end);
        outside = String.join("\n", outside.lines().map(line -> line.split(";", 2)[0]).toList());
        Matcher labels = Pattern.compile("(?m)^\\s*([.][\\w.$]+):").matcher(function);
        while (labels.find()) if (Pattern.compile("(?<![\\w.$])" + Pattern.quote(labels.group(1)) + "(?![\\w.$])",
                Pattern.CASE_INSENSITIVE).matcher(outside).find())
            return new Result(text, "external entry into private update CFG");
        if (text.toLowerCase(Locale.ROOT).contains(".lmode7gb_")) return new Result(text, "specialization label collision");
        int head = function.indexOf(".Lbb_update_alloc_69:\n");
        int tail = function.indexOf(".Lbb_update_alloc_exit:\n", Math.max(head, 0));
        if (head < 0 || tail < 0) return new Result(text, "unsupported allocator label formatting");
        String body = function.substring(head, tail);
        if (Pattern.compile("\\b(?:xsp|call|calr|push|pop|rfp|sr)\\b").matcher(canonical(body)).find())
            return new Result(text, "stack/call/bank barrier inside allocated pixel loop");
        body = body.replace("\tjrl ", "\tjr ");
        Pattern pixels = Pattern.compile("\\tld (de|ix), qbc\\n\\tor \\1, qhl\\n\\tcp \\1, 2\\n\\tjr C, ([.\\w]+)\\n"
            + "(?:[.\\w]+:\\n)?\\t(?:ld xde, 3|or xde, 3)\\n\\tjr ([.\\w]+)\\n\\2:\\n");
        Matcher match = pixels.matcher(body); int count = 0; StringBuffer fastBuffer = new StringBuffer();
        while (match.find()) { count++; match.appendReplacement(fastBuffer, Matcher.quoteReplacement(match.group(2) + ":\n")); }
        match.appendTail(fastBuffer);
        if (count != 8) return new Result(text, "pixel windows do not match");
        String fast = fastBuffer.toString().replace(".Lbb_update_alloc_", ".Lmode7gb_fast_")
            .replace("jr C, .Lmode7gb_fast_69", "jrl C, .Lmode7gb_guard");
        String slow = body.replace(".Lbb_update_alloc_", ".Lmode7gb_slow_")
            .replace("jr C, .Lmode7gb_slow_69", "jrl C, .Lmode7gb_guard");
        slow = slow.replaceFirst(Pattern.quote("\tld xde, 3\n"),
            Matcher.quoteReplacement(".Lmode7gb_first_out:\n\tld xde, 3\n"));
        String setup = """

            \tpush xwa2
            \tpush xbc2
            \tld xwa, xbc1
            \tadd xwa, 18724
            \tcp xwa, 37449
            \tjrl NC, .Lbb_update_alloc_69
            \tld xwa, xhl1
            \tadd xwa, 18724
            \tcp xwa, 37449
            \tjrl NC, .Lbb_update_alloc_69
            \tld xwa, xbc1
            \tsla 3, xwa
            \tsub xwa, xbc1
            \tld xwa2, xwa
            \tld xwa, xhl1
            \tsla 3, xwa
            \tsub xwa, xhl1
            \tld xbc2, xwa
            .Lmode7gb_guard:
            \tld ix, qbc
            \tor ix, qhl
            \tcp ix, 2
            \tjrl NC, .Lmode7gb_first_out
            \tld xix, xhl
            \tadd xix, xwa2
            \tld xiz, xbc
            \tadd xiz, xbc2
            \tor xix, xiz
            \tcp xix, 020000h
            \tjrl C, .Lmode7gb_fast_69
            \tjrl .Lmode7gb_slow_77
            """;
        String jump = "\tjrl .Lbb_update_alloc_exit\n";
        function = function.substring(0, head) + MARKER + setup + slow + jump + fast + jump + body + function.substring(tail);
        function = function.replaceFirst(Pattern.quote(".Lbb_update_alloc_exit:\n"),
            Matcher.quoteReplacement(".Lbb_update_alloc_exit:\n\tpop xbc2\n\tpop xwa2\n"));
        function = function.replaceAll("(?m)^(\\s*)jr ", "$1jrl ");
        return new Result(text.substring(0, start) + function + text.substring(end), "specialized eight-pixel loop");
    }

    static Path fixturePath() throws Exception {
        Path classes = Path.of(Mode7GroupBounds.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return classes.resolve(FIXTURE);
    }

    public static void main(String[] args) throws Exception {
        Path assembly = null, fixture = fixturePath(); boolean requireMatch = false;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--require-match")) requireMatch = true;
            else if (args[i].equals("--fixture")) {
                if (++i == args.length) throw new IllegalArgumentException("Missing fixture path");
                fixture = Path.of(args[i]);
            } else if (args[i].startsWith("--") || assembly != null) throw new IllegalArgumentException("Unexpected argument: " + args[i]);
            else assembly = Path.of(args[i]);
        }
        if (assembly == null) throw new IllegalArgumentException("assembly [--require-match] [--fixture path] required");
        String before = Files.readString(assembly);
        Result result = specialize(before, Files.readString(fixture));
        System.out.println("[MODE7 group bounds] " + result.reason());
        if (requireMatch && !result.text().contains(MARKER)) throw new IllegalArgumentException("Current output is unsupported: " + result.reason());
        if (!before.equals(result.text())) Files.writeString(assembly, result.text());
    }
}
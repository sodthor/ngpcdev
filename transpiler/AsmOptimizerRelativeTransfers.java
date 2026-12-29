import java.util.*;
import java.util.regex.*;

/** Final local relative-transfer selection with opaque/section barriers. */
final class AsmOptimizerRelativeTransfers {
    private static final String SYMBOL="[A-Za-z_.$][\\w.$]*";
    private static final String COND="(?:z|nz|c|nc|eq|ne|lt|le|gt|ge|ult|ule|ugt|uge|ov|nov|mi|pl|p|m|pe|po|t)";
    private static final Pattern EXTENDED_REG=Pattern.compile(
            "\\b(?:q(?:wa|bc|de|hl|ix|iy|iz|sp|w|a|b|c|d|e|h|l|i[xyz][hl])|r(?:x?(?:wa|bc|de|hl)|[wabcdehl])[0-3]|x?(?:wa|bc|de|hl)[0-3]|i[xyz][hl])\\b");
    private static final Pattern SIMPLE_REG8=Pattern.compile("[wabcdehl]");
    private static final Pattern SIMPLE_REG16=Pattern.compile("wa|bc|de|hl|ix|iy|iz|sp");
    private static final Pattern SIMPLE_REG32=Pattern.compile("x(?:wa|bc|de|hl|ix|iy|iz|sp)");
    private static final Pattern PUSH_SINGLE=Pattern.compile("x?(?:wa|bc|de|hl|ix|iy|iz)|sr|f");
    private static final Pattern BARE_MEM=Pattern.compile("\\(x(?:wa|bc|de|hl|ix|iy|iz|sp)\\)");
    private static final Pattern AUTO_MEM=Pattern.compile("\\((?:-x(?:wa|bc|de|hl|ix|iy|iz|sp)|x(?:wa|bc|de|hl|ix|iy|iz|sp)\\+)\\)");
    private static final Pattern DISP_MEM=Pattern.compile("\\(x(?:wa|bc|de|hl|ix|iy|iz|sp)([+-])([^()]+)\\)");
    private static final Pattern ABS_MEM=Pattern.compile("\\(([^()]+)\\)");

    private record Line(String code,String instruction,String label) {}

    private static Line parse(String raw) {
        String c=AsmPatterns.stripComment(raw).replaceAll("\\s+"," ").replaceAll("\\s*,\\s*",", ");
        Matcher label=Pattern.compile("^("+SYMBOL+"):(.*)$").matcher(c);
        return label.matches()?new Line(c,label.group(2).strip(),label.group(1)):new Line(c,c,null);
    }

    /** Conservative upper bound on TLCS-900H memory prefix bytes (1..4). */
    private static int memPrefixBytes(String expr) {
        String s=expr.replaceAll("\\s+","");
        if(BARE_MEM.matcher(s).matches())return 1;
        if(AUTO_MEM.matcher(s).matches())return 2;
        Matcher disp=DISP_MEM.matcher(s);
        if(disp.matches()) {
            String off=disp.group(2);
            var imm=AsmOptimizer.parseAsmImmediate(off);
            if(imm.isPresent()) {
                long v=disp.group(1).equals("-")?-imm.getAsLong():imm.getAsLong();
                if(v>=-128&&v<=127)return 2;
            }
            return 4;
        }
        Matcher abs=ABS_MEM.matcher(s);
        if(abs.matches()) {
            var imm=AsmOptimizer.parseAsmImmediate(abs.group(1));
            if(imm.isPresent()&&imm.getAsLong()>=0&&imm.getAsLong()<0xFFFF)return 3;
        }
        return 4;
    }

    private static int memPrefixIn(String insn) {
        int open=insn.indexOf('('),close=insn.lastIndexOf(')');
        if(open<0||close<=open)return 4;
        return memPrefixBytes(insn.substring(open,close+1));
    }

    /** Strictly conservative upper bound on encoded bytes for a single assembly line,
     *  or -1 for section/include/org/unknown barriers whose layout cannot be bounded. */
    static int instructionBytes(String raw) {
        if(raw.strip().startsWith(";@cc900-block"))return -1;
        Line line=parse(raw);
        String c=line.instruction().toLowerCase(Locale.ROOT);
        if(c.isEmpty())return 0;
        if(c.startsWith("$maximum")||c.matches("(?:public|extern|module|cpu|maxmode|end)\\b.*")
                ||c.matches(SYMBOL+" (?:equ|eval) .+")
                ||c.matches("(?:ramdb|ramdw|ramdd|rambuf)\\b.*"))return 0;
        Matcher align=Pattern.compile("align (\\S+)").matcher(c);
        if(align.matches()) {
            var n=AsmOptimizer.parseAsmImmediate(align.group(1));
            return n.isPresent()&&n.getAsLong()>0&&n.getAsLong()<=65536?(int)n.getAsLong()-1:-1;
        }
        Matcher data=Pattern.compile("^(db|dw|dd) (.+)$").matcher(c);
        if(data.matches()) {
            String rest=data.group(2);
            if(rest.contains("\"")||rest.contains("'")||rest.contains("dup"))return -1;
            int elem=data.group(1).equals("db")?1:data.group(1).equals("dw")?2:4;
            return rest.split(",").length*elem;
        }
        if(c.matches("(?:ret|reti|nop|halt|rcf|scf|ccf|zcf|incf|decf|di)"))return 1;
        if(c.equals("ei")||c.matches("ei .+")||c.matches("ret .+"))return 2;
        if(c.startsWith("jr "))return 2;
        if(c.startsWith("jrl ")||c.matches("calr "+SYMBOL)||c.startsWith("retd "))return 3;
        boolean ext=EXTENDED_REG.matcher(c).find();
        if(c.startsWith("djnz "))return ext?4:3;
        if(c.startsWith("callh "))return 8;
        if(c.matches("(?:call|jp) "+SYMBOL))return 4;
        if(c.matches("(?:call|jp) .+"))return 6;
        AsmPatterns.Instruction n=AsmPatterns.parse(c);
        String op=n.op();
        if(op.matches("push|pop")) {
            if(c.contains("("))return memPrefixIn(c)+2;
            if(!ext&&PUSH_SINGLE.matcher(n.left()).matches())return 1;
            if(!ext&&n.left().matches("(?:x?sp|af|[wabcdehl])"))return 2;
            return ext?3:5;
        }
        if(op.equals("pushw"))return 3;
        if(op.matches("ldir[bw]?|lddr[bw]?|ldi[bw]?|ldd[bw]?|cpir|cpdr|cpi|cpd"))return 3;
        if(op.equals("lda")) {
            String rhs=n.right().replaceAll("\\s+","");
            int prefix=memPrefixBytes(rhs.startsWith("(")?rhs:"("+rhs+")");
            return prefix+(ext?2:1);
        }
        if(op.matches("(?:ld|add|sub|cp|and|or|xor)b"))return memPrefixIn(c)+2;
        if(op.matches("(?:ld|add|sub|cp|and|or|xor)w"))return memPrefixIn(c)+3;
        if(op.matches("(?:inc|dec|rlc|rrc|rl|rr|sla|sra|sll|srl)[bw]"))return memPrefixIn(c)+1;
        if(op.matches("ldl|ldc"))return 8;
        if(op.matches("stcf|ldcf|andcf|orcf|xorcf|tset|mirror|rld|rrd|bs1f|bs1b|mula|link|unlk|minc[124]|mdec[124]|ldf|swi"))return 6;
        if(op.matches("ld|add|sub|adc|sbc|and|or|xor|cp")) {
            boolean regRight=!n.right().isEmpty()&&!AsmPatterns.registerBytes(n.right()).isEmpty();
            if(c.contains("(")) {
                int p=memPrefixIn(c);
                if(n.left().contains("(")&&!regRight)return p+5;
                return p+(ext?2:1);
            }
            if(regRight)return ext?4:2;
            if(op.equals("ld")&&!ext) {
                if(SIMPLE_REG8.matcher(n.left()).matches())return 2;
                if(SIMPLE_REG16.matcher(n.left()).matches())return 3;
                if(SIMPLE_REG32.matcher(n.left()).matches())return 5;
            }
            if(SIMPLE_REG8.matcher(n.left()).matches())return 3;
            if(SIMPLE_REG16.matcher(n.left()).matches())return 4;
            if(SIMPLE_REG32.matcher(n.left()).matches())return 6;
            return n.left().startsWith("x")?7:5;
        }
        if(op.matches("inc|dec"))return c.contains("(")?memPrefixIn(c)+1:(ext?3:2);
        if(op.matches("sla|sra|srl|sll|rlc|rrc|rl|rr|bit|set|res|chg|scc"))return c.contains("(")?memPrefixIn(c)+1:(ext?4:3);
        if(op.matches("extz|exts|neg|cpl|daa|paa"))return c.contains("(")?memPrefixIn(c)+1:(ext?3:2);
        if(op.matches("swap|ex"))return c.contains("(")?memPrefixIn(c)+1:(ext?4:3);
        if(op.matches("mul|muls|div|divs"))return c.contains("(")?memPrefixIn(c)+1:(ext?5:4);
        return -1;
    }

    /** Returns the named section introduced by a section directive, "#org" for org, or null. */
    private static String sectionSwitch(String raw) {
        String c=parse(raw).instruction().toLowerCase(Locale.ROOT);
        Matcher named=Pattern.compile("^("+SYMBOL+") section\\b.*").matcher(c);
        if(named.matches())return named.group(1);
        Matcher anon=Pattern.compile("^section ("+SYMBOL+").*").matcher(c);
        if(anon.matches())return anon.group(1);
        if(c.startsWith("org "))return "#org";
        return null;
    }

    private static long distance(int from,int target,int newLength,String[] secName,
            Map<String,long[]> secSums,Map<String,int[]> secOpaque) {
        if(!secName[from].equals(secName[target]))return -1;
        String sec=secName[from];
        long[] sums=secSums.get(sec);int[] opaque=secOpaque.get(sec);
        int first=target<=from?target:from+1,end=target<=from?from:target;
        if(opaque[end]!=opaque[first])return -1;
        return sums[end]-sums[first]+(target<=from?newLength:0);
    }

    /** Compute per-line shrink permission. Shrinking is monotone inside contiguous
     *  same-section spans without alignment. Unresolved/cross-section relative
     *  transfers conservatively leave the module unchanged. */
    private static boolean[] allowedShrink(List<Line> parsed,String[] secName,Map<String,Integer> labels,
            Set<String> duplicates,Map<String,long[]> secSums,Map<String,int[]> secOpaque,Map<String,int[]> secAlign) {
        boolean[] allowed=new boolean[parsed.size()];
        Arrays.fill(allowed,true);
        Pattern relative=Pattern.compile("(jr|jrl|calr|djnz) (?:.*?, )?("+SYMBOL+")");
        for(int i=0;i<parsed.size();i++) {
            String c=parsed.get(i).instruction().toLowerCase(Locale.ROOT);
            if(!c.matches("(?:jr|jrl|calr|djnz) .+"))continue;
            Matcher branch=relative.matcher(c);if(!branch.matches())return null;
            String target=branch.group(2);Integer at=labels.get(target);
            if(at==null||duplicates.contains(target))return null;
            if(!secName[i].equals(secName[at]))return null;
            String sec=secName[i];
            int[] opaque=secOpaque.get(sec),alignment=secAlign.get(sec);
            int first=at<=i?at:i+1,end=at<=i?i:at;
            if(opaque[end]!=opaque[first]) {
                for(int k=0;k<=Math.max(i,at);k++)if(secName[k].equals(sec))allowed[k]=false;
                continue;
            }
            if(alignment[end]==alignment[first])continue;
            boolean shortBranch=branch.group(1).matches("jr|djnz");
            int length=branch.group(1).equals("jr")?2:branch.group(1).equals("djnz")?(EXTENDED_REG.matcher(c).find()?4:3):3;
            long bound=distance(i,at,length,secName,secSums,secOpaque);
            int limit=shortBranch?(at<=i?128:127):(at<=i?32768:32767);
            if(bound<0||bound>limit) {
                for(int k=0;k<end;k++)if(secName[k].equals(sec))allowed[k]=false;
            }
        }
        return allowed;
    }

    /** Guard against fixed-stride unlabeled jump tables (2+ adjacent unconditional JPs). */
    private static boolean inUnlabeledJpTable(List<Line> parsed,int index) {
        Pattern uncondJp=Pattern.compile("jp "+SYMBOL,Pattern.CASE_INSENSITIVE);
        if(parsed.get(index).label()!=null||!uncondJp.matcher(parsed.get(index).instruction()).matches())return false;
        for(int k=index-1;k>=0;k--) {
            Line l=parsed.get(k);
            if(l.code().isEmpty())continue;
            if(l.label()==null&&uncondJp.matcher(l.instruction()).matches())return true;
            break;
        }
        for(int k=index+1;k<parsed.size();k++) {
            Line l=parsed.get(k);
            if(l.code().isEmpty())continue;
            if(l.label()==null&&uncondJp.matcher(l.instruction()).matches())return true;
            break;
        }
        return false;
    }

    static List<String> fold(List<String> lines) { return fold(lines,Map.of(),true,true,true); }
    static List<String> fold(List<String> lines,Map<String,String> verbatim) { return fold(lines,verbatim,true,true,true); }
    static List<String> calls(List<String> lines) { return fold(lines,Map.of(),false,true,false); }

    private static List<String> fold(List<String> lines,Map<String,String> verbatim,boolean jumps,boolean calls,boolean absJumps) {
        List<String> out=new ArrayList<>(lines);
        Pattern jrlSplit=Pattern.compile("jrl (?:("+COND+"), )?("+SYMBOL+")",Pattern.CASE_INSENSITIVE);
        Pattern jpSplit=Pattern.compile("jp (?:("+COND+"), )?("+SYMBOL+")",Pattern.CASE_INSENSITIVE);
        Pattern callPat=Pattern.compile("(?:call|callh) ("+SYMBOL+")",Pattern.CASE_INSENSITIVE);
        for(;;) {
            int n=out.size();
            List<Line> parsed=new ArrayList<>(n);
            Map<String,Integer> labels=new HashMap<>();Set<String> duplicates=new HashSet<>();
            String[] secName=new String[n];
            int[] lineBytes=new int[n];
            boolean[] lineAlign=new boolean[n];
            Set<String> allSections=new LinkedHashSet<>();
            String curSec="#default";int orgSeq=0;
            for(int i=0;i<n;i++) {
                String resolved=verbatim.getOrDefault(out.get(i),out.get(i));
                String sw=sectionSwitch(resolved);
                if(sw!=null) {
                    curSec=sw.equals("#org")?"#org_"+(orgSeq++):sw;
                    String rl=resolved.toLowerCase(Locale.ROOT);
                    lineBytes[i]=(rl.contains("align=")&&!rl.contains("align=1,1"))?-1:0;
                } else {
                    lineBytes[i]=instructionBytes(resolved);
                }
                secName[i]=curSec;allSections.add(curSec);
                Line line=parse(resolved);parsed.add(line);
                if(line.label()!=null&&labels.put(line.label().toLowerCase(Locale.ROOT),i)!=null)
                    duplicates.add(line.label().toLowerCase(Locale.ROOT));
                lineAlign[i]=line.instruction().toLowerCase(Locale.ROOT).startsWith("align ");
            }
            Map<String,long[]> secSums=new HashMap<>();
            Map<String,int[]> secOpaque=new HashMap<>(),secAlign=new HashMap<>();
            for(String sec:allSections) {
                long[] sums=new long[n+1];int[] opaque=new int[n+1],align=new int[n+1];
                for(int i=0;i<n;i++) {
                    boolean in=secName[i].equals(sec);
                    sums[i+1]=sums[i]+(in?Math.max(lineBytes[i],0):0);
                    opaque[i+1]=opaque[i]+(in&&lineBytes[i]<0?1:0);
                    align[i+1]=align[i]+(in&&lineAlign[i]?1:0);
                }
                secSums.put(sec,sums);secOpaque.put(sec,opaque);secAlign.put(sec,align);
            }
            boolean[] allowed=allowedShrink(parsed,secName,labels,duplicates,secSums,secOpaque,secAlign);
            if(allowed==null)return out;
            boolean changed=false;
            for(int i=0;i<n;i++) {
                if(!allowed[i]||verbatim.containsKey(out.get(i)))continue;
                Line line=parsed.get(i);
                String insn=line.instruction();
                Matcher j=jrlSplit.matcher(insn),p=jpSplit.matcher(insn),c=callPat.matcher(insn);
                String target=null,condition=null,op=null;
                if(jumps&&j.matches()) {
                    target=j.group(2);condition=j.group(1);
                    String key=target.toLowerCase(Locale.ROOT);Integer at=labels.get(key);
                    if(at==null||duplicates.contains(key)||!AsmPatterns.registerBytes(key).isEmpty())continue;
                    long bound=distance(i,at,2,secName,secSums,secOpaque);
                    if(bound>=0&&bound<=(at<=i?128:127))op="jr";
                } else if(absJumps&&p.matches()&&!inUnlabeledJpTable(parsed,i)) {
                    target=p.group(2);condition=p.group(1);
                    String key=target.toLowerCase(Locale.ROOT);Integer at=labels.get(key);
                    if(at==null||duplicates.contains(key)||!AsmPatterns.registerBytes(key).isEmpty())continue;
                    long boundShort=distance(i,at,2,secName,secSums,secOpaque);
                    if(boundShort>=0&&boundShort<=(at<=i?128:127))op="jr";
                    else {
                        long boundLong=distance(i,at,3,secName,secSums,secOpaque);
                        if(boundLong>=0&&boundLong<=(at<=i?32768:32767))op="jrl";
                    }
                } else if(calls&&c.matches()) {
                    target=c.group(1);
                    String key=target.toLowerCase(Locale.ROOT);Integer at=labels.get(key);
                    if(at==null||duplicates.contains(key)||!AsmPatterns.registerBytes(key).isEmpty())continue;
                    long bound=distance(i,at,3,secName,secSums,secOpaque);
                    if(bound>=0&&bound<=(at<=i?32768:32767))op="calr";
                }
                if(op==null)continue;
                String raw=out.get(i);int comment=raw.indexOf(';');
                String indent=raw.substring(0,raw.length()-raw.stripLeading().length());
                out.set(i,indent+(line.label()==null?"":line.label()+":\t")+op+" "
                        +(condition==null?"":condition+", ")+target+(comment<0?"":" "+raw.substring(comment)));
                changed=true;
            }
            if(!changed)return out;
        }
    }
}

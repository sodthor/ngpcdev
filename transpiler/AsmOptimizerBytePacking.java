import java.util.*;
import java.util.regex.*;

/** Bounded late allocation: pack byte-only ordinary homes, then borrow the
 * released full register for private pointer reloads in straight-line regions.
 * A relocated byte home's old save is removed only with stack/flag proofs. */
final class AsmOptimizerBytePacking {
    private AsmOptimizerBytePacking() {}
    private static String core(String raw) { return AsmPatterns.coreLower(raw); }
    private static Pattern token(String name) {
        return Pattern.compile("(?<![\\w.$])" + Pattern.quote(name) + "(?![\\w.$])", Pattern.CASE_INSENSITIVE);
    }
    record Context(List<Integer> positions, List<AsmPatterns.Instruction> code,
            int saves, int body, int end, int frame, int privateStart, Map<Integer,Integer> depths) {}
    static Context context(List<String> lines, int start, int end) {
        Context c = contextWithPrivateStart(lines, start, end);
        return (c != null && c.privateStart() == 0) ? c : null;
    }
    static Context contextWithPrivateStart(List<String> lines, int start, int end) {
        var positions=new ArrayList<Integer>();var code=new ArrayList<AsmPatterns.Instruction>();
        for(int i=start+1;i<end;i++) if(!core(lines.get(i)).isEmpty()) {
            positions.add(i);code.add(AsmPatterns.parse(lines.get(i)));
        }
        int saves=0;
        while(saves<code.size()&&code.get(saves).op().equals("push")
                &&!AsmPatterns.registerBytes(code.get(saves).left()).isEmpty())saves++;
        int last=code.size()-1, release=last-saves-1;
        if(saves==0||release<=saves||!code.get(last).equals(new AsmPatterns.Instruction("ret","","")))return null;
        for(int k=0;k<saves;k++)if(!code.get(last-1-k).equals(
                new AsmPatterns.Instruction("pop",code.get(k).left(),"")))return null;
        var allocation=code.get(saves);
        if(!allocation.op().equals("add")||!allocation.left().equals("xsp")
                ||!allocation.right().matches("-\\d+"))return null;
        int frame=Integer.parseInt(allocation.right().substring(1));
        if(!code.get(release).equals(new AsmPatterns.Instruction("add","xsp",Integer.toString(frame))))return null;
        var depths=AsmPatterns.saveRemovalStackDepths(code,saves+1,release);
        if(depths==null||depths.size()!=release-saves-1)return null;
        int privateStart=AsmPatterns.escapedFrameBytes(lines,start,code,positions,saves,release,frame,depths);
        if(privateStart<0)return null;
        int saved=0;for(int k=0;k<saves;k++)saved+=AsmPatterns.registerBytes(code.get(k).left()).size();
        for(int k=saves+1;k<release;k++) {
            Matcher refs=XSP_REF.matcher(core(lines.get(positions.get(k))));
            while(refs.find()) {
                int offset=Integer.parseInt(refs.group(1))-depths.get(k);
                int width=AsmPatterns.stackAccessWidth(code.get(k));
                if(width==0||offset<frame+saved+4&&offset+width>frame)return null;
            }
        }
        return new Context(positions,code,saves,saves+1,release,frame,privateStart,depths);
    }
    private static final Pattern NAME_TOKEN=Pattern.compile("(?<![\\w.$])[a-z][a-z0-9]*(?![\\w.$])");
    private static final Pattern ADDB_SUBB_IMM=Pattern.compile("(?:addb|subb) \\([^)]*\\), (?:[0-9]+|0[0-9a-f]+h)");
    private static final Pattern JUMP_OPS=Pattern.compile("jr|jrl|jp");
    private static final Pattern GLOBAL_LABEL=Pattern.compile("_[\\w.$]+:");
    private static final Pattern XSP_REF=Pattern.compile("\\(xsp\\+(\\d+)\\)");
    /** A byte is never accessed as an alias or implicit wide operand. Calls are
     * checked separately; conditional C is a condition, not a register use. */
    private static boolean byteHome(List<String> lines,Context c,String pair,String used) {
        var bytes=AsmOptimizerQAllocation.lanes("x"+pair);boolean found=false;
        Pattern usedToken=token(used);Set<String> usedBytes=AsmPatterns.registerBytes(used);
        for(int k=c.body();k<c.end();k++) {
            var n=c.code().get(k);String raw=core(lines.get(c.positions().get(k)));
            if(n.op().endsWith(":"))continue;
            if(JUMP_OPS.matcher(n.op()).matches())continue;
            if(n.op().equals("call")) {
                if(!preserves(lines,n.left(),bytes,new HashSet<>()))return false;
                continue;
            }
            if(!AsmPatterns.dataflowInstruction(n,raw)
                    &&!ADDB_SUBB_IMM.matcher(raw).matches())return false;
            var touched=new HashSet<>(AsmPatterns.operandBytes(raw));
            Matcher names=NAME_TOKEN.matcher(raw);
            while(names.find())touched.addAll(AsmOptimizerQAllocation.lanes(names.group()));
            touched.retainAll(bytes);
            if(touched.isEmpty())continue;
            String withoutByte=usedToken.matcher(raw).replaceAll("");
            if(!Collections.disjoint(AsmPatterns.operandBytes(withoutByte),bytes))return false;
            if(!touched.equals(usedBytes)||n.op().matches("mul|muls|div|divs")
                    ||n.left().contains("(")&&usedToken.matcher(n.left()).find()
                    ||n.right().contains("(")&&usedToken.matcher(n.right()).find())return false;
            found=true;
        }
        return found;
    }
    /** Recognize actual mirrored callee saves, not an ABI comment alone.
     *  Backed by memoized per-callee summaries; `visiting` is accepted for compatibility. */
    static boolean preserves(List<String> lines,String target,Set<String> bytes,Set<String> visiting) {
        return AsmOptimizerCalleeSummaries.of(lines).preservesPacked(target,bytes);
    }
    static List<String> run(List<String> lines) {
        var out=new ArrayList<>(lines);
        if(!lines.contains(AsmPatterns.BANK_ZERO_ABI)
                ||!Boolean.parseBoolean(System.getProperty("ngpc.byteHomePacking","true")))return out;
        for(int start=out.size()-1;start>=0;start--) {
            if(!AsmPatterns.isGlobalLabelRaw(out.get(start)))continue;
            int end=start+1;
            while(end<out.size()&&!AsmPatterns.isGlobalLabelRaw(out.get(end))
                    &&!core(out.get(end)).equals("end")&&!out.get(end).startsWith(AsmOptimizer.PROTECTED_END))end++;
            if(out.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            Context c=context(out,start,end);if(c==null)continue;
            // Deterministic pairing; both byte values may be live simultaneously.
            for(String[] mapping:List.of(new String[]{"bc","b","de","e","c"},
                    new String[]{"de","d","bc","c","e"})) {
                String pair=mapping[0],sourcePair=mapping[2],source=mapping[3],dest=mapping[4];
                if(!byteHome(out,c,pair,mapping[1])||!byteHome(out,c,sourcePair,source))continue;
                int save=-1;
                for(int k=0;k<c.saves();k++)if(c.code().get(k).left().equals(sourcePair))save=k;
                if(save<0)continue;
                // Incoming byte values cannot be renamed before their definition.
                if(!definedBeforeReads(c,source))continue;
                for(int k=c.body();k<c.end();k++) {
                    var n=c.code().get(k);if(n.op().matches("jr|jrl|jp|call")||n.op().endsWith(":"))continue;
                    int at=c.positions().get(k);
                    // Register matching is case-insensitive, but symbols need
                    // their original spelling for case-sensitive ASL projects.
                    out.set(at,AsmPatterns.emit(out.get(at),token(source).matcher(
                        out.get(at).split(";",2)[0].strip()).replaceAll(dest)));
                }
                String scratch="x"+sourcePair;
                boolean removeSave=canRemovePackedSave(out,c,start);
                if(removeSave)rebasePackedArguments(out,c);
                promoteRegions(out,c,scratch);
                if(removeSave) {
                    // The renamed body never accesses this family except through
                    // the balanced local saves introduced by promoteRegions.
                    out.set(c.positions().get(save),"\t; removed packed byte-home save");
                    out.set(c.positions().get(c.code().size()-2-save),"\t; removed packed byte-home restore");
                }
                break;
            }
        }
        var flattened=new ArrayList<String>();
        for(String raw:out)flattened.addAll(Arrays.asList(raw.split("\\n",-1)));
        return flattened;
    }
    private static boolean definedBeforeReads(Context c,String source) {
        var labels=new HashMap<String,Integer>();
        for(int k=c.body();k<c.end();k++)if(c.code().get(k).op().endsWith(":"))labels.put(c.code().get(k).op(),k);
        record State(int at,boolean defined){}
        var work=new ArrayDeque<State>();var seen=new HashSet<State>();work.add(new State(c.body(),false));
        while(!work.isEmpty()) {
            var s=work.removeFirst();if(s.at()==c.end()||!seen.add(s))continue;
            if(s.at()<c.body()||s.at()>c.end())return false;
            var n=c.code().get(s.at());boolean defined=s.defined();
            if(!n.op().matches("jr|jrl|jp|call")) {
                boolean write=n.op().equals("ld")&&n.left().equals(source)&&!n.right().equals(source);
                if(token(source).matcher(n.right()).find()||!write&&token(source).matcher(n.left()).find())if(!defined)return false;
                if(write)defined=true;
            }
            if(n.op().matches("jr|jrl|jp")) {
                Integer target=labels.get((n.right().isEmpty()?n.left():n.right())+":");if(target==null)return false;
                work.add(new State(target,defined));if(n.right().isEmpty())continue;
            }
            work.add(new State(s.at()+1,defined));
        }
        return true;
    }
    private static String rebaseLocalSave(String raw) {
        Matcher refs=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(raw.split(";",2)[0]);
        var result=new StringBuffer();
        while(refs.find())refs.appendReplacement(result,"(xsp+"+(Integer.parseInt(refs.group(1))+4)+")");
        refs.appendTail(result);
        int comment=raw.indexOf(';');
        return result+(comment<0?"":raw.substring(comment));
    }
    static boolean canRemovePackedSave(List<String> out,Context c,int start) {
        String function=core(out.get(start)).replaceFirst(":$","");
        if(!AsmPatterns.returnFlagsDeadAtCallers(out,function,true))return false;
        // Removing a save changes the numeric SP during ADD XSP. Its status
        // effects must be killed before observation, including nested arguments.
        for(int k=c.saves();k<=c.end();k++) {
            int at=c.positions().get(k);var n=c.code().get(k);
            if(k<c.end()&&n.op().equals("add")&&n.left().equals("xsp")
                    &&!AsmPatterns.flagsDeadAlongSuccessors(out,at)
                    &&!AsmPatterns.saveFlagsKilledBeforeRead(out,at+1,new HashSet<>()))return false;
            if(n.op().endsWith(":")) {
                String label=n.op().replaceFirst(":$","");
                Pattern ref=token(label);
                long local=c.positions().stream().filter(p->ref.matcher(core(out.get(p))).find()).count();
                long total=AsmOptimizerCalleeSummaries.of(out).tokenLineCount(label.toLowerCase(Locale.ROOT));
                if(local!=total)return false;
            }
        }
        return true;
    }
    private static void rebasePackedArguments(List<String> out,Context c) {
        int saved=0;for(int k=0;k<c.saves();k++)saved+=AsmPatterns.registerBytes(c.code().get(k).left()).size();
        for(int k=c.body();k<c.end();k++) {
            int at=c.positions().get(k),depth=c.depths().get(k);
            Matcher refs=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(out.get(at));var result=new StringBuffer();
            while(refs.find()) {
                int offset=Integer.parseInt(refs.group(1));
                refs.appendReplacement(result,"(xsp+"+(offset-depth>=c.frame()+saved+4?offset-2:offset)+")");
            }
            refs.appendTail(result);out.set(at,result.toString());
        }
    }
    private static int promoteRegions(List<String> out,Context c,String scratch) {
        int count=0;
        for(int k=c.body();k<c.end();k++) {
            int at=c.positions().get(k);var seed=AsmPatterns.parse(out.get(at));
            if(!seed.op().equals("ld")||!AsmPatterns.stackMemory(seed.left())||AsmPatterns.width(seed.right())!=32
                    ||seed.right().equals(scratch)||c.depths().get(k)!=0)continue;
            int offset=Integer.parseInt(seed.left().substring(5,seed.left().length()-1));
            if(offset+4>c.frame())continue;
            var uses=new ArrayList<Integer>();
            for(int j=k+1;j<c.end();j++) {
                int p=c.positions().get(j);String raw=core(out.get(p));var n=AsmPatterns.parse(out.get(p));
                if(!AsmPatterns.dataflowInstruction(n,raw)||n.op().matches("pushw?|pop|mul|muls|div|divs")
                        ||n.left().equals("xsp")||n.right().equals("xsp")
                        ||!Collections.disjoint(AsmPatterns.operandBytes(raw),AsmPatterns.registerBytes(scratch)))break;
                Matcher refs=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(raw);boolean overlap=false;
                while(refs.find()) {
                    int pos=Integer.parseInt(refs.group(1));
                    int width=Math.max(AsmPatterns.registerBytes(n.left()).size(),AsmPatterns.registerBytes(n.right()).size());
                    if(width==0||pos<offset+4&&pos+width>offset)overlap=true;
                }
                if(overlap) {
                    if(!n.equals(new AsmPatterns.Instruction("ld",seed.right(),seed.left())))break;
                    uses.add(p);
                }
            }
            // Local full-register save/restore plus the seed copy must be paid
            // on every region execution. Reject short caches rather than taxing
            // paths that do not use the released register.
            if(uses.size()<5)continue;
            // Retain the memory definition for other blocks/lifetimes. Only the
            // bounded repeated reloads change; no fact crosses a label or call.
            int lastUse=uses.get(uses.size()-1);
            // No labels, branches, calls or stack changes occur inside this
            // interval. Thus every entry executes the push and every exit the
            // pop. Restore immediately after the last copy, before its consumer.
            for(int j=k;j<c.end()&&c.positions().get(j)<=lastUse;j++) {
                int p=c.positions().get(j);out.set(p,rebaseLocalSave(out.get(p)));
            }
            out.set(at,"\tpush "+scratch+"\t; region-local pointer save\n\tld "+scratch+", "+seed.right()+"\n"+out.get(at));
            for(int use:uses)out.set(use,AsmPatterns.emit(out.get(use),"ld "+seed.right()+", "+scratch));
            out.set(lastUse,out.get(lastUse)+"\n\tpop "+scratch+"\t; region-local pointer restore");
            count++;
            // Never allocate a second cache inside an existing cache lifetime.
            while(k+1<c.end()&&c.positions().get(k+1)<=uses.get(uses.size()-1))k++;
        }
        return count;
    }
}
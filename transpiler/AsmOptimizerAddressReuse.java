import java.util.*;

/** Must-available register-indexed symbolic addresses. No guessed memory aliases. */
final class AsmOptimizerAddressReuse {
    private AsmOptimizerAddressReuse() {}
    private static String core(String s) {return s.split(";",2)[0].strip().toLowerCase(Locale.ROOT);}
    private record Expression(String index,String scaled,String pointer,List<String> code) {}
    private static Expression expression(List<String> lines,int at,int end) {
        if(at+3>=end)return null;
        var a=AsmPatterns.parse(lines.get(at));var b=AsmPatterns.parse(lines.get(at+1));
        var c=AsmPatterns.parse(lines.get(at+2));var d=AsmPatterns.parse(lines.get(at+3));
        if(!a.op().equals("ld")||!a.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)(?:[0-2])?")
                ||!a.right().matches("x(?:wa|bc|de|hl|ix|iy|iz)(?:[0-2])?")
                ||AsmPatterns.registerBytes(a.left()).size()!=4||AsmPatterns.registerBytes(a.right()).size()!=4
                ||!Collections.disjoint(AsmPatterns.registerBytes(a.left()),AsmPatterns.registerBytes(a.right()))
                ||!b.op().equals("sla")||!b.right().equals(a.left())||!b.left().matches("[1-9]|1[0-5]")
                ||!c.op().equals("lda")||!c.right().matches("_[\\w.$]+")
                ||!c.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)(?:[0-2])?")||AsmPatterns.registerBytes(c.left()).size()!=4
                ||!Collections.disjoint(AsmPatterns.registerBytes(c.left()),AsmPatterns.registerBytes(a.right()))
                ||!Collections.disjoint(AsmPatterns.registerBytes(c.left()),AsmPatterns.registerBytes(a.left()))
                ||!d.equals(new AsmPatterns.Instruction("add",c.left(),a.left())))return null;
        return new Expression(a.right(),a.left(),c.left(),List.of(core(lines.get(at)),core(lines.get(at+1)),core(lines.get(at+2)),core(lines.get(at+3))));
    }
    static List<String> run(List<String> lines) {
        var out=new ArrayList<>(lines);
        if(!lines.contains(AsmPatterns.BANK_ZERO_ABI))return out;
        for(int start=out.size()-1;start>=0;start--) {
            if(!core(out.get(start)).matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<out.size()&&!core(out.get(end)).matches("_[\\w.$]+:")&&!core(out.get(end)).equals("end"))end++;
            if(out.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var labels=new HashMap<String,Integer>();boolean stable=true;
            for(int k=start+1;k<end;k++) {
                String s=core(out.get(k));
                if(s.matches(".*\\b(?:sr|rfp|f)\\b.*")||s.matches("(?:ldf|incf|decf|ex|exx)\\b.*"))stable=false;
                if(s.endsWith(":"))if(labels.put(s.substring(0,s.length()-1),k)!=null)stable=false;
            }
            if(!stable)continue;
            for(int first=start+1;first+3<end;first++) {
                var seed=expression(out,first,end);if(seed==null)continue;
                for(int second=first+4;second+3<end&&second<first+96;second++) {
                    var reuse=expression(out,second,end);
                    if(reuse==null||!seed.equals(reuse))continue;
                    boolean alternate=false;
                    for(int k=start+1;k<end;k++) {
                        var n=AsmPatterns.parse(out.get(k));
                        if(!n.op().matches("jr|jrl|jp"))continue;
                        Integer target=labels.get(n.right().isEmpty()?n.left():n.right());
                        if(target!=null&&(target>first&&target<=first+3||target>second&&target<=second+3))alternate=true;
                    }
                    if(alternate)continue;
                    if(!AsmPatterns.flagsDeadAlongSuccessors(out,second+3)
                            ||!AsmPatterns.lanesDeadAfterInFunction(out,second+3,AsmPatterns.registerBytes(seed.scaled())))continue;
                    String cache=null;
                    for(String reg:List.of("xbc","xde","xix","xiy","xiz","xbc1","xde1","xhl1","xwa1","xbc2","xde2","xhl2","xwa2")) {
                        Set<String> lanes=AsmPatterns.registerBytes(reg);
                        if(!Collections.disjoint(lanes,AsmPatterns.operandBytes(String.join(" ",seed.code())))
                                ||!AsmPatterns.lanesDeadAfterInFunction(out,second+3,lanes))continue;
                        boolean safe=true;
                        for(int k=first+4;k<second;k++) {
                            String s=core(out.get(k));var n=AsmPatterns.parse(s);
                            if(s.isEmpty()||s.endsWith(":"))continue;
                            if(n.op().matches("jr|jrl|jp")) {
                                Integer target=labels.get(n.right().isEmpty()?n.left():n.right());
                                if(target==null||target<first+4||target>second) {safe=false;break;}
                                continue;
                            }
                            if(!AsmPatterns.dataflowInstruction(n,s)||n.op().matches("pushw?|pop|mul|muls|div|divs")
                                    ||!Collections.disjoint(AsmPatterns.operandBytes(s),lanes)) {safe=false;break;}
                            // An index value is invalidated by any overlapping write.
                            Set<String> written=n.op().matches("cp|bit|nop")?Set.of():
                                n.op().matches("inc|dec|sla|sra|srl|scc")?AsmPatterns.registerBytes(n.right()):AsmPatterns.registerBytes(n.left());
                            if(!Collections.disjoint(written,AsmPatterns.registerBytes(seed.index()))) {safe=false;break;}
                        }
                        if(safe&&mustReachSeed(out,start+1,second,first+3,labels,new HashSet<>(),new int[]{2000})) {cache=reg;break;}
                    }
                    if(cache==null)continue;
                    out.set(first+3,out.get(first+3)+"\n\tld "+cache+", "+seed.pointer()+"\t; cached symbolic address");
                    out.set(second,AsmPatterns.emit(out.get(second),"ld "+seed.pointer()+", "+cache));
                    for(int k=second+1;k<=second+3;k++)out.set(k,AsmPatterns.emit(out.get(k),"; reused symbolic address"));
                    first=second+3;break;
                }
            }
        }
        var flat=new ArrayList<String>();for(String s:out)flat.addAll(Arrays.asList(s.split("\n",-1)));
        return guardedRegisterReuse(guardedByteIndexReuse(flat));
    }
    /** Register-resident guarded cache. Initialization must dominate both
     * expressions; disposable register lanes avoid any new saves or frame. */
    static List<String> guardedRegisterReuse(List<String> lines) {
        var out=new ArrayList<>(lines);
        if(!Boolean.parseBoolean(System.getProperty("ngpc.registerGuardedAddressReuse","false"))
                ||!lines.contains(AsmPatterns.BANK_ZERO_ABI))return out;
        for(int start=out.size()-1;start>=0;start--) {
            if(!core(out.get(start)).matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<out.size()&&!core(out.get(end)).matches("_[\\w.$]+:")&&!core(out.get(end)).equals("end"))end++;
            if(out.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var c=AsmOptimizerBytePacking.context(out,start,end);if(c==null)continue;
            boolean borrow=Boolean.parseBoolean(System.getProperty("ngpc.borrowGuardedAddressHomes","false"))
                &&AsmOptimizerBytePacking.canRemovePackedSave(out,c,start);
            var labels=new HashMap<String,Integer>();boolean stable=true;
            for(int k=c.body();k<c.end();k++) {
                String s=core(out.get(c.positions().get(k)));
                if(s.matches(".*\\b(?:sr|rfp|f)\\b.*")||s.matches("(?:ldf|incf|decf|ex|exx)\\b.*"))stable=false;
                if(s.endsWith(":"))if(labels.put(s.substring(0,s.length()-1),k)!=null)stable=false;
            }
            if(!stable)continue;
            boolean applied=false;
            for(int first=c.body();first+8<c.end()&&!applied;first++) {
                var seed=byteExpression(out,c,first);if(seed==null)continue;
                for(int second=first+9;second+8<c.end()&&second<first+160&&!applied;second++) {
                    if(!seed.equals(byteExpression(out,c,second)))continue;
                    int last=c.positions().get(second+8);
                    if(!AsmPatterns.flagsDeadAlongSuccessors(out,last)
                            ||!AsmPatterns.lanesDeadAfterInFunction(out,last,AsmPatterns.registerBytes("xwa")))continue;
                    for(int init=first;init>=c.body()&&init>=first-24&&!applied;init--) {
                        if(core(out.get(c.positions().get(init))).endsWith(":"))continue;
                        if(!dominates(c,labels,init,first)||!dominates(c,labels,init,second))continue;
                        for(String key:List.of("ix","iy","iz","bc","de","rbc1","rde1","rhl1","rwa1","rbc2","rde2","rhl2","rwa2")) {
                            Set<String> keyLanes=AsmPatterns.registerBytes(key);
                            if(!Collections.disjoint(keyLanes,AsmPatterns.operandBytes(String.join(" ",seed)))
                                    ||!guardHomeDead(out,c,c.positions().get(init)-1,key,borrow))continue;
                            for(String cache:List.of("xbc","xde","xix","xiy","xiz","xbc1","xde1","xhl1","xwa1","xbc2","xde2","xhl2","xwa2")) {
                                var lanes=new HashSet<>(keyLanes);var cacheLanes=AsmPatterns.registerBytes(cache);
                                if(!Collections.disjoint(cacheLanes,keyLanes)
                                        ||!Collections.disjoint(cacheLanes,AsmPatterns.operandBytes(String.join(" ",seed)))
                                        ||!guardHomeDead(out,c,c.positions().get(init)-1,cache,borrow)
                                        ||!guardHomeDead(out,c,last,cache,borrow))continue;
                                lanes.addAll(cacheLanes);boolean safe=true;
                                for(int k=init;k<second;k++) {
                                    String s=core(out.get(c.positions().get(k)));var n=AsmPatterns.parse(s);
                                    if(s.isEmpty()||s.endsWith(":"))continue;
                                    if(n.op().matches("jr|jrl|jp")) {
                                        Integer target=labels.get(n.right().isEmpty()?n.left():n.right());
                                        // An exit cannot reach reuse again without
                                        // reinitialization, as dominance proves.
                                        if(target==null) {safe=false;break;}
                                        continue;
                                    }
                                    if(!Collections.disjoint(AsmPatterns.operandBytes(s),lanes)) {safe=false;break;}
                                    if(n.op().equals("ldirw")&&s.equals("ldirw (xde+), (xhl+)"))continue;
                                    if(!AsmPatterns.dataflowInstruction(n,s)||n.op().matches("mul|muls|div|divs")) {safe=false;break;}
                                }
                                if(!safe)continue;
                                // Reject transfers entering either expression in
                                // its middle, or entering the cache region from
                                // outside without first executing initialization.
                                for(int k=c.body();k<c.end();k++) {
                                    var n=c.code().get(k);if(!n.op().matches("jr|jrl|jp"))continue;
                                    Integer target=labels.get(n.right().isEmpty()?n.left():n.right());
                                    if(target==null||target>first&&target<=first+8||target>second&&target<=second+8
                                            ||(k<init||k>second+8)&&target>init&&target<=second) {safe=false;break;}
                                }
                                if(!safe)continue;
                                String miss=".Lasm_register_address_miss_"+last,done=".Lasm_register_address_done_"+last;
                                String all=String.join("\n",out);while(all.contains(miss)||all.contains(done)){miss+="_";done+="_";}
                                if(borrow)borrowGuardHomes(out,c,key,cache);
                                int at=c.positions().get(init);
                                out.set(at,"\tld "+key+", 256\t; invalid register address key\n"+out.get(at));
                                at=c.positions().get(first+1);out.set(at,out.get(at)+"\n\tld "+key+", wa\t; register address key");
                                at=c.positions().get(first+8);out.set(at,out.get(at)+"\n\tld "+cache+", xhl\t; register address cache");
                                at=c.positions().get(second+1);out.set(at,out.get(at)+"\n\tcp wa, "+key+"\n\tjrl NZ, "+miss
                                    +"\n\tld xhl, "+cache+"\n\tjrl "+done+"\n"+miss+":");
                                out.set(last,out.get(last)+"\n"+done+":");
                                applied=true;break;
                            }
                            if(applied)break;
                        }
                    }
                }
            }
        }
        var flat=new ArrayList<String>();for(String s:out)flat.addAll(Arrays.asList(s.split("\n",-1)));
        return flat;
    }
    /** A mirrored restore kills the borrowed value at the frame exit, but must
     * not hide any earlier read on any successor (including exits before reuse). */
    private static boolean guardHomeDead(List<String> lines,AsmOptimizerBytePacking.Context c,int last,String reg,boolean borrow) {
        if(!borrow)return AsmPatterns.lanesDeadAfterInFunction(lines,last,AsmPatterns.registerBytes(reg));
        var proof=new ArrayList<>(lines);
        proof.set(c.positions().get(c.end()),"\tpop "+reg);
        Set<String> blockLanes=new HashSet<>();
        for(String name:List.of("xde","xhl","bc"))blockLanes.addAll(AsmPatterns.registerBytes(name));
        if(Collections.disjoint(AsmPatterns.registerBytes(reg),blockLanes))
            for(int k=c.body();k<c.end();k++) {
                int at=c.positions().get(k);
                if(core(proof.get(at)).equals("ldirw (xde+), (xhl+)"))proof.set(at,"\tnop");
            }
        for(int k=c.body();k<c.end();k++) {
            int at=c.positions().get(k);var n=AsmPatterns.parse(proof.get(at));
            if(n.op().matches("addb|subb")&&n.left().matches("\\(_[\\w.$]+\\)")
                    &&AsmOptimizer.parseAsmImmediate(n.right()).isPresent())proof.set(at,"\tnop");
            // A mirrored save is not a semantic read of the caller value if
            // the body and every nested callee never observe those lanes.
            if(n.op().equals("call")&&calleeDoesNotObserve(lines,n.left(),AsmPatterns.registerBytes(reg),new HashSet<>()))
                proof.set(at,"\tnop");
        }
        return AsmPatterns.lanesDeadAfterInFunction(proof,last,AsmPatterns.registerBytes(reg));
    }
    static boolean calleeDoesNotObserve(List<String> lines,String target,Set<String> lanes,Set<String> visiting) {
        if(!target.matches("_[\\w.$]+")||visiting.size()>24||!visiting.add(target))return false;
        int start=-1,end=lines.size();
        for(int i=0;i<lines.size();i++) {
            String s=core(lines.get(i));
            if(s.equals(target+":")) {if(start>=0)return false;start=i;}
            else if(start>=0&&s.matches("_[\\w.$]+:")){end=i;break;}
        }
        if(start<0||!AsmPatterns.frameAddressUnescaped(lines,start))return false;
        var code=new ArrayList<String>();
        for(int i=start+1;i<end;i++)if(!core(lines.get(i)).isEmpty())code.add(core(lines.get(i)));
        if(code.isEmpty()||!code.get(code.size()-1).equals("ret"))return false;
        var parsed=new ArrayList<AsmPatterns.Instruction>();for(String s:code)parsed.add(AsmPatterns.parse(s));
        var depths=AsmPatterns.saveRemovalStackDepths(parsed,0,parsed.size()-1);
        if(depths==null)return false;
        int saves=0,last=code.size()-1;
        while(saves<last&&parsed.get(saves).op().equals("push")&&!AsmPatterns.registerBytes(parsed.get(saves).left()).isEmpty())saves++;
        for(int k=0;k<saves;k++)if(!parsed.get(last-1-k).equals(new AsmPatterns.Instruction("pop",parsed.get(k).left(),"")))return false;
        int savedBytes=0;for(int k=0;k<saves;k++)savedBytes+=AsmPatterns.registerBytes(parsed.get(k).left()).size();
        var labels=new HashSet<String>();for(String s:code)if(s.endsWith(":"))labels.add(s.substring(0,s.length()-1));
        for(int k=saves;k<last-saves;k++) {
            String s=code.get(k);var n=parsed.get(k);
            if(!depths.containsKey(k))return false;
            var stack=java.util.regex.Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(s);
            while(stack.find()) {
                int offset=Integer.parseInt(stack.group(1))-depths.get(k);
                int width=Math.max(AsmPatterns.registerBytes(n.left()).size(),AsmPatterns.registerBytes(n.right()).size());
                if(width==0||offset<0&&offset+width>-savedBytes)return false;
            }
            if(s.endsWith(":"))continue;
            if(n.op().equals("call")) {
                if(!calleeDoesNotObserve(lines,n.left(),lanes,visiting))return false;
                continue;
            }
            if(n.op().matches("jr|jrl|jp")) {
                if(!labels.contains(n.right().isEmpty()?n.left():n.right()))return false;
                continue;
            }
            if(!Collections.disjoint(AsmOptimizerQAllocation.lanes(n.left()),lanes)
                    ||!Collections.disjoint(AsmOptimizerQAllocation.lanes(n.right()),lanes)
                    ||!Collections.disjoint(AsmPatterns.operandBytes(s),lanes))return false;
            if(s.equals("ldirw (xde+), (xhl+)")) {
                var touched=new HashSet<String>();for(String reg:List.of("xde","xhl","bc"))touched.addAll(AsmPatterns.registerBytes(reg));
                if(!Collections.disjoint(touched,lanes))return false;
                continue;
            }
            if(n.op().matches("addb|subb")&&n.left().matches("\\(_[\\w.$]+\\)")&&AsmOptimizer.parseAsmImmediate(n.right()).isPresent())continue;
            if(!AsmPatterns.dataflowInstruction(n,s)||n.op().equals("ret"))return false;
        }
        visiting.remove(target);return true;
    }
    private static void borrowGuardHomes(List<String> out,AsmOptimizerBytePacking.Context c,String key,String cache) {
        // Saves precede the allocation, not local accesses. All depth-normalized
        // incoming arguments move by six; private/nested stack cells do not.
        for(int k=c.body();k<c.end();k++) {
            int at=c.positions().get(k),depth=c.depths().get(k);
            var m=java.util.regex.Pattern.compile("\\(xsp\\+(\\d+)\\)",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(out.get(at));
            var text=new StringBuffer();
            while(m.find()) {
                int offset=Integer.parseInt(m.group(1));
                m.appendReplacement(text,"(xsp+"+(offset-depth>=c.frame()?offset+6:offset)+")");
            }
            m.appendTail(text);out.set(at,text.toString());
        }
        int allocation=c.positions().get(c.saves()),release=c.positions().get(c.end());
        out.set(allocation,"\tpush "+key+"\n\tpush "+cache+"\t; borrowed guarded address homes\n"+out.get(allocation));
        out.set(release,out.get(release)+"\n\tpop "+cache+"\n\tpop "+key+"\t; restored guarded address homes");
    }
    private static boolean dominates(AsmOptimizerBytePacking.Context c,Map<String,Integer> labels,int seed,int target) {
        var work=new ArrayDeque<Integer>();var seen=new HashSet<Integer>();work.add(c.body());
        while(!work.isEmpty()) {
            int k=work.removeFirst();if(k==seed||k==c.end())continue;
            if(k==target)return false;
            if(k<c.body()||k>c.end()||seen.size()>2000)return false;
            if(!seen.add(k))continue;
            var n=c.code().get(k);
            if(n.op().matches("jr|jrl|jp")) {
                Integer next=labels.get(n.right().isEmpty()?n.left():n.right());if(next==null)return false;
                work.add(next);if(!n.right().isEmpty())work.add(k+1);
            } else if(n.op().equals("ret"))continue;
            else if(n.op().equals("call")||n.op().endsWith(":")||n.op().isEmpty()
                    ||AsmPatterns.dataflowInstruction(n,n.op()+" "+n.left()+", "+n.right())||n.op().equals("ldirw")
                    ||n.op().matches("addb|subb")&&n.left().startsWith("(")&&AsmOptimizer.parseAsmImmediate(n.right()).isPresent())work.add(k+1);
            else return false;
        }
        return true;
    }
    /** Runtime key equality, not memory stability, guards a private cached
     * address. 256 is an invalid key for a zero-extended byte. Unknown calls or
     * stores cannot make a matching key denote a different symbolic address. */
    static List<String> guardedByteIndexReuse(List<String> lines) {
        var out=new ArrayList<>(lines);
        // Measured stack-guard overhead exceeds recomputation in PDROMS3.
        // Keep the validated candidate experimental, never a production default.
        if(!Boolean.parseBoolean(System.getProperty("ngpc.guardedAddressReuse","false"))
                ||!lines.contains(AsmPatterns.BANK_ZERO_ABI))return out;
        for(int start=out.size()-1;start>=0;start--) {
            if(!core(out.get(start)).matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<out.size()&&!core(out.get(end)).matches("_[\\w.$]+:")&&!core(out.get(end)).equals("end"))end++;
            if(out.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var c=AsmOptimizerBytePacking.context(out,start,end);
            if(c==null||c.frame()>120||!AsmOptimizerBytePacking.canRemovePackedSave(out,c,start))continue;
            boolean stable=true;
            for(int k=c.body();k<c.end();k++) {
                String s=core(out.get(c.positions().get(k)));
                if(s.matches(".*\\b(?:sr|rfp|f)\\b.*")||s.matches("(?:ldf|incf|decf|ex|exx)\\b.*"))stable=false;
            }
            if(!stable)continue;
            for(int first=c.body();first+8<c.end();first++) {
                var seed=byteExpression(out,c,first);if(seed==null)continue;
                for(int second=first+9;second+8<c.end()&&second<first+160;second++) {
                    var reuse=byteExpression(out,c,second);
                    if(!seed.equals(reuse)||c.depths().get(first)!=0||c.depths().get(second)!=0)continue;
                    int last=c.positions().get(second+8);
                    if(!AsmPatterns.flagsDeadAlongSuccessors(out,last)
                            ||!AsmPatterns.lanesDeadAfterInFunction(out,last,AsmPatterns.registerBytes("xwa")))continue;
                    // All incoming arguments retain their old addresses after
                    // frame growth. The two new private cells have no escapes.
                    int frame=c.frame(),key=frame,address=frame+4;
                    for(int k=c.body();k<c.end();k++) {
                        int at=c.positions().get(k),depth=c.depths().get(k);
                        String raw=out.get(at);
                        var m=java.util.regex.Pattern.compile("\\(xsp\\+(\\d+)\\)",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(raw);
                        var result=new StringBuffer();
                        while(m.find()) {
                            int offset=Integer.parseInt(m.group(1));
                            m.appendReplacement(result,"(xsp+"+(offset-depth>=frame?offset+8:offset)+")");
                        }
                        m.appendTail(result);out.set(at,result.toString());
                    }
                    int allocation=c.positions().get(c.saves()),release=c.positions().get(c.end());
                    out.set(allocation,AsmPatterns.emit(out.get(allocation),"add xsp, -"+(frame+8))
                        +"\n\tpush wa\n\tld wa, 256\n\tld (xsp+"+(key+2)+"), wa\n\tpop wa\t; invalid guarded address key");
                    out.set(release,AsmPatterns.emit(out.get(release),"add xsp, "+(frame+8)));
                    int seedKey=c.positions().get(first+1),seedAddress=c.positions().get(first+8);
                    out.set(seedKey,out.get(seedKey)+"\n\tld (xsp+"+key+"), wa\t; guarded address key");
                    out.set(seedAddress,out.get(seedAddress)+"\n\tld (xsp+"+address+"), xhl\t; guarded address cache");
                    String label=".Lasm_address_miss_"+last,done=".Lasm_address_done_"+last;
                    String all=String.join("\n",out);
                    while(all.contains(label)||all.contains(done)) {label+="_";done+="_";}
                    int guard=c.positions().get(second+1);
                    out.set(guard,out.get(guard)+"\n\tcp wa, (xsp+"+key+")\n\tjrl NZ, "+label
                        +"\n\tld xhl, (xsp+"+address+")\n\tjrl "+done+"\n"+label+":");
                    out.set(c.positions().get(second+8),out.get(c.positions().get(second+8))+"\n"+done+":");
                    first=c.end();break;
                }
            }
        }
        var flat=new ArrayList<String>();for(String s:out)flat.addAll(Arrays.asList(s.split("\n",-1)));
        return flat;
    }
    /** A byte load, normalization and two-power scale plus symbolic base.
     * Constants and symbol names are matched structurally, never game-specific. */
    private static List<String> byteExpression(List<String> lines,AsmOptimizerBytePacking.Context c,int k) {
        if(k+8>=c.end())return null;
        var seq=new ArrayList<AsmPatterns.Instruction>();var text=new ArrayList<String>();
        for(int i=0;i<9;i++) {String s=core(lines.get(c.positions().get(k+i)));seq.add(AsmPatterns.parse(s));text.add(s);}
        if(!seq.get(0).op().equals("ld")||!seq.get(0).left().equals("a")||!seq.get(0).right().matches("\\(_[\\w.$]+\\)")
                ||!seq.get(1).equals(new AsmPatterns.Instruction("extz","wa",""))
                ||!seq.get(2).equals(new AsmPatterns.Instruction("extz","xwa",""))
                ||!seq.get(3).op().equals("sla")||!seq.get(3).right().equals("xwa")||!seq.get(3).left().matches("[1-9]|1[0-5]")
                ||!seq.get(4).equals(new AsmPatterns.Instruction("ld","xhl","xwa"))
                ||!seq.get(5).op().equals("sla")||!seq.get(5).right().equals("xwa")||!seq.get(5).left().matches("[1-9]|1[0-5]")
                ||!seq.get(6).equals(new AsmPatterns.Instruction("add","xwa","xhl"))
                ||!seq.get(7).op().equals("lda")||!seq.get(7).left().equals("xhl")||!seq.get(7).right().matches("_[\\w.$]+")
                ||!seq.get(8).equals(new AsmPatterns.Instruction("add","xhl","xwa")))return null;
        return text;
    }
    /** Explore paths from entry with seed removed. If reuse is reachable without
     * seed, it is not dominated. Unknown transfers and budget exhaustion reject. */
    private static boolean mustReachSeed(List<String> lines,int at,int target,int seed,
            Map<String,Integer> labels,Set<Integer> seen,int[] budget) {
        if(--budget[0]<0)return false;
        if(at==seed)return true;
        if(at==target)return false;
        if(at<0||at>=target)return false;
        if(!seen.add(at))return true;
        String s=core(lines.get(at));var n=AsmPatterns.parse(s);
        if(s.isEmpty()||s.endsWith(":"))return mustReachSeed(lines,at+1,target,seed,labels,seen,budget);
        if(n.op().matches("jr|jrl|jp")) {
            Integer next=labels.get(n.right().isEmpty()?n.left():n.right());
            if(next==null)return false;
            return mustReachSeed(lines,next,target,seed,labels,seen,budget)
                &&(n.right().isEmpty()||mustReachSeed(lines,at+1,target,seed,labels,seen,budget));
        }
        if(n.op().equals("ret"))return true;
        if(!AsmPatterns.dataflowInstruction(n,s))return false;
        return mustReachSeed(lines,at+1,target,seed,labels,seen,budget);
    }
}
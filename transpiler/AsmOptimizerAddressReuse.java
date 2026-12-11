import java.util.*;

/** Must-available register-indexed addresses. No guessed memory aliases. */
final class AsmOptimizerAddressReuse {
    private AsmOptimizerAddressReuse() {}
    private static String core(String s) {return AsmPatterns.coreLower(s);}
    private record Expression(String index,String scaled,String pointer,List<String> code) {}
    private static boolean isWideAddrReg(String reg) {
        if (AsmPatterns.width(reg) == 32) return true;
        return reg.length() == 4 && reg.charAt(0) == 'x'
            && (reg.charAt(3) == '0' || reg.charAt(3) == '1' || reg.charAt(3) == '2')
            && AsmPatterns.registerBytes(reg).size() == 4;
    }
    private static boolean isShift1To15(String s) {
        if (s.length() == 1) return s.charAt(0) >= '1' && s.charAt(0) <= '9';
        return s.length() == 2 && s.charAt(0) == '1' && s.charAt(1) >= '0' && s.charAt(1) <= '5';
    }
    private static boolean isHexOrDecImm(String s) {
        int len = s.length();
        if (len == 0 || s.charAt(0) < '0' || s.charAt(0) > '9') return false;
        if (len >= 2 && s.charAt(len - 1) == 'h') {
            for (int i = 1; i < len - 1; i++) {
                char c = s.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
            }
            return true;
        }
        for (int i = 1; i < len; i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        return true;
    }
    private static Expression expression(List<String> lines,int at,int end) {
        if(at+3>=end)return null;
        var a=AsmPatterns.parse(lines.get(at));
        if(!a.op().equals("ld")||!isWideAddrReg(a.left())||!isWideAddrReg(a.right())
                ||!Collections.disjoint(AsmPatterns.registerBytes(a.left()),AsmPatterns.registerBytes(a.right())))return null;
        var b=AsmPatterns.parse(lines.get(at+1));
        if(!b.op().equals("sla")||!b.right().equals(a.left())||!isShift1To15(b.left()))return null;
        var c=AsmPatterns.parse(lines.get(at+2));
        if(!(c.op().equals("lda")&&AsmPatterns.isGlobalName(c.right())
                    ||c.op().equals("ld")&&isHexOrDecImm(c.right()))
                ||!isWideAddrReg(c.left())
                ||!Collections.disjoint(AsmPatterns.registerBytes(c.left()),AsmPatterns.registerBytes(a.right()))
                ||!Collections.disjoint(AsmPatterns.registerBytes(c.left()),AsmPatterns.registerBytes(a.left())))return null;
        var d=AsmPatterns.parse(lines.get(at+3));
        if(!d.equals(new AsmPatterns.Instruction("add",c.left(),a.left())))return null;
        return new Expression(a.right(),a.left(),c.left(),List.of(core(lines.get(at)),core(lines.get(at+1)),core(lines.get(at+2)),core(lines.get(at+3))));
    }
    static List<String> run(List<String> lines) {
        var out=new AsmPatterns.TrackedLines(lines);
        if(!lines.contains(AsmPatterns.BANK_ZERO_ABI))return out;
        out=retainStraightLineAddresses(out);
        for(int start=out.size()-1;start>=0;start--) {
            if(!AsmPatterns.isGlobalLabelRaw(out.get(start)))continue;
            int end=start+1;
            while(end<out.size()&&!AsmPatterns.isGlobalLabelRaw(out.get(end))&&!core(out.get(end)).equals("end"))end++;
            if(out.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var labels=new HashMap<String,Integer>();boolean stable=true;
            for(int k=start+1;k<end;k++) {
                String s=core(out.get(k));
                if(AsmPatterns.hasUnstableBankOp(s))stable=false;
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
                        if(!(n.op().equals("jr")||n.op().equals("jrl")||n.op().equals("jp")))continue;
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
                            String s=core(out.get(k));var n=AsmPatterns.parseCore(s);
                            if(s.isEmpty()||s.endsWith(":"))continue;
                            if(n.op().equals("jr")||n.op().equals("jrl")||n.op().equals("jp")) {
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
    /** Keep an already computed pointer when neither it nor its index changes.
     * No extra register, save, or inferred memory stability is needed. */
    private static AsmPatterns.TrackedLines retainStraightLineAddresses(AsmPatterns.TrackedLines lines) {
        var out=new AsmPatterns.TrackedLines(lines);
        for(int first=0;first+3<out.size();first++) {
            var seed=expression(out,first,out.size());if(seed==null)continue;
            var preserved=new HashSet<>(AsmPatterns.registerBytes(seed.pointer()));
            preserved.addAll(AsmPatterns.registerBytes(seed.index()));
            for(int second=first+4;second<out.size();second++) {
                var reuse=expression(out,second,out.size());
                if(seed.equals(reuse)) {
                    if(!AsmPatterns.flagsDeadAlongSuccessors(out,second+3)
                            ||!AsmPatterns.lanesDeadAfterInFunction(out,second+3,AsmPatterns.registerBytes(seed.scaled())))break;
                    for(int k=second;k<=second+3;k++)out.set(k,AsmPatterns.emit(out.get(k),"; retained computed address"));
                    second+=3;continue;
                }
                String s=core(out.get(second));if(s.isEmpty())continue;
                var n=AsmPatterns.parse(s);
                if(!AsmPatterns.dataflowInstruction(n,s)||n.op().matches("pushw?|pop|mul|muls|div|divs|ex|exx"))break;
                Set<String> written=n.op().matches("cp|bit|nop")?Set.of():
                    n.op().matches("inc|dec|sla|sra|srl|scc")?AsmPatterns.registerBytes(n.right()):AsmPatterns.registerBytes(n.left());
                if(!Collections.disjoint(written,preserved))break;
            }
        }
        return out;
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
    /** Hoist an identical register-indexed address computed in both a conditional
     * fallthrough block and its single-join merge block into R_dst before the branch. */
    static List<String> hoistCommonBranchAddress(List<String> lines) {
        var out = new ArrayList<>(lines);
        if (!lines.contains(AsmPatterns.BANK_ZERO_ABI)) return out;
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!core(out.get(start)).matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !core(out.get(end)).matches("_[\\w.$]+:")
                    && !core(out.get(end)).equals("end")) end++;
            boolean stable = true;
            var branchCounts = new HashMap<String, Integer>();
            for (int k = start + 1; k < end; k++) {
                String s = core(out.get(k));
                if (s.matches(".*\\b(?:sr|rfp|f)\\b.*") || s.matches("(?:ldf|incf|decf|ex|exx)\\b.*")) stable = false;
                var n = AsmPatterns.parse(s);
                if (n.op().matches("jr|jrl|jp")) {
                    String tgt = n.right().isEmpty() ? n.left() : n.right();
                    branchCounts.merge(tgt, 1, Integer::sum);
                }
            }
            if (!stable) continue;
            for (int i = start + 1; i + 12 < end; i++) {
                var save = AsmPatterns.parse(out.get(i));
                if (!save.op().equals("ld") || !save.right().equals("xwa")
                        || AsmPatterns.registerBytes(save.left()).size() != 4
                        || !Collections.disjoint(AsmPatterns.registerBytes(save.left()), AsmPatterns.registerBytes("xwa"))) continue;
                int cmpIdx = nextCode(out, i, end);
                int brIdx = cmpIdx < 0 ? -1 : nextCode(out, cmpIdx, end);
                if (brIdx < 0) continue;
                var cmp = AsmPatterns.parse(out.get(cmpIdx));
                var br = AsmPatterns.parse(out.get(brIdx));
                if (!cmp.op().equals("cp") || !cmp.left().equals("xwa")
                        || !Collections.disjoint(AsmPatterns.operandBytes(cmp.right()), AsmPatterns.registerBytes("xhl"))
                        || !br.op().matches("jr|jrl") || br.right().isEmpty()) continue;
                String joinLabel = br.right();
                if (branchCounts.getOrDefault(joinLabel, 0) != 1) continue;
                int f0 = nextCode(out, brIdx, end);
                if (f0 < 0 || f0 + 3 >= end) continue;
                var seed = expression(out, f0, end);
                if (seed == null || !seed.index().equals(save.left())
                        || !seed.scaled().equals("xwa") || !seed.pointer().equals("xhl")) continue;
                int joinIdx = -1;
                for (int k = f0 + 4; k < end && k <= f0 + 40; k++) {
                    String s = core(out.get(k));
                    if (s.equals(joinLabel + ":")) { joinIdx = k; break; }
                    if (s.endsWith(":")) break;
                    var n = AsmPatterns.parse(s);
                    if (n.op().matches("jr|jrl|jp|ret|call|calr|swi")) break;
                }
                if (joinIdx < 0) continue;
                int j0 = nextCode(out, joinIdx, end);
                if (j0 < 0 || j0 + 4 >= end) continue;
                var joinExpr = expression(out, j0, end);
                if (joinExpr == null || !seed.equals(joinExpr)) continue;
                int j4 = nextCode(out, j0 + 3, end);
                if (j4 < 0) continue;
                var dstStore = AsmPatterns.parse(out.get(j4));
                String dst = dstStore.left();
                if (!dstStore.op().equals("ld") || !dstStore.right().equals("xhl")
                        || !dst.matches("x(?:bc|de|ix|iy|iz)")) continue;
                Set<String> dstLanes = AsmPatterns.registerBytes(dst);
                if (!Collections.disjoint(dstLanes, AsmPatterns.registerBytes(save.left()))
                        || !Collections.disjoint(dstLanes, AsmPatterns.operandBytes(cmp.right()))) continue;
                if (!preservesRegisterAcrossWindow(out, f0 + 4, joinIdx, dst)) continue;
                if (!AsmPatterns.lanesDeadAfterInFunction(out, f0 + 3, AsmPatterns.registerBytes("xwa"))
                        || !AsmPatterns.flagsDeadAlongSuccessors(out, f0 + 3)
                        || !AsmPatterns.lanesDeadAfterInFunction(out, j4, AsmPatterns.registerBytes("xwa"))
                        || !AsmPatterns.lanesDeadAfterInFunction(out, j4, AsmPatterns.registerBytes("xhl"))
                        || !AsmPatterns.flagsDeadAlongSuccessors(out, j4)) continue;
                String rawBaseLine = out.get(f0 + 2).split(";", 2)[0].strip();
                int comma = rawBaseLine.indexOf(',');
                String rawBase = rawBaseLine.substring(comma + 1).strip();
                String baseOp = AsmPatterns.parse(out.get(f0 + 2)).op();
                String shiftAmt = AsmPatterns.parse(out.get(f0 + 1)).left();
                String hoisted = AsmPatterns.emit(out.get(cmpIdx), "ld xhl, xwa") + "\n"
                    + AsmPatterns.emit(out.get(cmpIdx), "sla " + shiftAmt + ", xhl") + "\n"
                    + AsmPatterns.emit(out.get(cmpIdx), baseOp + " " + dst + ", " + rawBase) + "\n"
                    + AsmPatterns.emit(out.get(cmpIdx), "add " + dst + ", xhl") + "\n"
                    + out.get(cmpIdx);
                out.set(cmpIdx, hoisted);
                out.set(f0, AsmPatterns.emit(out.get(f0), "ld xhl, " + dst));
                for (int k = f0 + 1; k <= f0 + 3; k++) out.set(k, AsmPatterns.emit(out.get(k), "; hoisted diamond address"));
                for (int k = j0; k <= j4; k++) out.set(k, AsmPatterns.emit(out.get(k), "; hoisted diamond address"));
                i = j4;
            }
        }
        var flat = new ArrayList<String>();
        for (String s : out) flat.addAll(Arrays.asList(s.split("\n", -1)));
        return flat;
    }
    private static int nextCode(List<String> lines, int after, int end) {
        for (int k = after + 1; k < end; k++) {
            String s = core(lines.get(k));
            if (s.isEmpty()) continue;
            if (s.endsWith(":")) return -1;
            return k;
        }
        return -1;
    }
    private static boolean preservesRegisterAcrossWindow(List<String> lines, int from, int to, String fullReg) {
        String wordReg = fullReg.substring(1);
        Set<String> fullLanes = AsmPatterns.registerBytes(fullReg);
        Set<String> upperLanes = new HashSet<>(fullLanes);
        upperLanes.removeAll(AsmPatterns.registerBytes(wordReg));
        int saveDepth = 0; // 0=unsaved, 1=word-saved, 2=full-saved
        for (int k = from; k < to; k++) {
            String s = core(lines.get(k));
            if (s.isEmpty()) continue;
            var n = AsmPatterns.parse(s);
            if (n.op().equals("push") && n.left().equals(wordReg) && saveDepth == 0) { saveDepth = 1; continue; }
            if (n.op().equals("push") && n.left().equals(fullReg) && saveDepth == 0) { saveDepth = 2; continue; }
            if (n.op().equals("pop") && n.left().equals(wordReg) && saveDepth == 1) { saveDepth = 0; continue; }
            if (n.op().equals("pop") && n.left().equals(fullReg) && saveDepth == 2) { saveDepth = 0; continue; }
            if (n.op().matches("ldirw?|lddrw?") && s.matches("(?:ldirw?|lddrw?) \\(xde[+-]\\),\\s*\\(xhl[+-]\\)")) {
                if (fullReg.equals("xbc") && saveDepth >= 1) continue;
                if (fullReg.equals("xde") && saveDepth == 2) continue;
                if (!fullReg.equals("xbc") && !fullReg.equals("xde")) continue;
                return false;
            }
            if (!AsmPatterns.dataflowInstruction(n, s)) return false;
            Set<String> touched = AsmPatterns.operandBytes(s);
            if (saveDepth == 0) {
                if (!Collections.disjoint(touched, fullLanes)) return false;
            } else if (saveDepth == 1) {
                if (!Collections.disjoint(touched, upperLanes)) return false;
            }
        }
        return saveDepth == 0;
    }
}

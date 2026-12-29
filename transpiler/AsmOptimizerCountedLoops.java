import java.util.*;
import java.util.regex.*;

/** Final counted-loop selection: no legacy analysis runs after emitting DJNZ. */
final class AsmOptimizerCountedLoops {
    private static String code(String line) {
        return AsmOptimizerSmallAddressOps.normalizeCode(line,false);
    }
    private static String codeLower(String line) {
        return AsmOptimizerSmallAddressOps.normalizeCode(line,true);
    }

    static List<String> fold(List<String> lines) { return fold(lines,Map.of()); }
    static List<String> fold(List<String> lines, Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        Map<String,Integer> labels=new HashMap<>(); Set<String> duplicates=new HashSet<>();
        for(int k=0;k<out.size();k++) {
            String raw=out.get(k);
            if(raw.indexOf(':')<0)continue;
            String label=code(raw);
            if(LABEL_RAW.matcher(label).matches()) {
                String name=label.substring(0,label.length()-1);if(labels.put(name,k)!=null)duplicates.add(name);
            }
        }
        Pattern decPat=Pattern.compile("dec (?:1|0x0*1), ([wabcdehl]|wa|bc|de|hl|ix|iy|iz)",Pattern.CASE_INSENSITIVE);
        Pattern subPat=Pattern.compile("sub ([wabcdehl]|wa|bc|de|hl|ix|iy|iz), (?:1|0x0*1)",Pattern.CASE_INSENSITIVE);
        Pattern brNzPat=Pattern.compile("(?:jr|jrl|jp) nz, ([A-Za-z_.$][\\w.$]*)",Pattern.CASE_INSENSITIVE);
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        for(int i=0;i<out.size();i++) {
            String c=code(out.get(i)),reg=null;
            if(c.isEmpty())continue;
            Matcher dec=decPat.matcher(c);
            Matcher sub=subPat.matcher(c);
            boolean isSub=false;
            if(dec.matches())reg=dec.group(1).toLowerCase(Locale.ROOT);
            else if(sub.matches()){reg=sub.group(1).toLowerCase(Locale.ROOT);isSub=true;}
            else continue;
            int j=i+1;while(j<out.size()&&code(out.get(j)).isEmpty())j++;
            if(j==out.size())continue;
            Matcher branch=brNzPat.matcher(code(out.get(j)));
            if(!branch.matches())continue;
            String origTarget=branch.group(1);
            Integer target=labels.get(origTarget);
            if(target==null||target>=i||duplicates.contains(origTarget))continue;
            // Conservative backward displacement from the end of the new 3-byte DJNZ.
            int bound=3;boolean sized=true;
            for(int k=target;k<i;k++) {
                String lineK=out.get(k);
                if(lineK==AsmOptimizerSmallAddressOps.DELETED)continue;
                String resolved=verbatim.getOrDefault(lineK,lineK);
                int bytes=AsmOptimizerRelativeTransfers.instructionBytes(resolved);
                if(bytes<0){sized=false;break;}
                bound+=bytes;if(bound>128){sized=false;break;}
            }
            if(!sized||bound>128)continue;
            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            int mask=isSub?AsmOptimizerSmallAddressOps.F_ALL:(AsmOptimizerSmallAddressOps.F_ALL&~AsmOptimizerSmallAddressOps.F_C);
            if(!ctx.djnzFlagsDead(i,j,target,mask))continue;
            String raw=out.get(i);int comment=raw.indexOf(';');
            out.set(i,raw.substring(0,raw.length()-raw.stripLeading().length())+"djnz "+reg+", "+origTarget
                    +(comment<0?"":" "+raw.substring(comment)));
            raw=out.get(j);comment=raw.indexOf(';');
            if(comment<0) {
                out.set(j,AsmOptimizerSmallAddressOps.DELETED);
            } else {
                out.set(j,raw.substring(0,raw.length()-raw.stripLeading().length())+raw.substring(comment));
            }
            ctx.invalidateSummaries();
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return foldPointerEndLoops(out, verbatim);
    }

    private static final String SYMBOL="[a-z_.$][\\w.$]*";
    private static final String SYMBOL_RAW="[A-Za-z_.$][\\w.$]*";
    private static final String R32="x(?:wa|bc|de|hl|ix|iy|iz)";
    private static final Pattern LABEL_RAW=Pattern.compile(SYMBOL_RAW+":");
    private static final Pattern LABEL_LINE=Pattern.compile(SYMBOL+":");
    private static final Pattern TOKEN=Pattern.compile("[a-z_.$][\\w.$]*");
    private static final Pattern CP_PTR=Pattern.compile("cp ("+R32+"), (.+)");
    private static final Pattern CP_PTR_RAW=Pattern.compile("cp ("+R32+"), (.+)",Pattern.CASE_INSENSITIVE);
    private static final Pattern BR_LOOP_RAW=Pattern.compile("(?:jr|jrl) (nz|ne|c|ult), ("+SYMBOL_RAW+")",Pattern.CASE_INSENSITIVE);
    private static final Pattern UNCOND_BR=Pattern.compile("(?:jr|jrl|jp) ("+SYMBOL+")");
    private static final Pattern COND_BR=Pattern.compile("(?:jr|jrl|jp) [a-z]+, ("+SYMBOL+")");
    private static final Pattern DJNZ_BR=Pattern.compile("djnz [^,]+, ("+SYMBOL+")");

    private record LinearExpr(long constant, Map<String,Long> terms) {
        LinearExpr plus(long delta) { return new LinearExpr(constant+delta, terms); }
        Long subtract(LinearExpr start) {
            return terms.equals(start.terms) ? (constant - start.constant) : null;
        }
    }

    private static LinearExpr parseLinearExpr(String expr) {
        String s=expr.replaceAll("\\s+","");
        if(s.isEmpty()||!s.matches("[A-Za-z0-9_.$+*-]+"))return null;
        long constant=0;
        Map<String,Long> terms=new HashMap<>();
        int pos=0, n=s.length();
        while(pos<n) {
            long sign=1;
            if(s.charAt(pos)=='+'){pos++;}
            else if(s.charAt(pos)=='-'){sign=-1;pos++;}
            if(pos>=n)return null;
            int start=pos;
            while(pos<n&&s.charAt(pos)!='+'&&s.charAt(pos)!='-')pos++;
            String part=s.substring(start,pos);
            if(part.isEmpty())return null;
            String[] factors=part.split("\\*",-1);
            long coeff=sign;
            String sym=null;
            for(String f:factors) {
                if(f.isEmpty())return null;
                String fl=f.toLowerCase(Locale.ROOT);
                var num=AsmOptimizer.parseAsmImmediate(fl);
                if(num.isPresent()) {
                    try { coeff=Math.multiplyExact(coeff, num.getAsLong()); }
                    catch(ArithmeticException ex) { return null; }
                } else if(f.matches(SYMBOL_RAW)&&AsmPatterns.registerBytes(fl).isEmpty()&&!fl.matches("sr|f|af|rfp|xsp|sp")) {
                    if(sym!=null)return null; // non-linear product of two symbols
                    sym=f; // preserve exact case so case-sensitive symbols never conflate
                } else return null;
            }
            if(sym==null) {
                try { constant=Math.addExact(constant, coeff); }
                catch(ArithmeticException ex) { return null; }
            } else {
                long updated=terms.getOrDefault(sym,0L)+coeff;
                if(updated==0L)terms.remove(sym);else terms.put(sym,updated);
            }
        }
        return new LinearExpr(constant, terms);
    }

    /** Positive constant stride added to {@code ptr} by an auto-increment {@code (ptr+)},
     *  or 0 if {@code c} does not mention {@code (ptr+)}, or -1 if ambiguous/unsafe. */
    private static int autoIncStride(String c, String ptr, Set<String> ptrBytes) {
        String needle="("+ptr+"+)";
        int first=c.indexOf(needle);
        if(first<0)return 0;
        if(c.indexOf(needle,first+1)>=0)return -1;
        AsmPatterns.Instruction ins=AsmPatterns.parse(c);
        String op=ins.op();
        if(op.matches("(?:ld|cp|add|sub|and|or|xor|inc|dec)b|bit|set|res|chg|tset"))return 1;
        if(op.matches("(?:ld|cp|add|sub|and|or|xor|inc|dec)w"))return 2;
        if(op.equals("ldl"))return 4;
        if(op.matches("ld|add|sub|adc|sbc|and|or|xor|cp")) {
            String other=ins.left().equals(needle)?ins.right():ins.right().equals(needle)?ins.left():"";
            Set<String> ob=AsmPatterns.registerBytes(other);
            if(ob.isEmpty())return -1;
            // Reject `ld ptr, (ptr+)` (overwrites pointer itself).
            if(ins.right().equals(needle)&&!op.equals("cp")&&!Collections.disjoint(ob,ptrBytes))return -1;
            return ob.size();
        }
        return -1;
    }

    /** Returns {@code > 0} if {@code c} advances {@code ptr} by that exact constant stride,
     *  {@code 0} if {@code c} definitely leaves {@code ptr} unchanged, or {@code -1} if {@code c}
     *  writes {@code ptr} in any other way (or is unsafe). */
    private static long ptrStep(String c, String ptr, Set<String> ptrBytes) {
        if(c.contains("(-"+ptr+")"))return -1;
        int auto=autoIncStride(c,ptr,ptrBytes);
        if(auto<0)return -1;
        if(auto>0)return auto;
        if(c.matches("(?:ldi|ldir|ldd|lddr|cpi|cpir|cpd|cpdr)[bw]?(?: .+)?")) {
            if(c.contains(ptr)||(!c.contains("(")&&(!Collections.disjoint(ptrBytes,AsmPatterns.registerBytes("xhl"))
                    ||!Collections.disjoint(ptrBytes,AsmPatterns.registerBytes("xde")))))return -1;
            return 0;
        }
        Matcher inc=Pattern.compile("inc (\\S+), "+Pattern.quote(ptr)).matcher(c);
        if(inc.matches()) {
            var k=AsmOptimizer.parseAsmImmediate(inc.group(1));
            return k.isPresent()&&k.getAsLong()>=1&&k.getAsLong()<=8?k.getAsLong():-1;
        }
        Matcher add=Pattern.compile("add "+Pattern.quote(ptr)+", (\\S+)").matcher(c);
        if(add.matches()) {
            var k=AsmOptimizer.parseAsmImmediate(add.group(1));
            return k.isPresent()&&k.getAsLong()>0?k.getAsLong():-1;
        }
        Matcher lda=Pattern.compile("lda "+Pattern.quote(ptr)+", \\(?"+Pattern.quote(ptr)+"\\+(\\S+?)\\)?").matcher(c);
        if(lda.matches()) {
            var k=AsmOptimizer.parseAsmImmediate(lda.group(1));
            return k.isPresent()&&k.getAsLong()>0?k.getAsLong():-1;
        }
        AsmPatterns.Instruction ins=AsmPatterns.parse(c);
        String op=ins.op();
        if(op.matches("(?:ld|lda|add|sub|adc|sbc|and|or|xor|mul|muls|div|divs|pop|neg|cpl|extz|exts)")) {
            if(!Collections.disjoint(AsmPatterns.registerBytes(ins.left()),ptrBytes))return -1;
            return 0;
        }
        if(op.matches("(?:inc|dec|sll|sla|srl|sra|rl|rr|rlc|rrc|set|res|chg|scc)")) {
            if(!Collections.disjoint(AsmPatterns.registerBytes(ins.right()),ptrBytes))return -1;
            return 0;
        }
        if(op.equals("ex")) {
            if(!Collections.disjoint(AsmPatterns.registerBytes(ins.left()),ptrBytes)
                    ||!Collections.disjoint(AsmPatterns.registerBytes(ins.right()),ptrBytes))return -1;
            return 0;
        }
        if(op.matches("cp[bw]?|bit|pushw?|ldb|ldw|ldl|add[bw]|sub[bw]|and[bw]|or[bw]|xor[bw]|inc[bw]|dec[bw]|nop|rcf|scf|ccf|daa")) {
            return 0;
        }
        return -1;
    }

    private static LinearExpr findLoopStart(List<String> out, Map<String,String> verbatim, int targetIdx, String ptr, Set<String> ptrBytes) {
        long preDelta=0;
        boolean sawExtz=false;
        String r16=ptr.substring(1);
        int scanned=0;
        boolean firstInsn=true;
        Pattern ld32RawPat=Pattern.compile("ld "+Pattern.quote(ptr)+", (.+)",Pattern.CASE_INSENSITIVE);
        Pattern ld16Pat=Pattern.compile("ld "+Pattern.quote(r16)+", (\\S+)");
        for(int k=targetIdx-1;k>=0&&scanned<20;k--) {
            if(verbatim.containsKey(out.get(k)))return null;
            String cRaw=code(out.get(k));
            if(cRaw.isEmpty())continue;
            String c=cRaw.toLowerCase(Locale.ROOT);
            scanned++;
            if(LABEL_LINE.matcher(c).matches())return null;
            if(firstInsn) {
                firstInsn=false;
                // Chained loop fallthrough: `cp ptr, prevEnd; jr nz, prevLbl` immediately before `L:`.
                Matcher prevBr=Pattern.compile("(?:jr|jrl) (?:nz|ne), "+SYMBOL).matcher(c);
                if(prevBr.matches()) {
                    int p=k-1;
                    while(p>=0&&code(out.get(p)).isEmpty())p--;
                    if(p>=0&&!verbatim.containsKey(out.get(p))) {
                        Matcher prevCp=CP_PTR_RAW.matcher(code(out.get(p)));
                        if(prevCp.matches()&&prevCp.group(1).toLowerCase(Locale.ROOT).equals(ptr)) {
                            LinearExpr e=parseLinearExpr(prevCp.group(2));
                            return e==null?null:e.plus(preDelta);
                        }
                    }
                    return null;
                }
            }
            if(c.matches("(?:jr|jrl|jp|call|calr|callh|ret|reti|djnz|swi)\\b.*"))return null;
            if(c.equals("extz "+ptr)){sawExtz=true;continue;}
            Matcher ld32=ld32RawPat.matcher(cRaw);
            if(ld32.matches()) {
                LinearExpr base=parseLinearExpr(ld32.group(1));
                return base==null?null:base.plus(preDelta);
            }
            if(sawExtz) {
                Matcher ld16=ld16Pat.matcher(c);
                if(ld16.matches()) {
                    var v=AsmOptimizer.parseAsmImmediate(ld16.group(1));
                    if(v.isPresent()&&v.getAsLong()>=0&&v.getAsLong()<=0xFFFFL)
                        return new LinearExpr(v.getAsLong()+preDelta, Map.of());
                    return null;
                }
            }
            long step=ptrStep(c,ptr,ptrBytes);
            if(step<0)return null;
            if(step>0) {
                if(sawExtz)return null;
                preDelta+=step;
            }
        }
        return null;
    }

    private static String savePairFor(String cand) {
        return switch(cand) {
            case "b","c" -> "bc"; case "d","e" -> "de"; case "h","l" -> "hl"; case "w","a" -> "wa";
            default -> cand;
        };
    }

    /** Convert single-entry constant-stride pointer-end-compare loops ({@code ld xP, START; L: ...; cp xP, END; jr nz|c, L})
     *  into compact {@code djnz} loops, picking a dead counter register when available or wrapping a
     *  completely untouched 16-bit pair with {@code push pair}/{@code pop pair} when profitable (count >= 4). */
    private static List<String> foldPointerEndLoops(List<String> lines, Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        // Scan bottom-to-top so chained loops (`gs_n2r` -> `gs_n2b`) still see their predecessor's `cp`/`jr nz`.
        for(int i=out.size()-1;i>=1;i--) {
            if(verbatim.containsKey(out.get(i)))continue;
            String cBrRaw=code(out.get(i));
            if(cBrRaw.isEmpty())continue;
            Matcher bm=BR_LOOP_RAW.matcher(cBrRaw);
            if(!bm.matches())continue;
            int cpIdx=i-1;
            while(cpIdx>=0&&code(out.get(cpIdx)).isEmpty())cpIdx--;
            if(cpIdx<1||verbatim.containsKey(out.get(cpIdx)))continue;
            String cCpRaw=code(out.get(cpIdx));
            Matcher cm=CP_PTR_RAW.matcher(cCpRaw);
            if(!cm.matches())continue;
            String ptr=cm.group(1).toLowerCase(Locale.ROOT), endRaw=cm.group(2);
            String cc=bm.group(1).toLowerCase(Locale.ROOT), origLoopLbl=bm.group(2);
            String loopLbl=origLoopLbl.toLowerCase(Locale.ROOT);
            LinearExpr endExpr=parseLinearExpr(endRaw);
            if(endExpr==null)continue;

            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            Integer targetObj=ctx.labels.get(loopLbl);
            if(targetObj==null||ctx.duplicates.contains(loopLbl))continue;
            int targetIdx=targetObj;
            if(targetIdx>=cpIdx||cpIdx-targetIdx>40)continue;

            // 1. Single-entry proof: loopLbl only referenced at `i`, and no internal label referenced from outside [targetIdx, i].
            if(!ctx.hasOnlySingleRef(loopLbl,i))continue;
            boolean internalOk=true;
            for(int k=targetIdx+1;k<i;k++) {
                if(verbatim.containsKey(out.get(k))){internalOk=false;break;}
                String lc=codeLower(out.get(k));
                if(!LABEL_LINE.matcher(lc).matches())continue;
                String lbl=lc.substring(0,lc.length()-1);
                if(!ctx.isInternalLabelOnlyWithin(lbl,targetIdx,i)){internalOk=false;break;}
            }
            if(!internalOk)continue;

            // 2. Find preheader START expression for `ptr`.
            Set<String> ptrBytes=AsmPatterns.registerBytes(ptr);
            LinearExpr startExpr=findLoopStart(out,verbatim,targetIdx,ptr,ptrBytes);
            if(startExpr==null)continue;
            Long diff=endExpr.subtract(startExpr);
            if(diff==null||diff<=0)continue;
            if((cc.equals("c")||cc.equals("ult"))&&startExpr.terms.isEmpty()
                    &&(startExpr.constant<0||endExpr.constant>0xFFFFFFFFL))continue;

            // 3. Path-sensitive constant stride proof across [targetIdx+1 .. cpIdx] + touched register collection.
            boolean bodyOk=true, hasEarlyExit=false, hasRetExit=false, bodyMentionsSp=false;
            Set<Integer> earlyExitTargets=new HashSet<>();
            Set<String> touchedBodyBytes=new HashSet<>(ptrBytes);
            for(int k=targetIdx+1;k<cpIdx;k++) {
                String lc=codeLower(out.get(k));
                if(lc.isEmpty()||LABEL_LINE.matcher(lc).matches())continue;
                if(lc.matches("(?:call|calr|callh|swi|ldf|incf|decf)\\b.*")||lc.contains("'")){bodyOk=false;break;}
                if(lc.matches(".*\\b(?:xsp|sp)\\b.*"))bodyMentionsSp=true;
                Matcher tm=TOKEN.matcher(lc);
                while(tm.find()) {
                    Set<String> rb=AsmPatterns.registerBytes(tm.group());
                    if(!rb.isEmpty())touchedBodyBytes.addAll(rb);
                }
                if(lc.matches("(?:ldi|ldir|ldd|lddr)[bw]?")) {
                    touchedBodyBytes.addAll(AsmPatterns.registerBytes("xhl"));
                    touchedBodyBytes.addAll(AsmPatterns.registerBytes("xde"));
                    touchedBodyBytes.addAll(AsmPatterns.registerBytes("bc"));
                } else if(lc.matches("(?:ldi|ldir|ldd|lddr)[bw]? .+")) {
                    touchedBodyBytes.addAll(AsmPatterns.registerBytes("bc"));
                } else if(lc.matches("(?:cpi|cpir|cpd|cpdr)[bw]?(?: .+)?")) {
                    touchedBodyBytes.addAll(AsmPatterns.registerBytes("xhl"));
                    touchedBodyBytes.addAll(AsmPatterns.registerBytes("bc"));
                    touchedBodyBytes.addAll(AsmPatterns.registerBytes("a"));
                } else if(lc.equals("daa")) {
                    touchedBodyBytes.addAll(AsmPatterns.registerBytes("a"));
                }
            }
            if(!bodyOk)continue;

            Map<Integer,Long> seenDelta=new HashMap<>();
            ArrayDeque<long[]> work=new ArrayDeque<>();
            work.add(new long[]{targetIdx+1, 0L});
            Long stride=null;
            while(!work.isEmpty()&&bodyOk) {
                long[] st=work.removeFirst();
                int k=(int)st[0]; long d=st[1];
                if(k==cpIdx) {
                    if(d<=0){bodyOk=false;break;}
                    if(stride==null)stride=d;
                    else if(stride!=d){bodyOk=false;break;}
                    continue;
                }
                if(k<targetIdx+1||k>cpIdx){bodyOk=false;break;}
                Long prev=seenDelta.putIfAbsent(k,d);
                if(prev!=null){if(prev!=d)bodyOk=false;continue;}
                String lc=codeLower(out.get(k));
                if(lc.isEmpty()||LABEL_LINE.matcher(lc).matches()){work.add(new long[]{k+1,d});continue;}
                if(lc.equals("ret")||lc.equals("reti")){hasEarlyExit=true;hasRetExit=true;continue;}
                if(lc.matches("ret [a-z]+")){hasEarlyExit=true;hasRetExit=true;work.add(new long[]{k+1,d});continue;}
                Matcher u=UNCOND_BR.matcher(lc);
                if(u.matches()&&AsmPatterns.registerBytes(u.group(1)).isEmpty()) {
                    Integer dst=ctx.labels.get(u.group(1));
                    if(dst==null||ctx.duplicates.contains(u.group(1))||dst==targetIdx){bodyOk=false;break;}
                    if(dst>targetIdx&&dst<=cpIdx)work.add(new long[]{dst,d});
                    else{hasEarlyExit=true;earlyExitTargets.add(dst);}
                    continue;
                }
                Matcher cb=COND_BR.matcher(lc);
                if(cb.matches()) {
                    Integer dst=ctx.labels.get(cb.group(1));
                    if(dst==null||ctx.duplicates.contains(cb.group(1))||dst==targetIdx){bodyOk=false;break;}
                    if(dst>targetIdx&&dst<=cpIdx)work.add(new long[]{dst,d});
                    else{hasEarlyExit=true;earlyExitTargets.add(dst);}
                    work.add(new long[]{k+1,d});continue;
                }
                Matcher dj=DJNZ_BR.matcher(lc);
                if(dj.matches()) {
                    Integer dst=ctx.labels.get(dj.group(1));
                    if(dst==null||ctx.duplicates.contains(dj.group(1))||dst<=targetIdx||dst>cpIdx){bodyOk=false;break;}
                    work.add(new long[]{dst,d});work.add(new long[]{k+1,d});continue;
                }
                long step=ptrStep(lc,ptr,ptrBytes);
                if(step<0){bodyOk=false;break;}
                work.add(new long[]{k+1,d+step});
            }
            if(!bodyOk||stride==null||stride<=0||diff%stride!=0)continue;
            long count=diff/stride;
            if(count<2||count>65536)continue;

            // 4. Conservative DJNZ backward byte distance bound + dead flags proof.
            int bound=3; boolean sized=true;
            for(int k=targetIdx;k<cpIdx;k++) {
                int b=AsmOptimizerRelativeTransfers.instructionBytes(verbatim.getOrDefault(out.get(k),out.get(k)));
                if(b<0){sized=false;break;}
                bound+=b;if(bound>128){sized=false;break;}
            }
            if(!sized||bound>128)continue;
            if(!ctx.djnzFlagsDead(cpIdx,i,targetIdx,AsmOptimizerSmallAddressOps.F_ALL))continue;

            // 5. Select counter register: prefer dead (free) register; otherwise save/restore an untouched 16-bit pair.
            boolean is16=count>256;
            List<String> cands=is16
                    ? List.of("bc","de","hl","wa","ix","iy","iz")
                    : List.of("b","c","d","e","h","l","w","a");
            String chosen=null, savePair=null;
            for(String cand:cands) {
                Set<String> cb=AsmPatterns.registerBytes(cand);
                if(!Collections.disjoint(cb,touchedBodyBytes))continue;
                if(!AsmOptimizerAutoIncrement.regDead(ctx,i+1,cb))continue;
                if(hasEarlyExit) {
                    if(hasRetExit)continue;
                    boolean allDead=true;
                    for(int et:earlyExitTargets) {
                        if(!AsmOptimizerAutoIncrement.regDead(ctx,et,cb)){allDead=false;break;}
                    }
                    if(!allDead)continue;
                }
                chosen=cand;break;
            }
            if(chosen==null&&!hasEarlyExit&&!bodyMentionsSp&&count>=4) {
                for(String cand:cands) {
                    String pair=savePairFor(cand);
                    if(!Collections.disjoint(AsmPatterns.registerBytes(pair),touchedBodyBytes))continue;
                    chosen=cand;savePair=pair;break;
                }
            }
            if(chosen==null)continue;

            // 6. Emit DJNZ loop (preserving exact original label case!).
            String rawCp=out.get(cpIdx), rawBr=out.get(i);
            String ind=rawCp.substring(0,rawCp.length()-rawCp.stripLeading().length());
            int cpCm=rawCp.indexOf(';'), brCm=rawBr.indexOf(';');
            long initVal=is16?(count==65536?0:count):(count==256?0:count);
            out.set(cpIdx, ind+"djnz "+chosen+", "+origLoopLbl+(cpCm<0?"":" "+rawCp.substring(cpCm)));
            if(brCm<0)out.remove(i);
            else out.set(i, rawBr.substring(0,rawBr.length()-rawBr.stripLeading().length())+rawBr.substring(brCm));
            if(savePair!=null)out.add(cpIdx+1, ind+"pop "+savePair);
            out.add(targetIdx, ind+"ld "+chosen+", "+initVal);
            if(savePair!=null)out.add(targetIdx, ind+"push "+savePair);
            ctx=null; // indices shifted due to insertion/removal
            // Advance `i` past the inserted preheader lines so we don't re-visit this loop.
            i=targetIdx;
        }
        return out;
    }

    private static final Pattern DJNZ_EXACT=Pattern.compile("djnz ([wabcdehl]|wa|bc|de|hl|ix|iy|iz), ("+SYMBOL_RAW+")",Pattern.CASE_INSENSITIVE);
    private static final Pattern SHORT_BR_ANY=Pattern.compile("(?:jr (?:[a-z]+, )?|djnz [^,]+, )("+SYMBOL+")");
    private static final Pattern FILL_IMM_BODY=Pattern.compile("(ldb|ldw) \\(("+R32+")\\+\\), (\\S+)");
    private static final Pattern BODY_BARRIER=Pattern.compile("(?:jr|jrl|jp|call|calr|callh|ret|reti|djnz|swi|ldf|incf|decf)\\b.*");
    private static final List<String> FILL_REGS32=List.of("xwa","xbc","xde","xhl","xix","xiy","xiz");

    /** If a 32-bit register {@code cand != xp} already holds {@code val32} at {@code targetIdx}
     *  (ignoring {@code ignoreIdx}, which is being deleted), return it so no {@code push/ld/pop} is needed. */
    private static String preheaderAlreadyHolds32(List<String> out, Map<String,String> verbatim,
            int targetIdx, int ignoreIdx, String xp, long val32) {
        Set<String> clobbered=new HashSet<>(AsmPatterns.registerBytes(xp));
        Pattern ld32=Pattern.compile("ld ("+R32+"), (\\S+)");
        for(int k=targetIdx-1, scanned=0;k>=0&&scanned<12;k--) {
            if(k==ignoreIdx)continue;
            if(AsmOptimizerSmallAddressOps.isOpaque(out.get(k),verbatim))break;
            String c=codeLower(out.get(k));
            if(c.isEmpty())continue;
            scanned++;
            if(LABEL_LINE.matcher(c).matches()||BODY_BARRIER.matcher(c).matches())break;
            Matcher m=ld32.matcher(c);
            if(m.matches()) {
                String r=m.group(1);
                Set<String> rb=AsmPatterns.registerBytes(r);
                if(Collections.disjoint(rb,clobbered)) {
                    var iv=AsmOptimizer.parseAsmImmediate(m.group(2));
                    if(iv.isPresent()&&(iv.getAsLong()&0xFFFFFFFFL)==(val32&0xFFFFFFFFL))return r;
                }
                clobbered.addAll(rb);
                continue;
            }
            // Simple stores, pushes, compares, and bit tests do not write any GP register (except `(xR+)`/`(-xR)` base).
            if(c.matches("(?:ld[bwl]? \\([^()]+\\), .+|pushw? .+|cp[bw]? .+|bit .+|nop)")) {
                int open=c.indexOf('('), close=c.indexOf(')');
                if(open>=0&&close>open) {
                    String mem=c.substring(open,close+1);
                    if(mem.contains("+)")||mem.contains("(-")) {
                        Matcher tm=TOKEN.matcher(mem);
                        while(tm.find())clobbered.addAll(AsmPatterns.registerBytes(tm.group()));
                    }
                }
                continue;
            }
            // Conservative: any other instruction invalidates all registers it mentions (or dst if plain ld/lda).
            AsmPatterns.Instruction ins=AsmPatterns.parse(c);
            if(ins!=null&&(ins.op().equals("ld")||ins.op().equals("lda"))&&!ins.left().isEmpty()&&!ins.left().startsWith("(")) {
                clobbered.addAll(AsmPatterns.registerBytes(ins.left()));
            } else {
                Matcher tm=TOKEN.matcher(c);
                while(tm.find())clobbered.addAll(AsmPatterns.registerBytes(tm.group()));
            }
        }
        return null;
    }

    /** True iff {@code xP} is initialized in the straight-line preheader to a constant address >= 0x100
     *  (RAM/VRAM, never byte-only direct-page I/O 0x00..0xFF), so 32-bit fill widening is sound. */
    private static boolean preheaderNonIoAddress(List<String> out, Map<String,String> verbatim, int targetIdx, String xp) {
        String r16=xp.substring(1);
        Set<String> xpBytes=AsmPatterns.registerBytes(xp);
        boolean sawExtz=false;
        Pattern ld32=Pattern.compile("ld "+Pattern.quote(xp)+", (.+)");
        Pattern ld16=Pattern.compile("ld "+Pattern.quote(r16)+", (\\S+)");
        Pattern cp32=Pattern.compile("cp "+Pattern.quote(xp)+", (.+)");
        for(int k=targetIdx-1, scanned=0;k>=0&&scanned<8;k--) {
            if(AsmOptimizerSmallAddressOps.isOpaque(out.get(k),verbatim))return false;
            String c=codeLower(out.get(k));
            if(c.isEmpty())continue;
            scanned++;
            if(c.matches("jr (?:nz|ne), \\S+")) {
                // Falling through `cp xP, CONST; jr nz, lbl` proves xP == CONST!
                for(int p=k-1;p>=0;p--) {
                    if(AsmOptimizerSmallAddressOps.isOpaque(out.get(p),verbatim))return false;
                    String pc=codeLower(out.get(p));
                    if(pc.isEmpty())continue;
                    Matcher cm=cp32.matcher(pc);
                    if(cm.matches()) {
                        var v=AsmOptimizerSmallAddressOps.resolveConstant(cm.group(1));
                        return v.isPresent()&&v.getAsLong()>=0x100L;
                    }
                    return false;
                }
                return false;
            }
            if(LABEL_LINE.matcher(c).matches()||BODY_BARRIER.matcher(c).matches())return false;
            if(c.equals("extz "+xp)){sawExtz=true;continue;}
            Matcher m32=ld32.matcher(c);
            if(m32.matches()) {
                var v=AsmOptimizerSmallAddressOps.resolveConstant(m32.group(1));
                return v.isPresent()&&v.getAsLong()>=0x100L;
            }
            if(sawExtz) {
                Matcher m16=ld16.matcher(c);
                if(m16.matches()) {
                    var v=AsmOptimizerSmallAddressOps.resolveConstant(m16.group(1));
                    return v.isPresent()&&v.getAsLong()>=0x100L&&v.getAsLong()<=0xFFFFL;
                }
            }
            if(AsmOptimizerPeepholes.mentionsOverlap(c,xpBytes))return false;
        }
        return false;
    }

    /** True iff adding {@code addedBytes} inside {@code [targetIdx .. brIdx]} cannot push any
     *  enclosing short {@code jr}/{@code djnz} branch past its signed 8-bit displacement range. */
    private static boolean enclosingShortBranchesSafe(List<String> out, Map<String,String> verbatim,
            AsmOptimizerSmallAddressOps.FlagContext ctx, int targetIdx, int brIdx, int addedBytes) {
        if(addedBytes<=0)return true;
        int lo=Math.max(0,targetIdx-128), hi=Math.min(out.size(),brIdx+128);
        for(int k=lo;k<hi;k++) {
            if(k>=targetIdx&&k<=brIdx)continue;
            String raw=out.get(k);
            if(verbatim.containsKey(raw))continue;
            String c=codeLower(raw);
            if(c.isEmpty())continue;
            Matcher m=SHORT_BR_ANY.matcher(c);
            if(!m.matches())continue;
            Integer dst=ctx.labels.get(m.group(1));
            if(dst==null||ctx.duplicates.contains(m.group(1)))continue;
            int minEnd=Math.min(k,dst), maxEnd=Math.max(k,dst);
            // Only branches whose span crosses [targetIdx .. brIdx] grow by addedBytes.
            if(maxEnd<targetIdx||minEnd>brIdx)continue;
            boolean backward=dst<=k;
            int selfBytes=c.startsWith("djnz ")?3:2;
            long bound=backward?selfBytes:0;
            int first=backward?dst:k+1, end=backward?k:dst;
            for(int p=first;p<end;p++) {
                int b=AsmOptimizerRelativeTransfers.instructionBytes(verbatim.getOrDefault(out.get(p),out.get(p)));
                if(b<0)return false;
                bound+=b;
                if(bound+addedBytes>(backward?128:127))return false;
            }
            if(bound+addedBytes>(backward?128:127))return false;
        }
        return true;
    }

    /** Fully unroll small single-entry constant-count {@code djnz} loops ({@code 2 <= count <= 16},
     *  1–2 straight-line instructions, total unrolled size <= 80 bytes) without ever overflowing
     *  any enclosing {@code jr}/{@code djnz}. Constant auto-increment byte/word fills (up to 32 bytes)
     *  into proven non-I/O addresses are widened to 32-bit {@code ld (xP+), xR} stores when divisible by 4. */
    static List<String> unrollSmallLoops(List<String> lines, Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        for(int brIdx=0;brIdx<out.size();brIdx++) {
            if(verbatim.containsKey(out.get(brIdx)))continue;
            String cBrRaw=code(out.get(brIdx));
            if(cBrRaw.isEmpty())continue;
            Matcher dm=DJNZ_EXACT.matcher(cBrRaw);
            if(!dm.matches())continue;
            String reg=dm.group(1).toLowerCase(Locale.ROOT);
            String loopLbl=dm.group(2).toLowerCase(Locale.ROOT);
            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            Integer targetObj=ctx.labels.get(loopLbl);
            if(targetObj==null||ctx.duplicates.contains(loopLbl))continue;
            int targetIdx=targetObj;
            if(targetIdx>=brIdx||brIdx-targetIdx>8)continue;
            if(!ctx.hasOnlySingleRef(loopLbl,brIdx))continue;

            // Collect 1..2 straight-line body instructions; reject labels, verbatim, control flow, or counter mentions.
            Set<String> regBytes=AsmPatterns.registerBytes(reg);
            List<Integer> bodyIdxs=new ArrayList<>(2);
            boolean bodyOk=true;
            int bodyBytes=0;
            for(int k=targetIdx+1;k<brIdx;k++) {
                String raw=out.get(k);
                if(AsmOptimizerSmallAddressOps.isOpaque(raw,verbatim)){bodyOk=false;break;}
                String lc=codeLower(raw);
                if(lc.isEmpty())continue;
                if(LABEL_LINE.matcher(lc).matches()||BODY_BARRIER.matcher(lc).matches()||lc.contains("'")){bodyOk=false;break;}
                if(AsmOptimizerPeepholes.mentionsOverlap(lc,regBytes)){bodyOk=false;break;}
                if(lc.matches("(?:ldi|ldir|ldd|lddr|cpi|cpir|cpd|cpdr)[bw]?(?: .+)?")||lc.equals("daa")){bodyOk=false;break;}
                int b=AsmOptimizerRelativeTransfers.instructionBytes(raw);
                if(b<0){bodyOk=false;break;}
                bodyBytes+=b;
                bodyIdxs.add(k);
                if(bodyIdxs.size()>2){bodyOk=false;break;}
            }
            if(!bodyOk||bodyIdxs.isEmpty())continue;

            // Find preheader `ld reg, count` with 2 <= count <= 32 (17..32 only for 32-bit fill widening)
            // and no intervening use/def of reg.
            int initIdx=-1;
            long count=-1;
            Pattern initPat=Pattern.compile("ld "+Pattern.quote(reg)+", (\\S+)");
            for(int k=targetIdx-1, scanned=0;k>=0&&scanned<5;k--) {
                if(AsmOptimizerSmallAddressOps.isOpaque(out.get(k),verbatim))break;
                String lc=codeLower(out.get(k));
                if(lc.isEmpty())continue;
                scanned++;
                if(LABEL_LINE.matcher(lc).matches()||BODY_BARRIER.matcher(lc).matches())break;
                Matcher im=initPat.matcher(lc);
                if(im.matches()) {
                    var cv=AsmOptimizer.parseAsmImmediate(im.group(1));
                    if(cv.isPresent()&&cv.getAsLong()>=2&&cv.getAsLong()<=32) {
                        initIdx=k;count=cv.getAsLong();
                    }
                    break;
                }
                if(AsmOptimizerPeepholes.mentionsOverlap(lc,regBytes))break;
            }
            if(initIdx<0)continue;

            int initBytes=AsmOptimizerRelativeTransfers.instructionBytes(out.get(initIdx));
            if(initBytes<0)initBytes=0;
            boolean regDeadAfter=AsmOptimizerAutoIncrement.regDead(ctx,brIdx+1,regBytes);
            String ind=out.get(bodyIdxs.get(0)).substring(0,
                    out.get(bodyIdxs.get(0)).length()-out.get(bodyIdxs.get(0)).stripLeading().length());

            // Fast path: widen constant auto-increment byte/word fills (1 or 2 identical stores/iter)
            // into 32-bit `ld (xP+), xR` stores when total bytes is a multiple of 4 (<= 32 B)
            // and xP is initialized to a proven non-I/O address.
            List<String> replacement=null;
            int addedBytes=0;
            String b0Code=codeLower(out.get(bodyIdxs.get(0)));
            boolean uniformFill=bodyIdxs.size()==1
                    ||(bodyIdxs.size()==2&&b0Code.equals(codeLower(out.get(bodyIdxs.get(1)))));
            if(uniformFill) {
                Matcher fm=FILL_IMM_BODY.matcher(b0Code);
                if(fm.matches()) {
                    boolean isByte=fm.group(1).equals("ldb");
                    String xp=fm.group(2);
                    var iv=AsmOptimizer.parseAsmImmediate(fm.group(3));
                    long totalBytes=(isByte?count:(count*2))*bodyIdxs.size();
                    if(iv.isPresent()&&(totalBytes%4)==0&&totalBytes/4<=8
                            &&preheaderNonIoAddress(out,verbatim,targetIdx,xp)) {
                        long v=iv.getAsLong();
                        long val32=isByte?((v&0xFFL)*0x01010101L):(((v&0xFFFFL)<<16)|(v&0xFFFFL));
                        int n32=(int)(totalBytes/4);
                        Set<String> xpBytes=AsmPatterns.registerBytes(xp);
                        String already=preheaderAlreadyHolds32(out,verbatim,targetIdx,regDeadAfter?initIdx:-1,xp,val32);
                        if(already!=null&&!regDeadAfter&&!Collections.disjoint(AsmPatterns.registerBytes(already),regBytes))already=null;
                        String chosen32=already; boolean needSave=false, needLoad=(already==null);
                        if(chosen32==null) {
                            for(String cand:FILL_REGS32) {
                                Set<String> cb=AsmPatterns.registerBytes(cand);
                                if(!Collections.disjoint(cb,xpBytes))continue;
                                if(!regDeadAfter&&!Collections.disjoint(cb,regBytes))continue;
                                if(AsmOptimizerAutoIncrement.regDead(ctx,brIdx+1,cb)){chosen32=cand;break;}
                            }
                        }
                        if(chosen32==null&&count>=4&&!AsmOptimizerAutoIncrement.preheaderInitializesSp(out,verbatim,targetIdx)) {
                            for(String cand:FILL_REGS32) {
                                Set<String> cb=AsmPatterns.registerBytes(cand);
                                if(!Collections.disjoint(cb,xpBytes))continue;
                                if(!regDeadAfter&&!Collections.disjoint(cb,regBytes))continue;
                                chosen32=cand;needSave=true;break;
                            }
                        }
                        if(chosen32!=null) {
                            int ldBytes=!needLoad?0:((val32>=0&&val32<=7)?3:6);
                            int newBytes=(needSave?2:0)+ldBytes+(n32*3);
                            addedBytes=newBytes-(bodyBytes+3)-(regDeadAfter?initBytes:0);
                            if(enclosingShortBranchesSafe(out,verbatim,ctx,targetIdx,brIdx,addedBytes)) {
                                replacement=new ArrayList<>(n32+4);
                                if(needSave)replacement.add(ind+"push "+chosen32);
                                if(needLoad)replacement.add(ind+"ld "+chosen32+", "+val32);
                                String firstStore=ind+"ld ("+xp+"+), "+chosen32;
                                int cm0=out.get(bodyIdxs.get(0)).indexOf(';');
                                replacement.add(cm0<0?firstStore:(firstStore+" "+out.get(bodyIdxs.get(0)).substring(cm0)));
                                for(int r=1;r<n32;r++)replacement.add(firstStore);
                                if(needSave)replacement.add(ind+"pop "+chosen32);
                            }
                        }
                    }
                }
            }

            // Generic unroll path: repeat 1..2 instruction body `count` times when count <= 16 and total <= 80 B.
            if(replacement==null) {
                if(count>16||count*bodyBytes>80)continue;
                addedBytes=(int)((count-1)*bodyBytes)-3-(regDeadAfter?initBytes:0);
                if(!enclosingShortBranchesSafe(out,verbatim,ctx,targetIdx,brIdx,addedBytes))continue;
                replacement=new ArrayList<>((int)(count*bodyIdxs.size())+2);
                List<String> rawBody=new ArrayList<>(bodyIdxs.size());
                List<String> strippedBody=new ArrayList<>(bodyIdxs.size());
                for(int idx:bodyIdxs) {
                    String r=out.get(idx);
                    rawBody.add(r);
                    int cm=r.indexOf(';');
                    strippedBody.add(cm<0?r:r.substring(0,cm).stripTrailing());
                }
                replacement.addAll(rawBody);
                for(int iter=1;iter<count;iter++)replacement.addAll(strippedBody);
            }

            // Preserve any comments on deleted lines (brIdx; initIdx if deleted; body comments already in first copy).
            String brRaw=out.get(brIdx);
            int brCm=brRaw.indexOf(';');
            if(brCm>=0)replacement.add(ind+brRaw.substring(brCm));

            // Rewrite initIdx BEFORE modifying [targetIdx .. brIdx] so initIdx < targetIdx stays exact.
            String initRaw=out.get(initIdx);
            int initCm=initRaw.indexOf(';');
            String initInd=initRaw.substring(0,initRaw.length()-initRaw.stripLeading().length());
            boolean removeInit=false;
            if(regDeadAfter) {
                if(initCm>=0)out.set(initIdx,initInd+initRaw.substring(initCm));
                else removeInit=true;
            } else {
                out.set(initIdx,initInd+"ld "+reg+", 0"+(initCm<0?"":" "+initRaw.substring(initCm)));
            }
            out.subList(targetIdx,brIdx+1).clear();
            out.addAll(targetIdx,replacement);
            if(removeInit) {
                out.remove(initIdx);
                brIdx=targetIdx+replacement.size()-2;
            } else {
                brIdx=targetIdx+replacement.size()-1;
            }
            ctx=null; // line indices shifted
        }
        return out;
    }
}

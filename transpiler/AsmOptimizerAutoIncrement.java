import java.util.*;
import java.util.regex.*;

/** Generic TLCS-900H multi-access strided auto-increment folding and provably
 *  safe unrolled auto-increment block-copy selection ({@code ldir}/{@code ldirw}). */
final class AsmOptimizerAutoIncrement {
    private static final String SYMBOL="[A-Za-z_.$][\\w.$]*";
    private static final String R32="x(?:wa|bc|de|hl|ix|iy|iz)";
    private static final Pattern LABEL=Pattern.compile(SYMBOL+":");
    private static final Pattern INC_PTR=Pattern.compile("inc (\\S+), ("+R32+")");
    private static final Pattern ADD_PTR=Pattern.compile("add ("+R32+"), (\\S+)");
    private static final Pattern LDA_PTR=Pattern.compile("lda ("+R32+"), \\1\\+(\\S+)");
    private static final Pattern TOKEN=Pattern.compile("[a-z_.$][\\w.$]*");
    private static final Pattern CONTROL=Pattern.compile("(?:jr|jrl|jp|call|calr|callh|ret|reti|djnz|swi)\\b.*");
    private static final Pattern SIMPLE_SAFE=Pattern.compile(
            "(?:ldb|ldw|ldl|add[bw]?|sub[bw]?|adc|sbc|and[bw]?|or[bw]?|xor[bw]?|cp[bw]?|inc[bw]?|dec[bw]?|"
          + "bit|set|res|chg|stcf|ldcf|andcf|orcf|xorcf|tset|sll|sla|srl|sra|rl|rr|rlc|rrc|pushw?|extz|exts|nop|rcf|scf|ccf|cpl|neg)\\b.*");

    private static final Pattern RET_CC_PAT=Pattern.compile("ret [a-z]+");
    private static final Pattern RD_CALL=Pattern.compile("(?:call|calr) ("+SYMBOL+")");
    private static final Pattern RD_UJ=Pattern.compile("(?:jr|jrl|jp) ("+SYMBOL+")");
    private static final Pattern RD_CJ=Pattern.compile("(?:jr|jrl|jp) [a-z]+, ("+SYMBOL+")");
    private static final Pattern RD_DJ=Pattern.compile("djnz ([^,]+), ("+SYMBOL+")");
    private static final Pattern RD_PUSH=Pattern.compile("push ([a-z0-9]+)");
    private static final Pattern RD_POP=Pattern.compile("pop ([a-z0-9]+)");
    private static final Pattern RD_EXT=Pattern.compile("(?:extz|exts) (x?(?:wa|bc|de|hl|ix|iy|iz))");
    private static final Pattern RD_LDI0=Pattern.compile("(?:ldi|ldir|ldd|lddr)[bw]?");
    private static final Pattern RD_LDI1=Pattern.compile("(?:ldi|ldir|ldd|lddr)[bw]? .+");
    private static final Pattern RD_LD=Pattern.compile("(?:ld|lda) ([a-z0-9]+), (.+)");
    private static final Pattern RD_ZERO=Pattern.compile("(?:xor|sub) ([a-z0-9]+), \\1");
    private static final Pattern POST_OP_PAT=Pattern.compile("(?:ld[bwl]?|add[bw]?|sub[bw]?|adc|sbc|and[bw]?|or[bw]?|xor[bw]?|cp[bw]?|bit|set|res|chg) .+");

    private static String code(String raw) {
        return AsmOptimizerSmallAddressOps.normalizeCode(raw,true);
    }
    private static String indent(String raw) {
        return raw.substring(0,raw.length()-raw.stripLeading().length());
    }
    private static String trailingComment(String raw) {
        int c=raw.indexOf(';');return c<0?"":" "+raw.substring(c);
    }
    private static String commentOnly(String raw) {
        int c=raw.indexOf(';');return c<0?null:indent(raw)+raw.substring(c);
    }
    private static int regWidth(String reg) {
        return AsmPatterns.registerBytes(reg).size();
    }
    private static boolean mentionsOverlap(String expr,Set<String> targetBytes) {
        Matcher t=TOKEN.matcher(expr);
        while(t.find()) {
            Set<String> b=AsmPatterns.registerBytes(t.group());
            if(!b.isEmpty()&&!Collections.disjoint(b,targetBytes))return true;
        }
        return false;
    }

    private record MemAccess(int index,int offset,int width,String memText) {}

    /** Match a single load/store instruction whose only reference to {@code xreg} (or any
     *  sub-register of {@code xreg}) is a plain {@code (xreg)} or {@code (xreg+d)} operand. */
    private static MemAccess parseAccess(String c,String xreg,Set<String> ptrBytes) {
        Pattern memPat=Pattern.compile("\\("+xreg+"(?:\\+(0x[0-9a-f]+|\\d+))?\\)");
        int width;
        String other;
        Matcher m;
        if((m=Pattern.compile("ld ([a-z0-9]+), ("+memPat.pattern()+")").matcher(c)).matches()) {
            other=m.group(1);width=regWidth(other);
        } else if((m=Pattern.compile("ld ("+memPat.pattern()+"), ([a-z0-9]+)").matcher(c)).matches()) {
            other=m.group(3);width=regWidth(other);
        } else if((m=Pattern.compile("ldb ("+memPat.pattern()+"), (\\S+)").matcher(c)).matches()) {
            other=m.group(3);width=1;
        } else if((m=Pattern.compile("ldw ("+memPat.pattern()+"), (\\S+)").matcher(c)).matches()) {
            other=m.group(3);width=2;
        } else {
            return null;
        }
        if(width!=1&&width!=2&&width!=4)return null;
        if(mentionsOverlap(other,ptrBytes))return null;
        String memText=c.contains(", (")?m.group(2):m.group(1);
        Matcher om=memPat.matcher(memText);
        if(!om.matches())return null;
        int offset=0;
        if(om.group(1)!=null) {
            var parsed=AsmOptimizer.parseAsmImmediate(om.group(1));
            if(parsed.isEmpty()||parsed.getAsLong()<0||parsed.getAsLong()>127)return null;
            offset=(int)parsed.getAsLong();
        }
        return new MemAccess(-1,offset,width,memText);
    }

    /** Fold contiguous {@code (xreg), (xreg+w0), ..., (xreg+N-wk)} accesses followed by
     *  {@code inc N, xreg} (or flag-dead {@code add xreg, N}) into {@code (xreg+)} post-increments. */
    static List<String> foldStridedAutoIncrement(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        AsmOptimizerSmallAddressOps.FlagContext ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
        for(int i=0;i<out.size();i++) {
            if(verbatim.containsKey(out.get(i)))continue;
            String c=code(out.get(i));
            String xreg;long advance;boolean isAdd;
            Matcher mi=INC_PTR.matcher(c), ma=ADD_PTR.matcher(c), ml=LDA_PTR.matcher(c);
            if(mi.matches()) {
                var v=AsmOptimizer.parseAsmImmediate(mi.group(1));
                if(v.isEmpty())continue;
                advance=v.getAsLong();xreg=mi.group(2);isAdd=false;
            } else if(ml.matches()) {
                var v=AsmOptimizer.parseAsmImmediate(ml.group(2));
                if(v.isEmpty())continue;
                advance=v.getAsLong();xreg=ml.group(1);isAdd=false;
            } else if(ma.matches()) {
                var v=AsmOptimizer.parseAsmImmediate(ma.group(2));
                if(v.isEmpty())continue;
                advance=v.getAsLong();xreg=ma.group(1);isAdd=true;
            } else {
                continue;
            }
            if(advance<2||advance>128)continue;
            Set<String> ptrBytes=AsmPatterns.registerBytes(xreg);
            List<MemAccess> rev=new ArrayList<>();
            boolean valid=true;
            for(int k=i-1;k>=0&&rev.size()<=32;k--) {
                String rawK=out.get(k);
                String ck=code(verbatim.getOrDefault(rawK,rawK));
                if(ck.isEmpty())continue;
                if(LABEL.matcher(ck).matches()||CONTROL.matcher(ck).matches())break;
                if(!mentionsOverlap(ck,ptrBytes))continue;
                if(verbatim.containsKey(rawK)){valid=false;break;}
                MemAccess acc=parseAccess(ck,xreg,ptrBytes);
                if(acc==null){valid=false;break;}
                rev.add(new MemAccess(k,acc.offset,acc.width,acc.memText));
                if(acc.offset==0)break;
            }
            if(!valid||rev.size()<2)continue;
            Collections.reverse(rev);
            int expected=0;
            for(MemAccess a:rev) {
                if(a.offset!=expected){valid=false;break;}
                expected+=a.width;
            }
            if(!valid||expected!=advance)continue;
            if(isAdd&&!ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL))continue;
            for(MemAccess a:rev) {
                String raw=out.get(a.index);
                int cm=raw.indexOf(';');
                String head=cm<0?raw:raw.substring(0,cm);
                String repl=Pattern.compile("\\("+xreg+"(?:\\+(?:0[xX][0-9a-fA-F]+|\\d+))?\\)",Pattern.CASE_INSENSITIVE)
                        .matcher(head).replaceFirst("("+xreg+"+)");
                out.set(a.index,repl+(cm<0?"":raw.substring(cm)));
            }
            String co=commentOnly(out.get(i));
            out.set(i,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
            ctx.invalidateSummaries();
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }

    /** Conservative register-byte liveness check: returns {@code true} only when every
     *  byte in {@code targetBytes} is overwritten before being read on all reachable paths. */
    static boolean regDead(AsmOptimizerSmallAddressOps.FlagContext ctx,int startIdx,Set<String> targetBytes) {
        return regDead(ctx.lines,ctx.verbatim,ctx.labels,ctx.duplicates,startIdx,targetBytes,ctx,new HashSet<>(),true);
    }
    static boolean regDead(List<String> lines,Map<String,String> verbatim,
                           Map<String,Integer> labels,Set<String> duplicates,
                           int startIdx,Set<String> targetBytes) {
        return regDead(lines,verbatim,labels,duplicates,startIdx,targetBytes,null,new HashSet<>(),true);
    }

    private static String lowHalfReg(String reg) {
        if(reg.startsWith("x")&&reg.length()==3)return reg.substring(1);
        return switch(reg) {
            case "wa" -> "a"; case "bc" -> "c"; case "de" -> "e"; case "hl" -> "l";
            case "ix" -> "ixl"; case "iy" -> "iyl"; case "iz" -> "izl";
            default -> null;
        };
    }

    private static boolean regDead(List<String> lines,Map<String,String> verbatim,
                                   Map<String,Integer> labels,Set<String> duplicates,
                                   int startIdx,Set<String> targetBytes,
                                   AsmOptimizerSmallAddressOps.FlagContext callerCtx,
                                   Set<Integer> visitingRets,boolean followRetAndCall) {
        List<String> byteList=new ArrayList<>(targetBytes);
        int allMask=(1<<byteList.size())-1;
        if(allMask==0||byteList.size()>4)return false;
        return regSurviving(lines,verbatim,labels,duplicates,startIdx,byteList,allMask,
                callerCtx,visitingRets,new HashSet<>(),followRetAndCall)==0;
    }

    private static final Set<String> VERBATIM_STACK_SAFE=Set.of("ei","di","scf","rcf","ccf","zcf","nop",
            "stcf","ldcf","andcf","orcf","xorcf","tset","chg","mirr","daa","ldf","incf","decf",
            "bs1f","bs1b","paa","rld","rrd","cpi","cpir","cpd","cpdr","ldc","ldx");
    /** Conservatively true unless every path through local {@code callee} touches the stack only via
     *  balanced push/pop and calls of callees that satisfy the same condition. */
    private static boolean calleeMayReadStack(List<String> lines,Map<String,String> verbatim,
                                              Map<String,Integer> labels,Set<String> duplicates,String callee) {
        return calleeMayReadStack(lines,verbatim,labels,duplicates,callee,new HashSet<>());
    }
    private static boolean calleeMayReadStack(List<String> lines,Map<String,String> verbatim,
                                              Map<String,Integer> labels,Set<String> duplicates,
                                              String callee,Set<String> visiting) {
        Integer start=labels.get(callee);
        if(start==null||duplicates.contains(callee)||visiting.size()>6)return true;
        if(!visiting.add(callee))return false; // recursion: judged by the outer visit
        try {
            ArrayDeque<int[]> work=new ArrayDeque<>();
            Set<Long> seen=new HashSet<>();
            work.add(new int[]{start,0});
            while(!work.isEmpty()) {
                int[] st=work.removeFirst();int i=st[0], depth=st[1];
                if(i>=lines.size()||depth>128||seen.size()>2000)return true;
                if(!seen.add((((long)i)<<8)|depth))continue;
                String raw=lines.get(i);
                if(raw.startsWith(";@cc900-block"))return true;
                String c=code(verbatim.getOrDefault(raw,raw));
                if(c.isEmpty()||LABEL.matcher(c).matches()){work.add(new int[]{i+1,depth});continue;}
                if(verbatim.containsKey(raw)) {
                    // Flag/bank/misc instructions the runtime front end keeps verbatim.
                    String op=c.split("\\s+",2)[0];
                    if(!VERBATIM_STACK_SAFE.contains(op)||c.matches(".*\\b(?:xsp|sp)\\b.*"))return true;
                    work.add(new int[]{i+1,depth});continue;
                }
                if(c.equals("ret")||RET_CC_PAT.matcher(c).matches()) {
                    if(depth!=0)return true;
                    if(c.length()>3)work.add(new int[]{i+1,depth});
                    continue;
                }
                if(c.equals("reti")||c.startsWith("retd "))return true;
                if(c.startsWith("push ")||c.startsWith("pushw ")||RD_POP.matcher(c).matches()||c.startsWith("popw ")) {
                    if(c.matches(".*\\b(?:xsp|sp)\\b.*"))return true;
                    String operand=c.substring(c.indexOf(' ')+1).strip();
                    int width=c.startsWith("pushw ")||c.startsWith("popw ")?2
                            :operand.matches("x(?:wa|bc|de|hl|ix|iy|iz)")?4
                            :operand.matches("wa|bc|de|hl|ix|iy|iz|sr")?2:0;
                    if(width==0)return true;
                    int next=c.startsWith("push")?depth+width:depth-width;
                    if(next<0)return true;
                    work.add(new int[]{i+1,next});continue;
                }
                Matcher adj=Pattern.compile("(?:lda xsp, xsp([+-])(\\d+)|(inc|dec) (\\d+), xsp)").matcher(c);
                if(adj.matches()) {
                    int n=Integer.parseInt(adj.group(2)!=null?adj.group(2):adj.group(4));
                    boolean drop=adj.group(1)!=null?adj.group(1).equals("+"):adj.group(3).equals("inc");
                    int next=drop?depth-n:depth+n;
                    if(next<0)return true;
                    work.add(new int[]{i+1,next});continue;
                }
                Matcher own=Pattern.compile("\\(xsp(?:\\+(\\d+))?\\)").matcher(c);
                if(own.find()) {
                    // Accesses inside the callee's own pushes are fine; anything deeper may be the caller's.
                    int n=own.group(1)==null?0:Integer.parseInt(own.group(1));
                    String rest=c.substring(0,own.start())+c.substring(own.end());
                    if(n+4>depth||rest.matches(".*\\b(?:xsp|sp)\\b.*"))return true;
                    work.add(new int[]{i+1,depth});continue;
                }
                if(c.matches(".*\\b(?:xsp|sp)\\b.*"))return true;
                Matcher call=RD_CALL.matcher(c);
                if(call.matches()) {
                    if(calleeMayReadStack(lines,verbatim,labels,duplicates,call.group(1),visiting))return true;
                    work.add(new int[]{i+1,depth});continue;
                }
                Matcher uj=RD_UJ.matcher(c), cj=RD_CJ.matcher(c), dj=RD_DJ.matcher(c);
                String target=uj.matches()?uj.group(1):cj.matches()?cj.group(1):dj.matches()?dj.group(2):null;
                if(target!=null) {
                    Integer dest=labels.get(target);
                    if(dest==null||duplicates.contains(target))return true;
                    work.add(new int[]{dest,depth});
                    if(!uj.matches())work.add(new int[]{i+1,depth});
                    continue;
                }
                if(CONTROL.matcher(c).matches()||c.equals("halt"))return true;
                work.add(new int[]{i+1,depth});
            }
            return false;
        } finally { visiting.remove(callee); }
    }

    /** If {@code push reg} at {@code pushIdx} is purely a callee-save whose pushed slot is never
     *  inspected via {@code sp}/{@code xsp} and is always restored back into the exact same {@code reg}
     *  before any exit, return the set of matching {@code pop reg} line indices; otherwise {@code null}. */
    private static Set<Integer> findPureSaveRestores(List<String> lines,Map<String,String> verbatim,
                                                     Map<String,Integer> labels,Set<String> duplicates,
                                                     int pushIdx,String reg) {
        ArrayDeque<int[]> work=new ArrayDeque<>();
        Set<Long> seen=new HashSet<>();
        Set<Integer> matchingPops=new HashSet<>();
        work.add(new int[]{pushIdx+1,0});
        while(!work.isEmpty()) {
            int[] st=work.removeFirst();int i=st[0], depth=st[1];
            if(i>=lines.size()||depth>16||seen.size()>600)return null;
            if(!seen.add((((long)i)<<5)|depth))continue;
            String raw=lines.get(i);
            if(raw.startsWith(";@cc900-block"))return null;
            String c=code(verbatim.getOrDefault(raw,raw));
            if(c.isEmpty()||LABEL.matcher(c).matches()){work.add(new int[]{i+1,depth});continue;}
            if(c.equals("ret")||RET_CC_PAT.matcher(c).matches()||c.equals("reti")||c.startsWith("retd "))return null;
            if(c.matches(".*\\b(?:xsp|sp)\\b.*"))return null;
            if(c.startsWith("push ")||c.startsWith("pushw ")){work.add(new int[]{i+1,depth+1});continue;}
            Matcher pm=RD_POP.matcher(c);
            if(pm.matches()) {
                if(depth>0){work.add(new int[]{i+1,depth-1});continue;}
                if(!pm.group(1).equals(reg))return null;
                matchingPops.add(i);
                continue;
            }
            if(RD_CALL.matcher(c).matches()) {
                // The callee may read the saved slot through xsp (stack-passed argument).
                Matcher cm=RD_CALL.matcher(c);cm.matches();
                if(calleeMayReadStack(lines,verbatim,labels,duplicates,cm.group(1)))return null;
                work.add(new int[]{i+1,depth});continue;
            }
            Matcher uj=RD_UJ.matcher(c);
            if(uj.matches()) {
                if(!AsmPatterns.registerBytes(uj.group(1)).isEmpty())return null;
                Integer dest=labels.get(uj.group(1));
                if(dest==null||duplicates.contains(uj.group(1)))return null;
                work.add(new int[]{dest,depth});continue;
            }
            Matcher cj=RD_CJ.matcher(c);
            if(cj.matches()) {
                Integer dest=labels.get(cj.group(1));
                if(dest==null||duplicates.contains(cj.group(1)))return null;
                work.add(new int[]{dest,depth});work.add(new int[]{i+1,depth});continue;
            }
            Matcher dj=RD_DJ.matcher(c);
            if(dj.matches()) {
                Integer dest=labels.get(dj.group(2));
                if(dest==null||duplicates.contains(dj.group(2)))return null;
                work.add(new int[]{dest,depth});work.add(new int[]{i+1,depth});continue;
            }
            if(c.startsWith("ld ")||SIMPLE_SAFE.matcher(c).matches()||RD_LDI0.matcher(c).matches()||RD_LDI1.matcher(c).matches()) {
                work.add(new int[]{i+1,depth});continue;
            }
            return null;
        }
        return matchingPops.isEmpty()?null:matchingPops;
    }

    /** Returns {@code 0} if every byte in {@code initialMask} is killed before any read on every path,
     *  {@code -1} on any read/hazard, or the surviving live-byte bitmask reaching {@code ret} when
     *  summarizing a local callee ({@code followRet == false}). */
    private static int regSurviving(List<String> lines,Map<String,String> verbatim,
                                    Map<String,Integer> labels,Set<String> duplicates,
                                    int startIdx,List<String> byteList,int initialMask,
                                    AsmOptimizerSmallAddressOps.FlagContext callerCtx,
                                    Set<Integer> visitingRets,Set<String> visitingCallees,boolean followRet) {
        ArrayDeque<int[]> work=new ArrayDeque<>();
        Set<Integer> seen=new HashSet<>();
        Map<Integer,Integer> restoredMaskAtPop=null;
        work.add(new int[]{startIdx,initialMask});
        int survivedAtRet=0;
        while(!work.isEmpty()) {
            int[] st=work.removeFirst();int i=st[0], live=st[1];
            if(live==0&&(restoredMaskAtPop==null||!restoredMaskAtPop.containsKey(i)))continue;
            if(i>=lines.size()||seen.size()>1000)return -1;
            if(!seen.add((i<<4)|live))continue;
            String rawLine=lines.get(i);
            if(rawLine.startsWith(";@cc900-block"))return -1;
            String c=code(verbatim.getOrDefault(rawLine,rawLine));
            if(c.isEmpty()||LABEL.matcher(c).matches()){work.add(new int[]{i+1,live});continue;}
            Set<String> liveSet=new HashSet<>();
            for(int b=0;b<byteList.size();b++)if((live&(1<<b))!=0)liveSet.add(byteList.get(b));
            if(c.equals("ret")||RET_CC_PAT.matcher(c).matches()) {
                if(!followRet) {
                    survivedAtRet|=live;
                    if(c.length()>3)work.add(new int[]{i+1,live});
                    continue;
                }
                if(visitingRets.size()>=6||!visitingRets.add(i))return -1;
                try {
                    if(callerCtx==null)callerCtx=new AsmOptimizerSmallAddressOps.FlagContext(lines,verbatim);
                    Set<Integer> callers=callerCtx.localCallerSites(i);
                    if(callers==null)return -1;
                    for(int caller:callers) {
                        if(regSurviving(lines,verbatim,labels,duplicates,caller+1,byteList,live,
                                callerCtx,visitingRets,visitingCallees,true)!=0)return -1;
                    }
                } finally { visitingRets.remove(i); }
                if(c.length()>3)work.add(new int[]{i+1,live});
                continue;
            }
            Matcher call=RD_CALL.matcher(c);
            if(call.matches()) {
                String callee=call.group(1);
                Integer dest=labels.get(callee);
                if(dest!=null&&!duplicates.contains(callee)&&visitingCallees.size()<5&&visitingCallees.add(callee)) {
                    int rem;
                    try {
                        rem=regSurviving(lines,verbatim,labels,duplicates,dest,byteList,live,
                                callerCtx,visitingRets,visitingCallees,false);
                    } finally { visitingCallees.remove(callee); }
                    if(rem<0)return -1;
                    if(rem!=0)work.add(new int[]{i+1,rem});
                    continue;
                }
                return -1;
            }
            Matcher push=RD_PUSH.matcher(c);
            if(push.matches()&&!AsmPatterns.registerBytes(push.group(1)).isEmpty()) {
                Set<String> pb=AsmPatterns.registerBytes(push.group(1));
                if(Collections.disjoint(pb,liveSet)){work.add(new int[]{i+1,live});continue;}
                Set<Integer> pops=findPureSaveRestores(lines,verbatim,labels,duplicates,i,push.group(1));
                if(pops==null)return -1;
                int savedMask=0;
                for(int b=0;b<byteList.size();b++)if((live&(1<<b))!=0&&pb.contains(byteList.get(b)))savedMask|=(1<<b);
                if(restoredMaskAtPop==null)restoredMaskAtPop=new HashMap<>();
                for(int p:pops) {
                    restoredMaskAtPop.merge(p,savedMask,(a,b)->a|b);
                    // Even if the body kills all live bytes before `p`, the restore at `p` re-introduces savedMask!
                    work.add(new int[]{p+1,savedMask});
                }
                work.add(new int[]{i+1,live});
                continue;
            }
            Matcher uj=RD_UJ.matcher(c);
            if(uj.matches()&&AsmPatterns.registerBytes(uj.group(1)).isEmpty()) {
                Integer dest=labels.get(uj.group(1));
                if(dest==null||duplicates.contains(uj.group(1)))return -1;
                work.add(new int[]{dest,live});continue;
            }
            Matcher cj=RD_CJ.matcher(c);
            if(cj.matches()) {
                Integer dest=labels.get(cj.group(1));
                if(dest==null||duplicates.contains(cj.group(1)))return -1;
                work.add(new int[]{dest,live});work.add(new int[]{i+1,live});continue;
            }
            Matcher dj=RD_DJ.matcher(c);
            if(dj.matches()) {
                if(mentionsOverlap(dj.group(1),liveSet))return -1;
                Integer dest=labels.get(dj.group(2));
                if(dest==null||duplicates.contains(dj.group(2)))return -1;
                work.add(new int[]{dest,live});work.add(new int[]{i+1,live});continue;
            }
            Matcher pop=RD_POP.matcher(c);
            if(pop.matches()&&!AsmPatterns.registerBytes(pop.group(1)).isEmpty()) {
                int nextLive=clearCovered(live,byteList,AsmPatterns.registerBytes(pop.group(1)));
                if(restoredMaskAtPop!=null)nextLive|=restoredMaskAtPop.getOrDefault(i,0);
                work.add(new int[]{i+1,nextLive});continue;
            }
            Matcher ext=RD_EXT.matcher(c);
            if(ext.matches()) {
                String r=ext.group(1), lo=lowHalfReg(r);
                Set<String> loBytes=AsmPatterns.registerBytes(lo);
                if(!Collections.disjoint(loBytes,liveSet))return -1;
                Set<String> hiBytes=new HashSet<>(AsmPatterns.registerBytes(r));
                hiBytes.removeAll(loBytes);
                int nextLive=clearCovered(live,byteList,hiBytes);
                work.add(new int[]{i+1,nextLive});continue;
            }
            if(RD_LDI0.matcher(c).matches()) {
                if(!Collections.disjoint(liveSet,AsmPatterns.registerBytes("xhl"))
                        ||!Collections.disjoint(liveSet,AsmPatterns.registerBytes("xde"))
                        ||!Collections.disjoint(liveSet,AsmPatterns.registerBytes("bc")))return -1;
                work.add(new int[]{i+1,live});continue;
            }
            if(RD_LDI1.matcher(c).matches()) {
                if(mentionsOverlap(c,liveSet)||!Collections.disjoint(liveSet,AsmPatterns.registerBytes("bc")))return -1;
                work.add(new int[]{i+1,live});continue;
            }
            Matcher ld=RD_LD.matcher(c);
            if(ld.matches()&&!AsmPatterns.registerBytes(ld.group(1)).isEmpty()) {
                if(mentionsOverlap(ld.group(2),liveSet))return -1;
                int nextLive=clearCovered(live,byteList,AsmPatterns.registerBytes(ld.group(1)));
                work.add(new int[]{i+1,nextLive});continue;
            }
            Matcher zero=RD_ZERO.matcher(c);
            if(zero.matches()&&!AsmPatterns.registerBytes(zero.group(1)).isEmpty()) {
                int nextLive=clearCovered(live,byteList,AsmPatterns.registerBytes(zero.group(1)));
                work.add(new int[]{i+1,nextLive});continue;
            }
            if(c.startsWith("ld ")||SIMPLE_SAFE.matcher(c).matches()) {
                if(mentionsOverlap(c,liveSet))return -1;
                work.add(new int[]{i+1,live});continue;
            }
            return -1;
        }
        return survivedAtRet;
    }

    private static int clearCovered(int live,List<String> byteList,Set<String> written) {
        int out=live;
        for(int b=0;b<byteList.size();b++)if(written.contains(byteList.get(b)))out&=~(1<<b);
        return out;
    }

    private static int nextInBlock(List<String> lines,int from) {
        int j=from;
        while(j<lines.size()&&!lines.get(j).startsWith(";@cc900-block")&&code(lines.get(j)).isEmpty())j++;
        if(j>=lines.size()||lines.get(j).startsWith(";@cc900-block")||LABEL.matcher(code(lines.get(j))).matches())return -1;
        return j;
    }

    /** Fold 3+ consecutive {@code ld tmp, (xhl+); ld (xde+), tmp} or {@code (xiy+)->(xix+)}
     *  8-bit/16-bit copies into {@code ldir}/{@code ldirw} when {@code tmp} and {@code V/H/N}
     *  are provably dead (saving/restoring {@code bc} if {@code bc} is not proved dead). */
    static List<String> foldUnrolledBlockCopy(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        final int LDIR_FLAGS=AsmOptimizerSmallAddressOps.F_V|AsmOptimizerSmallAddressOps.F_H|AsmOptimizerSmallAddressOps.F_N;
        Pattern loadPat=Pattern.compile("ld ([a-z0-9]+), \\((xhl|xiy)\\+\\)");
        AsmOptimizerSmallAddressOps.FlagContext ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
        for(int i=0;i<out.size();i++) {
            if(verbatim.containsKey(out.get(i)))continue;
            Matcher m1=loadPat.matcher(code(out.get(i)));
            if(!m1.matches())continue;
            String tmp=m1.group(1), src=m1.group(2);
            String dst=src.equals("xhl")?"xde":"xix";
            int width=regWidth(tmp);
            if(width!=1&&width!=2)continue;
            Set<String> tmpBytes=AsmPatterns.registerBytes(tmp);
            if(!Collections.disjoint(tmpBytes,AsmPatterns.registerBytes(src))
                    ||!Collections.disjoint(tmpBytes,AsmPatterns.registerBytes(dst)))continue;
            String expectedLoad="ld "+tmp+", ("+src+"+)";
            String expectedStore="ld ("+dst+"+), "+tmp;
            List<Integer> idxs=new ArrayList<>();
            int cur=i;
            while(cur>=0&&!verbatim.containsKey(out.get(cur))&&code(out.get(cur)).equals(expectedLoad)) {
                int st=nextInBlock(out,cur+1);
                if(st<0||verbatim.containsKey(out.get(st))||!code(out.get(st)).equals(expectedStore))break;
                idxs.add(cur);idxs.add(st);
                cur=nextInBlock(out,st+1);
            }
            int count=idxs.size()/2;
            if(count<3||count>65535)continue;
            int lastStore=idxs.get(idxs.size()-1);
            if(!ctx.flagsDead(lastStore,LDIR_FLAGS))continue;
            if(!regDead(ctx,lastStore+1,tmpBytes))continue;
            boolean bcDead=regDead(ctx,lastStore+1,AsmPatterns.registerBytes("bc"));
            String ind=indent(out.get(i));
            String op=width==1?"ldir":"ldirw";
            String blockOp=src.equals("xhl")?op:(op+" (xix+), (xiy+)");
            List<String> replacement=new ArrayList<>();
            if(!bcDead)replacement.add(ind+"push bc");
            replacement.add(ind+"ld bc, "+count+trailingComment(out.get(i)));
            replacement.add(ind+blockOp);
            if(!bcDead)replacement.add(ind+"pop bc");
            // Preserve any comments on subsequent replaced lines.
            for(int k=1;k<idxs.size();k++) {
                String co=commentOnly(out.get(idxs.get(k)));
                if(co!=null)replacement.add(co);
            }
            // Replace in-place from i..lastStore (only blank/comment lines could sit between idxs).
            List<String> between=new ArrayList<>();
            Set<Integer> idxSet=new HashSet<>(idxs);
            for(int k=i;k<=lastStore;k++)if(!idxSet.contains(k))between.add(out.get(k));
            replacement.addAll(between);
            out.subList(i,lastStore+1).clear();
            out.addAll(i,replacement);
            i+=replacement.size()-1;
            ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
        }
        return out;
    }

    private static final List<String> BASE_CANDIDATES=List.of("xhl","xde","xbc","xix","xiy","xiz","xwa");
    private static final Pattern ABS_SYM_MEM=Pattern.compile("\\(([a-z_.$][\\w.$]*)(?:([+-])(0x[0-9a-f]+|\\d+))?\\)");
    private static final Pattern EQU_DEF=Pattern.compile("^("+SYMBOL+")\\s+(?:equ|eval)\\s+(\\S+)$");
    private static final Pattern HOISTABLE_OP=Pattern.compile(
            "^(?:ld[bw]?|add[bw]?|sub[bw]?|adc|sbc|and[bw]?|or[bw]?|xor[bw]?|cp[bw]?|bit|set|res|inc[bw]|dec[bw])\\s+.+");

    private static final Pattern POST_INC_OP=Pattern.compile(
            "^(?:ld|ldb|ldw|add|addb|addw|sub|subb|subw|adc|sbc|and|andb|andw|or|orb|orw|xor|xorb|xorw|cp|cpb|cpw)$");

    /** Operand access width in bytes (1, 2, or 4) for post-increment-capable instructions, or -1 if unsupported. */
    private static int postIncAccessWidth(String c) {
        AsmPatterns.Instruction ins=AsmPatterns.parse(c);
        if(ins==null||!POST_INC_OP.matcher(ins.op()).matches())return -1;
        String op=ins.op();
        if(op.endsWith("b")&&!op.equals("sub"))return 1;
        if(op.endsWith("w"))return 2;
        String other=ins.left().startsWith("(")?ins.right():ins.left();
        int w=regWidth(other);
        return (w==1||w==2||w==4)?w:-1;
    }

    private record SymAccess(int index,long offset,int postWidth,String sym,String rawSym) {}

    /** Hoist a base pointer for clustered {@code (sym±off)} memory accesses within a
     *  straight-line basic block (contiguous sequential accesses emit {@code (xR+)} post-increments
     *  with {@code (xR)} on the last access; non-contiguous accesses within a 255-byte window use
     *  {@code (xR±d)}):
     *  - K >= 5 (contiguous) / K >= 6 (displaced) when an unused 32-bit register is provably dead after;
     *  - K >= 10 when wrapping with push/pop of an unused 32-bit register (no SP access inside span). */
    static List<String> foldClusteredSymbolBase(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        // Skip direct-page (0..0xFF) EQU symbols where (n8) is already 2 bytes.
        Set<String> directPage=new HashSet<>();
        for(String raw:out) {
            String c=code(verbatim.getOrDefault(raw,raw));
            Matcher eq=EQU_DEF.matcher(c);
            if(eq.matches()) {
                var v=AsmOptimizer.parseAsmImmediate(eq.group(2));
                if(v.isPresent()&&v.getAsLong()>=0&&v.getAsLong()<0x100)directPage.add(eq.group(1));
            }
        }
        AsmOptimizerSmallAddressOps.FlagContext ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
        int i=0;
        while(i<out.size()) {
            String ci=code(verbatim.getOrDefault(out.get(i),out.get(i)));
            if(ci.isEmpty()||LABEL.matcher(ci).matches()||CONTROL.matcher(ci).matches()
                    ||AsmOptimizerSmallAddressOps.isOpaque(out.get(i),verbatim)) {
                i++;continue;
            }
            // Scan one straight-line basic block [bbStart .. bbEnd).
            int bbStart=i, bbEnd=i;
            Map<String,List<SymAccess>> bySym=new LinkedHashMap<>();
            while(bbEnd<out.size()) {
                String raw=out.get(bbEnd);
                if(AsmOptimizerSmallAddressOps.isOpaque(raw,verbatim))break;
                String c=code(raw);
                if(c.isEmpty()){bbEnd++;continue;}
                if(LABEL.matcher(c).matches()||CONTROL.matcher(c).matches())break;
                int cm=raw.indexOf(';');
                String head=cm<0?raw:raw.substring(0,cm);
                if(!head.contains("\"")&&!head.contains("'")&&HOISTABLE_OP.matcher(c).matches()) {
                    // Require exactly one (...) memory operand on the line.
                    int open=c.indexOf('('), close=c.indexOf(')');
                    if(open>=0&&close>open&&c.indexOf('(',open+1)<0&&c.indexOf(')',close+1)<0) {
                        Matcher m=ABS_SYM_MEM.matcher(c.substring(open,close+1));
                        if(m.matches()) {
                            String sym=m.group(1);
                            if(!directPage.contains(sym)&&AsmPatterns.registerBytes(sym).isEmpty()
                                    &&!sym.matches("(?i)x?sp|sr|f|rfp|af|pc|0x.*|\\d.*")) {
                                long off=0;boolean okOff=true;
                                if(m.group(3)!=null) {
                                    var parsed=AsmOptimizer.parseAsmImmediate(m.group(3));
                                    if(parsed.isEmpty())okOff=false;
                                    else off=m.group(2).equals("-")?-parsed.getAsLong():parsed.getAsLong();
                                }
                                if(okOff) {
                                    int rawOpen=head.indexOf('(');
                                    String rawSym=head.substring(rawOpen+1,rawOpen+1+sym.length());
                                    bySym.computeIfAbsent(sym,k->new ArrayList<>())
                                            .add(new SymAccess(bbEnd,off,postIncAccessWidth(c),sym,rawSym));
                                }
                            }
                        }
                    }
                }
                bbEnd++;
            }
            boolean hoisted=false;
            for(var entry:bySym.entrySet()) {
                List<SymAccess> hits=entry.getValue();
                boolean contiguous=hits.size()>=5&&hits.get(0).postWidth>0;
                if(contiguous) {
                    for(int m=1;m<hits.size();m++) {
                        if(hits.get(m).postWidth<=0||hits.get(m).offset!=hits.get(m-1).offset+hits.get(m-1).postWidth) {
                            contiguous=false;break;
                        }
                    }
                }
                if(!contiguous&&hits.size()<6)continue;
                long minOff=Long.MAX_VALUE, maxOff=Long.MIN_VALUE;
                for(SymAccess h:hits){if(h.offset<minOff)minOff=h.offset;if(h.offset>maxOff)maxOff=h.offset;}
                if(!contiguous&&maxOff-minOff>255)continue;
                int first=hits.get(0).index, last=hits.get(hits.size()-1).index;
                // Collect all register bytes touched inside [first .. last], and detect any SP access.
                Set<String> usedBytes=new HashSet<>();
                boolean touchesSp=false;
                for(int k=first;k<=last;k++) {
                    String ck=code(out.get(k));
                    if(ck.isEmpty())continue;
                    if(ck.matches("(?:pushw?|pop) .*")||ck.matches(".*\\b(?:xsp|sp)\\b.*"))touchesSp=true;
                    Matcher t=TOKEN.matcher(ck);
                    while(t.find())usedBytes.addAll(AsmPatterns.registerBytes(t.group()));
                }
                // Prefer an unused register that is provably dead after `last` (no push/pop).
                String chosen=null;boolean needSave=false;
                for(String cand:BASE_CANDIDATES) {
                    Set<String> cb=AsmPatterns.registerBytes(cand);
                    if(!Collections.disjoint(cb,usedBytes))continue;
                    if(regDead(ctx,last+1,cb)) {
                        chosen=cand;needSave=false;break;
                    }
                }
                if(chosen==null&&hits.size()>=10&&!touchesSp) {
                    for(String cand:BASE_CANDIDATES) {
                        if(Collections.disjoint(AsmPatterns.registerBytes(cand),usedBytes)) {
                            chosen=cand;needSave=true;break;
                        }
                    }
                }
                if(chosen==null)continue;
                long baseOff=contiguous?hits.get(0).offset
                        :((minOff>=0&&maxOff<=127)?0:(maxOff-minOff<=127?minOff:minOff+128));
                String sym=hits.get(0).rawSym;
                String baseExpr=baseOff==0?sym:(baseOff>0?sym+"+"+baseOff:sym+baseOff);
                String ind=indent(out.get(first));
                for(int m=0;m<hits.size();m++) {
                    SymAccess h=hits.get(m);
                    String raw=out.get(h.index);
                    int cm=raw.indexOf(';');
                    String head=cm<0?raw:raw.substring(0,cm);
                    String memRepl;
                    if(contiguous) {
                        memRepl=(m<hits.size()-1)?("("+chosen+"+)"):("("+chosen+")");
                    } else {
                        long disp=h.offset-baseOff;
                        memRepl=disp==0?"("+chosen+")":(disp>0?"("+chosen+"+"+disp+")":"("+chosen+disp+")");
                    }
                    int open=head.indexOf('('), close=head.indexOf(')');
                    out.set(h.index,head.substring(0,open)+memRepl+head.substring(close+1)+(cm<0?"":raw.substring(cm)));
                }
                if(needSave)out.add(last+1,ind+"pop "+chosen);
                out.add(first,ind+"ld "+chosen+", "+baseExpr);
                if(needSave)out.add(first,ind+"push "+chosen);
                ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
                i=bbStart; // re-scan block in case another symbol cluster remains
                hoisted=true;
                break;
            }
            if(!hoisted)i=Math.max(bbEnd,i+1);
        }
        return out;
    }

    static List<String> fold(List<String> lines) { return fold(lines,Map.of()); }
    /** Drop a post-increment only when its updated pointer bytes are dead on every path.
     * Reject overlapping operands: e.g. LD HL,(XHL+) can change the loaded result. */
    static List<String> removeDeadPostIncrements(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        Pattern post=Pattern.compile("\\((x(?:wa|bc|de|hl|ix|iy|iz))\\+\\)");
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        for(int i=0;i<out.size();i++) {
            String raw=out.get(i);
            if(verbatim.containsKey(raw))continue;
            String c=code(raw);
            if(!POST_OP_PAT.matcher(c).matches())continue;
            Matcher m=post.matcher(c);
            if(!m.find())continue;
            String ptr=m.group(1);
            int begin=m.start(),end=m.end();
            if(m.find())continue; // multiple updating addresses require separate ordering proof
            Set<String> bytes=AsmPatterns.registerBytes(ptr);
            if(mentionsOverlap(c.substring(0,begin)+c.substring(end),bytes))continue;
            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            if(!regDead(ctx,i+1,bytes))continue;
            int cm=raw.indexOf(';');
            String head=cm<0?raw:raw.substring(0,cm);
            String replacement=Pattern.compile("\\("+ptr+"\\+\\)",Pattern.CASE_INSENSITIVE)
                    .matcher(head).replaceFirst("("+ptr+")");
            out.set(i,replacement+(cm<0?"":raw.substring(cm)));
        }
        return out;
    }

    /** True if the straight-line preheader right before {@code targetIdx} sets {@code xsp}
     *  (e.g. boot RAM-clear loops where pushing onto the stack would be overwritten by the fill). */
    static boolean preheaderInitializesSp(List<String> out,Map<String,String> verbatim,int targetIdx) {
        for(int k=targetIdx-1, scanned=0;k>=0&&scanned<16;k--) {
            if(AsmOptimizerSmallAddressOps.isOpaque(out.get(k),verbatim))break;
            String c=code(out.get(k));
            if(c.isEmpty())continue;
            scanned++;
            if(LABEL.matcher(c).matches()||CONTROL.matcher(c).matches())break;
            if(c.matches("ld x?sp, .+"))return true;
        }
        return false;
    }

    /** Single-entry byte fill loops: fetch the invariant immediate once, not on every store. */
    static List<String> hoistImmediateFills(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        Pattern store=Pattern.compile("ldb \\((x(?:wa|bc|de|hl|ix|iy|iz))\\+\\), (\\S+)");
        Pattern loop=Pattern.compile("djnz ([wabcdehl]|wa|bc|de|hl|ix|iy|iz), ("+SYMBOL+")");
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        Set<String> incRefs=AsmOptimizerSmallAddressOps.INCLUDED_REFS.get();
        for(int i=0;i<out.size();i++) {
            String label=code(out.get(i));
            if(!LABEL.matcher(label).matches()||verbatim.containsKey(out.get(i)))continue;
            int st=nextInBlock(out,i+1);
            if(st<0||verbatim.containsKey(out.get(st)))continue;
            Matcher sm=store.matcher(code(out.get(st)));
            if(!sm.matches())continue;
            var imm=AsmOptimizer.parseAsmImmediate(sm.group(2));
            if(imm.isEmpty()||imm.getAsLong()<0||imm.getAsLong()>255)continue;
            int br=nextInBlock(out,st+1);
            if(br<0||verbatim.containsKey(out.get(br)))continue;
            Matcher bm=loop.matcher(code(out.get(br)));
            String name=label.substring(0,label.length()-1);
            if(!bm.matches()||!bm.group(2).equals(name))continue;
            if(incRefs!=null&&incRefs.contains(name))continue;
            // Reject public/address-taken/multiple-entry labels, including opaque references.
            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            if(!ctx.hasOnlySingleRef(name,br))continue;
            int prev=i-1;while(prev>=0&&!AsmOptimizerSmallAddressOps.isOpaque(out.get(prev),verbatim)&&code(out.get(prev)).isEmpty())prev--;
            if(prev<0||AsmOptimizerSmallAddressOps.isOpaque(out.get(prev),verbatim))continue;
            Matcher init=Pattern.compile("ld "+Pattern.quote(bm.group(1))+", (\\S+)").matcher(code(out.get(prev)));
            if(!init.matches())continue;
            var n=AsmOptimizer.parseAsmImmediate(init.group(1));
            if(n.isEmpty()||n.getAsLong()<0||n.getAsLong()>65535)continue;
            long count=n.getAsLong()==0?(regWidth(bm.group(1))==1?256:65536):n.getAsLong();
            if(count<8)continue; // amortize load and optional save/restore
            Set<String> used=new HashSet<>(AsmPatterns.registerBytes(sm.group(1)));
            used.addAll(AsmPatterns.registerBytes(bm.group(1)));
            String chosen=null,pair=null;
            for(String r:List.of("a","c","e","l","w","b","d","h")) {
                if(!Collections.disjoint(used,AsmPatterns.registerBytes(r)))continue;
                if(regDead(ctx,br+1,AsmPatterns.registerBytes(r))){chosen=r;break;}
            }
            // Only save/restore via the stack when the fill cannot alias/overwrite the stack itself.
            if(chosen==null&&count<256&&!preheaderInitializesSp(out,verbatim,i)) {
                for(String r:List.of("a","c","e","l")) {
                    String p=switch(r){case "a"->"wa";case "c"->"bc";case "e"->"de";default->"hl";};
                    if(Collections.disjoint(used,AsmPatterns.registerBytes(p))){chosen=r;pair=p;break;}
                }
            }
            if(chosen==null)continue;
            String raw=out.get(st),ind=indent(raw);
            out.set(st,ind+"ld ("+sm.group(1)+"+), "+chosen+trailingComment(raw));
            if(pair!=null)out.add(br+1,ind+"pop "+pair);
            out.add(i,ind+"ld "+chosen+", "+imm.getAsLong());
            if(pair!=null)out.add(i,ind+"push "+pair);
            ctx=null; // line indices shifted
            i=br+(pair!=null?2:1);
        }
        return out;
    }
    static List<String> fold(List<String> lines,Map<String,String> verbatim) {
        List<String> out=foldStridedAutoIncrement(lines,verbatim);
        out=foldUnrolledBlockCopy(out,verbatim);
        out=foldClusteredSymbolBase(out,verbatim);
        return out;
    }
}

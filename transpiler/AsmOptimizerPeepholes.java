import java.util.*;
import java.util.regex.*;

/** Generic TLCS-900H local peepholes and flag-dead instruction selection. */
final class AsmOptimizerPeepholes {
    private static final String SYMBOL="[A-Za-z_.$][\\w.$]*";
    private static final String R32="x(?:wa|bc|de|hl|ix|iy|iz|sp)";
    private static final String R16="wa|bc|de|hl|ix|iy|iz";
    private static final Pattern LABEL=Pattern.compile(SYMBOL+":");
    private static final Pattern ZERO_DISP=Pattern.compile("\\(("+R32+")[+-](?:0x0+|0)\\)");
    private static final Pattern SELF_LD=Pattern.compile("ld ([a-z0-9]+), ([a-z0-9]+)");
    private static final Pattern LDA_ZERO=Pattern.compile("lda (x?(?:wa|bc|de|hl|ix|iy|iz|sp)), \\(?("+R32+")[+-](?:0x0+|0)\\)?");
    private static final Pattern LDA_SELF_OFF=Pattern.compile("lda ("+R32+"), \\(?\\1([+-])(0x[0-9a-f]+|\\d+)\\)?");
    private static final Pattern EXTZ32=Pattern.compile("extz (x(?:wa|bc|de|hl|ix|iy|iz))");
    private static final Pattern AND16=Pattern.compile("and ("+R16+"), (\\S+)");
    private static final Pattern LD16=Pattern.compile("ld ("+R16+"), (wa|bc|de|hl)");
    private static final Pattern SLL32=Pattern.compile("sll (\\S+), (x(?:wa|bc|de|hl|ix|iy|iz))");
    private static final Pattern TOKEN=Pattern.compile("[A-Za-z_.$][\\w.$]*");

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
    private static String lowByte(String r16) {
        return switch(r16) {
            case "wa" -> "a"; case "bc" -> "c"; case "de" -> "e"; case "hl" -> "l";
            case "ix" -> "ixl"; case "iy" -> "iyl"; case "iz" -> "izl";
            default -> null;
        };
    }

    static List<String> fold(List<String> lines) { return fold(lines,Map.of(),true); }
    static List<String> fold(List<String> lines,Map<String,String> verbatim) { return fold(lines,verbatim,true); }
    static List<String> fold(List<String> lines,Map<String,String> verbatim,boolean stripZeroDisp) {
        List<String> out=new ArrayList<>(mergeAdjacentShifts(lines,verbatim));
        // 1. Local single-instruction cleanups: (xreg+0), ld r,r, lda+0, lda xR+k.
        for(int i=0;i<out.size();i++) {
            String raw=out.get(i);
            if(verbatim.containsKey(raw))continue;
            String c=code(raw);
            if(c.isEmpty()||LABEL.matcher(c).matches())continue;
            int cm=raw.indexOf(';');
            String head=cm<0?raw:raw.substring(0,cm);
            if(stripZeroDisp&&!head.contains("\"")&&!head.contains("'")&&ZERO_DISP.matcher(head.toLowerCase(Locale.ROOT)).find()) {
                // Preserve exact case of the line while dropping +0 / -0 inside (xreg±0).
                String replaced=Pattern.compile("\\(("+R32+")[+-](?:0[xX]0+|0)\\)",Pattern.CASE_INSENSITIVE)
                        .matcher(head).replaceAll("($1)");
                raw=replaced+(cm<0?"":raw.substring(cm));
                out.set(i,raw);
                c=code(raw);
            }
            Matcher self=SELF_LD.matcher(c);
            if(self.matches()&&self.group(1).equals(self.group(2))&&!AsmPatterns.registerBytes(self.group(1)).isEmpty()) {
                String co=commentOnly(raw);
                out.set(i,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
                continue;
            }
            Matcher lz=LDA_ZERO.matcher(c);
            if(lz.matches()) {
                String dst=lz.group(1), src=lz.group(2);
                String srcMatch=dst.startsWith("x")?src:src.substring(1);
                if(dst.equals(srcMatch)) {
                    String co=commentOnly(raw);
                    out.set(i,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
                    continue;
                }
                out.set(i,indent(raw)+"ld "+dst+", "+srcMatch+trailingComment(raw));
                continue;
            }
            Matcher lo=LDA_SELF_OFF.matcher(c);
            if(lo.matches()) {
                var k=AsmOptimizer.parseAsmImmediate(lo.group(3));
                if(k.isPresent()&&k.getAsLong()>=1&&k.getAsLong()<=8) {
                    String op=lo.group(2).equals("+")?"inc ":"dec ";
                    out.set(i,indent(raw)+op+k.getAsLong()+", "+lo.group(1)+trailingComment(raw));
                }
            }
        }

        // 2. Redundant extz xreg before lda xreg, xreg+(r16|imm); extz xreg.
        for(int i=0;i<out.size();i++) {
            Matcher e1=EXTZ32.matcher(code(out.get(i)));
            if(!e1.matches())continue;
            String xreg=e1.group(1);
            int j=i+1;
            while(j<out.size()&&(code(out.get(j)).isEmpty()||LABEL.matcher(code(out.get(j))).matches()))j++;
            if(j>=out.size())continue;
            String cj=code(out.get(j));
            if(!cj.matches("lda "+xreg+", "+xreg+"\\+(?:wa|bc|de|hl|ix|iy|iz|0x[0-9a-f]+|\\d+)"))continue;
            int k=j+1;
            while(k<out.size()&&(code(out.get(k)).isEmpty()||LABEL.matcher(code(out.get(k))).matches()))k++;
            if(k<out.size()&&code(out.get(k)).equals("extz "+xreg)) {
                String co=commentOnly(out.get(i));
                out.set(i,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
            }
        }
        AsmOptimizerSmallAddressOps.compact(out);

        // 3. Flag-dead `and r16, 0xFF` -> `extz r16`, then `ld dst16, src16; extz dst16; extz xdst`
        //    -> `ld xdst, 0; ld dstl, srcl` and narrow subsequent flag-dead `sll k, xdst` -> `sll k, dst16`.
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        for(int i=0;i<out.size();i++) {
            if(verbatim.containsKey(out.get(i)))continue;
            Matcher m=AND16.matcher(code(out.get(i)));
            if(!m.matches())continue;
            var imm=AsmOptimizer.parseAsmImmediate(m.group(2));
            if(imm.isEmpty()||imm.getAsLong()!=0xFF)continue;
            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            if(!ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL))continue;
            String raw=out.get(i);
            out.set(i,indent(raw)+"extz "+m.group(1)+trailingComment(raw));
            ctx.invalidateSummaries();
        }

        for(int i=0;i<out.size();i++) {
            if(verbatim.containsKey(out.get(i)))continue;
            Matcher ld=LD16.matcher(code(out.get(i)));
            if(!ld.matches())continue;
            String dst=ld.group(1), src=ld.group(2);
            if(dst.equals(src))continue;
            int j=nextInBlock(out,i+1);
            if(j<0||!code(out.get(j)).equals("extz "+dst))continue;
            int k=nextInBlock(out,j+1);
            if(k<0||!code(out.get(k)).equals("extz x"+dst))continue;
            String dstl=lowByte(dst), srcl=lowByte(src);
            if(dstl==null||srcl==null)continue;
            String r0=out.get(i), r1=out.get(j), r2=out.get(k);
            out.set(i,indent(r0)+"ld x"+dst+", 0"+trailingComment(r0));
            out.set(j,indent(r1)+"ld "+dstl+", "+srcl+trailingComment(r1));
            String co=commentOnly(r2);
            out.set(k,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
            if(ctx!=null)ctx.invalidateSummaries();
        }

        // Narrow flag-dead `sll k, xreg` -> `sll k, reg` (1 <= k <= 8) when xreg was just zero-extended from a byte.
        for(int i=0;i<out.size();i++) {
            if(verbatim.containsKey(out.get(i)))continue;
            String c=code(out.get(i));
            String dst=null;
            int next=-1;
            Matcher ez=Pattern.compile("extz ("+R16+")").matcher(c);
            if(ez.matches()) {
                int j=nextInBlock(out,i+1);
                if(j>=0&&code(out.get(j)).equals("extz x"+ez.group(1))){dst=ez.group(1);next=nextInBlock(out,j+1);}
            } else if(c.matches("ld x("+R16+"), 0")) {
                String r=c.substring(4,c.indexOf(','));
                int j=nextInBlock(out,i+1);
                if(j>=0&&code(out.get(j)).matches("ld "+lowByte(r)+", [wabcdehl]")){dst=r;next=nextInBlock(out,j+1);}
            }
            if(dst==null||next<0||verbatim.containsKey(out.get(next)))continue;
            Matcher sll=SLL32.matcher(code(out.get(next)));
            if(!sll.matches()||!sll.group(2).equals("x"+dst))continue;
            var shift=AsmOptimizer.parseAsmImmediate(sll.group(1));
            if(shift.isEmpty()||shift.getAsLong()<1||shift.getAsLong()>8)continue;
            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            if(!ctx.flagsDead(next,AsmOptimizerSmallAddressOps.F_ALL))continue;
            String raw=out.get(next);
            out.set(next,indent(raw)+"sll "+shift.getAsLong()+", "+dst+trailingComment(raw));
            ctx.invalidateSummaries();
        }
        AsmOptimizerSmallAddressOps.compact(out);

        // 4. Flag-driven local selection: dead bit/cp removal, cp xreg,0 -> or xreg,xreg,
        //    sll/sla 1,reg -> add reg,reg, add/sub r8/r16,1..8 -> inc/dec.
        out=foldFlagDrivenPeepholes(out,verbatim);
        // 4b. Merge/cancel adjacent register inc/dec runs (`inc 1,de` x4 -> `inc 4,de`, `dec 1,bc; inc 1,bc` -> gone).
        out=mergeAdjacentIncDec(out,verbatim);
        // 5. Dead-register memory RMW/compare/bit/imm-store folding.
        out=foldMemoryOps(out,verbatim);
        // 6. Dead temporary register copy folding (`ld R1,src; [op R1;] ld R2,R1`).
        out=foldDeadTempCopies(out,verbatim);
        // 6b. Commutative immediate-op + copy folding (`<op> src,imm; ld dst,src` and `ld dst,src; <op> dst,imm`).
        out=foldCommutativeImmCopies(out,verbatim);
        // 6c. Constant-offset pointer rebasing (`ld xP, xB; [add xP, xI;] ... (xP+K)` -> `lda xP, xB+K; ... (xP)`).
        out=rebaseConstantOffsetPointers(out,verbatim);
        // 6d. Cancel pointer delta against immediately-following opposite displacement:
        //     `dec k, xP; <op> (xP+k)` -> `<op> (xP); dec k, xP` (and `inc k, xP` + `(xP-k)`).
        out=foldCancelingPtrDeltaMem(out,verbatim);
        // 7. Flag-dead `push sr; <op>; jr c, Lc; pop sr; rcf; jr Le; Lc: pop sr; scf; Le:` -> `<op>`.
        out=foldCarryDiamonds(out,verbatim);
        // 8. Collapse 2+ consecutive dead register `pop`s into `inc N, xsp` / `lda xsp, xsp+N`.
        out=foldDeadPopRuns(out,verbatim);
        return out;
    }

    /** Same-op adjacent shifts/rotates compose on the value (and the carry ring for RL/RR).
     *  Also folds runs of 2..16 consecutive {@code add r, r} (and adjacent {@code add r, r} +
     *  {@code sll}/{@code sla n, r}) into a single {@code sll total, r} when {@code H, V} are dead
     *  ({@code S, Z, N, C} are bit-for-bit identical!).
     *  Counts above 16 and register-controlled counts remain untouched. */
    static List<String> mergeAdjacentShifts(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        Pattern shift=Pattern.compile("(sla|sll|sra|srl|rlc|rrc|rl|rr) (\\S+), (x?(?:wa|bc|de|hl|ix|iy|iz)|[wabcdehl])");
        Pattern addSelf=Pattern.compile("add (x?(?:wa|bc|de|hl|ix|iy|iz)|[wabcdehl]), \\1");
        final int ADD_SHIFT_DIFF=AsmOptimizerSmallAddressOps.F_H|AsmOptimizerSmallAddressOps.F_V;
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        for(int i=0;i<out.size();i++) {
            String first=out.get(i);
            if(first==AsmOptimizerSmallAddressOps.DELETED||verbatim.containsKey(first))continue;
            String c0=code(first);
            String op1, reg; long nVal; boolean firstWasAdd=false;
            Matcher a=shift.matcher(c0);
            if(a.matches()) {
                var n=AsmOptimizer.parseAsmImmediate(a.group(2));
                if(n.isEmpty()||n.getAsLong()<1||n.getAsLong()>16)continue;
                op1=a.group(1); reg=a.group(3); nVal=n.getAsLong();
            } else {
                Matcher as0=addSelf.matcher(c0);
                if(!as0.matches())continue;
                op1="sll"; reg=as0.group(1); nVal=1; firstWasAdd=true;
            }
            int j=i+1;
            while(j<out.size()&&!AsmOptimizerSmallAddressOps.isOpaque(out.get(j),verbatim)&&code(out.get(j)).isEmpty())j++;
            if(j>=out.size()||AsmOptimizerSmallAddressOps.isOpaque(out.get(j),verbatim))continue;
            String second=out.get(j), c1=code(second);
            String op2; long mVal; boolean secondWasAdd=false;
            Matcher b=shift.matcher(c1);
            if(b.matches()) {
                if(!b.group(3).equals(reg))continue;
                var m=AsmOptimizer.parseAsmImmediate(b.group(2));
                if(m.isEmpty()||m.getAsLong()<1||m.getAsLong()>16)continue;
                op2=b.group(1); mVal=m.getAsLong();
            } else {
                Matcher as1=addSelf.matcher(c1);
                if(!as1.matches()||!as1.group(1).equals(reg))continue;
                op2="sll"; mVal=1; secondWasAdd=true;
            }
            boolean leftCompat=(op1.equals("sll")||op1.equals("sla"))&&(op2.equals("sll")||op2.equals("sla"));
            if(!op1.equals(op2)&&!((firstWasAdd||secondWasAdd)&&leftCompat))continue;
            long total=nVal+mVal;
            if(total>16)continue;
            String mergedOp=(firstWasAdd&&secondWasAdd)?"sll":(firstWasAdd?op2:op1);
            // Flag equivalence:
            // - For 8/16-bit pure shift/rotate merges, all 6 flags S,Z,H,V,N,C are identical.
            // - When merging `add r, r` into `sll/sla`, S,Z,N,C are identical and only H,V can differ.
            // - For 32-bit `xR`, require F_ALL dead (V undefined per datasheet; matches existing tests).
            if(reg.startsWith("x")) {
                if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
                if(!ctx.flagsDead(j,AsmOptimizerSmallAddressOps.F_ALL))continue;
            } else if(firstWasAdd||secondWasAdd) {
                if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
                if(!ctx.flagsDead(j,ADD_SHIFT_DIFF))continue;
            }
            out.set(i,indent(first)+mergedOp+" "+total+", "+reg+trailingComment(first));
            String comment=commentOnly(second);
            out.set(j,comment==null?AsmOptimizerSmallAddressOps.DELETED:comment);
            if(ctx!=null)ctx.invalidateSummaries();
            i--; // allow a longer adjacent run to compose
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }

    /** Merge or cancel adjacent register {@code inc}/{@code dec} instructions in the same basic block.
     *  16/32-bit register {@code inc}/{@code dec} are flag-neutral; 8-bit requires affected flags dead. */
    static List<String> mergeAdjacentIncDec(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        boolean runtime=AsmOptimizerRuntime.RESTRICTED.get();
        Pattern incDec=Pattern.compile("(inc|dec) (\\S+), (x?(?:wa|bc|de|hl|ix|iy|iz|sp)|[wabcdehl])");
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        for(int i=0;i<out.size();i++) {
            String first=out.get(i);
            if(first==AsmOptimizerSmallAddressOps.DELETED||verbatim.containsKey(first))continue;
            Matcher a=incDec.matcher(code(first));
            if(!a.matches())continue;
            String reg=a.group(3);
            if(reg.equals("sp")||(reg.equals("xsp")&&!runtime))continue;
            var n1=AsmOptimizer.parseAsmImmediate(a.group(2));
            if(n1.isEmpty()||n1.getAsLong()<1||n1.getAsLong()>8)continue;
            int j=nextInBlock(out,i+1);
            if(j<0||verbatim.containsKey(out.get(j)))continue;
            String second=out.get(j);
            Matcher b=incDec.matcher(code(second));
            if(!b.matches()||!b.group(3).equals(reg))continue;
            var n2=AsmOptimizer.parseAsmImmediate(b.group(2));
            if(n2.isEmpty()||n2.getAsLong()<1||n2.getAsLong()>8)continue;
            long d1=a.group(1).equals("inc")?n1.getAsLong():-n1.getAsLong();
            long d2=b.group(1).equals("inc")?n2.getAsLong():-n2.getAsLong();
            long delta=d1+d2;
            if(delta<-8||delta>8)continue;
            boolean isByte=reg.length()==1;
            if(isByte) {
                if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
                int need;
                if(delta==0)need=AsmOptimizerSmallAddressOps.F_S|AsmOptimizerSmallAddressOps.F_Z
                        |AsmOptimizerSmallAddressOps.F_H|AsmOptimizerSmallAddressOps.F_V|AsmOptimizerSmallAddressOps.F_N;
                else if(a.group(1).equals(b.group(1)))need=AsmOptimizerSmallAddressOps.F_H|AsmOptimizerSmallAddressOps.F_V;
                else need=AsmOptimizerSmallAddressOps.F_H|AsmOptimizerSmallAddressOps.F_V|AsmOptimizerSmallAddressOps.F_N;
                if(!ctx.flagsDead(j,need))continue;
            }
            if(delta==0) {
                String c1=commentOnly(first), c2=commentOnly(second);
                out.set(i,c1==null?AsmOptimizerSmallAddressOps.DELETED:c1);
                out.set(j,c2==null?AsmOptimizerSmallAddressOps.DELETED:c2);
                if(ctx!=null)ctx.invalidateSummaries();
                // Step back to catch an enclosing pair like `inc 1,bc; dec 1,bc; inc 1,bc`.
                if(i>0)i-=2;
                continue;
            }
            String newOp=(delta>0?"inc ":"dec ")+Math.abs(delta)+", "+reg;
            out.set(i,indent(first)+newOp+trailingComment(first));
            String c2=commentOnly(second);
            out.set(j,c2==null?AsmOptimizerSmallAddressOps.DELETED:c2);
            if(ctx!=null)ctx.invalidateSummaries();
            i--; // compose longer runs like 4x `inc 1, de` -> `inc 4, de`
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }

    private static final String SIMPLE_ALL="x?(?:wa|bc|de|hl|ix|iy|iz)|[wabcdehl]";
    private static final Pattern CP_XREG_ZERO=Pattern.compile("cp (x(?:wa|bc|de|hl|ix|iy|iz)), (\\S+)");
    private static final Pattern SLL_ONE=Pattern.compile("(?:sll|sla) (?:0x0*1|1), ("+SIMPLE_ALL+")");
    private static final Pattern ADD_SUB_R8=Pattern.compile("(add|sub) ([wabcdehl]), (\\S+)");
    private static final Pattern ADD_SUB_R16=Pattern.compile("(add|sub) ("+R16+"), (\\S+)");
    private static final Pattern DEAD_BIT_REG=Pattern.compile("bit \\S+, [wabcdehl]");
    private static final Pattern DEAD_CP_REG=Pattern.compile("cp (?:"+SIMPLE_ALL+"), (?:(?:"+SIMPLE_ALL+")|0x[0-9a-f]+|\\d+)");
    private static final Pattern LOGIC_16_32=Pattern.compile("(and|or|xor) (x?(?:wa|bc|de|hl|ix|iy|iz)), (\\S+)");

    private static String[] regLanes32(String r16) {
        return switch(r16) {
            case "wa" -> new String[]{"a","w","qa","qw"};
            case "bc" -> new String[]{"c","b","qc","qb"};
            case "de" -> new String[]{"e","d","qe","qd"};
            case "hl" -> new String[]{"l","h","ql","qh"};
            case "ix" -> new String[]{"ixl","ixh","qixl","qixh"};
            case "iy" -> new String[]{"iyl","iyh","qiyl","qiyh"};
            case "iz" -> new String[]{"izl","izh","qizl","qizh"};
            default -> null;
        };
    }

    /** Narrow flag-dead 16/32-bit immediate AND/OR/XOR to the affected byte/word lane.
     *  When {@code allFlagsDead} is true, flag-neutral {@code extz} / {@code ld byte, 0|255}
     *  forms are allowed; otherwise only narrower same-opcode {@code and/or/xor} forms (which
     *  preserve exact {@code C/H/N} and only require {@code S/Z/V} dead) are emitted. */
    private static String narrowLogical(String op,String reg,long rawVal,boolean allFlagsDead) {
        boolean is32=reg.startsWith("x");
        String r16=is32?reg.substring(1):reg;
        String[] b=regLanes32(r16);
        if(b==null)return null;
        int neutral=op.equals("and")?0xFF:0x00;
        if(!is32) {
            if(rawVal<0||rawVal>0xFFFFL)return null;
            int mask=(int)rawVal, lo=mask&0xFF, hi=(mask>>>8)&0xFF;
            if(lo==neutral&&hi==neutral)return null;
            if(lo==neutral) {
                if(allFlagsDead&&op.equals("and")&&hi==0)return "extz "+r16;
                if(allFlagsDead&&op.equals("or")&&hi==0xFF)return "ld "+b[1]+", 255";
                return op+" "+b[1]+", "+hi;
            }
            if(hi==neutral) {
                if(allFlagsDead&&op.equals("and")&&lo==0)return "ld "+b[0]+", 0";
                if(allFlagsDead&&op.equals("or")&&lo==0xFF)return "ld "+b[0]+", 255";
                return op+" "+b[0]+", "+lo;
            }
            return null;
        }
        if(rawVal<0||rawVal>0xFFFFFFFFL)return null;
        int[] lane={(int)(rawVal&0xFF),(int)((rawVal>>>8)&0xFF),(int)((rawVal>>>16)&0xFF),(int)((rawVal>>>24)&0xFF)};
        int changedCount=0, changedIdx=-1;
        for(int k=0;k<4;k++)if(lane[k]!=neutral){changedCount++;changedIdx=k;}
        if(changedCount==0)return null;
        if(changedCount==1) {
            int lv=lane[changedIdx];
            if(allFlagsDead&&op.equals("and")&&lv==0)return "ld "+b[changedIdx]+", 0";
            if(allFlagsDead&&op.equals("or")&&lv==0xFF)return "ld "+b[changedIdx]+", 255";
            return op+" "+b[changedIdx]+", "+lv;
        }
        int lo16=(int)(rawVal&0xFFFFL), hi16=(int)((rawVal>>>16)&0xFFFFL);
        int neutral16=op.equals("and")?0xFFFF:0x0000;
        if(lo16==neutral16&&hi16!=neutral16) {
            if(allFlagsDead&&op.equals("and")&&hi16==0)return "extz x"+r16;
            return op+" q"+r16+", "+hi16;
        }
        if(hi16==neutral16&&lo16!=neutral16) {
            return op+" "+r16+", "+lo16;
        }
        return null;
    }

    /** Exact set of flags that may differ between a 16/32-bit immediate logical op and its
     *  narrowed same-opcode byte/word form (C/H/N are always identical). */
    private static int narrowLogicalDiffFlags(String op,String reg,long rawVal) {
        final int S=AsmOptimizerSmallAddressOps.F_S, Z=AsmOptimizerSmallAddressOps.F_Z, V=AsmOptimizerSmallAddressOps.F_V;
        boolean is32=reg.startsWith("x");
        int neutral=op.equals("and")?0xFF:0x00;
        if(!is32) {
            if(rawVal<0||rawVal>0xFFFFL)return S|Z|V;
            int mask=(int)rawVal, lo=mask&0xFF, hi=(mask>>>8)&0xFF;
            if(lo==neutral&&hi!=neutral)return op.equals("or")?V:(Z|V);
            if(hi==neutral&&lo!=neutral)return op.equals("or")?(S|V):(S|Z|V);
            return S|Z|V;
        }
        if(rawVal<0||rawVal>0xFFFFFFFFL)return S|Z|V;
        int[] lane={(int)(rawVal&0xFF),(int)((rawVal>>>8)&0xFF),(int)((rawVal>>>16)&0xFF),(int)((rawVal>>>24)&0xFF)};
        int changedCount=0, changedIdx=-1;
        for(int k=0;k<4;k++)if(lane[k]!=neutral){changedCount++;changedIdx=k;}
        boolean topLane=(changedCount==1&&changedIdx==3)
                ||(changedCount!=1&&((int)(rawVal&0xFFFFL))==(op.equals("and")?0xFFFF:0));
        int diff=V;
        if(!topLane)diff|=S;
        if(!op.equals("or"))diff|=Z;
        return diff;
    }

    static boolean mentionsOverlap(String expr,Set<String> targetBytes) {
        Matcher t=TOKEN.matcher(expr.toLowerCase(Locale.ROOT));
        while(t.find()) {
            Set<String> b=AsmPatterns.registerBytes(t.group());
            if(!b.isEmpty()&&!Collections.disjoint(b,targetBytes))return true;
        }
        return false;
    }

    private static List<String> foldFlagDrivenPeepholes(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        AsmOptimizerSmallAddressOps.FlagContext ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
        final int BIT_FLAGS=AsmOptimizerSmallAddressOps.F_Z|AsmOptimizerSmallAddressOps.F_H|AsmOptimizerSmallAddressOps.F_N;
        final int SLL_DIFF=AsmOptimizerSmallAddressOps.F_V|AsmOptimizerSmallAddressOps.F_H;
        final int CP0_DIFF=AsmOptimizerSmallAddressOps.F_V|AsmOptimizerSmallAddressOps.F_N;
        for(int i=0;i<out.size();i++) {
            String raw=out.get(i);
            if(verbatim.containsKey(raw))continue;
            String c=code(raw);
            if(c.isEmpty()||LABEL.matcher(c).matches())continue;
            if(DEAD_BIT_REG.matcher(c).matches()&&ctx.flagsDead(i,BIT_FLAGS)) {
                String co=commentOnly(raw);
                out.set(i,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
                ctx.invalidateSummaries();
                continue;
            }
            if(DEAD_CP_REG.matcher(c).matches()&&ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL)) {
                String co=commentOnly(raw);
                out.set(i,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
                ctx.invalidateSummaries();
                continue;
            }
            Matcher cpz=CP_XREG_ZERO.matcher(c);
            if(cpz.matches()) {
                var imm=AsmOptimizer.parseAsmImmediate(cpz.group(2));
                if(imm.isPresent()&&imm.getAsLong()==0&&ctx.flagsDead(i,CP0_DIFF)) {
                    String xr=cpz.group(1);
                    out.set(i,indent(raw)+"or "+xr+", "+xr+trailingComment(raw));
                    continue;
                }
            }
            Matcher sh=SLL_ONE.matcher(c);
            if(sh.matches()&&ctx.flagsDead(i,SLL_DIFF)) {
                String r=sh.group(1);
                out.set(i,indent(raw)+"add "+r+", "+r+trailingComment(raw));
                continue;
            }
            Matcher a8=ADD_SUB_R8.matcher(c);
            if(a8.matches()) {
                var k=AsmOptimizer.parseAsmImmediate(a8.group(3));
                if(k.isPresent()&&k.getAsLong()>=1&&k.getAsLong()<=8
                        &&(ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_C)
                           ||AsmOptimizerSmallAddressOps.carryPreservedByIncDec8(out,verbatim,i,a8.group(2),a8.group(1).equals("add"),k.getAsLong()))) {
                    String op=a8.group(1).equals("add")?"inc ":"dec ";
                    out.set(i,indent(raw)+op+k.getAsLong()+", "+a8.group(2)+trailingComment(raw));
                    continue;
                }
            }
            Matcher a16=ADD_SUB_R16.matcher(c);
            if(a16.matches()) {
                var k=AsmOptimizer.parseAsmImmediate(a16.group(3));
                if(k.isPresent()&&k.getAsLong()>=1&&k.getAsLong()<=8&&ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL)) {
                    String op=a16.group(1).equals("add")?"inc ":"dec ";
                    out.set(i,indent(raw)+op+k.getAsLong()+", "+a16.group(2)+trailingComment(raw));
                    continue;
                }
            }
            Matcher lg=LOGIC_16_32.matcher(c);
            if(lg.matches()) {
                var imm=AsmOptimizer.parseAsmImmediate(lg.group(3));
                if(imm.isPresent()) {
                    String reg=lg.group(2);
                    if(lg.group(1).equals("and")&&reg.startsWith("x")
                            &&imm.getAsLong()>=0&&imm.getAsLong()<=0xFFFFL) {
                        String word=reg.substring(1);
                        Set<String> upper=new HashSet<>(AsmPatterns.registerBytes(reg));
                        upper.removeAll(AsmPatterns.registerBytes(word));
                        if(ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL)
                                &&AsmOptimizerAutoIncrement.regDead(ctx,i+1,upper)) {
                            long mask=imm.getAsLong();
                            if(mask==0xFFFFL) {
                                String co=commentOnly(raw);
                                out.set(i,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
                                ctx.invalidateSummaries();
                                continue;
                            }
                            String repl=mask==0L?("ld "+word+", 0"):narrowLogical("and",word,mask,true);
                            if(repl==null)repl="and "+word+", "+lg.group(3);
                            out.set(i,indent(raw)+repl+trailingComment(raw));
                            ctx.invalidateSummaries();
                            continue;
                        }
                    }
                    int diff=narrowLogicalDiffFlags(lg.group(1),lg.group(2),imm.getAsLong());
                    if(ctx.flagsDead(i,diff)) {
                        boolean allDead=ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL);
                        String repl=narrowLogical(lg.group(1),lg.group(2),imm.getAsLong(),allDead);
                        if(repl!=null){out.set(i,indent(raw)+repl+trailingComment(raw));ctx.invalidateSummaries();}
                    }
                }
            }
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }

    static List<String> narrowDeadUpperWordMasks(List<String> lines) { return narrowDeadUpperWordMasks(lines,Map.of()); }
    static List<String> narrowDeadUpperWordMasks(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        for(int i=0;i<out.size();i++) {
            String raw=out.get(i);
            if(verbatim.containsKey(raw))continue;
            Matcher m=LOGIC_16_32.matcher(code(raw));
            if(!m.matches()||!m.group(1).equals("and")||!m.group(2).startsWith("x"))continue;
            var imm=AsmOptimizer.parseAsmImmediate(m.group(3));
            if(imm.isEmpty()||imm.getAsLong()<0||imm.getAsLong()>0xFFFFL)continue;
            String word=m.group(2).substring(1);
            Set<String> upper=new HashSet<>(AsmPatterns.registerBytes(m.group(2)));
            upper.removeAll(AsmPatterns.registerBytes(word));
            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            if(!ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL)
                    ||!AsmOptimizerAutoIncrement.regDead(ctx,i+1,upper))continue;
            long mask=imm.getAsLong();
            if(mask==0xFFFFL) {
                String co=commentOnly(raw);
                out.set(i,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
                ctx.invalidateSummaries();
                continue;
            }
            String repl=mask==0L?("ld "+word+", 0"):narrowLogical("and",word,mask,true);
            if(repl==null)repl="and "+word+", "+m.group(3);
            out.set(i,indent(raw)+repl+trailingComment(raw));
            ctx.invalidateSummaries();
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }

    private static String extractParen(String raw) {
        int cm=raw.indexOf(';');
        String head=cm<0?raw:raw.substring(0,cm);
        int o=head.indexOf('('), cl=head.lastIndexOf(')');
        return (o>=0&&cl>o)?head.substring(o,cl+1):null;
    }

    private static List<String> foldMemoryOps(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        AsmOptimizerSmallAddressOps.FlagContext ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
        Pattern ldMem8=Pattern.compile("ld ([wabcdehl]), (\\([^()]+\\))");
        Pattern ldMem16=Pattern.compile("ld ("+R16+"), (\\([^()]+\\))");
        Pattern ldImm8=Pattern.compile("ld ([wabcdehl]), (\\S+)");
        Pattern ldImm16=Pattern.compile("ld ("+R16+"), (\\S+)");
        Pattern storeMem=Pattern.compile("ld (\\([^()]+\\)), ([a-z0-9]+)");
        for(int i=0;i<out.size();i++) {
            String raw0=out.get(i);
            if(verbatim.containsKey(raw0))continue;
            String c0=code(raw0);
            int j=nextInBlock(out,i+1);
            if(j<0||verbatim.containsKey(out.get(j)))continue;
            String raw1=out.get(j), c1=code(raw1);

            // A) Byte load from memory -> RMW (inc/dec/set/res + store), bit, or cpb
            Matcher m8=ldMem8.matcher(c0);
            if(m8.matches()) {
                String r=m8.group(1), memLow=m8.group(2);
                String memRaw=extractParen(raw0);
                if(memRaw==null)continue;
                Set<String> rBytes=AsmPatterns.registerBytes(r);
                int k=nextInBlock(out,j+1);
                // A1) ld r8,(mem); inc/dec/set/res N,r8; ld (mem),r8 -> incb/decb/set/res N,(mem)
                if(k>=0&&!verbatim.containsKey(out.get(k))&&!memLow.contains("+)")&&!memLow.contains("(-")
                        &&!mentionsOverlap(memLow,rBytes)) {
                    String raw2=out.get(k), c2=code(raw2);
                    if(c2.equals("ld "+memLow+", "+r)) {
                        Matcher rmw=Pattern.compile("(inc|dec|set|res) (\\S+), "+r).matcher(c1);
                        if(rmw.matches()) {
                            var amt=AsmOptimizer.parseAsmImmediate(rmw.group(2));
                            String op=rmw.group(1);
                            boolean okAmt=amt.isPresent()&&(op.matches("inc|dec")
                                    ?(amt.getAsLong()>=1&&amt.getAsLong()<=8)
                                    :(amt.getAsLong()>=0&&amt.getAsLong()<=7));
                            if(okAmt&&AsmOptimizerAutoIncrement.regDead(ctx,k+1,rBytes)) {
                                String newOp=op.equals("inc")?"incb":op.equals("dec")?"decb":op;
                                String merged=indent(raw0)+newOp+" "+amt.getAsLong()+", "+memRaw+trailingComment(raw0);
                                String co1=commentOnly(raw1), co2=commentOnly(raw2);
                                out.set(i,merged);
                                out.set(k,co2==null?AsmOptimizerSmallAddressOps.DELETED:co2);
                                out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                                ctx.invalidateSummaries();
                                continue;
                            }
                        }
                    }
                }
                // A2) ld r8,(mem); bit N,r8 -> bit N,(mem)
                Matcher bm=Pattern.compile("bit (\\S+), "+r).matcher(c1);
                if(bm.matches()) {
                    var bit=AsmOptimizer.parseAsmImmediate(bm.group(1));
                    if(bit.isPresent()&&bit.getAsLong()>=0&&bit.getAsLong()<=7
                            &&AsmOptimizerAutoIncrement.regDead(ctx,j+1,rBytes)) {
                        out.set(i,indent(raw0)+"bit "+bit.getAsLong()+", "+memRaw+trailingComment(raw0));
                        String co1=commentOnly(raw1);
                        out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                        ctx.invalidateSummaries();
                        continue;
                    }
                }
                // A3) ld r8,(mem); cp r8,imm -> cpb (mem),imm
                Matcher cm=Pattern.compile("cp "+r+", (\\S+)").matcher(c1);
                if(cm.matches()) {
                    var imm=AsmOptimizer.parseAsmImmediate(cm.group(1));
                    if(imm.isPresent()&&imm.getAsLong()>=-128&&imm.getAsLong()<=255
                            &&AsmOptimizerAutoIncrement.regDead(ctx,j+1,rBytes)) {
                        long v=imm.getAsLong()&0xFF;
                        out.set(i,indent(raw0)+"cpb "+memRaw+", "+v+trailingComment(raw0));
                        String co1=commentOnly(raw1);
                        out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                        ctx.invalidateSummaries();
                        continue;
                    }
                }
                continue;
            }

            // B) Word load from memory -> cpw (mem), imm
            Matcher m16=ldMem16.matcher(c0);
            if(m16.matches()) {
                String r=m16.group(1);
                String memRaw=extractParen(raw0);
                if(memRaw==null)continue;
                Matcher cm=Pattern.compile("cp "+r+", (\\S+)").matcher(c1);
                if(cm.matches()) {
                    var imm=AsmOptimizer.parseAsmImmediate(cm.group(1));
                    Set<String> rBytes=AsmPatterns.registerBytes(r);
                    if(imm.isPresent()&&imm.getAsLong()>=-32768&&imm.getAsLong()<=65535
                            &&AsmOptimizerAutoIncrement.regDead(ctx,j+1,rBytes)) {
                        long v=imm.getAsLong()&0xFFFF;
                        out.set(i,indent(raw0)+"cpw "+memRaw+", "+v+trailingComment(raw0));
                        String co1=commentOnly(raw1);
                        out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                        ctx.invalidateSummaries();
                    }
                }
                continue;
            }

            // C) ld r8/r16, imm; ld (mem), r8/r16 -> ldb/ldw (mem), imm (when r dead)
            Matcher st=storeMem.matcher(c1);
            if(st.matches()) {
                String memLow=st.group(1), stReg=st.group(2);
                String memRaw=extractParen(raw1);
                if(memRaw==null)continue;
                Matcher i8=ldImm8.matcher(c0), i16=ldImm16.matcher(c0);
                if(i8.matches()&&i8.group(1).equals(stReg)) {
                    var imm=AsmOptimizer.parseAsmImmediate(i8.group(2));
                    Set<String> rBytes=AsmPatterns.registerBytes(stReg);
                    if(imm.isPresent()&&imm.getAsLong()>=-128&&imm.getAsLong()<=255
                            &&!mentionsOverlap(memLow,rBytes)
                            &&AsmOptimizerAutoIncrement.regDead(ctx,j+1,rBytes)) {
                        long v=imm.getAsLong()&0xFF;
                        out.set(i,indent(raw0)+"ldb "+memRaw+", "+v+trailingComment(raw0));
                        String co1=commentOnly(raw1);
                        out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                        ctx.invalidateSummaries();
                    }
                } else if(i16.matches()&&i16.group(1).equals(stReg)) {
                    var imm=AsmOptimizer.parseAsmImmediate(i16.group(2));
                    Set<String> rBytes=AsmPatterns.registerBytes(stReg);
                    if(imm.isPresent()&&imm.getAsLong()>=-32768&&imm.getAsLong()<=65535
                            &&!mentionsOverlap(memLow,rBytes)
                            &&AsmOptimizerAutoIncrement.regDead(ctx,j+1,rBytes)) {
                        long v=imm.getAsLong()&0xFFFF;
                        out.set(i,indent(raw0)+"ldw "+memRaw+", "+v+trailingComment(raw0));
                        String co1=commentOnly(raw1);
                        out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                        ctx.invalidateSummaries();
                    }
                }
            }
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }

    private static List<String> foldDeadTempCopies(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        AsmOptimizerSmallAddressOps.FlagContext ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
        Pattern ldSimple=Pattern.compile("ld ("+SIMPLE_ALL+"), (.+)");
        Pattern copySimple=Pattern.compile("ld ("+SIMPLE_ALL+"), ("+SIMPLE_ALL+")");
        for(int i=0;i<out.size();i++) {
            String raw0=out.get(i);
            if(verbatim.containsKey(raw0))continue;
            String c0=code(raw0);
            Matcher m0=ldSimple.matcher(c0);
            if(!m0.matches())continue;
            String r1=m0.group(1), srcLow=m0.group(2);
            int w1=AsmPatterns.registerBytes(r1).size();
            int comma0=raw0.indexOf(',');
            int cm0=raw0.indexOf(';');
            if(comma0<0||(cm0>=0&&comma0>cm0))continue;
            String srcRaw=(cm0<0?raw0.substring(comma0+1):raw0.substring(comma0+1,cm0)).strip();

            int j=nextInBlock(out,i+1);
            if(j<0||verbatim.containsKey(out.get(j)))continue;
            String raw1=out.get(j), c1=code(raw1);

            // Case 1: ld R1, src; ld R2, R1 (R1 dead after j) -> ld R2, src
            Matcher cp1=copySimple.matcher(c1);
            if(cp1.matches()&&cp1.group(2).equals(r1)&&!cp1.group(1).equals(r1)) {
                String r2=cp1.group(1);
                Set<String> r1Bytes=AsmPatterns.registerBytes(r1), r2Bytes=AsmPatterns.registerBytes(r2);
                if(r2Bytes.size()==w1&&Collections.disjoint(r1Bytes,r2Bytes)
                        &&!mentionsOverlap(srcLow,r2Bytes)
                        &&AsmOptimizerAutoIncrement.regDead(ctx,j+1,r1Bytes)) {
                    out.set(i,indent(raw0)+"ld "+r2+", "+srcRaw+trailingComment(raw0));
                    String co1=commentOnly(raw1);
                    out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                    ctx.invalidateSummaries();
                    continue;
                }
            }

            // Case 2: ld R1, src; <op> R1; ld R2, R1 (R1 dead after k) -> ld R2, src; <op> R2
            int k=nextInBlock(out,j+1);
            if(k<0||verbatim.containsKey(out.get(k)))continue;
            String raw2=out.get(k), c2=code(raw2);
            Matcher cp2=copySimple.matcher(c2);
            if(!cp2.matches()||!cp2.group(2).equals(r1)||cp2.group(1).equals(r1))continue;
            String r2=cp2.group(1);
            Set<String> r1Bytes=AsmPatterns.registerBytes(r1), r2Bytes=AsmPatterns.registerBytes(r2);
            if(r2Bytes.size()!=w1||!Collections.disjoint(r1Bytes,r2Bytes)||mentionsOverlap(srcLow,r2Bytes))continue;
            if(mentionsOverlap(c1,r2Bytes))continue;
            // Verify c1 is a valid single-destination bank-0 op on r1 whose rewritten form is valid on r2.
            String rewrittenOp=rewriteUnaryOp(c1,r1,r2);
            if(rewrittenOp==null)continue;
            if(!AsmOptimizerAutoIncrement.regDead(ctx,k+1,r1Bytes))continue;
            out.set(i,indent(raw0)+"ld "+r2+", "+srcRaw+trailingComment(raw0));
            out.set(j,indent(raw1)+rewrittenOp+trailingComment(raw1));
            String co2=commentOnly(raw2);
            out.set(k,co2==null?AsmOptimizerSmallAddressOps.DELETED:co2);
            ctx.invalidateSummaries();
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }

    private static String rewriteUnaryOp(String c,String r1,String r2) {
        String qr1=Pattern.quote(r1);
        Matcher m;
        // sll/sla/srl/sra/rlc/rrc/rl/rr/inc/dec/set/res <imm>, r1
        if((m=Pattern.compile("(sll|sla|srl|sra|rlc|rrc|rl|rr|inc|dec|set|res) (0x[0-9a-f]+|\\d+), "+qr1).matcher(c)).matches()) {
            return m.group(1)+" "+m.group(2)+", "+r2;
        }
        // and/or/xor/add/sub/adc/sbc r1, <imm|otherSimpleReg>
        if((m=Pattern.compile("(and|or|xor|add|sub|adc|sbc) "+qr1+", (0x[0-9a-f]+|\\d+|"+SIMPLE_ALL+")").matcher(c)).matches()) {
            String rhs=m.group(2);
            if(rhs.equals(r1))return m.group(1)+" "+r2+", "+r2;
            if(mentionsOverlap(rhs,AsmPatterns.registerBytes(r1)))return null;
            return m.group(1)+" "+r2+", "+rhs;
        }
        // neg/cpl r1 (note: extz/exts changes width relationship so skip here)
        if((m=Pattern.compile("(neg|cpl) "+qr1).matcher(c)).matches()) {
            return m.group(1)+" "+r2;
        }
        return null;
    }

    private static boolean isImmediateOperand(String low) {
        if(low.isEmpty()||low.indexOf('(')>=0||low.indexOf(')')>=0)return false;
        if(AsmOptimizer.parseAsmImmediate(low).isPresent())return true;
        if(!low.matches(SYMBOL+"(?:[+-](?:0x[0-9a-f]+|\\d+))?"))return false;
        Matcher t=TOKEN.matcher(low);
        while(t.find()) {
            String tok=t.group();
            if(!AsmPatterns.registerBytes(tok).isEmpty()||tok.matches("sr|f|af|rfp|xsp|sp"))return false;
        }
        return true;
    }

    /** Basic-block unsigned upper-bound proof: returns {@code true} iff {@code xreg} is
     *  provably in {@code [0, max]} right before line {@code at} with {@code max + addImm <= 0xFFFF},
     *  meaning {@code add xreg, addImm} leaves the upper 16 bits of {@code xreg} unchanged (0 -> 0). */
    private static boolean upperWordUnchangedByAdd16(List<String> out,Map<String,String> verbatim,int at,String xreg,long addImm) {
        if(addImm<0||addImm>0xFFFFL)return false;
        int start=at-1;
        for(int steps=0;start>=0&&steps<20;start--,steps++) {
            if(verbatim.containsKey(out.get(start)))break;
            String c=code(out.get(start));
            if(c.isEmpty())continue;
            if(LABEL.matcher(c).matches()||c.matches("(?:jr|jrl|jp|call|calr|callh|ret|reti|djnz|swi)\\b.*"))break;
        }
        start++;
        Map<String,Long> max16=new HashMap<>();
        Map<String,Long> max32=new HashMap<>();
        Pattern pExtz16=Pattern.compile("extz ("+R16+")");
        Pattern pExtz32=Pattern.compile("extz (x(?:"+R16+"))");
        Pattern pLd16=Pattern.compile("ld ("+R16+"), (\\S+)");
        Pattern pAnd16=Pattern.compile("and ("+R16+"), (\\S+)");
        Pattern pSll16=Pattern.compile("(?:sll|sla) (\\S+), ("+R16+")");
        Pattern pSrl16=Pattern.compile("srl (\\S+), ("+R16+")");
        Pattern pAdd16=Pattern.compile("add ("+R16+"), ("+R16+")");
        for(int k=start;k<at;k++) {
            if(verbatim.containsKey(out.get(k)))continue;
            String c=code(out.get(k));
            if(c.isEmpty())continue;
            Matcher m;
            if((m=pExtz16.matcher(c)).matches()) {
                String r=m.group(1); max16.put(r,0xFFL); max32.remove("x"+r); continue;
            }
            if((m=pExtz32.matcher(c)).matches()) {
                String xr=m.group(1), r=xr.substring(1);
                max32.put(xr,max16.getOrDefault(r,0xFFFFL)); continue;
            }
            if((m=pLd16.matcher(c)).matches()) {
                String r=m.group(1); max32.remove("x"+r);
                var iv=AsmOptimizer.parseAsmImmediate(m.group(2));
                if(iv.isPresent()&&iv.getAsLong()>=0&&iv.getAsLong()<=0xFFFFL)max16.put(r,iv.getAsLong());
                else if(max16.containsKey(m.group(2)))max16.put(r,max16.get(m.group(2)));
                else max16.remove(r);
                continue;
            }
            if((m=pAnd16.matcher(c)).matches()) {
                String r=m.group(1); max32.remove("x"+r);
                var iv=AsmOptimizer.parseAsmImmediate(m.group(2));
                if(iv.isPresent()&&iv.getAsLong()>=0&&iv.getAsLong()<=0xFFFFL)
                    max16.put(r,Math.min(max16.getOrDefault(r,0xFFFFL),iv.getAsLong()));
                else if(max16.containsKey(m.group(2)))
                    max16.put(r,Math.min(max16.getOrDefault(r,0xFFFFL),max16.get(m.group(2))));
                else max16.remove(r);
                continue;
            }
            if((m=pSll16.matcher(c)).matches()) {
                String r=m.group(2); max32.remove("x"+r);
                var iv=AsmOptimizer.parseAsmImmediate(m.group(1));
                Long cur=max16.get(r);
                if(cur!=null&&iv.isPresent()&&iv.getAsLong()>=1&&iv.getAsLong()<=15) {
                    long shifted=cur<<iv.getAsLong();
                    if(shifted<=0xFFFFL)max16.put(r,shifted);else max16.remove(r);
                } else max16.remove(r);
                continue;
            }
            if((m=pSrl16.matcher(c)).matches()) {
                String r=m.group(2); max32.remove("x"+r);
                var iv=AsmOptimizer.parseAsmImmediate(m.group(1));
                if(iv.isPresent()&&iv.getAsLong()>=1&&iv.getAsLong()<=15)
                    max16.put(r,max16.getOrDefault(r,0xFFFFL)>>>iv.getAsLong());
                else max16.remove(r);
                continue;
            }
            if((m=pAdd16.matcher(c)).matches()) {
                String d=m.group(1), s=m.group(2); max32.remove("x"+d);
                Long md=max16.get(d), ms=max16.get(s);
                if(md!=null&&ms!=null&&md+ms<=0xFFFFL)max16.put(d,md+ms);
                else max16.remove(d);
                continue;
            }
            // Invalidate any register whose bytes are mentioned in any other instruction.
            for(String r:List.of("wa","bc","de","hl","ix","iy","iz")) {
                if(mentionsOverlap(c,AsmPatterns.registerBytes("x"+r))) {
                    max16.remove(r); max32.remove("x"+r);
                }
            }
        }
        Long m32=max32.get(xreg);
        return m32!=null&&m32+addImm<=0xFFFFL;
    }

    /** Rewrite commutative immediate ALU + register copy pairs to smaller/faster load-imm + ALU-reg:
     *  {@code <op> src, imm; ld dst, src} (src dead) and {@code ld dst, src; <op> dst, imm}
     *  -> {@code ld dst, imm; <op> dst, src} (preserves exact flags, -1..-4 ROM bytes, -2..-6 clocks).
     *  For flag-dead 32-bit {@code add}/{@code sub} with a signed 16-bit displacement in runtime mode,
     *  folds directly to single-instruction {@code lda dst, src±imm}; for flag-dead 16-bit {@code add}
     *  with a signed 8-bit displacement, folds to 3-byte {@code lda dst16, xsrc±imm}. */
    private static List<String> foldCommutativeImmCopies(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        AsmOptimizerSmallAddressOps.FlagContext ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
        Pattern commOp=Pattern.compile("(add|and|or|xor) ("+SIMPLE_ALL+"), (.+)");
        Pattern subOp=Pattern.compile("sub (x(?:wa|bc|de|hl|ix|iy|iz)), (\\S+)");
        Pattern copySimple=Pattern.compile("ld ("+SIMPLE_ALL+"), ("+SIMPLE_ALL+")");
        for(int i=0;i<out.size();i++) {
            String raw0=out.get(i);
            if(verbatim.containsKey(raw0))continue;
            int j=nextInBlock(out,i+1);
            if(j<0||verbatim.containsKey(out.get(j)))continue;
            String c0=code(raw0), raw1=out.get(j), c1=code(raw1);

            // Case A: <op> src, imm; ld dst, src (changed bytes of src dead after j, with optional 1-use copy forwarding)
            Matcher op0=commOp.matcher(c0);
            Matcher cp1=copySimple.matcher(c1);
            if(op0.matches()&&cp1.matches()&&cp1.group(2).equals(op0.group(2))&&!cp1.group(1).equals(op0.group(2))) {
                String op=op0.group(1), src=op0.group(2), immLow=op0.group(3), dst=cp1.group(1);
                Set<String> srcBytes=AsmPatterns.registerBytes(src), dstBytes=AsmPatterns.registerBytes(dst);
                if(srcBytes.size()==dstBytes.size()&&Collections.disjoint(srcBytes,dstBytes)&&isImmediateOperand(immLow)) {
                    var literalVal=AsmOptimizer.parseAsmImmediate(immLow);
                    var immVal=literalVal.isPresent()?literalVal:AsmOptimizerSmallAddressOps.resolveConstant(immLow);
                    Set<String> needDead=srcBytes;
                    if(op.equals("add")&&srcBytes.size()==4&&immVal.isPresent()
                            &&upperWordUnchangedByAdd16(out,verbatim,i,src,immVal.getAsLong())) {
                        needDead=AsmPatterns.registerBytes(src.substring(1));
                    }
                    int fwdIdx=-1; String fwdRepl=null;
                    boolean srcDead=AsmOptimizerAutoIncrement.regDead(ctx,j+1,needDead);
                    if(!srcDead&&srcBytes.size()==4) {
                        // Try forwarding a single immediately-following 16-bit read of `src16` to `dst16` (e.g. `ld iz, wa` -> `ld iz, iy`).
                        int k=nextInBlock(out,j+1);
                        if(k>=0&&!verbatim.containsKey(out.get(k))) {
                            String ck=code(out.get(k)), s16=src.substring(1), d16=dst.substring(1);
                            Matcher fu=Pattern.compile("(ld|add|sub|and|or|xor|cp) ("+R16+"), "+Pattern.quote(s16)).matcher(ck);
                            if(fu.matches()&&!fu.group(2).equals(s16)&&!fu.group(2).equals(d16)
                                    &&AsmOptimizerAutoIncrement.regDead(ctx,k+1,needDead)) {
                                fwdIdx=k;
                                fwdRepl=indent(out.get(k))+fu.group(1)+" "+fu.group(2)+", "+d16+trailingComment(out.get(k));
                                srcDead=true;
                            }
                        }
                    }
                    if(srcDead) {
                        int comma=raw0.indexOf(','), cm=raw0.indexOf(';');
                        String immRaw=(cm<0?raw0.substring(comma+1):raw0.substring(comma+1,cm)).strip();
                        if(op.equals("add")&&srcBytes.size()==4&&immVal.isPresent()) {
                            long v=immVal.getAsLong();
                            boolean symOk=literalVal.isPresent()||!immRaw.startsWith("-");
                            if(symOk&&v>=-32768L&&v<=32767L&&ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL)) {
                                boolean safe24=AsmOptimizerRuntime.RESTRICTED.get()
                                        ||AsmOptimizerSmallAddressOps.highByteDead(out,verbatim,j,dst)
                                        ||AsmOptimizerSmallAddressOps.canonical24BitResult(out,verbatim,i,src,v);
                                if(safe24) {
                                    if(fwdIdx>=0)out.set(fwdIdx,fwdRepl);
                                    String disp=literalVal.isPresent()?(v>=0?"+"+v:Long.toString(v)):("+"+immRaw);
                                    String repl=v==0?("ld "+dst+", "+src):("lda "+dst+", "+src+disp);
                                    out.set(i,indent(raw0)+repl+trailingComment(raw0));
                                    String co1=commentOnly(raw1);
                                    out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                                    ctx.invalidateSummaries();
                                    continue;
                                }
                                continue; // let AsmOptimizerSmallAddressOps select inc/lda
                            }
                        }
                        if(op.equals("add")&&srcBytes.size()==2&&immVal.isPresent()) {
                            long v=immVal.getAsLong();
                            if(v>=-128L&&v<=127L&&v!=0&&ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL)) {
                                out.set(i,indent(raw0)+"lda "+dst+", x"+src+(v>=0?"+"+v:v)+trailingComment(raw0));
                                String co1=commentOnly(raw1);
                                out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                                ctx.invalidateSummaries();
                                continue;
                            }
                        }
                        if(fwdIdx>=0)out.set(fwdIdx,fwdRepl);
                        out.set(i,indent(raw0)+"ld "+dst+", "+immRaw+trailingComment(raw0));
                        out.set(j,indent(raw1)+op+" "+dst+", "+src+trailingComment(raw1));
                        ctx.invalidateSummaries();
                        continue;
                    }
                }
            }

            // Case A-sub: sub xsrc, 1..32768; ld xdst, xsrc (xsrc dead, flags dead, 24-bit safe) -> lda xdst, xsrc-k
            {
                Matcher s0=subOp.matcher(c0);
                if(s0.matches()&&cp1.matches()&&cp1.group(2).equals(s0.group(1))&&!cp1.group(1).equals(s0.group(1))) {
                    String src=s0.group(1), dst=cp1.group(1);
                    var immVal=AsmOptimizer.parseAsmImmediate(s0.group(2));
                    Set<String> srcBytes=AsmPatterns.registerBytes(src), dstBytes=AsmPatterns.registerBytes(dst);
                    if(immVal.isPresent()&&immVal.getAsLong()>=1&&immVal.getAsLong()<=32768L
                            &&dstBytes.size()==4&&Collections.disjoint(srcBytes,dstBytes)
                            &&ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL)
                            &&AsmOptimizerAutoIncrement.regDead(ctx,j+1,srcBytes)
                            &&(AsmOptimizerRuntime.RESTRICTED.get()
                                ||AsmOptimizerSmallAddressOps.highByteDead(out,verbatim,j,dst)
                                ||AsmOptimizerSmallAddressOps.canonical24BitResult(out,verbatim,i,src,-immVal.getAsLong()))) {
                        out.set(i,indent(raw0)+"lda "+dst+", "+src+"-"+immVal.getAsLong()+trailingComment(raw0));
                        String co1=commentOnly(raw1);
                        out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                        ctx.invalidateSummaries();
                        continue;
                    }
                }
            }

            // Case B: ld dst, src; <op> dst, imm (src need NOT be dead!)
            Matcher cp0=copySimple.matcher(c0);
            Matcher op1=commOp.matcher(c1);
            if(cp0.matches()&&op1.matches()&&op1.group(2).equals(cp0.group(1))&&!cp0.group(1).equals(cp0.group(2))) {
                String dst=cp0.group(1), src=cp0.group(2), op=op1.group(1), immLow=op1.group(3);
                Set<String> srcBytes=AsmPatterns.registerBytes(src), dstBytes=AsmPatterns.registerBytes(dst);
                if(srcBytes.size()==dstBytes.size()&&Collections.disjoint(srcBytes,dstBytes)
                        &&isImmediateOperand(immLow)) {
                    int comma=raw1.indexOf(','), cm=raw1.indexOf(';');
                    String immRaw=(cm<0?raw1.substring(comma+1):raw1.substring(comma+1,cm)).strip();
                    var literalVal=AsmOptimizer.parseAsmImmediate(immLow);
                    var immVal=literalVal.isPresent()?literalVal:AsmOptimizerSmallAddressOps.resolveConstant(immLow);
                    if(op.equals("add")&&srcBytes.size()==4&&immVal.isPresent()) {
                        long v=immVal.getAsLong();
                        boolean symOk=literalVal.isPresent()||!immRaw.startsWith("-");
                        if(symOk&&v>=-32768L&&v<=32767L&&ctx.flagsDead(j,AsmOptimizerSmallAddressOps.F_ALL)) {
                            boolean safe24=AsmOptimizerRuntime.RESTRICTED.get()
                                    ||AsmOptimizerSmallAddressOps.highByteDead(out,verbatim,j,dst)
                                    ||AsmOptimizerSmallAddressOps.canonical24BitResult(out,verbatim,j,dst,v);
                            if(safe24) {
                                String disp=literalVal.isPresent()?(v>=0?"+"+v:Long.toString(v)):("+"+immRaw);
                                String repl=v==0?("ld "+dst+", "+src):("lda "+dst+", "+src+disp);
                                out.set(i,indent(raw0)+repl+trailingComment(raw0));
                                String co1=commentOnly(raw1);
                                out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                                ctx.invalidateSummaries();
                                continue;
                            }
                            continue; // let AsmOptimizerSmallAddressOps select inc/lda
                        }
                    }
                    if(op.equals("add")&&srcBytes.size()==2&&immVal.isPresent()) {
                        long v=immVal.getAsLong();
                        if(v>=-128L&&v<=127L&&v!=0&&ctx.flagsDead(j,AsmOptimizerSmallAddressOps.F_ALL)) {
                            out.set(i,indent(raw0)+"lda "+dst+", x"+src+(v>=0?"+"+v:v)+trailingComment(raw0));
                            String co1=commentOnly(raw1);
                            out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                            ctx.invalidateSummaries();
                            continue;
                        }
                    }
                    out.set(i,indent(raw0)+"ld "+dst+", "+immRaw+trailingComment(raw0));
                    out.set(j,indent(raw1)+op+" "+dst+", "+src+trailingComment(raw1));
                    ctx.invalidateSummaries();
                    continue;
                }
            }

            // Case B-sub: ld xdst, xsrc; sub xdst, 1..32768 (flags dead, 24-bit safe) -> lda xdst, xsrc-k
            if(cp0.matches()) {
                Matcher s1=subOp.matcher(c1);
                if(s1.matches()&&s1.group(1).equals(cp0.group(1))&&!cp0.group(1).equals(cp0.group(2))) {
                    String dst=cp0.group(1), src=cp0.group(2);
                    var immVal=AsmOptimizer.parseAsmImmediate(s1.group(2));
                    Set<String> srcBytes=AsmPatterns.registerBytes(src), dstBytes=AsmPatterns.registerBytes(dst);
                    if(immVal.isPresent()&&immVal.getAsLong()>=1&&immVal.getAsLong()<=32768L
                            &&dstBytes.size()==4&&Collections.disjoint(srcBytes,dstBytes)
                            &&ctx.flagsDead(j,AsmOptimizerSmallAddressOps.F_ALL)
                            &&(AsmOptimizerRuntime.RESTRICTED.get()
                                ||AsmOptimizerSmallAddressOps.highByteDead(out,verbatim,j,dst)
                                ||AsmOptimizerSmallAddressOps.canonical24BitResult(out,verbatim,j,dst,-immVal.getAsLong()))) {
                        out.set(i,indent(raw0)+"lda "+dst+", "+src+"-"+immVal.getAsLong()+trailingComment(raw0));
                        String co1=commentOnly(raw1);
                        out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
                        ctx.invalidateSummaries();
                        continue;
                    }
                }
            }
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }

    /** Rebase a dead-after-span pointer initialized by {@code ld xP, xB}, {@code lda xP, xB±d0},
     *  or {@code ld xP, sym} (optionally followed by flag-dead {@code add xP, xIdx}) when every
     *  use in its live span accesses the exact same non-zero constant offset {@code (xP±K)}. */
    private static List<String> rebaseConstantOffsetPointers(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        Pattern ldReg=Pattern.compile("ld (x(?:"+R16+")), (x(?:"+R16+"))");
        Pattern ldaBase=Pattern.compile("lda (x(?:"+R16+")), \\(?(x(?:"+R16+"))([+-])(0x[0-9a-f]+|\\d+)\\)?");
        Pattern ldSym=Pattern.compile("ld (x(?:"+R16+")), ("+SYMBOL+")");
        Pattern addReg=Pattern.compile("add (x(?:"+R16+")), (x(?:"+R16+"))");
        Pattern condBr=Pattern.compile("(?:jr|jrl|jp) [a-z]+, ("+SYMBOL+")");
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        for(int i=0;i<out.size();i++) {
            String rawDef=out.get(i);
            if(verbatim.containsKey(rawDef))continue;
            String c0=code(rawDef);
            String xp=null, xb=null, symRaw=null;
            long baseOff=0;
            int minUses=1;
            Matcher m;
            if((m=ldReg.matcher(c0)).matches()&&!m.group(1).equals(m.group(2))) {
                // Sound in both runtime and 32-bit LLVM mode: xP is only dereferenced via (xP+K)
                // (24-bit memory address) and proven dead at all exits of the span.
                xp=m.group(1); xb=m.group(2); minUses=2;
            } else if((m=ldaBase.matcher(c0)).matches()) {
                var iv=AsmOptimizer.parseAsmImmediate(m.group(4));
                if(iv.isEmpty())continue;
                xp=m.group(1); xb=m.group(2);
                baseOff=m.group(3).equals("-")?-iv.getAsLong():iv.getAsLong();
                if(baseOff<-128||baseOff>127)continue;
            } else if((m=ldSym.matcher(c0)).matches()) {
                String s=m.group(2);
                if(!AsmPatterns.registerBytes(s).isEmpty()||s.matches("sr|f|af|rfp|xsp|sp"))continue;
                xp=m.group(1);
                int comma=rawDef.indexOf(','), cm=rawDef.indexOf(';');
                symRaw=(cm<0?rawDef.substring(comma+1):rawDef.substring(comma+1,cm)).strip();
            } else continue;

            Set<String> xpBytes=AsmPatterns.registerBytes(xp);
            int scanStart=i+1, addIdx=-1;
            int nxt=nextInBlock(out,i+1);
            if(nxt>=0&&!verbatim.containsKey(out.get(nxt))) {
                Matcher am=addReg.matcher(code(out.get(nxt)));
                if(am.matches()&&am.group(1).equals(xp)&&!am.group(2).equals(xp)) {
                    addIdx=nxt; scanStart=nxt+1;
                }
            }

            Pattern offPat=Pattern.compile("\\("+xp+"([+-])(0x[0-9a-f]+|\\d+)\\)");
            Long commonOff=null;
            List<Integer> useLines=new ArrayList<>();
            List<Integer> branchExitTargets=new ArrayList<>();
            boolean sawBranch=false, hasUseBeforeBranch=false, ok=true;
            int endIdx=-1;
            for(int k=scanStart, steps=0;k<out.size()&&steps<16;k++,steps++) {
                if(verbatim.containsKey(out.get(k))){endIdx=k;break;}
                String ck=code(out.get(k));
                if(ck.isEmpty())continue;
                if(LABEL.matcher(ck).matches()){endIdx=k;break;}
                if(ck.matches("(?:call|calr|callh|ret|reti|swi|djnz)\\b.*")||ck.matches("(?:jr|jrl|jp) "+SYMBOL)){
                    endIdx=k;break;
                }
                Matcher cb=condBr.matcher(ck);
                if(cb.matches()) {
                    if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
                    Integer dest=ctx.labels.get(cb.group(1));
                    if(dest==null||ctx.duplicates.contains(cb.group(1))){ok=false;break;}
                    branchExitTargets.add(dest);
                    sawBranch=true;
                    continue;
                }
                Matcher om=offPat.matcher(ck);
                if(om.find()) {
                    var ov=AsmOptimizer.parseAsmImmediate(om.group(2));
                    if(ov.isEmpty()){ok=false;break;}
                    long off=om.group(1).equals("-")?-ov.getAsLong():ov.getAsLong();
                    if(off==0||off<-128||off>127){ok=false;break;}
                    if(commonOff==null)commonOff=off;
                    else if(commonOff!=off){ok=false;break;}
                    // Reject multiple occurrences on the same line or any other mention of xp bytes.
                    if(om.find()){ok=false;break;}
                    String stripped=offPat.matcher(ck).replaceAll("");
                    if(mentionsOverlap(stripped,xpBytes)){ok=false;break;}
                    useLines.add(k);
                    if(!sawBranch)hasUseBeforeBranch=true;
                    continue;
                }
                if(mentionsOverlap(ck,xpBytes)) {
                    // An overwriting `ld xp, ...` or `pop xp` cleanly terminates the live span.
                    if(ck.matches("(?:ld|lda) "+xp+", .+")&&!mentionsOverlap(ck.substring(ck.indexOf(',')+1),xpBytes)) {
                        endIdx=k;break;
                    }
                    if(ck.equals("pop "+xp)){endIdx=k;break;}
                    ok=false;break;
                }
            }
            if(!ok||commonOff==null||useLines.size()<minUses)continue;
            if(minUses>=2&&sawBranch&&!hasUseBeforeBranch)continue;
            long newOff=baseOff+commonOff;
            if(xb!=null&&(newOff<-128||newOff>127))continue;
            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            if(addIdx>=0&&!ctx.flagsDead(addIdx,AsmOptimizerSmallAddressOps.F_ALL))continue;
            int deadStart=useLines.get(useLines.size()-1)+1;
            if(endIdx>=0&&endIdx<deadStart)deadStart=endIdx;
            if(!AsmOptimizerAutoIncrement.regDead(ctx,deadStart,xpBytes))continue;
            boolean exitsDead=true;
            for(int dest:branchExitTargets) {
                if(!AsmOptimizerAutoIncrement.regDead(ctx,dest,xpBytes)){exitsDead=false;break;}
            }
            if(!exitsDead)continue;

            String newDef;
            if(xb!=null) {
                newDef=newOff==0?("ld "+xp+", "+xb):("lda "+xp+", "+xb+(newOff>=0?"+"+newOff:newOff));
            } else {
                newDef="ld "+xp+", "+symRaw+(commonOff>=0?"+"+commonOff:commonOff);
            }
            out.set(i,indent(rawDef)+newDef+trailingComment(rawDef));
            Pattern rawOff=Pattern.compile("\\("+xp+"[+-](?:0[xX][0-9a-fA-F]+|\\d+)\\)",Pattern.CASE_INSENSITIVE);
            for(int u:useLines) {
                String ru=out.get(u);
                int cm=ru.indexOf(';');
                String head=cm<0?ru:ru.substring(0,cm);
                out.set(u,rawOff.matcher(head).replaceFirst("("+xp+")")+(cm<0?"":ru.substring(cm)));
            }
        }
        return out;
    }

    /** 1) When 24-bit safe (runtime or highByteDead/canonical24BitResult), fold {@code ld xP, xB; inc|dec k, xP} → 3-byte {@code lda xP, xB±k}.
     *  2) Rewrite {@code lda xP, xB±k; <memop> (xP∓k)} → {@code lda xP, xB±k; <memop> (xB)} (-1 B, -4 cyc, keeps prefetch order).
     *  3) Otherwise swap flag-neutral 32-bit {@code dec k, xP; <op> (xP+k)} → {@code <op> (xP); dec k, xP}
     *     (and {@code inc k, xP; <op> (xP-k)} → {@code <op> (xP); inc k, xP}). */
    static List<String> foldCancelingPtrDeltaMem(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        Pattern ldCopy=Pattern.compile("ld (x(?:"+R16+")), (x(?:"+R16+"))");
        Pattern deltaPat=Pattern.compile("(inc|dec) ([1-8]|0x0*[1-8]), (x(?:"+R16+"))");
        Pattern ldaOff=Pattern.compile("lda (x(?:"+R16+")), \\(?(x(?:"+R16+"))([+-])(0x[0-9a-f]+|\\d+)\\)?");
        Pattern memOp=Pattern.compile("(?:ld[bwl]?|add[bw]?|sub[bw]?|adc|sbc|and[bw]?|or[bw]?|xor[bw]?|cp[bw]?|bit|set|res|chg|inc[bw]|dec[bw]) .+");
        boolean runtime=AsmOptimizerRuntime.RESTRICTED.get();
        for(int i=0;i<out.size();i++) {
            String raw0=out.get(i);
            if(verbatim.containsKey(raw0))continue;
            Matcher lm=ldCopy.matcher(code(raw0));
            if(!lm.matches()||lm.group(1).equals(lm.group(2)))continue;
            int j=nextInBlock(out,i+1);
            if(j<0||verbatim.containsKey(out.get(j)))continue;
            String raw1=out.get(j);
            Matcher dm=deltaPat.matcher(code(raw1));
            if(!dm.matches()||!dm.group(3).equals(lm.group(1)))continue;
            var kv=AsmOptimizer.parseAsmImmediate(dm.group(2));
            if(kv.isEmpty())continue;
            long k=kv.getAsLong();
            boolean isInc=dm.group(1).equals("inc");
            long delta=isInc?k:-k;
            String xp=lm.group(1);
            boolean safe24=runtime
                    ||AsmOptimizerSmallAddressOps.highByteDead(out,verbatim,j,xp)
                    ||AsmOptimizerSmallAddressOps.canonical24BitResult(out,verbatim,j,xp,delta);
            if(!safe24)continue;
            out.set(i,indent(raw0)+"lda "+xp+", "+lm.group(2)+(isInc?"+":"-")+k+trailingComment(raw0));
            String co1=commentOnly(raw1);
            out.set(j,co1==null?AsmOptimizerSmallAddressOps.DELETED:co1);
        }
        AsmOptimizerSmallAddressOps.compact(out);
        for(int i=0;i<out.size();i++) {
            String raw0=out.get(i);
            if(verbatim.containsKey(raw0))continue;
            String c0=code(raw0);
            int j=nextInBlock(out,i+1);
            if(j<0||verbatim.containsKey(out.get(j)))continue;
            String raw1=out.get(j), c1=code(raw1);
            if(!memOp.matcher(c1).matches())continue;
            // Case 2: lda xP, xB±k; <memop> (xP∓k) -> lda xP, xB±k; <memop> (xB)
            Matcher am=ldaOff.matcher(c0);
            if(am.matches()&&!am.group(1).equals(am.group(2))) {
                var kv=AsmOptimizer.parseAsmImmediate(am.group(4));
                if(kv.isPresent()) {
                    long k=kv.getAsLong();
                    String xp=am.group(1), xb=am.group(2), oppSign=am.group(3).equals("-")?"+":"-";
                    Pattern offPat=Pattern.compile("\\("+xp+Pattern.quote(oppSign)+"(0x[0-9a-f]+|\\d+)\\)");
                    Matcher om=offPat.matcher(c1);
                    if(om.find()) {
                        var ov=AsmOptimizer.parseAsmImmediate(om.group(1));
                        if(ov.isPresent()&&ov.getAsLong()==k&&!om.find()) {
                            int cm1=raw1.indexOf(';');
                            String head1=cm1<0?raw1:raw1.substring(0,cm1);
                            String newMem=Pattern.compile("\\("+xp+Pattern.quote(oppSign)+"(?:0[xX]0*"+Long.toHexString(k)+"|"+k+")\\)",Pattern.CASE_INSENSITIVE)
                                    .matcher(head1).replaceFirst("("+xb+")")+(cm1<0?"":raw1.substring(cm1));
                            out.set(j,newMem);
                            continue;
                        }
                    }
                }
            }
            // Case 3: dec/inc k, xP; <memop> (xP∓k) -> <memop> (xP); dec/inc k, xP
            Matcher dm=deltaPat.matcher(c0);
            if(!dm.matches())continue;
            var kv=AsmOptimizer.parseAsmImmediate(dm.group(2));
            if(kv.isEmpty())continue;
            long k=kv.getAsLong();
            String xp=dm.group(3), oppSign=dm.group(1).equals("dec")?"+":"-";
            Pattern offPat=Pattern.compile("\\("+xp+Pattern.quote(oppSign)+"(0x[0-9a-f]+|\\d+)\\)");
            Matcher om=offPat.matcher(c1);
            if(!om.find())continue;
            var ov=AsmOptimizer.parseAsmImmediate(om.group(1));
            if(ov.isEmpty()||ov.getAsLong()!=k||om.find())continue;
            Set<String> xpBytes=AsmPatterns.registerBytes(xp);
            if(mentionsOverlap(offPat.matcher(c1).replaceAll(""),xpBytes))continue;
            int cm1=raw1.indexOf(';');
            String head1=cm1<0?raw1:raw1.substring(0,cm1);
            String newMem=Pattern.compile("\\("+xp+Pattern.quote(oppSign)+"(?:0[xX]0*"+Long.toHexString(k)+"|"+k+")\\)",Pattern.CASE_INSENSITIVE)
                    .matcher(head1).replaceFirst("("+xp+")")+(cm1<0?"":raw1.substring(cm1));
            out.set(i,newMem);
            out.set(j,raw0);
        }
        return out;
    }

    /** Late 32-bit immediate load compaction (flag-neutral):
     *  - {@code -8..-1} ({@code 0xFFFFFFF8..0xFFFFFFFF}): {@code ld xR, 0; dec k, xR} (4 B vs 5 B, -4..-10 cyc CART, -2..-10 cyc RAM).
     *  - {@code 8..15}: {@code ld xR, 7; inc (v-7), xR} (4 B vs 5 B, -4..-10 cyc CART, -2..-10 cyc RAM).
     *  - When {@code splitRomImm16} is true, {@code 16..0xFFFF}: {@code ld R, imm16; extz xR}
     *    (identical 5 B ROM encoding, -2..-4 cyc on NGPC's 8-bit cartridge prefetch queue). */
    static List<String> splitLoad32Imm16(List<String> lines,Map<String,String> verbatim) {
        return splitLoad32(lines,verbatim,true);
    }

    static List<String> splitCompactLoad32(List<String> lines) {
        return splitLoad32(lines,Map.of(),false);
    }

    private static List<String> splitLoad32(List<String> lines,Map<String,String> verbatim,boolean splitRomImm16) {
        List<String> out=new ArrayList<>(lines.size()+32);
        Pattern ld32=Pattern.compile("ld (x(?:wa|bc|de|hl|ix|iy|iz)), (\\S+)");
        for(String raw:lines) {
            if(verbatim.containsKey(raw)){out.add(raw);continue;}
            String c=code(raw);
            Matcher m=ld32.matcher(c);
            if(m.matches()) {
                var imm=AsmOptimizer.parseAsmImmediate(m.group(2));
                if(imm.isPresent()) {
                    long v=imm.getAsLong();
                    String xreg=m.group(1), ind=indent(raw);
                    if((v>=-8L&&v<=-1L)||(v>=0xFFFFFFF8L&&v<=0xFFFFFFFFL)) {
                        int k=-(int)v;
                        out.add(ind+"ld "+xreg+", 0"+trailingComment(raw));
                        out.add(ind+"dec "+k+", "+xreg);
                        continue;
                    }
                    if(v>=8L&&v<=15L) {
                        int k=(int)(v-7L);
                        out.add(ind+"ld "+xreg+", 7"+trailingComment(raw));
                        out.add(ind+"inc "+k+", "+xreg);
                        continue;
                    }
                    if(splitRomImm16&&v>=16L&&v<=0xFFFFL) {
                        String r16=xreg.substring(1);
                        int comma=raw.indexOf(','), cm=raw.indexOf(';');
                        String immRaw=(cm<0?raw.substring(comma+1):raw.substring(comma+1,cm)).strip();
                        out.add(ind+"ld "+r16+", "+immRaw+trailingComment(raw));
                        out.add(ind+"extz "+xreg);
                        continue;
                    }
                }
            }
            out.add(raw);
        }
        return out;
    }

    private static final Pattern POP_REG=Pattern.compile("pop ([a-z0-9]+)");

    /** Replace 2+ consecutive dead general-purpose {@code pop}s (overwritten by a later
     *  {@code pop} in the same run or proved dead after the run) with flag-neutral
     *  {@code inc N, xsp} (N <= 8) or {@code lda xsp, xsp+N} (N > 8). */
    static List<String> foldDeadPopRuns(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        AsmOptimizerSmallAddressOps.FlagContext ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
        int i=0;
        while(i<out.size()) {
            if(verbatim.containsKey(out.get(i))||!POP_REG.matcher(code(out.get(i))).matches()){i++;continue;}
            List<Integer> idxs=new ArrayList<>();
            List<String> regs=new ArrayList<>();
            int j=i;
            while(j<out.size()) {
                String raw=out.get(j);
                if(verbatim.containsKey(raw))break;
                String c=code(raw);
                if(c.isEmpty()){j++;continue;}
                Matcher pm=POP_REG.matcher(c);
                if(!pm.matches())break;
                idxs.add(j);regs.add(pm.group(1));
                j++;
            }
            if(idxs.size()<2){i=Math.max(j,i+1);continue;}
            int m=idxs.size();
            boolean[] dead=new boolean[m];
            int afterRun=idxs.get(m-1)+1;
            // Walk backward tracking bytes guaranteed to be overwritten by later pops in the run.
            Set<String> overwrittenLater=new HashSet<>();
            for(int k=m-1;k>=0;k--) {
                String r=regs.get(k);
                Set<String> rb=AsmPatterns.registerBytes(r);
                if(rb.isEmpty()||r.equals("sr")||r.equals("f")||r.equals("af"))continue;
                Set<String> remaining=new HashSet<>(rb);
                remaining.removeAll(overwrittenLater);
                if(remaining.isEmpty()
                        ||AsmOptimizerAutoIncrement.regDead(ctx,afterRun,remaining)) {
                    dead[k]=true;
                }
                overwrittenLater.addAll(rb);
            }
            // Fold contiguous sub-runs of >= 2 dead pops in-place using DELETED sentinel so indices stay stable.
            for(int b=m-1;b>=0;b--) {
                if(!dead[b])continue;
                int a=b;
                while(a>0&&dead[a-1])a--;
                int count=b-a+1;
                if(count>=2) {
                    int totalBytes=0;
                    for(int k=a;k<=b;k++)totalBytes+=AsmPatterns.registerBytes(regs.get(k)).size();
                    if(totalBytes>=2&&totalBytes<=32767) {
                        int firstIdx=idxs.get(a);
                        String ind=indent(out.get(firstIdx));
                        String adj=totalBytes<=8?("inc "+totalBytes+", xsp"):("lda xsp, xsp+"+totalBytes);
                        out.set(firstIdx,ind+adj+trailingComment(out.get(firstIdx)));
                        for(int k=a+1;k<=b;k++) {
                            int idx=idxs.get(k);
                            String co=commentOnly(out.get(idx));
                            out.set(idx,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
                        }
                        ctx.invalidateSummaries();
                    }
                }
                b=a;
            }
            i=Math.max(j,i+1);
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }

    private static int nextInBlock(List<String> lines,int from) {
        int j=from;
        while(j<lines.size()&&!lines.get(j).startsWith(";@cc900-block")&&code(lines.get(j)).isEmpty())j++;
        if(j>=lines.size()||lines.get(j).startsWith(";@cc900-block")||LABEL.matcher(code(lines.get(j))).matches())return -1;
        return j;
    }

    private static int nextNonEmpty(List<String> lines,int from) {
        int j=from;
        while(j<lines.size()&&code(lines.get(j)).isEmpty())j++;
        return j<lines.size()?j:-1;
    }

    private static List<String> foldCarryDiamonds(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        final int NON_CARRY=AsmOptimizerSmallAddressOps.F_ALL&~AsmOptimizerSmallAddressOps.F_C;
        for(;;) {
            // Count token references across all lines (including resolved verbatim directives/tables).
            Map<String,Integer> refs=new HashMap<>();
            Map<String,Integer> defs=new HashMap<>();
            for(String raw:out) {
                String res=verbatim.getOrDefault(raw,raw);
                String c=code(res);
                if(c.isEmpty())continue;
                if(LABEL.matcher(c).matches()) {
                    String name=c.substring(0,c.length()-1);
                    defs.merge(name,1,Integer::sum);
                    continue;
                }
                Matcher t=TOKEN.matcher(c);
                while(t.find())refs.merge(t.group(),1,Integer::sum);
            }
            AsmOptimizerSmallAddressOps.FlagContext ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            boolean changed=false;
            for(int i=0;i<out.size();i++) {
                if(!code(out.get(i)).equals("push sr"))continue;
                int i1=nextNonEmpty(out,i+1); if(i1<0)continue;
                int i2=nextNonEmpty(out,i1+1); if(i2<0)continue;
                int i3=nextNonEmpty(out,i2+1); if(i3<0)continue;
                int i4=nextNonEmpty(out,i3+1); if(i4<0)continue;
                int i5=nextNonEmpty(out,i4+1); if(i5<0)continue;
                int i6=nextNonEmpty(out,i5+1); if(i6<0)continue;
                int i7=nextNonEmpty(out,i6+1); if(i7<0)continue;
                int i8=nextNonEmpty(out,i7+1); if(i8<0)continue;
                int i9=nextNonEmpty(out,i8+1); if(i9<0)continue;
                if(verbatim.containsKey(out.get(i1)))continue;
                String c1=code(out.get(i1));
                if(LABEL.matcher(c1).matches()||c1.matches("(?:jr|jrl|jp|call|calr|callh|ret|reti|djnz|push|pop|swi)\\b.*")
                        ||c1.matches(".*\\b(?:sr|f|sp|xsp|rfp|af)\\b.*"))continue;
                String c6=code(out.get(i6)), c9=code(out.get(i9));
                if(!LABEL.matcher(c6).matches()||!LABEL.matcher(c9).matches())continue;
                String lc=c6.substring(0,c6.length()-1), le=c9.substring(0,c9.length()-1);
                if(lc.equals(le)||defs.getOrDefault(lc,0)!=1||defs.getOrDefault(le,0)!=1)continue;
                if(refs.getOrDefault(lc,0)!=1||refs.getOrDefault(le,0)!=1)continue;
                if(!code(out.get(i2)).matches("(?:jr|jrl|jp) c, "+Pattern.quote(lc)))continue;
                if(!code(out.get(i3)).equals("pop sr"))continue;
                if(!code(verbatim.getOrDefault(out.get(i4),out.get(i4))).equals("rcf"))continue;
                if(!code(out.get(i5)).matches("(?:jr|jrl|jp) "+Pattern.quote(le)))continue;
                if(!code(out.get(i7)).equals("pop sr"))continue;
                if(!code(verbatim.getOrDefault(out.get(i8),out.get(i8))).equals("scf"))continue;
                if(!ctx.flagsDead(i9,NON_CARRY))continue;
                // Collapse the entire diamond to just `<op>` at i1!
                for(int idx:new int[]{i9,i8,i7,i6,i5,i4,i3,i2,i}) {
                    String rem=out.get(idx);
                    if(verbatim.containsKey(rem)) {
                        try { verbatim.remove(rem); } catch (UnsupportedOperationException ignored) {}
                    }
                    String co=commentOnly(rem);
                    if(co==null)out.remove(idx);else out.set(idx,co);
                }
                changed=true;
                break; // rebuild refs/ctx for fixed-point iteration
            }
            if(!changed)break;
        }
        return out;
    }

    /** Remove provably dead {@code rcf}/{@code scf} instructions (when {@code C, H, N} are all overwritten
     *  before any read on every path). Safely handles verbatim-wrapped {@code rcf}/{@code scf}. */
    static List<String> removeDeadCarryOps(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        final int CHN=AsmOptimizerSmallAddressOps.F_C|AsmOptimizerSmallAddressOps.F_H|AsmOptimizerSmallAddressOps.F_N;
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        for(int i=0;i<out.size();i++) {
            String raw=out.get(i);
            String resolved=verbatim.getOrDefault(raw,raw);
            String c=code(resolved);
            if(!c.equals("rcf")&&!c.equals("scf"))continue;
            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            if(!ctx.flagsDead(i,CHN))continue;
            if(verbatim.containsKey(raw)) {
                try { verbatim.remove(raw); } catch (UnsupportedOperationException ignored) { continue; }
            }
            String co=commentOnly(resolved);
            out.set(i,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
            ctx.invalidateSummaries();
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }

    private static final Pattern ZERO_LOW_IMM=Pattern.compile(
            "(add|sub|or|xor|and) (x(?:wa|bc|de|hl|ix|iy|iz)|wa|bc|de|hl), ([^,\\s()]+)");

    /** An immediate whose low half is neutral only changes the upper half of the register:
     *  {@code add xwa,0x300000} → {@code add qwa,0x30}, {@code add wa,0x1200} → {@code add w,0x12}
     *  (likewise sub, or, xor; and with an all-ones low half). The narrow form leaves C, S and N
     *  identical (no carry or borrow ever enters the upper half; V too for add/sub), but Z, H and
     *  for logic ops P/V only reflect the upper half, so those flags must be dead.
     *  {@code symbolicHigh} may supply a symbolic operand for (expression, shift); null keeps a number. */
    static List<String> narrowZeroLowImmediates(List<String> lines,Map<String,String> verbatim,
                                                java.util.function.BiFunction<String,Integer,String> symbolicHigh) {
        List<String> out=new ArrayList<>(lines);
        AsmOptimizerSmallAddressOps.FlagContext ctx=null;
        for(int i=0;i<out.size();i++) {
            String raw=out.get(i);
            if(verbatim.containsKey(raw))continue;
            Matcher m=ZERO_LOW_IMM.matcher(code(raw));
            if(!m.matches())continue;
            String op=m.group(1), reg=m.group(2), expr=m.group(3);
            if(!AsmPatterns.registerBytes(expr).isEmpty())continue;
            var resolved=AsmOptimizerSmallAddressOps.resolveConstant(expr);
            if(resolved.isEmpty())continue;
            boolean wide=reg.startsWith("x");
            int shift=wide?16:8;
            long full=wide?0xFFFFFFFFL:0xFFFFL, lowMask=(1L<<shift)-1;
            long v=resolved.getAsLong()&full;
            long neutral=op.equals("and")?lowMask:0, high=v>>>shift;
            if((v&lowMask)!=neutral||high==(op.equals("and")?lowMask:0))continue;
            String narrow=wide?"q"+reg.substring(1):reg.substring(0,1);
            int mask=AsmOptimizerSmallAddressOps.F_Z|AsmOptimizerSmallAddressOps.F_H
                    |(op.matches("add|sub")?0:AsmOptimizerSmallAddressOps.F_V);
            if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
            if(ctx.inProtectedFence(i)||!ctx.flagsDead(i,mask))continue;
            String operand=AsmOptimizer.parseAsmImmediate(expr).isPresent()||symbolicHigh==null
                    ?null:symbolicHigh.apply(expr,shift);
            if(operand==null)operand="0x"+Long.toHexString(high);
            out.set(i,indent(raw)+op+" "+narrow+", "+operand+trailingComment(raw));
            ctx.invalidateSummaries();
        }
        return out;
    }

    private static final String DEAD_REG="(?:x?(?:wa|bc|de|hl|ix|iy|iz)|[wabcdehl])";
    private static final String DEAD_SRC="(?:x?(?:wa|bc|de|hl|ix|iy|iz)|[wabcdehl]|-?(?:0x[0-9a-f]+|\\d+))";
    private static final Pattern DEAD_LD=Pattern.compile("ld ("+DEAD_REG+"), "+DEAD_SRC);
    private static final Pattern DEAD_ALU2=Pattern.compile("(?:add|adc|sub|sbc|and|or|xor) ("+DEAD_REG+"), "+DEAD_SRC);
    private static final Pattern DEAD_SHIFT=Pattern.compile("(?:sll|sla|srl|sra|rl|rr|rlc|rrc) (?:(?:\\d+|a), )?("+DEAD_REG+")");
    private static final Pattern DEAD_INCDEC=Pattern.compile("(?:inc|dec) (?:\\d+, )?("+DEAD_REG+")");
    private static final Pattern DEAD_UNARY=Pattern.compile("(?:neg|cpl|extz|exts) ("+DEAD_REG+")");

    /** Delete register-only writes (loads, ALU ops, shifts) whose destination bytes are overwritten
     *  or never read on every path, provided any flags they write are dead too. Typical source: the
     *  last pointer/shift update left over after unrolling a loop. Memory operands are never touched,
     *  so a removed instruction has no effect besides its register and flag results. */
    static List<String> removeDeadRegisterWrites(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        for(int round=0;round<4;round++) {
            boolean changed=false;
            AsmOptimizerSmallAddressOps.FlagContext ctx=null;
            for(int i=0;i<out.size();i++) {
                String raw=out.get(i);
                if(raw==AsmOptimizerSmallAddressOps.DELETED||verbatim.containsKey(raw))continue;
                String c=code(raw);
                if(c.isEmpty())continue;
                Matcher m;String dest;boolean writesFlags=true;
                if((m=DEAD_LD.matcher(c)).matches()){dest=m.group(1);writesFlags=false;}
                else if((m=DEAD_ALU2.matcher(c)).matches())dest=m.group(1);
                else if((m=DEAD_SHIFT.matcher(c)).matches())dest=m.group(1);
                else if((m=DEAD_INCDEC.matcher(c)).matches()){dest=m.group(1);writesFlags=dest.length()==1;}
                else if((m=DEAD_UNARY.matcher(c)).matches()){dest=m.group(1);writesFlags=!c.startsWith("ext");}
                else continue;
                Set<String> bytes=AsmPatterns.registerBytes(dest);
                if(bytes.isEmpty())continue;
                if(ctx==null)ctx=new AsmOptimizerSmallAddressOps.FlagContext(out,verbatim);
                if(ctx.inProtectedFence(i))continue;
                if(writesFlags&&!ctx.flagsDead(i,AsmOptimizerSmallAddressOps.F_ALL))continue;
                if(!AsmOptimizerAutoIncrement.regDead(ctx,i+1,bytes))continue;
                String co=commentOnly(raw);
                out.set(i,co==null?AsmOptimizerSmallAddressOps.DELETED:co);
                ctx.invalidateSummaries();
                changed=true;
            }
            AsmOptimizerSmallAddressOps.compact(out);
            if(!changed)break;
        }
        return out;
    }
}

import java.util.*;
import java.util.regex.*;

/** Whole-window copy setup fold with local callee kill and scratch liveness proofs. */
final class AsmOptimizerBlockCopy {
    private static String code(String raw) { return AsmPatterns.stripComment(raw); }

    private static boolean calleeKillsXiz(List<String> lines, String name) {
        return calleeKillsXiz(lines, name, new HashSet<>());
    }
    private static boolean calleeKillsXiz(List<String> lines, String name, Set<String> visiting) {
        if(!visiting.add(name))return false;
        int entry = -1;
        for (int i=0;i<lines.size();i++) if(code(lines.get(i)).equals(name+":")) {
            if(entry>=0)return false; entry=i;
        }
        if(entry<0)return false;
        for(int i=entry+1;i<lines.size();i++) {
            String c=code(lines.get(i));
            if(c.isEmpty())continue;
            if(c.matches("ld xiz, x(?:wa|bc|de|hl|ix|iy)"))return true;
            Matcher nested=Pattern.compile("(?:call|calr) ([a-z_.$][\\w.$]*)").matcher(c);
            if(nested.matches())return calleeKillsXiz(lines,nested.group(1),visiting);
            if(!c.matches("push (?:sr|f|x(?:wa|bc|de|hl|ix|iy))"))return false;
        }
        return false;
    }

    private static boolean scratchDead(List<String> lines, int start) {
        Map<String,Integer> labels=new HashMap<>();
        for(int i=0;i<lines.size();i++) {
            String c=code(lines.get(i));
            if(c.matches("[a-z_.$][\\w.$]*:"))labels.put(c.substring(0,c.length()-1),i);
        }
        // Track lower/upper word separately: the next loop iteration commonly
        // kills IZ before a helper kills the rest of XIZ.
        ArrayDeque<int[]> work=new ArrayDeque<>(); work.add(new int[]{start,3});
        Set<Integer> seen=new HashSet<>();
        Pattern aliases=Pattern.compile("\\b(?:xiz|iz|qiz|izh|izl|qizh|qizl)\\b");
        while(!work.isEmpty()) {
            int[] state=work.removeFirst(); int i=state[0], alive=state[1];
            if(i>=lines.size()||seen.size()>1000)return false;
            if(!seen.add(i*4+alive))continue;
            String c=code(lines.get(i));
            if(c.isEmpty()||c.endsWith(":")){work.add(new int[]{i+1,alive});continue;}
            if(c.matches("ld xiz, .+") && !aliases.matcher(c.substring("ld xiz, ".length())).find())continue;
            if(c.matches("ld iz, .+") && !aliases.matcher(c.substring("ld iz, ".length())).find()) {
                alive &= ~1;
                if(alive!=0)work.add(new int[]{i+1,alive});
                continue;
            }
            Matcher call=Pattern.compile("(?:call|calr) ([a-z_.$][\\w.$]*)").matcher(c);
            if(call.matches()) {
                if(!calleeKillsXiz(lines,call.group(1)))return false;
                continue;
            }
            Matcher uses=aliases.matcher(c);
            while(uses.find()) {
                String token=uses.group(); int bytes=token.equals("xiz")?3:token.startsWith("q")?2:1;
                if((alive&bytes)!=0)return false;
            }
            Matcher jump=Pattern.compile("(?:jr|jrl|jp) (?:(?:z|nz|c|nc|eq|ne|lt|le|gt|ge|ult|ule|ugt|uge|ov|nov|mi|pl), )?([a-z_.$][\\w.$]*)").matcher(c);
            if(jump.matches()) {
                Integer target=labels.get(jump.group(1)); if(target==null)return false;
                work.add(new int[]{target,alive}); if(c.contains(","))work.add(new int[]{i+1,alive});
                continue;
            }
            if(!c.matches("(?:ld[bw]?|lda|add|sub|and|or|xor|cp|inc|dec|extz|exts|pushw?|pop|bit|set|res) .+"))return false;
            work.add(new int[]{i+1,alive});
        }
        return true;
    }

    static List<String> fold(List<String> lines) {
        List<String> out=new ArrayList<>(lines);
        String[] pattern={"push xbc","ld iz, bc","sub iz, wa","ld (xsp), iz","ld bc, wa",null,
            "push xhl","push xde","ld xhl, xiz","ld iz, de",null,null,"extz xiz","ld xde, xiz",
            "ldir (xde+), (xhl+)","pop xde","pop xhl","pop xbc"};
        for(int i=0;i+pattern.length<=out.size();i++) {
            boolean matches=true;
            for(int j=0;j<pattern.length;j++)if(pattern[j]!=null)matches&=code(out.get(i+j)).equals(pattern[j]);
            if(!matches)continue;
            Matcher call=Pattern.compile("(?:call|calr) ([a-z_.$][\\w.$]*)").matcher(code(out.get(i+5)));
            String mask=code(out.get(i+10)),bits=code(out.get(i+11));
            boolean wordMasks=mask.matches("and iz, (?:0x0*1[fF]{3}|0*1[fF]{3}h|8191)")
                    && bits.matches("or iz, (?:0x0*4000|0*4000h|16384)");
            boolean byteMasks=mask.matches("and izh, (?:0x0*1[fF]|0*1[fF]h|31)")
                    && bits.matches("or izh, (?:0x0*40|0*40h|64)");
            if(!call.matches()||!calleeKillsXiz(out,call.group(1))||!(wordMasks||byteMasks)
                    ||!AsmOptimizerUpperWord.flagsDiscarded(out,i+17)||!scratchDead(out,i+18))continue;
            String[] replacement={"sub bc, wa","push xbc",null,null,"ld bc, wa",code(out.get(i+5)),
                "push xhl","push xde","ld xhl, xiz",null,"and d, 31","or d, 64","extz xde",null,
                "ldir (xde+), (xhl+)","pop xde","pop xhl","pop xbc"};
            List<String> changed=new ArrayList<>();
            for(int j=0;j<pattern.length;j++) {
                String raw=out.get(i+j);int c=raw.indexOf(';');
                String indent=raw.substring(0,raw.length()-raw.stripLeading().length());
                if(replacement[j]!=null)changed.add(indent+replacement[j]+(c<0?"":" "+raw.substring(c)));
                else if(c>=0)changed.add(indent+raw.substring(c));
            }
            out.subList(i,i+pattern.length).clear();out.addAll(i,changed);
        }
        return out;
    }
}

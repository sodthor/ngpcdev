package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Trajectory state is independent of scrolling; rendering subtracts camera X. */
public final class Pdroms3TrajectoryTest {
    public static void main(String[] args) throws Exception {
        Map<String,Integer> symbols=new HashMap<>();
        for(String line:Files.readAllLines(Path.of(args[1]))) {
            String[] p=line.trim().split("\\s+");
            if(p.length>=3 && p[0].startsWith("_") && p[1].equals("Int")) symbols.put(p[0],Integer.parseInt(p[2],16));
        }
        Pdroms3ShootTest.symbols=symbols;
        int cases=0;
        for(int scroll:new int[]{0,16,48,96}) for(int curve=0;curve<10;curve++) {
            Memory m=new Memory(NgpLoader.load(args[0]).data);
            Registers r=new Registers();r.setSR(0x0800);
            Pdroms3ShootTest.memory=m;Pdroms3ShootTest.registers=r;Pdroms3ShootTest.cpu=new Cpu(m,r);
            Pdroms3ShootTest.call("loadGfx",0);Pdroms3ShootTest.call("loadCommon");
            int enemy=symbols.get("_ENMY"),player=symbols.get("_PLAYER"),curves=symbols.get("_CURVES")+curve*2050;
            m.writeByte(symbols.get("_NBE"),1);m.writeByte(symbols.get("_CUR_CURV"),curve);
            m.writeByte(player,80+scroll);m.writeByte(player+1,128);m.writeByte(player+5,0);
            m.writeByte(enemy,224);m.writeByte(enemy+1,224);m.writeByte(enemy+5,1);m.writeByte(enemy+8,1);
            m.writeByte(enemy+2,200);m.writeWord(symbols.get("_CURROW"),20);
            for(int frame=0;frame<24;frame++) {
                m.writeByte(symbols.get("_SCR1_X"),scroll);m.writeByte(0x8033,frame&255);m.writeByte(0x8035,frame&255);
                Pdroms3ShootTest.call("enemiesMove");
                int x=m.readByte(curves+2+frame*2),y=m.readByte(curves+3+frame*2);
                if(m.readByte(enemy)!=x || m.readByte(enemy+1)!=y || m.readWord(enemy+6)!=2*(frame+1))
                    throw new AssertionError("trajectory curve="+curve+" scroll="+scroll+" frame="+frame+" expected="+x+","+y+" actual="+m.readByte(enemy)+","+m.readByte(enemy+1));
                Pdroms3ShootTest.call("showSprites");
                int yi=(y>=248?y-256:y)-8,slot=18;
                int tile=m.readWord(symbols.get("_T_ENMY"));
                for(int col=0;col<2;col++) for(int row=0;row<2;row++) {
                    int sx=x-8+col*8-scroll,sy=yi+row*8;
                    if(sx<=-8 || sx>=160 || sy<=-8 || sy>=152) continue;
                    int at=0x8800+slot++*4;
                    if((m.readWord(at)&511)!=tile+col+row*3 || m.readByte(at+2)!=(sx&255) || m.readByte(at+3)!=(sy&255))
                        throw new AssertionError("render curve="+curve+" scroll="+scroll+" frame="+frame+" expected="+(sx&255)+","+(sy&255)+" actual="+m.readByte(at+2)+","+m.readByte(at+3));
                }
                // Rendering must not mutate world-space enemy coordinates.
                if(m.readByte(enemy)!=x || m.readByte(enemy+1)!=y) throw new AssertionError("render changed trajectory");
                int expectedPlayerX=80-12;
                if(m.readByte(0x8802)!=expectedPlayerX || m.readByte(0x8803)!=116)
                    throw new AssertionError("player render scroll="+scroll+" expected="+expectedPlayerX+",116 actual="+m.readByte(0x8802)+","+m.readByte(0x8803));
                cases++;
            }
        }
        System.out.println("Pdroms3TrajectoryTest: PASS ("+cases+" trajectory/render checks across 10 curves and 4 scroll positions)");
    }
}
package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Identical-state sprite renderer A/B benchmark, independent of VBL scheduling. */
public final class Pdroms3SpriteBench {
    record Result(byte[] spriteMemory, long cycles) {}
    static Result run(String rom, String map, int enemies, int bullets, int scroll) throws Exception {
        Pdroms3ShootTest.symbols.clear();
        for (String line : Files.readAllLines(Path.of(map))) {
            String[] p=line.trim().split("\\s+");
            if(p.length>=3 && p[0].startsWith("_") && p[1].equals("Int"))
                Pdroms3ShootTest.symbols.put(p[0],Integer.parseInt(p[2],16));
        }
        Memory m=new Memory(NgpLoader.load(rom).data);
        Registers r=new Registers();r.setSR(0x0800);
        Cpu cpu=new Cpu(m,r);
        Pdroms3ShootTest.memory=m;Pdroms3ShootTest.registers=r;Pdroms3ShootTest.cpu=cpu;
        Pdroms3ShootTest.call("loadGfx",0);
        int player=Pdroms3ShootTest.address("player"),enemy=Pdroms3ShootTest.address("enmy");
        m.writeByte(player,80+scroll);m.writeByte(player+1,100);m.writeByte(player+5,12);
        m.writeByte(Pdroms3ShootTest.address("scr1_x"),scroll);
        m.writeByte(Pdroms3ShootTest.address("nbe"),enemies);
        m.writeByte(Pdroms3ShootTest.address("curEnmy"),1);
        for(int i=0;i<enemies;i++) {
            m.writeByte(enemy+i*10,32+scroll+i*16);
            m.writeByte(enemy+i*10+1,32+i*8);
            m.writeByte(enemy+i*10+5,1);
        }
        m.writeByte(Pdroms3ShootTest.address("nbs"),bullets);
        m.writeByte(Pdroms3ShootTest.address("nbs")+1,bullets);
        int shots=Pdroms3ShootTest.address("sh");
        for(int bank=0;bank<2;bank++)for(int i=0;i<bullets;i++) {
            m.writeByte(shots+bank*96+i*6,48+scroll+i*16);
            m.writeByte(shots+bank*96+i*6+1,64+i*8);
            m.writeByte(shots+bank*96+i*6+2,40);
        }
        long start=cpu.getCycles();
        Pdroms3ShootTest.call("showSprites");
        long elapsed=cpu.getCycles()-start;
        byte[] memory=new byte[0x500];
        for(int i=0;i<memory.length;i++)memory[i]=(byte)m.readByte(0x8800+i);
        return new Result(memory,elapsed);
    }
    public static void main(String[] args) throws Exception {
        long before=0,after=0;int cases=0;
        for(int enemies:new int[]{0,1,4,8})for(int bullets:new int[]{0,2,4})for(int scroll:new int[]{0,48,96}) {
            Result a=run(args[0],args[1],enemies,bullets,scroll);
            Result b=run(args[2],args[3],enemies,bullets,scroll);
            if(!Arrays.equals(a.spriteMemory,b.spriteMemory))throw new AssertionError("sprite memory mismatch enemies="+enemies+" bullets="+bullets+" scroll="+scroll);
            before+=a.cycles;after+=b.cycles;cases++;
        }
        System.out.printf("Pdroms3SpriteBench: PASS (%d identical states; all sprite/color memory equal); mean cycles %.1f -> %.1f (%.2f%% reduction)%n",
            cases,(double)before/cases,(double)after/cases,100.0*(before-after)/before);
    }
}
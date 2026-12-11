package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Exact sprite API semantics, neighboring memory and callee-register preservation. */
public final class Pdroms3SpriteEmissionTest {
    public static void main(String[] args) throws Exception {
        int entry = -1;
        for (String raw : Files.readAllLines(Path.of(args[1]))) {
            String[] fields = raw.trim().split("\\s+");
            if (fields.length >= 3 && fields[0].equals("_SETSPRITE") && fields[1].equals("Int"))
                entry = Integer.parseInt(fields[2],16);
        }
        if (entry < 0) throw new AssertionError("SetSprite symbol missing");
        byte[] rom = NgpLoader.load(args[0]).data;
        Random random = new Random(9009);
        long cycles = 0, instructions = 0;
        int cases = 0;
        for (int sprite = 0; sprite < 256; sprite++) for (int seed = 0; seed < 16; seed++) {
            Memory mem = new Memory(rom);
            Registers reg = new Registers();
            reg.setSR(0x0800);
            int[][] banks = new int[4][4];
            for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) {
                banks[bank][pair] = random.nextInt();
                reg.setBankGP32(bank,pair,banks[bank][pair]);
            }
            int ix=random.nextInt(), iy=random.nextInt(), iz=random.nextInt();
            reg.setXIX(ix);reg.setXIY(iy);reg.setXIZ(iz);
            for (int a=0x8800;a<0x8d00;a++) mem.writeByte(a,0xa5);
            int tile=seed==0?0:seed==1?65535:random.nextInt(65536);
            int x=random.nextInt(256),y=random.nextInt(256),palette=random.nextInt(256),ctrl=random.nextInt(256);
            int[] values={sprite,tile,x,y,palette,ctrl};
            mem.writeDword(0x6b00,0x20fff0);
            for (int i=0;i<values.length;i++) mem.writeWord(0x6b04+2*i,values[i]);
            reg.setXSP(0x6b00);reg.setPC(entry);
            Cpu cpu=new Cpu(mem,reg);
            int steps=0;
            while (reg.getPC()!=0x20fff0 && steps++<1000) cpu.step();
            if(reg.getPC()!=0x20fff0 || reg.getXSP()!=0x6b04) throw new AssertionError("return/stack");
            for (int a=0x8800;a<0x8d00;a++) {
                int expected=0xa5,offset=a-(0x8800+4*sprite),word=tile|(ctrl<<8);
                if(offset==0)expected=word&255;
                if(offset==1)expected=(word>>>8)&255;
                if(offset==2)expected=x;
                if(offset==3)expected=y;
                if(a==0x8c00+sprite)expected=palette;
                if(mem.readByte(a)!=expected) throw new AssertionError("sprite="+sprite+" address="+Integer.toHexString(a));
            }
            for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++) {
                if(bank==0&&(pair==0||pair==3))continue; // declared scratch
                if(reg.getBankGP32(bank,pair)!=banks[bank][pair])throw new AssertionError("callee GP");
            }
            if(reg.getXIX()!=ix||reg.getXIY()!=iy||reg.getXIZ()!=iz)throw new AssertionError("callee index");
            cycles+=cpu.getCycles();instructions+=steps;cases++;
        }
        System.out.printf("Pdroms3SpriteEmissionTest: PASS (%d calls; mean %.1f modeled cycles, %.1f instructions)%n",
            cases,(double)cycles/cases,(double)instructions/cases);
    }
}
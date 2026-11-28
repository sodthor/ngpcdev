package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Real ROM projectile creation, movement and removal regression. */
public final class Pdroms3ShootTest {
    static Map<String,Integer> symbols = new HashMap<>();
    static Memory memory;
    static Registers registers;
    static Cpu cpu;
    static int address(String name) { return symbols.get("_" + name.toUpperCase()); }
    static void call(String name, int... args) {
        registers.setXSP(0x6b00);
        memory.writeDword(0x6b00,0x20fff0);
        for(int i=0;i<args.length;i++) memory.writeWord(0x6b04+2*i,args[i]);
        registers.setPC(address(name));
        int steps=0;
        while(registers.getPC()!=0x20fff0 && steps++<2000000) cpu.step();
        if(registers.getPC()!=0x20fff0 || registers.getXSP()!=0x6b04) throw new AssertionError("call " + name);
    }
    static void require(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    public static void main(String[] args) throws Exception {
        for(String line:Files.readAllLines(Path.of(args[1]))) {
            String[] p=line.trim().split("\\s+");
            if(p.length>=3 && p[0].startsWith("_") && p[1].equals("Int")) symbols.put(p[0],Integer.parseInt(p[2],16));
        }
        int cases=0;
        for(int power=0;power<4;power++) for(int speed=1;speed<=2;speed++) {
            memory=new Memory(NgpLoader.load(args[0]).data);
            registers=new Registers(); registers.setSR(0x0800); cpu=new Cpu(memory,registers);
            int player=address("player");
            memory.writeByte(player,200);memory.writeByte(player+1,140);memory.writeByte(player+5,10);
            call("addShoot",1,80,40,2,power,speed);
            require(memory.readByte(address("nbs")+1)==power+1,"creation count power="+power);
            int[][] dx={{0,0,0,0},{-1,1,0,0},{-1,0,1,0},{-1,1,-1,1}};
            int shootStride=Pdroms3TestLayout.shoot(symbols);
            int shots=address("sh")+16*shootStride;
            for(int frame=0;frame<5;frame++) {
                for(int i=0;i<=power;i++) {
                    int p=shots+i*shootStride,dy=(power<3?2:i<2?-1:1)*speed;
                    require(memory.readByte(p)==((80+frame*dx[power][i]*speed)&255),"x power="+power+" frame="+frame+" shot="+i+" actual="+memory.readByte(p));
                    require(memory.readByte(p+1)==((40+frame*dy)&255),"y power="+power+" frame="+frame+" shot="+i);
                    require(memory.readByte(p+2)==64-frame,"life");
                    require((byte)memory.readByte(p+3)==dx[power][i]*speed,"dx");
                    require((byte)memory.readByte(p+4)==dy,"dy");
                    require(memory.readByte(p+5)==1,"damage");
                }
                call("shootsMove");
                require(memory.readByte(address("nbs")+1)==power+1,"movement count");
            }
            // Force first shot outside bottom; remaining records must compact.
            memory.writeByte(shots+1,156);
            call("shootsMove");
            require(memory.readByte(address("nbs")+1)==power,"removed/compacted count");
            cases++;
        }
        for(int type=0;type<2;type++) {
            memory=new Memory(NgpLoader.load(args[0]).data);
            registers=new Registers(); registers.setSR(0x0800); cpu=new Cpu(memory,registers);
            int player=address("player"), enemy=address("enmy");
            memory.writeByte(player,200);memory.writeByte(player+1,140);memory.writeByte(player+5,10);
            memory.writeByte(address("nbe"),1);memory.writeWord(address("currow"),20);
            memory.writeByte(enemy,80);memory.writeByte(enemy+1,40);
            memory.writeByte(enemy+3,1);memory.writeByte(enemy+5,1);
            memory.writeByte(enemy+8,type); // rush/curve; ten-byte ENEMY record
            if(type==1) {
                int curve=address("curves");
                // Pick the first existing curve's coordinates as independent oracle.
                memory.writeByte(address("cur_curv"),0);
                memory.writeWord(enemy+6,0);
                require(memory.readWord(curve)>2,"curve fixture");
            }
            call("enemiesMove");
            require(memory.readByte(address("nbs")+1)==2,"enemy firing count type="+type);
            require(memory.readByte(enemy+2)==24,"enemy firing cooldown");
            int shots=address("sh")+16*Pdroms3TestLayout.shoot(symbols);
            require((byte)memory.readByte(shots+3)==(type==0?-2:-1),"enemy firing speed");
            require((byte)memory.readByte(shots+4)==(type==0?4:2),"enemy vertical speed");
            call("enemiesMove");
            require(memory.readByte(address("nbs")+1)==2 && memory.readByte(enemy+2)==23,"cooldown prevents repeated firing");
        }
        memory=new Memory(NgpLoader.load(args[0]).data);
        registers=new Registers(); registers.setSR(0x0800); cpu=new Cpu(memory,registers);
        memory.writeByte(address("player"),80); memory.writeByte(address("player")+1,40);
        memory.writeByte(address("player")+5,10);
        call("addShoot",1,80,40,2,0,1);
        call("shootsMove");
        require(memory.readByte(address("player")+5)==9,"enemy projectile player damage");
        require(memory.readByte(address("nbs")+1)==0 && memory.readByte(address("nbx")+1)==1,"hit removes projectile and creates explosion");
        for(int scroll:new int[]{0,16,48,96}) {
            memory=new Memory(NgpLoader.load(args[0]).data);
            registers=new Registers(); registers.setSR(0x0800); cpu=new Cpu(memory,registers);
            call("loadGfx",0);call("loadCommon");
            memory.writeByte(address("player"),80+scroll);memory.writeByte(address("player")+1,128);
            memory.writeByte(address("scr1_x"),scroll);
            memory.writeByte(address("curEnmy"),0);
            call("addShoot",1,120,40,2,0,1);
            for(int frame=0;frame<8;frame++) {
                memory.writeByte(0x8035,frame);
                call("showSprites");
                int sprite=18;
                require(memory.readByte(0x8800+sprite*4+2)==((116-scroll)&255),"shot screen x scroll="+scroll+" frame="+frame+" actual="+memory.readByte(0x8800+sprite*4+2));
                require(memory.readByte(0x8800+sprite*4+3)==36+2*frame,"shot screen y scroll="+scroll+" frame="+frame);
                call("shootsMove");
            }
        }
        System.out.println("Pdroms3ShootTest: PASS ("+cases+" power/speed cases, firing/cooldown/damage, 32 scrolling shot-render checks)");
    }
}
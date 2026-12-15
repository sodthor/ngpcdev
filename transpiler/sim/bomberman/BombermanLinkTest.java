package sim.bomberman;

import sim.*;
import java.util.*;

/** Executes real ROM link code on two CPUs with a deterministic BIOS COM service. */
public final class BombermanLinkTest {
    private static final int RETURN = 0x1ffffc;
    private static final class Machine {
        final Registers reg = new Registers();
        final Memory mem;
        final Cpu cpu;
        final Map<String, Integer> symbols;
        final ArrayDeque<Integer> rx = new ArrayDeque<>(), tx = new ArrayDeque<>();
        Machine peer;
        boolean receiving, rts;
        int packets, bytes, steps;
        Machine(String romPath, String mapPath) throws Exception {
            symbols = BombermanDrive.loadMap(mapPath);
            var rom = NgpLoader.load(romPath);
            mem = new Memory(rom.data) {
                @Override public int readByte(int address) {
                    if (address >= 0xfffe00 && address < 0xfffe80) {
                        int vector = (address - 0xfffe00) / 4;
                        return ((0xff1000 + vector * 16) >>> ((address & 3) * 8)) & 255;
                    }
                    return super.readByte(address);
                }
            };
            mem.setIoDevice(new Memory.IoDevice() {
                public int read(int a) {
                    return switch (a) {
                        case 0x6d00 -> tx.size(); case 0x6d01 -> rx.size();
                        case 0x6f82, 0x6f85, 0x6f91, 0xbc, 0x50 -> 0;
                        case 0x6f87 -> 1; case 0x70de -> steps & 255;
                        default -> -1;
                    };
                }
                public void write(int a, int v) {}
            });
            cpu = new Cpu(mem, reg); cpu.setSwiHandler((n, r, m) -> true);
            NgpLoader.init(rom, mem, reg);
        }
        int address(String name) { return BombermanDrive.symbol(symbols, "_" + name); }
        void begin(String name, int... args) {
            if (reg.getXSP() != NgpLoader.STACK_INIT) throw new AssertionError("stack before " + name);
            for (int i = args.length - 1; i >= 0; i--) {
                reg.setXSP(reg.getXSP() - 2); mem.writeWord(reg.getXSP(), args[i]);
            }
            reg.setXSP(reg.getXSP() - 4); mem.writeDword(reg.getXSP(), RETURN);
            reg.setPC(address(name));
        }
        void step() {
            int pc = reg.getPC(); steps++;
            if (pc >= 0xff1000 && pc < 0xff1200) {
                if (reg.bank() != 3) throw new AssertionError("COM not bank 3");
                int vector = (pc - 0xff1000) / 16;
                switch (vector) {
                    case 0x10 -> { rx.clear(); tx.clear(); receiving = false; rts = false; }
                    case 0x11 -> {
                        packets++;
                        while (!tx.isEmpty()) {
                            int value = tx.remove();
                            if (peer.receiving && peer.rts && peer.rx.size() < 64) peer.rx.add(value);
                        }
                    }
                    case 0x12 -> receiving = true;
                    case 0x14 -> { if (rx.isEmpty()) throw new AssertionError("empty RX"); reg.setB(rx.remove()); }
                    case 0x15 -> rts = true;
                    case 0x18 -> reg.setWA(rx.size());
                    case 0x19 -> {
                        int pointer = reg.getXHL(), count = reg.getB();
                        if (count > 64 || pointer < 0x4000 || pointer >= 0x6c00)
                            throw new AssertionError(String.format("bad COM buffer %08x/%d", pointer, count));
                        for (int i = 0; i < count; i++) tx.add(mem.readByte(pointer + i));
                        bytes += count;
                    }
                    default -> throw new AssertionError("COM vector " + vector);
                }
                reg.setPC(mem.readDword(reg.getXSP())); reg.setXSP(reg.getXSP() + 4);
            } else {
                if (pc < 0x200000 || pc >= 0x400000) throw new AssertionError(String.format("PC %06x", pc));
                cpu.step();
            }
        }
        int call(String name, int... args) {
            begin(name, args);
            int limit = steps + 2_000_000;
            while (reg.getPC() != RETURN && steps < limit) step();
            if (reg.getPC() != RETURN) throw new AssertionError(name + " timed out");
            if (reg.getXSP() != NgpLoader.STACK_INIT - args.length * 2) throw new AssertionError(name + " stack");
            reg.setXSP(NgpLoader.STACK_INIT);
            return reg.getL();
        }
        void pointerCall(String name, int pointer) {
            reg.setXSP(reg.getXSP() - 4); mem.writeDword(reg.getXSP(), pointer);
            reg.setXSP(reg.getXSP() - 4); mem.writeDword(reg.getXSP(), RETURN);
            reg.setPC(address(name));
            int limit = steps + 2_000_000;
            while (reg.getPC() != RETURN && steps < limit) step();
            if (reg.getPC() != RETURN || reg.getXSP() != NgpLoader.STACK_INIT - 4)
                throw new AssertionError(name + " pointer call/stack");
            reg.setXSP(NgpLoader.STACK_INIT);
        }
    }
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("ROM map required");
        Machine a = new Machine(args[0], args[1]), b = new Machine(args[0], args[1]);
        a.peer = b; b.peer = a;
        a.call("SeedRandom", 123); b.call("SeedRandom", 456);
        a.call("ngpc_linkkit_init"); b.call("ngpc_linkkit_init");
        for (Machine m : List.of(a, b)) {
            int payload = m.address("myBuffer");
            for (int i = 0; i < 8; i++) m.mem.writeByte(payload + i, i + (m == a ? 10 : 30));
            m.pointerCall("ngpc_linkkit_stage", payload);
        }
        for (int frame = 0; frame < 100; frame++) {
            a.call("ngpc_linkkit_update"); b.call("ngpc_linkkit_update");
            if (a.call("ngpc_linkkit_fresh") != 0 && b.call("ngpc_linkkit_fresh") != 0) {
                for (Machine m : List.of(a, b)) {
                    int destination = m.address("theirBuffer");
                    m.pointerCall("ngpc_linkkit_peek", destination);
                    for (int k = 0; k < 8; k++) {
                        int expected = k + (m == a ? 30 : 10);
                        if (m.mem.readByte(destination + k) != expected)
                            throw new AssertionError("payload byte " + k + " lost: expected " + expected);
                    }
                    if (m.call("ngpc_linkkit_fresh") != 0) throw new AssertionError("peek did not clear fresh");
                }
                System.out.println("Low-level link: PASS at update " + frame); break;
            }
            if (frame == 99) throw new AssertionError("link failed: states " + a.call("ngpc_linkkit_state")
                + "/" + b.call("ngpc_linkkit_state") + " packets " + a.packets + "/" + b.packets);
        }
        a.begin("initLink"); b.begin("initLink");
        int vbA = a.address("VBCounter"), vbB = b.address("VBCounter");
        for (int i = 0; i < 5_000_000; i++) {
            if (i > 0 && (i % 4000) == 0) {
                a.mem.writeByte(vbA, (a.mem.readByte(vbA) + 1) & 0xff);
                b.mem.writeByte(vbB, (b.mem.readByte(vbB) + 1) & 0xff);
            }
            if (a.reg.getPC() != RETURN) a.step();
            if (b.reg.getPC() != RETURN) b.step();
            if (a.reg.getPC() == RETURN && b.reg.getPC() == RETURN) {
                if (a.reg.getL() != 1 || b.reg.getL() != 1) {
                    for (Machine m : List.of(a, b)) {
                        System.err.println("return=" + m.reg.getL());
                        for (String name : List.of("myBuffer", "theirBuffer")) {
                            int[] data = new int[8];
                            for (int k = 0; k < 8; k++) data[k] = m.mem.readByte(m.address(name) + k);
                            System.err.println(name + "=" + Arrays.toString(data));
                        }
                    }
                    throw new AssertionError("negotiation rejected");
                }
                if (a.mem.readByte(a.address("host0")) == b.mem.readByte(b.address("host0"))) throw new AssertionError("same host role");
                System.out.println("BombermanLinkTest: PASS (two real ROM initLink calls, opposite host roles)"); return;
            }
        }
        throw new AssertionError(String.format("negotiation stuck PCs %06x/%06x packets %d/%d", a.reg.getPC(), b.reg.getPC(), a.packets, b.packets));
    }
}
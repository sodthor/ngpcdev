package sim;

/** Focused regression checks for the calibrated CPU/memory timing model (ngpcraft C++ bus_sim). */
public final class TimingModelTest {
    private TimingModelTest() {}

    public static void main(String[] args) {
        require(NgpcTiming.CYCLES_PER_FRAME == 102_485, "frame length");
        require(Memory.regionOf(0x3FFF) == Memory.Region.UNMAPPED, "below RAM");
        require(Memory.regionOf(0x4000) == Memory.Region.RAM, "RAM start");
        require(Memory.regionOf(0x7FFF) == Memory.Region.RAM, "shared RAM end");
        require(Memory.regionOf(0x8000) == Memory.Region.K2GE, "K2GE start");
        require(Memory.regionOf(0x8FFF) == Memory.Region.K2GE, "K2GE end");
        require(Memory.regionOf(0x9000) == Memory.Region.VRAM, "VRAM start");
        require(Memory.regionOf(0xBFFF) == Memory.Region.VRAM, "VRAM end");
        require(Memory.regionOf(0x200000) == Memory.Region.CART_ROM, "cart start");
        require(Memory.regionOf(0xFF0000) == Memory.Region.BIOS, "BIOS start");

        // NOP in cartridge, empty queue: the opcode byte is fetched at 4 clocks, then 2 states.
        byte[] nopRom = {0x00};
        Cpu nop = cpuAt(nopRom, 0x200000);
        nop.step();
        require(nop.getCycles() == 8, "cart NOP timing: " + nop.getCycles());

        // Data bus: one aligned word is one bus cycle; an odd word needs two.
        Memory ram = new Memory(new byte[0]);
        ram.beginInstruction(0, 0x200000);
        ram.readWord(0x4000);
        require(ram.endInstruction() == 4, "aligned word read");
        ram.beginInstruction(0, 0x200000);
        ram.readWord(0x4001);
        require(ram.endInstruction() == 8, "odd word read");
        ram.beginInstruction(0, 0x200000);
        ram.readDword(0x4000);
        require(ram.endInstruction() == 8, "aligned long read");
        // A read and a write of the same word are two bus cycles (direction change).
        ram.beginInstruction(0, 0x200000);
        ram.readByte(0x4000);
        ram.writeByte(0x4001, 1);
        require(ram.endInstruction() == 8, "read then write in one word");

        // Display-memory write throttle is per access, and only during the active picture.
        ram.beginInstruction(0, 0x200000);
        ram.writeWord(0x9000, 0x1234);
        require(ram.endInstruction() == 4 + NgpcTiming.VRAM_WRITE_WAIT, "active-display word write");
        ram.beginInstruction(0, 0x200000);
        ram.writeDword(0x8400, 0x12345678);
        require(ram.endInstruction() == 8 + NgpcTiming.VRAM_WRITE_WAIT, "K2GE dword write");
        // K2GE control registers (below 0x8200) are not throttled.
        ram.beginInstruction(0, 0x200000);
        ram.writeByte(0x8000, 1);
        require(ram.endInstruction() == 4, "K2GE register write");
        // VRAM reads are throttled too.
        ram.beginInstruction(0, 0x200000);
        ram.readWord(0x9000);
        require(ram.endInstruction() == 4 + NgpcTiming.VRAM_READ_WAIT, "active-display VRAM read");
        // During VBlank the display bus is free.
        ram.beginInstruction(NgpcTiming.VISIBLE_CYCLES, 0x200000);
        ram.writeByte(0xBFFF, 0x55);
        require(ram.endInstruction() == 4, "VBlank write timing");

        // Cartridge data is an 8-bit bus: every byte of a word is its own bus cycle.
        byte[] cart = new byte[16];
        Memory rom = new Memory(cart);
        rom.beginInstruction(0, 0x4000);
        rom.readWord(0x200000);
        require(rom.endInstruction() == 8, "cartridge word read");
        System.out.println("TimingModelTest: PASS");
    }

    private static Cpu cpuAt(byte[] rom, int pc) {
        Memory memory = new Memory(rom);
        Registers registers = new Registers();
        registers.setPC(pc);
        registers.setXSP(0x6F00);
        return new Cpu(memory, registers);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

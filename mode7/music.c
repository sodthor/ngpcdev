#include "ngpc.h"
#include "PSGlib.h"

#define SAMPLE_FREQ (48000/8000) // 8khz 8bit Stereo PCM

volatile u8 pcmPlaying;

/*
 * PSG
 */

void SL_SoundCPUStop()
{
    SOUNDCPU_CTRL = 0xaaaa;
}

void SL_SoundCPUStart()
{
    SOUNDCPU_CTRL = 0x5555;
}

void SL_WaitZ80()
{
    while (Z80_COMM);
}

void __interrupt dma0Interrupt();

void SL_SoundInit()
{
    u16 i;
    u8 *ram = Z80_RAM;
    SL_SoundCPUStop();
    
    // Copy PSG lib driver to z80
    for (i = 0; i < PSGLIB_SIZE; i++)
        ram[i] = PSGLIB[i];

    // Config timer 2 for PCM playback
    TRUN &= (TIMER2_ON | TIMER3_ON) ^ 0xff;
    T23MOD = TIMER0_SRC_T1 | TIMER01_8BIT;
    TREG2 = SAMPLE_FREQ;
    TFFCR = 0; // no flip-flop
    TRDC = 0; // no double buffering
    pcmPlaying = 0;

    // Set DMA0 interrupt
    __asm("ldb rw3,4"); // VECT_INTLVSET
    __asm("ldb rb3,1"); // LOW priority
    __asm("ldb rc3,6"); // DMA0
    __asm("swi 1");

    __asm("di");
    DMA0_INT = dma0Interrupt;
    __asm("ei");

    Z80_COMM = 0xff;
    SL_SoundCPUStart();
    SL_WaitZ80();
}

typedef enum {
    PSGPlayNoRepeat = 1,
    PSGPlay,
    PSGStop
} PSG_COMMAND;

void SL_LoadData(const u8 *data, u16 len, u16 dest)
{
    u8 *ram = Z80_RAM;
    u16 i, delta = (dest == 0 ? PSGLIB_SIZE : dest);
    for (i = 0; i < len && i + delta < 4096; ++i)
        ram[i + delta] = data[i];
}

void SL_StopBGM(u8 sync)
{
    Z80_COMM = PSGStop ^ 0xff;
    SL_WaitZ80();
}

void SL_PlayBGM(u16 index, u8 noRepeat)
{
    *((u16*)0x7006) = (index < PSGLIB_SIZE || index > 4096) ? PSGLIB_SIZE : index;
    Z80_COMM = (noRepeat ? PSGPlayNoRepeat : PSGPlay) ^ 0xff;
    SL_WaitZ80();
}

/*
 * PCM
 */

u8* pcmData;
u16 pcmCount;

void SL_PlayPCM(u8* pcmPtr, u16 pcmLen)
{
    if (pcmPlaying) // one at a time
        return;

    pcmData = pcmPtr;
    pcmCount = pcmLen >> 1;
#ifdef NGPCRAFT
    __asm("ld xwa, (_pcmData)");
#else
    __asm("ldl xwa, (_pcmData)");
#endif
    __asm("ldc DMAS0,xwa");
#ifdef NGPCRAFT
    __asm("ld xwa, 162"); // DAC 0xa2
#else
    __asm("ldl xwa, 162"); // DAC 0xa2
#endif
    __asm("ldc DMAD0,xwa");
    __asm("ldb w, 9"); // Word I/O mode
    __asm("ldc DMAM0,w");
#ifdef NGPCRAFT
    __asm("ld wa,(_pcmCount)");
#else
    __asm("ldw wa,(_pcmCount)");
#endif
    __asm("ldc DMAC0,wa");
    DMA0V = DMAV_TIMER2;

    pcmPlaying = 1;

    SOUNDCPU_CTRL = 0x55aa; // enable dac

    // Start timer 2
    TRUN |= TIMER2_ON | PRESCALER_ON;
}

void __interrupt dma0Interrupt()
{
    // Stop timer 2
    TRUN &= TIMER2_ON ^ 0xff;
    pcmPlaying = 0;
    SOUNDCPU_CTRL = 0x5555; // enable z80
}

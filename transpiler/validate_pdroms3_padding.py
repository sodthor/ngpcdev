"""Isolated source-layout experiment; never rebuilds or edits production files.

Run from WSL: python3 /absolute/path/to/validate_pdroms3_padding.py
Optional --no-inline retains gameplay API symbols for the same four layouts.
"""
from pathlib import Path
from struct_padding_config import padded_size
import argparse
import hashlib
import json
import os
import shlex
import shutil
import subprocess
import tempfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--no-inline', action='store_true')
args = parser.parse_args()
backend = Path(__file__).resolve().parent
root = backend.parent
production = root / 'pdroms3'
protected_files = ['main.c', 'makefile', 'makefile.llvm', '.llvm-flags',
                   'PDROMS3.asm', 'PDROMS3.inc', 'PDROMS3.ngp', 'PDROMS3.map']
production_hashes = {name: hashlib.sha256((production / name).read_bytes()).hexdigest()
                     for name in protected_files}
output = Path(tempfile.mkdtemp(prefix='pdroms3-padding-'))
print(output, flush=True)
flags_text = (production / '.llvm-flags').read_text()
tokens = shlex.split(flags_text)
java_flags = [token for token in tokens if token.startswith('-Dngpc.')]
java_flags += ['-Dngpc.smallBlockCopies=true', '-Dngpc.trustBiosWrappers=' +
               next(token.split('=', 1)[1] for token in tokens if token.startswith('trust-bios='))]
cflags = tokens[1:next(i for i, token in enumerate(tokens) if token.startswith('trust-bios='))]
if args.no_inline:
    cflags.append('-fno-inline')
inputs = ['main.ll', 'hicolor.ll', 'mplayer.ll', 'flash.ll', 'music.ll', 'img.ll', 'library.ll', 'earth0.ll']

def run(name, command, cwd):
    log = output / (name + '.log')
    with log.open('w') as stream:
        result = subprocess.run(command, cwd=cwd, env=dict(os.environ, WINEDEBUG='-all'),
                                stdout=stream, stderr=subprocess.STDOUT, timeout=1200)
    print(name, result.returncode, log.read_text()[-650:], flush=True)
    if result.returncode:
        raise RuntimeError(f'{name}: see {log}')

run('compile-tests', ['javac', 'sim/tests/Pdroms3TestLayoutTest.java', 'sim/tests/Pdroms3CodegenBench.java',
    'sim/tests/Pdroms3LoadDiagnostic.java', 'sim/tests/Pdroms3EnemyCompactionTest.java',
    'sim/tests/Pdroms3ShootTest.java', 'sim/tests/Pdroms3BackwardScrollTest.java'], backend)
run('layout-controls', ['java', 'sim.tests.Pdroms3TestLayoutTest'], backend)
fixtures = {}
for variant, shoot, enemy in [('baseline', 6, 10), ('shoot8', 8, 10), ('enemy16', 6, 16), ('both', 8, 16)]:
    source = output / variant / 'src'
    source.mkdir(parents=True)
    fixture = source / 'pdroms3'
    shutil.copytree(production, fixture)
    (source / 'transpiler').symlink_to(backend, target_is_directory=True)
    (source / 'asm').symlink_to(root / 'asm', target_is_directory=True)
    (source.parent / 'as').symlink_to(root.parent / 'as', target_is_directory=True)
    original = (fixture / 'main.c').read_text()
    edited = original
    enabled = variant != 'baseline'
    max_size = 8 if variant == 'shoot8' else 16
    max_bytes = 7
    if variant == 'enemy16':
        # Selectively retain SHOOT for the independent ENEMY experiment.
        edited = edited.replace('#if NGPC_RECORD_PADDING(6) > 0', '#if 0')
    assert padded_size(10, enabled, max_size, max_bytes) == enemy
    # Compile-time size and existing field-offset assertions in the isolated TU.
    edited += f'\n_Static_assert(sizeof(SHOOT)=={shoot}, "SHOOT size");\n'
    edited += f'_Static_assert(sizeof(ENEMY)=={enemy}, "ENEMY size");\n'
    edited += '_Static_assert(__builtin_offsetof(ENEMY, idx)==6, "idx offset");\n'
    edited += '_Static_assert(__builtin_offsetof(ENEMY, wait)==9, "wait offset");\n'
    (fixture / 'main.c').write_text(edited)
    # Other translation units do not declare these private main.c structures.
    compile_inputs = inputs if args.no_inline else ['main.ll']
    for item in compile_inputs:
        run('clang-' + variant + '-' + item, [tokens[0], '--target=arm-none-eabi', '-S', *cflags,
            f'-DNGPC_STRUCT_PADDING={int(enabled)}', f'-DNGPC_STRUCT_PADDING_MAX_SIZE={max_size}',
            f'-DNGPC_STRUCT_PADDING_MAX_BYTES={max_bytes}',
            '-ffreestanding', '-Wall', '-Wno-main-return-type', '-emit-llvm', '-DCLANG',
            item.replace('.ll', '.c'), '-o', item], fixture)
    run('translate-' + variant, ['java', *java_flags, '-cp', str(backend), 'Ir2Tlcs900',
        *inputs, '--auto-register-allocation', '-o', 'PDROMS3.asm', '--data-output', 'PDROMS3.inc'], fixture)
    run('optimize-' + variant, ['java', *java_flags, '-cp', str(backend), 'AsmOptimizer',
        'PDROMS3.asm', '-v'], fixture)
    for attempt in range(12):
        name = f'assemble-{variant}-{attempt}'
        run(name, ['wine', './build.bat', 'PDROMS3'], fixture)
        result = subprocess.run(['java', '-cp', str(backend), 'Ir2Tlcs900',
            '--shorten-jumps-from-warnings', 'PDROMS3.asm', str(output / (name + '.log'))],
            cwd=fixture, capture_output=True, text=True, check=True)
        if int(result.stdout.strip()) == 0:
            break
    else:
        raise RuntimeError('jump shortening did not converge')
    # Test-only map entries carry explicit sizes; no ROM/code/data changes.
    with (fixture / 'PDROMS3.map').open('a') as stream:
        stream.write(f'\n_TEST_SHOOT_STRIDE Int {shoot:X}\n_TEST_ENEMY_STRIDE Int {enemy:X}\n')
    fixtures[variant] = fixture
    pair = [str(fixture / 'PDROMS3.ngp'), str(fixture / 'PDROMS3.map')]
    run('startup-' + variant, ['java', 'sim.tests.PdromsBuildTest', *pair], backend)
    run('backward-' + variant, ['java', 'sim.tests.Pdroms3BackwardScrollTest', *pair], backend)
    if args.no_inline:
        for test in ['Pdroms3EnemyColorTest', 'Pdroms3EnemyBorderTest', 'Pdroms3ShootTest',
                     'Pdroms3TrajectoryTest', 'Pdroms3SpriteEmissionTest']:
            run(test + '-' + variant, ['java', 'sim.tests.' + test, *pair], backend)

pair = lambda fixture: [str(fixture / 'PDROMS3.ngp'), str(fixture / 'PDROMS3.map')]
for variant in ['shoot8', 'enemy16', 'both']:
    pairs = pair(fixtures['baseline']) + pair(fixtures[variant])
    for name, test, flags in [
        ('renderer', 'Pdroms3CodegenBench', []),
        ('load', 'Pdroms3LoadDiagnostic', []),
        ('full-frame', 'Pdroms3LoadDiagnostic', ['-Dngpc.fullFrame=true']),
        ('compaction', 'Pdroms3EnemyCompactionTest', ['-Dngpc.compareStructLayouts=true'])]:
        run(name + '-' + variant, ['java', *flags, 'sim.tests.' + test, *pairs], backend)
assert (production / '.llvm-flags').read_text() == flags_text, 'production flags changed'
assert production_hashes == {name: hashlib.sha256((production / name).read_bytes()).hexdigest()
                            for name in protected_files}, 'production files changed'
(output / 'manifest.json').write_text(json.dumps({
    'production_flags': flags_text, 'production_hashes': production_hashes, 'no_inline': args.no_inline,
    'rom_bytes': {name: (fixture / 'PDROMS3.ngp').stat().st_size for name, fixture in fixtures.items()},
    'fixtures': {name: str(fixture) for name, fixture in fixtures.items()}}, indent=2))
(output / 'complete.txt').write_text('PASS four isolated layouts, semantic field/output equivalence, compaction oracles and caller state.\n')
print('PASS', output, flush=True)
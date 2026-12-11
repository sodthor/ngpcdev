"""Exercise all LLVM makefiles without rebuilding production ROMs."""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


BACKEND = Path(__file__).resolve().parent
PROJECTS = sorted(BACKEND.parent.rglob('makefile.llvm'))
README = (BACKEND / 'README.MD').read_text()
TABLE = dict(re.findall(r'^\| `ngpc\.(\w+)` \| `(true|false)` \|', README, re.M))
EXPERIMENTAL_PROPERTIES = {'guardedAddressReuse', 'registerGuardedAddressReuse',
                           'borrowGuardedAddressHomes'}
TUNING_PROPERTIES = {'timePasses', 'affineRangeVersioning', 'parallelOpt', 'debugResidency'}
DEFAULT_ON = {'useBank3': False, 'narrowRangeComparisons': False, 'loopAddressRecurrences': False,
              'oldIndexBackedges': False, 'liveDerivedPointers': False}


def java_sources():
    return [s for s in BACKEND.glob('*.java') if not s.name.endswith('Test.java')]


class BackendOptionsTest(unittest.TestCase):
    def make(self, project, *arguments):
        result = subprocess.run(['make', '--no-print-directory', '-n', '-C', str(project.parent),
                                 '-f', 'makefile.llvm', *arguments], capture_output=True,
                                text=True, timeout=120)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        return result.stdout

    def flags(self, output):
        return set(re.findall(r'-Dngpc\.(\w+)=(\w+)', output))

    def test_complete_property_coverage(self):
        properties = set()
        for source in java_sources():
            properties.update(re.findall(r'(?:System.getProperty|Boolean.getBoolean)\("ngpc\.(\w+)"',
                                         source.read_text()))
        self.assertEqual(properties, set(TABLE) | TUNING_PROPERTIES)
        self.assertTrue(EXPERIMENTAL_PROPERTIES <= set(TABLE))

    def test_readme_defaults_are_the_java_defaults(self):
        found = {}
        for source in java_sources():
            for prop, default in re.findall(r'System\.getProperty\("ngpc\.(\w+)",\s*"(true|false)"\)',
                                            source.read_text()):
                found.setdefault(prop, set()).add(default)
        for prop, default in TABLE.items():
            self.assertEqual(found.get(prop), {default}, prop)
        for prop in EXPERIMENTAL_PROPERTIES:
            self.assertEqual(TABLE[prop], 'false')
        self.assertEqual({p for p, d in TABLE.items() if d == 'false'} - EXPERIMENTAL_PROPERTIES,
                         set(DEFAULT_ON))

    def test_readme_matches_project_opt(self):
        for project, label in [('mode7', 'MODE7'), ('bomberman', 'Bomberman'),
                               ('SAMPLE_2', 'SAMPLE_2'), ('mix', 'MIX'),
                               ('pdroms3', 'PDROMS3'), ('pdroms4', 'PDROMS4'), ('xenon', 'XENON')]:
            text = (BACKEND.parent / project / 'makefile.llvm').read_text()
            opt = re.search(r'^OPT \?= (.+)$', text, re.M).group(1)
            self.assertIn(f'| {label} | clang-22 | {opt} |', README)

    def test_defaults_and_commands(self):
        self.assertEqual(len(PROJECTS), 7)
        for project in PROJECTS:
            with self.subTest(project=project.parent.name):
                text = project.read_text()
                self.assertIn('\nBACKEND_JAVA_FLAGS ?=\n', text)
                self.assertNotIn('ngpc_flag', text)
                self.assertNotIn('backend_options.mk', text)
                variables = [name for name in re.findall(r'^([A-Z0-9_]+) \?= (?:true|false)$', text, re.M)
                             if not name.startswith('STRUCT_PADDING')]
                self.assertEqual(variables, [])
                output = self.make(project)
                commands = [line for line in output.splitlines()
                            if ' -cp ../transpiler ' in line and (' Ir2Tlcs900 ' in line or ' AsmOptimizer ' in line)
                            and '--shorten-jumps' not in line]
                self.assertEqual({re.search(r' (Ir2Tlcs900|AsmOptimizer) ', line).group(1) for line in commands},
                                 {'Ir2Tlcs900', 'AsmOptimizer'})
                for line in commands:
                    self.assertEqual(self.flags(line), set())
                self.assertIn('$(LL): makefile.llvm .llvm-flags', text)
                self.assertEqual(self.flags(self.make(project, '.llvm-flags')), set())

    def test_backend_java_flags_reach_both_java_stages(self):
        wanted = {('useBank3', 'true'), ('wordBlockCopies', 'false')}
        argument = 'BACKEND_JAVA_FLAGS=-Dngpc.useBank3=true -Dngpc.wordBlockCopies=false'
        for project in PROJECTS:
            with self.subTest(project=project.parent.name):
                output = self.make(project, argument)
                commands = [line for line in output.splitlines()
                            if ' -cp ../transpiler ' in line and (' Ir2Tlcs900 ' in line or ' AsmOptimizer ' in line)
                            and '--shorten-jumps' not in line]
                self.assertEqual({re.search(r' (Ir2Tlcs900|AsmOptimizer) ', line).group(1) for line in commands},
                                 {'Ir2Tlcs900', 'AsmOptimizer'})
                for line in commands:
                    self.assertEqual(self.flags(line), wanted)
                self.assertEqual(self.flags(self.make(project, '.llvm-flags', argument)), wanted)

    def test_stamp_changes_only_when_options_change(self):
        with tempfile.TemporaryDirectory(prefix='backend-options-') as directory:
            root = Path(directory)
            for original in PROJECTS:
                project = root / original.parent.name
                project.mkdir()
                shutil.copyfile(original, project / 'makefile.llvm')
                def stamp(*options):
                    result = subprocess.run(['make', '--no-print-directory', '-C', str(project),
                                             '-f', 'makefile.llvm', '.llvm-flags', *options],
                                            capture_output=True, text=True, timeout=120)
                    self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                    path = project / '.llvm-flags'
                    return path.read_text(), path.stat().st_mtime_ns
                initial = stamp()
                self.assertNotIn('-Dngpc', initial[0])
                self.assertEqual(stamp(), initial)
                option = 'BACKEND_JAVA_FLAGS=-Dngpc.wordBlockCopies=false -Dngpc.useBank3=true'
                changed = stamp(option)
                self.assertNotEqual(initial[0], changed[0])
                self.assertIn('-Dngpc.wordBlockCopies=false', changed[0])
                self.assertIn('-Dngpc.useBank3=true', changed[0])
                self.assertEqual(stamp(option), changed)


if __name__ == '__main__':
    unittest.main()

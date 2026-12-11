import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;
import java.io.IOException;

/** Java-only isolated build drivers for the Make-exposed validation targets. */
public final class JavaRomValidation {
    private final Path backend, output, classes;
    private JavaRomValidation(Path backend, String name) throws IOException {
        this.backend = backend.toAbsolutePath().normalize();
        output = Files.createTempDirectory("ngpc-java-" + name + "-");
        classes = output.resolve("classes"); Files.createDirectories(classes);
        System.out.println("Validation artifacts: " + output);
    }
    static void copyTree(Path from, Path to) throws IOException {
        try (var paths = Files.walk(from)) {
            for (Path path : paths.toList()) {
                Path target = to.resolve(from.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(target);
                else Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
    private String run(String name, Path cwd, List<String> command) throws Exception {
        Path log = output.resolve(name + ".log");
        ProcessBuilder builder = new ProcessBuilder(command).directory(cwd.toFile())
            .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("WINEDEBUG", "-all");
        Process process = builder.start();
        if (!process.waitFor(1200, TimeUnit.SECONDS)) {
            process.destroyForcibly(); process.waitFor();
            throw new IOException(name + " timed out; see " + log);
        }
        String text = Files.readString(log);
        if (process.exitValue() != 0) throw new IOException(name + " failed; see " + log + "\n"
            + text.substring(Math.max(0, text.length() - 6000)));
        return text;
    }
    private List<String> java(String main, String... arguments) {
        var command = new ArrayList<>(List.of("java", "-Xmx2g", "-cp", classes.toString(), main));
        command.addAll(List.of(arguments)); return command;
    }
    private void compile() throws Exception {
        var command = new ArrayList<>(List.of("javac", "-d", classes.toString()));
        try (var files = Files.list(backend)) {
            files.filter(p -> p.toString().endsWith(".java")).sorted().forEach(p -> command.add(p.toString()));
        }
        try (var files = Files.walk(backend.resolve("sim"))) {
            files.filter(p -> p.toString().endsWith(".java")).sorted().forEach(p -> command.add(p.toString()));
        }
        run("compile-java", backend, command);
    }
    private void assemble(String variant, Path directory, String rom, boolean upper) throws Exception {
        var command = java("Tlcs900Assembler", "-i", backend.getParent().resolve("asm").toString(), "--update-asm");
        if (upper) command.add("-U");
        command.add(rom + ".asm");
        run(variant + "-assemble", directory, command);
    }
    private void test(String variant, Path directory, String rom, String main, String... extra) throws Exception {
        var command = java(main, directory.resolve(rom + ".ngp").toString(), directory.resolve(rom + ".map").toString());
        command.addAll(List.of(extra));
        System.out.println(variant + ": " + run(variant + "-" + main.substring(main.lastIndexOf('.') + 1), directory, command).strip());
    }
    private void paired(String project, String cc, String opt) throws Exception {
        compile();
        Path production = backend.getParent().resolve(project), fixture = output.resolve(project);
        copyTree(production, fixture);
        String rom = project.equals("mode7") ? "MODE7" : "MIX";
        List<String> inputs;
        if (project.equals("mode7")) inputs = List.of("main.ll", "music.ll", "library.ll");
        else {
            Matcher m = Pattern.compile("(?ms)^LL\\s*=\\s*(.*?)(?=\\n\\n)").matcher(Files.readString(fixture.resolve("makefile.llvm")));
            if (!m.find()) throw new IOException("Cannot find MIX LLVM inputs");
            inputs = List.of(m.group(1).replace("\\\n", " ").strip().split("\\s+"));
        }
        for (String ir : inputs) {
            var command = new ArrayList<>(List.of(cc, "--target=arm-none-eabi", "-S", opt));
            if (project.equals("mix")) command.addAll(List.of("-fno-inline", "-I.", "-Imusix", "-fno-builtin-strlen"));
            command.addAll(List.of("-emit-llvm", "-DCLANG", "-Wall", "-Wno-main-return-type",
                ir.substring(0, ir.length() - 3) + ".c", "-o", ir));
            run("clang-" + ir.replace('/', '_'), fixture, command);
        }
        String first = project.equals("mode7") ? "baseline" : "preopt";
        String second = project.equals("mode7") ? "specialized" : "optimized";
        if (project.equals("mode7")) {
            for (String variant : List.of(first, second)) {
                Path directory = fixture.resolve(variant); Files.createDirectories(directory);
                boolean versioned = variant.equals("specialized");
                var translate = new ArrayList<>(List.of("java", "-Xmx2g", "-cp", classes.toString()));
                if (!versioned) translate.add("-Dngpc.affineRangeVersioning=false");
                translate.add("Ir2Tlcs900");
                translate.addAll(inputs);
                translate.addAll(List.of("--auto-register-allocation",
                    "-o", rom + ".asm", "--data-output", rom + ".inc"));
                run("translate-" + variant, fixture, translate);
                run("optimize-" + variant, fixture, java("AsmOptimizer", rom + ".asm", "-v",
                    "--pre-opt-output", rom + ".preopt.asm"));
                Files.copy(fixture.resolve(rom + ".asm"), directory.resolve(rom + ".asm"), StandardCopyOption.REPLACE_EXISTING);
                Files.copy(fixture.resolve(rom + ".inc"), directory.resolve(rom + ".inc"), StandardCopyOption.REPLACE_EXISTING);
                assemble(variant, directory, rom, false);
                test(variant, directory, rom, "sim.mode7.Mode7GraphicsTest");
                test(variant, directory, rom, "sim.tests.IsrRegisterPreservationTest");
                test(variant, directory, rom, "sim.mode7.Mode7MotionBench", "--verify");
                test(variant, directory, rom, "sim.mode7.Mode7UpdateBench", "--calls", "10");
            }
            System.out.println(run("differential", fixture,
                java("sim.mode7.Mode7DifferentialTest", fixture.resolve(first).toString(), fixture.resolve(second).toString())).strip());
        } else {
            var translate = java("Ir2Tlcs900"); translate.addAll(inputs);
            translate.addAll(List.of("--auto-register-allocation", "-o", rom + ".asm", "--data-output", rom + ".inc"));
            run("translate", fixture, translate);
            run("optimize", fixture, java("AsmOptimizer", rom + ".asm", "-v", "--pre-opt-output", rom + ".preopt.asm"));
            for (String variant : List.of(first, second)) {
                Path directory = fixture.resolve(variant); Files.createDirectories(directory);
                String assembly = variant.equals("preopt") ? rom + ".preopt.asm" : rom + ".asm";
                Files.copy(fixture.resolve(assembly), directory.resolve(rom + ".asm"), StandardCopyOption.REPLACE_EXISTING);
                Files.copy(fixture.resolve(rom + ".inc"), directory.resolve(rom + ".inc"), StandardCopyOption.REPLACE_EXISTING);
                assemble(variant, directory, rom, true);
                test(variant, directory, rom, "sim.tests.GemsStringRenderTest", production.resolve("mixit.h").toString());
                test(variant, directory, rom, "sim.tests.VexedTest", production.resolve("vexed/levels.h").toString());
                test(variant, directory, rom, "sim.tests.GemsLevelUpTest");
            }
        }
        System.out.println(project + " isolated Java validation: PASS");
    }
    private void sprites(String opt, boolean bank3) throws Exception {
        compile();
        Path source = output.resolve("src"), fixture = source.resolve("pdroms3"), backendCopy = source.resolve("transpiler");
        Files.createDirectories(source); copyTree(backend.getParent().resolve("pdroms3"), fixture);
        // Copy backend/classes: isolated Make compilation never writes production classes.
        copyTree(backend, backendCopy); copyTree(classes, backendCopy);
        Files.createSymbolicLink(source.resolve("asm"), backend.getParent().resolve("asm"));
        Files.createSymbolicLink(output.resolve("as"), backend.getParent().getParent().resolve("as"));
        var validation = new ArrayList<>(List.of("make", "-f", "makefile.llvm", "-j1", "test",
            "OPT=" + opt, "EXTRA_CFLAGS=-fno-inline"));
        if (bank3) validation.add("BACKEND_JAVA_FLAGS=-Dngpc.useBank3=true");
        String text = run("validation", fixture, validation);
        text.lines().filter(line -> line.contains("PASS") && !line.contains("PASS 1") && !line.contains("PASS 2")).forEach(System.out::println);
        System.out.println("PDROMS3 isolated Java sprite validation: PASS");
    }
    private void six(String cc) throws Exception {
        compile();
        Path source = output.resolve("src"), backendCopy = source.resolve("transpiler");
        Files.createDirectories(source); copyTree(backend, backendCopy); copyTree(classes, backendCopy);
        Files.createSymbolicLink(source.resolve("asm"), backend.getParent().resolve("asm"));
        Files.createSymbolicLink(output.resolve("as"), backend.getParent().getParent().resolve("as"));
        StringBuilder results = new StringBuilder();
        Map<Path, byte[]> protectedFiles = new LinkedHashMap<>();
        for (String project : List.of("bomberman", "pdroms3", "mode7", "SAMPLE_2", "mix", "pdroms4")) {
            Path production = backend.getParent().resolve(project), fixture = source.resolve(project);
            String rom = switch (project) { case "bomberman" -> "BOMBERMAN"; case "pdroms3" -> "PDROMS3";
                case "mode7" -> "MODE7"; case "SAMPLE_2" -> "SAMPLE"; case "mix" -> "MIX"; default -> "PDROMS401"; };
            for (String file : List.of("makefile.llvm", ".llvm-flags", rom + ".ngp", rom + ".asm", rom + ".map", rom + ".inc")) {
                Path path = production.resolve(file);
                if (Files.exists(path)) protectedFiles.put(path, Files.readAllBytes(path));
            }
            copyTree(production, fixture);
            // Remove generated outputs only inside this newly created scratch copy.
            try (var paths = Files.walk(fixture)) {
                for (Path path : paths.filter(Files::isRegularFile).toList()) {
                    String name = path.getFileName().toString();
                    if (name.endsWith(".ll") || name.equals(rom + ".asm") || name.equals(rom + ".inc")
                            || name.equals(rom + ".ngp") || name.equals(rom + ".map")) Files.delete(path);
                }
            }
            var make = new ArrayList<>(List.of("make", "-f", "makefile.llvm", "-j1", "all", "CC=" + cc));
            String stamp = Files.exists(production.resolve(".llvm-flags")) ? Files.readString(production.resolve(".llvm-flags")) : "";
            List<String> backendFlags = new ArrayList<>();
            Matcher backendFlag = Pattern.compile("-Dngpc\\.\\w+=\\S+").matcher(stamp);
            while (backendFlag.find()) backendFlags.add(backendFlag.group());
            if (!backendFlags.isEmpty()) make.add("BACKEND_JAVA_FLAGS=" + String.join(" ", backendFlags));
            Matcher opt = Pattern.compile("(?:^|\\s)(-O\\w+)").matcher(stamp);
            if (opt.find()) {
                String flags = opt.group(1);
                Matcher inline = Pattern.compile("-DSET_SPRITE_INLINE_?(?=\\s|$)").matcher(stamp);
                if (inline.find()) flags += " " + inline.group();
                make.add("OPT=" + flags);
            }
            run(project + "-build", fixture, make);
            boolean same = Files.exists(production.resolve(rom + ".ngp"))
                && Arrays.equals(Files.readAllBytes(production.resolve(rom + ".ngp")), Files.readAllBytes(fixture.resolve(rom + ".ngp")));
            switch (project) {
                case "bomberman" -> {
                    var command = java("sim.bomberman.BombermanDrive", fixture.resolve(rom + ".ngp").toString(), "30000000", fixture.resolve(rom + ".map").toString());
                    run(project + "-drive", fixture, command);
                }
                case "mode7" -> {
                    test(project, fixture, rom, "sim.mode7.Mode7GraphicsTest");
                    test(project, fixture, rom, "sim.tests.IsrRegisterPreservationTest");
                    test(project, fixture, rom, "sim.mode7.Mode7MotionBench", "--verify");
                }
                case "SAMPLE_2" -> {
                    test(project, fixture, rom, "sim.sample2.Sample2MovementTest");
                    test(project, fixture, rom, "sim.sample2.Sample2SpriteAnimationTest");
                }
                case "pdroms3", "pdroms4" -> test(project, fixture, rom, "sim.tests.PdromsBuildTest");
                default -> { /* MIX direct-call behavior is covered by paired("mix"). */ }
            }
            String result = project + ": PASS; ROM byte-identical to production=" + same;
            System.out.println(result); results.append(result).append('\n');
            Files.writeString(output.resolve("results.txt"), results);
        }
        for (var entry : protectedFiles.entrySet()) if (!Arrays.equals(entry.getValue(), Files.readAllBytes(entry.getKey())))
            throw new IOException("Production file changed: " + entry.getKey());
        results.append("Production artifacts/options unchanged: true\n");
        Files.writeString(output.resolve("results.txt"), results);
        System.out.println("Six-ROM Java validation: PASS; production unchanged");
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException("mode7|mix|sprites|six [--backend path] [--cc compiler] [--opt level] [--use-bank3]");
        String mode = args[0], cc = "clang-22", opt = mode.equals("sprites") ? "-O3" : "-O1";
        Path backend = Path.of(JavaRomValidation.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        boolean bank3 = false;
        for (int i = 1; i < args.length; i++) {
            String option = args[i];
            if (option.equals("--use-bank3")) { bank3 = true; continue; }
            String value; int equals = option.indexOf('=');
            if (equals >= 0) { value = option.substring(equals + 1); option = option.substring(0, equals); }
            else { if (++i == args.length) throw new IllegalArgumentException("Missing option value"); value = args[i]; }
            switch (option) {
                case "--backend" -> backend = Path.of(value);
                case "--cc" -> cc = value;
                case "--opt" -> opt = value;
                default -> throw new IllegalArgumentException("Unknown option: " + option);
            }
        }
        if (!List.of("mode7", "mix", "sprites", "six").contains(mode)) throw new IllegalArgumentException("Unknown validation: " + mode);
        var validation = new JavaRomValidation(backend, mode);
        if (mode.equals("six")) validation.six(cc);
        else if (mode.equals("sprites")) validation.sprites(opt, bank3);
        else validation.paired(mode, cc, opt);
    }
}
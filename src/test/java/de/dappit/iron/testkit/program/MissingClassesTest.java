// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.program;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import de.dappit.iron.testkit.program.MissingClasses.Leave;
import de.dappit.iron.testkit.program.MissingClasses.Missing;
import de.dappit.iron.testkit.program.MissingClasses.Report;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.ConstantPoolBuilder;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link MissingClasses} on small packed programs compiled here: our code, a library it calls, and a second library the first one only
 * needs for one of its methods, as Nimbus needs Bouncy Castle and tink.
 */
class MissingClassesTest {

    private static final Map<String, String> SOURCES = Map.of(
            "extra.Optional", "package extra; public class Optional { public static int read() { return 1; } }",
            "lib.Key", "package lib; public class Key { public static int parse() { return inner(); } private static int inner() { return extra.Optional.read(); } public static int build() { return 2; } }",
            "lib.Child", "package lib; public class Child extends Key { }",
            "de.dappit.Shortcut", "package de.dappit; public class Shortcut { int key() { return lib.Key.parse(); } }",
            "de.dappit.Inherited", "package de.dappit; public class Inherited { int key() { return lib.Child.parse(); } }",
            "de.dappit.ByHand", "package de.dappit; public class ByHand { int key() { return lib.Key.build() + java.util.List.of(1).size(); } }",
            "de.dappit.Library", "package de.dappit; public class Library { int key() { return lib.Key.parse(); } }",
            "de.dappit.Made", "package de.dappit; public class Made { Object key() { return new extra.Optional(); } }");

    /** The bodies of {@code lib.Library.go()} that die with NoClassDefFoundError without one class of the package {@code gone}: what reaches it, and the code. */
    private static final Map<String, String> STOPS = new TreeMap<>(Map.ofEntries(
            Map.entry("a lambda's body", "java.util.function.Supplier<String> s = () -> gone.Thing.hi(); s.get();"),
            Map.entry("a method reference", "java.util.function.Supplier<String> s = gone.Thing::hi; s.get();"),
            Map.entry("a reference to a constructor", "java.util.function.Supplier<Object> s = gone.Thing::new; s.get();"),
            Map.entry("the type a lambda takes", "java.util.function.Function<gone.Thing, String> f = thing -> \"x\"; f.apply(null);"),
            Map.entry("the type a lambda holds", "gone.Thing held = null; java.util.function.Supplier<String> s = () -> held == null ? \"x\" : \"y\"; s.get();"),
            Map.entry("the interface a lambda implements", "gone.Work work = () -> { };"),
            Map.entry("the types a method handle is called with", """
                    gone.Thing none = null;
                    var take = java.lang.invoke.MethodHandles.lookup().findStatic(Library.class, "take", java.lang.invoke.MethodType.methodType(void.class, Object.class));
                    take.invoke(none);"""),
            Map.entry("a record component, by the record's own text", "new RecordOfThing(null).toString();"),
            Map.entry("an interface a library class implements", "new WithFace();"),
            Map.entry("an interface above a library class's superclass", "new BelowWithFace();"),
            Map.entry("a superclass, by a static call alone", "BelowThing.below();"),
            Map.entry("a default method a library class inherits", "new Inherits().hi();"),
            Map.entry("a static initialiser, by a static call alone", "Starts.hi();"),
            Map.entry("the static initialiser of a superclass", "new BelowStarts();"),
            Map.entry("a class constant", "Object type = gone.Thing.class;"),
            Map.entry("the class constant of an array", "Object type = gone.Thing[][].class;"),
            Map.entry("a cast", "Object text = \"x\"; Object cast = (gone.Thing) text;"),
            Map.entry("a question for the type", "Object text = \"x\"; boolean is = text instanceof gone.Thing;"),
            Map.entry("a switch over types", "Object text = \"x\"; String s = switch (text) { case gone.Thing thing -> \"y\"; default -> \"x\"; };"),
            Map.entry("an array", "Object array = new gone.Thing[1];"),
            Map.entry("an array of arrays", "Object array = new gone.Thing[1][1];"),
            Map.entry("a caught exception", "try { Integer.parseInt(\"x\"); } catch (gone.Problem problem) { take(problem); } catch (NumberFormatException expected) { take(expected); }")));

    /** The bodies that run to their end without the package {@code gone}: not one of them may be named. */
    private static final Map<String, String> RUNS = new TreeMap<>(Map.of(
            "an annotation", "new Marked();",
            "the type of a parameter", "takeThing(null);",
            "the type of a field", "new HoldsThing();",
            "a record component, without the record's own text", "new RecordOfThing(null).thing();",
            "a default method that a nearer interface replaces", "new Nearer().hi();",
            "a default method that the class above replaces", "new BelowOwn().hi();"));

    private static final String LIBRARY = """
            package lib;
            interface Hi { default String hi() { return gone.Thing.hi(); } }
            interface NearHi extends Hi { default String hi() { return "near"; } }
            class Inherits implements Hi { }
            class Nearer implements Hi, NearHi { }
            class Own implements Hi { public String hi() { return "own"; } }
            class BelowOwn extends Own implements Hi { }
            class WithFace implements gone.Face { }
            class BelowWithFace extends WithFace { }
            class BelowThing extends gone.Thing { static String below() { return "below"; } }
            class Starts { static final String HI = gone.Thing.hi(); static String hi() { return "started"; } }
            class BelowStarts extends Starts { }
            @gone.Mark class Marked { }
            class HoldsThing { gone.Thing thing; }
            record RecordOfThing(gone.Thing thing) { }
            public class Library {
                static void take(Object any) { }
                static void takeThing(gone.Thing thing) { }
                public static void go() throws Throwable {
                    %s
                }
            }
            """;

    private static final Map<String, String> GONE = Map.of(
            "gone.Thing", "package gone; public class Thing { public static String hi() { return \"hi\"; } }",
            "gone.Face", "package gone; public interface Face { }",
            "gone.Work", "package gone; public interface Work { void work(); }",
            "gone.Problem", "package gone; public class Problem extends RuntimeException { }",
            "gone.Mark", "package gone; @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface Mark { }",
            "com.example.shop.Shop", "package com.example.shop; public class Shop { public static void open() throws Throwable { lib.Library.go(); } }");

    private static final Map<String, byte[]> CLASSES = new TreeMap<>();

    @TempDir
    private static Path jars;

    @BeforeAll
    static void compile(@TempDir Path dir) throws IOException {
        CLASSES.putAll(compiled(dir, SOURCES));
    }

    /** Every class the sources make, by its name. */
    private static Map<String, byte[]> compiled(Path dir, Map<String, String> sources) throws IOException {
        Path out = dir.resolve("out");
        List<String> files = new ArrayList<>(List.of("-nowarn", "-d", out.toString()));
        for (Map.Entry<String, String> source : sources.entrySet()) {
            Path file = dir.resolve(source.getKey().replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            files.add(Files.writeString(file, source.getValue()).toString());
        }
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, files.toArray(String[]::new))).isZero();
        Map<String, byte[]> classes = new TreeMap<>();
        try (Stream<Path> made = Files.walk(out)) {
            for (Path file : made.filter(Files::isRegularFile).toList()) {
                classes.put(out.relativize(file).toString().replace('/', '.').replaceFirst("\\.class$", ""), Files.readAllBytes(file));
            }
        }
        return classes;
    }

    @TestFactory
    Stream<DynamicTest> whatStopsTheRunningProgramIsNamed_andNothingWhenItIsThere(@TempDir Path dir) {
        return STOPS.entrySet().stream().map(one -> DynamicTest.dynamicTest(one.getKey(), () -> {
            Map<String, byte[]> whole = shop(dir.resolve(one.getKey().replaceAll("\\W", "-")), one.getValue());
            Map<String, byte[]> packed = without(whole);

            assertThatThrownBy(() -> open(packed)).as("the program itself").isInstanceOf(NoClassDefFoundError.class).hasMessageContaining("gone/");
            assertThat(check(packed(packed), "com.example.shop", List.of()).unexplained()).as("the check").isNotEmpty()
                    .allSatisfy(missing -> {
                        assertThat(missing.name()).startsWith("gone.");
                        assertThat(missing.way()).startsWith("com.example.shop.Shop.open", "lib.Library.go");
                        assertThat(missing.way().getLast()).startsWith(missing.asker());
                    });
            assertThat(check(packed(whole), "com.example.shop", List.of()).reached()).as("with the class in the jar").isZero();
        }));
    }

    @TestFactory
    Stream<DynamicTest> whatTheProgramRunsWithoutIsNotNamed(@TempDir Path dir) {
        return RUNS.entrySet().stream().map(one -> DynamicTest.dynamicTest(one.getKey(), () -> {
            Map<String, byte[]> packed = without(shop(dir.resolve(one.getKey().replaceAll("\\W", "-")), one.getValue()));

            assertThatCode(() -> open(packed)).as("the program itself").doesNotThrowAnyException();
            assertThat(check(packed(packed), "com.example.shop", List.of()).reached()).as("the check").isZero();
        }));
    }

    @Test
    void theProgramsOwnClassIsReadForWhatItImplementsToo(@TempDir Path dir) throws IOException {
        Map<String, byte[]> classes = compiled(dir, Map.of("gone.Face", GONE.get("gone.Face"), "com.example.shop.Till", "package com.example.shop; public class Till implements gone.Face { }"));
        classes.remove("gone.Face");

        assertThat(check(packed(classes), "com.example.shop", List.of()).unexplained())
                .containsExactly(new Missing("gone.Face", "com.example.shop.Till", List.of("com.example.shop.Till")));
    }

    @Test
    void ofAMultiReleaseJarTheVersionThisJdkWouldLoadIsRead() throws IOException {
        byte[] plain = raw("lib/Found", "java/lang/Object", List.of(), null);
        byte[] needs = raw("lib/Found", "gone/Base", List.of(), null);
        String release = "Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n";

        assertThat(foundIn(Map.of("META-INF/MANIFEST.MF", release.getBytes(StandardCharsets.UTF_8), "lib/Found.class", plain, "META-INF/versions/21/lib/Found.class", needs)))
                .as("the version for 21").containsExactly("gone.Base");
        assertThat(foundIn(Map.of("META-INF/MANIFEST.MF", release.getBytes(StandardCharsets.UTF_8), "lib/Found.class", needs, "META-INF/versions/9/lib/Found.class", needs,
                "META-INF/versions/21/lib/Found.class", plain))).as("the highest this JDK takes").isEmpty();
        assertThat(foundIn(Map.of("META-INF/MANIFEST.MF", release.getBytes(StandardCharsets.UTF_8), "lib/Found.class", plain, "META-INF/versions/999/lib/Found.class", needs)))
                .as("a version for a later JDK").isEmpty();
        assertThat(foundIn(Map.of("lib/Found.class", plain, "META-INF/versions/21/lib/Found.class", needs))).as("a jar that does not call itself multi-release").isEmpty();
    }

    @Test
    void aJarIsReadByItsCentralDirectoryAsTheJvmReadsIt() throws IOException {
        ByteArrayOutputStream two = new ByteArrayOutputStream();
        two.write(zip(Map.of("lib/Found.class", raw("lib/Found", "java/lang/Object", List.of(), null))));
        two.write(zip(Map.of("lib/Other.class", raw("lib/Other", "java/lang/Object", List.of(), null))));

        assertThat(check(calling(two.toByteArray()), "own", List.of()).unexplained()).as("the class stands before the directory and not in it")
                .extracting(Missing::name).containsExactly("lib.Found");
        assertThatThrownBy(() -> check(calling("no jar".getBytes(StandardCharsets.UTF_8)), "own", List.of())).isInstanceOf(IOException.class)
                .hasMessageContaining("!/BOOT-INF/lib/library.jar cannot be read as a jar");
    }

    @Test
    void sharedParentsAreVisitedOnceAndACircleEnds() {
        Map<String, byte[]> ladder = new TreeMap<>(Map.of("lib/Found.class", raw("lib/Found", "java/lang/Object", List.of("lib/P0", "lib/Q0"), null)));
        for (int i = 0; i < 40; i++) {
            List<String> above = i == 39 ? List.of() : List.of("lib/P" + (i + 1), "lib/Q" + (i + 1));
            ladder.put("lib/P" + i + ".class", raw("lib/P" + i, "java/lang/Object", above, null));
            ladder.put("lib/Q" + i + ".class", raw("lib/Q" + i, "java/lang/Object", above, null));
        }
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThat(foundIn(ladder)).as("forty levels of two").isEmpty());
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThat(foundIn(Map.of("lib/Found.class", raw("lib/Found", "lib/Found", List.of(), null))))
                .as("a class above itself").isEmpty());
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThat(foundIn(Map.of("lib/Found.class", raw("lib/Found", "java/lang/Object", List.of("lib/A"), null),
                "lib/A.class", raw("lib/A", "java/lang/Object", List.of("lib/B"), null), "lib/B.class", raw("lib/B", "java/lang/Object", List.of("lib/A"), null))))
                .as("two interfaces above each other").isEmpty());
    }

    @Test
    void anEntryOrAProgramThatUnpacksToMoreThanItsLimitIsRefusedByName() throws IOException {
        byte[] zeros = zip(Map.of("lib/Found.class", new byte[(16 << 20) + 1]));
        assertThatThrownBy(() -> check(calling(zeros), "own", List.of())).isInstanceOf(IOException.class)
                .hasMessageContaining("!/BOOT-INF/lib/library.jar!/lib/Found.class unpacks to more than 16777216 bytes");

        Path small = calling(zip(Map.of("lib/Found.class", raw("lib/Found", "java/lang/Object", List.of(), null))));
        assertThatThrownBy(() -> MissingClasses.check(small, "own", List.of(), new MissingClasses.Limits(1000, 20, 10000))).isInstanceOf(IOException.class)
                .hasMessageContaining("!/BOOT-INF/lib/library.jar unpacks to more than 20 bytes");
        assertThatThrownBy(() -> MissingClasses.check(small, "own", List.of(), new MissingClasses.Limits(1000, 1000, 100))).isInstanceOf(IOException.class)
                .hasMessageContaining("the classes of the program unpack to more than 100 bytes");
        assertThat(MissingClasses.check(small, "own", List.of(), new MissingClasses.Limits(1000, 1000, 1000)).reached()).isZero();
    }

    @Test
    void aNameFromAJarWritesNoLineOfItsOwnIntoTheLog() throws IOException {
        String name = "gone\n::error::forged\r\u001b[32m\u0085\u2028\u2029\u202eend";
        String jar = calling(zip(Map.of("lib/Found.class", raw("lib/Found", name, List.of(), null)))).toString();

        assertThat(ran(List.of(jar, "own"))).startsWith("1 MISSING gone\\u{a}::error::forged\\u{d}\\u{1b}[32m\\u{85}\\u{2028}\\u{2029}\\u{202e}end\n    own.Caller.go\n    -> lib.Found\n" + jar);
    }

    /** What the check names in a program whose one class calls {@code lib.Found.go()} of a library with these entries. */
    private static List<String> foundIn(Map<String, byte[]> library) throws IOException {
        return check(calling(zip(library)), "own", List.of()).unexplained().stream().map(Missing::name).toList();
    }

    private static Path calling(byte[] library) throws IOException {
        return written(zip(Map.of("BOOT-INF/classes/own/Caller.class", raw("own/Caller", "java/lang/Object", List.of(), "lib/Found"), "BOOT-INF/lib/library.jar", library)));
    }

    /** A class no compiler would write: any name, any parent, and a method {@code go()} that calls the one of {@code calls}. */
    private static byte[] raw(String name, String parent, List<String> interfaces, String calls) {
        ConstantPoolBuilder pool = ConstantPoolBuilder.of();
        MethodTypeDesc nothing = MethodTypeDesc.ofDescriptor("()V");
        return ClassFile.of().build(pool.classEntry(pool.utf8Entry(name)), pool, built -> {
            built.withFlags(ClassFile.ACC_PUBLIC).withSuperclass(pool.classEntry(pool.utf8Entry(parent)))
                    .withInterfaces(interfaces.stream().map(one -> pool.classEntry(pool.utf8Entry(one))).toList());
            if (calls != null) {
                built.withMethodBody("go", nothing, ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                        code -> code.invokestatic(pool.methodRefEntry(pool.classEntry(pool.utf8Entry(calls)), pool.nameAndTypeEntry("go", nothing))).return_());
            }
        });
    }

    @Test
    void theCommandLineNamesTheProgramAndItsPackage_orGetsOneLineThatSaysHow(@TempDir Path dir) throws IOException {
        String jar = program(List.of("de.dappit.Shortcut"), jar("lib.Key")).toString();
        String own = Files.writeString(dir.resolve("own.txt"), "extra.Optional <- lib.Key : it asks first whether it is there\n").toString();

        for (List<String> wrong : List.of(List.<String>of(), List.of(jar), List.of(jar, own), List.of(jar, "de/dappit"), List.of(jar, ""))) {
            assertThat(ran(wrong)).as(wrong.toString()).isEqualTo("2 " + MissingClasses.USAGE + "\n");
        }
        assertThat(ran(List.of(jar, "de.dappit"))).startsWith("1 MISSING extra.Optional\n    de.dappit.Shortcut.key\n    -> lib.Key.parse\n")
                .endsWith(jar + ": 1 classes of de.dappit, 2 in all, 1 missing classes reached, 1 without a reason\n");
        assertThat(ran(List.of(jar, "de.dappit", own))).isEqualTo("0 " + jar + ": 1 classes of de.dappit, 2 in all, 1 missing classes reached, 0 without a reason\n");
        for (String other : List.of("com.example.shop", "de.dapp")) {
            assertThatThrownBy(() -> ran(List.of(jar, other))).isInstanceOf(IllegalStateException.class).hasMessageContaining("no class of the package " + other + ":");
        }
    }

    private static String ran(List<String> args) throws IOException {
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        PrintStream to = new PrintStream(said, true, StandardCharsets.UTF_8);
        int code = MissingClasses.run(args, to, to);
        return code + " " + said.toString(StandardCharsets.UTF_8);
    }

    /** A stranger's program: its class calls the library, the library's one method holds {@code body}. */
    private static Map<String, byte[]> shop(Path dir, String body) throws IOException {
        Map<String, String> sources = new TreeMap<>(GONE);
        sources.put("lib.Library", LIBRARY.formatted(body));
        return compiled(dir, sources);
    }

    private static Map<String, byte[]> without(Map<String, byte[]> classes) {
        Map<String, byte[]> rest = new TreeMap<>(classes);
        rest.keySet().removeIf(name -> name.startsWith("gone."));
        return rest;
    }

    private static Report check(Path program, String ownPackage, List<Leave> leaves) throws IOException {
        return MissingClasses.check(program, ownPackage, leaves, MissingClasses.Limits.ofThisJvm());
    }

    private static Path packed(Map<String, byte[]> classes) throws IOException {
        Map<String, byte[]> entries = new TreeMap<>();
        classes.forEach((name, bytes) -> entries.put("BOOT-INF/classes/" + name.replace('.', '/') + ".class", bytes));
        return written(zip(entries));
    }

    /** Runs the program with nothing but its own classes and the JDK's. */
    private static void open(Map<String, byte[]> classes) throws Throwable {
        ClassLoader program = new ClassLoader(ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] bytes = classes.get(name);
                if (bytes == null) {
                    throw new ClassNotFoundException(name);
                }
                return defineClass(name, bytes, 0, bytes.length);
            }
        };
        try {
            program.loadClass("com.example.shop.Shop").getMethod("open").invoke(null);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    void aClassOnlyALibrarysShortcutNeedsIsNamed_withTheWayFromOurCodeToIt() throws IOException {
        Report report = check(program(List.of("de.dappit.Shortcut"), jar("lib.Key")), "de.dappit", List.of());

        assertThat(report.unexplained()).containsExactly(new Missing("extra.Optional", "lib.Key", List.of("de.dappit.Shortcut.key", "lib.Key.parse", "lib.Key.inner")));
        assertThat(check(program(List.of("de.dappit.Inherited"), jar("lib.Key", "lib.Child")), "de.dappit", List.of()).unexplained())
                .as("through a method the library's class inherits").extracting(Missing::name).containsExactly("extra.Optional");
        assertThat(check(program(List.of("de.dappit.Made")), "de.dappit", List.of()).unexplained())
                .as("made by our own code").extracting(Missing::asker).containsOnly("de.dappit.Made");
    }

    @Test
    void theSameLibraryIsFineWhenWeTakeItsOtherMethod_andWhenTheSecondLibraryIsThere() throws IOException {
        assertThat(check(program(List.of("de.dappit.ByHand"), jar("lib.Key")), "de.dappit", List.of()).reached()).isZero();
        assertThat(check(program(List.of("de.dappit.Shortcut"), jar("lib.Key"), jar("extra.Optional")), "de.dappit", List.of()).reached()).isZero();
    }

    @Test
    void theOpenLibrariesAreOurCodeToo_besideIronFlowsAndAlone() throws IOException {
        assertThat(check(program(List.of("de.dappit.ByHand"), jar("de.dappit.Library"), jar("lib.Key")), "de.dappit", List.of()).unexplained())
                .as("reached only from an open library in a jar").extracting(Missing::way)
                .containsExactly(List.of("de.dappit.Library.key", "lib.Key.parse", "lib.Key.inner"));
        assertThat(check(program(List.of("de.dappit.Shortcut"), jar("de.dappit.Library"), jar("lib.Key"), jar("extra.Optional")), "de.dappit", List.of()).unexplained()).isEmpty();
        assertThat(check(program(List.of("de.dappit.Library"), jar("lib.Key")), "de.dappit", List.of()).unexplained()).hasSize(1);
    }

    @Test
    void aJarInsideAPackedJarIsOnNoClassPath() throws IOException {
        byte[] nested = zip(Map.of("META-INF/bundled-dependencies/extra.jar", jar("extra.Optional")));
        assertThat(check(program(List.of("de.dappit.Shortcut"), jar("lib.Key"), nested), "de.dappit", List.of()).unexplained()).hasSize(1);
    }

    @Test
    void aLeaveCoversOneAskerOnly_andNeedsItsReason() throws IOException {
        Path program = program(List.of("de.dappit.Shortcut"), jar("lib.Key"));
        Report granted = check(program, "de.dappit", Leave.read(List.of("# why", "", "extra.Optional <- lib.Key : it asks first whether it is there")));
        assertThat(granted.unexplained()).isEmpty();
        assertThat(granted.reached()).isEqualTo(1);

        assertThat(check(program(List.of("de.dappit.Shortcut"), jar("lib.Key")), "de.dappit", Leave.read(List.of("extra.Optional <- lib.Other : of another class"))).unexplained()).hasSize(1);
        List<Leave> unlessByHand = Leave.read(List.of("extra.Optional <- lib.Key not beside de.dappit.Other, de.dappit.ByHand : only ByHand needs it"));
        assertThat(check(program(List.of("de.dappit.Shortcut"), jar("lib.Key")), "de.dappit", unlessByHand).unexplained()).isEmpty();
        assertThat(check(program(List.of("de.dappit.Shortcut", "de.dappit.ByHand"), jar("lib.Key")), "de.dappit", unlessByHand).unexplained())
                .as("the program holds the class that needs it").hasSize(1);
        assertThatThrownBy(() -> Leave.read(List.of("extra.Optional <- lib.Key"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Leave.read(List.of("extra.Optional <- lib.Key : "))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aProgramWithoutOurCodeIsNoGreen() {
        assertThatThrownBy(() -> check(program(List.of(), jar("lib.Key")), "de.dappit", List.of())).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("de.dappit");
    }

    @Test
    void everyLeaveWeShipHasItsReason() throws IOException {
        assertThat(MissingClasses.leaves(List.of())).isNotEmpty().doesNotHaveDuplicates()
                .allSatisfy(one -> assertThat(one.reason().length()).as(one.toString()).isGreaterThan(20));
    }

    @Test
    void aProgramsOwnListStandsBesideOurs_andOneThatIsNotThereIsNoEmptyList(@TempDir Path dir) throws IOException {
        Path own = Files.writeString(dir.resolve("own.txt"), "# why\nextra.Optional <- lib.Key : it asks first whether it is there\n");
        List<Leave> shipped = MissingClasses.leaves(List.of());

        List<Leave> both = MissingClasses.leaves(List.of(own.toString()));

        assertThat(both).hasSize(shipped.size() + 1).containsAll(shipped);
        assertThat(check(program(List.of("de.dappit.Shortcut"), jar("lib.Key")), "de.dappit", shipped).unexplained()).hasSize(1);
        assertThat(check(program(List.of("de.dappit.Shortcut"), jar("lib.Key")), "de.dappit", both).unexplained()).isEmpty();
        assertThatThrownBy(() -> MissingClasses.leaves(List.of(dir.resolve("gone.txt").toString()))).isInstanceOf(IOException.class);
    }

    /** A Spring Boot program: our classes under BOOT-INF/classes, each library a jar under BOOT-INF/lib. */
    private static Path program(List<String> ours, byte[]... libraries) throws IOException {
        Map<String, byte[]> entries = new TreeMap<>();
        ours.forEach(name -> entries.put("BOOT-INF/classes/" + name.replace('.', '/') + ".class", CLASSES.get(name)));
        for (int i = 0; i < libraries.length; i++) {
            entries.put("BOOT-INF/lib/library-" + i + ".jar", libraries[i]);
        }
        return written(zip(entries));
    }

    private static Path written(byte[] jar) throws IOException {
        return Files.write(Files.createTempFile(jars, "program-", ".jar"), jar);
    }

    private static byte[] jar(String... names) throws IOException {
        Map<String, byte[]> entries = new TreeMap<>();
        for (String name : names) {
            entries.put(name.replace('.', '/') + ".class", CLASSES.get(name));
        }
        return zip(entries);
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
            }
        }
        return out.toByteArray();
    }
}

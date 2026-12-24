// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.program;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.ConstantDynamicEntry;
import java.lang.classfile.constantpool.DynamicConstantPoolEntry;
import java.lang.classfile.constantpool.FieldRefEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.MethodHandleEntry;
import java.lang.classfile.constantpool.MethodTypeEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction;
import java.lang.classfile.instruction.ExceptionCatch;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.invoke.MethodHandleInfo;
import java.lang.reflect.AccessFlag;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipException;

/**
 * Which classes does a program's own code reach that the packed program does not carry?
 *
 * <p>A library may call another one that it declares as optional. Our code compiles against the first, every unit test has the second on its path, and the image
 * has not: the first person to use the feature meets a NoClassDefFoundError.
 *
 * <p>Reads a Spring Boot jar, starts at every method of the package the caller names, and follows each call as it is written (no guess which
 * subclass answers) through the libraries in the jar. Read is what the JVM resolves when that code runs: the owner of a call or a field, a class that is made,
 * the body of a lambda and the target of a method reference with the types of both, a class constant, a cast, an array's element, a caught exception, the
 * static initialisers, and of each class on the way what it extends and implements. One that is neither in the jar nor in the JDK is named, with the way
 * that leads to it. Annotations and the types of parameters and fields are not read: a program runs without them. A record's component is read where the
 * record's own {@code toString}, {@code equals} or {@code hashCode} is reached.
 *
 * <p>A jar is read as the JVM reads it: by its central directory, and a multi-release jar by the version of a class this JDK would load.
 *
 * <p>Many a missing class is meant to be missing: the library asks whether it is there first. Each of those stands in {@code missing-classes.txt}
 * with the class that ASKS for it and the reason, so that leave for one library never covers another. A program with code this kit does not know
 * has a list of its own, in the same form: its files follow the package on the command line.
 *
 * <p>An image build runs it on the program it just packed, with nothing but the JDK; an image that lacks a class is not built.
 */
public final class MissingClasses {

    static final String USAGE = "usage: java -cp <this kit's jar> " + MissingClasses.class.getName() + " <program.jar> <package of the program's own code> [<list of leaves> ...]";

    private static final Pattern PACKAGE = Pattern.compile("\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*(\\.\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*)*");
    private static final String CLASSES = "BOOT-INF/classes/";
    private static final Pattern VERSIONED = Pattern.compile("META-INF/versions/([1-9][0-9]{0,8})/(.+)", Pattern.DOTALL);
    private static final Pattern TYPE = Pattern.compile("L([^;]+);");
    private static final Pattern LEAVE = Pattern.compile("(\\S+) <- (\\S+)(?: not beside (\\S+(?:, \\S+)*))? : (\\S.*)");

    /** A method, or with no name the class itself: what asks when a class is loaded for what it extends and implements. */
    private record Call(String owner, String name, String type) { }

    /** The beginning of the name of every class the walk starts at, {@code com/example/shop/}. */
    private final String own;
    private final Limits limits;
    private long read;
    private final Map<String, byte[]> classes = new HashMap<>();
    private final Map<String, ClassModel> parsed = new HashMap<>();
    private final Set<String> jdk = new HashSet<>();
    private final Map<String, Missing> found = new TreeMap<>();
    private final Map<Call, Call> from = new HashMap<>();
    private final Deque<Call> open = new ArrayDeque<>();

    /** How many bytes a class, a packed jar and all classes together may unpack to: a jar that holds more is refused by name, not by an OutOfMemoryError. */
    record Limits(long ofOneClass, long ofOneJar, long ofAllClasses) {
        static Limits ofThisJvm() {
            return new Limits(16L << 20, 1L << 30, Runtime.getRuntime().maxMemory() / 2);
        }
    }

    private MissingClasses(String ownPackage, Limits limits) {
        own = ownPackage.replace('.', '/') + "/";
        this.limits = limits;
    }

    /**
     * One line of {@code missing-classes.txt}: {@code missing <- asker : reason}, both as the beginning of a class name. {@code missing <- asker not beside
     * A, B : reason} is void in a program that holds A or B: the classes that do build the asker, so a service that needs the library cannot lose it.
     */
    record Leave(String missing, String asker, List<String> notBeside, String reason) {

        static List<Leave> read(List<String> lines) {
            List<Leave> leaves = new ArrayList<>();
            for (String line : lines) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                Matcher parts = LEAVE.matcher(line);
                if (!parts.matches()) {
                    throw new IllegalArgumentException("not 'missing <- asker [not beside A, B] : reason': " + line);
                }
                leaves.add(new Leave(parts.group(1), parts.group(2), parts.group(3) == null ? List.of() : List.of(parts.group(3).split(", ")), parts.group(4)));
            }
            return leaves;
        }

        boolean covers(Missing one, Set<String> program) {
            return one.name().startsWith(missing) && one.asker().startsWith(asker) && notBeside.stream().noneMatch(name -> program.contains(name.replace('.', '/')));
        }
    }

    /** A class that is not there, the class whose code asks for it, and the way from a method of ours to that code. */
    record Missing(String name, String asker, List<String> way) { }

    /** What one program lacks: {@code unexplained} has no leave. */
    record Report(long ours, int all, int reached, List<Missing> unexplained) { }

    public static void main(String[] args) throws IOException {
        System.exit(run(List.of(args), System.out, System.err));
    }

    /** 0: nothing is missing without a reason; 1: something is; 2: the command line names no program or no package. */
    static int run(List<String> args, PrintStream out, PrintStream err) throws IOException {
        if (args.size() < 2 || !PACKAGE.matcher(args.get(1)).matches()) {
            err.println(USAGE);
            return 2;
        }
        Report report = check(Path.of(args.getFirst()), args.get(1), leaves(args.subList(2, args.size())), Limits.ofThisJvm());
        for (Missing one : report.unexplained()) {
            out.println("MISSING " + printable(one.name()) + "\n    " + String.join("\n    -> ", one.way().stream().map(MissingClasses::printable).toList()));
        }
        out.printf("%s: %d classes of %s, %d in all, %d missing classes reached, %d without a reason%n", args.getFirst(), report.ours(), args.get(1), report.all(),
                report.reached(), report.unexplained().size());
        return report.unexplained().isEmpty() ? 0 : 1;
    }

    /** A name as one line of a log: whatever ends a line, steers a terminal or cannot be seen stands as its number. A jar may name a class almost anything. */
    static String printable(String name) {
        StringBuilder out = new StringBuilder();
        name.codePoints().forEach(c -> {
            switch (Character.getType(c)) {
                case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SURROGATE -> out.append("\\u{%x}".formatted(c));
                default -> out.appendCodePoint(c);
            }
        });
        return out.toString();
    }

    /** The leaves of {@code missing-classes.txt} and of the lists the program brings; a list that is not there stops the build. */
    static List<Leave> leaves(List<String> files) throws IOException {
        List<String> lines = new ArrayList<>();
        try (InputStream shipped = MissingClasses.class.getResourceAsStream("missing-classes.txt")) {
            lines.addAll(new String(shipped.readAllBytes(), StandardCharsets.UTF_8).lines().toList());
        }
        for (String file : files) {
            lines.addAll(Files.readAllLines(Path.of(file)));
        }
        return Leave.read(lines);
    }

    static Report check(Path program, String ownPackage, List<Leave> leaves, Limits limits) throws IOException {
        MissingClasses reader = new MissingClasses(ownPackage, limits);
        reader.read(program, program.toString(), true);
        long ours = reader.classes.keySet().stream().filter(name -> name.startsWith(reader.own)).count();
        if (ours == 0) {
            throw new IllegalStateException("the program holds no class of the package " + ownPackage + ": nothing was checked");
        }
        List<Missing> missing = reader.missing();
        return new Report(ours, reader.classes.size(), missing.size(), missing.stream().filter(one -> leaves.stream().noneMatch(leave -> leave.covers(one, reader.classes.keySet()))).toList());
    }

    /** The program and the jars it packs; a jar inside such a jar is on no class path (pulsar's bouncy-castle-bc carries bcpkix that way). */
    private void read(Path file, String called, boolean program) throws IOException {
        try (JarFile jar = new JarFile(file.toFile(), false)) {
            List<JarEntry> packed = new ArrayList<>();
            Map<String, JarEntry> chosen = new LinkedHashMap<>();
            Map<String, Integer> versions = new HashMap<>();
            for (JarEntry entry : jar.stream().toList()) {
                String name = entry.getName();
                if (program && name.startsWith("BOOT-INF/lib/") && name.endsWith(".jar")) {
                    packed.add(entry);
                    continue;
                }
                name = program && name.startsWith(CLASSES) ? name.substring(CLASSES.length()) : name;
                Matcher versioned = VERSIONED.matcher(name);
                int version = versioned.matches() ? Integer.parseInt(versioned.group(1)) : 0;
                if (version > 0) {
                    name = versioned.group(2);
                }
                boolean loadable = version == 0 || jar.isMultiRelease() && version <= Runtime.version().feature();
                if (loadable && name.endsWith(".class") && !name.startsWith("META-INF/") && !name.endsWith("module-info.class") && version >= versions.getOrDefault(name, 0)) {
                    versions.put(name, version);
                    chosen.put(name, entry);
                }
            }
            for (Map.Entry<String, JarEntry> one : chosen.entrySet()) {
                String name = one.getKey().substring(0, one.getKey().length() - ".class".length());
                if (!classes.containsKey(name)) {
                    try (InputStream in = new Bounded(jar.getInputStream(one.getValue()), limits.ofOneClass(), called + "!/" + one.getValue().getName())) {
                        byte[] bytes = in.readAllBytes();
                        read += bytes.length;
                        if (read > limits.ofAllClasses()) {
                            throw new IOException(printable(called) + ": the classes of the program unpack to more than " + limits.ofAllClasses() + " bytes, and no more is read");
                        }
                        classes.put(name, bytes);
                    }
                }
            }
            for (JarEntry entry : packed) {
                Path copy = Files.createTempFile("packed-", ".jar");
                String name = called + "!/" + entry.getName();
                try {
                    try (InputStream in = new Bounded(jar.getInputStream(entry), limits.ofOneJar(), name)) {
                        Files.copy(in, copy, StandardCopyOption.REPLACE_EXISTING);
                    }
                    read(copy, name, false);
                } finally {
                    Files.delete(copy);
                }
            }
        } catch (ZipException e) {
            throw new IOException(printable(called) + " cannot be read as a jar: " + e.getMessage(), e);
        }
    }

    /** What an entry of a jar unpacks to, up to a limit: past it the entry is refused by its name. */
    private static final class Bounded extends FilterInputStream {
        private final long limit;
        private final String what;
        private long count;

        private Bounded(InputStream in, long limit, String what) {
            super(in);
            this.limit = limit;
            this.what = what;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] to, int offset, int length) throws IOException {
            int n = super.read(to, offset, length);
            count += Math.max(0, n);
            if (count > limit) {
                throw new IOException(printable(what) + " unpacks to more than " + limit + " bytes, and no more is read");
            }
            return n;
        }
    }

    private List<Missing> missing() {
        for (String name : List.copyOf(classes.keySet())) {
            if (name.startsWith(own)) {
                loads(name, null);
                for (MethodModel method : model(name).methods()) {
                    follow(new Call(name, method.methodName().stringValue(), method.methodType().stringValue()), null);
                }
            }
        }
        while (!open.isEmpty()) {
            Call at = open.poll();
            method(at).code().ifPresent(code -> code.forEach(element -> resolve(element, at)));
        }
        return List.copyOf(found.values());
    }

    /** What the JVM resolves to run one instruction of {@code at}. */
    private void resolve(CodeElement element, Call at) {
        switch (element) {
            case InvokeInstruction i -> {
                calls(i.owner(), i.name(), i.type(), i.opcode() == Opcode.INVOKESTATIC, at);
                if (i.owner().asInternalName().startsWith("java/lang/invoke/")) {
                    types(i.type(), at); // MethodHandle.invoke and its like: the call itself is linked by its types
                }
            }
            case FieldInstruction f -> initialises(f.owner().asInternalName(), at);
            case NewObjectInstruction n -> initialises(n.className().asInternalName(), at);
            case InvokeDynamicInstruction i -> dynamic(i.invokedynamic(), at);
            case LoadConstantInstruction c -> constant(c.constantEntry(), at);
            case TypeCheckInstruction t -> loads(t.type().asInternalName(), at);
            case NewReferenceArrayInstruction a -> loads(a.componentType().asInternalName(), at);
            case NewMultiArrayInstruction a -> loads(a.arrayType().asInternalName(), at);
            case ExceptionCatch c -> c.catchType().ifPresent(type -> loads(type.asInternalName(), at));
            default -> { }
        }
    }

    private void dynamic(DynamicConstantPoolEntry entry, Call at) {
        types(entry.type(), at);
        constant(entry.bootstrap().bootstrapMethod(), at);
        entry.bootstrap().arguments().forEach(argument -> constant(argument, at));
    }

    private void constant(PoolEntry entry, Call at) {
        switch (entry) {
            case ClassEntry c -> loads(c.asInternalName(), at);
            case MethodTypeEntry t -> types(t.descriptor(), at);
            case ConstantDynamicEntry d -> dynamic(d, at);
            case MethodHandleEntry h when h.reference() instanceof FieldRefEntry field -> {
                initialises(field.owner().asInternalName(), at);
                types(field.type(), at);
            }
            case MethodHandleEntry h -> {
                MemberRefEntry target = h.reference();
                calls(target.owner(), target.name(), target.type(), h.kind() == MethodHandleInfo.REF_invokeStatic || h.kind() == MethodHandleInfo.REF_newInvokeSpecial, at);
                types(target.type(), at);
            }
            default -> { }
        }
    }

    /** The types a lambda, a method reference, a record's own methods or a method handle is linked with: unlike a plain call's, the JVM loads each. */
    private void types(Utf8Entry descriptor, Call at) {
        TYPE.matcher(descriptor.stringValue()).results().forEach(type -> loads(type.group(1), at));
    }

    private void calls(ClassEntry owner, Utf8Entry name, Utf8Entry type, boolean initialises, Call at) {
        String called = owner.asInternalName();
        if (initialises) {
            initialises(called, at);
        }
        if (loads(called, at) && !called.startsWith("[")) {
            Call declared = declared(new Call(called, name.stringValue(), type.stringValue()));
            if (declared != null) {
                follow(declared, at);
            }
        }
    }

    private void follow(Call call, Call at) {
        if (!from.containsKey(call)) {
            from.put(call, at);
            open.add(call);
        }
    }

    /** Loads a class and runs its static initialiser and those of the classes above it. */
    private void initialises(String name, Call at) {
        if (loads(name, at)) {
            for (String owner : line(name)) {
                Call initialiser = new Call(owner, "<clinit>", "()V");
                if (method(initialiser) != null) {
                    follow(initialiser, at);
                }
            }
        }
    }

    /** Loads a class, or an array's element, with all it extends and implements, and names what is not there. True when the program carries the class. */
    private boolean loads(String type, Call at) {
        Matcher element = TYPE.matcher(type);
        String name = !type.startsWith("[") ? type : element.find() ? element.group(1) : "java/lang/Object";
        if (!present(name)) {
            String missing = name.replace('/', '.');
            String asker = at.owner().replace('/', '.');
            found.computeIfAbsent(missing + " " + asker, k -> new Missing(missing, asker, way(at)));
            return false;
        }
        if (!classes.containsKey(name)) {
            return false;
        }
        Call itself = new Call(name, "", "");
        if (!from.containsKey(itself)) {
            from.put(itself, at);
            model(name).superclass().ifPresent(above -> loads(above.asInternalName(), itself));
            model(name).interfaces().forEach(above -> loads(above.asInternalName(), itself));
        }
        return true;
    }

    private List<String> way(Call at) {
        List<String> way = new ArrayList<>();
        for (Call c = at; c != null; c = from.get(c)) {
            way.addFirst(c.owner().replace('/', '.') + (c.name().isEmpty() ? "" : "." + c.name()));
        }
        return way;
    }

    /**
     * The method as the class or the nearest class above it declares it, else as the nearest of its interfaces gives it a body; null when it is the JDK's or an
     * interface's without a body.
     */
    private Call declared(Call call) {
        for (String owner : line(call.owner())) {
            Call here = new Call(owner, call.name(), call.type());
            if (method(here) != null) {
                return here;
            }
        }
        List<Call> bodies = interfaces(call.owner()).stream().map(owner -> new Call(owner, call.name(), call.type())).filter(this::inherited).toList();
        return bodies.stream().filter(one -> bodies.stream().noneMatch(other -> interfaces(other.owner()).contains(one.owner()))).findFirst().orElse(null);
    }

    private boolean inherited(Call call) {
        MethodModel method = method(call);
        return method != null && method.code().isPresent() && !method.flags().has(AccessFlag.STATIC) && !method.flags().has(AccessFlag.PRIVATE);
    }

    /** The class and the classes above it, as far as the program carries them; a class that is above itself ends the line. */
    private Set<String> line(String name) {
        Set<String> line = new LinkedHashSet<>();
        for (String owner = name; owner != null && classes.containsKey(owner) && line.add(owner); ) {
            owner = model(owner).superclass().map(ClassEntry::asInternalName).orElse(null);
        }
        return line;
    }

    /** Every interface of the class, its own and those above, each visited once, as far as the program carries them. */
    private Set<String> interfaces(String name) {
        Set<String> all = new LinkedHashSet<>();
        Deque<String> next = new ArrayDeque<>(line(name));
        while (!next.isEmpty()) {
            for (ClassEntry one : model(next.poll()).interfaces()) {
                if (classes.containsKey(one.asInternalName()) && all.add(one.asInternalName())) {
                    next.add(one.asInternalName());
                }
            }
        }
        return all;
    }

    private MethodModel method(Call call) {
        for (MethodModel method : model(call.owner()).methods()) {
            if (method.methodName().equalsString(call.name()) && method.methodType().equalsString(call.type())) {
                return method;
            }
        }
        return null;
    }

    private ClassModel model(String name) {
        return parsed.computeIfAbsent(name, n -> ClassFile.of(ClassFile.DebugElementsOption.DROP_DEBUG, ClassFile.LineNumbersOption.DROP_LINE_NUMBERS).parse(classes.get(n)));
    }

    private boolean present(String name) {
        if (classes.containsKey(name) || jdk.contains(name)) {
            return true;
        }
        try (InputStream in = ClassLoader.getPlatformClassLoader().getResourceAsStream(name + ".class")) {
            if (in != null) {
                jdk.add(name);
                return true;
            }
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

package io.github.ngquangdat.timetravel.jdk;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.security.ProtectionDomain;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.function.IntFunction;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.ClassWriter;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;

import net.bytebuddy.agent.ByteBuddyAgent;

/**
 * Self-attach mode: patches the JDK's own system clock at runtime, so no {@code -javaagent} option and no
 * {@code aop.xml} are needed.
 *
 * <p>What is patched (each gets a single, branch-free instruction that routes the real value through
 * {@link io.github.ngquangdat.timetravel.boot.ClockHook}):
 * <ul>
 *   <li>{@code java.time.Clock.currentInstant()} (JDK 17+) or {@code Clock.SystemClock.instant()} (JDK 9-16):
 *       every {@code now()} in {@code java.time} ends up here.</li>
 *   <li>{@code millis()} of the system clocks, {@code new Date()}, the {@code GregorianCalendar}
 *       constructors and the provider behind {@code Calendar.getInstance()}: the value of
 *       {@code System.currentTimeMillis()} is adjusted right after it is read.</li>
 * </ul>
 *
 * <p>{@code System.currentTimeMillis()} itself is a native method the JIT compiler inlines; it cannot be
 * patched. Instead {@link #rewriteCurrentTimeMillisCalls} adds the same one instruction after every call to
 * it in the application's own classes, as they are loaded.
 *
 * <p>The patch changes no method signatures, so it is applied with a plain class retransformation. The
 * {@link Instrumentation} comes from an already attached AspectJ agent when there is one, otherwise the JVM
 * attaches an agent to itself.
 */
public final class JdkClockPatcher {

    private static final String HOOK_CLASS = "io.github.ngquangdat.timetravel.boot.ClockHook";
    private static final String HOOK_INTERNAL_NAME = HOOK_CLASS.replace('.', '/');
    private static final String HOOK_RESOURCE = "/" + HOOK_INTERNAL_NAME + ".class";

    private static final String CLOCK = "java/time/Clock";
    private static final String SYSTEM_CLOCK = "java/time/Clock$SystemClock";
    private static final String SYSTEM_INSTANT_SOURCE = "java/time/Clock$SystemInstantSource";
    private static final String DATE = "java/util/Date";
    private static final String GREGORIAN_CALENDAR = "java/util/GregorianCalendar";
    /** What Calendar.getInstance() delegates to since JDK 9. */
    private static final String CALENDAR_PROVIDER = "sun/util/locale/provider/CalendarProviderImpl";
    /** Stands for any class of the application in {@link #rewrite}. */
    private static final String APPLICATION_CLASS = "";

    /**
     * Written as a literal on purpose: Spring's own SpringAsmInfo.ASM_VERSION is an experimental level in some
     * Spring versions and would be inlined at compile time. ASM9 is accepted by every Spring since 5.3.
     */
    private static final int ASM_API = Opcodes.ASM9;

    /**
     * The class file version shown to ASM, Java 11. The ASM bundled with an older Spring refuses to read
     * class files of a JDK released after it, although nothing it would do differently depends on the
     * version from Java 6 on. The patched class is written back with its real version.
     */
    private static final int PRETENDED_MAJOR_VERSION = 55;
    private static final int MAJOR_VERSION_OFFSET = 6;

    /** Packages whose calls to System.currentTimeMillis() are rewritten; normalised, see CallScope. */
    private static volatile List<String> callSitePackages = Collections.emptyList();
    private static volatile List<String> callSiteExcludedPackages = Collections.emptyList();
    private static boolean callSiteTransformerRegistered;
    private static final List<String> callSiteFailures = Collections.synchronizedList(new ArrayList<String>());

    private static final byte[] CURRENT_TIME_MILLIS_NAME = {'c', 'u', 'r', 'r', 'e', 'n', 't', 'T', 'i', 'm', 'e',
            'M', 'i', 'l', 'l', 'i', 's'};

    /** Adjusts the value of System.currentTimeMillis() at its call sites in the selected application classes. */
    private static final ClassFileTransformer CALL_SITE_TRANSFORMER = new ClassFileTransformer() {
        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                ProtectionDomain protectionDomain, byte[] classfileBuffer) {
            if (loader == null || className == null || !rewritesCallSitesOf(className.replace('/', '.'))
                    || !contains(classfileBuffer, CURRENT_TIME_MILLIS_NAME)) {
                return null;
            }
            try {
                return rewrite(classfileBuffer, APPLICATION_CLASS, false);
            } catch (Throwable e) {
                callSiteFailures.add(className.replace('/', '.') + ": " + e);
                return null; // the class loads unchanged and keeps the real time
            }
        }
    };

    private JdkClockPatcher() {
    }

    /**
     * Patches the JDK (once per JVM) and plugs in the supplier of fake instants.
     *
     * @return the APIs that turned out not to be overridden on this JVM; empty when everything works
     * @throws IllegalStateException when the JVM does not allow attaching or retransforming
     */
    public static synchronized List<String> install(IntFunction<Instant> supplier) {
        try {
            Class<?> hook = bootstrapHookOrNull();
            if (hook == null || !hook.getField("patched").getBoolean(null)) {
                Instrumentation instrumentation = obtainInstrumentation();
                if (hook == null) {
                    appendHookToBootstrapClassPath(instrumentation);
                    hook = Class.forName(HOOK_CLASS, true, null);
                }
                patch(instrumentation);
                hook.getField("patched").setBoolean(null, true);
            }
            List<String> notOverridden = selfTest(hook);
            hook.getField("supplier").set(null, supplier);
            return notOverridden;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e.toString(), e);
        }
    }

    /**
     * Makes direct calls to {@code System.currentTimeMillis()} travel too, in the classes of the given
     * packages: classes loaded from now on are rewritten as they load, classes already loaded are
     * retransformed. The JDK clock must be patched first.
     *
     * @param packages         application packages; an empty list switches the rewriting off again
     * @param excludedPackages packages to leave alone
     * @return classes that could not be rewritten and therefore keep the real time; empty when all went well
     */
    public static synchronized List<String> rewriteCurrentTimeMillisCalls(List<String> packages,
            List<String> excludedPackages) {
        List<String> before = callSitePackages;
        List<String> beforeExcluded = callSiteExcludedPackages;
        List<String> after = CallScope.normalize(packages);
        List<String> afterExcluded = CallScope.normalize(excludedPackages);
        if (after.isEmpty() && before.isEmpty()) {
            return Collections.emptyList();
        }
        Instrumentation instrumentation = obtainInstrumentation();
        callSiteFailures.clear();
        callSitePackages = after;
        callSiteExcludedPackages = afterExcluded;
        if (!callSiteTransformerRegistered) {
            instrumentation.addTransformer(CALL_SITE_TRANSFORMER, true);
            callSiteTransformerRegistered = true;
        }
        // Classes that are already loaded: those now selected get the patch, those no longer selected lose it.
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            String name = loaded.getName();
            boolean concerned = selected(name, after, afterExcluded) || selected(name, before, beforeExcluded);
            if (!concerned || loaded.getClassLoader() == null || loaded.isArray()
                    || !instrumentation.isModifiableClass(loaded)) {
                continue;
            }
            try {
                instrumentation.retransformClasses(loaded);
            } catch (Throwable e) {
                callSiteFailures.add(name + ": " + e);
            }
        }
        return new ArrayList<>(callSiteFailures);
    }

    private static boolean rewritesCallSitesOf(String type) {
        return selected(type, callSitePackages, callSiteExcludedPackages);
    }

    private static boolean selected(String type, List<String> packages, List<String> excludedPackages) {
        return !type.startsWith("io.github.ngquangdat.timetravel.") && CallScope.inPackages(type, packages)
                && !CallScope.inPackages(type, excludedPackages);
    }

    private static boolean contains(byte[] bytes, byte[] pattern) {
        outer:
        for (int i = 0, last = bytes.length - pattern.length; i <= last; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (bytes[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    /** Unplugs the library; the patched JDK methods then return the real time again. */
    public static synchronized void uninstall() {
        try {
            Class<?> hook = bootstrapHookOrNull();
            if (hook != null) {
                hook.getField("supplier").set(null, null);
            }
        } catch (Exception e) {
            // nothing to unplug
        }
    }

    private static Class<?> bootstrapHookOrNull() {
        try {
            return Class.forName(HOOK_CLASS, true, null);
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    private static Instrumentation obtainInstrumentation() {
        // Reuse the agent the user already started with -javaagent:aspectjweaver.jar, if it can retransform.
        Instrumentation fromAspectJ = WeavingAgent.instrumentationOrNull();
        if (fromAspectJ != null && fromAspectJ.isRetransformClassesSupported()) {
            return fromAspectJ;
        }
        Instrumentation attached = ByteBuddyAgent.install();
        if (!attached.isRetransformClassesSupported()) {
            throw new IllegalStateException("this JVM does not support class retransformation");
        }
        return attached;
    }

    private static void appendHookToBootstrapClassPath(Instrumentation instrumentation) throws IOException {
        File jar = Files.createTempFile("time-travel-hook", ".jar").toFile();
        jar.deleteOnExit();
        try (InputStream in = JdkClockPatcher.class.getResourceAsStream(HOOK_RESOURCE)) {
            if (in == null) {
                throw new IOException("missing resource " + HOOK_RESOURCE);
            }
            try (OutputStream file = Files.newOutputStream(jar.toPath());
                 JarOutputStream out = new JarOutputStream(file)) {
                out.putNextEntry(new JarEntry(HOOK_INTERNAL_NAME + ".class"));
                copy(in, out);
                out.closeEntry();
            }
        }
        instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(jar));
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
    }

    private static void patch(Instrumentation instrumentation) throws Exception {
        // JDK 17+ funnels everything through Clock.currentInstant(); older JDKs through SystemClock.instant().
        // On JDK 8 SystemClock.instant() is built from millis(), so patching it as well would ask twice.
        final boolean hasCurrentInstant = declaresMethod(Clock.class, "currentInstant");
        final boolean java8 = "1.8".equals(System.getProperty("java.specification.version"));
        final List<Throwable> failures = Collections.synchronizedList(new ArrayList<Throwable>());

        List<Class<?>> targets = new ArrayList<>();
        targets.add(Clock.class);
        addIfPresent(targets, "java.time.Clock$SystemClock");
        addIfPresent(targets, "java.time.Clock$SystemInstantSource");
        targets.add(Date.class);
        targets.add(GregorianCalendar.class);
        addIfPresent(targets, "sun.util.locale.provider.CalendarProviderImpl");

        ClassFileTransformer transformer = new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                if (loader != null || className == null || classBeingRedefined == null) {
                    return null;
                }
                try {
                    switch (className) {
                        case CLOCK:
                            return hasCurrentInstant ? rewrite(classfileBuffer, className, false) : null;
                        case SYSTEM_CLOCK:
                            return rewrite(classfileBuffer, className, !hasCurrentInstant && !java8);
                        case SYSTEM_INSTANT_SOURCE:
                        case DATE:
                        case GREGORIAN_CALENDAR:
                        case CALENDAR_PROVIDER:
                            return rewrite(classfileBuffer, className, false);
                        default:
                            return null;
                    }
                } catch (Throwable e) {
                    failures.add(e);
                    return null;
                }
            }
        };
        // The transformer stays registered: if another agent retransforms one of these classes later, the JVM
        // starts again from the original bytes and asks every registered transformer.
        instrumentation.addTransformer(transformer, true);
        try {
            instrumentation.retransformClasses(targets.toArray(new Class<?>[0]));
        } catch (Exception | LinkageError e) {
            instrumentation.removeTransformer(transformer);
            throw new IllegalStateException("cannot patch the JDK clock: " + e, e);
        }
        if (!failures.isEmpty()) {
            instrumentation.removeTransformer(transformer);
            throw new IllegalStateException("cannot patch the JDK clock: " + failures.get(0), failures.get(0));
        }
    }

    /**
     * @param patchInstantMethod also adjust the value returned by {@code instant()} (JDK 9-16 system clock)
     */
    private static byte[] rewrite(byte[] original, final String className, final boolean patchInstantMethod) {
        final int realMajorVersion = ((original[MAJOR_VERSION_OFFSET] & 0xFF) << 8)
                | (original[MAJOR_VERSION_OFFSET + 1] & 0xFF);
        byte[] readable = original;
        if (realMajorVersion > PRETENDED_MAJOR_VERSION) {
            readable = original.clone();
            readable[MAJOR_VERSION_OFFSET] = (byte) (PRETENDED_MAJOR_VERSION >> 8);
            readable[MAJOR_VERSION_OFFSET + 1] = (byte) PRETENDED_MAJOR_VERSION;
        }
        ClassReader reader = new ClassReader(readable);
        // The constant pool and every untouched method are copied byte for byte. No frame or max-stack
        // recomputation is needed: each inserted call replaces the value on top of the stack with a value of
        // the same type, and adds no branch.
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(ASM_API, writer) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName,
                    String[] interfaces) {
                int minorVersion = version & 0xFFFF0000;
                super.visit(minorVersion | realMajorVersion, access, name, signature, superName, interfaces);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                MethodVisitor visitor = super.visitMethod(access, name, descriptor, signature, exceptions);
                final boolean adjustReturnedInstant = descriptor.equals("()Ljava/time/Instant;")
                        && ((className.equals(CLOCK) && name.equals("currentInstant"))
                        || (patchInstantMethod && name.equals("instant")));
                final String adjustMillis = millisAdjuster(className, name, descriptor);
                if (!adjustReturnedInstant && adjustMillis == null) {
                    return visitor;
                }
                return new MethodVisitor(ASM_API, visitor) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (adjustReturnedInstant && opcode == Opcodes.ARETURN) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOK_INTERNAL_NAME, "adjustInstant",
                                    "(Ljava/time/Instant;)Ljava/time/Instant;", false);
                        }
                        super.visitInsn(opcode);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String methodName,
                            String methodDescriptor, boolean isInterface) {
                        super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface);
                        if (adjustMillis != null && opcode == Opcodes.INVOKESTATIC
                                && owner.equals("java/lang/System") && methodName.equals("currentTimeMillis")) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOK_INTERNAL_NAME, adjustMillis,
                                    "(J)J", false);
                        }
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * For methods whose {@code System.currentTimeMillis()} reading becomes "now" for the caller: the name of
     * the {@code ClockHook} method that adjusts it. {@code null} for every other method.
     */
    private static String millisAdjuster(String className, String method, String descriptor) {
        switch (className) {
            case SYSTEM_CLOCK:
            case SYSTEM_INSTANT_SOURCE:
                return method.equals("millis") && descriptor.equals("()J") ? "adjustMillis" : null;
            case DATE:
                return method.equals("<init>") && descriptor.equals("()V") ? "adjustLegacyMillis" : null;
            case GREGORIAN_CALENDAR:
                return method.equals("<init>") ? "adjustLegacyMillis" : null;
            case CALENDAR_PROVIDER:
                return method.equals("getInstance") ? "adjustLegacyMillis" : null;
            case APPLICATION_CLASS:
                return "adjustCurrentTimeMillis";
            default:
                return null;
        }
    }

    /**
     * Asks every patched API for the time with a recognisable probe plugged in, so a JDK whose internals
     * differ from what the patch expects is reported at startup instead of silently returning the real time.
     * The probe only answers on the calling thread; other threads keep seeing the real time meanwhile.
     */
    private static List<String> selfTest(Class<?> hook) throws Exception {
        final Instant probe = Instant.parse("2100-01-01T00:00:00Z");
        final Thread self = Thread.currentThread();
        IntFunction<Instant> probing = new IntFunction<Instant>() {
            @Override
            public Instant apply(int kind) {
                return Thread.currentThread() == self ? probe : null;
            }
        };
        Object previous = hook.getField("supplier").get(null);
        List<String> notOverridden = new ArrayList<>();
        long realMillis = System.currentTimeMillis();
        hook.getField("supplier").set(null, probing);
        try {
            if (!Instant.now().equals(probe) || !Clock.systemUTC().instant().equals(probe)) {
                notOverridden.add("java.time now()");
            }
            if (Clock.systemUTC().millis() != probe.toEpochMilli()) {
                notOverridden.add("Clock.millis()");
            }
            if (new Date().getTime() != probe.toEpochMilli()) {
                notOverridden.add("new Date()");
            }
            if (Calendar.getInstance().getTimeInMillis() != probe.toEpochMilli()) {
                notOverridden.add("Calendar.getInstance()");
            }
            if (new GregorianCalendar().getTimeInMillis() != probe.toEpochMilli()) {
                notOverridden.add("new GregorianCalendar()");
            }
            if (Math.abs(System.currentTimeMillis() - realMillis) > 60_000) {
                throw new IllegalStateException("System.currentTimeMillis() changed, which must never happen");
            }
        } finally {
            hook.getField("supplier").set(null, previous);
        }
        return notOverridden;
    }

    private static boolean declaresMethod(Class<?> type, String name) {
        try {
            type.getDeclaredMethod(name);
            return true;
        } catch (NoSuchMethodException | SecurityException e) {
            return false;
        }
    }

    private static void addIfPresent(List<Class<?>> targets, String className) {
        try {
            targets.add(Class.forName(className, false, null));
        } catch (ClassNotFoundException e) {
            // not part of this JDK version
        }
    }
}

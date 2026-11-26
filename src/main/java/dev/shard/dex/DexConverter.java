package dev.shard.dex;

import com.googlecode.d2j.Method;
import com.googlecode.d2j.dex.Dex2jar;
import com.googlecode.d2j.dex.DexExceptionHandler;
import com.googlecode.d2j.node.DexMethodNode;
import com.googlecode.d2j.reader.BaseDexFileReader;
import com.googlecode.d2j.reader.DexFileReader;
import com.googlecode.d2j.reader.MultiDexFileReader;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Translates all classes*.dex entries in an APK into a JVM-valid classes JAR. */
public final class DexConverter {
    /** Bump whenever the translation output changes; it is part of the bytecode cache key. */
    public static final int VERSION = 4;


    private static final Pattern DEX_ENTRY = Pattern.compile("^classes(\\d*)\\.dex$");
    private static final int MAX_LOGGED_FAILURES = 20;

    public record Stats(int classes, int fixedFlags, int failedMethods, long millis) {}

    private record DexSlice(int index, byte[] bytes) {}

    private DexConverter() {}

    /** Translate every classes*.dex in the APK into one JVM jar (atomic write). Returns stats. */
    public static Stats convert(Path apk, Path outJar, Consumer<String> log) throws IOException {
        long startNanos = System.nanoTime();
        Consumer<String> logger = log != null ? log : s -> {};

        byte[] apkBytes = Files.readAllBytes(apk);
        List<DexSlice> slices = extractDexSlices(apkBytes);
        if (slices.isEmpty()) {
            throw new IOException("No classes*.dex entries found in " + apk);
        }

        List<DexFileReader> readers = new ArrayList<>(slices.size());
        for (DexSlice slice : slices) {
            readers.add(new DexFileReader(slice.bytes()));
        }
        BaseDexFileReader reader = readers.size() == 1
                ? readers.get(0)
                : new MultiDexFileReader(readers);

        Path parent = outJar.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path rawTmpJar = outJar.resolveSibling(outJar.getFileName() + ".raw.tmp");
        Path outTmpJar = outJar.resolveSibling(outJar.getFileName() + ".tmp");

        int[] failedMethods = {0};
        DexExceptionHandler handler = new DexExceptionHandler() {
            @Override
            public void handleFileException(Exception e) {
                logger.accept("[dex] file error: " + e);
            }

            @Override
            public void handleMethodTranslateException(
                    Method method, DexMethodNode methodNode, MethodVisitor mv, Exception e) {
                int count = ++failedMethods[0];
                if (count <= MAX_LOGGED_FAILURES) {
                    logger.accept("[dex] method failed: " + method.getOwner() + "."
                            + method.getName() + method.getDesc() + ": " + e);
                }
                mv.visitCode();
                mv.visitTypeInsn(Opcodes.NEW, "java/lang/RuntimeException");
                mv.visitInsn(Opcodes.DUP);
                mv.visitLdcInsn("SHARD: DEX translation failed for "
                        + method.getOwner() + "." + method.getName());
                mv.visitMethodInsn(
                        Opcodes.INVOKESPECIAL,
                        "java/lang/RuntimeException",
                        "<init>",
                        "(Ljava/lang/String;)V",
                        false);
                mv.visitInsn(Opcodes.ATHROW);
                mv.visitMaxs(3, 255);
                mv.visitEnd();
            }
        };

        int classes = 0;
        int[] fixedFlags = {0};

        try {
            Dex2jar.from(reader)
                    .reUseReg(false)
                    .topoLogicalSort()
                    .skipDebug(false)
                    .computeFrames(true)
                    .withExceptionHandler(handler)
                    .to(rawTmpJar);

            // Load the raw jar once: constructor repair needs a whole-program view.
            java.util.LinkedHashMap<String, byte[]> entries = new java.util.LinkedHashMap<>();
            try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(Files.newInputStream(rawTmpJar)))) {
                ZipEntry entry;
                while ((entry = in.getNextEntry()) != null) {
                    entries.putIfAbsent(entry.getName(), in.readAllBytes());
                }
            }
            CtorPlan plan = CtorPlan.build(entries);
            if (plan.retargets() > 0) {
                logger.accept("[dex] repaired " + plan.retargets() + " skip-level constructor calls ("
                        + plan.synthesized() + " pass-through constructors added)");
            }

            try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(outTmpJar)))) {
                out.setLevel(Deflater.BEST_SPEED);
                for (java.util.Map.Entry<String, byte[]> e : entries.entrySet()) {
                    String name = e.getKey();
                    byte[] data = e.getValue();
                    if (name.endsWith(".class")) {
                        classes++;
                        data = sanitizeClass(data, fixedFlags, plan);
                    }
                    out.putNextEntry(new ZipEntry(name));
                    out.write(data);
                    out.closeEntry();
                }
            }
            entries.clear();

            try {
                Files.move(outTmpJar, outJar, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(outTmpJar, outJar, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(rawTmpJar);
            Files.deleteIfExists(outTmpJar);
        }

        long millis = (System.nanoTime() - startNanos) / 1_000_000L;
        logger.accept("[dex] " + classes + " classes, " + fixedFlags[0] + " flags fixed, "
                + failedMethods[0] + " methods failed, " + millis + " ms");
        return new Stats(classes, fixedFlags[0], failedMethods[0], millis);
    }

    private static List<DexSlice> extractDexSlices(byte[] apkBytes) throws IOException {
        List<DexSlice> slices = new ArrayList<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(apkBytes))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                Matcher m = DEX_ENTRY.matcher(entry.getName());
                if (m.matches()) {
                    String num = m.group(1);
                    int idx = num.isEmpty() ? 1 : Integer.parseInt(num);
                    slices.add(new DexSlice(idx, zin.readAllBytes()));
                }
            }
        }
        slices.sort(Comparator.comparingInt(DexSlice::index));
        return slices;
    }

    private static byte[] sanitizeClass(byte[] classBytes, int[] fixedFlags, CtorPlan plan) {
        ClassReader cr = new ClassReader(classBytes);
        ClassWriter cw = new ClassWriter(0);
        boolean touchesCtors = plan.touches(cr.getClassName());
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            String className;
            String superClass;

            @Override
            public void visitEnd() {
                for (String desc : plan.synthesizedFor(className)) {
                    CtorPlan.emitPassThrough(cv, superClass, desc);
                }
                super.visitEnd();
            }

            @Override
            public void visit(int version, int access, String name, String signature,
                              String superName, String[] interfaces) {
                className = name;
                superClass = superName;
                int fixed = fixClass(access);
                if (fixed != access) {
                    fixedFlags[0]++;
                }
                super.visit(version, fixed, name, signature, superName, interfaces);
            }

            @Override
            public void visitInnerClass(String name, String outerName, String innerName, int access) {
                int fixed = fixInnerClass(access);
                if (fixed != access) {
                    fixedFlags[0]++;
                }
                super.visitInnerClass(name, outerName, innerName, fixed);
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor,
                                           String signature, Object value) {
                int fixed = fixField(access);
                if (fixed != access) {
                    fixedFlags[0]++;
                }
                return super.visitField(fixed, name, descriptor, signature, value);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                int fixed = fixMethod(access);
                if (fixed != access) {
                    fixedFlags[0]++;
                }
                MethodVisitor mv = super.visitMethod(fixed, name, descriptor, signature, exceptions);
                if (touchesCtors && mv != null) {
                    mv = plan.retargetingVisitor(className, superClass, fixed, name, descriptor, mv);
                }
                return mv;
            }
        }, touchesCtors ? ClassReader.EXPAND_FRAMES : 0);
        return cw.toByteArray();
    }

    static int fixClass(int access) {
        access &= ~(Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE);
        if ((access & Opcodes.ACC_PROTECTED) != 0) {
            access &= ~Opcodes.ACC_PROTECTED;
            access |= Opcodes.ACC_PUBLIC;
        }
        if ((access & Opcodes.ACC_INTERFACE) != 0) {
            access |= Opcodes.ACC_ABSTRACT;
            access &= ~Opcodes.ACC_FINAL;
        }
        if ((access & Opcodes.ACC_ABSTRACT) != 0) {
            access &= ~Opcodes.ACC_FINAL;
        }
        return access;
    }

    static int fixInnerClass(int access) {
        if ((access & Opcodes.ACC_INTERFACE) != 0) {
            access |= Opcodes.ACC_ABSTRACT;
            access &= ~Opcodes.ACC_FINAL;
        }
        if ((access & Opcodes.ACC_ABSTRACT) != 0) {
            access &= ~Opcodes.ACC_FINAL;
        }
        return access;
    }

    static int fixField(int access) {
        return keepMostPermissiveVisibility(access);
    }

    static int fixMethod(int access) {
        access = keepMostPermissiveVisibility(access);
        if ((access & Opcodes.ACC_ABSTRACT) != 0) {
            access &= ~(Opcodes.ACC_FINAL | Opcodes.ACC_SYNCHRONIZED | Opcodes.ACC_NATIVE);
        }
        return access;
    }

    private static int keepMostPermissiveVisibility(int access) {
        int visMask = Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE;
        int vis = access & visMask;
        if (Integer.bitCount(vis) > 1) {
            access &= ~visMask;
            if ((vis & Opcodes.ACC_PUBLIC) != 0) {
                access |= Opcodes.ACC_PUBLIC;
            } else if ((vis & Opcodes.ACC_PROTECTED) != 0) {
                access |= Opcodes.ACC_PROTECTED;
            } else {
                access |= Opcodes.ACC_PRIVATE;
            }
        }
        return access;
    }
}

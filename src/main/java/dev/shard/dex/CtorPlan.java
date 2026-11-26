package dev.shard.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.AnalyzerAdapter;

/**
 * Repairs constructor calls that ART accepts but the JVM verifier rejects. R8 inlines trivial
 * constructors and may delete them, which leaves two shapes in DEX:
 *
 * <ul>
 *   <li>super call skipping a level: {@code Sub.<init>} runs {@code invokespecial Grandparent.<init>}
 *       on uninitialized {@code this}. The JVM only allows the direct superclass.
 *   <li>new-instance of a subclass initialised by an ancestor constructor: {@code new Sub;
 *       invokespecial Base.<init>}. The JVM requires {@code Sub.<init>}.
 * </ul>
 *
 * In both cases the call is retargeted (to the direct superclass, or to the instantiated class).
 * Public pass-through constructors {@code <init>(args){ super(args); }} are added to every APK
 * class on the chain that lacks the descriptor.
 */
final class CtorPlan {
  /** A constructor call in class {@code cls}: invokespecial owner.<init>desc, retargeted to {@code to}. */
  private record Fix(String cls, String owner, String desc, String to) {}

  private final Map<String, String> superOf = new HashMap<>();
  private final Map<String, Set<String>> ctors = new HashMap<>();
  private final Set<Fix> fixes = new HashSet<>();
  private final Map<String, List<String>> synth = new HashMap<>();
  private final Set<String> touched = new HashSet<>();

  int retargets() {
    return fixes.size();
  }

  int synthesized() {
    int n = 0;
    for (List<String> l : synth.values()) n += l.size();
    return n;
  }

  boolean touches(String cls) {
    return touched.contains(cls);
  }

  List<String> synthesizedFor(String cls) {
    return synth.getOrDefault(cls, List.of());
  }

  /** What an invokespecial {@code <init>} is being applied to. */
  private record Receiver(boolean uninitThis, String newType) {}

  private static Receiver receiver(AnalyzerAdapter a, String desc) {
    if (a.stack == null) return null;
    int argSlots = (Type.getArgumentsAndReturnSizes(desc) >> 2) - 1;
    int idx = a.stack.size() - argSlots - 1;
    if (idx < 0) return null;
    Object r = a.stack.get(idx);
    if (r == Opcodes.UNINITIALIZED_THIS) return new Receiver(true, null);
    if (r instanceof Label l && a.uninitializedTypes != null) {
      Object t = a.uninitializedTypes.get(l);
      if (t instanceof String s) return new Receiver(false, s);
    }
    return null;
  }

  /** The class a call should target, or null when it is already fine / not ours to fix. */
  private static String retargetFor(Receiver r, String cls, String sup, String owner) {
    if (r == null) return null;
    if (r.uninitThis()) {
      return owner.equals(cls) || owner.equals(sup) ? null : sup;
    }
    return owner.equals(r.newType()) ? null : r.newType();
  }

  static CtorPlan build(Map<String, byte[]> entries) {
    CtorPlan plan = new CtorPlan();
    List<Fix> candidates = new ArrayList<>();
    List<String[]> plainNews = new ArrayList<>(); // {owner, desc}
    for (Map.Entry<String, byte[]> e : entries.entrySet()) {
      if (!e.getKey().endsWith(".class")) continue;
      ClassReader cr;
      try {
        cr = new ClassReader(e.getValue());
      } catch (RuntimeException ex) {
        continue;
      }
      String cls = cr.getClassName();
      String sup = cr.getSuperName();
      plan.superOf.put(cls, sup);
      Set<String> own = plan.ctors.computeIfAbsent(cls, k -> new HashSet<>());
      cr.accept(new ClassVisitor(Opcodes.ASM9) {
        @Override
        public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
          if ("<init>".equals(name)) own.add(desc);
          if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) return null;
          return new AnalyzerAdapter(Opcodes.ASM9, cls, access, name, desc, null) {
            @Override
            public void visitMethodInsn(int op, String owner, String mName, String mDesc, boolean itf) {
              if (op == Opcodes.INVOKESPECIAL && "<init>".equals(mName)) {
                Receiver r = receiver(this, mDesc);
                String to = retargetFor(r, cls, sup, owner);
                if (to != null) {
                  candidates.add(new Fix(cls, owner, mDesc, to));
                } else if (r != null && !r.uninitThis()) {
                  plainNews.add(new String[] {owner, mDesc});
                }
              }
              super.visitMethodInsn(op, owner, mName, mDesc, itf);
            }
          };
        }
      }, ClassReader.EXPAND_FRAMES);
    }

    for (Fix f : candidates) {
      // Only repair when the original owner really is an ancestor of the new target.
      if (!plan.isAncestor(f.owner(), f.to())) continue;
      plan.fixes.add(f);
      plan.touched.add(f.cls());
      plan.ensure(f.to(), f.desc());
    }
    for (String[] n : plainNews) plan.ensure(n[0], n[1]);
    return plan;
  }

  private boolean isAncestor(String ancestor, String cls) {
    for (String s = superOf.get(cls); s != null; s = superOf.get(s)) {
      if (s.equals(ancestor)) return true;
    }
    return false;
  }

  /** Adds pass-through constructors from {@code cls} upwards until a class already has {@code desc}. */
  private void ensure(String cls, String desc) {
    String s = cls;
    while (s != null && ctors.containsKey(s) && !ctors.get(s).contains(desc)) {
      ctors.get(s).add(desc);
      synth.computeIfAbsent(s, k -> new ArrayList<>()).add(desc);
      touched.add(s);
      s = superOf.get(s);
    }
  }

  /** Wraps a method visitor so planned constructor calls are retargeted. */
  MethodVisitor retargetingVisitor(
      String cls, String superName, int access, String name, String desc, MethodVisitor next) {
    if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) return next;
    return new AnalyzerAdapter(Opcodes.ASM9, cls, access, name, desc, next) {
      @Override
      public void visitMethodInsn(int op, String owner, String mName, String mDesc, boolean itf) {
        if (op == Opcodes.INVOKESPECIAL && "<init>".equals(mName)) {
          String to = retargetFor(receiver(this, mDesc), cls, superName, owner);
          if (to != null && fixes.contains(new Fix(cls, owner, mDesc, to))) owner = to;
        }
        super.visitMethodInsn(op, owner, mName, mDesc, itf);
      }
    };
  }

  /** Emits {@code public <init>(args) { super(args); }}. */
  static void emitPassThrough(ClassVisitor cv, String superName, String desc) {
    MethodVisitor mv =
        cv.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC, "<init>", desc, null, null);
    mv.visitCode();
    mv.visitVarInsn(Opcodes.ALOAD, 0);
    int slot = 1;
    for (Type t : Type.getArgumentTypes(desc)) {
      mv.visitVarInsn(t.getOpcode(Opcodes.ILOAD), slot);
      slot += t.getSize();
    }
    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", desc, false);
    mv.visitInsn(Opcodes.RETURN);
    mv.visitMaxs(slot, slot);
    mv.visitEnd();
  }
}

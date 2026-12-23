package rustmap;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.function.Consumer;

/** Adds two calls to plain Minecraft while it loads. Touches no Minecraft class itself, so load order is unchanged. */
public final class Agent {
    private static final ClassDesc MAP = ClassDesc.of("rustmap.RustMap");
    private static final String DRAW_ARGS =
        "Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V";

    public static void premain(String args, Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] bytes) {
                if (name == null) return null;
                try {
                    return switch (name) {
                        case "net/minecraft/client/Minecraft" -> hook(loader, bytes, "tick", "()V",
                            code -> code.invokestatic(MAP, "tick", MethodTypeDesc.ofDescriptor("()V")));
                        case "net/minecraft/client/gui/Hud" -> hook(loader, bytes, "extractRenderState", "(" + DRAW_ARGS,
                            code -> code.aload(0).aload(1).aload(2).invokestatic(MAP, "draw",
                                MethodTypeDesc.ofDescriptor("(Lnet/minecraft/client/gui/Hud;" + DRAW_ARGS)));
                        default -> null;
                    };
                } catch (Throwable t) {
                    // Returning null loads the original class: the game runs, only without a map.
                    System.err.println("[Rust Minimap] could not hook " + name + ", wrong Minecraft version? " + t);
                    return null;
                }
            }
        });
    }

    /** Runs {@code call} just before every return of the method. */
    private static byte[] hook(ClassLoader loader, byte[] bytes, String method, String descriptor, Consumer<CodeBuilder> call) {
        var classFile = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(ClassHierarchyResolver.ofResourceParsing(loader)));
        var model = classFile.parse(bytes);
        if (model.methods().stream().noneMatch(m ->
                m.methodName().equalsString(method) && m.methodType().equalsString(descriptor)))
            throw new IllegalStateException("no method " + method);
        CodeTransform beforeReturn = (code, element) -> {
            if (element instanceof ReturnInstruction) call.accept(code);
            code.with(element);
        };
        return classFile.transformClass(model, ClassTransform.transformingMethodBodies(m ->
            m.methodName().equalsString(method) && m.methodType().equalsString(descriptor), beforeReturn));
    }
}

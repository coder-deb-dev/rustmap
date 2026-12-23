package rustmap;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** The Rust side of the map. Render thread only. Lives as long as the game, so nothing is freed. */
final class Native {
    private static final String DLL = "rustmap.dll";

    private final MethodHandle open, chunk, prune, waypoint, render;
    private final MemorySegment map;
    private final MemorySegment colors = Arena.global().allocate(JAVA_INT, 256);
    private final MemorySegment heights = Arena.global().allocate(JAVA_INT, 256);
    private final MemorySegment pixels;
    private final int size;

    Native(Path dir, int size) throws Throwable {
        // shortcut: only a Windows x64 library is bundled, build native/ for other systems when needed
        if (!System.getProperty("os.name").startsWith("Windows") || !System.getProperty("os.arch").equals("amd64"))
            throw new UnsupportedOperationException("Rust Minimap only supports 64-bit Windows");
        var lib = SymbolLookup.libraryLookup(extract(dir), Arena.global());
        this.size = size;
        pixels = Arena.global().allocate(JAVA_INT, (long) size * size);
        open = find(lib, "rm_open", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG));
        chunk = find(lib, "rm_chunk", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS));
        prune = find(lib, "rm_prune", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT));
        waypoint = find(lib, "rm_waypoint", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT));
        render = find(lib, "rm_render", FunctionDescriptor.ofVoid(
            ADDRESS, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_INT, ADDRESS));
        map = (MemorySegment) find(lib, "rm_new", FunctionDescriptor.of(ADDRESS)).invokeExact();
    }

    private static MethodHandle find(SymbolLookup lib, String name, FunctionDescriptor type) {
        return Linker.nativeLinker().downcallHandle(lib.findOrThrow(name), type);
    }

    private static Path extract(Path dir) throws IOException {
        byte[] bytes;
        try (var in = Native.class.getResourceAsStream("/native/" + DLL)) {
            if (in == null) throw new IOException(DLL + " is missing from the jar");
            bytes = in.readAllBytes();
        }
        var file = dir.resolve(DLL).toAbsolutePath();
        // Windows locks a loaded DLL, so a second game instance must reuse the file, not rewrite it.
        if (!Files.exists(file) || !Arrays.equals(Files.readAllBytes(file), bytes)) {
            Files.createDirectories(dir);
            Files.write(file, bytes);
        }
        return file;
    }

    boolean open(Path file) throws Throwable {
        try (var arena = Arena.ofConfined()) {
            var path = arena.allocateFrom(JAVA_BYTE, file.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
            return (int) open.invokeExact(map, path, path.byteSize()) == 0;
        }
    }

    void column(int index, int color, int height) {
        colors.setAtIndex(JAVA_INT, index, color);
        heights.setAtIndex(JAVA_INT, index, height);
    }

    /** Stores the 256 values set by {@link #column}. */
    void chunk(int cx, int cz) throws Throwable {
        chunk.invokeExact(map, cx, cz, colors, heights);
    }

    void prune(int cx, int cz) throws Throwable {
        prune.invokeExact(map, cx, cz);
    }

    /** 1 = added, 0 = removed, -1 = could not be saved. */
    int waypoint(int x, int z) throws Throwable {
        return (int) waypoint.invokeExact(map, x, z);
    }

    void render(double x, double z, double yaw, double blocksPerPixel) throws Throwable {
        render.invokeExact(map, x, z, yaw, blocksPerPixel, size, pixels);
    }

    /** ARGB pixel of the last render. */
    int pixel(int x, int y) {
        return pixels.getAtIndex(JAVA_INT, (long) y * size + x);
    }
}

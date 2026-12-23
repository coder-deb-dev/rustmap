package rustmap;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.logging.LogUtils;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** The Minecraft side of the map. {@link Agent} makes the game call tick and draw. */
public final class RustMap {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Identifier ID = Identifier.fromNamespaceAndPath("rustmap", "minimap");
    private static final int SIZE = 100;
    private static final int MARGIN = 5;
    private static final double[] ZOOMS = {1, 2, 0.5};
    /** Covers the corners of the rotated map at the widest zoom. */
    private static final int SCAN_RADIUS = 10;
    private static final int CHUNKS_PER_TICK = 10;

    private static final RustMap INSTANCE = new RustMap();

    private Native map;
    private DynamicTexture texture;
    private ClientLevel level;
    private int zoom;
    private int scanIndex;
    private boolean failed, zoomHeld, waypointHeld;

    public static void tick() {
        INSTANCE.update();
    }

    public static void draw(Hud hud, GuiGraphicsExtractor gui, DeltaTracker delta) {
        if (!hud.isHidden()) INSTANCE.render(gui, delta);
    }

    private void update() {
        var mc = Minecraft.getInstance();
        if (failed || mc.level == null || mc.player == null) return;
        try {
            if (map == null) map = new Native(dir(mc), SIZE);
            if (level != mc.level) {
                level = mc.level;
                scanIndex = 0;
                if (!map.open(waypointFile(mc)))
                    mc.player.sendSystemMessage(Component.literal(
                        "Rust Minimap could not read this world's waypoint file, so waypoints are off. The file was left unchanged."));
            }
            boolean typing = mc.gui.screen() != null;
            boolean zoomDown = !typing && InputConstants.isKeyDown(InputConstants.KEY_Z);
            boolean waypointDown = !typing && InputConstants.isKeyDown(InputConstants.KEY_B)
                && !InputConstants.isKeyDown(InputConstants.KEY_F3); // F3+B shows hitboxes
            if (zoomDown && !zoomHeld) zoom = (zoom + 1) % ZOOMS.length;
            if (waypointDown && !waypointHeld) {
                var result = switch (map.waypoint(mc.player.getBlockX(), mc.player.getBlockZ())) {
                    case 1 -> "Waypoint added";
                    case 0 -> "Waypoint removed";
                    default -> "Waypoint could not be saved";
                };
                mc.player.sendOverlayMessage(Component.literal(result));
            }
            zoomHeld = zoomDown;
            waypointHeld = waypointDown;
            scan(mc.player.blockPosition());
        } catch (Throwable t) {
            fail(t);
        }
    }

    /** Re-reads a few chunks each tick, so the whole area refreshes about every two seconds. */
    private void scan(BlockPos player) throws Throwable {
        int width = SCAN_RADIUS * 2 + 1;
        int px = player.getX() >> 4, pz = player.getZ() >> 4;
        for (int i = 0; i < CHUNKS_PER_TICK; i++) {
            if (scanIndex == 0) map.prune(px, pz);
            int cx = px - SCAN_RADIUS + scanIndex % width, cz = pz - SCAN_RADIUS + scanIndex / width;
            scanIndex = (scanIndex + 1) % (width * width);
            LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
            if (chunk != null && !chunk.isEmpty()) scan(chunk, cx, cz, player.getY());
        }
    }

    private void scan(LevelChunk chunk, int cx, int cz, int playerY) throws Throwable {
        // shortcut: under a bedrock roof this looks down from the player, a real cave mode needs flood fill
        boolean roof = level.dimensionType().hasCeiling();
        var pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            int x = i & 15, z = i >> 4;
            int y = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
            if (roof) y = Math.min(y, playerY + 1);
            int color = 0;
            // Glass and similar blocks have no map colour, so look through them.
            for (; y >= level.getMinY(); y--) {
                pos.set((cx << 4) + x, y, (cz << 4) + z);
                color = chunk.getBlockState(pos).getMapColor(level, pos).col;
                if (color != 0) break;
            }
            map.column(i, color, y);
        }
        map.chunk(cx, cz);
    }

    private void render(GuiGraphicsExtractor gui, DeltaTracker delta) {
        var mc = Minecraft.getInstance();
        if (failed || map == null || mc.player == null || level != mc.level || mc.getDebugOverlay().showDebugScreen()) return;
        try {
            if (texture == null) {
                texture = new DynamicTexture("rustmap", SIZE, SIZE, false);
                mc.getTextureManager().register(ID, texture);
            }
            float partial = delta.getGameTimeDeltaPartialTick(false);
            var at = mc.player.getPosition(partial);
            map.render(at.x, at.z, mc.player.getViewYRot(partial), ZOOMS[zoom]);
            var image = texture.getPixels();
            for (int y = 0; y < SIZE; y++)
                for (int x = 0; x < SIZE; x++)
                    image.setPixel(x, y, map.pixel(x, y));
            texture.upload();
            gui.blit(RenderPipelines.GUI_TEXTURED, ID, MARGIN, MARGIN, 0, 0, SIZE, SIZE, SIZE, SIZE);
        } catch (Throwable t) {
            fail(t);
        }
    }

    /** A broken map must not take the game down with it. */
    private void fail(Throwable t) {
        failed = true;
        LOGGER.error("Rust Minimap has been turned off", t);
    }

    private static Path dir(Minecraft mc) {
        return mc.gameDirectory.toPath().resolve("rustmap");
    }

    private static Path waypointFile(Minecraft mc) {
        var local = mc.getSingleplayerServer();
        var remote = mc.getCurrentServer();
        String world = local != null
            ? "local_" + local.getWorldPath(LevelResource.ROOT).normalize().getFileName()
            : "server_" + (remote != null ? remote.ip : "unknown");
        return dir(mc).resolve("waypoints").resolve(encode(world))
            .resolve(encode(mc.level.dimension().identifier().toString()) + ".txt");
    }

    /** Safe as a file name, and different names stay different. */
    private static String encode(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("*", "%2A");
    }
}

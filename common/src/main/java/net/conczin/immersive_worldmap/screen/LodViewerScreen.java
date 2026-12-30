package net.conczin.immersive_worldmap.screen;

import com.mojang.blaze3d.platform.InputConstants;
import net.conczin.immersive_worldmap.ImmersiveWorldmap;
import net.conczin.immersive_worldmap.ImmersiveWorldmapClient;
import net.conczin.immersive_worldmap.config.Config;
import net.conczin.immersive_worldmap.debug.MapDebug;
import net.conczin.immersive_worldmap.lod.ChunkLodProcessor;
import net.conczin.immersive_worldmap.renderer.LodChunkMeshManager;
import net.conczin.immersive_worldmap.renderer.LodChunkPageManager;
import net.conczin.immersive_worldmap.renderer.LodChunkVisibilitySelector;
import net.conczin.immersive_worldmap.renderer.MapMemoryTracker;
import net.conczin.immersive_worldmap.settings.SharedSettings;
import net.conczin.immersive_worldmap.util.TickLruCache;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.conczin.immersive_worldmap.mixin.GuiGraphicsExtractorAccessor;
import net.conczin.immersive_worldmap.renderer.LodMapRenderState;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.PlayerFaceExtractor;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.entity.player.AvatarRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.entity.player.PlayerModelPart;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import com.mojang.blaze3d.platform.InputConstants;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class LodViewerScreen extends Screen {
    private static final Identifier PLAYER_FACING_ARROW = ImmersiveWorldmap.locate("textures/gui/player_facing_arrow.png");
    private static final Identifier KEYBINDS_ICON = ImmersiveWorldmap.locate("keybinds");
    private static final Identifier CLOSE_ICON = ImmersiveWorldmap.locate("close");

    private static final int ICON_SIZE = 14;
    private static final int BUTTON_MARGIN = 12;
    private static final int PLAYER_MARKER_SIZE = 16;
    private static final int OVERLAY_PADDING = 4;
    private static final int MAX_CAVE_AIR_BLOCKS = 64;
    private static final float DEFAULT_YAW = 135f;
    private static final float OPENING_DURATION_SECONDS = 0.6f;

    private static boolean playerFacingYaw;

    private final Minecraft minecraft;
    private String dimension;
    private final Camera3D camera = new Camera3D();
    private float surfaceY;
    private long openingStartNanos;

    private final Set<Integer> heldKeys = new HashSet<>();

    private Button closeButton;
    private Button keybindsButton;
    private List<FormattedCharSequence> debugHintLines;
    private long cacheTextRevision = -1;
    private List<FormattedCharSequence> cacheLines = List.of();

    public LodViewerScreen() {
        super(Component.translatable("screen.immersive_worldmap.title"));

        this.minecraft = Minecraft.getInstance();

        boolean previousCaveView = SharedSettings.caveView;
        int previousBaselineY = SharedSettings.caveViewBaselineY;
        int previousWallHeight = SharedSettings.caveViewWallHeight;

        loadState();

        if (previousCaveView != SharedSettings.caveView
            || (SharedSettings.caveView && (previousBaselineY != SharedSettings.caveViewBaselineY || previousWallHeight != SharedSettings.caveViewWallHeight))) {
            clearMeshes();
        }
    }

    @Override
    protected void init() {
        super.init();

        debugHintLines = null;
        cacheLines = List.of();
        cacheTextRevision = -1;

        // Drawn manually after the terrain pass, so they are only registered for input.
        Component closeLabel = Component.translatable("screen.immersive_worldmap.close");
        closeButton = addWidget(SpriteIconButton.builder(closeLabel, button -> onClose(), true)
                .size(20, 20).sprite(CLOSE_ICON, ICON_SIZE, ICON_SIZE).build());
        closeButton.setTooltip(Tooltip.create(closeLabel));
        closeButton.setPosition(width - BUTTON_MARGIN - 20, BUTTON_MARGIN);

        Component keybindsLabel = Component.translatable("screen.immersive_worldmap.keybinds.title");
        keybindsButton = addWidget(SpriteIconButton.builder(keybindsLabel, button -> minecraft.gui.setScreen(new MapKeybindsScreen(this)), true)
                .size(20, 20).sprite(KEYBINDS_ICON, ICON_SIZE, ICON_SIZE).build());
        keybindsButton.setTooltip(Tooltip.create(keybindsLabel));
        keybindsButton.setPosition(BUTTON_MARGIN, height - BUTTON_MARGIN - 20);
    }

    private void loadState() {
        if (minecraft.player == null || minecraft.level == null) {
            return;
        }

        dimension = minecraft.level.dimension().identifier().toString();
        camera.setTarget((float) minecraft.player.getX(),
                (float) (minecraft.player.getY() - minecraft.level.getMinY()),
                (float) minecraft.player.getZ());
        SharedSettings.caveViewBaselineY = (int) Math.floor(minecraft.player.getY()) - minecraft.level.getMinY();

        BlockPos.MutableBlockPos aboveHead = new BlockPos.MutableBlockPos(minecraft.player.getBlockX(),
                (int) Math.ceil(minecraft.player.getBoundingBox().maxY), minecraft.player.getBlockZ());
        int airBlocks = 0;
        while (airBlocks < MAX_CAVE_AIR_BLOCKS && !minecraft.level.isOutsideBuildHeight(aboveHead) && minecraft.level.getBlockState(aboveHead).isAir()) {
            airBlocks++;
            aboveHead.move(0, 1, 0);
        }
        SharedSettings.caveViewWallHeight = airBlocks;

        SharedSettings.caveView = false;
        boolean detectCaves = Config.getInstance().isCaveViewEnabled() && Config.getInstance().autoCaveView;
        for (; detectCaves && aboveHead.getY() < minecraft.level.getMaxY(); aboveHead.move(0, 1, 0)) {
            BlockState state = minecraft.level.getBlockState(aboveHead);
            if (!state.getCollisionShape(minecraft.level, aboveHead).isEmpty() && !(state.getBlock() instanceof LeavesBlock)) {
                SharedSettings.caveView = true;
                break;
            }
        }

        surfaceY = SharedSettings.caveView ? camera.getSmoothTargetY() : Math.min(camera.getSmoothTargetY(),
                minecraft.level.getHeight(Heightmap.Types.WORLD_SURFACE, minecraft.player.getBlockX(), minecraft.player.getBlockZ())
                - minecraft.level.getMinY());

        camera.setZoom(SharedSettings.caveView ? 150f : 200f);
        camera.snapRotation(playerFacingYaw ? -minecraft.player.getYRot() : DEFAULT_YAW, SharedSettings.caveView ? -60 : -45f);
    }

    private void clearMeshes() {
        LodChunkVisibilitySelector.reset();
        LodChunkMeshManager.INSTANCE.clear();
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        return super.mouseClicked(event, doubleClick) || camera.mouseClicked(event.x(), event.y(), event.button());
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        return camera.mouseReleased(event.button()) || super.mouseReleased(event);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (camera.mouseDragged(event.x(), event.y(), event.button(), width, height)) {
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (camera.mouseScrolled(scrollY)) {
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int keyCode = event.key();
        if (ImmersiveWorldmapClient.MAP_VIEWER_KEY.matches(event)) {
            onClose();
            return true;
        }

        if (keyCode == InputConstants.KEY_F1) {
            if (heldKeys.add(keyCode)) {
                minecraft.gui.hud.toggle();
            }
            return true;
        }

        if (keyCode == InputConstants.KEY_F3) {
            if (heldKeys.add(keyCode)) {
                minecraft.debugEntries.toggleDebugOverlay();
            }
            return true;
        }

        // Debug-only actions, gated behind the F3 overlay.
        if (minecraft.debugEntries.isOverlayVisible()) {
            if (keyCode == InputConstants.KEY_F6) {
                MapDebug.clearDimensionLods(dimension);
                return true;
            }
            if (keyCode == InputConstants.KEY_F7) {
                MapDebug.clearGeneratedLods(dimension);
                return true;
            }
            if (keyCode == InputConstants.KEY_F8) {
                if (heldKeys.add(keyCode)) {
                    MapDebug.reprocessGeneratedChunks();
                }
                return true;
            }
        }

        InputConstants.Key key = InputConstants.getKey(event);
        if (MapKeybind.TOGGLE_CAVE_VIEW.matches(key) && Config.getInstance().isCaveViewEnabled()) {
            if (heldKeys.add(keyCode)) {
                SharedSettings.caveView = !SharedSettings.caveView;
                clearMeshes();
            }
            return true;
        }

        if (MapKeybind.ALIGN_VIEW.matches(key)) {
            if (heldKeys.add(keyCode)) {
                playerFacingYaw = !playerFacingYaw;
                if (minecraft.player != null) {
                    camera.setRotation(playerFacingYaw ? -minecraft.player.getYRot() : DEFAULT_YAW, camera.getSmoothPitch());
                }
            }
            return true;
        }

        if (camera.keyPressed(key)) {
            return true;
        }

        return super.keyPressed(event);
    }

    @Override
    public boolean keyReleased(KeyEvent event) {
        heldKeys.remove(event.key());

        if (camera.keyReleased(InputConstants.getKey(event))) {
            return true;
        }

        return super.keyReleased(event);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        int side = (int) Math.ceil(Math.hypot(width, height));
        g.blit(MapBackgroundTexture.get(), (width - side) / 2, (height - side) / 2,
                (width - side) / 2 + side, (height - side) / 2 + side, 0f, 1f, 0f, 1f);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        if (minecraft.level == null || minecraft.player == null) {
            onClose();
            return;
        }
        if (!minecraft.level.dimension().identifier().toString().equals(dimension)) {
            loadState();
            clearMeshes();
        }
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);

        long now = System.nanoTime();
        if (openingStartNanos == 0) {
            openingStartNanos = now;
        }
        float openingProgress = Config.getInstance().openingAnimation
                ? Math.min((now - openingStartNanos) / (OPENING_DURATION_SECONDS * 1_000_000_000f), 1f) : 1f;
        float openingBonus = 1f - openingProgress * openingProgress * (3f - 2f * openingProgress);

        camera.tick();
        TickLruCache.tick();

        float zoom = camera.getSmoothZoom() * (1f + 0.3f * openingBonus);
        float yawDegrees = camera.getSmoothYaw() + 10f * openingBonus;
        Matrix4f mv, proj;
        LodChunkVisibilitySelector.RenderRange renderRange;
        {
            float pitchDegrees = camera.getSmoothPitch() - 10f * openingBonus;
            float yaw = (float) Math.toRadians(yawDegrees);
            float pitch = (float) Math.toRadians(pitchDegrees);
            float targetX = camera.getSmoothTargetX();
            float targetY = camera.getSmoothTargetY();
            float targetZ = camera.getSmoothTargetZ();
            renderRange = LodChunkVisibilitySelector.renderRange(zoom, pitchDegrees, Math.max(0, targetY - surfaceY));

            float eyeX = targetX - (float) (Math.sin(yaw) * Math.cos(pitch)) * zoom;
            float eyeY = targetY - (float) (Math.sin(pitch)) * zoom;
            float eyeZ = targetZ - (float) (Math.cos(yaw) * Math.cos(pitch)) * zoom;

            mv = new Matrix4f().lookAt(eyeX, eyeY, eyeZ, targetX, targetY, targetZ, 0, 1, 0);
            // Reversed-Z like vanilla since 26.2: far and near are swapped to match the GREATER_THAN_OR_EQUAL depth test.
            proj = new Matrix4f().setPerspective((float) Math.toRadians(60.0), (float) width / height,
                    Math.max(zoom * 10f, renderRange.end() * 2f), zoom * 0.1f, RenderSystem.getDevice().getDeviceInfo().isZZeroToOne());

            LodChunkVisibilitySelector.get().update(dimension, minecraft.level.getHeight(), targetX, targetY, targetZ,
                    yawDegrees, pitchDegrees, zoom, (float) width / height, renderRange.end());
        }

        // The terrain is drawn into its own texture once the GUI is rendered, then blitted here.
        ((GuiGraphicsExtractorAccessor) graphics).immersive_worldmap$getGuiRenderState().addPicturesInPictureState(
                new LodMapRenderState(LodChunkVisibilitySelector.get().selection(), mv, proj,
                        camera.getSmoothTargetX(), camera.getSmoothTargetZ(), renderRange, width, height));
        graphics.nextStratum();

        renderPlayers(graphics, mv, proj);

        boolean showHud = !minecraft.gui.hud.isHidden();
        closeButton.visible = closeButton.active = showHud;
        keybindsButton.visible = keybindsButton.active = showHud;
        if (showHud) {
            drawDebug(graphics, yawDegrees);
            closeButton.extractRenderState(graphics, mouseX, mouseY, partialTick);
            keybindsButton.extractRenderState(graphics, mouseX, mouseY, partialTick);
        }

        int fadeAlpha = Math.round(openingBonus * 255f);
        if (fadeAlpha > 0) {
            graphics.fill(0, 0, this.width, this.height, fadeAlpha << 24);
        }
    }

    private void drawDebug(GuiGraphicsExtractor graphics, float yawDegrees) {
        boolean debug = minecraft.debugEntries.isOverlayVisible();
        if (debug) {
            int tasks = ChunkLodProcessor.getPendingTaskCount() + LodChunkPageManager.INSTANCE.getPendingTaskCount();
            drawOverlay(graphics, Component.translatable("screen.immersive_worldmap.tasks", tasks).getVisualOrderText(), 20);
            if (cacheTextRevision != MapMemoryTracker.revision()) {
                var cacheText = Component.translatable("screen.immersive_worldmap.cache.colors", MapMemoryTracker.colorCacheSize())
                        .append(" | ").append(Component.translatable("screen.immersive_worldmap.cache.cpu",
                                MapMemoryTracker.cpuCacheSize(), MapMemoryTracker.cpuCacheBudget()))
                        .append(" | ").append(Component.translatable("screen.immersive_worldmap.cache.pages",
                                MapMemoryTracker.pageGpuSize(), MapMemoryTracker.pageRamSize()))
                        .append(" | ").append(Component.translatable("screen.immersive_worldmap.cache.recording", MapMemoryTracker.recordingQueueSize()));
                cacheLines = font.split(cacheText, Math.max(1, width - 40));
                cacheTextRevision = MapMemoryTracker.revision();
            }

            int cacheY = 20 + font.lineHeight + OVERLAY_PADDING * 2 + 2;
            for (FormattedCharSequence line : cacheLines) {
                drawOverlay(graphics, line, cacheY);
                cacheY += font.lineHeight + OVERLAY_PADDING * 2 + 2;
            }

            List<FormattedCharSequence> hints = debugHints();
            int hintY = height - 20 - (hints.size() - 1) * (font.lineHeight + OVERLAY_PADDING * 2 + 2);
            for (FormattedCharSequence line : hints) {
                drawOverlay(graphics, line, hintY);
                hintY += font.lineHeight + OVERLAY_PADDING * 2 + 2;
            }
        }

        MapCompass.render(graphics, font, yawDegrees, width, height);
    }

    private List<FormattedCharSequence> debugHints() {
        if (debugHintLines == null) {
            var text = Component.translatable("screen.immersive_worldmap.clear_dimension")
                    .append("   ").append(Component.translatable("screen.immersive_worldmap.clear_generated"))
                    .append("   ").append(Component.translatable("screen.immersive_worldmap.reprocess_generated"));
            debugHintLines = font.split(text, Math.max(1, width - 80));
        }
        return debugHintLines;
    }

    private void drawOverlay(GuiGraphicsExtractor graphics, FormattedCharSequence text, int y) {
        int x = 20;
        graphics.fill(x - OVERLAY_PADDING, y - OVERLAY_PADDING,
                x + this.font.width(text) + OVERLAY_PADDING, y + this.font.lineHeight + OVERLAY_PADDING,
                0x80000000);
        graphics.text(this.font, text, x, y, 0xFFFFFFFF);
    }

    private void renderPlayers(GuiGraphicsExtractor graphics, Matrix4f mv, Matrix4f proj) {
        if (minecraft.level == null || !minecraft.level.dimension().identifier().toString().equals(dimension)) {
            return;
        }

        Matrix4f viewProjection = new Matrix4f(proj).mul(mv);
        Vector4f position = new Vector4f();
        Vector4f facing = new Vector4f();
        for (AbstractClientPlayer player : minecraft.level.players()) {
            float partialTick = minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(!minecraft.level.tickRateManager().isEntityFrozen(player));
            Vec3 worldPosition = player.getPosition(partialTick);
            position.set((float) worldPosition.x,
                    (float) (worldPosition.y - minecraft.level.getMinY()),
                    (float) worldPosition.z, 1f);
            viewProjection.transform(position);

            // Clip before dividing so players behind the camera cannot appear on the map.
            if (position.w <= 0f || Math.abs(position.x) > position.w
                || Math.abs(position.y) > position.w || Math.abs(position.z) > position.w) {
                continue;
            }

            float x = (position.x / position.w + 1f) * width * 0.5f - PLAYER_MARKER_SIZE / 2f;
            float y = (1f - position.y / position.w) * height * 0.5f - PLAYER_MARKER_SIZE / 2f;
            graphics.pose().pushMatrix();
            try {
                graphics.pose().translate(x, y);
                graphics.fill(-1, -1, PLAYER_MARKER_SIZE + 1, PLAYER_MARKER_SIZE + 1, 0xFF000000);
                PlayerFaceExtractor.extractRenderState(graphics, player.getSkin().body().texturePath(), 0, 0, PLAYER_MARKER_SIZE,
                        player.isModelPartShown(PlayerModelPart.HAT), AvatarRenderer.isPlayerUpsideDown(player), -1);

                // Projected pointing arrow thingy
                float playerYaw = (float) Math.toRadians(player.getViewYRot(partialTick));
                facing.set(-(float) Math.sin(playerYaw), 0f, (float) Math.cos(playerYaw), 0f);
                viewProjection.transform(facing);
                float directionX = (facing.x * position.w - position.x * facing.w) * width;
                float directionY = -(facing.y * position.w - position.y * facing.w) * height;
                drawPlayerFacingArrow(graphics, directionX, directionY);
            } finally {
                graphics.pose().popMatrix();
            }
        }
    }

    private void drawPlayerFacingArrow(GuiGraphicsExtractor graphics, float directionX, float directionY) {
        float length = (float) Math.hypot(directionX, directionY);
        if (length == 0f) return;
        directionX /= length;
        directionY /= length;

        float center = PLAYER_MARKER_SIZE / 2f;
        float offset = center + 7f;
        graphics.pose().pushMatrix();
        graphics.pose().translate(center + directionX * offset, center + directionY * offset);
        graphics.pose().rotate((float) Math.atan2(directionX, -directionY));
        graphics.blit(RenderPipelines.GUI_TEXTURED, PLAYER_FACING_ARROW, -4, -3, 0f, 0f, 9, 6, 9, 6);
        graphics.pose().popMatrix();
    }

    @Override
    public void added() {
        super.added();
        ImmersiveWorldmapClient.onMapOpened();
    }

    @Override
    public void removed() {
        heldKeys.clear();
        camera.clearInputs();
        ImmersiveWorldmapClient.onMapClosed();
        super.removed();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}

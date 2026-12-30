package net.conczin.immersive_worldmap.renderer;

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.vertex.*;
import net.conczin.immersive_worldmap.config.Config;
import net.conczin.immersive_worldmap.lod.ChunkLodProcessor;
import net.conczin.immersive_worldmap.lod.LodChunkData;
import net.conczin.immersive_worldmap.settings.SharedSettings;
import net.conczin.immersive_worldmap.util.ColorManager;
import net.conczin.immersive_worldmap.util.PooledBytes;
import net.conczin.immersive_worldmap.util.ByteBufferBuilderPool;
import net.conczin.immersive_worldmap.util.ThreadPoolUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Renders LOD chunk data as a mesh.
 */
public class LodChunkMeshBuilder {
    private static final PooledBytes EMPTY = PooledBytes.wrap(new byte[0]);

    // Slack kept below the floor, so a sloping surface is never cut into
    private static final int FLOOR_BUFFER = 8;

    // Brightness multiplier of the top face at the cave view slice.
    private static final float CAVE_TOP_BRIGHTNESS = 0.33F;

    /**
     * Builds a mesh from chunk coordinates.
     * Fetches LOD data in the background thread to avoid IO spikes.
     *
     * @param chunkX    chunk X coordinate
     * @param chunkZ    chunk Z coordinate
     * @param dimension dimension identifier
     * @param lod       LOD level
     * @return CompletableFuture containing the built vertex data
     */
    public static CompletableFuture<PooledBytes> buildMeshAsync(int chunkX, int chunkZ, String dimension, int lod) {
        CompletableFuture<LodChunkData> center = ChunkLodProcessor.getLodChunkDataAsync(chunkX, chunkZ, dimension, lod);
        return ThreadPoolUtil.failOnError(center.thenCompose(centerData -> {
            if (centerData.empty()) {
                return CompletableFuture.completedFuture(EMPTY);
            }

            List<CompletableFuture<LodChunkData>> chunks = new ArrayList<>(9);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    chunks.add(dx == 0 && dz == 0 ? center : ChunkLodProcessor.getLodChunkDataAsync(chunkX + dx, chunkZ + dz, dimension, lod));
                }
            }
            return CompletableFuture.allOf(chunks.toArray(CompletableFuture[]::new)).thenCompose(ignored ->
                    ChunkLodProcessor.EXECUTOR.submit(lod, new ChunkLodProcessor.CacheKey(chunkX, chunkZ, dimension, lod),
                            () -> buildMesh(new ChunkNeighborhood(chunks.stream().map(CompletableFuture::join)
                                    .toArray(LodChunkData[]::new), null), lod)));
        }));
    }

    @SuppressWarnings("DuplicatedCode")
    private static PooledBytes buildMesh(ChunkNeighborhood neighbors, int lod) {
        LodChunkData center = neighbors.center();
        if (center.empty()) return EMPTY;

        if (SharedSettings.caveView) {
            // Scale both heights from world blocks to LOD blocks.
            int baseline = Math.clamp(Math.floorDiv(SharedSettings.caveViewBaselineY, 1 << lod), 0, Math.max(0, center.getHeight() - 1));
            int limit = Math.clamp(Math.floorDiv(SharedSettings.caveViewBaselineY + SharedSettings.caveViewWallHeight, 1 << lod),
                    0, Math.max(0, center.getHeight() - 1));
            neighbors = neighbors.withSlice(new CaveSlice(neighbors, baseline, limit, Config.getInstance().surfaceOnly));
        }

        CaveSlice slice = neighbors.slice();

        // Shared corner floors keep the pruned underside continuous across chunk borders.
        boolean surfaceOnly = Config.getInstance().surfaceOnly;
        int s00 = surfaceAt(neighbors, -1, -1, surfaceOnly);
        int s10 = surfaceAt(neighbors, 0, -1, surfaceOnly);
        int s20 = surfaceAt(neighbors, 1, -1, surfaceOnly);
        int s01 = surfaceAt(neighbors, -1, 0, surfaceOnly);
        int s11 = surfaceAt(neighbors, 0, 0, surfaceOnly);
        int s21 = surfaceAt(neighbors, 1, 0, surfaceOnly);
        int s02 = surfaceAt(neighbors, -1, 1, surfaceOnly);
        int s12 = surfaceAt(neighbors, 0, 1, surfaceOnly);
        int s22 = surfaceAt(neighbors, 1, 1, surfaceOnly);

        int c00 = min4(s00, s10, s01, s11);
        int c10 = min4(s10, s20, s11, s21);
        int c01 = min4(s01, s11, s02, s12);
        int c11 = min4(s11, s21, s12, s22);

        int floorBuffer = Math.max(1, FLOOR_BUFFER >> lod);

        ByteBufferBuilder buffer = ByteBufferBuilderPool.acquire();
        try {
            BufferBuilder builder = new BufferBuilder(buffer, PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION_COLOR);
            VertexWriter writer = new VertexWriter(builder,
                    Math.floorMod(center.chunkX(), LodChunkPageManager.PAGE_SIZE) * 16,
                    Math.floorMod(center.chunkZ(), LodChunkPageManager.PAGE_SIZE) * 16);

            int height = center.getHeight();

            // Different shading for each face direction
            float sideBrightness = 0.8F;
            float sideEWBrightness = 0.72F; // 0.8 * 0.9
            boolean hasFaces = false;

            for (int x = 0; x < 16; x++) {
                float u = x / 15f;
                float northFloor = c00 + (c10 - c00) * u;
                float southFloor = c01 + (c11 - c01) * u;
                for (int z = 0; z < 16; z++) {
                    int floor = Math.max(0, (int) (northFloor + (southFloor - northFloor) * (z / 15f)) - floorBuffer);
                    int cut = slice == null ? height - 1 : Math.min(height - 1, slice.centerCut(x, z));

                    for (int y = floor; y <= cut; y++) {
                        byte blockColorId = center.getBlock(x, y, z);
                        if (blockColorId == 0) {
                            continue; // Skip air blocks (MapColor.NONE has id 0)
                        }

                        boolean top = neighbors.isAir(x, y + 1, z);
                        boolean north = neighbors.isAir(x, y, z - 1);
                        boolean south = neighbors.isAir(x, y, z + 1);
                        boolean west = neighbors.isAir(x - 1, y, z);
                        boolean east = neighbors.isAir(x + 1, y, z);
                        if (!top && !north && !south && !west && !east) continue;

                        int[] color = ColorManager.byteToRGB(blockColorId);
                        int r = color[0];
                        int g = color[1];
                        int b = color[2];

                        // Add noise
                        int noise = positionNoise(
                                (center.chunkX() * 16 + x) << lod,
                                y << lod,
                                (center.chunkZ() * 16 + z) << lod
                        );
                        r = Math.clamp(r + noise, 0, 255);
                        g = Math.clamp(g + noise, 0, 255);
                        b = Math.clamp(b + noise, 0, 255);

                        float topMul = (slice != null && y == cut && center.getBlock(x, y + 1, z) != 0)
                                ? CAVE_TOP_BRIGHTNESS : 1.0F;

                        // Pre-calculate brightness-adjusted colors for each face direction
                        float rTop = r * topMul;
                        float gTop = g * topMul;
                        float bTop = b * topMul;

                        float rSide = r * sideBrightness;
                        float gSide = g * sideBrightness;
                        float bSide = b * sideBrightness;

                        float rSideEW = r * sideEWBrightness;
                        float gSideEW = g * sideEWBrightness;
                        float bSideEW = b * sideEWBrightness;

                        int x1 = x + 1;
                        int y1 = y + 1;
                        int z1 = z + 1;

                        // Top face (Y+)
                        if (top) {
                            hasFaces = true;

                            // Each edge cell contributes to two corners of the face.
                            boolean sideWest = !neighbors.isAir(x - 1, y + 1, z);
                            boolean sideEast = !neighbors.isAir(x + 1, y + 1, z);
                            boolean sideNorth = !neighbors.isAir(x, y + 1, z - 1);
                            boolean sideSouth = !neighbors.isAir(x, y + 1, z + 1);

                            float ao00 = vertexAO(neighbors, sideWest, sideNorth, x - 1, y + 1, z - 1);
                            float ao10 = vertexAO(neighbors, sideEast, sideNorth, x + 1, y + 1, z - 1);
                            float ao11 = vertexAO(neighbors, sideEast, sideSouth, x + 1, y + 1, z + 1);
                            float ao01 = vertexAO(neighbors, sideWest, sideSouth, x - 1, y + 1, z + 1);

                            if (ao00 + ao11 > ao01 + ao10) {
                                v(writer, x, y1, z, rTop, gTop, bTop, ao00);
                                v(writer, x, y1, z1, rTop, gTop, bTop, ao01);
                                v(writer, x1, y1, z1, rTop, gTop, bTop, ao11);
                                v(writer, x1, y1, z, rTop, gTop, bTop, ao10);
                            } else {
                                v(writer, x, y1, z1, rTop, gTop, bTop, ao01);
                                v(writer, x1, y1, z1, rTop, gTop, bTop, ao11);
                                v(writer, x1, y1, z, rTop, gTop, bTop, ao10);
                                v(writer, x, y1, z, rTop, gTop, bTop, ao00);
                            }
                        }

                        // North face (Z-)
                        if (north) {
                            hasFaces = true;

                            boolean sideWest = !neighbors.isAir(x - 1, y, z - 1);
                            boolean sideEast = !neighbors.isAir(x + 1, y, z - 1);
                            boolean sideDown = !neighbors.isAir(x, y - 1, z - 1);
                            boolean sideUp = !neighbors.isAir(x, y + 1, z - 1);

                            float ao00 = vertexAO(neighbors, sideWest, sideDown, x - 1, y - 1, z - 1);
                            float ao10 = vertexAO(neighbors, sideEast, sideDown, x + 1, y - 1, z - 1);
                            float ao11 = vertexAO(neighbors, sideEast, sideUp, x + 1, y + 1, z - 1);
                            float ao01 = vertexAO(neighbors, sideWest, sideUp, x - 1, y + 1, z - 1);

                            if (ao00 + ao11 > ao01 + ao10) {
                                v(writer, x, y, z, rSide, gSide, bSide, ao00);
                                v(writer, x, y1, z, rSide, gSide, bSide, ao01);
                                v(writer, x1, y1, z, rSide, gSide, bSide, ao11);
                                v(writer, x1, y, z, rSide, gSide, bSide, ao10);
                            } else {
                                v(writer, x, y1, z, rSide, gSide, bSide, ao01);
                                v(writer, x1, y1, z, rSide, gSide, bSide, ao11);
                                v(writer, x1, y, z, rSide, gSide, bSide, ao10);
                                v(writer, x, y, z, rSide, gSide, bSide, ao00);
                            }
                        }

                        // South face (Z+)
                        if (south) {
                            hasFaces = true;

                            boolean sideWest = !neighbors.isAir(x - 1, y, z + 1);
                            boolean sideEast = !neighbors.isAir(x + 1, y, z + 1);
                            boolean sideDown = !neighbors.isAir(x, y - 1, z + 1);
                            boolean sideUp = !neighbors.isAir(x, y + 1, z + 1);

                            float ao00 = vertexAO(neighbors, sideWest, sideDown, x - 1, y - 1, z + 1);
                            float ao10 = vertexAO(neighbors, sideEast, sideDown, x + 1, y - 1, z + 1);
                            float ao11 = vertexAO(neighbors, sideEast, sideUp, x + 1, y + 1, z + 1);
                            float ao01 = vertexAO(neighbors, sideWest, sideUp, x - 1, y + 1, z + 1);

                            if (ao00 + ao11 > ao01 + ao10) {
                                v(writer, x, y, z1, rSide, gSide, bSide, ao00);
                                v(writer, x1, y, z1, rSide, gSide, bSide, ao10);
                                v(writer, x1, y1, z1, rSide, gSide, bSide, ao11);
                                v(writer, x, y1, z1, rSide, gSide, bSide, ao01);
                            } else {
                                v(writer, x1, y, z1, rSide, gSide, bSide, ao10);
                                v(writer, x1, y1, z1, rSide, gSide, bSide, ao11);
                                v(writer, x, y1, z1, rSide, gSide, bSide, ao01);
                                v(writer, x, y, z1, rSide, gSide, bSide, ao00);
                            }
                        }

                        // West face (X-)
                        if (west) {
                            hasFaces = true;

                            boolean sideNorth = !neighbors.isAir(x - 1, y, z - 1);
                            boolean sideSouth = !neighbors.isAir(x - 1, y, z + 1);
                            boolean sideDown = !neighbors.isAir(x - 1, y - 1, z);
                            boolean sideUp = !neighbors.isAir(x - 1, y + 1, z);

                            float ao00 = vertexAO(neighbors, sideNorth, sideDown, x - 1, y - 1, z - 1);
                            float ao10 = vertexAO(neighbors, sideSouth, sideDown, x - 1, y - 1, z + 1);
                            float ao11 = vertexAO(neighbors, sideSouth, sideUp, x - 1, y + 1, z + 1);
                            float ao01 = vertexAO(neighbors, sideNorth, sideUp, x - 1, y + 1, z - 1);

                            if (ao00 + ao11 > ao01 + ao10) {
                                v(writer, x, y, z, rSideEW, gSideEW, bSideEW, ao00);
                                v(writer, x, y, z1, rSideEW, gSideEW, bSideEW, ao10);
                                v(writer, x, y1, z1, rSideEW, gSideEW, bSideEW, ao11);
                                v(writer, x, y1, z, rSideEW, gSideEW, bSideEW, ao01);
                            } else {
                                v(writer, x, y1, z, rSideEW, gSideEW, bSideEW, ao01);
                                v(writer, x, y, z, rSideEW, gSideEW, bSideEW, ao00);
                                v(writer, x, y, z1, rSideEW, gSideEW, bSideEW, ao10);
                                v(writer, x, y1, z1, rSideEW, gSideEW, bSideEW, ao11);
                            }
                        }

                        // East face (X+)
                        if (east) {
                            hasFaces = true;

                            boolean sideNorth = !neighbors.isAir(x + 1, y, z - 1);
                            boolean sideSouth = !neighbors.isAir(x + 1, y, z + 1);
                            boolean sideDown = !neighbors.isAir(x + 1, y - 1, z);
                            boolean sideUp = !neighbors.isAir(x + 1, y + 1, z);

                            float ao00 = vertexAO(neighbors, sideNorth, sideDown, x + 1, y - 1, z - 1);
                            float ao10 = vertexAO(neighbors, sideSouth, sideDown, x + 1, y - 1, z + 1);
                            float ao11 = vertexAO(neighbors, sideSouth, sideUp, x + 1, y + 1, z + 1);
                            float ao01 = vertexAO(neighbors, sideNorth, sideUp, x + 1, y + 1, z - 1);

                            if (ao00 + ao11 > ao01 + ao10) {
                                v(writer, x1, y, z, rSideEW, gSideEW, bSideEW, ao00);
                                v(writer, x1, y1, z, rSideEW, gSideEW, bSideEW, ao01);
                                v(writer, x1, y1, z1, rSideEW, gSideEW, bSideEW, ao11);
                                v(writer, x1, y, z1, rSideEW, gSideEW, bSideEW, ao10);
                            } else {
                                v(writer, x1, y1, z, rSideEW, gSideEW, bSideEW, ao01);
                                v(writer, x1, y1, z1, rSideEW, gSideEW, bSideEW, ao11);
                                v(writer, x1, y, z1, rSideEW, gSideEW, bSideEW, ao10);
                                v(writer, x1, y, z, rSideEW, gSideEW, bSideEW, ao00);
                            }
                        }
                    }
                }
            }

            if (!hasFaces) return EMPTY;
            try (MeshData mesh = builder.buildOrThrow()) {
                PooledBytes vertices = PooledBytes.allocate(mesh.vertexBuffer().remaining());
                vertices.copyFrom(mesh.vertexBuffer());
                return vertices;
            }
        } finally {
            ByteBufferBuilderPool.release(buffer);
        }
    }

    private static int min4(int a, int b, int c, int d) {
        return Math.min(Math.min(a, b), Math.min(c, d));
    }

    // Cave view has its own surface, as the stored heights lie above the slice.
    private static int surfaceAt(ChunkNeighborhood neighbors, int chunkX, int chunkZ, boolean surfaceOnly) {
        CaveSlice slice = neighbors.slice();
        if (slice == null) {
            return getSurface(neighbors.getChunk(chunkX, chunkZ), surfaceOnly);
        }
        return slice.surface(chunkX, chunkZ);
    }

    private static int getSurface(LodChunkData chunk, boolean surfaceOnly) {
        if (chunk == null || chunk.empty()) {
            return surfaceOnly ? Integer.MAX_VALUE : 0;
        }
        int minSurface = chunk.minSurface();
        if (minSurface < 0) {
            return surfaceOnly ? -minSurface : 0;
        }
        return minSurface;
    }

    private static int positionNoise(int x, int y, int z) {
        int hash = x * 73428767 ^ y * 912931 ^ z * 438289;
        hash ^= hash >>> 16;
        hash *= 0x7feb352d;
        hash ^= hash >>> 15;
        return Math.floorMod(hash, 15) - 7;
    }

    private record VertexWriter(BufferBuilder builder, int xOffset, int zOffset) {
    }

    private static void v(VertexWriter writer, float x, float y, float z, float r, float g, float col, float ao) {
        writer.builder().addVertex(x + writer.xOffset(), y, z + writer.zOffset())
                .setColor((int) (r * ao), (int) (g * ao), (int) (col * ao), 255);
    }

    private static float vertexAO(
            ChunkNeighborhood neighbors,
            boolean side1, boolean side2,
            int ex, int ey, int ez
    ) {
        if (side1 && side2) return 0.5F;

        boolean corner = !neighbors.isAir(ex, ey, ez);
        return (3 - ((side1 ? 1 : 0) + (side2 ? 1 : 0) + (corner ? 1 : 0))) / 6.0f + 0.5f;
    }

    private record ChunkNeighborhood(LodChunkData[] chunks, CaveSlice slice) {
        private LodChunkData center() {
            return getChunk(0, 0);
        }

        private ChunkNeighborhood withSlice(CaveSlice slice) {
            return new ChunkNeighborhood(chunks, slice);
        }

        private boolean isAir(int x, int y, int z) {
            // Cells the cave slice hides return as air so its cut face gets drawn
            if (slice != null && slice.isHidden(x, y, z)) {
                return true;
            }
            return blockAt(x, y, z) == 0;
        }

        // Raw block color id of a cell, 0 for air and for anything outside the loaded chunks
        private int blockAt(int x, int y, int z) {
            LodChunkData chunk = getChunk(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
            return chunk == null ? 0 : chunk.getBlock(Math.floorMod(x, 16), y, Math.floorMod(z, 16));
        }

        private LodChunkData getChunk(int chunkX, int chunkZ) {
            return chunkX < -1 || chunkX > 1 || chunkZ < -1 || chunkZ > 1 ? null
                    : chunks[(chunkX + 1) * 3 + chunkZ + 1];
        }
    }

    // Per-column cave view cut heights for a 3x3 chunk neighborhood. Only depends on each column's own
    // blocks, so it stays consistent across chunk borders.
    private static final class CaveSlice {
        private static final int COLUMNS_PER_CHUNK = 16 * 16;
        private static final int CHUNK_COUNT = 9;

        // Blocks searched below the baseline for the cave floor.
        private static final int MAX_FLOOR_SEARCH = 32;

        // Cut Y per column of the 9 chunks, indexed by chunkIndex(chunkX, chunkZ).
        private final int[] cut = new int[CHUNK_COUNT * COLUMNS_PER_CHUNK];

        // Lowest solid below the baseline per chunk.
        private final int[] surface = new int[CHUNK_COUNT];

        private CaveSlice(ChunkNeighborhood neighbors, int baseline, int limit, boolean surfaceOnly) {
            for (int chunkX = -1; chunkX <= 1; chunkX++) {
                for (int chunkZ = -1; chunkZ <= 1; chunkZ++) {
                    LodChunkData chunk = neighbors.getChunk(chunkX, chunkZ);
                    int index = chunkIndex(chunkX, chunkZ);
                    int base = index * COLUMNS_PER_CHUNK;
                    if (chunk == null || chunk.empty()) {
                        Arrays.fill(cut, base, base + COLUMNS_PER_CHUNK, Integer.MAX_VALUE);
                        surface[index] = surfaceOnly ? Integer.MAX_VALUE : 0;
                        continue;
                    }
                    int min = Integer.MAX_VALUE;
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            cut[base + x * 16 + z] = computeCut(chunk, x, z, baseline, limit);
                            if (surfaceOnly) {
                                min = Math.min(min, solidBelow(chunk, x, z, baseline));
                            }
                        }
                    }
                    surface[index] = surfaceOnly ? min : 0;
                }
            }
        }

        // Highest solid at or below the baseline. The search is capped, so a deeper gap only prunes less.
        private static int solidBelow(LodChunkData chunk, int x, int z, int baseline) {
            int top = Math.min(baseline, chunk.getHeight() - 1);
            int bottom = Math.max(0, top - MAX_FLOOR_SEARCH);
            for (int y = top; y > bottom; y--) {
                if (chunk.getBlock(x, y, z) != 0) {
                    return y;
                }
            }
            return bottom;
        }

        private int surface(int chunkX, int chunkZ) {
            return surface[chunkIndex(chunkX, chunkZ)];
        }

        // Follows solids upward from the baseline to keep cave walls visible.
        private static int computeCut(LodChunkData chunk, int x, int z, int baseline, int limit) {
            int height = chunk.getHeight();
            int y = Math.min(baseline, height - 1);
            if (chunk.getBlock(x, y, z) == 0) {
                return y;
            }

            int cutY = y;
            int window = Math.min(limit, height - 1);
            while (cutY < window && chunk.getBlock(x, cutY + 1, z) != 0) {
                cutY++;
            }
            return cutY;
        }

        private static int chunkIndex(int chunkX, int chunkZ) {
            return (chunkX + 1) * 3 + (chunkZ + 1);
        }

        private boolean isHidden(int x, int y, int z) {
            int chunkX = Math.floorDiv(x, 16);
            int chunkZ = Math.floorDiv(z, 16);
            if (chunkX < -1 || chunkX > 1 || chunkZ < -1 || chunkZ > 1) {
                return false;
            }
            return y > cut[chunkIndex(chunkX, chunkZ) * COLUMNS_PER_CHUNK + Math.floorMod(x, 16) * 16 + Math.floorMod(z, 16)];
        }

        private int centerCut(int x, int z) {
            return cut[chunkIndex(0, 0) * COLUMNS_PER_CHUNK + x * 16 + z];
        }
    }
}

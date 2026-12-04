package com.realclimate.client.lighting;

import com.mojang.blaze3d.platform.GlStateManager;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * Поле высот мира для теней. Данные привязаны к координатам мира (а не к игроку): каждый чанк снимается один раз
 * при появлении и далее периодически обновляется, поэтому тени не зависят от того, где стоит игрок.
 * Текстура 512x512 замкнута в кольцо (индекс = координа mod 512), дальние чанки перезаписывают старые.
 *
 * Для каждого столбца хранится: верх препятствия (листва и крыши включены), его толщина (под кроной дерева есть просвет) и
 * непрозрачность. Высота «земли» (поверхность, на которую ложится тень) хранится отдельно. Всё берётся
 * из состояния блоков (форма коллизии, пропускание света), поэтому блоки из любых модов получаются автоматически.
 */
public final class ShadowField {
    public static final int N = 512;
    private static final int MASK = N - 1;
    private static final float[] GROUND = new float[N * N];
    private static final ByteBuffer BUF = BufferUtils.createByteBuffer(16 * 16 * 4);
    private static final Long2LongOpenHashMap SAMPLED = new Long2LongOpenHashMap();
    private static int tex = -1;
    private static ClientLevel lastLevel;
    private static int sampledCount;

    static {
        Arrays.fill(GROUND, Float.NaN);
        SAMPLED.defaultReturnValue(Long.MIN_VALUE);
    }

    private ShadowField() {
    }

    public static int textureId() {
        if (tex == -1) {
            tex = GlStateManager._genTexture();
            GlStateManager._bindTexture(tex);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, 33071);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, 33071);
            IntBuffer zero = BufferUtils.createIntBuffer(N * N);
            GlStateManager._texImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, N, N, 0, GL11.GL_RGBA,
                    GL11.GL_UNSIGNED_BYTE, zero);
        }
        return tex;
    }

    public static int sampledChunks() {
        return sampledCount;
    }

    /** Высота поверхности, на которую ложится тень, или NaN, если данных нет. */
    public static float ground(int wx, int wz) {
        return GROUND[((wz & MASK) << 9) | (wx & MASK)];
    }

    private static void reset() {
        Arrays.fill(GROUND, Float.NaN);
        SAMPLED.clear();
        sampledCount = 0;
        if (tex != -1) {
            GlStateManager._bindTexture(tex);
            IntBuffer zero = BufferUtils.createIntBuffer(N * N);
            GlStateManager._texImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, N, N, 0, GL11.GL_RGBA,
                    GL11.GL_UNSIGNED_BYTE, zero);
        }
    }

    /** Обновление: сначала ближайшие неснятые чанки, потом плановое обновление (соседи игрока чаще, чтобы учесть стройку). */
    public static void update(ClientLevel lv, double camX, double camZ, long now, int radiusChunks, int budget) {
        textureId();
        if (lv != lastLevel) {
            lastLevel = lv;
            reset();
        }
        int pcx = ((int) Math.floor(camX)) >> 4;
        int pcz = ((int) Math.floor(camZ)) >> 4;
        for (int r = 0; r <= radiusChunks && budget > 0; r++) {
            for (int dx = -r; dx <= r && budget > 0; dx++) {
                for (int dz = -r; dz <= r && budget > 0; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue;
                    }
                    int cx = pcx + dx;
                    int cz = pcz + dz;
                    long key = ChunkPos.asLong(cx, cz);
                    long last = SAMPLED.get(key);
                    boolean never = last == Long.MIN_VALUE;
                    boolean due = never || (r <= 1 && now - last >= 12L) || now - last >= 300L;
                    if (!due) {
                        continue;
                    }
                    if (sampleChunk(lv, cx, cz)) {
                        if (never) {
                            sampledCount++;
                        }
                        SAMPLED.put(key, now);
                        budget--;
                    } else {
                        SAMPLED.put(key, now - 280L);
                    }
                }
            }
        }
    }

    private static boolean sampleChunk(ClientLevel lv, int cx, int cz) {
        ChunkAccess ch = lv.getChunk(cx, cz, ChunkStatus.FULL, false);
        if (ch == null) {
            return false;
        }
        int minY = lv.getMinBuildHeight();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BUF.clear();
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int wx = (cx << 4) + lx;
                int wz = (cz << 4) + lz;
                int top = ch.getHeight(Heightmap.Types.MOTION_BLOCKING, lx, lz);
                boolean have = false;
                boolean run = false;
                boolean pillar = false;
                double occTop = -127.0D;
                double occBottom = 0.0D;
                float opac = 0.0F;
                double ground = Double.NaN;
                int lowY = Math.max(minY, top - 64);
                for (int yy = top; yy >= lowY; yy--) {
                    pos.set(wx, yy, wz);
                    BlockState st = ch.getBlockState(pos);
                    if (st.isAir()) {
                        run = false;
                        continue;
                    }
                    boolean leaf = st.getBlock() instanceof LeavesBlock;
                    boolean fluid = !st.getFluidState().isEmpty();
                    VoxelShape col = st.getCollisionShape(lv, pos);
                    if (col.isEmpty() && !leaf && !fluid) {
                        run = false;
                        continue;
                    }
                    double h = col.isEmpty() ? (fluid ? st.getFluidState().getHeight(lv, pos) : 1.0D)
                            : col.max(Direction.Axis.Y);
                    double ty = yy + h;
                    if (!have) {
                        int lb = st.getLightBlock(lv, pos);
                        have = true;
                        run = true;
                        occTop = ty;
                        occBottom = yy;
                        opac = lb >= 15 ? 1.0F : ((lb <= 0 && !fluid) ? 0.15F : 0.55F);
                    } else if (run) {
                        occBottom = yy;
                    }
                    if (!leaf && (!col.isEmpty() || fluid)) {
                        ground = ty;
                        if (run) {
                            pillar = true;
                        }
                        break;
                    }
                }
                if (Double.isNaN(ground)) {
                    ground = have ? occTop : Double.NaN;
                }
                GROUND[((wz & MASK) << 9) | (wx & MASK)] = (float) ground;
                int tv = (int) Math.max(0.0D, Math.min(65535.0D, (occTop + 128.0D) * 64.0D));
                double thick = !have ? 0.0D : (pillar ? 1000.0D : (occTop - occBottom));
                int tb = thick >= 254.0D ? 255 : (int) Math.max(0L, Math.round(thick));
                int ta = have ? (int) (opac * 255.0F) : 0;
                BUF.put((byte) (tv >> 8)).put((byte) (tv & 255)).put((byte) tb).put((byte) ta);
            }
        }
        BUF.flip();
        GlStateManager._bindTexture(tex);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, (cx << 4) & MASK, (cz << 4) & MASK, 16, 16, GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE, BUF);
        return true;
    }
}

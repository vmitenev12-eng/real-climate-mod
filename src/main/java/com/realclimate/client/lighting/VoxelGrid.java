package com.realclimate.client.lighting;

import com.mojang.blaze3d.platform.GlStateManager;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * Локальная трёхмерная сетка «прозрачности» блоков вокруг камеры (48x32x48). Нужна для честной трассировки лучей
 * в пещерах, внутри помещений и от точечных источников света: поле высот (ShadowField) знает только верх
 * столбца и понятия не имеет о полостях под землёй. Текстура: воксель (x,y,z) лежит в текселе (x + 48*z, y), канал R =
 * непрозрачность 0..255. Сборка идёт кусками по кадрам, пока идёт пересборка старая сетка остаётся в работе.
 * Блоки из модов получаются автоматически: только из формы коллизии и пропускания света.
 */
public final class VoxelGrid {
    public static final int GX = 48;
    public static final int GY = 32;
    public static final int GZ = 48;
    private static final int W = GX * GZ;
    private static final int TOTAL = W * GY;
    private static final int SLICE = 9000;

    private static final byte[] BUILD = new byte[TOTAL];
    private static final ByteBuffer UP = BufferUtils.createByteBuffer(TOTAL * 4);

    private static int tex = -1;
    private static ClientLevel lastLevel;

    private static boolean ready;
    private static int ox;
    private static int oy;
    private static int oz;
    private static long builtAt;

    private static boolean building;
    private static int bx;
    private static int by;
    private static int bz;
    private static int cursor;

    private VoxelGrid() {
    }

    public static int textureId() {
        if (tex == -1) {
            tex = GlStateManager._genTexture();
            GlStateManager._bindTexture(tex);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, 33071);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, 33071);
            IntBuffer zero = BufferUtils.createIntBuffer(TOTAL);
            GlStateManager._texImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, W, GY, 0, GL11.GL_RGBA,
                    GL11.GL_UNSIGNED_BYTE, zero);
        }
        return tex;
    }

    public static boolean ready() {
        return ready;
    }

    public static int originX() {
        return ox;
    }

    public static int originY() {
        return oy;
    }

    public static int originZ() {
        return oz;
    }

    public static void update(ClientLevel lv, double cx, double cy, double cz, long now) {
        textureId();
        if (lv != lastLevel) {
            lastLevel = lv;
            ready = false;
            building = false;
        }
        if (!building) {
            boolean need = !ready
                    || Math.abs((ox + GX / 2.0D) - cx) > 8.0D
                    || Math.abs((oy + 12.0D) - cy) > 5.0D
                    || Math.abs((oz + GZ / 2.0D) - cz) > 8.0D
                    || now - builtAt >= 40L || now < builtAt;
            if (!need) {
                return;
            }
            bx = (int) Math.floor(cx / 4.0D) * 4 - GX / 2;
            by = (int) Math.floor(cy) - 12;
            bz = (int) Math.floor(cz / 4.0D) * 4 - GZ / 2;
            cursor = 0;
            building = true;
        }
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int end = Math.min(TOTAL, cursor + SLICE);
        for (int idx = cursor; idx < end; idx++) {
            int y = idx / W;
            int r = idx - y * W;
            int z = r / GX;
            int x = r - z * GX;
            pos.set(bx + x, by + y, bz + z);
            BUILD[idx] = (byte) occupancy(lv, pos);
        }
        cursor = end;
        if (cursor >= TOTAL) {
            UP.clear();
            for (int i = 0; i < TOTAL; i++) {
                UP.put(BUILD[i]).put((byte) 0).put((byte) 0).put((byte) -1);
            }
            UP.flip();
            GlStateManager._bindTexture(tex);
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, W, GY, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, UP);
            ox = bx;
            oy = by;
            oz = bz;
            ready = true;
            builtAt = now;
            building = false;
        }
    }

    /** Непрозрачность блока 0..255 из формы коллизии и пропускания света. */
    private static int occupancy(ClientLevel lv, BlockPos pos) {
        BlockState st = lv.getBlockState(pos);
        if (st.isAir()) {
            return 0;
        }
        if (st.getBlock() instanceof LeavesBlock) {
            return 80;
        }
        VoxelShape col = st.getCollisionShape(lv, pos);
        int lb = st.getLightBlock(lv, pos);
        if (col.isEmpty()) {
            if (!st.getFluidState().isEmpty()) {
                return 25;
            }
            return lb >= 15 ? 255 : Math.min(120, lb * 10);
        }
        if (st.isCollisionShapeFullBlock(lv, pos)) {
            return lb >= 15 ? 255 : Math.min(255, 40 + lb * 14);
        }
        double vol = 0.0D;
        for (AABB b : col.toAabbs()) {
            vol += (b.maxX - b.minX) * (b.maxY - b.minY) * (b.maxZ - b.minZ);
        }
        return (int) Math.max(40.0D, Math.min(255.0D, 60.0D + vol * 195.0D));
    }
}

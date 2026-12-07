package ru.vadimka.assistant.client;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Locale;

/**
 * Умный анализатор базы и «Дома» по весам блоков (идея из видео про кота Борю, адаптированная под 75+ FPS):
 * - Раз в 60 тиков (3 секунды) мягко оценивает область 7x4x7 вокруг игрока (~0.03 мс CPU).
 * - Считает индекс уюта (0..100%) по кровати, сундукам, верстаку, печам, столу чар, свету и крыше.
 * - Определяет контекст: База / Дом, Лагерь, Подземелье, Деревня, Дикая природа.
 * - Предлагает запомнить базу как «Дом», если точка дома ещё не задана рядом.
 */
public final class BaseAnalyzer {
    private BaseAnalyzer() {}

    public enum AreaContext {
        HOME_BASE("База / Дом", 0xFF4ADE80),
        CAMP("Лагерь", 0xFF38BDF8),
        VILLAGE_AREA("Деревня", 0xFFFACC15),
        CAVE_MINE("Шахта / Пещера", 0xFF94A3B8),
        WILDERNESS("Дикая природа", 0xFFCBD5E1);

        public final String label;
        public final int color;

        AreaContext(String label, int color) {
            this.label = label;
            this.color = color;
        }
    }

    private static int cozyScore = 0;
    private static AreaContext currentContext = AreaContext.WILDERNESS;
    private static boolean hasRoofOverhead = false;
    private static int bedsCount = 0;
    private static int storageCount = 0;
    private static int stationCount = 0;
    private static int lightCount = 0;
    private static int villageBlocksCount = 0;

    private static BlockPos lastSuggestedBasePos = null;
    private static long lastSuggestMs = 0L;

    public static int getCozyScore() { return cozyScore; }
    public static AreaContext getContext() { return currentContext; }
    public static boolean isInCozyBase() { return cozyScore >= 45; }
    public static boolean hasRoof() { return hasRoofOverhead; }

    public static void reset() {
        cozyScore = 0;
        currentContext = AreaContext.WILDERNESS;
        hasRoofOverhead = false;
        lastSuggestedBasePos = null;
    }

    public static void tick(ClientLevel level, Player player, int worldTick) {
        if (!VadimkaConfig.baseAnalyzerEnabled) return;
        if (worldTick % 60 != 0) return;

        evaluateArea(level, player.blockPosition());

        // Автоподсказка: если нашли уютную базу (>= 55%) и Дом не задан (или далеко > 45 блоков)
        if (cozyScore >= 55 && VadimkaConfig.smartRemarksEnabled && !VadimkaConfig.quietMode) {
            BlockPos nowPos = player.blockPosition();
            boolean homeFar = VadimkaConfig.homeWaypoint == null
                || VadimkaConfig.homeWaypoint.distSqr(nowPos) > 45.0 * 45.0;
            boolean alreadySuggestedHere = lastSuggestedBasePos != null
                && lastSuggestedBasePos.distSqr(nowPos) < 35.0 * 35.0;
            long nowMs = System.currentTimeMillis();
            if (homeFar && !alreadySuggestedHere && (nowMs - lastSuggestMs) > 90000L) {
                lastSuggestedBasePos = nowPos.immutable();
                lastSuggestMs = nowMs;
                VadimkaConfig.narrate("Похоже на твою базу (уют " + cozyScore + "%)! Напиши «!дом», чтобы я запомнил её для A*-автопилота.");
            }
        }
    }

    public static String evaluateNowAndDescribe(ClientLevel level, BlockPos center) {
        evaluateArea(level, center);
        return "Место: " + currentContext.label
            + " | Уют: " + cozyScore + "%"
            + " (кровати: " + bedsCount
            + ", сундуки: " + storageCount
            + ", станки/печи: " + stationCount
            + ", свет: " + lightCount
            + ", крыша: " + (hasRoofOverhead ? "да" : "нет") + ").";
    }

    private static void evaluateArea(ClientLevel level, BlockPos center) {
        int beds = 0;
        int storage = 0;
        int stations = 0;
        int lights = 0;
        int village = 0;
        boolean hasCrafting = false;
        boolean hasEnchant = false;
        boolean hasFurnace = false;

        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        int minY = Math.max(level.getMinY(), center.getY() - 2);
        int maxY = Math.min(level.getMaxY() - 1, center.getY() + 3);

        for (int dx = -6; dx <= 6; dx++) {
            for (int dz = -6; dz <= 6; dz++) {
                for (int y = minY; y <= maxY; y++) {
                    p.set(center.getX() + dx, y, center.getZ() + dz);
                    BlockState st = level.getBlockState(p);
                    if (st.isAir()) continue;

                    if (st.is(Blocks.CHEST) || st.is(Blocks.TRAPPED_CHEST) || st.is(Blocks.BARREL) || st.is(Blocks.ENDER_CHEST)) {
                        storage++;
                    } else if (st.is(Blocks.CRAFTING_TABLE)) {
                        hasCrafting = true;
                        stations++;
                    } else if (st.is(Blocks.FURNACE) || st.is(Blocks.BLAST_FURNACE) || st.is(Blocks.SMOKER)) {
                        hasFurnace = true;
                        stations++;
                    } else if (st.is(Blocks.ENCHANTING_TABLE)) {
                        hasEnchant = true;
                        stations++;
                    } else if (st.is(Blocks.ANVIL) || st.is(Blocks.CHIPPED_ANVIL) || st.is(Blocks.DAMAGED_ANVIL)
                            || st.is(Blocks.BREWING_STAND) || st.is(Blocks.SMITHING_TABLE)
                            || st.is(Blocks.STONECUTTER) || st.is(Blocks.BOOKSHELF)) {
                        stations++;
                    } else if (st.is(Blocks.TORCH) || st.is(Blocks.WALL_TORCH) || st.is(Blocks.LANTERN)
                            || st.is(Blocks.SOUL_LANTERN) || st.is(Blocks.GLOWSTONE) || st.is(Blocks.SEA_LANTERN)
                            || st.is(Blocks.CAMPFIRE) || st.is(Blocks.SOUL_CAMPFIRE)) {
                        lights++;
                    } else if (st.is(Blocks.BELL) || st.is(Blocks.LECTERN) || st.is(Blocks.COMPOSTER)) {
                        village++;
                    } else {
                        String id = st.getBlock().toString().toLowerCase(Locale.ROOT);
                        if (id.contains("_bed")) beds++;
                        else if (id.contains("shulker")) storage++;
                    }
                }
            }
        }

        // Проверяем наличие крыши над головой (на 2..8 блоков вверх)
        boolean roof = false;
        for (int dy = 2; dy <= 8; dy++) {
            p.set(center.getX(), center.getY() + dy, center.getZ());
            if (!level.getBlockState(p).getCollisionShape(level, p).isEmpty()) {
                roof = true;
                break;
            }
        }

        int score = 0;
        if (beds > 0) score += 28;
        if (hasCrafting) score += 12;
        if (hasFurnace) score += 10;
        if (hasEnchant) score += 16;
        score += Math.min(24, storage * 7);
        score += Math.min(18, stations * 4);
        score += Math.min(12, lights * 3);
        if (roof && lights > 0) score += 14;

        bedsCount = beds;
        storageCount = storage;
        stationCount = stations;
        lightCount = lights;
        villageBlocksCount = village;
        hasRoofOverhead = roof;
        cozyScore = Mth.clamp(score, 0, 100);

        if (cozyScore >= 50) {
            currentContext = AreaContext.HOME_BASE;
        } else if (village >= 2 && cozyScore < 50) {
            currentContext = AreaContext.VILLAGE_AREA;
        } else if (cozyScore >= 24) {
            currentContext = AreaContext.CAMP;
        } else if (center.getY() < 48 && roof) {
            currentContext = AreaContext.CAVE_MINE;
        } else {
            currentContext = AreaContext.WILDERNESS;
        }
    }
}

package ru.vadimka.assistant.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Rotations;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.HashMap;
import java.util.Map;

/**
 * Настоящая 3D-кастомизация игрока (v12.0 — 0% дыма и частиц!):
 * - 4 пары объёмных 3D-крыльев (Ангельские, Демон, Неон, Кристалл) с плавным 3D-взмахом на спине
 * - 4 объёмные 3D-модели рогов и нимба (Дьявольские, Оленьи, Кибер-антенны, вращающийся Золотой нимб)
 * - 4 объёмные 3D-шляпы (Корона с самоцветами, Кибер-шлем с визором, Колпак мага, Кошачьи ушки)
 * - Автоматически скрываются в виде от 1-го лица (не закрывают обзор) и мгновенно видны в F5 + в 3D-Гардеробе [P]!
 */
public final class CosmeticsManager {
    private CosmeticsManager() {}

    private static final String[] WING_BASES = {
        null,
        "cosmetic_wings_angel",
        "cosmetic_wings_demon",
        "cosmetic_wings_neon",
        "cosmetic_wings_crystal"
    };

    private static final String[] HORN_MODELS = {
        null,
        "cosmetic_horns_devil",
        "cosmetic_horns_deer",
        "cosmetic_horns_cyber",
        "cosmetic_horns_halo"
    };

    private static final String[] HAT_MODELS = {
        null,
        "cosmetic_hat_crown",
        "cosmetic_hat_helmet",
        "cosmetic_hat_wizard",
        "cosmetic_hat_ears"
    };

    private static ArmorStand leftWingStand = null;
    private static ArmorStand rightWingStand = null;
    private static ArmorStand hornsStand = null;
    private static ArmorStand hatStand = null;

    private static int appliedWings = -1;
    private static int appliedHorns = -1;
    private static int appliedHat = -1;

    private static final Map<String, ArmorStand> guiPreviewStands = new HashMap<>();

    public static void cleanup() {
        discardStand(leftWingStand); leftWingStand = null;
        discardStand(rightWingStand); rightWingStand = null;
        discardStand(hornsStand); hornsStand = null;
        discardStand(hatStand); hatStand = null;
        appliedWings = -1;
        appliedHorns = -1;
        appliedHat = -1;
        guiPreviewStands.clear();
    }

    private static void discardStand(ArmorStand s) {
        if (s != null) s.discard();
    }

    public static ItemStack createModelStack(String modelId) {
        if (modelId == null || modelId.isEmpty()) return ItemStack.EMPTY;
        ItemStack stack = new ItemStack(Items.PAPER);
        stack.set(DataComponents.ITEM_MODEL, Identifier.fromNamespaceAndPath(VadimkaConfig.MOD_ID, modelId));
        return stack;
    }

    public static String getSelectedWingBase() {
        int idx = Mth.clamp(VadimkaConfig.wingsIndex, 0, WING_BASES.length - 1);
        return WING_BASES[idx];
    }

    public static String getSelectedHornModel() {
        int idx = Mth.clamp(VadimkaConfig.hornsIndex, 0, HORN_MODELS.length - 1);
        return HORN_MODELS[idx];
    }

    public static String getSelectedHatModel() {
        int idx = Mth.clamp(VadimkaConfig.hatsIndex, 0, HAT_MODELS.length - 1);
        return HAT_MODELS[idx];
    }

    public static ItemStack getWingPreviewStack() {
        String base = getSelectedWingBase();
        return base == null ? ItemStack.EMPTY : createModelStack(base + "_r");
    }

    public static ItemStack getHornPreviewStack() {
        return createModelStack(getSelectedHornModel());
    }

    public static ItemStack getHatPreviewStack() {
        return createModelStack(getSelectedHatModel());
    }

    public static LivingEntity getGuiPreviewEntity(ClientLevel level, String modelId) {
        if (level == null || modelId == null || modelId.isEmpty()) return null;
        ArmorStand cached = guiPreviewStands.get(modelId);
        if (cached != null && !cached.isRemoved() && cached.level() == level) {
            return cached;
        }
        ArmorStand st = buildCosmeticStand(level, modelId);
        if (st != null) guiPreviewStands.put(modelId, st);
        return st;
    }

    private static ArmorStand buildCosmeticStand(ClientLevel level, String modelId) {
        ArmorStand stand = EntityType.ARMOR_STAND.create(level, EntitySpawnReason.LOAD);
        if (stand == null) return null;
        stand.setInvisible(true);
        stand.setNoGravity(true);
        stand.setSilent(true);
        stand.setInvulnerable(true);
        stand.setNoBasePlate(true);
        stand.setShowArms(false);
        stand.setItemSlot(EquipmentSlot.HEAD, createModelStack(modelId));
        return stand;
    }

    public static void tick(Minecraft mc, ClientLevel level, Player player, int worldTick) {
        // В виде от 1-го лица или если F5-косметика выключена — скрываем, чтобы не перекрывать камеру!
        boolean show = VadimkaConfig.worldCosmeticsF5
            && !mc.options.getCameraType().isFirstPerson()
            && VadimkaConfig.currentProfile != VadimkaConfig.PlayProfile.MAX_FPS;

        if (!show) {
            if (leftWingStand != null || rightWingStand != null || hornsStand != null || hatStand != null) {
                discardStand(leftWingStand); leftWingStand = null;
                discardStand(rightWingStand); rightWingStand = null;
                discardStand(hornsStand); hornsStand = null;
                discardStand(hatStand); hatStand = null;
                appliedWings = -1;
                appliedHorns = -1;
                appliedHat = -1;
            }
            return;
        }

        boolean crouching = player.isCrouching();

        // 1. НАСТОЯЩИЕ 3D-КРЫЛЬЯ (левое + правое, машут синхронно на спине!)
        String wingBase = getSelectedWingBase();
        if (wingBase == null) {
            discardStand(leftWingStand); leftWingStand = null;
            discardStand(rightWingStand); rightWingStand = null;
            appliedWings = 0;
        } else {
            if (leftWingStand == null || leftWingStand.isRemoved() || leftWingStand.level() != level) {
                discardStand(leftWingStand);
                leftWingStand = buildCosmeticStand(level, wingBase + "_l");
                if (leftWingStand != null) {
                    leftWingStand.setId(-77020);
                    leftWingStand.setPos(player.getX(), player.getY() - 0.50, player.getZ());
                    level.addEntity(leftWingStand);
                }
                appliedWings = VadimkaConfig.wingsIndex;
            }
            if (rightWingStand == null || rightWingStand.isRemoved() || rightWingStand.level() != level) {
                discardStand(rightWingStand);
                rightWingStand = buildCosmeticStand(level, wingBase + "_r");
                if (rightWingStand != null) {
                    rightWingStand.setId(-77021);
                    rightWingStand.setPos(player.getX(), player.getY() - 0.50, player.getZ());
                    level.addEntity(rightWingStand);
                }
                appliedWings = VadimkaConfig.wingsIndex;
            }
            if (appliedWings != VadimkaConfig.wingsIndex) {
                if (leftWingStand != null) leftWingStand.setItemSlot(EquipmentSlot.HEAD, createModelStack(wingBase + "_l"));
                if (rightWingStand != null) rightWingStand.setItemSlot(EquipmentSlot.HEAD, createModelStack(wingBase + "_r"));
                appliedWings = VadimkaConfig.wingsIndex;
            }

            float bodyYaw = player.yBodyRot;
            double bodyRad = Math.toRadians(bodyYaw);
            double backX = Math.sin(bodyRad) * 0.16;
            double backZ = -Math.cos(bodyRad) * 0.16;
            double yOff = -0.50 - (crouching ? 0.24 : 0.0);

            // Живой взмах крыльев: спокойный на земле, быстрый и широкий в прыжке/полёте!
            boolean airborne = !player.onGround() || player.isFallFlying();
            double speed = airborne ? 0.42 : 0.12;
            float amp = airborne ? 18.0F : 7.0F;
            float sweep = 18.0F + (float) ((Math.sin(worldTick * speed) + 1.0) * 0.5 * amp);

            syncWingStand(leftWingStand, player, backX, yOff, backZ, bodyYaw - sweep);
            syncWingStand(rightWingStand, player, backX, yOff, backZ, bodyYaw + sweep);
        }

        // 2. НАСТОЯЩИЕ 3D-РОГА И ЗОЛОТОЙ НИМБ
        String hornModel = getSelectedHornModel();
        if (hornModel == null) {
            discardStand(hornsStand); hornsStand = null;
            appliedHorns = 0;
        } else {
            if (hornsStand == null || hornsStand.isRemoved() || hornsStand.level() != level) {
                discardStand(hornsStand);
                hornsStand = buildCosmeticStand(level, hornModel);
                if (hornsStand != null) {
                    hornsStand.setId(-77022);
                    hornsStand.setPos(player.getX(), player.getY() - 0.14, player.getZ());
                    level.addEntity(hornsStand);
                }
                appliedHorns = VadimkaConfig.hornsIndex;
            } else if (appliedHorns != VadimkaConfig.hornsIndex) {
                hornsStand.setItemSlot(EquipmentSlot.HEAD, createModelStack(hornModel));
                appliedHorns = VadimkaConfig.hornsIndex;
            }

            boolean isHalo = (VadimkaConfig.hornsIndex == 4);
            double headYOff = -0.14 - (crouching ? 0.32 : 0.0) + (isHalo ? Math.sin(worldTick * 0.14) * 0.035 : 0.0);
            float yaw = isHalo ? ((worldTick * 2.5F) % 360.0F) : player.getYHeadRot();
            float pitch = isHalo ? 0.0F : Mth.clamp(player.getXRot(), -42.0F, 42.0F);
            syncHeadStand(hornsStand, player, headYOff, yaw, pitch);
        }

        // 3. НАСТОЯЩИЕ 3D-ШЛЯПЫ (Корона, Кибер-шлем, Колпак мага, Кошачьи ушки)
        String hatModel = getSelectedHatModel();
        if (hatModel == null) {
            discardStand(hatStand); hatStand = null;
            appliedHat = 0;
        } else {
            if (hatStand == null || hatStand.isRemoved() || hatStand.level() != level) {
                discardStand(hatStand);
                hatStand = buildCosmeticStand(level, hatModel);
                if (hatStand != null) {
                    hatStand.setId(-77023);
                    hatStand.setPos(player.getX(), player.getY() - 0.14, player.getZ());
                    level.addEntity(hatStand);
                }
                appliedHat = VadimkaConfig.hatsIndex;
            } else if (appliedHat != VadimkaConfig.hatsIndex) {
                hatStand.setItemSlot(EquipmentSlot.HEAD, createModelStack(hatModel));
                appliedHat = VadimkaConfig.hatsIndex;
            }

            double headYOff = -0.14 - (crouching ? 0.32 : 0.0);
            syncHeadStand(hatStand, player, headYOff, player.getYHeadRot(), Mth.clamp(player.getXRot(), -42.0F, 42.0F));
        }
    }

    private static void syncWingStand(ArmorStand stand, Player player, double offX, double offY, double offZ, float yaw) {
        if (stand == null) return;
        stand.xo = player.xo + offX;
        stand.yo = player.yo + offY;
        stand.zo = player.zo + offZ;
        stand.setPos(player.getX() + offX, player.getY() + offY, player.getZ() + offZ);
        stand.setYRot(yaw);
        stand.setYHeadRot(yaw);
        stand.setYBodyRot(yaw);
        stand.setHeadPose(new Rotations(player.isCrouching() ? 18.0F : 0.0F, 0.0F, 0.0F));
    }

    private static void syncHeadStand(ArmorStand stand, Player player, double offY, float yaw, float pitch) {
        if (stand == null) return;
        stand.xo = player.xo;
        stand.yo = player.yo + offY;
        stand.zo = player.zo;
        stand.setPos(player.getX(), player.getY() + offY, player.getZ());
        stand.setYRot(yaw);
        stand.setYHeadRot(yaw);
        stand.setYBodyRot(yaw);
        stand.setHeadPose(new Rotations(pitch, 0.0F, 0.0F));
    }
}

package ru.vadimka.assistant.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.EnumMap;
import java.util.Map;

/**
 * Рендерер кастомных 3D-моделей Вадимки (v11.0 — встроено прямо в мод, без зависимости от CPM!):
 * - 6 полноценных кастомных многокубических 3D-моделей с пиксель-арт текстурами:
 *   Кибер-Робот (4 живые эмоции на экране!), Кибер-Крыска, Неон-Кот, Синий Аксолотль, Кристалл-Дрон, Мини-Хранитель.
 * - Работает одинаково в мире И в 3D-превью меню [P] при 75+ FPS.
 */
public final class CompanionManager {
    private CompanionManager() {}

    private static ArmorStand companionStand = null;
    private static VadimkaConfig.VadimkaForm spawnedForm = null;
    private static String lastAppliedModelId = "";
    private static int spawnedScale = -1;

    private static final Map<VadimkaConfig.MinionRole, ArmorStand> minions = new EnumMap<>(VadimkaConfig.MinionRole.class);
    private static final Map<VadimkaConfig.VadimkaForm, ArmorStand> guiModels = new EnumMap<>(VadimkaConfig.VadimkaForm.class);
    private static Mob guiVillager = null;

    public static void cleanup() {
        if (companionStand != null) { companionStand.discard(); companionStand = null; }
        spawnedForm = null;
        lastAppliedModelId = "";
        for (ArmorStand m : minions.values()) {
            if (m != null) m.discard();
        }
        minions.clear();
        guiModels.clear();
        guiVillager = null;
    }

    public static ItemStack createCustomModelStack(String modelId) {
        ItemStack stack = new ItemStack(Items.PAPER);
        stack.set(DataComponents.ITEM_MODEL, Identifier.fromNamespaceAndPath(VadimkaConfig.MOD_ID, modelId));
        return stack;
    }

    public static ItemStack createFormModelStack(VadimkaConfig.VadimkaForm form) {
        return createCustomModelStack(resolveModelId(form));
    }

    private static String resolveModelId(VadimkaConfig.VadimkaForm form) {
        if (form == VadimkaConfig.VadimkaForm.CYBER_ROBOT) {
            return switch (VadimkaBrain.getMood()) {
                case HAPPY -> "vadimka_robot_happy";
                case DANGER, ALERT -> "vadimka_robot_danger";
                case CHILL, SLEEPY -> "vadimka_robot_chill";
                default -> "vadimka_robot_calm";
            };
        }
        return form.modelId;
    }

    public static LivingEntity getGuiModel(ClientLevel level, Player player, VadimkaConfig.VadimkaForm form) {
        ArmorStand cached = guiModels.get(form);
        String targetModel = resolveModelId(form);
        if (cached != null && !cached.isRemoved() && cached.level() == level) {
            cached.setItemSlot(EquipmentSlot.HEAD, createCustomModelStack(targetModel));
            return cached;
        }
        ArmorStand stand = createInvisibleModelStand(level, targetModel, 1.0);
        if (stand != null) {
            guiModels.put(form, stand);
            return stand;
        }
        return player;
    }

    public static Mob getGuiVillager(ClientLevel level) {
        if (guiVillager != null && !guiVillager.isRemoved() && guiVillager.level() == level) return guiVillager;
        Mob v = EntityType.VILLAGER.create(level, EntitySpawnReason.LOAD);
        if (v != null) { v.setNoAi(true); v.setSilent(true); guiVillager = v; }
        return guiVillager;
    }

    private static ArmorStand createInvisibleModelStand(ClientLevel level, String modelId, double scale) {
        ArmorStand stand = EntityType.ARMOR_STAND.create(level, EntitySpawnReason.LOAD);
        if (stand == null) return null;
        stand.setInvisible(true);
        stand.setNoGravity(true);
        stand.setSilent(true);
        stand.setInvulnerable(true);
        stand.setNoBasePlate(true);
        stand.setShowArms(false);
        stand.setItemSlot(EquipmentSlot.HEAD, createCustomModelStack(modelId));
        applyScale(stand, scale);
        return stand;
    }

    private static void applyScale(LivingEntity entity, double scale) {
        AttributeInstance inst = entity.getAttribute(Attributes.SCALE);
        if (inst != null) inst.setBaseValue(Mth.clamp(scale, 0.30, 2.0));
    }

    public static void tick(Minecraft mc, ClientLevel level, Player player, int worldTick) {
        if (!VadimkaConfig.companionEnabled) {
            if (companionStand != null || !minions.isEmpty()) cleanup();
            return;
        }

        double effScale = VadimkaConfig.currentForm.worldScale * (VadimkaConfig.companionScalePercent / 100.0);
        String desiredModelId = resolveModelId(VadimkaConfig.currentForm);

        boolean needSpawn = companionStand == null || companionStand.isRemoved()
            || companionStand.level() != level;

        if (needSpawn) {
            if (companionStand != null) { companionStand.discard(); companionStand = null; }
            ArmorStand stand = createInvisibleModelStand(level, desiredModelId, effScale);
            if (stand != null) {
                stand.setId(-77001);
                stand.setCustomName(Component.literal("§b✦ Вадимка"));
                stand.setCustomNameVisible(true);
                stand.setPos(player.getX() + 1.0, player.getY() + 0.3, player.getZ() + 1.0);
                level.addEntity(stand);
                companionStand = stand;
                spawnedForm = VadimkaConfig.currentForm;
                lastAppliedModelId = desiredModelId;
                spawnedScale = VadimkaConfig.companionScalePercent;
            }
        } else {
            if (spawnedForm != VadimkaConfig.currentForm || !desiredModelId.equals(lastAppliedModelId)) {
                companionStand.setItemSlot(EquipmentSlot.HEAD, createCustomModelStack(desiredModelId));
                spawnedForm = VadimkaConfig.currentForm;
                lastAppliedModelId = desiredModelId;
            }
            if (spawnedScale != VadimkaConfig.companionScalePercent) {
                applyScale(companionStand, effScale);
                spawnedScale = VadimkaConfig.companionScalePercent;
            }
        }

        if (companionStand != null) {
            double yawRad = Math.toRadians(player.getYRot());
            double rightX = -Math.cos(yawRad), rightZ = -Math.sin(yawRad);
            double forwardX = -Math.sin(yawRad), forwardZ = Math.cos(yawRad);

            VadimkaBrain.Mood mood = VadimkaBrain.getMood();
            double freq = (VadimkaConfig.vadimkaDanceToBpm && SpotifyBridge.isPlaying()) ? 0.28
                : (mood == VadimkaBrain.Mood.DANGER ? 0.32 : (mood == VadimkaBrain.Mood.SLEEPY ? 0.06 : 0.14));
            double bob = Math.sin(worldTick * freq) * 0.10;

            double tx = player.getX() + rightX * VadimkaConfig.offsetX + forwardX * VadimkaConfig.offsetZ;
            double ty = player.getY() + VadimkaConfig.offsetY - (1.28 * effScale) + bob;
            double tz = player.getZ() + rightZ * VadimkaConfig.offsetX + forwardZ * VadimkaConfig.offsetZ;

            companionStand.xo = companionStand.getX();
            companionStand.yo = companionStand.getY();
            companionStand.zo = companionStand.getZ();
            double nx = Mth.lerp(0.24, companionStand.getX(), tx);
            double ny = Mth.lerp(0.24, companionStand.getY(), ty);
            double nz = Mth.lerp(0.24, companionStand.getZ(), tz);
            companionStand.setPos(nx, ny, nz);
            companionStand.setYRot(player.getYRot());
            companionStand.setYHeadRot(player.getYRot());
            companionStand.setYBodyRot(player.getYRot());

            if (worldTick % 10 == 0) {
                companionStand.setCustomName(Component.literal(mood.tagPrefix + " Вадимка"));
            }
            if (VadimkaConfig.currentProfile != VadimkaConfig.PlayProfile.MAX_FPS && worldTick % 18 == 0) {
                double py = ny + (1.45 * effScale);
                if (mood == VadimkaBrain.Mood.CHILL) {
                    level.addParticle(ParticleTypes.NOTE, nx, py + 0.35, nz, 0.2, 0.04, 0.0);
                } else if (mood == VadimkaBrain.Mood.HAPPY) {
                    level.addParticle(ParticleTypes.HEART, nx, py + 0.35, nz, 0.0, 0.03, 0.0);
                } else {
                    level.addParticle(new DustParticleOptions(mood.color & 0x00FFFFFF, 0.85F), nx, py - 0.15, nz, 0.0, 0.02, 0.0);
                }
            }
        }

        tickMinions(mc, level, player, worldTick);


    }

    private static void tickMinions(Minecraft mc, ClientLevel level, Player player, int worldTick) {
        VadimkaConfig.MinionRole[] roles = VadimkaConfig.MinionRole.values();
        double yawRad = Math.toRadians(player.getYRot());
        for (int i = 0; i < roles.length; i++) {
            VadimkaConfig.MinionRole role = roles[i];
            boolean on = VadimkaConfig.minionsEnabled && Boolean.TRUE.equals(VadimkaConfig.activeMinions.get(role));
            ArmorStand existing = minions.get(role);
            if (!on) {
                if (existing != null) { existing.discard(); minions.remove(role); }
                continue;
            }
            if (existing == null || existing.isRemoved() || existing.level() != level) {
                if (existing != null) existing.discard();
                ArmorStand m = createInvisibleModelStand(level, "vadimka_drone", 0.45);
                if (m != null) {
                    m.setId(-77010 - i);
                    m.setCustomName(Component.literal(VadimkaConfig.compactNameplates ? role.compactTag : role.fullTag));
                    m.setCustomNameVisible(true);
                    m.setPos(player.getX(), player.getY() + 0.8, player.getZ());
                    level.addEntity(m);
                    minions.put(role, m);
                    existing = m;
                }
            }
            if (existing != null) {
                double slotAng = yawRad + Math.PI + ((i - 1.5) * 0.72);
                double mtx = player.getX() - Math.sin(slotAng) * 2.1;
                double mtz = player.getZ() + Math.cos(slotAng) * 2.1;
                double mty = player.getY() + 0.95 + Math.sin(worldTick * 0.11 + i * 1.5) * 0.15;

                if (VadimkaConfig.minionsSmartAi) {
                    if (role == VadimkaConfig.MinionRole.COLLECTOR && VadimkaConfig.nearestLootPos != null) {
                        mtx = VadimkaConfig.nearestLootPos.x; mty = VadimkaConfig.nearestLootPos.y + 0.25; mtz = VadimkaConfig.nearestLootPos.z;
                    } else if (role == VadimkaConfig.MinionRole.SCOUT && VadimkaConfig.nearestHostilePos != null && VadimkaConfig.nearestHostileDist < 16.0) {
                        Vec3 mid = player.position().lerp(VadimkaConfig.nearestHostilePos, 0.45);
                        mtx = mid.x; mty = mid.y + 1.1; mtz = mid.z;
                    } else if (role == VadimkaConfig.MinionRole.BUILDER && mc.hitResult instanceof BlockHitResult bhr
                            && bhr.getType() == HitResult.Type.BLOCK && !player.getMainHandItem().isEmpty()) {
                        Vec3 hit = bhr.getLocation();
                        if (hit.distanceToSqr(player.position()) < 36.0) { mtx = hit.x; mty = hit.y + 0.35; mtz = hit.z; }
                    }
                }
                existing.xo = existing.getX(); existing.yo = existing.getY(); existing.zo = existing.getZ();
                existing.setPos(Mth.lerp(0.16, existing.getX(), mtx), Mth.lerp(0.16, existing.getY(), mty), Mth.lerp(0.16, existing.getZ(), mtz));
                float mYaw = (float) (Mth.atan2(player.getZ() - existing.getZ(), player.getX() - existing.getX()) * (180.0 / Math.PI)) - 90.0F;
                existing.setYRot(mYaw); existing.setYHeadRot(mYaw);
            }
        }
    }

}

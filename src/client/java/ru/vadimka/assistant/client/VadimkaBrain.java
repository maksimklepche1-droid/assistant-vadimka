package ru.vadimka.assistant.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

/**
 * «Живой мозг» Вадимки v10.0 ALIVE:
 * - Динамическое настроение (Спокоен / Доволен / В фокусе / Начеку / Тревога / Вайб / Устал)
 * - Прокачка уровня (XP + титулы за действия, добычу, структуры, торги и бои)
 * - Бодрость (0..100%) — тратится в задачах, восстанавливается на базе или под музыку
 * - Умные ситуационные реплики с жёстким антиспамом (молчит в PvP и в Тихом режиме)
 */
public final class VadimkaBrain {
    private VadimkaBrain() {}

    public enum Mood {
        CALM("Спокоен", "§b✦", 0xFF22D3EE),
        HAPPY("Доволен", "§a☺", 0xFF4ADE80),
        FOCUSED("В фокусе", "§e⚙", 0xFFFACC15),
        ALERT("Начеку", "§6!", 0xFFF97316),
        DANGER("Тревога!", "§c⚠", 0xFFEF4444),
        CHILL("Вайб ♫", "§d♫", 0xFFC084FC),
        SLEEPY("Чилит", "§7zZ", 0xFF94A3B8);

        public final String russianName;
        public final String tagPrefix;
        public final int color;

        Mood(String russianName, String tagPrefix, int color) {
            this.russianName = russianName;
            this.tagPrefix = tagPrefix;
            this.color = color;
        }
    }

    private static Mood currentMood = Mood.CALM;
    private static int xp = 0;
    private static int level = 1;
    private static float energy = 100.0F;
    private static int idleTicks = 0;
    private static int happyBoostTicks = 0;

    // Антиспам для ситуационных реплик
    private static boolean wasRaining = false;
    private static boolean wasNight = false;
    private static boolean wasInBase = false;
    private static long lastLowHpRemarkMs = 0L;
    private static long lastWeatherRemarkMs = 0L;
    private static long lastNightRemarkMs = 0L;
    private static long lastToolWarnMs = 0L;
    private static long lastBaseWelcomeMs = 0L;

    public static Mood getMood() { return currentMood; }
    public static int getLevel() { return level; }
    public static int getXp() { return xp; }
    public static int getNextLevelXp() { return level * 120; }
    public static int getEnergyPercent() { return Math.round(energy); }

    public static String getRankTitle() {
        return switch (level) {
            case 1 -> "Новичок";
            case 2 -> "Следопыт";
            case 3 -> "Инженер";
            case 4 -> "Мастер Базы";
            case 5 -> "Кибер-Ветеран";
            default -> "Легенда NEXUS";
        };
    }

    public static String getCompactHudLabel() {
        return currentMood.russianName + " • Lv." + level;
    }

    public static String getFullStatusReport() {
        return "Настроение: " + currentMood.russianName
            + " | Уровень: " + level + " (" + getRankTitle() + ", XP " + xp + "/" + getNextLevelXp() + ")"
            + " | Бодрость: " + getEnergyPercent() + "%"
            + " | Профиль: " + VadimkaConfig.currentProfile.title
            + " | Место: " + BaseAnalyzer.getContext().label + " (" + BaseAnalyzer.getCozyScore() + "%).";
    }

    public static void addXp(int amount, String reason) {
        if (amount <= 0) return;
        xp += amount;
        happyBoostTicks = Math.max(happyBoostTicks, 140);
        int need = getNextLevelXp();
        while (xp >= need) {
            xp -= need;
            level++;
            energy = 100.0F;
            need = getNextLevelXp();
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                mc.player.playSound(SoundEvents.PLAYER_LEVELUP, 0.7F, 1.25F);
            }
            VadimkaConfig.narrate("★ Уровень Вадимки повышен до Lv." + level + " («" + getRankTitle() + "»)!");
        }
    }

    public static void resetSessionState() {
        currentMood = Mood.CALM;
        idleTicks = 0;
        happyBoostTicks = 0;
        wasRaining = false;
        wasNight = false;
        wasInBase = false;
    }

    public static void tick(Minecraft mc, ClientLevel world, Player player, int worldTick, boolean playerMoved) {
        if (happyBoostTicks > 0) happyBoostTicks--;
        if (playerMoved) idleTicks = 0;
        else idleTicks++;

        // Обновление раз в 10 тиков (0.5 сек) — практически нулевая нагрузка!
        if (worldTick % 10 != 0) return;

        boolean busy = PathfinderAStar.isActive()
            || VillagerRoller.isRunning()
            || VaultHelper.isSniperArmed()
            || ActionEngine.getCurrentTask() != ActionEngine.TaskType.NONE;

        boolean lowHp = player.getHealth() <= 7.0F;
        boolean danger = lowHp || VadimkaConfig.threatBehindPlayer
            || VadimkaConfig.nearestHostileDist < 7.0
            || VadimkaConfig.fallDropBlocks >= 6;
        boolean alert = !danger && (VadimkaConfig.nearestHostileDist < 16.0 || isMainHandLowDurability(player));

        // 1. Вычисляем настроение Вадимки
        if (danger) {
            currentMood = Mood.DANGER;
        } else if (busy) {
            currentMood = Mood.FOCUSED;
        } else if (alert) {
            currentMood = Mood.ALERT;
        } else if (SpotifyBridge.isPlaying()) {
            currentMood = Mood.CHILL;
        } else if (happyBoostTicks > 0 || BaseAnalyzer.isInCozyBase()) {
            currentMood = Mood.HAPPY;
        } else if (idleTicks > 1800) { // > 90 секунд без движения
            currentMood = Mood.SLEEPY;
        } else {
            currentMood = Mood.CALM;
        }

        // 2. Обновляем Бодрость (плавно)
        if (busy) {
            energy = Mth.clamp(energy - 0.12F, 15.0F, 100.0F);
        } else if (BaseAnalyzer.isInCozyBase() || SpotifyBridge.isPlaying()) {
            energy = Mth.clamp(energy + 0.65F, 0.0F, 100.0F);
        } else {
            energy = Mth.clamp(energy + 0.15F, 0.0F, 100.0F);
        }

        // Небольшой пассивный XP за исследование мира
        if (worldTick % 400 == 0 && playerMoved) {
            addXp(3, null);
        }

        // 3. Ситуационные реплики (отключены в PvP-профиле и в Тихом режиме!)
        if (!VadimkaConfig.smartRemarksEnabled || VadimkaConfig.quietMode
                || VadimkaConfig.currentProfile == VadimkaConfig.PlayProfile.PVP) {
            return;
        }

        long now = System.currentTimeMillis();

        // Предупреждение о малом ХП
        if (lowHp && (now - lastLowHpRemarkMs) > 45000L) {
            lastLowHpRemarkMs = now;
            VadimkaConfig.showToast("⚠ Вадимка: Мало ХП (" + (int) Math.ceil(player.getHealth()) + "), поешь или возьми тотем!", 85);
        }

        // Предупреждение о поломке инструмента
        if (VadimkaConfig.warnAxeDurability && isMainHandLowDurability(player) && (now - lastToolWarnMs) > 60000L) {
            lastToolWarnMs = now;
            ItemStack hand = player.getMainHandItem();
            int left = hand.getMaxDamage() - hand.getDamageValue();
            VadimkaConfig.showToast("⚠ Вадимка: «" + hand.getHoverName().getString() + "» скоро сломается (" + left + ")!", 85);
        }

        // Смена погоды (дождь / гроза)
        boolean raining = world.isRaining();
        if (raining && !wasRaining && (now - lastWeatherRemarkMs) > 120000L) {
            lastWeatherRemarkMs = now;
            String wMsg = world.isThundering()
                ? "Началась гроза! Осторожнее с молниями и заряженными криперами."
                : "Пошёл дождь — в такую погоду трезубец с Тягуном летит как ракета!";
            VadimkaConfig.showToast("✦ " + wMsg, 85);
        }
        wasRaining = raining;

        // Наступление ночи
        long dayTime = world.getDayTime() % 24000L;
        boolean night = dayTime >= 13000L && dayTime <= 23000L;
        if (night && !wasNight && !BaseAnalyzer.isInCozyBase() && (now - lastNightRemarkMs) > 180000L) {
            lastNightRemarkMs = now;
            VadimkaConfig.showToast("✦ Темнеет! Держу сонар и радар наготове.", 80);
        }
        wasNight = night;

        // Возвращение на уютную базу
        boolean inBase = BaseAnalyzer.isInCozyBase();
        if (inBase && !wasInBase && (now - lastBaseWelcomeMs) > 120000L) {
            lastBaseWelcomeMs = now;
            VadimkaConfig.showToast("☺ С возвращением на базу! Уют: " + BaseAnalyzer.getCozyScore() + "%.", 75);
        }
        wasInBase = inBase;
    }

    private static boolean isMainHandLowDurability(Player player) {
        ItemStack hand = player.getMainHandItem();
        if (hand.isEmpty() || !hand.isDamageableItem() || hand.getMaxDamage() <= 0) return false;
        int left = hand.getMaxDamage() - hand.getDamageValue();
        return left > 0 && left <= 12;
    }
}

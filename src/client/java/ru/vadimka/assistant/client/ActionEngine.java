package ru.vadimka.assistant.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Умный движок команд Вадимки v11.0 (0 спама в чате, 1 чёткий ответ на команду):
 * 1. БОЙ: понимает русские падежи (голема/голему/големов -> iron_golem!), знает 45+ мобов,
 *    бьёт цель прямо под прицелом, считает дистанцию по хитбоксу (крупных големов бьёт чётко!).
 * 2. КОПАНИЕ: реально слушается команды — «копай вниз», «копай лестницей», «копай вверх»,
 *    «копай 3х3», «копай вперёд», «копай здесь/сломай», «копай камень/дерево/железо/алмаз»!
 * 3. ЖИТЕЛЬ И ХРАНИЛИЩЕ: «выбей починку у жителя [до 18]», «выбей трезубец в хранилище».
 * 4. НАВИГАЦИЯ: 3D A* автопилот («!дом», «!к дому», «!беги», «!плыви», «!деревня», «!испытания»).
 */
public final class ActionEngine {
    private ActionEngine() {}

    public enum TaskType {
        NONE("Свободен"),
        SWIMMING("Плыву"),
        DIG_SMART("Копаю"),
        MINE_RESOURCE("Добываю"),
        COMBAT_HUNT("Бой");

        public final String title;
        TaskType(String title) { this.title = title; }
    }

    public enum DigPattern {
        FORWARD_1X2("туннель вперёд"),
        STAIRS_DOWN("лестница вниз"),
        SAFE_DOWN("шахта 2х1 вниз"),
        UP_CEILING("проход вверх"),
        HALL_3X3("зал 3х3"),
        SINGLE_LOOK("блок под прицелом");

        public final String label;
        DigPattern(String label) { this.label = label; }
    }

    private static final Pattern PRICE_PATTERN = Pattern.compile("(?:до|<=|за)\\s*(\\d{1,2})");

    private static TaskType currentTask = TaskType.NONE;
    private static String activeTaskDetail = "";
    private static int swimTicksLeft = 0;

    // Состояние умного копания
    private static DigPattern digPattern = DigPattern.FORWARD_1X2;
    private static Direction digLockedDir = Direction.NORTH;
    private static BlockPos digAnchorPos = null;
    private static String resourceQuery = "";
    private static BlockPos miningTargetPos = null;
    private static boolean miningStarted = false;
    private static int mineTicks = 0;
    private static int minedCount = 0;

    // Состояние боя + счётчик убийств (по умолчанию 1, или точное число «убей 5 зомби», или «убей всех»)
    private static String huntQuery = "";
    private static int huntEntityId = -1;
    private static int huntRetargetTicks = 0;
    private static int huntGoalCount = 1;   // -1 = всех вокруг
    private static int huntKilledCount = 0;

    public static TaskType getCurrentTask() { return currentTask; }

    public static String getActiveSummary() {
        if (currentTask != TaskType.NONE) {
            return currentTask.title + (activeTaskDetail.isEmpty() ? "" : (": " + activeTaskDetail));
        }
        if (PathfinderAStar.isActive()) return PathfinderAStar.getStatusLine();
        if (VillagerRoller.isRunning()) return "Житель: " + VillagerRoller.getStatusText();
        if (VaultHelper.isSniperArmed()) return "Хранилище: " + VaultHelper.getLiveDisplayStatus();
        return "Свободен";
    }

    public static void stopAll(Minecraft mc, boolean announce) {
        boolean hadSomething = currentTask != TaskType.NONE || PathfinderAStar.isActive()
            || VillagerRoller.isRunning() || VaultHelper.isSniperArmed();
        currentTask = TaskType.NONE;
        activeTaskDetail = "";
        miningTargetPos = null;
        miningStarted = false;
        digAnchorPos = null;
        huntEntityId = -1;
        huntGoalCount = 1;
        huntKilledCount = 0;
        swimTicksLeft = 0;
        VaultHelper.setSniperArmed(false);
        if (mc != null) {
            if (mc.options != null) {
                mc.options.keyUp.setDown(false);
                mc.options.keyJump.setDown(false);
                mc.options.keyDown.setDown(false);
            }
            if (mc.gameMode != null) {
                try { mc.gameMode.stopDestroyBlock(); } catch (Throwable ignored) {}
            }
            PathfinderAStar.stop(mc, false);
        }
        VillagerRoller.stop("Остановлено");
        if (announce && hadSomething) {
            VadimkaConfig.showToast("Все задачи остановлены", 45);
        }
    }

    // =========================================================================
    // РАЗБОР КОМАНД (СТРОГО 1 КОРОТКИЙ ОТВЕТ — БЕЗ ДУБЛЕЙ И СПАМА!)
    // =========================================================================

    public static String executeCommand(String raw) {
        Minecraft mc = Minecraft.getInstance();
        Player p = mc.player;
        if (p == null || mc.level == null) return "Зайди в мир!";

        String low = raw.toLowerCase(Locale.ROOT)
            .replace("вадимка", "")
            .replace("вадим", "")
            .replace("vadimka", "")
            .replace(",", " ")
            .replace(".", " ")
            .replace("!", " ")
            .trim();

        if (low.isEmpty() || low.equals("привет") || low.equals("ку") || low.equals("тут")) {
            return "На связи! Пиши: убей голема / копай вниз / копай лестницей / копай 3х3 / добудь дерево / выбей починку у жителя / !к дому / !стоп.";
        }
        if (low.contains("помощ") || low.contains("команд") || low.contains("help")) {
            return "Команды: убей <моб>, ударь, копай [вниз|лестницей|вверх|3х3|вперёд|<блок>], добудь <блок>, выбей <лут> в хранилище, выбей <чары> у жителя, !дом, !к дому, !база, !профиль <фпс|пвп|база|шахта>, !стоп.";
        }

        // 1. СТОП
        if (low.equals("стоп") || low.equals("стой") || low.contains("остановис") || low.contains("отмен") || low.contains("хватит")) {
            stopAll(mc, false);
            return "Остановил всё. Управление у тебя.";
        }

        // 2. БАЗА / ПРОФИЛИ / НАСТРОЕНИЕ
        if (low.contains("база") || low.contains("уют") || low.contains("оцени дом")) {
            return BaseAnalyzer.evaluateNowAndDescribe(mc.level, p.blockPosition());
        }
        if (low.contains("настроен") || low.contains("уровен") || low.contains("статус") || low.contains("бодрост")) {
            return VadimkaBrain.getFullStatusReport();
        }
        if (low.contains("профил") || low.contains("режим")) {
            if (low.contains("фпс") || low.contains("fps") || low.contains("макс")) {
                VadimkaConfig.applyProfile(VadimkaConfig.PlayProfile.MAX_FPS);
                return "Профиль «Макс. FPS» включён.";
            }
            if (low.contains("пвп") || low.contains("pvp") || low.contains("бой")) {
                VadimkaConfig.applyProfile(VadimkaConfig.PlayProfile.PVP);
                return "Профиль «Бой и PvP» включён.";
            }
            if (low.contains("торг") || low.contains("баз") || low.contains("жител")) {
                VadimkaConfig.applyProfile(VadimkaConfig.PlayProfile.TRADER);
                return "Профиль «База и Торги» включён.";
            }
            VadimkaConfig.applyProfile(VadimkaConfig.PlayProfile.EXPLORER);
            return "Профиль «Исследователь» включён.";
        }

        // 3. ВЫБЕЙ (ХРАНИЛИЩЕ ИЛИ КНИГА У ЖИТЕЛЯ) — ДО БОЯ!
        if (low.contains("выбей") || low.contains("выбить") || low.contains("достань") || low.contains("вытащи") || low.contains("снайпер")) {
            return handleLootOrEnchantRequest(mc, low);
        }

        // 4. ПЕРЕБОР ЖИТЕЛЯ
        if (low.contains("перебор") || low.contains("кафедр") || low.contains("библиотекар") || low.contains("сброс торг")) {
            stopAll(mc, false);
            applyEnchantAndPriceFromText(low);
            return VillagerRoller.start();
        }

        // 5. ПЛЫВИ
        if (low.contains("плыв") || low.contains("swim")) {
            stopAll(mc, false);
            currentTask = TaskType.SWIMMING;
            swimTicksLeft = 400;
            activeTaskDetail = "на поверхности";
            return "Плыву вперёд (S / Shift — стоп).";
        }

        // 6. УМНОЕ КОПАНИЕ И ДОБЫЧА (понимает вниз / лестницей / вверх / 3х3 / вперёд / здесь / конкретный блок!)
        if (low.contains("копай") || low.contains("выкопай") || low.contains("прокопай") || low.contains("сломай")
                || low.contains("туннел") || low.contains("лестниц") || low.contains("шахт")) {
            return handleSmartDigCommand(mc, p, low);
        }

        if (low.contains("добудь") || low.contains("добывай") || low.contains("накопай") || low.contains("сруби")) {
            stopAll(mc, false);
            String res = cleanResourceQuery(low);
            if (res.isEmpty()) res = "дерево";
            return startMineResource(res);
        }

        // 7. УДАРЬ (целое слово бей / ударь — сначала бьёт цель под прицелом!)
        if (low.contains("удар") || low.equals("бей") || low.startsWith("бей ") || low.contains(" бей")) {
            return performSingleStrike(mc, mc.level, p);
        }

        // 8. УБЕЙ [число|всех] <моб> — СЧЁТЧИК УБИЙСТВ + ГОЛЕМЫ + ВСЕ 45+ МОБОВ + ПАДЕЖИ!
        if (low.contains("убей") || low.contains("атакуй") || low.contains("завали") || low.contains("уничтож") || low.contains("охот")) {
            stopAll(mc, false);
            String cleaned = low
                .replace("убей", "").replace("атакуй", "").replace("завали", "").replace("уничтож", "").replace("охот", "")
                .replace("пожалуйста", "").replace("пж", "").replace("мне", "")
                .replace("ближайшего", "").replace("ближайшую", "").replace("штук", "").replace("штуки", "").replace("моба", "").replace("врага", "").trim();

            int parsedGoal = extractKillGoalCount(cleaned);
            String rawTarget = stripCountWords(cleaned);

            LivingEntity initialTarget = findBestTarget(mc, mc.level, p, rawTarget, 32.0);
            if (initialTarget == null) {
                return "Не вижу «" + (rawTarget.isEmpty() ? "врагов" : rawTarget) + "» в радиусе 32 блоков.";
            }

            currentTask = TaskType.COMBAT_HUNT;
            huntQuery = rawTarget;
            huntEntityId = initialTarget.getId();
            huntRetargetTicks = 0;
            huntGoalCount = parsedGoal;
            huntKilledCount = 0;
            String cntLabel = (huntGoalCount < 0) ? "всех" : ("0/" + huntGoalCount);
            activeTaskDetail = initialTarget.getName().getString() + " [" + cntLabel + "]";
            return "Атакую «" + initialTarget.getName().getString() + "» (цель: "
                + (huntGoalCount < 0 ? "всех рядом" : (huntGoalCount + " шт.")) + ", Shift — стоп).";
        }

        // 9. ДОМ / АВТОПИЛОТ / БЕГИ
        if (low.equals("дом") || low.contains("задай дом") || low.contains("сохрани дом") || low.contains("тут дом")) {
            VadimkaConfig.homeWaypoint = p.blockPosition().immutable();
            VadimkaConfig.setNavigationTarget(VadimkaConfig.homeWaypoint, "Дом", 0xFF22D3EE);
            return "Дом сохранён (" + VadimkaConfig.homeWaypoint.getX() + ", " + VadimkaConfig.homeWaypoint.getY() + ", " + VadimkaConfig.homeWaypoint.getZ() + ").";
        }
        if (low.contains("к дому") || low.contains("домой")) {
            if (VadimkaConfig.homeWaypoint == null) return "Сначала задай Дом командой !дом.";
            stopAll(mc, false);
            VadimkaConfig.setNavigationTarget(VadimkaConfig.homeWaypoint, "Дом", 0xFF22D3EE);
            PathfinderAStar.startPathTo(VadimkaConfig.homeWaypoint, 2.2, "Дом", null);
            int dist = (int) Math.sqrt(p.blockPosition().distSqr(VadimkaConfig.homeWaypoint));
            return "Веду домой по A* (" + dist + "м, S/Shift — стоп).";
        }
        if (low.contains("беги") || low.startsWith("иди") || low.contains(" иди") || low.contains("веди") || low.contains("автопилот")) {
            if (low.contains("деревн")) { stopAll(mc, false); StructureLocator.locate(VadimkaConfig.StructureTarget.VILLAGE, true); return "Ищу Деревню и запускаю A*."; }
            if (low.contains("дворец") || low.contains("испытан")) { stopAll(mc, false); StructureLocator.locate(VadimkaConfig.StructureTarget.TRIAL_CHAMBER, true); return "Ищу Дворец испытаний и запускаю A*."; }
            if (VadimkaConfig.activeNavTarget != null && !low.contains("вперёд") && !low.contains("вперед")) {
                stopAll(mc, false);
                PathfinderAStar.startPathTo(VadimkaConfig.activeNavTarget, 2.4, VadimkaConfig.activeNavTitle, null);
                return "Веду по A* к «" + VadimkaConfig.activeNavTitle + "» (S/Shift — стоп).";
            }
            stopAll(mc, false);
            Vec3 look = p.getLookAngle();
            BlockPos ahead = BlockPos.containing(p.getX() + look.x * 25.0, p.getY(), p.getZ() + look.z * 25.0);
            VadimkaConfig.setNavigationTarget(ahead, "Вперёд", 0xFF4ADE80);
            PathfinderAStar.startPathTo(ahead, 2.2, "Вперёд 25м", null);
            return "Бегу вперёд 25м по A* (S/Shift — стоп).";
        }

        // 10. СТРУКТУРЫ
        if (low.contains("деревн") || low.contains("village")) { StructureLocator.locate(VadimkaConfig.StructureTarget.VILLAGE, false); return "Ищу Деревню..."; }
        if (low.contains("испытан") || low.contains("дворец") || low.contains("данж") || low.contains("trial")) { StructureLocator.locate(VadimkaConfig.StructureTarget.TRIAL_CHAMBER, false); return "Ищу Дворец испытаний..."; }
        if (low.contains("крепост") || low.contains("энд") || low.contains("stronghold")) { StructureLocator.locate(VadimkaConfig.StructureTarget.STRONGHOLD, false); return "Ищу Крепость Энда..."; }
        if (low.contains("город") || low.contains("древн") || low.contains("ancient")) { StructureLocator.locate(VadimkaConfig.StructureTarget.ANCIENT_CITY, false); return "Ищу Древний город..."; }
        if (low.contains("особняк") || low.contains("mansion")) { StructureLocator.locate(VadimkaConfig.StructureTarget.MANSION, false); return "Ищу Лесной особняк..."; }
        if (low.contains("аванпост") || low.contains("outpost")) { StructureLocator.locate(VadimkaConfig.StructureTarget.OUTPOST, false); return "Ищу Аванпост..."; }
        if (low.contains("монумент") || low.contains("океан") || low.contains("monument")) { StructureLocator.locate(VadimkaConfig.StructureTarget.MONUMENT, false); return "Ищу Монумент океана..."; }
        if (low.contains("портал") || low.contains("portal")) { StructureLocator.locate(VadimkaConfig.StructureTarget.RUINED_PORTAL, false); return "Ищу Портал в Незер..."; }

        // 11. ХРАНИЛИЩА И ЛАРЧИКИ
        if (low.contains("открой")) return VaultHelper.openChestOrArmVault();
        if (low.contains("найд") || low.contains("ларчик") || low.contains("сундук")) {
            String q = low.replace("найди", "").replace("найти", "").replace("ларчик", "").replace("сундук", "").trim();
            if (VadimkaConfig.rememberedChests.isEmpty()) return "Открой сундуки ПКМ — я запомню лут.";
            for (VadimkaConfig.ChestRecord cr : VadimkaConfig.rememberedChests.values()) {
                for (var e : cr.items.entrySet()) {
                    if (q.isEmpty() || e.getKey().toLowerCase(Locale.ROOT).contains(q)) {
                        VadimkaConfig.setNavigationTarget(cr.pos, e.getKey(), 0xFFF59E0B);
                        return "Нашёл «" + e.getKey() + "» (x" + e.getValue() + ") — маяк поставлен.";
                    }
                }
            }
            return "Вещь «" + q + "» в запомненных сундуках не найдена.";
        }

        // 12. SPOTIFY
        if (low.contains("следующ") || low.contains("next") || low.contains("скип")) { SpotifyBridge.sendCommand("NEXT"); return "Следующий трек."; }
        if (low.contains("предыдущ") || low.contains("prev")) { SpotifyBridge.sendCommand("PREV"); return "Предыдущий трек."; }
        if (low.contains("пауз") || low.contains("плей") || low.contains("play") || low.contains("pause")) { SpotifyBridge.sendCommand("TOGGLE"); return "Play / Pause."; }
        if (low.contains("трек") || low.contains("музык") || low.contains("спотифай") || low.contains("spotify")) {
            return SpotifyBridge.isConnected()
                ? ((SpotifyBridge.isPlaying() ? "▶ " : "⏸ ") + SpotifyBridge.getArtist() + " — " + SpotifyBridge.getTitle())
                : "Включи трек в Spotify на ПК.";
        }

        // 13. СМЕНА 3D-МОДЕЛИ
        if (low.contains("робот") || low.contains("robot")) { VadimkaConfig.currentForm = VadimkaConfig.VadimkaForm.CYBER_ROBOT; return "3D-модель: Кибер-Робот!"; }
        if (low.contains("крыс") || low.contains("rat")) { VadimkaConfig.currentForm = VadimkaConfig.VadimkaForm.CYBER_RAT; return "3D-модель: Кибер-Крыска!"; }
        if (low.contains("кот") || low.contains("кошк") || low.contains("бор") || low.contains("cat")) { VadimkaConfig.currentForm = VadimkaConfig.VadimkaForm.NEON_CAT; return "3D-модель: Неон-Кот!"; }
        if (low.contains("аксолотл") || low.contains("axolotl")) { VadimkaConfig.currentForm = VadimkaConfig.VadimkaForm.BLUE_AXOLOTL; return "3D-модель: Синий Аксолотль!"; }
        if (low.contains("дрон") || low.contains("drone")) { VadimkaConfig.currentForm = VadimkaConfig.VadimkaForm.CRYSTAL_DRONE; return "3D-модель: Кристалл-Дрон!"; }
        if (low.contains("варден") || low.contains("хранител") || low.contains("warden")) { VadimkaConfig.currentForm = VadimkaConfig.VadimkaForm.MINI_WARDEN; return "3D-модель: Мини-Хранитель!"; }

        return "Не понял команду. Напиши !помощь для списка.";
    }

    // =========================================================================
    // УМНЫЙ РАЗБОР КОПАНИЯ
    // =========================================================================

    private static String handleSmartDigCommand(Minecraft mc, Player p, String low) {
        stopAll(mc, false);

        // 1. Проверяем, просят ли копать конкретный ресурс (например «копай железо», «копай камень», «копай дерево»)
        String maybeRes = cleanResourceQuery(low);
        if (isKnownResourceKeyword(maybeRes)) {
            return startMineResource(maybeRes);
        }

        // 2. Определяем нужный режим копания
        if (low.contains("лестниц") || low.contains("ступен") || (low.contains("вниз") && low.contains("впер"))) {
            digPattern = DigPattern.STAIRS_DOWN;
        } else if (low.contains("вниз") || low.contains("под себя") || low.contains("под собой") || low.contains("глубоко") || low.contains("шахт")) {
            digPattern = DigPattern.SAFE_DOWN;
        } else if (low.contains("вверх") || low.contains("наверх") || low.contains("потолок")) {
            digPattern = DigPattern.UP_CEILING;
        } else if (low.contains("3х3") || low.contains("3x3") || low.contains("3 на 3") || low.contains("широк")) {
            digPattern = DigPattern.HALL_3X3;
        } else if (low.contains("здесь") || low.contains("этот") || low.contains("сломай")) {
            digPattern = DigPattern.SINGLE_LOOK;
            if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
                digAnchorPos = bhr.getBlockPos().immutable();
            } else {
                return "Наведи прицел на блок, который нужно сломать.";
            }
        } else {
            // Если игрок смотрит сильно вниз (> 55°) — копаем вниз; сильно вверх (< -50°) — вверх; иначе вперёд!
            if (p.getXRot() > 55.0F) digPattern = DigPattern.SAFE_DOWN;
            else if (p.getXRot() < -50.0F) digPattern = DigPattern.UP_CEILING;
            else digPattern = DigPattern.FORWARD_1X2;
        }

        currentTask = TaskType.DIG_SMART;
        digLockedDir = p.getDirection();
        if (digPattern != DigPattern.SINGLE_LOOK) {
            digAnchorPos = p.blockPosition().immutable();
        }
        miningTargetPos = null;
        miningStarted = false;
        minedCount = 0;
        activeTaskDetail = digPattern.label;
        return "Копаю: " + digPattern.label + " (Shift — стоп).";
    }

    private static String startMineResource(String res) {
        currentTask = TaskType.MINE_RESOURCE;
        resourceQuery = res;
        miningTargetPos = null;
        miningStarted = false;
        minedCount = 0;
        activeTaskDetail = res;
        return "Добываю «" + res + "» вокруг (Shift — стоп).";
    }

    private static String cleanResourceQuery(String low) {
        return low
            .replace("копай", "").replace("выкопай", "").replace("прокопай", "").replace("сломай", "")
            .replace("добудь", "").replace("добывай", "").replace("накопай", "").replace("сруби", "")
            .replace("мне", "").replace("немного", "").replace("пожалуйста", "").replace("пж", "")
            .replace("руду", "").replace("руды", "").replace("блоки", "").replace("блок", "")
            .trim();
    }

    private static boolean isKnownResourceKeyword(String q) {
        if (q.isEmpty()) return false;
        return q.contains("дерев") || q.contains("бревн") || q.contains("дуб") || q.contains("берез") || q.contains("берёз") || q.contains("ель")
            || q.contains("камен") || q.contains("булыж") || q.contains("сланец")
            || q.contains("желез") || q.contains("угол") || q.contains("алмаз") || q.contains("золот")
            || q.contains("мед") || q.contains("изумр") || q.contains("лазур") || q.contains("редстоун")
            || q.contains("песок") || q.contains("песк") || q.contains("земл") || q.contains("дёрн") || q.contains("дерн") || q.contains("грав") || q.contains("глин");
    }

    private static String handleLootOrEnchantRequest(Minecraft mc, String low) {
        stopAll(mc, false);

        // Порыв ветра (Wind Burst) НИКОГДА не продаётся у жителей — он падает ТОЛЬКО из Зловещего хранилища!
        boolean isWindBurst = low.contains("порыв") || low.contains("ветра") || low.contains("ветер") || low.contains("wind_burst") || low.contains("wind burst");
        if (isWindBurst) {
            return VaultHelper.armSniperFromQuery("порыв ветра");
        }

        boolean explicitlyVault = low.contains("хранилищ") || low.contains("ларчик") || low.contains("vault")
            || low.contains("булав") || low.contains("mace") || low.contains("молот")
            || low.contains("трезуб") || low.contains("ядр") || low.contains("яблок") || low.contains("бутыл")
            || low.contains("арбалет");

        boolean mentionsVillager = low.contains("жител") || low.contains("библиотекар") || low.contains("кафедр") || low.contains("торг");
        int foundEnchant = findEnchantIndexInText(low);

        if (mentionsVillager || (foundEnchant >= 0 && !explicitlyVault) || (low.contains("книг") && !explicitlyVault)) {
            applyEnchantAndPriceFromText(low);
            return VillagerRoller.start();
        }

        String itemPart = low
            .replace("выбей", "").replace("выбить", "").replace("достань", "").replace("вытащи", "").replace("снайпер", "")
            .replace("из хранилища", "").replace("в хранилище", "").replace("хранилища", "").replace("хранилище", "")
            .replace("из ларчика", "").replace("в ларчике", "").replace("ларчика", "").replace("ларчик", "")
            .replace("мне", "").replace("пожалуйста", "").replace("пж", "").trim();

        return VaultHelper.armSniperFromQuery(itemPart);
    }

    private static int findEnchantIndexInText(String low) {
        for (int i = 0; i < VadimkaConfig.ENCHANT_GOALS.size(); i++) {
            for (String alias : VadimkaConfig.ENCHANT_GOALS.get(i).chatAliases) {
                if (low.contains(alias)) return i;
            }
        }
        return -1;
    }

    private static void applyEnchantAndPriceFromText(String low) {
        int idx = findEnchantIndexInText(low);
        if (idx >= 0) {
            VadimkaConfig.targetEnchantIndex = idx;
            VadimkaConfig.customEnchantQuery = "";
        } else {
            String extra = low
                .replace("выбей", "").replace("перебор", "").replace("книгу", "").replace("книг", "")
                .replace("на ", "").replace("у жителя", "").replace("жителя", "").replace("житель", "")
                .replace("библиотекаря", "").replace("кафедру", "").replace("мне", "").replace("пожалуйста", "")
                .replaceAll("(?:до|<=|за)\\s*\\d{1,2}", "").trim();
            VadimkaConfig.customEnchantQuery = extra.length() >= 3 ? extra : "";
        }
        Matcher m = PRICE_PATTERN.matcher(low);
        if (m.find()) {
            try {
                int p = Integer.parseInt(m.group(1));
                if (p >= 5 && p <= 64) VadimkaConfig.maxEmeraldPrice = p;
            } catch (NumberFormatException ignored) {}
        }
    }

    // =========================================================================
    // ТИК ВЫПОЛНЕНИЯ ЗАДАЧ
    // =========================================================================

    public static void tick(Minecraft mc, ClientLevel level, Player player) {
        if (currentTask == TaskType.NONE) return;
        if (mc.screen != null) return;

        if (VadimkaConfig.autoReturnControl && (mc.options.keyShift.isDown()
                || (currentTask != TaskType.COMBAT_HUNT && mc.options.keyDown.isDown()))) {
            stopAll(mc, true);
            return;
        }

        switch (currentTask) {
            case SWIMMING -> tickSwimming(mc, player);
            case DIG_SMART -> tickSmartDig(mc, level, player);
            case MINE_RESOURCE -> tickMineResource(mc, level, player);
            case COMBAT_HUNT -> tickCombatHunt(mc, level, player);
            default -> {}
        }
    }

    private static void tickSwimming(Minecraft mc, Player player) {
        swimTicksLeft--;
        mc.options.keyUp.setDown(true);
        mc.options.keyJump.setDown(player.isInWater());
        if (player.isInWater()) {
            player.setSprinting(true);
            activeTaskDetail = "по воде (" + (swimTicksLeft / 20) + "с)";
        } else {
            activeTaskDetail = "иду к воде";
        }
        if (swimTicksLeft <= 0) stopAll(mc, false);
    }

    private static void tickSmartDig(Minecraft mc, ClientLevel level, Player player) {
        if (mc.gameMode == null) return;

        // Режим 1: сломать конкретный блок под прицелом и остановиться
        if (digPattern == DigPattern.SINGLE_LOOK) {
            if (digAnchorPos == null || !isDiggable(level, digAnchorPos)) {
                stopAll(mc, false);
                VadimkaConfig.showToast("Блок сломан!", 40);
                return;
            }
            breakSingleBlockStep(mc, level, player, digAnchorPos, Direction.UP);
            return;
        }

        BlockPos pPos = player.blockPosition();
        Direction f = digLockedDir;
        Direction right = f.getClockWise();
        List<BlockPos> queue = new ArrayList<>();

        switch (digPattern) {
            case FORWARD_1X2 -> {
                BlockPos ahead = pPos.relative(f);
                if (isLavaNear(level, ahead) || isLavaNear(level, ahead.above())) {
                    stopAll(mc, false);
                    VadimkaConfig.sayInChat("⚠ Впереди лава — остановил копание!");
                    return;
                }
                queue.add(ahead.above());
                queue.add(ahead);
            }
            case STAIRS_DOWN -> {
                BlockPos ahead = pPos.relative(f);
                if (isLavaNear(level, ahead.below()) || isLavaNear(level, ahead)) {
                    stopAll(mc, false);
                    VadimkaConfig.sayInChat("⚠ Внизу лава — остановил лестницу!");
                    return;
                }
                // Расчищаем 3 блока высоты впереди + ступеньку вниз!
                queue.add(ahead.above(2));
                queue.add(ahead.above());
                queue.add(ahead);
                queue.add(ahead.below());
            }
            case SAFE_DOWN -> {
                // Безопасная шахта 2x1 вниз: сначала копаем соседнюю колонку, проверяем нет ли лавы, потом под собой!
                BlockPos side = pPos.relative(f);
                if (isLavaNear(level, side.below()) || isLavaNear(level, pPos.below(2))) {
                    stopAll(mc, false);
                    VadimkaConfig.sayInChat("⚠ Внизу лава — остановил спуск!");
                    return;
                }
                queue.add(side.above());
                queue.add(side);
                queue.add(side.below());
                queue.add(pPos.below());
            }
            case UP_CEILING -> {
                if (isLavaNear(level, pPos.above(3))) {
                    stopAll(mc, false);
                    VadimkaConfig.sayInChat("⚠ Сверху лава — остановил копание!");
                    return;
                }
                queue.add(pPos.above(2));
                queue.add(pPos.relative(f).above(2));
                queue.add(pPos.relative(f).above());
            }
            case HALL_3X3 -> {
                BlockPos ahead = pPos.relative(f);
                for (int dy = 2; dy >= 0; dy--) {
                    for (int s = -1; s <= 1; s++) {
                        BlockPos bp = ahead.above(dy).relative(right, s);
                        if (isLavaNear(level, bp)) {
                            stopAll(mc, false);
                            VadimkaConfig.sayInChat("⚠ Впереди лава — остановил 3х3!");
                            return;
                        }
                        queue.add(bp);
                    }
                }
            }
            default -> {}
        }

        BlockPos nextBlock = null;
        for (BlockPos bp : queue) {
            if (isDiggable(level, bp)) {
                nextBlock = bp;
                break;
            }
        }

        if (nextBlock != null) {
            mc.options.keyUp.setDown(false);
            breakSingleBlockStep(mc, level, player, nextBlock, f.getOpposite());
            activeTaskDetail = digPattern.label + " (" + minedCount + ")";
        } else {
            // Все блоки этого шага чисты — двигаемся дальше!
            miningStarted = false;
            miningTargetPos = null;
            if (digPattern == DigPattern.SAFE_DOWN) {
                // Стоим над выкопанной шахтой — аккуратно ждём спуска гравитацией
                mc.options.keyUp.setDown(false);
            } else if (digPattern == DigPattern.UP_CEILING) {
                VadimkaConfig.aimAtPoint(player, pPos.relative(f).getX() + 0.5, player.getEyeY(), pPos.relative(f).getZ() + 0.5, 20.0F);
                mc.options.keyUp.setDown(true);
                mc.options.keyJump.setDown(true);
            } else {
                VadimkaConfig.aimAtPoint(player, pPos.relative(f).getX() + 0.5, player.getEyeY(), pPos.relative(f).getZ() + 0.5, 20.0F);
                mc.options.keyUp.setDown(true);
                mc.options.keyJump.setDown(false);
            }
            activeTaskDetail = digPattern.label + " (" + minedCount + ")";
        }
    }

    private static boolean isDiggable(ClientLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.isAir() || st.is(Blocks.WATER) || st.is(Blocks.LAVA) || st.is(Blocks.BEDROCK)) return false;
        return st.getDestroySpeed(level, pos) >= 0.0F;
    }

    private static boolean isLavaNear(ClientLevel level, BlockPos pos) {
        return level.getBlockState(pos).is(Blocks.LAVA)
            || level.getBlockState(pos.below()).is(Blocks.LAVA)
            || level.getBlockState(pos.above()).is(Blocks.LAVA);
    }

    private static void breakSingleBlockStep(Minecraft mc, ClientLevel level, Player player, BlockPos target, Direction face) {
        BlockState st = level.getBlockState(target);
        selectBestToolForBlock(player, st);
        VadimkaConfig.aimAtBlock(player, target);
        if (!target.equals(miningTargetPos) || !miningStarted) {
            miningTargetPos = target;
            miningStarted = true;
            mineTicks = 0;
            mc.gameMode.startDestroyBlock(target, face);
        } else {
            mc.gameMode.continueDestroyBlock(target, face);
        }
        player.swing(InteractionHand.MAIN_HAND);
        mineTicks++;
        if (level.getBlockState(target).isAir()) {
            minedCount++;
            VadimkaBrain.addXp(2, "копка");
            miningStarted = false;
            miningTargetPos = null;
        }
    }

    private static void tickMineResource(Minecraft mc, ClientLevel level, Player player) {
        if (mc.gameMode == null) return;
        if (miningTargetPos == null || !matchesResourceBlock(level.getBlockState(miningTargetPos), resourceQuery)) {
            if (miningTargetPos != null && level.getBlockState(miningTargetPos).isAir()) {
                minedCount++;
                VadimkaBrain.addXp(8, "добыча");
            }
            miningStarted = false;
            miningTargetPos = findNearestResourceBlock(level, player.blockPosition(), resourceQuery, 20);
            if (miningTargetPos == null) {
                stopAll(mc, false);
                VadimkaConfig.sayInChat("Рядом больше нет «" + resourceQuery + "» (добыто: " + minedCount + ").");
                return;
            }
            double dist = Math.sqrt(player.blockPosition().distSqr(miningTargetPos));
            if (dist > 3.6) {
                PathfinderAStar.startPathTo(miningTargetPos, 3.0, "Добыча: " + resourceQuery, null);
            }
        }

        double distSq = player.getEyePosition().distanceToSqr(Vec3.atCenterOf(miningTargetPos));
        if (distSq > 4.2 * 4.2) {
            if (!PathfinderAStar.isActive()) PathfinderAStar.startPathTo(miningTargetPos, 3.0, "Добыча: " + resourceQuery, null);
            activeTaskDetail = resourceQuery + " (" + (int) Math.sqrt(distSq) + "м)";
            return;
        }

        if (PathfinderAStar.isActive()) PathfinderAStar.stop(mc, false);
        BlockState st = level.getBlockState(miningTargetPos);
        selectBestToolForBlock(player, st);
        VadimkaConfig.aimAtBlock(player, miningTargetPos);
        if (!miningStarted) {
            miningStarted = true; mineTicks = 0;
            mc.gameMode.startDestroyBlock(miningTargetPos, Direction.UP);
        } else {
            mc.gameMode.continueDestroyBlock(miningTargetPos, Direction.UP);
        }
        player.swing(InteractionHand.MAIN_HAND);
        mineTicks++;
        activeTaskDetail = st.getBlock().getName().getString() + " (" + minedCount + ")";
        if (mineTicks > 200) { miningTargetPos = null; miningStarted = false; }
    }

    // =========================================================================
    // УМНЫЙ БОЙ (ПОДДЕРЖКА ГОЛЕМОВ, ВСЕХ 45+ МОБОВ, ПАДЕЖЕЙ, ПРИЦЕЛА И ХИТБОКСОВ!)
    // =========================================================================

    private static String performSingleStrike(Minecraft mc, ClientLevel level, Player player) {
        if (mc.gameMode == null) return "Не могу атаковать сейчас.";
        LivingEntity target = null;
        if (mc.crosshairPickEntity instanceof LivingEntity picked && picked != player && picked.getId() > -77000 && picked.isAlive()) {
            target = picked;
        }
        if (target == null) {
            target = findBestTarget(mc, level, player, "", 5.5);
        }
        if (target == null) return "В радиусе удара никого нет.";
        int weaponSlot = VadimkaConfig.findBestSwordOrAxeSlot(player);
        if (weaponSlot >= 0) VadimkaConfig.selectHotbarSlot(player, weaponSlot);
        VadimkaConfig.aimAtEntity(player, target);
        mc.gameMode.attack(player, target);
        player.swing(InteractionHand.MAIN_HAND);
        return "Ударил «" + target.getName().getString() + "».";
    }

    private static void tickCombatHunt(Minecraft mc, ClientLevel level, Player player) {
        if (mc.gameMode == null) return;
        LivingEntity target = null;
        if (huntEntityId >= 0) {
            Entity e = level.getEntity(huntEntityId);
            if (e instanceof LivingEntity le && le.isAlive() && !le.isRemoved() && le.distanceToSqr(player) <= 38.0 * 38.0) {
                target = le;
            }
        }
        if (target == null) {
            if (huntEntityId >= 0) {
                huntKilledCount++;
                VadimkaBrain.addXp(25, "бой");
                huntEntityId = -1;
                if (huntGoalCount > 0 && huntKilledCount >= huntGoalCount) {
                    int total = huntKilledCount;
                    stopAll(mc, false);
                    VadimkaConfig.sayInChat("Готово! Убито: " + total + "/" + total + ".");
                    return;
                }
                VadimkaConfig.showToast("Убито: " + huntKilledCount + (huntGoalCount > 0 ? ("/" + huntGoalCount) : ""), 50);
            }
            target = findBestTarget(mc, level, player, huntQuery, 32.0);
            if (target == null) {
                int killed = huntKilledCount;
                stopAll(mc, false);
                VadimkaConfig.sayInChat("Целей «" + (huntQuery.isEmpty() ? "враги" : huntQuery) + "» больше нет (убито: " + killed + ").");
                return;
            }
            huntEntityId = target.getId();
        }

        // Расстояние до БЛИЖАЙШЕЙ ТОЧКИ хитбокса моба (важно для широких мобов вроде Железного голема!)
        double edgeDist = distanceToEntityBox(player.getEyePosition(), target.getBoundingBox());
        String prog = (huntGoalCount > 0) ? (" [" + huntKilledCount + "/" + huntGoalCount + "]") : (" [" + huntKilledCount + "]");
        activeTaskDetail = target.getName().getString() + prog + " (" + String.format("%.1f", edgeDist) + "м)";

        if (target instanceof Creeper cr && cr.isIgnited() && edgeDist < 4.2) {
            PathfinderAStar.stop(mc, false);
            VadimkaConfig.aimAtEntity(player, target);
            mc.options.keyUp.setDown(false);
            mc.options.keyDown.setDown(true);
            return;
        }
        mc.options.keyDown.setDown(false);

        int weaponSlot = VadimkaConfig.findBestSwordOrAxeSlot(player);
        if (weaponSlot >= 0) VadimkaConfig.selectHotbarSlot(player, weaponSlot);

        if (edgeDist > 2.85) {
            huntRetargetTicks++;
            if (!PathfinderAStar.isActive() || huntRetargetTicks >= 12) {
                PathfinderAStar.startPathTo(target.blockPosition(), 2.2, target.getName().getString(), null);
                huntRetargetTicks = 0;
            }
        } else {
            if (PathfinderAStar.isActive()) PathfinderAStar.stop(mc, false);
            VadimkaConfig.aimAtEntity(player, target);
            if (player.getAttackStrengthScale(0.5F) >= 0.88F) {
                mc.gameMode.attack(player, target);
                player.swing(InteractionHand.MAIN_HAND);
            }
        }
    }

    private static int extractKillGoalCount(String text) {
        if (text == null || text.isEmpty()) return 1;
        if (text.contains("всех") || text.equals("все") || text.startsWith("все ") || text.contains(" все ") || text.contains("бесконеч")) {
            return -1;
        }
        Matcher m = Pattern.compile("\\b(\\d{1,3})\\b").matcher(text);
        if (m.find()) {
            try {
                return Mth.clamp(Integer.parseInt(m.group(1)), 1, 500);
            } catch (NumberFormatException ignored) {}
        }
        String[] words = text.split("\\s+");
        for (String w : words) {
            if (w.equals("один") || w.equals("одного") || w.equals("одну") || w.equals("раз")) return 1;
            if (w.equals("два") || w.equals("две") || w.equals("двух") || w.equals("пару")) return 2;
            if (w.equals("три") || w.equals("трёх") || w.equals("трех")) return 3;
            if (w.equals("четыре") || w.equals("четырёх") || w.equals("четырех")) return 4;
            if (w.equals("пять") || w.equals("пяти")) return 5;
            if (w.equals("шесть") || w.equals("шести")) return 6;
            if (w.equals("семь") || w.equals("семи")) return 7;
            if (w.equals("восемь") || w.equals("восьми")) return 8;
            if (w.equals("девять") || w.equals("девяти")) return 9;
            if (w.equals("десять") || w.equals("десяти")) return 10;
        }
        return 1; // По умолчанию убиваем ровно 1 моба и останавливаемся!
    }

    private static String stripCountWords(String text) {
        if (text == null) return "";
        String noNums = text.replaceAll("\\b\\d{1,3}\\b", " ");
        StringBuilder sb = new StringBuilder();
        for (String w : noNums.split("\\s+")) {
            if (w.isEmpty()) continue;
            if (w.equals("всех") || w.equals("все") || w.equals("бесконечно")
                || w.equals("один") || w.equals("одного") || w.equals("одну") || w.equals("раз")
                || w.equals("два") || w.equals("две") || w.equals("двух") || w.equals("пару")
                || w.equals("три") || w.equals("трёх") || w.equals("трех")
                || w.equals("четыре") || w.equals("четырёх") || w.equals("четырех")
                || w.equals("пять") || w.equals("пяти") || w.equals("шесть") || w.equals("шести")
                || w.equals("семь") || w.equals("семи") || w.equals("восемь") || w.equals("восьми")
                || w.equals("девять") || w.equals("девяти") || w.equals("десять") || w.equals("десяти")) {
                continue;
            }
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(w);
        }
        return sb.toString().trim();
    }

    private static double distanceToEntityBox(Vec3 eye, AABB box) {
        double cx = Mth.clamp(eye.x, box.minX, box.maxX);
        double cy = Mth.clamp(eye.y, box.minY, box.maxY);
        double cz = Mth.clamp(eye.z, box.minZ, box.maxZ);
        return eye.distanceTo(new Vec3(cx, cy, cz));
    }

    private static LivingEntity findBestTarget(Minecraft mc, ClientLevel level, Player player, String query, double maxDist) {
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT).trim();

        // 1. Приоритет на сущность прямо под прицелом игрока!
        if (mc.crosshairPickEntity instanceof LivingEntity picked && picked != player && picked.getId() > -77000 && picked.isAlive()) {
            if (q.isEmpty() || q.equals("его") || q.equals("этого") || q.equals("её") || q.equals("тут")
                    || matchesEntityQuery(picked, q)) {
                return picked;
            }
        }

        // 2. Поиск ближайшего подходящего моба в радиусе maxDist
        LivingEntity best = null;
        double bestSq = maxDist * maxDist;
        for (Entity e : level.entitiesForRendering()) {
            if (!(e instanceof LivingEntity le) || e == player || e.getId() <= -77000 || !le.isAlive()) continue;
            double sq = e.distanceToSqr(player);
            if (sq > bestSq) continue;

            if (q.isEmpty()) {
                if (le instanceof Monster) { bestSq = sq; best = le; }
            } else if (matchesEntityQuery(le, q)) {
                bestSq = sq;
                best = le;
            }
        }
        return best;
    }

    /**
     * Понимает все русские падежи («голема», «голему», «големом», «железного голема», «зомби», «крипера», «свинью» и т.д.)
     * + полный словарь из 45+ мобов Minecraft 1.21.11!
     */
    private static boolean matchesEntityQuery(LivingEntity le, String rawQ) {
        String ruName = le.getName().getString().toLowerCase(Locale.ROOT);
        String typeId = le.getType().toString().toLowerCase(Locale.ROOT);

        if (ruName.contains(rawQ) || typeId.contains(rawQ)) return true;

        // Разбиваем запрос на слова и проверяем каждый нормализованный корень!
        for (String word : rawQ.split("\\s+")) {
            if (word.length() < 2) continue;
            String stem = stripRuEnding(word);
            if (stem.length() >= 3 && (ruName.contains(stem) || typeId.contains(stem))) return true;

            // Полный русско-английский словарь мобов
            if (stem.startsWith("голем") && typeId.contains("golem")) return true;
            if (stem.startsWith("желез") && typeId.contains("iron_golem")) return true;
            if (stem.startsWith("снег") && typeId.contains("snow_golem")) return true;
            if (stem.startsWith("зомб") && (typeId.contains("zombie") || typeId.contains("husk") || typeId.contains("drowned"))) return true;
            if (stem.startsWith("скелет") && (typeId.contains("skeleton") || typeId.contains("stray") || typeId.contains("bogged"))) return true;
            if (stem.startsWith("крипер") && typeId.contains("creeper")) return true;
            if (stem.startsWith("паук") && typeId.contains("spider")) return true;
            if ((stem.startsWith("эндер") || stem.startsWith("странник")) && typeId.contains("enderman")) return true;
            if (stem.startsWith("ведьм") && typeId.contains("witch")) return true;
            if ((stem.startsWith("разбой") || stem.startsWith("марод") || stem.startsWith("пилладж")) && (typeId.contains("pillager") || typeId.contains("vindicator") || typeId.contains("evoker") || typeId.contains("ravager"))) return true;
            if ((stem.startsWith("бриз") || stem.startsWith("вихр")) && typeId.contains("breeze")) return true;
            if ((stem.startsWith("варден") || stem.startsWith("хранител")) && typeId.contains("warden")) return true;
            if ((stem.startsWith("слиз") || stem.startsWith("слайм")) && (typeId.contains("slime") || typeId.contains("magma_cube"))) return true;
            if (stem.startsWith("свин") && (typeId.contains("pig") || typeId.contains("hoglin"))) return true;
            if (stem.startsWith("коров") && (typeId.contains("cow") || typeId.contains("mooshroom"))) return true;
            if ((stem.startsWith("овц") || stem.startsWith("овеч") || stem.startsWith("баран")) && typeId.contains("sheep")) return true;
            if ((stem.startsWith("куриц") || stem.startsWith("кур")) && typeId.contains("chicken")) return true;
            if ((stem.startsWith("волк") || stem.startsWith("собак")) && typeId.contains("wolf")) return true;
            if (stem.startsWith("лис") && typeId.contains("fox")) return true;
            if ((stem.startsWith("лошад") || stem.startsWith("кон")) && (typeId.contains("horse") || typeId.contains("donkey") || typeId.contains("mule"))) return true;
            if (stem.startsWith("жител") && typeId.contains("villager")) return true;
            if ((stem.startsWith("ифрит") || stem.startsWith("блейз")) && typeId.contains("blaze")) return true;
            if (stem.startsWith("гаст") && typeId.contains("ghast")) return true;
            if (stem.startsWith("пиглин") && typeId.contains("piglin")) return true;
            if (stem.startsWith("утоп") && typeId.contains("drowned")) return true;
            if (stem.startsWith("фантом") && typeId.contains("phantom")) return true;
            if (stem.startsWith("страж") && typeId.contains("guardian")) return true;
            if (stem.startsWith("шалкер") && typeId.contains("shulker")) return true;
            if (stem.startsWith("чешуй") && typeId.contains("silverfish")) return true;
            if (stem.startsWith("пчел") && typeId.contains("bee")) return true;
            if (stem.startsWith("коз") && typeId.contains("goat")) return true;
            if (stem.startsWith("лам") && typeId.contains("llama")) return true;
            if (stem.startsWith("верблюд") && typeId.contains("camel")) return true;
            if ((stem.startsWith("кролик") || stem.startsWith("зайц")) && typeId.contains("rabbit")) return true;
            if (stem.startsWith("медвед") && (typeId.contains("polar_bear") || typeId.contains("panda"))) return true;
            if ((stem.startsWith("кошк") || stem.startsWith("кот")) && (typeId.contains("cat") || typeId.contains("ocelot"))) return true;
            if (stem.startsWith("животн") && le instanceof Animal) return true;
            if ((stem.startsWith("монстр") || stem.startsWith("враг") || stem.startsWith("моб")) && le instanceof Monster) return true;
        }
        return false;
    }

    private static String stripRuEnding(String word) {
        String[] endings = {"ами", "ями", "ого", "его", "ому", "ему", "ов", "ев", "ей", "ом", "ем", "ам", "ям", "ах", "ях", "ой", "ий", "ый", "ая", "яя", "ую", "юю", "а", "я", "у", "ю", "ы", "и", "е", "ь"};
        for (String end : endings) {
            if (word.length() > end.length() + 2 && word.endsWith(end)) {
                return word.substring(0, word.length() - end.length());
            }
        }
        return word;
    }

    private static BlockPos findNearestResourceBlock(ClientLevel level, BlockPos center, String query, int r) {
        BlockPos best = null;
        double bestSq = Double.MAX_VALUE;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        int minY = Math.max(level.getMinY(), center.getY() - 6);
        int maxY = Math.min(level.getMaxY() - 1, center.getY() + 8);
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int y = minY; y <= maxY; y++) {
                    p.set(center.getX() + dx, y, center.getZ() + dz);
                    if (matchesResourceBlock(level.getBlockState(p), query)) {
                        double sq = p.distSqr(center);
                        if (sq < bestSq) { bestSq = sq; best = p.immutable(); }
                    }
                }
            }
        }
        return best;
    }

    private static boolean matchesResourceBlock(BlockState st, String query) {
        if (st.isAir()) return false;
        Block b = st.getBlock();
        String name = b.getName().getString().toLowerCase(Locale.ROOT);
        String id = b.toString().toLowerCase(Locale.ROOT);
        String q = query.toLowerCase(Locale.ROOT);
        if (q.contains("дерев") || q.contains("бревн") || q.contains("дуб") || q.contains("берез") || q.contains("берёз") || q.contains("ель")) {
            return id.contains("_log") || id.contains("_wood") || name.contains("бревн");
        }
        if (q.contains("камен") || q.contains("булыж") || q.contains("сланец")) return st.is(Blocks.STONE) || st.is(Blocks.COBBLESTONE) || st.is(Blocks.DEEPSLATE);
        if (q.contains("желез")) return st.is(Blocks.IRON_ORE) || st.is(Blocks.DEEPSLATE_IRON_ORE);
        if (q.contains("угол")) return st.is(Blocks.COAL_ORE) || st.is(Blocks.DEEPSLATE_COAL_ORE);
        if (q.contains("алмаз")) return st.is(Blocks.DIAMOND_ORE) || st.is(Blocks.DEEPSLATE_DIAMOND_ORE);
        if (q.contains("золот")) return st.is(Blocks.GOLD_ORE) || st.is(Blocks.DEEPSLATE_GOLD_ORE);
        if (q.contains("мед")) return st.is(Blocks.COPPER_ORE) || st.is(Blocks.DEEPSLATE_COPPER_ORE);
        if (q.contains("изумр")) return st.is(Blocks.EMERALD_ORE) || st.is(Blocks.DEEPSLATE_EMERALD_ORE);
        if (q.contains("лазур")) return st.is(Blocks.LAPIS_ORE) || st.is(Blocks.DEEPSLATE_LAPIS_ORE);
        if (q.contains("редстоун")) return st.is(Blocks.REDSTONE_ORE) || st.is(Blocks.DEEPSLATE_REDSTONE_ORE);
        if (q.contains("песок") || q.contains("песк")) return st.is(Blocks.SAND) || st.is(Blocks.RED_SAND);
        if (q.contains("земл") || q.contains("дёрн") || q.contains("дерн")) return st.is(Blocks.DIRT) || st.is(Blocks.GRASS_BLOCK);
        if (q.contains("грав")) return st.is(Blocks.GRAVEL);
        if (q.contains("глин")) return st.is(Blocks.CLAY);
        String stem = stripRuEnding(q);
        return name.contains(q) || id.contains(q) || (stem.length() >= 3 && (name.contains(stem) || id.contains(stem)));
    }

    private static void selectBestToolForBlock(Player player, BlockState st) {
        String id = st.getBlock().toString().toLowerCase(Locale.ROOT);
        int slot;
        if (id.contains("log") || id.contains("plank") || id.contains("wood") || st.is(Blocks.LECTERN)) slot = VadimkaConfig.findBestAxeSlot(player);
        else if (st.is(Blocks.DIRT) || st.is(Blocks.GRASS_BLOCK) || st.is(Blocks.SAND) || st.is(Blocks.GRAVEL) || st.is(Blocks.CLAY) || st.is(Blocks.SNOW_BLOCK)) slot = VadimkaConfig.findBestShovelSlot(player);
        else slot = VadimkaConfig.findBestPickaxeSlot(player);
        if (slot >= 0) VadimkaConfig.selectHotbarSlot(player, slot);
    }
}

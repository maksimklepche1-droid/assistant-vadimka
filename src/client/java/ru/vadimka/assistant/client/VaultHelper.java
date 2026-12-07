package ru.vadimka.assistant.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.vault.VaultBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Точный Снайпер Хранилищ Дворца испытаний v14.0:
 * - Сначала проверяет Хранилище ПРЯМО ПОД ПРИЦЕЛОМ (0 мс задержка!), затем ближайшее рядом.
 * - Строгое совпадение по реальному Item + ID чар в DataComponents.STORED_ENCHANTMENTS:
 *   • «выбей булаву» -> ТОЛЬКО Items.HEAVY_CORE + ТОЛЬКО Зловещее хранилище (0 случайных кликов!)
 *   • «выбей книгу на порыв ветра» -> ТОЛЬКО Items.ENCHANTED_BOOK с minecraft:wind_burst + Зловещее хранилище!
 * - Режим «Только сигнал» (vaultAlertOnly) позволяет не тратить ключи автоматически.
 */
public final class VaultHelper {
    private VaultHelper() {}

    public static class VaultLootPreset {
        public final String displayName;
        public final Item iconItem;
        public final boolean requiresOminous;
        public final String requiredEnchantId; // null if any item of iconItem, or e.g. "wind_burst"
        public final String[] keywords;

        public VaultLootPreset(String displayName, Item iconItem, boolean requiresOminous,
                               String requiredEnchantId, String... keywords) {
            this.displayName = displayName;
            this.iconItem = iconItem;
            this.requiresOminous = requiresOminous;
            this.requiredEnchantId = requiredEnchantId;
            this.keywords = keywords;
        }
    }

    public static final List<VaultLootPreset> LOOT_PRESETS = List.of(
        new VaultLootPreset("Тяжёлое ядро (Булава)", Items.HEAVY_CORE, true, null,
            "булав", "mace", "молот", "ядр", "heavy_core", "heavy core"),
        new VaultLootPreset("Книга: Порыв ветра", Items.ENCHANTED_BOOK, true, "wind_burst",
            "порыв", "ветра", "ветр", "wind_burst", "wind burst"),
        new VaultLootPreset("Книга: Плотность", Items.ENCHANTED_BOOK, false, "density",
            "плотност", "density"),
        new VaultLootPreset("Книга: Пробивание", Items.ENCHANTED_BOOK, true, "breach",
            "пробиван", "breach"),
        new VaultLootPreset("Трезубец", Items.TRIDENT, false, null,
            "трезуб", "trident"),
        new VaultLootPreset("Любая книга чар", Items.ENCHANTED_BOOK, false, null,
            "книг", "enchanted_book", "book"),
        new VaultLootPreset("Золотое яблоко", Items.ENCHANTED_GOLDEN_APPLE, false, null,
            "яблок", "golden_apple", "apple"),
        new VaultLootPreset("Алмаз / Блок", Items.DIAMOND, false, null,
            "алмаз", "diamond"),
        new VaultLootPreset("Зловещая бутылка", Items.OMINOUS_BOTTLE, false, null,
            "бутыл", "ominous_bottle", "bottle"),
        new VaultLootPreset("Арбалет", Items.CROSSBOW, false, null,
            "арбалет", "crossbow")
    );

    private static boolean sniperArmed = false;
    private static int selectedPresetIndex = 0;
    private static String customQuery = "";
    private static String liveDisplayStatus = "Снайпер выключен";
    private static boolean matchedRightNow = false;
    private static int consecutiveMatchTicks = 0;

    private static final int SCAN_RADIUS = 18;
    private static final List<VadimkaConfig.VaultInfo> nearbyVaults = new ArrayList<>();
    private static final List<VadimkaConfig.VaultInfo> scanBuffer = new ArrayList<>();
    private static int scanSliceX = -SCAN_RADIUS;
    private static BlockPos scanOrigin = BlockPos.ZERO;

    private static BlockPos lastLookedContainerPos = null;
    private static String lastLookedContainerName = "Ларчик";
    private static boolean wasContainerOpen = false;
    private static boolean wasMerchantOpen = false;
    private static int lastVaultClickTick = -40;
    private static int lastKeyWarnTick = -120;
    private static int lastAlertBeepTick = -40;

    public static boolean isSniperArmed() { return sniperArmed; }
    public static boolean isMatchedRightNow() { return matchedRightNow; }
    public static String getLiveDisplayStatus() { return liveDisplayStatus; }
    public static int getSelectedPresetIndex() { return selectedPresetIndex; }

    public static String getActiveTargetLabel() {
        if (customQuery != null && !customQuery.isEmpty()) return customQuery;
        return LOOT_PRESETS.get(selectedPresetIndex % LOOT_PRESETS.size()).displayName;
    }

    public static Item getActiveTargetIcon() {
        return LOOT_PRESETS.get(selectedPresetIndex % LOOT_PRESETS.size()).iconItem;
    }

    public static void cyclePreset() {
        customQuery = "";
        selectedPresetIndex = (selectedPresetIndex + 1) % LOOT_PRESETS.size();
        consecutiveMatchTicks = 0;
    }

    public static void setSniperArmed(boolean armed) {
        sniperArmed = armed;
        consecutiveMatchTicks = 0;
        if (!armed) {
            matchedRightNow = false;
            liveDisplayStatus = "Снайпер выключен";
        } else {
            liveDisplayStatus = "Жду → " + getActiveTargetLabel();
        }
    }

    public static String armSniperFromQuery(String itemQuery) {
        String q = itemQuery == null ? "" : itemQuery.toLowerCase(Locale.ROOT).trim();
        if (q.isEmpty()) {
            return "Укажи предмет! Например: «выбей булаву», «выбей книгу на порыв ветра», «выбей трезубец».";
        }

        // Важно: специфичные книги (Порыв ветра, Плотность, Пробивание) стоят ВЫШЕ общей «книг»,
        // поэтому «книгу на порыв ветра» попадёт строго в «Книга: Порыв ветра», а не в любую книгу!
        int matched = -1;
        for (int i = 0; i < LOOT_PRESETS.size(); i++) {
            for (String kw : LOOT_PRESETS.get(i).keywords) {
                if (q.contains(kw)) { matched = i; break; }
            }
            if (matched >= 0) break;
        }

        boolean askedMace = q.contains("булав") || q.contains("mace") || q.contains("молот");
        if (matched >= 0) {
            selectedPresetIndex = matched;
            customQuery = "";
        } else {
            customQuery = q;
        }
        sniperArmed = true;
        consecutiveMatchTicks = 0;
        liveDisplayStatus = "Жду в Хранилище: [" + getActiveTargetLabel() + "]";

        VaultLootPreset p = matched >= 0 ? LOOT_PRESETS.get(matched) : null;
        if (askedMace) {
            return "Нацелил Снайпер на «Тяжёлое ядро» (для Булавы, нужно Зловещее хранилище + Зловещий ключ). Наведи прицел на Хранилище!";
        }
        if (p != null && p.requiresOminous) {
            return "Снайпер ждёт «" + p.displayName + "» (нужно Зловещее хранилище + Зловещий ключ).";
        }
        return "Снайпер ждёт «" + getActiveTargetLabel() + "» в Хранилище (держи ключ в хотбаре).";
    }

    public static List<VadimkaConfig.VaultInfo> getNearbyVaults() { return nearbyVaults; }

    public static int countVaultBlocks() {
        int c = 0;
        for (VadimkaConfig.VaultInfo vi : nearbyVaults) if (vi.isVaultBlock) c++;
        return c;
    }

    public static void clear() {
        nearbyVaults.clear();
        scanBuffer.clear();
        scanSliceX = -SCAN_RADIUS;
        sniperArmed = false;
        matchedRightNow = false;
        consecutiveMatchTicks = 0;
    }

    public static void tick(Minecraft mc, ClientLevel level, Player player, int worldTick) {
        if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
            BlockPos bp = bhr.getBlockPos();
            BlockState bs = level.getBlockState(bp);
            if (bs.is(Blocks.VAULT) || isLootContainer(bs)) {
                lastLookedContainerPos = bp.immutable();
                lastLookedContainerName = bs.getBlock().getName().getString();
            }
        }

        if (worldTick % 2 == 0) {
            scanNextSlice(level, player.blockPosition());
        }

        if (worldTick % 6 == 0 && (VadimkaConfig.highlightTrialVaults || VadimkaConfig.highlightChestsWorld)) {
            int shown = 0;
            for (VadimkaConfig.VaultInfo vi : nearbyVaults) {
                if (vi.pos.distSqr(player.blockPosition()) <= 324.0) {
                    int col = vi.isVaultBlock
                        ? (vi.active ? (vi.ominous ? 0xEC4899 : 0xF97316) : 0x64748B)
                        : 0x22D3EE;
                    level.addParticle(
                        new DustParticleOptions(col, vi.isVaultBlock ? 1.25F : 0.85F),
                        vi.pos.getX() + 0.5, vi.pos.getY() + 1.15, vi.pos.getZ() + 0.5,
                        0.0, 0.03, 0.0
                    );
                    if (++shown >= 10) break;
                }
            }
        }

        tickVaultSniper(mc, level, player, worldTick);
        scanOpenMenu(mc, player, worldTick);
    }

    private static void tickVaultSniper(Minecraft mc, ClientLevel level, Player player, int worldTick) {
        matchedRightNow = false;
        VadimkaConfig.VaultInfo targetVault = null;

        // 1. ПРИОРИТЕТ: Хранилище ПРЯМО ПОД ПРИЦЕЛОМ игрока (мгновенно, без ожидания сканера!)
        if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
            BlockPos bp = bhr.getBlockPos();
            if (player.position().distanceToSqr(Vec3.atCenterOf(bp)) <= 5.0 * 5.0) {
                VadimkaConfig.VaultInfo looked = inspectBlock(bp, level.getBlockState(bp));
                if (looked != null && looked.isVaultBlock && looked.active) {
                    targetVault = looked;
                }
            }
        }

        // 2. Иначе — ближайшее активное Хранилище в радиусе 4.6 блоков
        if (targetVault == null) {
            double bestSq = 4.6 * 4.6;
            for (VadimkaConfig.VaultInfo vi : nearbyVaults) {
                if (!vi.isVaultBlock) continue;
                double dSq = player.position().distanceToSqr(Vec3.atCenterOf(vi.pos));
                if (dSq <= bestSq) {
                    VadimkaConfig.VaultInfo live = inspectBlock(vi.pos, level.getBlockState(vi.pos));
                    if (live != null && live.isVaultBlock && live.active) {
                        targetVault = live;
                        bestSq = dSq;
                    }
                }
            }
        }

        if (targetVault == null) {
            consecutiveMatchTicks = 0;
            liveDisplayStatus = sniperArmed
                ? ("Подойди к Хранилищу → [" + getActiveTargetLabel() + "]")
                : "Подойди к Хранилищу";
            return;
        }

        VaultLootPreset activePreset = (customQuery == null || customQuery.isEmpty())
            ? LOOT_PRESETS.get(selectedPresetIndex % LOOT_PRESETS.size())
            : null;

        if (sniperArmed && activePreset != null && activePreset.requiresOminous && !targetVault.ominous) {
            consecutiveMatchTicks = 0;
            liveDisplayStatus = "⚠ Это ОБЫЧНОЕ Хранилище! Для [" + activePreset.displayName + "] нужно ЗЛОВЕЩЕЕ!";
            return;
        }

        ItemStack spinning = ItemStack.EMPTY;
        BlockEntity be = level.getBlockEntity(targetVault.pos);
        if (be instanceof VaultBlockEntity vaultBe) {
            spinning = vaultBe.getSharedData().getDisplayItem();
        }

        String spinName = spinning.isEmpty() ? "пусто" : VadimkaConfig.formatItemWithEnchants(spinning);
        boolean match = !spinning.isEmpty() && matchesTargetStrict(spinning, activePreset);
        matchedRightNow = match;
        liveDisplayStatus = "Внутри: [" + spinName + "] → Ждём: [" + getActiveTargetLabel() + "]";

        if (!sniperArmed || mc.screen != null || mc.gameMode == null) {
            consecutiveMatchTicks = 0;
            return;
        }
        if (!match) {
            consecutiveMatchTicks = 0;
            return;
        }

        // Ждём 2 тика подряд (0.1 сек), чтобы убедиться что предмет реально показан, а не случайный глитч кадра
        consecutiveMatchTicks++;
        if (consecutiveMatchTicks < 2) return;

        // Режим «Только сигнал» — не тратит ключ сам, а пищит и подсвечивает!
        if (VadimkaConfig.vaultAlertOnly) {
            if ((worldTick - lastAlertBeepTick) >= 25) {
                player.playSound(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0F, 1.4F);
                VadimkaConfig.showToast("★ СЕЙЧАС В ХРАНИЛИЩЕ: [" + spinName + "]!", 40);
                lastAlertBeepTick = worldTick;
            }
            return;
        }

        if ((worldTick - lastVaultClickTick) < 25) return;

        Item neededKey = targetVault.ominous ? Items.OMINOUS_TRIAL_KEY : Items.TRIAL_KEY;
        int keySlot = VadimkaConfig.findHotbarSlot(player, neededKey);
        if (keySlot < 0) {
            if ((worldTick - lastKeyWarnTick) > 90) {
                String kName = targetVault.ominous ? "Зловещий ключ испытаний" : "Ключ испытаний";
                VadimkaConfig.showToast("★ ВИЖУ [" + spinName + "]! Положи в хотбар: " + kName, 80);
                lastKeyWarnTick = worldTick;
            }
            return;
        }

        VadimkaConfig.aimAtBlock(player, targetVault.pos);
        VadimkaConfig.selectHotbarSlot(player, keySlot);
        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(targetVault.pos), Direction.UP, targetVault.pos, false);
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
        mc.player.swing(InteractionHand.MAIN_HAND);
        lastVaultClickTick = worldTick;
        consecutiveMatchTicks = 0;
        sniperArmed = false;
        VadimkaBrain.addXp(40, "хранилище");
        String msg = "★ Кликнул на [" + spinName + "]! (Учти: в ванильном MC 1.21 сервер роллит дроп случайно, предпросмотр визуальный.)";
        VadimkaConfig.sayInChat(msg);
        VadimkaConfig.showToast("★ Кликнул на [" + spinName + "]!", 90);
        player.playSound(SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 0.9F, 1.15F);
    }

    /**
     * СТРОГОЕ совпадение (0 случайных срабатываний!):
     * - Если у пресета задан requiredEnchantId (например "wind_burst"), проверяет строго Items.ENCHANTED_BOOK + ID чар.
     * - Для Тяжёлого ядра проверяет СТРОГО stack.is(Items.HEAVY_CORE).
     */
    private static boolean matchesTargetStrict(ItemStack stack, VaultLootPreset preset) {
        if (preset != null) {
            if (preset.requiredEnchantId != null) {
                if (!stack.is(Items.ENCHANTED_BOOK)) return false;
                return hasEnchantmentId(stack, preset.requiredEnchantId);
            }
            if (stack.is(preset.iconItem)) return true;
            if (preset.iconItem == Items.ENCHANTED_GOLDEN_APPLE && stack.is(Items.GOLDEN_APPLE)) return true;
            if (preset.iconItem == Items.DIAMOND && stack.is(Items.DIAMOND_BLOCK)) return true;
            return false;
        }

        // Пользовательский текстовый запрос (если не попал в пресеты)
        String q = customQuery.toLowerCase(Locale.ROOT).trim();
        String ru = VadimkaConfig.formatItemWithEnchants(stack).toLowerCase(Locale.ROOT);
        String id = stack.getItem().toString().toLowerCase(Locale.ROOT);
        if (ru.contains(q) || id.contains(q)) return true;
        if (q.contains("изумр") && (stack.is(Items.EMERALD) || stack.is(Items.EMERALD_BLOCK))) return true;
        if (q.contains("стрел") && id.contains("arrow")) return true;
        if (q.contains("щит") && stack.is(Items.SHIELD)) return true;
        if (q.contains("брон") && (id.contains("helmet") || id.contains("chestplate") || id.contains("leggings") || id.contains("boots"))) return true;
        return false;
    }

    private static boolean hasEnchantmentId(ItemStack stack, String mcEnchantId) {
        ItemEnchantments stored = stack.get(DataComponents.STORED_ENCHANTMENTS);
        ItemEnchantments active = stack.get(DataComponents.ENCHANTMENTS);
        ItemEnchantments target = (stored != null && !stored.isEmpty()) ? stored : active;
        if (target == null || target.isEmpty()) return false;
        String needle = mcEnchantId.toLowerCase(Locale.ROOT);
        for (var entry : target.entrySet()) {
            String keyId = entry.getKey().unwrapKey().map(k -> k.toString().toLowerCase(Locale.ROOT)).orElse("");
            if (keyId.contains(needle)) return true;
        }
        return false;
    }

    private static void scanNextSlice(ClientLevel level, BlockPos center) {
        if (scanSliceX == -SCAN_RADIUS) {
            scanOrigin = center;
            scanBuffer.clear();
        }
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        int minY = Math.max(level.getMinY(), scanOrigin.getY() - 7);
        int maxY = Math.min(level.getMaxY() - 1, scanOrigin.getY() + 7);
        int wx = scanOrigin.getX() + scanSliceX;

        for (int dz = -SCAN_RADIUS; dz <= SCAN_RADIUS; dz++) {
            int wz = scanOrigin.getZ() + dz;
            for (int y = minY; y <= maxY; y++) {
                p.set(wx, y, wz);
                VadimkaConfig.VaultInfo vi = inspectBlock(p, level.getBlockState(p));
                if (vi != null && scanBuffer.size() < 48) scanBuffer.add(vi);
            }
        }
        scanSliceX++;
        if (scanSliceX > SCAN_RADIUS) {
            nearbyVaults.clear();
            nearbyVaults.addAll(scanBuffer);
            scanSliceX = -SCAN_RADIUS;
        }
    }

    public static VadimkaConfig.VaultInfo inspectBlock(BlockPos pos, BlockState st) {
        if (st.is(Blocks.VAULT)) {
            boolean ominous = false;
            boolean active = true;
            String stateName = "active";
            for (Map.Entry<Property<?>, Comparable<?>> entry : st.getValues().entrySet()) {
                String k = entry.getKey().getName().toLowerCase(Locale.ROOT);
                String v = String.valueOf(entry.getValue()).toLowerCase(Locale.ROOT);
                if (k.contains("ominous")) ominous = "true".equals(v);
                else if (k.contains("state")) {
                    stateName = v;
                    active = v.equals("active") || v.equals("unlocking");
                }
            }
            return new VadimkaConfig.VaultInfo(pos.immutable(), true, ominous, active, stateName);
        }
        if (isLootContainer(st)) {
            return new VadimkaConfig.VaultInfo(pos.immutable(), false, false, true, "chest");
        }
        return null;
    }

    public static boolean isLootContainer(BlockState st) {
        if (st.is(Blocks.CHEST) || st.is(Blocks.TRAPPED_CHEST)
                || st.is(Blocks.BARREL) || st.is(Blocks.ENDER_CHEST)) return true;
        String n = st.getBlock().getName().getString().toLowerCase(Locale.ROOT);
        return n.contains("шалкер") || n.contains("shulker");
    }

    public static String openChestOrArmVault() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gameMode == null) return "Зайди в мир!";
        Player p = mc.player;
        VadimkaConfig.VaultInfo best = null;
        double bestSq = 4.6 * 4.6;
        BlockPos pc = p.blockPosition();
        for (int dx = -4; dx <= 4; dx++) {
            for (int dy = -2; dy <= 3; dy++) {
                for (int dz = -4; dz <= 4; dz++) {
                    BlockPos bp = pc.offset(dx, dy, dz);
                    VadimkaConfig.VaultInfo vi = inspectBlock(bp, mc.level.getBlockState(bp));
                    if (vi == null) continue;
                    double sq = p.position().distanceToSqr(Vec3.atCenterOf(bp));
                    if (sq <= bestSq && (best == null || (vi.isVaultBlock && !best.isVaultBlock) || sq < bestSq)) {
                        best = vi; bestSq = sq;
                    }
                }
            }
        }
        if (best == null) return "Рядом нет Хранилищ или сундуков.";
        if (best.isVaultBlock) {
            if (!best.active) return "Это Хранилище уже открыто.";
            sniperArmed = true;
            return "Включил Снайпер на [" + getActiveTargetLabel() + "].";
        }
        VadimkaConfig.aimAtBlock(p, best.pos);
        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(best.pos), Direction.UP, best.pos, false);
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
        mc.player.swing(InteractionHand.MAIN_HAND);
        return "Открыл ближайший ларчик.";
    }

    private static void scanOpenMenu(Minecraft mc, Player player, int worldTick) {
        AbstractContainerMenu menu = player.containerMenu;
        boolean open = menu != null && menu != player.inventoryMenu && mc.screen != null && !(mc.screen instanceof VadimkaScreen);

        if (open && menu instanceof MerchantMenu merchantMenu) {
            if (!wasMerchantOpen || worldTick % 20 == 0) {
                MerchantOffers offers = merchantMenu.getOffers();
                if (offers != null && !offers.isEmpty()) {
                    BlockPos vPos = player.blockPosition();
                    VadimkaConfig.VillagerRecord rec = new VadimkaConfig.VillagerRecord(vPos, "Житель [" + vPos.getX() + ", " + vPos.getZ() + "]");
                    VadimkaConfig.EnchantGoal goal = VadimkaConfig.getCurrentEnchantGoal();
                    VadimkaConfig.VillagerTradeEntry hit = null;
                    for (MerchantOffer offer : offers) {
                        String cA = shortItem(offer.getCostA());
                        String cB = offer.getCostB().isEmpty() ? "" : (" + " + shortItem(offer.getCostB()));
                        String res = VadimkaConfig.formatItemWithEnchants(offer.getResult());
                        int emPrice = offer.getCostA().is(Items.EMERALD) ? offer.getCostA().getCount() : 99;
                        boolean match = VadimkaConfig.matchesTargetEnchantStack(offer.getResult(), goal);
                        VadimkaConfig.VillagerTradeEntry e = new VadimkaConfig.VillagerTradeEntry(cA + cB, res, emPrice, match || offer.getResult().is(Items.ENCHANTED_BOOK));
                        rec.trades.add(e);
                        if (match && emPrice <= VadimkaConfig.maxEmeraldPrice && hit == null) hit = e;
                    }
                    VadimkaConfig.rememberedVillagers.put(vPos, rec);
                    if (!wasMerchantOpen && !VillagerRoller.isRunning()) {
                        if (hit != null) {
                            VadimkaConfig.narrate("★ НАЙДЕНА КНИГА: " + hit.resultText + " за " + hit.costText + "!");
                            player.playSound(SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 0.85F, 1.0F);
                        }
                    }
                }
            }
            wasMerchantOpen = true;
            wasContainerOpen = false;
            return;
        }
        wasMerchantOpen = false;

        if (open && VadimkaConfig.baseChestMemory && lastLookedContainerPos != null) {
            if (!wasContainerOpen || worldTick % 15 == 0) {
                VadimkaConfig.ChestRecord rec = new VadimkaConfig.ChestRecord(lastLookedContainerPos, lastLookedContainerName);
                for (Slot slot : menu.slots) {
                    if (slot.container == player.getInventory()) continue;
                    ItemStack st = slot.getItem();
                    if (!st.isEmpty()) rec.items.merge(VadimkaConfig.formatItemWithEnchants(st), st.getCount(), Integer::sum);
                }
                VadimkaConfig.rememberedChests.put(lastLookedContainerPos, rec);
            }
            wasContainerOpen = true;
        } else {
            wasContainerOpen = false;
        }
    }

    private static String shortItem(ItemStack s) {
        if (s.isEmpty()) return "";
        return s.getHoverName().getString() + (s.getCount() > 1 ? (" x" + s.getCount()) : "");
    }
}

package com.soloeconomy.gametest;

import com.soloeconomy.SoloEconomy;
import com.soloeconomy.config.EconomyConfig;
import com.soloeconomy.event.ServerEvents;
import com.soloeconomy.market.BasePriceLoader;
import com.soloeconomy.market.BrokerDeals;
import com.soloeconomy.market.Discovery;
import com.soloeconomy.market.EconomyAccount;
import com.soloeconomy.market.Good;
import com.soloeconomy.market.MarketAudit;
import com.soloeconomy.market.MarketCatalog;
import com.soloeconomy.network.MarketListingsPayload;
import com.soloeconomy.network.Listing;
import com.soloeconomy.market.StockCertificates;
import com.soloeconomy.market.MarketData;
import com.soloeconomy.market.MarketSearch;
import com.soloeconomy.market.MerchantLoader;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.NonNullList;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeInput;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.Level;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionBrewing;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The economy's guarantees, checked against the real recipe set.
 *
 * <p>Every one of these exists because the thing it checks was once broken in a way that reasoning
 * alone did not catch. Run with {@code ./gradlew runGameTestServer}; the process exits non-zero if
 * any test fails.
 */
@GameTestHolder(SoloEconomy.MOD_ID)
@PrefixGameTestTemplate(false)
public final class EconomyGameTests {

    private static final String TEMPLATE = "empty";
    private static final double EPSILON = 1.0e-9D;

    private EconomyGameTests() {
    }

    /** Builds the catalogue exactly as a server start would, and makes it the live one. */
    private static MarketCatalog buildCatalog(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        BasePriceLoader.Parsed seeds = BasePriceLoader.current();
        MarketCatalog catalog = MarketCatalog.build(seeds.prices(), seeds.untradeable(), MerchantLoader.current(),
                server.getRecipeManager(), server.registryAccess(), server.potionBrewing());
        MarketCatalog.setActive(catalog);
        if (catalog.size() < 150) {
            helper.fail("Merchants only list " + catalog.size()
                    + " priced items - prices, merchants or recipes did not load");
        }
        return catalog;
    }

    /**
     * No recipe may pay more to sell than its inputs cost to buy, at any spread down to zero. Zero is
     * the strictest case: if raw materials alone cannot turn a profit, no spread can make them.
     *
     * <p>Guards against: lead, blaze powder, melon seeds and smooth basalt being hand-priced
     * despite having recipes, and cake being priced as though its milk buckets were destroyed.
     */
    @GameTest(template = TEMPLATE)
    public static void noRecipeIsProfitableAtAnySpread(GameTestHelper helper) {
        MarketCatalog catalog = buildCatalog(helper);
        EconomyConfig config = EconomyConfig.INSTANCE;

        for (double spread : new double[] {0.0D, config.minimumSpread(), config.spread.get()}) {
            List<MarketAudit.LoopRisk> loops = MarketAudit.findLoops(catalog, catalog.recipes(), spread);
            if (!loops.isEmpty()) {
                helper.fail(String.format("%d profitable recipe(s) at spread %.3f, worst: %s",
                        loops.size(), spread, loops.get(0).describe()));
            }
        }
        helper.succeed();
    }

    /**
     * Buying anything and immediately selling it back must lose money, for every item, in small and
     * bulk quantities.
     */
    @GameTest(template = TEMPLATE)
    public static void buyingThenSellingBackAlwaysLoses(GameTestHelper helper) {
        MarketCatalog catalog = buildCatalog(helper);
        double spread = EconomyConfig.INSTANCE.minimumSpread();

        for (Good item : catalog.goods()) {
            for (int count : new int[] {1, 64}) {
                MarketData market = new MarketData();
                MarketData.Quote bought = market.commitBuy(item, count, 0L, spread);
                MarketData.Quote sold = market.quoteSell(item, count, 0L, spread);
                if (sold.exactValue() >= bought.exactValue() - EPSILON) {
                    helper.fail(String.format("%dx %s bought for %.4f sells back for %.4f",
                            count, item, bought.exactValue(), sold.exactValue()));
                }
            }
        }
        helper.succeed();
    }

    /**
     * The same round trip in the thinnest, steepest market the config allows, one unit at a time.
     *
     * <p>Guards against: pricing each unit before its own effect on stock. A sale then lands one
     * step up the curve from the purchase before it, and at a stock of 2 to 4 that step outruns the
     * spread - buy one, sell one, profit, repeat. The default price cap happens to hide it, so the
     * cap is lifted here.
     */
    @GameTest(template = TEMPLATE)
    public static void thinMarketRoundTripsStillLose(GameTestHelper helper) {
        EconomyConfig config = EconomyConfig.INSTANCE;
        double oldMax = config.maxPriceMultiplier.get();
        double oldElasticity = config.elasticity.get();
        int oldDepth = config.marketDepth.get();

        try {
            config.maxPriceMultiplier.set(100.0D);
            config.elasticity.set(1.0D);
            config.marketDepth.set(1);
            buildCatalog(helper);
            double spread = config.minimumSpread();

            for (Good item : List.of(Good.of(Items.DIAMOND), Good.of(Items.NETHER_STAR), Good.of(Items.COBBLESTONE),
                    Good.of(Items.DIAMOND_BLOCK))) {
                MarketData market = new MarketData();
                // Drain the market step by step, trying a one-unit round trip at every depth.
                for (int drained = 0; drained < 40; drained++) {
                    MarketData.Quote bought = market.commitBuy(item, 1, 0L, spread);
                    MarketData.Quote sold = market.commitSell(item, 1, 0L, spread);
                    if (sold.exactValue() >= bought.exactValue() - EPSILON) {
                        helper.fail(String.format("%s after draining %d: bought for %.4f, sold back for %.4f",
                                item, drained, bought.exactValue(), sold.exactValue()));
                    }
                    market.commitBuy(item, 1, 0L, spread);
                }
            }
        } finally {
            config.maxPriceMultiplier.set(oldMax);
            config.elasticity.set(oldElasticity);
            config.marketDepth.set(oldDepth);
            buildCatalog(helper);
        }
        helper.succeed();
    }

    /**
     * A crafted item has no market of its own: its price follows its materials, and trading it
     * moves their prices.
     *
     * <p>Guards against: per-item stock, which let a floored diamond block be bought for 53 and
     * uncrafted into 252 emeralds of diamonds.
     */
    @GameTest(template = TEMPLATE)
    public static void craftedItemsTrackTheirMaterials(GameTestHelper helper) {
        buildCatalog(helper);
        double spread = EconomyConfig.INSTANCE.spread.get();
        MarketData market = new MarketData();

        double blockSale = market.quoteSell(Good.of(Items.DIAMOND_BLOCK), 1, 0L, spread).exactValue();
        double nineSales = market.quoteSell(Good.of(Items.DIAMOND), 9, 0L, spread).exactValue();
        // A block settles all nine diamonds at once, so it can pay a little less - never more.
        if (blockSale > nineSales + EPSILON || blockSale < nineSales * 0.9D) {
            helper.fail(String.format("A diamond block sells for %.3f but nine diamonds sell for %.3f",
                    blockSale, nineSales));
        }

        double before = market.spotSellPrice(Good.of(Items.DIAMOND), 0L, spread);
        market.commitSell(Good.of(Items.DIAMOND_BLOCK), 64, 0L, spread);
        double after = market.spotSellPrice(Good.of(Items.DIAMOND), 0L, spread);
        if (after >= before) {
            helper.fail(String.format("Dumping diamond blocks left the diamond price at %.3f (was %.3f)",
                    after, before));
        }
        helper.succeed();
    }

    /**
     * Netherite gear comes off a smithing table, not a crafting grid. It must still be priced, as
     * the diamond tool plus an ingot plus the template the upgrade uses up.
     *
     * <p>Guards against: smithing recipes being skipped, which left netherite gear untradeable.
     */
    @GameTest(template = TEMPLATE)
    public static void netheriteGearIsPricedFromSmithing(GameTestHelper helper) {
        MarketCatalog catalog = buildCatalog(helper);
        MarketCatalog.Bundle sword = catalog.bundle(Items.NETHERITE_SWORD);
        if (sword == null || !catalog.isTradeable(Items.NETHERITE_SWORD)) {
            helper.fail("A netherite sword has no price or no merchant");
            return;
        }
        Map<Item, Double> in = sword.contents();
        if (Math.abs(in.getOrDefault(Items.ANCIENT_DEBRIS, 0.0D) - 4.0D) > EPSILON
                || Math.abs(in.getOrDefault(Items.DIAMOND, 0.0D) - 2.0D) > EPSILON
                || Math.abs(in.getOrDefault(Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE, 0.0D) - 1.0D) > EPSILON) {
            helper.fail("A netherite sword should be 4 debris, 2 diamonds and a template, but is " + in);
        }
        helper.succeed();
    }

    /**
     * Cheap things must cost what they are worth, not a whole emerald.
     *
     * <p>Guards against: balances held in whole emeralds, which rounded every purchase up to at
     * least 1 and every sale of anything cheap down to 0.
     */
    @GameTest(template = TEMPLATE)
    public static void cheapItemsCostFractionsOfAnEmerald(GameTestHelper helper) {
        buildCatalog(helper);
        double spread = EconomyConfig.INSTANCE.spread.get();
        MarketData market = new MarketData();

        // Charged amounts must be the real price in hundredths, not rounded to whole emeralds.
        MarketData.Quote bought = market.quoteBuy(Good.of(Items.COBBLESTONE), 1, 0L, spread);
        long expected = (long) Math.ceil(bought.exactValue() * EconomyAccount.CENTS_PER_EMERALD);
        if (bought.cents() != expected) {
            helper.fail(String.format("One cobblestone is worth %.4f emeralds, so it should cost %d cents, charged %d",
                    bought.exactValue(), expected, bought.cents()));
        }
        if (bought.cents() >= EconomyAccount.CENTS_PER_EMERALD) {
            helper.fail("One cobblestone cost a whole emerald or more: " + bought.cents() + " cents");
        }

        MarketData.Quote sold = market.quoteSell(Good.of(Items.COBBLESTONE), 8, 0L, spread);
        if (sold.cents() <= 0L) {
            helper.fail("Selling 8 cobblestone paid nothing");
        }

        if (!EconomyAccount.format(1234L).equals("12.34") || !EconomyAccount.format(1200L).equals("12")) {
            helper.fail("Balance formatting is wrong: " + EconomyAccount.format(1234L)
                    + " and " + EconomyAccount.format(1200L));
        }
        helper.succeed();
    }

    /** Market stock must survive a save and reload, and recover toward normal at the configured rate. */
    @GameTest(template = TEMPLATE)
    public static void marketStockSurvivesSaveAndRecovers(GameTestHelper helper) {
        MarketCatalog catalog = buildCatalog(helper);
        HolderLookup.Provider registries = helper.getLevel().registryAccess();
        double spread = EconomyConfig.INSTANCE.spread.get();

        MarketData original = new MarketData();
        original.commitSell(Good.of(Items.DIAMOND), 200, 0L, spread);
        original.commitBuy(Good.of(Items.OAK_LOG), 50, 0L, spread);

        MarketData loaded = MarketData.load(original.save(new CompoundTag(), registries), registries);

        List<Item> checked = List.of(Items.DIAMOND, Items.OAK_LOG, Items.COBBLESTONE);
        String mismatches = checked.stream()
                .filter(item -> Math.abs(original.stockOf(item, 0L) - loaded.stockOf(item, 0L)) > EPSILON)
                .map(item -> item + " " + original.stockOf(item, 0L) + " -> " + loaded.stockOf(item, 0L))
                .collect(Collectors.joining(", "));
        if (!mismatches.isEmpty()) {
            helper.fail("Stock changed across save/load: " + mismatches);
        }

        double base = catalog.baseStock(Items.DIAMOND);
        double gapBefore = loaded.stockOf(Items.DIAMOND, 0L) - base;
        double gapAfterADay = loaded.stockOf(Items.DIAMOND, 24000L) - base;
        double expected = gapBefore * (1.0D - EconomyConfig.INSTANCE.recoveryPerDay.get());
        if (Math.abs(gapAfterADay - expected) > 1.0e-6D * Math.max(1.0D, Math.abs(gapBefore))) {
            helper.fail(String.format("After one day the diamond glut should be %.3f over normal, was %.3f",
                    expected, gapAfterADay));
        }
        helper.succeed();
    }

    /**
     * A price set with /soloeconomy price must win over base_prices.json, and crafted items must
     * follow it. Reset must bring the default back.
     *
     * <p>Sets the config in memory rather than through /soloeconomy price set: the command saves
     * the file, and NeoForge's reload of it lands on a background thread in the middle of whatever
     * test runs next. The read-only form of the command still runs, to cover its parsing.
     */
    @GameTest(template = TEMPLATE)
    public static void priceOverridesWinAndCraftedItemsFollow(GameTestHelper helper) throws Exception {
        MinecraftServer server = helper.getLevel().getServer();
        List<? extends String> saved = EconomyConfig.INSTANCE.priceOverrides.get();
        double savedMultiplier = EconomyConfig.INSTANCE.priceMultiplier.get();
        try {
            EconomyConfig.INSTANCE.priceOverrides.set(List.of());
            EconomyConfig.INSTANCE.priceMultiplier.set(1.0D);
            ServerEvents.rebuildCatalog(server);
            double defaultPrice = MarketCatalog.active().primitivePrice(Items.DIAMOND);

            EconomyConfig.INSTANCE.priceOverrides.set(List.of("diamond=100"));
            ServerEvents.rebuildCatalog(server);
            if (server.getCommands().getDispatcher().execute("soloeconomy price minecraft:diamond",
                    server.createCommandSourceStack().withSuppressedOutput()) != 1) {
                helper.fail("/soloeconomy price minecraft:diamond did not run");
            }
            double spread = EconomyConfig.INSTANCE.spread.get();
            double blockSale = new MarketData().quoteSell(Good.of(Items.DIAMOND_BLOCK), 1, 0L, spread).exactValue();
            if (MarketCatalog.active().primitivePrice(Items.DIAMOND) != 100.0D || blockSale < 9 * 100 * (1 - spread) * 0.8D) {
                helper.fail(String.format("Override ignored: diamond %.2f, diamond block sells for %.2f",
                        MarketCatalog.active().primitivePrice(Items.DIAMOND), blockSale));
            }

            EconomyConfig.INSTANCE.priceOverrides.set(List.of());
            ServerEvents.rebuildCatalog(server);
            if (MarketCatalog.active().primitivePrice(Items.DIAMOND) != defaultPrice) {
                helper.fail("Clearing the override did not restore the default diamond price");
            }
        } finally {
            EconomyConfig.INSTANCE.priceOverrides.set(saved);
            EconomyConfig.INSTANCE.priceMultiplier.set(savedMultiplier);
            ServerEvents.rebuildCatalog(server);
        }
        helper.succeed();
    }

    /**
     * priceMultiplier must scale what things cost without changing how deep their markets are,
     * or raising prices would quietly make them swing harder too.
     */
    @GameTest(template = TEMPLATE)
    public static void priceMultiplierScalesPricesNotDepth(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        double saved = EconomyConfig.INSTANCE.priceMultiplier.get();
        List<? extends String> savedOverrides = EconomyConfig.INSTANCE.priceOverrides.get();
        try {
            EconomyConfig.INSTANCE.priceOverrides.set(List.of());
            EconomyConfig.INSTANCE.priceMultiplier.set(1.0D);
            ServerEvents.rebuildCatalog(server);
            double price = MarketCatalog.active().primitivePrice(Items.DIAMOND);
            double depth = MarketCatalog.active().baseStock(Items.DIAMOND);

            EconomyConfig.INSTANCE.priceMultiplier.set(3.0D);
            ServerEvents.rebuildCatalog(server);
            double tripled = MarketCatalog.active().primitivePrice(Items.DIAMOND);
            double tripledDepth = MarketCatalog.active().baseStock(Items.DIAMOND);
            if (Math.abs(tripled - 3 * price) > EPSILON || Math.abs(tripledDepth - depth) > EPSILON) {
                helper.fail(String.format("x3 gave diamond %.3f (was %.3f), depth %.1f (was %.1f)",
                        tripled, price, tripledDepth, depth));
            }
        } finally {
            EconomyConfig.INSTANCE.priceOverrides.set(savedOverrides);
            EconomyConfig.INSTANCE.priceMultiplier.set(saved);
            ServerEvents.rebuildCatalog(server);
        }
        helper.succeed();
    }

    /** Nothing is buyable until found, carrying it unlocks it, and only tradeable things count. */
    @GameTest(template = TEMPLATE)
    public static void carryingAnItemUnlocksBuyingIt(GameTestHelper helper) {
        if (net.neoforged.fml.ModList.get().isLoaded("create")) {
            helper.succeed(); // Create sends a mock player packets it can't receive, crashing the test server
            return;
        }
        MinecraftServer server = helper.getLevel().getServer();
        boolean savedOpen = EconomyConfig.INSTANCE.openMarket.get();
        EconomyConfig.INSTANCE.openMarket.set(false); // with it on, dirt would be tradeable
        ServerEvents.rebuildCatalog(server);
        try {
            checkDiscovery(helper);
        } finally {
            EconomyConfig.INSTANCE.openMarket.set(savedOpen);
            ServerEvents.rebuildCatalog(server);
        }
        helper.succeed();
    }

    private static void checkDiscovery(GameTestHelper helper) {
        ServerPlayer player = helper.makeMockServerPlayerInLevel();
        if (Discovery.canBuy(player, Good.of(Items.DIAMOND))) {
            helper.fail("A new player can already buy diamonds");
        }
        player.getInventory().add(new ItemStack(Items.DIAMOND));
        player.getInventory().add(new ItemStack(Items.DIRT));
        Discovery.discoverCarried(player);
        if (!Discovery.canBuy(player, Good.of(Items.DIAMOND))) {
            helper.fail("Carrying a diamond did not unlock buying diamonds");
        }
        if (Discovery.canBuy(player, Good.of(Items.DIAMOND_BLOCK))) {
            helper.fail("Carrying a diamond unlocked diamond blocks too");
        }
        if (Discovery.canBuy(player, Good.of(Items.DIRT))) {
            helper.fail("Dirt, which no merchant trades, was recorded as discovered");
        }

        player.getInventory().add(PotionContents.createItemStack(Items.POTION, Potions.HEALING));
        Discovery.discoverCarried(player);
        if (!Discovery.canBuy(player, Good.potion(Items.POTION, Potions.HEALING))) {
            helper.fail("Carrying a Potion of Healing did not unlock buying it");
        }
        if (Discovery.canBuy(player, Good.potion(Items.POTION, Potions.STRONG_HEALING))
                || Discovery.canBuy(player, Good.potion(Items.SPLASH_POTION, Potions.HEALING))) {
            helper.fail("Carrying one potion unlocked other potions too");
        }
    }

    /** openMarket must list every priced item, and the audit must still find no loop across them all. */
    @GameTest(template = TEMPLATE)
    public static void openMarketTradesEverythingSafely(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        boolean saved = EconomyConfig.INSTANCE.openMarket.get();
        try {
            EconomyConfig.INSTANCE.openMarket.set(true);
            ServerEvents.rebuildCatalog(server);
            MarketCatalog catalog = MarketCatalog.active();
            if (catalog.size() < 500 || !catalog.isTradeable(Items.DIRT)) {
                helper.fail("Open market only lists " + catalog.size() + " items");
            }
            if (!catalog.loopRisks().isEmpty()) {
                helper.fail("Open market has a crafting loop: " + catalog.loopRisks().get(0).describe());
            }
        } finally {
            EconomyConfig.INSTANCE.openMarket.set(saved);
            ServerEvents.rebuildCatalog(server);
        }
        helper.succeed();
    }

    /**
     * A farm dumping the same thing every day must hit diminishing returns: a month of it has to
     * pay well under four times the first week.
     *
     * <p>Guards against: markets that healed half their drop overnight and floored at 20%, where a
     * 1000-logs-a-day farm earned 8,200 emeralds a month, 4x its first week, enough for an elytra
     * every day.
     */
    @GameTest(template = TEMPLATE)
    public static void dailyDumpingHitsDiminishingReturns(GameTestHelper helper) {
        buildCatalog(helper);
        double spread = EconomyConfig.INSTANCE.spread.get();
        MarketData market = new MarketData();
        double week = 0.0D;
        double month = 0.0D;
        for (int day = 0; day < 30; day++) {
            double paid = market.commitSell(Good.of(Items.OAK_LOG), 1000, day * 24000L, spread).exactValue();
            month += paid;
            if (day < 7) {
                week += paid;
            }
        }
        if (month > 3.0D * week) {
            helper.fail(String.format("A month of 1000 logs a day paid %.0f, %.1fx the first week's %.0f",
                    month, month / week, week));
        }
        helper.succeed();
    }

    /**
     * modRecipes must price a modded machine's output from its ingredients, and stay off by default.
     * The "machine" here is a recipe class the market doesn't otherwise read, with a Create-style
     * chance output that must be priced by its expected count, not as a sure thing, and half a
     * bucket of lava that must be paid for with the empty bucket handed back.
     */
    @GameTest(template = TEMPLATE)
    public static void modRecipesPriceMachineOutputsFromIngredients(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        Recipe<RecipeInput> machine = new TestMachine();
        RecipeManager recipes = new RecipeManager(server.registryAccess());
        List<RecipeHolder<?>> all = new ArrayList<>(server.getRecipeManager().getRecipes());
        all.add(new RecipeHolder<>(ResourceLocation.fromNamespaceAndPath(SoloEconomy.MOD_ID, "test_machine"), machine));
        recipes.replaceRecipes(all);

        boolean saved = EconomyConfig.INSTANCE.modRecipes.get();
        BasePriceLoader.Parsed seeds = BasePriceLoader.current();
        try {
            EconomyConfig.INSTANCE.modRecipes.set(false);
            MarketCatalog off = MarketCatalog.build(seeds.prices(), seeds.untradeable(), MerchantLoader.current(),
                    recipes, server.registryAccess(), server.potionBrewing());
            if (off.bundle(Items.ALLAY_SPAWN_EGG) != null) {
                helper.fail("A modded recipe was read with modRecipes off");
            }

            EconomyConfig.INSTANCE.modRecipes.set(true);
            MarketCatalog on = MarketCatalog.build(seeds.prices(), seeds.untradeable(), MerchantLoader.current(),
                    recipes, server.registryAccess(), server.potionBrewing());
            if (on.bundle(Items.ALLAY_SPAWN_EGG) == null) {
                helper.fail("modRecipes did not price the machine's output");
            }
            // Two patterns at a 25% chance: half a pattern per craft on average, so each costs double.
            double lava = raw(on, Items.LAVA_BUCKET) - raw(on, Items.BUCKET);
            double expected = 2 * (2 * raw(on, Items.IRON_INGOT) + raw(on, Items.REDSTONE) + 0.5 * lava);
            double actual = raw(on, Items.ALLAY_SPAWN_EGG);
            if (Math.abs(actual - expected) > EPSILON) {
                helper.fail(String.format("Machine output worth %.3f, its ingredients %.3f", actual, expected));
            }
        } finally {
            EconomyConfig.INSTANCE.modRecipes.set(saved);
        }
        helper.succeed();
    }

    /**
     * A pile of recipes that all make each other, and make more than they use, must not stall the
     * price book. Modpacks are full of these: ingots to dust and back, ore doubling, unification.
     *
     * <p>Guards against: retrying every route round a recipe loop, which took longer than the age
     * of the universe on twenty items and left worlds stuck at 100% on load.
     */
    @GameTest(template = TEMPLATE)
    public static void tangledRecipesDoNotStallTheCatalog(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        RecipeManager recipes = new RecipeManager(server.registryAccess());
        List<RecipeHolder<?>> all = new ArrayList<>(server.getRecipeManager().getRecipes());
        Ingredient anySherd = Ingredient.of(net.minecraft.tags.ItemTags.DECORATED_POT_SHERDS);
        int n = 0;
        for (ItemStack sherd : anySherd.getItems()) {
            all.add(new RecipeHolder<>(ResourceLocation.fromNamespaceAndPath(SoloEconomy.MOD_ID, "tangle_" + n++),
                    new net.minecraft.world.item.crafting.ShapelessRecipe("", net.minecraft.world.item.crafting.CraftingBookCategory.MISC,
                            new ItemStack(sherd.getItem(), 4), NonNullList.of(Ingredient.EMPTY, anySherd, anySherd, anySherd))));
        }
        all.add(new RecipeHolder<>(ResourceLocation.fromNamespaceAndPath(SoloEconomy.MOD_ID, "tangle_start"),
                new net.minecraft.world.item.crafting.ShapelessRecipe("", net.minecraft.world.item.crafting.CraftingBookCategory.MISC,
                        new ItemStack(anySherd.getItems()[0].getItem()), NonNullList.of(Ingredient.EMPTY, Ingredient.of(Items.COBBLESTONE)))));
        recipes.replaceRecipes(all);

        BasePriceLoader.Parsed seeds = BasePriceLoader.current();
        long start = System.nanoTime();
        MarketCatalog catalog = MarketCatalog.build(seeds.prices(), seeds.untradeable(), MerchantLoader.current(),
                recipes, server.registryAccess(), server.potionBrewing());
        long millis = (System.nanoTime() - start) / 1_000_000L;
        if (millis > 5_000L) {
            helper.fail("Building the price book took " + millis + " ms");
        }
        if (catalog.bundle(Items.DIAMOND_BLOCK) == null) {
            helper.fail("The tangle took ordinary items down with it");
        }
        helper.succeed();
    }

    /**
     * A big modpack's worth of recipes - tens of thousands, tangled and full of free lunches - must
     * still be priced in seconds, with the modded-recipe checks on.
     *
     * <p>Guards against: the price book taking so long on a large pack that the world looks stuck.
     */
    @GameTest(template = TEMPLATE)
    public static void hugeRecipeSetsArePricedInSeconds(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        List<Item> items = net.minecraft.core.registries.BuiltInRegistries.ITEM.stream().filter(item -> item != Items.AIR).toList();
        java.util.Random random = new java.util.Random(42L);
        RecipeManager recipes = new RecipeManager(server.registryAccess());
        List<RecipeHolder<?>> all = new ArrayList<>(server.getRecipeManager().getRecipes());
        for (int i = 0; i < 40_000; i++) {
            NonNullList<Ingredient> inputs = NonNullList.create();
            for (int slot = random.nextInt(9); slot >= 0; slot--) {
                // One in five slots takes any of a big group, like a tag.
                Item[] choices = new Item[random.nextInt(5) == 0 ? 2 + random.nextInt(62) : 1];
                for (int c = 0; c < choices.length; c++) {
                    choices[c] = items.get(random.nextInt(items.size()));
                }
                inputs.add(Ingredient.of(choices));
            }
            all.add(new RecipeHolder<>(ResourceLocation.fromNamespaceAndPath(SoloEconomy.MOD_ID, "huge_" + i),
                    new net.minecraft.world.item.crafting.ShapelessRecipe("", net.minecraft.world.item.crafting.CraftingBookCategory.MISC,
                            new ItemStack(items.get(random.nextInt(items.size())), 1 + random.nextInt(4)), inputs)));
        }
        recipes.replaceRecipes(all);

        boolean saved = EconomyConfig.INSTANCE.modRecipes.get();
        BasePriceLoader.Parsed seeds = BasePriceLoader.current();
        try {
            EconomyConfig.INSTANCE.modRecipes.set(true);
            long start = System.nanoTime();
            MarketCatalog.build(seeds.prices(), seeds.untradeable(), MerchantLoader.current(), recipes, server.registryAccess(),
                    server.potionBrewing());
            long millis = (System.nanoTime() - start) / 1_000_000L;
            if (millis > 15_000L) {
                helper.fail("Pricing 40,000 extra recipes took " + millis + " ms");
            }
        } finally {
            EconomyConfig.INSTANCE.modRecipes.set(saved);
        }
        helper.succeed();
    }

    /**
     * A stock certificate unlocks one of the most valuable goods the player hasn't found, and pays
     * out emeralds instead once there is nothing left to unlock.
     */
    @GameTest(template = TEMPLATE)
    public static void stockCertificatesUnlockRareGoods(GameTestHelper helper) {
        if (net.neoforged.fml.ModList.get().isLoaded("create")) {
            helper.succeed(); // Create sends a mock player packets it can't receive, crashing the test server
            return;
        }
        MinecraftServer server = helper.getLevel().getServer();
        boolean savedOpen = EconomyConfig.INSTANCE.openMarket.get();
        boolean savedDiscovery = EconomyConfig.INSTANCE.requireDiscovery.get();
        EconomyConfig.INSTANCE.openMarket.set(false);
        EconomyConfig.INSTANCE.requireDiscovery.set(true);
        ServerEvents.rebuildCatalog(server);
        try {
            ServerPlayer player = helper.makeMockServerPlayerInLevel();
            MarketCatalog catalog = MarketCatalog.active();
            Good unlocked = StockCertificates.redeem(player);
            if (unlocked == null || !Discovery.canBuy(player, unlocked)) {
                helper.fail("A certificate did not unlock anything");
                return;
            }
            int all = catalog.goods().size();
            long richer = catalog.goods().stream()
                    .filter(item -> catalog.baseValue(item) > catalog.baseValue(unlocked)).count();
            if (richer >= (all + 3) / 4) {
                helper.fail(unlocked + " is not one of the most valuable goods");
            }

            EconomyConfig.INSTANCE.requireDiscovery.set(false); // everything is unlocked: it cashes in
            long before = EconomyAccount.balance(player);
            if (StockCertificates.redeem(player) != null
                    || EconomyAccount.balance(player) - before != StockCertificates.cashValue()) {
                helper.fail("With nothing to unlock, a certificate did not pay out");
            }
            var dungeon = server.reloadableRegistries().getLootTable(net.minecraft.resources.ResourceKey.create(
                    net.minecraft.core.registries.Registries.LOOT_TABLE, ResourceLocation.withDefaultNamespace("chests/simple_dungeon")));
            // A quarter of dungeon chests: two hundred without one would be a broken loot hook, not bad luck.
            var params = new net.minecraft.world.level.storage.loot.LootParams.Builder(helper.getLevel())
                    .withParameter(net.minecraft.world.level.storage.loot.parameters.LootContextParams.ORIGIN, net.minecraft.world.phys.Vec3.ZERO)
                    .create(net.minecraft.world.level.storage.loot.parameters.LootContextParamSets.CHEST);
            boolean found = false;
            for (int i = 0; i < 200 && !found; i++) {
                found = dungeon.getRandomItems(params).stream().anyMatch(stack -> stack.is(com.soloeconomy.registry.ModBlocks.STOCK_CERTIFICATE.get()));
            }
            if (!found) {
                helper.fail("No stock certificate in 200 dungeon chests");
            }
        } finally {
            EconomyConfig.INSTANCE.openMarket.set(savedOpen);
            EconomyConfig.INSTANCE.requireDiscovery.set(savedDiscovery);
            ServerEvents.rebuildCatalog(server);
        }
        helper.succeed();
    }

    /**
     * The biggest market reply must fit in one packet and come back intact.
     *
     * <p>Guards against: a cap on listings, which disconnected a player whose open market had 2,069
     * priced items.
     */
    @GameTest(template = TEMPLATE)
    public static void hugeMarketsFitInOnePacket(GameTestHelper helper) {
        List<Listing> many = java.util.Collections.nCopies(MarketListingsPayload.MAX_LISTINGS,
                new Listing(Good.of(Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE), 99999.99F, 99999.99F, 1.0F, true, (byte) 2));
        MarketListingsPayload sent = new MarketListingsPayload(List.of(), many, List.of(), 0.1F, Long.MAX_VALUE);
        var buf = new net.minecraft.network.RegistryFriendlyByteBuf(io.netty.buffer.Unpooled.buffer(),
                helper.getLevel().getServer().registryAccess());
        MarketListingsPayload.STREAM_CODEC.encode(buf, sent);
        int size = buf.readableBytes();
        MarketListingsPayload back = MarketListingsPayload.STREAM_CODEC.decode(buf);
        if (size > 1_000_000) {
            helper.fail("The largest market reply is " + size + " bytes, over the 1 MB packet limit");
        }
        if (back.listings().size() != many.size() || !back.listings().get(many.size() - 1).equals(many.get(0))) {
            helper.fail("The largest market reply did not survive the trip");
        }
        helper.succeed();
    }

    /**
     * Every potion is its own good, priced from how it is brewed.
     *
     * <p>Guards against: potions being one item to the market, which is why they couldn't be
     * traded at all - a Potion of Healing and a Potion of Swiftness would have had one price.
     */
    @GameTest(template = TEMPLATE)
    public static void potionsArePricedByBrewing(GameTestHelper helper) {
        MarketCatalog catalog = buildCatalog(helper);
        Good water = Good.potion(Items.POTION, Potions.WATER);
        Good awkward = Good.potion(Items.POTION, Potions.AWKWARD);
        Good healing = Good.potion(Items.POTION, Potions.HEALING);
        Good strong = Good.potion(Items.POTION, Potions.STRONG_HEALING);
        Good splash = Good.potion(Items.SPLASH_POTION, Potions.HEALING);
        Good lingering = Good.potion(Items.LINGERING_POTION, Potions.HEALING);
        Good arrow = Good.potion(Items.TIPPED_ARROW, Potions.HEALING);
        for (Good good : List.of(water, awkward, healing, strong, splash, lingering, arrow)) {
            if (!catalog.isTradeable(good)) {
                helper.fail(good.key() + " is not for sale");
                return;
            }
        }
        if (catalog.bundle(Good.potion(Items.POTION, Potions.LUCK)) != null || catalog.bundle(Good.of(Items.POTION)) != null
                || catalog.bundle(Good.potion(Items.TIPPED_ARROW, Potions.AWKWARD)) != null) {
            helper.fail("A potion that can't be brewed has a price");
        }
        if (catalog.merchant("alchemist") == null || !catalog.merchant("alchemist").goods().contains(splash)) {
            helper.fail("The Alchemist doesn't sell splash potions");
        }

        // A water bottle is its bottle; each brew adds a third of its ingredient and a sixtieth of blaze powder.
        double bottle = catalog.baseValue(Good.of(Items.GLASS_BOTTLE));
        double brew = catalog.baseValue(Good.of(Items.GLISTERING_MELON_SLICE)) / 3.0D
                + catalog.baseValue(Good.of(Items.BLAZE_POWDER)) / 60.0D;
        if (Math.abs(catalog.baseValue(water) - bottle) > 1.0e-6D
                || Math.abs(catalog.baseValue(healing) - catalog.baseValue(awkward) - brew) > 1.0e-6D) {
            helper.fail(String.format("Healing is worth %.4f from awkward %.4f; brewing adds %.4f",
                    catalog.baseValue(healing), catalog.baseValue(awkward), brew));
        }
        if (!(catalog.baseValue(strong) > catalog.baseValue(healing)
                && catalog.baseValue(splash) > catalog.baseValue(healing)
                && catalog.baseValue(lingering) > catalog.baseValue(splash)
                && catalog.baseValue(arrow) < catalog.baseValue(lingering)
                && catalog.baseValue(arrow) > catalog.baseValue(Good.of(Items.ARROW)))) {
            helper.fail("Potion prices are out of order: each brew and each tipped arrow should cost what went in");
        }
        helper.succeed();
    }

    /**
     * Brewing from bought ingredients and selling the result must lose money, every brew.
     *
     * <p>Guards against: a potion being worth more than what it's brewed from, which would turn a
     * brewing stand into an emerald printer.
     */
    @GameTest(template = TEMPLATE)
    public static void brewingBoughtIngredientsNeverPays(GameTestHelper helper) {
        MarketCatalog catalog = buildCatalog(helper);
        PotionBrewing brewing = helper.getLevel().getServer().potionBrewing();
        double spread = EconomyConfig.INSTANCE.minimumSpread();
        MarketData market = new MarketData();
        double fuel = market.spotBuyPrice(Good.of(Items.BLAZE_POWDER), 0L, spread) / 60.0D;
        int checked = 0;
        for (Good input : catalog.goods()) {
            if (input.potion() == null || input.item() == Items.TIPPED_ARROW) {
                continue;
            }
            ItemStack bottle = input.stack(1);
            for (Good reagent : catalog.goods()) {
                ItemStack ingredient = reagent.stack(1);
                if (reagent.potion() != null || !brewing.hasMix(bottle, ingredient)) {
                    continue;
                }
                Good made = Good.of(brewing.mix(ingredient, bottle.copy()));
                if (made == null || !catalog.isTradeable(made)) {
                    continue;
                }
                double cost = market.spotBuyPrice(input, 0L, spread) + market.spotBuyPrice(reagent, 0L, spread) / 3.0D + fuel;
                ItemStack left = ingredient.getCraftingRemainingItem();
                if (!left.isEmpty()) {
                    cost -= market.spotSellPrice(Good.of(left.getItem()), 0L, spread) / 3.0D; // dragon's breath's bottle
                }
                double paid = market.spotSellPrice(made, 0L, spread);
                if (paid >= cost) {
                    helper.fail(String.format("Brewing %s into %s costs %.4f and sells for %.4f",
                            reagent.key(), made.key(), cost, paid));
                    return;
                }
                checked++;
            }
        }
        if (checked < 100) {
            helper.fail("Only " + checked + " brews were checked; potions are missing from the market");
        }
        helper.succeed();
    }

    /**
     * Only a plain potion is a good: renamed or custom potions aren't, and a potion survives being
     * bought, saved and sent over the network as the same good.
     */
    @GameTest(template = TEMPLATE)
    public static void onlyPlainPotionsTrade(GameTestHelper helper) {
        Good healing = Good.of(PotionContents.createItemStack(Items.POTION, Potions.HEALING));
        if (!Good.potion(Items.POTION, Potions.HEALING).equals(healing)
                || healing.equals(Good.of(PotionContents.createItemStack(Items.POTION, Potions.SWIFTNESS)))) {
            helper.fail("Two potions with different contents are the same good, or one potion is two");
            return;
        }
        ItemStack renamed = healing.stack(1);
        renamed.set(DataComponents.CUSTOM_NAME, Component.literal("Juice"));
        ItemStack custom = new ItemStack(Items.POTION);
        custom.set(DataComponents.POTION_CONTENTS, new PotionContents(Optional.of(Potions.HEALING), Optional.of(0xFF0000), List.of()));
        if (Good.of(renamed) != null || Good.of(custom) != null) {
            helper.fail("A renamed or custom-coloured potion counts as a plain one");
        }
        if (!healing.equals(Good.of(healing.stack(1))) || !"minecraft:potion[minecraft:healing]".equals(healing.key())) {
            helper.fail("A bought potion isn't the good it was bought as, or saves under the wrong key: " + healing.key());
        }
        var buf = new net.minecraft.network.RegistryFriendlyByteBuf(io.netty.buffer.Unpooled.buffer(),
                helper.getLevel().getServer().registryAccess());
        Good.STREAM_CODEC.encode(buf, healing);
        Good.STREAM_CODEC.encode(buf, Good.of(Items.DIAMOND));
        if (!healing.equals(Good.STREAM_CODEC.decode(buf)) || !Good.of(Items.DIAMOND).equals(Good.STREAM_CODEC.decode(buf))) {
            helper.fail("A good changed on its way over the network");
        }
        helper.succeed();
    }

    /**
     * Loot-only finds have a price and a merchant who deals in them.
     *
     * <p>Guards against: music discs, sherds, armour trims and the like being untradeable because
     * no recipe makes them, and a renamed item id (1.21's turtle scute) silently losing its price.
     */
    @GameTest(template = TEMPLATE)
    public static void lootFindsAreTradeable(GameTestHelper helper) {
        MarketCatalog catalog = buildCatalog(helper);
        for (Item item : List.of(Items.MUSIC_DISC_CAT, Items.MUSIC_DISC_PIGSTEP, Items.ANGLER_POTTERY_SHERD,
                Items.SENTRY_ARMOR_TRIM_SMITHING_TEMPLATE, Items.SILENCE_ARMOR_TRIM_SMITHING_TEMPLATE,
                Items.CHAINMAIL_CHESTPLATE, Items.DIAMOND_HORSE_ARMOR, Items.ENCHANTED_GOLDEN_APPLE,
                Items.WITHER_SKELETON_SKULL, Items.CREEPER_BANNER_PATTERN, Items.GOAT_HORN, Items.TURTLE_SCUTE)) {
            if (!catalog.isTradeable(item)) {
                helper.fail(item + " is not for sale");
                return;
            }
        }
        // A template plus 7 diamonds makes two, so a dearer template would pay to copy.
        double cap = 7.0D * catalog.primitivePrice(Items.DIAMOND);
        for (Item item : net.minecraft.core.registries.BuiltInRegistries.ITEM) {
            if (item instanceof net.minecraft.world.item.SmithingTemplateItem && catalog.primitivePrice(item) > cap + EPSILON) {
                helper.fail(item + " costs more than the 7 diamonds that copy it");
            }
        }
        helper.succeed();
    }

    /**
     * The search box narrows word by word, and understands @mod and #tag.
     *
     * <p>Guards against: an open market of thousands of goods being searchable only by name.
     */
    @GameTest(template = TEMPLATE)
    public static void searchUnderstandsModsAndTags(GameTestHelper helper) {
        buildCatalog(helper);
        Good iron = Good.of(Items.IRON_INGOT);
        Good log = Good.of(Items.OAK_LOG);
        Good swiftness = Good.potion(Items.POTION, Potions.SWIFTNESS);
        Map<String, Boolean> cases = new java.util.LinkedHashMap<>();
        cases.put("iron ingot", true);
        cases.put("ingot iron", true);
        cases.put("@minecraft", true);
        cases.put("@Mine", true);
        cases.put("@nosuchmod", false);
        cases.put("#ingots", true);
        cases.put("iron #ingots", true);
        cases.put("gold #ingots", false);
        cases.put("#logs", false);
        cases.put("@", true);
        cases.put("#", true);
        for (Map.Entry<String, Boolean> c : cases.entrySet()) {
            if (MarketSearch.matches(iron, c.getKey()) != c.getValue()) {
                helper.fail("Searching \"" + c.getKey() + "\" for an iron ingot should be " + c.getValue());
                return;
            }
        }
        if (!MarketSearch.matches(log, "#logs") || !MarketSearch.matches(swiftness, "@minecraft speed")) {
            helper.fail("#logs missed an oak log, or @minecraft speed missed a Potion of Swiftness");
        }
        helper.succeed();
    }

    private static double raw(MarketCatalog catalog, Item item) {
        double total = 0.0D;
        for (var part : catalog.bundle(item).contents().entrySet()) {
            total += part.getValue() * catalog.primitivePrice(part.getKey());
        }
        return total;
    }

    /**
     * Broker deals drop the fee to zero on one side of a trade. Even then, buying a thing fee-free
     * and selling it straight back at a Broker's stall must lose, for every item, or a deal is a
     * money machine. Today's deals must also be stable and never put one item on both lists.
     */
    @GameTest(template = TEMPLATE)
    public static void brokerDealsNeverPayToFlip(GameTestHelper helper) {
        MarketCatalog catalog = buildCatalog(helper);
        MinecraftServer server = helper.getLevel().getServer();
        double brokerSpread = EconomyConfig.INSTANCE.effectiveSpread(true);
        for (Good item : catalog.goods()) {
            for (int count : new int[]{1, 64}) {
                MarketData market = new MarketData();
                MarketData.Quote bought = market.commitBuy(item, count, 0L, 0.0D);
                MarketData.Quote sold = market.quoteSell(item, count, 0L, brokerSpread);
                if (sold.cents() >= bought.cents()) {
                    helper.fail(String.format("Fee-free %dx %s costs %d and sells back for %d",
                            count, item, bought.cents(), sold.cents()));
                }
            }
        }

        List<Good> deals = BrokerDeals.goods(server);
        int expected = 2 * EconomyConfig.INSTANCE.brokerDeals.get();
        if (deals.size() != expected || deals.stream().distinct().count() != expected
                || !deals.equals(BrokerDeals.goods(server))) {
            helper.fail("Today's deals are the wrong size, repeat an item, or change between calls: " + deals);
        }
        Good offer = deals.get(0);
        Good wanted = deals.get(deals.size() - 1);
        if (BrokerDeals.spread(server, offer, true, true) != 0.0D
                || BrokerDeals.spread(server, offer, false, true) != brokerSpread
                || BrokerDeals.spread(server, wanted, false, true) != 0.0D
                || BrokerDeals.spread(server, offer, true, false) != EconomyConfig.INSTANCE.effectiveSpread(false)) {
            helper.fail("A deal waived the wrong fee, or applied at a stall with no Broker");
        }
        helper.succeed();
    }

    /** A modded machine recipe, shaped like Create's: outputs with a chance, read by method name. */
    public static final class TestMachine implements Recipe<RecipeInput> {
        public List<net.neoforged.neoforge.fluids.crafting.SizedFluidIngredient> getFluidIngredients() {
            return List.of(net.neoforged.neoforge.fluids.crafting.SizedFluidIngredient.of(
                    net.minecraft.world.level.material.Fluids.LAVA, 500));
        }

        public List<TestOutput> getRollableResults() {
            return List.of(new TestOutput(new ItemStack(Items.ALLAY_SPAWN_EGG, 2), 0.25F));
        }

        @Override
        public boolean matches(RecipeInput input, Level level) {
            return false;
        }

        @Override
        public ItemStack assemble(RecipeInput input, HolderLookup.Provider registries) {
            return getResultItem(registries);
        }

        @Override
        public boolean canCraftInDimensions(int width, int height) {
            return false;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider registries) {
            return new ItemStack(Items.ALLAY_SPAWN_EGG);
        }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            return NonNullList.of(Ingredient.EMPTY, Ingredient.of(Items.IRON_INGOT),
                    Ingredient.of(Items.IRON_INGOT), Ingredient.of(Items.REDSTONE));
        }

        @Override
        public RecipeSerializer<?> getSerializer() {
            return RecipeSerializer.SHAPELESS_RECIPE;
        }

        @Override
        public RecipeType<?> getType() {
            return RecipeType.CRAFTING;
        }
    }

    public static final class TestOutput {
        private final ItemStack stack;
        private final float chance;

        TestOutput(ItemStack stack, float chance) {
            this.stack = stack;
            this.chance = chance;
        }

        public ItemStack getStack() {
            return stack;
        }

        public float getChance() {
            return chance;
        }
    }
}

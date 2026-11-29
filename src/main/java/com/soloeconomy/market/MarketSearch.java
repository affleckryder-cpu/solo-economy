package com.soloeconomy.market;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;

import java.util.Locale;

/**
 * What the market's search box understands. Every word has to match, so words narrow each other
 * down:
 * <ul>
 *   <li>{@code @create} - goods from a mod, by its id or its name ({@code @farmersdelight} finds
 *       Farmer's Delight)</li>
 *   <li>{@code #ingots} - goods in an item tag whose id contains the word ({@code c:ingots},
 *       {@code minecraft:logs})</li>
 *   <li>anything else - the good's name, its id, or a potion's effect</li>
 * </ul>
 * So {@code @create #ingots} lists Create's ingots, and {@code @create brass} its brass.
 */
public final class MarketSearch {

    private MarketSearch() {
    }

    public static boolean matches(Good good, String search) {
        String[] words = search.trim().toLowerCase(Locale.ROOT).split("\\s+");
        ItemStack stack = good.stack(1);
        for (String word : words) {
            boolean found;
            if (word.startsWith("@")) {
                found = fromMod(good, word.substring(1));
            } else if (word.startsWith("#")) {
                String tag = word.substring(1);
                found = tag.isEmpty() || stack.getTags().anyMatch(key -> key.location().toString().contains(tag));
            } else {
                found = named(good, stack, word);
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    /** By id or display name, ignoring spaces and punctuation: "Farmer's Delight" is farmersdelight. */
    private static boolean fromMod(Good good, String mod) {
        String wanted = squash(mod);
        String namespace = BuiltInRegistries.ITEM.getKey(good.item()).getNamespace();
        if (squash(namespace).contains(wanted)) {
            return true;
        }
        return ModList.get().getModContainerById(namespace)
                .map(container -> squash(container.getModInfo().getDisplayName()).contains(wanted))
                .orElse(false);
    }

    private static boolean named(Good good, ItemStack stack, String word) {
        // The stack's id, not the item's, so "healing" finds the Potion of Healing.
        if (stack.getDescriptionId().toLowerCase(Locale.ROOT).contains(word)
                || stack.getHoverName().getString().toLowerCase(Locale.ROOT).contains(word)) {
            return true;
        }
        // The market lists a potion by its effect ("Speed"), so that has to find it too.
        if (good.potion() != null) {
            for (MobEffectInstance effect : good.potion().value().getEffects()) {
                if (Component.translatable(effect.getDescriptionId()).getString().toLowerCase(Locale.ROOT).contains(word)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String squash(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }
}

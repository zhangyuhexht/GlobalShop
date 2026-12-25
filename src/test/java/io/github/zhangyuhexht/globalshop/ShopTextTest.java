package io.github.zhangyuhexht.globalshop;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShopTextTest {
    @Test
    void existingPromptGetsAccentsWithoutChangingItsWords() {
        Component message = ShopText.prompt("准备上架 {quantity} 个物品。请输入每件单价，输入 cancel 取消。", "quantity", 99);
        assertEquals("准备上架 99 个物品。请输入每件单价，输入 can 或 cancel 取消。",
                PlainTextComponentSerializer.plainText().serialize(message));
        assertEquals(TextColor.color(0xC5E0F4), message.color());
        assertTrue(hasColor(message, "99", NamedTextColor.AQUA));
        assertTrue(hasColor(message, "每件单价", NamedTextColor.YELLOW));
        assertTrue(hasColor(message, "can", NamedTextColor.AQUA));
        assertTrue(hasColor(message, "cancel", NamedTextColor.AQUA));
    }

    @Test
    void cancellationMatchesCompleteAliasesRegardlessOfCase() {
        for (String alias : new String[]{"can", "Can", "CAN", "cAn", "cancel", "Cancel", "CANCEL", "caNcEL"}) {
            assertTrue(ShopText.cancelsInput(alias), alias);
        }
        for (String input : new String[]{"c", "candle", "cancelled", "2", "can help"}) {
            assertFalse(ShopText.cancelsInput(input), input);
        }
        String prompt = "请输入搜索关键词，输入 can 或 cancel 取消。";
        assertEquals(prompt, PlainTextComponentSerializer.plainText().serialize(ShopText.prompt(prompt)));
    }

    @Test
    void commandAndPriceStayDistinctFromTheirDescriptions() {
        Component help = ShopText.message("/{command} browse  浏览商品", "command", "market");
        assertTrue(hasColor(help, "/market browse", NamedTextColor.AQUA));
        Component lore = ShopText.lore("卖家：{seller}，单价：{unit}", "seller", "{unit}", "unit", "¥3");
        assertTrue(hasColor(lore, "{unit}", NamedTextColor.AQUA));
        assertTrue(hasColor(lore, "¥3", NamedTextColor.GOLD));
    }

    @Test
    void payoutColorsTheAmountAndKeepsTheConfiguredSentence() {
        Component message = ShopText.message("商店已向你支付 {amount}。", "amount", "¥247.5");
        assertEquals("商店已向你支付 ¥247.5。", PlainTextComponentSerializer.plainText().serialize(message));
        assertEquals(TextColor.color(0xC5E0F4), message.color());
        assertTrue(hasColor(message, "¥247.5", NamedTextColor.GOLD));
    }

    @Test
    void itemPreviewRecolorsGrayIncludingNestedTextAndTranslationArguments() {
        Component original = Component.translatable("example.tooltip", Component.text("detail", TextColor.color(0x909090)))
                .color(NamedTextColor.DARK_GRAY).append(Component.text("colored", NamedTextColor.GREEN))
                .append(Component.text("plain", NamedTextColor.GRAY));
        TranslatableComponent preview = (TranslatableComponent) ShopText.preview(original);
        assertEquals(NamedTextColor.DARK_GRAY, original.color());
        assertEquals(NamedTextColor.WHITE, preview.color());
        assertTrue(hasColor(preview, "colored", NamedTextColor.GREEN));
        assertTrue(hasColor(preview, "plain", NamedTextColor.WHITE));
        assertTrue(hasColor((Component) preview.arguments().getFirst().value(), "detail", NamedTextColor.WHITE));
    }

    private static boolean hasColor(Component component, String content, NamedTextColor color) {
        if (component instanceof TextComponent text && text.content().equals(content) && color.equals(text.color())) return true;
        return component.children().stream().anyMatch(child -> hasColor(child, content, color));
    }
}

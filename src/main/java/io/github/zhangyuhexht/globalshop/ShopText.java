package io.github.zhangyuhexht.globalshop;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ShopText {
    private static final TextColor CHAT_BODY = TextColor.color(0xC5E0F4);
    private static final TextColor MENU_TITLE = TextColor.color(0x124753);
    private static final String CANCEL_WORD = "(?i:\\bcan(?:cel)?\\b)";
    private static final Pattern CANCEL_INPUT = Pattern.compile(CANCEL_WORD);
    private static final Pattern HIGHLIGHT = Pattern.compile(
            "(?<command>/(?:\\{command}|[a-z0-9][a-z0-9_:-]*)(?: (?:browse|sell|me|help|admin(?: [a-z|]+)?))?(?![a-z0-9_:-]))"
                    + "|\\{(?<field>[a-z][a-z-]*)}"
                    + "|(?<cancel>" + CANCEL_WORD + ")"
                    + "|(?<notice>每件单价|单价|搜索关键词|关键词|自定义数量|剩余数量|最多可放入|背包空间不足|余额不足"
                    + "|购买失败|交易已取消|已超时|已售完|需要核对|待入账|无法容纳|已上架|购买成功|已下架"
                    + "|已更新|已撤销|已重载|退款|返还)");

    private ShopText() {}

    static Component message(String template, Object... values) {
        return render(template, CHAT_BODY, values);
    }

    static boolean cancelsInput(String input) {
        return CANCEL_INPUT.matcher(input).matches();
    }

    static Component prompt(String template, Object... values) {
        Matcher aliases = CANCEL_INPUT.matcher(template);
        if (!aliases.find()) return message(template + " 输入 can 或 cancel 取消。", values);
        int firstStart = aliases.start();
        int firstEnd = aliases.end();
        String firstAlias = aliases.group();
        while (aliases.find()) {
            if (!firstAlias.equalsIgnoreCase(aliases.group())) return message(template, values);
        }
        String withBothAliases = template.substring(0, firstStart) + "can 或 cancel" + template.substring(firstEnd);
        return message(withBothAliases, values);
    }

    static Component title(String text) {
        return Component.text(text, MENU_TITLE);
    }

    static Component label(String template, Object... values) {
        return render(template, NamedTextColor.GOLD, values).decoration(TextDecoration.ITALIC, false);
    }

    static Component lore(String template, Object... values) {
        return render(template, NamedTextColor.WHITE, values).decoration(TextDecoration.ITALIC, false);
    }

    private static Component render(String template, TextColor base, Object... values) {
        TextComponent.Builder output = Component.text().color(base);
        Matcher match = HIGHLIGHT.matcher(template);
        int position = 0;
        while (match.find()) {
            output.append(Component.text(template.substring(position, match.start())));
            String token = match.group();
            String field = match.group("field");
            if (field != null) {
                output.append(Component.text(value(field, token, values), fieldColor(field)));
            } else if (match.group("command") != null) {
                output.append(Component.text(token.replace("{command}", value("command", "{command}", values)), NamedTextColor.AQUA));
            } else if (match.group("cancel") != null) {
                output.append(Component.text(token, NamedTextColor.AQUA));
            } else {
                output.append(Component.text(token, noticeColor(token)));
            }
            position = match.end();
        }
        return output.append(Component.text(template.substring(position))).build();
    }

    private static String value(String field, String fallback, Object... values) {
        for (int index = 0; index < values.length; index += 2) {
            if (field.equals(values[index]) && values[index + 1] != null) return values[index + 1].toString();
        }
        return fallback;
    }

    private static NamedTextColor fieldColor(String field) {
        return switch (field) {
            case "price", "amount", "unit", "total", "spent", "earned", "sold-total", "personal", "platform", "turnover", "fees"
                    -> NamedTextColor.GOLD;
            default -> NamedTextColor.AQUA;
        };
    }

    private static NamedTextColor noticeColor(String word) {
        return switch (word) {
            case "已上架", "购买成功", "已下架", "已更新", "已重载", "退款", "返还" -> NamedTextColor.AQUA;
            case "背包空间不足", "余额不足", "购买失败", "交易已取消", "已超时", "已售完", "已撤销", "无法容纳"
                    -> NamedTextColor.RED;
            default -> NamedTextColor.YELLOW;
        };
    }

    static Component preview(Component source) {
        return replaceGray(source).colorIfAbsent(NamedTextColor.WHITE).decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }

    private static Component replaceGray(Component source) {
        TextColor color = source.color();
        if (color != null && color.red() == color.green() && color.green() == color.blue() && color.red() != 255) {
            source = source.color(NamedTextColor.WHITE);
        }
        if (!source.children().isEmpty()) source = source.children(source.children().stream().map(ShopText::replaceGray).toList());
        if (source instanceof TranslatableComponent translated && !translated.arguments().isEmpty()) {
            source = translated.arguments(translated.arguments().stream().map(argument -> {
                if (argument.value() instanceof Component text) return replaceGray(text);
                return argument;
            }).toList());
        }
        return source;
    }
}

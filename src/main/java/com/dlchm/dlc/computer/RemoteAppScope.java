package com.dlchm.dlc.computer;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Only verified local application bundles explicitly named by the owner enter a remote task. */
final class RemoteAppScope {
    private static final Pattern BUNDLE = Pattern.compile(
            "^/(?:System/)?Applications/(?:Utilities/)?([^/]+)\\.app/Contents/MacOS/[^/]+$");
    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("lark", "飞书"), Map.entry("wechat", "微信"), Map.entry("wecom", "企业微信"),
            Map.entry("calculator", "计算器"), Map.entry("notes", "备忘录"), Map.entry("calendar", "日历"),
            Map.entry("reminders", "提醒事项"), Map.entry("mail", "邮件"), Map.entry("google chrome", "Chrome"),
            Map.entry("microsoft excel", "Excel"), Map.entry("microsoft word", "Word"),
            Map.entry("microsoft powerpoint", "PowerPoint"), Map.entry("dingtalk", "钉钉"));

    static boolean includes(String request, AppGrants.App app) {
        if (app == null || request == null) return false;
        int split = app.description().indexOf("  ");
        if (split < 0) return false;
        var match = BUNDLE.matcher(app.description().substring(split + 2));
        if (!match.matches()) return false;
        String bundle = match.group(1).toLowerCase(Locale.ROOT);
        if (bundle.matches(".*(terminal|iterm|system settings|system preferences|keychain|script editor|automator|passwords|console|shortcuts).*"))
            return false;
        String text = request.toLowerCase(Locale.ROOT);
        if (bundle.equals("wechat")) text = text.replace("企业微信", "");
        String alias = ALIASES.get(bundle);
        return named(text, bundle) || (alias != null && named(text, alias.toLowerCase(Locale.ROOT)));
    }

    private static boolean named(String text, String name) {
        return !name.isBlank() && Pattern.compile("(?<![a-z0-9])" + Pattern.quote(name) + "(?![a-z0-9])")
                .matcher(text).find();
    }
}

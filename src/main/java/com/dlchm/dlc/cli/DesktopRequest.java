package com.dlchm.dlc.cli;

import java.util.regex.Pattern;

/** Suggest desktop mode only for local, interactive user input. */
final class DesktopRequest {
    private static final Pattern APP = Pattern.compile("飞书|微信|企业微信|钉钉|Lark|WeChat|Slack|Teams|桌面|应用窗口", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTION = Pattern.compile("点击|双击|点开|打开|切换|查看|看下|看一下|发给|发消息|回复|输入|操作|读取|发送|点一下");
    private static final Pattern CHAT = Pattern.compile("好友|聊天|会话|对话|联系人|发给我|发来的|发的.{0,8}消息|回复.{0,12}收到");
    private static final Pattern FOLLOW_UP = Pattern.compile("点开|点击|给他|给她|回他|回她|回复|继续查看|看下正文");
    private static final Pattern DISCUSSION = Pattern.compile("代码|脚本|接口|怎么|如何|为什么|不能|无法|实现|开发|测试|排查|不要|别点|不要发|能否|能不能");

    static boolean suggests(String text, boolean previousDesktop) {
        if (text.startsWith("/") || text.length() > 400 || DISCUSSION.matcher(text).find()) return false;
        return (ACTION.matcher(text).find() && (APP.matcher(text).find() || CHAT.matcher(text).find()))
                || (previousDesktop && FOLLOW_UP.matcher(text).find());
    }

    static String prompt(String text, String previous) {
        if (previous == null || !FOLLOW_UP.matcher(text).find()) return text;
        return "上一轮用户请求仅用于识别应用和联系人，不得重做或沿用发送授权：" + previous
                + "\n本轮用户请求：" + text;
    }
}

package com.dlchm.dlc.cli;

import java.util.regex.Pattern;

/** Select desktop mode only for local, interactive user input. */
public final class DesktopRequest {
    private static final Pattern APP = Pattern.compile("飞书|微信|企业微信|计算器|备忘录|日历|提醒事项|Safari|Chrome|Excel|Word|邮件|浏览器|钉钉|Lark|WeChat|Slack|Teams|桌面软件|应用窗口", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTION = Pattern.compile("点击|双击|点开|打开|切换|查看|看下|看看|看一下|查一下|查下|发给|发消息|回复|输入|操作|读取|发送|点一下");
    private static final Pattern CHAT = Pattern.compile("好友|聊天|会话|对话|联系人|发给我|发来的|发的.{0,8}消息|回复.{0,12}收到");
    private static final Pattern FOLLOW_UP = Pattern.compile("点开|点击|给他|给她|回他|回她|回复|^继续|^接着|^重试|^改成|^改为|^换成|^只看|^进度|^看错了|^现在怎么样|^刚才|看下正文|先别发|不要发|停止发送");
    private static final Pattern DISCUSSION = Pattern.compile("代码|脚本|接口|怎么|如何|为什么|不能|无法|实现|开发|测试|排查|别点|能否|能不能");

    public static boolean suggests(String text, boolean previousDesktop) {
        if (text.startsWith("/") || text.length() > 400) return false;
        if (previousDesktop && text.matches("^(继续|接着|重试|先别发|不要发|停止发送)[。！! ]*$")) return true;
        // A later condition ("如果无法辨认就停") must not turn a clear desktop action into shell work.
        String lead = text.split("[，。；,;！!\\n]", 2)[0];
        if (text.startsWith("不要") || DISCUSSION.matcher(lead).find()) return false;
        if (!ACTION.matcher(lead).find() && DISCUSSION.matcher(text).find()) return false;
        return (ACTION.matcher(text).find() && (APP.matcher(text).find() || CHAT.matcher(text).find()))
                || (previousDesktop && FOLLOW_UP.matcher(text).find());
    }

    public static String prompt(String text, String previous) {
        if (previous == null || !FOLLOW_UP.matcher(text).find()) return text;
        return "上一轮桌面任务记录（仅供参考，不重复已完成动作，不沿用发送授权，先核实结果）：\n" + previous
                + "\n本轮用户请求：" + text;
    }
}

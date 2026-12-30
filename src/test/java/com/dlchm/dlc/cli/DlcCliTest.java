package com.dlchm.dlc.cli;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class DlcCliTest {
    @Test void suggestsDesktopForChatActionsButNotEngineeringQuestions() {
        String first = "看一下我的好友小明发的什么消息";
        String next = "你要点开对话呀 看下他说的消息具体是什么 然后给他发送一条收到";
        assertTrue(DesktopRequest.suggests(first, false));
        assertTrue(DesktopRequest.suggests("现在飞书打开了看一下我的好友 小明的最新消息是什么内容 给小明回复一句 收到", false));
        assertTrue(DesktopRequest.suggests("请在飞书桌面应用中点击打开名字完全匹配的小明的单聊，若无法读到正文就停", false));
        assertFalse(DesktopRequest.suggests("为什么飞书无法点击，如何操作", false));
        assertTrue(DesktopRequest.suggests("继续", true));
        assertFalse(DesktopRequest.suggests("继续", false));
        assertTrue(DesktopRequest.prompt("继续", first).contains("小明"));
        assertTrue(DesktopRequest.suggests("打开飞书查看消息，不要发", false));
        assertTrue(DesktopRequest.suggests(next, true));
        assertTrue(DesktopRequest.prompt(next, first).contains("小明"));
        assertTrue(DesktopRequest.suggests("点击小明查看小明发给我的消息 并且给小明回复 收到", false));
        assertFalse(DesktopRequest.suggests("如何实现飞书点击功能", false));
        assertFalse(DesktopRequest.suggests("不要发送微信", true));
        assertFalse(DesktopRequest.suggests("打开配置文件", false));
        assertEquals("打开微信", DesktopRequest.prompt("打开微信", first));
    }


    /**
     * The regression: the console printed only the first 500 characters of a failure,
     * and a Playwright call log carries its verdict on the last line. The intercepting
     * captcha iframe was cut away, so the operator read "Timeout 7000ms exceeded" with
     * no cause and no way to tell an obstruction from a slow page.
     */
    @Test void consoleLineKeepsTheVerdictAtTheEndOfALongFailure() {
        String verdict = "<iframe class=popwscps_d_iframe src=https://i.eastmoney.com/websitecaptcha/slidervalid>"
                + "</iframe> intercepts pointer events";
        String detail = "Locator.click: Timeout 7000ms exceeded.\nCall log:\n"
                + "- waiting for locator(\"[data-dlc-ref=\\\"e5\\\"]\")\n".repeat(30) + verdict;

        String shown = DlcCli.clipDetail(detail, 500);

        assertTrue(shown.length() <= 500, "the console line must stay bounded");
        assertTrue(shown.contains(verdict), "the diagnosis is the reason the line is printed at all");
        assertTrue(shown.contains("Timeout 7000ms"), "the symptom is kept too");
        assertTrue(shown.contains("[中间省略]"), "a cut must not look like the whole message");
    }

    @Test void shortDetailIsPrintedUntouched() {
        assertEquals("已完成 一切正常", DlcCli.clipDetail("已完成 一切正常", 500));
        assertNull(DlcCli.clipDetail(null, 500));
    }
}
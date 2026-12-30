package com.dlchm.dlc.computer;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class RemoteAppScopeTest {
    private static AppGrants.App app(String path) {
        return new AppGrants.App("mock", "https://example.test  " + path);
    }
    @Test void verifiedNamedAppsOnly() {
        var lark = app("/Applications/Lark.app/Contents/MacOS/Feishu");
        assertTrue(RemoteAppScope.includes("看下飞书中小明给我发的最新消息是什么", lark));
        assertTrue(RemoteAppScope.includes("打开计算器", app("/System/Applications/Calculator.app/Contents/MacOS/Calculator")));
        assertFalse(RemoteAppScope.includes("查看飞书", null));
        assertFalse(RemoteAppScope.includes("查看微信", lark));
        assertFalse(RemoteAppScope.includes("打开企业微信", app("/Applications/WeChat.app/Contents/MacOS/WeChat")));
        assertFalse(RemoteAppScope.includes("打开 Terminal", app("/System/Applications/Utilities/Terminal.app/Contents/MacOS/Terminal")));
        assertFalse(RemoteAppScope.includes("打开飞书", app("/tmp/Lark.app/Contents/MacOS/Feishu")));
    }
}

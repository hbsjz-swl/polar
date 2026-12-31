package com.dlchm.dlc.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

class ConversationIntentTest {
    @Test
    void terminalRetryReceivesAppTurnAfterOlderWebTask() throws Exception {
        String request = "给我打开它";
        var context = ConversationIntent.context(List.of(
                new UserMessage("用浏览器查黄金价格"),
                new AssistantMessage("百度还没返回结果。"),
                new UserMessage("电脑上有微信应用吗"),
                new AssistantMessage("有，安装在 /Applications/WeChat.app。"),
                new UserMessage(request),
                new AssistantMessage("未能确认微信窗口已打开。")));
        var decision = ConversationIntent.resolveTerminal((instructions, serialized) -> {
            try {
                var payload = new ObjectMapper().readTree(serialized);
                var history = payload.path("history");
                assertEquals("用浏览器查黄金价格", history.path(0).path("text").asText());
                assertEquals(request, history.path(4).path("text").asText());
                assertEquals("未能确认微信窗口已打开。", history.path(5).path("text").asText());
                assertEquals("再试一次", payload.path("latest").path("text").asText());
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new AssertionError(e);
            }
            return "{\"route\":\"desktop\",\"goal\":\"重试打开本机微信，并确认窗口已显示\"}";
        }, context, "再试一次");
        assertEquals(ConversationIntent.Route.DESKTOP, decision.route());
        assertEquals("重试打开本机微信，并确认窗口已显示", decision.goal());
    }

    @Test
    void terminalRouteRequiresAGroundedGoalOrClarification() throws Exception {
        var history = ConversationIntent.context(List.of());
        assertThrows(IllegalArgumentException.class, () -> ConversationIntent.resolveTerminal(
                (instructions, input) -> "{\"route\":\"chat\"}", history, "再试一次"));
        var decision = ConversationIntent.resolveTerminal(
                (instructions, input) -> "{\"route\":\"clarify\",\"question\":\"你想重试哪项操作？\"}",
                history, "再试一次");
        assertEquals(ConversationIntent.Route.CLARIFY, decision.route());
        assertNull(decision.goal());
    }
}

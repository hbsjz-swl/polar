package com.dlchm.dlc.agent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dlchm.dlc.config.DlcProperties;
import com.dlchm.dlc.sandbox.SandboxPathResolver;
import com.dlchm.dlc.session.MarkdownSessionStore;
import com.dlchm.dlc.session.Session;
import com.dlchm.dlc.tools.DlcMemoryTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;

import reactor.core.publisher.FluxSink;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

class ChatCompletionsTest {
    @Test
    void normalizeOnce() {
        for (String suffix :
                List.of(
                        "",
                        "/",
                        "/v1",
                        "/v1/responses/",
                        "/v1/chat/completions",
                        "/chat/completions/"))
            assertEquals(
                    "https://apihub.agnes-ai.com/v1",
                    CodingAgent.chatBaseUrl("https://apihub.agnes-ai.com" + suffix));
        assertEquals(
                "https://example.org/proxy/v1",
                CodingAgent.chatBaseUrl("https://example.org/proxy/v1/responses"));
        assertThrows(IllegalArgumentException.class, () -> CodingAgent.chatBaseUrl("file:///tmp"));
    }

    private static String chunk(String delta, String finish) {
        return "data:"
                   + " {\"id\":\"chatcmpl-test\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,"
                   + "\"model\":\"agnes-3.0-flash\",\"choices\":[{\"index\":0,\"delta\":"
                + delta
                + ",\"finish_reason\":"
                + finish
                + "}]}\n\n";
    }

    @Test
    @SuppressWarnings("unchecked")
    void actualSdkStreamsToolAndReplaysItsId(@TempDir Path workspace) throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var endpoints = new CopyOnWriteArrayList<String>();
        var json = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    try (exchange) {
                        endpoints.add(
                                exchange.getRequestMethod()
                                        + " "
                                        + exchange.getRequestURI().getPath());
                        requests.add(json.readTree(exchange.getRequestBody()));
                        String reply =
                                requests.size() == 1
                                        ? chunk(
                                                        """
                                                        {"role":"assistant","tool_calls":[{"index":0,"id":"call_42","type":"function","function":{"name":"read_file","arguments":"{"}}]}
                                                        """
                                                                .strip(),
                                                        "null")
                                                + chunk(
                                                        """
                                                        {"tool_calls":[{"index":0,"function":{"arguments":"}"}}]}
                                                        """
                                                                .strip(),
                                                        "\"tool_calls\"")
                                        : chunk(
                                                        "{\"role\":\"assistant\",\"content\":\"完成\"}",
                                                        "null")
                                                + chunk(
                                                        "{\"content\":\"[GOAL_DONE]\"}",
                                                        "\"stop\"");
                        byte[] data = (reply + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, data.length);
                        exchange.getResponseBody().write(data);
                    }
                });
        server.start();
        try {
            var model =
                    CodingAgent.chatModel(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses",
                            "test",
                            "agnes-3.0-flash",
                            812);
            var tool = mock(ToolCallback.class);
            when(tool.getToolDefinition())
                    .thenReturn(
                            ToolDefinition.builder()
                                    .name("read_file")
                                    .description("read")
                                    .inputSchema("{\"type\":\"object\"}")
                                    .build());
            when(tool.call(eq("{}"), any())).thenReturn("test-content");
            var props = new DlcProperties();
            props.setContextCompressionEnabled(false);
            var loop =
                    new AgentLoop(
                            () -> new ToolCallback[] {tool},
                            new SandboxPathResolver(workspace.toString(), List.of()),
                            mock(DlcMemoryTools.class),
                            props,
                            "test",
                            new AgnesRequestRateLimiter(),
                            new ApprovalManager(),
                            mock(MarkdownSessionStore.class),
                            mock(SessionService.class));
            var session = new Session("test", "local");
            loop.run(session, "读取", mock(FluxSink.class), model, null);
            verify(tool, times(1)).call(eq("{}"), any());
            assertEquals(2, requests.size());
            var first = requests.get(0);
            assertTrue(first.path("stream").asBoolean());
            assertTrue(first.has("messages"));
            assertFalse(first.has("input"));
            assertFalse(first.has("max_output_tokens"));
            assertEquals(812, first.path("max_completion_tokens").asInt());
            assertEquals("read_file", first.at("/tools/0/function/name").asText());
            var messages = requests.get(1).path("messages");
            var assistant = messages.get(messages.size() - 2);
            assertEquals("call_42", assistant.at("/tool_calls/0/id").asText());
            var result = messages.get(messages.size() - 1);
            assertEquals("tool", result.path("role").asText());
            assertEquals("call_42", result.path("tool_call_id").asText());
            assertTrue(result.toString().contains("test-content"));
            var picture =
                    UserMessage.builder()
                            .text("view")
                            .media(
                                    new Media(
                                            MimeTypeUtils.IMAGE_JPEG,
                                            new ByteArrayResource(new byte[] {1, 2, 3})))
                            .build();
            new StreamingCallChatModel(model).call(new Prompt(List.of(picture)));
            assertTrue(requests.get(2).toString().contains("image_url"));
            assertFalse(ChatImages.hasImagePart(ChatImages.forRequest(List.of(picture), true)));
            assertFalse(picture.getMedia().isEmpty());
            assertEquals(java.util.Collections.nCopies(3, "POST /v1/chat/completions"), endpoints);
        } finally {
            server.stop(0);
        }
    }
}

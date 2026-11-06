package com.dlchm.dlc.agent;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.openai.responses.OpenAiResponsesMetadata;

/**
 * Provider-specific repair for replaying history and attachments over the Responses API.
 *
 * <p>Two independent incompatibilities are handled here, both at the request level:
 *
 * <ul>
 * <li><b>Id-less function_call items.</b> Responses replays an assistant turn as typed
 * input items. Spring AI's {@code ResponsesItemMapper.functionCallItem()} writes the
 * {@code id} of a {@code function_call} item only when the {@link ToolCallPart} carries
 * an {@code itemId} attribute. Sessions written before the Responses migration have
 * tool calls with empty attributes, so their replayed items have no {@code id}.
 * Some OpenAI-compatible gateways (notably agnes) model that field as required and
 * reject the whole request with {@code data did not match any variant of untagged
 * enum ResponseInput}, while the official OpenAI API treats {@code id} as optional
 * and replays by value when {@code store=false}.</li>
 * <li><b>Non-text content parts.</b> A screenshot is injected as a {@link UserMessage}
 * with text plus media, which Spring AI maps to a content list containing
 * {@code input_text} and {@code input_image}. Gateways that translate Responses input
 * into a ChatCompletion request only model text-like parts; an {@code input_image}
 * becomes {@code {'type':'unknown'}} and their validator rejects the message with
 * {@code validation errors for ChatCompletionRequest}. No image part spelling is
 * accepted by those gateways, so the only safe repair is to drop the attachment and
 * tell the model to use text tools instead.</li>
 * </ul>
 *
 * <p>This is a <em>request-level</em> compatibility layer, not a data migration: it
 * produces a throwaway list of messages for one {@code Prompt}. The live transcript
 * and the persisted {@code .md} session are never modified, which keeps the
 * official-gateway path byte-identical and avoids writing invented provider IDs or
 * dropped attachments into user data. See {@code dlc.responses.replay-tool-call-id}.</p>
 */
final class ResponsesReplayCompat {

    /** Gateways known to require an {@code id} on replayed function_call items. */
    private static final Set<String> GATEWAYS_REQUIRING_ITEM_IDS = Set.of("apihub.agnes-ai.com");

    /** Gateways known to reject any non-text Responses content part. */
    private static final Set<String> GATEWAYS_WITHOUT_INPUT_IMAGE = Set.of("apihub.agnes-ai.com");

    private static final String IMAGE_OMITTED_NOTE = "\n[系统：当前模型网关不支持图片输入，附件已省略；"
            + "请改用 get_text、accessibility snapshot 等文本类工具获取页面信息。]";

    private static final String FC_PREFIX = "fc_";
    private static final String COMPLETED = "completed";
    private static final String ITEM_ID = OpenAiResponsesMetadata.ITEM_ID_ATTRIBUTE;
    private static final String ITEM_STATUS = OpenAiResponsesMetadata.ITEM_STATUS_ATTRIBUTE;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /** How the synthetic item id repair is applied. */
    enum Mode {
        /** Repair immediately for known gateways; otherwise only after an input-replay 400. */
        AUTO,
        /** Always repair, for gateways known to require ids (skips the failed request). */
        ALWAYS,
        /** Never repair; keep Spring AI's native replay and the existing text-replay fallback. */
        NEVER;

        static Mode parse(String raw) {
            if (raw == null) return AUTO;
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "always" -> ALWAYS;
                case "never" -> NEVER;
                default -> AUTO;
            };
        }
    }

    /** True when the configured endpoint is known to reject id-less function_call items. */
    static boolean prefersSyntheticIds(String baseUrl) {
        return matchesHost(baseUrl, GATEWAYS_REQUIRING_ITEM_IDS);
    }

    /** True when the configured endpoint is known to reject non-text content parts. */
    static boolean prefersNoImageInput(String baseUrl) {
        return matchesHost(baseUrl, GATEWAYS_WITHOUT_INPUT_IMAGE);
    }

    private static boolean matchesHost(String baseUrl, Set<String> knownHosts) {
        if (baseUrl == null || baseUrl.isBlank()) return false;
        String host;
        try {
            host = URI.create(baseUrl.trim()).getHost();
        }
        catch (IllegalArgumentException ex) {
            return false;
        }
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        for (String known : knownHosts) {
            if (host.equals(known) || host.endsWith("." + known)) return true;
        }
        return false;
    }

    /** Whether any tool call in the transcript lacks the item id this provider needs. */
    static boolean needsRepair(List<Message> messages) {
        for (Message message : messages) {
            if (!(message instanceof AssistantMessage assistant)) continue;
            boolean hasToolCallPart = false;
            for (MessagePart part : assistant.getParts()) {
                if (!(part instanceof ToolCallPart tool)) continue;
                hasToolCallPart = true;
                if (missingItemId(tool)) return true;
            }
            // Older sessions may have been rebuilt with toolCalls() instead of
            // explicit parts; getParts() then has no ToolCallPart to inspect.
            if (!hasToolCallPart && !assistant.getToolCalls().isEmpty()) return true;
        }
        return false;
    }

    /** Whether the transcript currently carries a user message with media attached. */
    static boolean hasImagePart(List<Message> messages) {
        for (Message message : messages) {
            if (message instanceof UserMessage user && !user.getMedia().isEmpty()) return true;
        }
        return false;
    }

    /**
     * Returns a message list safe for this request. When neither repair is requested
     * the original list is returned by reference, so an official OpenAI request is
     * byte-identical. Otherwise only the offending messages are rebuilt; the returned
     * list must never be persisted.
     *
     * <p>Apply this to the final request list, including a flattened text replay:
     * {@code textReplay()} deliberately keeps the newest screenshot, which would
     * otherwise re-trigger the same 400 on the fallback request.</p>
     */
    static List<Message> repair(List<Message> messages, boolean repairIds, boolean stripImages) {
        if (!repairIds && !stripImages) return messages;
        List<Message> out = new ArrayList<>(messages.size());
        boolean changed = false;
        for (Message message : messages) {
            if (stripImages && message instanceof UserMessage user && !user.getMedia().isEmpty()) {
                out.add(textOnly(user));
                changed = true;
                continue;
            }
            if (!repairIds || !(message instanceof AssistantMessage assistant)) {
                out.add(message);
                continue;
            }
            List<MessagePart> parts = new ArrayList<>(assistant.getParts());
            boolean touched = false;
            for (int i = 0; i < parts.size(); i++) {
                if (parts.get(i) instanceof ToolCallPart tool && missingItemId(tool)) {
                    parts.set(i, withSyntheticId(tool));
                    touched = true;
                }
            }
            boolean anyToolCallPart = parts.stream().anyMatch(ToolCallPart.class::isInstance);
            if (!anyToolCallPart && !assistant.getToolCalls().isEmpty()) {
                for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                    parts.add(withSyntheticId(ToolCallPart.of(call)));
                }
                touched = true;
            }
            if (!touched) {
                out.add(message);
                continue;
            }
            // Rebuilding keeps every other part verbatim: reasoning items carry the
            // encrypted payload and must survive into the next stateless request.
            AssistantMessage.Builder<?> builder = AssistantMessage.builder().parts(parts);
            Map<String, Object> metadata = assistant.getMetadata();
            if (metadata != null && !metadata.isEmpty()) builder.properties(metadata);
            out.add(builder.build());
            changed = true;
        }
        return changed ? out : messages;
    }

    /**
     * Recognises the specific 400 that means "typed history rejected", so AUTO can
     * retry with ids instead of falling all the way back to flattened text replay.
     */
    static boolean isInputReplayRejection(Throwable error) {
        int depth = 0;
        for (Throwable current = error; current != null && depth++ < 12; current = current.getCause()) {
            String message = current.getMessage();
            if (message == null) continue;
            String lower = message.toLowerCase(Locale.ROOT);
            if (lower.contains("untagged enum responseinput")) return true;
            if (lower.contains("responseinput") && lower.contains("json_parse_error")) return true;
            if (current.getCause() == current) break;
        }
        return false;
    }

    /**
     * Recognises the 400 produced by gateways that translate Responses input into a
     * ChatCompletion request: an {@code input_image} (or any part they cannot model)
     * becomes {@code {'type':'unknown'}} and their validator rejects the message.
     * Only this shape should trigger a retry without attachments.
     */
    static boolean isImagePartRejection(Throwable error) {
        int depth = 0;
        for (Throwable current = error; current != null && depth++ < 12; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("validation errors for chatcompletionrequest")
                        || (lower.contains("chatcompletionmessagecontent") && lower.contains("unknown"))) {
                    return true;
                }
            }
            if (current.getCause() == current) break;
        }
        return false;
    }

    /** Keep the instruction, but make it explicit that the screenshot is not attached. */
    private static UserMessage textOnly(UserMessage user) {
        String text = user.getText() == null ? "" : user.getText();
        return new UserMessage(text.isBlank()
                ? IMAGE_OMITTED_NOTE.trim()
                : text + IMAGE_OMITTED_NOTE);
    }

    private static boolean missingItemId(ToolCallPart tool) {
        Map<String, String> attributes = tool.attributes();
        String itemId = attributes == null ? null : attributes.get(ITEM_ID);
        return itemId == null || itemId.isBlank();
    }

    private static ToolCallPart withSyntheticId(ToolCallPart tool) {
        Map<String, String> attributes = tool.attributes() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(tool.attributes());
        attributes.putIfAbsent(ITEM_ID, syntheticItemId(tool.toolCall().id()));
        attributes.putIfAbsent(ITEM_STATUS, COMPLETED);
        return tool.withAttributes(attributes);
    }

    /**
     * Deterministic, collision-resistant per call_id. Gateways validate the {@code fc_}
     * prefix: reusing {@code call_...} verbatim is rejected. This id is invented for
     * this request only; it is never a reference to a stored item ({@code store=false}).
     */
    static String syntheticItemId(String callId) {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("MD5")
                    .digest((callId == null ? "" : callId).getBytes(StandardCharsets.UTF_8));
        }
        catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("MD5 unavailable", ex);
        }
        StringBuilder id = new StringBuilder(FC_PREFIX);
        for (int i = 0; i < 4; i++) {
            int value = digest[i] & 0xff;
            id.append(HEX[value >>> 4]).append(HEX[value & 0x0f]);
        }
        return id.toString();
    }

    private ResponsesReplayCompat() {
    }
}

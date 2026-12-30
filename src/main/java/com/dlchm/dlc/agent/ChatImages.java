package com.dlchm.dlc.agent;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Locale;

/**
 * Adapt a request only after the gateway rejects image_url parts. Preserve tool IDs and history.
 */
final class ChatImages {
    private ChatImages() {}

    static boolean hasImagePart(List<Message> messages) {
        return messages.stream()
                .anyMatch(m -> m instanceof UserMessage u && !u.getMedia().isEmpty());
    }

    static List<Message> forRequest(List<Message> messages, boolean strip) {
        if (!strip) return messages;
        return messages.stream()
                .map(
                        m -> {
                            if (!(m instanceof UserMessage u) || u.getMedia().isEmpty()) return m;
                            return (Message)
                                    new UserMessage(
                                            (u.getText() == null ? "" : u.getText())
                                                    + "\n[图片已省略，请使用返回的界面元素或文字，禁止猜测坐标。]");
                        })
                .toList();
    }

    static boolean isImagePartRejection(Throwable error) {
        for (int i = 0; error != null && i < 12; i++, error = error.getCause()) {
            String text = String.valueOf(error.getMessage()).toLowerCase(Locale.ROOT);
            if (text.contains("image_url")
                    || text.contains("image input")
                    || text.contains("image content")
                    || text.contains("does not support image")
                    || text.contains("multimodal")
                    || (text.contains("chatcompletion")
                            && text.contains("unknown")
                            && text.contains("content"))) return true;
        }
        return false;
    }
}

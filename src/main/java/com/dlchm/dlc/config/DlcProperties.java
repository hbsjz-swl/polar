package com.dlchm.dlc.config;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * DLC 配置。
 */
@ConfigurationProperties(prefix = "dlc")
public class DlcProperties {

    /** 工作区根目录（默认当前目录） */
    private String workspace = ".";

    /** 权限模式：READ_ONLY / STANDARD / AUTONOMOUS */
    private String permissionMode = "STANDARD";

    /** 禁止访问的路径（相对于工作区） */
    private List<String> blockedPaths = new ArrayList<>(List.of(".env"));

    /** Bash 命令超时（秒） */
    private int bashTimeoutSeconds = 30;

    /** 工具输出最大字符数 */
    private int maxToolOutputChars = 30000;

    /** 上下文窗口 token 数上限（应匹配实际模型的上下文长度） */
    private int contextWindowTokens = 131072;

    /** 是否启用上下文自动压缩 */
    private boolean contextCompressionEnabled = true;

    /** 是否启用视觉能力（截图自动注入多模态消息） */
    private boolean visionEnabled = true;

    /** 单次 API 调用最大 completion tokens（0 表示不设置，使用 API 默认值） */
    private int maxCompletionTokens = 8192;

    /**
     * 单回合最大墙钟时长（秒）。0 = 不限制。
     * 到达后于下一次迭代边界协作式停止（见 TurnGuard），不会打断正在执行的工具。
     */
    private int turnMaxDurationSeconds = 0;

    /** 单回合工具调用次数上限。0 = 不限制。 */
    private int turnMaxToolCalls = 0;

    /** Subagent 配置 */
    private SubagentConfig subagent = new SubagentConfig();

    /** Responses API 历史回放兼容性配置 */
    private ResponsesConfig responses = new ResponsesConfig();

    public SubagentConfig getSubagent() { return subagent; }
    public void setSubagent(SubagentConfig subagent) { this.subagent = subagent; }
    public ResponsesConfig getResponses() { return responses; }
    public void setResponses(ResponsesConfig responses) { this.responses = responses; }

    /**
     * Responses API 历史回放兼容性。
     *
     * <p>旧会话里存在没有 itemId 的 tool_call part，重放成 function_call 输入项时
     * 部分兼容网关会拒绝；官方 OpenAI 在 store=false 下按值重放，id 是可选的，
     * 伪造 id 反而可能触发 "Item with id ... not found"。因此默认 auto：
     * 只对已知需要 id 的网关预先补齐，其它网关遇到该特定 400 才补，
     * 且只在本次请求的内存副本上做，绝不写入会话文件。</p>
     */
    public static class ResponsesConfig {
        /** auto = 已知网关预补 / 其它网关遇 400 再补；always = 每轮都补；never = 关闭 */
        private String replayToolCallId = "auto";

        public String getReplayToolCallId() { return replayToolCallId; }
        public void setReplayToolCallId(String replayToolCallId) { this.replayToolCallId = replayToolCallId; }
    }

    /**
     * 记忆整理（agent-utils AutoDream）配置。
     *
     * <p>Dreamer 定期回看整个记忆库，去重、合并、清理过时条目。触发条件是
     * 「距上次整理超过 after-hours 小时」且「期间完成了 after-sessions 个回合」，两者同时满足才触发，
     * 因此不会在每次对话后都跑。auto-apply 直接改记忆库（agent-utils 默认）；propose 只在
     * 记忆目录的 .dream-proposals/ 下生成一份整理稿，不动现有记忆。</p>
     */
    public static class DreamConfig {
        private boolean enabled = true;
        /** auto-apply = 直接应用整理结果；propose = 只生成整理稿 */
        private String mode = "auto-apply";
        private int afterHours = 24;
        private int afterSessions = 10;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        public int getAfterHours() { return afterHours; }
        public void setAfterHours(int afterHours) { this.afterHours = afterHours; }
        public int getAfterSessions() { return afterSessions; }
        public void setAfterSessions(int afterSessions) { this.afterSessions = afterSessions; }
    }

    /**
     * Subagent（子代理委派）配置。
     *
     * <p>子代理跑在独立会话里，共享父代理的工具集但不共享历史。默认开启，
     * 因为它是把「大任务拆成互不依赖的并行块」的唯一手段。</p>
     */
    public static class SubagentConfig {
        /** 是否启用模型子代理工具 */
        private boolean enabled = true;
        /** 最大嵌套深度：1 = 只允许父代理派子代理，子代理不能再派 */
        private int maxDepth = 1;
        /** 同时运行的子代理上限 */
        private int maxConcurrent = 4;
        /** 子代理默认超时（秒），实际取 min(入参, maxTimeoutSeconds) */
        private int timeoutSeconds = 300;
        /** 硬上限（秒），防止入参传入超大值把线程池占死 */
        private int maxTimeoutSeconds = 600;
        /** 单次委派 prompt 的最大字符数 */
        private int maxPromptChars = 32000;
        /**
         * 子代理可用的工具名前缀黑名单。
         * browser_* 会与父代理争抢同一个 CDP 标签页；子代理工具会让嵌套深度失控。
         */
        private List<String> deniedToolPrefixes = new ArrayList<>(
                List.of("browser_", "delegate_task", "Task"));

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getMaxDepth() { return maxDepth; }
        public void setMaxDepth(int maxDepth) { this.maxDepth = maxDepth; }
        public int getMaxConcurrent() { return maxConcurrent; }
        public void setMaxConcurrent(int maxConcurrent) { this.maxConcurrent = maxConcurrent; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
        public int getMaxTimeoutSeconds() { return maxTimeoutSeconds; }
        public void setMaxTimeoutSeconds(int maxTimeoutSeconds) { this.maxTimeoutSeconds = maxTimeoutSeconds; }
        public int getMaxPromptChars() { return maxPromptChars; }
        public void setMaxPromptChars(int maxPromptChars) { this.maxPromptChars = maxPromptChars; }
        public List<String> getDeniedToolPrefixes() { return deniedToolPrefixes; }
        public void setDeniedToolPrefixes(List<String> deniedToolPrefixes) { this.deniedToolPrefixes = deniedToolPrefixes; }
    }

    /** Channels 配置 */
    private ChannelsConfig channels = new ChannelsConfig();
    private DreamConfig dream = new DreamConfig();

    public DreamConfig getDream() { return dream; }
    public void setDream(DreamConfig dream) { this.dream = dream; }

    public String getWorkspace() { return workspace; }
    public void setWorkspace(String workspace) { this.workspace = workspace; }
    public String getPermissionMode() { return permissionMode; }
    public void setPermissionMode(String permissionMode) { this.permissionMode = permissionMode; }
    public List<String> getBlockedPaths() { return blockedPaths; }
    public void setBlockedPaths(List<String> blockedPaths) { this.blockedPaths = blockedPaths; }
    public int getBashTimeoutSeconds() { return bashTimeoutSeconds; }
    public void setBashTimeoutSeconds(int bashTimeoutSeconds) { this.bashTimeoutSeconds = bashTimeoutSeconds; }
    public int getMaxToolOutputChars() { return maxToolOutputChars; }
    public void setMaxToolOutputChars(int maxToolOutputChars) { this.maxToolOutputChars = maxToolOutputChars; }
    public int getContextWindowTokens() { return contextWindowTokens; }
    public void setContextWindowTokens(int contextWindowTokens) { this.contextWindowTokens = contextWindowTokens; }
    public boolean isContextCompressionEnabled() { return contextCompressionEnabled; }
    public void setContextCompressionEnabled(boolean contextCompressionEnabled) { this.contextCompressionEnabled = contextCompressionEnabled; }
    public boolean isVisionEnabled() { return visionEnabled; }
    public void setVisionEnabled(boolean visionEnabled) { this.visionEnabled = visionEnabled; }
    public int getMaxCompletionTokens() { return maxCompletionTokens; }
    public void setMaxCompletionTokens(int maxCompletionTokens) { this.maxCompletionTokens = maxCompletionTokens; }
    public int getTurnMaxDurationSeconds() { return turnMaxDurationSeconds; }
    public void setTurnMaxDurationSeconds(int seconds) { this.turnMaxDurationSeconds = seconds; }
    public int getTurnMaxToolCalls() { return turnMaxToolCalls; }
    public void setTurnMaxToolCalls(int calls) { this.turnMaxToolCalls = calls; }
    public ChannelsConfig getChannels() { return channels; }
    public void setChannels(ChannelsConfig channels) { this.channels = channels; }

    // ==================== Nested Config Classes ====================

    public static class ChannelsConfig {
        private WeComConfig wecom = new WeComConfig();

        public WeComConfig getWecom() { return wecom; }
        public void setWecom(WeComConfig wecom) { this.wecom = wecom; }
    }

    /**
     * 企微配置：enabled=true 且配置了 corp-id + secret 时自动连接。
     */
    public static class WeComConfig {
        private boolean enabled = true;
        private String corpId = "";
        private String secret = "";

        public boolean isConfigured() {
            return enabled
                    && corpId != null && !corpId.isBlank()
                    && secret != null && !secret.isBlank();
        }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getCorpId() { return corpId; }
        public void setCorpId(String corpId) { this.corpId = corpId; }
        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
    }
}

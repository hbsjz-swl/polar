package com.dlchm.dlc.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.agent.tools.AutoMemoryTools;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Long-term memory: one file per memory, an index per scope, edited like code.
 *
 * <h2>What replaces what</h2>
 * <p>The previous {@code MemoryTool} appended dated bullets to a single
 * {@code memory.md} and loaded its first 12,000 characters into every system
 * message. Three things followed from that: once the file grew past the cap the
 * newest entries — the ones most likely to matter — were the ones cut off, since
 * the file was read from the top; a changed fact left two contradicting bullets,
 * because the only write was an append with a substring "already exists" check;
 * and deleting meant removing every line containing a substring, so "Java" took
 * unrelated lines with it.</p>
 *
 * <p>This is the agent-utils {@link AutoMemoryTools} model: each memory is a file
 * under a scope's root, {@code MEMORY.md} is its index, and the model keeps them with
 * create / str-replace / insert / delete / rename. An update is an edit to the one
 * file that holds the fact, a delete names a file, and only the index — not every
 * memory — goes into the system message. The memory bodies are read on demand.</p>
 *
 * <h2>Two scopes, one tool set</h2>
 * <p>{@code AutoMemoryTools} serves one root directory. DLC has two — the user's
 * global memories under {@code ~/.dlc} and the workspace's own under
 * {@code <workspace>/.dlc}, so project memories can travel with the project — and
 * registering the tools twice would give the model two tools of the same name. Each
 * tool here therefore takes a {@code scope} and forwards to the matching instance.</p>
 *
 * <p>There is deliberately no tool that clears everything: "forget that" from the
 * user must not be able to empty the global memory in one call. Bulk clearing is a
 * person's command ({@code /forget}), never the model's tool.</p>
 */
public class DlcMemoryTools {
    private static final Logger log = LoggerFactory.getLogger(DlcMemoryTools.class);
    private static final String PROMPT_RESOURCE = "prompt/AUTO_MEMORY_TOOLS_SYSTEM_PROMPT.md";
    /** The prompt's variable is misspelled upstream; the placeholder has to match it. */
    private static final String PROMPT_ROOT_VARIABLE = "MEMORIES_ROOT_DIERCTORY";
    private static final int MAX_INDEX_CHARS = 4_000;
    private static final Pattern LEGACY_ENTRY = Pattern.compile("^- \\[\\d{4}-\\d{2}-\\d{2}] (.+)$");
    private static final int MAX_DESCRIPTION_CHARS = 80;

    private final AutoMemoryTools global;
    private final AutoMemoryTools project;
    private final Path globalRoot;
    private final Path projectRoot;
    /** The memory guide is the same every turn; only the two indexes change. */
    private final String guide;

    public DlcMemoryTools(Path workspaceRoot) {
        Path globalDir = Path.of(System.getProperty("user.home"), ".dlc", "memories");
        Path projectDir = workspaceRoot.resolve(".dlc").resolve("memories");
        this.global = AutoMemoryTools.builder().memoriesDir(globalDir).build();
        this.projectRoot = writableProjectRoot(projectDir, globalDir, workspaceRoot);
        this.project = AutoMemoryTools.builder().memoriesDir(projectRoot).build();
        this.globalRoot = globalDir;
        migrateLegacy(globalDir, Path.of(System.getProperty("user.home"), ".dlc", "memory.md"));
        migrateLegacy(projectRoot, workspaceRoot.resolve(".dlc").resolve("memory.md"));
        this.guide = renderGuide();
    }

    // ==================== LLM tools ====================

    @Tool(name = "memory_view", description = """
            Read a memory file or list a memory directory. Start with 'MEMORY.md': it is the index of all \
            memories of the scope. Then read the files relevant to the current task.
            """)
    public String memoryView(
            @ToolParam(description = "Memory scope: 'project' (this workspace only, the default) or "
                    + "'global' (the user, across all projects).") String scope,
            @ToolParam(description = "Path to the file or directory, relative to the scope's memory root. "
                    + "Use empty string or '/' for the root, 'MEMORY.md' for the index.") String path,
            @ToolParam(description = "Optional line range as 'start,end' when viewing a file. "
                    + "Ignored for directories.", required = false) String viewRange) {
        return locked(scope, t -> t.memoryView(path, viewRange));
    }

    @Tool(name = "memory_create", description = """
            Create a new memory file with YAML frontmatter (name, description, type) followed by the body. \
            This is step 1 of saving a memory: step 2 is adding its line to MEMORY.md with memory_insert. \
            Check MEMORY.md first and update an existing memory with memory_str_replace instead of \
            creating a near-duplicate.
            """)
    public String memoryCreate(
            @ToolParam(description = "Memory scope: 'project' (default) or 'global'.") String scope,
            @ToolParam(description = "Path for the new file, relative to the scope's memory root, "
                    + "named by topic (e.g. 'feedback_testing.md').") String path,
            @ToolParam(description = "Full file content: the YAML frontmatter block, then the memory body.")
            String fileText) {
        String create = locked(scope, t -> t.memoryCreate(path, fileText));
        return create + "\nStep 2: add an index line to MEMORY.md with memory_insert.";
    }

    @Tool(name = "memory_str_replace", description = """
            Replace one exact occurrence of text in a memory file. This is how a memory is updated or \
            corrected: the old text must appear exactly once in the file. Also used to edit MEMORY.md \
            (fix a hook, or remove the line of a deleted memory).
            """)
    public String memoryStrReplace(
            @ToolParam(description = "Memory scope: 'project' (default) or 'global'.") String scope,
            @ToolParam(description = "Path to the file, relative to the scope's memory root; "
                    + "'MEMORY.md' for the index.") String path,
            @ToolParam(description = "The exact text to find. Must appear exactly once in the file.")
            String oldStr,
            @ToolParam(description = "The replacement text; empty string deletes the matched text.")
            String newStr) {
        return locked(scope, t -> t.memoryStrReplace(path, oldStr, newStr));
    }

    @Tool(name = "memory_insert", description = """
            Insert text at a line of a memory file. Its main use is appending an index line to MEMORY.md \
            after memory_create: '- [Title](filename.md) — one-line hook'. Read MEMORY.md first to learn \
            its line count.
            """)
    public String memoryInsert(
            @ToolParam(description = "Memory scope: 'project' (default) or 'global'.") String scope,
            @ToolParam(description = "Path to the file, relative to the scope's memory root; "
                    + "'MEMORY.md' for the index.") String path,
            @ToolParam(description = "Insert after this line number (1-indexed); 0 inserts before the "
                    + "first line, the total line count appends at the end.") Integer insertLine,
            @ToolParam(description = "The text to insert.") String insertText) {
        return locked(scope, t -> t.memoryInsert(path, insertLine, insertText));
    }

    @Tool(name = "memory_delete", description = """
            Delete one memory file (or a memory directory). The path names exactly what goes: nothing \
            else is touched. Remove its line from MEMORY.md afterwards with memory_str_replace. \
            There is no "delete everything": forgetting is done one memory at a time.
            """)
    public String memoryDelete(
            @ToolParam(description = "Memory scope: 'project' (default) or 'global'.") String scope,
            @ToolParam(description = "Path to the memory file or directory, relative to the scope's root.")
            String path) {
        return locked(scope, t -> t.memoryDelete(path));
    }

    @Tool(name = "memory_rename", description = """
            Rename or move a memory file. Update its link in MEMORY.md afterwards with \
            memory_str_replace.
            """)
    public String memoryRename(
            @ToolParam(description = "Memory scope: 'project' (default) or 'global'.") String scope,
            @ToolParam(description = "Current path of the memory file, relative to the scope's root.")
            String oldPath,
            @ToolParam(description = "New path, relative to the scope's root.") String newPath) {
        return locked(scope, t -> t.memoryRename(oldPath, newPath));
    }

    // ==================== System prompt ====================

    /**
     * The memory guide plus the two indexes: what goes into the system message.
     *
     * <p>Only {@code MEMORY.md} of each scope is included, bounded, so a large memory
     * costs the same as a small one here. The guide itself is the agent-utils
     * one, with its tool names mapped onto this tool set and the two roots named.</p>
     */
    public String systemPrompt() {
        StringBuilder sb = new StringBuilder(guide);
        sb.append("\n\n## DLC memory scopes\n\n")
                .append("Every memory tool takes a `scope`: `project` (default) is rooted at `")
                .append(projectRoot.normalize()).append("` and `global` at `").append(globalRoot.normalize())
                .append("`. Paths are relative to the chosen scope's root. Put what belongs to this "
                        + "workspace — how the user wants work done here — in `project`; what is true of "
                        + "the user anywhere — role, standing preferences — in `global`.\n");
        appendIndex(sb, "global", globalRoot.resolve("MEMORY.md"));
        appendIndex(sb, "project", projectRoot.resolve("MEMORY.md"));
        return sb.toString();
    }

    private void appendIndex(StringBuilder sb, String scope, Path index) {
        String text = read(index);
        sb.append("\n### ").append(scope).append(" MEMORY.md\n");
        if (text.isBlank()) {
            sb.append("(empty — no memories of this scope yet)\n");
            return;
        }
        if (text.length() > MAX_INDEX_CHARS) {
            // The index is a list of hooks: losing the tail is survivable, but the
            // model must know there is more to page through with memory_view.
            text = text.substring(0, MAX_INDEX_CHARS)
                    + "\n[索引过长，此处已截断；用 memory_view 分页读取 MEMORY.md，或整理旧条目]\n";
        }
        sb.append(text.strip()).append('\n');
    }

    private String renderGuide() {
        String rendered = PromptTemplate.builder()
                .resource(new org.springframework.core.io.ClassPathResource(PROMPT_RESOURCE))
                .variables(Map.of(PROMPT_ROOT_VARIABLE,
                        "project scope: " + projectRoot.normalize() + " | global scope: " + globalRoot.normalize()))
                .build()
                .render();
        // The guide names the agent-utils tools; this tool set has the project's naming.
        for (String name : List.of("MemoryView", "MemoryCreate", "MemoryStrReplace", "MemoryInsert",
                "MemoryDelete", "MemoryRename")) {
            rendered = rendered.replace(name, snake(name));
        }
        return rendered;
    }

    private static String snake(String name) {
        return name.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(java.util.Locale.ROOT);
    }

    // ==================== roots ====================

    /** Where this workspace's memories live: {@code <workspace>/.dlc/memories}. */
    public Path projectRoot() {
        return projectRoot;
    }

    /** Where the user's memories live: {@code ~/.dlc/memories}. */
    public Path globalRoot() {
        return globalRoot;
    }

    // ==================== /forget ====================

    /** The person's command: every memory of both scopes, index included. */
    public String clearAll() {
        List<String> cleared = new ArrayList<>();
        for (Path root : List.of(globalRoot, projectRoot)) {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        log.debug("Cannot delete {}: {}", path, e.getClass().getSimpleName());
                    }
                });
                Files.createDirectories(root);
                cleared.add(root.equals(globalRoot) ? "全局记忆" : "项目记忆");
            } catch (IOException e) {
                log.warn("Cannot clear memory directory {}: {}", root, e.getClass().getSimpleName());
            }
        }
        return cleared.isEmpty() ? "没有需要清除的记忆。" : "已清除: " + String.join("、", cleared);
    }

    // ==================== internals ====================

    /**
     * The write tools are not thread-safe and a subagent shares this instance with
     * the parent loop: the lock is per scope, so the two scopes never block each other
     * and a concurrent subagent's save cannot interleave with the parent's index edit.
     */
    private String locked(String scope, java.util.function.Function<AutoMemoryTools, String> action) {
        AutoMemoryTools tools = "global".equalsIgnoreCase(scope == null ? "" : scope.trim()) ? global : project;
        synchronized (tools) {
            return action.apply(tools);
        }
    }

    private static Path writableProjectRoot(Path wanted, Path globalDir, Path workspaceRoot) {
        try {
            Files.createDirectories(wanted);
            return wanted;
        } catch (IOException e) {
            // A read-only or non-existent workspace must not stop the agent from
            // starting; the memories just live under the home directory this time.
            Path fallback = globalDir.resolve("projects")
                    .resolve(Integer.toHexString(workspaceRoot.toAbsolutePath().normalize().hashCode()));
            log.warn("Cannot write project memory at {}; using {}", wanted, fallback);
            return fallback;
        }
    }

    /**
     * Moves the bullets of a legacy {@code memory.md} into memory files. The legacy
     * file is renamed, not deleted, and the import runs only while it still exists
     * under the old name, which makes it safe to repeat.
     */
    private static void migrateLegacy(Path root, Path legacyFile) {
        if (!Files.isRegularFile(legacyFile)) return;
        try {
            List<String> entries = new ArrayList<>();
            for (String line : Files.readAllLines(legacyFile, StandardCharsets.UTF_8)) {
                Matcher m = LEGACY_ENTRY.matcher(line.trim());
                if (m.matches() && !m.group(1).isBlank()) entries.add(m.group(1).trim());
            }
            if (!Files.exists(root)) Files.createDirectories(root);
            Path index = root.resolve("MEMORY.md");
            StringBuilder indexText = new StringBuilder(Files.exists(index) ? read(index) : "# Memory Index\n\n");
            int n = 0;
            for (String entry : entries) {
                String name = String.format(java.util.Locale.ROOT, "migrated-%03d", ++n);
                String description = entry.length() > MAX_DESCRIPTION_CHARS
                        ? entry.substring(0, MAX_DESCRIPTION_CHARS) + "…" : entry;
                Path file = root.resolve(name + ".md");
                if (Files.exists(file)) continue;
                Files.writeString(file, "---\nname: " + name + "\ndescription: " + description
                        + "\ntype: reference\n---\n" + entry + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE_NEW);
                indexText.append("- [").append(name).append("](").append(name).append(".md) — ")
                        .append(description).append('\n');
            }
            Files.writeString(index, indexText.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            Files.move(legacyFile, legacyFile.resolveSibling(legacyFile.getFileName() + ".migrated"),
                    StandardCopyOption.REPLACE_EXISTING);
            log.info("Moved {} legacy memory entries from {} into {}", entries.size(), legacyFile, root);
        } catch (IOException e) {
            log.warn("Cannot migrate legacy memory file {}: {}", legacyFile, e.getClass().getSimpleName());
        }
    }

    private static String read(Path file) {
        if (!Files.isRegularFile(file)) return "";
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }
}

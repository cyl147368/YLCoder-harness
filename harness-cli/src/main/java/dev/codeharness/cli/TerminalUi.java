package dev.codeharness.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeharness.core.agent.AgentResult;
import dev.codeharness.core.model.ToolCall;
import dev.codeharness.core.model.TokenUsage;
import dev.codeharness.cli.approval.CommandReview;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.Locale;

/** 任务和回复正常滚动，交互用量集中到底部；输入仍由原读取器管理。 */
final class TerminalUi implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final PrintWriter out;
    private final PrintWriter err;
    private boolean color;
    private Theme theme;
    private boolean webEnabled;
    private boolean answerStarted;
    private boolean progressStarted;
    private boolean showProgress = true;
    private int taskNumber;
    private int step;
    private String provider = "";
    private String model = "";
    private String host = "";
    private String approvalMode = "auto";
    private BottomStatusBar bottom;
    private UsageDashboard.Snapshot currentTask = UsageDashboard.Snapshot.empty("current-task");
    private UsageDashboard.Snapshot currentProcess = UsageDashboard.Snapshot.empty("current-process");
    private CommandReview.Stats currentReview = new CommandReview.Stats(0, 0, 0, 0, dev.codeharness.core.model.TokenUsage.ZERO, 0);
    private String activity = "就绪";
    private String lastToolLabel = "";
    private long taskStarted;
    private double elapsedSeconds;
    private final java.util.function.LongSupplier clock;
    private long lastBottomRefresh;
    private boolean bottomRefreshed;
    private static final long PHASE_REFRESH_NANOS = 250_000_000L;

    TerminalUi(PrintWriter out, PrintWriter err, boolean color) {
        this(out, err, color, null, System::nanoTime);
    }

    /** 注入屏幕和单调时钟，验证高频增量事件不会驱动高频控制台绘制。 */
    TerminalUi(PrintWriter out, PrintWriter err, boolean color, BottomStatusBar bottom, java.util.function.LongSupplier clock) {
        this.out = out;
        this.err = err;
        this.color = color;
        this.theme = new Theme(color);
        this.bottom = bottom;
        this.clock = clock;
    }

    static boolean supportsColor(boolean terminal) {
        if (!terminal || System.getenv("NO_COLOR") != null || "dumb".equals(System.getenv("TERM"))) return false;
        return !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
                || System.getenv("WT_SESSION") != null || System.getenv("ANSICON") != null
                || "ON".equals(System.getenv("ConEmuANSI"))
                || System.getenv("TERM") != null && System.getenv("TERM").startsWith("xterm");
    }

    void connection(String provider, String model, String host) {
        this.provider = safe(provider);
        this.model = safe(model);
        this.host = safe(host);
    }

    void welcome(Path workspace, String provider, String model, String session) {
        connection(provider, model, host);
        out.println();
        out.println("  " + theme.brand("◆ ylc") + " " + theme.muted("YLCoder-harness"));
        out.println("  " + theme.faint(brief(safe(workspace.toString()), 72)));
        out.println();
        var commands = new StringBuilder();
        for (String command : new String[] {"/project", "/model", "/status", "/resume", "/help", "/exit"})
            commands.append("  ").append(theme.accent(command));
        out.println("  " + theme.muted("命令") + commands);
        out.println("  " + theme.muted("按键  Esc 停下 · Esc Esc 回退 · Tab 补全 · Shift+Tab 切换审核"));
        out.println();
        out.flush();
    }

    void openBottom(boolean allowed) {
        bottom = BottomStatusBar.open(err, allowed);
        // 传统 Windows 控制台在底栏初始化时已启用 VT，也可以安全使用颜色。
        color = color || bottom.active();
        theme = new Theme(color);
    }

    void web(boolean enabled) { webEnabled = enabled; }
    synchronized void approval(String mode) { approvalMode = mode; refreshBottom(); }

    String inputPrompt() { return "  " + theme.accent("你 › "); }

    synchronized void beforeOutput() {
        if (bottom != null && bottom.active()) {
            out.flush();
            err.flush();
            bottom.beforeOutput();
        }
    }

    synchronized void live(UsageDashboard.Snapshot task, UsageDashboard.Snapshot process,
                           CommandReview.Stats review, int mainRequests, int tools, String activity) {
        currentTask = task;
        currentProcess = process;
        currentReview = review;
        // 主/审请求数与工具次数不再占用单行底栏，仍由 /status 从快照统计。
        this.activity = activity;
        refreshBottom();
    }

    synchronized void phase(String value) {
        // 连续文本片段通常处于同一阶段；最多每 250ms 更新耗时，阶段变化和用量事件立即刷新。
        if (value.equals(activity) && bottomRefreshed && clock.getAsLong() - lastBottomRefresh < PHASE_REFRESH_NANOS) return;
        activity = value;
        refreshBottom();
    }

    synchronized void retryStream(int retry, int maximum, long delayMillis, String reason) {
        beforeOutput();
        err.println("  ↻ 流式暂不可用，正在自动改用非流式重试（" + retry + "/" + maximum
                + "），等待 " + delayMillis / 1000 + " 秒…");
        err.println("    原因：" + safe(reason, 1200));
        err.flush();
        phase("等待重试 " + retry + "/" + maximum);
    }

    synchronized void retryRequest(int retry, int maximum, long delayMillis, String reason, boolean streaming) {
        beforeOutput();
        err.println("  ↻ 服务暂不可用，保持" + (streaming ? "流式" : "非流式") + "请求重试（" + retry + "/" + maximum
                + "），等待 " + delayMillis / 1000 + " 秒…");
        err.println("    原因：" + safe(reason, 1200));
        err.flush();
        phase("等待重试 " + retry + "/" + maximum);
    }

    private void refreshBottom() {
        if (bottom != null && bottom.active()) {
            out.flush();
            err.flush();
            bottom.update(bottomLines(), color);
            lastBottomRefresh = clock.getAsLong();
            bottomRefreshed = true;
        }
    }

    synchronized void prompt() { prompt(true); }

    synchronized void prompt(boolean showPrompt) {
        refreshBottom();
        if (bottom == null || !bottom.active()) compact(out, "状态");
        if (showPrompt) out.print(inputPrompt());
        out.flush();
    }

    /** 管道输入没有终端回显，需要主动结束提示符所在行。 */
    void inputFinished(boolean terminal) {
        beforeOutput();
        if (!terminal) { out.println(); out.flush(); }
    }

    void help(boolean saved, String session) {
        beforeOutput();
        section(out, "帮助");
        helpGroup("查看");
        helpRow("/project", "本地项目概览，不调用模型");
        helpRow("/status", "连接、工作区、进程累计用量和完整会话 ID");
        helpRow("/logs", "提示词、模型回复和工具执行记录文件");
        helpRow("/stream", "流式状态；/stream on|off 切换");
        helpGroup("会话");
        helpRow("/resume", "历史会话；/resume 序号或会话ID 切换");
        helpRow("/history", "最近历史；页码翻页，all 全部，previous 回退前快照");
        helpRow("/rewind", "回到某次提问之前（不撤销文件）");
        helpGroup("设置");
        helpRow("/model", "模型列表；/model 序号|模型名 直接切换");
        helpRow("/approval", "审核模式 auto|manual");
        helpRow("/intent", "下一项任务的分流：auto/chat/analyze/plan/edit/execute");
        helpGroup("按键");
        helpRow("Esc", "取消任务但保留会话；输入时清空草稿；连按两次回退");
        helpRow("Tab", "补全斜杠命令及参数");
        helpRow("Shift+Tab", "切换审核模式，保留草稿（备用 Alt+M）");
        helpRow("Ctrl+C", "中断并退出，保留已保存的记录");
        helpRow("/help", "显示帮助");
        helpRow("/exit", "退出");
        out.println();
        out.println("  " + theme.muted(saved ? "继续会话：ylc resume " + safe(session)
                : "尚未保存任何任务。请先提交任务，再继续此会话。"));
        out.println();
        out.flush();
    }

    private void helpGroup(String title) {
        out.println("  " + theme.strong(title));
    }

    private void helpRow(String key, String description) {
        int width = key.codePoints().map(code -> code < 128 ? 1 : 2).sum();
        out.println("    " + theme.accent(key) + " ".repeat(Math.max(2, 12 - width)) + theme.muted(description));
    }

    void logs(Path directory, java.util.List<Path> entries, Boolean enabled) {
        beforeOutput();
        section(out, "执行记录");
        if (Boolean.FALSE.equals(enabled)) out.println("  当前配置已关闭记录（trace.enabled: false），已有文件仍可查看。");
        out.println("  目录：" + safe(directory.toString(), 4096));
        if (entries.isEmpty()) {
            out.println("  暂无执行记录；启用后，下次提交任务时自动生成。");
            out.println("  旧会话检查点无法还原以前每次实际请求；从启用此功能之后开始记录。");
        } else {
            for (int index = 0; index < entries.size(); index++) {
                out.println("  " + (index + 1) + ". " + safe(entries.get(index).toString(), 4096));
            }
            out.println("  用编辑器打开上述 Markdown 文件即可查看；第 1 项最近更新。");
            out.println("  记录含实际上下文、模型回复、重试与工具结果摘要；重复提示词可沿引用跳转。");
        }
        out.println("  每次任务一个文件；/resume 和 /rewind 后仍归在原会话目录。查看不调用模型。");
        out.println();
        out.flush();
    }

    void sessions(java.util.List<SessionStore.Summary> sessions, String currentId) {
        beforeOutput();
        section(out, "历史会话");
        if (sessions.isEmpty()) {
            out.println("  当前工作区没有可恢复的会话。先提交一项任务，完成或中断后会自动保存检查点。");
        } else {
            var format = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                    .withZone(java.time.ZoneId.systemDefault());
            for (int index = 0; index < sessions.size(); index++) {
                var session = sessions.get(index);
                String status = switch (session.status()) {
                    case "COMPLETED" -> "已完成";
                    case "FAILED" -> "未完成";
                    case "RUNNING" -> "运行中或已中断";
                    case "CANCELLED" -> "已取消";
                    case "READY" -> "等待输入";
                    case "MAX_ITERATIONS" -> "达到调用上限";
                    default -> safe(session.status());
                };
                out.println("  " + (index + 1) + ". " + format.format(java.time.Instant.parse(session.updatedAt()))
                        + " · " + status + " · " + brief(safe(session.model()), 28));
                out.println("     " + brief(safe(session.task()), 68));
                out.println("     " + safe(session.id()) + (session.id().equals(currentId) ? "（当前）" : ""));
                out.println();
            }
            out.println("  输入 /resume 1 恢复第 1 项，或 /resume 完整会话ID；输入其他内容可继续当前会话。");
        }
        out.println("  从当前工作区最近 200 个检查点中列出最多 20 个有效会话；损坏记录不占名额。此操作不调用模型。");
        out.println();
        out.flush();
    }

    synchronized void resumed(String id, java.util.List<dev.codeharness.core.model.ChatMessage> transcript,
                              UsageDashboard.Snapshot process) {
        beforeOutput();
        answerStarted = progressStarted = false;
        taskStarted = 0;
        elapsedSeconds = 0;
        out.println();
        out.println("  已恢复会话：" + safe(id));
        out.println("  已进入该会话，下面显示历史对话；尚未请求模型。");
        out.println();
        ConversationHistory.render(transcript, null, out::println);
        out.flush();
        live(UsageDashboard.Snapshot.empty("current-task"), process,
                new CommandReview.Stats(0, 0, 0, 0, TokenUsage.ZERO, 0), 0, 0, "就绪");
    }

    void history(java.util.List<dev.codeharness.core.model.ChatMessage> transcript, String selection) {
        beforeOutput();
        out.println();
        ConversationHistory.render(transcript, selection, out::println);
        out.flush();
    }

    void status(Path workspace, String session, boolean saved, UsageDashboard.Snapshot process) {
        beforeOutput();
        section(out, "连接与工作区");
        identity(out);
        out.println();
        field(out, "工作区", safe(workspace.toString()));
        field(out, "会话", safe(session) + (saved ? "（已保存）" : "（尚未提交任务）"));
        field(out, "联网", webEnabled ? "已开启 · 搜索与网页读取" : "已关闭");
        field(out, "审核模式", "allow-all".equals(approvalMode)
                ? theme.danger("allow-all（完全访问：shell 命令不经审核直接执行）")
                : approvalMode + " · Shift+Tab / /approval 切换 auto/manual");
        if (saved) out.println("  继续会话：ylc resume " + safe(session));
        section(out, "进程累计");
        usage(out, process);
        field(out, "模型请求", process.requests() + " 次（含审核）");
        out.println("  " + theme.muted("仅统计本次启动；恢复会话不包含历史计费用量。"));
        if (currentTask.requests() > 0) {
            section(out, "最近任务");
            usage(out, currentTask);
            field(out, "命令审核", "本地 " + currentReview.localApprovals() + " 次，AI 请求 " + currentReview.requests()
                    + " 次 / 通过 " + currentReview.aiApprovals() + " 次，复用 " + currentReview.cacheHits()
                    + " 次，转人工 " + currentReview.manual() + " 次");
            field(out, "审核开销", "输入 " + currentReview.usage().inputTokens() + " / 输出 "
                    + currentReview.usage().outputTokens() + " token，" + currentReview.elapsedMillis() + " ms；未知用量 "
                    + currentReview.unreportedRequests() + " 次");
            out.println("  审核用量已计入本轮已知用量；审核结果复用与模型 token 缓存不同。");
        }
        out.println();
        out.flush();
    }

    void beginTask(boolean showProgress) {
        answerStarted = progressStarted = false;
        this.showProgress = showProgress;
        taskNumber++;
        step = 0;
        taskStarted = clock.getAsLong();
        elapsedSeconds = 0;
        activity = "正在思考";
        lastToolLabel = "";
    }

    private void progress() {
        beforeOutput();
        if (!progressStarted) {
            err.println();
        }
        progressStarted = true;
        answerStarted = false;
    }

    synchronized void thinking(int iteration) {
        if (!showProgress) return;
        progress();
        step++;
        err.printf("  %s %s%n", theme.brand("✻"),
                theme.muted(iteration == 1 ? "正在思考…" : "整理结果…（第 " + iteration + " 次请求）"));
        err.flush();
        refreshBottom();
    }

    synchronized void tool(ToolCall call) {
        if (!showProgress) return;
        progress();
        step++;
        String label = switch (call.name()) {
            case "list_files" -> "浏览项目";
            case "search_files" -> "搜索文件";
            case "read_file" -> "读取文件";
            case "write_file" -> "写入文件";
            case "edit_file" -> "编辑文件";
            case "changes" -> "检查变更";
            case "run_command" -> "执行命令";
            case "web_search" -> "联网搜索";
            case "web_fetch" -> "读取网页";
            default -> "调用工具 " + safe(call.name());
        };
        String detail = toolDetail(call);
        // 连续的同类工具只显示参数，避免整屏重复的标签。
        if (label.equals(lastToolLabel) && !detail.isEmpty()) {
            err.println(hang(theme.muted(brief(detail, 60))));
        } else {
            err.printf("  %s %s%s%n", theme.accent("●"), theme.strong(label),
                    detail.isEmpty() ? "" : theme.muted("(" + brief(detail, 60) + ")"));
        }
        lastToolLabel = label;
        err.flush();
        refreshBottom();
    }

    /** 每个工具取信息量最高的那个参数；解析失败或字段缺失时不回显原始参数。 */
    private String toolDetail(ToolCall call) {
        try {
            var node = JSON.readTree(call.argumentsJson());
            if (node == null || !node.isObject()) return "";
            return switch (call.name()) {
                case "search_files", "web_search" -> argument(node, "query");
                case "run_command" -> argument(node, "command");
                case "web_fetch" -> argument(node, "url");
                case "read_file" -> readRange(node);
                case "list_files", "write_file", "edit_file" -> argument(node, "path");
                default -> "";
            };
        } catch (Exception ignored) {
            // 参数由工具验证；展示层不回显可能包含秘密的原始参数或异常。
            return "";
        }
    }

    /** 读取范围附在路径后，便于区分同一文件的多次分段读取。 */
    private String readRange(com.fasterxml.jackson.databind.JsonNode node) {
        String path = argument(node, "path");
        if (path.isEmpty()) return "";
        var start = node.get("start_line");
        var end = node.get("end_line");
        if (start == null && end == null) return path;
        String from = start != null && start.isIntegralNumber() ? String.valueOf(start.longValue()) : "";
        String to = end != null && end.isIntegralNumber() ? String.valueOf(end.longValue()) : "";
        return from.isEmpty() && to.isEmpty() ? path : path + ":" + from + "-" + to;
    }

    private static String argument(com.fasterxml.jackson.databind.JsonNode node, String name) {
        var value = node.get(name);
        return value != null && value.isTextual() ? safe(value.textValue()) : "";
    }

    /** 带工具调用的中间文字是阶段说明：弱化显示，并同步到底栏状态。 */
    synchronized void note(String text) {
        if (text == null || text.isBlank()) return;
        lastToolLabel = "";
        String clean = safe(text.strip());
        if (showProgress) {
            progress();
            for (String line : clean.split("\\R")) {
                if (!line.isBlank()) err.println("  " + theme.muted("⎿ " + line.strip()));
            }
            err.flush();
        }
        activity = brief(clean.lines().findFirst().orElse(clean), 30);
        refreshBottom();
    }

    /** 工具结果、审核说明挂在上一行工具调用下方，与调用本身区分开。 */
    private String hang(String text) {
        return "    " + theme.muted("⎿") + "  " + text;
    }

    synchronized void review(String notice) {
        if (!showProgress) return;
        progress();
        err.println(hang(theme.muted(safe(notice))));
        err.flush();
        refreshBottom();
    }

    synchronized void toolError(String name, String detail) {
        if (!showProgress) return;
        beforeOutput();
        String reason = detail == null ? "" : detail;
        if (reason.startsWith("工具失败：")) reason = reason.substring("工具失败：".length());
        err.println(hang(theme.danger("工具未完成：" + safe(name)
                + (reason.isBlank() ? "" : "；原因：" + safe(reason)) + "；正在把错误交给模型处理。")));
        err.flush();
        refreshBottom();
    }

    /** 差异正文最多直接显示的行数；其余折叠成一行统计。 */
    private static final int DIFF_LINE_LIMIT = 20;
    /** 单行差异保留的字符数；超长行按显示需要截断。 */
    private static final int DIFF_LINE_CHARS = 200;

    /**
     * 写入和编辑成功后把实际差异显示在终端，而不是只留一行“已编辑文件”。
     * 差异正文来自文件内容，属于不可信输入：逐行经 {@code safe} 清理后才着色输出。
     */
    synchronized void diff(String toolName, String output) {
        if (!showProgress || output == null) return;
        if (!"write_file".equals(toolName) && !"edit_file".equals(toolName)) return;
        String text = output.strip();
        // 未发生变更时工具已返回明确说明，不需要再画一个空差异。
        if (text.isEmpty() || text.startsWith("无变更：")) return;
        var body = new java.util.ArrayList<String>();
        for (String line : text.split("\\R")) {
            // 文件路径已在上一行工具调用中显示，不重复 ---/+++ 头。
            if (line.startsWith("--- ") || line.startsWith("+++ ")) continue;
            body.add(line);
        }
        if (body.isEmpty()) return;
        beforeOutput();
        int shown = Math.min(body.size(), DIFF_LINE_LIMIT);
        for (int index = 0; index < shown; index++) err.println(diffLine(body.get(index)));
        if (body.size() > shown) {
            int added = 0, removed = 0;
            for (String line : body.subList(shown, body.size())) {
                if (line.startsWith("+")) added++;
                else if (line.startsWith("-")) removed++;
            }
            err.println("    " + theme.muted("… 其余 " + (body.size() - shown) + " 行（+" + added + " −" + removed + "）"));
        }
        err.flush();
        refreshBottom();
    }

    /** 加行绿、删行红、定位行与附注弱化；上下文行保持原样。 */
    private String diffLine(String line) {
        String body = safe(line, DIFF_LINE_CHARS);
        if (body.startsWith("+")) return "    " + theme.success(body);
        if (body.startsWith("-")) return "    " + theme.danger(body);
        if (body.startsWith("@@") || body.startsWith("\\") || body.startsWith("[")) return "    " + theme.muted(body);
        return "    " + body;
    }

    synchronized void answer() {
        if (answerStarted) return;
        beforeOutput();
        if (progressStarted) {
            err.flush();
        }
        out.println();
        out.println("  " + theme.brand("◆ YLCoder"));
        out.flush();
        answerStarted = true;
        progressStarted = false;
    }

    void summary(String session, AgentResult result, int toolCount, boolean interactive,
                 UsageDashboard.Snapshot task, UsageDashboard.Snapshot process, CommandReview.Stats review) {
        String status = switch (result.status()) {
            case COMPLETED -> toolCount == 0 ? "已回复" : "完成";
            case MAX_ITERATIONS -> "达到调用上限";
            case CANCELLED -> "已取消";
            case FAILED -> "未完成";
        };
        elapsedSeconds = result.elapsed().toMillis() / 1000.0;
        taskStarted = 0;
        int mainRequests = Math.max(0, task.requests() - review.requests());
        live(task, process, review, mainRequests, toolCount, status);
        // 任务收尾只用一行讲清“结果、做了多少、花了多少”；交互写 stdout，单次运行写 stderr。
        PrintWriter writer = interactive ? out : err;
        beforeOutput();
        String input = compactAmount(task.total().inputTokens(), task.inputReportedRequests(), task.requests());
        String output = compactAmount(task.total().outputTokens(), task.outputReportedRequests(), task.requests());
        String rate = cacheRate(task, true);
        String mark = switch (result.status()) {
            case COMPLETED -> theme.success("✓");
            case FAILED -> theme.danger("✗");
            default -> theme.warning("!");
        };
        writer.println();
        writer.println("  " + mark + " " + theme.muted(status + " · " + mainRequests + "次请求"
                + (review.requests() > 0 ? "/" + review.requests() + "次审核" : "")
                + " · " + (toolCount == 0 ? "未调用工具" : toolCount + "次工具")
                + " · ↑" + input + " ↓" + output + " · 缓存 " + rate + " · "
                + String.format(Locale.ROOT, "%.1f 秒", elapsedSeconds)));
        if (!interactive) writer.println("  继续：ylc resume " + safe(session));
        writer.println();
        writer.flush();
    }

    /** 单行底栏：等待过程中只回答“在干什么、多久了、用哪个模型、怎么停”；用量详情见 /status。 */
    private java.util.List<String> bottomLines() {
        double seconds = taskStarted == 0 ? elapsedSeconds : (clock.getAsLong() - taskStarted) / 1_000_000_000.0;
        String state = (taskStarted == 0 ? "○ " : "● ") + activity + String.format(Locale.ROOT, " · %.1fs", seconds);
        String identity = brief(model.isBlank() ? "—" : model, 24);
        // allow-all 的完全访问提示属于安全信息，优先于按键提示保留。
        String hint = "allow-all".equals(approvalMode) ? "allow-all（完全访问）" : "Esc 停下";
        return java.util.List.of("  " + state + " · " + identity + " · " + hint);
    }

    private static String compactAmount(long value, int reported, int requests) {
        if (requests == 0) return "—";
        if (reported == 0) return "— 未报告";
        return String.format(Locale.ROOT, "%,d", value) + (reported < requests ? "（部分）" : "");
    }

    private static String brief(String value, int columns) {
        var result = new StringBuilder();
        int used = 0;
        for (int code : value.codePoints().toArray()) {
            int width = code < 128 ? 1 : 2;
            if (used + width > columns - 1) return result + "…";
            used += width;
            result.appendCodePoint(code);
        }
        return result.toString();
    }

    private void compact(PrintWriter writer, String title) {
        writer.println();
        writer.println("  " + theme.accent(title));
        var lines = bottomLines();
        for (int index = 0; index < lines.size(); index++) writer.println(BottomStatusBar.paintLine(lines.get(index), index, color));
        writer.println();
        writer.flush();
    }

    @Override public synchronized void close() { if (bottom != null) bottom.close(); }

    private void identity(PrintWriter writer) {
        field(writer, "模型", model.isBlank() ? "—" : model);
        field(writer, "厂商", host.isBlank() ? provider : host);
        field(writer, "接口协议", provider);
    }

    private void usage(PrintWriter writer, UsageDashboard.Snapshot snapshot) {
        field(writer, "输入 token", amount(snapshot.total().inputTokens(), snapshot.inputReportedRequests(), snapshot.requests()));
        field(writer, "输出 token", amount(snapshot.total().outputTokens(), snapshot.outputReportedRequests(), snapshot.requests()));
        field(writer, "缓存 token", amount(snapshot.total().cachedInputTokens(), snapshot.cacheReportedRequests(), snapshot.requests()));
        String rate = cacheRate(snapshot, false);
        field(writer, "缓存命中率", rate);
        if (snapshot.requests() > 0 && (snapshot.inputReportedRequests() < snapshot.requests()
                || snapshot.outputReportedRequests() < snapshot.requests() || snapshot.cacheReportedRequests() < snapshot.requests()))
            writer.println("  " + theme.muted("未报告的部分不计入已知用量；不代表免费或 0% 命中。"));
    }

    private static String cacheRate(UsageDashboard.Snapshot snapshot, boolean compact) {
        String rate;
        if (snapshot.requests() == 0) rate = "—（尚无请求）";
        else if (snapshot.cacheHitRatePercent() != null) rate = percent(snapshot.cacheHitRatePercent()) + (compact ? "" : "（缓存输入 / 输入）");
        else if (snapshot.reportedCacheHitRatePercent() != null) rate = percent(snapshot.reportedCacheHitRatePercent()) + (compact ? "（部分）" : "（仅已报告部分）");
        else if (snapshot.cacheReportedRequests() == 0) rate = compact ? "— 未报告" : "—（缓存用量未报告）";
        else rate = compact ? "— 未报告" : "—（缺少有效的输入与缓存用量）";
        return rate;
    }

    private static String amount(long amount, int reported, int requests) {
        if (requests == 0) return "—（尚无请求）";
        if (reported == 0) return "—（用量未报告）";
        return String.format(Locale.ROOT, "%,d", amount) + (reported < requests ? "（部分报告 " + reported + "/" + requests + "）" : "");
    }

    private static String percent(double value) { return String.format(Locale.ROOT, "%.1f%%", value); }
    private void field(PrintWriter writer, String label, String value) {
        // 标签为固定中文和 ASCII；按显示列补空格，不使用受 CJK 字宽影响的右边框。
        int width = label.codePoints().map(code -> code < 128 ? 1 : 2).sum();
        writer.println("  " + theme.muted(label) + " ".repeat(Math.max(2, 14 - width)) + value);
    }
    private void section(PrintWriter writer, String title) {
        writer.println();
        writer.println("  " + theme.accent("── " + title + " ──"));
        writer.println();
    }

    /** 配置和工具参数不能注入终端控制序列或换行。 */
    private static String safe(String text) {
        return safe(text, 180);
    }

    private static String safe(String text, int limit) {
        if (text == null) return "";
        var cleaned = new StringBuilder();
        text.codePoints().limit(limit).forEach(code -> {
            if (Character.isISOControl(code) || Character.getType(code) == Character.FORMAT || code == 0x2028 || code == 0x2029) cleaned.append(' ');
            else cleaned.appendCodePoint(code);
        });
        if (text.codePointCount(0, text.length()) > limit) cleaned.append('…');
        return cleaned.toString();
    }
}

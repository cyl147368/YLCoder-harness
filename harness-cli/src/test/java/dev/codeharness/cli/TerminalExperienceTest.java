package dev.codeharness.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.codeharness.core.agent.AgentResult;
import dev.codeharness.core.model.TokenUsage;
import dev.codeharness.core.model.ToolCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class TerminalExperienceTest {
    @TempDir Path workspace;

    @Test void localProjectStatusAndUnknownCommandsNeverSpendModelRequests() throws Exception {
        Files.writeString(workspace.resolve("README.md"), "不得被本地概览读取的正文");
        Files.createDirectory(workspace.resolve("src"));
        Files.createDirectories(workspace.resolve(".git"));
        Path config = workspace.resolve("offline.yaml");
        Files.writeString(config, "{}\n");
        AtomicInteger requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> { requests.incrementAndGet(); exchange.sendResponseHeaders(500, -1); exchange.close(); });
        server.start();
        try {
            var lines = List.of("/project", "/status", "/does-not-exist", "/help", "/exit").iterator();
            TerminalInput input = new TerminalInput() {
                public String readLine() { return lines.hasNext() ? lines.next() : null; }
                public boolean isTerminal() { return false; }
            };
            var cli = new CommandLine(new HarnessCli(input));
            StringWriter out = new StringWriter(), err = new StringWriter();
            cli.setOut(new PrintWriter(out, true)).setErr(new PrintWriter(err, true));
            assertEquals(0, cli.execute("--config", config.toString(), "--workspace", workspace.toString(),
                    "--provider", "openai-compatible", "--model", "fixture", "--api-key-env", "",
                    "--base-url", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "--no-color"));
            assertEquals(0, requests.get(), "本地命令不能消耗模型请求");
            assertTrue(out.toString().contains(workspace.toString()));
            assertTrue(out.toString().contains("README.md"));
            assertTrue(out.toString().contains("src/"));
            assertFalse(out.toString().contains("不得被本地概览读取的正文"));
            assertFalse(out.toString().contains(".git/"));
            assertTrue(out.toString().contains("未知命令"));
            assertTrue(out.toString().contains("尚未提交任务"));
            assertFalse(out.toString().contains("\033["));
            assertFalse(out.toString().contains("继续会话：ylc resume"));
            try (var sessions = Files.list(workspace.resolve(".harness/sessions"))) {
                assertTrue(sessions.noneMatch(path -> path.toString().endsWith(".json")));
            }
        } finally { server.stop(0); }
    }

    @Test void toolProgressShowsRealArgumentsWithoutFileContentsOrTerminalControls() throws Exception {
        StringWriter out = new StringWriter(), err = new StringWriter();
        var ui = new TerminalUi(new PrintWriter(out, true), new PrintWriter(err, true), false);
        var json = new ObjectMapper();
        ui.beginTask(true);
        ui.tool(new ToolCall("a", "write_file", json.writeValueAsString(Map.of("path", "src/\033[2J\n你好.java", "content", "private-content"))));
        ui.tool(new ToolCall("b", "run_command", json.writeValueAsString(Map.of("command", "mvn -q test -pl harness-core"))));
        ui.tool(new ToolCall("c", "search_files", json.writeValueAsString(Map.of("query", "retryableHttpStatus"))));
        ui.tool(new ToolCall("d", "edit_file", json.writeValueAsString(
                Map.of("path", "src/Foo.java", "old_text", "private-old", "new_text", "private-new"))));
        ui.tool(new ToolCall("e", "read_file", json.writeValueAsString(
                Map.of("path", "src/Bar.java", "start_line", 12, "end_line", 80))));
        assertTrue(err.toString().contains("写入文件"));
        assertTrue(err.toString().contains("执行命令"));
        assertFalse(err.toString().contains("\033"), "参数不能注入终端控制序列");
        assertFalse(err.toString().contains("private-content"), "文件正文不进入进度输出");
        assertFalse(err.toString().contains("private-old") || err.toString().contains("private-new"),
                "编辑的新旧正文不进入进度输出");
        assertFalse(err.toString().contains("执行进度"), "移除了执行进度标题");
        // 只显示工具名时用户无法判断实际跑了什么命令、搜了什么词，进度行失去诊断价值。
        assertTrue(err.toString().contains("mvn -q test -pl harness-core"), "需要显示实际执行的命令");
        assertTrue(err.toString().contains("retryableHttpStatus"), "需要显示实际搜索的内容");
        assertTrue(err.toString().contains("src/Bar.java:12-80"), "读取范围便于区分同一文件的分段读取");
        assertTrue(err.toString().matches("(?s).*● 写入文件\\(src/[^\\r\\n]*\\)\\R  ● 执行命令\\(mvn[^\\r\\n]*\\).*"),
                "工具与关键参数同处一行，不能回显文件正文");
    }

    @Test void successfulEditShowsDiffWithAddedAndRemovedLinesDistinguished() {
        StringWriter err = new StringWriter();
        var ui = new TerminalUi(new PrintWriter(new StringWriter(), true), new PrintWriter(err, true), true);
        ui.beginTask(true);
        ui.diff("edit_file", """
                --- "a/src/Foo.java"
                +++ "b/src/Foo.java"
                @@ -12,3 +12,3 @@
                     private int value;
                -    void old() {}
                +    void renamed() {}
                """);
        var theme = new Theme(true);
        String shown = err.toString();
        assertTrue(shown.contains(theme.success("+    void renamed() {}")), shown);
        assertTrue(shown.contains(theme.danger("-    void old() {}")), shown);
        assertFalse(shown.contains("--- ") || shown.contains("+++ "), "路径已在工具行给出，不重复差异头：" + shown);
    }

    @Test void longDiffFoldsRemainingLinesIntoOneCountedSummary() {
        StringWriter err = new StringWriter();
        var ui = new TerminalUi(new PrintWriter(new StringWriter(), true), new PrintWriter(err, true), false);
        ui.beginTask(true);
        var diff = new StringBuilder("--- \"a/x\"\n+++ \"b/x\"\n@@ -1,40 +1,40 @@\n");
        for (int i = 0; i < 25; i++) diff.append("+added ").append(i).append("\n");
        for (int i = 0; i < 12; i++) diff.append("-removed ").append(i).append("\n");
        ui.diff("write_file", diff.toString());
        var rows = err.toString().lines().filter(line -> !line.isBlank()).toList();
        assertEquals(21, rows.size(), "最多 20 行差异加一行折叠统计");
        // 首行是 @@ 定位行，其后 19 行加行；折叠统计覆盖剩余 6 个加行与 12 个删行。
        assertTrue(rows.get(20).contains("其余 18 行（+6 −12）"), rows.get(20));
        assertFalse(err.toString().contains("added 24"), "超出上限的差异不得逐行打印");
    }

    @Test void unchangedFileAndNonWritingToolsRenderNoDiff() {
        StringWriter err = new StringWriter();
        var ui = new TerminalUi(new PrintWriter(new StringWriter(), true), new PrintWriter(err, true), false);
        ui.beginTask(true);
        ui.diff("edit_file", "无变更：\"src/Foo.java\"\n");
        assertEquals("", err.toString(), "无变更时工具已有说明，不画空差异");
        ui.diff("read_file", "@@ -1,1 +1,1 @@\n+不属于写入结果\n");
        assertEquals("", err.toString(), "只有写入和编辑的结果才是差异");
        ui.diff("write_file", null);
        assertEquals("", err.toString());
    }

    @Test void toolFailureShowsSanitizedReasonForDiagnosis() {
        StringWriter out = new StringWriter(), err = new StringWriter();
        var ui = new TerminalUi(new PrintWriter(out, true), new PrintWriter(err, true), false);
        ui.beginTask(true);
        ui.toolError("edit_file", "工具失败：old_text 匹配超过一处\n\033[2J");
        assertTrue(err.toString().contains("工具未完成：edit_file；原因：old_text 匹配超过一处"));
        assertTrue(err.toString().contains("正在把错误交给模型处理"));
        assertFalse(err.toString().contains("\033"), "错误内容不能注入终端控制序列");
        assertFalse(err.toString().contains("\n\033"), "错误内容不能注入额外终端行");
    }

    @Test void responseWithoutToolEvidenceShowsReplyAndMissingUsageClearly() {
        StringWriter out = new StringWriter(), err = new StringWriter();
        var ui = new TerminalUi(new PrintWriter(out, true), new PrintWriter(err, true), false);
        ui.beginTask(true);
        ui.summary("full-session-id", new AgentResult(AgentResult.Status.COMPLETED, "你好", "", 1,
                TokenUsage.ZERO, Duration.ofMillis(4716), List.of()), 0, true,
                new UsageDashboard.Snapshot(1, TokenUsage.ZERO, 0, 0, 0, null, null, "current-task"),
                UsageDashboard.Snapshot.empty("current-process"),
                new dev.codeharness.cli.approval.CommandReview.Stats(0, 0, 0, 0, TokenUsage.ZERO, 0));
        assertEquals("", err.toString(), "交互结束后只刷新底部状态，不能重复打印大面板");
        ui.prompt();
        assertTrue(out.toString().contains("已回复"));
        assertTrue(out.toString().contains("— 未报告"));
        assertTrue(out.toString().contains("4.7 秒"));
        assertFalse(out.toString().contains("full-session-id"));
        assertTrue(out.toString().endsWith("› "));
    }

    @Test void connectionAndUsageStayInFooterBelowAnswerInsteadOfRepeatedWelcomePanels() {
        StringWriter shared = new StringWriter();
        var writer = new PrintWriter(shared, true);
        var ui = new TerminalUi(writer, writer, false);
        ui.connection("openai-compatible", "footer-model", "example.test");
        ui.welcome(workspace, "openai-compatible", "footer-model", "session");
        assertFalse(shared.toString().contains("(>_)"), "移除了 ASCII 表情");
        assertTrue(shared.toString().contains("ylc"));
        assertTrue(shared.toString().contains("YLCoder-harness"));
        for (String command : List.of("/project", "/status", "/help", "/exit"))
            assertTrue(shared.toString().contains(command));
        assertFalse(shared.toString().contains("footer-model"), "模型状态不应占据欢迎区");
        assertFalse(shared.toString().contains("example.test"), "连接信息仅由底栏提供");
        ui.beginTask(false);
        ui.answer();
        writer.println("这是正文标记。");
        var usage = new UsageDashboard.Snapshot(1, new TokenUsage(100, 5, 50), 1, 1, 1, 50.0, 50.0, "current-task");
        ui.summary("session", new AgentResult(AgentResult.Status.COMPLETED, "这是正文标记。", "", 1,
                usage.total(), Duration.ofSeconds(1), List.of()), 0, true, usage, usage,
                new dev.codeharness.cli.approval.CommandReview.Stats(0, 0, 0, 0, TokenUsage.ZERO, 0));
        ui.prompt();
        String rendered = shared.toString();
        assertTrue(rendered.indexOf("这是正文标记。") < rendered.indexOf("已回复"));
        assertTrue(rendered.indexOf("缓存") < rendered.lastIndexOf("› "));
        assertFalse(rendered.contains("进程累计"), "累计详情由 /status 主动展开");
    }

    @Test void zeroAndPartialUsageAreNotPresentedAsUnknownOrComplete() {
        StringWriter out = new StringWriter(), err = new StringWriter();
        var ui = new TerminalUi(new PrintWriter(out, true), new PrintWriter(err, true), false);
        ui.connection("openai-compatible", "sample-model", "example.test");
        ui.status(workspace, "session", true,
                new UsageDashboard.Snapshot(2, new TokenUsage(200, 10, 10), 2, 2, 1, null, 50.0, "current-process"));
        assertTrue(out.toString().contains("50.0%（仅已报告部分）"));
        assertTrue(out.toString().contains("10（部分报告 1/2）"));
        assertTrue(out.toString().contains("恢复会话不包含历史计费用量"));
        out.getBuffer().setLength(0);
        ui.status(workspace, "session", true,
                new UsageDashboard.Snapshot(1, new TokenUsage(20, 0, 0), 1, 1, 1, 0.0, 0.0, "current-process"));
        assertTrue(out.toString().contains("0.0%（缓存输入 / 输入）"));
        assertFalse(out.toString().contains("未报告"));
    }

    @Test void singleLineFooterKeepsRunningStateWithinEightyColumnsAndLeavesUsageToStatus() {
        StringWriter out = new StringWriter();
        var ui = new TerminalUi(new PrintWriter(out, true), new PrintWriter(new StringWriter(), true), false);
        ui.connection("openai-compatible", "很长的模型名称".repeat(10), "custom-provider-host-name-".repeat(8));
        var review = new dev.codeharness.cli.approval.CommandReview.Stats(0, 0, 0, 0, TokenUsage.ZERO, 0);
        var snapshot = new UsageDashboard.Snapshot(2, new TokenUsage(200, 10, 10), 1, 1, 1, null, 50.0, "current-task");
        ui.live(snapshot, snapshot, review, snapshot.requests(), 3, "正在思考");
        ui.prompt();
        var rows = out.toString().lines().filter(line -> !line.isBlank()).toList();
        assertEquals(3, rows.size(), "标题、单行状态和输入各占一行");
        String footer = rows.get(1);
        assertTrue(BottomStatusBar.width(footer) <= 79, "单行状态不得触发 80 列终端自动换行：" + footer);
        assertTrue(footer.contains("正在思考"), footer);
        assertTrue(footer.contains("0.0s"), footer);
        assertTrue(footer.contains("很长的模型名称"), footer);
        assertTrue(footer.contains("Esc 停下"), footer);
        assertFalse(footer.contains("↑") || footer.contains("↓"), "token 用量交给 /status，不占等待视线：" + footer);
        assertFalse(footer.contains("缓存"), "缓存命中率交给 /status：" + footer);
        assertFalse(footer.contains("厂商"), "厂商主机交给 /status：" + footer);
    }

    @Test void allowAllFullAccessWarningStaysInFooterInsteadOfTheKeyHint() {
        StringWriter out = new StringWriter();
        var ui = new TerminalUi(new PrintWriter(out, true), new PrintWriter(new StringWriter(), true), false);
        ui.connection("openai-compatible", "fixture-model", "example.test");
        ui.approval("allow-all");
        ui.prompt();
        String footer = out.toString().lines().filter(line -> !line.isBlank()).toList().get(1);
        assertTrue(footer.contains("allow-all（完全访问）"), "完全访问是安全信息，必须常驻底栏：" + footer);
        assertTrue(BottomStatusBar.width(footer) <= 79, footer);
    }
}

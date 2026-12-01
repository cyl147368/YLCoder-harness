package dev.codeharness.core.agent;

import dev.codeharness.core.model.ChatMessage;
import dev.codeharness.core.model.ChatModel;
import dev.codeharness.core.model.ChatRequest;
import dev.codeharness.core.model.ChatResponse;
import dev.codeharness.core.model.TokenUsage;
import dev.codeharness.core.model.FinishReason;
import dev.codeharness.core.model.ToolCall;
import dev.codeharness.core.tool.Tool;
import dev.codeharness.core.tool.ToolRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 厂商无关的编码代理循环，通过明确的本地注册表执行模型工具调用。 */
public final class CodeAgent {
    /** 连续多少轮只调工具、不输出文字后，提醒模型先汇报进展。 */
    private static final int SILENT_TOOL_TURN_LIMIT = 8;
    /** 输出被截断后最多连续恢复几次；超过即判定失败。 */
    private static final int MAX_TRUNCATION_RECOVERIES = 2;
    private static final String TRUNCATION_RECOVERY_PROMPT = "上一条回复因输出长度上限被截断，其中的工具调用不完整，已丢弃且未执行。"
            + "请把改动拆成更小的步骤重新发出：每次只调用一个工具、只改一个文件；大文件先写骨架，再用多次 edit_file 分段补全。不要重复已完成的步骤。";
    private static final String TRUNCATION_ESCALATED_PROMPT = "回复再次因输出长度上限被截断。这一次必须只做一件很小的事：只调用一个工具；新建大文件时先写不超过 60 行的骨架，其余内容用多次 edit_file 追加，每次不超过 60 行。不要在文字里复述代码。";
    private static final String TRUNCATION_REASONING_PROMPT = "上一条回复在开始调用工具之前就用完了输出长度上限，没有产生任何正文或工具调用，通常是推理过长。"
            + "不要再做整体规划或长篇推理：立即只调用一个工具完成最小的下一步，例如读取一个文件，或写入不超过 60 行。";
    private static final String PREMATURE_STOP_PROMPT = "你只说明了下一步，但还没有调用任何工具，任务尚未开始执行。请直接调用工具开始工作；如果任务确实不需要任何操作，请明确给出最终答复。";
    private final ChatModel model;
    private final ToolRegistry tools;
    private final ContextCompactor contextCompactor;
    private final ContextManager contextManager;
    private final ToolOutputStore outputStore;

    public CodeAgent(ChatModel model, ToolRegistry tools) {
        this(model, tools, new ContextCompactor());
    }

    public CodeAgent(ChatModel model, ToolRegistry tools, ContextCompactor contextCompactor) {
        this(model, tools, contextCompactor, ContextPolicy.disabled(), null, ToolOutputStore.CLIP);
    }

    public CodeAgent(ChatModel model, ToolRegistry tools, ContextCompactor contextCompactor, ContextPolicy policy,
                     ContextSummarizer summarizer, ToolOutputStore outputStore) {
        this.model = Objects.requireNonNull(model, "model");
        this.tools = Objects.requireNonNull(tools, "tools");
        this.contextCompactor = Objects.requireNonNull(contextCompactor, "contextCompactor");
        this.contextManager = new ContextManager(contextCompactor, policy, summarizer);
        this.outputStore = Objects.requireNonNull(outputStore);
    }

    /** 同时约束请求中的工具结构和实际执行查找，不改变原代理。 */
    public CodeAgent withTools(java.util.function.Predicate<Tool> allowed) {
        return new CodeAgent(model, tools.filter(allowed), contextCompactor, contextManager, outputStore);
    }

    private CodeAgent(ChatModel model, ToolRegistry tools, ContextCompactor compactor, ContextManager manager, ToolOutputStore outputStore) {
        this.model = model; this.tools = tools; this.contextCompactor = compactor;
        this.contextManager = manager; this.outputStore = outputStore;
    }

    private static final java.util.regex.Pattern PARTIAL_PATH = java.util.regex.Pattern.compile("\"path\"\\s*:\\s*\"([^\"\\\\]{1,300})\"");

    /** 告诉模型被丢弃的调用是哪个工具、哪个文件、已写到多长，便于按实际规模拆分。 */
    static String truncationPrompt(ChatResponse response, int truncatedTurns) {
        boolean nothingVisible = response.toolCalls().isEmpty() && response.text().isBlank()
                && "0".equals(response.providerMetadata().get("truncation.stage.fragments"));
        if (nothingVisible) return TRUNCATION_REASONING_PROMPT;
        return truncatedTurns > 1 ? TRUNCATION_ESCALATED_PROMPT : TRUNCATION_RECOVERY_PROMPT;
    }

    /** 告诉模型被丢弃的调用是哪个工具、哪个文件、已写到多长，便于按实际规模拆分。 */
    static String describeTruncatedCalls(List<dev.codeharness.core.model.ToolCall> calls) {
        return describeTruncatedCalls(calls, java.util.Map.of());
    }

    /** Falls back to the provider's truncation.* metadata when the partial calls themselves were dropped. */
    static String describeTruncatedCalls(List<dev.codeharness.core.model.ToolCall> calls, java.util.Map<String, String> metadata) {
        var summaries = new ArrayList<String[]>();
        for (var call : calls) {
            var matcher = PARTIAL_PATH.matcher(call.argumentsJson());
            summaries.add(new String[] {call.name(), matcher.find() ? matcher.group(1) : null,
                    String.valueOf(call.argumentsJson().length())});
        }
        if (summaries.isEmpty() && metadata != null) {
            int count;
            try { count = Integer.parseInt(metadata.getOrDefault("truncation.count", "0")); }
            catch (NumberFormatException invalid) { count = 0; }
            for (int i = 0; i < Math.min(count, 16); i++) {
                String name = metadata.get("truncation." + i + ".name");
                String chars = metadata.get("truncation." + i + ".argumentChars");
                if (name == null || name.isBlank() || chars == null) continue;
                summaries.add(new String[] {name, metadata.get("truncation." + i + ".path"), chars});
            }
        }
        if (summaries.isEmpty()) return "";
        StringBuilder text = new StringBuilder("\n被丢弃的调用：");
        for (var summary : summaries) {
            text.append("\n- ").append(summary[0]);
            if (summary[1] != null) text.append("，目标文件 ").append(summary[1]);
            text.append("，截断前已生成参数 ").append(summary[2]).append(" 字符");
        }
        return text.append("\n下一次单个工具调用的参数请控制在上述长度的三分之一以内。").toString();
    }

    public void restoreContext(ContextSnapshot snapshot) { contextManager.restore(snapshot); }

    public AgentResult run(String task, AgentRunOptions options) {
        return run(task, options, AgentListener.NOOP);
    }

    public AgentResult run(String task, AgentRunOptions options, AgentListener listener) {
        if (task == null || task.isBlank()) throw new IllegalArgumentException("任务不能为空");
        Objects.requireNonNull(options, "options");
        List<ChatMessage> initial = new ArrayList<>();
        if (!options.systemPrompt().isBlank()) initial.add(ChatMessage.system(options.systemPrompt()));
        initial.add(ChatMessage.user(task));
        return resume(initial, options, listener);
    }

    /** 继续已有会话；未得到响应的工具标记为中断，绝不自动重放。 */
    public AgentResult resume(List<ChatMessage> history, AgentRunOptions options, AgentListener listener) {
        Objects.requireNonNull(options, "options");
        if (history == null || history.isEmpty()) throw new IllegalArgumentException("历史记录不能为空");
        AgentListener observer = listener == null ? AgentListener.NOOP : listener;
        long started = System.nanoTime();
        List<ChatMessage> transcript = new ArrayList<>(history);
        TokenUsage usage = TokenUsage.ZERO;
        String lastText = "";
        int iterations = 0;
        int silentToolTurns = 0;
        int truncatedTurns = 0;
        int executedToolTurns = 0;
        boolean prematureStopNudged = false;
        AgentResult.Status status = AgentResult.Status.FAILED;
        String error = "";

        try {
            transcript = repairInterruptedTools(history);
            observer.onCheckpoint(List.copyOf(transcript));
            int schemaTokens = contextCompactor.estimateToolTokens(tools.definitions());
            int messageBudget = options.contextTokenBudget() - schemaTokens;
            if (messageBudget < 1) throw new IllegalArgumentException("工具结构超过配置的输入上下文预算");
            for (int iteration = 1; ; iteration++) {
                if (options.cancelled().getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    status = AgentResult.Status.CANCELLED;
                    break;
                }
                // 压缩只生成本次模型请求的投影；完整 transcript 用于检查点、历史展示和恢复。
                var projection = contextManager.project(transcript, messageBudget, options.maxToolOutputChars());
                usage = usage.plus(projection.summaryUsage());
                observer.onContextCheckpoint(projection.snapshot());
                notifySafely(() -> observer.onContext(projection.metrics()));
                List<ChatMessage> requestMessages = projection.messages();
                final int currentIteration = iteration;
                ChatRequest request = new ChatRequest(requestMessages, tools.definitions(), options.maxOutputTokens());
                notifySafely(() -> observer.onModelRequest(currentIteration, request));
                if (cancelled(options)) {
                    status = AgentResult.Status.CANCELLED;
                    break;
                }
                ChatResponse response = Objects.requireNonNull(model.complete(request,
                        delta -> notifySafely(() -> observer.onTextDelta(delta))), "模型返回了空响应");
                iterations = iteration;
                usage = usage.plus(response.usage());
                lastText = response.text();
                notifySafely(() -> observer.onModelResponse(currentIteration, response));
                ToolHistory.validateCalls(response.toolCalls());
                if (response.finishReason() == FinishReason.LENGTH) {
                    // 截断的工具调用参数不完整，不能执行也不进入历史；保留文字并要求模型拆小后重发。
                    if (++truncatedTurns > MAX_TRUNCATION_RECOVERIES) {
                        status = AgentResult.Status.FAILED;
                        error = "模型输出连续 " + truncatedTurns + " 次被截断；请增大 max-output-tokens 后恢复任务。";
                        break;
                    }
                    if (!response.text().isBlank())
                        transcript.add(ChatMessage.assistant(response.text(), response.providerMetadata()));
                    transcript.add(ChatMessage.user(truncationPrompt(response, truncatedTurns)
                            + describeTruncatedCalls(response.toolCalls(), response.providerMetadata())));
                    observer.onCheckpoint(List.copyOf(transcript));
                    if (cancelled(options)) {
                        status = AgentResult.Status.CANCELLED;
                        break;
                    }
                    continue;
                }
                truncatedTurns = 0;
                transcript.add(ChatMessage.assistantToolCalls(response.text(), response.toolCalls(), response.providerMetadata()));
                observer.onCheckpoint(List.copyOf(transcript));
                if (cancelled(options)) {
                    status = AgentResult.Status.CANCELLED;
                    break;
                }
                if (response.finishReason() == FinishReason.CONTENT_FILTER) {
                    status = AgentResult.Status.FAILED;
                    error = "厂商因内容过滤而停止生成。";
                    break;
                }
                if (response.finishReason() == FinishReason.OTHER) {
                    status = AgentResult.Status.FAILED;
                    error = "厂商返回了无法识别的结束原因，任务尚未完成。";
                    break;
                }
                if (response.toolCalls().isEmpty()) {
                    if (response.finishReason() != FinishReason.STOP) {
                        status = AgentResult.Status.FAILED;
                        error = "厂商声明有工具调用，但未返回实际调用。";
                    } else if (!prematureStopNudged && executedToolTurns == 0 && announcesNextStepOnly(response.text())) {
                        // 只宣布“我先去看看”就停下、没有真正动手：提醒一次，避免空跑被当成完成。
                        prematureStopNudged = true;
                        transcript.add(ChatMessage.user(PREMATURE_STOP_PROMPT));
                        observer.onCheckpoint(List.copyOf(transcript));
                        continue;
                    } else {
                        notifySafely(() -> observer.onText(response.text()));
                        status = AgentResult.Status.COMPLETED;
                    }
                    break;
                }
                if (!executeTools(response.toolCalls(), transcript, options, observer, currentIteration)) {
                    status = AgentResult.Status.CANCELLED;
                }
                if (status == AgentResult.Status.CANCELLED) break;
                // 连续多轮只调工具不说话时，提醒模型先汇报进展，避免用户看不到执行到哪。
                executedToolTurns++;
                silentToolTurns = response.text().isBlank() ? silentToolTurns + 1 : 0;
                if (silentToolTurns >= SILENT_TOOL_TURN_LIMIT) {
                    transcript.add(ChatMessage.user("请先用一两句话总结目前已确认的进展和下一步，再继续。"));
                    observer.onCheckpoint(List.copyOf(transcript));
                    silentToolTurns = 0;
                }
            }
            if (iterations == 0 && status == AgentResult.Status.FAILED && error.isBlank()) status = AgentResult.Status.CANCELLED;
        } catch (Exception failure) {
            status = Thread.currentThread().isInterrupted() ? AgentResult.Status.CANCELLED : AgentResult.Status.FAILED;
            String reason = failure.getMessage();
            error = reason == null || reason.isBlank() ? failure.getClass().getSimpleName() : reason;
        }
        return new AgentResult(status, lastText, error, iterations, usage,
                Duration.ofNanos(Math.max(0, System.nanoTime() - started)), transcript);
    }

    /** 判断回复是否只是“下一步打算”而没有实质结论，例如“我先定位相关源码与测试”。 */
    static boolean announcesNextStepOnly(String text) {
        if (text == null) return false;
        String t = text.strip();
        if (t.isEmpty() || t.length() > 200) return false;
        if (t.endsWith(":") || t.endsWith("：")) return true;
        for (String cue : new String[] {"我先", "我将", "我会先", "接下来", "下一步", "让我", "首先我", "Let me", "I will", "I'll"})
            if (t.contains(cue)) return true;
        return false;
    }

    private void notifySafely(Runnable callback) {
        try { callback.run(); } catch (RuntimeException ignored) { /* 进度报告不能打断任务执行。 */ }
    }

    /** 仅连续且明确标记为安全的读取可以并行；其余每个调用都是严格屏障。 */
    private boolean executeTools(List<ToolCall> calls, List<ChatMessage> transcript, AgentRunOptions options,
                                 AgentListener observer, int iteration) throws Exception {
        for (int index = 0; index < calls.size();) {
            if (cancelled(options)) return false;
            ToolCall call = calls.get(index);
            Tool target = tools.find(call.name()).orElse(null);
            if (options.maxParallelReads() > 1 && target != null && target.isParallelSafeRead()) {
                int end = index + 1;
                while (end < calls.size() && end - index < options.maxParallelReads()) {
                    Tool next = tools.find(calls.get(end).name()).orElse(null);
                    if (next == null || !next.isParallelSafeRead()) break;
                    end++;
                }
                if (!executeReadBatch(calls.subList(index, end), transcript, options, observer, iteration)) return false;
                index = end;
            } else {
                notifySafely(() -> observer.onToolStart(iteration, call));
                if (cancelled(options)) return false;
                ToolResult result = executeTool(call, target, options.maxToolOutputChars());
                recordResult(call, result, transcript, observer, iteration);
                if (result.interrupted()) return false;
                index++;
            }
        }
        return !cancelled(options);
    }

    private boolean executeReadBatch(List<ToolCall> calls, List<ChatMessage> transcript, AgentRunOptions options,
                                     AgentListener observer, int iteration) throws Exception {
        var executor = Executors.newFixedThreadPool(calls.size(), Thread.ofVirtual().name("harness-read-", 0).factory());
        List<Future<ToolResult>> pending = new ArrayList<>();
        try {
            for (ToolCall call : calls) {
                if (cancelled(options)) return false;
                notifySafely(() -> observer.onToolStart(iteration, call));
                if (cancelled(options)) return false;
                Tool target = tools.find(call.name()).orElseThrow();
                pending.add(executor.submit(() -> executeTool(call, target, options.maxToolOutputChars())));
            }
            // 按调用顺序发布结果，使持久化的部分检查点保持确定性。
            for (int index = 0; index < calls.size(); index++) {
                ToolResult result = awaitRead(pending.get(index), options);
                if (result == null) return false;
                recordResult(calls.get(index), result, transcript, observer, iteration);
                if (result.interrupted()) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return !cancelled(options);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            for (Future<ToolResult> future : pending) if (!future.isDone()) future.cancel(true);
            // close() 会无限等待不守约的扩展，取消操作不能这样等待。
            // 虚拟读取工作线程是守护线程；协作式工具在中断时结束。
            executor.shutdownNow();
        }
    }

    private static ToolResult awaitRead(Future<ToolResult> future, AgentRunOptions options) throws Exception {
        while (!cancelled(options)) {
            try {
                return future.get(50, TimeUnit.MILLISECONDS);
            } catch (TimeoutException waiting) {
                // 即使当前读取仍阻塞，也轮询用户取消请求。
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof Error error) throw error;
                if (failed.getCause() instanceof Exception cause) throw cause;
                throw new IllegalStateException("并行读取失败");
            }
        }
        return null;
    }

    private static boolean cancelled(AgentRunOptions options) {
        return Thread.currentThread().isInterrupted() || options.cancelled().getAsBoolean();
    }

    private ToolResult executeTool(ToolCall call, Tool target, int limit) {
        boolean failed = target == null;
        boolean interrupted = false;
        String output;
        if (target == null) {
            output = "工具不可用：" + call.name();
        } else {
            try {
                output = Objects.requireNonNullElse(target.execute(call.argumentsJson()), "");
                interrupted = Thread.currentThread().isInterrupted();
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                interrupted = true;
                failed = true;
                output = "工具执行已中断，实际影响未知。重试前请检查当前状态。";
            } catch (Exception toolFailure) {
                failed = true;
                String reason = toolFailure.getMessage();
                output = "工具失败：" + (reason == null || reason.isBlank() ? toolFailure.getClass().getSimpleName() : reason);
            }
        }
        try { output = outputStore.store(call.id(), output, limit); }
        catch (Exception archiveFailure) {
            throw new IllegalStateException("工具结果存档失败；原始结果未能持久化，请检查本地目录权限与容量", archiveFailure);
        }
        return new ToolResult(output, failed,
                interrupted || Thread.currentThread().isInterrupted());
    }

    private void recordResult(ToolCall call, ToolResult result, List<ChatMessage> transcript,
                              AgentListener observer, int iteration) {
        transcript.add(ChatMessage.toolResult(call, result.output()));
        observer.onCheckpoint(List.copyOf(transcript));
        notifySafely(() -> observer.onToolResult(iteration, call, result.output(), result.failed()));
    }

    private record ToolResult(String output, boolean failed, boolean interrupted) {}

    private static List<ChatMessage> repairInterruptedTools(List<ChatMessage> history) {
        ToolHistory.validate(history, true);
        List<ChatMessage> repaired = new ArrayList<>();
        for (int i = 0; i < history.size(); i++) {
            ChatMessage message = history.get(i);
            repaired.add(message);
            if (message.toolCalls().isEmpty()) continue;
            var results = new java.util.LinkedHashMap<String, ChatMessage>();
            while (i + 1 < history.size() && history.get(i + 1).role() == ChatMessage.Role.TOOL) {
                ChatMessage result = history.get(++i);
                results.put(result.toolCallId(), result);
            }
            for (ToolCall call : message.toolCalls()) {
                repaired.add(results.getOrDefault(call.id(), ChatMessage.toolResult(call,
                        "保存持久结果之前操作已中断，实际影响未知。重试此操作前请检查当前状态。")));
            }
        }
        return repaired;
    }
}

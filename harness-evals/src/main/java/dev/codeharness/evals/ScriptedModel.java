package dev.codeharness.evals;

import dev.codeharness.core.model.*;
import java.util.*;
import java.util.function.Consumer;

/** 实现核心 SPI 的确定性模型；脚本耗尽时立即失败，避免伪装成功。 */
public final class ScriptedModel implements ChatModel {
    private final Queue<ChatResponse> responses;
    private final Consumer<ChatRequest> inspect;
    public ScriptedModel(List<ChatResponse> responses, Consumer<ChatRequest> inspect) {
        this.responses = new ArrayDeque<>(responses);
        this.inspect = inspect;
    }
    public ScriptedModel(ChatResponse... responses) { this(List.of(responses), ignored -> {}); }
    @Override public ChatResponse complete(ChatRequest request) {
        inspect.accept(request);
        ChatResponse next = responses.poll();
        if (next == null) throw new IllegalStateException("假模型脚本已耗尽");
        return next;
    }
    public static ChatResponse call(String id, String name, String arguments) {
        return new ChatResponse("", List.of(new ToolCall(id, name, arguments)), null, FinishReason.TOOL_CALLS);
    }
}

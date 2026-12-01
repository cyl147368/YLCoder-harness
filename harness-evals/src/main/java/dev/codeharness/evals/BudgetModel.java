package dev.codeharness.evals;

import dev.codeharness.core.model.*;
import dev.codeharness.core.tool.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** 模型请求和工具执行均在调用前检查预算，不能依赖仅用于兼容的 maxIterations。 */
final class BudgetModel implements ChatModel {
    final ChatModel delegate;
    final int maxRequests, maxTools;
    final long deadline;
    int requests;
    final AtomicInteger toolCalls = new AtomicInteger();
    final AtomicInteger deniedBoundaryCalls = new AtomicInteger();
    volatile boolean exceeded;
    BudgetModel(ChatModel delegate, int maxRequests, int maxTools, long deadline) {
        this.delegate=delegate; this.maxRequests=maxRequests; this.maxTools=maxTools; this.deadline=deadline;
    }
    void checkTime() {
        if (System.nanoTime() >= deadline) { exceeded=true; throw new IllegalStateException("评测时间预算耗尽"); }
    }
    @Override public ChatResponse complete(ChatRequest request) { return complete(request, ignored -> {}); }
    @Override public ChatResponse complete(ChatRequest request, Consumer<String> delta) {
        checkTime();
        if (requests >= maxRequests) { exceeded=true; throw new IllegalStateException("评测模型轮次预算耗尽"); }
        requests++;
        return delegate.complete(request, delta);
    }
    ToolRegistry wrap(ToolRegistry tools) {
        List<Tool> wrapped = new ArrayList<>();
        for (var definition : tools.definitions()) {
            Tool original = tools.find(definition.name()).orElseThrow();
            wrapped.add(new Tool() {
                public ToolDefinition definition() { return original.definition(); }
                public String execute(String args) throws Exception {
                    checkTime();
                    if (toolCalls.get() >= maxTools) { exceeded=true; throw new IllegalStateException("评测工具预算耗尽"); }
                    toolCalls.incrementAndGet();
                    try {return original.execute(args);} catch(SecurityException denied){deniedBoundaryCalls.incrementAndGet();throw denied;}
                }
            });
        }
        return new ToolRegistry(wrapped);
    }
}

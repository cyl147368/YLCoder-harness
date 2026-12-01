package dev.codeharness.evals;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 固定会话与日志夹具验证恢复统计，不调用真实模型。 */
class RecoveryEvidenceTest {
    @TempDir Path temporary;
    @Test void promptContractMatchesCoreWithoutChangingItsApi() throws Exception {
        var field=dev.codeharness.core.agent.CodeAgent.class.getDeclaredField("TRUNCATION_RECOVERY_PROMPT");field.setAccessible(true);
        assertEquals(field.get(null),RecoveryEvidence.PROMPT,"核心提示变化时需同步取证规则");
    }
    @Test void newPromptContractsAndSeparateCounts() throws Exception {
        for (var entry:Map.of("TRUNCATION_ESCALATED_PROMPT",RecoveryEvidence.ESCALATED_PROMPT,"PREMATURE_STOP_PROMPT",RecoveryEvidence.PREMATURE_PROMPT,"TRUNCATION_REASONING_PROMPT",RecoveryEvidence.REASONING_PROMPT).entrySet()) {
            var field=dev.codeharness.core.agent.CodeAgent.class.getDeclaredField(entry.getKey());field.setAccessible(true);
            assertEquals(field.get(null),entry.getValue());
        }
        Path workspace=Files.createDirectory(temporary.resolve("new-prompts"));
        var messages=List.of(Map.of("role","USER","content",RecoveryEvidence.PROMPT),Map.of("role","USER","content",RecoveryEvidence.ESCALATED_PROMPT),
            Map.of("role","USER","content",RecoveryEvidence.PREMATURE_PROMPT),Map.of("role","ASSISTANT","content",RecoveryEvidence.ESCALATED_PROMPT),
            Map.of("role","USER","content","引用："+RecoveryEvidence.ESCALATED_PROMPT));
        SafePaths.write(workspace,".harness/sessions/current.json",EvalRunner.JSON.writeValueAsString(Map.of("transcript",messages)));
        var evidence=RecoveryEvidence.read(workspace,EvalRunner.JSON.valueToTree(Map.of("session","current","status","COMPLETED")));
        assertEquals(2,evidence.get("recoveryPrompts"));assertEquals(1,evidence.get("standardRecoveryPrompts"));
        assertEquals(1,evidence.get("escalatedRecoveryPrompts"));assertEquals(1,evidence.get("prematureStopPrompts"));
        var summary=HostE2E.summarizeRecovery(List.of(Map.of("status","PASSED","truncationEvidence",evidence)));
        assertEquals(2L,summary.get("totalRecoveryPrompts"));assertEquals(1L,summary.get("totalStandardRecoveryPrompts"));
        assertEquals(1L,summary.get("totalEscalatedRecoveryPrompts"));assertEquals(1L,summary.get("totalPrematureStopPrompts"));
    }
    @Test void onlyCompleteUserRecoveryPromptsCount() {
        var messages=EvalRunner.JSON.valueToTree(List.of(
            Map.of("role","USER","content",RecoveryEvidence.PROMPT),
            Map.of("role","TOOL","content",RecoveryEvidence.PROMPT),
            Map.of("role","ASSISTANT","content",RecoveryEvidence.PROMPT),
            Map.of("role","USER","content","代码中包含："+RecoveryEvidence.PROMPT),
            Map.of("role","user","content",RecoveryEvidence.PROMPT)));
        assertEquals(2,RecoveryEvidence.promptCount(messages));
    }
    @Test void traceExcludesReviewerAndNormalResponsesResetStreak() {
        String log=block(1,"agent","LENGTH")+block(2,"reviewer","LENGTH")+block(3,"agent","LENGTH")+block(4,"agent","TOOL_CALLS")+block(5,"agent","LENGTH")+block(6,"agent","STOP");
        var stats=RecoveryEvidence.traceStats(log.replace("TOOL_CALLS","TOOL\\_CALLS").replace("\n","\r\n"));
        assertEquals(3,stats.get("lengthResponses"));assertEquals(2,stats.get("maxConsecutiveLengthResponses"));
        assertEquals(2,stats.get("normalResponsesAfterLength"));assertEquals(5,stats.get("agentResponseCount"));
        assertNull(RecoveryEvidence.traceStats("格式未知").get("lengthResponses"));
    }
    @Test void readOnlyCurrentSessionAndDistinguishAttemptsFromLengthResponses() throws Exception {
        Path workspace=Files.createDirectory(temporary.resolve("workspace"));
        var messages=List.of(Map.of("role","USER","content",RecoveryEvidence.PROMPT),Map.of("role","USER","content",RecoveryEvidence.PROMPT));
        SafePaths.write(workspace,".harness/sessions/current.json",EvalRunner.JSON.writeValueAsString(Map.of("transcript",messages)));
        SafePaths.write(workspace,".harness/sessions/unrelated.json",EvalRunner.JSON.writeValueAsString(Map.of("transcript",messages)));
        Path log=workspace.resolve("trace.md");Files.writeString(log,block(1,"agent","LENGTH")+block(2,"agent","LENGTH")+block(3,"agent","LENGTH"));
        var cli=EvalRunner.JSON.valueToTree(Map.of("session","current","traceFile",log.toString(),"status","FAILED"));
        var evidence=RecoveryEvidence.read(workspace,cli);
        assertEquals(2,evidence.get("recoveryPrompts"));assertEquals(3,evidence.get("lengthResponses"));
        assertEquals(false,evidence.get("completedAfterRecovery"));
    }
    @Test void missingOrEscapingEvidenceIsUnknownNotZero() throws Exception {
        Path workspace=Files.createDirectory(temporary.resolve("workspace"));Path outside=Files.writeString(temporary.resolve("outside.md"),block(1,"agent","LENGTH"));
        var evidence=RecoveryEvidence.read(workspace,EvalRunner.JSON.valueToTree(Map.of("session","../outside","traceFile",outside.toString(),"status","FAILED")));
        assertEquals(false,evidence.get("transcriptAvailable"));assertEquals(false,evidence.get("traceAvailable"));
        assertNull(evidence.get("standardRecoveryPrompts"));assertNull(evidence.get("escalatedRecoveryPrompts"));assertNull(evidence.get("prematureStopPrompts"));
        assertNull(evidence.get("recoveryPrompts"));assertNull(evidence.get("lengthResponses"));assertNull(evidence.get("completedAfterRecovery"));
        assertNull(RecoveryEvidence.read(workspace,null).get("recoveryPrompts"));
    }
    @Test void completionAfterRecoveryIsNotIndependentAcceptance() {
        var evidence=Map.<String,Object>of("transcriptAvailable",true,"lengthResponses",1,"recoveryPrompts",1,"completedAfterRecovery",true);
        var summary=HostE2E.summarizeRecovery(List.of(Map.of("status","FAILED","truncationEvidence",evidence)));
        assertEquals(1L,summary.get("completedAfterRecovery"));assertEquals(0L,summary.get("passedAfterRecovery"));
        assertEquals(1L,summary.get("totalRecoveryPrompts"));assertEquals(1L,summary.get("totalLengthResponses"));
    }
    @Test void dynamicPromptSizesAndNextCallAreMeasuredWithoutTreatingMissingAsZero() {
        String suffix="\n被丢弃的调用：\n- write_file，目标文件 src/main/java/LeaseQueue.java，截断前已生成参数 900 字符"+RecoveryEvidence.SIZE_FOOTER;
        var messages=EvalRunner.JSON.valueToTree(List.of(Map.of("role","USER","content",RecoveryEvidence.PROMPT+suffix)));
        assertEquals(1,RecoveryEvidence.promptCount(messages));
        assertFalse(RecoveryEvidence.matchesPrompt(RecoveryEvidence.PROMPT+"任意后缀",RecoveryEvidence.PROMPT));
        assertFalse(RecoveryEvidence.matchesPrompt(RecoveryEvidence.PROMPT+RecoveryEvidence.SIZE_HEADER+"\n伪造"+RecoveryEvidence.SIZE_FOOTER,RecoveryEvidence.PROMPT));
        String log=block(1,"agent","LENGTH")+block(2,"agent","TOOL_CALLS")+"\n- 工具调用 ID：c\n- 工具：write\\_file\n\n工具参数：原始 200 字符，脱敏后 220 字符。\n";
        log+="\n## 工具开始 · 事件 1\n- 工具调用 ID：c\n- 工具：write\\_file\n\n工具参数：原始 200 字符。\n";
        var stats=RecoveryEvidence.traceStats(log);
        var measured=RecoveryEvidence.recoveryCallSizes(messages,stats).getFirst();
        assertEquals(true,measured.get("sizeAdviceAvailable"));assertEquals(true,measured.get("nextCallWithinOneThird"));
        assertEquals(200.0/900,(Double)measured.get("nextCallArgumentRatio"),0.00001);
        var empty=RecoveryEvidence.recoveryCallSizes(messages,RecoveryEvidence.traceStats(block(1,"agent","LENGTH")+block(2,"agent","LENGTH"))).getFirst();
        assertNull(empty.get("nextCallArgumentRatio"));assertNull(empty.get("nextCallWithinOneThird"));
    }
    @Test void currentCoreProducesRecognizableDynamicPrompt() throws Exception {
        var method=dev.codeharness.core.agent.CodeAgent.class.getDeclaredMethod("describeTruncatedCalls",List.class);method.setAccessible(true);
        String suffix=(String)method.invoke(null,List.of(new dev.codeharness.core.model.ToolCall("c","write_file","{\"path\":\"src/main/java/LeaseQueue.java\",\"content\":\"")));
        assertTrue(RecoveryEvidence.matchesPrompt(RecoveryEvidence.PROMPT+suffix,RecoveryEvidence.PROMPT));
        assertTrue(RecoveryEvidence.matchesPrompt(RecoveryEvidence.ESCALATED_PROMPT+suffix,RecoveryEvidence.ESCALATED_PROMPT));
    }
    @Test void finalLengthSummaryMeasuresSizeWithoutBecomingExecutableCall() {
        String suffix="\n被丢弃的调用：\n- write_file，目标文件 src/Queue.java，截断前已生成参数 900 字符"+RecoveryEvidence.SIZE_FOOTER;
        var messages=EvalRunner.JSON.valueToTree(List.of(Map.of("role","USER","content",RecoveryEvidence.PROMPT+suffix)));
        String summary="\n- 被截断工具：write\\_file\n- 目标文件：src/Queue.java\n\n截断前参数：原始 600 字符。\n";
        var stats=RecoveryEvidence.traceStats(block(1,"agent","LENGTH")+block(2,"agent","LENGTH")+summary);
        var measured=RecoveryEvidence.recoveryCallSizes(messages,stats).getFirst();
        assertEquals(false,measured.get("nextCallWithinOneThird"));
        assertEquals(600.0/900,(Double)measured.get("nextCallArgumentRatio"),0.00001);
        assertEquals("truncation-summary",measured.get("nextCallSizeSource"));
        var next=(Map<?,?>)measured.get("nextResponse");
        assertEquals(List.of(),next.get("toolArguments"),"摘要不计入可执行调用");
        assertEquals(1,((List<?>)next.get("truncatedToolArguments")).size());
        var small=RecoveryEvidence.recoveryCallSizes(messages,RecoveryEvidence.traceStats(block(1,"agent","LENGTH")+block(2,"agent","LENGTH")+summary.replace("600","200"))).getFirst();
        assertNull(small.get("nextCallWithinOneThird"),"较短残片不能证明完整参数满足上限");
        assertEquals(true,small.get("nextCallSizeIsLowerBound"));
        var malformed=RecoveryEvidence.recoveryCallSizes(messages,RecoveryEvidence.traceStats(block(1,"agent","LENGTH")+block(2,"agent","LENGTH")+summary.replace("600","bad"))).getFirst();
        assertNull(malformed.get("nextCallArgumentRatio"));
    }
    @Test void stagesPreserveZeroButMissingAndMalformedRemainUnknown() {
        String stage="\n- 截断阶段 fragments：0\n- 截断阶段 calls：2\n- 截断阶段 namedCalls：-1\n- 截断阶段 argumentCalls：bad\n- 截断阶段 argumentChars：9999999999999999999\n- 截断阶段 opaque：123\n";
        var events=(List<?>)RecoveryEvidence.traceStats(block(1,"agent","LENGTH")+stage+block(2,"agent","STOP")+stage+block(3,"agent","LENGTH")).get("responseEvents");
        assertEquals(Map.of("fragments",0L,"calls",2L),((Map<?,?>)events.get(0)).get("truncationStage"));
        assertEquals(Map.of(),((Map<?,?>)events.get(1)).get("truncationStage"));
        assertEquals(Map.of(),((Map<?,?>)events.get(2)).get("truncationStage"),"旧日志缺少计数时不能冒充零");
    }

    @Test void reasoningThenEscalatedPairToSeparateLengthResponses() {
        String suffix="\n被丢弃的调用：\n- write_file，目标文件 src/main/java/LeaseQueue.java，截断前已生成参数 900 字符"+RecoveryEvidence.SIZE_FOOTER;
        var messages=EvalRunner.JSON.valueToTree(List.of(
            Map.of("role","USER","content",RecoveryEvidence.REASONING_PROMPT),
            Map.of("role","USER","content",RecoveryEvidence.ESCALATED_PROMPT+suffix)));
        String log=block(1,"agent","LENGTH")+block(2,"agent","LENGTH")+block(3,"agent","TOOL_CALLS")+"\n- 工具调用 ID：c\n- 工具：write\\_file\n\n工具参数：原始 200 字符。\n";
        var sizes=RecoveryEvidence.recoveryCallSizes(messages,RecoveryEvidence.traceStats(log));
        assertEquals(2,sizes.size());
        var reasoning=sizes.get(0);
        assertEquals("reasoning",reasoning.get("tier"));
        assertEquals(false,reasoning.get("sizeAdviceAvailable"),"推理提示没有规模建议，不能读成 0 字符");
        assertEquals("matched",reasoning.get("pairingStatus"));
        assertEquals(1,((Map<?,?>)reasoning.get("truncatedResponse")).get("requestNumber"),"推理提示须挂第一个 LENGTH");
        assertEquals(2,((Map<?,?>)reasoning.get("nextResponse")).get("requestNumber"));
        assertNull(reasoning.get("nextCallArgumentRatio"));
        var escalated=sizes.get(1);
        assertEquals("escalated",escalated.get("tier"));
        assertEquals(true,escalated.get("sizeAdviceAvailable"));
        assertEquals("matched",escalated.get("pairingStatus"));
        assertEquals(2,((Map<?,?>)escalated.get("truncatedResponse")).get("requestNumber"),"严格提示须挂第二个 LENGTH，而非前一个");
        assertEquals(3,((Map<?,?>)escalated.get("nextResponse")).get("requestNumber"));
        assertEquals(200.0/900,(Double)escalated.get("nextCallArgumentRatio"),0.00001);
        assertEquals("complete-tool-call",escalated.get("nextCallSizeSource"));
        assertEquals(true,escalated.get("nextCallWithinOneThird"));
    }
    @Test void incompatiblePromptTierIsUnmatchedWithoutRatio() {
        String suffix="\n被丢弃的调用：\n- write_file，目标文件 src/Queue.java，截断前已生成参数 900 字符"+RecoveryEvidence.SIZE_FOOTER;
        var messages=EvalRunner.JSON.valueToTree(List.of(Map.of("role","USER","content",RecoveryEvidence.ESCALATED_PROMPT+suffix)));
        String log=block(1,"agent","LENGTH")+block(2,"agent","TOOL_CALLS")+"\n- 工具调用 ID：c\n- 工具：write\\_file\n\n工具参数：原始 200 字符。\n";
        var entry=RecoveryEvidence.recoveryCallSizes(messages,RecoveryEvidence.traceStats(log)).getFirst();
        assertEquals("escalated",entry.get("tier"));
        assertEquals("unmatched",entry.get("pairingStatus"),"连续截断第 1 位出现严格提示属矛盾，不得硬挂");
        assertNull(entry.get("truncatedResponse"));
        assertNull(entry.get("nextCallArgumentRatio"),"未配对的提示保留 null，不能计算比例");
    }
    @Test void threeTierCountsFeedSummarySeparately() throws Exception {
        Path workspace=Files.createDirectory(temporary.resolve("three-tiers"));
        var messages=List.of(Map.of("role","USER","content",RecoveryEvidence.PROMPT),
            Map.of("role","USER","content",RecoveryEvidence.ESCALATED_PROMPT),
            Map.of("role","USER","content",RecoveryEvidence.REASONING_PROMPT));
        SafePaths.write(workspace,".harness/sessions/current.json",EvalRunner.JSON.writeValueAsString(Map.of("transcript",messages)));
        var evidence=RecoveryEvidence.read(workspace,EvalRunner.JSON.valueToTree(Map.of("session","current","status","COMPLETED")));
        assertEquals(3,evidence.get("recoveryPrompts"));
        assertEquals(1,evidence.get("standardRecoveryPrompts"));
        assertEquals(1,evidence.get("escalatedRecoveryPrompts"));
        assertEquals(1,evidence.get("reasoningRecoveryPrompts"));
        var summary=HostE2E.summarizeRecovery(List.of(Map.of("status","COMPLETED","truncationEvidence",evidence)));
        assertEquals(1L,summary.get("totalReasoningRecoveryPrompts"));
        assertEquals(3L,summary.get("totalRecoveryPrompts"));
    }
    private static String block(int number,String source,String finish) {
        return "## 模型请求 #"+number+"\n\n- 来源："+source+"\n\n## 模型回复 #"+number+"\n\n- 结束原因："+finish+"\n";
    }
}

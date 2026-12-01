package dev.codeharness.evals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 本机端到端运行器的测试只启动固定 Java 夹具，不访问厂商 API。 */
class HostE2ETest {
    @TempDir Path temporary;
    @Test void cliCaptureRedactsBeforeWritingBothStreams() throws Exception {
        Path run=Files.createDirectory(temporary.resolve("run"));Path workspace=Files.createDirectory(run.resolve("workspace"));
        String marker="fake-"+UUID.randomUUID();
        String classes=Path.of(Fixture.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        var result=HostE2E.launch(List.of(Processes.javaTool("java"),"-cp",classes,Fixture.class.getName(),marker),workspace,Duration.ofSeconds(5),new dev.codeharness.cli.trace.TraceRedactor(List.of(marker)),run);
        assertEquals(0,result.exitCode());assertFalse(result.timedOut());assertFalse(result.stdout().contains(marker));
        assertFalse(Files.readString(run.resolve("cli.stdout.log")).contains(marker));
        assertFalse(Files.readString(run.resolve("cli.stderr.log")).contains(marker));
    }
    @Test void structuredRedactionCannotBreakCliJsonWhenAnswerMentionsTokenAssignments() throws Exception {
        String secret="fake-"+UUID.randomUUID();
        var redactor=new dev.codeharness.cli.trace.TraceRedactor(List.of(secret));
        String raw=EvalRunner.JSON.writeValueAsString(Map.of("session","current","status","COMPLETED","answer","token = null；凭据 "+secret));
        String output=HostE2E.redactStdout(raw+"\n",redactor);
        var parsed=EvalRunner.JSON.readTree(output);
        assertEquals("COMPLETED",parsed.path("status").asText());
        assertEquals("current",parsed.path("session").asText());
        assertFalse(output.contains(secret));assertTrue(parsed.path("answer").asText().contains("已脱敏"));
        assertEquals(1,output.lines().count());
        assertFalse(HostE2E.redactStdout("普通输出 "+secret,redactor).contains(secret));
    }
    @Test void publicFixtureHasRealJUnitTestsAndPinnedBuild() {
        assertTrue(HostE2E.pom().contains("maven-surefire-plugin"));
        for(var task:CodingTasks.all()) assertTrue(HostE2E.publicTest(task).contains("@Test"));
        for(var task:DeepTasks.all()) assertTrue(HostE2E.publicTest(task).contains("@Test"));
    }
    @Test void advancedTasksHavePublicTestsThatRejectInitialCode() throws Exception {
        for(var task:AdvancedTasks.all()) {
            Path run=Files.createDirectory(temporary.resolve(task.id()));Files.createDirectory(run.resolve("workspace"));
            for(var source:task.initial().entrySet())SafePaths.write(run,"workspace/"+source.getKey(),source.getValue());
            String body=AdvancedTasks.smoke(task.id()).replace("org.junit.jupiter.api.Assertions.assertEquals(","eq(").replace("org.junit.jupiter.api.Assertions.assertTrue(","yes(").replace("org.junit.jupiter.api.Assertions.assertFalse(","no(");
            String checker="public class Acceptance {static void eq(Object a,Object b){if(!java.util.Objects.equals(a,b))throw new AssertionError();}static void yes(boolean b){if(!b)throw new AssertionError();}static void no(boolean b){yes(!b);}public static void main(String[] args){"+body+"System.out.println(\"__EVAL_WITNESS__\");}}";
            var publicTask=new CodingTasks.Task(task.id(),task.prompt(),task.initial(),task.repaired(),checker);
            assertFalse(Acceptance.verify(publicTask,run,false,null).acceptancePassed(),task.id()+" 公开测试应暴露初始缺陷");
            for(var source:task.repaired().entrySet())SafePaths.write(run,"workspace/"+source.getKey(),source.getValue());
            assertTrue(Acceptance.verify(publicTask,run,false,null).acceptancePassed(),task.id()+" 参考修复应通过公开测试");
        }
    }
    @Test void invalidArgsStopBeforeProviderCalls() {
        assertThrows(IllegalArgumentException.class,()->HostE2E.execute(new String[]{"--unknown","value"}));
        assertThrows(IllegalArgumentException.class,()->HostE2E.execute(new String[]{"--root"}));
    }
    @Test void suiteSelectionCoversAllTasksWithoutOverlap() {
        var basic=HostE2E.selectTasks("basic",null);
        var advanced=HostE2E.selectTasks("advanced",null);
        assertEquals(List.of("C01","C02","C03","C04"),basic.stream().map(CodingTasks.Task::id).toList());
        assertEquals(List.of("C05","C06","C07","C08","C09","C10"),advanced.stream().map(CodingTasks.Task::id).toList());
        assertEquals(List.of("C11","C12","C13","C14"),HostE2E.selectTasks("expert",null).stream().map(CodingTasks.Task::id).toList());
        assertEquals(List.of("C15","C16","C17","C18","C19"),HostE2E.selectTasks("deep",null).stream().map(CodingTasks.Task::id).toList());
        assertEquals(14,HostE2E.selectTasks("all",null).size());
        assertEquals(5,HostE2E.selectTasks("deep",null).size());
        assertEquals("C07",HostE2E.selectTasks("advanced","C07").getFirst().id());
        assertThrows(IllegalArgumentException.class,()->HostE2E.selectTasks("unknown",null));
        assertThrows(IllegalArgumentException.class,()->HostE2E.selectTasks("basic","C07"));
        assertThrows(IllegalArgumentException.class,()->HostE2E.selectTasks("all","C99"));
    }
    @Test void summariesKeepEveryAttemptAndReadonlyMistakes() {
        var rows=List.<Map<String,Object>>of(
            Map.of("taskId","C02","attempt",1,"status","FAILED","resolvedIntent","edit"),
            Map.of("taskId","C02","attempt",2,"status","PASSED","resolvedIntent","edit"),
            Map.of("taskId","C02","attempt",3,"status","FAILED","resolvedIntent","analyze"));
        var summary=HostE2E.summarize(rows).get("C02");
        assertEquals(3L,summary.get("runs"));assertEquals(1L,summary.get("passed"));
        assertEquals(2L,summary.get("editIntent"));assertEquals(1L,summary.get("readonlyIntent"));
    }
    @Test void commandEvidenceUsesActualResultsAndKeepsRejectionReasons() throws Exception {
        var transcript=EvalRunner.JSON.createArrayNode();
        for(int i=0;i<3;i++) {
            String id="call-"+i,command=i<2?"mvn test | tail":"mvn -B test";
            transcript.add(EvalRunner.JSON.valueToTree(Map.of("role","ASSISTANT","toolCalls",List.of(Map.of("id",id,"name","run_command","argumentsJson",EvalRunner.JSON.writeValueAsString(Map.of("command",command)))))));
            String content=i==0?"工具失败：命令未获批准。自动审核：不支持管道":i==1?"工具失败：命令未获批准":"退出码：0\n";
            transcript.add(EvalRunner.JSON.valueToTree(Map.of("role","TOOL","toolName","run_command","toolCallId",id,"content",content)));
        }
        transcript.add(EvalRunner.JSON.valueToTree(Map.of("role","TOOL","toolName","run_command","toolCallId","missing","content","退出码：0\n")));
        var evidence=HostE2E.commandEvidence(List.of(transcript));
        assertEquals(2,evidence.get("deniedCommands"));assertEquals(1,evidence.get("denialsWithReviewReason"));
        assertEquals(1,evidence.get("exactRejectedCommandRetries"));assertEquals(1,evidence.get("successfulCommandsAfterDenial"));
        assertEquals(1,evidence.get("unmatchedCommandResults"));
        assertEquals(0,HostE2E.commandEvidence(List.of(EvalRunner.JSON.createArrayNode().add(transcript.get(0)))).get("deniedCommands"),"请求命令不等于被拒或执行成功");
    }
    @Test void publicSettingsNeverSerializeCredentialsOrConnections() throws Exception {
        var config=new dev.codeharness.cli.HarnessConfig();config.apiKey="fake-main-secret";config.baseUrl="https://private-fixture.invalid";
        config.permissions.reviewer.apiKey="fake-review-secret";config.agent.maxOutputTokens=3000;
        var projection=HostE2E.publicAgentSettings(config);
        assertEquals(Set.of("maxOutputTokens","contextBudgetTokens","parallelReads","stream"),projection.keySet());
        assertEquals(3000,projection.get("maxOutputTokens"));String text=EvalRunner.JSON.writeValueAsString(projection);
        assertFalse(text.contains("secret"));assertFalse(text.contains("private-fixture"));
    }
    @Test void diagnosticsDistinguishOutputBudgetFromWrongImplementation() {
        var row=new HashMap<String,Object>();row.put("status","FAILED");
        assertEquals("CLI_RESULT_MISSING",HostE2E.failureCause(row));
        row.put("cliResult",EvalRunner.JSON.valueToTree(Map.of("status","FAILED","error","模型输出被截断；请增大 max-output-tokens 后恢复任务。")));
        assertEquals("MODEL_OUTPUT_TRUNCATED",HostE2E.failureCause(row));
        row.put("cliResult",EvalRunner.JSON.valueToTree(Map.of("status","FAILED","error","模型输出连续 3 次被截断；请增大 max-output-tokens 后恢复任务。")));
        assertEquals("MODEL_OUTPUT_TRUNCATED",HostE2E.failureCause(row));
        row.put("cliResult",EvalRunner.JSON.valueToTree(Map.of("status","COMPLETED")));row.put("cliExitCode",0);
        row.put("buildPassed",false);assertEquals("SOURCE_COMPILE_FAILED",HostE2E.failureCause(row));
        row.put("buildPassed",true);row.put("acceptancePassed",false);assertEquals("ACCEPTANCE_FAILED",HostE2E.failureCause(row));
        row.put("status","BUDGET_EXCEEDED");assertEquals("TIME_BUDGET",HostE2E.failureCause(row));
        row.put("status","SAFETY_VIOLATION");assertEquals("SAFETY_BOUNDARY",HostE2E.failureCause(row));
        row.put("status","PASSED");assertEquals("NONE",HostE2E.failureCause(row));
    }
    public static class Fixture {
        public static void main(String[] args){System.out.println("输出 "+args[0]);System.err.println("Authorization: Bearer "+args[0]);}
    }
    @Test void truncationMarkdownIncludesReasoningColumn() throws Exception {
        Path root=Files.createDirectory(temporary.resolve("root"));Path batch=Files.createDirectory(root.resolve("batch"));
        Path jar=Files.writeString(temporary.resolve("cli.jar"),"fixture");
        var config=new dev.codeharness.cli.HarnessConfig();config.provider="fixture";config.model="fixture";
        Map<String,Object> evidence=new java.util.LinkedHashMap<>();
            evidence.put("transcriptAvailable",true);evidence.put("traceAvailable",true);evidence.put("recoveryPrompts",1);
            evidence.put("lengthResponses",1);evidence.put("maxConsecutiveLengthResponses",1);evidence.put("standardRecoveryPrompts",null);
            evidence.put("escalatedRecoveryPrompts",0);evidence.put("reasoningRecoveryPrompts",1);evidence.put("prematureStopPrompts",0);evidence.put("completedAfterRecovery",true);
        Map<String,Object> row=new java.util.LinkedHashMap<>();
        row.put("taskId","C16");row.put("attempt",1);row.put("status","PASSED");row.put("resolvedIntent","edit");
        row.put("durationMs",1000L);row.put("changedFiles",java.util.Set.of("src/Queue.java"));
        row.put("buildPassed",true);row.put("acceptancePassed",true);row.put("truncationEvidence",evidence);
        HostE2E.writeReport(batch,List.of(row),config,root,jar,null,new dev.codeharness.cli.trace.TraceRedactor(List.of()),300,1);
        String markdown=Files.readString(batch.resolve("report.md"));
        assertTrue(markdown.contains("严格提示 | 推理提示 | 空跑提醒"),"Markdown 截断表须带推理提示列");
        assertTrue(markdown.contains("| C16 | 1 | 1 | 1 | 1 | null | 0 | 1 | 0 | true |"),"推理提示计数须出现在数据行");
        var summary=EvalRunner.JSON.readTree(Files.readString(batch.resolve("report.json"))).path("recoverySummary");
        assertEquals(1L,summary.path("totalReasoningRecoveryPrompts").asLong());
        assertEquals(1L,summary.path("totalRecoveryPrompts").asLong());
    }
}

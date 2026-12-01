package dev.codeharness.evals;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

/** 全部用例均离线运行；同时使用错误源码证明验收确实能拒绝失败。 */
class LayerOneTest {
    @TempDir Path temporary;
    @ParameterizedTest(name="框架回归 {0}")
    @ValueSource(strings={"F01","F02","F03","F04","F05","F06","F07","F08"})
    void frameworkCases(String id) throws Exception {FrameworkSuite.check(id,Files.createDirectory(temporary.resolve(id)));}

    @ParameterizedTest(name="代码任务 {0} 的正反验收对照")
    @ValueSource(strings={"C01","C02","C03","C04","C05","C06","C07","C08","C09","C10","C11","C12","C13","C14"})
    void acceptanceRejectsBrokenAndAcceptsRepair(String id) throws Exception {
        var task=CodingTasks.all().stream().filter(t->t.id().equals(id)).findFirst().orElseThrow();
        Path run=Files.createDirectory(temporary.resolve(id)); Path workspace=Files.createDirectory(run.resolve("workspace"));
        SafePaths.write(run,"workspace/pom.xml",CodingTasks.POM);
        for(var entry:task.initial().entrySet()) SafePaths.write(run,"workspace/"+entry.getKey(),entry.getValue());
        assertFalse(Acceptance.verify(task,run,false,null).acceptancePassed(),"错误源码不能通过验收");
        for(var entry:task.repaired().entrySet()) SafePaths.write(run,"workspace/"+entry.getKey(),entry.getValue());
        var verdict=Acceptance.verify(task,run,false,null);
        assertTrue(verdict.buildPassed(),id+" 参考修复必须编译通过"); assertTrue(verdict.acceptancePassed(),id+" 参考修复必须通过行为验收");
        assertTrue(Acceptance.intact(task,workspace));
        SafePaths.write(run,"workspace/pom.xml","被修改");
        assertFalse(Acceptance.intact(task,workspace),"不能修改受保护构建文件");
    }
    @Test void reportsContainReproducibleEvidence() throws Exception {
        var options=new EvalRunner.Options(temporary,"C01",2,16,30,30,false,"scripted","scripted",null,null,null);
        var report=EvalRunner.run(options);
        assertEquals(true,report.get("passed")); assertEquals("offline-known-repair",report.get("mode"));
        assertNotNull(report.get("fixtureSha256"));
        try(var batches=Files.list(temporary)) {
            Path batch=batches.findFirst().orElseThrow();
            assertTrue(Files.isRegularFile(batch.resolve("report.json")));
            assertTrue(Files.isRegularFile(batch.resolve("report.md")));
            assertTrue(Files.isRegularFile(batch.resolve("C01-1/transcript.json")));
            assertTrue(Files.isRegularFile(batch.resolve("C01-2/patch.json")));
        }
    }
    @Test void earlyProcessExitCannotPretendToPassAcceptance() throws Exception {
        var task=CodingTasks.all().getFirst();
        Path run=Files.createDirectory(temporary.resolve("early-exit"));Files.createDirectory(run.resolve("workspace"));
        SafePaths.write(run,"workspace/src/main/java/Stats.java","public class Stats { public static double average(int[] a){ System.exit(0); return 0; } }");
        var verdict=Acceptance.verify(task,run,false,null);
        assertTrue(verdict.buildPassed()); assertFalse(verdict.acceptancePassed(),"退出码为零不能代替完整验收");
    }
    @Test void jsonRedactionPreservesParseableStructure() throws Exception {
        String secret="fake-"+java.util.UUID.randomUUID();
        var redactor=new dev.codeharness.cli.trace.TraceRedactor(java.util.List.of(secret));
        String json=EvalRunner.safeJson(java.util.Map.of("message","Authorization: Bearer "+secret,"content","api-key: \""+secret+"\""),redactor);
        assertFalse(json.contains(secret));assertTrue(EvalRunner.JSON.readTree(json).has("content"));
    }
    @Test void reportComparisonDetectsRegressionsAndRejectsDifferentBudgets() throws Exception {
        var report=new java.util.LinkedHashMap<String,Object>();
        for(String key:java.util.List.of("suiteVersion","fixtureSha256","mode","model","provider","baseUrl")) report.put(key,"fixed");
        report.put("config",java.util.Map.of("maxRequests",16));
        report.put("runs",java.util.List.of(java.util.Map.of("taskId","C01","attempt",1,"status","PASSED","durationMs",10)));
        Path before=temporary.resolve("before.json"),after=temporary.resolve("after.json");
        Files.writeString(before,EvalRunner.JSON.writeValueAsString(report));
        Files.writeString(after,EvalRunner.JSON.writeValueAsString(report));
        assertEquals(0,ReportComparison.compare(before,after));
        report.put("runs",java.util.List.of(java.util.Map.of("taskId","C01","attempt",1,"status","FAILED","durationMs",20)));
        Files.writeString(after,EvalRunner.JSON.writeValueAsString(report));
        assertEquals(1,ReportComparison.compare(before,after));
        report.put("config",java.util.Map.of("maxRequests",32));
        Files.writeString(after,EvalRunner.JSON.writeValueAsString(report));
        assertThrows(IllegalArgumentException.class,()->ReportComparison.compare(before,after));
    }
    @Test void failedAgentDoesNotPassAndBudgetHasDedicatedStatus() throws Exception {
        var options=new EvalRunner.Options(temporary,"C01",1,1,30,30,false,"scripted","scripted",null,null,null);
        var report=EvalRunner.run(options);
        assertEquals(false,report.get("passed"));
        var rows=(java.util.List<?>)report.get("runs");
        assertEquals(EvalRunner.Status.BUDGET_EXCEEDED,((EvalRunner.Row)rows.getFirst()).status());
    }
    @Test void workspaceAndBudgetBoundaries() throws Exception {
        Path run=Files.createDirectory(temporary.resolve("run"));
        assertThrows(SecurityException.class,()->SafePaths.checked(run,temporary.resolve("outside")));
        assertThrows(SecurityException.class,()->SafePaths.deleteTree(run,run));
        SafePaths.write(run,"nested/file.txt","内容"); SafePaths.deleteTree(run,run.resolve("nested"));
        assertFalse(Files.exists(run.resolve("nested")));
        assertThrows(IllegalArgumentException.class,()->new EvalRunner.Options(temporary,"missing",1,1,1,1,false,null,null,null,null,null));
        assertThrows(IllegalArgumentException.class,()->EvalMain.execute(new String[]{"--offline","--live"}));
        assertThrows(IllegalArgumentException.class,()->EvalMain.execute(new String[]{"--offline","--credential-env","KEY"}));
        assertThrows(IllegalArgumentException.class,()->EvalMain.execute(new String[]{"--live","--model","test"}));
        var task=CodingTasks.all().getFirst();
        Path ws=Files.createDirectory(run.resolve("workspace"));
        SafePaths.write(run,"workspace/pom.xml",CodingTasks.POM);
        SafePaths.write(run,"workspace/extra.java","class Extra {}");
        assertFalse(Acceptance.intact(task,ws));
    }
}

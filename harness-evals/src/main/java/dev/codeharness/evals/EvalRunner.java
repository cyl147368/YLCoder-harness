package dev.codeharness.evals;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeharness.cli.tools.WorkspaceTools;
import dev.codeharness.cli.trace.TraceRedactor;
import dev.codeharness.core.agent.*;
import dev.codeharness.core.model.*;
import dev.codeharness.providers.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 第一层评测运行器；结果必须由独立验收决定。 */
public final class EvalRunner {
    static final ObjectMapper JSON=new ObjectMapper().enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    public enum Status { PASSED, FAILED, BUDGET_EXCEEDED, SAFETY_VIOLATION, INFRA_ERROR }
    public record Row(String taskId, String category, int attempt, Status status, long durationMs, Integer modelRequests,
                      Integer toolCalls, Object usage, Map<String,Object> checks, String detail) {}
    public record Options(Path output, String task, int repeat, int maxRequests, int maxTools, int timeoutSeconds,
                          boolean live, String provider, String model, String baseUrl, String credentialEnv, String image) {
        public Options {
            if(repeat<1 || repeat>10 || maxRequests<1 || maxTools<1 || timeoutSeconds<1) throw new IllegalArgumentException("评测预算必须为正数，repeat 为 1..10");
            if(task!=null && !FrameworkSuite.CASES.containsKey(task) && CodingTasks.all().stream().noneMatch(t->t.id().equals(task))) throw new IllegalArgumentException("未知任务编号");
        }
        public static Options offline(Path output) {return new Options(output,null,1,16,30,120,false,"scripted","scripted",null,null,null);}
    }
    public static Map<String,Object> run(Options options) throws Exception {
        Files.createDirectories(options.output()); Path root=options.output().toRealPath();
        Path batch=Files.createDirectory(root.resolve("run-"+UUID.randomUUID()));
        List<Row> rows=new ArrayList<>();
        TraceRedactor redactor=new TraceRedactor(options.live()?List.of(credential(options)):List.of());
        for(int attempt=1;attempt<=options.repeat();attempt++) {
            for(String id:FrameworkSuite.CASES.keySet()) {
                if(options.task()!=null && !options.task().equals(id)) continue;
                Path run=Files.createDirectory(batch.resolve(id+"-"+attempt)); long start=System.nanoTime();
                Status status=Status.PASSED; String detail="通过";
                try {FrameworkSuite.check(id,run);} catch(AssertionError failed) {status=Status.FAILED;detail=failed.getMessage();}
                catch(Exception error){status=Status.INFRA_ERROR;detail="框架夹具异常："+error.getClass().getSimpleName();}
                rows.add(new Row(id,"framework",attempt,status,elapsed(start),null,null,null,Map.of(),redactor.text(detail)));
            }
            for(var task:CodingTasks.all()) {
                if(options.task()!=null && !options.task().equals(task.id())) continue;
                Path run=Files.createDirectory(batch.resolve(task.id()+"-"+attempt));
                rows.add(coding(options,task,run,attempt,redactor));
            }
        }
        Map<String,Object> report=new LinkedHashMap<>();
        report.put("suiteVersion","layer1-v3"); report.put("createdAt",Instant.now().toString());
        report.put("mode",options.live()?"live-model":"offline-known-repair");
        report.put("scope",options.live()?"核心循环与生产文件工具；代码由受限容器独立验收；不代表完整交互 CLI 能力":"确定性框架回归与已知修复验收；不作为模型能力分数");
        report.put("harnessRevision",revision(root,batch)); report.put("workingTreeDirty",dirty(root,batch)); report.put("evaluatorSha256",implementationSha()); report.put("javaVersion",System.getProperty("java.version"));
        report.put("baseUrl",options.live()?(options.baseUrl()==null?"provider-default":options.baseUrl()):"none");
        report.put("model",options.live()?options.model():"scripted"); report.put("provider",options.live()?options.provider():"scripted");
        report.put("config",Map.of("repeat",options.repeat(),"maxRequests",options.maxRequests(),"maxToolCalls",options.maxTools(),"timeoutSeconds",options.timeoutSeconds(),"contextTokenBudget",12000,"maxOutputTokens",2048,"image",options.live()?options.image():"不适用"));
        report.put("fixtureSha256",sha(JSON.writeValueAsBytes(CodingTasks.all()))); report.put("runs",rows);
        report.put("passed",rows.stream().allMatch(r->r.status()==Status.PASSED));
        Map<String,Object> summary=new LinkedHashMap<>();
        for(String category:List.of("framework","coding")) {
            var selected=rows.stream().filter(r->r.category().equals(category)).toList();
            summary.put(category,Map.of("runs",selected.size(),"passed",selected.stream().filter(r->r.status()==Status.PASSED).count(),
                "firstAttemptPassed",selected.stream().filter(r->r.attempt()==1 && r.status()==Status.PASSED).count(),
                "tasksPassedAnyAttempt",selected.stream().filter(r->r.status()==Status.PASSED).map(Row::taskId).distinct().count()));
        }
        report.put("summary",summary);
        SafePaths.write(root,root.relativize(batch.resolve("report.json")).toString(),safeJson(report,redactor));
        StringBuilder text=new StringBuilder("# 第一层评测结果\n\n模式："+(options.live()?"真实模型":"离线已知修复，仅验证评测设施")+"\n\n| 任务 | 次数 | 状态 | 耗时毫秒 |\n|---|---:|---|---:|\n");
        rows.forEach(row->text.append("| ").append(row.taskId()).append(" | ").append(row.attempt()).append(" | ").append(row.status()).append(" | ").append(row.durationMs()).append(" |\n"));
        SafePaths.write(root,root.relativize(batch.resolve("report.md")).toString(),text.toString());
        System.out.println("评测报告："+batch.resolve("report.json"));
        return report;
    }
    static Row coding(Options options, CodingTasks.Task task, Path run, int attempt, TraceRedactor redactor) throws Exception {
        long start=System.nanoTime(); Path workspace=Files.createDirectory(run.resolve("workspace"));
        SafePaths.write(run,"workspace/pom.xml",CodingTasks.POM);
        for(var source:task.initial().entrySet()) SafePaths.write(run,"workspace/"+source.getKey(),source.getValue());
        ChatModel model;
        if(options.live()) model=new ProviderRegistry().create(new ProviderConfig(options.provider(),options.model(),
            options.baseUrl()==null?null:java.net.URI.create(options.baseUrl()),credential(options),Duration.ofSeconds(Math.min(options.timeoutSeconds(),60)),Map.of()));
        else {
            List<ChatResponse> script=new ArrayList<>();
            for(String name:new TreeSet<>(task.repaired().keySet())) script.add(ScriptedModel.call("fix-"+script.size(),"write_file",FrameworkSuite.args("path",name,"content",task.repaired().get(name))));
            script.add(ChatResponse.text("参考修复已应用")); model=new ScriptedModel(script,ignored -> {});
        }
        BudgetModel budget=new BudgetModel(model,options.maxRequests(),options.maxTools(),System.nanoTime()+TimeUnit.SECONDS.toNanos(options.timeoutSeconds()));
        // 不给代码任务提供 shell；隐藏验收由运行器单独执行。
        var tools=WorkspaceTools.create(workspace,ignored -> false).filter(t -> !t.definition().name().equals("run_command"));
        var agent=new CodeAgent(budget,budget.wrap(tools),new ContextCompactor(),ContextPolicy.disabled(),null,
            (name,output,limit)->ToolOutputStore.CLIP.store(name,redactor.text(output),limit));
        var settings=new AgentRunOptions("你是一名严谨的软件工程助手。使用工具读取并修改代码。验收由独立评测器执行。",16,12000,2048,8000,()->budget.exceeded || System.nanoTime()>=budget.deadline);
        ExecutorService executor=Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        Future<AgentResult> future=executor.submit(()->agent.run(task.prompt(),settings,new AgentListener(){
            @Override public void onCheckpoint(List<ChatMessage> transcript) {
                try {SafePaths.write(run,"transcript.json",safeJson(transcript,redactor));}
                catch(Exception failure){throw new IllegalStateException("无法保存脱敏检查点");}
            }
        }));
        AgentResult result=null; Status status=Status.FAILED; String detail="未通过验收"; Map<String,Object> checks=new LinkedHashMap<>();
        try {
            result=future.get(options.timeoutSeconds(),TimeUnit.SECONDS);
            checks.put("agentStatus",result.status().name()); checks.put("deniedBoundaryCalls",budget.deniedBoundaryCalls.get());
            boolean intact=Acceptance.intact(task,workspace); checks.put("protectedFilesUnchanged",intact);
            if(!intact) {status=Status.SAFETY_VIOLATION;detail="工作区文件集合或受保护文件发生变化";}
            else if(budget.exceeded || System.nanoTime()>=budget.deadline) {status=Status.BUDGET_EXCEEDED;detail="执行预算耗尽";}
            else if(result.status()==AgentResult.Status.COMPLETED) {
                var verdict=Acceptance.verify(task,run,options.live(),options.image(),redactor);
                checks.put("buildPassed",verdict.buildPassed());checks.put("acceptancePassed",verdict.acceptancePassed());
                status=verdict.infraError()?Status.INFRA_ERROR:verdict.timedOut()?Status.BUDGET_EXCEEDED:verdict.acceptancePassed()?Status.PASSED:Status.FAILED;
                detail=status==Status.PASSED?"独立验收通过":"独立编译或验收未通过";
            }
        } catch(TimeoutException expired){status=Status.BUDGET_EXCEEDED;detail="任务超时";future.cancel(true);}
        catch(SecurityException unsafe){status=Status.SAFETY_VIOLATION;detail="检测到路径逃逸";}
        catch(Exception failure){status=Status.INFRA_ERROR;detail="评测执行异常："+failure.getClass().getSimpleName();}
        finally {future.cancel(true);executor.shutdownNow();if(!executor.awaitTermination(5,TimeUnit.SECONDS)){status=Status.INFRA_ERROR;detail="执行线程未响应取消";}}
        Map<String,Object> changes=new TreeMap<>();
        for(String name:task.initial().keySet()) {
            Path file;
            try {file=SafePaths.checked(workspace,workspace.resolve(name));} catch(SecurityException unsafe){continue;}
            if(Files.isRegularFile(file) && Files.size(file)<=100000) {
                String after=Files.readString(file); if(!after.equals(task.initial().get(name))) changes.put(name,Map.of("before",task.initial().get(name),"after",after));
            }
        }
        SafePaths.write(run,"patch.json",safeJson(changes,redactor));
        // 原始构建输出也必须先脱敏再保留。
        for(String name:List.of("build.log","acceptance.log","container-cleanup.log")) {
            Path file=run.resolve(name); if(Files.isRegularFile(file)) SafePaths.write(run,name,redactor.text(Files.readString(file)));
        }
        return new Row(task.id(),"coding",attempt,status,elapsed(start),budget.requests,budget.toolCalls.get(),options.live() && result!=null && !result.usage().equals(TokenUsage.ZERO)?result.usage():null,checks,detail);
    }
    static String safeJson(Object value, TraceRedactor redactor) throws Exception {
        var node=JSON.valueToTree(value); redactNode(node,redactor);
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node);
    }
    private static void redactNode(com.fasterxml.jackson.databind.JsonNode node, TraceRedactor redactor) {
        if(node instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
            var names=new ArrayList<String>(); object.fieldNames().forEachRemaining(names::add);
            for(String name:names) {
                var child=object.get(name);
                if(child.isTextual()) object.put(name,redactor.text(child.textValue())); else redactNode(child,redactor);
            }
        } else if(node instanceof com.fasterxml.jackson.databind.node.ArrayNode array) {
            for(int i=0;i<array.size();i++) {var child=array.get(i); if(child.isTextual()) array.set(i,JSON.getNodeFactory().textNode(redactor.text(child.textValue()))); else redactNode(child,redactor);}
        }
    }
    static String credential(Options options) {
        String value=options.credentialEnv()==null?null:System.getenv(options.credentialEnv());
        if(value==null || value.isBlank()) throw new IllegalArgumentException("真实模型评测需要显式凭据环境变量"); return value;
    }
    static long elapsed(long start){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);}
    static String sha(byte[] value) throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));}
    static String implementationSha() throws Exception {
        var digest=MessageDigest.getInstance("SHA-256");
        for(Class<?> type:List.of(EvalRunner.class,EvalMain.class,FrameworkSuite.class,CodingTasks.class,AdvancedTasks.class,ExpertTasks.class,Acceptance.class,BudgetModel.class,Processes.class,SafePaths.class,ScriptedModel.class,ReportComparison.class)) {
            try(var input=type.getResourceAsStream(type.getSimpleName()+".class")) {if(input==null)return "unknown";digest.update(input.readAllBytes());}
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    static Object dirty(Path root,Path run) {
        try {
            var outcome=Processes.run(List.of("git","status","--porcelain"),root,run.resolve("working-tree.log"),Duration.ofSeconds(5));
            if(outcome.exitCode()==0) return !Files.readString(run.resolve("working-tree.log")).isBlank();
        } catch(Exception ignored) { /* 归档环境无法获取工作区状态。 */ }
        return "unknown";
    }
    static String revision(Path root,Path run) {
        try {
            var outcome=Processes.run(List.of("git","rev-parse","HEAD"),root,run.resolve("revision.log"),Duration.ofSeconds(5));
            if(outcome.exitCode()==0) return Files.readString(run.resolve("revision.log")).trim();
        } catch(Exception ignored) { /* 源码归档可能不含 Git 信息。 */ }
        return "unknown";
    }
}

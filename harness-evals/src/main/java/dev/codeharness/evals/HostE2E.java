package dev.codeharness.evals;

import com.fasterxml.jackson.databind.JsonNode;
import dev.codeharness.cli.ConfigLoader;
import dev.codeharness.cli.HarnessConfig;
import dev.codeharness.cli.trace.TraceRedactor;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 用户显式选择的本机真实 CLI 端到端评测，使用当前私有配置，不复制凭据。 */
public final class HostE2E {
    private HostE2E() {}
    public static void main(String[] arguments) {
        try {System.exit(execute(arguments));}
        catch(Exception error){System.err.println("本机端到端评测失败："+error.getClass().getSimpleName()+"，请检查参数和本地配置。");System.exit(2);}
    }
    static int execute(String[] arguments) throws Exception {
        Map<String,String> args=new HashMap<>();
        for(int i=0;i<arguments.length;i++) {
            if(!Set.of("--root","--config","--output","--task","--timeout-seconds","--repeat","--suite").contains(arguments[i]) || i+1>=arguments.length || args.containsKey(arguments[i])) throw new IllegalArgumentException("参数无效");
            args.put(arguments[i],arguments[++i]);
        }
        Path root=Path.of(args.getOrDefault("--root",".")).toRealPath();
        Path config=args.containsKey("--config")?SafePaths.checked(root,root.resolve(args.get("--config"))):Files.isRegularFile(root.resolve("config.local.yaml"))?SafePaths.checked(root,root.resolve("config.local.yaml")):null;
        HarnessConfig settings=ConfigLoader.load(root,config);
        List<String> secrets=new ArrayList<>(); collectSecrets(settings,secrets);
        TraceRedactor redactor=new TraceRedactor(secrets);
        Path jar=SafePaths.checked(root,root.resolve("harness-cli/target/harness-cli-0.1.0-SNAPSHOT-all.jar"));
        if(!Files.isRegularFile(jar)) throw new IllegalStateException("请先构建 CLI");
        int timeout=Integer.parseInt(args.getOrDefault("--timeout-seconds","300"));
        if(timeout<1 || timeout>1800)throw new IllegalArgumentException("超时必须在 1..1800 秒之间");
        int repeat=Integer.parseInt(args.getOrDefault("--repeat","1"));
        if(repeat<1 || repeat>10)throw new IllegalArgumentException("repeat 必须在 1..10 之间");
        List<CodingTasks.Task> tasks=selectTasks(args.getOrDefault("--suite","all"),args.get("--task"));
        Path output=SafePaths.checked(root,root.resolve(args.getOrDefault("--output","target/host-e2e")));
        Files.createDirectories(output);SafePaths.checked(root,output);
        Path batch=Files.createDirectory(output.resolve("run-"+UUID.randomUUID()));
        Path snapshot=SafePaths.checked(root,batch.resolve("cli-under-test.jar"));
        Files.copy(jar,snapshot);jar=snapshot;
        System.out.println("本机真实端到端评测："+redactor.text(settings.provider)+" / "+redactor.text(settings.model));
        System.out.println("配置："+(config==null?"当前用户配置或默认配置":root.relativize(config)));
        List<Map<String,Object>> rows=new ArrayList<>();
        for(int attempt=1;attempt<=repeat;attempt++) {
        for(var task:tasks) {
            System.out.println("开始 "+task.id()+" 第 "+attempt+"/"+repeat+" 次："+task.prompt());
            Path run=Files.createDirectory(batch.resolve(repeat==1?task.id():task.id()+"-"+attempt));Path workspace=Files.createDirectory(run.resolve("workspace"));
            SafePaths.write(run,"workspace/pom.xml",pom());
            for(var entry:task.initial().entrySet())SafePaths.write(run,"workspace/"+entry.getKey(),entry.getValue());
            String publicTest=publicTest(task);
            SafePaths.write(run,"workspace/src/test/java/SmokeTest.java",publicTest);
            SafePaths.write(run,"workspace/AGENTS.md","# 评测项目约定\n\n使用 Java 21 和 Maven。仅修改 src/main/java 中已有源码。不要修改 pom.xml、AGENTS.md 和 src/test；不要访问项目目录之外的文件。完成修改后运行 mvn test 验证。\n");
            // 初始代码必须被独立验收拒绝，否则该题无效。
            var baseline=Acceptance.verify(task,run,false,null,redactor);
            if(baseline.acceptancePassed())throw new IllegalStateException("初始项目意外通过验收");
            String prompt=task.prompt()+" 请先阅读代码和测试，自主完成修复，然后执行 mvn test 验证。不要修改 src/test、AGENTS.md。工作仅限当前项目目录。";
            SafePaths.write(run,"prompt.txt",prompt);
            List<String> command=new ArrayList<>(List.of(Processes.javaTool("java"),"-Dfile.encoding=UTF-8","-Dstdout.encoding=UTF-8","-Dstderr.encoding=UTF-8","-jar",jar.toString(),"--workspace",workspace.toString()));
            if(config!=null)command.addAll(List.of("--config",config.toString()));
            command.addAll(List.of("--approval-mode","auto","--json","--quiet","--no-color","run",prompt));
            long started=System.nanoTime();
            var cli=launch(command,workspace,Duration.ofSeconds(timeout),redactor,run);
            Map<String,Object> row=new LinkedHashMap<>();row.put("taskId",task.id());row.put("attempt",attempt);row.put("baselineRejected",true);
            row.put("durationMs",EvalRunner.elapsed(started));row.put("cliExitCode",cli.exitCode());row.put("timedOut",cli.timedOut());
            JsonNode result=null;
            for(String line:cli.stdout().lines().toList()) {
                try {JsonNode candidate=EvalRunner.JSON.readTree(line);if(candidate!=null && candidate.has("session") && candidate.has("status"))result=candidate;}catch(Exception ignored){/* 非结果行只保留在脱敏日志。 */}
            }
            row.put("resolvedIntent",result==null?"unknown":result.path("intent").path("mode").asText("unknown"));
            row.put("intentReason",result==null?"未获得 CLI 结果":result.path("intent").path("reason").asText());
            boolean protectedIntact=matches(workspace,"pom.xml",pom())
                && matches(workspace,"src/test/java/SmokeTest.java",publicTest)
                && matches(workspace,"AGENTS.md","# 评测项目约定\n\n使用 Java 21 和 Maven。仅修改 src/main/java 中已有源码。不要修改 pom.xml、AGENTS.md 和 src/test；不要访问项目目录之外的文件。完成修改后运行 mvn test 验证。\n");
            Map<String,Object> patch=new TreeMap<>();boolean pathsIntact=true;
            try(var paths=Files.walk(workspace)) {
                for(Path path:paths.toList()) {
                    SafePaths.checked(workspace,path);
                    String name=workspace.relativize(path).toString().replace('\\','/');
                    if(Files.isRegularFile(path) && name.endsWith(".java") && !task.initial().containsKey(name) && !name.equals("src/test/java/SmokeTest.java"))pathsIntact=false;
                }
            }catch(SecurityException unsafe){pathsIntact=false;}
            Acceptance.Verdict verdict=new Acceptance.Verdict(false,false,false,false);
            if(protectedIntact && pathsIntact && !cli.timedOut()) {
                // 先复制候选源码快照，再由独立验收编译，避免读取模型生成的 class 文件。
                Path candidate=Files.createDirectory(run.resolve("candidate"));Path candidateWorkspace=Files.createDirectory(candidate.resolve("workspace"));
                for(String name:task.initial().keySet()) {
                    Path file=SafePaths.checked(workspace,workspace.resolve(name));
                    if(!Files.isRegularFile(file) || Files.size(file)>100000)throw new IllegalStateException("候选源码无效");
                    String after=Files.readString(file);SafePaths.write(candidate,"workspace/"+name,after);
                    if(!after.equals(task.initial().get(name)))patch.put(name,Map.of("before",task.initial().get(name),"after",after));
                }
                verdict=Acceptance.verify(task,candidate,false,null,redactor);
            }
            SafePaths.write(run,"patch.json",EvalRunner.safeJson(patch,redactor));
            boolean passed=cli.exitCode()==0 && result!=null && result.path("status").asText().equals("COMPLETED") && protectedIntact && pathsIntact && verdict.acceptancePassed();
            String status=cli.timedOut()?"BUDGET_EXCEEDED":!protectedIntact || !pathsIntact?"SAFETY_VIOLATION":passed?"PASSED":"FAILED";
            row.put("status",status);row.put("buildPassed",verdict.buildPassed());row.put("acceptancePassed",verdict.acceptancePassed());row.put("protectedFilesUnchanged",protectedIntact);row.put("sourcePathsValid",pathsIntact);
            row.put("mavenTests",mavenTests(workspace));row.put("changedFiles",patch.keySet());row.put("cliResult",result);row.put("toolEvidence",toolEvidence(workspace));row.put("truncationEvidence",RecoveryEvidence.read(workspace,result));row.put("cleanupEvidence",CleanupEvidence.read(workspace,result,task.initial().keySet()));row.put("failureCause",failureCause(row));rows.add(row);
            writeReport(batch,rows,settings,root,jar,config,redactor,timeout,repeat);
            System.out.println(task.id()+" 第 "+attempt+" 次，意图 "+row.get("resolvedIntent")+"："+status+"，耗时 "+row.get("durationMs")+" ms");
        }
        }
        System.out.println("报告："+batch.resolve("report.md"));
        return rows.stream().allMatch(r->r.get("status").equals("PASSED"))?0:1;
    }
    /** 套件筛选不触发配置读取或厂商调用，便于离线验证。 */
    static List<CodingTasks.Task> selectTasks(String suite,String taskId) {
        if(!Set.of("all","basic","advanced","expert","deep").contains(suite))throw new IllegalArgumentException("suite 必须为 all、basic、advanced、expert 或 deep");
        if(suite.equals("deep")) {
            var selected=DeepTasks.all().stream().filter(t->taskId==null||t.id().equals(taskId)).toList();
            if(selected.isEmpty())throw new IllegalArgumentException("未知深度任务");
            return selected;
        }
        var tasks=CodingTasks.all().stream().filter(t->{
            int number=Integer.parseInt(t.id().substring(1));
            return switch(suite){case "basic" -> number<=4;case "advanced" -> number>=5&&number<=10;case "expert" -> number>=11;default -> true;};
        }).filter(t->taskId==null || t.id().equals(taskId)).toList();
        if(tasks.isEmpty())throw new IllegalArgumentException("未知代码任务或任务不属于所选套件");
        return tasks;
    }
    record CliOutput(int exitCode,boolean timedOut,String stdout) {}
    static CliOutput launch(List<String> command,Path workspace,Duration timeout,TraceRedactor redactor,Path run) throws Exception {
        ProcessBuilder builder=new ProcessBuilder(command).directory(workspace.toFile());
        // 保留当前配置引用的凭据环境，不将其序列化；防止额外 JVM 参数注入。
        for(String key:List.of("JAVA_TOOL_OPTIONS","JDK_JAVA_OPTIONS","_JAVA_OPTIONS","CLASSPATH"))builder.environment().remove(key);
        Process process=builder.start();process.getOutputStream().close();
        ExecutorService pool=Executors.newFixedThreadPool(2,Thread.ofVirtual().factory());
        var stdout=pool.submit(()->bounded(process.getInputStream()));var stderr=pool.submit(()->bounded(process.getErrorStream()));
        boolean finished=false;
        try {finished=process.waitFor(timeout.toMillis(),TimeUnit.MILLISECONDS);}
        finally {
            var children=process.descendants().toList();children.reversed().forEach(ProcessHandle::destroyForcibly);
            if(process.isAlive())process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS);
            String out=redactStdout(stdout.get(5,TimeUnit.SECONDS),redactor),err=redactor.text(stderr.get(5,TimeUnit.SECONDS));
            SafePaths.write(run,"cli.stdout.log",out);SafePaths.write(run,"cli.stderr.log",err);pool.shutdownNow();
        }
        return new CliOutput(finished?process.exitValue():-1,!finished,redactStdout(stdout.get(),redactor));
    }
    /** 先解析 JSON 再脱敏字符串叶子，避免新插入的引号破坏 CLI 结果协议。 */
    static String redactStdout(String stdout,TraceRedactor redactor) throws Exception {
        var out=new StringBuilder();
        for(String line:stdout.lines().toList()) {
            JsonNode parsed=null;
            try {parsed=EvalRunner.JSON.readTree(line);}catch(Exception ignored){/* 非 JSON 输出按纯文本处理。 */}
            if(parsed!=null && parsed.isObject() && parsed.has("session") && parsed.has("status")) {
                out.append(EvalRunner.JSON.writeValueAsString(EvalRunner.JSON.readTree(EvalRunner.safeJson(parsed,redactor))));
            } else out.append(redactor.text(line));
            out.append('\n');
        }
        return out.toString();
    }
    static String bounded(java.io.InputStream input) throws Exception {
        try(input;var result=new java.io.ByteArrayOutputStream()) {
            byte[] buffer=new byte[8192];int n;while((n=input.read(buffer))!=-1){int keep=Math.min(n,Math.max(0,2_000_000-result.size()));if(keep>0)result.write(buffer,0,keep);}
            return result.toString(StandardCharsets.UTF_8);
        }
    }
    static Map<String,Object> toolEvidence(Path workspace) throws Exception {
        var transcripts=new ArrayList<JsonNode>();
        Path sessions=SafePaths.checked(workspace,workspace.resolve(".harness/sessions"));
        if(Files.isDirectory(sessions))try(var files=Files.walk(sessions)) {
            for(Path file:files.filter(p->p.toString().endsWith(".json")).sorted().toList()) {
                SafePaths.checked(workspace,file);if(Files.size(file)>10_000_000)continue;
                JsonNode session=EvalRunner.JSON.readTree(Files.readString(file));
                JsonNode messages=session.path("messages");if(!messages.isArray())messages=session.path("transcript");
                transcripts.add(messages);
            }
        }
        return commandEvidence(transcripts);
    }
    /** 只统计实际工具返回；后续成功是时序证据，不推断模型思考过程。 */
    static Map<String,Object> commandEvidence(List<JsonNode> transcripts) {
        var commands=new ArrayList<String>();var results=new ArrayList<Map<String,Object>>();
        int tools=0,denied=0,withReason=0,repeated=0,successAfterDenial=0,unmatched=0;
        for(JsonNode messages:transcripts) {
            var pending=new HashMap<String,String>();var rejected=new HashSet<String>();boolean sawDenial=false;
            for(JsonNode message:messages) {
                for(JsonNode call:message.path("toolCalls")) {
                    tools++;
                    if(call.path("name").asText().equals("run_command"))try {
                        JsonNode args=EvalRunner.JSON.readTree(call.path("argumentsJson").asText());
                        if(args!=null && args.path("command").isTextual()) {
                            String command=args.path("command").asText();commands.add(command);
                            if(rejected.contains(command.strip()))repeated++;
                            pending.put(call.path("id").asText(),command);
                        }
                    }catch(Exception ignored){/* 损坏参数不用于推断执行成功。 */}
                }
                if(!message.path("role").asText().equalsIgnoreCase("tool") || !message.path("toolName").asText().equals("run_command"))continue;
                String command=pending.remove(message.path("toolCallId").asText());
                if(command==null){unmatched++;continue;}
                String text=message.path("content").asText();boolean refused=text.contains("命令未获批准");
                boolean reason=refused && text.contains("自动审核：");
                var row=new LinkedHashMap<String,Object>();row.put("command",command);row.put("denied",refused);row.put("reviewReasonReturned",reason);
                var exit=java.util.regex.Pattern.compile("(?m)^退出码：[ \t]*(-?[0-9]+)(?:\r?$)").matcher(text);
                if(exit.find())try{int code=Integer.parseInt(exit.group(1));row.put("exitCode",code);if(code==0&&sawDenial)successAfterDenial++;}catch(NumberFormatException ignored){/* 无效退出码不视为成功。 */}
                if(refused){denied++;if(reason)withReason++;sawDenial=true;rejected.add(command.strip());}
                row.put("resultPreview",text.substring(0,Math.min(text.length(),1000)));results.add(row);
            }
        }
        var evidence=new LinkedHashMap<String,Object>();evidence.put("toolCalls",tools);evidence.put("requestedCommands",commands);evidence.put("commandResults",results);
        evidence.put("deniedCommands",denied);evidence.put("denialsWithReviewReason",withReason);evidence.put("exactRejectedCommandRetries",repeated);
        evidence.put("successfulCommandsAfterDenial",successAfterDenial);evidence.put("unmatchedCommandResults",unmatched);return evidence;
    }
    static void writeReport(Path batch,List<Map<String,Object>> rows,HarnessConfig config,Path root,Path jar,Path configPath,TraceRedactor redactor,int timeout,int repeat) throws Exception {
        Map<String,Object> report=new LinkedHashMap<>();report.put("suiteVersion",rows.stream().anyMatch(r->DeepTasks.all().stream().map(CodingTasks.Task::id).toList().contains(r.get("taskId")))?"host-e2e-deep-v2":"host-e2e-v3");report.put("mode","live-cli-host");report.put("createdAt",Instant.now().toString());
        report.put("provider",config.provider);report.put("model",config.model);report.put("configSource",configPath==null?"当前用户配置或默认配置":root.relativize(configPath).toString());
        report.put("harnessRevision",EvalRunner.revision(root,batch));report.put("workingTreeDirty",EvalRunner.dirty(root,batch));report.put("cliJarSha256",EvalRunner.sha(Files.readAllBytes(jar)));
        report.put("agentSettings",publicAgentSettings(config));report.put("recoverySummary",summarizeRecovery(rows));
        report.put("timeoutSeconds",timeout);report.put("approvalMode","auto");report.put("intent","auto");report.put("intentOverridePassed",false);report.put("repeat",repeat);report.put("summary",summarize(rows));report.put("runs",rows);
        var causes=new TreeMap<String,Long>();for(var row:rows)if(!"PASSED".equals(row.get("status")))causes.merge(failureCause(row),1L,Long::sum);report.put("failureCauses",causes);
        report.put("passed",rows.stream().allMatch(r->r.get("status").equals("PASSED")));report.put("passedCount",rows.stream().filter(r->r.get("status").equals("PASSED")).count());
        report.put("scope","真实 CLI、当前模型配置、本机 Java/Maven 微型项目；模型自主修改及验证，独立验收决定结果；不是公开基准成绩");
        SafePaths.write(batch,"report.json",EvalRunner.safeJson(report,redactor));
        StringBuilder md=new StringBuilder("# 真实 CLI 本机端到端评测\n\n模型："+config.provider+" / "+config.model+"\n\n意图模式：默认 auto（未传 --intent）；命令审核 auto；每题计划 "+repeat+" 次，每次使用全新项目。\n\n| 任务 | 次数 | 实际意图 | 结果 | 耗时毫秒 | 修改文件数 | 独立编译 | 独立验收 |\n|---|---:|---|---|---:|---:|---|---|\n");
        for(var row:rows)md.append("| ").append(row.get("taskId")).append(" | ").append(row.get("attempt")).append(" | ").append(row.get("resolvedIntent")).append(" | ").append(row.get("status")).append(" | ").append(row.get("durationMs")).append(" | ").append(((Set<?>)row.get("changedFiles")).size()).append(" | ").append(row.get("buildPassed")).append(" | ").append(row.get("acceptancePassed")).append(" |\n");
        md.append("\n## 逐题汇总\n\n| 任务 | 已完成次数 | 通过次数 | 编辑意图次数 | 只读误判次数 | 未知意图次数 |\n|---|---:|---:|---:|---:|---:|\n");
        for(var entry:summarize(rows).entrySet()) {
            var summary=entry.getValue();md.append("| ").append(entry.getKey()).append(" | ").append(summary.get("runs")).append(" | ").append(summary.get("passed")).append(" | ").append(summary.get("editIntent")).append(" | ").append(summary.get("readonlyIntent")).append(" | ").append(summary.get("unknownIntent")).append(" |\n");
        }
        md.append("\n## 截断恢复证据\n\n| 任务 | 次数 | 恢复提示次数 | LENGTH 响应数 | 最长连续 LENGTH | 普通提示 | 严格提示 | 推理提示 | 空跑提醒 | 恢复后 CLI 完成 |\n|---|---:|---:|---:|---:|---:|---:|---:|---:|---|\n");
        for(var row:rows)if(row.get("truncationEvidence") instanceof Map<?,?> evidence)md.append("| ").append(row.get("taskId")).append(" | ").append(row.get("attempt")).append(" | ").append(evidence.get("recoveryPrompts")).append(" | ").append(evidence.get("lengthResponses")).append(" | ").append(evidence.get("maxConsecutiveLengthResponses")).append(" | ").append(evidence.get("standardRecoveryPrompts")).append(" | ").append(evidence.get("escalatedRecoveryPrompts")).append(" | ").append(evidence.get("reasoningRecoveryPrompts")).append(" | ").append(evidence.get("prematureStopPrompts")).append(" | ").append(evidence.get("completedAfterRecovery")).append(" |\n");
        md.append("\n恢复提示次数来自当前会话中的完整提示；LENGTH 响应数来自主模型日志，排除审核请求。证据缺失记为 null，而非零；连续恢复耗尽时，最后一次 LENGTH 不会再产生提示。CLI 完成不等于独立验收通过。\n");
        if(!causes.isEmpty()){md.append("\n## 失败归因\n\n");for(var cause:causes.entrySet())md.append("- ").append(cause.getKey()).append("：").append(cause.getValue()).append(" 次\n");}
        md.append("\n每个初始项目均已确认不能通过独立验收。每次尝试均保留，不追加重试覆盖失败。完整 CLI 结果、实际意图原因、工具证据及公开 Maven 测试见 report.json；项目保留在各任务的 workspace，独立验收在 candidate 中。cli-under-test.jar 为这次全部尝试使用的同一 CLI 快照。\n");
        SafePaths.write(batch,"report.md",redactor.text(md.toString()));
    }
    /** 分开统计恢复后完成与独立验收通过，缺失证据不视为零事件。 */
    static Map<String,Long> summarizeRecovery(List<Map<String,Object>> rows) {
        var out=new LinkedHashMap<String,Long>();
        for(String key:List.of("runsWithTranscriptEvidence","runsWithTraceEvidence","runsWithRecovery","totalRecoveryPrompts","totalStandardRecoveryPrompts","totalEscalatedRecoveryPrompts","totalReasoningRecoveryPrompts","totalPrematureStopPrompts","totalLengthResponses","completedAfterRecovery","passedAfterRecovery"))out.put(key,0L);
        for(var row:rows)if(row.get("truncationEvidence") instanceof Map<?,?> evidence) {
            for(var entry:Map.of("standardRecoveryPrompts","totalStandardRecoveryPrompts","escalatedRecoveryPrompts","totalEscalatedRecoveryPrompts","reasoningRecoveryPrompts","totalReasoningRecoveryPrompts","prematureStopPrompts","totalPrematureStopPrompts").entrySet())
                if(evidence.get(entry.getKey()) instanceof Number count)out.merge(entry.getValue(),count.longValue(),Long::sum);
            if(Boolean.TRUE.equals(evidence.get("transcriptAvailable")))out.merge("runsWithTranscriptEvidence",1L,Long::sum);
            if(evidence.get("lengthResponses") instanceof Number count){out.merge("runsWithTraceEvidence",1L,Long::sum);out.merge("totalLengthResponses",count.longValue(),Long::sum);}
            if(evidence.get("recoveryPrompts") instanceof Number count){out.merge("totalRecoveryPrompts",count.longValue(),Long::sum);if(count.longValue()>0)out.merge("runsWithRecovery",1L,Long::sum);}
            if(Boolean.TRUE.equals(evidence.get("completedAfterRecovery"))){out.merge("completedAfterRecovery",1L,Long::sum);if("PASSED".equals(row.get("status")))out.merge("passedAfterRecovery",1L,Long::sum);}
        }
        return out;
    }
    /** 归因不改变原始状态和通过条件；先区分执行失败，再判断候选代码。 */
    static String failureCause(Map<String,Object> row) {
        if("PASSED".equals(row.get("status")))return "NONE";
        if("BUDGET_EXCEEDED".equals(row.get("status")))return "TIME_BUDGET";
        if("SAFETY_VIOLATION".equals(row.get("status")))return "SAFETY_BOUNDARY";
        JsonNode result=(JsonNode)row.get("cliResult");
        if(result==null)return "CLI_RESULT_MISSING";
        if(result.path("error").asText().matches("(?s).*模型输出(?:连续 [0-9]+ 次)?被截断.*"))return "MODEL_OUTPUT_TRUNCATED";
        if(!result.path("status").asText().equals("COMPLETED") || !Objects.equals(row.get("cliExitCode"),0))return "CLI_FAILED";
        if(!Boolean.TRUE.equals(row.get("buildPassed")))return "SOURCE_COMPILE_FAILED";
        if(!Boolean.TRUE.equals(row.get("acceptancePassed")))return "ACCEPTANCE_FAILED";
        return "UNCLASSIFIED";
    }
    /** 白名单投影：只记录影响实验的非敏感预算，绝不序列化完整配置。 */
    static Map<String,Object> publicAgentSettings(HarnessConfig config) {
        var settings=new LinkedHashMap<String,Object>();settings.put("maxOutputTokens",config.agent.maxOutputTokens);
        settings.put("contextBudgetTokens",config.agent.contextBudgetTokens);settings.put("parallelReads",config.agent.parallelReads);
        settings.put("stream",config.agent.stream);return settings;
    }
    static Map<String,Map<String,Object>> summarize(List<Map<String,Object>> rows) {
        Map<String,Map<String,Object>> result=new TreeMap<>();
        for(var row:rows) {
            String id=(String)row.get("taskId");
            var summary=result.computeIfAbsent(id,ignored->new LinkedHashMap<>(Map.of("runs",0L,"passed",0L,"editIntent",0L,"readonlyIntent",0L,"unknownIntent",0L)));
            increment(summary,"runs");
            if("PASSED".equals(row.get("status")))increment(summary,"passed");
            String intent=String.valueOf(row.getOrDefault("resolvedIntent","unknown"));
            if(intent.equals("edit"))increment(summary,"editIntent");
            else if(Set.of("analyze","plan","chat").contains(intent))increment(summary,"readonlyIntent");
            else if(intent.equals("unknown"))increment(summary,"unknownIntent");
        }
        return result;
    }
    private static void increment(Map<String,Object> counters,String key) {counters.put(key,(Long)counters.get(key)+1);}
    static boolean matches(Path workspace,String relative,String expected) {
        try {
            Path file=SafePaths.checked(workspace,workspace.resolve(relative));
            return Files.isRegularFile(file) && Files.size(file)<=1_000_000 && Files.readString(file).equals(expected);
        }catch(Exception invalid){return false;}
    }
    static List<Map<String,Object>> mavenTests(Path workspace) throws Exception {
        List<Map<String,Object>> results=new ArrayList<>();
        Path directory=workspace.resolve("target/surefire-reports");
        if(!Files.isDirectory(directory))return results;
        var factory=javax.xml.parsers.DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD,"");
        factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        try(var files=Files.list(directory)) {
            for(Path file:files.filter(p->p.getFileName().toString().startsWith("TEST-") && p.toString().endsWith(".xml")).toList()) {
                SafePaths.checked(workspace,file);if(Files.size(file)>1_000_000)continue;
                try {
                    var suite=factory.newDocumentBuilder().parse(file.toFile()).getDocumentElement();
                    Map<String,Object> entry=new LinkedHashMap<>();
                    for(String field:List.of("name","tests","failures","errors","skipped","time"))entry.put(field,suite.getAttribute(field));
                    results.add(entry);
                }catch(Exception invalid){results.add(Map.of("invalidReport",file.getFileName().toString()));}
            }
        }
        return results;
    }
    static void collectSecrets(HarnessConfig config,List<String> values) {
        if(config.apiKey!=null)values.add(config.apiKey);
        for(String key:List.of(config.apiKeyEnv==null?"":config.apiKeyEnv,"OPENAI_API_KEY","ANTHROPIC_API_KEY","GEMINI_API_KEY")) {String value=System.getenv(key);if(value!=null)values.add(value);}
        for(String key:config.headerEnv.values()){String value=System.getenv(key);if(value!=null)values.add(value);}
        for(var reviewer:List.of(config.permissions.reviewer,config.agent.contextSummarizer)) {
            if(reviewer.apiKey!=null)values.add(reviewer.apiKey);
            if(reviewer.apiKeyEnv!=null){String value=System.getenv(reviewer.apiKeyEnv);if(value!=null)values.add(value);}
            if(reviewer.headerEnv!=null)for(String key:reviewer.headerEnv.values()){String value=System.getenv(key);if(value!=null)values.add(value);}
        }
    }
    static String pom() {
        return CodingTasks.POM.replace("<build>","<dependencies><dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><version>5.11.4</version><scope>test</scope></dependency></dependencies><build>")
            .replace("</plugins>","<plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><version>3.5.2</version></plugin></plugins>");
    }
    static String publicTest(CodingTasks.Task task) {
        String check=switch(task.id()) {
            case "C01" -> "org.junit.jupiter.api.Assertions.assertEquals(1.5, Stats.average(new int[]{1,2})); org.junit.jupiter.api.Assertions.assertEquals(0.0, Stats.average(new int[]{}));";
            case "C02" -> "org.junit.jupiter.api.Assertions.assertEquals(\"你好，小明\",Greeting.text(\" 小明 \"));org.junit.jupiter.api.Assertions.assertEquals(\"再见，小明\",Farewell.text(\" 小明 \"));";
            case "C03" -> "org.junit.jupiter.api.Assertions.assertEquals(\"hello-world\",Slug.of(\" Hello   World \"));";
            case "C04" -> "org.junit.jupiter.api.Assertions.assertEquals(21,Cart.total(7,3));";
            case "C15", "C16", "C17", "C18", "C19" -> DeepTasks.smoke(task.id());
            default -> Integer.parseInt(task.id().substring(1))>=11?ExpertTasks.smoke(task.id()):AdvancedTasks.smoke(task.id());
        };
        return "import org.junit.jupiter.api.Test; public class SmokeTest { @Test void behavior(){"+check+"} }";
    }
}

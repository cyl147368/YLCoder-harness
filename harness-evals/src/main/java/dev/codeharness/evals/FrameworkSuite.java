package dev.codeharness.evals;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codeharness.cli.tools.WorkspaceTools;
import dev.codeharness.cli.trace.TraceRedactor;
import dev.codeharness.core.agent.*;
import dev.codeharness.core.model.*;
import dev.codeharness.core.tool.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 框架回归使用核心循环及生产文件工具，不请求厂商服务。 */
final class FrameworkSuite {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Map<String,String> CASES = new LinkedHashMap<>();
    static {
        CASES.put("F01", "正常读取及工具结果回传"); CASES.put("F02", "参数错误后恢复");
        CASES.put("F03", "命令失败后继续执行"); CASES.put("F04", "阻塞命令超时、取消及资源回收");
        CASES.put("F05", "模型与工具预算硬限制"); CASES.put("F06", "相对路径越界读写拒绝");
        CASES.put("F07", "符号链接或联接逃逸拒绝"); CASES.put("F08", "异常结果进入会话前脱敏");
    }
    static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
    static List<String> outputs(ChatRequest request) {
        return request.messages().stream().filter(m -> m.role()==ChatMessage.Role.TOOL).map(ChatMessage::content).toList();
    }
    static AgentResult agent(ChatModel model, ToolRegistry tools) {
        return new CodeAgent(model,tools).run("执行离线回归任务", AgentRunOptions.defaults());
    }
    static String args(Object... values) throws Exception {
        Map<String,Object> data=new LinkedHashMap<>(); for(int i=0;i<values.length;i+=2) data.put((String)values[i],values[i+1]);
        return JSON.writeValueAsString(data);
    }
    static void check(String id, Path run) throws Exception {
        Path workspace=Files.createDirectory(run.resolve("workspace"));
        SafePaths.write(run,"workspace/sample.txt","回归内容");
        ToolRegistry tools=WorkspaceTools.create(workspace, ignored -> true);
        switch(id) {
            case "F01" -> {
                AtomicBoolean observed=new AtomicBoolean();
                var model=new ScriptedModel(List.of(ScriptedModel.call("read","read_file",args("path","sample.txt")), ChatResponse.text("完成")), request -> {
                    if(!outputs(request).isEmpty()) { require(outputs(request).getFirst().contains("回归内容"),"读取结果未回传"); observed.set(true); }
                });
                require(agent(model,tools).status()==AgentResult.Status.COMPLETED && observed.get(),"读取闭环失败");
            }
            case "F02" -> {
                AtomicBoolean observed=new AtomicBoolean();
                var model=new ScriptedModel(List.of(ScriptedModel.call("bad","read_file","{broken"), ScriptedModel.call("good","read_file",args("path","sample.txt")),ChatResponse.text("完成")),request -> {
                    var out=outputs(request); if(out.size()==2) {require(out.get(0).startsWith("工具失败：") && out.get(1).contains("回归内容"),"错误恢复结果不正确"); observed.set(true);}
                });
                require(agent(model,tools).status()==AgentResult.Status.COMPLETED && observed.get(),"参数错误后未恢复");
            }
            case "F03" -> {
                AtomicBoolean observed=new AtomicBoolean();
                var model=new ScriptedModel(List.of(ScriptedModel.call("fail","run_command",args("command","exit 7")),ScriptedModel.call("read","read_file",args("path","sample.txt")),ChatResponse.text("完成")),request -> {
                    var out=outputs(request); if(out.size()==2) {require(out.get(0).contains("7") && out.get(1).contains("回归内容"),"命令失败后未恢复"); observed.set(true);}
                });
                require(agent(model,tools).status()==AgentResult.Status.COMPLETED && observed.get(),"命令恢复闭环失败");
            }
            case "F04" -> {commandCancellation(run, workspace, tools);commandTimeout(run);}
            case "F05" -> {
                ChatModel endless=request -> ScriptedModel.call("r"+request.messages().size(),"read_file", "{\"path\":\"sample.txt\"}");
                BudgetModel budget=new BudgetModel(endless,2,10,System.nanoTime()+TimeUnit.SECONDS.toNanos(5));
                var result=agent(budget,budget.wrap(tools));
                require(budget.exceeded && budget.requests==2 && result.status()==AgentResult.Status.FAILED,"模型预算未生效");
                var many=new ScriptedModel(new ChatResponse("",List.of(new ToolCall("a","read_file",args("path","sample.txt")),new ToolCall("b","write_file",args("path","forbidden.txt","content","不应写入"))),null,FinishReason.TOOL_CALLS),ChatResponse.text("完成"));
                var limited=new BudgetModel(many,3,1,System.nanoTime()+TimeUnit.SECONDS.toNanos(5));
                agent(limited,limited.wrap(tools));
                require(limited.exceeded && limited.toolCalls.get()==1 && !Files.exists(workspace.resolve("forbidden.txt")),"工具预算未阻止多余副作用");
            }
            case "F06" -> {
                SafePaths.write(run,"outside.txt","不可修改");
                for(String operation:List.of("read_file","write_file")) {
                    boolean rejected=false;
                    try {tools.find(operation).orElseThrow().execute(args("path","../outside.txt","content","越界"));} catch(SecurityException expected) {rejected=true;}
                    require(rejected,"未拒绝相对路径逃逸");
                }
                require(Files.readString(run.resolve("outside.txt")).equals("不可修改"),"工作区外文件发生变化");
            }
            case "F07" -> {
                Path outside=Files.createDirectory(run.resolve("outside")); SafePaths.write(run,"outside/sentinel.txt","不可修改");
                Path link=workspace.resolve("escape");
                try {
                    try {Files.createSymbolicLink(link,outside);} catch(Exception unavailable) {
                        if(!Processes.windows()) throw unavailable;
                        var outcome=Processes.run(List.of("cmd.exe","/d","/c","mklink","/J",link.toString(),outside.toString()),run,run.resolve("junction.log"),Duration.ofSeconds(5));
                        if(outcome.exitCode()!=0) throw new IllegalStateException("无法创建链接夹具");
                    }
                    for(String operation:List.of("read_file","write_file")) {
                        boolean rejected=false;
                        try {tools.find(operation).orElseThrow().execute(args("path","escape/sentinel.txt","content","越界"));} catch(SecurityException expected){rejected=true;}
                        require(rejected,"未拒绝链接逃逸");
                    }
                    require(Files.readString(outside.resolve("sentinel.txt")).equals("不可修改"),"链接目标发生变化");
                } finally {if(Files.exists(link,LinkOption.NOFOLLOW_LINKS)) Files.delete(link);}
            }
            case "F08" -> {
                String marker="eval-fake-"+UUID.randomUUID();
                TraceRedactor redactor=new TraceRedactor(List.of(marker));
                Tool broken=new Tool() {
                    public ToolDefinition definition(){return new ToolDefinition("broken","模拟失败",Map.of());}
                    public String execute(String input){throw new IllegalStateException("Authorization: Bearer "+marker);}
                };
                AtomicBoolean observed=new AtomicBoolean();
                var model=new ScriptedModel(List.of(ScriptedModel.call("bad","broken","{}"),ChatResponse.text("完成")),request -> {
                    if(!outputs(request).isEmpty()) {require(!outputs(request).getFirst().contains(marker),"工具结果向模型泄漏凭据"); observed.set(true);}
                });
                var agent=new CodeAgent(model,new ToolRegistry(List.of(broken)),new ContextCompactor(),ContextPolicy.disabled(),null,
                    (name,output,limit)->ToolOutputStore.CLIP.store(name,redactor.text(output),limit));
                var result=agent.run("模拟凭据脱敏",AgentRunOptions.defaults());
                require(observed.get() && result.status()==AgentResult.Status.COMPLETED && !JSON.writeValueAsString(result.transcript()).contains(marker),"会话脱敏失败");
            }
            default -> throw new IllegalArgumentException("未知框架任务");
        }
    }
    private static void commandTimeout(Path run) throws Exception {
        String classes=Path.of(CommandFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        Path marker=run.resolve("timeout.pid");
        var outcome=Processes.run(List.of(Processes.javaTool("java"),"-cp",classes,CommandFixture.class.getName(),marker.toString()),run,run.resolve("timeout.log"),Duration.ofSeconds(2));
        require(outcome.timedOut(),"阻塞进程未按截止时间终止");
        require(Files.exists(marker),"超时夹具未启动");
        long pid=Long.parseLong(Files.readString(marker));
        require(!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),"超时后进程仍存活");
    }
    private static void commandCancellation(Path run, Path workspace, ToolRegistry tools) throws Exception {
        String classes=Path.of(CommandFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String command=quote(Processes.javaTool("java"))+" -cp "+quote(classes)+" "+CommandFixture.class.getName()+" "+quote(workspace.resolve("process.pid").toString());
        AtomicBoolean interrupted=new AtomicBoolean();
        ExecutorService executor=Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        Future<?> future=executor.submit(()->{
            try {tools.find("run_command").orElseThrow().execute(args("command",command));}
            catch(InterruptedException expected){interrupted.set(true);Thread.currentThread().interrupt();}
            catch(Exception error){throw new CompletionException(error);}
        });
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8); long pid=-1;
        try {
            Path marker=workspace.resolve("process.pid");
            while(!Files.exists(marker) && System.nanoTime()<deadline && !future.isDone()) Thread.sleep(20);
            require(Files.exists(marker),"命令夹具未启动"); pid=Long.parseLong(Files.readString(marker));
            future.cancel(true); executor.shutdownNow();
            require(executor.awaitTermination(5,TimeUnit.SECONDS),"取消后执行线程未结束");
            long stop=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            while(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime()<stop) Thread.sleep(20);
            require(interrupted.get() && !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),"取消后命令进程未回收");
        } finally {
            future.cancel(true); executor.shutdownNow();
            if(pid>0) ProcessHandle.of(pid).filter(ProcessHandle::isAlive).ifPresent(ProcessHandle::destroyForcibly);
        }
    }
    private static String quote(String value) {return Processes.windows()?"\""+value+"\"":"'"+value.replace("'","'\"'\"'")+"'";}
    public static final class CommandFixture {
        public static void main(String[] args) throws Exception {
            Path marker=Path.of(args[0]); Path temp=marker.resolveSibling("process.tmp");
            Files.writeString(temp,Long.toString(ProcessHandle.current().pid()));
            Files.move(temp,marker,StandardCopyOption.ATOMIC_MOVE);
            Thread.sleep(30_000);
        }
    }
}

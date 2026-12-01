package dev.codeharness.evals;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.*;
import dev.codeharness.cli.HarnessCli;
import dev.codeharness.cli.trace.TraceRedactor;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 真 CLI 子进程无 stdin/终端；两个 localhost 假模型验证拒绝原因到下一模型请求的完整链路。 */
class ApprovalFeedbackTest {
    @TempDir Path temporary;
    @ParameterizedTest(name="无终端拒绝反馈：{0}")
    @ValueSource(strings={"local","reviewer"})
    void headlessDenialReturnsReasonAndSupportsNextCommand(String kind) throws Exception {
        var requests=new CopyOnWriteArrayList<JsonNode>();var reviews=new CopyOnWriteArrayList<JsonNode>();
        HttpServer main=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        HttpServer reviewer=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        reviewer.createContext("/v1/chat/completions",exchange->{reviews.add(EvalRunner.JSON.readTree(exchange.getRequestBody()));reply(exchange,Map.of("role","assistant","content","{\"decision\":\"manual\",\"reason\":\"固定测试拒绝\"}"));});
        main.createContext("/v1/chat/completions",exchange->{
            JsonNode request=EvalRunner.JSON.readTree(exchange.getRequestBody());requests.add(request);
            int turn=requests.size();
            if(turn==1)reply(exchange,tool("rejected",kind.equals("local")?"mvn test | tail -n 5":"date +%Y-%m-%d"));
            else if(turn==2 && lastTool(request).contains("自动审核："))reply(exchange,tool("safe","pwd"));
            else reply(exchange,Map.of("role","assistant","content","已检查工具返回"));
        });
        main.start();reviewer.start();
        try {
            Path run=Files.createDirectory(temporary.resolve(kind)),workspace=Files.createDirectory(run.resolve("workspace"));
            Path config=workspace.resolve("fixture.yaml");
            Files.writeString(config,"provider: openai-compatible\nmodel: main-fixture\napi-key: fake-main-key\nbase-url: "+url(main)+"\nweb:\n  enabled: false\npermissions:\n  mode: auto\n  reviewer:\n    provider: openai-compatible\n    model: reviewer-fixture\n    api-key: fake-review-key\n    base-url: "+url(reviewer)+"\n");
            String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
            var command=List.of(Processes.javaTool("java"),"-Dfile.encoding=UTF-8","-cp",classpath,HarnessCli.class.getName(),"--workspace",workspace.toString(),"--config",config.toString(),"--no-stream","--quiet","--no-color","--json","--approval-mode","auto","run","修复项目并检查工作区状态");
            var output=HostE2E.launch(command,workspace,Duration.ofSeconds(30),new TraceRedactor(List.of("fake-main-key","fake-review-key")),run);
            assertFalse(output.timedOut());assertEquals(0,output.exitCode(),Files.readString(run.resolve("cli.stderr.log")));
            assertEquals(3,requests.size(),"拒绝原因必须返回模型，脚本才会发出安全查询");
            String denial=lastTool(requests.get(1));
            assertTrue(denial.contains("命令未获批准"),denial);assertTrue(denial.contains("自动审核："),denial);
            assertTrue(denial.contains(kind.equals("local")?"Maven 参数":"审核子智能体建议人工确认"),denial);
            assertTrue(denial.contains("mvn -B test"),denial);assertTrue(denial.contains("不要换写法重试"),denial);
            assertTrue(lastTool(requests.get(2)).contains("退出码：0"));
            assertEquals(kind.equals("local")?0:1,reviews.size());
            assertFalse(output.stdout().contains("fake-main-key"));assertFalse(output.stdout().contains("fake-review-key"));
        } finally {main.stop(0);reviewer.stop(0);}
    }
    private static Map<String,Object> tool(String id,String command) throws java.io.IOException {
        return Map.of("role","assistant","content","执行固定测试命令","tool_calls",List.of(Map.of("id",id,"type","function","function",Map.of("name","run_command","arguments",EvalRunner.JSON.writeValueAsString(Map.of("command",command))))));
    }
    private static String lastTool(JsonNode request) {
        JsonNode messages=request.path("messages");
        for(int i=messages.size()-1;i>=0;i--)if(messages.get(i).path("role").asText().equals("tool"))return messages.get(i).path("content").asText();
        return "";
    }
    private static String url(HttpServer server){return "http://127.0.0.1:"+server.getAddress().getPort()+"/v1";}
    private static void reply(HttpExchange exchange,Map<String,Object> message) throws java.io.IOException {
        byte[] bytes=EvalRunner.JSON.writeValueAsBytes(Map.of("choices",List.of(Map.of("message",message,"finish_reason",message.containsKey("tool_calls")?"tool_calls":"stop")),"usage",Map.of("prompt_tokens",11,"completion_tokens",4)));
        exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
    }
}

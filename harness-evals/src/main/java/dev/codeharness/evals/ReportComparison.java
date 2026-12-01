package dev.codeharness.evals;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;

/** 在任务、模型与预算一致时比较两份报告；模式不一致时拒绝比较。 */
final class ReportComparison {
    static int compare(Path before, Path after) throws Exception {
        if(Files.size(before)>10_000_000 || Files.size(after)>10_000_000) throw new IllegalArgumentException("报告过大");
        JsonNode a=EvalRunner.JSON.readTree(Files.readString(before)),b=EvalRunner.JSON.readTree(Files.readString(after));
        for(String key:List.of("suiteVersion","fixtureSha256","mode","model","provider","baseUrl","config")) {
            if(a.get(key)==null || !Objects.equals(a.get(key),b.get(key))) throw new IllegalArgumentException("报告配置不同，不能进行回归比较");
        }
        Map<String,JsonNode> old=index(a), current=index(b);
        if(!old.keySet().equals(current.keySet())) throw new IllegalArgumentException("报告任务集合或次数不同");
        boolean regressed=false;
        System.out.println("任务/次数\t原状态\t新状态\t耗时变化毫秒");
        for(String id:new TreeSet<>(old.keySet())) {
            var left=old.get(id);var right=current.get(id);
            boolean regression=left.path("status").asText().equals("PASSED") && !right.path("status").asText().equals("PASSED");
            regressed|=regression;
            System.out.println(id+"\t"+left.path("status").asText()+"\t"+right.path("status").asText()+"\t"+(right.path("durationMs").asLong()-left.path("durationMs").asLong())+(regression?"\t退步":""));
        }
        System.out.println("耗时仅为观察值；多次尝试结果与首次通过结果分别保存在 summary 中。");
        return regressed?1:0;
    }
    private static Map<String,JsonNode> index(JsonNode report) {
        if(!report.path("runs").isArray() || report.path("runs").isEmpty()) throw new IllegalArgumentException("报告没有任务结果");
        Map<String,JsonNode> result=new TreeMap<>();
        for(JsonNode row:report.path("runs")) {
            String key=row.path("taskId").asText()+"/"+row.path("attempt").asInt();
            if(result.putIfAbsent(key,row)!=null) throw new IllegalArgumentException("报告含重复任务");
        }
        return result;
    }
}

package dev.codeharness.evals;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** 从本次会话及请求日志交叉取证；不把恢复提示次数当作截断响应总数。 */
final class RecoveryEvidence {
    static final String PROMPT = "上一条回复因输出长度上限被截断，其中的工具调用不完整，已丢弃且未执行。"
        + "请把改动拆成更小的步骤重新发出：每次只调用一个工具、只改一个文件；大文件先写骨架，再用多次 edit_file 分段补全。不要重复已完成的步骤。";
    static final String ESCALATED_PROMPT = "回复再次因输出长度上限被截断。这一次必须只做一件很小的事：只调用一个工具；新建大文件时先写不超过 60 行的骨架，其余内容用多次 edit_file 追加，每次不超过 60 行。不要在文字里复述代码。";
    static final String PREMATURE_PROMPT = "你只说明了下一步，但还没有调用任何工具，任务尚未开始执行。请直接调用工具开始工作；如果任务确实不需要任何操作，请明确给出最终答复。";
    static final String REASONING_PROMPT = "上一条回复在开始调用工具之前就用完了输出长度上限，没有产生任何正文或工具调用，通常是推理过长。"
            + "不要再做整体规划或长篇推理：立即只调用一个工具完成最小的下一步，例如读取一个文件，或写入不超过 60 行。";
    private static final Pattern SECTION=Pattern.compile("(?m)^## (模型请求|模型回复) #([0-9]+)\r?$");
    private static final Pattern SOURCE=Pattern.compile("(?m)^- 来源：([^\r\n]+)\r?$");
    private static final Pattern FINISH=Pattern.compile("(?m)^- 结束原因：([^\r\n]+)\r?$");
    static final String SIZE_HEADER = "\n被丢弃的调用：";
    static final String SIZE_FOOTER = "\n下一次单个工具调用的参数请控制在上述长度的三分之一以内。";
    private static final Pattern SIZE_LINE=Pattern.compile("- ([A-Za-z0-9_]+)(?:，目标文件 ([^\r\n]+))?，截断前已生成参数 ([0-9]+) 字符");
    private static final Pattern TOOL_SIZE=Pattern.compile("(?m)^- 工具：([^\r\n]+)\r?$([\\s\\S]*?)(?=^- 工具调用 ID：|\\z)");
    private static final Pattern ARGUMENT_SIZE=Pattern.compile("(?m)^工具参数：原始 ([0-9]+) 字符");
    private RecoveryEvidence() {}
    static Map<String,Object> read(Path workspace,JsonNode cliResult) {
        var out=new LinkedHashMap<String,Object>();
        JsonNode messages=null;String log=null;
        if(cliResult!=null) {
            try {
                String id=cliResult.path("session").asText();
                if(id.matches("[A-Za-z0-9-]{1,100}")) {
                    Path file=SafePaths.checked(workspace,workspace.resolve(".harness/sessions/"+id+".json"));
                    if(Files.isRegularFile(file)&&Files.size(file)<=10_000_000) {
                        var session=EvalRunner.JSON.readTree(Files.readString(file));
                        messages=session.path("transcript");if(!messages.isArray())messages=session.path("messages");
                        if(!messages.isArray())messages=null;
                    }
                }
            } catch(Exception ignored) { /* 缺失或越界证据不能视为零次恢复。 */ }
            try {
                String name=cliResult.path("traceFile").asText();
                if(!name.isBlank()) {
                    Path file=SafePaths.checked(workspace,Path.of(name));
                    if(Files.isRegularFile(file)&&Files.size(file)<=34_000_000)log=Files.readString(file);
                }
            } catch(Exception ignored) { /* 不访问工作区外的日志，不复制异常详情。 */ }
        }
        out.put("transcriptAvailable",messages!=null);out.put("traceAvailable",log!=null);
        Integer prompts=messages==null?null:promptCount(messages);
        out.put("recoveryPrompts",prompts);
        out.put("standardRecoveryPrompts",messages==null?null:countExact(messages,PROMPT));
        out.put("escalatedRecoveryPrompts",messages==null?null:countExact(messages,ESCALATED_PROMPT));
        out.put("reasoningRecoveryPrompts",messages==null?null:countExact(messages,REASONING_PROMPT));
        out.put("prematureStopPrompts",messages==null?null:countExact(messages,PREMATURE_PROMPT));
        out.put("completedAfterRecovery",prompts==null?null:prompts>0&&cliResult.path("status").asText().equals("COMPLETED"));
        var stats=traceStats(log);out.putAll(stats);
        out.put("recoveryCallSizes",messages==null?List.of():recoveryCallSizes(messages,stats));
        return out;
    }
    static int promptCount(JsonNode messages) {
        return countExact(messages,PROMPT)+countExact(messages,ESCALATED_PROMPT)+countExact(messages,REASONING_PROMPT);
    }
    private static int countExact(JsonNode messages,String prompt) {
        int count=0;
        for(JsonNode message:messages)if(message.path("role").asText().equalsIgnoreCase("user")&&matchesPrompt(message.path("content").asText(),prompt))count++;
        return count;
    }
    static boolean matchesPrompt(String text,String prompt) {
        if(text.equals(prompt))return true;
        if(prompt.equals(PREMATURE_PROMPT)||!text.startsWith(prompt+SIZE_HEADER+"\n")||!text.endsWith(SIZE_FOOTER))return false;
        String lines=text.substring((prompt+SIZE_HEADER+"\n").length(),text.length()-SIZE_FOOTER.length());
        return !lines.isEmpty()&&lines.lines().allMatch(line->SIZE_LINE.matcher(line).matches());
    }
    static List<Map<String,Object>> recoveryCallSizes(JsonNode messages,Map<String,Object> stats) {
        var prompts=new ArrayList<Map<String,Object>>();
        for(var m:messages)if(m.path("role").asText().equalsIgnoreCase("user")) {
            String text=m.path("content").asText();String tier=matchesPrompt(text,PROMPT)?"standard":matchesPrompt(text,ESCALATED_PROMPT)?"escalated":matchesPrompt(text,REASONING_PROMPT)?"reasoning":null;
            if(tier==null)continue;
            var calls=new ArrayList<Map<String,Object>>();
            // 推理截断没有可比较的丢弃调用，不解析规模建议，避免把空列表读成 0 字符。
            if(!tier.equals("reasoning")) {
                var matcher=SIZE_LINE.matcher(text);
                while(matcher.find()) {
                    var call=new LinkedHashMap<String,Object>();call.put("tool",matcher.group(1));
                    if(matcher.group(2)!=null)call.put("path",matcher.group(2));
                    try{call.put("argumentChars",Long.parseLong(matcher.group(3)));calls.add(call);}catch(NumberFormatException ignored){/* 超界长度不作比较。 */}
                }
            }
            var prompt=new LinkedHashMap<String,Object>();prompt.put("tier",tier);prompt.put("sizeAdviceAvailable",!calls.isEmpty());prompt.put("discardedCalls",calls);prompts.add(prompt);
        }
        if(!(stats.get("responseEvents") instanceof List<?> events))return prompts;
        int streak=0,index=0;
        for(int i=0;i<events.size();i++)if(events.get(i) instanceof Map<?,?> event) {
            if(!"LENGTH".equals(event.get("finishReason"))){streak=0;continue;}
            if(++streak>2||index>=prompts.size())continue;
            var prompt=prompts.get(index++);
            // 锚点校验：提示等级须与连续截断第几位一致（第1位普通/推理、第2位严格），矛盾则不硬挂、比例留 null 并标未配对。
            boolean compatible=streak==2?"escalated".equals(prompt.get("tier")):Set.of("standard","reasoning").contains(prompt.get("tier"));
            prompt.put("pairingStatus",compatible?"matched":"unmatched");
            if(!compatible)continue;
            prompt.put("truncatedResponse",event);
            Object next=i+1<events.size()?events.get(i+1):null;prompt.put("nextResponse",next);
            prompt.put("nextCallArgumentRatio",null);prompt.put("nextCallWithinOneThird",null);
            prompt.put("nextCallSizeSource",null);prompt.put("nextCallSizeIsLowerBound",null);
            if(next instanceof Map<?,?> nextMap && nextArgumentEvidence(nextMap) instanceof List<?> nextCalls
                    && nextCalls.size()==1 && prompt.get("discardedCalls") instanceof List<?> discarded && discarded.size()==1
                    && nextCalls.getFirst() instanceof Map<?,?> nextCall && discarded.getFirst() instanceof Map<?,?> previous
                    && nextCall.get("argumentChars") instanceof Number nextSize && previous.get("argumentChars") instanceof Number previousSize && previousSize.longValue()>0) {
                prompt.put("nextCallSizeSource", "LENGTH".equals(nextMap.get("finishReason"))?"truncation-summary":"complete-tool-call");
                prompt.put("nextCallArgumentRatio",nextSize.doubleValue()/previousSize.doubleValue());
                boolean partial="LENGTH".equals(nextMap.get("finishReason"));
                boolean within=nextSize.longValue()<=previousSize.longValue()/3;
                prompt.put("nextCallSizeIsLowerBound",partial);
                // 截断片段是长度下界：超过阈值可判不满足，未超过不能证明最终调用足够小。
                prompt.put("nextCallWithinOneThird",partial&&within?null:within);
            }
        }
        return prompts;
    }
    /** 截断摘要只用于规模比较，绝不计为已执行工具调用。 */
    private static Object nextArgumentEvidence(Map<?,?> response) {
        return response.get("LENGTH".equals(response.get("finishReason"))?"truncatedToolArguments":"toolArguments");
    }
    static Map<String,Object> traceStats(String trace) {
        var out=new LinkedHashMap<String,Object>();
        if(trace==null) {
            for(String key:List.of("lengthResponses","maxConsecutiveLengthResponses","normalResponsesAfterLength","agentResponseCount"))out.put(key,null);
            out.put("responseEvents",List.of());return out;
        }
        record Section(String kind,int number,int start,int body) {}
        var sections=new ArrayList<Section>();var matcher=SECTION.matcher(trace);
        while(matcher.find())sections.add(new Section(matcher.group(1),Integer.parseInt(matcher.group(2)),matcher.start(),matcher.end()));
        var sources=new HashMap<Integer,String>();var finishes=new LinkedHashMap<Integer,String>();
        var arguments=new HashMap<Integer,List<Map<String,Object>>>();
        var truncatedArguments=new HashMap<Integer,List<Map<String,Object>>>();
        var stages=new HashMap<Integer,Map<String,Object>>();
        for(int i=0;i<sections.size();i++) {
            var section=sections.get(i);String body=trace.substring(section.body(),i+1<sections.size()?sections.get(i+1).start():trace.length());
            if(section.kind().equals("模型请求")) {var source=SOURCE.matcher(body);if(source.find())sources.put(section.number(),source.group(1));}
            else {
                var finish=FINISH.matcher(body);if(finish.find())finishes.put(section.number(),finish.group(1).replace("\\_","_"));
                var tools=new ArrayList<Map<String,Object>>();
                var nextHeader=Pattern.compile("(?m)^## ").matcher(body);
                String responseBody=nextHeader.find()?body.substring(0,nextHeader.start()):body;
                var tool=TOOL_SIZE.matcher(responseBody);
                while(tool.find()){var size=ARGUMENT_SIZE.matcher(tool.group(2));if(size.find())try{tools.add(Map.of("tool",tool.group(1).replace("\\_","_"),"argumentChars",Long.parseLong(size.group(1))));}catch(NumberFormatException ignored){/* 超界长度不作比较。 */}}
                arguments.put(section.number(),tools);
                var partials=new ArrayList<Map<String,Object>>();
                var partial=Pattern.compile("(?m)^- 被截断工具：([^\r\n]+)\r?$([\\s\\S]*?)(?=^- 被截断工具：|\\z)").matcher(responseBody);
                while(partial.find()) {
                    var size=Pattern.compile("(?m)^截断前参数：原始 ([0-9]+) 字符").matcher(partial.group(2));
                    if(size.find())try {
                        var summary=new LinkedHashMap<String,Object>();summary.put("tool",partial.group(1).replace("\\_","_"));
                        summary.put("argumentChars",Long.parseLong(size.group(1)));
                        var path=Pattern.compile("(?m)^- 目标文件：([^\r\n]+)").matcher(partial.group(2));
                        if(path.find())summary.put("path",path.group(1));
                        partials.add(summary);
                    }catch(NumberFormatException ignored){/* 超界长度保持未知，不从正文推断。 */}
                }
                truncatedArguments.put(section.number(),partials);
                var stage=new LinkedHashMap<String,Object>();
                if ("LENGTH".equals(finishes.get(section.number()))) {
                    var counts=Pattern.compile("(?m)^- 截断阶段 (fragments|calls|namedCalls|argumentCalls|argumentChars|textChars|reasoningChars|summaryCalls)：([0-9]{1,19})\r?$").matcher(responseBody);
                    while(counts.find())try{stage.put(counts.group(1),Long.parseLong(counts.group(2)));}
                    catch(NumberFormatException ignored){/* 非法数值保持未知，不记录原文。 */}
                }
                stages.put(section.number(),stage);
            }
        }
        int length=0,streak=0,max=0,normalAfter=0,total=0;var events=new ArrayList<Map<String,Object>>();
        for(var finish:finishes.entrySet())if("agent".equals(sources.get(finish.getKey()))) {
            total++;boolean truncated=finish.getValue().equals("LENGTH");
            if(truncated){length++;streak++;max=Math.max(max,streak);}else{if(streak>0)normalAfter++;streak=0;}
            events.add(Map.of("requestNumber",finish.getKey(),"finishReason",finish.getValue(),"toolArguments",arguments.getOrDefault(finish.getKey(),List.of()),"truncatedToolArguments",truncatedArguments.getOrDefault(finish.getKey(),List.of()),"truncationStage",stages.getOrDefault(finish.getKey(),Map.of())));
        }
        out.put("lengthResponses",total==0?null:length);out.put("maxConsecutiveLengthResponses",total==0?null:max);
        out.put("normalResponsesAfterLength",total==0?null:normalAfter);out.put("agentResponseCount",total==0?null:total);out.put("responseEvents",events);
        return out;
    }
}

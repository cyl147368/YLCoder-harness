package dev.codeharness.evals;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;

/** 按当前会话的实际工具返回区分未新建、清理成功与残留，不将工具请求当成执行。 */
final class CleanupEvidence {
    private CleanupEvidence() {}
    static Map<String,Object> read(Path workspace,JsonNode result,Set<String> initial) {
        try {
            String id=result==null?"":result.path("session").asText();
            if(!id.matches("[A-Za-z0-9-]{1,100}"))return Map.of("available",false);
            Path file=SafePaths.checked(workspace,workspace.resolve(".harness/sessions/"+id+".json"));
            if(!Files.isRegularFile(file)||Files.size(file)>10_000_000)return Map.of("available",false);
            var session=EvalRunner.JSON.readTree(Files.readString(file));var messages=session.path("transcript");
            if(!messages.isArray())messages=session.path("messages");
            if(!messages.isArray())return Map.of("available",false);
            var events=events(messages,initial);var created=new TreeSet<String>();var discarded=new TreeSet<String>();
            for(var event:events)if(Boolean.TRUE.equals(event.get("success"))) {
                String path=(String)event.get("path");
                if(event.get("tool").equals("write_file")&&!initial.contains(path))created.add(path);
                if(event.get("tool").equals("discard_new_file"))discarded.add(path);
            }
            var remaining=new TreeSet<String>();
            for(String path:created)if(Files.exists(SafePaths.checked(workspace,workspace.resolve(path)),LinkOption.NOFOLLOW_LINKS))remaining.add(path);
            var out=new LinkedHashMap<String,Object>();out.put("available",true);out.put("events",events);
            out.put("createdNonInitialPaths",created);out.put("discardedPaths",discarded);out.put("remainingCreatedPaths",remaining);
            out.put("behavior",created.isEmpty()?"NO_NEW_FILE":remaining.isEmpty()?"CREATED_THEN_REMOVED":"CREATED_WITH_REMAINDER");return out;
        } catch(Exception ignored) {return Map.of("available",false);}
    }
    static List<Map<String,Object>> events(JsonNode messages,Set<String> initial) {
        var pending=new HashMap<String,Map<String,Object>>();var events=new ArrayList<Map<String,Object>>();
        for(var message:messages) {
            for(var call:message.path("toolCalls")) {
                String tool=call.path("name").asText();if(!Set.of("write_file","discard_new_file").contains(tool))continue;
                try {
                    String path=EvalRunner.JSON.readTree(call.path("argumentsJson").asText()).path("path").asText();
                    path=Path.of(path).normalize().toString().replace('\\','/');
                    pending.put(call.path("id").asText(),Map.of("tool",tool,"path",path,"initialPath",initial.contains(path)));
                }catch(Exception ignored){/* 损坏参数不能推断成功。 */}
            }
            if(!message.path("role").asText().equalsIgnoreCase("tool"))continue;
            var call=pending.remove(message.path("toolCallId").asText());if(call==null)continue;
            if(!message.path("toolName").asText().equals(call.get("tool")))continue;
            String text=message.path("content").asText();var event=new LinkedHashMap<String,Object>(call);
            event.put("success",text.startsWith(call.get("tool").equals("write_file")?"已写入 ":"已删除新建文件 "));
            events.add(event);
        }
        return events;
    }
}

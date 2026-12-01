package dev.codeharness.evals;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
class CleanupEvidenceTest {
 @TempDir Path temporary;
 @Test void actualResultsDistinguishCreationCleanupAndResidue() throws Exception {
  for(boolean remove:List.of(false,true)) {
   Path workspace=Files.createDirectory(temporary.resolve("w"+remove));
   var messages=EvalRunner.JSON.createArrayNode();
   call(messages,"w","write_file");reply(messages,"w","write_file","已写入 文件");
   call(messages,"d","discard_new_file");reply(messages,"d","discard_new_file",remove?"已删除新建文件 文件":"工具失败：拒绝");
   SafePaths.write(workspace,".harness/sessions/current.json",EvalRunner.JSON.writeValueAsString(Map.of("transcript",messages)));
   if(!remove)SafePaths.write(workspace,"target/verify/Check.java","class Check {}");
   var evidence=CleanupEvidence.read(workspace,EvalRunner.JSON.valueToTree(Map.of("session","current")),Set.of());
   assertEquals(remove?"CREATED_THEN_REMOVED":"CREATED_WITH_REMAINDER",evidence.get("behavior"));
   assertEquals(remove?Set.of("target/verify/Check.java"):Set.of(),evidence.get("discardedPaths"));
  }
 }
 @Test void requestsAndFailedWritesDoNotProveCreation() throws Exception {
  var messages=EvalRunner.JSON.createArrayNode();call(messages,"w","write_file");reply(messages,"w","write_file","工具失败：拒绝");call(messages,"pending","write_file");
  assertEquals(1,CleanupEvidence.events(messages,Set.of()).size());
  assertEquals(false,CleanupEvidence.events(messages,Set.of()).getFirst().get("success"));
  assertEquals(false,CleanupEvidence.read(temporary,null,Set.of()).get("available"));
 }
 private static void call(com.fasterxml.jackson.databind.node.ArrayNode messages,String id,String tool) throws Exception {
  messages.add(EvalRunner.JSON.valueToTree(Map.of("role","ASSISTANT","toolCalls",List.of(Map.of("id",id,"name",tool,"argumentsJson",EvalRunner.JSON.writeValueAsString(Map.of("path","target/verify/Check.java")))))));
 }
 private static void reply(com.fasterxml.jackson.databind.node.ArrayNode messages,String id,String tool,String text) {
  messages.add(EvalRunner.JSON.valueToTree(Map.of("role","TOOL","toolCallId",id,"toolName",tool,"content",text)));
 }
}

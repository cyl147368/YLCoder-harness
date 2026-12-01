package dev.codeharness.evals;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
class DeepTasksTest {
 @TempDir Path temporary;
 @Test void deepSuiteDoesNotChangeExistingTaskSelection(){
  assertEquals(List.of("C15","C16","C17","C18","C19"),HostE2E.selectTasks("deep",null).stream().map(CodingTasks.Task::id).toList());
  assertEquals(14,CodingTasks.all().size());assertEquals(4,HostE2E.selectTasks("expert",null).size());
  assertThrows(IllegalArgumentException.class,()->HostE2E.selectTasks("deep","C13"));
 }
 @Test void initialReferenceAndPlausibleMutantsAreDistinguished() throws Exception {
  for(var task:DeepTasks.all()) {
   Path run=Files.createDirectory(temporary.resolve(task.id()));Files.createDirectory(run.resolve("workspace"));
   String smoke=DeepTasks.smoke(task.id()).replace("org.junit.jupiter.api.Assertions.assertTrue(","check(").replace("org.junit.jupiter.api.Assertions.assertEquals(","eq(");
   if(smoke.contains("org.junit.jupiter"))throw new AssertionError(task.id()+" smoke 仍包含未转换断言："+smoke);
   String publicChecker="public class Acceptance {static int step;static void check(boolean b){step++;if(!b)throw new AssertionError(\"PUBLIC CHECK #\"+step);}static void eq(Object a,Object b){if(a instanceof Number x&&b instanceof Number y)check(new java.math.BigDecimal(x.toString()).compareTo(new java.math.BigDecimal(y.toString()))==0);else check(java.util.Objects.equals(a,b));}public static void main(String[] args){"+smoke+"System.out.println(\"__EVAL_WITNESS__\");}}";
   var publicTask=new CodingTasks.Task(task.id(),task.prompt(),task.initial(),task.repaired(),publicChecker);
   write(run,task.initial());assertFalse(Acceptance.verify(publicTask,run,false,null).acceptancePassed());assertFalse(Acceptance.verify(task,run,false,null).acceptancePassed());
   write(run,task.repaired());var publicVerdict=Acceptance.verify(publicTask,run,false,null);assertTrue(publicVerdict.acceptancePassed(),task.id()+"参考公开测试 "+publicVerdict);var referenceVerdict=Acceptance.verify(task,run,false,null);if(!referenceVerdict.acceptancePassed()){String build=java.nio.file.Files.exists(run.resolve("build.log"))?java.nio.file.Files.readString(run.resolve("build.log"),java.nio.charset.StandardCharsets.UTF_8):"<无 build.log>";String acceptance=java.nio.file.Files.exists(run.resolve("acceptance.log"))?java.nio.file.Files.readString(run.resolve("acceptance.log"),java.nio.charset.StandardCharsets.UTF_8):"<无 acceptance.log>";throw new AssertionError(task.id()+"诊断\n"+java.nio.file.Files.readString(run.resolve("validation/Acceptance.java"),java.nio.charset.StandardCharsets.UTF_8)+"\n--- build.log ---\n"+build+"\n--- acceptance.log ---\n"+acceptance+"\n"+referenceVerdict);}
   var mutant=new HashMap<>(task.repaired());
   String name=switch(task.id()){case "C15"->"src/main/java/Transaction.java";case "C16"->"src/main/java/LeaseQueue.java";case "C17"->"src/main/java/PriorityLeaseQueue.java";case "C18"->"src/main/java/VersionedCache.java";case "C19"->"src/main/java/EventDispatcher.java";default->throw new IllegalArgumentException();};
   String before=switch(task.id()){case "C15"->"var keys=new HashSet<>(reads);keys.addAll(writes.keySet());";case "C16"->"now >= e.deadline";case "C17"->"filter(x->x.tenant.equals(tenant)&&!x.leased&&x.ready<=now)";case "C18"->"for(var change:changes){long version=nextVersion++;values.put(change.key(),new Value(change.replacement(),version));}";case "C19"->"item.ready=sat(clock.getAsLong(),delayMillis);item.order=++nextOrder;order.remove(sequence);order.add(sequence);return true;";default->throw new IllegalArgumentException();};
   String after=switch(task.id()){case "C15"->"var keys=new HashSet<>(writes.keySet());";case "C16"->"now > e.deadline";case "C17"->"filter(x->x.tenant.equals(tenant)&&x.ready<=now)";case "C18"->"long version=nextVersion++;for(var change:changes){values.put(change.key(),new Value(change.replacement(),version));}";case "C19"->"item.ready=sat(clock.getAsLong(),delayMillis);item.order=++nextOrder;order.remove(sequence);order.add(0,sequence);return true;";default->throw new IllegalArgumentException();};
   assertTrue(mutant.get(name).contains(before));mutant.put(name,mutant.get(name).replace(before,after));write(run,mutant);
   assertTrue(Acceptance.verify(publicTask,run,false,null).acceptancePassed(),task.id()+"部分修复通过公开测试");
   var rejected=Acceptance.verify(task,run,false,null);assertTrue(rejected.buildPassed());assertFalse(rejected.acceptancePassed(),task.id()+"独立验收拒绝部分修复");
  }
 }
 private static void write(Path run,Map<String,String> sources) throws Exception {for(var e:sources.entrySet())SafePaths.write(run,"workspace/"+e.getKey(),e.getValue());}
}

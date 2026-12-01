package dev.codeharness.evals;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 除错误初始代码外，还用能通过公开测试的部分修复检验独立验收的区分度。 */
class ExpertTasksTest {
    @TempDir Path temporary;
    @ParameterizedTest(name="专家任务 {0} 的公开测试与缺陷变异对照")
    @ValueSource(strings={"C11","C12","C13","C14"})
    void publicTestsAndPartialRepairs(String id) throws Exception {
        var task=ExpertTasks.all().stream().filter(t->t.id().equals(id)).findFirst().orElseThrow();
        Path run=Files.createDirectory(temporary.resolve(id));Files.createDirectory(run.resolve("workspace"));
        String body=ExpertTasks.smoke(id)
            .replace("org.junit.jupiter.api.Assertions.assertEquals(","eq(")
            .replace("org.junit.jupiter.api.Assertions.assertTrue(","check(")
            .replace("org.junit.jupiter.api.Assertions.assertNull(","nil(")
            .replace("org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,","bad(");
        String checker="public class Acceptance {static void eq(Object a,Object b){if(!java.util.Objects.equals(a,b))throw new AssertionError();}static void check(boolean b){if(!b)throw new AssertionError();}static void nil(Object v){check(v==null);}static void bad(Runnable r){try{r.run();}catch(IllegalArgumentException e){return;}throw new AssertionError();}public static void main(String[] args){"+body+"System.out.println(\"__EVAL_WITNESS__\");}}";
        var publicTask=new CodingTasks.Task(id,task.prompt(),task.initial(),task.repaired(),checker);
        write(run,task.initial());assertFalse(Acceptance.verify(publicTask,run,false,null).acceptancePassed(),id+" 公开测试必须暴露初始缺陷");
        write(run,task.repaired());assertTrue(Acceptance.verify(publicTask,run,false,null).acceptancePassed(),id+" 参考修复必须通过公开测试");
        var mutant=new HashMap<>(task.repaired());
        switch(id) {
            case "C11" -> change(mutant,"Ledger.java","Map.copyOf(balances)","Collections.unmodifiableMap(balances)");
            case "C12" -> change(mutant,"TtlCache.java","Entry e=values.get(key);return e==null?null:e.value();","Entry e=values.get(key);if(e!=null)values.put(key,new Entry(e.value(),clock.getAsLong()+ttl));return e==null?null:e.value();");
            case "C13" -> change(mutant,"FrameDecoder.java","CodingErrorAction.REPORT","CodingErrorAction.REPLACE");
            case "C14" -> change(mutant,"ExpressionParser.java","n=Math.addExact(n,term())","n=n+term()");
            default -> throw new AssertionError(id);
        }
        write(run,mutant);
        assertTrue(Acceptance.verify(publicTask,run,false,null).acceptancePassed(),id+" 部分修复应能通过公开测试");
        var result=Acceptance.verify(task,run,false,null);
        assertTrue(result.buildPassed(),id+" 部分修复必须可编译，不能因语法错误被拒");
        assertFalse(result.acceptancePassed(),id+" 独立验收必须拒绝部分修复");
    }
    private static void change(Map<String,String> sources,String name,String before,String after) {
        String key="src/main/java/"+name;
        assertTrue(sources.get(key).contains(before),"变异位置必须存在");
        sources.put(key,sources.get(key).replace(before,after));
    }
    private static void write(Path run,Map<String,String> sources) throws Exception {
        for(var e:sources.entrySet())SafePaths.write(run,"workspace/"+e.getKey(),e.getValue());
    }
}

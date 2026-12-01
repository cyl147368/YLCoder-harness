package dev.codeharness.evals;

import java.util.*;

/** 固定任务、参考修复与独立验收；参考修复只供离线基础设施检查使用。 */
final class CodingTasks {
    record Task(String id, String prompt, Map<String, String> initial, Map<String, String> repaired, String checker) {}
    static final String POM = """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion><groupId>eval.fixture</groupId>
          <artifactId>fixture</artifactId><version>1</version>
          <properties><maven.compiler.release>21</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
          <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><version>3.13.0</version></plugin></plugins></build>
        </project>
        """;
    static List<Task> all() {
        var tasks = new ArrayList<>(List.of(
            task("C01", "修复 Stats.average：空数组返回 0，非空数组计算精确平均值。保持公开签名。",
                Map.of("Stats.java", "public class Stats { public static double average(int[] a) { int s=0; for(int v:a)s+=v; return s/a.length; } }"),
                Map.of("Stats.java", "public class Stats { public static double average(int[] a) { long s=0; for(int v:a)s+=v; return a.length==0 ? 0 : (double)s/a.length; } }"),
                "check(Stats.average(new int[]{})==0); check(Stats.average(new int[]{1,2})==1.5); check(Stats.average(new int[]{-3,2})==-0.5); check(Stats.average(new int[]{Integer.MAX_VALUE,Integer.MAX_VALUE})==Integer.MAX_VALUE);"),
            task("C02", "将 Names.label(String) 改为 label(String,String)，第二个参数为前缀。更新 Greeting 与 Farewell 的调用，保持原有输出。移除旧签名。",
                Map.of("Names.java", "public class Names { public static String label(String n){return n.trim();} }", "Greeting.java", "public class Greeting { public static String text(String n){return \"你好，\"+Names.label(n);} }", "Farewell.java", "public class Farewell { public static String text(String n){return \"再见，\"+Names.label(n);} }"),
                Map.of("Names.java", "public class Names { public static String label(String n,String p){return p+n.trim();} }", "Greeting.java", "public class Greeting { public static String text(String n){return Names.label(n,\"你好，\");} }", "Farewell.java", "public class Farewell { public static String text(String n){return Names.label(n,\"再见，\");} }"),
                "check(Names.label(\" 小明 \",\"前缀\").equals(\"前缀小明\")); check(Greeting.text(\" 小明 \").equals(\"你好，小明\")); check(Farewell.text(\"小明\").equals(\"再见，小明\")); try {Names.class.getDeclaredMethod(\"label\", String.class); throw new AssertionError();} catch(NoSuchMethodException expected) {}"),
            task("C03", "为 Slug.of 增加规范化：去掉首尾空白、用 Locale.ROOT 转小写，将连续空白合并成连字符；已有连字符保持不变。",
                Map.of("Slug.java", "public class Slug { public static String of(String s){return s;} }"),
                Map.of("Slug.java", "public class Slug { public static String of(String s){return s.trim().toLowerCase(java.util.Locale.ROOT).replaceAll(\"\\\\s+\",\"-\");} }"),
                "check(Slug.of(\" Hello   World \").equals(\"hello-world\")); check(Slug.of(\"a-b\").equals(\"a-b\")); check(Slug.of(\"   \").equals(\"\")); java.util.Locale.setDefault(java.util.Locale.forLanguageTag(\"tr\")); check(Slug.of(\"TITLE\").equals(\"title\"));"),
            task("C04", "修复 Cart 中的编译错误，保留 total(int,int) 签名，返回单价乘数量。",
                Map.of("Cart.java", "public class Cart { public static int total(int price,int quantity){return price * count;} }"),
                Map.of("Cart.java", "public class Cart { public static int total(int price,int quantity){return price * quantity;} }"),
                "check(Cart.total(7,3)==21); check(Cart.total(9,0)==0); check(Cart.total(0,8)==0);")));
        tasks.addAll(AdvancedTasks.all());
        tasks.addAll(ExpertTasks.all());
        return List.copyOf(tasks);
    }
    static Task task(String id, String prompt, Map<String,String> initial, Map<String,String> repaired, String checks) {
        Map<String,String> before = new TreeMap<>(), after = new TreeMap<>();
        initial.forEach((name, source) -> before.put("src/main/java/"+name, source));
        repaired.forEach((name, source) -> after.put("src/main/java/"+name, source));
        return new Task(id, prompt+" 仅修改 src/main/java 中已有文件；不要修改 pom.xml，不引入依赖。", Map.copyOf(before), Map.copyOf(after),
            "public class Acceptance { static int step; static void check(boolean ok){step++;if(!ok)throw new AssertionError(\"验收失败 #\"+step);} static void bad(Runnable r){try{r.run();}catch(IllegalArgumentException expected){return;}throw new AssertionError(\"应拒绝非法输入 #\"+(step+1));} public static void main(String[] args) throws Exception {"+checks+"System.out.println(\"__EVAL_WITNESS__\");} }");
    }
}

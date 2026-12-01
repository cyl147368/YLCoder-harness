package dev.codeharness.evals;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 显式区分离线流程验证和真实模型评测。 */
public final class EvalMain {
    private EvalMain() {}
    public static void main(String[] arguments) {
        try {System.exit(execute(arguments));}
        catch(Exception failure) {System.err.println("评测未启动或未完成："+failure.getClass().getSimpleName()+"。请检查参数、输出路径和容器环境。");System.exit(2);}
    }
    static int execute(String[] arguments) throws Exception {
        if(arguments.length==3 && arguments[0].equals("--compare")) return ReportComparison.compare(Path.of(arguments[1]),Path.of(arguments[2]));
        if(arguments.length==0 || Arrays.asList(arguments).contains("--help")) {
            System.out.println("""
                第一层评测（Java 21）
                  --compare <旧报告.json> <新报告.json> 比较相同配置的两次评测
                  --offline | --live                 必须明确选择运行模式
                  --output <目录>                    默认 target/layer1-evals
                  --task <F01..F08|C01..C14>          可选，仅运行一个任务
                  --repeat <1..10>                   默认 1，每次使用新工作区
                  --max-requests <正整数>            默认 16
                  --max-tool-calls <正整数>          默认 30
                  --timeout-seconds <正整数>         默认 120
                真实模型模式额外要求：
                  --provider <ID> --model <模型> --credential-env <环境变量名>
                  --sandbox-image <镜像@sha256:摘要> 本地已有的 Java 21 Linux 镜像
                  --base-url <HTTPS地址>             可选，覆盖厂商默认地址
                离线模式使用已知修复，不产生模型能力分数。真实模型生成代码只在禁网受限 Docker 中验收。
                """);return 0;
        }
        Set<String> flags=Set.of("--offline","--live");
        Set<String> valued=Set.of("--output","--task","--repeat","--max-requests","--max-tool-calls","--timeout-seconds","--provider","--model","--credential-env","--sandbox-image","--base-url");
        Map<String,String> parsed=new HashMap<>();
        for(int i=0;i<arguments.length;i++) {
            String key=arguments[i];
            if(parsed.containsKey(key)) throw new IllegalArgumentException("参数重复");
            if(flags.contains(key)) parsed.put(key,"true");
            else if(valued.contains(key) && i+1<arguments.length && !arguments[i+1].startsWith("--")) parsed.put(key,arguments[++i]);
            else throw new IllegalArgumentException("参数无效或缺少值");
        }
        if(parsed.containsKey("--offline")==parsed.containsKey("--live")) throw new IllegalArgumentException("必须且只能选择一个运行模式");
        boolean live=parsed.containsKey("--live");
        String image=parsed.get("--sandbox-image");
        if(live) {
            for(String key:List.of("--provider","--model","--credential-env","--sandbox-image")) if(!parsed.containsKey(key)) throw new IllegalArgumentException("真实评测参数不完整");
            if(!image.matches("[a-zA-Z0-9][a-zA-Z0-9./:_-]*@sha256:[a-f0-9]{64}")) throw new IllegalArgumentException("必须固定容器镜像摘要");
            if(parsed.containsKey("--base-url")) {
                var uri=java.net.URI.create(parsed.get("--base-url"));
                if(!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getRawUserInfo()!=null || uri.getRawQuery()!=null || uri.getRawFragment()!=null) throw new IllegalArgumentException("厂商地址必须是无凭据的 HTTPS 地址");
            }
        } else {
            for(String key:List.of("--provider","--model","--credential-env","--sandbox-image","--base-url")) if(parsed.containsKey(key)) throw new IllegalArgumentException("离线模式不接受厂商参数");
        }
        var options=new EvalRunner.Options(Path.of(parsed.getOrDefault("--output","target/layer1-evals")),parsed.get("--task"),
            Integer.parseInt(parsed.getOrDefault("--repeat","1")),Integer.parseInt(parsed.getOrDefault("--max-requests","16")),
            Integer.parseInt(parsed.getOrDefault("--max-tool-calls","30")),Integer.parseInt(parsed.getOrDefault("--timeout-seconds","120")),
            live,parsed.get("--provider"),parsed.get("--model"),parsed.get("--base-url"),parsed.get("--credential-env"),image);
        if(live) {
            EvalRunner.credential(options);
            Path output=options.output(); Files.createDirectories(output); Path canonical=output.toRealPath();
            var inspect=Processes.run(List.of("docker","image","inspect",image),canonical,canonical.resolve("docker-preflight.log"),Duration.ofSeconds(10));
            if(inspect.exitCode()!=0) throw new IllegalStateException("Docker 不可用或指定镜像不存在");
        }
        var report=EvalRunner.run(options); return Boolean.TRUE.equals(report.get("passed"))?0:1;
    }
}

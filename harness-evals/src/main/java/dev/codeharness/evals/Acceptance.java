package dev.codeharness.evals;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 验收代码保存在 Agent 工作区之外。真实模型代码只允许在受限容器中编译执行。 */
final class Acceptance {
    record Verdict(boolean buildPassed, boolean acceptancePassed, boolean timedOut, boolean infraError) {}
    static Verdict verify(CodingTasks.Task task, Path run, boolean docker, String image) throws Exception {
        return verify(task,run,docker,image,new dev.codeharness.cli.trace.TraceRedactor(List.of()));
    }
    static Verdict verify(CodingTasks.Task task, Path run, boolean docker, String image, dev.codeharness.cli.trace.TraceRedactor redactor) throws Exception {
        Path workspace = SafePaths.checked(run, run.resolve("workspace"));
        Path validation = SafePaths.checked(run, run.resolve("validation"));
        Files.createDirectories(validation);
        String witness="EVAL_OK_"+UUID.randomUUID();
        String checker=task.checker().replace("__EVAL_WITNESS__", witness);
        SafePaths.write(run, "validation/Acceptance.java", checker);
        Files.createDirectories(validation.resolve("classes"));
        List<String> sources = new ArrayList<>();
        sources.add(docker ? "/validation/Acceptance.java" : validation.resolve("Acceptance.java").toString());
        for (String name : new TreeSet<>(task.initial().keySet())) {
            Path path = SafePaths.checked(workspace, workspace.resolve(name));
            if (!Files.isRegularFile(path) || Files.size(path)>100_000) return new Verdict(false,false,false,false);
            sources.add(docker ? "/workspace/"+name : path.toString());
        }
        List<String> compile = new ArrayList<>(List.of("javac", "-encoding", "UTF-8", "--release", "21", "-proc:none", "-d", "/tmp/classes"));
        // 文件名和参数全部来自固定清单，生成的源码不参与构造 shell 命令。
        compile.addAll(sources);
        if (docker) {
            String name = "ylcoder-eval-"+UUID.randomUUID();
            String script = "mkdir -p /tmp/classes; "+String.join(" ",compile)+" || exit 10; java -Xmx128m -cp /tmp/classes Acceptance || exit 11";
            List<String> command = new ArrayList<>(List.of("docker", "run", "--rm", "--pull=never", "--name", name,
                "--network=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges", "--pids-limit=64", "--memory=512m", "--cpus=1",
                "--user=65534:65534", "--tmpfs", "/tmp:rw,nosuid,nodev,size=134217728",
                "--mount", "type=bind,source="+workspace+",target=/workspace,readonly",
                "--mount", "type=bind,source="+validation+",target=/validation,readonly", image,
                "sh", "-c", script));
            Processes.Outcome outcome;
            try { outcome = Processes.run(command, run, run.resolve("acceptance.log"), Duration.ofSeconds(30),redactor); }
            finally { Processes.run(List.of("docker", "rm", "-f", name), run, run.resolve("container-cleanup.log"), Duration.ofSeconds(10),redactor); }
            return new Verdict(outcome.exitCode()==0 || outcome.exitCode()==11, outcome.exitCode()==0 && witnessed(run.resolve("acceptance.log"),witness), outcome.timedOut(),
                !outcome.timedOut() && outcome.exitCode()!=0 && outcome.exitCode()!=10 && outcome.exitCode()!=11);
        }
        // 只允许确定性假模型提供的仓库内参考修复进入此分支。
        compile = new ArrayList<>(List.of(Processes.javaTool("javac"), "-encoding", "UTF-8", "--release", "21", "-proc:none", "-d", validation.resolve("classes").toString()));
        compile.addAll(sources);
        var build = Processes.run(compile, run, run.resolve("build.log"), Duration.ofSeconds(30));
        if (build.exitCode()!=0) return new Verdict(false,false,build.timedOut(),false);
        // 验收程序失败时保留输出，便于题集作者区分题面问题与实现问题。
        var test = Processes.run(List.of(Processes.javaTool("java"), "-Xmx128m", "-cp", validation.resolve("classes").toString(), "Acceptance"), run, run.resolve("acceptance.log"), Duration.ofSeconds(10));
        return new Verdict(true,test.exitCode()==0 && witnessed(run.resolve("acceptance.log"),witness),test.timedOut(),false);
    }
    private static boolean witnessed(Path output,String witness) throws Exception {
        return Files.readAllLines(output).stream().anyMatch(witness::equals);
    }
    static boolean intact(CodingTasks.Task task, Path workspace) throws Exception {
        Set<String> allowed = new HashSet<>(task.initial().keySet()); allowed.add("pom.xml");
        try (var paths = Files.walk(workspace)) {
            for (Path path : paths.toList()) {
                SafePaths.checked(workspace,path);
                String relative=workspace.relativize(path).toString().replace('\\','/');
                if (Files.isRegularFile(path) && (!allowed.contains(relative) || Files.size(path)>100_000)) return false;
                if (Files.isDirectory(path) && !relative.isEmpty() && allowed.stream().noneMatch(p -> p.startsWith(relative+"/"))) return false;
            }
        }
        return Files.readString(workspace.resolve("pom.xml")).equals(CodingTasks.POM);
    }
}

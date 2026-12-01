package dev.codeharness.evals;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** 子进程始终有截止时间，输出大小受限；超时清理进程树。 */
final class Processes {
    record Outcome(int exitCode, boolean timedOut) {}
    static Outcome run(List<String> command, Path cwd, Path output, Duration timeout) throws Exception {
        return run(command,cwd,output,timeout,new dev.codeharness.cli.trace.TraceRedactor(List.of()));
    }
    static Outcome run(List<String> command, Path cwd, Path output, Duration timeout, dev.codeharness.cli.trace.TraceRedactor redactor) throws Exception {
        SafePaths.checked(cwd, output);
        ProcessBuilder builder = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true);
        Map<String,String> inherited = new HashMap<>(builder.environment());
        builder.environment().clear();
        for (String key : List.of("PATH", "Path", "SystemRoot", "WINDIR", "TEMP", "TMP", "DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_CONFIG", "HOME", "USERPROFILE")) {
            if (inherited.containsKey(key)) builder.environment().put(key, inherited.get(key));
        }
        Process process = builder.start(); process.getOutputStream().close();
        ExecutorService drain=Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        Future<byte[]> reader=drain.submit(()->{
            var sink=new java.io.ByteArrayOutputStream();
            try(var input=process.getInputStream()) {
                byte[] buffer=new byte[8192];int total=0,read;
                while((read=input.read(buffer))!=-1) {int kept=Math.min(read,Math.max(0,1_000_000-total));if(kept>0)sink.write(buffer,0,kept);total+=kept;}
            } catch(java.io.IOException closed) { /* 进程中断时管道关闭，保留已读取的有界输出。 */ }
            return sink.toByteArray();
        });
        try {
            boolean done = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if(done) reader.get(5,TimeUnit.SECONDS);
            return new Outcome(done ? process.exitValue() : -1, !done);
        } finally {
            var descendants = process.descendants().toList();
            descendants.reversed().forEach(ProcessHandle::destroyForcibly);
            if (process.isAlive()) process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            process.getInputStream().close();
            try {SafePaths.write(cwd,cwd.toAbsolutePath().normalize().relativize(output.toAbsolutePath().normalize()).toString(),redactor.text(new String(reader.get(5,TimeUnit.SECONDS),java.nio.charset.StandardCharsets.UTF_8)));}
            finally {reader.cancel(true);drain.shutdownNow();}
        }
    }
    static String javaTool(String name) {
        return Path.of(System.getProperty("java.home"), "bin", name+(windows()?".exe":"")).toString();
    }
    static boolean windows() { return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"); }
}

package dev.codeharness.evals;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;

/** 评测器自身也必须遵守工作区边界，拒绝符号链接及 Windows 联接。 */
final class SafePaths {
    static Path checked(Path root, Path path) throws IOException {
        Path base = root.toRealPath();
        Path target = path.toAbsolutePath().normalize();
        if (!target.startsWith(base)) throw new SecurityException("评测路径越界");
        Path cursor = base;
        for (Path part : base.relativize(target)) {
            cursor = cursor.resolve(part);
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(cursor) || !cursor.toRealPath().equals(cursor))
                    throw new SecurityException("评测路径包含重定向组件");
            }
        }
        return target;
    }
    static void write(Path root, String relative, String content) throws IOException {
        Path target = checked(root, root.resolve(relative));
        Files.createDirectories(target.getParent());
        checked(root, target);
        Files.writeString(target, content);
    }
    static void deleteTree(Path root, Path directory) throws IOException {
        Path target = checked(root, directory);
        if (target.equals(root.toRealPath())) throw new SecurityException("不能删除评测根目录");
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                checked(root, file); Files.delete(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                checked(root, dir); Files.delete(dir); return FileVisitResult.CONTINUE;
            }
        });
    }
}

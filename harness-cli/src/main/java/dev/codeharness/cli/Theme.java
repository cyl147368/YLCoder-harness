package dev.codeharness.cli;

import java.util.Locale;

/**
 * 方案 B：低饱和 256 色语义主题。
 *
 * <p>颜色按“角色”集中定义，调用点不再散落 ANSI 字面量。支持 256 色的终端使用扩展调色板，
 * 其他终端降级为 16 色；{@code NO_COLOR} 或输出重定向时文本保持纯净。</p>
 */
final class Theme {
    private final boolean color;
    private final boolean rich;

    Theme(boolean color) { this(color, color && supports256()); }

    Theme(boolean color, boolean rich) {
        this.color = color;
        this.rich = color && rich;
    }

    /** 探测 256 色能力；传统 Windows 控制台在缺少现代终端标志时保守降级为 16 色。 */
    static boolean supports256() {
        String term = System.getenv("TERM");
        if ("dumb".equals(term)) return false;
        String colorterm = System.getenv("COLORTERM");
        if (colorterm != null) {
            String value = colorterm.toLowerCase(Locale.ROOT);
            if (value.contains("truecolor") || value.contains("24bit")) return true;
        }
        if (term != null && (term.contains("256") || term.startsWith("xterm")
                || term.startsWith("screen") || term.startsWith("tmux"))) return true;
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"))
            return System.getenv("WT_SESSION") != null || System.getenv("ANSICON") != null
                    || "ON".equals(System.getenv("ConEmuANSI"));
        return false;
    }

    String brand(String text) { return paint("1;38;5;141", "1;35", text); }
    String accent(String text) { return paint("38;5;111", "36", text); }
    String strong(String text) { return paint("1", "1", text); }
    String muted(String text) { return paint("38;5;244", "90", text); }
    String faint(String text) { return paint("38;5;250", "37", text); }
    String success(String text) { return paint("38;5;114", "32", text); }
    String warning(String text) { return paint("38;5;179", "33", text); }
    String danger(String text) { return paint("38;5;203", "31", text); }


    private String paint(String richCode, String plainCode, String text) {
        if (!color || text == null || text.isEmpty()) return text;
        return "\033[" + (rich ? richCode : plainCode) + "m" + text + "\033[0m";
    }
}

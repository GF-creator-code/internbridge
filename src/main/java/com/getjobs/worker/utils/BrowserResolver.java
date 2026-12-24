package com.getjobs.worker.utils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * 浏览器适配层：自动发现本机可用的主流浏览器，给 Playwright 选择引擎和可执行文件。
 * <p>
 * 支持范围：
 * <ul>
 *   <li>Chromium 系：Google Chrome / Microsoft Edge / Brave / Opera / Vivaldi / Chromium /
 *       360 极速 / QQ 浏览器 / 搜狗高速 / Playwright 自带 Chromium
 *       —— 这些都能通过 executablePath 直接用 Playwright 驱动</li>
 *   <li>Firefox：Playwright Firefox 构建（Playwright 只能驱动自己的 Firefox，系统版不行）</li>
 *   <li>WebKit：Playwright WebKit 构建</li>
 * </ul>
 * <p>
 * 选择顺序：显式指定（-Dinternbridge.browser=xxx 或环境变量 INTERNBRIDGE_BROWSER）优先；
 * 未指定或指定项本机不可用时走 auto：Chrome → Edge → Brave → Opera → Vivaldi → Chromium →
 * 360 / QQ / 搜狗 → Playwright Chromium → Playwright Firefox → Playwright WebKit。
 */
public final class BrowserResolver {

    /** Playwright 的三种引擎 */
    public enum Engine { CHROMIUM, FIREFOX, WEBKIT }

    /**
     * 一次解析结果。
     * engine - Playwright 引擎；executable - Chromium 系的可执行文件（Firefox/WebKit 为 null，
     * 由 Playwright 自己定位安装目录）；label - 展示名（写日志用）。
     */
    public record Choice(Engine engine, Path executable, String label) {}

    private BrowserResolver() {
    }

    /** 用户偏好：-Dinternbridge.browser 或 INTERNBRIDGE_BROWSER，默认 auto */
    public static String preference() {
        String v = System.getProperty("internbridge.browser");
        if (v == null || v.isBlank()) {
            v = System.getenv("INTERNBRIDGE_BROWSER");
        }
        return (v == null || v.isBlank()) ? "auto" : v.trim().toLowerCase(Locale.ROOT);
    }

    /** 按偏好解析浏览器；解析不到就退回 auto；auto 也找不到抛 IllegalStateException */
    public static Choice resolve() {
        String prefer = preference();
        Choice chosen = switch (prefer) {
            case "chrome", "google-chrome" -> chromium("Google Chrome", chromePaths());
            case "edge", "msedge", "microsoft-edge" -> chromium("Microsoft Edge", edgePaths());
            case "brave" -> chromium("Brave", bravePaths());
            case "opera" -> chromium("Opera", operaPaths());
            case "vivaldi" -> chromium("Vivaldi", vivaldiPaths());
            case "chromium" -> chromium("Chromium", chromiumPaths());
            case "360", "360chrome" -> chromium("360极速浏览器", domestic360Paths());
            case "qq", "qqbrowser" -> chromium("QQ浏览器", qqBrowserPaths());
            case "sogou" -> chromium("搜狗高速浏览器", sogouPaths());
            case "firefox" -> firefox();
            case "webkit" -> webkit();
            default -> null;
        };
        if (chosen != null) {
            return chosen;
        }
        Choice auto = auto();
        if (auto == null) {
            throw new IllegalStateException("找不到可用的浏览器：请安装 Chrome / Edge 等主流浏览器，"
                    + "或安装 Playwright 浏览器；也可用 -Dinternbridge.browser=chrome|edge|brave|opera|"
                    + "vivaldi|chromium|360|qq|sogou|firefox|webkit 显式指定");
        }
        return auto;
    }

    /** 自动探测：按优先级选本机可用的第一个 */
    public static Choice auto() {
        Choice c = chromium("Google Chrome", chromePaths());
        if (c == null) c = chromium("Microsoft Edge", edgePaths());
        if (c == null) c = chromium("Brave", bravePaths());
        if (c == null) c = chromium("Opera", operaPaths());
        if (c == null) c = chromium("Vivaldi", vivaldiPaths());
        if (c == null) c = chromium("Chromium", chromiumPaths());
        if (c == null) c = chromium("360极速浏览器", domestic360Paths());
        if (c == null) c = chromium("QQ浏览器", qqBrowserPaths());
        if (c == null) c = chromium("搜狗高速浏览器", sogouPaths());
        if (c == null) c = chromium("Playwright Chromium", playwrightChromiumPaths());
        if (c == null) c = firefox();
        if (c == null) c = webkit();
        return c;
    }

    // ==================== 探测方法 ====================

    private static Choice chromium(String label, List<String> paths) {
        for (String p : paths) {
            if (p == null || p.isBlank()) continue;
            try {
                Path path = Path.of(p);
                if (Files.isRegularFile(path)) {
                    return new Choice(Engine.CHROMIUM, path, label);
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static List<String> chromePaths() {
        String local = env("LOCALAPPDATA"), pf = env("ProgramFiles"), pf86 = env("ProgramFiles(x86)");
        List<String> out = new ArrayList<>();
        add(out, local == null ? null : local + "\\Google\\Chrome\\Application\\chrome.exe");
        add(out, pf == null ? null : pf + "\\Google\\Chrome\\Application\\chrome.exe");
        add(out, pf86 == null ? null : pf86 + "\\Google\\Chrome\\Application\\chrome.exe");
        add(out, "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome");
        add(out, "/usr/bin/google-chrome");
        add(out, "/usr/bin/google-chrome-stable");
        return out;
    }

    private static List<String> edgePaths() {
        String local = env("LOCALAPPDATA"), pf = env("ProgramFiles"), pf86 = env("ProgramFiles(x86)");
        List<String> out = new ArrayList<>();
        add(out, pf86 == null ? null : pf86 + "\\Microsoft\\Edge\\Application\\msedge.exe");
        add(out, pf == null ? null : pf + "\\Microsoft\\Edge\\Application\\msedge.exe");
        add(out, local == null ? null : local + "\\Microsoft\\Edge\\Application\\msedge.exe");
        add(out, "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge");
        add(out, "/usr/bin/microsoft-edge");
        add(out, "/usr/bin/microsoft-edge-stable");
        return out;
    }

    private static List<String> bravePaths() {
        String local = env("LOCALAPPDATA"), pf = env("ProgramFiles");
        List<String> out = new ArrayList<>();
        add(out, local == null ? null : local + "\\BraveSoftware\\Brave-Browser\\Application\\brave.exe");
        add(out, pf == null ? null : pf + "\\BraveSoftware\\Brave-Browser\\Application\\brave.exe");
        add(out, "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser");
        add(out, "/usr/bin/brave-browser");
        return out;
    }

    private static List<String> operaPaths() {
        String local = env("LOCALAPPDATA"), pf = env("ProgramFiles");
        List<String> out = new ArrayList<>();
        add(out, local == null ? null : local + "\\Programs\\Opera\\opera.exe");
        add(out, local == null ? null : local + "\\Programs\\Opera GX\\opera.exe");
        add(out, pf == null ? null : pf + "\\Opera\\opera.exe");
        add(out, "/Applications/Opera.app/Contents/MacOS/Opera");
        add(out, "/usr/bin/opera");
        return out;
    }

    private static List<String> vivaldiPaths() {
        String local = env("LOCALAPPDATA"), pf = env("ProgramFiles");
        List<String> out = new ArrayList<>();
        add(out, local == null ? null : local + "\\Vivaldi\\Application\\vivaldi.exe");
        add(out, pf == null ? null : pf + "\\Vivaldi\\Application\\vivaldi.exe");
        add(out, "/Applications/Vivaldi.app/Contents/MacOS/Vivaldi");
        add(out, "/usr/bin/vivaldi");
        return out;
    }

    private static List<String> chromiumPaths() {
        String local = env("LOCALAPPDATA"), pf = env("ProgramFiles");
        List<String> out = new ArrayList<>();
        add(out, local == null ? null : local + "\\Chromium\\Application\\chrome.exe");
        add(out, pf == null ? null : pf + "\\Chromium\\Application\\chrome.exe");
        add(out, "/Applications/Chromium.app/Contents/MacOS/Chromium");
        add(out, "/usr/bin/chromium");
        add(out, "/usr/bin/chromium-browser");
        return out;
    }

    private static List<String> domestic360Paths() {
        String local = env("LOCALAPPDATA"), pf = env("ProgramFiles"), pf86 = env("ProgramFiles(x86)");
        List<String> out = new ArrayList<>();
        add(out, local == null ? null : local + "\\360Chrome\\Chrome\\Application\\360chrome.exe");
        add(out, pf == null ? null : pf + "\\360Chrome\\Chrome\\Application\\360chrome.exe");
        add(out, pf86 == null ? null : pf86 + "\\360Chrome\\Chrome\\Application\\360chrome.exe");
        return out;
    }

    private static List<String> qqBrowserPaths() {
        String local = env("LOCALAPPDATA"), pf = env("ProgramFiles"), pf86 = env("ProgramFiles(x86)");
        List<String> out = new ArrayList<>();
        add(out, pf == null ? null : pf + "\\Tencent\\QQBrowser\\QQBrowser.exe");
        add(out, pf86 == null ? null : pf86 + "\\Tencent\\QQBrowser\\QQBrowser.exe");
        add(out, local == null ? null : local + "\\Tencent\\QQBrowser\\Application\\QQBrowser.exe");
        return out;
    }

    private static List<String> sogouPaths() {
        String local = env("LOCALAPPDATA"), pf = env("ProgramFiles"), pf86 = env("ProgramFiles(x86)");
        List<String> out = new ArrayList<>();
        add(out, local == null ? null : local + "\\SogouExplorer\\SogouExplorer.exe");
        add(out, pf == null ? null : pf + "\\SogouExplorer\\SogouExplorer.exe");
        add(out, pf86 == null ? null : pf86 + "\\SogouExplorer\\SogouExplorer.exe");
        return out;
    }

    // ==================== Playwright 自带浏览器 ====================

    private static Path playwrightDir() {
        String local = env("LOCALAPPDATA");
        String home = System.getProperty("user.home");
        List<String> cands = new ArrayList<>();
        if (local != null) cands.add(local + "\\ms-playwright");
        if (home != null) {
            cands.add(home + "/Library/Caches/ms-playwright");
            cands.add(home + "/.cache/ms-playwright");
        }
        for (String c : cands) {
            try {
                Path p = Path.of(c);
                if (Files.isDirectory(p)) return p;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static List<String> playwrightChromiumPaths() {
        return playwrightPaths("chromium-",
                "chrome-win64\\chrome.exe",
                "chrome-win\\chrome.exe",
                "chrome-mac\\Chromium.app\\Contents\\MacOS\\Chromium",
                "chrome-mac-arm64\\Chromium.app\\Contents\\MacOS\\Chromium",
                "chrome-linux\\chrome",
                "chrome-linux64\\chrome");
    }

    private static List<String> playwrightPaths(String dirPrefix, String... relCandidates) {
        List<String> out = new ArrayList<>();
        Path dir = playwrightDir();
        if (dir == null) return out;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(Files::isDirectory)
                    .filter(d -> d.getFileName().toString().startsWith(dirPrefix))
                    .sorted(Comparator.reverseOrder())
                    .forEach(d -> {
                        for (String rel : relCandidates) {
                            try {
                                Path exe = d.resolve(rel.replace("\\", java.io.File.separator));
                                if (Files.isRegularFile(exe)) {
                                    out.add(exe.toString());
                                    return;
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    });
        } catch (Exception ignored) {
        }
        return out;
    }

    private static Choice firefox() {
        if (!playwrightPaths("firefox-",
                "firefox\\firefox.exe", "firefox/firefox",
                "firefox/Nightly.app/Contents/MacOS/firefox").isEmpty()) {
            return new Choice(Engine.FIREFOX, null, "Playwright Firefox");
        }
        return null;
    }

    private static Choice webkit() {
        Path dir = playwrightDir();
        if (dir == null) return null;
        try (Stream<Path> s = Files.list(dir)) {
            boolean has = s.filter(Files::isDirectory)
                    .anyMatch(d -> d.getFileName().toString().startsWith("webkit-"));
            if (has) return new Choice(Engine.WEBKIT, null, "Playwright WebKit");
        } catch (Exception ignored) {
        }
        return null;
    }

    // ==================== 小工具 ====================

    private static void add(List<String> list, String v) {
        if (v != null && !v.isBlank()) list.add(v);
    }

    private static String env(String key) {
        try {
            return System.getenv(key);
        } catch (Exception e) {
            return null;
        }
    }
}

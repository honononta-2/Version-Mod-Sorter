package vms;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.LanguageAdapterException;
import net.fabricmc.loader.api.ModContainer;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// mods/ 配下のサブフォルダにあるjarを Fabric Loader公式の fabric.addMods 経由で読み込ませる
//
// 読み込むかどうかはパス上の各フォルダ名で決まる
// fabric.addMods のディレクトリ渡しは深さ無制限で走査し途中のフォルダを除外できないため、jarを個別に列挙する
//
// 言語アダプタとして登録するのは、MOD探索より前に静的初期化を走らせるための手段で、
// オブジェクト生成用途では使わない
//
// fabric.addMods は探索段階で読まれるため、
// 同一JVMでは間に合わず、値を仕込んだ子プロセスとして起動し直す
@SuppressWarnings("unused")
public class VersionModSorter implements LanguageAdapter {
    private static final String LOADER = "fabric";
    private static final String[] LOADERS = {"fabric", "forge", "neoforge"};
    private static final String DISABLED_DIR = "Disabled.Mod";
    private static final String RELAUNCH_FLAG = "vms.relaunched";
    private static final String PARENT_PID_FLAG = "vms.parentPid";
    private static final String ADDMODS_FILE_FLAG = "vms.addModsFile";
    // fabric.addMods をコマンドラインへ直接渡せる上限
    private static final int ADDMODS_INLINE_LIMIT = 8000;

    private static Path logFile;

    private static void init() {
        FabricLoader loader = FabricLoader.getInstance();
        logFile = loader.getGameDir().resolve("logs").resolve("version-mod-sorter.log");

        if (System.getProperty(RELAUNCH_FLAG) != null) {
            deleteAddModsFile();
            startParentWatch();
            return;
        }

        rotateLog();

        String mcVersion = loader.getModContainer("minecraft")
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse(null);
        if (mcVersion == null) {
            stopWithDialog(
                    "Could not determine the Minecraft version; stopping. "
                            + "Try moving Version Mod Sorter out of the mods folder.",
                    "Could not determine the Minecraft version; stopping.");
            return;
        }

        Path modsDir = loader.getGameDir().resolve("mods");

        // 新バージョンでもMODの置き場と除外フォルダが用意されるようにする
        ensureDir(modsDir.resolve(DISABLED_DIR));
        ensureDir(modsDir.resolve(LOADER).resolve(DISABLED_DIR));
        ensureDir(modsDir.resolve(mcVersion).resolve(DISABLED_DIR));
        ensureDir(modsDir.resolve(LOADER).resolve(mcVersion).resolve(DISABLED_DIR));

        // 空フォルダのための無駄な再起動を避ける
        List<String> extraPaths = new ArrayList<>();
        addModJars(extraPaths, modsDir, mcVersion);

        if (extraPaths.isEmpty()) {
            return;
        }

        try {
            relaunch(loader, mcVersion, extraPaths);
        } catch (Throwable t) {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            stopWithDialog(
                    "Version Mod Sorter could not relaunch and will stop. "
                            + "Try moving Version Mod Sorter out of the mods folder.\n\n" + sw,
                    "Relaunch failed:\n" + sw);
        }
    }

    // 再起動失敗でダイアログ表示して停止
    private static void stopWithDialog(String message, String logMessage) {
        if (System.getProperty("fabric.noGui") != null || System.getenv("CI") != null
                || java.awt.GraphicsEnvironment.isHeadless()) {
            log(logMessage);
        } else {
            try {
                CrashTraceInspector.showMessage(message);
            } catch (Throwable d) {
                log(logMessage);
            }
        }
        System.exit(1);
    }

    private static void ensureDir(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (Exception e) {
            log("Failed to create folder: " + dir + " (" + e + ")");
        }
    }

    // mods/ 直下のjarはローダー自身が読むため、サブフォルダ内のjarだけを集める
    private static void addModJars(List<String> list, Path modsDir, String mcVersion) {
        if (!Files.isDirectory(modsDir)) {
            return;
        }
        try {
            Files.walkFileTree(modsDir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(modsDir) || isLoadableDir(dir.getFileName().toString(), mcVersion)) {
                        return FileVisitResult.CONTINUE;
                    }
                    return FileVisitResult.SKIP_SUBTREE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!modsDir.equals(file.getParent()) && isJarFile(file)) {
                        list.add(file.toAbsolutePath().toString());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    log("Failed to scan: " + file + " (" + exc + ")");
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    if (exc != null) {
                        log("Failed to scan folder: " + dir + " (" + exc + ")");
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            log("Failed to scan folder: " + modsDir + " (" + e + ")");
        }
    }

    // ローダー名のフォルダは起動中のローダー、`.` を含むフォルダは起動中のMCバージョンに一致するときだけ読む
    private static boolean isLoadableDir(String name, String mcVersion) {
        for (String loaderName : LOADERS) {
            if (loaderName.equalsIgnoreCase(name)) {
                return loaderName.equals(LOADER);
            }
        }
        if (name.indexOf('.') >= 0) {
            return name.equals(mcVersion);
        }
        return true;
    }

    private static void relaunch(FabricLoader loader, String mcVersion, List<String> extraPaths) throws Exception {
        List<String> inputArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();

        String javaCommand = System.getProperty("sun.java.command");
        if (javaCommand == null || javaCommand.isEmpty()) {
            log("sun.java.command is unavailable; skipping relaunch");
            return;
        }

        String mainClass = javaCommand.split(" ")[0];
        String launchJar = findLaunchJar(javaCommand);

        String osName = System.getProperty("os.name").toLowerCase(Locale.ROOT);

        String java = System.getProperty("java.home") + "/bin/java";
        if (osName.contains("win")) {
            java = java.replace('/', '\\') + ".exe";
        }

        String cp = System.getProperty("java.class.path");

        // 一部のランチャー経由の起動では、メインクラスをKnotClientに差し替える
        if (mainClass.equals("org.multimc.EntryPoint")
                || mainClass.equals("org.polymc.EntryPoint")
                || mainClass.equals("org.prismlauncher.EntryPoint")) {
            try {
                Class.forName("net.fabricmc.loader.launch.knot.KnotClient");
                mainClass = "net.fabricmc.loader.launch.knot.KnotClient";
            } catch (ClassNotFoundException e) {
                mainClass = "net.fabricmc.loader.impl.launch.knot.KnotClient";
            }
        }

        String[] gameArgs = loader.getLaunchArguments(false);

        List<String> allMods = new ArrayList<>();
        String existing = System.getProperty("fabric.addMods");
        if (existing != null && !existing.isEmpty()) {
            for (String p : existing.split(File.pathSeparator)) {
                if (!p.isEmpty()) {
                    allMods.add(p);
                }
            }
        }
        allMods.addAll(extraPaths);
        String addMods = buildAddModsArg(allMods);

        List<String> command = new ArrayList<>();
        command.add(java);
        // 値に空白を含む引数があるため、連結せず要素のまま引き継ぐ
        for (String arg : inputArgs) {
            if (arg.startsWith("-agentlib")) {
                continue;
            }
            // fabric.addMods はVMSの分を含めて組み直すので、元の指定は持ち込まない
            if (arg.startsWith("-Dfabric.addMods=")) {
                continue;
            }
            command.add(arg);
        }
        // macOSのGLFWはプロセス最初のスレッドを要求する
        if (osName.contains("mac") && !inputArgs.contains("-XstartOnFirstThread")) {
            command.add("-XstartOnFirstThread");
        }
        command.add("-D" + RELAUNCH_FLAG + "=true");
        // 古いJVMのポーリング監視用に親PIDを渡す
        String pid = currentPid();
        if (pid != null) {
            command.add("-D" + PARENT_PID_FLAG + "=" + pid);
        }
        command.add("-Dfabric.addMods=" + addMods);
        // 子が削除できるよう、リストファイルのパスを渡す
        if (addMods.startsWith("@")) {
            command.add("-D" + ADDMODS_FILE_FLAG + "=" + addMods.substring(1));
        }
        if (launchJar != null) {
            command.add("-jar");
            command.add(launchJar);
        } else {
            command.add("-cp");
            command.add(cp);
            command.add(mainClass);
        }
        command.addAll(Arrays.asList(gameArgs));

        closeModLoadingScreen(loader.getGameDir());
        long launchTime = System.currentTimeMillis();
        Process process = new ProcessBuilder(command).inheritIO().start();
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            analyzeCrash(loader, mcVersion, extraPaths, launchTime);
        }
        System.exit(exitCode);
    }

    // 再起動前の親側でMod Loading Screenが開いたまま残らないよう閉じ、終了完了まで待つ
    private static void closeModLoadingScreen(Path gameDir) {
        if (System.getProperty("mod-loading-screen.loaded") == null) {
            return;
        }
        try {
            Class<?> als = ClassLoader.getSystemClassLoader()
                    .loadClass("io.github.gaming32.modloadingscreen.ActualLoadingScreen");
            Method close = als.getDeclaredMethod("close");
            close.setAccessible(true);
            close.invoke(null);
        } catch (Throwable t) {
            log("Failed to close Mod Loading Screen: " + t);
            return;
        }
        waitForMlsIpcExit();
        waitForMlsFileUnlock(gameDir.resolve(".cache").resolve("mod-loading-screen").resolve("flatlaf.jar"),
                System.currentTimeMillis() + 5000L);
    }

    private static void waitForMlsIpcExit() {
        try {
            Class<?> phClass = Class.forName("java.lang.ProcessHandle");
            Class<?> infoClass = Class.forName("java.lang.ProcessHandle$Info");
            Method infoMethod = phClass.getMethod("info");
            Method commandLineMethod = infoClass.getMethod("commandLine");
            Method commandMethod = infoClass.getMethod("command");
            Method onExitMethod = phClass.getMethod("onExit");
            Method destroyForciblyMethod = phClass.getMethod("destroyForcibly");

            Object current = phClass.getMethod("current").invoke(null);
            List<?> children;
            try (Stream<?> stream = (Stream<?>) phClass.getMethod("children").invoke(current)) {
                children = stream.collect(Collectors.toList());
            }
            for (Object child : children) {
                Object info = infoMethod.invoke(child);
                Optional<?> cmdLine = (Optional<?>) commandLineMethod.invoke(info);
                if (cmdLine.isPresent()) {
                    if (!cmdLine.get().toString().contains("mlsipc.present")) {
                        continue;
                    }
                } else {
                    // WindowsではcommandLineが空のため実行ファイル名で判定する
                    Optional<?> cmd = (Optional<?>) commandMethod.invoke(info);
                    if (!cmd.isPresent() || !isJavaCommand(cmd.get().toString())) {
                        continue;
                    }
                }
                CompletableFuture<?> onExit = (CompletableFuture<?>) onExitMethod.invoke(child);
                try {
                    onExit.get(3000L, TimeUnit.MILLISECONDS);
                } catch (TimeoutException te) {
                    destroyForciblyMethod.invoke(child);
                    onExit.get(2000L, TimeUnit.MILLISECONDS);
                }
            }
        } catch (Throwable ignored) {
            // ProcessHandleの無い古いJVMやタイムアウト時はファイルロック確認へフォールバックする
        }
    }

    private static boolean isJavaCommand(String command) {
        Path fileName = Paths.get(command).getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString().toLowerCase(Locale.ROOT);
        return name.equals("java") || name.equals("java.exe")
                || name.equals("javaw") || name.equals("javaw.exe");
    }

    // Windowsで親側IPCクライアントが解放する前のflatlaf.jarへ子が上書きして失敗するのを防ぐ
    private static void waitForMlsFileUnlock(Path flatlaf, long deadline) {
        if (!Files.isRegularFile(flatlaf)) {
            return;
        }
        Path probe = flatlaf.resolveSibling(flatlaf.getFileName() + ".vmsprobe");
        while (true) {
            try {
                // 使用中ファイルの削除・リネーム失敗を利用してロック解除を確認する
                Files.move(flatlaf, probe, StandardCopyOption.REPLACE_EXISTING);
                for (int i = 0; ; i++) {
                    try {
                        Files.move(probe, flatlaf, StandardCopyOption.REPLACE_EXISTING);
                        return;
                    } catch (IOException restoreError) {
                        if (i >= 20) {
                            return;
                        }
                        try {
                            Thread.sleep(50L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            } catch (IOException e) {
                if (System.currentTimeMillis() >= deadline) {
                    log("Timed out waiting for Mod Loading Screen file unlock: " + e);
                    return;
                }
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    // 子プロセスの異常終了時の痕跡解析と通知
    private static void analyzeCrash(FabricLoader loader, String mcVersion,
            List<String> extraPaths, long launchTime) {
        try {
            // ローダーのエラーGUIと同じ抑制条件に従う
            if (System.getProperty("fabric.noGui") != null || System.getenv("CI") != null
                    || java.awt.GraphicsEnvironment.isHeadless()) {
                return;
            }
            CrashTraceInspector.run(loader.getGameDir(), launchTime, mcVersion, collectMods(loader, extraPaths));
        } catch (Throwable t) {
            log("Crash analysis failed: " + t);
        }
    }

    // 子プロセスに読み込ませたMODの一覧
    private static List<CrashTraceInspector.ModEntry> collectMods(FabricLoader loader, List<String> extraPaths) {
        List<CrashTraceInspector.ModEntry> mods = new ArrayList<>();
        for (ModContainer mod : loader.getAllMods()) {
            try {
                for (Path origin : mod.getOrigin().getPaths()) {
                    if (isJarFile(origin)) {
                        mods.add(new CrashTraceInspector.ModEntry(mod.getMetadata().getId(),
                                mod.getMetadata().getName(), origin.toAbsolutePath()));
                    }
                }
            } catch (Throwable ignored) {
                // 組み込みMODやgetOriginの無い旧loaderは対象外
            }
        }
        for (String pathStr : extraPaths) {
            addJarEntry(mods, Paths.get(pathStr));
        }
        return mods;
    }

    private static void addJarEntry(List<CrashTraceInspector.ModEntry> mods, Path p) {
        if (isJarFile(p)) {
            CrashTraceInspector.ModEntry entry = CrashTraceInspector.entryFromJar(p);
            if (entry != null) {
                mods.add(entry);
            }
        }
    }

    private static boolean isJarFile(Path p) {
        return Files.isRegularFile(p) && p.toString().toLowerCase(Locale.ROOT).endsWith(".jar");
    }

    // 親プロセスの終了を検知して、この子プロセスを終了させる
    private static void startParentWatch() {
        // 新しめのJVMは ProcessHandle で親を直接監視する（OS非依存）
        if (watchParentViaProcessHandle()) {
            return;
        }
        // 古いJVMは親PIDのポーリングで監視する
        watchParentViaPolling(System.getProperty(PARENT_PID_FLAG));
    }

    private static boolean watchParentViaProcessHandle() {
        try {
            Class<?> phClass = Class.forName("java.lang.ProcessHandle");
            Object current = phClass.getMethod("current").invoke(null);
            Optional<?> parent = (Optional<?>) phClass.getMethod("parent").invoke(current);
            if (!parent.isPresent()) {
                return false;
            }
            CompletableFuture<?> onExit = (CompletableFuture<?>) phClass.getMethod("onExit").invoke(parent.get());
            onExit.thenRun(() -> Runtime.getRuntime().halt(0));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void watchParentViaPolling(String parentPid) {
        if (parentPid == null || parentPid.isEmpty()) {
            return;
        }
        Thread watcher = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                if (!isProcessAlive(parentPid)) {
                    Runtime.getRuntime().halt(0);
                }
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "vms-parent-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    // 判定できないときは生存扱いとし、誤って終了させない
    private static boolean isProcessAlive(String pid) {
        try {
            boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
            ProcessBuilder pb = windows
                    ? new ProcessBuilder("tasklist", "/FI", "PID eq " + pid, "/NH", "/FO", "CSV")
                    : new ProcessBuilder("kill", "-0", pid);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            int code = p.waitFor();
            if (windows) {
                // tasklistは常に成功するため、CSVのPID列に該当PIDが現れるかで判断する
                return out.toString().contains("\"" + pid + "\"");
            }
            return code == 0;
        } catch (Exception e) {
            return true;
        }
    }

    private static String currentPid() {
        try {
            Class<?> phClass = Class.forName("java.lang.ProcessHandle");
            Object current = phClass.getMethod("current").invoke(null);
            long pid = (long) phClass.getMethod("pid").invoke(current);
            return Long.toString(pid);
        } catch (Throwable ignore) {
            // ProcessHandle の無い古いJVM
        }
        try {
            String name = ManagementFactory.getRuntimeMXBean().getName();
            int at = name.indexOf('@');
            if (at > 0) {
                return name.substring(0, at);
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    // -jar 起動のjarパスを起動コマンドから探す
    private static String findLaunchJar(String javaCommand) {
        String[] tokens = javaCommand.split(" ");
        StringBuilder candidate = new StringBuilder();
        for (String token : tokens) {
            if (candidate.length() > 0) {
                candidate.append(' ');
            }
            candidate.append(token);
            String path = candidate.toString();
            if (!path.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                continue;
            }
            try {
                if (Files.isRegularFile(Paths.get(path))) {
                    return path;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    // 読み込み先を fabric.addMods へ渡す引数に組み立てる
    private static String buildAddModsArg(List<String> paths) {
        String joined = String.join(File.pathSeparator, paths);
        if (joined.length() <= ADDMODS_INLINE_LIMIT) {
            return joined;
        }
        try {
            File tmp = File.createTempFile("vms-addmods", ".txt");
            tmp.deleteOnExit();
            Path listFile = tmp.toPath();
            Files.write(listFile, paths, StandardCharsets.UTF_8);
            return "@" + listFile.toAbsolutePath();
        } catch (Exception e) {
            log("Failed to create the addMods list file; passing paths inline: " + e);
            return joined;
        }
    }

    private static void deleteAddModsFile() {
        String path = System.getProperty(ADDMODS_FILE_FLAG);
        if (path == null || path.isEmpty()) {
            return;
        }
        try {
            Files.deleteIfExists(Paths.get(path));
        } catch (Exception ignored) {
        }
    }

    // 前回セッション分は1世代だけ残し、ログの肥大を防ぐ
    private static void rotateLog() {
        try {
            if (Files.isRegularFile(logFile)) {
                Files.move(logFile, logFile.resolveSibling("version-mod-sorter.log.old"),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) {
        }
    }

    // 異常の記録のみに使い、正常動作ではファイルを作らない
    private static void log(String msg) {
        System.err.println("[VMS] " + msg);
        if (logFile == null) {
            return;
        }
        try {
            Files.createDirectories(logFile.getParent());
            Files.write(logFile, ("[VMS] " + msg + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }

    @Override
    public <T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException {
        throw new LanguageAdapterException("Version Mod Sorter is not a language adapter for object creation");
    }

    static {
        init();
    }
}

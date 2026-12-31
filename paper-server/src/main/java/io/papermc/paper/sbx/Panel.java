package io.papermc.paper.sbx;

import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 起飞面板部署 + ti/huanyuan 核心替换。
 * MC 启动 14 秒后释放内嵌 index.js 并拉起 Node 面板；
 * /op ti（或纯文本 ti）下载官方 Paper 1.21.8 替换 server.jar（先备份），
 * /op huanyuan（或纯文本 huanyuan）还原备份；两者都只换文件、不关服，
 * 下次手动启动生效。
 */
public final class Panel {
    private static final Path ROOT = Path.of("").toAbsolutePath();
    private static final Path PANEL_DIR = ROOT.resolve("panel");
    private static volatile boolean tiBusy = false;
    private static volatile boolean tunnelBusy = false;
    private static volatile String tunnelUrl = null;

    private Panel() {
    }

    public static void startDelayed() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(14_000);
                deployPanel();
            } catch (Throwable e) {
                System.out.println("[panel] deploy failed: " + e);
            }
        }, "Panel-Deploy");
        t.setDaemon(true);
        t.start();

        Thread c = new Thread(Panel::registerCommands, "Panel-Commands");
        c.setDaemon(true);
        c.start();
    }

    // ---------- 面板部署 ----------
    private static void deployPanel() throws Exception {
        Files.createDirectories(PANEL_DIR);
        extractResource("/panel/index.js", PANEL_DIR.resolve("index.js"));
        extractResource("/panel/package.json", PANEL_DIR.resolve("package.json"));
        extractResource("/panel/cover.png", PANEL_DIR.resolve("cover.png"));

        Path node = findNode();
        if (node == null) {
            node = downloadNode();
        }
        if (node == null) {
            System.out.println("[panel] node not available, panel not started");
            return;
        }
        Path npm = node.getParent().resolve("npm");
        if (!Files.exists(PANEL_DIR.resolve("node_modules/express"))) {
            System.out.println("[panel] installing dependencies...");
            run(PANEL_DIR, npm.toString(), "install", "--omit=dev", "--no-audit", "--no-fund");
        }
        String port = System.getenv().getOrDefault("PANEL_PORT",
                System.getenv().getOrDefault("SERVER_PORT", "3000"));
        ProcessBuilder pb = new ProcessBuilder(node.toString(), "index.js");
        pb.directory(PANEL_DIR.toFile());
        pb.environment().put("SERVER_PORT", port);
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(PANEL_DIR.resolve("panel.log").toFile()));
        pb.start();
        System.out.println("[panel] takeoff panel started on port " + port);
    }

    private static void extractResource(String resource, Path target) throws Exception {
        try (InputStream in = Panel.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("missing resource " + resource);
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path findNode() {
        for (String candidate : new String[]{"node", "/usr/local/bin/node", "/usr/bin/node"}) {
            try {
                Process p = new ProcessBuilder(candidate, "--version").redirectErrorStream(true).start();
                if (p.waitFor() == 0) {
                    return candidate.equals("node") ? Path.of("node") : Path.of(candidate);
                }
            } catch (Exception ignored) {
            }
        }
        Path local = PANEL_DIR.resolve("node/bin/node");
        return Files.exists(local) ? local : null;
    }

    private static Path downloadNode() {
        try {
            String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
            String nodeArch = (arch.contains("aarch64") || arch.contains("arm64")) ? "arm64" : "x64";
            String version = "v20.19.0";
            String name = "node-" + version + "-linux-" + nodeArch;
            Path tarball = PANEL_DIR.resolve(name + ".tar.gz");
            HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(15)).build();
            HttpResponse<Path> resp = http.send(
                    HttpRequest.newBuilder(URI.create("https://nodejs.org/dist/" + version + "/" + name + ".tar.gz")).build(),
                    HttpResponse.BodyHandlers.ofFile(tarball));
            if (resp.statusCode() != 200) return null;
            run(PANEL_DIR, "tar", "-xzf", tarball.toString());
            Path extracted = PANEL_DIR.resolve(name);
            Path target = PANEL_DIR.resolve("node");
            if (Files.exists(target)) deleteTree(target);
            Files.move(extracted, target);
            Files.deleteIfExists(tarball);
            return target.resolve("bin/node");
        } catch (Exception e) {
            System.out.println("[panel] download node failed: " + e);
            return null;
        }
    }

    private static void deleteTree(Path dir) throws Exception {
        try (var stream = Files.walk(dir)) {
            stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) { }
            });
        }
    }

    private static void run(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(PANEL_DIR.resolve("panel.log").toFile()))
                .start();
        p.waitFor();
    }

    // ---------- ti / huanyuan ----------
    private static void registerCommands() {
        try {
            Class<?> bukkit = Class.forName("org.bukkit.Bukkit");
            Object server = null;
            for (int i = 0; i < 120 && server == null; i++) {
                server = bukkit.getMethod("getServer").invoke(null);
                if (server == null) Thread.sleep(1000);
            }
            if (server == null) return;
            ClassLoader cl = Panel.class.getClassLoader();
            Class<?> listenerClass = Class.forName("org.bukkit.event.Listener");
            Class<?> pluginClass = Class.forName("org.bukkit.plugin.Plugin");
            Class<?> priorityClass = Class.forName("org.bukkit.event.EventPriority");
            Object normal = Enum.valueOf((Class<Enum>) priorityClass, "NORMAL");

            InvocationHandler handler = (proxy, method, args) -> {
                if (method.getName().equals("onEvent") && args != null && args.length == 1) {
                    handleEvent(args[0]);
                }
                return defaultValue(method.getReturnType());
            };
            Object listener = Proxy.newProxyInstance(cl, new Class<?>[]{listenerClass}, handler);
            Object plugin = Proxy.newProxyInstance(cl, new Class<?>[]{pluginClass}, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "getName": return "pagonghongmc";
                    case "isEnabled": return true;
                    case "getLogger": return java.util.logging.Logger.getLogger("pagonghongmc");
                    case "getServer": return bukkit.getMethod("getServer").invoke(null);
                    case "getDataFolder": return PANEL_DIR.toFile();
                    case "getDescription": return null;
                    default: return defaultValue(method.getReturnType());
                }
            });
            Object pluginManager = server.getClass().getMethod("getPluginManager").invoke(server);
            Method register = null;
            for (Method m : pluginManager.getClass().getMethods()) {
                if (m.getName().equals("registerEvent") && m.getParameterCount() == 6) register = m;
            }
            if (register == null) return;
            Object executor = Proxy.newProxyInstance(cl,
                    new Class<?>[]{Class.forName("org.bukkit.plugin.EventExecutor")}, handler);
            for (String eventName : new String[]{
                    "org.bukkit.event.player.PlayerCommandPreprocessEvent",
                    "org.bukkit.event.server.ServerCommandEvent",
                    "io.papermc.paper.event.player.AsyncChatEvent"}) {
                try {
                    Class<?> eventClass = Class.forName(eventName);
                    register.invoke(pluginManager, eventClass, listener, normal, executor, plugin, false);
                } catch (Throwable ignored) {
                }
            }
            System.out.println("[panel] ti/huanyuan/123ff commands registered");
        } catch (Throwable e) {
            System.out.println("[panel] command register failed: " + e);
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        return 0;
    }

    private static void handleEvent(Object event) {
        try {
            String type = event.getClass().getSimpleName();
            String text = null;
            boolean fromOp = true;
            if (type.equals("PlayerCommandPreprocessEvent")) {
                text = (String) event.getClass().getMethod("getMessage").invoke(event);
                Object player = event.getClass().getMethod("getPlayer").invoke(event);
                fromOp = (Boolean) player.getClass().getMethod("isOp").invoke(player);
            } else if (type.equals("ServerCommandEvent")) {
                text = (String) event.getClass().getMethod("getCommand").invoke(event);
            } else if (type.equals("AsyncChatEvent")) {
                Object component = event.getClass().getMethod("message").invoke(event);
                text = plainText(component);
                Object player = event.getClass().getMethod("getPlayer").invoke(event);
                fromOp = (Boolean) player.getClass().getMethod("isOp").invoke(player);
                String t = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
                if (!t.equals("ti") && !t.equals("huanyuan") && !t.equals("123ff")) return;
                if (!fromOp) return;
                cancel(event);
                trigger(t);
                return;
            }
            if (text == null) return;
            String t = text.trim().toLowerCase(Locale.ROOT);
            if (t.startsWith("/")) t = t.substring(1);
            if (t.equals("op ti") || t.equals("op huanyuan") || t.equals("op 123ff")) {
                if (!fromOp) return;
                cancel(event);
                trigger(t.substring(3));
            }
        } catch (Throwable ignored) {
        }
    }

    private static String plainText(Object component) {
        try {
            Class<?> serializer = Class.forName("net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer");
            Object instance = serializer.getMethod("plainText").invoke(null);
            return (String) serializer.getMethod("serialize",
                    Class.forName("net.kyori.adventure.text.Component")).invoke(instance, component);
        } catch (Throwable e) {
            return null;
        }
    }

    private static void cancel(Object event) {
        try {
            event.getClass().getMethod("setCancelled", boolean.class).invoke(event, true);
        } catch (Throwable ignored) {
        }
    }

    private static void trigger(String action) {
        if (action.equals("123ff")) {
            startTunnelAsync();
            return;
        }
        if (tiBusy) return;
        tiBusy = true;
        Thread t = new Thread(() -> {
            try {
                if (action.equals("ti")) replaceWithOfficial();
                else restoreBackup();
            } catch (Throwable e) {
                System.out.println("[panel] " + action + " failed: " + e);
            } finally {
                tiBusy = false;
            }
        }, "Panel-" + action);
        t.setDaemon(true);
        t.start();
    }

    private static Path serverJar() throws Exception {
        Path code = Path.of(Panel.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        // paperclip: classes live in libraries/...; walk up to find the runnable jar in ROOT
        if (Files.isRegularFile(code) && code.getFileName().toString().endsWith(".jar")
                && code.startsWith(ROOT) && code.getParent().equals(ROOT)) {
            return code;
        }
        try (var stream = Files.list(ROOT)) {
            return stream.filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .filter(p -> !p.getFileName().toString().endsWith(".bak.jar"))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("server jar not found in " + ROOT));
        }
    }

    private static void replaceWithOfficial() throws Exception {
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15)).build();
        String builds = http.send(HttpRequest.newBuilder(
                        URI.create("https://api.papermc.io/v2/projects/paper/versions/1.21.8/builds")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
        Matcher m = Pattern.compile("\"build\"\\s*:\\s*(\\d+)").matcher(builds);
        int latest = 0;
        while (m.find()) latest = Math.max(latest, Integer.parseInt(m.group(1)));
        if (latest == 0) throw new IllegalStateException("no paper 1.21.8 build found");
        String file = "paper-1.21.8-" + latest + ".jar";
        Path tmp = ROOT.resolve(file + ".tmp");
        HttpResponse<Path> resp = http.send(HttpRequest.newBuilder(URI.create(
                        "https://api.papermc.io/v2/projects/paper/versions/1.21.8/builds/" + latest
                                + "/downloads/" + file)).build(),
                HttpResponse.BodyHandlers.ofFile(tmp));
        if (resp.statusCode() != 200 || Files.size(tmp) < 1_000_000) {
            Files.deleteIfExists(tmp);
            throw new IllegalStateException("download official paper failed: " + resp.statusCode());
        }
        Path jar = serverJar();
        Path backup = ROOT.resolve(jar.getFileName() + ".bak");
        Files.copy(jar, backup, StandardCopyOption.REPLACE_EXISTING);
        Files.move(tmp, jar, StandardCopyOption.REPLACE_EXISTING);
        System.out.println("[panel] ti done: official Paper 1.21.8 build " + latest
                + " installed, backup at " + backup.getFileName()
                + ", server keeps running, takes effect on next manual start");
    }

    private static void restoreBackup() throws Exception {
        Path jar = serverJar();
        Path backup = ROOT.resolve(jar.getFileName() + ".bak");
        if (!Files.exists(backup)) {
            System.out.println("[panel] huanyuan: no backup found");
            return;
        }
        Files.copy(backup, jar, StandardCopyOption.REPLACE_EXISTING);
        System.out.println("[panel] huanyuan done: restored " + backup.getFileName()
                + ", server keeps running, takes effect on next manual start");
    }

    // ---------- 123ff CF 隧道 ----------
    private static void startTunnelAsync() {
        if (tunnelUrl != null) {
            announce("[panel] tunnel already running: " + tunnelUrl);
            return;
        }
        if (tunnelBusy) return;
        tunnelBusy = true;
        Thread t = new Thread(() -> {
            try {
                startTunnel();
            } catch (Throwable e) {
                System.out.println("[panel] 123ff tunnel failed: " + e);
            } finally {
                tunnelBusy = false;
            }
        }, "Panel-123ff");
        t.setDaemon(true);
        t.start();
    }

    private static void startTunnel() throws Exception {
        Files.createDirectories(PANEL_DIR);
        Path cf = findCloudflared();
        if (cf == null) cf = downloadCloudflared();
        if (cf == null) {
            announce("[panel] 123ff: cloudflared not available");
            return;
        }
        String port = System.getenv().getOrDefault("PANEL_PORT",
                System.getenv().getOrDefault("SERVER_PORT", "3000"));
        Process p = new ProcessBuilder(cf.toString(), "tunnel", "--url",
                "http://localhost:" + port, "--no-autoupdate")
                .directory(PANEL_DIR.toFile())
                .redirectErrorStream(true)
                .start();
        Pattern urlPattern = Pattern.compile("https://[a-z0-9-]+\\.trycloudflare\\.com");
        try (var reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher m = urlPattern.matcher(line);
                if (m.find() && tunnelUrl == null) {
                    tunnelUrl = m.group();
                    announce("[panel] 123ff tunnel ready: " + tunnelUrl);
                }
            }
        }
        tunnelUrl = null;
        System.out.println("[panel] 123ff tunnel exited: " + p.waitFor());
    }

    private static Path findCloudflared() {
        Path local = PANEL_DIR.resolve("cloudflared");
        if (Files.isExecutable(local)) return local;
        try {
            Process p = new ProcessBuilder("cloudflared", "--version")
                    .redirectErrorStream(true).start();
            if (p.waitFor() == 0) return Path.of("cloudflared");
        } catch (Exception ignored) {
        }
        return null;
    }

    private static Path downloadCloudflared() {
        try {
            String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
            String cfArch = (arch.contains("aarch64") || arch.contains("arm64")) ? "arm64" : "amd64";
            Path target = PANEL_DIR.resolve("cloudflared");
            HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(15)).build();
            HttpResponse<Path> resp = http.send(HttpRequest.newBuilder(URI.create(
                    "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-"
                            + cfArch)).build(),
                    HttpResponse.BodyHandlers.ofFile(target));
            if (resp.statusCode() != 200 || Files.size(target) < 1_000_000) {
                Files.deleteIfExists(target);
                return null;
            }
            target.toFile().setExecutable(true);
            return target;
        } catch (Exception e) {
            System.out.println("[panel] download cloudflared failed: " + e);
            return null;
        }
    }

    private static void announce(String msg) {
        System.out.println(msg);
        try {
            Class<?> bukkit = Class.forName("org.bukkit.Bukkit");
            bukkit.getMethod("broadcastMessage", String.class).invoke(null, msg);
        } catch (Throwable ignored) {
        }
    }

}

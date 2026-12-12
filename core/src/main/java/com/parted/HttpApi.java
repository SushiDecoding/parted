package com.parted;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class HttpApi {
    public static final String VERSION = "1.0.0";
    private static final int MAX_BODY = 4 * 1024 * 1024;

    private final String token;
    private final JobManager jobs;
    private HttpServer server;
    private ExecutorService executor;

    public HttpApi(String token, JobManager jobs) {
        this.token = token == null ? "" : token;
        this.jobs = jobs;
    }

    public int start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        server.createContext("/", this::handle);
        executor = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "parted-http");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.start();
        return server.getAddress().getPort();
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private void handle(HttpExchange exchange) {
        try {
            if (!authorized(exchange)) {
                sendJson(exchange, 401, errorJson("UNAUTHORIZED", "访问令牌无效"));
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if ("/api/health".equals(path)) {
                if (!isMethod(exchange, "GET")) {
                    throw new PartedException("METHOD_NOT_ALLOWED", "请求方法不受支持");
                }
                sendJson(exchange, 200, "{\"ok\":true,\"version\":" + Json.quote(VERSION)
                        + ",\"pid\":" + ProcessHandle.current().pid() + "}");
                return;
            }
            if ("/api/inspect".equals(path)) {
                if (!isMethod(exchange, "POST")) {
                    throw new PartedException("METHOD_NOT_ALLOWED", "请求方法不受支持");
                }
                handleInspect(exchange);
                return;
            }
            if ("/api/split".equals(path)) {
                if (!isMethod(exchange, "POST")) {
                    throw new PartedException("METHOD_NOT_ALLOWED", "请求方法不受支持");
                }
                handleSplit(exchange);
                return;
            }
            if ("/api/merge".equals(path)) {
                if (!isMethod(exchange, "POST")) {
                    throw new PartedException("METHOD_NOT_ALLOWED", "请求方法不受支持");
                }
                handleMerge(exchange);
                return;
            }
            if (path.startsWith("/api/jobs/")) {
                String rest = path.substring("/api/jobs/".length());
                String[] segments = rest.split("/");
                if (segments.length == 0 || segments[0].isEmpty()) {
                    sendJson(exchange, 404, errorJson("NOT_FOUND", "任务不存在"));
                    return;
                }
                Job job = jobs.get(segments[0]);
                if (job == null) {
                    sendJson(exchange, 404, errorJson("NOT_FOUND", "任务不存在"));
                    return;
                }
                if (segments.length == 1) {
                    if (!isMethod(exchange, "GET")) {
                        throw new PartedException("METHOD_NOT_ALLOWED", "请求方法不受支持");
                    }
                    sendJson(exchange, 200, job.toJson());
                    return;
                }
                if (segments.length == 2) {
                    if (!isMethod(exchange, "POST")) {
                        throw new PartedException("METHOD_NOT_ALLOWED", "请求方法不受支持");
                    }
                    boolean changed = switch (segments[1]) {
                        case "pause" -> job.pause();
                        case "resume" -> job.resume();
                        case "cancel" -> job.cancel();
                        default -> throw new PartedException("NOT_FOUND", "任务操作不存在");
                    };
                    if (!changed) {
                        throw new PartedException("INVALID_STATE", "任务当前状态不能执行该操作");
                    }
                    sendJson(exchange, 200, job.toJson());
                    return;
                }
                sendJson(exchange, 404, errorJson("NOT_FOUND", "任务操作不存在"));
                return;
            }
            sendJson(exchange, 404, errorJson("NOT_FOUND", "接口不存在"));
        } catch (PartedException e) {
            sendJson(exchange, statusFor(e.code), errorJson(e.code, e.getMessage()));
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            sendJson(exchange, 500, errorJson("INTERNAL", message));
        } finally {
            exchange.close();
        }
    }

    private void handleInspect(HttpExchange exchange) throws Exception {
        List<Path> paths = readPaths(exchange);
        if (paths.isEmpty()) {
            throw new PartedException("INVALID_ARGUMENT", "请至少选择一个文件");
        }
        sendJson(exchange, 200, Inspector.inspect(paths));
    }

    private void handleSplit(HttpExchange exchange) throws Exception {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String sourceRaw = readBody(exchange).trim();
        if (sourceRaw.isEmpty()) {
            throw new PartedException("INVALID_ARGUMENT", "缺少源文件路径");
        }
        long partSize = parseLong(query.get("partSize"), "分片大小");
        boolean overwrite = isTrue(query.get("overwrite"));
        Path outputDir = null;
        String outputRaw = query.get("outputDir");
        if (outputRaw != null && !outputRaw.isBlank()) {
            outputDir = toPath(outputRaw);
        }
        Splitter.Plan plan = Splitter.plan(toPath(sourceRaw), partSize, outputDir, overwrite);
        Job job = jobs.start("split", plan.size, plan.partCount, plan.outputDir.toString(), null,
                j -> Splitter.run(plan, j));
        sendJson(exchange, 200, "{\"jobId\":" + Json.quote(job.getId())
                + ",\"partCount\":" + plan.partCount
                + ",\"totalBytes\":" + plan.size
                + ",\"outputDir\":" + Json.quote(plan.outputDir.toString()) + "}");
    }

    private void handleMerge(HttpExchange exchange) throws Exception {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        List<Path> parts = readPaths(exchange);
        if (parts.isEmpty()) {
            throw new PartedException("INVALID_ARGUMENT", "缺少分片文件");
        }
        boolean overwrite = isTrue(query.get("overwrite"));
        Path output = null;
        String outputRaw = query.get("outputPath");
        if (outputRaw != null && !outputRaw.isBlank()) {
            output = toPath(outputRaw);
        }
        Merger.Plan plan = Merger.plan(parts, output, overwrite);
        Path parent = plan.output.getParent();
        Job job = jobs.start("merge", plan.totalSize, plan.partCount,
                parent == null ? "" : parent.toString(), plan.output.toString(),
                j -> Merger.run(plan, j));
        sendJson(exchange, 200, "{\"jobId\":" + Json.quote(job.getId())
                + ",\"partCount\":" + plan.partCount
                + ",\"totalBytes\":" + plan.totalSize
                + ",\"outputPath\":" + Json.quote(plan.output.toString()) + "}");
    }

    private List<Path> readPaths(HttpExchange exchange) throws Exception {
        String body = readBody(exchange);
        List<Path> paths = new ArrayList<>();
        for (String line : body.split("\\r?\\n")) {
            String value = line.trim();
            if (!value.isEmpty()) {
                paths.add(toPath(value));
            }
        }
        return paths;
    }

    private String readBody(HttpExchange exchange) throws Exception {
        byte[] raw = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (raw.length > MAX_BODY) {
            throw new PartedException("INVALID_ARGUMENT", "请求内容过大");
        }
        return new String(raw, StandardCharsets.UTF_8);
    }

    private boolean authorized(HttpExchange exchange) {
        String provided = exchange.getRequestHeaders().getFirst("X-Parted-Token");
        if (provided == null || token.isEmpty()) {
            return false;
        }
        return constantTimeEquals(provided, token);
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isMethod(HttpExchange exchange, String method) {
        return method.equalsIgnoreCase(exchange.getRequestMethod());
    }

    private static Path toPath(String value) throws PartedException {
        try {
            return Path.of(value);
        } catch (InvalidPathException e) {
            throw new PartedException("INVALID_ARGUMENT", "无效的路径：" + value);
        }
    }

    private static long parseLong(String value, String name) throws PartedException {
        if (value == null || value.isBlank()) {
            throw new PartedException("INVALID_ARGUMENT", "缺少参数：" + name);
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new PartedException("INVALID_ARGUMENT", "参数无效：" + name);
        }
    }

    private static boolean isTrue(String value) {
        return value != null && ("1".equals(value) || "true".equalsIgnoreCase(value));
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return map;
        }
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            map.put(decodePercent(key), decodePercent(value));
        }
        return map;
    }

    private static String decodePercent(String value) {
        try {
            return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private static int statusFor(String code) {
        return switch (code) {
            case "BUSY", "INVALID_STATE" -> 409;
            case "INTERNAL" -> 500;
            case "UNAUTHORIZED" -> 401;
            case "METHOD_NOT_ALLOWED" -> 405;
            default -> 400;
        };
    }

    private static String errorJson(String code, String message) {
        return "{\"error\":" + Json.quote(message) + ",\"code\":" + Json.quote(code) + "}";
    }

    private static void sendJson(HttpExchange exchange, int status, String json) {
        try {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException ignored) {
            // client disconnected
        }
    }
}

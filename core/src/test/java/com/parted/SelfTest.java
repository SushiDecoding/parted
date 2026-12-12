package com.parted;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.zip.CRC32;

public final class SelfTest {
    private static Path work;
    private static int checks;

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        work = Files.createTempDirectory("parted-selftest-");
        try {
            testRoundTrip();
            testInspect();
            testTamperedPayload();
            testTamperedHeader();
            testMissingDuplicateMismatch();
            testOverwrite();
            testEmptyFile();
            testDefaultOutputName();
            testVerify();
            testJobControl();
            testV1Compatibility();
            testHttpApi();
            System.out.println("ALL TESTS PASSED (" + checks + " checks)");
        } finally {
            deleteRecursively(work);
        }
    }

    private static void testRoundTrip() throws Exception {
        Path dir = Files.createDirectories(work.resolve("roundtrip"));
        Path src = dir.resolve("sample.bin");
        byte[] data = randomBytes(10_000, 42);
        Files.write(src, data);
        String expectedSha = sha256(data);
        long sourceMtime = Files.getLastModifiedTime(src).toMillis();

        Splitter.Plan plan = Splitter.plan(src, 1024, dir.resolve("out"), false);
        check(plan.partCount == 10, "10KB/1KB 应为 10 个分片，实际 " + plan.partCount);
        Job splitJob = new Job("split");
        splitJob.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
        Splitter.run(plan, splitJob);
        check(splitJob.toJson().contains("\"status\":\"success\""), "拆分任务应成功");

        List<Path> parts = partsIn(plan.outputDir);
        check(parts.size() == 10, "应生成 10 个 .part 文件");
        check(parts.get(0).getFileName().toString().equals("sample.bin.0001.part"),
                "分片命名应为 sample.bin.0001.part");
        check(parts.get(9).getFileName().toString().equals("sample.bin.0010.part"),
                "最后一个分片应为 sample.bin.0010.part");

        long totalPayload = 0;
        for (int i = 0; i < parts.size(); i++) {
            Path part = parts.get(i);
            PartHeader header = PartHeader.read(part);
            check(header.version == 2, "新分片应使用格式 v2");
            check(header.partIndex == i + 1, "分片序号应为 " + (i + 1));
            check(header.partCount == 10, "分片总数应为 10");
            check(header.totalSize == 10_000, "总大小应为 10000");
            check(header.partSize == 1024, "分片大小应为 1024");
            check(header.sha256.equals(expectedSha), "文件头 SHA-256 应与源文件一致");
            check(header.originalName.equals("sample.bin"), "文件头应记录原始文件名");
            check(header.lastModified == sourceMtime, "文件头应记录原文件修改时间");
            check(header.partCrc32 == crc32(payloadOf(part)), "文件头应记录本片 CRC32");
            check(Files.size(part) == PartHeader.HEADER_SIZE + header.payloadLength,
                    "分片物理大小应等于文件头 + 数据区");
            totalPayload += header.payloadLength;
        }
        check(totalPayload == 10_000, "所有分片数据区之和应等于源文件大小");
        try (var stream = Files.list(plan.outputDir)) {
            check(stream.noneMatch(path -> path.getFileName().toString().endsWith(".parttmp")),
                    "拆分完成后不应残留 .parttmp 临时文件");
        }

        List<Path> reversed = new ArrayList<>(parts);
        java.util.Collections.reverse(reversed);
        Path merged = dir.resolve("merged-sample.bin");
        Merger.Plan mergePlan = Merger.plan(reversed, merged, false);
        Job mergeJob = new Job("merge");
        mergeJob.configure(mergePlan.totalSize, mergePlan.partCount, merged.getParent().toString(),
                merged.toString());
        Merger.run(mergePlan, mergeJob);
        check(mergeJob.toJson().contains("\"verified\":true"), "合并结果应标记校验通过");
        check(Files.mismatch(src, merged) == -1, "合并文件应与源文件逐字节一致");
        check(sha256(Files.readAllBytes(merged)).equals(expectedSha), "合并文件 SHA-256 应一致");
        long mergedMtime = Files.getLastModifiedTime(merged).toMillis();
        check(Math.abs(mergedMtime - sourceMtime) < 2000, "合并后应恢复源文件修改时间");
    }

    private static void testInspect() throws Exception {
        Path dir = Files.createDirectories(work.resolve("inspect"));
        Path src = dir.resolve("movie.mkv");
        Files.write(src, randomBytes(2500, 7));
        Splitter.Plan plan = Splitter.plan(src, 1000, dir.resolve("parts"), false);
        Job job = new Job("split");
        job.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
        Splitter.run(plan, job);
        List<Path> parts = partsIn(plan.outputDir);
        check(parts.size() == 3, "2500/1000 应为 3 个分片");

        String partial = Inspector.inspect(List.of(parts.get(0), parts.get(2)));
        check(partial.contains("\"complete\":false"), "缺少分片时应标记为不完整");
        check(partial.contains("\"missing\":[2]"), "应报告缺少第 2 片");

        String complete = Inspector.inspect(parts);
        check(complete.contains("\"complete\":true"), "全部分片应标记为完整");
        check(complete.contains("\"sha256\":\"" + sha256(Files.readAllBytes(src)) + "\""),
                "分片元数据应包含原始 SHA-256");

        String single = Inspector.inspect(List.of(parts.get(1)));
        check(single.contains("\"index\":2") && single.contains("\"count\":3"),
                "任意单个分片都应读取出序号与总数");
        check(single.contains("\"totalSize\":2500"), "任意单个分片都应读取出原始总大小");

        Path plain = dir.resolve("plain.txt");
        Files.writeString(plain, "hello");
        String plainJson = Inspector.inspect(List.of(plain));
        check(plainJson.contains("\"kind\":\"file\""), "普通文件应标记为 file");

        Path broken = dir.resolve("broken.part");
        Files.write(broken, randomBytes(600, 9));
        String brokenJson = Inspector.inspect(List.of(broken));
        check(brokenJson.contains("\"kind\":\"invalid-part\""), "伪造的 .part 应标记为 invalid-part");
    }

    private static void testTamperedPayload() throws Exception {
        Path dir = Files.createDirectories(work.resolve("tamper-payload"));
        Path src = dir.resolve("data.bin");
        Files.write(src, randomBytes(3000, 11));
        Splitter.Plan plan = Splitter.plan(src, 1000, dir.resolve("parts"), false);
        Job split = new Job("split");
        split.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
        Splitter.run(plan, split);
        List<Path> parts = partsIn(plan.outputDir);
        try (RandomAccessFile raf = new RandomAccessFile(parts.get(1).toFile(), "rw")) {
            raf.seek(PartHeader.HEADER_SIZE + 10);
            int original = raf.read();
            raf.seek(PartHeader.HEADER_SIZE + 10);
            raf.write(original ^ 0xFF);
        }
        Path out = dir.resolve("tampered-out.bin");
        Merger.Plan mergePlan = Merger.plan(parts, out, false);
        Job merge = new Job("merge");
        merge.configure(mergePlan.totalSize, mergePlan.partCount, out.getParent().toString(), out.toString());
        expectCode("PART_CORRUPT", () -> Merger.run(mergePlan, merge));
        check(!Files.exists(out), "分片校验失败时不应留下输出文件");
    }

    private static void testTamperedHeader() throws Exception {
        Path dir = Files.createDirectories(work.resolve("tamper-header"));
        Path src = dir.resolve("data.bin");
        Files.write(src, randomBytes(1500, 13));
        Splitter.Plan plan = Splitter.plan(src, 500, dir.resolve("parts"), false);
        Job split = new Job("split");
        split.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
        Splitter.run(plan, split);
        Path part = partsIn(plan.outputDir).get(0);
        try (RandomAccessFile raf = new RandomAccessFile(part.toFile(), "rw")) {
            raf.seek(100);
            int original = raf.read();
            raf.seek(100);
            raf.write(original ^ 0xFF);
        }
        expectCode("INVALID_PART", () -> PartHeader.read(part));
        String json = Inspector.inspect(List.of(part));
        check(json.contains("\"kind\":\"invalid-part\""), "损坏文件头的分片不应被识别为有效分片");
    }

    private static void testMissingDuplicateMismatch() throws Exception {
        Path dir = Files.createDirectories(work.resolve("invalid-sets"));
        Path src = dir.resolve("a.bin");
        Files.write(src, randomBytes(3000, 17));
        Splitter.Plan plan = Splitter.plan(src, 1000, dir.resolve("parts"), false);
        Job split = new Job("split");
        split.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
        Splitter.run(plan, split);
        List<Path> parts = partsIn(plan.outputDir);

        expectCode("MISSING_PARTS", () -> Merger.plan(List.of(parts.get(0), parts.get(2)),
                dir.resolve("x.bin"), false));
        expectCode("DUPLICATE_PARTS", () -> Merger.plan(List.of(parts.get(0), parts.get(0), parts.get(1),
                parts.get(2)), dir.resolve("y.bin"), false));

        Path otherDir = Files.createDirectories(dir.resolve("other"));
        Path otherSrc = otherDir.resolve("b.bin");
        Files.write(otherSrc, randomBytes(3000, 19));
        Splitter.Plan otherPlan = Splitter.plan(otherSrc, 1000, otherDir.resolve("parts"), false);
        Job otherJob = new Job("split");
        otherJob.configure(otherPlan.size, otherPlan.partCount, otherPlan.outputDir.toString(), null);
        Splitter.run(otherPlan, otherJob);
        Path otherPart = partsIn(otherPlan.outputDir).get(1);
        expectCode("PART_MISMATCH", () -> Merger.plan(List.of(parts.get(0), otherPart, parts.get(2)),
                dir.resolve("z.bin"), false));

        Path truncatedDir = Files.createDirectories(dir.resolve("truncated"));
        Path truncatedPart = truncatedDir.resolve(parts.get(1).getFileName().toString());
        Files.copy(parts.get(1), truncatedPart);
        try (RandomAccessFile raf = new RandomAccessFile(truncatedPart.toFile(), "rw")) {
            raf.setLength(raf.length() - 10);
        }
        expectCode("INCOMPLETE_PART", () -> Merger.plan(List.of(parts.get(0), truncatedPart, parts.get(2)),
                dir.resolve("w.bin"), false));
    }

    private static void testOverwrite() throws Exception {
        Path dir = Files.createDirectories(work.resolve("overwrite"));
        Path src = dir.resolve("o.bin");
        Files.write(src, randomBytes(1200, 23));
        Splitter.Plan first = Splitter.plan(src, 400, dir.resolve("parts"), false);
        Job firstJob = new Job("split");
        firstJob.configure(first.size, first.partCount, first.outputDir.toString(), null);
        Splitter.run(first, firstJob);
        expectCode("OUTPUT_EXISTS", () -> Splitter.plan(src, 400, first.outputDir, false));
        Splitter.Plan again = Splitter.plan(src, 400, first.outputDir, true);
        Job againJob = new Job("split");
        againJob.configure(again.size, again.partCount, again.outputDir.toString(), null);
        Splitter.run(again, againJob);
        check(partsIn(first.outputDir).size() == 3, "覆盖拆分后仍应生成 3 个分片");

        Path existing = dir.resolve("existing.bin");
        Files.writeString(existing, "do not overwrite");
        List<Path> parts = partsIn(first.outputDir);
        expectCode("OUTPUT_EXISTS", () -> Merger.plan(parts, existing, false));
        Merger.Plan plan = Merger.plan(parts, existing, true);
        Job job = new Job("merge");
        job.configure(plan.totalSize, plan.partCount, existing.getParent().toString(), existing.toString());
        Merger.run(plan, job);
        check(Files.mismatch(src, existing) == -1, "覆盖模式应写入新的合并文件");
    }

    private static void testEmptyFile() throws Exception {
        Path dir = Files.createDirectories(work.resolve("empty"));
        Path src = dir.resolve("empty.bin");
        Files.write(src, new byte[0]);
        Splitter.Plan plan = Splitter.plan(src, 1024, dir.resolve("parts"), false);
        check(plan.partCount == 1, "空文件应生成 1 个分片");
        Job split = new Job("split");
        split.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
        Splitter.run(plan, split);
        List<Path> parts = partsIn(plan.outputDir);
        PartHeader header = PartHeader.read(parts.get(0));
        check(header.payloadLength == 0, "空文件分片的数据区应为 0");
        check(header.sha256.equals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                "空文件 SHA-256 应为标准空值");
        Path out = dir.resolve("empty-out.bin");
        Merger.Plan mergePlan = Merger.plan(parts, out, false);
        Job merge = new Job("merge");
        merge.configure(mergePlan.totalSize, mergePlan.partCount, out.getParent().toString(), out.toString());
        Merger.run(mergePlan, merge);
        check(Files.size(out) == 0, "空文件合并结果应为 0 字节");
    }

    private static void testDefaultOutputName() throws Exception {
        Path dir = Files.createDirectories(work.resolve("default-name"));
        Path src = dir.resolve("original-name.txt");
        Files.write(src, randomBytes(1500, 29));
        Splitter.Plan plan = Splitter.plan(src, 700, dir.resolve("parts"), false);
        Job split = new Job("split");
        split.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
        Splitter.run(plan, split);
        Merger.Plan mergePlan = Merger.plan(partsIn(plan.outputDir), null, false);
        check(mergePlan.output.getFileName().toString().equals("original-name.txt"),
                "未指定输出路径时应使用文件头中的原始文件名");
    }

    private static void testVerify() throws Exception {
        Path dir = Files.createDirectories(work.resolve("verify"));
        Path src = dir.resolve("verify.bin");
        Files.write(src, randomBytes(3000, 31));
        Splitter.Plan plan = Splitter.plan(src, 1000, dir.resolve("parts"), false);
        Job split = new Job("split");
        split.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
        Splitter.run(plan, split);
        List<Path> parts = partsIn(plan.outputDir);

        Merger.Plan verifyPlan = Merger.plan(parts, null, true);
        Job verifyJob = new Job("verify");
        verifyJob.configure(verifyPlan.totalSize, verifyPlan.partCount, "", null);
        Merger.verify(verifyPlan, verifyJob, null);
        check(verifyJob.toJson().contains("\"status\":\"success\""), "verify 应成功");
        check(!Files.exists(verifyPlan.output), "verify 不应写出输出文件");

        try (RandomAccessFile raf = new RandomAccessFile(parts.get(1).toFile(), "rw")) {
            raf.seek(PartHeader.HEADER_SIZE + 5);
            int original = raf.read();
            raf.seek(PartHeader.HEADER_SIZE + 5);
            raf.write(original ^ 0xFF);
        }
        Merger.Plan brokenPlan = Merger.plan(parts, null, true);
        Job brokenJob = new Job("verify");
        brokenJob.configure(brokenPlan.totalSize, brokenPlan.partCount, "", null);
        expectCode("PART_CORRUPT", () -> Merger.verify(brokenPlan, brokenJob, null));
    }

    private static void testJobControl() throws Exception {
        Job job = new Job("split");
        check(job.pause(), "运行中的任务应可暂停");
        check(job.toJson().contains("\"status\":\"paused\""), "暂停后状态应为 paused");
        check(job.resume(), "暂停的任务应可继续");
        check(job.toJson().contains("\"status\":\"running\""), "继续后状态应为 running");
        check(job.cancel(), "运行中的任务应可取消");
        check(job.toJson().contains("\"status\":\"cancelled\""), "取消后状态应为 cancelled");
        expectCode("CANCELLED", job::checkpoint);
        check(!job.pause(), "取消后不应还能暂停");
    }

    private static void testV1Compatibility() throws Exception {
        Path dir = Files.createDirectories(work.resolve("v1"));
        Path src = dir.resolve("legacy.bin");
        byte[] data = randomBytes(2000, 37);
        Files.write(src, data);
        Splitter.Plan plan = Splitter.plan(src, 1000, dir.resolve("parts"), false);
        Job split = new Job("split");
        split.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
        Splitter.run(plan, split);
        List<Path> parts = partsIn(plan.outputDir);

        Path first = parts.get(0);
        byte[] raw = Files.readAllBytes(first);
        raw[8] = 0;
        raw[9] = 1;
        Arrays.fill(raw, 278, 508, (byte) 0);
        int crc = crc32(raw, 508);
        raw[508] = (byte) (crc >>> 24);
        raw[509] = (byte) (crc >>> 16);
        raw[510] = (byte) (crc >>> 8);
        raw[511] = (byte) crc;
        Files.write(first, raw);

        PartHeader v1 = PartHeader.read(first);
        check(v1.version == 1, "应能读取 v1 分片头");
        check(v1.partCrc32 == 0 && v1.lastModified == 0, "v1 分片头不应包含 v2 字段");

        Path out = dir.resolve("legacy-out.bin");
        Merger.Plan mergePlan = Merger.plan(parts, out, false);
        Job merge = new Job("merge");
        merge.configure(mergePlan.totalSize, mergePlan.partCount, out.getParent().toString(), out.toString());
        Merger.run(mergePlan, merge);
        check(Files.mismatch(src, out) == -1, "v1 与 v2 分片应可混合合并");
    }

    private static void testHttpApi() throws Exception {
        Path dir = Files.createDirectories(work.resolve("http"));
        Path src = dir.resolve("http-source.bin");
        byte[] data = randomBytes(4096, 31);
        Files.write(src, data);
        Path outDir = dir.resolve("parts");
        Path merged = dir.resolve("http-merged.bin");

        JobManager jobs = new JobManager();
        HttpApi api = new HttpApi("test-token", jobs);
        int port = api.start(0);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        try {
            HttpResponse<String> health = request(client, port, "GET", "/api/health", null, "test-token");
            check(health.statusCode() == 200 && health.body().contains("\"ok\":true"), "健康检查应成功");

            HttpResponse<String> denied = request(client, port, "GET", "/api/health", null, null);
            check(denied.statusCode() == 401, "缺少令牌应被拒绝");

            String inspectBody = src.toString();
            HttpResponse<String> inspect = request(client, port, "POST", "/api/inspect", inspectBody, "test-token");
            check(inspect.statusCode() == 200 && inspect.body().contains("\"kind\":\"file\""),
                    "HTTP 检查普通文件应返回 file");

            String splitPath = "/api/split?partSize=1024&outputDir=" + encode(outDir.toString());
            HttpResponse<String> split = request(client, port, "POST", splitPath, src.toString(), "test-token");
            check(split.statusCode() == 200, "HTTP 拆分请求应成功：" + split.body());
            String jobId = extract(split.body(), "jobId");
            String jobJson = waitForJob(client, port, jobId, "test-token");
            check(jobJson.contains("\"status\":\"success\""), "HTTP 拆分任务应成功");
            check(jobJson.contains(sha256(data)), "HTTP 拆分任务应返回正确的 SHA-256");

            List<Path> parts = partsIn(outDir);
            check(parts.size() == 4, "HTTP 拆分应生成 4 个分片");
            StringBuilder body = new StringBuilder();
            for (Path part : parts) {
                body.append(part).append('\n');
            }
            String mergePath = "/api/merge?outputPath=" + encode(merged.toString());
            HttpResponse<String> merge = request(client, port, "POST", mergePath, body.toString(), "test-token");
            check(merge.statusCode() == 200, "HTTP 合并请求应成功：" + merge.body());
            String mergeJobId = extract(merge.body(), "jobId");
            String mergeJson = waitForJob(client, port, mergeJobId, "test-token");
            check(mergeJson.contains("\"status\":\"success\"") && mergeJson.contains("\"verified\":true"),
                    "HTTP 合并应校验成功");
            check(Files.mismatch(src, merged) == -1, "HTTP 合并结果应与源文件一致");

            String missingBody = parts.get(0) + "\n" + parts.get(2) + "\n" + parts.get(3) + "\n";
            HttpResponse<String> missing = request(client, port, "POST",
                    "/api/merge?outputPath=" + encode(dir.resolve("missing.bin").toString()),
                    missingBody, "test-token");
            check(missing.statusCode() == 400 && missing.body().contains("MISSING_PARTS"),
                    "缺少分片时 HTTP 合并应返回 MISSING_PARTS");
        } finally {
            api.stop();
            jobs.shutdown();
        }
    }

    private static HttpResponse<String> request(HttpClient client, int port, String method, String path,
                                                String body, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (token != null) {
            builder.header("X-Parted-Token", token);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String waitForJob(HttpClient client, int port, String jobId, String token) throws Exception {
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> response = request(client, port, "GET", "/api/jobs/" + jobId, null, token);
            if (response.statusCode() == 200
                    && (response.body().contains("\"status\":\"success\"")
                    || response.body().contains("\"status\":\"error\""))) {
                return response.body();
            }
            Thread.sleep(50);
        }
        throw new AssertionError("等待任务超时：" + jobId);
    }

    private static String extract(String json, String key) {
        String marker = "\"" + key + "\":\"";
        int start = json.indexOf(marker);
        if (start < 0) {
            throw new AssertionError("响应中缺少 " + key + "：" + json);
        }
        start += marker.length();
        int end = json.indexOf('"', start);
        return json.substring(start, end);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static List<Path> partsIn(Path dir) throws IOException {
        try (var stream = Files.list(dir)) {
            return stream.filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".part"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        }
    }

    private static byte[] randomBytes(int size, long seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static String sha256(byte[] bytes) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return PartHeader.toHex(digest.digest(bytes));
    }

    private static long crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return crc.getValue();
    }

    private static int crc32(byte[] data, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, 0, length);
        return (int) crc.getValue();
    }

    private static byte[] payloadOf(Path part) throws IOException {
        byte[] all = Files.readAllBytes(part);
        return Arrays.copyOfRange(all, PartHeader.HEADER_SIZE, all.length);
    }

    private static void expectCode(String code, ThrowingRunnable runnable) throws Exception {
        try {
            runnable.run();
        } catch (PartedException e) {
            check(code.equals(e.code), "期望错误码 " + code + "，实际 " + e.code + "：" + e.getMessage());
            return;
        }
        throw new AssertionError("期望抛出 " + code + "，但没有异常");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
        checks++;
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}

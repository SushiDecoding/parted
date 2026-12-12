package com.parted;

import java.security.SecureRandom;
import java.util.concurrent.CountDownLatch;

public final class Main {
    public static void main(String[] args) {
        int port = 0;
        String token = null;
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--port" -> {
                        if (i + 1 < args.length) {
                            port = Integer.parseInt(args[++i]);
                        }
                    }
                    case "--token" -> {
                        if (i + 1 < args.length) {
                            token = args[++i];
                        }
                    }
                    default -> {
                        // ignore unknown arguments
                    }
                }
            }
            if (token == null || token.isEmpty()) {
                byte[] bytes = new byte[24];
                new SecureRandom().nextBytes(bytes);
                token = PartHeader.toHex(bytes);
                System.out.println("TOKEN=" + token);
            }
            JobManager jobs = new JobManager();
            HttpApi api = new HttpApi(token, jobs);
            int boundPort = api.start(port);
            System.out.println("PORT=" + boundPort);
            System.out.flush();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                api.stop();
                jobs.shutdown();
            }));
            new CountDownLatch(1).await();
        } catch (Throwable t) {
            String message = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            System.err.println("PARTED_START_FAILED=" + message);
            System.err.flush();
            System.exit(1);
        }
    }
}

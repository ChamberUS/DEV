package byx.service.custody;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * As ferramentas Swift do Safe (fase 2d-1), embutidas no PRÓPRIO bundle do serviço, ao lado do executável: {@code byx-safe-tool} (rede de TESTE,
 * Touch ID, simula e envia) e {@code byx-qr-scan} (câmera, lê UM QR). Sem shell, sem PATH, sem ambiente herdado; o caminho nunca vem do painel.
 */
public interface SafeTools {
    Set<String> TOOLS = Set.of("byx-safe-tool", "byx-qr-scan");

    record Result(int exit, String stdout) {
    }

    /** Roda {@code tool} com {@code args} e espera até {@code timeout}; ao estourar, mata o processo e devolve exit -1. */
    Result run(String tool, List<String> args, Duration timeout) throws IOException, InterruptedException;

    /** Interrompe o que estiver rodando (botão Cancelar). */
    void cancel();

    boolean available();

    /** As ferramentas do bundle deste processo, ou indisponível (rodando fora do app, como nos testes do Maven). */
    static SafeTools ownBundle() {
        Path dir = ProcessHandle.current().info().command().map(Path::of).map(Path::getParent).orElse(null);
        boolean ok = dir != null && dir.endsWith(Path.of("Contents", "MacOS")) && TOOLS.stream().allMatch(t -> Files.isExecutable(dir.resolve(t)));
        return new Bundled(ok ? dir : null);
    }

    final class Bundled implements SafeTools {
        static final int MAX_OUTPUT = 64 * 1024;
        private final Path dir;
        private volatile Process current;

        Bundled(Path dir) {
            this.dir = dir;
        }

        @Override
        public boolean available() {
            return dir != null;
        }

        @Override
        public Result run(String tool, List<String> args, Duration timeout) throws IOException, InterruptedException {
            if (dir == null || !TOOLS.contains(tool)) {
                throw new IOException("TOOLS_MISSING");
            }
            List<String> cmd = new ArrayList<>();
            cmd.add(dir.resolve(tool).toString());
            cmd.addAll(args);
            ProcessBuilder builder = new ProcessBuilder(cmd);
            builder.environment().clear();
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process p = builder.start();
            current = p;
            try {
                p.getOutputStream().close();
                var out = new java.util.concurrent.CompletableFuture<String>();
                Thread reader = Thread.ofVirtual().start(() -> {
                    try (InputStream in = p.getInputStream()) {
                        out.complete(new String(in.readNBytes(MAX_OUTPUT), StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        out.complete("");
                    }
                });
                if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly();
                    reader.interrupt();
                    return new Result(-1, "");
                }
                try {
                    return new Result(p.exitValue(), out.get(5, TimeUnit.SECONDS).strip());
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                    return new Result(p.exitValue(), "");
                }
            } finally {
                current = null;
                if (p.isAlive()) {
                    p.destroyForcibly();
                }
            }
        }

        @Override
        public void cancel() {
            Process p = current;
            if (p != null) {
                p.destroyForcibly();
            }
        }
    }
}

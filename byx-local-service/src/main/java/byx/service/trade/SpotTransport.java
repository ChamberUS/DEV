package byx.service.trade;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Transporte HTTPS da conta Spot: sem redirecionamento, corpo limitado, prazo fixo. O cabeçalho da chave só é enviado quando o cliente pede. */
public interface SpotTransport {
    record Response(int status, byte[] body) {
    }

    Response send(String method, URI uri, String keyHeader) throws IOException;

    static SpotTransport jdk() {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(8)).build();
        return (method, uri, keyHeader) -> {
            HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).header("Accept", "application/json")
                    .method(method, HttpRequest.BodyPublishers.noBody());
            if (keyHeader != null) {
                b.header(BinanceSpot.KEY_HEADER, keyHeader);
            }
            try {
                HttpResponse<InputStream> r = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = r.body()) {
                    byte[] body = in.readNBytes(512 * 1024 + 1);
                    if (body.length > 512 * 1024) {
                        throw new IOException("response_too_large");
                    }
                    return new Response(r.statusCode(), body);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        };
    }
}

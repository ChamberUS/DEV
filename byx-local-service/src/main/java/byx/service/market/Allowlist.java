package byx.service.market;

import java.net.URI;
import java.util.Set;

/**
 * Lista fechada de URIs que o serviço pode abrir. É comparação EXATA de texto com um conjunto fixo (esquema, host, caminho e query):
 * nada de prefixo, padrão ou sufixo de domínio, então userinfo, porta, fragmento, outro host, outro caminho, outro símbolo e qualquer
 * rota privada/assinada (ordens, conta, chave de escuta de usuário, /private) simplesmente não estão no conjunto. Nenhuma URL chega aqui vinda da
 * UI: o painel só pede operações tipadas, e o símbolo é uma constante do serviço.
 */
public final class Allowlist {
    public static final String SYMBOL = "ETHUSDT";
    public static final String WS_HOST = "fstream.binance.com";
    public static final String REST_HOST = "fapi.binance.com";
    public static final int KLINE_LIMIT = 1000; // ~16 h de 1m: zoom para trás e velas de 5m/15m montadas no painel
    public static final int DEPTH_SNAPSHOT_LIMIT = 1000;

    /** WebSocket PÚBLICO (alta frequência): só o depth diferencial de 100 ms. */
    public static final URI WS_PUBLIC = URI.create("wss://" + WS_HOST + "/public/stream?streams=ethusdt@depth@100ms");
    /** WebSocket MARKET (regular): negociações agregadas, mark price, ticker 24h e kline 1m. */
    public static final URI WS_MARKET = URI.create("wss://" + WS_HOST + "/market/stream?streams=ethusdt@aggTrade/ethusdt@markPrice@1s/ethusdt@ticker/ethusdt@kline_1m");
    public static final URI REST_DEPTH = URI.create("https://" + REST_HOST + "/fapi/v1/depth?symbol=" + SYMBOL + "&limit=" + DEPTH_SNAPSHOT_LIMIT);
    public static final URI REST_KLINES = URI.create("https://" + REST_HOST + "/fapi/v1/klines?symbol=" + SYMBOL + "&interval=1m&limit=" + KLINE_LIMIT);

    /** Bot: histórico de 15 min dos Futuros (aquecimento dos indicadores) e melhor oferta do SPOT (preço de execução da carteira Spot). */
    public static final URI REST_KLINES_15M = URI.create("https://" + REST_HOST + "/fapi/v1/klines?symbol=" + SYMBOL + "&interval=15m&limit=300");
    public static final String SPOT_REST_HOST = "api.binance.com";
    public static final URI SPOT_BOOK_TICKER = URI.create("https://" + SPOT_REST_HOST + "/api/v3/ticker/bookTicker?symbol=" + SYMBOL);
    /** Livro-razão: preço público do ETH e do BTC só para estimar o valor em dólar das carteiras observadas. */
    public static final URI SPOT_PRICE_ETH = URI.create("https://" + SPOT_REST_HOST + "/api/v3/ticker/price?symbol=ETHUSDT");
    public static final URI SPOT_PRICE_BTC = URI.create("https://" + SPOT_REST_HOST + "/api/v3/ticker/price?symbol=BTCUSDT");
    /**
     * DEMO multimoedas (aprovado pelo dono em 2026-12-06): velas de 15 min do SPOT de cada moeda da lista fixa e UM pedido com o preço de todas (mais o
     * ETH, para o gás). Só leitura pública.
     */
    public static final java.util.List<String> MULTI_SYMBOLS = java.util.List.of("BTCUSDT", "ARBUSDT", "LINKUSDT", "UNIUSDT", "GMXUSDT", "PENDLEUSDT", "AAVEUSDT");
    public static final URI MULTI_PRICES = URI.create("https://" + SPOT_REST_HOST + "/api/v3/ticker/price?symbols=%5B%22ETHUSDT%22,%22"
            + String.join("%22,%22", MULTI_SYMBOLS) + "%22%5D");

    public static URI spotKlines15m(String symbol) {
        return URI.create("https://" + SPOT_REST_HOST + "/api/v3/klines?symbol=" + symbol + "&interval=15m&limit=300");
    }

    private final Set<String> allowed;

    private Allowlist(Set<String> allowed) {
        this.allowed = allowed;
    }

    public static Allowlist production() {
        return new Allowlist(Set.of(WS_PUBLIC.toString(), WS_MARKET.toString(), REST_DEPTH.toString(), REST_KLINES.toString(), REST_KLINES_15M.toString(),
                SPOT_BOOK_TICKER.toString(), SPOT_PRICE_ETH.toString(), SPOT_PRICE_BTC.toString(), MULTI_PRICES.toString(),
                spotKlines15m("BTCUSDT").toString(), spotKlines15m("ARBUSDT").toString(), spotKlines15m("LINKUSDT").toString(), spotKlines15m("UNIUSDT").toString(),
                spotKlines15m("GMXUSDT").toString(), spotKlines15m("PENDLEUSDT").toString(), spotKlines15m("AAVEUSDT").toString()));
    }

    /** Só para testes de transporte contra um servidor local (o conjunto de produção não é afetado). */
    static Allowlist onlyForTests(URI... uris) {
        Set<String> s = new java.util.HashSet<>();
        for (URI u : uris) {
            s.add(u.toString());
        }
        return new Allowlist(Set.copyOf(s));
    }

    public boolean permits(URI uri) {
        return uri != null && allowed.contains(uri.toString());
    }

    public void require(URI uri) throws MarketException {
        if (!permits(uri)) {
            throw new MarketException("not_allowlisted");
        }
    }

    public Set<String> entries() {
        return allowed;
    }
}

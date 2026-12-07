package byx.service.ledger;

import java.net.URI;
import java.util.List;

/**
 * Redes EVM que o livro-razão LÊ (fase 1, só leitura). Cada rede tem UM nó público fixo e uma lista FECHADA de tokens; os contratos, símbolos e casas
 * decimais foram conferidos na própria cadeia (symbol()/decimals()) em 2026-12-05. Nada aqui vem da UI: o painel só manda endereços, que o serviço valida.
 */
public enum EvmNet {
    ETHEREUM(1, "Ethereum", "https://ethereum-rpc.publicnode.com", List.of(
            new Token("USDT", "0xdac17f958d2ee523a2206206994597c13d831ec7", 6, Price.USD),
            new Token("USDC", "0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48", 6, Price.USD),
            new Token("WETH", "0xc02aaa39b223fe8d0a0e5c4f27ead9083c756cc2", 18, Price.ETH),
            new Token("WBTC", "0x2260fac5e5542a773aa44fbcfedf7c193bc2c599", 8, Price.BTC))),
    ARBITRUM(42161, "Arbitrum", "https://arb1.arbitrum.io/rpc", List.of(
            new Token("USDT0", "0xfd086bc7cd5c481dcc9c85ebe478a1c0b69fcbb9", 6, Price.USD),
            new Token("USDC", "0xaf88d065e77c8cc2239327c5edb3a432268e5831", 6, Price.USD),
            new Token("WETH", "0x82af49447d8a07e3bd95bd0d56f35241523fbab1", 18, Price.ETH),
            new Token("WBTC", "0x2f2a2543b76a4166549f7aab2e75bef0aefc5b0f", 8, Price.BTC))),
    BASE(8453, "Base", "https://mainnet.base.org", List.of(
            new Token("USDC", "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913", 6, Price.USD),
            new Token("WETH", "0x4200000000000000000000000000000000000006", 18, Price.ETH),
            new Token("cbBTC", "0xcbb7c0000ab88b473b1f5afd9ef808440eed33bf", 8, Price.BTC)));

    /** Como o valor em dólar é estimado: stablecoin = US$ 1; ETH e BTC pelo preço público da Binance; NONE = sem preço. */
    public enum Price { USD, ETH, BTC, NONE }

    public record Token(String symbol, String contract, int decimals, Price price) {
    }

    /** O ativo nativo de todas as redes daqui é o ETH (18 casas). */
    public static final Token NATIVE = new Token("ETH", null, 18, Price.ETH);

    public final long chainId;
    public final String label;
    public final URI rpc;
    public final List<Token> tokens;

    EvmNet(long chainId, String label, String rpc, List<Token> tokens) {
        this.chainId = chainId;
        this.label = label;
        this.rpc = URI.create(rpc);
        this.tokens = tokens;
    }

    /** Os únicos endereços de nó que o transporte aceita. */
    static boolean isRpc(URI uri) {
        for (EvmNet n : values()) {
            if (n.rpc.equals(uri)) {
                return true;
            }
        }
        return false;
    }
}

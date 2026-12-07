package byx.service.dextrade;

import byx.service.secrets.SecretId;
import java.math.BigDecimal;
import java.net.URI;

/**
 * Onde a carteira do bot pode negociar. Cada rede tem a SUA chave (nunca a mesma nas duas), o seu nó fixo, os seus contratos e os seus tetos.
 * <ul>
 *   <li>Fase 4a, TESTE (Arbitrum Sepolia): endereços conferidos na cadeia em 2026-12-06: o roteador aponta para a factory 0x248a…188e e para o WETH
 *   0x980b…7c73; a pool WETH/USDC 0,05% é 0x6f11…f877 (liquidez de teste, preço sem relação com o mercado).</li>
 *   <li>Fase 4b-1, REAL (Arbitrum One), aprovada pelo dono em 2026-12-06: conferidos na cadeia no mesmo dia: SwapRouter02.factory() e QuoterV2.factory()
 *   = 0x1f98…f984 (factory oficial da Uniswap V3), WETH9() = 0x82af…bab1, factory.getPool(WETH, USDC, 500) = 0xc696…e8d0, USDC nativo com 6
 *   casas. Teto de US$ 10 por ação e orçamento de US$ 50 na carteira (recusa acima de US$ 55); tolerância 0,3%.</li>
 * </ul>
 */
public enum DexNet {
    ARBITRUM_SEPOLIA("test", false, 421614, "Arbitrum Sepolia (TESTE)", "https://sepolia-rollup.arbitrum.io/rpc",
            "0x101f443b4d1b059569d643917553c771e1b9663e", "0x2779a0cc1c3e0e44d2542ec3e79e3864ae93ef0b",
            "0x980b62da83eff3d4576c647993b0c1d7faf17c73", "0x75faf114eafb1bdbe2f0316df893fd58ce46aa4d", 500,
            SecretId.DEX_TESTNET_BOT_KEY, 100, "5", "0.005", "0.01", null, null),
    ARBITRUM_ONE("real", true, 42161, "Arbitrum One (REAL)", "https://arb1.arbitrum.io/rpc",
            "0x68b3465833fb72a70ecdf485e0e4c7bd8665fc45", "0x61ffe014ba17989e743c5f6cb21bf9697530b21e",
            "0x82af49447d8a07e3bd95bd0d56f35241523fbab1", "0xaf88d065e77c8cc2239327c5edb3a432268e5831", 500,
            SecretId.DEX_MAINNET_BOT_KEY, 30, "10", "0.01", "0.01", "10", "55");

    /** Nome curto que o painel manda ("test" ou "real"); nunca contrato nem chain id. */
    public final String wire;
    /** Dinheiro de verdade: limites em dólar, confirmação com Touch ID para mudar o endereço de devolução. */
    public final boolean real;
    public final long chainId;
    public final String label;
    public final URI rpc;
    /** SwapRouter02: a ÚNICA conta que recebe aprovação e é chamada para trocar. */
    public final String router;
    public final String quoter;
    public final String weth;
    public final String usdc;
    public final int fee;
    public final SecretId key;
    /** Tolerância entre a cotação e a execução, em centésimos de 1%. */
    public final int slippageBps;
    public final BigDecimal maxUsdc;
    public final BigDecimal maxWeth;
    public final BigDecimal maxWrap;
    /** Teto em dólar por ação (troca ou embrulho), medido pela cotação da própria pool; null = sem teto em dólar (rede de teste). */
    public final BigDecimal maxUsdPerAction;
    /** Acima deste valor na carteira (ETH + WETH + USDC, em dólar) nenhuma ação começa: devolva o excesso; null = sem teto. */
    public final BigDecimal maxWalletUsd;

    DexNet(String wire, boolean real, long chainId, String label, String rpc, String router, String quoter, String weth, String usdc, int fee, SecretId key,
            int slippageBps, String maxUsdc, String maxWeth, String maxWrap, String maxUsdPerAction, String maxWalletUsd) {
        this.wire = wire;
        this.real = real;
        this.chainId = chainId;
        this.label = label;
        this.rpc = URI.create(rpc);
        this.router = router;
        this.quoter = quoter;
        this.weth = weth;
        this.usdc = usdc;
        this.fee = fee;
        this.key = key;
        this.slippageBps = slippageBps;
        this.maxUsdc = new BigDecimal(maxUsdc);
        this.maxWeth = new BigDecimal(maxWeth);
        this.maxWrap = new BigDecimal(maxWrap);
        this.maxUsdPerAction = maxUsdPerAction == null ? null : new BigDecimal(maxUsdPerAction);
        this.maxWalletUsd = maxWalletUsd == null ? null : new BigDecimal(maxWalletUsd);
    }

    public static DexNet ofWire(String w) {
        for (DexNet n : values()) {
            if (n.wire.equals(w)) {
                return n;
            }
        }
        return null;
    }
}
